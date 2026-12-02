use crate::{
    database::connection::{
        params, signed_integer, Connection, OptionalExtension, Row, Transaction,
    },
    queue::has_upload_owner,
    Client, ClientError,
};
use ana_protocol::{AssetSummary, SyncPage, TimelinePage};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sqlx::{QueryBuilder, Sqlite};
use std::{collections::BTreeSet, sync::LazyLock};

mod index;

const MAX_LOOKUP_IDS: usize = 1000;
// Match the mobile catalog page size and bound transient bind arguments.
const WRITE_PAGE_ROWS: usize = 200;
const MAX_SOURCE_ID_BYTES: usize = 4096;
const SOURCE_IDS_PAGE_BYTES: usize = 8 * 1024 * 1024;
// Reserve room for the array and the native JSON envelope.
const MAX_SINGLE_SOURCE_ID_BYTES: usize = 16 * 1024 * 1024 - 192;
const GALLERY_STATE: &str = "SELECT sequence,snapshot_cursor,snapshot_complete FROM gallery_state";

#[derive(Debug, Deserialize)]
#[serde(tag = "op", rename_all = "snake_case", deny_unknown_fields)]
pub enum GalleryCommand {
    BeginCatalog {},
    FinishCatalog {},
    DeclareResources {
        source_id: String,
        modified_ms: i64,
        originals: u32,
    },
    Catalog {
        items: Vec<LocalAsset>,
    },
    LocalIndexPage {
        album: Option<String>,
        media_kind: Option<String>,
        unbacked: bool,
        source_ids: Option<Vec<String>>,
        revision: Option<String>,
        after: Option<i64>,
    },
    LocalItems {
        source_ids: Vec<String>,
    },
    LocalAvailableIds {
        source_ids: Option<Vec<String>>,
        after: Option<String>,
    },
    PatchCatalog {
        items: Vec<LocalAsset>,
        removed_source_ids: Vec<String>,
    },
    Exclude {
        source_id: String,
        excluded: bool,
    },
    IsExcluded {
        source_id: String,
    },
    State {},
    BeginSnapshot {
        sequence: i64,
    },
    SnapshotPage {
        cursor: Option<String>,
        items: Vec<AssetSummary>,
        next_cursor: Option<String>,
    },
    ApplySyncPage {
        expected_sequence: i64,
        page: SyncPage,
    },
    SavePage {
        query_key: String,
        cursor: Option<String>,
        next_cursor: Option<String>,
        items: Vec<AssetSummary>,
        expected_state: Option<ExpectedGalleryState>,
    },
    ReadPage {
        query_key: String,
        cursor: Option<String>,
    },
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct ExpectedGalleryState {
    state: Option<GalleryState>,
}

#[derive(Debug, Deserialize, Serialize, PartialEq, Eq)]
#[serde(deny_unknown_fields)]
struct GalleryState {
    sequence: i64,
    snapshot_cursor: Option<String>,
    snapshot_complete: bool,
}

impl GalleryState {
    fn from_row(row: &Row) -> Result<Self, sqlx::Error> {
        Ok(Self {
            sequence: row.get(0)?,
            snapshot_cursor: row.get(1)?,
            snapshot_complete: row.get(2)?,
        })
    }
}

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct LocalAsset {
    pub source_id: String,
    pub name: String,
    pub media_kind: String,
    pub album_id: String,
    pub created_ms: i64,
    pub modified_ms: i64,
    pub size: u64,
    pub descriptor: String,
}
fn save_assets(tx: &mut Transaction<'_>, items: &[AssetSummary]) -> Result<(), ClientError> {
    for chunk in items.chunks(WRITE_PAGE_ROWS) {
        let rows = chunk
            .iter()
            .map(|asset| Ok((asset.asset_id.to_string(), serde_json::to_string(asset)?)))
            .collect::<Result<Vec<_>, serde_json::Error>>()?;
        let mut query =
            QueryBuilder::<Sqlite>::new("INSERT INTO gallery_assets(asset_id,summary) ");
        query.push_values(rows, |mut values, (id, summary)| {
            values.push_bind(id).push_bind(summary);
        });
        // An identical cache save keeps active readers pinned.
        query.push(
            " ON CONFLICT(asset_id) DO UPDATE SET summary=excluded.summary
              WHERE gallery_assets.summary IS NOT excluded.summary",
        );
        tx.execute_query(query.build())?;
    }
    Ok(())
}

fn apply_sync_page(
    tx: &mut Transaction<'_>,
    expected_sequence: i64,
    page: SyncPage,
) -> Result<(), ClientError> {
    let (saved, complete): (i64, bool) = tx.query_row(
        "SELECT sequence,snapshot_complete FROM gallery_state",
        params![],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )?;
    if !complete || saved != expected_sequence || page.next_sequence < saved {
        return Err(ClientError::InvalidContract(
            "sync sequence conflict".into(),
        ));
    }
    let assets = page
        .assets
        .ok_or_else(|| ClientError::InvalidContract("sync page is missing assets".into()))?;
    let mut previous = saved;
    let mut expected_assets = BTreeSet::new();
    for event in &page.events {
        if event.sequence <= previous || event.sequence > page.next_sequence {
            return Err(ClientError::InvalidContract("unordered sync events".into()));
        }
        previous = event.sequence;
        if event.entity_kind == "asset" {
            expected_assets.insert(event.entity_id);
        }
    }
    if previous != page.next_sequence || (page.has_more && page.events.is_empty()) {
        return Err(ClientError::InvalidContract(
            "unapplied sequence cannot advance".into(),
        ));
    }
    // UUID byte order is the same as the canonical lowercase text order.
    let mut uuid_buffer = uuid::Uuid::encode_buffer();
    if assets.len() != expected_assets.len()
        || assets.keys().zip(expected_assets).any(|(key, id)| {
            let canonical: &str = id.as_hyphenated().encode_lower(&mut uuid_buffer);
            key.as_str() != canonical
        })
    {
        return Err(ClientError::InvalidContract(
            "sync assets do not match event IDs".into(),
        ));
    }
    let mut upserts = Vec::new();
    let mut deletions = Vec::new();
    for (id, summary) in assets {
        if let Some(summary) = summary {
            let canonical: &str = summary
                .asset_id
                .as_hyphenated()
                .encode_lower(&mut uuid_buffer);
            if id.as_str() != canonical {
                return Err(ClientError::InvalidContract("event asset mismatch".into()));
            }
            upserts.push(summary);
        } else {
            deletions.push(id);
        }
    }
    save_assets(tx, &upserts)?;
    if !deletions.is_empty() {
        tx.execute(
            "DELETE FROM gallery_assets WHERE asset_id IN (SELECT value FROM json_each(?1))",
            params![serde_json::to_string(&deletions)?],
        )?;
    }
    if page.next_sequence > saved {
        tx.execute(
            "UPDATE gallery_state SET sequence=?1",
            params![page.next_sequence],
        )?;
        // Query membership may have changed; visible pages are refreshed from the server.
        tx.execute("DELETE FROM gallery_pages", params![])?;
    }
    Ok(())
}

enum CatalogWrite {
    Visible = 1,
    Scan = 2,
}

fn save_local_assets(
    tx: &mut Transaction<'_>,
    items: &[LocalAsset],
    mode: CatalogWrite,
) -> Result<(), ClientError> {
    let sizes = items
        .iter()
        .map(|asset| signed_integer(asset.size))
        .collect::<Result<Vec<_>, _>>()?;
    let availability = mode as i32;
    // Full scans still stage each observed asset. Visible patches can be repeated
    // when the platform reports a change that does not affect the saved metadata.
    for (chunk, sizes) in items
        .chunks(WRITE_PAGE_ROWS)
        .zip(sizes.chunks(WRITE_PAGE_ROWS))
    {
        let mut query = QueryBuilder::<Sqlite>::new(
            "INSERT INTO local_catalog(source_id,name,media_kind,album_id,created_ms,modified_ms,size,descriptor,available) ",
        );
        query.push_values(chunk.iter().zip(sizes), |mut values, (asset, &size)| {
            values
                .push_bind(asset.source_id.as_str())
                .push_bind(asset.name.as_str())
                .push_bind(asset.media_kind.as_str())
                .push_bind(asset.album_id.as_str())
                .push_bind(asset.created_ms)
                .push_bind(asset.modified_ms)
                .push_bind(size)
                .push_bind(asset.descriptor.as_str())
                .push_bind(availability);
        });
        query.push(
            " ON CONFLICT(source_id) DO UPDATE SET name=excluded.name,media_kind=excluded.media_kind,
                    album_id=excluded.album_id,created_ms=excluded.created_ms,modified_ms=excluded.modified_ms,
                    size=excluded.size,descriptor=excluded.descriptor,
                    available=CASE WHEN excluded.available=2 AND local_catalog.available IN (1,3)
                        THEN 3 ELSE excluded.available END
                WHERE excluded.available=2 OR local_catalog.available<>excluded.available
                    OR (local_catalog.name,local_catalog.media_kind,local_catalog.album_id,
                        local_catalog.created_ms,local_catalog.modified_ms,local_catalog.size,local_catalog.descriptor)
                    IS NOT (excluded.name,excluded.media_kind,excluded.album_id,
                        excluded.created_ms,excluded.modified_ms,excluded.size,excluded.descriptor)",
        );
        tx.execute_query(query.build())?;
    }
    Ok(())
}

// The lightweight directory and visible-item details share the same backup filter.
// Keep correlated receipt checks out of an ordinary, unfiltered directory read.
struct LocalQuery {
    index_paging: index::Queries,
    items: String,
}
static LOCAL_QUERIES: LazyLock<LocalQuery> = LazyLock::new(LocalQuery::new);

impl LocalQuery {
    fn new() -> Self {
        let current_job = "j.source_asset_id=c.source_id AND j.modified_ms=c.modified_ms AND (c.size=0 OR CASE WHEN j.role='thumbnail' THEN CASE WHEN json_valid(j.metadata_json) THEN json_extract(j.metadata_json,'$.source_size')=c.size ELSE 0 END ELSE j.source_size=c.size END)";
        let active_job = has_upload_owner!("j");
        let active_item = format!(
            "SELECT 1 FROM batch_jobs bj JOIN backup_batches b ON b.id=bj.batch_id
             JOIN backup_batch_items bi ON bi.batch_id=bj.batch_id AND bi.id=bj.item_id
             JOIN jobs j ON j.id=bj.job_id WHERE {current_job} AND b.cancelled=0"
        );
        let complete_originals = format!(
            "SELECT COUNT(*) FROM jobs j JOIN backup_receipts r ON r.job_id=j.id
             WHERE {current_job} AND j.role!='thumbnail' AND j.state='complete'"
        );
        // Existing iOS receipts may contain the uppercase form of the cloud UUIDs.
        let missing_receipt_resource = format!(
            "EXISTS(SELECT 1 FROM jobs j JOIN backup_receipts r ON r.job_id=j.id
             WHERE {current_job} AND EXISTS(SELECT 1 FROM gallery_state WHERE snapshot_complete=1)
             AND NOT EXISTS(SELECT 1 FROM gallery_assets g,json_each(g.summary,'$.resources') gr
                 WHERE g.asset_id=lower(r.asset_id) AND json_extract(gr.value,'$.resource_id')=lower(r.resource_id)))"
        );
        // Resolve the current resource generation once for the visible details.
        // The directory filter below keeps its cheaper, short-circuiting path.
        let items = format!(
            r#"WITH progress AS MATERIALIZED (
                    SELECT c.rowid AS source_rowid,COUNT(receipt.job_id) AS originals_complete,
                        MAX(CASE WHEN j.state='uploading' THEN {active_job} ELSE 0 END) AS uploading,
                        MAX(CASE WHEN j.state IN ('failed','retry_wait') THEN {active_job} ELSE 0 END) AS failed,
                        MAX(CASE WHEN j.state IN ('discovered','preparing','ready') THEN {active_job} ELSE 0 END) AS queued
                    FROM local_catalog c
                    LEFT JOIN jobs j ON {current_job}
                    LEFT JOIN backup_receipts receipt
                        ON receipt.job_id=j.id AND j.role!='thumbnail' AND j.state='complete'
                    WHERE c.available IN (1,3) AND c.source_id IN (SELECT value FROM json_each(?1))
                    GROUP BY c.rowid
                )
                SELECT c.source_id,c.name,c.media_kind,c.album_id,c.created_ms,c.modified_ms,c.size,c.descriptor,
                    EXISTS(SELECT 1 FROM automatic_exclusions e WHERE e.source_id=c.source_id),
                    p.originals_complete,p.uploading,
                    p.failed OR EXISTS({active_item} AND bi.state='blocked'),
                    p.queued OR EXISTS({active_item} AND bi.state='pending'),
                    {missing_receipt_resource},
                    COALESCE(s.originals,0)
                FROM progress p JOIN local_catalog c ON c.rowid=p.source_rowid
                LEFT JOIN source_resource_sets s ON s.source_id=c.source_id AND s.modified_ms=c.modified_ms
                ORDER BY c.created_ms DESC,c.source_id"#
        );
        let filter = format!(
            r#"c.available IN (1,3) AND (?1 IS NULL OR c.album_id=?1) AND (?2 IS NULL OR c.media_kind=?2)
                    AND (NOT ?3 OR EXISTS({active_item} AND bi.state IN ('pending','blocked'))
                        OR NOT EXISTS(SELECT 1 FROM source_resource_sets s
                            WHERE s.source_id=c.source_id AND s.modified_ms=c.modified_ms
                            AND s.originals=({complete_originals})
                            AND NOT EXISTS(SELECT 1 FROM jobs j WHERE {current_job} AND j.state!='complete' AND {active_job}))
                        OR {missing_receipt_resource})"#
        );
        Self {
            index_paging: index::Queries::new(&filter),
            items,
        }
    }
}
fn local_row(r: &Row) -> Result<Value, sqlx::Error> {
    let originals: u64 = r.get(9)?;
    let uploading: bool = r.get(10)?;
    let failed: bool = r.get(11)?;
    let queued: bool = r.get(12)?;
    let unknown: bool = r.get(13)?;
    let expected: u64 = r.get(14)?;
    let all_originals = expected > 0 && originals >= expected;
    let state = if unknown {
        "unknown"
    } else if uploading {
        "uploading"
    } else if all_originals && failed {
        "original_complete"
    } else if failed {
        "failed"
    } else if queued {
        "queued"
    } else if all_originals {
        "complete"
    } else {
        "unknown"
    };
    Ok(
        json!({"source_id":r.get::<_,String>(0)?,"name":r.get::<_,String>(1)?,"media_kind":r.get::<_,String>(2)?,"album_id":r.get::<_,String>(3)?,"created_ms":r.get::<_,i64>(4)?,"modified_ms":r.get::<_,i64>(5)?,"size":r.get::<_,u64>(6)?,"descriptor":r.get::<_,String>(7)?,"excluded":r.get::<_,bool>(8)?,"backup_state":state}),
    )
}

fn validate_source_lookup(ids: &[String]) -> Result<(), ClientError> {
    if ids.len() > MAX_LOOKUP_IDS {
        return Err(ClientError::InvalidContract(
            "local source batch exceeds 1000".into(),
        ));
    }
    if ids.iter().any(|id| {
        id.is_empty() || id.len() > MAX_SOURCE_ID_BYTES || id.chars().any(char::is_control)
    }) {
        return Err(ClientError::InvalidContract(
            "local source ID is invalid".into(),
        ));
    }
    Ok(())
}

const AVAILABLE_ID_MEMBERSHIP: &str = "SELECT source_id FROM local_catalog
    WHERE available IN (1,3) AND source_id IN (SELECT value FROM json_each(?1))";
const AVAILABLE_ID_START: &str = "SELECT source_id FROM local_catalog
    WHERE available IN (1,3) ORDER BY source_id LIMIT ?1";
const AVAILABLE_ID_AFTER: &str = "SELECT source_id FROM local_catalog
    WHERE available IN (1,3) AND source_id>?1 ORDER BY source_id LIMIT ?2";

fn local_available_ids(
    connection: &mut Connection,
    source_ids: Option<Vec<String>>,
    after: Option<String>,
) -> Result<Value, ClientError> {
    if let Some(source_ids) = source_ids {
        if after.is_some() {
            return Err(ClientError::InvalidContract(
                "local source IDs and page cursor are mutually exclusive".into(),
            ));
        }
        validate_source_lookup(&source_ids)?;
        let mut query = connection.prepare(AVAILABLE_ID_MEMBERSHIP)?;
        let ids = query
            .query_map(params![serde_json::to_string(&source_ids)?], |row| {
                Ok(Value::String(row.get(0)?))
            })?
            .collect::<Result<Vec<_>, _>>()?;
        return Ok(Value::Array(ids));
    }

    let (sql, params) = match after {
        Some(after) => (AVAILABLE_ID_AFTER, params![after, MAX_LOOKUP_IDS]),
        None => (AVAILABLE_ID_START, params![MAX_LOOKUP_IDS]),
    };
    let mut query = connection.prepare(sql)?;
    let mut ids = Vec::new();
    let mut remaining = SOURCE_IDS_PAGE_BYTES;
    for result in query.query_map(params, |row| row.get::<_, String>(0))? {
        let id = result?;
        // Count the quotes and separator without allocating a second copy of
        // each ordinary MediaStore ID. Older catalogs may have other strings.
        let bytes = if id.bytes().all(|b| b >= b' ' && b != b'"' && b != b'\\') {
            id.len() + 3
        } else {
            serde_json::to_string(&id)?.len() + 1
        };
        if let Some(left) = remaining.checked_sub(bytes) {
            remaining = left;
            ids.push(Value::String(id));
        } else {
            // Return a short page before an exceptionally long ID. When it
            // starts the next page, a single ID can use the larger ABI budget.
            if ids.is_empty() {
                if bytes > MAX_SINGLE_SOURCE_ID_BYTES {
                    return Err(ClientError::InvalidContract(
                        "local source ID exceeds the native response budget".into(),
                    ));
                }
                ids.push(Value::String(id));
            }
            break;
        }
    }
    Ok(Value::Array(ids))
}

impl Client {
    pub(super) fn gallery(&self, command: GalleryCommand) -> Result<Value, ClientError> {
        let mut connection = self.lock_connection()?;
        // These reads each get a consistent SQLite statement snapshot without
        // a separate transaction. Cached page reads use two statements below.
        let command = match command {
            GalleryCommand::LocalIndexPage {
                album,
                media_kind,
                unbacked,
                source_ids,
                revision,
                after,
            } => {
                return index::page(
                    self,
                    &mut connection,
                    &LOCAL_QUERIES.index_paging,
                    index::Request {
                        album: album.as_deref(),
                        media_kind: media_kind.as_deref(),
                        unbacked,
                        source_ids: source_ids.as_deref(),
                        revision: revision.as_deref(),
                        after,
                    },
                );
            }
            GalleryCommand::LocalAvailableIds { source_ids, after } => {
                return local_available_ids(&mut connection, source_ids, after);
            }
            GalleryCommand::LocalItems { source_ids } => {
                if source_ids.len() > MAX_LOOKUP_IDS {
                    return Err(ClientError::InvalidContract(
                        "visible item batch exceeds 1000".into(),
                    ));
                }
                let mut q =
                    connection.prepare(sqlx::AssertSqlSafe(LOCAL_QUERIES.items.as_str()))?;
                let rows = q
                    .query_map(params![serde_json::to_string(&source_ids)?], local_row)?
                    .collect::<Result<Vec<_>, _>>()?;
                return Ok(Value::Array(rows));
            }
            GalleryCommand::IsExcluded { source_id } => {
                let excluded = connection.query_row(
                    "SELECT EXISTS(SELECT 1 FROM automatic_exclusions WHERE source_id=?1)",
                    params![source_id],
                    |row| row.get::<_, bool>(0),
                )?;
                return Ok(Value::Bool(excluded));
            }
            GalleryCommand::State {} => {
                let state = connection
                    .query_row(GALLERY_STATE, params![], GalleryState::from_row)
                    .optional()?;
                return Ok(serde_json::to_value(state)?);
            }
            command => command,
        };
        let mut tx = connection.transaction()?;
        let value = match command {
            GalleryCommand::LocalIndexPage { .. }
            | GalleryCommand::LocalItems { .. }
            | GalleryCommand::LocalAvailableIds { .. }
            | GalleryCommand::IsExcluded { .. }
            | GalleryCommand::State {} => {
                unreachable!("single-statement gallery reads return above")
            }
            GalleryCommand::DeclareResources {
                source_id,
                modified_ms,
                originals,
            } => {
                if originals == 0 {
                    return Err(ClientError::InvalidContract("empty resource set".into()));
                }
                tx.execute(
                    "INSERT INTO source_resource_sets(source_id,modified_ms,originals) VALUES (?1,?2,?3)
                     ON CONFLICT(source_id,modified_ms) DO UPDATE SET originals=excluded.originals
                     WHERE source_resource_sets.originals<>excluded.originals",
                    params![source_id,modified_ms,originals],
                )?;
                Value::Null
            }
            GalleryCommand::BeginCatalog {} => {
                // A prior scan may have stopped between pages. Keep its previously
                // committed rows visible and discard only its staged additions.
                tx.execute(
                    "UPDATE local_catalog SET available=CASE available WHEN 2 THEN 0 ELSE 1 END
                     WHERE available IN (2,3)",
                    params![],
                )?;
                Value::Null
            }
            GalleryCommand::FinishCatalog {} => {
                tx.execute("UPDATE local_catalog SET available=CASE WHEN available=1 THEN 0 ELSE 1 END WHERE available IN (1,2,3)",params![])?;
                Value::Null
            }
            GalleryCommand::Catalog { items } => {
                if items.len() > 1000 {
                    return Err(ClientError::InvalidContract(
                        "catalog page exceeds 1000".into(),
                    ));
                }
                save_local_assets(&mut tx, &items, CatalogWrite::Scan)?;
                Value::Null
            }
            GalleryCommand::PatchCatalog {
                items,
                removed_source_ids,
            } => {
                if items.len() + removed_source_ids.len() > 1000 {
                    return Err(ClientError::InvalidContract(
                        "catalog change batch exceeds 1000".into(),
                    ));
                }
                let removed: std::collections::HashSet<_> = removed_source_ids.iter().collect();
                if items.iter().any(|a| removed.contains(&a.source_id)) {
                    return Err(ClientError::InvalidContract(
                        "catalog change adds and removes the same source".into(),
                    ));
                }
                // Availability changes retain backup jobs, receipts and exclusions.
                save_local_assets(&mut tx, &items, CatalogWrite::Visible)?;
                if !removed_source_ids.is_empty() {
                    tx.execute("UPDATE local_catalog SET available=0 WHERE available<>0 AND source_id IN (SELECT value FROM json_each(?1))",
                        params![serde_json::to_string(&removed_source_ids)?])?;
                }
                Value::Null
            }
            GalleryCommand::Exclude {
                source_id,
                excluded,
            } => {
                if excluded {
                    tx.execute(
                        "INSERT OR IGNORE INTO automatic_exclusions(source_id) VALUES (?1)",
                        params![source_id],
                    )?;
                    tx.execute("UPDATE jobs SET automatic=0 WHERE source_asset_id=?1 AND state!='complete'",params![source_id])?;
                } else {
                    tx.execute(
                        "DELETE FROM automatic_exclusions WHERE source_id=?1",
                        params![source_id],
                    )?;
                }
                Value::Null
            }
            GalleryCommand::BeginSnapshot { sequence } => {
                if sequence < 0 {
                    return Err(ClientError::InvalidContract(
                        "negative sync sequence".into(),
                    ));
                }
                tx.execute("DELETE FROM gallery_assets", params![])?;
                tx.execute("DELETE FROM gallery_pages", params![])?;
                tx.execute("INSERT INTO gallery_state(singleton,sequence,snapshot_cursor,snapshot_complete) VALUES (1,?1,NULL,0) ON CONFLICT(singleton) DO UPDATE SET sequence=excluded.sequence,snapshot_cursor=NULL,snapshot_complete=0",params![sequence])?;
                Value::Null
            }
            GalleryCommand::SnapshotPage {
                cursor,
                items,
                next_cursor,
            } => {
                let (saved, complete): (Option<String>, bool) = tx.query_row(
                    "SELECT snapshot_cursor,snapshot_complete FROM gallery_state",
                    params![],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )?;
                if complete || saved != cursor || next_cursor.is_some() && next_cursor == cursor {
                    return Err(ClientError::InvalidContract(
                        "snapshot cursor conflict".into(),
                    ));
                }
                save_assets(&mut tx, &items)?;
                tx.execute(
                    "UPDATE gallery_state SET snapshot_cursor=?1,snapshot_complete=?2",
                    params![next_cursor, next_cursor.is_none()],
                )?;
                Value::Null
            }
            GalleryCommand::ApplySyncPage {
                expected_sequence,
                page,
            } => {
                apply_sync_page(&mut tx, expected_sequence, page)?;
                Value::Null
            }
            GalleryCommand::SavePage {
                query_key,
                cursor,
                next_cursor,
                items,
                expected_state,
            } => {
                if let Some(expected) = expected_state {
                    let current = tx
                        .query_row(GALLERY_STATE, params![], GalleryState::from_row)
                        .optional()?;
                    if current != expected.state {
                        // A timeline response can arrive after a newer snapshot or sync page.
                        tx.commit()?;
                        return Ok(Value::Null);
                    }
                }
                save_assets(&mut tx, &items)?;
                let ids = items
                    .iter()
                    .map(|a| a.asset_id.hyphenated())
                    .collect::<Vec<_>>();
                tx.execute(
                    "INSERT INTO gallery_pages(query_key,cursor,next_cursor,asset_ids) VALUES (?1,?2,?3,?4)
                     ON CONFLICT(query_key,cursor) DO UPDATE SET next_cursor=excluded.next_cursor,asset_ids=excluded.asset_ids
                     WHERE gallery_pages.next_cursor IS NOT excluded.next_cursor
                        OR gallery_pages.asset_ids IS NOT excluded.asset_ids",
                    params![query_key,cursor.unwrap_or_default(),next_cursor,serde_json::to_string(&ids)?],
                )?;
                Value::Null
            }
            GalleryCommand::ReadPage { query_key, cursor } => {
                let page:Option<(Option<String>,String)>=tx.query_row("SELECT next_cursor,asset_ids FROM gallery_pages WHERE query_key=?1 AND cursor=?2",params![query_key,cursor.unwrap_or_default()],|r|Ok((r.get(0)?,r.get(1)?))).optional()?;
                if let Some((next, ids)) = page {
                    // Reject malformed cached page order just as before. Join the ordered JSON
                    // array in SQLite so each existing asset requires no separate worker request.
                    serde_json::from_str::<Vec<String>>(&ids)?;
                    let mut query = tx.prepare(
                        "SELECT asset.summary FROM json_each(?1) AS item
                         JOIN gallery_assets AS asset ON asset.asset_id = item.value ORDER BY item.key",
                    )?;
                    // Validate saved resources with the same DTO used for incoming pages.
                    let items = query
                        .query_map(params![ids], |row| row.get::<_, String>(0))?
                        .map(|summary| serde_json::from_str(&summary?).map_err(ClientError::from))
                        .collect::<Result<_, ClientError>>()?;
                    serde_json::to_value(TimelinePage {
                        items,
                        next_cursor: next,
                    })?
                } else {
                    Value::Null
                }
            }
        };
        tx.commit()?;
        Ok(value)
    }
}

#[cfg(test)]
#[path = "gallery/tests.rs"]
mod tests;
