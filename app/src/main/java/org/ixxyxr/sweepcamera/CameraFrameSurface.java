package org.ixxyxr.sweepcamera;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.os.Handler;
import android.util.Size;
import android.view.Surface;

import java.io.IOException;
import java.util.function.Consumer;

/** Owns the camera's input texture and draws it to the preview and encoder on the camera thread. */
final class CameraFrameSurface implements AutoCloseable {
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int[] END = {EGL14.EGL_NONE};

    private final Size frame;
    private final Size previewSize;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface preview = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface camera;
    private final ExternalTextureBlitter blitter;
    private long timestamp = Long.MIN_VALUE;

    CameraFrameSurface(Surface output, Size frame, Size previewSize, Handler worker,
                       Consumer<CameraFrameSurface> frameReady)
            throws IOException {
        this.frame = frame;
        this.previewSize = previewSize;
        try {
            open(output);
            blitter = new ExternalTextureBlitter();
            texture = new SurfaceTexture(blitter.textureId());
            texture.setDefaultBufferSize(frame.getWidth(), frame.getHeight());
            texture.setOnFrameAvailableListener(ignored -> frameReady.accept(this), worker);
            camera = new Surface(texture);
        } catch (IOException | RuntimeException error) {
            close();
            throw error;
        }
    }

    Surface cameraSurface() { return camera; }

    boolean updatePreview() throws IOException {
        makeCurrent(preview);
        texture.updateTexImage();
        long nextTimestamp = texture.getTimestamp();
        if (nextTimestamp == timestamp) return false;
        timestamp = nextTimestamp;
        blitter.drawSensorFrame(texture, previewSize.getWidth(), previewSize.getHeight());
        if (!EGL14.eglSwapBuffers(display, preview)) throw eglError("Could not present the camera preview");
        return true;
    }

    long timestamp() { return timestamp; }

    EGLSurface openEncoder(Surface input) throws IOException {
        return window(input);
    }

    void encode(EGLSurface encoder, long timeUs) throws IOException {
        makeCurrent(encoder);
        blitter.drawSensorFrame(texture, frame.getWidth(), frame.getHeight());
        if (!EGLExt.eglPresentationTimeANDROID(display, encoder, timeUs * 1_000)
                || !EGL14.eglSwapBuffers(display, encoder)) {
            throw eglError("Could not submit the camera texture to the AVC encoder");
        }
    }

    void closeEncoder(EGLSurface encoder) {
        EGL14.eglMakeCurrent(display, preview, preview, context);
        EGL14.eglDestroySurface(display, encoder);
    }

    private void open(Surface output) throws IOException {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if (display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, null, 0, null, 0)) {
            throw eglError("Could not initialize the camera OpenGL display");
        }
        int[] attributes = {
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
        };
        EGLConfig[] configs = new EGLConfig[1];
        int[] count = new int[1];
        if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] == 0) {
            throw eglError("Could not select a recordable OpenGL configuration");
        }
        config = configs[0];
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if (context == EGL14.EGL_NO_CONTEXT) throw eglError("Could not create the camera OpenGL context");
        preview = window(output);
        makeCurrent(preview);
        EGL14.eglSwapInterval(display, 0);
    }

    private EGLSurface window(Surface output) throws IOException {
        EGLSurface window = EGL14.eglCreateWindowSurface(display, config, output, END, 0);
        if (window == EGL14.EGL_NO_SURFACE) throw eglError("Could not create an OpenGL output surface");
        return window;
    }

    private void makeCurrent(EGLSurface target) throws IOException {
        if (!EGL14.eglMakeCurrent(display, target, target, context)) {
            throw eglError("Could not bind the camera OpenGL context");
        }
    }

    private static IOException eglError(String message) {
        return new IOException(message + " (EGL error 0x" + Integer.toHexString(EGL14.eglGetError()) + ").");
    }

    @Override public void close() {
        if (texture != null) texture.setOnFrameAvailableListener(null);
        if (camera != null) camera.release();
        if (texture != null) texture.release();
        if (display != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if (preview != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, preview);
            if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
            EGL14.eglTerminate(display);
            EGL14.eglReleaseThread();
        }
    }
}
