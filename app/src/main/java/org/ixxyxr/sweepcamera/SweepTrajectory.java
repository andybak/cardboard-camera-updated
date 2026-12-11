package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

import org.ixxyxr.sweepcamera.SweepStitcher.Rotation;
import org.ixxyxr.sweepcamera.SweepStitcher.Vector;

/** Refines the shape of the assumed orbit using feature motions and the recorded rotations. */
final class SweepTrajectory {
    private static final double KEYFRAME_STEP = Math.toRadians(5);
    private static final int SEARCH = 14;
    private static final int PATCH = 2;
    private static final int PATCH_PIXELS = (PATCH * 2 + 1) * (PATCH * 2 + 1);
    private static final double SEARCH_DEPTH_METERS = 2.5;
    private static final double RESIDUAL_LIMIT = .14;
    private static final double MAX_DEVIATION_METERS = .14;

    private record Position(double angle, Vector correction) {}
    record Reconstruction(List<SweepStitcher.Frame> frames, Map<Path, Vector> centers, SweepStitcher.Calibration camera) {}
    record Match(double x, double y) {}
    private record Equation(double radial, double vertical, double tangent) {}
    private record Pair(int first, int second, Vector nominal, Vector measuredShift, List<Vector> normals) {}
    private record KeyPreview(int index, GrayImage image) {}

    private SweepTrajectory() {}

    static Reconstruction estimate(List<SweepStitcher.Frame> input,
            SweepStitcher.Calibration camera, SweepStitcher.FrameReader reader, IntConsumer progress)
            throws IOException {
        if (input.size() < 10) {
            return new Reconstruction(input, Collections.emptyMap(), camera);
        }
        List<SweepStitcher.Frame> frames = new ArrayList<>(input);
        frames.sort(Comparator.comparingDouble(SweepStitcher.Frame::yaw));
        List<SweepStitcher.Frame> keys = new ArrayList<>();
        keys.add(frames.get(0));
        for (SweepStitcher.Frame frame : frames) {
            if (frame.yaw() - keys.get(keys.size() - 1).yaw() >= KEYFRAME_STEP) {
                keys.add(frame);
            }
        }
        if (keys.size() < 5) {
            return new Reconstruction(input, Collections.emptyMap(), camera);
        }
        Map<SweepStitcher.Frame, Integer> keyIndices = new IdentityHashMap<>();
        for (int i = 0; i < keys.size(); i++) keyIndices.put(keys.get(i), i);
        List<Pair> pairs = new ArrayList<>();
        var tracks = new SweepTracks(camera);
        Map<Integer, List<SweepBundle.Sighting>> sightings = new HashMap<>();
        KeyPreview previous = null;
        KeyPreview earlier = null;
        // Tracks follow the video. Key indices are sorted by yaw for the angular fit.
        for (int i = 0; i < input.size() && !keyIndices.isEmpty(); i++) {
            var frame = input.get(i);
            GrayImage next = new GrayImage(reader.decode(frame.image()));
            var features = tracks.advance(frame, next);
            Integer keyIndex = keyIndices.remove(frame);
            if (keyIndex != null) {
                for (var feature : features) {
                    Vector direction = ray(frame, camera, next, feature.x(), feature.y());
                    sightings.computeIfAbsent(feature.id(), unused -> new ArrayList<>())
                            .add(SweepBundle.Sighting.of(keyIndex, frame, direction));
                }
                var current = new KeyPreview(keyIndex, next);
                if (previous != null) addPair(pairs, keys, previous, current, camera);
                if (earlier != null) addPair(pairs, keys, earlier, current, camera);
                earlier = previous;
                previous = current;
            }
            if ((i & 7) == 0) progress.accept(i * 90 / input.size());
        }
        boolean enoughPairs = pairs.size() * 3 >= keys.size() - 1 && pairs.size() >= 4;
        List<Position> fitted = enoughPairs ? fitCenters(keys, pairs) : Collections.emptyList();
        Vector[] initial = new Vector[keys.size()];
        for (int i = 0; i < initial.length; i++) {
            initial[i] = keys.get(i).nominalCenter();
            if (enoughPairs) initial[i] = initial[i].plus(fitted.get(i).correction());
        }
        SweepBundle.Solution solved = SweepBundle.refine(initial, sightings, camera.fx());
        Vector[] refined = solved.centers();
        if (refined == initial) {
            progress.accept(100);
            return new Reconstruction(input, enoughPairs ? centers(frames, fitted) : Collections.emptyMap(), camera);
        }
        List<Position> positions = new ArrayList<>(keys.size());
        for (int i = 0; i < keys.size(); i++) {
            var key = keys.get(i);
            positions.add(new Position(key.yaw(), refined[i].minus(key.nominalCenter())));
        }
        double focal = solved.focalScale();
        var calibrated = new SweepStitcher.Calibration(camera.width(), camera.height(), focal * camera.fx(),
                focal * camera.fy(), camera.cx(), camera.cy());
        Vector[] angles = SweepBundle.refineRotations(refined, sightings, focal, calibrated.fx());
        progress.accept(100);
        return new Reconstruction(reorient(input, frames, keys, angles), centers(frames, positions), calibrated);
    }

    private static List<SweepStitcher.Frame> reorient(List<SweepStitcher.Frame> input,
                                                      List<SweepStitcher.Frame> ordered,
                                                      List<SweepStitcher.Frame> keys, Vector[] angles) {
        Map<Path, SweepStitcher.Frame> corrected = new HashMap<>();
        int i = 0;
        for (var frame : ordered) {
            while (i < keys.size() - 2 && keys.get(i + 1).yaw() < frame.yaw()) i++;
            double from = keys.get(i).yaw();
            double to = keys.get(i + 1).yaw();
            double fraction = Math.max(0, Math.min(1, (frame.yaw() - from) / (to - from)));
            Vector rotation = angles[i].scaled(1 - fraction).plus(angles[i + 1].scaled(fraction));
            if (rotation.length() > 1e-8) corrected.put(frame.image(), Rotation.of(rotation, 1).apply(frame));
        }
        if (corrected.isEmpty()) return input;
        var result = new ArrayList<SweepStitcher.Frame>(input.size());
        for (var frame : input) result.add(corrected.getOrDefault(frame.image(), frame));
        return result;
    }

    private static List<Position> fitCenters(List<SweepStitcher.Frame> keys, List<Pair> pairs) {
        int count = keys.size();
        var solution = new double[count * 3];
        var axisX = new Vector(1, 0, 0);
        var axisY = new Vector(0, 1, 0);
        var axisZ = new Vector(0, 0, 1);
        boolean[] adjacent = new boolean[count];
        for (Pair pair : pairs) {
            if (pair.second() == pair.first() + 1) adjacent[pair.second()] = true;
        }
        boolean closed = keys.get(count - 1).yaw() - keys.get(0).yaw() >= SweepStitcher.TURN - KEYFRAME_STEP;
        for (int pass = 0; pass < 3; pass++) {
            var system = new PositionSystem(count);
            for (Pair pair : pairs) {
                Vector offset = correction(solution, pair.second()).minus(correction(solution, pair.first()));
                Vector difference = pair.nominal().plus(offset);
                double confidence = confidence(pair, adjacent);
                double inlierScale = Math.max(.003, .08 * pair.nominal().length());
                if (pass > 0) {
                    double disagreement = offset.minus(pair.measuredShift()).length();
                    confidence /= Math.max(1, disagreement / (3 * inlierScale));
                }
                double pairWeight = .15 * confidence / pair.normals().size();
                // Keep local baseline scale tied to the original 0.60 m orbit.
                system.add(pair.first(), pair.second(), axisX, pair.measuredShift().x(), confidence);
                system.add(pair.first(), pair.second(), axisY, pair.measuredShift().y(), confidence);
                system.add(pair.first(), pair.second(), axisZ, pair.measuredShift().z(), confidence);
                for (Vector normal : pair.normals()) {
                    double residual = Math.abs(normal.dot(difference));
                    double weight = pass == 0 ? pairWeight : pairWeight / Math.max(1, residual / inlierScale);
                    system.add(pair.first(), pair.second(), normal, -normal.dot(pair.nominal()), weight);
                }
            }
            for (int i = 1; i < count; i++) {
                system.add(i - 1, i, axisX, 0, .04);
                system.add(i - 1, i, axisY, 0, .04);
                system.add(i - 1, i, axisZ, 0, .04);
            }
            if (closed) {
                system.add(0, count - 1, axisX, 0, .2);
                system.add(0, count - 1, axisY, 0, .2);
                system.add(0, count - 1, axisZ, 0, .2);
            }
            solution = system.solve();
        }
        var positions = new ArrayList<Position>(count);
        for (int i = 0; i < count; i++) {
            positions.add(new Position(keys.get(i).yaw(), correction(solution, i)));
        }
        return positions;
    }

    private static double confidence(Pair pair, boolean[] adjacent) {
        int second = pair.second();
        if (second == pair.first() + 1) return 1;
        // Give the longer observation more influence when a shorter link is unavailable.
        return adjacent[second - 1] && adjacent[second] ? .10 : .65;
    }

    private static Vector correction(double[] solution, int index) {
        int at = index * 3;
        return new Vector(solution[at], solution[at + 1], solution[at + 2]);
    }

    private static Map<Path, Vector> centers(List<SweepStitcher.Frame> frames, List<Position> corrections) {
        var result = new HashMap<Path, Vector>();
        int i = 0;
        for (SweepStitcher.Frame frame : frames) {
            while (i < corrections.size() - 2 && corrections.get(i + 1).angle() < frame.yaw()) {
                i++;
            }
            Position a = corrections.get(i);
            Position b = corrections.get(i + 1);
            double t = Math.max(0, Math.min(1, (frame.yaw() - a.angle()) / (b.angle() - a.angle())));
            Vector correction = a.correction().scaled(1 - t).plus(b.correction().scaled(t));
            double length = correction.length();
            if (length > MAX_DEVIATION_METERS) {
                correction = correction.scaled(MAX_DEVIATION_METERS / length);
            }
            result.put(frame.image(), frame.nominalCenter().plus(correction));
        }
        return result;
    }

    private static void addPair(List<Pair> pairs, List<SweepStitcher.Frame> keys, KeyPreview from, KeyPreview to,
                                SweepStitcher.Calibration camera) {
        if (from.index() > to.index()) {
            KeyPreview swap = from;
            from = to;
            to = swap;
        }
        int firstIndex = from.index();
        int secondIndex = to.index();
        if (secondIndex - firstIndex > 2) return;
        GrayImage first = from.image();
        GrayImage second = to.image();
        if (first.width < 60 || first.height < 60 || second.width < 60 || second.height < 60) {
            return;
        }
        SweepStitcher.Frame a = keys.get(firstIndex);
        SweepStitcher.Frame b = keys.get(secondIndex);
        if (b.yaw() - a.yaw() > 3 * KEYFRAME_STEP) return;
        double middle = (a.yaw() + b.yaw()) / 2;
        SweepStitcher.Vector radial = radial(middle);
        SweepStitcher.Vector tangent = new SweepStitcher.Vector(Math.cos(middle), -Math.sin(middle), 0);
        List<Equation> equations = new ArrayList<>(48);
        Vector nominal = b.nominalCenter().minus(a.nominalCenter());
        double baseline = nominal.dot(tangent);
        boolean skipsView = secondIndex - firstIndex > 1;
        for (int row = 0; row < 6; row++) {
            for (int col = 0; col < 8; col++) {
                int minX = (int) ((.18 + col * .64 / 8) * first.width);
                int maxX = (int) ((.18 + (col + 1) * .64 / 8) * first.width);
                int minY = (int) ((.18 + row * .64 / 6) * first.height);
                int maxY = (int) ((.18 + (row + 1) * .64 / 6) * first.height);
                int[] feature = first.corner(minX, maxX, minY, maxY);
                if (feature == null) {
                    continue;
                }
                SweepStitcher.Vector originalRay = ray(a, camera, first, feature[0], feature[1]);
                double depth = b.forward().dot(originalRay);
                if (depth <= 0) {
                    continue;
                }
                double bx = thumbnailCoordinate(camera.cx() + camera.fx() * b.right().dot(originalRay)
                        / depth, camera.width(), second.width);
                double by = thumbnailCoordinate(camera.cy() + camera.fy() * b.down().dot(originalRay)
                        / depth, camera.height(), second.height);
                double forwardMotion = b.forward().dot(tangent);
                double expectedDx = (b.right().dot(originalRay) / depth * forwardMotion - b.right().dot(tangent))
                        * camera.fx() * second.width / camera.width();
                double expectedDy = (b.down().dot(originalRay) / depth * forwardMotion - b.down().dot(tangent))
                        * camera.fy() * second.height / camera.height();
                Match match = first.track(feature[0], feature[1], second, bx, by, expectedDx, expectedDy,
                        skipsView ? baseline / SEARCH_DEPTH_METERS : 0);
                if (match == null || Math.hypot(match.x() - bx, match.y() - by) < .7) {
                    continue;
                }
                SweepStitcher.Vector normal = originalRay.cross(ray(b, camera, second, match.x(), match.y()));
                double length = normal.length();
                if (length > 1e-7) {
                    normal = normal.scaled(1 / length);
                    equations.add(new Equation(normal.dot(radial), normal.z(), normal.dot(tangent)));
                }
            }
        }
        double[] estimated = robustFit(equations);
        if (estimated == null) return;
        List<Vector> normals = new ArrayList<>(equations.size());
        for (Equation equation : equations) {
            double residual = equation.tangent() + estimated[0] * equation.radial()
                    + estimated[1] * equation.vertical();
            if (Math.abs(residual) < RESIDUAL_LIMIT) {
                normals.add(radial.scaled(equation.radial()).plus(tangent.scaled(equation.tangent()))
                        .plus(new Vector(0, 0, equation.vertical())));
            }
        }
        if (!normals.isEmpty()) {
            Vector direction = tangent.plus(radial.scaled(estimated[0])).plus(new Vector(0, 0, estimated[1]));
            Vector shift = direction.scaled(baseline).minus(nominal);
            pairs.add(new Pair(firstIndex, secondIndex, nominal, shift, normals));
        }
    }

    /** Accumulates epipolar constraints n · (centerB - centerA) = 0 with an orbit prior. */
    private static final class PositionSystem {
        private final double[][] normal;
        private final double[] rhs;
        private final int[] indices = new int[6];
        private final double[] values = new double[6];

        PositionSystem(int frames) {
            normal = new double[frames * 3][frames * 3];
            rhs = new double[normal.length];
            for (int i = 0; i < normal.length; i++) normal[i][i] = .0001;
        }

        void add(int first, int second, Vector axis, double expected, double weight) {
            for (int coord = 0; coord < 3; coord++) {
                indices[coord] = first * 3 + coord;
                indices[coord + 3] = second * 3 + coord;
            }
            values[0] = -axis.x();
            values[1] = -axis.y();
            values[2] = -axis.z();
            values[3] = axis.x();
            values[4] = axis.y();
            values[5] = axis.z();
            for (int i = 0; i < values.length; i++) {
                int row = indices[i];
                double term = weight * values[i];
                rhs[row] += term * expected;
                for (int j = 0; j <= i; j++) normal[row][indices[j]] += term * values[j];
            }
        }

        double[] solve() {
            return solveSymmetric(normal, rhs);
        }
    }

    static double[] solveSymmetric(double[][] normal, double[] rhs) {
        // Cholesky factorization of the lower triangle, then two triangular solves.
        for (int i = 0; i < normal.length; i++) {
            for (int j = 0; j <= i; j++) {
                double sum = normal[i][j];
                for (int k = 0; k < j; k++) sum -= normal[i][k] * normal[j][k];
                normal[i][j] = i == j ? Math.sqrt(sum) : sum / normal[j][j];
            }
            for (int j = 0; j < i; j++) rhs[i] -= normal[i][j] * rhs[j];
            rhs[i] /= normal[i][i];
        }
        for (int i = normal.length - 1; i >= 0; i--) {
            for (int j = i + 1; j < normal.length; j++) rhs[i] -= normal[j][i] * rhs[j];
            rhs[i] /= normal[i][i];
        }
        return rhs;
    }

    private static double[] robustFit(List<Equation> equations) {
        if (equations.size() < 12) {
            return null;
        }
        int bestSupport = 0;
        double bestLoss = Double.POSITIVE_INFINITY;
        double radial = 0;
        double vertical = 0;
        for (int i = 0; i < equations.size(); i++) {
            Equation a = equations.get(i);
            for (int j = i + 1; j < equations.size(); j++) {
                Equation b = equations.get(j);
                double determinant = a.radial * b.vertical - b.radial * a.vertical;
                if (Math.abs(determinant) < .10) {
                    continue;
                }
                double r = (b.tangent * a.vertical - a.tangent * b.vertical) / determinant;
                double z = (a.tangent * b.radial - b.tangent * a.radial) / determinant;
                double length = Math.hypot(r, z);
                if (length > .7) {
                    continue;
                }
                double threshold = RESIDUAL_LIMIT * Math.hypot(1, length);
                double loss = 0;
                int support = 0;
                for (Equation e : equations) {
                    double error = Math.abs(e.tangent + e.radial * r + e.vertical * z);
                    if (error < threshold) {
                        support++;
                        loss += error;
                    }
                }
                if (support > bestSupport || support == bestSupport && loss < bestLoss) {
                    radial = r;
                    vertical = z;
                    bestSupport = support;
                    bestLoss = loss;
                }
            }
        }
        if (bestSupport < 10 || bestSupport * 100 < equations.size() * 64) {
            return null;
        }
        double rr = .15;
        double zz = .15;
        double rz = 0;
        double rt = 0;
        double zt = 0;
        for (Equation e : equations) {
            double residual = Math.abs(e.tangent + e.radial * radial + e.vertical * vertical);
            if (residual < RESIDUAL_LIMIT) {
                rr += e.radial * e.radial;
                zz += e.vertical * e.vertical;
                rz += e.radial * e.vertical;
                rt -= e.radial * e.tangent;
                zt -= e.vertical * e.tangent;
            }
        }
        double determinant = rr * zz - rz * rz;
        double r = (rt * zz - rz * zt) / determinant;
        double z = (zt * rr - rz * rt) / determinant;
        return Math.hypot(r, z) < .7 ? new double[]{r, z} : null;
    }

    static SweepStitcher.Vector ray(SweepStitcher.Frame pose, SweepStitcher.Calibration camera,
                                    GrayImage image, double x, double y) {
        double u = ((x + .5) * camera.width() / image.width - .5 - camera.cx()) / camera.fx();
        double v = ((y + .5) * camera.height() / image.height - .5 - camera.cy()) / camera.fy();
        return pose.ray(u, v);
    }

    static double thumbnailCoordinate(double source, int original, int thumbnail) {
        return (source + .5) * thumbnail / original - .5;
    }

    private static SweepStitcher.Vector radial(double yaw) {
        return new SweepStitcher.Vector(Math.sin(yaw), Math.cos(yaw), 0);
    }

    static final class GrayImage {
        final int width;
        final int height;
        final int[] values;
        private TrackingPyramid pyramid;

        GrayImage(SweepStitcher.Raster raster) throws IOException {
            if (raster == null || raster.width() < 8 || raster.height() < 8
                    || raster.pixels().length != raster.width() * raster.height()) {
                throw new IOException("A frame needed to refine the camera path could not be read.");
            }
            width = raster.width();
            height = raster.height();
            values = new int[raster.pixels().length];
            for (int i = 0; i < values.length; i++) {
                int color = raster.pixels()[i];
                values[i] = (77 * ((color >>> 16) & 255) + 150 * ((color >>> 8) & 255)
                        + 29 * (color & 255)) >> 8;
            }
        }

        double sample(double x, double y) {
            int col = Math.min((int) x, width - 2);
            int row = Math.min((int) y, height - 2);
            int top = row * width + col;
            int bottom = top + width;
            double bottomWeight = y - row;
            double rightWeight = x - col;
            return ((1 - rightWeight) * values[top] + rightWeight * values[top + 1]) * (1 - bottomWeight)
                    + ((1 - rightWeight) * values[bottom] + rightWeight * values[bottom + 1]) * bottomWeight;
        }

        int[] corner(int minX, int maxX, int minY, int maxY) {
            int[] point = null;
            double best = 400;
            for (int y = minY; y < maxY; y += 2) {
                for (int x = minX; x < maxX; x += 2) {
                    int xx = 0;
                    int yy = 0;
                    int xy = 0;
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dx = -1; dx <= 1; dx++) {
                            int index = (y + dy) * width + x + dx;
                            int horizontal = values[index + 1] - values[index - 1];
                            int vertical = values[index + width] - values[index - width];
                            xx += horizontal * horizontal;
                            yy += vertical * vertical;
                            xy += horizontal * vertical;
                        }
                    }
                    double score = (xx * (double) yy - xy * (double) xy) / Math.max(1, xx + yy);
                    if (score > best) {
                        best = score;
                        if (point == null) {
                            point = new int[2];
                        }
                        point[0] = x;
                        point[1] = y;
                    }
                }
            }
            return point;
        }

        Match track(int x, int y, GrayImage other, double expectedX, double expectedY,
                    double parallaxX, double parallaxY, double inverseDepthBaseline) {
            double length = Math.hypot(parallaxX, parallaxY);
            if (length < 1e-6) return null;
            return track(x, y, other, expectedX, expectedY, SEARCH, parallaxX / length, parallaxY / length, 0,
                    Math.min(SEARCH, length * inverseDepthBaseline));
        }

        Match trackNear(int x, int y, GrayImage other, double expectedX, double expectedY, int search) {
            return track(x, y, other, expectedX, expectedY, search, 0, 0, .012, 0);
        }

        private Match track(int x, int y, GrayImage other, double expectedX, double expectedY,
                            int search, double axisX, double axisY, double proximityWeight, double searchOffset) {
            int startX = (int) Math.round(expectedX + axisX * searchOffset) - search;
            int startY = (int) Math.round(expectedY + axisY * searchOffset) - search;
            int size = search * 2 + 1;
            if (startX < PATCH || startY < PATCH || startX + size + PATCH > other.width
                    || startY + size + PATCH > other.height) {
                return null;
            }
            int sum = 0;
            int squares = 0;
            int[] kernel = new int[PATCH_PIXELS];
            int p = 0;
            for (int dy = -PATCH; dy <= PATCH; dy++) {
                for (int dx = -PATCH; dx <= PATCH; dx++) {
                    int value = values[(y + dy) * width + x + dx];
                    sum += value;
                    squares += value * value;
                    kernel[p++] = value;
                }
            }
            double variance = squares * PATCH_PIXELS - sum * (double) sum;
            if (variance < 4000) {
                return null;
            }
            double[] scores = new double[size * size];
            double[] ranked = new double[scores.length];
            int best = 0;
            for (int dy = 0; dy < size; dy++) {
                for (int dx = 0; dx < size; dx++) {
                    int found = 0;
                    int foundSquares = 0;
                    int product = 0;
                    p = 0;
                    for (int py = -PATCH; py <= PATCH; py++) {
                        int source = (startY + dy + py) * other.width + startX + dx - PATCH;
                        for (int px = 0; px <= PATCH * 2; px++) {
                            int value = other.values[source + px];
                            found += value;
                            foundSquares += value * value;
                            product += value * kernel[p++];
                        }
                    }
                    double divisor = variance * (foundSquares * PATCH_PIXELS - found * (double) found);
                    int at = dy * size + dx;
                    scores[at] = divisor > 0
                            ? (product * PATCH_PIXELS - sum * (double) found) / Math.sqrt(divisor) : -1;
                    double moveX = startX + dx - expectedX;
                    double moveY = startY + dy - expectedY;
                    double along = moveX * axisX + moveY * axisY;
                    double across = (moveY * axisX - moveX * axisY) / (Math.abs(along) + 4);
                    // Favor the parallax direction of the sweep when a small patch
                    // also resembles distant texture. The fit can still tilt the
                    // recovered path away from the approximate tangent.
                    ranked[at] = scores[at] - .23 * across * across - .018 * Math.max(0, -along)
                            - proximityWeight * (moveX * moveX + moveY * moveY);
                    if (ranked[at] > ranked[best]) {
                        best = at;
                    }
                }
            }
            int bx = best % size;
            int by = best / size;
            if (scores[best] < .86 || bx == 0 || by == 0 || bx == size - 1 || by == size - 1) {
                return null;
            }
            for (int i = 0; i < scores.length; i++) {
                if ((Math.abs(i % size - bx) > 2 || Math.abs(i / size - by) > 2)
                        && ranked[i] > ranked[best] - .022) {
                    return null;
                }
            }
            double fx = peak(scores[best - 1], scores[best], scores[best + 1]);
            double fy = peak(scores[best - size], scores[best], scores[best + size]);
            return refine(x, y, other, startX + bx + fx, startY + by + fy);
        }

        Match refine(float x, float y, GrayImage other, double seedX, double seedY) {
            return pyramid().refine(x, y, other.pyramid(), seedX, seedY);
        }

        private TrackingPyramid pyramid() {
            if (pyramid == null) pyramid = new TrackingPyramid(width, height, values);
            return pyramid;
        }

        private static double peak(double previous, double middle, double next) {
            double curvature = previous - 2 * middle + next;
            return curvature < -1e-6 ? (previous - next) / (2 * curvature) : 0;
        }
    }
}
