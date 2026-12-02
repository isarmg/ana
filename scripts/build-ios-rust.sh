#!/usr/bin/env bash
set -euo pipefail

slice="${1:-all}"
[[ $# -le 1 ]] || { echo 'Expected at most one slice argument' >&2; exit 2; }
case "$slice" in
  all|simulator|device) ;;
  *) echo 'Expected all, simulator, or device' >&2; exit 2 ;;
esac

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
VENDOR="$ROOT/clients/ios/Vendor"
version="$(< "$ROOT/VERSION")"
version="${version%$'\r'}"
if [[ ! "$version" =~ ^(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]{0,2})\.(0|[1-9][0-9]{0,2})$ ]]; then
  echo 'VERSION must contain a canonical major.minor.patch mobile version' >&2
  exit 2
fi
build_number=$((BASH_REMATCH[1] * 1000000 + BASH_REMATCH[2] * 1000 + BASH_REMATCH[3]))
if (( build_number > 2147483647 )); then
  echo 'VERSION exceeds the Android versionCode range' >&2
  exit 2
fi
rm -rf "$VENDOR/AnaRust.xcframework"
mkdir -p "$VENDOR/device/headers" "$VENDOR/simulator/headers"

cd "$ROOT"
# Match the Swift application and test deployment target for both native slices.
export IPHONEOS_DEPLOYMENT_TARGET=27.0
libraries=()
if [[ "$slice" == all || "$slice" == device ]]; then
  cargo build -p ana-mobile --release --locked --target aarch64-apple-ios
  cp crates/mobile-ffi/include/ana_ffi_v1.h crates/mobile-ffi/include/module.modulemap "$VENDOR/device/headers/"
  libraries+=(-library target/aarch64-apple-ios/release/libana_mobile.a -headers "$VENDOR/device/headers/")
fi
if [[ "$slice" == all || "$slice" == simulator ]]; then
  simulator_args=(--release --locked --target aarch64-apple-ios-sim)
  if [[ "${ANA_IOS_SIMULATOR_CI:-0}" == 1 ]]; then
    # Reduce the LLVM work for the engine used by hosted UI and state tests.
    simulator_args+=(--config profile.release.package.ana-core.opt-level=1
                    --config profile.release.package.ana-mobile.opt-level=1)
  fi
  cargo build -p ana-mobile "${simulator_args[@]}"
  cp crates/mobile-ffi/include/ana_ffi_v1.h crates/mobile-ffi/include/module.modulemap "$VENDOR/simulator/headers/"
  libraries+=(-library target/aarch64-apple-ios-sim/release/libana_mobile.a -headers "$VENDOR/simulator/headers/")
fi

xcodebuild -create-xcframework "${libraries[@]}" -output "$VENDOR/AnaRust.xcframework"
printf 'MARKETING_VERSION = %s\nCURRENT_PROJECT_VERSION = %s\n' "$version" "$build_number" > "$VENDOR/AnaVersion.xcconfig"
