#!/usr/bin/env bash
set -euo pipefail

android_api="${1:-37}"
case "$android_api" in
  30|36) android_image="android-$android_api" ;;
  37) android_image="android-37.0" ;;
  *) echo "Unsupported Android test API: $android_api" >&2; exit 2 ;;
esac
if [[ "${2:-}" == --system-image ]]; then
  printf 'system-images;%s;google_apis;x86_64\n' "$android_image"
  exit 0
fi

# A fresh, dedicated CI AVD; never targets a connected physical device.
sdk_root="${ANDROID_HOME:?Android SDK required}"
avd_name="ana-api$android_api-${GITHUB_RUN_ID:?CI run ID required}-${GITHUB_RUN_ATTEMPT:-1}"
# New SDK tools and emulator releases can choose different default AVD homes.
# Pin both to this run's isolated directory; do not repurpose the user's HOME.
avd_storage="$(mktemp -d "${RUNNER_TEMP:?}/ana-avd.XXXXXX")"
results="$RUNNER_TEMP/ana-android-tests/api-$android_api"
mkdir -p "$results"
export ANDROID_USER_HOME="$avd_storage"
export ANDROID_AVD_HOME="$avd_storage/avd"
mkdir -p "$ANDROID_AVD_HOME"
serial=emulator-5554
emulator_pid=""
cleanup() {
  if [[ -n "$emulator_pid" ]]; then
    # QEMU can acknowledge emu kill without exiting on hosted runners.
    # Bound both the adb request and process shutdown before reaping the child.
    timeout --kill-after=2s 10s "$sdk_root/platform-tools/adb" -s "$serial" emu kill || true
    kill "$emulator_pid" 2>/dev/null || true
    for ((attempt=0; attempt<10; attempt++)); do
      kill -0 "$emulator_pid" 2>/dev/null || break
      sleep 1
    done
    if kill -0 "$emulator_pid" 2>/dev/null; then
      echo 'Emulator did not exit after SIGTERM; stopping this CI child with SIGKILL.'
      kill -KILL "$emulator_pid" 2>/dev/null || true
    fi
    wait "$emulator_pid" 2>/dev/null || true
  fi
  timeout --kill-after=2s 15s avdmanager delete avd -n "$avd_name" || true
}
trap cleanup EXIT
test -r /dev/kvm && test -w /dev/kvm
printf 'no\n' | avdmanager create avd -n "$avd_name" -k "system-images;$android_image;google_apis;x86_64"
test -f "$ANDROID_AVD_HOME/$avd_name.ini"
"$sdk_root/emulator/emulator" -list-avds | grep -Fx "$avd_name"
# Keep headless CI video decoding in the Android guest, alongside SwiftShader
# graphics. The goldfish host decoder in the API 37 image fails its shared
# MessageQueue SELinux check; the same playback tests still exercise MediaCodec.
# https://android.googlesource.com/platform/external/qemu/+/emu-master-dev/android/data/advancedFeatures.ini
grep -Eq '^HardwareDecoder[[:space:]]*=' "$sdk_root/emulator/lib/advancedFeatures.ini"
"$sdk_root/emulator/emulator" -avd "$avd_name" -port 5554 -no-window -no-audio \
  -no-boot-anim -no-snapshot -gpu swiftshader_indirect -feature -HardwareDecoder \
  >"$results/emulator.log" 2>&1 &
emulator_pid=$!
booted=false
boot_deadline=$((SECONDS + 360))
while ((SECONDS < boot_deadline)); do
  kill -0 "$emulator_pid" 2>/dev/null || { tail -100 "$results/emulator.log"; exit 1; }
  if [[ "$(timeout --kill-after=2s 5s "$sdk_root/platform-tools/adb" -s "$serial" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then
    booted=true
    break
  fi
  sleep 3
done
if [[ "$booted" != true ]]; then
  tail -100 "$results/emulator.log"
  echo 'Android emulator did not finish booting within six minutes.' >&2
  exit 1
fi
test "$(timeout --kill-after=2s 10s "$sdk_root/platform-tools/adb" -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')" = "$android_api"
test "$(timeout --kill-after=2s 10s "$sdk_root/platform-tools/adb" -s "$serial" shell getprop ro.boot.qemu.hwcodec.avcdec | tr -d '\r')" != 2
test "$(timeout --kill-after=2s 10s "$sdk_root/platform-tools/adb" -s "$serial" shell getenforce | tr -d '\r')" = Enforcing
test_status=0
ANDROID_SERIAL="$serial" timeout --kill-after=30s 10m gradle -p clients/android -PanaEmulatorTests=true connectedDebugAndroidTest || test_status=$?
for directory in clients/android/app/build/reports/androidTests clients/android/app/build/outputs/androidTest-results; do
  if [[ -d "$directory" ]]; then cp -a "$directory" "$results/"; fi
done
exit "$test_status"
