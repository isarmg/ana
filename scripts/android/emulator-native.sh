#!/usr/bin/env bash
set -euo pipefail

operation="${1:?record or install required}"
bundle="${2:?emulator native artifact directory required}"
library=x86_64/libana_mobile.so
source_sha="$(git rev-parse HEAD)"
test -s "$bundle/$library"
checksum="$(cd "$bundle" && sha256sum "$library")"

case "$operation" in
  record)
    printf '%s\n' "$source_sha" > "$bundle/SOURCE_COMMIT"
    printf '%s\n' "$checksum" > "$bundle/SHA256SUMS"
    ;;
  install)
    destination="${3:?JNI library destination required}"
    if [[ "$(cat "$bundle/SOURCE_COMMIT")" != "$source_sha" ]]; then
      echo 'Android emulator native artifact is from a different commit.' >&2
      exit 1
    fi
    if [[ "$(cat "$bundle/SHA256SUMS")" != "$checksum" ]]; then
      echo 'Android emulator native library checksum does not match.' >&2
      exit 1
    fi
    install -D "$bundle/$library" "$destination/$library"
    ;;
  *) echo "Unsupported Android emulator artifact operation: $operation" >&2; exit 2 ;;
esac
