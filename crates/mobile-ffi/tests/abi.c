#include "ana_ffi_v1.h"
#include <assert.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>

static void release(XcscFfiResultV1 *out) {
    assert(out->abi_revision == XCSC_FFI_ABI_REVISION);
    assert(xcsc_ffi_result_free_v1(out) == XCSC_FFI_OK);
    assert(out->bytes.data == NULL && out->bytes.length == 0 && out->value == 0);
    assert(xcsc_ffi_result_free_v1(out) == XCSC_FFI_OK);
}

static int run_transfer(uint64_t handle, const char *command, XcscFfiResultV1 *out) {
    char payload[512];
    int length = snprintf(payload, sizeof(payload),
        "{\"product\":\"ana\",\"application_version\":\"1.0.0\",\"revision\":1,\"state_epoch\":\"ana-mobile-v1\","
        "\"command\":%s}", command);
    assert(length > 0 && (size_t)length < sizeof(payload));
    return ana_transfer_v1(handle, (const uint8_t *)payload, (size_t)length, out);
}

int main(int argc, char **argv) {
    assert(argc == 2);
    assert(ana_ffi_abi_revision() == XCSC_FFI_ABI_REVISION);
    XcscFfiResultV1 out = {0};
    const char pending[] = "{\"op\":\"has_pending_upload\"}";
    assert(run_transfer(0, pending, NULL) == XCSC_FFI_INVALID_ARGUMENT);
    assert(run_transfer(0, pending, &out) == XCSC_FFI_INVALID_HANDLE);
    assert(out.status == XCSC_FFI_INVALID_HANDLE && out.value == 0);
    assert(out.bytes.length == strlen("invalid handle"));
    assert(memcmp(out.bytes.data, "invalid handle", out.bytes.length) == 0);
    release(&out);
    const uint8_t raw[] = {'a'}; /* Deliberately not NUL terminated. */
    assert(ana_needs_v1(0, raw, sizeof(raw), raw, sizeof(raw), 0, &out) == XCSC_FFI_INVALID_HANDLE);
    release(&out);
    assert(ana_verify_file_blake3_v1(NULL, 1, 0, raw, sizeof(raw), &out) == XCSC_FFI_INVALID_ARGUMENT);
    release(&out);
    assert(ana_enqueue_v1(0, NULL, 1, &out) == XCSC_FFI_INVALID_ARGUMENT);
    release(&out);
    assert(ana_next_v1(0, raw, sizeof(raw), &out) == XCSC_FFI_INVALID_ARGUMENT);
    release(&out);
    const char uploading[] = "{\"op\":\"mark_uploading\",\"job_id\":\"job\"}";
    assert(run_transfer(0, uploading, &out) == XCSC_FFI_INVALID_HANDLE);
    release(&out);
    assert(run_transfer(0, "{\"op\":\"mark_uploading\"}", &out) == XCSC_FFI_INVALID_ARGUMENT);
    release(&out);
    const char receipt[] = "{\"op\":\"receipt\",\"job_id\":\"job\","
        "\"asset_id\":\"00000000-0000-4000-8000-000000000001\","
        "\"resource_id\":\"00000000-0000-4000-8000-000000000002\","
        "\"content_blake3\":\"0000000000000000000000000000000000000000000000000000000000000000\"}";
    assert(run_transfer(0, receipt, &out) == XCSC_FFI_INVALID_HANDLE);
    release(&out);
    assert(run_transfer(0, "{\"op\":\"fail_upload\",\"job_id\":\"job\",\"error\":\"private-secret\",\"retryable\":2}", &out)
        == XCSC_FFI_INVALID_ARGUMENT);
    release(&out);
    assert(run_transfer(0, "{\"op\":\"fail_upload\",\"job_id\":\"job\",\"error\":\"private-secret\",\"retryable\":true}", &out)
        == XCSC_FFI_INVALID_HANDLE);
    release(&out);
    assert(ana_open_v1(NULL, 1, NULL, 0, &out) == XCSC_FFI_INVALID_ARGUMENT);
    release(&out);
    assert(ana_open_v1(raw, SIZE_MAX, raw, 1, &out) == XCSC_FFI_INVALID_ARGUMENT);
    release(&out);
    char path[4096];
    int length = snprintf(path, sizeof(path), "%s/client-v1.sqlite", argv[1]);
    assert(length > 0 && (size_t)length < sizeof(path));
    const char config[] = "{\"product\":\"ana\",\"application_version\":\"1.0.0\",\"revision\":1,\"state_epoch\":\"ana-mobile-v1\",\"part_size\":16777216}";
    char noncurrent_config[sizeof(config)]; memcpy(noncurrent_config, config, sizeof(config));
    char *revision = strstr(noncurrent_config, "\"revision\":1"); assert(revision);
    revision[strlen("\"revision\":")] = '9';
    assert(ana_open_v1((const uint8_t *)path, (size_t)length, (const uint8_t *)noncurrent_config, sizeof(noncurrent_config)-1, &out) == XCSC_FFI_INVALID_ARGUMENT);
    release(&out);
    errno = 0; FILE *absent = fopen(path, "rb"); assert(absent == NULL && errno == ENOENT);
    int open_status = ana_open_v1((const uint8_t *)path, (size_t)length, (const uint8_t *)config, sizeof(config) - 1, &out);
    if (open_status != XCSC_FFI_OK) fprintf(stderr, "open: status %d, %.*s\n", open_status, (int)out.bytes.length, out.bytes.data);
    assert(open_status == XCSC_FFI_OK);
    uint64_t first = out.value;
    assert(first != 0);
    release(&out);
    assert(run_transfer(first, uploading, &out) == XCSC_FFI_INTERNAL_ERROR);
    release(&out);
    assert(ana_needs_v1(first, raw, 1, raw, 1, 1, &out) == XCSC_FFI_OK && out.value == 1);
    release(&out);
    assert(run_transfer(first, pending, &out) == XCSC_FFI_OK);
    char envelope[512];
    assert(out.bytes.length > 0 && out.bytes.length < sizeof(envelope));
    memcpy(envelope, out.bytes.data, out.bytes.length);
    envelope[out.bytes.length] = '\0';
    assert(strstr(envelope, "\"value\":false"));
    release(&out);
    const char command[] = "{\"product\":\"ana\",\"application_version\":\"1.0.0\",\"revision\":1,\"state_epoch\":\"ana-mobile-v1\",\"command\":{\"op\":\"presentation_snapshot_if_changed\"}}";
    assert(ana_transfer_v1(first, (const uint8_t *)command, sizeof(command) - 1, &out) == XCSC_FFI_OK);
    assert(out.bytes.length > 0);
    release(&out);
    const char *retired_commands[] = {
        "{\"op\":\"alias\",\"alias\":\"removed\",\"source_id\":\"removed\"}",
        "{\"op\":\"gallery\",\"command\":{\"op\":\"local_page\",\"unbacked\":false,\"offset\":0,\"limit\":150}}",
        "{\"op\":\"gallery\",\"command\":{\"op\":\"local_index\",\"unbacked\":false}}",
        "{\"op\":\"batches\"}",
        "{\"op\":\"items\",\"batch_id\":\"00000000-0000-4000-8000-000000000001\"}",
        "{\"op\":\"automatic_uploads\"}",
    };
    for (size_t i = 0; i < sizeof(retired_commands) / sizeof(retired_commands[0]); i++) {
        assert(run_transfer(first, retired_commands[i], &out) == XCSC_FFI_INVALID_ARGUMENT);
        release(&out);
    }
    assert(ana_transfer_v1(first, NULL, 1, &out) == XCSC_FFI_INVALID_ARGUMENT);
    release(&out);
    const char bind[] = "{\"product\":\"ana\",\"application_version\":\"1.0.0\",\"revision\":1,\"state_epoch\":\"ana-mobile-v1\",\"command\":{\"op\":\"bind\",\"server\":\"https://backup.example.com\",\"account_id\":\"00000000-0000-4000-8000-000000000001\",\"device_id\":\"00000000-0000-4000-8000-000000000002\"}}";
    int code = ana_transfer_v1(first, (const uint8_t *)bind, sizeof(bind)-1, &out);
    printf("fresh login bind: status %d\n", code); assert(code == XCSC_FFI_OK); release(&out);
    const char binding[] = "{\"product\":\"ana\",\"application_version\":\"1.0.0\",\"revision\":1,\"state_epoch\":\"ana-mobile-v1\",\"command\":{\"op\":\"binding\"}}";
    assert(ana_transfer_v1(first, (const uint8_t *)binding, sizeof(binding)-1, &out) == XCSC_FFI_OK);
    assert(out.bytes.length > 0); release(&out);
    char changed[sizeof(bind)]; memcpy(changed, bind, sizeof(bind));
    char *account = strstr(changed, "00000000-0000-4000-8000-000000000001"); assert(account); account[35] = '3';
    code = ana_transfer_v1(first, (const uint8_t *)changed, sizeof(changed)-1, &out);
    printf("same username after account recreation: Native status %d: %.*s\n", code, (int)out.bytes.length, out.bytes.data);
    assert(code == XCSC_FFI_INTERNAL_ERROR); release(&out);
    assert(ana_close_v1(first, &out) == XCSC_FFI_OK);
    release(&out);
    assert(ana_close_v1(first, &out) == XCSC_FFI_INVALID_HANDLE);
    release(&out);
    assert(ana_open_v1((const uint8_t *)path, (size_t)length, (const uint8_t *)config, sizeof(config) - 1, &out) == XCSC_FFI_OK);
    uint64_t second = out.value;
    assert(second != first);
    release(&out);
    assert(run_transfer(first, pending, &out) == XCSC_FFI_INVALID_HANDLE);
    release(&out);
    assert(ana_close_v1(second, &out) == XCSC_FFI_OK);
    release(&out);
    puts("current C ABI: lengths, statuses, owned results, all exports and stale handles passed");
    return 0;
}
