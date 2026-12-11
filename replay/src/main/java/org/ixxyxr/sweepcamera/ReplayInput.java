package org.ixxyxr.sweepcamera;

import android.media.MediaExtractor;
import android.media.MediaFormat;

import org.ixxyxr.sweepcheck.ReplayMedia;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Prepares a common AVC recording for the live capture app's normal save pipeline. */
final class ReplayInput {
    private static final String VIDEO = "capture.mp4";
    private static final String POSES = "modern-poses.tsv";
    private static final String TIMES = "frame-times-ns.tsv";
    private static final String AUDIO = "sound.m4a";

    private ReplayInput() {}

    static SweepSession.Result read(InputStream archive, Path directory) throws IOException {
        try (var zip = new ZipInputStream(new BufferedInputStream(archive))) {
            for (ZipEntry entry; (entry = zip.getNextEntry()) != null;) {
                String name = entry.getName();
                if (!entry.isDirectory() && (name.equals(VIDEO) || name.equals(POSES)
                        || name.equals(TIMES) || name.equals(AUDIO))) {
                    Path destination = directory.resolve(name);
                    if (Files.exists(destination)) throw new IOException("Duplicate entry in the capture ZIP. " + name);
                    Files.copy(zip, destination);
                    if (name.equals(VIDEO) && entry.getLastModifiedTime() != null) {
                        Files.setLastModifiedTime(destination, entry.getLastModifiedTime());
                    }
                }
                zip.closeEntry();
            }
        }
        Path video = directory.resolve(VIDEO);
        Path metadata = directory.resolve(POSES);
        if (!Files.isRegularFile(video) || !Files.isRegularFile(metadata)) {
            throw new IOException("Open a capture ZIP containing capture.mp4 and modern-poses.tsv.");
        }
        ReplayPoses poses = ReplayPoses.read(metadata, index -> directory.resolve("frame-" + index + ".frame"));
        List<Long> times = timestamps(video, poses);
        ReplayPoses.checkTiming(directory.resolve(TIMES), times);
        Path audio = ReplayMedia.prepareAac(video, directory.resolve(AUDIO));
        return new SweepSession.Result(directory, poses.frames(), times, poses.camera(), audio, video, poses.exposureLocked());
    }

    private static List<Long> timestamps(Path video, ReplayPoses poses) throws IOException {
        MediaExtractor source = new MediaExtractor();
        try {
            source.setDataSource(video.toString());
            int track = track(source, poses.camera());
            source.selectTrack(track);
            int expected = poses.frames().size();
            List<Long> result = new ArrayList<>(expected);
            long previous = -1;
            for (long timeUs; (timeUs = source.getSampleTime()) >= 0; source.advance()) {
                if (result.size() == expected || timeUs <= previous || timeUs > Long.MAX_VALUE / 1_000
                        || result.isEmpty() && timeUs != 0) {
                    throw new IOException("The video frame timestamps do not match the pose rows.");
                }
                result.add(timeUs * 1_000);
                previous = timeUs;
            }
            if (result.isEmpty() || result.size() != expected) {
                throw new IOException("The number of video frames does not match the pose rows.");
            }
            return result;
        } finally {
            source.release();
        }
    }

    private static int track(MediaExtractor source, SweepStitcher.Calibration camera) throws IOException {
        for (int i = 0; i < source.getTrackCount(); i++) {
            MediaFormat format = source.getTrackFormat(i);
            if (!MediaFormat.MIMETYPE_VIDEO_AVC.equals(format.getString(MediaFormat.KEY_MIME))) continue;
            if (format.getInteger(MediaFormat.KEY_WIDTH) != camera.width()
                    || format.getInteger(MediaFormat.KEY_HEIGHT) != camera.height()
                    || format.getInteger(MediaFormat.KEY_ROTATION, 0) != 0) {
                throw new IOException("The AVC frame dimensions and orientation do not match the camera calibration.");
            }
            return i;
        }
        throw new IOException("The capture bundle does not contain AVC video.");
    }
}
