package org.ixxyxr.sweepcamera;

public final class CaptureTimingCheck {
    private static final long MS = 1_000_000;

    public static void main(String[] args) {
        checkOrientationHistory();
        checkHeadsetCameraMount();
        checkRawImu();
        checkCameraClock();
        checkCameraTextureAxes();
        checkAudioClock();
        checkOriginalCameraSettings();
        checkMotionGuidance();
        System.out.println("Camera and audio timestamps, capture settings, rotation interpolation, and sweep recovery checks passed");
    }

    private static void checkCameraTextureAxes() {
        float[] cameraTexture = {0, -.5f, 0, 0, -.75f, 0, 0, 0, 0, 0, 1, 0, .875f, .75f, 0, 1};
        float[] expected = {.75f, 0, 0, 0, 0, -.5f, 0, 0, 0, 0, 1, 0, .125f, .75f, 0, 1};
        CaptureVideoFormat.useSensorAxes(cameraTexture);
        require(java.util.Arrays.equals(cameraTexture, expected),
                "a quarter-turned camera texture keeps its crop and returns to sensor axes");
        CaptureVideoFormat.useSensorAxes(cameraTexture);
        require(java.util.Arrays.equals(cameraTexture, expected),
                "a camera texture already in sensor axes is unchanged");
    }

    private static void checkOrientationHistory() {
        PoseTimeline timeline = new PoseTimeline(90);
        timeline.add(100 * MS, rotation(179, 0));
        var signed = rotation(-179, 0);
        timeline.add(120 * MS, new PoseTimeline.Quaternion(-signed.w(), -signed.x(), -signed.y(), -signed.z()));
        PoseTimeline.Pose middle = timeline.at(110 * MS);
        near(Math.abs(Math.toDegrees(middle.yaw())), 180, .00001, "the shortest yaw path crosses the wrap");
        near(middle.right().dot(middle.down()), 0, .00001, "interpolation preserves orthogonal image axes");
        near(middle.right().length(), 1, .00001, "interpolation preserves a unit camera basis");
        near(middle.roll(), 0, .00001, "the mount angle does not cause a false roll warning");
        timeline.add(105 * MS, rotation(40, 0));
        near(Math.abs(Math.toDegrees(timeline.at(110 * MS).yaw())), 180, .00001,
                "an out-of-order sensor event cannot corrupt buffered frames");
        require(timeline.at(99 * MS) == null, "frames earlier than the sensor history are rejected");
        require(timeline.at(201 * MS) == null, "stale orientation is rejected");

        PoseTimeline gaps = new PoseTimeline(270);
        gaps.add(100 * MS, rotation(0, 0));
        gaps.add(110 * MS, rotation(0, 8));
        near(Math.toDegrees(gaps.at(105 * MS).pitch()), 4, .00001, "pitch is interpolated at exposure time");
        gaps.add(300 * MS, rotation(20, 0));
        require(gaps.at(130 * MS) == null, "sensor gaps are never filled with an unrelated rotation");

        var callback = timeline.latestForFrame(110 * MS, 125 * MS);
        require(callback.time() == 110 * MS, "the frame keeps its exposure timestamp with a callback-time pose");
        near(Math.toDegrees(callback.yaw()), -179, .00001, "raw capture uses the latest delivered orientation");
        require(timeline.latestForFrame(190 * MS, 201 * MS) == null, "raw capture rejects a stalled sensor");
    }

    private static void checkRawImu() {
        var imu = new SweepImu();
        require(imu.orientation() == null, "raw sensors wait for gravity alignment");
        imu.accelerometer(0, 9.81f, 0);
        var upright = imu.orientation();
        near(upright.rotate(0, 1, 0).z(), 1, 1e-10, "the accelerometer fixes vertical on an upright phone");
        near(upright.rotate(0, 0, -1).y(), 1, 1e-10, "the initial upright phone points along the sweep reference");

        long start = 8_000 * MS;
        imu.gyro(0, 1, 0, start);
        for (int i = 1; i <= 25; i++) {
            imu.gyro(0, 1, 0, start + i * 20 * MS);
            imu.accelerometer(0, 9.81f, 0);
        }
        var first = imu.orientation().rotate(0, 0, -1);
        near(Math.atan2(first.x(), first.y()), -.5, 1e-7, "the gyro integrates yaw around the gravity axis");
        imu.gyro(0, 1, 0, start + 810 * MS);
        var afterGap = imu.orientation().rotate(0, 0, -1);
        near(Math.atan2(afterGap.x(), afterGap.y()), -.52, 1e-7,
                "a discontinuous sensor timestamp uses one filtered gyro step");

        var startingImu = new SweepImu();
        startingImu.accelerometer(0, 9.81f, 0);
        startingImu.gyro(0, 1, 0, start);
        startingImu.gyro(0, 1, 0, start + 200 * MS);
        var noCadence = startingImu.orientation().rotate(0, 0, -1);
        near(Math.atan2(noCadence.x(), noCadence.y()), 0, 1e-9,
                "a startup gap contributes zero before there is a gyro step to reuse");
        startingImu.gyro(0, 1, 0, start + 218 * MS);
        startingImu.gyro(0, 1, 0, start + 418 * MS);
        var earlyGap = startingImu.orientation().rotate(0, 0, -1);
        near(Math.atan2(earlyGap.x(), earlyGap.y()), -.036, 1e-8,
                "the first regular gyro step is already available to reuse across a gap");
    }

    private static void checkHeadsetCameraMount() {
        var timeline = new PoseTimeline(0);
        // A forward-facing camera has image X right, Y down, and optical Z forward.
        timeline.setCameraMount(new PoseTimeline.CameraMount(new PoseTimeline.Quaternion(0, 1, 0, 0),
                new SweepStitcher.Vector(-.03, -.02, -.06)));
        var level = rotation(0, 0);
        timeline.add(100 * MS, level, new SweepStitcher.Vector(0, 0, 1.5));
        timeline.add(120 * MS, level, new SweepStitcher.Vector(.04, 0, 1.5));
        var middle = timeline.at(110 * MS);
        near(middle.forward().y(), 1, 1e-10, "the headset camera faces forward");
        near(middle.down().z(), -1, 1e-10, "the headset image points down without an extra sensor rotation");
        near(middle.cameraCenter().x(), -.01, 1e-10, "the camera center follows the interpolated head position");
        near(middle.cameraCenter().y(), .06, 1e-10, "camera translation puts the lens in front of the headset");
        near(middle.orbitOrigin().y(), -.10, 1e-10, "the sweep begins with a pivot behind the headset");
    }

    private static PoseTimeline.Quaternion rotation(double yaw, double pitch) {
        double yawHalf = Math.toRadians(-yaw) / 2;
        double pitchHalf = Math.toRadians(90 + pitch) / 2;
        double c = Math.cos(yawHalf);
        double s = Math.sin(yawHalf);
        double a = Math.cos(pitchHalf);
        double b = Math.sin(pitchHalf);
        return new PoseTimeline.Quaternion(c * a, c * b, s * b, s * a);
    }

    private static void checkCameraClock() {
        FrameClock clock = new FrameClock();
        clock.rememberExposure(980 * MS, 12 * MS, 8 * MS);
        clock.rememberExposure(995 * MS, 3 * MS, 1 * MS);
        require(clock.exposureCenter(980 * MS, true, 1010 * MS, 400 * MS) == 990 * MS,
                "realtime frames use that image's exposure metadata even when later metadata arrived");
        require(clock.exposureCenter(981 * MS, true, 1010 * MS, 400 * MS) == 983 * MS,
                "frames without matching metadata use the latest available exposure duration");
        FrameClock monotonic = new FrameClock();
        monotonic.rememberExposure(380 * MS, 12 * MS, 8 * MS);
        monotonic.rememberExposure(395 * MS, 3 * MS, 1 * MS);
        require(monotonic.exposureCenter(380 * MS, false, 1000 * MS, 400 * MS) == 990 * MS,
                "legacy monotonic frames use their own metadata before conversion to the elapsed clock");
        require(clock.exposureCenter(2380 * MS, true, 5000 * MS, 2400 * MS) == 4982 * MS,
                "an implausibly old realtime buffer can be mapped from a monotonic device clock");

        FrameClock legacy = new FrameClock();
        legacy.observeCameraArrival(940 * MS, 30_000 * MS);
        legacy.observeCameraArrival(960 * MS, 30_032 * MS);
        require(legacy.exposureCenter(960 * MS, false, 30_050 * MS, 3000 * MS) == 30_020 * MS,
                "a slow callback does not move an opaque legacy camera clock");
        require(legacy.exposureCenter(0, false, 30_050 * MS, 3000 * MS) == 30_050 * MS,
                "a missing device timestamp can still use callback time");
    }

    private static void checkOriginalCameraSettings() {
        require(CaptureCameraSettings.allowsSize(1920, 1080, 1.2f)
                        && CaptureCameraSettings.allowsSize(2560, 1440, .5f)
                        && !CaptureCameraSettings.allowsSize(2560, 1440, .6f),
                "the original picks wide streams above 1080p only when their projected panorama fits 8192 px");
        require(CaptureCameraSettings.prefersFps(15, 30, 30, 60)
                        && !CaptureCameraSettings.prefersFps(10, 30, 24, 48)
                        && !CaptureCameraSettings.prefersFps(30, 30, 15, 30),
                "the original replaces a rate only if it is closer to 30 FPS without a wider relative range");
        require(CaptureCameraSettings.shortenExposure(7 * MS, 100, 6400) == null
                        && CaptureCameraSettings.shortenExposure(20 * MS, 1600, 6400) == null,
                "the original keeps autoexposure lock for a short exposure or a high ISO");
        require(CaptureCameraSettings.shortenExposure(20 * MS, 200, 6400)
                        .equals(new CaptureCameraSettings.ManualExposure(8 * MS, 500, 33_333_333)),
                "shortening a locked exposure raises ISO to preserve brightness");
        require(CaptureCameraSettings.shortenExposure(25 * MS, 800, 6400)
                        .equals(new CaptureCameraSettings.ManualExposure(12_500_000, 1600, 33_333_333)),
                "the original uses a longer exposure once ISO reaches 1600");
        require(CaptureCameraSettings.shortenExposure(75 * MS, 600, 800)
                        .equals(new CaptureCameraSettings.ManualExposure(56_250_000, 800, 56_250_000)),
                "the exposure fits the handset ISO cap and the frame duration covers the exposure");
    }

    private static void checkAudioClock() {
        var clock = new CaptureAudioFormat.Clock();
        require(clock.sampleTimeUs(123 * MS) < 0, "microphone blocks before the first video frame are discarded");
        clock.firstFrame(154 * MS + 890);
        require(clock.sampleTimeUs(153 * MS) < 0, "a microphone block from before synchronization cannot be queued");
        require(clock.sampleTimeUs(154 * MS + 890) == 0, "the first video frame anchors AAC timestamps at zero");
        require(clock.sampleTimeUs(177 * MS + 2_450) == 23_002, "audio uses the original absolute clock subtraction");
        clock.firstFrame(300 * MS);
        require(clock.sampleTimeUs(312 * MS) == 158_000, "subsequent video frames do not rebase the audio clock");
        require(CaptureAudioFormat.SAMPLES_PER_BLOCK * Short.BYTES == 2_048
                        && CaptureAudioFormat.BLOCK_DURATION_US == 23_219,
                "the original microphone reads one 1024-sample AAC block at a time");
    }

    private static void checkMotionGuidance() {
        SweepMotion motion = new SweepMotion(false);
        require(motion.observe(null).advice() == SweepMotion.Advice.WAIT_FOR_POSE, "guidance waits for sensor data");
        require(!motion.observe(pose(0, 0, 40, 0)).takeFrame(), "capture starts from a reasonably level view");
        require(motion.observe(pose(0, 0, 0, 100)).takeFrame(), "first level frame is accepted");
        SweepMotion.Update last = null;
        for (int angle = 2; angle <= 40; angle += 2) {
            last = motion.observe(pose(angle, 0, 0, 100 + angle * 100));
        }
        require(last.canFinish() && last.direction() > 0, "a valid partial sweep can finish");
        var gap = motion.observe(pose(54, 0, 0, 4200));
        require(gap.advice() == SweepMotion.Advice.FILL_GAP && !gap.takeFrame()
                        && gap.canFinish() && gap.degrees() == last.degrees(),
                "a gap preserves the continuous partial sweep");
        require(!motion.observe(pose(46, 0, 0, 4400)).takeFrame(), "inside the gap is still missing coverage");
        require(motion.observe(pose(41, 0, 0, 4700)).takeFrame(), "returning to the last valid angle resumes");
        require(motion.observe(pose(42, 0, 35, 5000)).advice() == SweepMotion.Advice.KEEP_LEVEL,
                "excessive roll pauses frame collection and triggers guidance");
        require(motion.observe(pose(42, 0, 0, 5250)).takeFrame(),
                "leveling the phone recovers without dropping the existing sweep");

        SweepMotion reverse = new SweepMotion(false);
        reverse.observe(pose(-170, 0, 0, 0));
        for (int step = 2; step <= 364; step += 2) {
            last = reverse.observe(pose(-170 - step, 0, 0, step * 100));
        }
        require(last.complete() && last.degrees() == 360 && last.direction() < 0,
                "counterclockwise capture closes at a full turn across the yaw wrap");

        SweepMotion quick = new SweepMotion(false);
        quick.observe(pose(0, 0, 0, 0));
        for (int angle = 2; angle <= 20; angle += 2) {
            last = quick.observe(pose(angle, 0, 0, angle * 30));
        }
        require(last.advice() == SweepMotion.Advice.SLOW_DOWN && last.takeFrame(),
                "a rapid but continuous sweep warns before it loses angular coverage");

        SweepMotion modern = new SweepMotion(false);
        require(modern.observe(pose(0, 0, 0, 0)).takeFrame()
                        && modern.observe(pose(.2, 0, 0, 33)).takeFrame()
                        && modern.observe(pose(.2, 0, 0, 66)).takeFrame(),
                "ordinary phones keep every successive usable frame during slow movement");
        require(!modern.observe(pose(.4, 0, 0, 66)).takeFrame(), "repeated timestamps are discarded");

        SweepMotion daydream = new SweepMotion(true);
        require(daydream.observe(pose(0, 0, 0, 0)).takeFrame()
                        && !daydream.observe(pose(.4, 0, 0, 33)).takeFrame()
                        && daydream.observe(pose(.6, 0, 0, 66)).takeFrame()
                        && !daydream.observe(pose(.2, 0, 0, 99)).takeFrame()
                        && daydream.observe(pose(0, 0, 0, 132)).takeFrame(),
                "Daydream filters absolute movement from the last recorded heading");
        SweepMotion seam = new SweepMotion(true);
        require(seam.observe(pose(179.9, 0, 0, 0)).takeFrame()
                        && seam.observe(pose(180.1, 0, 0, 33)).takeFrame(),
                "the original Daydream filter records across its heading seam");

        SweepMotion headset = new SweepMotion(false);
        require(headset.observe(headsetPose(0, 0)).takeFrame()
                        && !headset.observe(headsetPose(.4, 33)).takeFrame()
                        && headset.observe(headsetPose(1.5, 66)).takeFrame()
                        && !headset.observe(headsetPose(2, 99)).takeFrame()
                        && headset.observe(headsetPose(2.6, 132)).takeFrame()
                        && !headset.observe(headsetPose(1.4, 165)).takeFrame(),
                "headset capture samples forward motion and skips duplicate or reversed views");
    }

    private static PoseTimeline.Pose headsetPose(double yaw, long millis) {
        var orientation = pose(yaw, 0, 0, millis);
        return new PoseTimeline.Pose(orientation.time(), orientation.right(), orientation.down(),
                orientation.forward(), orientation.roll(), orientation.forward().scaled(.16),
                new SweepStitcher.Vector(0, 0, 0));
    }

    private static PoseTimeline.Pose pose(double yaw, double pitch, double roll, long millis) {
        double a = Math.toRadians(yaw);
        double e = Math.toRadians(pitch);
        return new PoseTimeline.Pose(millis * MS, new SweepStitcher.Vector(Math.cos(a), -Math.sin(a), 0),
                new SweepStitcher.Vector(0, 0, -1),
                new SweepStitcher.Vector(Math.sin(a) * Math.cos(e), Math.cos(a) * Math.cos(e), Math.sin(e)),
                Math.toRadians(roll));
    }

    private static void near(double actual, double expected, double difference, String explanation) {
        require(Math.abs(actual - expected) <= difference, explanation + " (" + actual + " != " + expected + ")");
    }

    private static void require(boolean matches, String explanation) {
        if (!matches) {
            throw new AssertionError(explanation);
        }
    }
}
