use crate::{
    contract::validate_contract,
    database::connection::{params, OptionalExtension, Transaction},
    queue::{now_ms, prepared_manifest},
    Client, ClientError,
};
use serde::Deserialize;
use serde_json::{json, Value};
use url::Url;
use uuid::Uuid;

mod presentation;

const PROFILE_BINDING_QUERY: &str =
    "SELECT server,account_id,device_id FROM profile_binding WHERE singleton=1";

const BATCH_ACTIVE: &str = "SELECT EXISTS(SELECT 1 FROM backup_batches b
    WHERE b.id=?1 AND b.cancelled=0
      AND EXISTS(SELECT 1 FROM backup_batch_items i WHERE i.batch_id=b.id))";

macro_rules! has_upload_owner {
    () => {
        "(jobs.automatic=1 OR EXISTS(SELECT 1 FROM batch_jobs r
            JOIN backup_batches b ON b.id=r.batch_id WHERE r.job_id=jobs.id AND b.cancelled=0))"
    };
}

const UPLOAD_ACTIVE: &str = concat!("SELECT ", has_upload_owner!(), " FROM jobs WHERE id=?1");

// Retry deadlines gate preparation; delayed retries still require a future run.
const HAS_PENDING_UPLOAD: &str = concat!(
    "SELECT EXISTS(SELECT 1 FROM jobs WHERE state IN ('discovered','preparing','ready','retry_wait') AND ",
    has_upload_owner!(),
    ")"
);

type ProfileBinding = (String, String, String);

fn profile_binding(tx: &mut Transaction<'_>) -> Result<Option<ProfileBinding>, sqlx::Error> {
    tx.query_row(PROFILE_BINDING_QUERY, params![], |row| {
        Ok((row.get(0)?, row.get(1)?, row.get(2)?))
    })
    .optional()
}

fn update_incomplete_job(
    tx: &mut Transaction<'_>,
    sql: &'static str,
    job_id: &str,
) -> Result<Value, ClientError> {
    let changed = tx.execute(sql, params![job_id, now_ms()])?;
    if changed == 0
        && !tx.query_row(
            "SELECT EXISTS(SELECT 1 FROM jobs WHERE id=?1)",
            params![job_id],
            |row| row.get::<_, bool>(0),
        )?
    {
        return Err(ClientError::NotFound);
    }
    Ok(Value::Null)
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
    BatchActive {
        batch_id: String,
    },
    PresentationSnapshotIfChanged {
        known_revision: Option<String>,
        cursor: Option<String>,
    },
    NextPendingItem {},
    HasPendingUpload {},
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
    MarkUploading {
        job_id: String,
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
        if let TransferCommand::HasPendingUpload {} = request.command {
            let exists =
                self.lock_connection()?
                    .query_row(HAS_PENDING_UPLOAD, params![], |row| row.get::<_, bool>(0))?;
            return Ok(Value::Bool(exists));
        }
        if let TransferCommand::FailUpload {
            job_id,
            error,
            retryable,
            retry_after_ms,
        } = request.command
        {
            self.record_job_failure(&job_id, &error, retryable, retry_after_ms)?;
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
        if let TransferCommand::PresentationSnapshotIfChanged {
            known_revision,
            cursor,
        } = request.command
        {
            return self
                .presentation_snapshot_if_changed(known_revision.as_deref(), cursor.as_deref());
        }
        let mut connection = self.lock_connection()?;
        let mut tx = connection.transaction()?;
        let result = match request.command {
            TransferCommand::Gallery { .. } => unreachable!(),
            TransferCommand::HasPendingUpload {} => unreachable!(),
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
            TransferCommand::MarkUploading { job_id } => update_incomplete_job(
                &mut tx,
                "UPDATE jobs SET state='uploading',updated_at_ms=?2 WHERE id=?1 AND state!='complete'",
                &job_id,
            )?,
            TransferCommand::Supersede { job_id } => update_incomplete_job(
                &mut tx,
                "UPDATE jobs SET state='failed',error='upload_superseded',
                    next_retry_ms=0,updated_at_ms=?2 WHERE id=?1 AND state!='complete'",
                &job_id,
            )?,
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
                let active: bool = tx.query_row(UPLOAD_ACTIVE, params![job_id], |r| r.get(0))?;
                json!(active)
            }
        };
        tx.commit()?;
        Ok(result)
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
        tx.execute(
            "UPDATE jobs SET state='complete',error=NULL,updated_at_ms=?2 WHERE id=?1 AND state!='complete'",
            params![job_id, now],
        )?;
        tx.commit()?;
        prepared.cleanup_staging();
        Ok(())
    }
}

#[cfg(test)]
#[path = "transfers/tests.rs"]
mod tests;
