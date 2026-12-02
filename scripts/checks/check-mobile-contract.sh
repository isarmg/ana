#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

fail() {
    echo "mobile ABI contract gate: $*" >&2
    exit 1
}

test ! -e crates/mobile-ffi/include/ana.h \
    || fail "the unversioned C header still exists"
test -f crates/mobile-ffi/include/ana_ffi_v1.h \
    || fail "the current C ABI header is missing"
test ! -e crates/mobile-ffi/include/ana_v0_2_r1.h \
    || fail "the removed NUL-string C ABI header remains"
if grep -R -I -n -E 'ana_v0_2_r1|NativeBridgeV02|withCString|@_silgen_name' crates/mobile-ffi/src clients/ios/Ana/Native/RustClient.swift clients/android/app/src/main; then
    fail "a removed mobile ABI implementation or caller remains"
fi
python3 scripts/check-mobile-header.py
for required_ios_property in \
    'NSPhotoLibraryUsageDescription:' \
    'NSPhotoLibraryAddUsageDescription:' \
    'BGTaskSchedulerPermittedIdentifiers:'; do
    grep -q -F "$required_ios_property" clients/ios/project.yml \
        || fail "the generated iOS Info.plist contract is missing: $required_ios_property"
done

if grep -R -I -n -E 'Java_org_sarmg_ana_NativeBridge_|native(Open|Close|Needs|Enqueue|Next|MarkUpload|MarkPart|MarkComplete|MarkFailed|Stats)([^[:alnum:]_]|$)' \
    crates/mobile-ffi/src clients/ios/Ana clients/android/app/src/main; then
    fail "a non-current unversioned native ABI entry point remains"
fi

if grep -R -I -n -E 'com[.]example|Java_com_example_' \
    crates/mobile-ffi/src clients/android/app/src clients/android/app/build.gradle.kts clients/ios; then
    fail "a development placeholder application identity remains"
fi

for required in \
    'ana-mobile-v1' \
    'client-v1.sqlite' \
    'backup-staging-v1' \
    'ana_open_v1' \
    'Java_org_sarmg_ana_NativeBridgeV1_open' \
    'org.sarmg.ana'; do
    # All platform clients live below clients/; keeping this gate on the
    # canonical paths makes directory drift fail visibly in CI.
    grep -R -I -q -F "$required" crates/mobile-ffi crates/client-core clients/android clients/ios \
        || fail "required mobile contract marker is missing: $required"
done

for workflow in .github/workflows/build.yml .github/workflows/release.yml; do
    grep -q -F 'bash scripts/ios/verify-ios-toolchain.sh' "$workflow" \
        || fail "$workflow must verify stable Xcode 27 and iOS 27 SDKs"
    grep -q -F 'python3 scripts/release/package-ios-ipa.py' "$workflow" \
        || fail "$workflow must package the device app as an IPA"
    grep -q -E '^[[:space:]]*(path:[[:space:]]*)?dist/\*\.ipa[[:space:]]*$' "$workflow" \
        || fail "$workflow must upload the IPA artifact"
    grep -q -F 'runs-on: xcode-27' "$workflow" \
        || fail "$workflow must use the reviewed Xcode 27 image"
    grep -q -F 'DEVELOPER_DIR: /Applications/Xcode_27.app/Contents/Developer' "$workflow" \
        || fail "$workflow must select the stable Xcode 27 application"
    grep -q -F 'sdkmanager "platforms;android-37.0" "build-tools;37.0.0"' "$workflow" \
        || fail "$workflow must install the stable Android 37 SDK and build tools"
done
for android_setting in 'compileSdk = 37' 'targetSdk = 37' 'buildToolsVersion = "37.0.0"'; do
    grep -q -F "$android_setting" clients/android/app/build.gradle.kts \
        || fail "the Android application must use the current stable API: $android_setting"
done
grep -q -F 'minSdk = 30' clients/android/app/build.gradle.kts \
    || fail "the Android application must match the tested minimum SDK"
grep -q -F 'iOS: "27.0"' clients/ios/project.yml \
    || fail "the iOS application and tests must require iOS 27.0"
grep -q -F 'export IPHONEOS_DEPLOYMENT_TARGET=27.0' scripts/build-ios-rust.sh \
    || fail "the Rust iOS slices must require iOS 27.0"
if grep -q -F 'unsigned.tar.gz' .github/workflows/release.yml; then
    fail "iOS releases must publish IPA files rather than app tarballs"
fi

echo "mobile ABI and state-epoch static gate passed"
