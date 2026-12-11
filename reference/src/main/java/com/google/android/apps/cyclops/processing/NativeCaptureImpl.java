package com.google.android.apps.cyclops.processing;

public final class NativeCaptureImpl implements AutoCloseable {
    static { System.loadLibrary("cyclops"); }

    public long nativeRef;

    public native void initialize(int texture, int width, int height, int processingScale, int panoramaWidth,
                                  float cameraVerticalFov);
    public native void setMetaData(float focalLength35mm, int sensorOrientation, boolean frontFacing,
                                   int deviceRotation, boolean lockedExposure);
    public native void loadMetaData(String folder);
    public native float[] loadGyro(String folder);
    public native void startCapture();
    public native boolean trackTexture(float[] position, float[] rotation);
    public native int stopCapture(String folder);
    private native void release();

    @Override public void close() {
        if (nativeRef != 0) {
            release();
            nativeRef = 0;
        }
    }
}
