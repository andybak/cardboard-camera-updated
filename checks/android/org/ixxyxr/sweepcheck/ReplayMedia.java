package org.ixxyxr.sweepcheck;

import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;

/** Provides AAC from a replay's audio sidecar or its multiplexed video. */
public final class ReplayMedia {
    private ReplayMedia() {}

    public static Path prepareAac(Path video, Path audio) throws IOException {
        boolean separate = Files.isRegularFile(audio);
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource((separate ? audio : video).toString());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    if (!MediaFormat.MIMETYPE_AUDIO_AAC.equals(mime)) {
                        throw new IOException("The recording must contain AAC audio.");
                    }
                    if (!separate) {
                        extractor.selectTrack(i);
                        writeAudio(extractor, format, audio);
                    }
                    return audio;
                }
            }
            if (separate) throw new IOException("The audio sidecar does not contain an AAC track.");
            return null;
        } finally {
            extractor.release();
        }
    }

    private static void writeAudio(MediaExtractor extractor, MediaFormat format, Path audio) throws IOException {
        MediaMuxer muxer = new MediaMuxer(audio.toString(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try {
            int track = muxer.addTrack(format);
            muxer.start();
            int capacity = format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)
                    ? Math.max(64 * 1024, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)) : 64 * 1024;
            ByteBuffer bytes = ByteBuffer.allocateDirect(capacity);
            var sample = new MediaCodec.BufferInfo();
            while (extractor.getSampleTime() >= 0) {
                bytes.clear();
                int size = extractor.readSampleData(bytes, 0);
                if (size < 0 || size > bytes.capacity()) {
                    throw new IOException("The audio track contains an unreadable sample.");
                }
                sample.set(0, size, extractor.getSampleTime(), extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC);
                muxer.writeSampleData(track, bytes, sample);
                extractor.advance();
            }
            muxer.stop();
        } finally {
            muxer.release();
        }
    }
}
