package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

final class SweepPipeline {
    private SweepPipeline() {}

    static SweepStitcher prepare(List<SweepStitcher.Frame> frames, SweepStitcher.Calibration camera,
                                 int maximumWidth, SweepStitcher.FrameReader previews,
                                 IntConsumer progress) throws IOException {
        if (!frames.isEmpty() && frames.get(0).cameraCenter() != null) {
            // OpenXR already supplies a gravity-aligned orientation and a measured camera path.
            progress.accept(100);
            return new SweepStitcher(frames, camera, maximumWidth);
        }
        LoopClosure.Alignment loop = LoopClosure.align(frames, camera, previews);
        List<SweepStitcher.Frame> aligned = loop.frames();
        var reconstruction = SweepTrajectory.estimate(aligned, camera, previews, progress);
        try {
            return stitch(reconstruction.frames(), reconstruction.camera(), maximumWidth, reconstruction.centers(),
                    SweepLeveling.fit(reconstruction.frames()), loop.matched());
        } catch (IOException rejected) {
            if (reconstruction.frames() == aligned && reconstruction.camera().equals(camera)) throw rejected;
            return stitch(aligned, camera, maximumWidth, Collections.emptyMap(), SweepLeveling.fit(aligned), loop.matched());
        }
    }

    private static SweepStitcher stitch(List<SweepStitcher.Frame> aligned, SweepStitcher.Calibration camera,
                                       int maximumWidth, Map<Path, SweepStitcher.Vector> centers, SweepLeveling leveling,
                                       boolean loopMatched)
            throws IOException {
        if (leveling != null) {
            try {
                return stitch(leveling.transformFrames(aligned), camera, maximumWidth,
                        leveling.transformCenters(centers), loopMatched);
            } catch (IOException rejected) {
                // Retain the sensor's level if the fitted plane leaves insufficient coverage.
            }
        }
        return stitch(aligned, camera, maximumWidth, centers, loopMatched);
    }

    private static SweepStitcher stitch(List<SweepStitcher.Frame> aligned, SweepStitcher.Calibration camera,
                                       int maximumWidth, Map<Path, SweepStitcher.Vector> centers,
                                       boolean loopMatched) throws IOException {
        if (!centers.isEmpty()) {
            try {
                return new SweepStitcher(aligned, camera, maximumWidth, centers, loopMatched);
            } catch (IOException rejected) {
                // A noisy reconstruction can leave gaps in the projected views.
            }
        }
        return new SweepStitcher(aligned, camera, maximumWidth, Collections.emptyMap(), loopMatched);
    }
}
