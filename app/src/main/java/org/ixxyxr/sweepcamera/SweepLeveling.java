package org.ixxyxr.sweepcamera;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.ixxyxr.sweepcamera.SweepStitcher.Frame;
import org.ixxyxr.sweepcamera.SweepStitcher.Vector;

/** Fits the panorama's horizon to the plane swept out by the camera's optical axis. */
record SweepLeveling(Vector xAxis, Vector yAxis, Vector up) {
    private static final double SHORT_SWEEP_COSINE = Math.cos(Math.toRadians(10));

    static SweepLeveling fit(List<Frame> frames) {
        if (frames.isEmpty()) {
            return null;
        }
        Frame first = frames.get(0);
        Vector mean = new Vector(0, 0, 0);
        double minAlignment = 1;
        for (Frame frame : frames) {
            mean = mean.plus(frame.forward());
            minAlignment = Math.min(minAlignment, first.forward().dot(frame.forward()));
        }
        if (minAlignment > SHORT_SWEEP_COSINE) {
            return null;
        }
        mean = mean.scaled(1.0 / frames.size());
        double[][] covariance = new double[3][3];
        for (Frame frame : frames) {
            Vector d = frame.forward().minus(mean);
            covariance[0][0] += d.x() * d.x();
            covariance[0][1] += d.x() * d.y();
            covariance[0][2] += d.x() * d.z();
            covariance[1][1] += d.y() * d.y();
            covariance[1][2] += d.y() * d.z();
            covariance[2][2] += d.z() * d.z();
        }
        covariance[1][0] = covariance[0][1];
        covariance[2][0] = covariance[0][2];
        covariance[2][1] = covariance[1][2];
        Vector normal = planeNormal(covariance);
        if (normal == null || Math.hypot(normal.x(), normal.y()) < 1e-8) {
            return null;
        }
        // Keep the vertical sign of the sensor's gravity-aligned coordinate system.
        Vector up = normal.z() < 0 ? normal.scaled(-1) : normal;
        Vector right = first.forward().cross(up);
        double length = right.length();
        if (length < 1e-4) {
            return null;
        }
        right = right.scaled(1 / length);
        Vector forward = up.cross(right);
        double sin = Math.sin(first.yaw());
        double cos = Math.cos(first.yaw());
        return new SweepLeveling(right.scaled(cos).plus(forward.scaled(sin)),
                forward.scaled(cos).minus(right.scaled(sin)), up);
    }

    private static Vector planeNormal(double[][] covariance) {
        // Jacobi rotations diagonalize this symmetric 3-by-3 matrix. The least
        // eigenvector is perpendicular to the plane of greatest variance.
        double[][] axes = {{1, 0, 0}, {0, 1, 0}, {0, 0, 1}};
        for (int sweep = 0; sweep < 8; sweep++) {
            for (int i = 0; i < 2; i++) {
                for (int j = i + 1; j < 3; j++) {
                    double cross = covariance[i][j];
                    if (Math.abs(cross) < 1e-12) {
                        continue;
                    }
                    double a = covariance[i][i];
                    double b = covariance[j][j];
                    double angle = .5 * Math.atan2(2 * cross, b - a);
                    double cos = Math.cos(angle);
                    double sin = Math.sin(angle);
                    int k = 3 - i - j;
                    double ik = covariance[i][k];
                    double jk = covariance[j][k];
                    covariance[i][k] = covariance[k][i] = cos * ik - sin * jk;
                    covariance[j][k] = covariance[k][j] = sin * ik + cos * jk;
                    covariance[i][i] = cos * cos * a - 2 * cos * sin * cross + sin * sin * b;
                    covariance[j][j] = sin * sin * a + 2 * cos * sin * cross + cos * cos * b;
                    covariance[i][j] = covariance[j][i] = 0;
                    for (double[] row : axes) {
                        double left = row[i];
                        double right = row[j];
                        row[i] = cos * left - sin * right;
                        row[j] = sin * left + cos * right;
                    }
                }
            }
        }
        int smallest = 0;
        for (int i = 1; i < 3; i++) {
            if (covariance[i][i] < covariance[smallest][smallest]) {
                smallest = i;
            }
        }
        double second = Math.min(covariance[(smallest + 1) % 3][(smallest + 1) % 3],
                covariance[(smallest + 2) % 3][(smallest + 2) % 3]);
        return second - covariance[smallest][smallest] > 1e-8
                ? new Vector(axes[0][smallest], axes[1][smallest], axes[2][smallest]) : null;
    }

    List<Frame> transformFrames(List<Frame> frames) {
        List<Frame> leveled = new ArrayList<>(frames.size());
        for (Frame frame : frames) {
            Vector forward = transform(frame.forward());
            double correction = Math.IEEEremainder(Math.atan2(forward.x(), forward.y()) - frame.yaw(), SweepStitcher.TURN);
            Vector center = frame.cameraCenter() == null ? null : transform(frame.cameraCenter());
            leveled.add(new Frame(frame.image(), frame.yaw() + correction,
                    transform(frame.right()), transform(frame.down()), forward, center));
        }
        return leveled;
    }

    Map<Path, Vector> transformCenters(Map<Path, Vector> centers) {
        Map<Path, Vector> leveled = new HashMap<>(centers.size());
        centers.forEach((image, center) -> leveled.put(image, transform(center)));
        return leveled;
    }

    private Vector transform(Vector vector) {
        return new Vector(xAxis.dot(vector), yAxis.dot(vector), up.dot(vector));
    }
}
