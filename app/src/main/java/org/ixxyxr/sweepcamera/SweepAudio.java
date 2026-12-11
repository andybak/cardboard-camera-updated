package org.ixxyxr.sweepcamera;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;

/** Records microphone PCM and encodes only the part after the first video frame. */
final class SweepAudio implements AutoCloseable {
    private static final String TAG = "SweepAudio";
    private static final int MONO = AudioFormat.CHANNEL_IN_MONO;
    private static final int PCM = AudioFormat.ENCODING_PCM_16BIT;
    private static final long WAIT_US = 10_000;
    private static final long STALL_NANOS = 5_000_000_000L;

    private final AudioRecord recorder;
    private final MediaCodec codec;
    private final MediaMuxer muxer;
    private final Thread thread;
    private final CaptureAudioFormat.Clock clock = new CaptureAudioFormat.Clock();
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private volatile boolean stopping;
    private volatile boolean cancelled;
    private IOException failure;
    private int track = -1;
    private int written;
    private boolean saved;

    SweepAudio(Path output) throws IOException {
        int rate = CaptureAudioFormat.SAMPLE_RATE;
        int minimum = AudioRecord.getMinBufferSize(rate, MONO, PCM);
        if (minimum <= 0) throw new IOException("The microphone does not support mono PCM recording.");
        int bufferBytes = Math.max(minimum * 2, CaptureAudioFormat.SAMPLES_PER_BLOCK * Short.BYTES * 2);
        AudioRecord source = new AudioRecord(MediaRecorder.AudioSource.CAMCORDER, rate, MONO, PCM, bufferBytes);
        MediaCodec encoder = null;
        MediaMuxer writer = null;
        try {
            if (source.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IOException("The microphone could not be initialized.");
            }
            String mime = MediaFormat.MIMETYPE_AUDIO_AAC;
            MediaFormat format = MediaFormat.createAudioFormat(mime, rate, CaptureAudioFormat.CHANNELS);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, CaptureAudioFormat.BITRATE);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CaptureAudioFormat.MAX_INPUT_BYTES);
            encoder = MediaCodec.createEncoderByType(mime);
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();
            writer = new MediaMuxer(output.toString(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            source.startRecording();
            if (source.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IOException("The microphone could not start recording.");
            }
        } catch (IOException | RuntimeException error) {
            release(source, encoder, writer);
            throw error;
        }
        recorder = source;
        codec = encoder;
        muxer = writer;
        thread = new Thread(this::record, "sweep-audio");
        thread.start();
    }

    void firstFrame() {
        clock.firstFrame(System.nanoTime());
    }

    void finish() throws IOException {
        stopping = true;
        awaitStop();
        if (failure != null) throw failure;
        if (!saved) throw new IOException("The microphone recording did not contain any audio.");
    }

    @Override public void close() {
        cancelled = true;
        stopping = true;
        try {
            awaitStop();
        } catch (IOException error) {
            Log.w(TAG, "Could not close the microphone recording", error);
        }
    }

    private void awaitStop() throws IOException {
        try {
            thread.join(6_000);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while closing the microphone recording.", error);
        }
        if (thread.isAlive()) throw new IOException("The microphone recording took too long to close.");
    }

    private void record() {
        short[] pcm = new short[CaptureAudioFormat.SAMPLES_PER_BLOCK];
        int filled = 0;
        long lastTime = -1;
        try {
            while (!stopping) {
                int samples = recorder.read(pcm, filled, pcm.length - filled, AudioRecord.READ_NON_BLOCKING);
                if (samples < 0) throw new IOException("The microphone stopped supplying audio.");
                if (samples == 0) {
                    SystemClock.sleep(2);
                    continue;
                }
                filled += samples;
                if (filled < pcm.length) continue;
                filled = 0;
                long time = clock.sampleTimeUs(System.nanoTime());
                if (time < 0) continue;
                lastTime = Math.max(time, lastTime + 1);
                queue(pcm, lastTime, 0);
                while (drain(0) > 0) {
                    // Keep output buffers available for the next microphone block.
                }
            }
            if (!cancelled && lastTime >= 0) {
                queue(null, lastTime + CaptureAudioFormat.BLOCK_DURATION_US, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                long lastOutput = System.nanoTime();
                while (!cancelled) {
                    int status = drain(WAIT_US);
                    if (status < 0) break;
                    if (status > 0) lastOutput = System.nanoTime();
                    if (System.nanoTime() - lastOutput > STALL_NANOS) {
                        throw new IOException("The AAC encoder did not finish.");
                    }
                }
                if (!cancelled && written > 0) {
                    muxer.stop();
                    saved = true;
                }
            }
        } catch (IOException | RuntimeException error) {
            failure = new IOException("The microphone recording could not be saved.", error);
        } finally {
            release(recorder, codec, muxer);
        }
    }

    private void queue(short[] pcm, long time, int flags) throws IOException {
        long start = System.nanoTime();
        while (!cancelled && System.nanoTime() - start < STALL_NANOS) {
            int index = codec.dequeueInputBuffer(WAIT_US);
            if (index >= 0) {
                int bytes = pcm == null ? 0 : pcm.length * Short.BYTES;
                if (pcm != null) {
                    ByteBuffer input = codec.getInputBuffer(index);
                    if (input == null || input.capacity() < bytes) {
                        throw new IOException("The AAC encoder did not supply a complete PCM buffer.");
                    }
                    input.clear();
                    input.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm);
                }
                codec.queueInputBuffer(index, 0, bytes, time, flags);
                return;
            }
            drain(0);
        }
        if (!cancelled) throw new IOException("The AAC encoder stopped accepting audio.");
    }

    private int drain(long waitUs) throws IOException {
        int index = codec.dequeueOutputBuffer(info, waitUs);
        if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            track = muxer.addTrack(codec.getOutputFormat());
            muxer.start();
            return 1;
        }
        if (index < 0) return 0;
        try {
            if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                ByteBuffer output = codec.getOutputBuffer(index);
                if (track < 0 || output == null) throw new IOException("The AAC encoder returned an invalid sample.");
                muxer.writeSampleData(track, output, info);
                written++;
            }
            return (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ? -1 : 1;
        } finally {
            codec.releaseOutputBuffer(index, false);
        }
    }

    private static void release(AudioRecord source, MediaCodec encoder, MediaMuxer writer) {
        releaseSafely(() -> {
            if (source.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) source.stop();
        }, "stop the microphone");
        releaseSafely(source::release, "release the microphone");
        if (encoder != null) releaseSafely(encoder::release, "release the AAC encoder");
        if (writer != null) releaseSafely(writer::release, "release the audio container");
    }

    private static void releaseSafely(Runnable action, String operation) {
        try {
            action.run();
        } catch (RuntimeException error) {
            Log.w(TAG, "Could not " + operation, error);
        }
    }
}
