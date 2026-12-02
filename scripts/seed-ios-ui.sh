#!/usr/bin/env bash
set -euo pipefail
simulator_udid="${1:?Expected simulator UDID}"
mode="${2:-all}"
case "$mode" in
  all|media|light|reset) ;;
  *) echo 'Expected all, media, light, or reset' >&2; exit 2 ;;
esac
[[ $# -le 2 ]] || exit 2
# Observe the real PhotoKit import phases without changing their order or inputs.
timed_phase() {
  local label="$1" started="$SECONDS" code
  shift
  printf 'iOS fixture phase %s started\n' "$label"
  if "$@"; then code=0; else code=$?; fi
  printf 'iOS fixture phase %s finished after %ss: exit %s\n' "$label" "$((SECONDS - started))" "$code"
  return "$code"
}
if [[ "$mode" != reset ]]; then
# Use deterministic generated photos; no personal media enters test artifacts.
fixture_dir="${RUNNER_TEMP:?}/ana-layout-photos"
mkdir -p "$fixture_dir"
timed_phase generate-photos python3 - "$fixture_dir" "$mode" <<'PY'
from pathlib import Path
import struct, sys, zlib
root = Path(sys.argv[1])
def chunk(kind, data):
    return struct.pack('>I', len(data)) + kind + data + struct.pack('>I', zlib.crc32(kind + data))

def write_photo(name, color):
    rows = b''.join(b'\0' + bytes(min(255, c + y // 5) for _ in range(320) for c in color) for y in range(240))
    png = b'\x89PNG\r\n\x1a\n' + chunk(b'IHDR', struct.pack('>IIBBBBB', 320, 240, 8, 2, 0, 0, 0))
    png += chunk(b'IDAT', zlib.compress(rows)) + chunk(b'IEND', b'')
    (root / name).write_bytes(png)

colors = [(62, 126, 160), (196, 139, 74), (86, 143, 112)]
for index in range(1, 9):
    write_photo(f'layout-photo-{index}.png', colors[(index - 1) % len(colors)])
if sys.argv[2] != 'light':
    page = (root / 'layout-photo-1.png').read_bytes()
    for index in range(1, 302):
        (root / f'gallery-page-{index:03}.png').write_bytes(page)
PY
if [[ "${ANA_IOS_SIMULATOR_READY:-}" != 1 ]]; then
  if ! xcrun simctl list devices booted -j | python3 -c 'import json,sys; target=sys.argv[1]; sys.exit(not any(d["udid"] == target for devices in json.load(sys.stdin)["devices"].values() for d in devices))' "$simulator_udid"; then
    timed_phase boot xcrun simctl boot "$simulator_udid"
  fi
  timed_phase bootstatus xcrun simctl bootstatus "$simulator_udid" -b
fi
if [[ "$mode" != light ]]; then
  gallery_pages=("$fixture_dir"/gallery-page-*.png)
  batch_size=50
  for ((offset=0; offset<${#gallery_pages[@]}; offset+=batch_size)); do
    timed_phase "import-gallery-pages-$((offset / batch_size + 1))" xcrun simctl addmedia "$simulator_udid" "${gallery_pages[@]:offset:batch_size}"
  done
fi
# The same synthetic H.264 clip exercises local playback on both platforms.
cp clients/android/app/src/androidTest/assets/video-preview.mp4 "$fixture_dir/layout-video.mp4"
timed_phase import-video xcrun simctl addmedia "$simulator_udid" "$fixture_dir/layout-video.mp4"
# Import the remaining fixtures; PhotoKit sorts by asset date, not import order.
layout_photos=()
for ((index=8; index>=1; index--)); do
  if [[ "$mode" == all ]]; then
    timed_phase "import-photo-$index" xcrun simctl addmedia "$simulator_udid" "$fixture_dir/layout-photo-$index.png"
  else
    layout_photos+=("$fixture_dir/layout-photo-$index.png")
  fi
done
if [[ "$mode" != all ]]; then
  timed_phase import-layout-photos xcrun simctl addmedia "$simulator_udid" "${layout_photos[@]}"
fi
fi

# Unit tests launch the host app first, and XCTest can deny its startup prompt.
# Reset that prior decision so UI tests exercise the real first-use prompt.
# On the dedicated UI simulator, reset Photos even if the host app was removed.
if [[ "$mode" == reset ]]; then
  timed_phase reset-photos-privacy xcrun simctl privacy "$simulator_udid" reset photos
elif [[ "$mode" == all ]] && xcrun simctl get_app_container "$simulator_udid" org.sarmg.ana app >/dev/null 2>&1; then
  timed_phase reset-photos-privacy xcrun simctl privacy "$simulator_udid" reset photos org.sarmg.ana
fi
