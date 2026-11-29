//! C ABI entry points and raw pointer validation for Swift and other C callers.

use super::{
    close_impl, enqueue_impl, internal, json_payload, next_impl, open_impl, stats_impl,
    transfer_impl, verify_file_impl, with_client, MAX_IDENTIFIER_BYTES, MAX_PATH_BYTES,
};
use crate::support::{self as ffi, FfiError, Payload, XcscFfiResultV1};
use serde_json::Value;

/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_transfer_v1(
    handle: u64,
    input: *const u8,
    input_len: usize,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            json_payload(transfer_impl(
                handle,
                ffi::checked_utf8(input, input_len, ffi::MAX_INPUT_BYTES)?,
            )?)
        })
    }
}

#[no_mangle]
pub extern "C" fn ana_ffi_abi_revision() -> u32 {
    ffi::boundary(|| Ok(ffi::ABI_REVISION)).unwrap_or(0)
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_open_v1(
    path: *const u8,
    path_len: usize,
    config: *const u8,
    config_len: usize,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            let path = ffi::checked_utf8(path, path_len, MAX_PATH_BYTES)?;
            let config = ffi::checked_utf8(config, config_len, ffi::MAX_INPUT_BYTES)?;
            open_impl(path, config).map(Payload::value)
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_close_v1(handle: u64, output: *mut XcscFfiResultV1) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            close_impl(handle)?;
            Ok(Payload::default())
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_needs_v1(
    handle: u64,
    asset: *const u8,
    asset_len: usize,
    resource: *const u8,
    resource_len: usize,
    modified_ms: i64,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            let asset = ffi::checked_utf8(asset, asset_len, MAX_IDENTIFIER_BYTES)?;
            let resource = ffi::checked_utf8(resource, resource_len, MAX_IDENTIFIER_BYTES)?;
            with_client(handle, |a| {
                a.needs_resource(asset, resource, modified_ms)
                    .map_err(internal)
            })
            .map(|needed| Payload::value(u64::from(needed)))
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_verify_file_blake3_v1(
    path: *const u8,
    path_len: usize,
    expected_size: u64,
    expected_hash: *const u8,
    expected_hash_len: usize,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            let path = ffi::checked_utf8(path, path_len, MAX_PATH_BYTES)?;
            let hash = ffi::checked_utf8(expected_hash, expected_hash_len, 64)?;
            let valid = verify_file_impl(path, expected_size, hash)?;
            Ok(Payload::value(u64::from(valid)))
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_enqueue_v1(
    handle: u64,
    input: *const u8,
    input_len: usize,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            json_payload(enqueue_impl(
                handle,
                ffi::checked_utf8(input, input_len, ffi::MAX_INPUT_BYTES)?,
            )?)
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_next_v1(
    handle: u64,
    staging: *const u8,
    staging_len: usize,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            json_payload(next_impl(
                handle,
                ffi::checked_utf8(staging, staging_len, MAX_PATH_BYTES)?,
            )?)
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_mark_upload_v1(
    handle: u64,
    job: *const u8,
    job_len: usize,
    upload: *const u8,
    upload_len: usize,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            let job = ffi::checked_utf8(job, job_len, MAX_IDENTIFIER_BYTES)?;
            let upload = ffi::checked_utf8(upload, upload_len, MAX_IDENTIFIER_BYTES)?;
            with_client(handle, |a| a.mark_upload(job, upload).map_err(internal))?;
            json_payload(Value::Null)
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_mark_part_v1(
    handle: u64,
    job: *const u8,
    job_len: usize,
    index: u32,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            let job = ffi::checked_utf8(job, job_len, MAX_IDENTIFIER_BYTES)?;
            with_client(handle, |a| {
                a.mark_part_uploaded(job, index).map_err(internal)
            })?;
            json_payload(Value::Null)
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_mark_complete_v1(
    handle: u64,
    job: *const u8,
    job_len: usize,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            let job = ffi::checked_utf8(job, job_len, MAX_IDENTIFIER_BYTES)?;
            with_client(handle, |a| a.mark_complete(job).map_err(internal))?;
            json_payload(Value::Null)
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_mark_failed_v1(
    handle: u64,
    job: *const u8,
    job_len: usize,
    message: *const u8,
    message_len: usize,
    retryable: u8,
    output: *mut XcscFfiResultV1,
) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe {
        ffi::guard(output, || {
            if retryable > 1 {
                return Err(FfiError::invalid_argument());
            }
            let job = ffi::checked_utf8(job, job_len, MAX_IDENTIFIER_BYTES)?;
            let message = ffi::checked_utf8(message, message_len, ffi::MAX_INPUT_BYTES)?;
            with_client(handle, |a| {
                a.mark_failed(job, message, retryable == 1)
                    .map_err(internal)
            })?;
            json_payload(Value::Null)
        })
    }
}
/// # Safety
/// Every non-null input pointer must remain valid for its supplied byte length
/// for this call. `output` must point to an aligned, initialized, exclusively
/// writable result; free any prior owned result before reusing it.
#[no_mangle]
pub unsafe extern "C" fn ana_stats_v1(handle: u64, output: *mut XcscFfiResultV1) -> i32 {
    // SAFETY: The caller supplies valid ABI buffers as documented above.
    unsafe { ffi::guard(output, || json_payload(stats_impl(handle)?)) }
}
