package org.ixxyxr.sweepcamera;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntFunction;

/** Reads the modern poses and calibration from a recorded sweep. */
record ReplayPoses(SweepStitcher.Calibration camera, boolean exposureLocked, List<SweepStitcher.Frame> frames) {
    // Prepared recordings made from JPEGs round their original timestamps to video milliseconds.
    private static final long VIDEO_ROUNDING_NANOS = 500_000;

    static ReplayPoses read(Path metadata, IntFunction<Path> imagePath) throws IOException {
        try (var reader = Files.newBufferedReader(metadata)) {
            String header = reader.readLine();
            if (header == null) throw new IOException("modern-poses.tsv has no camera calibration.");
            String[] columns = header.trim().split("\\s+");
            if (columns.length != 7 || !(columns[6].equals("true") || columns[6].equals("false"))) {
                throw new IOException("Expected width, height, fx, fy, cx, cy and exposure lock in modern-poses.tsv.");
            }
            double[] value = numbers(columns, 6);
            if (value[0] != (int) value[0] || value[1] != (int) value[1]
                    || value[0] < 2 || value[1] < 2 || value[2] <= 0 || value[3] <= 0) {
                throw new IOException("Invalid camera calibration in modern-poses.tsv.");
            }
            var camera = new SweepStitcher.Calibration((int) value[0], (int) value[1], value[2], value[3], value[4], value[5]);
            boolean exposureLocked = Boolean.parseBoolean(columns[6]);
            var frames = new ArrayList<SweepStitcher.Frame>();
            for (String row; (row = reader.readLine()) != null;) {
                columns = row.trim().split("\\s+");
                if (columns.length != 10 && columns.length != 13) {
                    throw new IOException("Each pose must have yaw and the right, down and forward vectors, with an optional camera center.");
                }
                value = numbers(columns, columns.length);
                Path image = imagePath.apply(frames.size() + 1);
                var center = value.length == 13 ? vector(value, 10) : null;
                frames.add(new SweepStitcher.Frame(image, value[0], vector(value, 1), vector(value, 4), vector(value, 7), center));
            }
            return new ReplayPoses(camera, exposureLocked, frames);
        }
    }

    static void checkTiming(Path metadata, List<Long> videoTimes) throws IOException {
        if (!Files.isRegularFile(metadata)) return;
        try (var reader = Files.newBufferedReader(metadata)) {
            long previous = -1;
            for (long videoTime : videoTimes) {
                String row = reader.readLine();
                if (row == null) throw new IOException("There are more video frames than recorded timestamps.");
                long originalTime = Long.parseLong(row.trim());
                if (originalTime <= previous || previous < 0 && originalTime != 0
                        || Math.abs(originalTime - videoTime) > VIDEO_ROUNDING_NANOS) {
                    throw new IOException("The video frames do not match the recorded timestamps.");
                }
                previous = originalTime;
            }
            if (reader.readLine() != null) throw new IOException("There are more recorded timestamps than video frames.");
        } catch (NumberFormatException error) {
            throw new IOException("Invalid number in frame-times-ns.tsv.", error);
        }
    }

    private static double[] numbers(String[] columns, int count) throws IOException {
        double[] values = new double[count];
        try {
            for (int i = 0; i < count; i++) {
                values[i] = Double.parseDouble(columns[i]);
                if (!Double.isFinite(values[i])) throw new NumberFormatException("non-finite value");
            }
        } catch (NumberFormatException error) {
            throw new IOException("Invalid number in modern-poses.tsv.", error);
        }
        return values;
    }

    private static SweepStitcher.Vector vector(double[] values, int offset) {
        return new SweepStitcher.Vector(values[offset], values[offset + 1], values[offset + 2]);
    }
}
