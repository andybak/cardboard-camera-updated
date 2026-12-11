package org.ixxyxr.sweepcamera;

import java.util.ArrayDeque;
import java.util.Iterator;

/** Bounded rotation history addressed by the time a camera frame was exposed. */
final class PoseTimeline {
    static final long MAX_STALE_NANOS = 80_000_000;
    private static final long MAX_SAMPLE_GAP_NANOS = 80_000_000;

    record Quaternion(double w, double x, double y, double z) {
        static Quaternion fromAxisAngle(SweepStitcher.Vector rotation) {
            double halfAngle = rotation.length() / 2;
            double scale = halfAngle == 0 ? .5 : Math.sin(halfAngle) / (2 * halfAngle);
            return new Quaternion(Math.cos(halfAngle), rotation.x() * scale, rotation.y() * scale, rotation.z() * scale);
        }

        Quaternion times(Quaternion b) {
            return new Quaternion(w * b.w - x * b.x - y * b.y - z * b.z,
                    w * b.x + x * b.w + y * b.z - z * b.y,
                    w * b.y - x * b.z + y * b.w + z * b.x,
                    w * b.z + x * b.y - y * b.x + z * b.w);
        }

        Quaternion conjugate() {
            return new Quaternion(w, -x, -y, -z);
        }

        Quaternion normalized() {
            double inverse = 1 / Math.sqrt(w * w + x * x + y * y + z * z);
            return new Quaternion(w * inverse, x * inverse, y * inverse, z * inverse);
        }

        Quaternion interpolate(Quaternion end, double t) {
            double dot = w * end.w + x * end.x + y * end.y + z * end.z;
            double sign = dot < 0 ? -1 : 1;
            double cos = Math.min(1, Math.abs(dot));
            double a = 1 - t;
            double b = t;
            if (cos < .9995) {
                double angle = Math.acos(cos);
                double denominator = Math.sin(angle);
                a = Math.sin((1 - t) * angle) / denominator;
                b = Math.sin(t * angle) / denominator;
            }
            b *= sign;
            return new Quaternion(a * w + b * end.w, a * x + b * end.x,
                    a * y + b * end.y, a * z + b * end.z).normalized();
        }

        SweepStitcher.Vector rotate(double vx, double vy, double vz) {
            double tx = 2 * (y * vz - z * vy);
            double ty = 2 * (z * vx - x * vz);
            double tz = 2 * (x * vy - y * vx);
            return new SweepStitcher.Vector(vx + w * tx + y * tz - z * ty,
                    vy + w * ty + z * tx - x * tz, vz + w * tz + x * ty - y * tx);
        }
    }

    record Pose(long time, SweepStitcher.Vector right, SweepStitcher.Vector down,
                SweepStitcher.Vector forward, double roll, SweepStitcher.Vector cameraCenter,
                SweepStitcher.Vector orbitOrigin) {
        Pose(long time, SweepStitcher.Vector right, SweepStitcher.Vector down,
             SweepStitcher.Vector forward, double roll) {
            this(time, right, down, forward, roll, null, null);
        }

        double yaw() {
            return Math.atan2(forward.x(), forward.y());
        }

        double pitch() {
            return Math.asin(Math.max(-1, Math.min(1, forward.z())));
        }
    }

    record CameraMount(Quaternion cameraToHead, SweepStitcher.Vector offset) {}

    private record Sample(long time, Quaternion orientation, SweepStitcher.Vector position) {}

    private final ArrayDeque<Sample> history = new ArrayDeque<>();
    private final double cosMount;
    private final double sinMount;
    private CameraMount cameraMount;

    PoseTimeline(int sensorOrientation) {
        double angle = Math.toRadians(sensorOrientation);
        cosMount = Math.cos(angle);
        sinMount = Math.sin(angle);
    }

    synchronized void setCameraMount(CameraMount mount) {
        cameraMount = mount;
    }

    void add(long time, Quaternion orientation) {
        add(time, orientation, null);
    }

    synchronized void add(long time, Quaternion orientation, SweepStitcher.Vector position) {
        if (history.isEmpty() || time > history.getLast().time()) {
            history.addLast(new Sample(time, orientation.normalized(), position));
            if (history.size() > 192) {
                history.removeFirst();
            }
        }
    }

    synchronized Pose at(long time) {
        Sample newer = history.peekLast();
        if (newer == null || time < history.getFirst().time()) {
            return null;
        }
        if (time >= newer.time()) {
            return time - newer.time() <= MAX_STALE_NANOS ? pose(time, newer.orientation(), newer.position()) : null;
        }
        for (Iterator<Sample> it = history.descendingIterator(); it.hasNext();) {
            Sample older = it.next();
            if (time == older.time()) {
                return pose(time, older.orientation(), older.position());
            }
            if (time > older.time()) {
                long span = newer.time() - older.time();
                if (span > MAX_SAMPLE_GAP_NANOS) {
                    return null;
                }
                double fraction = (double) (time - older.time()) / span;
                var position = older.position() == null || newer.position() == null ? null
                        : older.position().plus(newer.position().minus(older.position()).scaled(fraction));
                return pose(time, older.orientation().interpolate(newer.orientation(), fraction), position);
            }
            newer = older;
        }
        return null;
    }

    synchronized void clear() {
        history.clear();
    }

    synchronized Pose latestForFrame(long frameTime, long callbackNow) {
        Sample latest = history.peekLast();
        if (latest == null || callbackNow - latest.time() > MAX_STALE_NANOS) return null;
        return pose(frameTime, latest.orientation(), latest.position());
    }

    private Pose pose(long time, Quaternion orientation, SweepStitcher.Vector position) {
        if (cameraMount != null) {
            if (position == null) return null;
            Quaternion camera = orientation.times(cameraMount.cameraToHead());
            var right = camera.rotate(1, 0, 0);
            var down = camera.rotate(0, 1, 0);
            var offset = cameraMount.offset();
            var center = position.plus(orientation.rotate(offset.x(), offset.y(), offset.z()));
            // Estimate the sweep's pivot behind the eyes, where a seated head turn starts.
            var pivot = position.plus(orientation.rotate(0, 0, .10));
            return new Pose(time, right, down, camera.rotate(0, 0, 1),
                    Math.atan2(right.z(), -down.z()), center, pivot);
        }
        SweepStitcher.Vector right = orientation.rotate(cosMount, -sinMount, 0);
        SweepStitcher.Vector down = orientation.rotate(-sinMount, -cosMount, 0);
        double naturalRightUp = right.z() * cosMount - down.z() * sinMount;
        double naturalDownUp = right.z() * sinMount + down.z() * cosMount;
        double roll = Math.IEEEremainder(Math.atan2(naturalRightUp, -naturalDownUp), Math.PI / 2);
        return new Pose(time, right, down, orientation.rotate(0, 0, -1), roll);
    }
}
