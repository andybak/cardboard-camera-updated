package com.google.android.apps.cyclops.processing;

import com.google.android.apps.cyclops.image.StereoPanorama;

import java.io.IOException;

public final class OmnistereoRendererImpl implements AutoCloseable {
    static { System.loadLibrary("cyclops"); }

    public long rendererRef;
    public long modelRef;
    public long exposureScalesRef;

    public OmnistereoRendererImpl(String directory) throws IOException {
        if (!nativeInitialize(directory, 0)) {
            close();
            throw new IOException("The original renderer could not initialize from this camera model.");
        }
    }

    private native boolean nativeInitialize(String directory, int width);
    private native void nativeApplyTexture(int view, int texture, int width, int height);
    private native void nativeRelease();
    public native StereoPanorama getResult();

    public void apply(int view, int texture, int width, int height) {
        nativeApplyTexture(view, texture, width, height);
    }

    @Override public void close() {
        if (rendererRef != 0 || exposureScalesRef != 0 || modelRef != 0) {
            nativeRelease();
        }
    }
}
