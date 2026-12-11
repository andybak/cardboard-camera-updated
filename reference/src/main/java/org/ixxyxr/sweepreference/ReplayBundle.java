package org.ixxyxr.sweepreference;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

record ReplayBundle(Path directory, Path video, Path motion, Path settings) {
    private static final String VIDEO = "capture.mp4";
    private static final String AUDIO = "sound.m4a";
    private static final String MOTION = "legacy-poses.tsv";
    private static final String SETTINGS = "legacy-camera.properties";

    record Camera(float focalLength35mm, int sensorOrientation, int deviceRotation, boolean lockedExposure) {}

    static ReplayBundle extract(InputStream archive, Path directory) throws IOException {
        Set<String> extracted = new HashSet<>();
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(archive))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String path = entry.getName();
                String name = path.substring(path.lastIndexOf('/') + 1);
                if (!entry.isDirectory() && inputName(name)) {
                    if (!extracted.add(name)) {
                        throw new IOException("Capture bundle has more than one " + name + ".");
                    }
                    try (OutputStream output = Files.newOutputStream(directory.resolve(name))) {
                        copy(zip, output);
                    }
                }
                zip.closeEntry();
            }
        }
        if (!extracted.contains(VIDEO)) {
            throw new IOException("The capture bundle is missing capture.mp4.");
        }
        if (!extracted.contains("bundled_model_data") && !extracted.contains("model_data")
                && !(extracted.contains(MOTION) && extracted.contains(SETTINGS))) {
            throw new IOException("The capture bundle is missing a camera model or matching pose and camera files.");
        }
        return new ReplayBundle(directory, directory.resolve(VIDEO), directory.resolve(MOTION),
                directory.resolve(SETTINGS));
    }

    private static boolean inputName(String name) {
        return switch (name) {
            case VIDEO, AUDIO, MOTION, SETTINGS, "meta_data", "model_data", "bundled_model_data",
                    "feature_intensities" -> true;
            default -> false;
        };
    }

    Camera camera() throws IOException {
        Properties fields = new Properties();
        try (BufferedReader reader = Files.newBufferedReader(settings)) {
            fields.load(reader);
        }
        try {
            float focal = Float.parseFloat(fields.getProperty("focalLength35mm", ""));
            int orientation = Integer.parseInt(fields.getProperty("sensorOrientationDegrees", ""));
            int rotation = Integer.parseInt(fields.getProperty("deviceRotation", "0"));
            if (!(focal > 0 && focal < 200) || orientation < 0 || orientation >= 360
                    || orientation % 90 != 0 || rotation < 0 || rotation > 3) {
                throw new NumberFormatException("camera value out of range");
            }
            return new Camera(focal, orientation, rotation,
                    Boolean.parseBoolean(fields.getProperty("lockedExposure", "false")));
        } catch (NumberFormatException error) {
            throw new IOException("Invalid camera settings in " + SETTINGS + ".", error);
        }
    }

    static void parsePose(String row, float[] position, float[] rotation) throws IOException {
        if (row == null) {
            throw new IOException("The video contains more frames than the pose file.");
        }
        String[] fields = row.trim().split("\\s+");
        if (fields.length != position.length + rotation.length) {
            throw new IOException("Each pose row must contain 3 position values and 9 rotation values.");
        }
        try {
            for (int i = 0; i < fields.length; i++) {
                float value = Float.parseFloat(fields[i]);
                if (!Float.isFinite(value)) {
                    throw new NumberFormatException("non-finite pose");
                }
                if (i < position.length) {
                    position[i] = value;
                } else {
                    rotation[i - position.length] = value;
                }
            }
        } catch (NumberFormatException error) {
            throw new IOException("Invalid number in a capture pose.", error);
        }
    }

    static void copy(InputStream input, OutputStream output) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        for (int size; (size = input.read(buffer)) != -1;) {
            output.write(buffer, 0, size);
        }
    }
}
