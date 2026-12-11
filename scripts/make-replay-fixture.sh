#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 1 || $1 != *.zip ]]; then
    echo "Usage: make-replay-fixture.sh output.zip" >&2
    exit 1
fi

root=$(cd "$(dirname "$0")/.." && pwd)
src="$root/app/src/main/java/org/ixxyxr/sweepcamera"
output="$1"
if [[ "$output" != /* ]]; then
    output="$PWD/$output"
fi
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
mkdir "$scratch/classes" "$scratch/frames"
if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi
javac --release 17 -encoding UTF-8 -d "$scratch/classes" \
    "$src/SweepStitcher.java" "$src/SweepTrajectory.java" "$src/LoopClosure.java" "$src/ExposureAlignment.java" \
    "$src/TrackingPyramid.java" "$src/SweepTracks.java" "$src/SweepBundle.java" \
    "$src/SweepLeveling.java" "$src/SweepPipeline.java" "$src/PanoramaEdges.java" "$src/PanoramaStorage.java" "$src/GlesPanorama.java" \
    "$src/YuvFrame.java" "$src/RgbFrame.java" "$src/CaptureVideoFormat.java" \
    "$src/VrPhotoWriter.java" "$src/CaptureArchive.java" \
    "$root/checks/SweepCheck.java" "$root/checks/ReplayPoses.java"
java -Djava.awt.headless=true -cp "$scratch/classes" org.ixxyxr.sweepcamera.SweepCheck "$scratch/frames" replay-fixture
(
    cd "$scratch/frames"
    ffmpeg -v error -framerate 30 -i 'frame-%06d.png' -f lavfi -i 'sine=frequency=550:sample_rate=44100' \
        -shortest -c:v libx264 -profile:v baseline -pix_fmt yuv420p -crf 16 \
        -c:a aac -ac 1 -b:a 128k capture.mp4
    zip -q "$scratch/recording.zip" capture.mp4 modern-poses.tsv legacy-poses.tsv legacy-camera.properties
)
mv "$scratch/recording.zip" "$output"
echo "$output"
