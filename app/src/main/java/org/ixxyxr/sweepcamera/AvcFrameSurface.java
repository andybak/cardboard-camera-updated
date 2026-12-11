package org.ixxyxr.sweepcamera;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Latches codec output and copies its GPU-converted RGB into the stitcher's frame cache. */
final class AvcFrameSurface implements AutoCloseable {
    static final class Unavailable extends IOException {
        Unavailable(String message) { super(message); }
        Unavailable(String message, Throwable cause) { super(message, cause); }
    }

    private final Semaphore delivered = new Semaphore(0);
    private final HandlerThread listener = new HandlerThread("Sweep video frames");
    private final int width;
    private final int height;
    private final ByteBuffer pixels;
    private final byte[] row;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface surface;
    private final ExternalTextureBlitter blitter;

    AvcFrameSurface(int width, int height) throws Unavailable {
        this.width = width;
        this.height = height;
        pixels = ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(width, height), 4));
        row = new byte[width * 4];
        try {
            openEgl();
            blitter = new ExternalTextureBlitter();
            prepareFramebuffer();
            texture = new SurfaceTexture(blitter.textureId());
            texture.setDefaultBufferSize(width, height);
            listener.start();
            texture.setOnFrameAvailableListener(ignored -> delivered.release(), new Handler(listener.getLooper()));
            surface = new Surface(texture);
        } catch (Unavailable failure) {
            close();
            throw failure;
        } catch (IOException | RuntimeException failure) {
            close();
            throw new Unavailable("Could not create a GPU video output surface.", failure);
        }
    }

    Surface surface() { return surface; }

    void writeFrame(Path path, long timestampNanos) throws IOException {
        try {
            if (!delivered.tryAcquire(5, TimeUnit.SECONDS)) {
                throw new Unavailable("The AVC decoder did not deliver the output texture.");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for a video frame.");
        }
        try {
            texture.updateTexImage();
            if (texture.getTimestamp() != timestampNanos) {
                throw new Unavailable("The output texture belongs to a different video frame.");
            }
            blitter.draw(texture, width, height, true);
            pixels.clear();
            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
            ExternalTextureBlitter.checkGl("Could not read the decoded RGB frame");
        } catch (IOException | RuntimeException failure) {
            throw new Unavailable("Could not read the decoded video texture.", failure);
        }
        RgbFrame.write(path, pixels, row);
    }

    private void openEgl() throws Unavailable {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, null, 0, null, 0)) {
            throw new Unavailable("Could not initialize the video OpenGL display.");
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
            throw new Unavailable("Could not select an OpenGL ES 2 video configuration.");
        }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        pbuffer = EGL14.eglCreatePbufferSurface(display, configs[0],
                new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        if (context == EGL14.EGL_NO_CONTEXT || pbuffer == EGL14.EGL_NO_SURFACE
                || !EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context)) {
            throw new Unavailable("Could not start the video OpenGL context.");
        }
    }

    private void prepareFramebuffer() throws IOException {
        int[] names = new int[1];
        GLES20.glGenTextures(1, names, 0);
        int rgbTexture = names[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, rgbTexture);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, width, height, 0,
                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glGenFramebuffers(1, names, 0);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, names[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                GLES20.GL_TEXTURE_2D, rgbTexture, 0);
        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            throw new Unavailable("Could not allocate the decoded RGB frame.");
        }

        ExternalTextureBlitter.checkGl("Could not initialize the decoded RGB framebuffer");
    }

    @Override public void close() {
        if (surface != null) surface.release();
        if (texture != null) texture.release();
        if (listener.isAlive()) listener.quitSafely();
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglTerminate(display);
            EGL14.eglReleaseThread();
        }
    }
}
