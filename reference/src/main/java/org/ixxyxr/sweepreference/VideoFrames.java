package org.ixxyxr.sweepreference;

import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Presents every decoded frame to the ARMv7 renderer in its own EGL context. */
final class VideoFrames implements AutoCloseable {
    private final MediaExtractor extractor = new MediaExtractor();
    private final Semaphore delivered = new Semaphore(0);
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final HandlerThread listenerThread = new HandlerThread("Reference video frames");
    private MediaCodec decoder;
    private SurfaceTexture texture;
    private Surface surface;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
    private final int[] name = new int[1];
    private boolean inputEnded;
    private boolean outputEnded;
    private int width;
    private int height;
    private long durationUs;
    private long timeUs;

    VideoFrames(Path video) throws IOException {
        try {
            extractor.setDataSource(video.toString());
            MediaFormat format = openVideoTrack();
            width = format.getInteger(MediaFormat.KEY_WIDTH);
            height = format.getInteger(MediaFormat.KEY_HEIGHT);
            durationUs = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
            openEgl();
            texture = new SurfaceTexture(name[0]);
            texture.setDefaultBufferSize(width, height);
            listenerThread.start();
            texture.setOnFrameAvailableListener(ignored -> delivered.release(), new Handler(listenerThread.getLooper()));
            surface = new Surface(texture);
            decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            decoder.configure(format, surface, null, 0);
            decoder.start();
        } catch (IOException | RuntimeException error) {
            close();
            throw error;
        }
    }

    private MediaFormat openVideoTrack() throws IOException {
        for (int i = 0; i < extractor.getTrackCount(); i++) {
            MediaFormat format = extractor.getTrackFormat(i);
            String mime = format.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                extractor.selectTrack(i);
                return format;
            }
        }
        throw new IOException("capture.mp4 has no video track.");
    }

    private void openEgl() throws IOException {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1)) {
            throw new IOException("Could not initialize the reference OpenGL display.");
        }
        int[] options = {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, options, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw new IOException("Could not select an OpenGL ES 2 configuration.");
        }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        pbuffer = EGL14.eglCreatePbufferSurface(display, configs[0],
                new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        if (context == EGL14.EGL_NO_CONTEXT || pbuffer == EGL14.EGL_NO_SURFACE
                || !EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            throw new IOException("Could not start the reference OpenGL context.");
        }
        GLES20.glGenTextures(1, name, 0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, name[0]);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    boolean next() throws IOException, InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!outputEnded) {
            if (Thread.interrupted()) {
                throw new InterruptedException();
            }
            queueInput();
            int output = decoder.dequeueOutputBuffer(info, 10_000);
            if (output >= 0) {
                outputEnded = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                boolean frame = info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                decoder.releaseOutputBuffer(output, frame);
                if (frame) {
                    if (!delivered.tryAcquire(5, TimeUnit.SECONDS)) {
                        throw new IOException("The video decoder did not deliver the next frame.");
                    }
                    texture.updateTexImage();
                    timeUs = info.presentationTimeUs;
                    return true;
                }
            } else if (System.nanoTime() > deadline) {
                throw new IOException("Timed out decoding capture.mp4.");
            }
        }
        return false;
    }

    private void queueInput() {
        if (inputEnded) {
            return;
        }
        int index = decoder.dequeueInputBuffer(0);
        if (index < 0) {
            return;
        }
        ByteBuffer buffer = decoder.getInputBuffer(index);
        int size = extractor.readSampleData(buffer, 0);
        if (size < 0) {
            decoder.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            inputEnded = true;
        } else {
            decoder.queueInputBuffer(index, 0, size, extractor.getSampleTime(), 0);
            extractor.advance();
        }
    }

    int id() { return name[0]; }
    int width() { return width; }
    int height() { return height; }
    double progress() { return durationUs > 0 ? Math.max(0, Math.min(1, (double) timeUs / durationUs)) : 0; }

    @Override public void close() {
        if (decoder != null) {
            decoder.release();
        }
        extractor.release();
        if (surface != null) {
            surface.release();
        }
        if (texture != null) {
            texture.release();
        }
        if (listenerThread.isAlive()) {
            listenerThread.quitSafely();
        }
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (pbuffer != EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroySurface(display, pbuffer);
            }
            if (context != EGL14.EGL_NO_CONTEXT) {
                EGL14.eglDestroyContext(display, context);
            }
            EGL14.eglTerminate(display);
            EGL14.eglReleaseThread();
        }
    }
}
