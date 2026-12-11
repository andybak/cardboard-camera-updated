package org.ixxyxr.sweepcamera;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Stores the input frames and poses used to stitch a sweep. */
final class CaptureArchive {
    private CaptureArchive() {}

    static void write(OutputStream output, List<SweepStitcher.Frame> frames, List<Long> frameTimesNanos,
                      SweepStitcher.Calibration camera, boolean lockedExposure, Path audio) throws IOException {
        write(output, frames, frameTimesNanos, camera, lockedExposure, audio, null);
    }

    static void write(OutputStream output, List<SweepStitcher.Frame> frames, List<Long> frameTimesNanos,
                      SweepStitcher.Calibration camera, boolean lockedExposure, Path audio, Path video) throws IOException {
        if (frames.isEmpty() || frames.size() != frameTimesNanos.size()) {
            throw new IOException("The sweep timing does not match its frames.");
        }
        var modern = new StringBuilder();
        var legacy = new StringBuilder();
        var times = new StringBuilder();
        row(modern, camera.width(), camera.height(), camera.fx(), camera.fy(), camera.cx(), camera.cy(), lockedExposure);
        long start = frameTimesNanos.get(0);
        long previous = -1;
        for (int i = 0; i < frames.size(); i++) {
            var frame = frames.get(i);
            var right = frame.right();
            var down = frame.down();
            var forward = frame.forward();
            var center = frame.cameraCenter();
            if (center == null) {
                row(modern, frame.yaw(), right.x(), right.y(), right.z(), down.x(), down.y(), down.z(),
                        forward.x(), forward.y(), forward.z());
            } else {
                row(modern, frame.yaw(), right.x(), right.y(), right.z(), down.x(), down.y(), down.z(),
                        forward.x(), forward.y(), forward.z(), center.x(), center.y(), center.z());
            }
            // Original poses are the column-major world-to-camera matrix after
            // rotating the world axes -90° about X. The camera axes already
            // include the mount angle, so the exported virtual sensor is at 0°.
            row(legacy, 0, 0, 0, right.x(), down.x(), forward.x(),
                    -right.z(), -down.z(), -forward.z(), right.y(), down.y(), forward.y());
            long elapsed = frameTimesNanos.get(i) - start;
            if (elapsed <= previous) {
                throw new IOException("The sweep's frame times are out of order.");
            }
            row(times, elapsed);
            previous = elapsed;
        }
        String settings = "focalLength35mm=" + (36 * camera.fx() / camera.width())
                + "\nsensorOrientationDegrees=0\nlockedExposure=" + lockedExposure + "\n";

        try (var zip = new ZipOutputStream(new BufferedOutputStream(output))) {
            writeText(zip, "modern-poses.tsv", modern.toString());
            writeText(zip, "legacy-poses.tsv", legacy.toString());
            writeText(zip, "legacy-camera.properties", settings);
            writeText(zip, "frame-times-ns.tsv", times.toString());
            zip.setLevel(Deflater.NO_COMPRESSION);
            if (video == null) {
                for (int i = 0; i < frames.size(); i++) {
                    String name = String.format(Locale.ROOT, "frame-%06d.jpg", i + 1);
                    writeFile(zip, name, frames.get(i).image());
                }
            } else {
                writeFile(zip, "capture.mp4", video);
            }
            if (audio != null) {
                writeFile(zip, "sound.m4a", audio);
            }
        }
    }

    private static void row(StringBuilder table, Object... values) {
        table.append(values[0]);
        for (int i = 1; i < values.length; i++) {
            table.append('\t').append(values[i]);
        }
        table.append('\n');
    }

    private static void writeText(ZipOutputStream zip, String name, String data) throws IOException {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(data.getBytes(StandardCharsets.US_ASCII));
        zip.closeEntry();
    }

    private static void writeFile(ZipOutputStream zip, String name, Path source) throws IOException {
        ZipEntry entry = new ZipEntry(name);
        entry.setLastModifiedTime(Files.getLastModifiedTime(source));
        zip.putNextEntry(entry);
        Files.copy(source, zip);
        zip.closeEntry();
    }
}
