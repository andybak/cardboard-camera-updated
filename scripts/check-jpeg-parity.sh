#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 3 ]]; then
    echo "Usage: check-jpeg-parity.sh ghidra-home project-directory project-name" >&2
    exit 1
fi

root=$(cd "$(dirname "$0")/.." && pwd)
src="$root/app/src/main/java/org/ixxyxr/sweepcamera"
out="$root/build/capture-check/jpeg-parity"
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
mkdir -p "$out" "$scratch/classes" "$scratch/settings" "$scratch/cache" "$scratch/ghidra-temp"

if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi
cmake -S "$root/app/src/main/cpp" -B "$scratch/native" -DCMAKE_BUILD_TYPE=Release >/dev/null
cmake --build "$scratch/native" --parallel 4 >/dev/null
javac --release 17 -d "$scratch/classes" "$src/LegacyJpeg.java" "$root/checks/EncodeJpegFixture.java"

python3 - "$scratch" <<'PY'
from pathlib import Path
import sys

directory = Path(sys.argv[1])
(directory / 'gray.rgb').write_bytes(bytes([128]) * 16 * 16 * 3)
(directory / 'gradient.rgb').write_bytes(bytes(
    channel for y in range(32) for x in range(32) for channel in (8 * x, 8 * y, x * y & 255)
))
(directory / 'checker.rgb').write_bytes(bytes(
    channel for y in range(33) for x in range(49)
    for channel in ((220, 30, x * y & 255) if (x // 4 + y // 7) % 2 else (25, 200, 255 - (x * y & 255)))
))
PY

ffmpeg -v error -i "$root/CardboardCamera1.vr.jpg" -vf 'crop=96:64' -frames:v 1 \
    -pix_fmt rgb24 -f rawvideo "$scratch/scene.rgb"

fixtures=(gray:16:16 gradient:32:32 checker:49:33 scene:96:64)
replay=()
for fixture in "${fixtures[@]}"; do
    IFS=: read -r name width height <<< "$fixture"
    rgb="$scratch/$name.rgb"
    java --enable-native-access=ALL-UNNAMED -Djava.library.path="$scratch/native" -cp "$scratch/classes" \
        org.ixxyxr.sweepcamera.EncodeJpegFixture "$rgb" "$width" "$height" "$scratch/$name-modern.jpg"
    replay+=(-postScript ReplayNativeJpeg.java "$root/decompiled/native/libcyclops.so" \
        "$rgb" "$width" "$height" "$scratch/$name-original.jpg")
done

JAVA_TOOL_OPTIONS="${JAVA_TOOL_OPTIONS:-} -Dapplication.settingsdir=$scratch/settings -Dapplication.cachedir=$scratch/cache -Dapplication.tempdir=$scratch/ghidra-temp" \
    "$1/support/analyzeHeadless" "$2" "$3" -process libcyclops.so -readOnly -noanalysis \
    -scriptPath "$root/checks/ghidra" "${replay[@]}" -log "$out/ghidra.log" > "$out/replay.log" 2>&1

for fixture in "${fixtures[@]}"; do
    name=${fixture%%:*}
    if [[ ! -s "$scratch/$name-original.jpg" ]]; then
        echo "The original encoder did not finish $name. See $out/replay.log." >&2
        exit 1
    fi
    cp "$scratch/$name-original.jpg" "$scratch/$name-modern.jpg" "$out/"
    cmp "$out/$name-original.jpg" "$out/$name-modern.jpg"
    echo "$name: byte-for-byte JPEG match"
done
