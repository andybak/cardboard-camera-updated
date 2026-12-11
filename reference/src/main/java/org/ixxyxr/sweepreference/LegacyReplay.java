package org.ixxyxr.sweepreference;

import android.media.MediaFormat;

import com.google.android.apps.cyclops.audio.AudioTrack;
import com.google.android.apps.cyclops.image.CyclopsPhotoWriter;
import com.google.android.apps.cyclops.image.StereoPanorama;
import com.google.android.apps.cyclops.processing.NativeCaptureImpl;
import com.google.android.apps.cyclops.processing.NativePoseEstimatorImpl;
import com.google.android.apps.cyclops.processing.OmnistereoRendererImpl;
import com.google.geo.lightfield.processing.ProgressCallback;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.IntConsumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.ixxyxr.sweepcheck.ReplayMedia;

final class LegacyReplay {
    private LegacyReplay() {}

    static Path run(ReplayBundle bundle, IntConsumer progress) throws IOException, InterruptedException {
        Path directory = bundle.directory();
        String nativeFolder = directory.toString();
        Path originalModel = directory.resolve("model_data");
        Path fittedModel = directory.resolve("bundled_model_data");
        if (!Files.isRegularFile(fittedModel) && !Files.isRegularFile(originalModel)) {
            track(bundle, progress);
        }
        if (!Files.isRegularFile(bundle.motion()) && Files.isRegularFile(originalModel)) {
            try (NativeCaptureImpl capture = new NativeCaptureImpl()) {
                writeMotion(bundle.motion(), capture.loadGyro(nativeFolder));
            }
        }
        if (!Files.isRegularFile(fittedModel)) {
            ProgressCallback callback = new FittingProgress(progress, Thread.currentThread());
            if (!new NativePoseEstimatorImpl().computePose(nativeFolder, callback)) {
                throw new IOException("The original pose estimator could not fit this recording.");
            }
        }
        progress.accept(60);

        StereoPanorama stereo;
        try (VideoFrames video = new VideoFrames(bundle.video());
             OmnistereoRendererImpl renderer = new OmnistereoRendererImpl(nativeFolder)) {
            int view = 0;
            while (video.next()) {
                renderer.apply(view++, video.id(), video.width(), video.height());
                if ((view & 7) == 0) {
                    progress.accept(60 + (int) (video.progress() * 35));
                }
            }
            if (view == 0) {
                throw new IOException("No panorama frames were decoded.");
            }
            stereo = renderer.getResult();
        }
        if (stereo == null || stereo.leftData == null || stereo.rightData == null || stereo.panoMeta == null) {
            throw new IOException("The original engine could not render both eyes.");
        }
        Path audioFile = ReplayMedia.prepareAac(bundle.video(), directory.resolve("sound.m4a"));
        AudioTrack audio = audioFile == null ? null
                : new AudioTrack(MediaFormat.MIMETYPE_AUDIO_AAC, Files.readAllBytes(audioFile));
        Path panorama = directory.resolve("original.vr.jpg");
        if (!CyclopsPhotoWriter.writeToFile(stereo.leftData, stereo.rightData, stereo.panoMeta,
                audio, panorama.toString())) {
            throw new IOException("The original writer could not encode the VR photo.");
        }

        Path result = directory.resolve("reference-result.zip");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(result))) {
            zip(zip, panorama);
            if (Files.isRegularFile(bundle.motion())) {
                zip(zip, bundle.motion());
            }
            if (Files.isRegularFile(fittedModel)) {
                zip(zip, fittedModel);
            }
        }
        progress.accept(100);
        return result;
    }

    private static void track(ReplayBundle bundle, IntConsumer progress) throws IOException, InterruptedException {
        ReplayBundle.Camera camera = bundle.camera();
        try (VideoFrames video = new VideoFrames(bundle.video());
             NativeCaptureImpl tracker = new NativeCaptureImpl();
             BufferedReader poses = Files.newBufferedReader(bundle.motion())) {
            if (!video.next()) {
                throw new IOException("No frames were decoded for the original tracker.");
            }
            int megapixelRatio = Math.max(1, video.width() * video.height() / 32_400);
            int scale = (int) Math.round(Math.log(megapixelRatio) / Math.log(4));
            tracker.initialize(video.id(), video.width(), video.height(), scale, 512, 60);
            tracker.setMetaData(camera.focalLength35mm(), camera.sensorOrientation(), false,
                    camera.deviceRotation(), camera.lockedExposure());
            tracker.startCapture();
            float[] position = new float[3];
            float[] rotation = new float[9];
            int count = 0;
            do {
                ReplayBundle.parsePose(poses.readLine(), position, rotation);
                tracker.trackTexture(position, rotation);
                if ((++count & 7) == 0) {
                    progress.accept((int) (video.progress() * 45));
                }
            } while (video.next());
            if (poses.readLine() != null) {
                throw new IOException("The pose file contains more rows than the decoded video.");
            }
            int tracked = tracker.stopCapture(bundle.directory().toString());
            if (tracked != count) {
                throw new IOException("The original engine tracked " + tracked + " of " + count + " input frames.");
            }
        }
    }

    private static void writeMotion(Path destination, float[] values) throws IOException {
        if (values == null || values.length == 0 || values.length % 12 != 0) {
            return;
        }
        try (BufferedWriter output = Files.newBufferedWriter(destination)) {
            for (int i = 0; i < values.length; i++) {
                output.write(Float.toString(values[i]));
                output.write((i + 1) % 12 == 0 ? '\n' : '\t');
            }
        }
    }

    private static void zip(ZipOutputStream zip, Path path) throws IOException {
        zip.putNextEntry(new ZipEntry(path.getFileName().toString()));
        try (InputStream input = Files.newInputStream(path)) {
            ReplayBundle.copy(input, zip);
        }
        zip.closeEntry();
    }

    public static final class FittingProgress implements ProgressCallback {
        private final IntConsumer progress;
        private final Thread task;

        FittingProgress(IntConsumer progress, Thread task) {
            this.progress = progress;
            this.task = task;
        }

        @Override public void setProgress(float fraction) {
            progress.accept(45 + (int) (14 * Math.max(0, Math.min(1, fraction))));
        }

        @Override public void setRange(float start, float end) {}

        @Override public boolean wasCancelled() {
            return task.isInterrupted();
        }
    }
}
