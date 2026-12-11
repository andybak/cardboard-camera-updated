package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.ixxyxr.sweepcamera.SweepStitcher.Rotation;
import org.ixxyxr.sweepcamera.SweepStitcher.Vector;
import org.ixxyxr.sweepcamera.SweepTrajectory.GrayImage;

/** Corrects three-axis gyro drift from corresponding feature rays at the start and end of a sweep. */
final class LoopClosure {
    private static final double MIN_DRIFT = Math.toRadians(2);
    private static final double MAX_DRIFT = Math.toRadians(7);
    private static final double INLIER_DISTANCE = Math.toRadians(.65);
    private static final int MIN_MATCHES = 12;

    private LoopClosure() {}

    record Alignment(List<SweepStitcher.Frame> frames, boolean matched) {}

    static Alignment align(List<SweepStitcher.Frame> frames,
            SweepStitcher.Calibration camera, SweepStitcher.FrameReader reader) throws IOException {
        var unmatched = new Alignment(frames, false);
        if (frames.size() < 10) return unmatched;
        SweepStitcher.Frame start = frames.get(0);
        int tail = frames.size() - 1;
        double span = frames.get(tail).yaw() - start.yaw();
        if (Math.abs(span) < SweepStitcher.TURN - SweepStitcher.LOOP_GAP_WITH_MATCHES) return unmatched;

        double wrappedStart = start.yaw() + Math.copySign(SweepStitcher.TURN, span);
        for (int i = tail - 1; i > 0; i--) {
            if (Math.abs(frames.get(i).yaw() - wrappedStart) > Math.abs(frames.get(tail).yaw() - wrappedStart)) break;
            tail = i;
        }

        SweepStitcher.Frame end = frames.get(tail);
        double diagonalField = 2 * Math.atan(Math.hypot(camera.width() / camera.fx(), camera.height() / camera.fy()) / 2);
        if (Math.abs(end.yaw() - wrappedStart) > diagonalField + MAX_DRIFT) return unmatched;
        GrayImage firstImage = new GrayImage(reader.decode(start.image()));
        GrayImage lastImage = new GrayImage(reader.decode(end.image()));
        if (firstImage.width < 36 || firstImage.height < 36 || lastImage.width < 36 || lastImage.height < 36) {
            return unmatched;
        }
        var projection = new Projection(end, lastImage, camera);
        Rotation seed = seedRotation(start, firstImage, projection, camera);
        Vector correction = estimate(match(start, firstImage, projection, camera, seed));
        if (correction == null) return unmatched;
        if (correction.length() < MIN_DRIFT) return new Alignment(frames, true);

        List<SweepStitcher.Frame> aligned = new ArrayList<>(frames.size());
        aligned.add(start);
        for (int i = 1; i < frames.size(); i++) {
            Rotation partial = Rotation.of(correction, (double) i / (tail + 1));
            aligned.add(partial.apply(frames.get(i)));
        }
        return new Alignment(aligned, true);
    }

    private record RayPair(Vector measured, Vector reference) {}
    private record Sample(Vector ray, int luma) {}

    private static List<RayPair> match(SweepStitcher.Frame start, GrayImage first, Projection projection,
                                       SweepStitcher.Calibration camera, Rotation seed) {
        List<RayPair> matches = new ArrayList<>(48);
        GrayImage last = projection.image();
        int search = Math.max(4, (int) Math.ceil(Math.max(projection.fx(), projection.fy()) * Math.tan(Math.toRadians(2))));
        var aligned = projection.withRotation(seed);
        for (int y = 0; y < 6; y++) {
            for (int x = 0; x < 8; x++) {
                int[] feature = first.corner((int) ((.15 + .7 * x / 8) * first.width),
                        (int) ((.15 + .7 * (x + 1) / 8) * first.width),
                        (int) ((.15 + .7 * y / 6) * first.height),
                        (int) ((.15 + .7 * (y + 1) / 6) * first.height));
                if (feature == null) continue;
                Vector ray = SweepTrajectory.ray(start, camera, first, feature[0], feature[1]);
                double depth = aligned.forward().dot(ray);
                if (depth <= 0) continue;
                double targetX = aligned.cx() + aligned.fx() * aligned.right().dot(ray) / depth;
                double targetY = aligned.cy() + aligned.fy() * aligned.down().dot(ray) / depth;
                var found = first.trackNear(feature[0], feature[1], last, targetX, targetY, search);
                if (found == null) continue;
                var returned = last.refine((float) found.x(), (float) found.y(), first, feature[0], feature[1]);
                if (returned == null || Math.hypot(returned.x() - feature[0], returned.y() - feature[1]) > 1) continue;
                Vector matchedRay = projection.forward().plus(projection.right().scaled(
                        (found.x() - projection.cx()) / projection.fx())).plus(projection.down().scaled(
                        (found.y() - projection.cy()) / projection.fy()));
                matches.add(new RayPair(matchedRay.scaled(1 / matchedRay.length()), ray.scaled(1 / ray.length())));
            }
        }
        return matches;
    }

    private static Rotation seedRotation(SweepStitcher.Frame start, GrayImage image, Projection projection,
                                         SweepStitcher.Calibration camera) {
        List<Sample> samples = new ArrayList<>(24 * 24);
        for (int row = 0; row < 24; row++) {
            for (int col = 0; col < 24; col++) {
                int x = (int) ((.19 + .62 * col / 23) * image.width);
                int y = (int) ((.19 + .62 * row / 23) * image.height);
                int at = y * image.width + x;
                int gradient = Math.abs(image.values[at - 1] - image.values[at + 1])
                        + Math.abs(image.values[at - image.width] - image.values[at + image.width]);
                if (gradient >= 10) {
                    samples.add(new Sample(SweepTrajectory.ray(start, camera, image, x, y), image.values[at]));
                }
            }
        }
        Vector best = new Vector(0, 0, 0);
        if (samples.size() < MIN_MATCHES) return Rotation.of(best, 1);
        double bestScore = projection.score(samples);
        double step = Math.toRadians(.5);
        for (int pass = 0; pass < 3; pass++) {
            Vector center = best;
            int search = pass == 0 ? (int) Math.round(MAX_DRIFT / step) : 2;
            for (int x = -search; x <= search; x++) {
                for (int y = -search; y <= search; y++) {
                    for (int z = -search; z <= search; z++) {
                        Vector candidate = center.plus(new Vector(x * step, y * step, z * step));
                        if (candidate.length() > MAX_DRIFT) continue;
                        double score = projection.withRotation(Rotation.of(candidate, 1)).score(samples);
                        if (score > bestScore) {
                            bestScore = score;
                            best = candidate;
                        }
                    }
                }
            }
            step *= .5;
        }
        return Rotation.of(best, 1);
    }

    private record Projection(GrayImage image, Vector right, Vector down, Vector forward,
                              double fx, double fy, double cx, double cy) {
        Projection(SweepStitcher.Frame pose, GrayImage image, SweepStitcher.Calibration camera) {
            this(image, pose.right(), pose.down(), pose.forward(),
                    camera.fx() * image.width / camera.width(), camera.fy() * image.height / camera.height(),
                    SweepTrajectory.thumbnailCoordinate(camera.cx(), camera.width(), image.width),
                    SweepTrajectory.thumbnailCoordinate(camera.cy(), camera.height(), image.height));
        }

        Projection withRotation(Rotation rotation) {
            return new Projection(image, rotation.apply(right), rotation.apply(down), rotation.apply(forward), fx, fy, cx, cy);
        }

        double score(List<Sample> samples) {
            double sumA = 0, sumB = 0, squaredA = 0, squaredB = 0, products = 0;
            int count = 0;
            for (Sample sample : samples) {
                Vector ray = sample.ray();
                double depth = forward.dot(ray);
                if (depth <= 0) continue;
                double x = cx + fx * right.dot(ray) / depth;
                double y = cy + fy * down.dot(ray) / depth;
                if (x < 0 || x >= image.width - 1 || y < 0 || y >= image.height - 1) continue;
                double a = sample.luma();
                double b = image.sample(x, y);
                sumA += a;
                sumB += b;
                squaredA += a * a;
                squaredB += b * b;
                products += a * b;
                count++;
            }
            if (count < .9 * samples.size()) return -1;
            double denominator = Math.sqrt((squaredA * count - sumA * sumA) * (squaredB * count - sumB * sumB));
            return denominator > 0 ? (products * count - sumA * sumB) / denominator : -1;
        }
    }

    private static Vector estimate(List<RayPair> matches) {
        if (matches.size() < MIN_MATCHES) return null;
        Rotation best = null;
        int inliers = 0;
        double minimumError = Double.POSITIVE_INFINITY;
        for (int i = 0; i < matches.size(); i++) {
            RayPair first = matches.get(i);
            for (int j = i + 1; j < matches.size(); j++) {
                RayPair second = matches.get(j);
                if (first.measured().dot(second.measured()) > .98) continue;
                var fit = new RotationFit();
                fit.add(first);
                fit.add(second);
                Vector candidate = fit.solve();
                if (candidate == null || candidate.length() > MAX_DRIFT) continue;
                Rotation rotation = Rotation.of(candidate, 1);
                int support = 0;
                double error = 0;
                for (RayPair pair : matches) {
                    double residual = rotation.apply(pair.measured()).minus(pair.reference()).length();
                    if (residual < INLIER_DISTANCE) {
                        support++;
                        error += residual;
                    }
                }
                if (support > inliers || support == inliers && error < minimumError) {
                    best = rotation;
                    inliers = support;
                    minimumError = error;
                }
            }
        }
        if (best == null || inliers < MIN_MATCHES || inliers * 5 < matches.size() * 3) return null;
        var refined = new RotationFit();
        for (RayPair pair : matches) {
            if (best.apply(pair.measured()).minus(pair.reference()).length() < INLIER_DISTANCE) refined.add(pair);
        }
        Vector correction = refined.solve();
        return correction != null && correction.length() <= MAX_DRIFT ? correction : null;
    }

    /** Least-squares fit to reference ≈ measured + rotation × measured. */
    private static final class RotationFit {
        private double xx, yy, zz, xy, xz, yz;
        private Vector rhs = new Vector(0, 0, 0);

        void add(RayPair pair) {
            Vector a = pair.measured();
            xx += 1 - a.x() * a.x();
            yy += 1 - a.y() * a.y();
            zz += 1 - a.z() * a.z();
            xy -= a.x() * a.y();
            xz -= a.x() * a.z();
            yz -= a.y() * a.z();
            rhs = rhs.plus(a.cross(pair.reference()));
        }

        Vector solve() {
            var x = new Vector(xx, xy, xz);
            var y = new Vector(xy, yy, yz);
            var z = new Vector(xz, yz, zz);
            double determinant = x.dot(y.cross(z));
            if (determinant < 1e-6) return null;
            return new Vector(rhs.dot(y.cross(z)), rhs.dot(z.cross(x)), rhs.dot(x.cross(y)))
                    .scaled(1 / determinant);
        }
    }
}
