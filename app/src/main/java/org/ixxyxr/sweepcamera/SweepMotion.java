package org.ixxyxr.sweepcamera;

/** Selects camera frames while tracking the last angle with continuous coverage. */
final class SweepMotion {
    enum Advice { TURN, SLOW_DOWN, KEEP_LEVEL, FILL_GAP, RESUME_DIRECTION, WAIT_FOR_POSE }

    record Update(boolean takeFrame, double yaw, int degrees, int direction, Advice advice,
                  boolean canFinish, boolean complete) {}

    private static final double DETECT_DIRECTION = Math.toRadians(1.25);
    private static final double FULL_SWEEP = SweepStitcher.TURN + Math.toRadians(2);
    private static final double FILL_DISTANCE = Math.toRadians(2.0);
    private static final double WARN_SPEED = Math.toRadians(22);
    private static final double MAX_PITCH_FROM_START = Math.toRadians(25);
    private static final double MAX_ROLL = Math.toRadians(30);
    private static final double HEADSET_FRAME_STEP = Math.toRadians(1);

    private final boolean filterFramesByHeading;
    private boolean started;
    private boolean filling;
    private double anchor;
    private double startPitch;
    private double lastRawYaw;
    private long lastTime;
    private double yaw;
    private double lastKept;
    private double recordedHeading;
    private double speed;
    private int direction;

    SweepMotion(boolean filterFramesByHeading) {
        this.filterFramesByHeading = filterFramesByHeading;
    }

    Update observe(PoseTimeline.Pose pose) {
        if (pose == null) {
            return status(Advice.WAIT_FOR_POSE, false);
        }
        boolean level = Math.abs(pose.pitch()) < Math.toRadians(55) && Math.abs(pose.roll()) < MAX_ROLL;
        double rawYaw = pose.yaw();
        if (!started) {
            if (!level || Math.abs(pose.pitch()) > MAX_PITCH_FROM_START) {
                return status(Advice.KEEP_LEVEL, false);
            }
            started = true;
            startPitch = pose.pitch();
            lastRawYaw = rawYaw;
            yaw = rawYaw;
            anchor = yaw;
            lastKept = yaw;
            lastTime = pose.time();
            recordedHeading = headingDegrees(pose);
            return status(Advice.TURN, true);
        }
        if (pose.time() <= lastTime) {
            return status(Advice.WAIT_FOR_POSE, false);
        }
        double change = Math.IEEEremainder(rawYaw - lastRawYaw, SweepStitcher.TURN);
        double seconds = (pose.time() - lastTime) * 1e-9;
        double weight = -Math.expm1(-seconds / .24);
        speed += weight * (Math.abs(change) / seconds - speed);
        yaw += change;
        lastRawYaw = rawYaw;
        lastTime = pose.time();
        level = level && Math.abs(pose.pitch() - startPitch) < MAX_PITCH_FROM_START;
        if (direction == 0) {
            if (Math.abs(yaw - anchor) < DETECT_DIRECTION || !level) {
                return status(level ? Advice.TURN : Advice.KEEP_LEVEL, level && keepFrame(pose));
            }
            direction = yaw > anchor ? 1 : -1;
        }
        double advance = direction * (yaw - lastKept);
        filling |= advance > SweepStitcher.MAX_FRAME_GAP;
        if (filling && advance > FILL_DISTANCE) {
            return status(Advice.FILL_GAP, false);
        }
        filling = false;
        if (!level) {
            return status(Advice.KEEP_LEVEL, false);
        }
        if (advance < -Math.toRadians(3)) {
            return status(Advice.RESUME_DIRECTION, false);
        }
        Advice advice = Math.abs(pose.roll()) > Math.toRadians(15)
                || Math.abs(pose.pitch() - startPitch) > Math.toRadians(12) ? Advice.KEEP_LEVEL
                : speed > WARN_SPEED ? Advice.SLOW_DOWN : Advice.TURN;
        boolean takeFrame = keepFrame(pose);
        if (takeFrame && advance > 0) {
            lastKept = yaw;
        }
        return status(advice, takeFrame);
    }

    private boolean keepFrame(PoseTimeline.Pose pose) {
        if (pose.cameraCenter() != null) {
            double advance = direction == 0 ? Math.abs(yaw - lastKept) : direction * (yaw - lastKept);
            return advance >= HEADSET_FRAME_STEP;
        }
        if (!filterFramesByHeading) return true;
        double heading = headingDegrees(pose);
        if (Math.abs(heading - recordedHeading) < .5) return false;
        recordedHeading = heading;
        return true;
    }

    private static double headingDegrees(PoseTimeline.Pose pose) {
        var forward = pose.forward();
        // DevicePoseManager measures the heading in the original camera basis.
        double heading = -90 - Math.toDegrees(Math.atan2((float) forward.y(), (float) forward.x()));
        return heading < 0 ? heading + 360 : heading;
    }

    boolean canFinish() {
        return covered() >= SweepStitcher.MIN_SWEEP;
    }

    private double covered() {
        return Math.abs(lastKept - anchor);
    }

    private Update status(Advice advice, boolean takeFrame) {
        double angle = covered();
        int degrees = Math.min(360, (int) Math.floor(Math.toDegrees(angle)));
        return new Update(takeFrame, yaw, degrees, direction, advice,
                angle >= SweepStitcher.MIN_SWEEP, angle >= FULL_SWEEP);
    }
}
