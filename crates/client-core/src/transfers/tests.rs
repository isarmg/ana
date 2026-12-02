use super::*;
use crate::{
    platform::fs_safety::PrivateDirectory, ClientConfig, EnqueueResource, PreparedJob,
    MOBILE_APPLICATION_VERSION, MOBILE_PRODUCT, MOBILE_REVISION, MOBILE_STAGING_DIRECTORY,
    MOBILE_STATE_EPOCH,
};
use std::{fs, path::Path};
fn request(command: Value) -> TransferRequest {
    serde_json::from_value(json!({"product": MOBILE_PRODUCT,
            "application_version": MOBILE_APPLICATION_VERSION, "revision": MOBILE_REVISION,
            "state_epoch": MOBILE_STATE_EPOCH, "command": command}))
    .unwrap()
}
pub(super) fn config() -> ClientConfig {
    ClientConfig {
        product: MOBILE_PRODUCT.into(),
        application_version: MOBILE_APPLICATION_VERSION.into(),
        revision: MOBILE_REVISION,
        state_epoch: MOBILE_STATE_EPOCH.into(),
        part_size: 4,
    }
}
fn batch(client: &Client) -> String {
    let id = Uuid::new_v4().to_string();
    client.transfer(request(json!({"op":"create_batch","id":id,"items":[{"id":"selected","source":"content://picked/1"}]}))).unwrap();
    id
}
fn bind_for_receipts(client: &Client) {
    client
        .transfer(request(
            json!({"op":"bind","server":"https://backup.example",
            "account_id":Uuid::new_v4(),"device_id":Uuid::new_v4()}),
        ))
        .unwrap();
}
fn accept_receipt(client: &Client, job: &PreparedJob) {
    client
        .transfer(request(json!({"op":"receipt","job_id":job.job_id,
            "asset_id":Uuid::new_v4(),"resource_id":Uuid::new_v4(),
            "content_blake3":job.request.content_blake3})))
        .unwrap();
}
fn mark_uploading(client: &Client, id: &str) -> Result<Value, ClientError> {
    client.transfer(request(json!({"op":"mark_uploading","job_id":id})))
}
fn job_state(client: &Client, id: &str) -> String {
    client
        .lock_connection()
        .unwrap()
        .query_row("SELECT state FROM jobs WHERE id=?1", params![id], |row| {
            row.get(0)
        })
        .unwrap()
}
fn fail_upload(client: &Client, id: &str, error: &str, retryable: bool) {
    client
        .transfer(request(json!({"op":"fail_upload","job_id":id,
            "error":error,"retryable":retryable})))
        .unwrap();
}
fn current_presentation(client: &Client) -> Value {
    let mut response = client
        .transfer(request(json!({"op":"presentation_snapshot_if_changed"})))
        .unwrap();
    assert!(response.get("next_cursor").is_none(), "expected one page");
    response["snapshot"].take()
}
fn resource(path: &Path, batch: Option<&str>) -> EnqueueResource {
    EnqueueResource {
        product: MOBILE_PRODUCT.into(),
        application_version: MOBILE_APPLICATION_VERSION.into(),
        revision: MOBILE_REVISION,
        state_epoch: MOBILE_STATE_EPOCH.into(),
        source_asset_id: "asset".into(),
        source_resource_id: "original".into(),
        media_kind: "photo".into(),
        role: "primary".into(),
        file_path: path.to_string_lossy().into(),
        filename: "photo.jpg".into(),
        mime_type: "image/jpeg".into(),
        source_created_at_ms: 1,
        modified_ms: 1,
        source_size: 8,
        metadata_json: None,
        remove_source_after_prepare: false,
        batch_id: batch.map(str::to_string),
        batch_item_id: batch.map(|_| "selected".into()),
    }
}

#[test]
fn backup_binding_accepts_http_origins_and_keeps_the_transport_in_its_identity() {
    let root = tempfile::tempdir().unwrap();
    let database = root.path().join("client.sqlite");
    let account = Uuid::new_v4();
    let device = Uuid::new_v4();
    let bind = |client: &Client, server: &str| {
        client.transfer(request(json!({
            "op": "bind", "server": server, "account_id": account, "device_id": device
        })))
    };
    let client = Client::open(&database, config()).unwrap();
    for invalid in [
        "ftp://backup.example",
        "http:///backup.example",
        "http://backup.example:0",
        "http://backup.example:99999",
        "http://user@backup.example",
        "http://backup.example/v1",
        "http://backup.example/?query=1",
        "http://backup.example#fragment",
    ] {
        assert!(bind(&client, invalid).is_err(), "{invalid}");
    }
    let server = "HTTP://[fd00::1]:8080";
    bind(&client, server).unwrap();
    drop(client);

    let client = Client::open(database, config()).unwrap();
    assert_eq!(
        client.transfer(request(json!({"op": "binding"}))).unwrap()["server"],
        server
    );
    bind(&client, server).unwrap();
    assert!(bind(&client, "https://[fd00::1]:8080").is_err());
}

#[test]
fn binding_rejects_device_changes_and_preserves_pending_jobs_and_receipt_identity() {
    let root = tempfile::tempdir().unwrap();
    let database = root.path().join("client.sqlite");
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(&database, config()).unwrap();
    let account = Uuid::new_v4();
    let device = Uuid::new_v4();
    let bind = |client: &Client, account: String, device: String| {
        client.transfer(request(json!({
            "op":"bind","server":"https://backup.example","account_id":account,"device_id":device
        })))
    };
    bind(&client, account.to_string(), device.to_string()).unwrap();
    let completed = client.enqueue(resource(&source, None)).unwrap();
    let prepared = client
        .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
        .unwrap()
        .unwrap();
    client
        .transfer(request(json!({"op":"receipt","job_id":completed,
        "asset_id":Uuid::new_v4(),"resource_id":Uuid::new_v4(),
        "content_blake3":prepared.request.content_blake3})))
        .unwrap();
    let mut next = resource(&source, None);
    next.source_asset_id = "pending-asset".into();
    let pending = client.enqueue(next).unwrap();
    let binding = client.transfer(request(json!({"op":"binding"}))).unwrap();
    let receipt = || {
        client.lock_connection().unwrap().query_row(
        "SELECT server,account_id,device_id,content_blake3 FROM backup_receipts WHERE job_id=?1",
        params![completed],|row|Ok((row.get::<_,String>(0)?,row.get::<_,String>(1)?,row.get::<_,String>(2)?,row.get::<_,String>(3)?))
    ).unwrap()
    };
    let evidence = receipt();
    // A different spelling of the same UUID is the same standard identity;
    // a different device cannot take over this queue.
    bind(
        &client,
        account.to_string().to_uppercase(),
        device.to_string().to_uppercase(),
    )
    .unwrap();
    assert!(bind(&client, account.to_string(), Uuid::new_v4().to_string()).is_err());
    assert!(bind(&client, account.to_string(), Uuid::nil().to_string()).is_err());
    assert_eq!(
        client.transfer(request(json!({"op":"binding"}))).unwrap(),
        binding
    );
    assert_eq!(receipt(), evidence);
    assert_eq!(fs::read(&source).unwrap(), b"12345678");
    drop(client);
    let client = Client::open(&database, config()).unwrap();
    assert_eq!(
        client.transfer(request(json!({"op":"binding"}))).unwrap(),
        binding
    );
    assert_eq!(
        client
            .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
            .unwrap()
            .unwrap()
            .job_id,
        pending
    );
}
#[test]
fn pending_items_keep_fifo_order_when_another_batch_is_added_mid_transfer() {
    let root = tempfile::tempdir().unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let first = Uuid::new_v4().to_string();
    client
        .transfer(request(json!({"op":"create_batch","id":first,"items":[
        {"id":"one","source":"first"},{"id":"two","source":"second"}]})))
        .unwrap();
    let next = || {
        client
            .transfer(request(json!({"op":"next_pending_item"})))
            .unwrap()
    };
    assert_eq!(next()["id"], "one");
    let added = batch(&client);
    client
        .transfer(request(
            json!({"op":"set_item","batch_id":first,"item_id":"one","state":"queued","error":null}),
        ))
        .unwrap();
    assert_eq!(next()["id"], "two");
    client.transfer(request(json!({"op":"set_item","batch_id":first,"item_id":"two","state":"blocked","error":"failed"}))).unwrap();
    assert_eq!(next()["batch_id"], added);
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":added})))
        .unwrap();
    assert!(next().is_null());
}

#[test]
fn batch_activity_requires_a_noncancelled_batch_with_items() {
    let root = tempfile::tempdir().unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let batch_id = batch(&client);
    let check = |id: &str, expected| {
        let active = client
            .transfer(request(json!({"op":"batch_active","batch_id":id})))
            .unwrap();
        let snapshot = current_presentation(&client);
        let presented = snapshot["items"]
            .as_array()
            .unwrap()
            .iter()
            .any(|item| item["batch_id"] == id);
        assert_eq!(active, Value::Bool(expected));
        assert_eq!(active, Value::Bool(presented));
    };
    check(&Uuid::new_v4().to_string(), false);
    check(&batch_id, true);
    client
        .transfer(request(
            json!({"op":"set_item","batch_id":batch_id,"item_id":"selected","state":"blocked"}),
        ))
        .unwrap();
    check(&batch_id, true);
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":batch_id})))
        .unwrap();
    check(&batch_id, false);
    client
        .transfer(request(json!({"op":"retry_batch","batch_id":batch_id})))
        .unwrap();
    check(&batch_id, true);

    let empty = Uuid::new_v4().to_string();
    client
        .lock_connection()
        .unwrap()
        .execute(
            "INSERT INTO backup_batches(id,created_at_ms) VALUES (?1,0)",
            params![empty],
        )
        .unwrap();
    check(&empty, false);

    let query = format!("EXPLAIN QUERY PLAN {BATCH_ACTIVE}");
    let mut connection = client.lock_connection().unwrap();
    let mut statement = connection
        .prepare(sqlx::AssertSqlSafe(query.as_str()))
        .unwrap();
    let plan = statement
        .query_map(params![batch_id], |row| row.get::<_, String>(3))
        .unwrap()
        .collect::<Result<Vec<_>, _>>()
        .unwrap();
    assert!(
        plan.iter()
            .any(|step| step.contains("SEARCH b USING INDEX") && step.contains("(id=?)")),
        "{plan:?}"
    );
    assert!(
        plan.iter().any(|step| step.starts_with("SEARCH i ")
            && step.contains("USING COVERING INDEX")
            && step.contains("(batch_id=?)")),
        "{plan:?}"
    );
}

#[test]
fn pending_upload_state_and_ownership_match_background_retry_rules() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let waiting = || {
        client
            .transfer(request(json!({"op":"has_pending_upload"})))
            .unwrap()
            .as_bool()
            .unwrap()
    };
    let first = batch(&client);
    let second = batch(&client);
    assert!(!waiting(), "pending selections alone are not upload jobs");
    let id = client.enqueue(resource(&source, Some(&first))).unwrap();
    assert_eq!(
        client.enqueue(resource(&source, Some(&second))).unwrap(),
        id
    );
    for (state, pending) in [
        ("discovered", true),
        ("preparing", true),
        ("ready", true),
        ("retry_wait", true),
        ("uploading", false),
        ("complete", false),
        ("failed", false),
    ] {
        // Exercise every persisted state, including the transient preparing state.
        client
            .lock_connection()
            .unwrap()
            .execute("UPDATE jobs SET state=?2 WHERE id=?1", params![id, state])
            .unwrap();
        assert_eq!(waiting(), pending, "state {state}");
    }
    client
        .transfer(request(json!({"op":"fail_upload","job_id":id,
            "error":"retry later","retryable":true,"retry_after_ms":3_600_000})))
        .unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());
    assert!(waiting(), "delayed retry still needs a future run");

    let cancel = |batch_id| {
        client
            .transfer(request(json!({"op":"cancel_batch","batch_id":batch_id})))
            .unwrap();
    };
    cancel(first);
    assert!(waiting(), "the second manual owner is still active");
    cancel(second);
    assert!(
        !waiting(),
        "cancelled manual owners do not keep work pending"
    );
    assert_eq!(client.enqueue(resource(&source, None)).unwrap(), id);
    assert!(
        waiting(),
        "automatic ownership is independent of cancellation"
    );
    client
        .transfer(request(json!({"op":"gallery","command":{
            "op":"exclude","source_id":"asset","excluded":true}})))
        .unwrap();
    assert!(!waiting());
}

#[test]
fn automatic_uploads_group_resources_keep_completed_photos_and_exclude_manual_duplicates() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let original = client.enqueue(resource(&source, None)).unwrap();
    let mut thumbnail = resource(&source, None);
    thumbnail.source_resource_id = "thumbnail".into();
    thumbnail.role = "thumbnail".into();
    let thumb = client.enqueue(thumbnail).unwrap();
    let mut second = resource(&source, None);
    second.source_asset_id = "second".into();
    client.enqueue(second).unwrap();
    let list = || current_presentation(&client)["automatic_uploads"].take();
    let rows = list();
    assert_eq!(rows.as_array().unwrap().len(), 2);
    assert_eq!(rows[0]["asset"], "asset");
    assert_eq!(rows[0]["resources"], 2);
    assert_eq!(rows[1]["asset"], "second");
    let selected = batch(&client);
    client
        .transfer(request(
            json!({"op":"link_resource","batch_id":selected,"item_id":"selected",
        "asset":"second","resource":"original","modified_ms":1,"source_size":8}),
        ))
        .unwrap();
    assert_eq!(list().as_array().unwrap().len(), 1);
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    bind_for_receipts(&client);
    let original_job = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(original_job.job_id, original);
    accept_receipt(&client, &original_job);
    let thumbnail_job = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(thumbnail_job.job_id, thumb);
    fail_upload(&client, &thumb, "thumbnail failure", true);
    assert_eq!(list()[0]["complete"], 1);
    assert_eq!(list()[0]["upload_error"], "thumbnail failure");
    accept_receipt(&client, &thumbnail_job);
    let snapshot = current_presentation(&client);
    let completed = &snapshot["automatic_uploads"];
    assert_eq!(completed.as_array().unwrap().len(), 1);
    assert_eq!(completed[0]["asset"], "asset");
    assert_eq!(completed[0]["complete"], 2);
    assert_eq!(snapshot["items"][0]["batch_id"], selected);
}

#[test]
fn presentation_snapshot_keeps_fifo_and_honors_cancelled_batches() {
    let root = tempfile::tempdir().unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let first = Uuid::new_v4().to_string();
    client
        .transfer(request(json!({"op":"create_batch","id":first,
        "items":[{"id":"z","source":"first inserted"},{"id":"a","source":"second inserted"}]})))
        .unwrap();
    let cancelled = batch(&client);
    let last = batch(&client);
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":cancelled})))
        .unwrap();
    client
        .lock_connection()
        .unwrap()
        .execute("UPDATE backup_batches SET created_at_ms=1", params![])
        .unwrap();
    let snapshot = current_presentation(&client);
    assert_eq!(
        snapshot["batches"],
        json!([
            {"id":first,"created_at_ms":1,"cancelled":false,"items":2,"complete":0},
            {"id":cancelled,"created_at_ms":1,"cancelled":true,"items":1,"complete":0},
            {"id":last,"created_at_ms":1,"cancelled":false,"items":1,"complete":0},
        ])
    );
    assert_eq!(
        snapshot["items"]
            .as_array()
            .unwrap()
            .iter()
            .map(|row| (
                row["batch_id"].as_str().unwrap(),
                row["id"].as_str().unwrap()
            ))
            .collect::<Vec<_>>(),
        [
            (first.as_str(), "z"),
            (first.as_str(), "a"),
            (last.as_str(), "selected")
        ]
    );
}

#[test]
fn presentation_pages_keep_full_rows_and_reject_stale_continuations() {
    let root = tempfile::tempdir().unwrap();
    let db = root.path().join("client.sqlite");
    let client = Client::open(&db, config()).unwrap();
    let other = Client::open(&db, config()).unwrap();
    let id = Uuid::new_v4().to_string();
    let source = "x".repeat(5 * 1024 * 1024);
    client
        .transfer(request(json!({"op":"create_batch","id":id,
            "items":[{"id":"first","source":source},{"id":"second","source":source}]})))
        .unwrap();
    let query = |client: &Client, command: Value| client.transfer(request(command)).unwrap();
    let initial = || query(&client, json!({"op":"presentation_snapshot_if_changed"}));
    let first = initial();
    assert_eq!(first["snapshot"]["batches"][0]["id"], id);
    assert_eq!(first["snapshot"]["items"].as_array().unwrap().len(), 1);
    assert_eq!(first["snapshot"]["items"][0]["id"], "first");
    assert_eq!(first["snapshot"]["items"][0]["source"], source);
    assert!(first.get("fragment").is_none());
    let more = json!({"op":"presentation_snapshot_if_changed","cursor":first["next_cursor"]});
    let last = query(&client, more.clone());
    assert_eq!(last["snapshot"]["batches"], json!([]));
    assert_eq!(last["snapshot"]["items"].as_array().unwrap().len(), 1);
    assert_eq!(last["snapshot"]["items"][0]["id"], "second");
    assert_eq!(last["snapshot"]["items"][0]["source"], source);
    assert_eq!(last["revision"], first["revision"]);
    assert!(last.get("next_cursor").is_none());
    assert_eq!(
        query(
            &client,
            json!({"op":"presentation_snapshot_if_changed",
        "known_revision":last["revision"]})
        ),
        json!({"revision":last["revision"]})
    );
    assert!(client
        .transfer(request(json!({"op":"presentation_snapshot_if_changed",
        "known_revision":last["revision"],"cursor":first["next_cursor"]})))
        .is_err());
    assert!(client
        .transfer(request(json!({"op":"presentation_snapshot_if_changed",
        "cursor":"x".repeat(1024)})))
        .is_err());

    let foreign = query(&other, more.clone());
    assert_eq!(foreign["stale"], true);
    assert_ne!(foreign["revision"], first["revision"]);
    assert!(foreign.get("snapshot").is_none());
    batch(&other);
    let external = query(&client, more);
    assert_eq!(external["stale"], true);
    assert_ne!(external["revision"], first["revision"]);
    assert_eq!(initial()["revision"], external["revision"]);

    let updated = initial();
    batch(&client);
    let own = query(
        &client,
        json!({"op":"presentation_snapshot_if_changed",
        "cursor":updated["next_cursor"]}),
    );
    assert_eq!(own["stale"], true);
    assert_ne!(own["revision"], updated["revision"]);
}

#[test]
fn presentation_fragments_one_large_row_without_losing_unicode_or_neighbors() {
    use base64::{engine::general_purpose::STANDARD, Engine as _};

    let root = tempfile::tempdir().unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let batch_id = Uuid::new_v4().to_string();
    let unicode = "✓".repeat(3 * 1024 * 1024);
    client
        .transfer(request(json!({"op":"create_batch","id":batch_id,"items":[
            {"id":"first","source":"first"},{"id":"oversized","source":unicode},
            {"id":"last","source":"last"}
        ]})))
        .unwrap();
    client
        .transfer(request(json!({"op":"set_item","batch_id":batch_id,
            "item_id":"oversized","state":"blocked","error":unicode})))
        .unwrap();

    let query = |command| client.transfer(request(command)).unwrap();
    let mut page = query(json!({"op":"presentation_snapshot_if_changed"}));
    let revision = page["revision"].clone();
    assert_eq!(page["snapshot"]["batches"][0]["id"], batch_id);
    assert_eq!(page["snapshot"]["items"][0]["id"], "first");
    assert!(page.get("fragment").is_none());
    let mut bytes = Vec::new();
    for fragment_number in 0..5 {
        page = query(json!({"op":"presentation_snapshot_if_changed","cursor":page["next_cursor"]}));
        assert_eq!(page["revision"], revision);
        assert_eq!(
            page["snapshot"],
            json!({"items":[],"batches":[],"automatic_uploads":[]})
        );
        let fragment = &page["fragment"];
        assert_eq!(fragment["section"], "items");
        assert_eq!(fragment["last"], fragment_number == 4);
        let part = STANDARD.decode(fragment["data"].as_str().unwrap()).unwrap();
        assert!(part.len() <= 4 * 1024 * 1024);
        bytes.extend_from_slice(&part);
    }
    let assembled: Value = serde_json::from_slice(&bytes).unwrap();
    assert_eq!(assembled["id"], "oversized");
    assert_eq!(assembled["source"], unicode);
    assert_eq!(assembled["error"], unicode);

    let last = query(json!({"op":"presentation_snapshot_if_changed","cursor":page["next_cursor"]}));
    assert_eq!(last["snapshot"]["items"][0]["id"], "last");
    assert!(last.get("next_cursor").is_none());
}

#[test]
fn presentation_selects_exactly_the_newest_thousand_batches_before_cancel_filter() {
    let root = tempfile::tempdir().unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let mut connection = client.lock_connection().unwrap();
    connection
        .execute_batch(
            "WITH RECURSIVE sequence(i) AS (
            VALUES(0) UNION ALL SELECT i+1 FROM sequence WHERE i<1000
        )
        INSERT INTO backup_batches (id,created_at_ms,cancelled)
        SELECT printf('%08x-0000-4000-8000-000000000000',i),1,i=1 FROM sequence;
        INSERT INTO backup_batch_items (batch_id,id,source,state)
        SELECT id,id,'source','pending' FROM backup_batches",
        )
        .unwrap();
    drop(connection);

    let snapshot = current_presentation(&client);
    let batches = snapshot["batches"].as_array().unwrap();
    let items = snapshot["items"].as_array().unwrap();
    assert_eq!(batches.len(), 1000);
    assert_eq!(
        batches.first().unwrap()["id"],
        "00000001-0000-4000-8000-000000000000"
    );
    assert_eq!(batches.first().unwrap()["cancelled"], true);
    assert_eq!(items.len(), 999);
    for (item, batch) in items.iter().zip(&batches[1..]) {
        assert_eq!(item["batch_id"], batch["id"]);
    }
}

#[test]
fn conditional_presentation_observes_own_and_other_connection_commits() {
    let root = tempfile::tempdir().unwrap();
    let db = root.path().join("client.sqlite");
    let client = Client::open(&db, config()).unwrap();
    let second_handle = Client::open(&db, config()).unwrap();
    let query = |client: &Client, known_revision: &Value| {
        client
            .transfer(request(json!({"op":"presentation_snapshot_if_changed",
            "known_revision":known_revision})))
            .unwrap()
    };
    let first = client
        .transfer(request(json!({"op":"presentation_snapshot_if_changed"})))
        .unwrap();
    assert!(first["revision"]
        .as_str()
        .is_some_and(|value| !value.is_empty()));
    assert_eq!(first["snapshot"]["batches"], json!([]));
    assert_eq!(
        query(&client, &first["revision"]),
        json!({"revision":first["revision"]})
    );
    assert_eq!(query(&client, &Value::Null), first);

    let own = batch(&client);
    let after_own = query(&client, &first["revision"]);
    assert_ne!(after_own["revision"], first["revision"]);
    assert_eq!(after_own["snapshot"]["batches"][0]["id"], own);

    let external = batch(&second_handle);
    let after_external = query(&client, &after_own["revision"]);
    assert_ne!(after_external["revision"], after_own["revision"]);
    let batches = after_external["snapshot"]["batches"].as_array().unwrap();
    assert_eq!(batches.len(), 2);
    assert_eq!(batches[0]["id"], own);
    assert_eq!(batches[1]["id"], external);
    assert_eq!(
        query(&client, &after_external["revision"]),
        json!({"revision":after_external["revision"]})
    );
    assert_eq!(query(&client, &json!("unrecognized")), after_external);
}

#[test]
fn conditional_revision_does_not_reuse_a_snapshot_across_clients() {
    let root = tempfile::tempdir().unwrap();
    let first = Client::open(root.path().join("original.sqlite"), config()).unwrap();
    let second = Client::open(root.path().join("other.sqlite"), config()).unwrap();
    // These two fresh profile databases have the same SQLite counters.
    let original = first.presentation_snapshot_if_changed(None, None).unwrap();
    let token = original["revision"].as_str().unwrap();
    let changed = second
        .presentation_snapshot_if_changed(Some(token), None)
        .unwrap();
    let second_token = changed["revision"].as_str().unwrap();
    assert_eq!(
        token.split_once(':').unwrap().1,
        second_token.split_once(':').unwrap().1
    );
    assert_ne!(token, second_token);
    assert_eq!(changed["snapshot"], original["snapshot"]);
}

#[test]
fn duplicate_exports_keep_revision_while_new_ownership_invalidates_it() {
    let root = tempfile::tempdir().unwrap();
    let db = root.path().join("client.sqlite");
    let source = root.path().join("photo.jpg");
    let client = Client::open(&db, config()).unwrap();
    let reader = Client::open(&db, config()).unwrap();
    let clients = [&client, &reader];
    let batch = batch(&client);
    let id = client.enqueue(resource(&source, Some(&batch))).unwrap();
    let revisions = || {
        clients.map(|client| {
            client.presentation_snapshot_if_changed(None, None).unwrap()["revision"]
                .as_str()
                .unwrap()
                .to_owned()
        })
    };
    let assert_pinned = |known: &[String; 2]| {
        for (client, revision) in clients.into_iter().zip(known) {
            assert_eq!(
                client
                    .presentation_snapshot_if_changed(Some(revision), None)
                    .unwrap(),
                json!({"revision":revision})
            );
        }
    };
    let manual = revisions();
    assert_eq!(client.enqueue(resource(&source, Some(&batch))).unwrap(), id);
    assert_pinned(&manual);

    assert_eq!(client.enqueue(resource(&source, None)).unwrap(), id);
    let automatic = revisions();
    assert_ne!(manual[0], automatic[0]);
    assert_ne!(manual[1], automatic[1]);
    assert_eq!(client.enqueue(resource(&source, None)).unwrap(), id);
    assert_pinned(&automatic);
}

#[test]
fn clearing_completed_batch_preserves_receipts_originals_and_other_batches_after_restart() {
    let root = tempfile::tempdir().unwrap();
    let db = root.path().join("client.sqlite");
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(&db, config()).unwrap();
    let completed = batch(&client);
    let job_id = client.enqueue(resource(&source, Some(&completed))).unwrap();
    let prepared = client
        .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
        .unwrap()
        .unwrap();
    client
        .transfer(request(
            json!({"op":"bind","server":"https://backup.example",
        "account_id":Uuid::new_v4(),"device_id":Uuid::new_v4()}),
        ))
        .unwrap();
    let receipt = json!({"op":"receipt","job_id":job_id,"asset_id":Uuid::new_v4(),
        "resource_id":Uuid::new_v4(),"content_blake3":prepared.request.content_blake3});
    client.transfer(request(receipt.clone())).unwrap();
    client
        .transfer(request(json!({"op":"set_item","batch_id":completed,
        "item_id":"selected","state":"queued","error":null})))
        .unwrap();
    let other = batch(&client);
    client.enqueue(resource(&source, Some(&other))).unwrap();
    let snapshot = current_presentation(&client);
    let summaries = snapshot["batches"].as_array().unwrap();
    let summary = summaries.iter().find(|b| b["id"] == completed).unwrap();
    assert_eq!(summary["items"], 1);
    assert_eq!(summary["complete"], 1);
    let summary = summaries.iter().find(|b| b["id"] == other).unwrap();
    assert_eq!(summary["complete"], 0); // The other item has not been queued.
    client
        .transfer(request(
            json!({"op":"clear_completed_batch","batch_id":completed}),
        ))
        .unwrap();
    drop(client);

    let reopened = Client::open(&db, config()).unwrap();
    let batches = current_presentation(&reopened)["batches"].take();
    assert_eq!(batches.as_array().unwrap().len(), 1);
    assert_eq!(batches[0]["id"], other);
    assert!(!reopened.needs_resource("asset", "original", 1).unwrap());
    assert_eq!(fs::read(&source).unwrap(), b"12345678");
    let mut connection = reopened.lock_connection().unwrap();
    let saved: (String, String, String, String, u64) = connection
        .query_row(
            "SELECT j.state,r.asset_id,r.resource_id,r.content_blake3,
            (SELECT COUNT(*) FROM batch_jobs WHERE batch_id=?2 AND job_id=j.id)
         FROM jobs j JOIN backup_receipts r ON r.job_id=j.id WHERE j.id=?1",
            params![job_id, other],
            |row| {
                Ok((
                    row.get(0)?,
                    row.get(1)?,
                    row.get(2)?,
                    row.get(3)?,
                    row.get(4)?,
                ))
            },
        )
        .unwrap();
    assert_eq!(
        saved,
        (
            "complete".into(),
            receipt["asset_id"].as_str().unwrap().into(),
            receipt["resource_id"].as_str().unwrap().into(),
            prepared.request.content_blake3,
            1
        )
    );
    assert_eq!(
        connection
            .query_row(
                "SELECT COUNT(*) FROM backup_batch_items WHERE batch_id=?1",
                params![completed],
                |row| row.get::<_, u64>(0)
            )
            .unwrap(),
        0
    );
}

#[test]
fn clearing_incomplete_batch_is_rejected_without_removing_any_work() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let id = batch(&client);
    let cannot_clear = || {
        let snapshot = current_presentation(&client);
        assert_eq!(snapshot["batches"][0]["items"], 1);
        assert_eq!(snapshot["batches"][0]["complete"], 0);
        assert!(matches!(
            client.transfer(request(json!({"op":"clear_completed_batch","batch_id":id}))),
            Err(ClientError::InvalidContract(message)) if message == "only completed batches can be cleared"
        ));
    };
    cannot_clear(); // Pending, without exported resources.
    client
        .transfer(request(
            json!({"op":"set_item","batch_id":id,"item_id":"selected",
        "state":"queued","error":null}),
        ))
        .unwrap();
    cannot_clear(); // Queued, but without any linked resources.
    let input = resource(&source, Some(&id));
    let job = client.enqueue(input.clone()).unwrap();
    cannot_clear();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    mark_uploading(&client, &job).unwrap();
    cannot_clear();
    fail_upload(&client, &job, "network failure", true);
    cannot_clear();
    bind_for_receipts(&client);
    accept_receipt(&client, &prepared);
    let mut thumbnail = input;
    thumbnail.source_resource_id = "thumbnail".into();
    thumbnail.role = "thumbnail".into();
    client.enqueue(thumbnail).unwrap();
    cannot_clear(); // One completed original and a pending thumbnail.
    let thumbnail_job = client.next_prepared(&staging).unwrap().unwrap();
    accept_receipt(&client, &thumbnail_job);
    client
        .transfer(request(
            json!({"op":"set_item","batch_id":id,"item_id":"selected",
        "state":"blocked","error":"another resource could not be exported"}),
        ))
        .unwrap();
    cannot_clear(); // Blocked export remains retryable after all linked jobs finish.
    let snapshot = current_presentation(&client);
    let items = &snapshot["items"];
    assert_eq!(items[0]["resources"], 2);
    assert_eq!(items[0]["complete"], 2);
    assert_eq!(items[0]["state"], "blocked");
    assert_eq!(snapshot["batches"].as_array().unwrap().len(), 1);
}
#[test]
fn repeat_selection_preserves_upload_and_parts_without_a_stored_upload_id() {
    let root = tempfile::tempdir().unwrap();
    let db = root.path().join("client.sqlite");
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let client = Client::open(&db, config()).unwrap();
    let first = batch(&client);
    let input = resource(&source, Some(&first));
    let id = client.enqueue(input.clone()).unwrap();
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(mark_uploading(&client, &id).unwrap(), Value::Null);
    assert!(!client.needs_resource("asset", "original", 1).unwrap());
    assert_eq!(client.enqueue(input).unwrap(), id);
    let second = batch(&client);
    assert_eq!(
        client.enqueue(resource(&source, Some(&second))).unwrap(),
        id
    );
    let mut c = client.connection.lock().unwrap();
    let row: (String, Option<String>) = c
        .query_row("SELECT state,upload_id FROM jobs WHERE id=?1", [&id], |r| {
            Ok((r.get(0)?, r.get(1)?))
        })
        .unwrap();
    assert_eq!(row, ("uploading".into(), None));
    drop(c);
    drop(client);
    let client = Client::open(&db, config()).unwrap();
    let recovered = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(recovered.job_id, prepared.job_id);
    assert_eq!(recovered.generation_id, prepared.generation_id);
    assert_eq!(recovered.request, prepared.request);
    let recovered_bytes: Vec<_> = recovered
        .local_parts
        .iter()
        .flat_map(|part| fs::read(&part.path).unwrap())
        .collect();
    assert_eq!(recovered_bytes, b"12345678");
    assert_eq!(
        current_presentation(&client)["batches"]
            .as_array()
            .unwrap()
            .len(),
        2
    );
}
#[test]
fn resource_size_distinguishes_same_timestamp_replacements() {
    let root = tempfile::tempdir().unwrap();
    let old_source = root.path().join("old-photo");
    let new_source = root.path().join("new-photo");
    fs::write(&old_source, b"12345678").unwrap();
    fs::write(&new_source, b"123456789").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let old_id = client.enqueue(resource(&old_source, None)).unwrap();
    let prepared = client
        .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
        .unwrap()
        .unwrap();
    client
        .transfer(request(
            json!({"op":"bind","server":"https://backup.example",
            "account_id":Uuid::new_v4(),"device_id":Uuid::new_v4()}),
        ))
        .unwrap();
    client
        .transfer(request(json!({"op":"receipt","job_id":old_id,
            "asset_id":Uuid::new_v4(),"resource_id":Uuid::new_v4(),
            "content_blake3":prepared.request.content_blake3})))
        .unwrap();
    assert!(!client
        .needs_resource_with_size("asset", "original", 1, 8)
        .unwrap());
    assert!(client
        .needs_resource_with_size("asset", "original", 1, 9)
        .unwrap());

    let gallery = |command: Value| {
        client
            .transfer(request(json!({"op":"gallery","command":command})))
            .unwrap()
    };
    let catalog = |size| {
        gallery(json!({"op":"begin_catalog"}));
        gallery(
            json!({"op":"catalog","items":[{"source_id":"asset","name":"photo",
                "media_kind":"photo","album_id":"a","created_ms":1,"modified_ms":1,
                "size":size,"descriptor":"{}"}]}),
        );
        gallery(json!({"op":"finish_catalog"}));
    };
    gallery(json!({"op":"declare_resources","source_id":"asset","modified_ms":1,"originals":1}));
    let details = |unbacked| {
        let index = gallery(json!({"op":"local_index_page","unbacked":unbacked}));
        let ids = |rows: &Value| {
            rows.as_array()
                .unwrap()
                .iter()
                .map(|row| row["source_id"].clone())
                .collect::<Vec<_>>()
        };
        let selected = ids(&index["rows"]);
        let rows = gallery(json!({"op":"local_items","source_ids":selected}));
        assert_eq!(ids(&rows), selected);
        rows
    };
    catalog(8);
    assert_eq!(details(false)[0]["backup_state"], "complete");
    assert_eq!(details(true), json!([]));
    catalog(9);
    assert_eq!(details(false)[0]["backup_state"], "unknown");
    assert_eq!(details(true)[0]["source_id"], "asset");

    let mut old_thumbnail = resource(&old_source, None);
    old_thumbnail.source_resource_id = "thumbnail".into();
    old_thumbnail.role = "thumbnail".into();
    old_thumbnail.metadata_json = Some("{\"source_size\":8}".into());
    let old_thumbnail_id = client.enqueue(old_thumbnail).unwrap();
    fail_upload(&client, &old_thumbnail_id, "old thumbnail", false);
    assert_eq!(details(false)[0]["backup_state"], "unknown");
    let mut new_thumbnail = resource(&new_source, None);
    new_thumbnail.source_resource_id = "thumbnail".into();
    new_thumbnail.role = "thumbnail".into();
    new_thumbnail.source_size = 9;
    new_thumbnail.metadata_json = Some("{\"source_size\":9}".into());
    let new_thumbnail_id = client.enqueue(new_thumbnail).unwrap();
    fail_upload(&client, &new_thumbnail_id, "current thumbnail", false);
    assert_eq!(details(false)[0]["backup_state"], "failed");

    let selection = batch(&client);
    let link = |size| {
        client
            .transfer(request(json!({"op":"link_resource","batch_id":selection,
                "item_id":"selected","asset":"asset","resource":"original",
                "modified_ms":1,"source_size":size})))
            .unwrap()
    };
    assert_eq!(link(9), json!(false));
    let mut replacement = resource(&new_source, Some(&selection));
    replacement.source_size = 9;
    let replacement_id = client.enqueue(replacement).unwrap();
    assert_ne!(replacement_id, old_id);
    assert_eq!(link(9), json!(true));
    assert!(!client
        .needs_resource_with_size("asset", "original", 1, 9)
        .unwrap());
}
#[test]
fn same_length_thumbnail_is_refreshed_when_its_original_size_changes() {
    let root = tempfile::tempdir().unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    PrivateDirectory::create(&staging).unwrap();
    let sources = staging.join("sources");
    fs::create_dir_all(&sources).unwrap();
    let old_source = sources.join("old-thumbnail");
    let new_source = sources.join("new-thumbnail");
    fs::write(&old_source, b"old-data").unwrap();
    fs::write(&new_source, b"new-data").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let mut first = resource(&old_source, None);
    first.source_resource_id = "thumbnail".into();
    first.role = "thumbnail".into();
    first.metadata_json = Some("{\"source_size\":8}".into());
    first.remove_source_after_prepare = true;
    let id = client.enqueue(first.clone()).unwrap();
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    client
        .transfer(request(
            json!({"op":"bind","server":"https://backup.example",
            "account_id":Uuid::new_v4(),"device_id":Uuid::new_v4()}),
        ))
        .unwrap();
    client
        .transfer(request(json!({"op":"receipt","job_id":id,
            "asset_id":Uuid::new_v4(),"resource_id":Uuid::new_v4(),
            "content_blake3":prepared.request.content_blake3})))
        .unwrap();
    assert!(!old_source.exists());

    let mut changed = resource(&new_source, None);
    changed.source_resource_id = "thumbnail".into();
    changed.role = "thumbnail".into();
    changed.metadata_json = Some("{\"source_size\":9}".into());
    changed.remove_source_after_prepare = true;
    assert_eq!(client.enqueue(changed.clone()).unwrap(), id);
    let receipt_count: i64 = client
        .connection
        .lock()
        .unwrap()
        .query_row(
            "SELECT COUNT(*) FROM backup_receipts WHERE job_id=?1",
            [&id],
            |row| row.get(0),
        )
        .unwrap();
    assert_eq!(receipt_count, 0);
    let refreshed = client.next_prepared(&staging).unwrap().unwrap();
    assert_ne!(refreshed.generation_id, prepared.generation_id);
    assert_eq!(
        refreshed.request.content_blake3,
        blake3::hash(b"new-data").to_hex().to_string()
    );

    let discarded = sources.join("discarded-thumbnail");
    fs::write(&discarded, b"new-data").unwrap();
    changed.file_path = discarded.to_string_lossy().into_owned();
    assert_eq!(client.enqueue(changed).unwrap(), id);
    assert!(!discarded.exists());
    assert_eq!(
        client
            .next_prepared(&staging)
            .unwrap()
            .unwrap()
            .generation_id,
        refreshed.generation_id
    );
}
#[test]
fn superseded_upload_is_terminal_for_automatic_scans_but_can_be_reselected() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let input = resource(&source, None);
    let id = client.enqueue(input.clone()).unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    client
        .transfer(request(json!({"op":"supersede","job_id":id})))
        .unwrap();
    assert!(!client.needs_resource("asset", "original", 1).unwrap());
    assert_eq!(client.enqueue(input).unwrap(), id);
    assert!(client.next_prepared(&staging).unwrap().is_none());
    assert_eq!(job_state(&client, &id), "failed");

    let manual = batch(&client);
    assert_eq!(
        client
            .transfer(request(json!({"op":"link_resource","batch_id":manual,
            "item_id":"selected","asset":"asset","resource":"original","modified_ms":1,
            "source_size":8})))
            .unwrap(),
        json!(true)
    );
    assert_eq!(
        client
            .next_prepared(&staging)
            .unwrap()
            .unwrap()
            .generation_id,
        prepared.generation_id
    );
    assert!(client
        .needs_resource_with_size("asset", "original", 1, 9)
        .unwrap());
}
#[test]
fn cancellation_only_removes_one_reference_and_automatic_work_survives() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let a = batch(&client);
    let b = batch(&client);
    let id = client.enqueue(resource(&source, Some(&a))).unwrap();
    assert_eq!(id, client.enqueue(resource(&source, Some(&b))).unwrap());
    let active = || {
        client
            .transfer(request(json!({"op":"active","job_id":id})))
            .unwrap()
    };
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":a})))
        .unwrap();
    assert_eq!(active(), json!(true));
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":b})))
        .unwrap();
    assert_eq!(active(), json!(false));
    assert!(client
        .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
        .unwrap()
        .is_none());
    client.enqueue(resource(&source, None)).unwrap();
    assert_eq!(active(), json!(true));
}

#[test]
fn queue_selection_preserves_active_batch_retry_and_automatic_ownership() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let a = batch(&client);
    let b = batch(&client);
    let id = client.enqueue(resource(&source, Some(&a))).unwrap();
    assert_eq!(id, client.enqueue(resource(&source, Some(&b))).unwrap());
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":a})))
        .unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let first = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(first.job_id, id);
    // Use the server's retry delay to keep the deadline independent of CI scheduling.
    client
        .transfer(request(json!({"op":"fail_upload","job_id":id,
            "error":"network interrupted","retryable":true,"retry_after_ms":3_600_000})))
        .unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());
    client
        .transfer(request(json!({"op":"retry_batch","batch_id":b})))
        .unwrap();
    let retried = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(retried.job_id, id);
    assert_eq!(retried.generation_id, first.generation_id);
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":b})))
        .unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());
    // Automatic ownership remains usable even when all manual batches cancel.
    assert_eq!(client.enqueue(resource(&source, None)).unwrap(), id);
    let automatic = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(automatic.generation_id, first.generation_id);
    assert_eq!(fs::read(&source).unwrap(), b"12345678");
}

#[test]
fn prepared_and_discovered_selection_respect_exact_retry_deadlines() {
    use crate::queue::{SELECT_DISCOVERED, SELECT_PREPARED};

    let root = tempfile::tempdir().unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let source = root.path().join("unused.jpg");
    let job = |name: &str, state: &str, prepared: bool, updated: i64, retry: i64| {
        let mut input = resource(&source, None);
        input.source_resource_id = name.into();
        let id = client.enqueue(input).unwrap();
        // These queries select rows only. The manifest bytes are not used here.
        client
            .lock_connection()
            .unwrap()
            .execute(
                "UPDATE jobs SET state=?2, prepared_json=?3, updated_at_ms=?4, next_retry_ms=?5
                 WHERE id=?1",
                params![id, state, prepared.then_some("{}"), updated, retry],
            )
            .unwrap();
        id
    };
    let future_prepared = job("future-prepared", "retry_wait", true, 0, 101);
    job("in-flight", "uploading", true, 1, 0);
    let discovered = job("discovered", "discovered", false, 2, 0);
    let due_prepared = job("due-prepared", "retry_wait", true, 3, 100);
    let due_discovered = job("due-discovered", "retry_wait", false, 4, 100);
    let future_discovered = job("future-discovered", "retry_wait", false, 2, 101);
    let unlinked = job("unlinked-manual", "ready", true, 1, 0);
    client
        .lock_connection()
        .unwrap()
        .execute("UPDATE jobs SET automatic=0 WHERE id=?1", params![unlinked])
        .unwrap();
    let selected = |query: &'static str, now: i64| {
        client
            .lock_connection()
            .unwrap()
            .query_row(query, params![now], |row| row.get::<_, String>(0))
            .optional()
            .unwrap()
    };

    assert_eq!(selected(SELECT_PREPARED, 99), None);
    assert_eq!(selected(SELECT_PREPARED, 100), Some(due_prepared));
    assert_eq!(selected(SELECT_PREPARED, 101), Some(future_prepared));
    assert_eq!(
        selected(SELECT_DISCOVERED, 100).as_deref(),
        Some(discovered.as_str())
    );
    client
        .lock_connection()
        .unwrap()
        .execute(
            "UPDATE jobs SET state='complete' WHERE id=?1",
            params![discovered],
        )
        .unwrap();
    assert_eq!(selected(SELECT_DISCOVERED, 99), None);
    assert_eq!(selected(SELECT_DISCOVERED, 100), Some(due_discovered));
    assert_eq!(selected(SELECT_DISCOVERED, 101), Some(future_discovered));
}

#[test]
fn queue_selection_does_not_run_membership_queries_per_candidate() {
    use crate::queue::{SELECT_DISCOVERED, SELECT_PREPARED};

    let root = tempfile::tempdir().unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let mut connection = client.lock_connection().unwrap();
    for query in [SELECT_PREPARED, SELECT_DISCOVERED] {
        let explain = format!("EXPLAIN QUERY PLAN {query}");
        let plan = connection
            .prepare(sqlx::AssertSqlSafe(explain.as_str()))
            .unwrap()
            .query_map(params![100_i64], |row| row.get::<_, String>(3))
            .unwrap()
            .collect::<Result<Vec<_>, _>>()
            .unwrap();
        assert!(!plan.is_empty());
        assert!(
            !plan.iter().any(|step| step.contains("CORRELATED")),
            "{plan:?}"
        );
    }
}

#[test]
fn retry_reuses_prepared_parts_even_after_private_source_is_removed() {
    let root = tempfile::tempdir().unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    PrivateDirectory::create(&staging).unwrap();
    fs::create_dir_all(staging.join("sources")).unwrap();
    let source = staging.join("sources/photo");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let b = batch(&client);
    let mut input = resource(&source, Some(&b));
    input.remove_source_after_prepare = true;
    let id = client.enqueue(input).unwrap();
    let first = client.next_prepared(&staging).unwrap().unwrap();
    assert!(!source.exists());
    fail_upload(&client, &id, "network interrupted", true);
    client
        .transfer(request(json!({"op":"retry_batch","batch_id":b})))
        .unwrap();
    let next = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(first.generation_id, next.generation_id);
}
#[test]
fn missing_prepared_part_releases_job_for_a_fresh_source() {
    let root = tempfile::tempdir().unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    PrivateDirectory::create(&staging).unwrap();
    fs::create_dir_all(staging.join("sources")).unwrap();
    let old_source = staging.join("sources/old-photo");
    fs::write(&old_source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let mut first = resource(&old_source, None);
    first.remove_source_after_prepare = true;
    let id = client.enqueue(first).unwrap();
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    assert!(!old_source.exists());
    fs::remove_file(&prepared.local_parts[0].path).unwrap();

    assert!(client.next_prepared(&staging).unwrap().is_none());
    assert!(client.needs_resource("asset", "original", 1).unwrap());
    let fresh_source = staging.join("sources/new-photo");
    fs::write(&fresh_source, b"87654321").unwrap();
    let mut replacement = resource(&fresh_source, None);
    replacement.remove_source_after_prepare = true;
    assert_eq!(client.enqueue(replacement).unwrap(), id);
    let next = client.next_prepared(&staging).unwrap().unwrap();
    assert_ne!(next.generation_id, prepared.generation_id);
    assert_eq!(
        next.request.content_blake3,
        blake3::hash(b"87654321").to_hex().to_string()
    );
}

#[test]
fn retrying_a_manual_batch_reexports_missing_prepared_parts() {
    let root = tempfile::tempdir().unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let source = staging.join("sources/photo");
    PrivateDirectory::create(&staging).unwrap();
    fs::create_dir(staging.join("sources")).unwrap();
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let batch_id = batch(&client);
    let mut input = resource(&source, Some(&batch_id));
    input.remove_source_after_prepare = true;
    let job = client.enqueue(input.clone()).unwrap();
    client
        .transfer(request(
            json!({"op":"set_item","batch_id":batch_id,"item_id":"selected","state":"queued"}),
        ))
        .unwrap();
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    assert!(!source.exists());
    fs::remove_file(&prepared.local_parts[0].path).unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());

    client
        .transfer(request(json!({"op":"retry_batch","batch_id":batch_id})))
        .unwrap();
    let pending = client
        .transfer(request(json!({"op":"next_pending_item"})))
        .unwrap();
    assert_eq!(pending["batch_id"], batch_id);
    assert_eq!(
        client.transfer(request(json!({"op":"link_resource","batch_id":batch_id,
            "item_id":"selected","asset":"asset","resource":"original","modified_ms":1,"source_size":8}))).unwrap(),
        json!(false)
    );
    fs::write(&source, b"12345678").unwrap();
    assert_eq!(client.enqueue(input).unwrap(), job);
    let rebuilt = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(rebuilt.generation_id, prepared.generation_id);
}

#[test]
fn a_cleanup_error_does_not_fail_committed_preparation() {
    let root = tempfile::tempdir().unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let source = root.path().join("photo");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let job_id = client.enqueue(resource(&source, None)).unwrap();
    let job_directory = staging.join(&job_id);
    PrivateDirectory::create(&staging).unwrap();
    fs::create_dir(&job_directory).unwrap();
    fs::write(job_directory.join("leftover"), b"unrelated").unwrap();
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(prepared.job_id, job_id);
    assert_eq!(job_state(&client, &job_id), "ready");
}
#[test]
fn reselecting_failed_unprepared_work_uses_the_new_source_copy() {
    let root = tempfile::tempdir().unwrap();
    let first_source = root.path().join("first-photo");
    let fresh_source = root.path().join("fresh-photo");
    fs::write(&first_source, b"12345678").unwrap();
    fs::write(&fresh_source, b"87654321").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let first_batch = batch(&client);
    let id = client
        .enqueue(resource(&first_source, Some(&first_batch)))
        .unwrap();
    fs::remove_file(&first_source).unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    assert!(client.next_prepared(&staging).unwrap().is_none());
    let second_batch = batch(&client);
    assert_eq!(
        client
            .transfer(request(
                json!({"op":"link_resource","batch_id":second_batch,
                "item_id":"selected","asset":"asset","resource":"original","modified_ms":1})
            ))
            .unwrap(),
        json!(false)
    );
    assert_eq!(
        client
            .enqueue(resource(&fresh_source, Some(&second_batch)))
            .unwrap(),
        id
    );
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(
        prepared.request.content_blake3,
        blake3::hash(b"87654321").to_hex().to_string()
    );
}
#[test]
fn automatic_retry_without_prepared_parts_can_refresh_its_source() {
    let root = tempfile::tempdir().unwrap();
    let first_source = root.path().join("first-photo");
    let fresh_source = root.path().join("fresh-photo");
    fs::write(&first_source, b"12345678").unwrap();
    fs::write(&fresh_source, b"87654321").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let id = client.enqueue(resource(&first_source, None)).unwrap();
    fs::remove_file(&first_source).unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    assert!(client.next_prepared(&staging).unwrap().is_none());
    assert!(client.needs_resource("asset", "original", 1).unwrap());
    assert_eq!(client.enqueue(resource(&fresh_source, None)).unwrap(), id);
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(
        prepared.request.content_blake3,
        blake3::hash(b"87654321").to_hex().to_string()
    );
}
#[test]
fn retrying_a_batch_reexports_an_original_whose_staged_copy_is_missing() {
    let root = tempfile::tempdir().unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let batch = batch(&client);
    let input = resource(&source, Some(&batch));
    let id = client.enqueue(input.clone()).unwrap();
    client
        .transfer(request(
            json!({"op":"set_item","batch_id":batch,"item_id":"selected",
        "state":"queued","error":null}),
        ))
        .unwrap();

    fs::remove_file(&source).unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());
    assert!(client
        .transfer(request(json!({"op":"next_pending_item"})))
        .unwrap()
        .is_null());
    client
        .transfer(request(json!({"op":"retry_batch","batch_id":batch})))
        .unwrap();
    assert_eq!(
        client
            .transfer(request(json!({"op":"next_pending_item"})))
            .unwrap()["id"],
        "selected"
    );
    assert!(client.next_prepared(&staging).unwrap().is_none());

    fs::write(&source, b"12345678").unwrap();
    assert_eq!(client.enqueue(input).unwrap(), id);
    assert_eq!(client.next_prepared(&staging).unwrap().unwrap().job_id, id);
}

#[test]
fn replacing_a_failed_export_reclaims_the_old_staged_copy() {
    let root = tempfile::tempdir().unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    PrivateDirectory::create(&staging).unwrap();
    let sources = staging.join("sources");
    fs::create_dir(&sources).unwrap();
    let first_source = sources.join("first.jpg");
    let fresh_source = sources.join("fresh.jpg");
    fs::write(&first_source, b"12345678").unwrap();
    fs::write(&fresh_source, b"12345678").unwrap();

    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let mut input = resource(&first_source, None);
    input.remove_source_after_prepare = true;
    let id = client.enqueue(input.clone()).unwrap();
    let obstruction = staging.join(&id);
    fs::write(&obstruction, b"cannot create prepared parts here").unwrap();
    assert!(client.next_prepared(&staging).is_err());
    assert!(first_source.is_file());

    fs::remove_file(&obstruction).unwrap();
    input.file_path = fresh_source.to_str().unwrap().to_owned();
    assert_eq!(client.enqueue(input).unwrap(), id);
    assert!(!first_source.exists());
    assert!(fresh_source.is_file());
    assert_eq!(client.next_prepared(&staging).unwrap().unwrap().job_id, id);
    assert!(!fresh_source.exists());
}

#[test]
fn failed_part_preparation_cleans_up_its_new_generation() {
    let root = tempfile::tempdir().unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let source = root.path().join("unreadable-media");
    fs::create_dir(&source).unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let id = client.enqueue(resource(&source, None)).unwrap();

    assert!(client.next_prepared(&staging).is_err());
    assert_eq!(job_state(&client, &id), "retry_wait");
    assert!(source.is_dir());
    // Preparation creates the generation before the source read fails.
    assert!(fs::read_dir(staging.join(id)).unwrap().next().is_none());
}

#[test]
fn linking_failed_prepared_work_retries_its_existing_parts() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let first_batch = batch(&client);
    let id = client
        .enqueue(resource(&source, Some(&first_batch)))
        .unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let first = client.next_prepared(&staging).unwrap().unwrap();
    fail_upload(&client, &id, "upload rejected", false);
    let second_batch = batch(&client);
    assert_eq!(
        client
            .transfer(request(
                json!({"op":"link_resource","batch_id":second_batch,
                "item_id":"selected","asset":"asset","resource":"original","modified_ms":1})
            ))
            .unwrap(),
        json!(true)
    );
    let next = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(first.generation_id, next.generation_id);
}
#[test]
fn receipt_is_atomic_and_thumbnail_failure_does_not_erase_original_success() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let b = batch(&client);
    let input = resource(&source, Some(&b));
    let id = client.enqueue(input.clone()).unwrap();
    bind_for_receipts(&client);
    let mut receipt = json!({"op":"receipt","job_id":id,"asset_id":Uuid::new_v4(),
        "resource_id":Uuid::new_v4(),"content_blake3":blake3::hash(b"12345678").to_hex().to_string()});
    assert!(matches!(
        client.transfer(request(receipt.clone())),
        Err(ClientError::InvalidContract(message)) if message == "receipt has no prepared upload"
    ));
    let job = client
        .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
        .unwrap()
        .unwrap();
    receipt["content_blake3"] = json!("wrong");
    assert!(client.transfer(request(receipt.clone())).is_err());
    assert_eq!(job_state(&client, &id), "ready");
    assert!(job
        .local_parts
        .iter()
        .all(|part| Path::new(&part.path).is_file()));
    receipt["content_blake3"] = json!(job.request.content_blake3);
    client.transfer(request(receipt)).unwrap();
    assert!(job
        .local_parts
        .iter()
        .all(|part| !Path::new(&part.path).exists()));
    fail_upload(&client, &id, "late transport error", true);
    let mut thumbnail = input;
    thumbnail.source_resource_id = "thumbnail".into();
    thumbnail.role = "thumbnail".into();
    let thumb = client.enqueue(thumbnail).unwrap();
    fail_upload(&client, &thumb, "thumbnail failed", true);
    let snapshot = current_presentation(&client);
    let items = &snapshot["items"];
    assert_eq!(items[0]["resources"], 2);
    assert_eq!(items[0]["complete"], 1);
    assert_eq!(items[0]["originals_complete"], 1);
    assert_eq!(items[0]["upload_error"], "thumbnail failed");
    assert_eq!(job_state(&client, &id), "complete");

    let mut companion = resource(&source, Some(&b));
    companion.source_resource_id = "companion".into();
    let companion = client.enqueue(companion).unwrap();
    fail_upload(&client, &companion, "companion failed", true);
    client
        .transfer(request(
            json!({"op":"gallery","command":{"op":"declare_resources",
            "source_id":"asset","modified_ms":1,"originals":2}}),
        ))
        .unwrap();
    let snapshot = current_presentation(&client);
    let item = &snapshot["items"][0];
    assert_eq!(item["resources"], 3);
    assert_eq!(item["originals_expected"], 2);
    // The report uses the first errored link in the (batch, item, job) key order.
    let first_error = if thumb < companion {
        "thumbnail failed"
    } else {
        "companion failed"
    };
    assert_eq!(item["upload_error"], first_error);
}

#[test]
fn completed_receipt_retries_cleanup_without_replacing_saved_identity() {
    let root = tempfile::tempdir().unwrap();
    let db = root.path().join("client.sqlite");
    let source = root.path().join("photo");
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(&db, config()).unwrap();
    let id = client.enqueue(resource(&source, None)).unwrap();
    let job = client.next_prepared(&staging).unwrap().unwrap();
    client
        .transfer(request(
            json!({"op":"bind","server":"https://backup.example",
        "account_id":Uuid::new_v4(),"device_id":Uuid::new_v4()}),
        ))
        .unwrap();

    let generation = staging.join(&id).join(&job.generation_id);
    let held = generation.with_file_name("held-generation");
    fs::rename(&generation, &held).unwrap();
    let unrelated = root.path().join("unrelated");
    fs::create_dir(&unrelated).unwrap();
    let sentinel = unrelated.join("00000000.part");
    fs::write(&sentinel, b"unrelated bytes").unwrap();
    std::os::unix::fs::symlink(&unrelated, &generation).unwrap();

    let receipt = json!({"op":"receipt","job_id":id,"asset_id":Uuid::new_v4(),
        "resource_id":Uuid::new_v4(),"content_blake3":job.request.content_blake3});
    client.transfer(request(receipt.clone())).unwrap();
    assert_eq!(job_state(&client, &id), "complete");
    assert_eq!(fs::read(&sentinel).unwrap(), b"unrelated bytes");
    assert!(held.join("00000000.part").exists());
    {
        let mut connection = client.lock_connection().unwrap();
        connection
            .execute("UPDATE jobs SET updated_at_ms=-1 WHERE id=?1", params![id])
            .unwrap();
        connection
            .execute(
                "UPDATE backup_receipts SET confirmed_at_ms=-1 WHERE job_id=?1",
                params![id],
            )
            .unwrap();
    }

    let mut conflicting = receipt.clone();
    conflicting["resource_id"] = json!(Uuid::new_v4());
    assert!(client.transfer(request(conflicting)).is_err());
    client.transfer(request(receipt.clone())).unwrap();
    assert_eq!(mark_uploading(&client, &id).unwrap(), Value::Null);
    drop(client);

    fs::remove_file(&generation).unwrap();
    fs::rename(&held, &generation).unwrap();
    let reopened = Client::open(&db, config()).unwrap();
    assert!(!generation.exists());
    assert_eq!(fs::read(&sentinel).unwrap(), b"unrelated bytes");
    assert_eq!(job_state(&reopened, &id), "complete");
    let saved: (String, i64, i64) = reopened
        .lock_connection()
        .unwrap()
        .query_row(
            "SELECT r.resource_id,r.confirmed_at_ms,j.updated_at_ms FROM backup_receipts r
         JOIN jobs j ON j.id=r.job_id WHERE j.id=?1",
            params![id],
            |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
        )
        .unwrap();
    assert_eq!(
        saved,
        (receipt["resource_id"].as_str().unwrap().into(), -1, -1)
    );
}

#[test]
fn transfer_contract_rejects_unknown_fields_and_unsupported_identity() {
    assert!(serde_json::from_value::<TransferCommand>(json!({
        "op":"presentation_snapshot_if_changed","unknown":true
    }))
    .is_err());
    assert!(serde_json::from_value::<TransferCommand>(json!({
        "op":"has_pending_upload","job_id":Uuid::new_v4()
    }))
    .is_err());
    assert!(serde_json::from_value::<TransferCommand>(json!({
        "op":"mark_uploading","job_id":Uuid::new_v4(),"upload_id":"unexpected"
    }))
    .is_err());
    let root = tempfile::tempdir().unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    assert!(matches!(
        mark_uploading(&client, &Uuid::new_v4().to_string()),
        Err(ClientError::NotFound)
    ));
    let mut unsupported = request(json!({"op":"presentation_snapshot_if_changed"}));
    unsupported.state_epoch = "fixture-state-epoch".into();
    assert!(client.transfer(unsupported).is_err());
}

#[test]
fn transfer_contract_rejects_retired_unpaged_reads() {
    for command in [
        json!({"op":"batches"}),
        json!({"op":"items","batch_id":Uuid::new_v4()}),
        json!({"op":"automatic_uploads"}),
    ] {
        let request = json!({"product":MOBILE_PRODUCT,"application_version":MOBILE_APPLICATION_VERSION,
            "revision":MOBILE_REVISION,"state_epoch":MOBILE_STATE_EPOCH,"command":command});
        assert!(serde_json::from_value::<TransferRequest>(request).is_err());
    }
}
#[test]
fn declared_multiresource_completeness_and_manual_override_are_precise() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let b = batch(&client);
    let gallery = |command: Value| {
        client
            .transfer(request(json!({"op":"gallery","command":command})))
            .unwrap()
    };
    gallery(json!({"op":"begin_catalog"}));
    gallery(
        json!({"op":"catalog","items":[{"source_id":"asset","name":"Live Photo","media_kind":"photo","album_id":"a","created_ms":1,"modified_ms":1,"size":8,"descriptor":"{}"}]}),
    );
    gallery(json!({"op":"finish_catalog"}));
    gallery(json!({"op":"declare_resources","source_id":"asset","modified_ms":1,"originals":2}));
    gallery(json!({"op":"exclude","source_id":"asset","excluded":true}));
    let input = resource(&source, Some(&b));
    let id = client.enqueue(input.clone()).unwrap();
    assert_eq!(
        client
            .transfer(request(json!({"op":"active","job_id":id})))
            .unwrap(),
        true
    );
    let account = Uuid::new_v4();
    let device = Uuid::new_v4();
    client.transfer(request(json!({"op":"bind","server":"https://backup.example","account_id":account,"device_id":device}))).unwrap();
    assert!(client.transfer(request(json!({"op":"bind","server":"https://backup.example","account_id":Uuid::new_v4(),"device_id":device}))).is_err());
    let job = client
        .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
        .unwrap()
        .unwrap();
    let details = || gallery(json!({"op":"local_items","source_ids":["asset"]}));
    let unbacked = || gallery(json!({"op":"local_index_page","unbacked":true}))["rows"].take();
    let assert_unbacked_asset = || {
        let rows = unbacked();
        assert_eq!(rows.as_array().unwrap().len(), 1);
        assert_eq!(rows[0]["source_id"], "asset");
    };
    mark_uploading(&client, &id).unwrap();
    assert_eq!(details()[0]["backup_state"], "uploading");
    assert_unbacked_asset();
    client.transfer(request(json!({"op":"receipt","job_id":id,"asset_id":Uuid::new_v4(),"resource_id":Uuid::new_v4(),"content_blake3":job.request.content_blake3}))).unwrap();
    assert_eq!(details()[0]["backup_state"], "queued");
    assert_unbacked_asset();
    let mut motion = input;
    motion.source_resource_id = "motion".into();
    motion.role = "resource-9".into();
    let motion_id = client.enqueue(motion).unwrap();
    fail_upload(&client, &motion_id, "resource missing", false);
    assert_eq!(details()[0]["backup_state"], "failed");
    assert_unbacked_asset();
    client
        .transfer(request(json!({"op":"retry_batch","batch_id":b})))
        .unwrap();
    let motion = client
        .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
        .unwrap()
        .unwrap();
    client.transfer(request(json!({"op":"receipt","job_id":motion_id,"asset_id":Uuid::new_v4(),"resource_id":Uuid::new_v4(),"content_blake3":motion.request.content_blake3}))).unwrap();
    client.transfer(request(json!({"op":"set_item","batch_id":b,"item_id":"selected","state":"queued","error":null}))).unwrap();
    assert_eq!(details()[0]["backup_state"], "complete");
    assert_eq!(unbacked(), json!([]));
    client.transfer(request(json!({"op":"set_item","batch_id":b,"item_id":"selected","state":"blocked","error":"thumbnail export failed"}))).unwrap();
    assert_eq!(details()[0]["backup_state"], "original_complete");
    assert_unbacked_asset();
    client.transfer(request(json!({"op":"set_item","batch_id":b,"item_id":"selected","state":"queued","error":null}))).unwrap();

    gallery(json!({"op":"begin_snapshot","sequence":0}));
    gallery(json!({"op":"snapshot_page","cursor":null,"items":[],"next_cursor":null}));
    assert_eq!(details()[0]["backup_state"], "unknown");
    assert_unbacked_asset();
}

#[test]
fn gallery_recognizes_new_and_legacy_ios_receipts() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let gallery = |command: Value| {
        client
            .transfer(request(json!({"op":"gallery","command":command})))
            .unwrap()
    };
    gallery(
        json!({"op":"patch_catalog","items":[{"source_id":"asset","name":"photo.jpg",
        "media_kind":"photo","album_id":"album","created_ms":1,"modified_ms":1,
        "size":8,"descriptor":"{}"}],"removed_source_ids":[]}),
    );
    gallery(json!({"op":"declare_resources","source_id":"asset","modified_ms":1,"originals":1}));
    bind_for_receipts(&client);
    let id = client.enqueue(resource(&source, None)).unwrap();
    let job = client
        .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
        .unwrap()
        .unwrap();
    let asset_id = "abcdef00-0000-0000-0000-000000000000";
    let resource_id = "abcdef01-0000-0000-0000-000000000000";
    let receipt = json!({"op":"receipt","job_id":id,
        "asset_id":asset_id.to_ascii_uppercase(),"resource_id":resource_id.to_ascii_uppercase(),
        "content_blake3":job.request.content_blake3});
    client.transfer(request(receipt.clone())).unwrap();
    let saved_ids: (String, String) = client
        .lock_connection()
        .unwrap()
        .query_row(
            "SELECT asset_id,resource_id FROM backup_receipts WHERE job_id=?1",
            params![id],
            |row| Ok((row.get(0)?, row.get(1)?)),
        )
        .unwrap();
    assert_eq!(
        (saved_ids.0.as_str(), saved_ids.1.as_str()),
        (asset_id, resource_id)
    );

    gallery(json!({"op":"begin_snapshot","sequence":0}));
    gallery(
        json!({"op":"snapshot_page","cursor":null,"next_cursor":null,"items":[{
            "asset_id":asset_id,"source_asset_id":"asset","media_kind":"photo","source_created_at_ms":1,
            "favorite":false,"archived":false,"trashed_at_ms":null,"tag_names":[],"resources":[{
                "resource_id":resource_id,"role":"primary","filename":"photo.jpg","mime_type":"image/jpeg",
                "content_size":8,"content_blake3":job.request.content_blake3,"storage_encoding":"plain-v1",
                "manifest_path":"/manifest","content_path":"/content","metadata":null
            }]
        }]}),
    );
    let assert_backed_up = || {
        let details = gallery(json!({"op":"local_items","source_ids":["asset"]}));
        assert_eq!(details[0]["backup_state"], "complete");
        let unbacked = gallery(json!({"op":"local_index_page","unbacked":true}));
        assert_eq!(unbacked["rows"], json!([]));
    };
    assert_backed_up();

    client.lock_connection().unwrap().execute(
        "UPDATE backup_receipts SET asset_id=upper(asset_id),resource_id=upper(resource_id) WHERE job_id=?1",
        params![id],
    ).unwrap();
    client.transfer(request(receipt)).unwrap();
    assert_backed_up();
}

#[test]
fn cancelled_thumbnail_keeps_a_backed_up_photo_out_of_the_unbacked_filter() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let batch = batch(&client);
    let gallery = |command: Value| {
        client
            .transfer(request(json!({"op":"gallery","command":command})))
            .unwrap()
    };
    gallery(
        json!({"op":"patch_catalog","items":[{"source_id":"asset","name":"photo.jpg",
        "media_kind":"photo","album_id":"album","created_ms":1,"modified_ms":1,
        "size":8,"descriptor":"{}"}],"removed_source_ids":[]}),
    );
    gallery(json!({"op":"declare_resources","source_id":"asset","modified_ms":1,"originals":1}));
    bind_for_receipts(&client);
    client.enqueue(resource(&source, Some(&batch))).unwrap();
    let original = client
        .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
        .unwrap()
        .unwrap();
    accept_receipt(&client, &original);
    let mut thumbnail = resource(&source, Some(&batch));
    thumbnail.source_resource_id = "thumbnail".into();
    thumbnail.role = "thumbnail".into();
    thumbnail.metadata_json = Some(json!({"source_size":8}).to_string());
    client.enqueue(thumbnail).unwrap();
    client
        .transfer(request(json!({"op":"set_item","batch_id":batch,
        "item_id":"selected","state":"queued","error":null})))
        .unwrap();

    let check = |state: &str, visible: bool| {
        let details = gallery(json!({"op":"local_items","source_ids":["asset"]}));
        assert_eq!(details[0]["backup_state"], state);
        let page = gallery(json!({"op":"local_index_page","unbacked":true}));
        assert_eq!(page["rows"].as_array().unwrap().len(), usize::from(visible));
    };
    check("queued", true);
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":batch})))
        .unwrap();
    check("complete", false);
    client
        .transfer(request(json!({"op":"retry_batch","batch_id":batch})))
        .unwrap();
    check("queued", true);
}

#[test]
fn audit_interrupted_upload_requires_failure_transition_on_same_client() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let b = batch(&client);
    let id = client.enqueue(resource(&source, Some(&b))).unwrap();
    client
        .transfer(request(json!({"op":"set_item", "batch_id":b,
        "item_id":"selected", "state":"queued", "error":null})))
        .unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    mark_uploading(&client, &id).unwrap();
    // An interrupted owner that skips fail_upload leaves this retained Client stuck.
    assert!(client.next_prepared(&staging).unwrap().is_none());
    client
        .transfer(request(json!({"op":"retry_batch", "batch_id":b})))
        .unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());
    assert_eq!(job_state(&client, &id), "uploading");
    assert!(client
        .transfer(request(json!({"op":"next_pending_item"})))
        .unwrap()
        .is_null());
    // Cleanup must not reactivate a batch the user cancelled in the meantime.
    client
        .transfer(request(json!({"op":"cancel_batch", "batch_id":b})))
        .unwrap();
    fail_upload(&client, &id, "transfer interrupted", true);
    assert_eq!(
        client
            .transfer(request(json!({"op":"active", "job_id":id})))
            .unwrap(),
        json!(false)
    );
    assert!(client.next_prepared(&staging).unwrap().is_none());
    // Explicit retry reactivates the batch and reuses the same prepared generation.
    client
        .transfer(request(json!({"op":"retry_batch", "batch_id":b})))
        .unwrap();
    let resumed = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(resumed.job_id, id);
    assert_eq!(resumed.generation_id, prepared.generation_id);
    assert_eq!(fs::read(&source).unwrap(), b"12345678");
    println!("AUDIT_IOS_CANCEL_CACHED_CLIENT: uploading skipped after retry; fail_upload restores identical generation");
}

#[test]
fn http_failures_persist_server_wait_and_permanent_jobs_require_manual_retry() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let db = root.path().join("client.sqlite");
    let client = Client::open(&db, config()).unwrap();
    let selected = batch(&client);
    let id = client.enqueue(resource(&source, Some(&selected))).unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let generation = client
        .next_prepared(&staging)
        .unwrap()
        .unwrap()
        .generation_id;
    let before = now_ms();
    client.transfer(request(json!({"op":"fail_upload","job_id":id,"error":"429 busy","retryable":true,"retry_after_ms":120000}))).unwrap();
    let deadline: i64 = client
        .lock_connection()
        .unwrap()
        .query_row(
            "SELECT next_retry_ms FROM jobs WHERE id=?1",
            params![id],
            |r| r.get(0),
        )
        .unwrap();
    assert!(deadline >= before + 120000);
    drop(client);
    let client = Client::open(&db, config()).unwrap();
    assert!(
        client.next_prepared(&staging).unwrap().is_none(),
        "server wait survives restart"
    );
    client.transfer(request(json!({"op":"fail_upload","job_id":id,"error":"413 file too large","retryable":false,"retry_after_ms":120000}))).unwrap();
    let (state, deadline): (String, i64) = client
        .lock_connection()
        .unwrap()
        .query_row(
            "SELECT state,next_retry_ms FROM jobs WHERE id=?1",
            params![id],
            |r| Ok((r.get(0)?, r.get(1)?)),
        )
        .unwrap();
    assert_eq!((state, deadline), ("failed".into(), 0));
    assert!(
        client.next_prepared(&staging).unwrap().is_none(),
        "permanent failures do not retry automatically"
    );
    assert!(
        !client.needs_resource("asset", "original", 1).unwrap(),
        "automatic scans skip a permanent rejection"
    );
    assert_eq!(client.enqueue(resource(&source, None)).unwrap(), id);
    assert!(
        client.next_prepared(&staging).unwrap().is_none(),
        "a forced automatic enqueue cannot clear a permanent rejection"
    );

    client
        .transfer(request(json!({"op":"retry_batch","batch_id":selected})))
        .unwrap();
    assert_eq!(
        client
            .next_prepared(&staging)
            .unwrap()
            .unwrap()
            .generation_id,
        generation,
        "manual remedy reuses valid parts"
    );
}

#[test]
fn cancelling_and_restoring_a_batch_preserves_count_and_shared_automatic_work() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let selected = Uuid::new_v4().to_string();
    client.transfer(request(json!({"op":"create_batch","id":selected,"items":[{"id":"selected","source":"first"},{"id":"second","source":"second"}]}))).unwrap();
    let id = client.enqueue(resource(&source, Some(&selected))).unwrap();
    client.enqueue(resource(&source, None)).unwrap();
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":selected})))
        .unwrap();
    let snapshot = current_presentation(&client);
    let rows = &snapshot["batches"];
    assert_eq!(rows[0]["items"], 2);
    assert_eq!(rows[0]["cancelled"], true);
    assert_eq!(snapshot["items"], json!([]));
    assert_eq!(
        client
            .next_prepared(root.path().join(MOBILE_STAGING_DIRECTORY))
            .unwrap()
            .unwrap()
            .job_id,
        id,
        "automatic owner remains active"
    );
    client
        .transfer(request(json!({"op":"retry_batch","batch_id":selected})))
        .unwrap();
    assert_eq!(
        current_presentation(&client)["items"]
            .as_array()
            .unwrap()
            .len(),
        2
    );
    assert_eq!(
        client
            .transfer(request(json!({"op":"next_pending_item"})))
            .unwrap()["batch_id"],
        selected
    );
}

#[test]
fn automatic_enqueue_after_export_cannot_reactivate_an_excluded_asset() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    // A scanner has checked exclusion, then exports outside the database lock.
    assert_eq!(
        client
            .gallery(
                serde_json::from_value(json!({
                    "op":"is_excluded", "source_id":"asset"
                }))
                .unwrap()
            )
            .unwrap(),
        false
    );
    client
        .gallery(
            serde_json::from_value(json!({
                "op":"exclude", "source_id":"asset", "excluded":true
            }))
            .unwrap(),
        )
        .unwrap();
    let id = client.enqueue(resource(&source, None)).unwrap();
    assert_eq!(
        client
            .transfer(request(json!({"op":"active", "job_id":id})))
            .unwrap(),
        false
    );
    assert!(client.next_prepared(&staging).unwrap().is_none());
    // Explicit manual selection still overrides automatic exclusion.
    let selected = batch(&client);
    assert_eq!(
        client.enqueue(resource(&source, Some(&selected))).unwrap(),
        id
    );
    assert_eq!(client.next_prepared(&staging).unwrap().unwrap().job_id, id);
    client
        .transfer(request(json!({"op":"cancel_batch", "batch_id":selected})))
        .unwrap();
    // Repeated scanner delivery must not restore the automatic ownership either.
    assert_eq!(client.enqueue(resource(&source, None)).unwrap(), id);
    assert_eq!(
        client
            .transfer(request(json!({"op":"active", "job_id":id})))
            .unwrap(),
        false
    );
    assert!(client.next_prepared(&staging).unwrap().is_none());
}

#[test]
fn excluded_completed_thumbnail_refresh_cannot_restore_automatic_ownership() {
    let root = tempfile::tempdir().unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let source = root.path().join("thumbnail.jpg");
    fs::write(&source, b"old-data").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let mut input = resource(&source, None);
    input.role = "thumbnail".into();
    input.source_resource_id = "thumbnail".into();
    input.metadata_json = Some(json!({"source_size": 8}).to_string());
    let id = client.enqueue(input.clone()).unwrap();
    let prepared = client.next_prepared(&staging).unwrap().unwrap();
    client
        .transfer(request(
            json!({"op":"bind","server":"https://backup.example",
        "account_id":Uuid::new_v4(),"device_id":Uuid::new_v4()}),
        ))
        .unwrap();
    client
        .transfer(request(json!({"op":"receipt","job_id":id,
        "asset_id":Uuid::new_v4(),"resource_id":Uuid::new_v4(),
        "content_blake3":prepared.request.content_blake3})))
        .unwrap();
    client
        .transfer(request(json!({"op":"gallery","command":{
        "op":"exclude","source_id":"asset","excluded":true}})))
        .unwrap();
    // Re-enqueueing unchanged completed content must preserve its receipt.
    assert_eq!(client.enqueue(input.clone()).unwrap(), id);
    assert_eq!(job_state(&client, &id), "complete");
    let receipts: i64 = client
        .lock_connection()
        .unwrap()
        .query_row(
            "SELECT COUNT(*) FROM backup_receipts WHERE job_id=?1",
            [&id],
            |row| row.get(0),
        )
        .unwrap();
    assert_eq!(receipts, 1);
    // The export in flight can produce a same-length thumbnail of a changed parent.
    fs::write(&source, b"new-data").unwrap();
    input.metadata_json = Some(json!({"source_size": 9}).to_string());
    assert_eq!(client.enqueue(input.clone()).unwrap(), id);
    assert_eq!(
        client
            .transfer(request(json!({"op":"active","job_id":id})))
            .unwrap(),
        false
    );
    assert!(client.next_prepared(&staging).unwrap().is_none());
    // Manual ownership is independent of the exclusion and can upload the refresh.
    let selected = batch(&client);
    input.batch_id = Some(selected.clone());
    input.batch_item_id = Some("selected".into());
    assert_eq!(client.enqueue(input).unwrap(), id);
    let refreshed = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(
        refreshed.request.content_blake3,
        blake3::hash(b"new-data").to_hex().to_string()
    );
    client
        .transfer(request(json!({"op":"cancel_batch","batch_id":selected})))
        .unwrap();
    assert_eq!(
        client
            .transfer(request(json!({"op":"active","job_id":id})))
            .unwrap(),
        false
    );
}

#[test]
fn newer_version_completion_preserves_original_generation_for_delayed_retry() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"oldbytes").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    client.transfer(request(json!({"op":"bind","server":"https://backup.example","account_id":Uuid::new_v4(),"device_id":Uuid::new_v4()}))).unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let old = client.enqueue(resource(&source, None)).unwrap();
    let old_prepared = client.next_prepared(&staging).unwrap().unwrap();
    mark_uploading(&client, &old).unwrap();
    fail_upload(&client, &old, "completion response lost", true);
    fs::write(&source, b"newbytes").unwrap();
    let mut input = resource(&source, None);
    input.modified_ms = 2;
    let new = client.enqueue(input).unwrap();
    let new_prepared = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(new_prepared.job_id, new);
    client.transfer(request(json!({"op":"receipt","job_id":new,"asset_id":Uuid::new_v4(),"resource_id":Uuid::new_v4(),"content_blake3":new_prepared.request.content_blake3}))).unwrap();
    // Reopen through the public API to exercise a restart during the retry delay.
    drop(client);
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    std::thread::sleep(std::time::Duration::from_millis(2100));
    let retry = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(retry.job_id, old);
    assert_eq!(
        retry.request.content_blake3,
        old_prepared.request.content_blake3
    );
    assert_ne!(
        retry.request.content_blake3,
        new_prepared.request.content_blake3
    );
    assert_eq!(retry.generation_id, old_prepared.generation_id);
    assert_ne!(retry.generation_id, new_prepared.generation_id);
    assert_eq!(
        serde_json::to_value(&retry).unwrap(),
        serde_json::to_value(&old_prepared).unwrap()
    );
}

#[test]
fn missing_cache_reconstruction_preserves_operation_across_restart_and_config_change() {
    let root = tempfile::tempdir().unwrap();
    let database = root.path().join("client.sqlite");
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(&database, config()).unwrap();
    let id = client.enqueue(resource(&source, None)).unwrap();
    let original = client.next_prepared(&staging).unwrap().unwrap();
    fs::remove_file(&original.local_parts[0].path).unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());
    assert!(client.needs_resource("asset", "original", 1).unwrap());
    drop(client);
    let mut changed_config = config();
    changed_config.part_size = 3;
    let client = Client::open(&database, changed_config.clone()).unwrap();
    let fresh_source = root.path().join("fresh.jpg");
    fs::write(&fresh_source, b"12345678").unwrap();
    assert_eq!(client.enqueue(resource(&fresh_source, None)).unwrap(), id);
    drop(client);
    let client = Client::open(&database, changed_config).unwrap();
    let rebuilt = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(
        serde_json::to_value(&rebuilt).unwrap(),
        serde_json::to_value(&original).unwrap()
    );
    for part in &rebuilt.local_parts {
        assert_eq!(
            fs::read(&part.path).unwrap(),
            if part.index == 0 { b"1234" } else { b"5678" }
        );
    }
    drop(client);
    let client = Client::open(&database, config()).unwrap();
    assert_eq!(
        client
            .next_prepared(&staging)
            .unwrap()
            .unwrap()
            .generation_id,
        original.generation_id
    );
}

#[test]
fn missing_cache_with_changed_manifest_creates_a_new_operation() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let original_input = resource(&source, None);
    client.enqueue(original_input.clone()).unwrap();
    let original = client.next_prepared(&staging).unwrap().unwrap();
    fs::remove_file(&original.local_parts[0].path).unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());
    let mut changed = original_input;
    changed.filename = "renamed.jpg".into();
    assert_eq!(client.enqueue(changed).unwrap(), original.job_id);
    let rebuilt = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(
        rebuilt.request.content_blake3,
        original.request.content_blake3
    );
    assert_ne!(rebuilt.generation_id, original.generation_id);
    assert_eq!(rebuilt.request.filename, "renamed.jpg");
}

#[test]
fn missing_cache_of_empty_source_uses_current_chunks_for_larger_replacement() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    fs::write(&source, b"").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let input = resource(&source, None);
    let id = client.enqueue(input.clone()).unwrap();
    let original = client.next_prepared(&staging).unwrap().unwrap();
    fs::remove_file(&original.local_parts[0].path).unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());
    // Source metadata may remain the same while a fresh export changes length.
    fs::write(&source, vec![42_u8; 5000]).unwrap();
    assert_eq!(client.enqueue(input).unwrap(), id);
    let replacement = client.next_prepared(&staging).unwrap().unwrap();
    assert_ne!(replacement.generation_id, original.generation_id);
    assert_eq!(replacement.request.content_size, 5000);
    assert_eq!(replacement.request.parts.len(), 1250);
}

#[test]
fn failed_cache_reconstruction_accepts_a_later_fresh_source() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    let id = client.enqueue(resource(&source, None)).unwrap();
    let original = client.next_prepared(&staging).unwrap().unwrap();
    fs::remove_file(&original.local_parts[0].path).unwrap();
    assert!(client.next_prepared(&staging).unwrap().is_none());
    assert_eq!(
        client
            .enqueue(resource(&root.path().join("missing.jpg"), None))
            .unwrap(),
        id
    );
    assert!(client.next_prepared(&staging).unwrap().is_none());
    assert!(client.needs_resource("asset", "original", 1).unwrap());
    let fresh = root.path().join("fresh.jpg");
    fs::write(&fresh, b"12345678").unwrap();
    assert_eq!(client.enqueue(resource(&fresh, None)).unwrap(), id);
    let recovered = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(recovered.generation_id, original.generation_id);
    assert_eq!(
        serde_json::to_value(&recovered.request).unwrap(),
        serde_json::to_value(&original.request).unwrap()
    );
}

#[test]
fn android_selection_uses_current_media_version_for_deduplication() {
    let root = tempfile::tempdir().unwrap();
    let source = root.path().join("photo.jpg");
    fs::write(&source, b"12345678").unwrap();
    let client = Client::open(root.path().join("client.sqlite"), config()).unwrap();
    client
        .transfer(request(
            json!({"op":"bind","server":"https://backup.example",
        "account_id":Uuid::new_v4(),"device_id":Uuid::new_v4()}),
        ))
        .unwrap();
    let old_id = client.enqueue(resource(&source, None)).unwrap();
    let staging = root.path().join(MOBILE_STAGING_DIRECTORY);
    let old = client.next_prepared(&staging).unwrap().unwrap();
    client
        .transfer(request(json!({"op":"receipt","job_id":old_id,
        "asset_id":Uuid::new_v4(),"resource_id":Uuid::new_v4(),
        "content_blake3":old.request.content_blake3})))
        .unwrap();
    let selection = batch(&client);
    let link = |modified_ms| {
        client
            .transfer(request(json!({"op":"link_resource",
        "batch_id":selection,"item_id":"selected","asset":"asset",
        "resource":"original","modified_ms":modified_ms,"source_size":8})))
            .unwrap()
    };
    // An unchanged selection correctly reuses the completed receipt.
    assert_eq!(link(1), json!(true));
    // The user edits a queued photo before preparation, retaining its byte count.
    fs::write(&source, b"87654321").unwrap();
    assert_eq!(
        link(1),
        json!(true),
        "the stale descriptor incorrectly reuses old bytes"
    );
    assert_eq!(
        link(2),
        json!(false),
        "the current media timestamp requires new work"
    );
    let mut current = resource(&source, Some(&selection));
    current.modified_ms = 2;
    let new_id = client.enqueue(current).unwrap();
    assert_ne!(new_id, old_id);
    let new = client.next_prepared(&staging).unwrap().unwrap();
    assert_eq!(
        new.request.content_blake3,
        blake3::hash(b"87654321").to_hex().to_string()
    );
    assert_ne!(new.request.content_blake3, old.request.content_blake3);
    assert_eq!(
        link(2),
        json!(true),
        "the newly staged version remains deduplicated"
    );
}
