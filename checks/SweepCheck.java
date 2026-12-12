package org.ixxyxr.sweepcamera;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.ZipInputStream;
import javax.imageio.ImageIO;

public final class SweepCheck {
    private static final SweepStitcher.Calibration CAMERA =
            new SweepStitcher.Calibration(300, 220, 240, 240, 149.5, 109.5);
    private static final int NEAR = 0xffff0000;
    private static final int FAR = 0xff00ff00;

    public static void main(String[] args) throws IOException, NoSuchAlgorithmException {
        Path directory = Path.of(args[0]);
        if (args.length == 2 && args[1].equals("replay-fixture")) {
            writeReplayFrames(directory);
            return;
        }
        repackageOriginal(directory);
        checkVideoCapture(directory);
        checkArchiveTimestamp(directory);
        checkReplayTiming(directory);
        List<SweepStitcher.Frame> full = frames(-180, 178, 2);
        SweepStitcher closed = new SweepStitcher(full, CAMERA, 1500);
        require(closed.crop().width() == closed.crop().fullWidth(), "360° sweep wraps to full width");
        require(closed.crop().top() == 272 && closed.crop().height() == 206,
                "the level sweep retains the original engine's projected vertical extent");
        SweepStitcher.Raster left = closed.render(false, SweepCheck::scene, p -> {});
        SweepStitcher.Raster right = closed.render(true, SweepCheck::scene, p -> {});
        double nearShift = center(left, NEAR) - center(right, NEAR);
        double farShift = center(left, FAR) - center(right, FAR);
        require(farShift > 1 && nearShift > farShift * 2,
                "left and right eyes have correctly ordered, depth-dependent disparity");
        require(seamError(left) < 6 && seamError(right) < 6, "the 360° panorama wraps at the seam");
        checkLoopClosure(1);
        checkLoopClosure(-1);
        checkThreeAxisLoopClosure();
        checkLoopCoverage();
        checkSubpixelTracking();
        checkFullSeam(false);
        checkFullSeam(true);
        checkRecordingOrder(false);
        checkRecordingOrder(true);
        checkExposure(full, closed);
        checkNativeExposureFit();
        checkTrackedExposure();
        checkColumnWeights();
        checkImageCoverage();
        checkHeadsetCoverage();
        checkMeasuredCenters();
        checkSharedTrackBundle();
        checkSharedFocalCalibration();
        checkTrajectory();
        checkLeveling();
        checkPartialCrop(960, -90, 90, 0, 0, false, 0, 650, 121);
        checkPartialCrop(960, -90, 90, 13.25, 0, true, 155, 650, 180);
        checkPartialCrop(1512, -90, 90, -14.3, 90, false, 0, 962, 114);
        checkPartialCrop(1500, -90, 90, 0, 0, false, 0, 1014, 121);
        checkPartialCrop(960, 15, 115, 0, 90, false, 0, 396, 74);
        checkPartialCrop(960, -150, 150, 0, 0, false, 0, 784, 147);
        checkPartialCrop(960, 116, 236, 11, 0, true, 315, 490, 210);
        checkPartialCrop(1512, -75, 93, 4, 18, false, 0, 908, 108);
        checkVerticalViewSelection();
        checkVerticalEdges();
        checkSeamBlend(244, false, "962779777e1593b9391343e163ca50a00d42f76b54b375ab8c9c9e73bf54478c");
        checkSeamBlend(1506, false, "5e562dc65be1b06825dca141c99a02b5532375c2719f2a395f231aaaf3922fcf");
        checkSeamBlend(3584, false, "c657cf7d6deb2889fbab4f4313df6f830c075a7b53853cb6f92077bade42154b");
        checkSeamBlend(19, true, "87061d0267ec40360242daf5dc277f45d6d2f4b020e9063d86f900e8eb129bc2");
        checkSeamBlend(32, true, "4a3bb6dad4ba7b036c913bf3a0b347552abcadb9c9ff945e28ae933674868936");
        checkSeamBlend(37, true, "027031565fc5261f86f4af8f9016fcb17b2359466460c433442ca5181a276372");

        List<SweepStitcher.Frame> partial = frames(-90, 90, 2);
        SweepStitcher open = new SweepStitcher(partial, CAMERA, 960);
        require(open.crop().left() == 0 && open.crop().width() < open.crop().fullWidth(),
                "partial coverage across the seam is stored as a crop starting at column zero");
        SweepStitcher.Raster clockwise = open.render(false, SweepCheck::scene, p -> {});
        Collections.reverse(partial);
        SweepStitcher reverse = new SweepStitcher(partial, CAMERA, 960);
        SweepStitcher.Raster counterclockwise = reverse.render(false, SweepCheck::scene, p -> {});
        require(reverse.crop().left() > 0 && open.crop().width() == reverse.crop().width()
                        && Arrays.equals(clockwise.pixels(), counterclockwise.pixels()),
                "opposite first-camera headings place the same projected view on different canvas columns");
        checkSidewaysSensor(partial, counterclockwise, reverse.crop());
        try {
            new SweepStitcher(frames(-90, 90, 10), CAMERA, 960);
            throw new AssertionError("A gap over the maximum was accepted");
        } catch (IOException expected) {
            require(expected.getMessage().contains("angles"), "missing angles are reported");
        }

        Path leftFile = directory.resolve("left.jpg");
        Path rightFile = directory.resolve("right.jpg");
        jpeg(left, leftFile);
        jpeg(right, rightFile);
        try (var output = Files.newOutputStream(directory.resolve("synth-with-audio.vr.jpg"))) {
            VrPhotoWriter.write(output, leftFile, rightFile, directory.resolve("reference.m4a"), closed.crop(), directory);
        }
        try (var output = Files.newOutputStream(directory.resolve("synth-silent.vr.jpg"))) {
            VrPhotoWriter.write(output, leftFile, rightFile, null, closed.crop(), directory);
        }
        writeArchiveFixture(directory);
        System.out.printf("Full sweep %d × %d, near disparity %.2f px, far disparity %.2f px%n",
                closed.crop().width(), closed.crop().height(), nearShift, farShift);
        System.out.println("Partial sweep, reverse direction, orbit fitting, exposure, seam and capture-gap checks passed");
    }

    private static void repackageOriginal(Path directory) throws IOException {
        int[] crop = Arrays.stream(Files.readString(directory.resolve("reference-crop.tsv")).split("\\t"))
                .mapToInt(Integer::parseInt).toArray();
        try (var output = Files.newOutputStream(directory.resolve("reference-repacked.vr.jpg"))) {
            VrPhotoWriter.write(output, directory.resolve("reference-left.jpg"), directory.resolve("reference-right.jpg"),
                    directory.resolve("reference.m4a"),
                    new SweepStitcher.Crop(crop[0], crop[1], crop[2], crop[3], crop[4]), directory);
        }
    }

    private static void writeArchiveFixture(Path directory) throws IOException {
        var input = new ArrayList<SweepStitcher.Frame>();
        var timing = new ArrayList<Long>();
        Path images = Files.createTempDirectory(directory, "archive-frames-");
        try {
            long now = 123_456_789_000L;
            for (var frame : frames(-90, 90, 6)) {
                Path image = images.resolve(frame.image() + ".jpg");
                jpeg(varyingOrbitView(frame.image()), image);
                input.add(new SweepStitcher.Frame(image, frame.yaw(), frame.right(), frame.down(), frame.forward()));
                timing.add(now);
                now += input.size() % 2 == 0 ? 27_000_000L : 43_000_000L;
            }
            try (var output = Files.newOutputStream(directory.resolve("captured-fixture.zip"))) {
                CaptureArchive.write(output, input, timing, CAMERA, true, directory.resolve("reference.m4a"));
            }
        } finally {
            try (var files = Files.newDirectoryStream(images)) {
                for (Path image : files) {
                    Files.deleteIfExists(image);
                }
            }
            Files.deleteIfExists(images);
        }
    }

    private static void checkLoopClosure(int direction) throws IOException {
        List<SweepStitcher.Frame> drifted = new ArrayList<>();
        for (int degrees = 0; degrees <= 360; degrees += 2) {
            int actual = direction * degrees;
            double yaw = Math.toRadians(actual + 2.5 * degrees / 360);
            drifted.add(frame(actual, yaw));
        }
        LoopClosure.Alignment aligned = LoopClosure.align(drifted, CAMERA, SweepCheck::texturedView);
        require(aligned.matched(), "loop closure verifies correspondence at the seam");
        SweepStitcher.Frame last = aligned.frames().get(drifted.size() - 1);
        require(Math.abs(Math.toDegrees(last.yaw()) - direction * 360) < .55,
                "loop closure removes a deliberate yaw drift in both directions");
    }

    private static void checkThreeAxisLoopClosure() throws IOException {
        var axis = new SweepStitcher.Vector(.42, .36, -.83);
        axis = axis.scaled(1 / axis.length());
        List<SweepStitcher.Frame> drifted = new ArrayList<>();
        for (int degrees = 0; degrees <= 360; degrees += 3) {
            var actual = frame(degrees, Math.toRadians(degrees));
            double drift = Math.toRadians(3.7 * degrees / 360);
            var forward = rotate(actual.forward(), axis, drift);
            double yaw = actual.yaw() + Math.IEEEremainder(Math.atan2(forward.x(), forward.y()) - actual.yaw(),
                    SweepStitcher.TURN);
            drifted.add(new SweepStitcher.Frame(actual.image(), yaw, rotate(actual.right(), axis, drift),
                    rotate(actual.down(), axis, drift), forward));
        }
        var aligned = LoopClosure.align(drifted, CAMERA, path -> texturedView(path, 4));
        var last = aligned.frames().get(drifted.size() - 1);
        var upright = frame(360, 0);
        double remaining = Math.max(Math.acos(Math.min(1, last.down().dot(upright.down()))),
                Math.acos(Math.min(1, last.forward().dot(upright.forward()))));
        require(Math.toDegrees(remaining) < .6, "matching the sweep ends removes yaw, pitch and roll drift together");
        require(aligned.frames().get(0) == drifted.get(0), "drift correction keeps the first camera fixed");
        var unmatched = LoopClosure.align(drifted, CAMERA, SweepCheck::alternatingLight);
        require(unmatched.frames() == drifted && !unmatched.matched(),
                "loop closure preserves unverified poses when the scene has no features");
    }

    private static void checkLoopCoverage() throws IOException {
        var views = frames(0, 346, 2);
        var matched = LoopClosure.align(views, CAMERA, path -> texturedView(path, 4));
        require(matched.matched() && matched.frames() == views,
                "overlapping end views verify a loop without requiring a gyro correction");
        var partial = new SweepStitcher(views, CAMERA, 1500);
        var full = new SweepStitcher(matched.frames(), CAMERA, 1500, Map.of(), matched.matched());
        // Widths come from the original ARMv7 coverage and crop function with the same eye bearings.
        require(partial.crop().width() == 1416 && full.crop().width() == 1500,
                "a matched loop can fill a gap left by a partial sweep of the same angular span");

        var nearlyCircular = new SweepStitcher(frames(0, 356, 2), CAMERA, 1500);
        require(nearlyCircular.crop().width() == 1500,
                "the two eyes together can cover a full circle before the camera completes a turn");

        var longRadius = frames(0, 358, 2);
        var centers = new HashMap<Path, SweepStitcher.Vector>();
        for (var frame : longRadius) centers.put(frame.image(), frame.forward().scaled(2));
        var incomplete = new SweepStitcher(longRadius, CAMERA, 1500, centers);
        require(incomplete.crop().width() == 1484,
                "a two-degree gap can remain partial when the eyes' combined coverage falls short");
    }

    private static void checkExposure(List<SweepStitcher.Frame> frames, SweepStitcher stitcher)
            throws IOException {
        double[] gains = stitcher.alignExposure(SweepCheck::alternatingLight, p -> {});
        require(gains.length == frames.size(), "exposure has one multiplier per source view");
        List<SweepStitcher.Frame> reverse = new ArrayList<>(frames);
        Collections.reverse(reverse);
        List<Path> reads = new ArrayList<>();
        double[] reverseGains = new SweepStitcher(reverse, CAMERA, stitcher.crop().fullWidth()).alignExposure(path -> {
            reads.add(path);
            return alternatingLight(path);
        }, p -> {});
        require(reads.get(0).equals(reverse.get(0).image()) && reads.get(reads.size() - 1).equals(frames.get(0).image()),
                "reverse sweep exposure reads frames in recording order");
        for (int i = 0; i < gains.length; i++) {
            require(Math.abs(gains[i] - reverseGains[gains.length - 1 - i]) < 1e-6,
                    "reverse sweep gives each exposure gain back to the matching render view");
        }
        double dark = 0;
        double bright = 0;
        for (int i = 0; i < gains.length; i += 2) {
            dark += gains[i];
            bright += gains[i + 1];
        }
        require(dark / bright > 1.35, "neighbor observations recover alternating source exposures");
        SweepStitcher.Raster raw = stitcher.render(false, SweepCheck::alternatingLight, p -> {});
        SweepStitcher.Raster balanced = stitcher.render(false, SweepCheck::alternatingLight, gains, p -> {});
        require(midlineSpread(balanced) < midlineSpread(raw) * .2,
                "exposure correction reduces visible brightness bands");
        require(SweepStitcher.balance(0xffffffff, .75) == 0xffffffff,
                "white highlights retain their original value");
        int red = SweepStitcher.balance(0xffe03020, 1.5);
        require(((red >> 16) & 255) == 255 && (red & 255) < 40,
                "saturated channels share the same clamped multiplier");
    }

    private static void checkImageCoverage() throws IOException {
        double pitch = Math.toRadians(35);
        var upward = frame(0, 0);
        upward = new SweepStitcher.Frame(upward.image(), upward.yaw(), upward.right(),
                new SweepStitcher.Vector(0, Math.sin(pitch), -Math.cos(pitch)),
                new SweepStitcher.Vector(0, Math.cos(pitch), Math.sin(pitch)));
        require(SweepStitcher.seesBearing(upward, CAMERA, 0, 1),
                "the bearing test keeps the camera's elevation");
        require(!SweepStitcher.seesBearing(frame(0, 0), CAMERA, 0, -1),
                "an image is not projected in the opposite direction from its camera");
        double outside = Math.toRadians(45);
        require(!SweepStitcher.seesBearing(upward, CAMERA, Math.sin(outside), Math.cos(outside)),
                "the bearing test rejects rays beyond the image bounds");

        var narrowLens = new SweepStitcher.Calibration(300, 420, 2900, 2900, 149.5, 209.5);
        var sparse = new SweepStitcher(frames(-35, 35, 7), narrowLens, 1500);
        int[] white = new int[narrowLens.width() * narrowLens.height()];
        Arrays.fill(white, 0xffffffff);
        var image = new SweepStitcher.Raster(narrowLens.width(), narrowLens.height(), white);
        for (boolean right : new boolean[]{false, true}) {
            var raster = sparse.render(right, path -> image, p -> {});
            int row = raster.height() / 2 * raster.width();
            boolean foundGap = false;
            boolean foundImage = false;
            for (int x = 0; x < raster.width(); x++) {
                double bearing = Math.toDegrees(sparse.columnYaw(x));
                if (Math.abs(bearing - 3.5) < .35) {
                    require(raster.pixels()[row + x] == 0xff000000, "a column unseen by both views remains masked");
                    foundGap = true;
                }
                if (Math.abs(bearing) < .35 && raster.pixels()[row + x] == 0xffffffff) foundImage = true;
            }
            require(foundGap && foundImage, "the same panorama contains covered and uncovered columns");
        }
    }

    private static void checkHeadsetCoverage() throws IOException {
        int[] pixels = new int[CAMERA.width() * CAMERA.height()];
        Arrays.fill(pixels, 0xff808080);
        var image = new SweepStitcher.Raster(CAMERA.width(), CAMERA.height(), pixels);
        for (int span : new int[]{32, 300, 360}) {
            var poses = new ArrayList<SweepStitcher.Frame>();
            for (var frame : frames(0, span, 2)) {
                double yaw = frame.yaw();
                var center = frame.forward().scaled(.16).plus(frame.right().scaled(-.032))
                        .plus(new SweepStitcher.Vector(.24 * Math.sin(2 * yaw), .30 * Math.sin(yaw), 0));
                poses.add(new SweepStitcher.Frame(frame.image(), yaw, frame.right(), frame.down(), frame.forward(), center));
            }
            for (boolean reverse : new boolean[]{false, true}) {
                if (reverse) Collections.reverse(poses);
                var stitcher = SweepPipeline.prepare(poses, CAMERA, 720, path -> image, progress -> {});
                require((stitcher.crop().width() == stitcher.crop().fullWidth()) == (span == 360),
                        "a headset panorama wraps only when both eyes cover the full turn");
                require(stitcher.crop().width() > (span < 40 ? 100 : 470) && stitcher.crop().height() > 80,
                        "the shared coverage leaves a usable crop");
                for (boolean right : new boolean[]{false, true}) {
                    var rendered = stitcher.render(right, path -> image, progress -> {});
                    require(Arrays.stream(rendered.pixels()).noneMatch(pixel -> (pixel & 255) < 100),
                            "translation during a headset sweep leaves no black regions in either eye");
                }
            }
        }
    }

    private static void checkRecordingOrder(boolean reverse) throws IOException {
        List<SweepStitcher.Frame> sweep = frames(20, 100, 2);
        if (reverse) Collections.reverse(sweep);
        var reference = new SweepStitcher(sweep, CAMERA, 384);
        int backtrack = reverse ? 81 : 39;
        sweep.add(11, frame(backtrack, Math.toRadians(backtrack)));
        var replay = new SweepStitcher(sweep, CAMERA, 384);
        require(reference.crop().equals(replay.crop()), "a reverse step leaves the stereo crop unchanged");
        for (boolean right : new boolean[]{false, true}) {
            int[] expected = reference.render(right, SweepCheck::scene, p -> {}).pixels();
            int[] actual = replay.render(right, SweepCheck::scene, p -> {}).pixels();
            require(Arrays.equals(expected, actual), "a reverse step contributes to neither eye");
        }
    }

    private static void checkSubpixelTracking() throws IOException {
        int width = 48, height = 40;
        double dx = .63, dy = -.38;
        int[] original = new int[width * height];
        int[] shifted = new int[original.length];
        int[] overexposed = new int[original.length];
        int[] obstructed = new int[original.length];
        for (int y = 0; y < height; y++) {
            for (int x = 0; x < width; x++) {
                int at = y * width + x;
                original[at] = 0xff000000 | trackingTexture(x, y) * 0x010101;
                int moved = trackingTexture(x - dx, y - dy);
                shifted[at] = 0xff000000 | moved * 0x010101;
                overexposed[at] = 0xff000000 | (moved + 25) * 0x010101;
                obstructed[at] = ((x & 1) == (y & 1)) ? 0xffffffff : 0xff000000;
            }
        }
        var first = new SweepTrajectory.GrayImage(new SweepStitcher.Raster(width, height, original));
        var second = new SweepTrajectory.GrayImage(new SweepStitcher.Raster(width, height, shifted));
        var found = first.refine(23, 19, second, 23, 19);
        require(found != null && Math.hypot(found.x() - 23 - dx, found.y() - 19 - dy) < .08,
                "the KLT step recovers a known subpixel motion");
        var returned = second.refine((float) found.x(), (float) found.y(), first, 23, 19);
        require(returned != null && Math.hypot(returned.x() - 23, returned.y() - 19) < .08,
                "reverse tracking can start at fractional coordinates");
        var bright = new SweepTrajectory.GrayImage(new SweepStitcher.Raster(width, height, overexposed));
        var brighterMatch = first.refine(23, 19, bright, 23, 19);
        require(brighterMatch != null && Math.hypot(brighterMatch.x() - found.x(), brighterMatch.y() - found.y()) < .03,
                "Laplacian tracking bands remove a uniform brightness offset");
        var blocked = new SweepTrajectory.GrayImage(new SweepStitcher.Raster(width, height, obstructed));
        require(first.refine(23, 19, blocked, 23 + dx, 19 + dy) == null,
                "the KLT step rejects unrelated local texture");
    }

    private static int trackingTexture(double x, double y) {
        return (int) Math.round(110 + 42 * Math.sin(.43 * x) + 32 * Math.cos(.49 * y)
                + 28 * Math.sin(.32 * x - .4 * y));
    }

    private static void checkNativeExposureFit() {
        double[] means = {.40, .60, .36, .45, .32};
        double[] nativeGains = {1.04400444, .69536477, 1.15675879, .92256308, 1.29076159};
        List<ExposureAlignment.Observation> observations = new ArrayList<>();
        for (int from = 0; from < means.length; from++) {
            for (int to = from + 1; to < means.length; to++) {
                double aa = 0, ab = 0, bb = 0;
                for (int track = 0; track < 8; track++) {
                    double intensity = .75 + track * .07;
                    double a = means[from] * intensity;
                    double b = means[to] * intensity;
                    aa += a * a;
                    ab += a * b;
                    bb += b * b;
                }
                observations.add(new ExposureAlignment.Observation(from, to, aa, ab, bb, 8, false));
            }
        }
        double[] gains = ExposureAlignment.fit(means, observations);
        for (int i = 0; i < nativeGains.length; i++) {
            require(Math.abs(gains[i] - nativeGains[i]) < .01,
                    "linear gains agree with the ARMv7 solver fixture within 0.01");
        }
        for (double gain : ExposureAlignment.fit(new double[]{.16, .16}, List.of())) {
            require(Math.abs(gain * .16 - .25) < 1e-8, "dark scenes lift toward the target mean");
        }
        for (double gain : ExposureAlignment.fit(new double[]{.05, .05}, List.of())) {
            require(Math.abs(gain - 2) < 1e-8, "dark scene lift is capped at 2");
        }
    }

    private static void checkTrackedExposure() throws IOException {
        int width = 96, height = 72;
        var tracker = new ExposureAlignment.TrackedSamples(CAMERA);
        var pose = frame(0, 0);
        for (int frame = 0; frame <= 34; frame++) {
            int[] pixels = new int[width * height];
            double gain = frame % 2 == 0 ? 1 : .87;
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int luma = (int) Math.round(gain * trackingTexture(x - .36 * frame, y + .18 * frame));
                    pixels[y * width + x] = 0xff000000 | luma * 0x010101;
                }
            }
            tracker.advance(frame, pose, new SweepStitcher.Raster(width, height, pixels));
        }
        var measurement = tracker.observation(9, 34);
        require(measurement != null && measurement.count() >= 8,
                "features survive a translating sweep across the circular intensity history");
        require(Math.abs(Math.sqrt(measurement.aa() / measurement.bb()) - .87) < .025,
                "tracked intensities recover the exposure ratio across parallax");

        int[] occluded = new int[width * height];
        Arrays.fill(occluded, 0xff898989);
        tracker.advance(35, pose, new SweepStitcher.Raster(width, height, occluded));
        require(tracker.observation(34, 35) == null && tracker.observation(9, 35) == null,
                "occlusion ends existing feature histories");
    }

    private static void checkColumnWeights() throws IOException {
        float[] weights = {0, .001f, .0019607843f, .0058823529f, .075f, .1234567f, .25f, .49999997f,
                .5f, .50000006f, .6666667f, .75f, .9f, .9980392f, 1};
        byte[] texture = new byte[weights.length];
        for (int i = 0; i < weights.length; i++) {
            texture[i] = (byte) SweepStitcher.columnWeight(weights[i]);
        }
        require(HexFormat.of().formatHex(texture).equals("00000002131f407f8080aabfe6ffff"),
                "weights match the original ARMv7 column texture, including rounding boundaries");

        var asymmetric = new SweepStitcher.Calibration(300, 220, 240.8, 215, 149.5, 109.5);
        require(SweepStitcher.panoramaWidth(asymmetric, 4096) == 1512,
                "legacy width truncates pi times the horizontal focal length before doubling");
        require(SweepStitcher.panoramaWidth(asymmetric, 1501) == 1500,
                "the output width cap preserves a 2:1 canvas");

        SweepStitcher stitcher = new SweepStitcher(frames(-90, 90, 6), CAMERA, 4096);
        SweepStitcher.Raster blended = stitcher.render(false, path -> {
            int[] pixels = new int[CAMERA.width() * CAMERA.height()];
            Arrays.fill(pixels, path.toString().equals("0") ? -1 : 0xff000000);
            return new SweepStitcher.Raster(CAMERA.width(), CAMERA.height(), pixels);
        }, progress -> {});
        double radiansPerPixel = SweepStitcher.TURN / stitcher.crop().fullWidth();
        double offset = Math.asin(SweepStitcher.EYE_SEPARATION_METERS / (2 * SweepStitcher.CAMERA_ORBIT_METERS));
        double target = offset - Math.toRadians(4.5);
        int column = (int) Math.floor((target - stitcher.columnYaw(0)) / radiansPerPixel + .5);
        double angle = stitcher.columnYaw(column);
        double expected = 255 * (angle - offset + Math.toRadians(6)) / Math.toRadians(6);
        require(Math.abs((blended.pixels()[column] & 255) - expected) <= 1.5,
                "columns interpolate linearly between successive eye angles");
    }

    private static void checkFullSeam(boolean reverse) throws IOException {
        List<SweepStitcher.Frame> sweep = frames(0, 360, 2);
        if (reverse) {
            Collections.reverse(sweep);
        }
        // The stock crop starts the first left-eye column on the lower angular bound.
        // In the reverse sweep, the last recorded view is beyond the 359° per-eye limit.
        Path firstVisible = Path.of(reverse ? "2" : "0");
        int firstColor = 0xffe04020;
        SweepStitcher stitcher = new SweepStitcher(sweep, CAMERA, 960);
        SweepStitcher.Raster image = stitcher.render(false, path -> {
            int[] pixels = new int[CAMERA.width() * CAMERA.height()];
            Arrays.fill(pixels, path.equals(firstVisible) ? firstColor : 0xff2233bb);
            return new SweepStitcher.Raster(CAMERA.width(), CAMERA.height(), pixels);
        }, progress -> {});
        int at = image.height() / 2 * image.width();
        require(image.pixels()[at] == firstColor,
                "the first panorama column samples the left-eye sweep boundary in either direction");
    }

    private static SweepStitcher.Raster alternatingLight(Path path) {
        boolean darker = Integer.parseInt(path.toString()) % 4 == 0;
        int[] pixels = new int[CAMERA.width() * CAMERA.height()];
        int color = darker ? 0xff646464 : 0xff969696;
        Arrays.fill(pixels, color);
        return new SweepStitcher.Raster(CAMERA.width(), CAMERA.height(), pixels);
    }

    private static int midlineSpread(SweepStitcher.Raster image) {
        int min = 255;
        int max = 0;
        int row = image.height() / 2;
        for (int x = 0; x < image.width(); x++) {
            int shade = image.pixels()[row * image.width() + x] & 255;
            min = Math.min(min, shade);
            max = Math.max(max, shade);
        }
        return max - min;
    }

    private static void checkMeasuredCenters() throws IOException {
        List<SweepStitcher.Frame> frames = frames(-92, 92, 2);
        var centers = new HashMap<Path, SweepStitcher.Vector>();
        double radius = .2;
        for (SweepStitcher.Frame frame : frames) {
            centers.put(frame.image(), new SweepStitcher.Vector(
                    radius * Math.sin(frame.yaw()), radius * Math.cos(frame.yaw()), 0));
        }
        SweepStitcher nominal = new SweepStitcher(frames, CAMERA, 1500);
        SweepStitcher measured = new SweepStitcher(frames, CAMERA, 1500, centers);
        require(measured.crop().width() == nominal.crop().width(),
                "the end view edges determine the partial crop for both sweep radii");
        var left = measured.render(false, path -> scene(path, radius), p -> {});
        var right = measured.render(true, path -> scene(path, radius), p -> {});
        require(center(left, NEAR) - center(right, NEAR) > center(left, FAR) - center(right, FAR),
                "per-view camera centers preserve correct eye ordering");
    }

    private static void checkPartialCrop(int fullWidth, int first, int last, double bearingOffset, double roll,
                                         boolean reverse, int expectedLeft, int expectedWidth, int expectedHeading)
            throws IOException {
        List<SweepStitcher.Frame> views = new ArrayList<>();
        var centers = new HashMap<Path, SweepStitcher.Vector>();
        double cos = Math.cos(Math.toRadians(roll));
        double sin = Math.sin(Math.toRadians(roll));
        for (SweepStitcher.Frame frame : frames(first, last, 2)) {
            views.add(new SweepStitcher.Frame(frame.image(), frame.yaw(),
                    frame.right().scaled(cos).plus(frame.down().scaled(sin)),
                    frame.down().scaled(cos).minus(frame.right().scaled(sin)), frame.forward()));
            double bearing = frame.yaw() + Math.toRadians(bearingOffset);
            double radius = SweepStitcher.CAMERA_ORBIT_METERS;
            centers.put(frame.image(), new SweepStitcher.Vector(radius * Math.sin(bearing), radius * Math.cos(bearing), 0));
        }
        if (reverse) Collections.reverse(views);
        var calibration = new SweepStitcher.Calibration(300, 220, 240.8, 240, 149.5, 109.5);
        var crop = new SweepStitcher(views, calibration, fullWidth, centers).crop();
        // Expected values come from the original ARMv7 camera basis, edge, crop and metadata functions.
        require(crop.fullWidth() == fullWidth && crop.left() == expectedLeft && crop.width() == expectedWidth
                        && crop.initialHeadingDegrees() == expectedHeading,
                "partial crop and heading match the original for the same camera geometry: " + crop);
    }

    private static void checkLeveling() throws IOException {
        List<SweepStitcher.Frame> level = frames(-80, 82, 2);
        var tilted = new ArrayList<SweepStitcher.Frame>();
        var tiltedCenters = new HashMap<Path, SweepStitcher.Vector>();
        var axis = level.get(0).forward();
        double tilt = Math.toRadians(18);
        double radius = SweepStitcher.CAMERA_ORBIT_METERS;
        for (var frame : level) {
            var forward = rotate(frame.forward(), axis, tilt);
            var right = rotate(frame.right(), axis, tilt);
            var down = rotate(frame.down(), axis, tilt);
            double yaw = frame.yaw() + Math.IEEEremainder(Math.atan2(forward.x(), forward.y()) - frame.yaw(),
                    SweepStitcher.TURN);
            tilted.add(new SweepStitcher.Frame(frame.image(), yaw, right, down, forward));
            tiltedCenters.put(frame.image(), forward.scaled(radius));
        }
        var leveling = SweepLeveling.fit(tilted);
        require(leveling != null && leveling.up().minus(rotate(new SweepStitcher.Vector(0, 0, 1), axis, tilt))
                .length() < 1e-9, "the fitted normal matches the tilted plane");
        var corrected = leveling.transformFrames(tilted);
        var centers = leveling.transformCenters(tiltedCenters);
        for (int i = 0; i < corrected.size(); i++) {
            var actual = corrected.get(i);
            var expected = level.get(i);
            require(Math.abs(actual.yaw() - expected.yaw()) < 1e-9
                            && actual.forward().minus(expected.forward()).length() < 1e-9
                            && actual.right().minus(expected.right()).length() < 1e-9
                            && actual.down().minus(expected.down()).length() < 1e-9
                            && centers.get(actual.image()).minus(expected.forward().scaled(radius)).length() < 1e-9,
                    "leveling applies one rotation to each pose and center");
        }

        var flat = SweepPipeline.prepare(level, CAMERA, 960, SweepCheck::alternatingLight, p -> {});
        var leveled = SweepPipeline.prepare(tilted, CAMERA, 960, SweepCheck::alternatingLight, p -> {});
        require(flat.crop().equals(leveled.crop()), "leveling restores the original crop on a tilted sweep");
        for (boolean right : new boolean[]{false, true}) {
            int[] expected = flat.render(right, SweepCheck::scene, p -> {}).pixels();
            int[] actual = leveled.render(right, SweepCheck::scene, p -> {}).pixels();
            require(Arrays.equals(expected, actual), "leveling restores the same world-space projection for both eyes");
        }
    }

    private static void checkVerticalViewSelection() throws IOException {
        List<SweepStitcher.Frame> level = frames(-80, 80, 4);
        List<SweepStitcher.Frame> tilted = new ArrayList<>(level);
        for (int i : new int[]{17, 18, 22, 23}) {
            var frame = level.get(i);
            double pitch = Math.toRadians(i < 20 ? 18 : -18);
            tilted.set(i, new SweepStitcher.Frame(frame.image(), frame.yaw(), frame.right(),
                    rotate(frame.down(), frame.right(), pitch), rotate(frame.forward(), frame.right(), pitch)));
        }
        var levelCrop = new SweepStitcher(level, CAMERA, 1500).crop();
        var trimmed = new SweepStitcher(tilted, CAMERA, 1500).crop();
        require(trimmed.top() == levelCrop.top() && trimmed.height() == levelCrop.height(),
                "the vertical crop ignores the two most tilted views at either end of the elevation order");

        var asymmetric = new SweepStitcher.Calibration(300, 220, 240, 200, 149.5, 109.5);
        var crop = new SweepStitcher(level, asymmetric, 1500).crop();
        // Native projection gives rows 254 through 495. The ARM trim uses the 240 px base focal length.
        require(crop.top() == 271 && crop.height() == 208,
                "the vertical trim uses the base focal length when the projection has a separate Y scale");
    }

    private static void checkVerticalEdges() throws IOException {
        checkVerticalTrim(750, 272, 477, 170, 63665, 220, 272, 206);
        checkVerticalTrim(750, 262, 480, 170, 63300, 220, 275, 193);
        checkVerticalTrim(750, 233, 521, 170, 65000, 220, 252, 255);
        checkVerticalTrim(480, 110, 375, 72, 18400, 300, 124, 244);
        checkVerticalTrim(480, 184, 294, 72, 17280, 220, 184, 111);

        int width = 19;
        int height = 23;
        int color = 0xffc08040;
        int[] pixels = new int[width * height];
        Arrays.fill(pixels, color);
        for (int x = 0; x < width; x++) {
            pixels[x] = 0;
            pixels[(height - 1) * width + x] = 0;
            pixels[width + x] = 0x80604020;
        }
        PanoramaEdges.finish(IntBuffer.wrap(pixels), width, height, false, null);
        for (int pixel : pixels) {
            require((pixel >>> 24) == 255 && Math.abs((pixel >>> 16 & 255) - 192) < 4
                            && Math.abs((pixel >>> 8 & 255) - 128) < 4
                            && Math.abs((pixel & 255) - 64) < 4,
                    "edge reconstruction fills uncovered rows and normalizes partially covered pixels");
        }
    }

    private static void checkArchiveTimestamp(Path directory) throws IOException {
        Path video = Files.createTempFile(directory, "recording-", ".mp4");
        try {
            FileTime captured = FileTime.fromMillis(1_712_184_349_000L);
            Files.setLastModifiedTime(video, captured);
            var archive = new ByteArrayOutputStream();
            CaptureArchive.write(archive, List.of(frame(0, 0)), List.of(0L), CAMERA, true, null, video);
            try (var contents = new ZipInputStream(new ByteArrayInputStream(archive.toByteArray()))) {
                for (var entry = contents.getNextEntry(); entry != null; entry = contents.getNextEntry()) {
                    if ("capture.mp4".equals(entry.getName())) {
                        require(captured.equals(entry.getLastModifiedTime()),
                                "the archive retains the original video timestamp for replay");
                        return;
                    }
                }
                throw new AssertionError("The capture archive is missing its recording");
            }
        } finally {
            Files.deleteIfExists(video);
        }
    }

    private static void checkVideoCapture(Path directory) throws IOException {
        require(CaptureVideoFormat.FRAME_RATE == 30 && CaptureVideoFormat.KEYFRAME_INTERVAL_SECONDS == 10
                        && CaptureVideoFormat.bitrate(480) == 3_851_851
                        && CaptureVideoFormat.bitrate(720) == 6_666_667
                        && CaptureVideoFormat.bitrate(1080) == 12_000_000,
                "AVC settings follow the stock encoder's single-precision bitrate calculation");
        require(CaptureVideoFormat.timeUs(1_234_567_998, 1_230_000_000) == 4567,
                "video time is the relative camera exposure time in microseconds");

        byte[] limited = {16, 81, (byte) 145, (byte) 235, (byte) 128, (byte) 128};
        byte[] red = {81, 81, 81, 81, 90, (byte) 240};
        Path file = Files.createTempFile(directory, "decoded-frame-", ".frame");
        try {
            YuvFrame.write(file, limited, 2, 2, false, false);
            int[] shades = YuvFrame.read(file, 2, 2, 1).pixels();
            require(shades[0] == 0xff000000 && shades[3] == 0xffffffff,
                    "AVC staging preserves limited-range black and white");
            YuvFrame.write(file, red, 2, 2, false, false);
            int[] pixels = YuvFrame.read(file, 2, 2, 2).pixels();
            require(pixels.length == 1 && pixels[0] == 0xffff0000,
                    "AVC staging preserves chroma when reading a reduced frame");

            byte[] planes = new byte[YuvFrame.byteCount(4, 6)];
            for (int i = 0; i < planes.length; i++) planes[i] = (byte) (63 + 71 * i);
            YuvFrame.write(file, planes, 4, 6, true, true);
            for (int sample : new int[]{1, 2, 4, 8}) {
                require(Arrays.equals(YuvFrame.read(file, 4, 6, sample).pixels(),
                                YuvFrame.raster(planes, 4, 6, sample, true, true).pixels()),
                        "planar staging restores every row of each plane and preserves its color settings");
            }

            int[] rgb = {0xff0102fc, 0xfff0eb08, 0xffa0f114,
                         0xffff0801, 0xff3999c4, 0xff0f504c,
                         0xff144bdc, 0xff031709, 0xfffe01ff};
            ByteBuffer rgba = ByteBuffer.allocateDirect(rgb.length * 4);
            for (int color : rgb) rgba.putInt(color << 8 | 37);
            rgba.flip();
            RgbFrame.write(file, rgba, new byte[3 * 4]);
            require(Arrays.equals(RgbFrame.read(file, 3, 3, 1).pixels(), rgb),
                    "GPU AVC staging preserves the exact decoded RGB bytes and row order");
            var reduced = RgbFrame.read(file, 3, 3, 2);
            require(reduced.width() == 2 && reduced.height() == 2
                            && Arrays.equals(reduced.pixels(), new int[]{rgb[4], rgb[5], rgb[7], rgb[8]}),
                    "GPU AVC staging samples the center of each block and clamps the last row and column");

            int width = 16;
            int height = 16;
            ByteBuffer aligned = ByteBuffer.allocateDirect(width * height * 4);
            for (int i = 0; i < width * height; i++) aligned.putInt(i * 0x4c87a100 | 37);
            aligned.flip();
            RgbFrame.write(file, aligned, new byte[width * 4]);
            for (int sample : new int[]{4, 8}) {
                var preview = RgbFrame.read(file, width, height, sample);
                require(preview.width() == width / sample && preview.height() == height / sample,
                        "aligned full blocks do not produce extra rows or columns");
                for (int y = 0; y < preview.height(); y++) {
                    for (int x = 0; x < preview.width(); x++) {
                        int at = ((y * sample + sample / 2) * width + x * sample + sample / 2) * 4;
                        int expected = 0xff000000 | aligned.getInt(at) >>> 8;
                        require(preview.pixels()[y * preview.width() + x] == expected,
                                "aligned previews keep the exact color at the center of each block");
                    }
                }
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }

    private static void checkReplayTiming(Path directory) throws IOException {
        Path file = Files.createTempFile(directory, "replay-times-", ".tsv");
        try {
            Files.writeString(file, "0\n33499999\n67333333\n");
            ReplayPoses.checkTiming(file, List.of(0L, 33_000_000L, 67_000_000L));
            boolean rejected = false;
            try {
                ReplayPoses.checkTiming(file, List.of(0L, 33_000_000L, 68_000_000L));
            } catch (IOException mismatch) {
                rejected = true;
            }
            require(rejected, "replay accepts video rounding but rejects a frame outside its recorded timestamp");
        } finally {
            Files.delete(file);
        }
    }

    private static void checkVerticalTrim(int height, int top, int bottom, int count, int centerSum,
                                          int sensorPixels, int expectedTop, int expectedHeight) throws IOException {
        var coverage = new SweepStitcher.Crop(height * 2, 0, top, height * 2, bottom - top + 1);
        var crop = SweepStitcher.trimVerticalCrop(coverage, (double) centerSum / count, sensorPixels / CAMERA.fx());
        require(crop.top() == expectedTop && crop.height() == expectedHeight,
                "vertical trim agrees with the ARMv7 routine for the same selected bounds: " + crop);
    }

    private static void checkSeamBlend(int width, boolean missingPixels, String expected)
            throws IOException, NoSuchAlgorithmException {
        int band = missingPixels ? 5 : 4;
        int height = band * 5;
        int[] pixels = new int[width * height];
        for (int y = 0; y < band; y++) {
            for (int x = 0; x < width; x++) {
                if (missingPixels && y < 3 && (x < 5 || x >= width - 3 || (x + 5 * y) % 11 == 0)) {
                    continue;
                }
                int alpha = 51 + (133 * x + 79 * y) % 205;
                int r = (91 * x + 59 * y) % (alpha + 1);
                int g = (35 * x + 17 * y) % (alpha + 1);
                int b = (17 * x + 11 * y) % (alpha + 1);
                pixels[y * width + x] = alpha << 24 | r << 16 | g << 8 | b;
            }
        }
        PanoramaEdges.finish(IntBuffer.wrap(pixels), width, height, true, null);
        var hash = MessageDigest.getInstance("SHA-256");
        for (int i = 0; i < width * band; i++) {
            hash.update((byte) (pixels[i] >>> 16));
            hash.update((byte) (pixels[i] >>> 8));
            hash.update((byte) pixels[i]);
            hash.update((byte) (pixels[i] >>> 24));
        }
        require(HexFormat.of().formatHex(hash.digest()).equals(expected),
                "edge reconstruction and seam blending match the ARMv7 band at width " + width);
    }

    private static SweepStitcher.Vector rotate(SweepStitcher.Vector vector, SweepStitcher.Vector axis, double angle) {
        double cos = Math.cos(angle);
        return vector.scaled(cos).plus(axis.cross(vector).scaled(Math.sin(angle)))
                .plus(axis.scaled(axis.dot(vector) * (1 - cos)));
    }

    private static void checkTrajectory() throws IOException {
        List<SweepStitcher.Frame> frames = frames(-180, 180, 6);
        var measured = SweepTrajectory.estimate(frames, CAMERA, SweepCheck::varyingOrbitView, p -> {}).centers();
        var obscured = SweepTrajectory.estimate(frames, CAMERA, path ->
                Math.floorMod(Integer.parseInt(path.toString()), 12) == 6 ? alternatingLight(path) : varyingOrbitView(path),
                p -> {}).centers();
        var reverse = new ArrayList<>(frames);
        Collections.reverse(reverse);
        var reads = new ArrayList<Path>();
        var reverseCenters = SweepTrajectory.estimate(reverse, CAMERA, path -> {
            reads.add(path);
            return varyingOrbitView(path);
        }, p -> {}).centers();
        require(reads.equals(reverse.stream().map(SweepStitcher.Frame::image).toList()),
                "the feature tracker follows the recording order of a reverse sweep");
        require(measured.size() == frames.size(), "textured sweep yields an estimate for every view");
        require(obscured.size() == frames.size(), "overlap across a missing observation constrains the camera path");
        require(reverseCenters.size() == frames.size(), "reverse tracking recovers an estimate for every view");
        double nominalSquaredError = 0;
        double refinedSquaredError = 0;
        double obscuredSquaredError = 0;
        double reverseSquaredError = 0;
        for (SweepStitcher.Frame frame : frames) {
            var expected = frame.forward().scaled(orbit(frame.yaw()));
            nominalSquaredError += Math.pow(frame.nominalCenter().minus(expected).length(), 2);
            refinedSquaredError += Math.pow(measured.get(frame.image()).minus(expected).length(), 2);
            obscuredSquaredError += Math.pow(obscured.get(frame.image()).minus(expected).length(), 2);
            reverseSquaredError += Math.pow(reverseCenters.get(frame.image()).minus(expected).length(), 2);
        }
        double before = Math.sqrt(nominalSquaredError / frames.size());
        double after = Math.sqrt(refinedSquaredError / frames.size());
        System.out.printf("Varying-orbit center error %.1f cm, refined %.1f cm%n", before * 100, after * 100);
        require(after < before * .85, "tracked feature motions improve the circular position prior");
        require(Math.sqrt(reverseSquaredError / frames.size()) < before * .85,
                "reverse tracking also improves the circular position prior");
        double acrossGaps = Math.sqrt(obscuredSquaredError / frames.size());
        System.out.printf("Varying-orbit center error with alternate views obscured %.1f cm%n", acrossGaps * 100);
        require(acrossGaps < before * .75, "longer matches recover positions across featureless views");
        require(SweepTrajectory.estimate(frames, CAMERA, SweepCheck::alternatingLight, p -> {}).centers().isEmpty(),
                "featureless footage retains the pose-only circular prior");
    }

    private static void checkSharedTrackBundle() {
        List<SweepStitcher.Frame> views = frames(-24, 24, 6);
        var initial = new SweepStitcher.Vector[views.size()];
        var expected = new SweepStitcher.Vector[views.size()];
        for (int i = 0; i < views.size(); i++) {
            initial[i] = views.get(i).nominalCenter();
            double angle = i * Math.PI / 2;
            expected[i] = initial[i].plus(new SweepStitcher.Vector(.03 * Math.sin(angle),
                    .02 * Math.sin(angle * .5), .045 * (Math.cos(angle) - 1.0 / views.size())));
        }
        Map<Integer, List<SweepBundle.Sighting>> tracks = new HashMap<>();
        for (int y = 0; y < 7; y++) {
            for (int x = 0; x < 8; x++) {
                var point = new SweepStitcher.Vector((x - 3.5) * .19, 2.25 + ((x + y * 3) % 4) * .4,
                        (y - 3) * .15);
                var track = new ArrayList<SweepBundle.Sighting>();
                for (int i = 0; i < views.size(); i++) {
                    var view = views.get(i);
                    var ray = point.minus(expected[i]);
                    track.add(SweepBundle.Sighting.of(i, view, ray));
                }
                tracks.put(y * 8 + x, track);
            }
        }
        var refined = SweepBundle.refine(initial, tracks, CAMERA.fx()).centers();
        double before = 0, after = 0;
        for (int i = 0; i < views.size(); i++) {
            before += Math.pow(initial[i].minus(expected[i]).length(), 2);
            after += Math.pow(refined[i].minus(expected[i]).length(), 2);
        }
        require(after < before * .05, "shared points recover the camera centers from known projection rays");
        var noTracks = SweepBundle.refine(initial, Map.of(), CAMERA.fx());
        require(noTracks.centers() == initial && noTracks.focalScale() == 1,
                "the bundle preserves centers and focal length without shared tracks");

        var gyroError = new SweepStitcher.Vector[views.size()];
        var misaligned = new SweepStitcher.Rotation[views.size()];
        for (int i = 0; i < views.size(); i++) {
            gyroError[i] = new SweepStitcher.Vector(.011 * Math.sin(.8 * i), .009 * Math.cos(.8 * i),
                    .016 * Math.sin(1.2 * i));
            misaligned[i] = SweepStitcher.Rotation.of(gyroError[i], 1);
        }
        Map<Integer, List<SweepBundle.Sighting>> drifted = new HashMap<>();
        for (var entry : tracks.entrySet()) {
            drifted.put(entry.getKey(), entry.getValue().stream().map(s -> s.rotate(misaligned[s.view()])).toList());
        }
        var corrected = SweepBundle.refineRotations(expected, drifted, 1, CAMERA.fx());
        before = 0;
        after = 0;
        for (int i = 0; i < views.size(); i++) {
            before += Math.pow(gyroError[i].length(), 2);
            after += Math.pow(corrected[i].plus(gyroError[i]).length(), 2);
        }
        System.out.printf("Shared-track orientation error %.2f°, refined %.2f°%n",
                Math.toDegrees(Math.sqrt(before / views.size())), Math.toDegrees(Math.sqrt(after / views.size())));
        require(after < before * .075, "shared tracks correct local yaw, pitch and roll with known centers");
        for (var correction : SweepBundle.refineRotations(expected, tracks, 1, CAMERA.fx())) {
            require(correction.length() < 1e-6, "the orientation fit preserves correctly aligned views");
        }
    }

    private static void checkSharedFocalCalibration() {
        List<SweepStitcher.Frame> views = frames(-180, 176, 4);
        var centers = views.stream().map(SweepStitcher.Frame::nominalCenter).toArray(SweepStitcher.Vector[]::new);
        Map<Integer, List<SweepBundle.Sighting>> tracks = new HashMap<>();
        double trueFocalScale = 1.08;
        for (int bearing = -180; bearing < 180; bearing += 12) {
            double angle = Math.toRadians(bearing);
            for (int i = 0; i < 21; i++) {
                double radius = 1.4 + (i % 7) * 1.05;
                var point = new SweepStitcher.Vector(radius * Math.sin(angle), radius * Math.cos(angle),
                        radius * ((i / 7) - 1) * .23);
                var track = new ArrayList<SweepBundle.Sighting>();
                for (int j = 0; j < views.size(); j++) {
                    var view = views.get(j);
                    var ray = point.minus(centers[j]);
                    double depth = view.forward().dot(ray);
                    if (depth <= 0 || Math.abs(view.right().dot(ray)) > .58 * depth
                            || Math.abs(view.down().dot(ray)) > .42 * depth) continue;
                    var along = view.forward().scaled(depth);
                    track.add(SweepBundle.Sighting.of(j, view, along.plus(ray.minus(along).scaled(trueFocalScale))));
                }
                tracks.put(tracks.size(), track);
            }
        }
        double focalAtCaptureResolution = CAMERA.fx() * 2;
        var calibrated = SweepBundle.refine(centers, tracks, focalAtCaptureResolution);
        double error = Math.abs(calibrated.focalScale() - trueFocalScale);
        System.out.printf("Shared focal scale error %.2f%%, refined %.2f%%%n", (trueFocalScale - 1) * 100, error * 100);
        require(error < .05, "the shared focal fit improves an incorrect focal length");
    }

    private static double orbit(double yaw) {
        return SweepStitcher.CAMERA_ORBIT_METERS + .075 * Math.sin(2 * yaw + .38);
    }

    private static void writeReplayFrames(Path directory) throws IOException {
        try (var modern = new PrintWriter(Files.newBufferedWriter(directory.resolve("modern-poses.tsv")));
             var legacy = new PrintWriter(Files.newBufferedWriter(directory.resolve("legacy-poses.tsv")))) {
            modern.printf(Locale.ROOT, "%d\t%d\t%f\t%f\t%f\t%f\ttrue%n",
                    CAMERA.width(), CAMERA.height(), CAMERA.fx(), CAMERA.fy(), CAMERA.cx(), CAMERA.cy());
            int index = 0;
            for (var frame : frames(-180, 180, 2)) {
                var raster = varyingOrbitView(frame.image());
                var image = new BufferedImage(raster.width(), raster.height(), BufferedImage.TYPE_INT_RGB);
                image.setRGB(0, 0, raster.width(), raster.height(), raster.pixels(), 0, raster.width());
                ImageIO.write(image, "png", directory.resolve(String.format(Locale.ROOT, "frame-%06d.png", ++index)).toFile());
                double sin = frame.forward().x();
                double cos = frame.forward().y();
                modern.printf(Locale.ROOT, "%.12f\t%.12f\t%.12f\t0\t0\t0\t-1\t%.12f\t%.12f\t0%n",
                        frame.yaw(), cos, -sin, sin, cos);
                // DevicePoseManager postmultiplies the world-to-camera matrix by Rx(-90°)
                // and passes the 3×3 block to JNI in OpenGL column order.
                legacy.printf(Locale.ROOT, "0\t0\t0\t%.12f\t0\t%.12f\t0\t1\t0\t%.12f\t0\t%.12f%n",
                        cos, sin, -sin, cos);
            }
            if (modern.checkError() || legacy.checkError()) {
                throw new IOException("Could not write the fixture's pose files.");
            }
        }
        Files.writeString(directory.resolve("legacy-camera.properties"), "focalLength35mm="
                + (36 * CAMERA.fx() / CAMERA.width()) + "\nsensorOrientationDegrees=0\nlockedExposure=true\n");
    }

    private static SweepStitcher.Raster varyingOrbitView(Path path) {
        double yaw = Math.toRadians(Integer.parseInt(path.toString()));
        double sin = Math.sin(yaw);
        double cos = Math.cos(yaw);
        double radius = orbit(yaw);
        double ox = radius * sin;
        double oy = radius * cos;
        int[] pixels = new int[CAMERA.width() * CAMERA.height()];
        for (int y = 0; y < CAMERA.height(); y++) {
            double vz = -(y - CAMERA.cy()) / CAMERA.fy();
            for (int x = 0; x < CAMERA.width(); x++) {
                double u = (x - CAMERA.cx()) / CAMERA.fx();
                double vx = sin + u * cos;
                double vy = cos - u * sin;
                // Intersect a static textured sphere, giving both the rotation
                // and the true camera-center translation independent effects.
                double quadratic = vx * vx + vy * vy + vz * vz;
                double along = ox * vx + oy * vy;
                double shellRadius = 2.6;
                double t = (Math.sqrt(along * along + quadratic * (shellRadius * shellRadius - radius * radius))
                        - along) / quadratic;
                double lon = Math.atan2(ox + t * vx, oy + t * vy);
                double lat = Math.asin(t * vz / shellRadius);
                int value = 124 + (int) (41 * Math.sin(39 * lon + 36 * lat)
                        + 43 * Math.cos(100 * lon - 65 * lat)
                        + 35 * Math.sin(91 * lon + 77 * lat) + 20 * Math.cos(57 * lon - 129 * lat));
                value = Math.max(0, Math.min(255, value));
                pixels[y * CAMERA.width() + x] = 0xff000000 | value << 16 | value << 8 | value;
            }
        }
        return new SweepStitcher.Raster(CAMERA.width(), CAMERA.height(), pixels);
    }

    private static void checkSidewaysSensor(List<SweepStitcher.Frame> original,
                                           SweepStitcher.Raster expected,
                                           SweepStitcher.Crop expectedCrop) throws IOException {
        var sideways = new SweepStitcher.Calibration(CAMERA.height(), CAMERA.width(), CAMERA.fy(), CAMERA.fx(),
                CAMERA.cy(), CAMERA.width() - 1 - CAMERA.cx());
        List<SweepStitcher.Frame> frames = new ArrayList<>();
        for (SweepStitcher.Frame frame : original) {
            var right = frame.right();
            frames.add(new SweepStitcher.Frame(frame.image(), frame.yaw(), frame.down(),
                    new SweepStitcher.Vector(-right.x(), -right.y(), -right.z()), frame.forward()));
        }
        SweepStitcher stitcher = new SweepStitcher(frames, sideways, expectedCrop.fullWidth());
        require(expectedCrop.equals(stitcher.crop()), "raw sensor orientation preserves the panorama crop");
        SweepStitcher.Raster raster = stitcher.render(false, path -> {
            SweepStitcher.Raster upright = scene(path);
            int[] rotated = new int[upright.pixels().length];
            for (int y = 0; y < sideways.height(); y++) {
                for (int x = 0; x < sideways.width(); x++) {
                    rotated[y * sideways.width() + x] =
                            upright.pixels()[x * upright.width() + upright.width() - 1 - y];
                }
            }
            return new SweepStitcher.Raster(sideways.width(), sideways.height(), rotated);
        }, p -> {});
        int close = 0;
        for (int i = 0; i < raster.pixels().length; i++) {
            int a = raster.pixels()[i];
            int b = expected.pixels()[i];
            int peak = Math.max(Math.abs((a & 0xff) - (b & 0xff)),
                    Math.max(Math.abs(((a >> 8) & 0xff) - ((b >> 8) & 0xff)),
                            Math.abs(((a >> 16) & 0xff) - ((b >> 16) & 0xff))));
            close += peak <= 2 ? 1 : 0;
        }
        require(close > raster.pixels().length * .995, "sensor mount rotation preserves world-space rays");
    }

    private static SweepStitcher.Raster texturedView(Path path) {
        return texturedView(path, 1);
    }

    private static SweepStitcher.Raster texturedView(Path path, int sample) {
        double yaw = Math.toRadians(Integer.parseInt(path.toString()));
        int width = CAMERA.width() / sample;
        int height = CAMERA.height() / sample;
        int[] pixels = new int[width * height];
        for (int y = 0; y < height; y++) {
            double v = (y * sample + sample / 2 - CAMERA.cy()) / CAMERA.fy();
            for (int x = 0; x < width; x++) {
                double u = (x * sample + sample / 2 - CAMERA.cx()) / CAMERA.fx();
                double lon = yaw + Math.atan(u);
                double lat = Math.atan2(v, Math.sqrt(1 + u * u));
                int a = 124 + (int) (52 * Math.sin(29 * lon + 49 * lat)
                        + 39 * Math.cos(91 * lon - 71 * lat) + 31 * Math.sin(83 * lon + 25 * lat));
                pixels[y * width + x] = 0xff000000 | a << 16 | a << 8 | a;
            }
        }
        return new SweepStitcher.Raster(width, height, pixels);
    }

    private static List<SweepStitcher.Frame> frames(int start, int end, int increment) {
        List<SweepStitcher.Frame> paths = new ArrayList<>();
        for (int degrees = start; degrees <= end; degrees += increment) {
            paths.add(frame(degrees, Math.toRadians(degrees)));
        }
        return paths;
    }

    private static SweepStitcher.Frame frame(int degrees, double heading) {
        return new SweepStitcher.Frame(Path.of(Integer.toString(degrees)), heading,
                new SweepStitcher.Vector(Math.cos(heading), -Math.sin(heading), 0),
                new SweepStitcher.Vector(0, 0, -1),
                new SweepStitcher.Vector(Math.sin(heading), Math.cos(heading), 0));
    }

    private static SweepStitcher.Raster scene(Path path) {
        return scene(path, SweepStitcher.CAMERA_ORBIT_METERS);
    }

    private static SweepStitcher.Raster scene(Path path, double radius) {
        double yaw = Math.toRadians(Integer.parseInt(path.toString()));
        double sin = Math.sin(yaw);
        double cos = Math.cos(yaw);
        double originX = radius * sin;
        double originY = radius * cos;
        int[] pixels = new int[CAMERA.width() * CAMERA.height()];
        for (int y = 0; y < CAMERA.height(); y++) {
            double rayZ = -(y - CAMERA.cy()) / CAMERA.fy();
            for (int x = 0; x < CAMERA.width(); x++) {
                double localX = (x - CAMERA.cx()) / CAMERA.fx();
                double rayX = sin + localX * cos;
                double rayY = cos - localX * sin;
                double azimuth = Math.atan2(rayX, rayY);
                int shade = 55 + (int) Math.round(35 * Math.cos(azimuth * 2) + 15 * rayZ);
                int rgb = 0xff000000 | shade << 16 | shade << 8 | shade;
                if (rayY > 0) {
                    double near = (1.35 - originY) / rayY;
                    double far = (5.5 - originY) / rayY;
                    if (Math.abs(originX + near * rayX) < .075 && Math.abs(near * rayZ - .17) < .08) {
                        rgb = NEAR;
                    } else if (Math.abs(originX + far * rayX) < .25 && Math.abs(far * rayZ + .65) < .25) {
                        rgb = FAR;
                    }
                }
                pixels[y * CAMERA.width() + x] = rgb;
            }
        }
        return new SweepStitcher.Raster(CAMERA.width(), CAMERA.height(), pixels);
    }

    private static double center(SweepStitcher.Raster raster, int color) {
        double xSum = 0;
        double weightSum = 0;
        for (int i = 0; i < raster.pixels().length; i++) {
            if (raster.pixels()[i] == color) {
                xSum += i % raster.width();
                weightSum++;
            }
        }
        require(weightSum > 25, "each landmark remains visible in each eye");
        return xSum / weightSum;
    }

    private static int seamError(SweepStitcher.Raster raster) {
        int max = 0;
        for (int y = 0; y < raster.height(); y++) {
            int anchor = y * raster.width();
            max = Math.max(max, Math.abs((raster.pixels()[anchor] & 0xff)
                    - (raster.pixels()[anchor + raster.width() - 1] & 0xff)));
        }
        return max;
    }

    private static void jpeg(SweepStitcher.Raster raster, Path path) throws IOException {
        BufferedImage image = new BufferedImage(raster.width(), raster.height(), BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, raster.width(), raster.height(), raster.pixels(), 0, raster.width());
        require(ImageIO.write(image, "jpeg", path.toFile()), "JPEG encoder is available");
    }

    private static void require(boolean matches, String explanation) {
        if (!matches) {
            throw new AssertionError(explanation);
        }
    }
}
