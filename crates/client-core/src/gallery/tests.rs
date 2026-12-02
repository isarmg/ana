use super::*;
use crate::{
    ClientConfig, MOBILE_APPLICATION_VERSION, MOBILE_PRODUCT, MOBILE_REVISION, MOBILE_STATE_EPOCH,
};
use std::path::Path;
use uuid::Uuid;
fn open(path: &Path) -> Client {
    Client::open(
        path,
        ClientConfig {
            product: MOBILE_PRODUCT.into(),
            application_version: MOBILE_APPLICATION_VERSION.into(),
            revision: MOBILE_REVISION,
            state_epoch: MOBILE_STATE_EPOCH.into(),
            part_size: 4,
        },
    )
    .unwrap()
}
fn call(client: &Client, command: Value) -> Result<Value, ClientError> {
    transfer(client, json!({"op":"gallery","command":command}))
}
fn transfer(client: &Client, command: Value) -> Result<Value, ClientError> {
    let request = serde_json::from_value(json!({
        "product": MOBILE_PRODUCT, "application_version": MOBILE_APPLICATION_VERSION,
        "revision": MOBILE_REVISION, "state_epoch": MOBILE_STATE_EPOCH, "command": command,
    }))?;
    client.transfer(request)
}
fn transfer_snapshot(client: &Client, known_revision: Option<&str>) -> Value {
    transfer(
        client,
        json!({"op":"presentation_snapshot_if_changed","known_revision":known_revision}),
    )
    .unwrap()
}

fn asset(id: Uuid, favorite: bool) -> Value {
    json!({"asset_id":id,"source_asset_id":"local","media_kind":"photo","source_created_at_ms":1,"favorite":favorite,"archived":false,"trashed_at_ms":null,"tag_names":[],"resources":[]})
}
fn resource_asset(id: Uuid, favorite: bool, digest: String) -> Value {
    let mut summary = asset(id, favorite);
    summary["resources"] = json!([{
        "resource_id":Uuid::from_u128(4),"role":"primary","filename":"photo.jpg",
        "mime_type":"image/jpeg","content_size":5,"content_blake3":digest,
        "storage_encoding":"plain-v1","metadata":null,
        "manifest_path":"/v1/resources/fixture/manifest","content_path":"/v1/resources/fixture/content"
    }]);
    summary
}
fn event(sequence: i64, id: Uuid) -> Value {
    json!({"sequence":sequence,"entity_kind":"asset","entity_id":id,"operation":"upsert","changed_at_ms":1})
}
fn sync_page(start: i64, end: i64, events: Vec<Value>, assets: Value) -> Value {
    json!({"op":"apply_sync_page","expected_sequence":start,
        "page":{"next_sequence":end,"has_more":false,"events":events,"assets":assets}})
}

#[test]
fn identical_resource_declarations_keep_transfer_revision() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    let other_profile = open(&root.path().join("other.sqlite"));
    let declare = |originals| {
        call(&client, json!({"op":"declare_resources","source_id":"local","modified_ms":1,"originals":originals})).unwrap();
    };
    let stored_originals = || {
        client.lock_connection().unwrap().query_row(
            "SELECT originals FROM source_resource_sets WHERE source_id='local' AND modified_ms=1",
            params![],
            |row| row.get::<_, u32>(0),
        ).unwrap()
    };
    let origin = transfer_snapshot(&client, None);
    let other = transfer_snapshot(&other_profile, None);

    declare(1);
    let inserted = transfer_snapshot(&client, origin["revision"].as_str());
    assert_ne!(inserted["revision"], origin["revision"]);
    assert!(inserted["snapshot"].is_object());
    assert_eq!(stored_originals(), 1);

    declare(1);
    assert_eq!(
        transfer_snapshot(&client, inserted["revision"].as_str()),
        json!({"revision":inserted["revision"]})
    );

    declare(2);
    let updated = transfer_snapshot(&client, inserted["revision"].as_str());
    assert_ne!(updated["revision"], inserted["revision"]);
    assert!(updated["snapshot"].is_object());
    assert_eq!(stored_originals(), 2);
    assert_eq!(
        transfer_snapshot(&other_profile, other["revision"].as_str()),
        json!({"revision":other["revision"]})
    );
}

#[test]
fn cached_page_returns_saved_order_and_rejects_digestless_rows_without_writing() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    let first = Uuid::from_u128(3);
    let missing = Uuid::from_u128(2);
    let last = Uuid::from_u128(1);
    let first_summary = resource_asset(first, false, "a".repeat(64));
    let updated_first = resource_asset(first, true, "a".repeat(64));
    let last_summary = resource_asset(last, false, "b".repeat(64));
    call(
        &client,
        json!({"op":"save_page","query_key":"photos","cursor":null,"next_cursor":"next",
        "items":[first_summary,asset(missing,false),last_summary,updated_first]}),
    )
    .unwrap();
    client
        .lock_connection()
        .unwrap()
        .execute(
            "DELETE FROM gallery_assets WHERE asset_id = ?1",
            params![missing.to_string()],
        )
        .unwrap();

    let read = || {
        call(
            &client,
            json!({"op":"read_page","query_key":"photos","cursor":null}),
        )
    };
    assert_eq!(
        read().unwrap(),
        json!({"items":[updated_first,last_summary,updated_first],"next_cursor":"next"})
    );

    let mut digestless = updated_first;
    digestless["resources"][0]
        .as_object_mut()
        .unwrap()
        .remove("content_blake3");
    let old_bytes = digestless.to_string();
    client
        .lock_connection()
        .unwrap()
        .execute(
            "UPDATE gallery_assets SET summary=?1 WHERE asset_id=?2",
            params![old_bytes, first.to_string()],
        )
        .unwrap();
    assert!(matches!(read(), Err(ClientError::Serialization(_))));
    let mut connection = client.lock_connection().unwrap();
    let (cached_summary, next_cursor) = connection.query_row(
        "SELECT summary,next_cursor FROM gallery_assets,gallery_pages WHERE asset_id=?1 AND query_key='photos'",
        params![first.to_string()],
        |row| Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?)),
    ).unwrap();
    assert_eq!(cached_summary, old_bytes);
    assert_eq!(next_cursor, "next");
    drop(connection);

    call(
        &client,
        json!({"op":"save_page","query_key":"photos","items":[first_summary,last_summary],
            "next_cursor":"refreshed"}),
    )
    .unwrap();
    assert_eq!(
        read().unwrap(),
        json!({"items":[first_summary,last_summary],"next_cursor":"refreshed"})
    );
}

#[test]
fn invalid_resource_digest_leaves_cached_pages_and_sync_progress_unchanged() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    let first = Uuid::from_u128(1);
    let second = Uuid::from_u128(2);
    let original = resource_asset(first, false, "a".repeat(64));
    let update = resource_asset(first, true, "b".repeat(64));
    let invalid = resource_asset(second, true, "A".repeat(64));
    let read = || call(&client, json!({"op":"read_page","query_key":"photos"})).unwrap();
    let state = || call(&client, json!({"op":"state"})).unwrap();
    let invalid_digest = |result: Result<Value, ClientError>| {
        assert!(matches!(result, Err(ClientError::Serialization(error))
            if error.to_string().contains("invalid resource digest")));
    };

    call(&client, json!({"op":"begin_snapshot","sequence":10})).unwrap();
    let started = state();
    invalid_digest(call(
        &client,
        json!({"op":"snapshot_page",
        "items":[update,invalid],"next_cursor":"uncommitted"}),
    ));
    assert_eq!(state(), started);
    assert_eq!(
        client
            .lock_connection()
            .unwrap()
            .query_row("SELECT COUNT(*) FROM gallery_assets", params![], |row| row
                .get::<_, i64>(
                0
            ),)
            .unwrap(),
        0
    );

    call(&client, json!({"op":"snapshot_page","items":[original]})).unwrap();
    call(
        &client,
        json!({"op":"save_page","query_key":"photos","items":[original]}),
    )
    .unwrap();
    let complete = state();
    invalid_digest(call(
        &client,
        json!({"op":"save_page","query_key":"photos",
        "items":[update,invalid],"next_cursor":"uncommitted"}),
    ));
    invalid_digest(call(
        &client,
        sync_page(
            10,
            12,
            vec![event(11, first), event(12, second)],
            json!({(first.to_string()):update,(second.to_string()):invalid}),
        ),
    ));
    assert_eq!(state(), complete);
    assert_eq!(read(), json!({"items":[original],"next_cursor":null}));
}

#[test]
fn identical_cached_page_saves_keep_pinned_directory_and_transfer_reads_valid() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    let a_id = Uuid::from_u128(1);
    let b_id = Uuid::from_u128(0xab);
    let a = asset(a_id, false);
    let b = asset(b_id, false);
    let saved = [a.clone(), b.clone(), a.clone()];
    let save = |items: &[Value], next_cursor: Option<&str>| {
        assert_eq!(
            call(
                &client,
                json!({"op":"save_page","query_key":"photos","cursor":null,
                "items":items,"next_cursor":next_cursor})
            )
            .unwrap(),
            Value::Null
        );
    };
    let read = || {
        call(
            &client,
            json!({"op":"read_page","query_key":"photos","cursor":null}),
        )
        .unwrap()
    };
    let page = |revision: Option<&str>| {
        call(
            &client,
            json!({"op":"local_index_page","unbacked":false,"revision":revision}),
        )
        .unwrap()
    };

    save(&saved, None);
    let stored_ids: String = client
        .lock_connection()
        .unwrap()
        .query_row(
            "SELECT asset_ids FROM gallery_pages WHERE query_key='photos' AND cursor=''",
            params![],
            |row| row.get(0),
        )
        .unwrap();
    let legacy_ids = [a_id, b_id, a_id].map(|id| id.to_string());
    assert_eq!(stored_ids, serde_json::to_string(&legacy_ids).unwrap());
    let initial = page(None);
    let revision = initial["revision"].as_str().unwrap();
    assert_eq!(read(), json!({"items":saved,"next_cursor":null}));
    save(&saved, None);
    assert_eq!(read(), json!({"items":saved,"next_cursor":null}));
    assert_eq!(page(Some(revision)), json!({"rows":initial["rows"]}));
    assert_eq!(
        transfer_snapshot(&client, Some(revision)),
        json!({"revision":revision})
    );

    let favorite = asset(a_id, true);
    for (items, next_cursor) in [
        (saved, Some("next")),
        ([a.clone(), a, b.clone()], Some("next")),
        (
            [favorite.clone(), favorite.clone(), b.clone()],
            Some("next"),
        ),
        ([favorite.clone(), favorite, b], None),
    ] {
        let current = page(None);
        let revision = current["revision"].as_str().unwrap();
        save(&items, next_cursor);
        assert_eq!(read(), json!({"items":items,"next_cursor":next_cursor}));
        assert_eq!(page(Some(revision)), json!({"stale":true}));
        assert_ne!(
            transfer_snapshot(&client, Some(revision))["revision"],
            revision
        );
    }
}

#[test]
fn late_timeline_page_cannot_restore_a_deleted_cloud_asset() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    let id = Uuid::from_u128(1);
    let original = asset(id, false);
    let state = || call(&client, json!({"op":"state"})).unwrap();
    let save = |expected: Value| {
        call(
            &client,
            json!({"op":"save_page","query_key":"all","items":[original],
            "expected_state":{"state":expected}}),
        )
        .unwrap();
    };
    let read = || call(&client, json!({"op":"read_page","query_key":"all"})).unwrap();

    let uninitialized = state();
    save(uninitialized.clone());
    assert_eq!(read()["items"], json!([original]));
    call(&client, json!({"op":"begin_snapshot","sequence":0})).unwrap();
    save(uninitialized);
    assert!(read().is_null());
    call(&client, json!({"op":"snapshot_page","items":[original]})).unwrap();

    let before_delete = state();
    save(before_delete.clone());
    assert_eq!(read()["items"], json!([original]));
    let mut tombstone = event(1, id);
    tombstone["operation"] = json!("delete");
    call(
        &client,
        sync_page(0, 1, vec![tombstone], json!({(id.to_string()):null})),
    )
    .unwrap();
    save(before_delete);
    assert!(read().is_null());
    assert_eq!(
        client
            .lock_connection()
            .unwrap()
            .query_row("SELECT COUNT(*) FROM gallery_assets", params![], |row| row
                .get::<_, u64>(
                0
            ),)
            .unwrap(),
        0
    );
}

#[test]
fn snapshot_and_event_application_are_atomic_and_restartable() {
    let root = tempfile::tempdir().unwrap();
    let path = root.path().join("client.sqlite");
    let c = open(&path);
    let id = Uuid::from_u128(0xab);
    let second_id = Uuid::from_u128(0xcd);
    call(&c, json!({"op":"begin_snapshot","sequence":10})).unwrap();
    call(&c,json!({"op":"snapshot_page","cursor":null,"items":[asset(id,false)],"next_cursor":id.to_string()})).unwrap();
    drop(c);
    let c = open(&path);
    assert_eq!(
        call(&c, json!({"op":"state"})).unwrap()["snapshot_cursor"],
        id.to_string()
    );
    assert!(call(
        &c,
        json!({"op":"snapshot_page","cursor":null,"items":[],"next_cursor":null})
    )
    .is_err());
    call(
        &c,
        json!({"op":"snapshot_page","cursor":id.to_string(),"items":[],"next_cursor":null}),
    )
    .unwrap();
    call(&c,json!({"op":"save_page","query_key":"all","cursor":null,"next_cursor":null,"items":[asset(id,false)]})).unwrap();
    // Validate every summary before changing the cached rows or their revision.
    let events = vec![event(11, id), event(12, second_id)];
    let revision = transfer_snapshot(&c, None)["revision"].clone();
    for assets in [
        json!({(id.to_string()):asset(id,true),(second_id.to_string()):asset(id,true)}),
        json!({(id.to_string()):asset(id,true)}),
        json!({(id.to_string()):asset(id,true),(second_id.to_string().to_uppercase()):null}),
        json!({(id.to_string()):asset(id,true),(second_id.to_string()):null,(Uuid::nil().to_string()):null}),
        Value::Null,
    ] {
        assert!(call(&c, sync_page(10, 12, events.clone(), assets)).is_err());
    }
    assert_eq!(
        transfer_snapshot(&c, revision.as_str()),
        json!({"revision":revision})
    );
    assert_eq!(call(&c, json!({"op":"state"})).unwrap()["sequence"], 10);
    assert_eq!(
        call(
            &c,
            json!({"op":"read_page","query_key":"all","cursor":null})
        )
        .unwrap()["items"][0]["favorite"],
        false
    );
    assert!(call(&c, sync_page(10, 12, vec![], json!({}))).is_err());
    let mut tag_event = event(12, second_id);
    tag_event["entity_kind"] = json!("tag");
    call(
        &c,
        sync_page(
            10,
            13,
            vec![event(11, id), tag_event, event(13, id)],
            json!({(id.to_string()):asset(id,true)}),
        ),
    )
    .unwrap();
    assert!(call(
        &c,
        json!({"op":"read_page","query_key":"all","cursor":null})
    )
    .unwrap()
    .is_null());
    // A server event still advances its sequence and invalidates query membership
    // when a foreground page has already saved the exact same asset summary.
    call(
        &c,
        json!({"op":"save_page","query_key":"all","cursor":null,"next_cursor":null,
            "items":[asset(id,true)]}),
    )
    .unwrap();
    call(
        &c,
        sync_page(
            13,
            14,
            vec![event(14, id)],
            json!({(id.to_string()):asset(id,true)}),
        ),
    )
    .unwrap();
    assert_eq!(call(&c, json!({"op":"state"})).unwrap()["sequence"], 14);
    assert!(call(
        &c,
        json!({"op":"read_page","query_key":"all","cursor":null})
    )
    .unwrap()
    .is_null());

    let mut tombstone = event(15, id);
    tombstone["operation"] = json!("delete");
    call(
        &c,
        sync_page(14, 15, vec![tombstone], json!({(id.to_string()):null})),
    )
    .unwrap();
    assert_eq!(call(&c, json!({"op":"state"})).unwrap()["sequence"], 15);
    let mut conn = c.connection.lock().unwrap();
    assert_eq!(
        conn.query_row("SELECT COUNT(*) FROM gallery_assets", params![], |r| r
            .get::<_, i64>(0))
            .unwrap(),
        0
    );
}
#[test]
fn sync_compares_canonical_keys_in_uuid_byte_order() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    call(&client, json!({"op":"begin_snapshot","sequence":0})).unwrap();
    call(
        &client,
        json!({"op":"snapshot_page","items":[],"cursor":null,"next_cursor":null}),
    )
    .unwrap();

    let lower = Uuid::from_u128(0xff);
    let higher = Uuid::from_u128(0x100);
    call(
        &client,
        sync_page(
            0,
            3,
            vec![event(1, higher), event(2, lower), event(3, higher)],
            json!({(higher.to_string()):asset(higher,false),(lower.to_string()):asset(lower,true)}),
        ),
    )
    .unwrap();

    assert_eq!(call(&client, json!({"op":"state"})).unwrap()["sequence"], 3);
    let stored = client
        .lock_connection()
        .unwrap()
        .prepare("SELECT asset_id FROM gallery_assets ORDER BY asset_id")
        .unwrap()
        .query_map(params![], |row| row.get::<_, String>(0))
        .unwrap()
        .collect::<Result<Vec<_>, _>>()
        .unwrap();
    assert_eq!(stored, [lower.to_string(), higher.to_string()]);
}

#[test]
fn sync_applies_upserts_and_deletions_across_write_pages() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    call(&client, json!({"op":"begin_snapshot","sequence":0})).unwrap();
    let total = WRITE_PAGE_ROWS * 2 + 2;
    let ids: Vec<_> = (1..=total).map(|i| Uuid::from_u128(i as u128)).collect();
    let initial: Vec<_> = ids.iter().map(|&id| asset(id, false)).collect();
    call(
        &client,
        json!({"op":"snapshot_page","items":initial,"cursor":null,"next_cursor":null}),
    )
    .unwrap();

    let mut summaries = serde_json::Map::new();
    let mut kept = Vec::new();
    let mut events = Vec::new();
    for (i, &id) in ids.iter().enumerate() {
        let mut change = event((i + 1) as i64, id);
        let summary = if i % 2 == 0 {
            let summary = asset(id, true);
            kept.push(summary.clone());
            summary
        } else {
            change["operation"] = json!("delete");
            Value::Null
        };
        summaries.insert(id.to_string(), summary);
        events.push(change);
    }
    call(
        &client,
        sync_page(0, total as i64, events, Value::Object(summaries)),
    )
    .unwrap();
    assert_eq!(
        call(&client, json!({"op":"state"})).unwrap()["sequence"],
        total
    );
    let mut connection = client.lock_connection().unwrap();
    let stored = connection
        .prepare("SELECT summary FROM gallery_assets ORDER BY asset_id")
        .unwrap()
        .query_map(params![], |row| row.get::<_, String>(0))
        .unwrap()
        .map(|value| serde_json::from_str::<Value>(&value.unwrap()).unwrap())
        .collect::<Vec<_>>();
    assert_eq!(stored, kept);
}

#[test]
fn no_events_preserves_cached_pages_and_catalog_never_assumes_a_backup() {
    let root = tempfile::tempdir().unwrap();
    let c = open(&root.path().join("client.sqlite"));
    call(&c, json!({"op":"begin_snapshot","sequence":0})).unwrap();
    call(
        &c,
        json!({"op":"snapshot_page","cursor":null,"items":[],"next_cursor":null}),
    )
    .unwrap();
    call(
        &c,
        json!({"op":"save_page","query_key":"photos","cursor":null,"next_cursor":null,"items":[]}),
    )
    .unwrap();
    call(&c, sync_page(0, 0, vec![], json!({}))).unwrap();
    assert!(call(
        &c,
        json!({"op":"read_page","query_key":"photos","cursor":null})
    )
    .unwrap()
    .is_object());
    call(&c, json!({"op":"begin_catalog"})).unwrap();
    call(&c,json!({"op":"catalog","items":[{"source_id":"local","name":"photo","media_kind":"photo","album_id":"album","created_ms":2,"modified_ms":1,"size":8,"descriptor":"{}"}]})).unwrap();
    call(&c, json!({"op":"finish_catalog"})).unwrap();
    let unbacked = directory(&c, Some("album"), Some("photo"), true);
    assert_eq!(unbacked[0]["source_id"], "local");
    let details = call(
        &c,
        json!({"op":"local_items","source_ids":[unbacked[0]["source_id"]]}),
    )
    .unwrap();
    assert_eq!(details[0]["backup_state"], "unknown");
    call(
        &c,
        json!({"op":"exclude","source_id":"local","excluded":true}),
    )
    .unwrap();
    assert_eq!(
        call(&c, json!({"op":"is_excluded","source_id":"local"})).unwrap(),
        true
    );
    call(&c, json!({"op":"begin_catalog"})).unwrap();
    assert_eq!(
        directory(&c, None, None, false).as_array().unwrap().len(),
        1
    );
    call(&c, json!({"op":"finish_catalog"})).unwrap();
    assert!(directory(&c, None, None, false)
        .as_array()
        .unwrap()
        .is_empty());
}

#[test]
fn interrupted_catalog_scan_keeps_previous_page_until_finish() {
    let root = tempfile::tempdir().unwrap();
    let path = root.path().join("client.sqlite");
    let old = json!({"source_id":"old","name":"old","media_kind":"photo","album_id":"a","created_ms":1,"modified_ms":1,"size":8,"descriptor":"{}"});
    let new = json!({"source_id":"new","name":"new","media_kind":"photo","album_id":"a","created_ms":2,"modified_ms":2,"size":9,"descriptor":"{}"});
    let page = |client: &Client| directory(client, None, None, false);
    let c = open(&path);
    call(&c, json!({"op":"begin_catalog"})).unwrap();
    call(&c, json!({"op":"catalog","items":[old]})).unwrap();
    assert!(page(&c).as_array().unwrap().is_empty());
    call(&c, json!({"op":"finish_catalog"})).unwrap();
    assert_eq!(page(&c)[0]["source_id"], "old");
    call(&c, json!({"op":"begin_catalog"})).unwrap();
    // The interrupted scan restaged the committed row and discovered two additions.
    call(&c, json!({"op":"catalog","items":[old,new,local_asset(3)]})).unwrap();
    assert_eq!(page(&c).as_array().unwrap().len(), 1);
    assert_eq!(page(&c)[0]["source_id"], "old");
    drop(c);
    let c = open(&path);
    call(&c, json!({"op":"begin_catalog"})).unwrap();
    let recovered = page(&c);
    assert_eq!(recovered.as_array().unwrap().len(), 1);
    assert_eq!(recovered[0]["source_id"], "old");
    call(&c, json!({"op":"catalog","items":[new]})).unwrap();
    call(&c, json!({"op":"finish_catalog"})).unwrap();
    assert_eq!(page(&c).as_array().unwrap().len(), 1);
    assert_eq!(page(&c)[0]["source_id"], "new");
}

fn local_asset(index: usize) -> Value {
    json!({"source_id":format!("media-{index:06}"),"name":format!("photo-{index}"),
        "media_kind":if index.is_multiple_of(3) { "video" } else { "photo" },
        "album_id":if index.is_multiple_of(2) { "a" } else { "b" },
        "created_ms":index as i64,"modified_ms":index as i64,"size":8,"descriptor":"{}"})
}
fn ordered_index(c: &Client, mut filters: Value) -> Result<Value, ClientError> {
    filters["op"] = json!("local_index_page");
    let mut page = call(c, filters)?;
    assert!(
        page.get("next").is_none(),
        "this fixture should fit on one page"
    );
    let mut rows = page["rows"].take();
    // Stable sorting keeps the source-ID order SQLite supplied for timestamp ties.
    rows.as_array_mut()
        .unwrap()
        .sort_by_key(|row| std::cmp::Reverse(row["created_ms"].as_i64().unwrap()));
    Ok(rows)
}

fn directory(c: &Client, album: Option<&str>, kind: Option<&str>, unbacked: bool) -> Value {
    ordered_index(
        c,
        json!({"album":album,"media_kind":kind,"unbacked":unbacked}),
    )
    .unwrap()
}

#[test]
fn selected_sources_keep_gallery_filters_and_index_order() {
    let root = tempfile::tempdir().unwrap();
    let c = open(&root.path().join("client.sqlite"));
    let mut visible = [4, 6, 9, 12, 18, 30, 36].map(local_asset);
    visible[3]["created_ms"] = json!(20);
    visible[4]["created_ms"] = json!(20);
    call(
        &c,
        json!({"op":"patch_catalog","items":visible,"removed_source_ids":[]}),
    )
    .unwrap();
    call(
        &c,
        json!({"op":"patch_catalog","items":[],"removed_source_ids":["media-000030"]}),
    )
    .unwrap();
    call(
        &c,
        json!({"op":"catalog","items":[visible[3],local_asset(24)]}),
    )
    .unwrap();
    c.lock_connection().unwrap().execute_batch(
        "INSERT INTO jobs(id,source_asset_id,source_resource_id,media_kind,role,file_path,filename,mime_type,
                          source_created_at_ms,modified_ms,source_size,state,updated_at_ms)
         VALUES ('done','media-000018','video','video','primary','/fixture','video.mp4','video/mp4',20,18,8,'complete',20);
         INSERT INTO source_resource_sets VALUES ('media-000018',18,1);
         INSERT INTO backup_receipts VALUES ('done','asset','resource','digest',20,'https://example.com','account','device');",
    ).unwrap();
    let ids = [
        "missing",
        "media-000006",
        "media-000018",
        "media-000012",
        "media-000012",
        "media-000004",
        "media-000009",
        "media-000024",
        "media-000030",
    ];
    let selected = |unbacked| {
        ordered_index(
            &c,
            json!({"album":"a","media_kind":"video","unbacked":unbacked,"source_ids":ids}),
        )
        .unwrap()
    };
    let all = directory(&c, Some("a"), Some("video"), false);
    assert_eq!(all[0]["source_id"], "media-000036");
    let matching = selected(false);
    assert_eq!(matching, json!(&all.as_array().unwrap()[1..]));
    assert_eq!(matching[0]["source_id"], "media-000012");
    assert_eq!(matching[1]["source_id"], "media-000018");
    assert_eq!(matching[2]["source_id"], "media-000006");
    assert_eq!(selected(true), json!([matching[0], matching[2]]));
    assert_eq!(
        ordered_index(
            &c,
            json!({"album":"a","media_kind":"video","unbacked":false,"source_ids":null}),
        )
        .unwrap(),
        all
    );

    let query = format!("EXPLAIN QUERY PLAN {}", LOCAL_QUERIES.index_paging.selected);
    let mut connection = c.lock_connection().unwrap();
    let mut statement = connection
        .prepare(sqlx::AssertSqlSafe(query.as_str()))
        .unwrap();
    let plan = statement
        .query_map(params!["a", "video", true, "[]", 17], |row| {
            row.get::<_, String>(3)
        })
        .unwrap()
        .collect::<Result<Vec<_>, _>>()
        .unwrap();
    assert!(
        plan.iter()
            .any(|step| step.contains("SEARCH c USING INDEX") && step.contains("(source_id=?)")),
        "{plan:?}"
    );
}

#[test]
fn source_selection_is_optional_empty_and_bounded_by_count_and_bytes() {
    let root = tempfile::tempdir().unwrap();
    let c = open(&root.path().join("client.sqlite"));
    let longest_id = "é".repeat(MAX_SOURCE_ID_BYTES / 2);
    let mut photo = local_asset(1);
    photo["source_id"] = json!(longest_id);
    call(
        &c,
        json!({"op":"patch_catalog","items":[photo],"removed_source_ids":[]}),
    )
    .unwrap();
    let selected = |ids: Value| ordered_index(&c, json!({"unbacked":false,"source_ids":ids}));
    let old = directory(&c, None, None, false);
    assert_eq!(old.as_array().unwrap().len(), 1);
    assert_eq!(selected(json!([])).unwrap(), json!([]));
    let mut ids = vec!["missing"; MAX_LOOKUP_IDS - 1];
    ids.push(&longest_id);
    assert_eq!(selected(json!(ids)).unwrap(), old);
    ids.push("missing");
    assert!(matches!(
        selected(json!(ids)),
        Err(ClientError::InvalidContract(_))
    ));
    for invalid in ["", "with\0nul", "with\nnewline", &format!("{longest_id}x")] {
        assert!(matches!(
            selected(json!([invalid])),
            Err(ClientError::InvalidContract(_))
        ));
    }
}

#[test]
fn complete_directory_is_lightweight_and_visible_batches_resolve_stable_ids() {
    let root = tempfile::tempdir().unwrap();
    let c = open(&root.path().join("client.sqlite"));
    call(&c, json!({"op":"begin_catalog"})).unwrap();
    for start in (0..10_003).step_by(200) {
        let items: Vec<_> = (start..(start + 200).min(10_003))
            .map(local_asset)
            .collect();
        call(&c, json!({"op":"catalog","items":items})).unwrap();
    }
    assert!(directory(&c, None, None, false)
        .as_array()
        .unwrap()
        .is_empty());
    call(&c, json!({"op":"finish_catalog"})).unwrap();
    let index = directory(&c, None, None, false);
    let rows = index.as_array().unwrap();
    assert_eq!(rows.len(), 10_003);
    assert_eq!(rows[0]["source_id"], "media-010002");
    assert_eq!(rows[10_002]["source_id"], "media-000000");
    assert!(rows
        .iter()
        .all(|row| row.get("descriptor").is_none() && row.get("backup_state").is_none()));
    let filtered = directory(&c, Some("a"), Some("video"), true);
    let expected: Vec<_> = (0..10_003)
        .rev()
        .filter(|i| i % 6 == 0)
        .map(|i| json!(format!("media-{i:06}")))
        .collect();
    assert_eq!(
        filtered
            .as_array()
            .unwrap()
            .iter()
            .map(|r| r["source_id"].clone())
            .collect::<Vec<_>>(),
        expected
    );
    let requested = vec![
        "media-010002",
        "media-000150",
        "media-000000",
        "missing",
        "media-000150",
    ];
    let details = call(&c, json!({"op":"local_items","source_ids":requested})).unwrap();
    assert_eq!(details.as_array().unwrap().len(), 3);
    assert!(details
        .as_array()
        .unwrap()
        .iter()
        .all(|r| r["descriptor"] == "{}" && r["backup_state"] == "unknown"));
    assert!(call(
        &c,
        json!({"op":"local_items","source_ids":vec!["media-000000";1001]})
    )
    .is_err());
    assert!(call(&c, json!({"op":"local_items","source_ids":[]}))
        .unwrap()
        .as_array()
        .unwrap()
        .is_empty());
}

#[test]
fn incremental_catalog_updates_reconcile_availability_and_retain_backup_exclusions() {
    let root = tempfile::tempdir().unwrap();
    let c = open(&root.path().join("client.sqlite"));
    call(&c,json!({"op":"patch_catalog","items":[local_asset(1),local_asset(2)],"removed_source_ids":[]})).unwrap();
    call(
        &c,
        json!({"op":"exclude","source_id":"media-000001","excluded":true}),
    )
    .unwrap();
    let mut changed = local_asset(2);
    changed["name"] = json!("edited");
    changed["modified_ms"] = json!(100);
    call(&c,json!({"op":"patch_catalog","items":[changed,local_asset(3)],"removed_source_ids":["media-000001"]})).unwrap();
    let index = directory(&c, None, None, false);
    assert_eq!(index.as_array().unwrap().len(), 2);
    assert_eq!(index[1]["name"], "edited");
    assert_eq!(index[1]["modified_ms"], 100);
    assert_eq!(
        call(&c, json!({"op":"is_excluded","source_id":"media-000001"})).unwrap(),
        true
    );
    assert!(call(
        &c,
        json!({"op":"patch_catalog","items":[local_asset(2)],"removed_source_ids":["media-000002"]})
    )
    .is_err());
    assert_eq!(directory(&c, None, None, false), index);
    assert!(call(
        &c,
        json!({"op":"patch_catalog","items":[],"removed_source_ids":vec!["missing";1001]})
    )
    .is_err());
    assert_eq!(directory(&c, None, None, false), index);
}

#[test]
fn identical_visible_patches_keep_revision_but_changes_are_visible_on_both_handles() {
    let root = tempfile::tempdir().unwrap();
    let db = root.path().join("client.sqlite");
    let writer = open(&db);
    let reader = open(&db);
    let original = local_asset(1);
    let source_id = "media-000001";
    let update = |items, removed| {
        call(
            &writer,
            json!({"op":"patch_catalog","items":items,"removed_source_ids":removed}),
        )
        .unwrap()
    };
    let revisions =
        || [&writer, &reader].map(|client| transfer_snapshot(client, None)["revision"].clone());
    let assert_unchanged = |known: &[Value; 2]| {
        for (client, revision) in [&writer, &reader].into_iter().zip(known) {
            assert_eq!(
                transfer_snapshot(client, revision.as_str()),
                json!({"revision":revision})
            );
        }
    };

    let initial = revisions();
    update(vec![original.clone()], vec![]);
    let inserted = revisions();
    assert_ne!(initial[0], inserted[0]);
    assert_ne!(initial[1], inserted[1]);
    update(vec![original.clone()], vec![]);
    assert_unchanged(&inserted);

    let mut renamed = original;
    renamed["name"] = json!("renamed");
    update(vec![renamed.clone()], vec![]);
    let edited = revisions();
    assert_ne!(inserted[0], edited[0]);
    assert_ne!(inserted[1], edited[1]);
    assert_eq!(directory(&reader, None, None, false)[0]["name"], "renamed");

    update(vec![], vec![source_id]);
    let removed = revisions();
    assert_ne!(edited[0], removed[0]);
    assert_ne!(edited[1], removed[1]);
    assert_eq!(directory(&reader, None, None, false), json!([]));
    update(vec![], vec![source_id]);
    assert_unchanged(&removed);
    update(vec![renamed], vec![]);
    assert_eq!(directory(&reader, None, None, false)[0]["name"], "renamed");

    let before_rejected = revisions();
    let mut items: Vec<_> = (2..=WRITE_PAGE_ROWS + 2).map(local_asset).collect();
    items.last_mut().unwrap()["size"] = json!(u64::MAX);
    assert!(matches!(
        call(
            &writer,
            json!({"op":"patch_catalog","items":items,"removed_source_ids":[source_id]})
        ),
        Err(ClientError::Database(sqlx::Error::Encode(_)))
    ));
    assert_unchanged(&before_rejected);
    assert_eq!(
        directory(&reader, None, None, false)
            .as_array()
            .unwrap()
            .len(),
        1
    );
    assert_eq!(
        directory(&reader, None, None, false)[0]["source_id"],
        source_id
    );
}

#[test]
fn directory_filters_and_keeps_equal_date_ties_stable() {
    let root = tempfile::tempdir().unwrap();
    let c = open(&root.path().join("client.sqlite"));
    call(&c, json!({"op":"begin_catalog"})).unwrap();
    for start in (0..1003).step_by(200) {
        let items: Vec<_> = (start..(start + 200).min(1003))
            .rev()
            .map(|index| {
                let mut row = local_asset(index);
                // Equal timestamps use source IDs to break ties, regardless of scan order.
                row["created_ms"] = json!((index / 400) as i64 * 86_400_000);
                row
            })
            .collect();
        call(&c, json!({"op":"catalog","items":items})).unwrap();
    }
    call(&c, json!({"op":"finish_catalog"})).unwrap();
    for album in [None, Some("a"), Some("b"), Some("missing")] {
        for kind in [None, Some("photo"), Some("video")] {
            for unbacked in [false, true] {
                let full = directory(&c, album, kind, unbacked);
                let mut indices: Vec<usize> = (0..1003)
                    .filter(|index| {
                        album.is_none_or(|album| album == if index % 2 == 0 { "a" } else { "b" })
                            && kind.is_none_or(|kind| {
                                kind == if index % 3 == 0 { "video" } else { "photo" }
                            })
                    })
                    .collect();
                indices.sort_by_key(|index| (std::cmp::Reverse(index / 400), *index));
                let expected: Vec<_> = indices
                    .iter()
                    .map(|index| json!(format!("media-{index:06}")))
                    .collect();
                let ids: Vec<_> = full
                    .as_array()
                    .unwrap()
                    .iter()
                    .map(|row| row["source_id"].clone())
                    .collect();
                assert_eq!(
                    ids, expected,
                    "album={album:?}, kind={kind:?}, unbacked={unbacked}"
                );
                assert_eq!(
                    ids.iter()
                        .map(|id| id.as_str().unwrap())
                        .collect::<BTreeSet<_>>()
                        .len(),
                    ids.len()
                );
            }
        }
    }
}

#[test]
fn available_ids_pages_seek_binary_keys_and_only_return_visible_rows() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    client
        .lock_connection()
        .unwrap()
        .execute_batch(
            "WITH RECURSIVE sequence(i) AS
            (VALUES(0) UNION ALL SELECT i+1 FROM sequence WHERE i<2020)
        INSERT INTO local_catalog
            (source_id,name,media_kind,album_id,created_ms,modified_ms,size,descriptor,available)
        SELECT CASE WHEN i=0 THEN '' ELSE printf('media-%06d',i) END,
            'name','photo','album',-i,0,1,'{}',i%4
        FROM sequence;
        UPDATE local_catalog SET available=1 WHERE source_id='';",
        )
        .unwrap();
    let first = call(&client, json!({"op":"local_available_ids"})).unwrap();
    let first = first.as_array().unwrap();
    assert_eq!(first.len(), 1000);
    assert_eq!(first[0], "");
    let after_empty = call(&client, json!({"op":"local_available_ids","after":""})).unwrap();
    assert_eq!(after_empty[0], first[1]);

    let last = call(
        &client,
        json!({"op":"local_available_ids","after":first.last()}),
    )
    .unwrap();
    let last = last.as_array().unwrap();
    let expected: Vec<_> = std::iter::once(json!(""))
        .chain(
            (1..=2020)
                .filter(|i| i % 2 == 1)
                .map(|i| json!(format!("media-{i:06}"))),
        )
        .collect();
    assert_eq!(
        first.iter().chain(last).cloned().collect::<Vec<_>>(),
        expected
    );
    assert_eq!(
        call(
            &client,
            json!({"op":"local_available_ids","after":last.last()})
        )
        .unwrap(),
        json!([])
    );

    let query = format!("EXPLAIN QUERY PLAN {AVAILABLE_ID_AFTER}");
    let mut connection = client.lock_connection().unwrap();
    let plan = connection
        .prepare(sqlx::AssertSqlSafe(query.as_str()))
        .unwrap()
        .query_map(params!["media-001000", 1000], |row| row.get::<_, String>(3))
        .unwrap()
        .collect::<Result<Vec<_>, _>>()
        .unwrap();
    assert!(
        plan.iter()
            .any(|step| step.contains("SEARCH local_catalog USING INDEX")
                && step.contains("(source_id>?)")),
        "{plan:?}"
    );
}

#[test]
fn available_ids_membership_is_bounded_and_uses_catalog_visibility() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    call(&client, json!({"op":"patch_catalog","items":[local_asset(1),local_asset(2)],"removed_source_ids":[]})).unwrap();
    call(&client, json!({"op":"begin_catalog"})).unwrap();
    call(
        &client,
        json!({"op":"catalog","items":[local_asset(2),local_asset(3)]}),
    )
    .unwrap();
    // asset 1 is still committed, 2 is staged but retained, 3 is a staged addition.
    let ids = [
        "media-000001",
        "media-000002",
        "media-000003",
        "missing",
        "media-000002",
    ];
    let membership = || {
        call(
            &client,
            json!({"op":"local_available_ids","source_ids":ids}),
        )
        .unwrap()
    };
    let sorted = |value: Value| {
        let mut ids = value.as_array().unwrap().clone();
        ids.sort_by(|a, b| a.as_str().cmp(&b.as_str()));
        ids
    };
    assert_eq!(
        sorted(membership()),
        vec![json!("media-000001"), json!("media-000002")]
    );
    call(&client, json!({"op":"finish_catalog"})).unwrap();
    assert_eq!(
        sorted(membership()),
        vec![json!("media-000002"), json!("media-000003")]
    );
    assert_eq!(
        call(&client, json!({"op":"local_available_ids","source_ids":[]})).unwrap(),
        json!([])
    );

    for malformed in [
        json!({"source_ids":[], "after":""}),
        json!({"source_ids":[""]}),
        json!({"source_ids":["bad\nkey"]}),
        json!({"source_ids":["x".repeat(MAX_SOURCE_ID_BYTES+1)]}),
        json!({"source_ids":vec!["duplicate";MAX_LOOKUP_IDS+1]}),
    ] {
        let mut command = malformed;
        command["op"] = json!("local_available_ids");
        assert!(call(&client, command).is_err());
    }
}

#[test]
fn available_ids_can_continue_after_a_short_page_before_an_exceptional_key() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    let large = "b".repeat(SOURCE_IDS_PAGE_BYTES + 1);
    let mut items = [local_asset(1), local_asset(2), local_asset(3)];
    for (item, id) in items.iter_mut().zip(["a", large.as_str(), "c"]) {
        item["source_id"] = json!(id);
    }
    call(
        &client,
        json!({"op":"patch_catalog","items":items,"removed_source_ids":[]}),
    )
    .unwrap();
    let page = |after| call(&client, json!({"op":"local_available_ids","after":after})).unwrap();
    assert_eq!(page(None), json!(["a"]));
    assert_eq!(page(Some("a")), json!([large]));
    assert_eq!(page(Some(large.as_str())), json!(["c"]));
    assert_eq!(page(Some("c")), json!([]));
}

#[test]
fn index_pages_use_binary_primary_key_order_and_the_existing_catalog_filters() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    client
        .lock_connection()
        .unwrap()
        .execute_batch(
            "WITH RECURSIVE sequence(i) AS (
             VALUES(0) UNION ALL SELECT i+1 FROM sequence WHERE i<16000
         )
         INSERT INTO local_catalog
             (source_id,name,media_kind,album_id,created_ms,modified_ms,size,descriptor,available)
         SELECT printf('media-%06d',i),'name','photo','album',i,-i,8,'{}',1 FROM sequence;
         INSERT INTO local_catalog VALUES ('é','utf8','photo','album',1,-1,8,'{}',3),
             ('😀','emoji','photo','album',1,-1,8,'{}',1),
             ('video','video','video','album',1,-1,8,'{}',1),
             ('staged','staged','photo','album',1,-1,8,'{}',2),
             ('elsewhere','other album','photo','other',1,-1,8,'{}',1);",
        )
        .unwrap();
    let request = |revision: Option<&Value>, after: Option<&Value>| {
        call(
            &client,
            json!({"op":"local_index_page","album":"album","media_kind":"photo",
            "unbacked":true,"revision":revision,"after":after}),
        )
        .unwrap()
    };
    let first = request(None, None);
    let first_rows = first["rows"].as_array().unwrap();
    assert_eq!(first_rows.len(), 16_000);
    assert_eq!(first_rows[0]["source_id"], "media-000000");
    assert_eq!(first_rows[15_999]["source_id"], "media-015999");
    let last = request(first.get("revision"), first.get("next"));
    assert!(last.get("revision").is_none());
    assert!(last.get("next").is_none());
    assert_eq!(
        last["rows"]
            .as_array()
            .unwrap()
            .iter()
            .map(|row| row["source_id"].as_str().unwrap())
            .collect::<Vec<_>>(),
        ["media-016000", "é", "😀"]
    );

    let query = format!(
        "EXPLAIN QUERY PLAN {}",
        LOCAL_QUERIES.index_paging.all_after
    );
    let mut connection = client.lock_connection().unwrap();
    let plan = connection
        .prepare(sqlx::AssertSqlSafe(query.as_str()))
        .unwrap()
        .query_map(params!["album", "photo", true, 1, 17], |row| {
            row.get::<_, String>(3)
        })
        .unwrap()
        .collect::<Result<Vec<_>, _>>()
        .unwrap();
    assert!(
        plan.iter()
            .any(|step| step.contains("SEARCH c USING INDEX") && step.contains("(source_id>?)")),
        "{plan:?}"
    );
    assert!(
        !plan
            .iter()
            .any(|step| step.contains("TEMP B-TREE FOR ORDER BY")),
        "{plan:?}"
    );
}

#[test]
fn index_continuation_is_fenced_by_the_revision_and_keeps_selected_chunk_filters() {
    let root = tempfile::tempdir().unwrap();
    let db = root.path().join("client.sqlite");
    let client = open(&db);
    let other = open(&db);
    let mut first = local_asset(6);
    let mut second = local_asset(12);
    let name = "x".repeat(5 * 1024 * 1024);
    first["name"] = json!(name);
    second["name"] = json!(name);
    call(&client, json!({"op":"patch_catalog","items":[first,second,local_asset(18)],"removed_source_ids":[]})).unwrap();
    let page = |client: &Client, revision: &Value, after: &Value, ids: &[&str]| {
        call(
            client,
            json!({"op":"local_index_page","unbacked":false,
            "album":"a","media_kind":"video","source_ids":ids,"revision":revision,"after":after}),
        )
    };
    let selected = [
        "media-000012",
        "media-000018",
        "media-000006",
        "media-000012",
        "missing",
    ];
    let initial = page(&client, &Value::Null, &Value::Null, &selected).unwrap();
    let pin = &initial["revision"];
    let cursor = &initial["next"];
    assert_eq!(initial["rows"].as_array().unwrap().len(), 1);
    assert_eq!(initial["rows"][0]["source_id"], "media-000006");
    assert_eq!(initial["rows"][0]["name"], name);
    let last = page(&client, pin, cursor, &selected).unwrap();
    assert_eq!(last["rows"][0]["source_id"], "media-000012");
    assert_eq!(last["rows"][0]["name"], name);
    assert_eq!(last["rows"][1]["source_id"], "media-000018");
    assert!(last.get("next").is_none());
    let chunk = page(&client, pin, &Value::Null, &["media-000018"]).unwrap();
    assert_eq!(chunk, json!({"rows":[last["rows"][1]]}));
    assert_eq!(
        page(&client, pin, &Value::Null, &[]).unwrap(),
        json!({"rows":[]})
    );
    assert!(page(&client, &Value::Null, cursor, &selected).is_err());
    assert!(page(&client, pin, &json!(i64::MAX), &selected).is_err());
    assert!(page(&client, pin, &Value::Null, &[""; 1001]).is_err());
    assert_eq!(
        page(&other, pin, cursor, &selected).unwrap(),
        json!({"stale":true})
    );

    call(
        &other,
        json!({"op":"patch_catalog","items":[],"removed_source_ids":["media-000012"]}),
    )
    .unwrap();
    assert_eq!(
        page(&client, pin, cursor, &selected).unwrap(),
        json!({"stale":true})
    );
    let updated = page(&client, &Value::Null, &Value::Null, &selected).unwrap();
    assert_eq!(updated["rows"].as_array().unwrap().len(), 2);
    assert_eq!(updated["rows"][1]["source_id"], "media-000018");
    call(
        &client,
        json!({"op":"patch_catalog","items":[],"removed_source_ids":["media-000006"]}),
    )
    .unwrap();
    assert_eq!(
        page(&client, &updated["revision"], &Value::Null, &selected).unwrap(),
        json!({"stale":true})
    );
}

#[test]
fn index_singleton_handshake_preserves_a_large_utf8_row_and_can_continue() {
    let root = tempfile::tempdir().unwrap();
    let client = open(&root.path().join("client.sqlite"));
    let large = "媒".repeat(3 * 1024 * 1024);
    let mut first = local_asset(1);
    first["name"] = json!(large);
    call(
        &client,
        json!({"op":"patch_catalog","items":[first,local_asset(2)],"removed_source_ids":[]}),
    )
    .unwrap();
    let initial = call(&client, json!({"op":"local_index_page","unbacked":false})).unwrap();
    assert_eq!(initial.as_object().unwrap().len(), 1);
    let page = |after: &Value| {
        call(
            &client,
            json!({"op":"local_index_page","unbacked":false,
            "revision":initial["revision"],"after":after}),
        )
        .unwrap()
    };
    let first = page(&Value::Null);
    assert!(first.get("revision").is_none());
    assert_eq!(first["rows"].as_array().unwrap().len(), 1);
    assert_eq!(first["rows"][0]["name"], large);
    let last = page(&first["next"]);
    assert_eq!(last["rows"][0]["source_id"], "media-000002");
    assert!(last.get("next").is_none());
}
