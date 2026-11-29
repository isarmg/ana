use crate::{
    contract::validate_contract,
    database::connection::{params, OptionalExtension, Parameters, Row, Transaction},
    queue::{now_ms, prepared_manifest, record_completion},
    Client, ClientError,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::io::{self, Write as _};
use url::Url;
use uuid::Uuid;

const PROFILE_BINDING_QUERY: &str =
    "SELECT server,account_id,device_id FROM profile_binding WHERE singleton=1";

const BATCH_ACTIVE: &str = "SELECT EXISTS(SELECT 1 FROM backup_batches b
    WHERE b.id=?1 AND b.cancelled=0
      AND EXISTS(SELECT 1 FROM backup_batch_items i WHERE i.batch_id=b.id))";

const BATCH_SUMMARIES: &str = "SELECT b.id, b.created_at_ms, b.cancelled,
    (SELECT COUNT(*) FROM backup_batch_items i WHERE i.batch_id=b.id),
    (SELECT COUNT(*) FROM backup_batch_items i WHERE i.batch_id=b.id AND i.state='queued'
        AND EXISTS(SELECT 1 FROM batch_jobs r WHERE r.batch_id=i.batch_id AND r.item_id=i.id)
        AND NOT EXISTS(SELECT 1 FROM batch_jobs r JOIN jobs j ON j.id=r.job_id WHERE r.batch_id=i.batch_id AND r.item_id=i.id AND j.state!='complete'))
    FROM backup_batches b ORDER BY b.created_at_ms DESC,b.rowid DESC LIMIT 1000";

const BATCH_ITEMS: &str = "SELECT i.batch_id, i.id, i.source, i.state, i.error,
    (SELECT COUNT(*) FROM batch_jobs r WHERE r.batch_id=i.batch_id AND r.item_id=i.id),
    (SELECT COUNT(*) FROM batch_jobs r JOIN jobs j ON j.id=r.job_id WHERE r.batch_id=i.batch_id AND r.item_id=i.id AND j.state='complete'),
    (SELECT COUNT(*) FROM batch_jobs r JOIN jobs j ON j.id=r.job_id WHERE r.batch_id=i.batch_id AND r.item_id=i.id AND j.role!='thumbnail' AND j.state='complete'),
    (SELECT j.error FROM batch_jobs r JOIN jobs j ON j.id=r.job_id WHERE r.batch_id=i.batch_id AND r.item_id=i.id AND j.error IS NOT NULL LIMIT 1),
    COALESCE((SELECT MAX(s.originals) FROM batch_jobs r JOIN jobs j ON j.id=r.job_id JOIN source_resource_sets s ON s.source_id=j.source_asset_id AND s.modified_ms=j.modified_ms WHERE r.batch_id=i.batch_id AND r.item_id=i.id),0)
    FROM backup_batch_items i JOIN backup_batches b ON b.id=i.batch_id
    WHERE i.batch_id IN (SELECT value FROM json_each(?1)) AND b.cancelled=0
    ORDER BY i.rowid LIMIT ?2";

const AUTOMATIC_UPLOADS: &str = "SELECT j.source_asset_id,j.modified_ms,
    COALESCE(MAX(CASE WHEN j.role!='thumbnail' THEN j.filename END),MAX(j.filename)),
    COUNT(*),SUM(j.state='complete'),MAX(j.error),
    COALESCE((SELECT s.originals FROM source_resource_sets s
        WHERE s.source_id=j.source_asset_id AND s.modified_ms=j.modified_ms),0)
    FROM jobs j WHERE j.automatic=1
        AND NOT EXISTS(SELECT 1 FROM jobs linked JOIN batch_jobs r ON r.job_id=linked.id
            JOIN backup_batches b ON b.id=r.batch_id
            WHERE linked.source_asset_id=j.source_asset_id AND linked.modified_ms=j.modified_ms AND b.cancelled=0)
    GROUP BY j.source_asset_id,j.modified_ms
    ORDER BY MIN(j.rowid) LIMIT ?1";

fn batch_summary(row: &Row) -> Result<Value, sqlx::Error> {
    Ok(
        json!({"id": row.get::<_,String>(0)?, "created_at_ms": row.get::<_,i64>(1)?,
        "cancelled": row.get::<_,bool>(2)?, "items": row.get::<_,u64>(3)?, "complete": row.get::<_,u64>(4)?}),
    )
}

fn batch_item(row: &Row) -> Result<Value, sqlx::Error> {
    Ok(
        json!({"id": row.get::<_,String>(1)?, "source": row.get::<_,String>(2)?,
        "state": row.get::<_,String>(3)?, "error": row.get::<_,Option<String>>(4)?,
        "resources": row.get::<_,u64>(5)?, "complete": row.get::<_,u64>(6)?,
        "originals_complete": row.get::<_,u64>(7)?, "upload_error": row.get::<_,Option<String>>(8)?,
        "originals_expected": row.get::<_,u64>(9)?}),
    )
}

fn automatic_upload(row: &Row) -> Result<Value, sqlx::Error> {
    Ok(
        json!({"asset":row.get::<_,String>(0)?, "modified_ms":row.get::<_,i64>(1)?,
        "name":row.get::<_,String>(2)?, "resources":row.get::<_,u64>(3)?,
        "complete":row.get::<_,u64>(4)?, "upload_error":row.get::<_,Option<String>>(5)?,
        "originals_expected":row.get::<_,u64>(6)?, "state":"queued"}),
    )
}

struct SnapshotBudget {
    rows: usize,
    bytes: usize,
}

impl SnapshotBudget {
    fn new() -> Self {
        // Leave room for the enclosing JSON and the native 16 MiB result limit.
        Self {
            rows: 16_000,
            bytes: 8 * 1024 * 1024,
        }
    }

    fn take(&mut self, row: &Value) -> bool {
        if self.rows == 0
            || serde_json::to_writer(&mut *self, row).is_err()
            || self.write_all(b",").is_err()
        {
            return false;
        }
        self.rows -= 1;
        true
    }
}

impl io::Write for SnapshotBudget {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.bytes = self
            .bytes
            .checked_sub(bytes.len())
            .ok_or(io::ErrorKind::WriteZero)?;
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn read_rows(
    tx: &mut Transaction<'_>,
    sql: &'static str,
    args: impl Parameters,
    map: impl FnMut(&Row) -> Result<Value, sqlx::Error>,
    mut budget: Option<&mut SnapshotBudget>,
) -> Result<Value, ClientError> {
    let mut statement = tx.prepare(sql)?;
    let mut result = Vec::new();
    for row in statement.query_map(args, map)? {
        let row = row?;
        if let Some(budget) = budget.as_deref_mut() {
            if !budget.take(&row) {
                return Ok(Value::Null);
            }
        }
        result.push(row);
    }
    Ok(Value::Array(result))
}

fn presentation_snapshot(
    tx: &mut Transaction<'_>,
    mut budget: SnapshotBudget,
) -> Result<Value, ClientError> {
    let mut batches = read_rows(
        tx,
        BATCH_SUMMARIES,
        params![],
        batch_summary,
        Some(&mut budget),
    )?;
    let Some(summaries) = batches.as_array_mut() else {
        return Ok(Value::Null);
    };
    summaries.reverse();
    let ids: Vec<_> = summaries
        .iter()
        .filter_map(|row| row["id"].as_str())
        .collect();
    let selection = serde_json::to_string(&ids)?;
    let items = read_rows(
        tx,
        BATCH_ITEMS,
        params![selection, budget.rows + 1],
        |row| {
            let mut item = batch_item(row)?;
            item["batch_id"] = Value::String(row.get(0)?);
            Ok(item)
        },
        Some(&mut budget),
    )?;
    if items.is_null() {
        return Ok(Value::Null);
    }
    let automatic = read_rows(
        tx,
        AUTOMATIC_UPLOADS,
        params![budget.rows + 1],
        automatic_upload,
        Some(&mut budget),
    )?;
    if automatic.is_null() {
        return Ok(Value::Null);
    }
    Ok(Value::Object(serde_json::Map::from_iter([
        ("batches".into(), batches),
        ("items".into(), items),
        ("automatic_uploads".into(), automatic),
    ])))
}

type ProfileBinding = (String, String, String);

fn profile_binding(tx: &mut Transaction<'_>) -> Result<Option<ProfileBinding>, sqlx::Error> {
    tx.query_row(PROFILE_BINDING_QUERY, params![], |row| {
        Ok((row.get(0)?, row.get(1)?, row.get(2)?))
    })
    .optional()
}

fn is_server_origin(server: &str) -> bool {
    let Some((scheme, authority)) = server.split_once("://") else {
        return false;
    };
    let authority = authority.strip_suffix('/').unwrap_or(authority);
    (scheme.eq_ignore_ascii_case("http") || scheme.eq_ignore_ascii_case("https"))
        && !authority.is_empty()
        && !authority.contains(['/', '\\', '@', '?', '#'])
        && !authority
            .chars()
            .any(|ch| ch.is_whitespace() || ch.is_control())
        && Url::parse(server).is_ok_and(|url| url.has_host() && url.port() != Some(0))
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct TransferRequest {
    pub product: String,
    pub application_version: String,
    pub revision: u32,
    pub state_epoch: String,
    pub command: TransferCommand,
}

#[derive(Debug, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum TransferCommand {
    Gallery {
        command: crate::GalleryCommand,
    },
    CreateBatch {
        id: String,
        items: Vec<BatchItem>,
    },
    Items {
        batch_id: String,
    },
    BatchActive {
        batch_id: String,
    },
    Batches {},
    AutomaticUploads {},
    PresentationSnapshotIfChanged {
        known_revision: Option<String>,
    },
    NextPendingItem {},
    Binding {},
    Bind {
        server: String,
        account_id: String,
        device_id: String,
    },
    SetItem {
        batch_id: String,
        item_id: String,
        state: String,
        error: Option<String>,
    },
    CancelBatch {
        batch_id: String,
    },
    RetryBatch {
        batch_id: String,
    },
    ClearCompletedBatch {
        batch_id: String,
    },
    FailUpload {
        job_id: String,
        error: String,
        retryable: bool,
        retry_after_ms: Option<u64>,
    },
    Supersede {
        job_id: String,
    },
    Receipt {
        job_id: String,
        asset_id: String,
        resource_id: String,
        content_blake3: String,
    },
    LinkResource {
        batch_id: String,
        item_id: String,
        asset: String,
        resource: String,
        modified_ms: i64,
        source_size: Option<u64>,
    },
    Active {
        job_id: String,
    },
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct BatchItem {
    pub id: String,
    /// Platform-owned, durable read descriptor. Never passed to the file preparer as a path.
    pub source: String,
}

impl Client {
    pub fn transfer(&self, request: TransferRequest) -> Result<Value, ClientError> {
        validate_contract(
            &request.product,
            &request.application_version,
            request.revision,
            &request.state_epoch,
        )?;
        if let TransferCommand::Gallery { command } = request.command {
            return self.gallery(command);
        }
        if let TransferCommand::FailUpload {
            job_id,
            error,
            retryable,
            retry_after_ms,
        } = request.command
        {
            self.mark_failed_with_retry_after(
                &job_id,
                &error,
                retryable,
                retry_after_ms,
                !retryable,
            )?;
            return Ok(Value::Null);
        }
        if let TransferCommand::Receipt {
            job_id,
            asset_id,
            resource_id,
            content_blake3,
        } = request.command
        {
            self.save_receipt(&job_id, &asset_id, &resource_id, &content_blake3)?;
            return Ok(Value::Null);
        }
        if let TransferCommand::PresentationSnapshotIfChanged { known_revision } = request.command {
            return self.presentation_snapshot_if_changed(
                known_revision.as_deref(),
                SnapshotBudget::new(),
            );
        }
        let mut connection = self.lock_connection()?;
        let mut tx = connection.transaction()?;
        let result = match request.command {
            TransferCommand::Gallery { .. } => unreachable!(),
            TransferCommand::FailUpload { .. } => unreachable!(),
            TransferCommand::Receipt { .. } => unreachable!(),
            TransferCommand::PresentationSnapshotIfChanged { .. } => unreachable!(),
            TransferCommand::Binding {} => {
                profile_binding(&mut tx)?.map_or(Value::Null, |(server, account_id, device_id)|
                    json!({"server":server,"account_id":account_id,"device_id":device_id}))
            }
            TransferCommand::Bind {
                server,
                account_id,
                device_id,
            } => {
                let (Ok(account), Ok(device)) = (Uuid::parse_str(&account_id), Uuid::parse_str(&device_id)) else {
                    return Err(ClientError::InvalidContract("invalid backup account identity".into()));
                };
                if !is_server_origin(&server) || account.is_nil() || device.is_nil() {
                    return Err(ClientError::InvalidContract(
                        "invalid backup account identity".into(),
                    ));
                }
                if let Some((bound_server, bound_account, bound_device)) = profile_binding(&mut tx)? {
                    if bound_server != server
                        || Uuid::parse_str(&bound_account).ok() != Some(account)
                        || Uuid::parse_str(&bound_device).ok() != Some(device)
                    {
                        return Err(ClientError::InvalidContract(
                            "this queue belongs to a different server, account or device".into(),
                        ));
                    }
                } else {
                    tx.execute(
                        "INSERT INTO profile_binding(singleton,server,account_id,device_id) VALUES (1,?1,?2,?3)",
                        params![server, account.to_string(), device.to_string()],
                    )?;
                }
                Value::Null
            }
            TransferCommand::CreateBatch { id, items } => {
                if items.is_empty() || items.len() > 1000 || Uuid::parse_str(&id).is_err() {
                    return Err(ClientError::InvalidContract(
                        "batch requires a UUID and 1..1000 items".into(),
                    ));
                }
                tx.execute(
                    "INSERT INTO backup_batches(id, created_at_ms) VALUES (?1, ?2)",
                    params![id, now_ms()],
                )?;
                for item in items {
                    tx.execute("INSERT INTO backup_batch_items(batch_id, id, source, state) VALUES (?1, ?2, ?3, 'pending')",
                        params![id, item.id, item.source])?;
                }
                json!(id)
            }
            TransferCommand::Items { batch_id } => {
                let selection = serde_json::to_string(&[batch_id])?;
                read_rows(&mut tx, BATCH_ITEMS, params![selection, -1], batch_item, None)?
            }
            TransferCommand::BatchActive { batch_id } => {
                let active = tx.query_row(BATCH_ACTIVE, params![batch_id], |row| row.get::<_, bool>(0))?;
                Value::Bool(active)
            }
            TransferCommand::NextPendingItem {} => {
                tx.query_row("SELECT i.batch_id,i.id,i.source FROM backup_batch_items i
                    JOIN backup_batches b ON b.id=i.batch_id WHERE b.cancelled=0 AND i.state='pending'
                    ORDER BY b.created_at_ms,b.rowid,i.rowid LIMIT 1", params![], |r| Ok(json!({
                        "batch_id":r.get::<_,String>(0)?,"id":r.get::<_,String>(1)?,"source":r.get::<_,String>(2)?
                    }))).optional()?.unwrap_or(Value::Null)
            }
            TransferCommand::Batches {} => {
                read_rows(&mut tx, BATCH_SUMMARIES, params![], batch_summary, None)?
            }
            TransferCommand::AutomaticUploads {} => {
                read_rows(&mut tx, AUTOMATIC_UPLOADS, params![-1], automatic_upload, None)?
            }
            TransferCommand::SetItem {
                batch_id,
                item_id,
                state,
                error,
            } => {
                if !["pending", "queued", "blocked"].contains(&state.as_str()) {
                    return Err(ClientError::InvalidContract(
                        "invalid batch item state".into(),
                    ));
                }
                tx.execute(
                    "UPDATE backup_batch_items SET state=?3,error=?4 WHERE batch_id=?1 AND id=?2",
                    params![batch_id, item_id, state, error],
                )?;
                Value::Null
            }
            TransferCommand::CancelBatch { batch_id } => {
                tx.execute(
                    "UPDATE backup_batches SET cancelled=1 WHERE id=?1",
                    params![batch_id],
                )?;
                Value::Null
            }
            TransferCommand::RetryBatch { batch_id } => {
                tx.execute(
                    "UPDATE backup_batches SET cancelled=0 WHERE id=?1",
                    params![batch_id],
                )?;
                tx.execute("UPDATE backup_batch_items SET state='pending',error=NULL WHERE batch_id=?1
                    AND (state='blocked' OR EXISTS(
                        SELECT 1 FROM batch_jobs r JOIN jobs j ON j.id=r.job_id
                        WHERE r.batch_id=backup_batch_items.batch_id AND r.item_id=backup_batch_items.id
                          AND j.state IN ('failed','retry_wait') AND j.error LIKE 'prepared parts unavailable%'))",
                    params![batch_id])?;
                tx.execute("UPDATE jobs SET state=CASE WHEN prepared_json IS NULL THEN 'discovered' ELSE 'ready' END, next_retry_ms=0,error=NULL,retry_blocked=0
                    WHERE state IN ('failed','retry_wait') AND COALESCE(error,'') NOT LIKE 'prepared parts unavailable%'
                      AND id IN (SELECT job_id FROM batch_jobs WHERE batch_id=?1)", params![batch_id])?;
                Value::Null
            }
            TransferCommand::ClearCompletedBatch { batch_id } => {
                let completed: bool = tx.query_row(
                    "SELECT EXISTS(SELECT 1 FROM backup_batch_items i WHERE i.batch_id=b.id)
                        AND NOT EXISTS(SELECT 1 FROM backup_batch_items i WHERE i.batch_id=b.id
                            AND (i.state!='queued'
                                OR NOT EXISTS(SELECT 1 FROM batch_jobs r WHERE r.batch_id=i.batch_id AND r.item_id=i.id)
                                OR EXISTS(SELECT 1 FROM batch_jobs r JOIN jobs j ON j.id=r.job_id
                                    WHERE r.batch_id=i.batch_id AND r.item_id=i.id AND j.state!='complete')))
                     FROM backup_batches b WHERE b.id=?1",
                    params![batch_id], |row| row.get(0),
                ).optional()?.ok_or(ClientError::NotFound)?;
                if !completed {
                    return Err(ClientError::InvalidContract(
                        "only completed batches can be cleared".into(),
                    ));
                }
                // Remove list history only. Jobs and receipts still establish that originals are backed up.
                tx.execute(
                    "DELETE FROM batch_jobs WHERE batch_id=?1",
                    params![batch_id],
                )?;
                tx.execute(
                    "DELETE FROM backup_batch_items WHERE batch_id=?1",
                    params![batch_id],
                )?;
                tx.execute("DELETE FROM backup_batches WHERE id=?1", params![batch_id])?;
                Value::Null
            }
            TransferCommand::Supersede { job_id } => {
                let changed = tx.execute(
                    "UPDATE jobs SET state='failed',error='upload_superseded',
                    next_retry_ms=0,updated_at_ms=?2 WHERE id=?1 AND state!='complete'",
                    params![job_id, now_ms()],
                )?;
                if changed == 0
                    && !tx.query_row(
                        "SELECT EXISTS(SELECT 1 FROM jobs WHERE id=?1)",
                        params![job_id],
                        |row| row.get::<_, bool>(0),
                    )?
                {
                    return Err(ClientError::NotFound);
                }
                Value::Null
            }
            TransferCommand::LinkResource {
                batch_id,
                item_id,
                asset,
                resource,
                modified_ms,
                source_size,
            } => {
                let candidate: Option<(String, bool)> = tx.query_row(
                    "SELECT id,state NOT IN ('failed','retry_wait') OR
                        (prepared_json IS NOT NULL AND COALESCE(error,'') NOT LIKE 'prepared parts unavailable%')
                     FROM jobs WHERE source_asset_id=?1 AND source_resource_id=?2 AND modified_ms=?3
                         AND (?4 IS NULL OR source_size=?4) ORDER BY updated_at_ms DESC LIMIT 1",
                    params![asset,resource,modified_ms,source_size], |r| Ok((r.get(0)?,r.get(1)?)),
                ).optional()?;
                let id = candidate.and_then(|(id, linkable)| linkable.then_some(id));
                if let Some(id) = &id {
                    tx.execute("INSERT OR IGNORE INTO batch_jobs(batch_id,item_id,job_id) VALUES (?1,?2,?3)", params![batch_id,item_id,id])?;
                    tx.execute("UPDATE jobs SET state='ready',error=NULL,next_retry_ms=0,retry_blocked=0 WHERE id=?1 AND prepared_json IS NOT NULL AND state IN ('failed','retry_wait')", params![id])?;
                }
                json!(id.is_some())
            }
            TransferCommand::Active { job_id } => {
                let active: bool = tx.query_row("SELECT automatic=1 OR EXISTS(SELECT 1 FROM batch_jobs r JOIN backup_batches b ON b.id=r.batch_id WHERE r.job_id=jobs.id AND b.cancelled=0) FROM jobs WHERE id=?1", params![job_id], |r| r.get(0))?;
                json!(active)
            }
        };
        tx.commit()?;
        Ok(result)
    }

    fn presentation_snapshot_if_changed(
        &self,
        known_revision: Option<&str>,
        budget: SnapshotBudget,
    ) -> Result<Value, ClientError> {
        let mut connection = self.lock_connection()?;
        // Sample outside the read transaction. A concurrent external commit may
        // make the ensuing snapshot newer, in which case the next probe refreshes
        // once more. It must not mark an older snapshot with a newer revision.
        let (changes, data_version): (i64, i64) = connection.query_row(
            "SELECT total_changes(), data_version FROM pragma_data_version",
            params![],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;
        let revision = format!("{}:{changes}:{data_version}", self.presentation_epoch);
        if known_revision == Some(revision.as_str()) {
            return Ok(json!({ "revision": revision }));
        }

        let mut tx = connection.transaction()?;
        let snapshot = presentation_snapshot(&mut tx, budget)?;
        tx.commit()?;
        Ok(Value::Object(serde_json::Map::from_iter([
            ("revision".into(), Value::String(revision)),
            ("snapshot".into(), snapshot),
        ])))
    }

    fn save_receipt(
        &self,
        job_id: &str,
        asset_id: &str,
        resource_id: &str,
        content_blake3: &str,
    ) -> Result<(), ClientError> {
        let (Ok(asset), Ok(resource)) = (Uuid::parse_str(asset_id), Uuid::parse_str(resource_id))
        else {
            return Err(ClientError::InvalidContract(
                "receipt IDs must be UUIDs".into(),
            ));
        };
        let mut connection = self.lock_connection()?;
        let mut tx = connection.immediate_transaction()?;
        let prepared = prepared_manifest(&mut tx, job_id)?
            .ok_or_else(|| ClientError::InvalidContract("receipt has no prepared upload".into()))?;
        if prepared.request.content_blake3 != content_blake3 {
            return Err(ClientError::InvalidContract(
                "receipt hash does not match prepared content".into(),
            ));
        }
        let (server, account, device) = profile_binding(&mut tx)?.ok_or_else(|| {
            ClientError::InvalidContract("receipt requires a bound backup account".into())
        })?;
        let now = now_ms();
        let inserted = tx.execute(
            "INSERT INTO backup_receipts(job_id,asset_id,resource_id,content_blake3,confirmed_at_ms,server,account_id,device_id)
             VALUES (?1,?2,?3,?4,?5,?6,?7,?8) ON CONFLICT(job_id) DO NOTHING",
            params![job_id, asset_id, resource_id, content_blake3, now, server, account, device],
        )?;
        if inserted == 0 {
            let (saved_asset, saved_resource): (String, String) = tx.query_row(
                "SELECT asset_id,resource_id FROM backup_receipts WHERE job_id=?1 AND content_blake3=?2
                 AND server=?3 AND account_id=?4 AND device_id=?5",
                params![job_id, content_blake3, server, account, device],
                |row| Ok((row.get(0)?, row.get(1)?)),
            ).optional()?.ok_or_else(|| ClientError::InvalidContract("receipt conflicts with recorded upload".into()))?;
            if Uuid::parse_str(&saved_asset).ok() != Some(asset)
                || Uuid::parse_str(&saved_resource).ok() != Some(resource)
            {
                return Err(ClientError::InvalidContract(
                    "receipt conflicts with recorded upload".into(),
                ));
            }
        }
        record_completion(&mut tx, job_id, now)?;
        tx.commit()?;
        prepared.cleanup_staging();
        Ok(())
    }
}

#[cfg(test)]
#[path = "transfers/tests.rs"]
mod tests;
