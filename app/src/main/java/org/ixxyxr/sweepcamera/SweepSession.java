package org.ixxyxr.sweepcamera;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.media.Image;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class SweepSession {
    static final class VideoRecordingUnavailable extends IOException {
        VideoRecordingUnavailable(String message, Exception cause) { super(message, cause); }
    }

    record Result(Path directory, List<SweepStitcher.Frame> frames, List<Long> frameTimesNanos,
                  SweepStitcher.Calibration camera, Path audio, Path video, boolean exposureLocked) {}

    private final Path directory;
    private final Path audioPath;
    private final Path videoPath;
    private final boolean exposureLocked;
    private final SweepStitcher.Calibration camera;
    private final boolean textureInput;
    private byte[] nv21;
    private final List<SweepStitcher.Frame> frames = new ArrayList<>();
    private final List<Long> frameTimesNanos = new ArrayList<>();
    private final SweepMotion motion;
    private SweepStitcher.Vector orbitOrigin;
    private SweepAudio audio;
    private SweepVideo.Encoder video;

    SweepSession(Context context, SweepStitcher.Calibration camera, CameraFrameSurface sourceTexture,
                 boolean allowPlanarAvc, boolean sound, boolean exposureLocked)
            throws IOException {
        this.camera = camera;
        textureInput = sourceTexture != null;
        this.exposureLocked = exposureLocked;
        boolean daydream = context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_VR_MODE_HIGH_PERFORMANCE);
        motion = new SweepMotion(daydream);
        directory = Files.createTempDirectory(context.getCacheDir().toPath(), "sweep-");
        audioPath = sound ? directory.resolve("sound.m4a") : null;
        videoPath = directory.resolve("capture.mp4");
        if (textureInput || allowPlanarAvc) {
            try {
                video = new SweepVideo.Encoder(videoPath, camera, sourceTexture);
            } catch (IOException | RuntimeException unavailable) {
                if (textureInput) {
                    deleteScratch(directory);
                    throw new VideoRecordingUnavailable("The surface video encoder could not start.", unavailable);
                }
                useJpeg(unavailable);
            }
        }
        if (sound) {
            try {
                audio = new SweepAudio(audioPath);
            } catch (IOException | RuntimeException error) {
                discard();
                throw new IOException("The microphone could not start.", error);
            }
        }
    }

    boolean hasFrames() { return !frames.isEmpty(); }

    SweepMotion.Update add(Image image, PoseTimeline.Pose pose) throws IOException {
        SweepMotion.Update update = motion.observe(pose);
        if (update.takeFrame()) {
            if (audio != null && frames.isEmpty()) audio.firstFrame();
            Path path = captureFrame(image, pose.time());
            if (frames.isEmpty()) orbitOrigin = pose.orbitOrigin();
            var center = orbitOrigin == null ? null : pose.cameraCenter().minus(orbitOrigin);
            frames.add(new SweepStitcher.Frame(path, update.yaw(), pose.right(), pose.down(), pose.forward(), center));
            frameTimesNanos.add(pose.time());
        }
        return update;
    }

    Result finish() throws IOException {
        if (!motion.canFinish() || frames.size() < 5) {
            throw new IOException("Sweep at least 30 degrees before finishing the photo.");
        }
        if (audio != null) {
            audio.finish();
            audio = null;
        }
        Path savedVideo = null;
        if (video != null) {
            try {
                video.finish();
                savedVideo = videoPath;
            } catch (IOException | RuntimeException failure) {
                throw new VideoRecordingUnavailable("The sweep video could not be finalized.", failure);
            } finally {
                releaseVideo();
            }
        }
        return new Result(directory, Collections.unmodifiableList(new ArrayList<>(frames)),
                Collections.unmodifiableList(new ArrayList<>(frameTimesNanos)), camera, audioPath, savedVideo, exposureLocked);
    }

    void discard() {
        try {
            if (audio != null) {
                audio.close();
                audio = null;
            }
        } finally {
            releaseVideo();
            deleteScratch(directory);
        }
    }

    private Path captureFrame(Image image, long exposureNanos) throws IOException {
        if (video != null) {
            long first = frameTimesNanos.isEmpty() ? exposureNanos : frameTimesNanos.get(0);
            try {
                video.add(image, CaptureVideoFormat.timeUs(exposureNanos, first));
                return directory.resolve("frame-" + frames.size() + ".frame");
            } catch (IOException | RuntimeException failure) {
                if (textureInput || !frames.isEmpty()) {
                    throw new VideoRecordingUnavailable("The video encoder could not record a frame.", failure);
                }
                useJpeg(failure);
            }
        }
        Path path = directory.resolve("frame-" + frames.size() + ".jpg");
        writeJpeg(image, path);
        return path;
    }

    private void useJpeg(Exception reason) {
        Log.w("SweepSession", "AVC camera capture unavailable, using JPEG frames", reason);
        releaseVideo();
    }

    private void releaseVideo() {
        SweepVideo.Encoder encoder = video;
        video = null;
        if (encoder != null) {
            try {
                encoder.close();
            } catch (RuntimeException failure) {
                Log.w("SweepSession", "Could not release the video encoder", failure);
            }
        }
    }

    static void deleteScratch(Path directory) {
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory)) {
            for (Path file : files) {
                Files.deleteIfExists(file);
            }
        } catch (IOException ignored) {
            // A scratch file may already have been removed by the OS.
        }
        try {
            Files.deleteIfExists(directory);
        } catch (IOException ignored) {
            // The OS can reclaim space under the application cache later.
        }
    }

    private void writeJpeg(Image image, Path path) throws IOException {
        int width = camera.width();
        int height = camera.height();
        if (nv21 == null) nv21 = new byte[YuvFrame.byteCount(width, height)];
        Rect crop = image.getCropRect();
        if (crop.left != 0 || crop.top != 0 || crop.width() != width || crop.height() != height) {
            throw new IOException("The camera supplied an unexpected frame crop.");
        }
        Image.Plane[] planes = image.getPlanes();
        copyPlane(planes[0], width, height, 0, 1);
        copyPlane(planes[2], width / 2, height / 2, width * height, 2);
        copyPlane(planes[1], width / 2, height / 2, width * height + 1, 2);
        YuvImage yuv = new YuvImage(nv21, ImageFormat.NV21, width, height, null);
        try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(path))) {
            if (!yuv.compressToJpeg(crop, 94, file)) {
                throw new IOException("A camera frame could not be encoded.");
            }
        }
    }

    private void copyPlane(Image.Plane plane, int width, int height, int target, int step) {
        ByteBuffer source = plane.getBuffer();
        int origin = source.position();
        int rowStride = plane.getRowStride();
        int pixelStride = plane.getPixelStride();
        if (pixelStride == 1 && step == 1) {
            for (int y = 0; y < height; y++) {
                source.position(origin + y * rowStride);
                source.get(nv21, target + y * width, width);
            }
            return;
        }
        for (int y = 0; y < height; y++) {
            int row = origin + y * rowStride;
            for (int x = 0; x < width; x++, target += step) {
                nv21[target] = source.get(row + x * pixelStride);
            }
        }
    }
}
