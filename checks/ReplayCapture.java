package org.ixxyxr.sweepcamera;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.zip.ZipFile;

import javax.imageio.ImageIO;

public final class ReplayCapture {
    private static final IntConsumer IGNORE_PROGRESS = value -> {};

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length < 2 || args.length > 3 || (args.length == 3 && !args[2].equals("--gles"))) {
            throw new IllegalArgumentException("Expected input ZIP, output photo and optional --gles");
        }
        Path output = Path.of(args[1]).toAbsolutePath();
        Path scratch = Files.createTempDirectory("sweep-replay-");
        try {
            replay(Path.of(args[0]), output, scratch, args.length == 3);
        } finally {
            try (var files = Files.newDirectoryStream(scratch)) {
                for (Path file : files) {
                    Files.deleteIfExists(file);
                }
            }
            Files.deleteIfExists(scratch);
        }
    }

    private static void replay(Path bundle, Path output, Path scratch, boolean gles) throws IOException, InterruptedException {
        Path video = scratch.resolve("capture.mp4");
        Path poses = scratch.resolve("modern-poses.tsv");
        Path audio = scratch.resolve("sound.m4a");
        try (ZipFile zip = new ZipFile(bundle.toFile())) {
            extract(zip, video);
            extract(zip, poses);
            if (zip.getEntry("sound.m4a") != null) extract(zip, audio);
        }
        audio = extractAudio(video, audio);
        run("ffmpeg", "-v", "error", "-noautorotate", "-i", video.toString(), "-map", "0:v:0",
                "-fps_mode", "passthrough", "-threads", "1", scratch.resolve("frame-%06d.png").toString());

        var recording = ReplayPoses.read(poses, index -> framePath(scratch, index));
        var frames = recording.frames();
        for (var frame : frames) {
            if (!Files.isRegularFile(frame.image())) {
                throw new IOException("There are more pose rows than video frames.");
            }
        }
        if (Files.exists(framePath(scratch, frames.size() + 1))) {
            throw new IOException("There are more video frames than pose rows.");
        }

        var camera = recording.camera();
        SweepStitcher.FrameReader fullFrames = path -> decode(path, 1, camera);
        var stitcher = SweepPipeline.prepare(frames, camera, SweepStitcher.LEGACY_MAX_PANORAMA_WIDTH,
                path -> decode(path, 4, camera), IGNORE_PROGRESS);
        double[] gains = recording.exposureLocked() ? null
                : stitcher.alignExposure(path -> decode(path, 8, camera), IGNORE_PROGRESS);
        Path left = scratch.resolve("left.jpg");
        Path right = scratch.resolve("right.jpg");
        PanoramaStorage pixels = new PanoramaStorage(scratch, stitcher.crop());
        render(stitcher, false, fullFrames, gains, pixels, left, gles);
        render(stitcher, true, fullFrames, gains, pixels, right, gles);
        try (var file = Files.newOutputStream(output)) {
            VrPhotoWriter.write(file, left, right, audio, stitcher.crop(), scratch);
        }
        System.out.printf("Rendered %,d frames with %s to %d × %d stereo JPEG: %s%n", frames.size(),
                gles ? "OpenGL ES" : "CPU", stitcher.crop().width(), stitcher.crop().height(), output);
    }

    private static void render(SweepStitcher stitcher, boolean right, SweepStitcher.FrameReader frames,
                               double[] gains, PanoramaStorage pixels, Path output, boolean gles) throws IOException {
        if (gles) {
            if (!stitcher.renderGles(right, frames, gains, pixels, IGNORE_PROGRESS)) {
                throw new IOException("The OpenGL ES host renderer could not render this sweep.");
            }
        } else {
            stitcher.render(right, frames, gains, pixels, IGNORE_PROGRESS);
        }
        LegacyJpeg.write(pixels.pixels(), stitcher.crop().width(), stitcher.crop().height(), output);
    }

    private static void extract(ZipFile zip, Path destination) throws IOException {
        String name = destination.getFileName().toString();
        var entry = zip.getEntry(name);
        if (entry == null || entry.isDirectory()) {
            throw new IOException("The capture bundle is missing " + name + ".");
        }
        try (var input = zip.getInputStream(entry)) {
            Files.copy(input, destination);
        }
    }

    private static Path framePath(Path directory, int index) {
        return directory.resolve(String.format(Locale.ROOT, "frame-%06d.png", index));
    }

    private static SweepStitcher.Raster decode(Path path, int stride, SweepStitcher.Calibration camera) throws IOException {
        var reader = ImageIO.getImageReadersByFormatName("png").next();
        try (var input = ImageIO.createImageInputStream(path.toFile())) {
            reader.setInput(input);
            if (reader.getWidth(0) != camera.width() || reader.getHeight(0) != camera.height()) {
                throw new IOException("The video dimensions do not match the calibration.");
            }
            var parameters = reader.getDefaultReadParam();
            parameters.setSourceSubsampling(stride, stride, 0, 0);
            BufferedImage image = reader.read(0, parameters);
            int width = image.getWidth();
            int height = image.getHeight();
            return new SweepStitcher.Raster(width, height, image.getRGB(0, 0, width, height, null, 0, width));
        } finally {
            reader.dispose();
        }
    }

    private static Path extractAudio(Path video, Path audio) throws IOException, InterruptedException {
        boolean separate = Files.isRegularFile(audio);
        var probe = new ProcessBuilder("ffprobe", "-v", "error", "-select_streams", "a:0", "-show_entries",
                "stream=codec_name", "-of", "csv=p=0", (separate ? audio : video).toString())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String codec;
        try (var result = probe.getInputStream()) {
            codec = new String(result.readAllBytes(), StandardCharsets.US_ASCII).trim();
        }
        if (probe.waitFor() != 0) {
            throw new IOException("Could not read the recording's audio track.");
        }
        if (codec.isEmpty() && !separate) {
            return null;
        }
        if (!codec.equals("aac")) {
            throw new IOException("The recording's audio must be AAC.");
        }
        if (!separate) {
            run("ffmpeg", "-v", "error", "-i", video.toString(), "-map", "0:a:0", "-c", "copy", audio.toString());
        }
        return audio;
    }

    private static void run(String... arguments) throws IOException, InterruptedException {
        if (new ProcessBuilder(arguments).inheritIO().start().waitFor() != 0) {
            throw new IOException(arguments[0] + " could not read capture.mp4.");
        }
    }
}
