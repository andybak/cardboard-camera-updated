#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
archive="$root/app/libs/sdk-base-1.190.0.aar"
checksum=c3adeb2c0f235a4563f2d8b1abeabbfcdb3de6dcdbeb49e54515d209626d73c9
url=https://raw.githubusercontent.com/googlevr/gvr-android-sdk/ffda940638229c1a960e90326275f7c2a029fe1c/libraries/sdk-base-1.190.0.aar

matches_checksum() {
    local digest
    if command -v sha256sum >/dev/null; then
        digest=$(sha256sum < "$1")
    else
        digest=$(LC_ALL=C shasum -a 256 < "$1")
    fi
    if [[ "${digest%% *}" != "$checksum" ]]; then
        echo "Google VR SDK checksum mismatch for $1." >&2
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
