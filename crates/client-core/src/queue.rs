//! Persistent upload queue, including discovery, retries and restart recovery.

mod staging;

use crate::database::connection::{params, Connection, OptionalExtension, Transaction};
use crate::{Client, ClientError, ClientStats, EnqueueResource, PreparedJob};
use staging::{prepared_parts_available, remove_staging_source};
use std::{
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
        let existing: Option<(String, String, String, String, Option<String>)> = tx.query_row(
            "SELECT id,file_path,state,role,metadata_json FROM jobs WHERE source_asset_id = ?1 AND source_resource_id = ?2 AND modified_ms = ?3 AND source_size = ?4",
            params![input.source_asset_id, input.source_resource_id, input.modified_ms, input.source_size],
            |row| Ok((row.get(0)?,row.get(1)?,row.get(2)?,row.get(3)?,row.get(4)?)),
        ).optional()?;
        let id = existing
            .as_ref()
            .map(|row| row.0.clone())
            .unwrap_or_else(|| Uuid::new_v4().to_string());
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
                now_ms(), automatic, excluded],
        )?;
        if let (Some(batch), Some(item)) = (&input.batch_id, &input.batch_item_id) {
            tx.execute(
                "INSERT OR IGNORE INTO batch_jobs(batch_id, item_id, job_id) VALUES (?1, ?2, ?3)",
                params![batch, item, id],
            )?;
        }
        // A thumbnail can have the same JPEG byte length after its original
        // changes within one timestamp tick. Its parent size is carried in
        // metadata, so a matching queue key must not preserve stale content.
        let refresh_thumbnail =
            existing
                .as_ref()
                .is_some_and(|(_, _, state, role, old_metadata)| {
                    role == "thumbnail"
                        && input.role == "thumbnail"
                        && !matches!(state.as_str(), "preparing" | "uploading")
                        && thumbnail_parent_size(input.metadata_json.as_deref()).is_some_and(
                            |size| Some(size) != thumbnail_parent_size(old_metadata.as_deref()),
                        )
                });
        if refresh_thumbnail {
            tx.execute("DELETE FROM backup_receipts WHERE job_id=?1", params![id])?;
            tx.execute("DELETE FROM job_parts WHERE job_id=?1", params![id])?;
            tx.execute(
                "UPDATE jobs SET file_path=?2,filename=?3,mime_type=?4,
                    source_created_at_ms=?5,metadata_json=?6,
                    remove_source_after_prepare=?7,prepared_json=NULL,upload_id=NULL,
                    state='discovered',retry_count=0,next_retry_ms=0,retry_blocked=0,error=NULL,updated_at_ms=?8
                    WHERE id=?1",
                params![
                    id,
                    input.file_path,
                    input.filename,
                    input.mime_type,
                    input.source_created_at_ms,
                    input.metadata_json,
                    input.remove_source_after_prepare,
                    now_ms()
                ],
            )?;
        }
        // A failed preparation can leave a stale source path. A new scan/export
        // supplies a fresh copy for the same logical job before it is retried.
        tx.execute(
            "UPDATE jobs SET file_path=?2,filename=?3,mime_type=?4,
                    source_created_at_ms=?5,metadata_json=?6,
                    remove_source_after_prepare=?7,state='discovered',
                    error=NULL,next_retry_ms=0,retry_blocked=0,updated_at_ms=?8
                    WHERE id=?1 AND (prepared_json IS NULL OR error LIKE 'prepared parts unavailable%')
                    AND state IN ('failed','retry_wait')
                    AND (COALESCE(error,'')!='upload_superseded' OR ?9) AND (retry_blocked=0 OR ?9)",
            params![
                id,
                input.file_path,
                input.filename,
                input.mime_type,
                input.source_created_at_ms,
                input.metadata_json,
                input.remove_source_after_prepare,
                now_ms(),
                input.batch_id.is_some()
            ],
        )?;
        // Only an explicit manual selection retries permanent failures. Automatic
        // scans must not clear server rejections or superseded outcomes.
        tx.execute("UPDATE jobs SET state = CASE WHEN prepared_json IS NULL THEN 'discovered' ELSE 'ready' END,
                    error = NULL, next_retry_ms = 0, retry_blocked=0 WHERE id = ?1 AND state = 'failed'
                    AND (COALESCE(error,'')!='upload_superseded' OR ?2) AND (retry_blocked=0 OR ?2)", params![id,input.batch_id.is_some()])?;
        let redundant_source = existing.as_ref().is_some_and(|(_, old_path, _, _, _)| {
            !refresh_thumbnail && old_path != &input.file_path && input.remove_source_after_prepare
        });
        let unreferenced_source = if redundant_source {
            !tx.query_row(
                "SELECT EXISTS(SELECT 1 FROM jobs WHERE file_path=?1)",
                params![input.file_path],
                |row| row.get::<_, bool>(0),
            )?
        } else {
            false
        };
        tx.commit()?;
        if unreferenced_source {
            let _ = remove_staging_source(Path::new(&input.file_path), None);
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
            let mut tx = connection.transaction()?;
            let changed = tx.execute(
                "UPDATE jobs SET state='failed',upload_id=NULL,
                    error='prepared parts unavailable',updated_at_ms=?3
                 WHERE id=?1 AND prepared_json=?2 AND state IN ('ready','retry_wait')",
                params![job_id, json, now_ms()],
            )?;
            if changed != 0 {
                tx.execute("DELETE FROM job_parts WHERE job_id=?1", params![job_id])?;
            }
            tx.commit()?;
        }

        let now = now_ms();
        let row = {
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
            row
        };

        let Some((job_id, input)) = row else {
            return Ok(None);
        };
        match self.prepare_job(&job_id, input, staging_root) {
            Ok(prepared) => Ok(Some(prepared)),
            Err(error) => {
                let rebuilding: bool = self.lock_connection()?.query_row(
                    "SELECT prepared_json IS NOT NULL FROM jobs WHERE id=?1",
                    params![job_id],
                    |row| row.get(0),
                )?;
                // Retain the cache-rebuild marker as well as the actual failure:
                // the next fresh export must be allowed to replace a bad source.
                let message = if rebuilding {
                    format!("prepared parts unavailable: {error}")
                } else {
                    error.to_string()
                };
                self.mark_failed(&job_id, &message, true)?;
                Err(error)
            }
        }
    }

    pub fn mark_upload(&self, job_id: &str, upload_id: &str) -> Result<(), ClientError> {
        let mut connection = self.lock_connection()?;
        let changed = connection.execute(
            "UPDATE jobs SET state='uploading',upload_id=?2,updated_at_ms=?3
             WHERE id=?1 AND state!='complete'",
            params![job_id, upload_id, now_ms()],
        )?;
        if changed == 0
            && !connection.query_row(
                "SELECT EXISTS(SELECT 1 FROM jobs WHERE id=?1)",
                params![job_id],
                |row| row.get::<_, bool>(0),
            )?
        {
            return Err(ClientError::NotFound);
        }
        Ok(())
    }

    pub fn mark_part_uploaded(&self, job_id: &str, index: u32) -> Result<(), ClientError> {
        let mut connection = self.lock_connection()?;
        connection.execute(
            "INSERT INTO job_parts(job_id, part_index, uploaded) VALUES (?1, ?2, 1) ON CONFLICT(job_id, part_index) DO UPDATE SET uploaded = 1",
            params![job_id, index],
        )?;
        Ok(())
    }

    pub fn mark_complete(&self, job_id: &str) -> Result<(), ClientError> {
        let mut connection = self.lock_connection()?;
        let mut tx = connection.immediate_transaction()?;
        let prepared = prepared_manifest(&mut tx, job_id)?;
        record_completion(&mut tx, job_id, now_ms())?;
        tx.commit()?;
        if let Some(job) = prepared {
            job.cleanup_staging();
        }
        Ok(())
    }

    pub fn mark_failed(
        &self,
        job_id: &str,
        error: &str,
        retryable: bool,
    ) -> Result<(), ClientError> {
        self.mark_failed_with_retry_after(job_id, error, retryable, None, false)
    }

    pub(crate) fn mark_failed_with_retry_after(
        &self,
        job_id: &str,
        error: &str,
        retryable: bool,
        retry_after_ms: Option<u64>,
        block_automatic_retry: bool,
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
            params![job_id, state, deadline, error, now_ms(), block_automatic_retry],
        )?;
        Ok(())
    }

    pub fn stats(&self) -> Result<ClientStats, ClientError> {
        let mut connection = self.lock_connection()?;
        let mut statement =
            connection.prepare("SELECT state, COUNT(*) FROM jobs WHERE state='complete' OR automatic=1 OR EXISTS(SELECT 1 FROM batch_jobs r JOIN backup_batches b ON b.id=r.batch_id WHERE r.job_id=jobs.id AND b.cancelled=0) GROUP BY state")?;
        let mut rows = statement.query(params![])?;
        let mut stats = ClientStats::default();
        while let Some(row) = rows.next()? {
            let state: String = row.get(0)?;
            let count: u64 = row.get(1)?;
            match state.as_str() {
                "discovered" | "preparing" => stats.discovered += count,
                "ready" => stats.ready += count,
                "uploading" => stats.uploading += count,
                "complete" => stats.complete += count,
                "retry_wait" => stats.retry_wait += count,
                "failed" => stats.failed += count,
                _ => {}
            }
        }
        Ok(stats)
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

pub(crate) fn record_completion(
    tx: &mut Transaction<'_>,
    job_id: &str,
    now: i64,
) -> Result<(), ClientError> {
    tx.execute(
        "UPDATE jobs SET state='complete',error=NULL,updated_at_ms=?2 WHERE id=?1 AND state!='complete'",
        params![job_id, now],
    )?;
    Ok(())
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
