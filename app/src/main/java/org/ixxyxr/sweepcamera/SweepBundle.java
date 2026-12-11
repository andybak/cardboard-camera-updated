package org.ixxyxr.sweepcamera;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.ixxyxr.sweepcamera.SweepStitcher.Rotation;
import org.ixxyxr.sweepcamera.SweepStitcher.Vector;

/** Refines camera centers by sharing one triangulated point across each feature track. */
final class SweepBundle {
    private static final int MIN_VIEWS = 3;
    private static final double MIN_DEPTH = .25;
    private static final double MAX_DEPTH = 30;
    private static final double HUBER_ANGLE = .004;
    private static final double MAX_ERROR_ANGLE = .03;
    private static final double CENTER_PRIOR = .04;
    private static final double FOCAL_PRIOR_SCALE = 20;
    private static final double MAX_LOG_FOCAL_SHIFT = Math.log(1.25);
    private static final double ROTATION_PRIOR = .25;
    private static final double RELATIVE_ROTATION_PRIOR_SCALE = 10;
    private static final double MAX_ORIENTATION_SHIFT = Math.toRadians(3);
    private static final Vector ZERO = new Vector(0, 0, 0);

    record Sighting(int view, Vector right, Vector down, Vector forward, double u, double v) {
        static Sighting of(int view, SweepStitcher.Frame pose, Vector ray) {
            double depth = pose.forward().dot(ray);
            return new Sighting(view, pose.right(), pose.down(), pose.forward(),
                    pose.right().dot(ray) / depth, pose.down().dot(ray) / depth);
        }

        Sighting rotate(Rotation rotation) {
            return new Sighting(view, rotation.apply(right), rotation.apply(down), rotation.apply(forward), u, v);
        }
    }

    record Solution(Vector[] centers, double focalScale) {}
    private record Projection(Vector horizontal, Vector vertical, double u, double v) {}
    private record Constraint(int view, double[] matrix, Vector focalCoupling, double focalWeight) {}
    private record RotationConstraint(int view, double[] coupling, double[] hessian) {}

    private SweepBundle() {}

    static Solution refine(Vector[] initial, Map<Integer, List<Sighting>> features, double pixelFocal) {
        Vector[] centers = initial;
        double logFocal = 0;
        int focalIndex = initial.length * 3;
        for (int pass = 0; pass < 4; pass++) {
            boolean fitFocal = pass < 3;
            double focal = Math.exp(logFocal);
            int size = focalIndex + (fitFocal ? 1 : 0);
            double[][] normal = new double[size][size];
            double[] rhs = new double[normal.length];
            int[] support = new int[initial.length];
            int trackCount = 0;
            for (var track : features.values()) {
                if (track.size() >= MIN_VIEWS && addTrack(track, initial, centers, focal, fitFocal, normal, rhs, support)) {
                    trackCount++;
                }
            }
            if (Arrays.stream(support).filter(count -> count >= 4).count() * 2 < initial.length) break;
            for (int i = 0; i < focalIndex; i++) normal[i][i] += CENTER_PRIOR;
            if (fitFocal) {
                // Convert the original model's pixel-space focal prior to normalized image coordinates.
                double prior = FOCAL_PRIOR_SCALE / pixelFocal;
                double weight = prior * prior * trackCount;
                normal[focalIndex][focalIndex] += weight;
                rhs[focalIndex] -= weight * logFocal;
            }

            double[] correction = SweepTrajectory.solveSymmetric(normal, rhs);
            double nextLogFocal = fitFocal ? logFocal + correction[focalIndex] : logFocal;
            if (!Double.isFinite(nextLogFocal) || Math.abs(nextLogFocal) > MAX_LOG_FOCAL_SHIFT) break;
            var refined = new Vector[initial.length];
            for (int i = 0; i < refined.length; i++) {
                int at = i * 3;
                var shift = new Vector(correction[at], correction[at + 1], correction[at + 2]);
                if (!Double.isFinite(shift.length()) || shift.length() > .18) {
                    return new Solution(centers, focal);
                }
                refined[i] = initial[i].plus(shift);
            }
            centers = refined;
            logFocal = nextLogFocal;
        }
        return new Solution(centers, Math.exp(logFocal));
    }

    static Vector[] refineRotations(Vector[] centers, Map<Integer, List<Sighting>> features, double focal,
                                    double pixelFocal) {
        Vector[] offsets = new Vector[centers.length];
        Arrays.fill(offsets, ZERO);
        double neighboringWeight = 2 * Math.pow(RELATIVE_ROTATION_PRIOR_SCALE / pixelFocal, 2);
        for (int pass = 0; pass < 4; pass++) {
            int size = centers.length * 3;
            double[][] normal = new double[size][size];
            double[] rhs = new double[size];
            int[] support = new int[centers.length];
            Rotation[] rotations = new Rotation[centers.length];
            for (int i = 0; i < centers.length; i++) rotations[i] = Rotation.of(offsets[i], 1);
            for (var track : features.values()) {
                if (track.size() >= MIN_VIEWS) addRotationTrack(track, centers, rotations, focal, normal, rhs, support);
            }
            if (Arrays.stream(support).filter(count -> count >= 4).count() * 2 < centers.length) break;
            regularizeRotations(offsets, neighboringWeight, normal, rhs);
            double[] steps = SweepTrajectory.solveSymmetric(normal, rhs);
            var next = new Vector[centers.length];
            double largestStep = 0;
            for (int i = 0; i < next.length; i++) {
                int at = i * 3;
                var step = new Vector(steps[at], steps[at + 1], steps[at + 2]);
                largestStep = Math.max(largestStep, step.length());
                next[i] = offsets[i].plus(step);
                double angle = next[i].length();
                if (!Double.isFinite(angle) || angle > MAX_ORIENTATION_SHIFT) return offsets;
            }
            offsets = next;
            if (largestStep < 1e-5) break;
        }
        return offsets;
    }

    private static void regularizeRotations(Vector[] offsets, double neighboringWeight, double[][] normal,
                                           double[] rhs) {
        for (int i = 0; i < offsets.length; i++) {
            int row = i * 3;
            for (int j = 0; j < 3; j++) normal[row + j][row + j] += ROTATION_PRIOR;
            add(rhs, row, offsets[i].scaled(-ROTATION_PRIOR));
            if (i == 0) continue;
            int previous = row - 3;
            for (int j = 0; j < 3; j++) {
                normal[row + j][row + j] += neighboringWeight;
                normal[previous + j][previous + j] += neighboringWeight;
                normal[row + j][previous + j] -= neighboringWeight;
            }
            Vector change = offsets[i].minus(offsets[i - 1]).scaled(neighboringWeight);
            add(rhs, row, change.scaled(-1));
            add(rhs, previous, change);
        }
    }

    private static void addRotationTrack(List<Sighting> track, Vector[] centers, Rotation[] rotations, double focal,
                                         double[][] normal, double[] rhs, int[] support) {
        var oriented = new ArrayList<Sighting>(track.size());
        for (Sighting sighting : track) oriented.add(sighting.rotate(rotations[sighting.view()]));
        Vector point = triangulate(oriented, centers, focal);
        if (point == null) return;

        var constraints = new ArrayList<RotationConstraint>(track.size());
        double[] sum = new double[9];
        Vector pointRhs = ZERO;
        for (Sighting sighting : oriented) {
            int view = sighting.view();
            Vector delta = point.minus(centers[view]);
            Projection projection = project(sighting, focal);
            double depth = delta.dot(sighting.forward());
            double weight = reprojectionWeight(projection, delta, depth);
            if (weight == 0) continue;
            Vector horizontal = projection.horizontal();
            Vector vertical = projection.vertical();
            // d[(Exp(step) * axis) · delta]/d(step) = axis × delta.
            Vector jx = horizontal.cross(delta);
            Vector jy = vertical.cross(delta);
            double[] matrix = projectionMatrix(projection, weight);
            accumulate(sum, matrix);
            pointRhs = pointRhs.plus(apply(matrix, centers[view]));
            constraints.add(new RotationConstraint(view, outerSum(horizontal, jx, vertical, jy, weight),
                    outerSum(jx, jx, jy, jy, weight)));
        }
        if (constraints.size() < MIN_VIEWS) return;
        double[] inverse = invert(sum);
        if (inverse == null) return;
        point = apply(inverse, pointRhs);
        for (int i = 0; i < constraints.size(); i++) {
            RotationConstraint a = constraints.get(i);
            support[a.view()]++;
            int row = a.view() * 3;
            double[] transpose = transpose(a.coupling());
            add(rhs, row, apply(transpose, centers[a.view()].minus(point)));
            double[] left = multiply(transpose, inverse);
            for (int j = 0; j <= i; j++) {
                RotationConstraint b = constraints.get(j);
                accumulateBlock(normal, row, b.view() * 3, i == j ? a.hessian() : null, multiply(left, b.coupling()));
            }
        }
    }

    private static Vector triangulate(List<Sighting> track, Vector[] centers, double focal) {
        double[] sum = new double[9];
        Vector rhs = ZERO;
        for (Sighting sighting : track) {
            double[] matrix = projectionMatrix(project(sighting, focal), 1);
            accumulate(sum, matrix);
            rhs = rhs.plus(apply(matrix, centers[sighting.view()]));
        }
        double[] inverse = invert(sum);
        return inverse == null ? null : apply(inverse, rhs);
    }

    private static double reprojectionWeight(Projection projection, Vector delta, double depth) {
        if (depth < MIN_DEPTH || depth > MAX_DEPTH) return 0;
        double error = Math.hypot(projection.horizontal().dot(delta), projection.vertical().dot(delta)) / depth;
        return error > MAX_ERROR_ANGLE ? 0 : HUBER_ANGLE / Math.max(HUBER_ANGLE, error) / (depth * depth);
    }

    private static boolean addTrack(List<Sighting> track, Vector[] initial, Vector[] centers, double focal,
                                    boolean fitFocal, double[][] normal, double[] rhs, int[] support) {
        Vector point = triangulate(track, centers, focal);
        if (point == null) return false;
        double[] sum = new double[9];
        Vector pointRhs = ZERO;
        List<Constraint> constraints = new ArrayList<>(track.size());
        for (Sighting sighting : track) {
            int view = sighting.view();
            Vector delta = point.minus(centers[view]);
            double depth = delta.dot(sighting.forward());
            Projection projection = project(sighting, focal);
            double weight = reprojectionWeight(projection, delta, depth);
            if (weight == 0) continue;
            double[] matrix = projectionMatrix(projection, weight);
            accumulate(sum, matrix);
            pointRhs = pointRhs.plus(apply(matrix, initial[view]));
            Vector coupling = ZERO;
            double focalWeight = 0;
            if (fitFocal) {
                // The residual uses u/f and v/f. Differentiate with respect to log(f).
                double fx = projection.u() * depth;
                double fy = projection.v() * depth;
                coupling = projection.horizontal().scaled(weight * fx).plus(projection.vertical().scaled(weight * fy));
                focalWeight = weight * (fx * fx + fy * fy);
            }
            constraints.add(new Constraint(view, matrix, coupling, focalWeight));
        }
        if (constraints.size() < MIN_VIEWS) return false;
        double[] inverse = invert(sum);
        if (inverse == null) return false;

        // Eliminate the shared point from the least-squares equations.
        Vector eliminatedPoint = apply(inverse, pointRhs);
        Vector focalGradient = ZERO;
        double focalWeight = 0;
        int focalIndex = initial.length * 3;
        if (fitFocal) {
            Vector sumCoupling = ZERO;
            for (Constraint constraint : constraints) {
                sumCoupling = sumCoupling.plus(constraint.focalCoupling());
                focalWeight += constraint.focalWeight();
            }
            focalGradient = apply(inverse, sumCoupling);
            normal[focalIndex][focalIndex] += Math.max(0, focalWeight - sumCoupling.dot(focalGradient));
        }
        for (int i = 0; i < constraints.size(); i++) {
            Constraint a = constraints.get(i);
            support[a.view()]++;
            int row = a.view() * 3;
            double[] matrix = a.matrix();
            Vector delta = eliminatedPoint.minus(initial[a.view()]);
            add(rhs, row, apply(matrix, delta));
            if (fitFocal) {
                Vector coupling = apply(matrix, focalGradient).minus(a.focalCoupling());
                add(normal[focalIndex], row, coupling);
                rhs[focalIndex] -= a.focalCoupling().dot(delta);
            }

            double[] left = multiply(matrix, inverse);
            for (int j = 0; j <= i; j++) {
                Constraint b = constraints.get(j);
                accumulateBlock(normal, row, b.view() * 3, i == j ? matrix : null, multiply(left, b.matrix()));
            }
        }
        return true;
    }

    private static Projection project(Sighting sighting, double focal) {
        double u = sighting.u() / focal;
        double v = sighting.v() / focal;
        return new Projection(sighting.right().minus(sighting.forward().scaled(u)),
                sighting.down().minus(sighting.forward().scaled(v)), u, v);
    }

    private static double[] projectionMatrix(Projection projection, double weight) {
        Vector a = projection.horizontal(), b = projection.vertical();
        double xx = a.x() * a.x() + b.x() * b.x();
        double yy = a.y() * a.y() + b.y() * b.y();
        double zz = a.z() * a.z() + b.z() * b.z();
        double xy = a.x() * a.y() + b.x() * b.y();
        double xz = a.x() * a.z() + b.x() * b.z();
        double yz = a.y() * a.z() + b.y() * b.z();
        return new double[]{
                weight * xx, weight * xy, weight * xz,
                weight * xy, weight * yy, weight * yz,
                weight * xz, weight * yz, weight * zz
        };
    }

    private static double[] outerSum(Vector a, Vector b, Vector c, Vector d, double weight) {
        return new double[]{
                weight * (a.x() * b.x() + c.x() * d.x()), weight * (a.x() * b.y() + c.x() * d.y()),
                weight * (a.x() * b.z() + c.x() * d.z()), weight * (a.y() * b.x() + c.y() * d.x()),
                weight * (a.y() * b.y() + c.y() * d.y()), weight * (a.y() * b.z() + c.y() * d.z()),
                weight * (a.z() * b.x() + c.z() * d.x()), weight * (a.z() * b.y() + c.z() * d.y()),
                weight * (a.z() * b.z() + c.z() * d.z())
        };
    }

    private static double[] transpose(double[] a) {
        return new double[]{a[0], a[3], a[6], a[1], a[4], a[7], a[2], a[5], a[8]};
    }

    private static void add(double[] values, int at, Vector value) {
        values[at] += value.x();
        values[at + 1] += value.y();
        values[at + 2] += value.z();
    }

    private static void accumulateBlock(double[][] normal, int row, int col, double[] diagonal, double[] removed) {
        for (int y = 0; y < 3; y++) {
            for (int x = 0; x < 3 && col + x <= row + y; x++) {
                int k = y * 3 + x;
                normal[row + y][col + x] += (diagonal == null ? 0 : diagonal[k]) - removed[k];
            }
        }
    }

    private static void accumulate(double[] target, double[] matrix) {
        for (int i = 0; i < matrix.length; i++) target[i] += matrix[i];
    }

    private static Vector apply(double[] matrix, Vector v) {
        return new Vector(matrix[0] * v.x() + matrix[1] * v.y() + matrix[2] * v.z(),
                matrix[3] * v.x() + matrix[4] * v.y() + matrix[5] * v.z(),
                matrix[6] * v.x() + matrix[7] * v.y() + matrix[8] * v.z());
    }

    private static double[] multiply(double[] a, double[] b) {
        double[] product = new double[9];
        for (int row = 0; row < 9; row += 3) {
            for (int col = 0; col < 3; col++) {
                product[row + col] = a[row] * b[col] + a[row + 1] * b[col + 3] + a[row + 2] * b[col + 6];
            }
        }
        return product;
    }

    private static double[] invert(double[] matrix) {
        double a = matrix[0], b = matrix[1], c = matrix[2], d = matrix[4], e = matrix[5], f = matrix[8];
        double xx = d * f - e * e;
        double xy = c * e - b * f;
        double xz = b * e - c * d;
        double yy = a * f - c * c;
        double yz = b * c - a * e;
        double zz = a * d - b * b;
        double determinant = a * xx + b * xy + c * xz;
        double trace = a + d + f;
        if (!(determinant > 1e-6 * trace * trace * trace)) return null;
        return new double[]{xx / determinant, xy / determinant, xz / determinant,
                xy / determinant, yy / determinant, yz / determinant,
                xz / determinant, yz / determinant, zz / determinant};
    }
}
