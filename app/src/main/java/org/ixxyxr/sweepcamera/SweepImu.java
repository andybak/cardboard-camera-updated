package org.ixxyxr.sweepcamera;

import org.ixxyxr.sweepcamera.PoseTimeline.Quaternion;
import org.ixxyxr.sweepcamera.SweepStitcher.Vector;

/** Fuses raw angular velocity and gravity in the camera's sensor coordinate system. */
final class SweepImu {
    private static final Vector UP = new Vector(0, 0, 1);
    private static final Vector ZERO = new Vector(0, 0, 0);
    private static final double JACOBIAN_STEP = 1e-7;
    private static final double GRAVITY_VARIANCE = .5625;
    private static final Quaternion IDENTITY = new Quaternion(1, 0, 0, 0);

    private Quaternion sensorFromWorld = IDENTITY;
    private Matrix covariance = Matrix.diagonal(25);
    private boolean aligned;
    private long lastGyro;
    private float filteredStep;
    private boolean hasFilteredStep;

    void gyro(float x, float y, float z, long time) {
        if (lastGyro != 0) {
            if (time <= lastGyro) return;
            float step = (time - lastGyro) * 1e-9f;
            if (step > .04f) {
                step = filteredStep;
            } else {
                filteredStep = hasFilteredStep ? .95f * filteredStep + (1f - .95f) * step : step;
                hasFilteredStep = true;
            }
            move(Quaternion.fromAxisAngle(new Vector(-step * x, -step * y, -step * z)));
            covariance.addDiagonal(step * step);
        }
        lastGyro = time;
    }

    void accelerometer(float x, float y, float z) {
        Vector acceleration = new Vector(x, y, z);
        double length = acceleration.length();
        if (!Double.isFinite(length) || length < 1e-8) return;
        Vector measured = acceleration.scaled(1 / length);
        if (!aligned) {
            sensorFromWorld = Quaternion.fromAxisAngle(between(UP, measured));
            aligned = true;
            return;
        }

        Vector predicted = sensorFromWorld.rotate(0, 0, 1);
        Vector innovation = between(predicted, measured);
        Matrix h = Matrix.columns(
                difference(innovation, predicted, measured, new Vector(JACOBIAN_STEP, 0, 0)),
                difference(innovation, predicted, measured, new Vector(0, JACOBIAN_STEP, 0)),
                difference(innovation, predicted, measured, new Vector(0, 0, JACOBIAN_STEP)));
        Matrix hTranspose = h.transpose();
        Matrix innovationCovariance = h.times(covariance.times(hTranspose));
        innovationCovariance.addDiagonal(GRAVITY_VARIANCE);
        Matrix gain = covariance.times(hTranspose.times(innovationCovariance.inverse()));
        Vector correction = gain.apply(innovation);
        covariance = Matrix.diagonal(1).minus(gain.times(h)).times(covariance);
        move(Quaternion.fromAxisAngle(correction));
    }

    Quaternion orientation() {
        return aligned ? sensorFromWorld.conjugate() : null;
    }

    private void move(Quaternion delta) {
        sensorFromWorld = delta.times(sensorFromWorld).normalized();
        Matrix rotation = Matrix.columns(delta.rotate(1, 0, 0), delta.rotate(0, 1, 0), delta.rotate(0, 0, 1));
        covariance = rotation.times(covariance.times(rotation.transpose()));
    }

    private static Vector difference(Vector innovation, Vector predicted, Vector measured, Vector delta) {
        Vector perturbed = SweepStitcher.Rotation.of(delta, 1).apply(predicted);
        return innovation.minus(between(perturbed, measured)).scaled(1 / JACOBIAN_STEP);
    }

    private static Vector between(Vector from, Vector to) {
        Vector axis = from.cross(to);
        double sine = axis.length();
        double cosine = from.dot(to);
        if (sine >= 1e-10) return axis.scaled(Math.atan2(sine, cosine) / sine);
        if (cosine >= 0) return ZERO;
        double x = Math.abs(from.x()), y = Math.abs(from.y()), z = Math.abs(from.z());
        Vector other = new Vector(0, 1, 0);
        if (x > y && x <= z) other = UP;
        else if (x <= y && y > z) other = new Vector(1, 0, 0);
        Vector orthogonal = from.cross(other);
        return orthogonal.scaled(Math.PI / orthogonal.length());
    }

    private record Matrix(double[] values) {
        static Matrix diagonal(double diagonal) {
            return new Matrix(new double[]{diagonal, 0, 0, 0, diagonal, 0, 0, 0, diagonal});
        }

        static Matrix columns(Vector a, Vector b, Vector c) {
            return new Matrix(new double[]{a.x(), b.x(), c.x(), a.y(), b.y(), c.y(), a.z(), b.z(), c.z()});
        }

        void addDiagonal(double value) {
            values[0] += value;
            values[4] += value;
            values[8] += value;
        }

        Matrix times(Matrix other) {
            double[] b = other.values;
            double[] result = new double[9];
            for (int row = 0; row < 9; row += 3) {
                for (int col = 0; col < 3; col++) {
                    result[row + col] = values[row] * b[col]
                            + values[row + 1] * b[col + 3] + values[row + 2] * b[col + 6];
                }
            }
            return new Matrix(result);
        }

        Matrix minus(Matrix other) {
            double[] result = new double[9];
            for (int i = 0; i < result.length; i++) result[i] = values[i] - other.values[i];
            return new Matrix(result);
        }

        Vector apply(Vector vector) {
            return new Vector(values[0] * vector.x() + values[1] * vector.y() + values[2] * vector.z(),
                    values[3] * vector.x() + values[4] * vector.y() + values[5] * vector.z(),
                    values[6] * vector.x() + values[7] * vector.y() + values[8] * vector.z());
        }

        Matrix transpose() {
            return new Matrix(new double[]{values[0], values[3], values[6], values[1], values[4], values[7],
                    values[2], values[5], values[8]});
        }

        Matrix inverse() {
            var a = new Vector(values[0], values[1], values[2]);
            var b = new Vector(values[3], values[4], values[5]);
            var c = new Vector(values[6], values[7], values[8]);
            Vector cofactors = b.cross(c);
            double determinant = a.dot(cofactors);
            if (determinant == 0) return diagonal(0);
            double scale = 1 / determinant;
            return columns(cofactors.scaled(scale), c.cross(a).scaled(scale), a.cross(b).scaled(scale));
        }
    }
}
