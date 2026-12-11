#!/usr/bin/env bash
set -euo pipefail

root=$(cd "$(dirname "$0")/.." && pwd)
src="$root/app/src/main/java/org/ixxyxr/sweepcamera"
out="$root/build/capture-check"
reference=${1:-"$root/CardboardCamera1.vr.jpg"}
mkdir -p "$out/classes"
if [[ -n "${JAVA_HOME:-}" ]]; then
    export PATH="$JAVA_HOME/bin:$PATH"
fi
python3 "$root/checks/check-output.py" extract "$reference" "$out"
javac --release 17 -encoding UTF-8 -d "$out/classes" \
    "$src/SweepStitcher.java" "$src/SweepTrajectory.java" "$src/LoopClosure.java" "$src/ExposureAlignment.java" \
    "$src/TrackingPyramid.java" "$src/SweepTracks.java" "$src/SweepBundle.java" \
    "$src/SweepLeveling.java" "$src/SweepPipeline.java" "$src/PanoramaEdges.java" "$src/PanoramaStorage.java" "$src/GlesPanorama.java" \
    "$src/YuvFrame.java" "$src/RgbFrame.java" "$src/CaptureVideoFormat.java" "$src/CaptureCameraSettings.java" \
    "$src/VrPhotoWriter.java" "$src/CaptureArchive.java" "$src/PoseTimeline.java" "$src/SweepMotion.java" "$src/FrameClock.java" \
    "$src/CaptureAudioFormat.java" "$src/SweepImu.java" \
    "$root/checks/SweepCheck.java" "$root/checks/CaptureTimingCheck.java" "$root/checks/ReplayPoses.java"
java -cp "$out/classes" org.ixxyxr.sweepcamera.CaptureTimingCheck
java -Djava.awt.headless=true -cp "$out/classes" org.ixxyxr.sweepcamera.SweepCheck "$out"
python3 "$root/checks/check-output.py" verify "$reference" "$out"
if [[ $# -eq 0 ]]; then
    cmp "$reference" "$out/reference-repacked.vr.jpg"
    echo "Original sample repackaged byte-for-byte from its two JPEGs, audio and crop"
fi
python3 "$root/checks/prepare-recording.py" "$out/captured-fixture.zip" "$out/captured-replay.zip"
"$root/scripts/replay-capture.sh" "$out/captured-replay.zip" "$out/captured-modern.vr.jpg"
python3 "$root/checks/check-output.py" verify-encoder "$reference" "$out/captured-modern.vr.jpg"
