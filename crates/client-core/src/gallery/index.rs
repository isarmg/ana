//! Bounded reads of the lightweight display directory in SQLite primary-key order.

use super::validate_source_lookup;
use crate::{
    contract::JsonRowBudget,
    database::connection::{params, BindArguments, Connection, Row},
    Client, ClientError,
};
use serde_json::{json, Map, Value};

const FIELDS: &str = "c.source_id,c.name,c.media_kind,c.created_ms,c.modified_ms";
const SELECTED: &str = "AND c.source_id IN (SELECT value FROM json_each(?4))";

const MAX_PAGE_ROWS: usize = 16_000;
// Allow space for the native envelope, first-page revision, and optional cursor.
const MAX_PAGE_BYTES: usize = 8 * 1024 * 1024 - 256;
// An accepted catalog write already has more envelope and metadata bytes than
// a pinned singleton response. 192 bytes covers that response's framing.
const MAX_SINGLE_ROW_BYTES: usize = 16 * 1024 * 1024 - 192;
const MAX_REVISION_BYTES: usize = 128;

fn row(row: &Row) -> Result<Value, sqlx::Error> {
    let mut fields = Map::new();
    fields.insert("source_id".into(), Value::String(row.get(0)?));
    fields.insert("name".into(), Value::String(row.get(1)?));
    fields.insert("media_kind".into(), Value::String(row.get(2)?));
    fields.insert("created_ms".into(), Value::from(row.get::<_, i64>(3)?));
    fields.insert("modified_ms".into(), Value::from(row.get::<_, i64>(4)?));
    Ok(Value::Object(fields))
}

pub(super) struct Queries {
    all: String,
    pub(super) all_after: String,
    pub(super) selected: String,
    selected_after: String,
}

impl Queries {
    pub(super) fn new(filter: &str) -> Self {
        let ordered = "ORDER BY c.source_id";
        let select = format!("SELECT {FIELDS},c.rowid FROM local_catalog c WHERE {filter}");
        let after = |param| {
            format!("AND c.source_id>(SELECT source_id FROM local_catalog WHERE rowid=?{param})")
        };
        Self {
            all: format!("{select} {ordered} LIMIT ?4"),
            all_after: format!("{select} {} {ordered} LIMIT ?5", after(4)),
            selected: format!("{select} {SELECTED} {ordered} LIMIT ?5"),
            selected_after: format!("{select} {SELECTED} {} {ordered} LIMIT ?6", after(5)),
        }
    }

    fn get(&self, request: &Request<'_>) -> Result<(&str, BindArguments), ClientError> {
        let Request {
            album,
            media_kind,
            unbacked,
            source_ids,
            after,
            ..
        } = request;
        let limit = MAX_PAGE_ROWS + 1;
        Ok(match (source_ids, after) {
            (Some(ids), after) => {
                validate_source_lookup(ids)?;
                let ids = serde_json::to_string(ids)?;
                if let Some(after) = after {
                    (
                        &self.selected_after,
                        params![album, media_kind, unbacked, ids, after, limit],
                    )
                } else {
                    (
                        &self.selected,
                        params![album, media_kind, unbacked, ids, limit],
                    )
                }
            }
            (None, Some(after)) => (
                &self.all_after,
                params![album, media_kind, unbacked, after, limit],
            ),
            (None, None) => (&self.all, params![album, media_kind, unbacked, limit]),
        })
    }
}

pub(super) struct Request<'a> {
    pub(super) album: Option<&'a str>,
    pub(super) media_kind: Option<&'a str>,
    pub(super) unbacked: bool,
    pub(super) source_ids: Option<&'a [String]>,
    pub(super) revision: Option<&'a str>,
    pub(super) after: Option<i64>,
}

struct Page {
    rows: Vec<Value>,
    next: Option<i64>,
}

impl Page {
    fn read(
        connection: &mut Connection,
        queries: &Queries,
        request: &Request<'_>,
    ) -> Result<Option<Self>, ClientError> {
        let (sql, args) = queries.get(request)?;
        let mut query = connection.prepare(sqlx::AssertSqlSafe(sql))?;
        let mut page = Self {
            rows: Vec::new(),
            next: None,
        };
        let mut budget = JsonRowBudget::new(MAX_PAGE_BYTES);
        let mut last = None;
        let mut rows = query.query(args)?;
        while let Some(current) = rows.next()? {
            if page.rows.len() == MAX_PAGE_ROWS {
                page.next = last;
                break;
            }
            let value = row(current)?;
            if budget.take(&value) {
                last = Some(current.get(5)?);
                page.rows.push(value);
            } else {
                if page.rows.is_empty() {
                    if request.revision.is_none() {
                        return Ok(None);
                    }
                    if !JsonRowBudget::new(MAX_SINGLE_ROW_BYTES).take(&value) {
                        return Err(ClientError::InvalidContract(
                            "local index row exceeds the native response budget".into(),
                        ));
                    }
                    last = Some(current.get(5)?);
                    page.rows.push(value);
                }
                page.next = last;
                break;
            }
        }
        Ok(Some(page))
    }

    fn response(self, revision: Option<String>) -> Value {
        let mut reply = Map::from_iter([("rows".into(), Value::Array(self.rows))]);
        if let Some(revision) = revision {
            reply.insert("revision".into(), Value::String(revision));
        }
        if let Some(next) = self.next {
            reply.insert("next".into(), Value::from(next));
        }
        Value::Object(reply)
    }
}

pub(super) fn page(
    client: &Client,
    connection: &mut Connection,
    queries: &Queries,
    request: Request<'_>,
) -> Result<Value, ClientError> {
    if request.after.is_some() && request.revision.is_none()
        || request
            .revision
            .is_some_and(|pin| pin.is_empty() || pin.len() > MAX_REVISION_BYTES)
    {
        return Err(ClientError::InvalidContract(
            "invalid local index page revision".into(),
        ));
    }
    let revision = client.read_revision(connection)?;
    if request.revision.is_some_and(|pin| pin != revision) {
        return Ok(json!({"stale": true}));
    }
    let Some(page) = Page::read(connection, queries, &request)? else {
        // The row alone may fit the ABI, but adding a revision could push it
        // over. Let the reader pin this revision before reading the singleton.
        return Ok(json!({"revision": revision}));
    };
    let mut valid_cursor = true;
    if page.rows.is_empty() {
        if let Some(after) = request.after {
            valid_cursor = connection.query_row(
                "SELECT EXISTS(SELECT 1 FROM local_catalog WHERE rowid=?1)",
                params![after],
                |row| row.get(0),
            )?;
        }
    }
    if request.revision.is_some() && client.read_revision(connection)? != revision {
        return Ok(json!({"stale": true}));
    }
    if !valid_cursor {
        return Err(ClientError::InvalidContract(
            "local index cursor does not exist".into(),
        ));
    }
    // The first SELECT alone is consistent even if another handle wrote while
    // it ran. Its early revision is only a pin for further reads, which check
    // it before and after the query before appending to that first page.
    Ok(page.response(request.revision.is_none().then_some(revision)))
}
