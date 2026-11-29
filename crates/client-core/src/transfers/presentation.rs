//! Revision-fenced, bounded reads for the mobile transfer list.

use crate::{
    database::connection::{params, Connection, Parameters, Row, Transaction},
    Client, ClientError,
};
use base64::{engine::general_purpose::STANDARD, Engine as _};
use serde::{Deserialize, Serialize};
use serde_json::{json, Map, Value};
use std::io::{self, Write as _};

macro_rules! recent_batch_order {
    () => {
        " ORDER BY b.created_at_ms DESC,b.rowid DESC LIMIT 1000"
    };
}

const BATCH_SUMMARIES: &str = concat!(
    "SELECT b.id, b.created_at_ms, b.cancelled,
    (SELECT COUNT(*) FROM backup_batch_items i WHERE i.batch_id=b.id),
    (SELECT COUNT(*) FROM backup_batch_items i WHERE i.batch_id=b.id AND i.state='queued'
        AND EXISTS(SELECT 1 FROM batch_jobs r WHERE r.batch_id=i.batch_id AND r.item_id=i.id)
        AND NOT EXISTS(SELECT 1 FROM batch_jobs r JOIN jobs j ON j.id=r.job_id WHERE r.batch_id=i.batch_id AND r.item_id=i.id AND j.state!='complete'))
    FROM backup_batches b",
    recent_batch_order!()
);

macro_rules! batch_item_projection {
    () => {
        "i.batch_id, i.id, i.source, i.state, i.error,
        (SELECT COUNT(*) FROM batch_jobs r WHERE r.batch_id=i.batch_id AND r.item_id=i.id),
        (SELECT COUNT(*) FROM batch_jobs r JOIN jobs j ON j.id=r.job_id WHERE r.batch_id=i.batch_id AND r.item_id=i.id AND j.state='complete'),
        (SELECT COUNT(*) FROM batch_jobs r JOIN jobs j ON j.id=r.job_id WHERE r.batch_id=i.batch_id AND r.item_id=i.id AND j.role!='thumbnail' AND j.state='complete'),
        (SELECT j.error FROM batch_jobs r JOIN jobs j ON j.id=r.job_id WHERE r.batch_id=i.batch_id AND r.item_id=i.id AND j.error IS NOT NULL LIMIT 1),
        COALESCE((SELECT MAX(s.originals) FROM batch_jobs r JOIN jobs j ON j.id=r.job_id JOIN source_resource_sets s ON s.source_id=j.source_asset_id AND s.modified_ms=j.modified_ms WHERE r.batch_id=i.batch_id AND r.item_id=i.id),0)"
    };
}

const BATCH_ITEMS: &str = concat!(
    "SELECT ",
    batch_item_projection!(),
    " FROM backup_batch_items i JOIN backup_batches b ON b.id=i.batch_id
      WHERE i.batch_id=?1 AND b.cancelled=0 ORDER BY i.rowid"
);

// Seek in insertion order and apply the same latest-batch selection as summaries.
const ITEM_PAGE: &str = concat!(
    "WITH selected AS MATERIALIZED (SELECT b.id,b.cancelled FROM backup_batches b",
    recent_batch_order!(),
    ") SELECT ",
    batch_item_projection!(),
    ",i.rowid FROM backup_batch_items i NOT INDEXED WHERE i.rowid>?1
        AND i.batch_id IN (SELECT id FROM selected WHERE cancelled=0)
      ORDER BY i.rowid LIMIT ?2"
);

macro_rules! automatic_projection {
    () => {
        "j.source_asset_id,j.modified_ms,
        COALESCE(MAX(CASE WHEN j.role!='thumbnail' THEN j.filename END),MAX(j.filename)),
        COUNT(*),SUM(j.state='complete'),MAX(j.error),
        COALESCE((SELECT s.originals FROM source_resource_sets s
            WHERE s.source_id=j.source_asset_id AND s.modified_ms=j.modified_ms),0)"
    };
}

macro_rules! not_in_manual_batch {
    () => {
        "NOT EXISTS(SELECT 1 FROM jobs linked JOIN batch_jobs r ON r.job_id=linked.id
            JOIN backup_batches b ON b.id=r.batch_id
            WHERE linked.source_asset_id=j.source_asset_id AND linked.modified_ms=j.modified_ms AND b.cancelled=0)"
    };
}

const AUTOMATIC_UPLOADS: &str = concat!(
    "SELECT ",
    automatic_projection!(),
    " FROM jobs j WHERE j.automatic=1 AND ",
    not_in_manual_batch!(),
    " GROUP BY j.source_asset_id,j.modified_ms ORDER BY MIN(j.rowid)"
);

// The first automatic job identifies a group in the original FIFO order.
// Select the groups by rowid before joining all their resources for aggregation.
const AUTOMATIC_PAGE: &str = concat!(
    "WITH candidates AS MATERIALIZED (
        SELECT j.rowid FROM jobs j
        WHERE j.rowid>?1 AND j.automatic=1
          AND NOT EXISTS(SELECT 1 FROM jobs prior
            WHERE prior.source_asset_id=j.source_asset_id AND prior.modified_ms=j.modified_ms
              AND prior.automatic=1 AND prior.rowid<j.rowid)
          AND ",
    not_in_manual_batch!(),
    " ORDER BY j.rowid LIMIT ?2
    ) SELECT ",
    automatic_projection!(),
    ",candidates.rowid FROM candidates JOIN jobs seed ON seed.rowid=candidates.rowid
        JOIN jobs j ON j.source_asset_id=seed.source_asset_id AND j.modified_ms=seed.modified_ms
        AND j.automatic=1
      GROUP BY candidates.rowid ORDER BY candidates.rowid"
);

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

fn read_rows(
    tx: &mut Transaction<'_>,
    sql: &'static str,
    args: impl Parameters,
    map: impl FnMut(&Row) -> Result<Value, sqlx::Error>,
) -> Result<Vec<Value>, ClientError> {
    Ok(tx
        .prepare(sql)?
        .query_map(args, map)?
        .collect::<Result<_, _>>()?)
}

pub(super) fn batches(tx: &mut Transaction<'_>) -> Result<Value, ClientError> {
    Ok(Value::Array(read_rows(
        tx,
        BATCH_SUMMARIES,
        params![],
        batch_summary,
    )?))
}

pub(super) fn items(tx: &mut Transaction<'_>, batch_id: &str) -> Result<Value, ClientError> {
    Ok(Value::Array(read_rows(
        tx,
        BATCH_ITEMS,
        params![batch_id],
        batch_item,
    )?))
}

pub(super) fn automatic_uploads(tx: &mut Transaction<'_>) -> Result<Value, ClientError> {
    Ok(Value::Array(read_rows(
        tx,
        AUTOMATIC_UPLOADS,
        params![],
        automatic_upload,
    )?))
}

const MAX_PAGE_ROWS: usize = 16_000;
const MAX_PAGE_BYTES: usize = 8 * 1024 * 1024;
// Base64 of a 4 MiB fragment and up to 8 MiB of first-page summaries fit
// within the native 16 MiB JSON envelope, including metadata and punctuation.
const FRAGMENT_BYTES: usize = 4 * 1024 * 1024;
const MAX_CURSOR_BYTES: usize = 256;

struct PageBudget {
    rows: usize,
    bytes: usize,
}

impl PageBudget {
    fn take_bytes(&mut self, row: &Value) -> bool {
        let mut remaining = RemainingBytes(self.bytes);
        if serde_json::to_writer(&mut remaining, row).is_err() || remaining.write_all(b",").is_err()
        {
            return false;
        }
        self.bytes = remaining.0;
        true
    }
}

struct RemainingBytes(usize);
impl io::Write for RemainingBytes {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        self.0 = self
            .0
            .checked_sub(bytes.len())
            .ok_or(io::ErrorKind::WriteZero)?;
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

#[derive(Clone, Copy, Deserialize, Eq, PartialEq, Serialize)]
#[serde(rename_all = "snake_case")]
enum Section {
    Items,
    AutomaticUploads,
}

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Position {
    section: Section,
    after: i64,
    fragment_offset: Option<usize>,
}

impl Position {
    fn start(section: Section) -> Self {
        Self {
            section,
            after: 0,
            fragment_offset: None,
        }
    }
}

#[derive(Deserialize, Serialize)]
#[serde(deny_unknown_fields)]
struct Cursor {
    revision: String,
    position: Position,
}

fn invalid_cursor() -> ClientError {
    ClientError::InvalidContract("invalid presentation cursor".into())
}

impl Cursor {
    fn parse(value: &str) -> Result<Self, ClientError> {
        if value.len() > MAX_CURSOR_BYTES {
            return Err(invalid_cursor());
        }
        let cursor: Self = serde_json::from_str(value).map_err(|_| invalid_cursor())?;
        if cursor.position.after < 0
            || cursor
                .position
                .fragment_offset
                .is_some_and(|offset| offset == 0 || !offset.is_multiple_of(FRAGMENT_BYTES))
        {
            return Err(invalid_cursor());
        }
        Ok(cursor)
    }
}

struct FragmentBytes {
    skip: usize,
    data: Vec<u8>,
    more: bool,
}

impl io::Write for FragmentBytes {
    fn write(&mut self, bytes: &[u8]) -> io::Result<usize> {
        let skip = self.skip.min(bytes.len());
        self.skip -= skip;
        let available = &bytes[skip..];
        let take = available.len().min(FRAGMENT_BYTES - self.data.len());
        self.data.extend_from_slice(&available[..take]);
        if take < available.len() {
            self.more = true;
            return Err(io::ErrorKind::WriteZero.into());
        }
        Ok(bytes.len())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn fragment(row: &Value, rowid: i64, position: Position) -> Result<(Value, Position), ClientError> {
    let offset = position.fragment_offset.unwrap_or(0);
    let mut bytes = FragmentBytes {
        skip: offset,
        data: Vec::new(),
        more: false,
    };
    let result = serde_json::to_writer(&mut bytes, row);
    if !bytes.more {
        result?;
    }
    if bytes.data.is_empty() {
        return Err(invalid_cursor());
    }
    let next = if bytes.more {
        Position {
            fragment_offset: Some(
                offset
                    .checked_add(bytes.data.len())
                    .ok_or_else(invalid_cursor)?,
            ),
            ..position
        }
    } else {
        Position {
            after: rowid,
            fragment_offset: None,
            ..position
        }
    };
    let fragment = Value::Object(Map::from_iter([
        ("section".into(), json!(position.section)),
        ("data".into(), Value::String(STANDARD.encode(bytes.data))),
        ("last".into(), Value::Bool(!bytes.more)),
    ]));
    Ok((fragment, next))
}

#[derive(Default)]
struct Page {
    batches: Vec<Value>,
    items: Vec<Value>,
    automatic_uploads: Vec<Value>,
    fragment: Option<Value>,
}

type PageRow = (i64, Value);
type PageDecoder = fn(&Row) -> Result<PageRow, sqlx::Error>;

fn manual_row(row: &Row) -> Result<PageRow, sqlx::Error> {
    let mut item = batch_item(row)?;
    item["batch_id"] = Value::String(row.get(0)?);
    Ok((row.get(10)?, item))
}

fn automatic_row(row: &Row) -> Result<PageRow, sqlx::Error> {
    Ok((row.get(7)?, automatic_upload(row)?))
}

impl Page {
    fn read_section(
        &mut self,
        tx: &mut Transaction<'_>,
        mut position: Position,
        budget: &mut PageBudget,
    ) -> Result<Option<Position>, ClientError> {
        let (query, decode): (&str, PageDecoder) = match position.section {
            Section::Items => (ITEM_PAGE, manual_row),
            Section::AutomaticUploads => (AUTOMATIC_PAGE, automatic_row),
        };
        let limit = if position.fragment_offset.is_some() {
            1
        } else {
            budget.rows + 1
        };
        let mut statement = tx.prepare(query)?;
        for result in statement.query_map(params![position.after, limit], decode)? {
            let (rowid, row) = result?;
            if position.fragment_offset.is_some() || budget.rows == 0 || !budget.take_bytes(&row) {
                // Finish any normal rows before sending a fragment for the next one.
                if self.items.is_empty() && self.automatic_uploads.is_empty() {
                    let (piece, next) = fragment(&row, rowid, position)?;
                    self.fragment = Some(piece);
                    return Ok(Some(next));
                }
                return Ok(Some(position));
            }
            match position.section {
                Section::Items => self.items.push(row),
                Section::AutomaticUploads => self.automatic_uploads.push(row),
            }
            budget.rows -= 1;
            position.after = rowid;
        }
        if position.fragment_offset.is_some() {
            return Err(invalid_cursor());
        }
        Ok(None)
    }

    fn read(
        tx: &mut Transaction<'_>,
        position: Option<Position>,
        mut budget: PageBudget,
    ) -> Result<(Self, Option<Position>), ClientError> {
        let mut page = Self::default();
        if position.is_none() {
            page.batches = read_rows(tx, BATCH_SUMMARIES, params![], batch_summary)?;
            page.batches.reverse();
            for summary in &page.batches {
                if !budget.take_bytes(summary) {
                    return Err(ClientError::InvalidContract(
                        "presentation batch summaries exceed budget".into(),
                    ));
                }
            }
        }
        let mut position = position.unwrap_or_else(|| Position::start(Section::Items));
        if position.section == Section::Items {
            if let Some(next) = page.read_section(tx, position, &mut budget)? {
                return Ok((page, Some(next)));
            }
            position = Position::start(Section::AutomaticUploads);
        }
        let next = page.read_section(tx, position, &mut budget)?;
        Ok((page, next))
    }

    fn response(self, revision: String, next: Option<Position>) -> Result<Value, ClientError> {
        let next = next
            .map(|position| {
                serde_json::to_string(&Cursor {
                    revision: revision.clone(),
                    position,
                })
            })
            .transpose()?;
        let mut response = Map::from_iter([
            ("revision".into(), Value::String(revision)),
            (
                "snapshot".into(),
                Value::Object(Map::from_iter([
                    ("batches".into(), Value::Array(self.batches)),
                    ("items".into(), Value::Array(self.items)),
                    (
                        "automatic_uploads".into(),
                        Value::Array(self.automatic_uploads),
                    ),
                ])),
            ),
        ]);
        if let Some(next) = next {
            response.insert("next_cursor".into(), Value::String(next));
        }
        if let Some(fragment) = self.fragment {
            response.insert("fragment".into(), fragment);
        }
        Ok(Value::Object(response))
    }
}

impl Client {
    pub(super) fn presentation_snapshot_if_changed(
        &self,
        known_revision: Option<&str>,
        cursor: Option<&str>,
    ) -> Result<Value, ClientError> {
        if known_revision.is_some() && cursor.is_some() {
            return Err(invalid_cursor());
        }
        let cursor = cursor.map(Cursor::parse).transpose()?;
        let mut connection = self.lock_connection()?;
        let revision = self.presentation_revision(&mut connection)?;
        if cursor
            .as_ref()
            .is_some_and(|cursor| cursor.revision != revision)
        {
            return Ok(json!({ "revision": revision, "stale": true }));
        }
        if known_revision == Some(revision.as_str()) {
            return Ok(json!({ "revision": revision }));
        }

        let mut tx = connection.transaction()?;
        let (page, next) = Page::read(
            &mut tx,
            cursor.map(|cursor| cursor.position),
            PageBudget {
                rows: MAX_PAGE_ROWS,
                bytes: MAX_PAGE_BYTES,
            },
        )?;
        tx.commit()?;

        // A commit on another connection can land between the first probe
        // and the SQL snapshot. Do not stitch that page onto the old revision.
        let current = self.presentation_revision(&mut connection)?;
        if revision != current {
            return Ok(json!({ "revision": current, "stale": true }));
        }
        page.response(revision, next)
    }

    fn presentation_revision(&self, connection: &mut Connection) -> Result<String, ClientError> {
        let (changes, data_version): (i64, i64) = connection.query_row(
            "SELECT total_changes(), data_version FROM pragma_data_version",
            params![],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )?;
        Ok(format!(
            "{}:{changes}:{data_version}",
            self.presentation_epoch
        ))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn page_queries_seek_by_rowid_before_projecting_rows() {
        let root = tempfile::tempdir().unwrap();
        let client = Client::open(
            root.path().join("client.sqlite"),
            crate::transfers::tests::config(),
        )
        .unwrap();
        let mut connection = client.lock_connection().unwrap();
        for (query, table) in [(ITEM_PAGE, "i"), (AUTOMATIC_PAGE, "j")] {
            let explain = format!("EXPLAIN QUERY PLAN {query}");
            let plan = connection
                .prepare(sqlx::AssertSqlSafe(explain.as_str()))
                .unwrap()
                .query_map(params![42_i64, 3_i64], |row| row.get::<_, String>(3))
                .unwrap()
                .collect::<Result<Vec<_>, _>>()
                .unwrap();
            assert!(
                plan.iter().any(|step| step.contains(&format!(
                    "SEARCH {table} USING INTEGER PRIMARY KEY (rowid>?)"
                ))),
                "{plan:?}"
            );
        }
    }
}
