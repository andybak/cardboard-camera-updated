package org.ixxyxr.sweepcamera;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGLSurface;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntConsumer;

/** The recorded camera frames share one AVC stream. Pose timestamps address its frames. */
final class SweepVideo {
    private static final String AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final long WAIT_US = 10_000;
    private static final long STALL_NANOS = 5_000_000_000L;
    private static final long TIMESTAMP_TOLERANCE_US = 100;

    private SweepVideo() {}

    static final class Encoder implements AutoCloseable {
        private final MediaCodec codec;
        private final MediaMuxer muxer;
        private final SweepStitcher.Calibration camera;
        private final byte[] row;
        private final CameraFrameSurface sourceTexture;
        private final Surface inputSurface;
        private final EGLSurface encoderWindow;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private int track = -1;
        private int submitted;
        private int written;
        private long lastTimeUs = -1;
        private boolean finished;

        Encoder(Path video, SweepStitcher.Calibration camera, CameraFrameSurface sourceTexture) throws IOException {
            this.camera = camera;
            this.sourceTexture = sourceTexture;
            row = sourceTexture == null ? new byte[camera.width()] : null;
            MediaCodec encoder = MediaCodec.createEncoderByType(AVC);
            Surface input = null;
            EGLSurface window = null;
            try {
                MediaFormat format = MediaFormat.createVideoFormat(AVC, camera.width(), camera.height());
                int colorFormat = sourceTexture == null ? MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                        : MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
                format.setInteger(MediaFormat.KEY_FRAME_RATE, CaptureVideoFormat.FRAME_RATE);
                format.setInteger(MediaFormat.KEY_BIT_RATE, CaptureVideoFormat.bitrate(camera.height()));
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, CaptureVideoFormat.KEYFRAME_INTERVAL_SECONDS);
                format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
                encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                if (sourceTexture != null) {
                    input = encoder.createInputSurface();
                    window = sourceTexture.openEncoder(input);
                }
                encoder.start();
                muxer = new MediaMuxer(video.toString(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                codec = encoder;
            } catch (IOException | RuntimeException failure) {
                try {
                    releaseInput(sourceTexture, input, window);
                } finally {
                    encoder.release();
                }
                throw failure;
            }
            inputSurface = input;
            encoderWindow = window;
        }

        void add(Image source, long timeUs) throws IOException {
            if (timeUs <= lastTimeUs) {
                throw new IOException("The camera video timestamps repeated or went backwards.");
            }
            if (sourceTexture != null) {
                drainAvailable();
                sourceTexture.encode(encoderWindow, timeUs);
            } else {
                queueImage(source, timeUs);
            }
            lastTimeUs = timeUs;
            submitted++;
            drainAvailable();
        }

        private void drainAvailable() throws IOException {
            while (drain(0) > 0) {
                // Keep the encoder output queue available for the next frame.
            }
        }

        private void queueImage(Image source, long timeUs) throws IOException {
            int index = nextInput();
            ByteBuffer buffer = codec.getInputBuffer(index);
            if (buffer == null) {
                throw new IOException("The video encoder did not supply an input buffer.");
            }
            int capacity = buffer.capacity();
            Image target = codec.getInputImage(index);
            checkFrame(source, camera);
            checkFrame(target, camera);
            Rect sourceCrop = source.getCropRect();
            Rect targetCrop = target.getCropRect();
            for (int i = 0; i < 3; i++) {
                int shift = i == 0 ? 0 : 1;
                copy(plane(source, i, sourceCrop), plane(target, i, targetCrop),
                        camera.width() >> shift, camera.height() >> shift, row);
            }
            codec.queueInputBuffer(index, 0, capacity, timeUs, 0);
        }

        void finish() throws IOException {
            if (sourceTexture != null) {
                codec.signalEndOfInputStream();
            } else {
                long endTimeUs = lastTimeUs + 1_000_000 / CaptureVideoFormat.FRAME_RATE;
                codec.queueInputBuffer(nextInput(), 0, 0, endTimeUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
            long lastOutput = System.nanoTime();
            for (;;) {
                int status = drain(WAIT_US);
                if (status < 0) break;
                if (status > 0) lastOutput = System.nanoTime();
                if (System.nanoTime() - lastOutput > STALL_NANOS) {
                    throw new IOException("The video encoder did not finish the sweep.");
                }
            }
            if (track < 0 || written != submitted) {
                throw new IOException("The video encoder did not save every selected view.");
            }
            muxer.stop();
            finished = true;
        }

        private int nextInput() throws IOException {
            long start = System.nanoTime();
            for (;;) {
                int index = codec.dequeueInputBuffer(0);
                if (index >= 0) return index;
                if (drain(WAIT_US) < 0 || System.nanoTime() - start > STALL_NANOS) {
                    throw new IOException("The video encoder could not accept a camera frame.");
                }
            }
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
                    ByteBuffer data = codec.getOutputBuffer(index);
                    if (track < 0 || data == null) throw new IOException("The AVC video track is incomplete.");
                    muxer.writeSampleData(track, data, info);
                    written++;
                }
                return (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ? -1 : 1;
            } finally {
                codec.releaseOutputBuffer(index, false);
            }
        }

        @Override public void close() {
            try {
                try {
                    releaseInput(sourceTexture, inputSurface, encoderWindow);
                } finally {
                    codec.release();
                }
            } finally {
                if (track >= 0 && !finished) {
                    try {
                        muxer.stop();
                    } catch (IllegalStateException ignored) {
                        // A cancelled sweep may not contain a complete video track.
                    }
                }
                muxer.release();
            }
        }

        private static void releaseInput(CameraFrameSurface source, Surface input, EGLSurface window) {
            try {
                if (window != null) source.closeEncoder(window);
            } finally {
                if (input != null) input.release();
            }
        }
    }

    static boolean decode(Path video, List<SweepStitcher.Frame> frames, List<Long> exposures,
                          SweepStitcher.Calibration camera, IntConsumer progress) throws IOException {
        if (frames.isEmpty() || exposures.size() != frames.size()) {
            throw new IOException("The recorded video has no matching poses.");
        }
        long[] expected = new long[frames.size()];
        for (int i = 0; i < frames.size(); i++) {
            expected[i] = CaptureVideoFormat.timeUs(exposures.get(i), exposures.get(0));
        }
        try (var surface = new AvcFrameSurface(camera.width(), camera.height())) {
            decode(video, frames, expected, camera, surface, progress);
            return true;
        } catch (AvcFrameSurface.Unavailable | MediaCodec.CodecException failure) {
            Log.w("SweepCamera", "GPU video decoding failed. Retrying with planar frames.", failure);
        }
        decode(video, frames, expected, camera, null, progress);
        return false;
    }

    private static void decode(Path video, List<SweepStitcher.Frame> frames, long[] expected,
                               SweepStitcher.Calibration camera, AvcFrameSurface surface,
                               IntConsumer progress) throws IOException {
        MediaExtractor source = new MediaExtractor();
        try {
            source.setDataSource(video.toString());
            MediaFormat format = selectVideoTrack(source);
            if (surface == null) {
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            } else {
                format.setInteger(MediaFormat.KEY_ALLOW_FRAME_DROP, 0);
            }
            MediaCodec codec = MediaCodec.createDecoderByType(AVC);
            try {
                try {
                    codec.configure(format, surface == null ? null : surface.surface(), null, 0);
                    codec.start();
                } catch (IllegalArgumentException | IllegalStateException failure) {
                    if (surface == null) throw failure;
                    throw new AvcFrameSurface.Unavailable("The AVC decoder could not use the output surface.", failure);
                }
                decode(source, codec, frames, expected, camera, surface, progress);
            } finally {
                codec.release();
            }
        } finally {
            source.release();
        }
    }

    private static MediaFormat selectVideoTrack(MediaExtractor source) throws IOException {
        for (int i = 0; i < source.getTrackCount(); i++) {
            MediaFormat format = source.getTrackFormat(i);
            if (AVC.equals(format.getString(MediaFormat.KEY_MIME))) {
                source.selectTrack(i);
                return format;
            }
        }
        throw new IOException("The sweep does not contain an AVC video track.");
    }

    private static void decode(MediaExtractor source, MediaCodec codec, List<SweepStitcher.Frame> frames,
                               long[] expected, SweepStitcher.Calibration camera, AvcFrameSurface surface,
                               IntConsumer progress) throws IOException {
        var info = new MediaCodec.BufferInfo();
        Map<Long, Integer> pending = new HashMap<>();
        byte[] bytes = surface == null ? new byte[YuvFrame.byteCount(camera.width(), camera.height())] : null;
        byte[] row = surface == null ? new byte[camera.width()] : null;
        boolean sentEnd = false;
        boolean fullRange = false;
        boolean bt709 = false;
        int queued = 0;
        int decoded = 0;
        long lastActivity = System.nanoTime();
        for (;;) {
            if (!sentEnd) {
                int index = codec.dequeueInputBuffer(0);
                if (index >= 0) {
                    ByteBuffer data = codec.getInputBuffer(index);
                    if (data == null) throw new IOException("The video decoder did not supply an input buffer.");
                    int size = source.readSampleData(data, 0);
                    if (size < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        sentEnd = true;
                    } else {
                        long time = source.getSampleTime();
                        if (queued >= expected.length || Math.abs(time - expected[queued]) > TIMESTAMP_TOLERANCE_US
                                || pending.put(time, queued) != null) {
                            throw new IOException("The video frame timestamps do not match the captured poses.");
                        }
                        codec.queueInputBuffer(index, 0, size, time, 0);
                        queued++;
                        source.advance();
                    }
                    lastActivity = System.nanoTime();
                }
            }
            int index = codec.dequeueOutputBuffer(info, WAIT_US);
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && surface == null) {
                MediaFormat output = codec.getOutputFormat();
                fullRange = output.getInteger(MediaFormat.KEY_COLOR_RANGE, 0) == MediaFormat.COLOR_RANGE_FULL;
                bt709 = output.getInteger(MediaFormat.KEY_COLOR_STANDARD, 0) == MediaFormat.COLOR_STANDARD_BT709;
            } else if (index >= 0) {
                Integer frame = null;
                try {
                    if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        frame = pending.remove(info.presentationTimeUs);
                        if (frame == null) throw new IOException("A decoded video frame has no capture pose.");
                        if (surface == null) {
                            try (Image image = codec.getOutputImage(index)) {
                                pack(image, camera, bytes, row);
                            }
                        }
                    }
                } finally {
                    if (surface != null && frame != null) {
                        codec.releaseOutputBuffer(index, info.presentationTimeUs * 1_000);
                    } else {
                        codec.releaseOutputBuffer(index, false);
                    }
                }
                if (frame != null) {
                    Path path = frames.get(frame).image();
                    if (surface != null) surface.writeFrame(path, info.presentationTimeUs * 1_000);
                    else YuvFrame.write(path, bytes, camera.width(), camera.height(), fullRange, bt709);
                    progress.accept(++decoded * 100 / frames.size());
                }
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                lastActivity = System.nanoTime();
            }
            if (System.nanoTime() - lastActivity > STALL_NANOS) {
                if (surface != null) throw new AvcFrameSurface.Unavailable("The decoder stopped returning GPU frames.");
                throw new IOException("The video decoder stopped returning frames.");
            }
        }
        if (decoded != frames.size() || !pending.isEmpty()) {
            if (surface != null) throw new AvcFrameSurface.Unavailable("Some GPU video frames were missing.");
            throw new IOException("Some frames were missing from the decoded sweep.");
        }
    }

    private static void pack(Image image, SweepStitcher.Calibration camera, byte[] bytes, byte[] row) throws IOException {
        checkFrame(image, camera);
        Rect crop = image.getCropRect();
        int offset = 0;
        for (int i = 0; i < 3; i++) {
            int shift = i == 0 ? 0 : 1;
            int width = camera.width() >> shift;
            int height = camera.height() >> shift;
            Plane packed = new Plane(ByteBuffer.wrap(bytes, offset, width * height).slice(), width, 1);
            copy(plane(image, i, crop), packed, width, height, row);
            offset += width * height;
        }
    }

    private static void checkFrame(Image image, SweepStitcher.Calibration camera) throws IOException {
        if (image == null || image.getFormat() != ImageFormat.YUV_420_888) {
            throw new IOException("The camera video codec requires a planar 4:2:0 image.");
        }
        Rect crop = image.getCropRect();
        if (crop.width() != camera.width() || crop.height() != camera.height() || ((crop.left | crop.top) & 1) != 0) {
            throw new IOException("The video codec supplied an unexpected frame crop.");
        }
    }

    private record Plane(ByteBuffer data, int rowStride, int pixelStride) {}

    private static Plane plane(Image image, int which, Rect crop) {
        Image.Plane plane = image.getPlanes()[which];
        ByteBuffer buffer = plane.getBuffer().duplicate();
        int shift = which == 0 ? 0 : 1;
        int offset = (crop.left >> shift) * plane.getPixelStride() + (crop.top >> shift) * plane.getRowStride();
        buffer.position(buffer.position() + offset);
        return new Plane(buffer.slice(), plane.getRowStride(), plane.getPixelStride());
    }

    private static void copy(Plane from, Plane to, int width, int height, byte[] scratch) {
        for (int y = 0; y < height; y++) {
            int source = y * from.rowStride();
            int target = y * to.rowStride();
            if (from.pixelStride() == 1 && to.pixelStride() == 1) {
                from.data().position(source);
                from.data().get(scratch, 0, width);
                to.data().position(target);
                to.data().put(scratch, 0, width);
            } else {
                for (int x = 0; x < width; x++) {
                    to.data().put(target + x * to.pixelStride(), from.data().get(source + x * from.pixelStride()));
                }
            }
        }
    }
}
