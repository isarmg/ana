//! Ana mobile ABI revision 1, with length-delimited inputs and owned results.
use ana_core::{
    Client, ClientConfig, EnqueueResource, MOBILE_APPLICATION_VERSION, MOBILE_DATABASE_FILENAME,
    MOBILE_PRODUCT, MOBILE_REVISION, MOBILE_STAGING_DIRECTORY, MOBILE_STATE_EPOCH,
    UPLOAD_OPERATION_HEADER,
};
use serde_json::{json, Value};
use std::{
    path::{Component, Path},
    sync::{Arc, OnceLock},
};
use support::{self as ffi, FfiError, Handle, HandleRegistry, Payload};

mod c_api;
mod support;

pub use c_api::{
    ana_close_v1, ana_enqueue_v1, ana_ffi_abi_revision, ana_mark_complete_v1, ana_mark_failed_v1,
    ana_mark_part_v1, ana_mark_upload_v1, ana_needs_v1, ana_next_v1, ana_open_v1, ana_stats_v1,
    ana_transfer_v1, ana_verify_file_blake3_v1,
};

const MAX_PATH_BYTES: usize = 4096;
const MAX_IDENTIFIER_BYTES: usize = 4096;
static CLIENTS: OnceLock<HandleRegistry<Arc<Client>>> = OnceLock::new();

fn clients() -> &'static HandleRegistry<Arc<Client>> {
    CLIENTS.get_or_init(HandleRegistry::default)
}
fn internal(_: impl std::fmt::Display) -> FfiError {
    FfiError::internal()
}

fn require_path(path: &str, filename: &str) -> Result<(), FfiError> {
    let path = Path::new(path);
    if !path.is_absolute()
        || path.file_name().and_then(|v| v.to_str()) != Some(filename)
        || path.as_os_str().as_encoded_bytes().contains(&0)
        || path.components().any(|c| matches!(c, Component::ParentDir))
    {
        return Err(FfiError::invalid_argument());
    }
    Ok(())
}
fn verify_file_impl(path: &str, expected_size: u64, expected_hash: &str) -> Result<bool, FfiError> {
    let path = Path::new(path);
    if !path.is_absolute()
        || path.components().any(|c| matches!(c, Component::ParentDir))
        || expected_hash.len() != 64
        || !expected_hash
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
    {
        return Err(FfiError::invalid_argument());
    }
    ana_crypto::verify_file_blake3(path, expected_size, expected_hash).map_err(internal)
}
fn open_impl(path: &str, config: &str) -> Result<u64, FfiError> {
    let config: ClientConfig =
        serde_json::from_str(config).map_err(|_| FfiError::invalid_argument())?;
    require_path(path, MOBILE_DATABASE_FILENAME)?;
    let client = Client::open(path, config).map_err(|error| match error {
        ana_core::ClientError::InvalidContract(_) => FfiError::invalid_argument(),
        _ => FfiError::internal_with_message(error.public_open_message()),
    })?;
    clients().insert(Arc::new(client)).map(Handle::to_u64)
}
fn close_impl(handle: u64) -> Result<(), FfiError> {
    clients().remove(Handle::from_u64(handle)).map(|_| ())
}
fn with_client<T>(
    handle: u64,
    operation: impl FnOnce(&Client) -> Result<T, FfiError>,
) -> Result<T, FfiError> {
    let client = clients().get(Handle::from_u64(handle))?;
    operation(&client)
}
fn enqueue_impl(handle: u64, input: &str) -> Result<Value, FfiError> {
    let input: EnqueueResource =
        serde_json::from_str(input).map_err(|_| FfiError::invalid_argument())?;
    with_client(handle, |a| {
        a.enqueue(input).map(Value::String).map_err(internal)
    })
}
fn transfer_impl(handle: u64, input: &str) -> Result<Value, FfiError> {
    let input = serde_json::from_str(input).map_err(|_| FfiError::invalid_argument())?;
    with_client(handle, |a| a.transfer(input).map_err(internal))
}
fn next_impl(handle: u64, staging: &str) -> Result<Value, FfiError> {
    require_path(staging, MOBILE_STAGING_DIRECTORY)?;
    with_client(handle, |a| {
        let mut value =
            serde_json::to_value(a.next_prepared(staging).map_err(internal)?).map_err(internal)?;
        // Runtime HTTP metadata comes from the server-owned protocol crate.
        // Do not persist transport names in the prepared generation's manifest.
        if let Some(job) = value.as_object_mut() {
            job.insert(
                "upload_operation_header".into(),
                json!(UPLOAD_OPERATION_HEADER),
            );
        }
        Ok(value)
    })
}
fn stats_impl(handle: u64) -> Result<Value, FfiError> {
    with_client(handle, |a| {
        serde_json::to_value(a.stats().map_err(internal)?).map_err(internal)
    })
}
fn envelope_bytes(value: Value) -> Result<Vec<u8>, FfiError> {
    let mut envelope = json!({
        "product": MOBILE_PRODUCT, "application_version": MOBILE_APPLICATION_VERSION,
        "revision": MOBILE_REVISION, "state_epoch": MOBILE_STATE_EPOCH,
        "ok": true, "value": null, "error": null,
    });
    envelope["value"] = value;
    let mut output = ffi::OutputBuffer::default();
    serde_json::to_writer(&mut output, &envelope).map_err(|_| FfiError::resource_exhausted())?;
    Ok(output.into_bytes())
}

#[cfg(any(target_os = "android", test, feature = "jni-host-tests"))]
fn envelope(value: Value) -> Result<String, FfiError> {
    String::from_utf8(envelope_bytes(value)?).map_err(internal)
}
fn json_payload(value: Value) -> Result<Payload, FfiError> {
    Payload::bytes(envelope_bytes(value)?)
}

#[cfg(any(target_os = "android", test, feature = "jni-host-tests"))]
mod android;

#[cfg(test)]
mod tests;
