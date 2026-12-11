#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
version=1.1.65
filename="openxr_loader_for_android-$version.aar"
archive="$root/build/openxr-sdk/$filename"
checksum=a298c326085b09181c85235fb04d37510939bd30938ed4322c093c09780e8643
url="https://repo.maven.apache.org/maven2/org/khronos/openxr/openxr_loader_for_android/$version/$filename"

matches_checksum() {
    local digest
    if command -v sha256sum >/dev/null; then
        digest=$(sha256sum < "$1")
    else
        digest=$(LC_ALL=C shasum -a 256 < "$1")
    fi
    if [[ "${digest%% *}" != "$checksum" ]]; then
        echo "OpenXR SDK checksum mismatch for $1." >&2
        return 1
    fi
}

if [[ ! -f "$archive" ]] || ! matches_checksum "$archive"; then
    mkdir -p "$(dirname "$archive")"
    download=$(mktemp "$archive.XXXXXX")
    trap 'rm -f "$download"' EXIT
    curl -fsSL --retry 2 "$url" -o "$download"
    matches_checksum "$download"
    mv "$download" "$archive"
fi

printf '%s\n' "$archive"
