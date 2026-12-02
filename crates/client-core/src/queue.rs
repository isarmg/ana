//! Persistent upload queue, including discovery, retries and restart recovery.

mod staging;

use crate::database::connection::{params, Connection, OptionalExtension, Transaction};
use crate::{Client, ClientError, EnqueueResource, PreparedJob};
use staging::{prepared_parts_available, remove_staging_source};
use std::{
    fs,
    io::ErrorKind,
    path::Path,
    time::{SystemTime, UNIX_EPOCH},
};
use uuid::Uuid;

struct PreparationSource {
    source_asset_id: String,
    source_resource_id: String,
    media_kind: String,
    role: String,
    file_path: String,
    filename: String,
    mime_type: String,
    source_created_at_ms: i64,
    metadata_json: Option<String>,
    remove_source_after_prepare: bool,
}

struct QueuedSource {
    id: String,
    file_path: String,
    state: String,
    role: String,
    metadata_json: Option<String>,
    remove_source_after_prepare: bool,
}

impl Client {
    pub fn needs_resource(
        &self,
        source_asset_id: &str,
        source_resource_id: &str,
        modified_ms: i64,
    ) -> Result<bool, ClientError> {
        self.needs_resource_matching(source_asset_id, source_resource_id, modified_ms, None)
    }

    pub fn needs_resource_with_size(
        &self,
        source_asset_id: &str,
        source_resource_id: &str,
        modified_ms: i64,
        source_size: u64,
    ) -> Result<bool, ClientError> {
        self.needs_resource_matching(
            source_asset_id,
            source_resource_id,
            modified_ms,
            Some(source_size),
        )
    }

    fn needs_resource_matching(
        &self,
        source_asset_id: &str,
        source_resource_id: &str,
        modified_ms: i64,
        source_size: Option<u64>,
    ) -> Result<bool, ClientError> {
        let mut connection = self.lock_connection()?;
        let exists: bool = connection.query_row(
            "SELECT EXISTS(SELECT 1 FROM jobs WHERE source_asset_id = ?1 AND source_resource_id = ?2 AND modified_ms = ?3 AND (?4 IS NULL OR source_size = ?4) AND (state='complete' OR (state='failed' AND (error='upload_superseded' OR retry_blocked=1)) OR ((automatic=1 OR EXISTS(SELECT 1 FROM batch_jobs r JOIN backup_batches b ON b.id=r.batch_id WHERE r.job_id=jobs.id AND b.cancelled=0)) AND state!='failed' AND NOT (state='retry_wait' AND (prepared_json IS NULL OR error LIKE 'prepared parts unavailable%')))))",
            params![source_asset_id, source_resource_id, modified_ms, source_size], |row| row.get(0),
        )?;
        Ok(!exists)
    }

    pub fn enqueue(&self, input: EnqueueResource) -> Result<String, ClientError> {
        input.validate()?;
        if input.batch_id.is_some() != input.batch_item_id.is_some() {
            return Err(ClientError::InvalidContract(
                "batch and item must be supplied together".into(),
            ));
        }
        let mut connection = self.lock_connection()?;
        let mut tx = connection.transaction()?;
        // Export happens outside this transaction. Recheck exclusion here so a
        // scanner cannot restore automatic ownership after the user disables it.
        let excluded = tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM automatic_exclusions WHERE source_id=?1)",
            params![input.source_asset_id],
            |row| row.get::<_, bool>(0),
        )?;
        let automatic = input.batch_id.is_none() && !excluded;
        let existing = tx
            .query_row(
                "SELECT id,file_path,state,role,metadata_json,remove_source_after_prepare FROM jobs
                 WHERE source_asset_id=?1 AND source_resource_id=?2 AND modified_ms=?3 AND source_size=?4",
                params![input.source_asset_id, input.source_resource_id, input.modified_ms, input.source_size],
                |row| {
                    Ok(QueuedSource {
                        id: row.get(0)?,
                        file_path: row.get(1)?,
                        state: row.get(2)?,
                        role: row.get(3)?,
                        metadata_json: row.get(4)?,
                        remove_source_after_prepare: row.get(5)?,
                    })
                },
            )
            .optional()?;
        let id = existing
            .as_ref()
            .map_or_else(|| Uuid::new_v4().to_string(), |row| row.id.clone());
        let now = now_ms();
        tx.execute(
            "INSERT INTO jobs (id, source_asset_id, source_resource_id, media_kind, role, file_path,
                filename, mime_type, source_created_at_ms, modified_ms, source_size, metadata_json,
                remove_source_after_prepare, state, updated_at_ms, automatic)
             VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, ?8, ?9, ?10, ?11, ?12, ?13, 'discovered', ?14, ?15)
             ON CONFLICT(source_asset_id, source_resource_id, modified_ms, source_size) DO UPDATE SET
                automatic = CASE WHEN ?16 THEN 0 ELSE MAX(jobs.automatic, excluded.automatic) END",
            params![id, input.source_asset_id, input.source_resource_id, input.media_kind, input.role,
                input.file_path, input.filename, input.mime_type, input.source_created_at_ms,
                input.modified_ms, input.source_size, input.metadata_json, input.remove_source_after_prepare,
                now, automatic, excluded],
        )?;
        if let (Some(batch), Some(item)) = (&input.batch_id, &input.batch_item_id) {
            tx.execute(
                "INSERT OR IGNORE INTO batch_jobs(batch_id, item_id, job_id) VALUES (?1, ?2, ?3)",
                params![batch, item, id],
            )?;
        }
        let mut discarded_source = None;
        if let Some(existing) = &existing {
            // A changed original can produce a thumbnail with the same byte length.
            let refresh_thumbnail = existing.role == "thumbnail"
                && input.role == "thumbnail"
                && !matches!(existing.state.as_str(), "preparing" | "uploading")
                && thumbnail_parent_size(input.metadata_json.as_deref()).is_some_and(|size| {
                    Some(size) != thumbnail_parent_size(existing.metadata_json.as_deref())
                });
            if refresh_thumbnail {
                tx.execute("DELETE FROM backup_receipts WHERE job_id=?1", params![id])?;
            }
            // A new export can also replace a failed preparation's stale source.
            let replaced = tx.execute(
                "UPDATE jobs SET file_path=?2,filename=?3,mime_type=?4,
                    source_created_at_ms=?5,metadata_json=?6,
                    remove_source_after_prepare=?7,state='discovered',updated_at_ms=?8,
                    prepared_json=CASE WHEN ?9 THEN NULL ELSE prepared_json END,
                    retry_count=CASE WHEN ?9 THEN 0 ELSE retry_count END,
                    error=NULL,next_retry_ms=0,retry_blocked=0
                 WHERE id=?1 AND (?9 OR (state IN ('failed','retry_wait')
                    AND (prepared_json IS NULL OR error LIKE 'prepared parts unavailable%')
                    AND (COALESCE(error,'')!='upload_superseded' OR ?10) AND (retry_blocked=0 OR ?10)))",
                params![
                    id,
                    input.file_path,
                    input.filename,
                    input.mime_type,
                    input.source_created_at_ms,
                    input.metadata_json,
                    input.remove_source_after_prepare,
                    now,
                    refresh_thumbnail,
                    input.batch_id.is_some()
                ],
            )? != 0;
            if !replaced && existing.state == "failed" {
                // Only an explicit manual selection can retry a permanent failure.
                tx.execute(
                    "UPDATE jobs SET state='ready',error=NULL,next_retry_ms=0,retry_blocked=0
                     WHERE id=?1 AND (COALESCE(error,'')!='upload_superseded' OR ?2)
                       AND (retry_blocked=0 OR ?2)",
                    params![id, input.batch_id.is_some()],
                )?;
            }
            if existing.file_path != input.file_path {
                discarded_source = if replaced {
                    existing
                        .remove_source_after_prepare
                        .then_some(existing.file_path.as_str())
                } else {
                    input
                        .remove_source_after_prepare
                        .then_some(input.file_path.as_str())
                };
            }
        }
        if let Some(path) = discarded_source {
            let referenced = tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM jobs WHERE file_path=?1)",
                params![path],
                |row| row.get::<_, bool>(0),
            )?;
            if referenced {
                discarded_source = None;
            }
        }
        tx.commit()?;
        if let Some(path) = discarded_source {
            let _ = remove_staging_source(Path::new(path), None);
        }
        Ok(id)
    }

    pub fn next_prepared(
        &self,
        staging_root: impl AsRef<Path>,
    ) -> Result<Option<PreparedJob>, ClientError> {
        let staging_root = staging_root.as_ref();
        loop {
            let mut connection = self.lock_connection()?;
            // Materialize small candidate IDs once, then match only their manual
            // jobs. Load the selected manifest after selection, avoiding both
            // correlated scans and copying every prepared JSON into the CTE.
            let existing: Option<(String, String)> = connection
                .query_row(
                    r#"
                    WITH prepared_candidates AS MATERIALIZED (
                        SELECT id,automatic,updated_at_ms FROM jobs
                        WHERE (state = 'ready' OR (state = 'retry_wait' AND next_retry_ms <= ?1 AND prepared_json IS NOT NULL))
                        AND prepared_json IS NOT NULL
                    )
                    SELECT id,prepared_json FROM jobs WHERE id = (
                        SELECT id FROM prepared_candidates
                        WHERE automatic = 1 OR id IN (
                            SELECT r.job_id FROM batch_jobs r JOIN backup_batches b ON b.id = r.batch_id
                            WHERE b.cancelled = 0 AND r.job_id IN (
                                SELECT id FROM prepared_candidates WHERE automatic = 0
                            )
                        )
                        ORDER BY updated_at_ms LIMIT 1
                    )
                    "#,
                    params![now_ms()],
                    |row| Ok((row.get(0)?, row.get(1)?)),
                )
                .optional()?;
            let Some((job_id, json)) = existing else {
                break;
            };
            let prepared = PreparedJob::from_queue_row(&job_id, &json)?;
            if prepared_parts_available(&prepared, staging_root) {
                return Ok(Some(prepared));
            }
            connection.execute(
                "UPDATE jobs SET state='failed',
                    error='prepared parts unavailable',updated_at_ms=?3
                 WHERE id=?1 AND prepared_json=?2 AND state IN ('ready','retry_wait')",
                params![job_id, json, now_ms()],
            )?;
        }

        while let Some((job_id, input)) = self.claim_discovered()? {
            let source_size = match fs::metadata(&input.file_path) {
                Ok(metadata) => Ok(metadata.len()),
                Err(error) if error.kind() == ErrorKind::NotFound => {
                    // Retry must re-export this media instead of trying the same missing path.
                    // Use the same recovery path as for a lost prepared generation.
                    self.lock_connection()?.execute(
                        "UPDATE jobs SET state='failed',error='prepared parts unavailable: source file missing',
                            updated_at_ms=?2 WHERE id=?1 AND state='preparing'",
                        params![job_id, now_ms()],
                    )?;
                    continue;
                }
                Err(error) => Err(ClientError::from(error)),
            };
            let preparation =
                source_size.and_then(|size| self.prepare_job(&job_id, input, size, staging_root));
            return match preparation {
                Ok(prepared) => Ok(Some(prepared)),
                Err(error) => {
                    let rebuilding: bool = self.lock_connection()?.query_row(
                        "SELECT prepared_json IS NOT NULL FROM jobs WHERE id=?1",
                        params![job_id],
                        |row| row.get(0),
                    )?;
                    // Keep the re-export marker when rebuilding an existing operation fails.
                    let message = if rebuilding {
                        format!("prepared parts unavailable: {error}")
                    } else {
                        error.to_string()
                    };
                    self.record_job_failure(&job_id, &message, true, None)?;
                    Err(error)
                }
            };
        }
        Ok(None)
    }

    fn claim_discovered(&self) -> Result<Option<(String, PreparationSource)>, ClientError> {
        let now = now_ms();
        let mut connection = self.lock_connection()?;
        let row: Option<(String, PreparationSource)> = connection
                .query_row(
                    r#"
                    WITH discovery_candidates AS MATERIALIZED (
                        SELECT id,automatic,updated_at_ms
                        FROM jobs
                        WHERE (state = 'discovered' OR (state = 'retry_wait' AND next_retry_ms <= ?1 AND prepared_json IS NULL))
                    )
                    SELECT id, source_asset_id, source_resource_id, media_kind, role, file_path,
                           filename, mime_type, source_created_at_ms, modified_ms, source_size,
                           metadata_json, remove_source_after_prepare
                    FROM jobs WHERE id = (
                        SELECT id FROM discovery_candidates
                        WHERE automatic = 1 OR id IN (
                            SELECT r.job_id FROM batch_jobs r JOIN backup_batches b ON b.id = r.batch_id
                            WHERE b.cancelled = 0 AND r.job_id IN (
                                SELECT id FROM discovery_candidates WHERE automatic = 0
                            )
                        )
                        ORDER BY updated_at_ms LIMIT 1
                    )
                    "#,
                    params![now],
                    |row| {
                        // Keep rejecting malformed persisted queue keys even though
                        // preparation takes the actual byte length from the file.
                        row.get::<_, i64>(9)?;
                        row.get::<_, u64>(10)?;
                        Ok((
                            row.get(0)?,
                            PreparationSource {
                                source_asset_id: row.get(1)?,
                                source_resource_id: row.get(2)?,
                                media_kind: row.get(3)?,
                                role: row.get(4)?,
                                file_path: row.get(5)?,
                                filename: row.get(6)?,
                                mime_type: row.get(7)?,
                                source_created_at_ms: row.get(8)?,
                                metadata_json: row.get(11)?,
                                remove_source_after_prepare: row.get::<_, i32>(12)? != 0,
                            },
                        ))
                    },
                )
                .optional()?;
        if let Some((id, _)) = &row {
            connection.execute(
                "UPDATE jobs SET state = 'preparing', updated_at_ms = ?2 WHERE id = ?1",
                params![id, now],
            )?;
        }
        Ok(row)
    }

    pub(super) fn record_job_failure(
        &self,
        job_id: &str,
        error: &str,
        retryable: bool,
        retry_after_ms: Option<u64>,
    ) -> Result<(), ClientError> {
        let mut connection = self.lock_connection()?;
        let (retries, state): (u32, String) = connection
            .query_row(
                "SELECT retry_count,state FROM jobs WHERE id = ?1",
                params![job_id],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?
            .ok_or(ClientError::NotFound)?;
        if state == "complete" {
            return Ok(());
        }
        let state = if retryable { "retry_wait" } else { "failed" };
        let exponent = retries.min(10);
        let backoff = (2_000_i64 * (1_i64 << exponent)).min(3_600_000);
        let requested = retry_after_ms
            .map(|value| i64::try_from(value).unwrap_or(i64::MAX))
            .unwrap_or(0);
        // A server's valid wait is a lower bound, including after process death.
        let delay = backoff.max(requested);
        let deadline = if retryable {
            now_ms().saturating_add(delay)
        } else {
            0
        };
        connection.execute(
            "UPDATE jobs SET state = ?2, retry_count = retry_count + 1, next_retry_ms = ?3, error = ?4, updated_at_ms = ?5, retry_blocked=?6 WHERE id = ?1 AND state!='complete'",
            params![job_id, state, deadline, error, now_ms(), !retryable],
        )?;
        Ok(())
    }
}

fn thumbnail_parent_size(metadata_json: Option<&str>) -> Option<u64> {
    serde_json::from_str::<serde_json::Value>(metadata_json?)
        .ok()?
        .get("source_size")?
        .as_u64()
}

pub(crate) fn prepared_manifest(
    tx: &mut Transaction<'_>,
    job_id: &str,
) -> Result<Option<PreparedJob>, ClientError> {
    let manifest: Option<String> = tx
        .query_row(
            "SELECT prepared_json FROM jobs WHERE id=?1",
            params![job_id],
            |row| row.get(0),
        )
        .optional()?
        .ok_or(ClientError::NotFound)?;
    manifest
        .as_deref()
        .map(|manifest| PreparedJob::from_queue_row(job_id, manifest))
        .transpose()
}

fn recover_completed_staging(connection: &mut Connection) -> Result<(), ClientError> {
    let mut statement = connection.prepare(
        "SELECT id,prepared_json FROM jobs WHERE state='complete' AND prepared_json IS NOT NULL",
    )?;
    let rows = statement.query_map(params![], |row| {
        Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
    })?;
    for row in rows {
        let (job_id, manifest) = row?;
        PreparedJob::from_queue_row(&job_id, &manifest)?.cleanup_staging();
    }
    Ok(())
}

fn validate_persisted_jobs(recovery: &mut Transaction<'_>) -> Result<(), ClientError> {
    let mut statement = recovery
        .prepare("SELECT id,prepared_json FROM jobs WHERE prepared_json IS NOT NULL ORDER BY id")?;
    let rows = statement.query_map(params![], |row| {
        Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
    })?;
    for row in rows {
        let (job_id, manifest) = row?;
        PreparedJob::from_queue_row(&job_id, &manifest)?;
    }
    Ok(())
}

pub(crate) fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as i64
}

pub(crate) fn recover_uploads(connection: &mut Connection) -> Result<(), ClientError> {
    let mut recovery = connection.immediate_transaction()?;
    validate_persisted_jobs(&mut recovery)?;
    recovery.execute(
        "UPDATE jobs SET state = CASE WHEN prepared_json IS NULL THEN 'discovered' ELSE 'ready' END
                WHERE state = 'preparing' OR (state = 'uploading' AND prepared_json IS NOT NULL)",
        params![],
    )?;
    recovery.commit()?;
    // A completed row keeps its manifest for both receipt retries and
    // cleanup after an interrupted or temporarily unsuccessful removal.
    let _ = recover_completed_staging(connection);
    Ok(())
}
