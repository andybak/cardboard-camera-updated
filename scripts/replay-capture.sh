#!/usr/bin/env bash
set -euo pipefail

if [[ $# -lt 2 || $# -gt 3 || ($# -eq 3 && ${3:-} != --gles) ]]; then
    echo "Usage: replay-capture.sh recording.zip output.vr.jpg [--gles]" >&2
    exit 1
fi
if [[ $# -eq 3 && (! -f "${SWEEP_EGL_LIBRARY:-}" || ! -f "${SWEEP_GLES_LIBRARY:-}" ||
                  ! -f "${SWEEP_GLES_HEADERS:-}/EGL/egl.h" || ! -f "${SWEEP_GLES_HEADERS:-}/GLES2/gl2.h") ]]; then
    echo "Set SWEEP_EGL_LIBRARY and SWEEP_GLES_LIBRARY to host libraries and SWEEP_GLES_HEADERS to their include directory." >&2
    exit 1
fi

root=$(cd "$(dirname "$0")/.." && pwd)
src="$root/app/src/main/java/org/ixxyxr/sweepcamera"
classes=$(mktemp -d)
trap 'rm -rf "$classes"' EXIT
if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi
cmake -S "$root/app/src/main/cpp" -B "$classes/native" -DCMAKE_BUILD_TYPE=Release \
    -DSWEEP_EGL_LIBRARY="${SWEEP_EGL_LIBRARY:-}" -DSWEEP_GLES_LIBRARY="${SWEEP_GLES_LIBRARY:-}" \
    -DSWEEP_GLES_HEADERS="${SWEEP_GLES_HEADERS:-}" >/dev/null
cmake --build "$classes/native" --parallel 4 >/dev/null
javac --release 17 -encoding UTF-8 -d "$classes" \
    "$src/SweepStitcher.java" "$src/SweepTrajectory.java" "$src/LoopClosure.java" "$src/ExposureAlignment.java" \
    "$src/TrackingPyramid.java" "$src/SweepTracks.java" "$src/SweepBundle.java" \
    "$src/SweepLeveling.java" "$src/PanoramaEdges.java" "$src/PanoramaStorage.java" "$src/GlesPanorama.java" \
    "$src/SweepPipeline.java" "$src/VrPhotoWriter.java" "$src/LegacyJpeg.java" \
    "$root/checks/ReplayPoses.java" "$root/checks/ReplayCapture.java"
java -Djava.awt.headless=true -Djava.library.path="$classes/native" -cp "$classes" \
    org.ixxyxr.sweepcamera.ReplayCapture "$@"
