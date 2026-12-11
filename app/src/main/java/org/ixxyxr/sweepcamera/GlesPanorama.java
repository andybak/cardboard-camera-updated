package org.ixxyxr.sweepcamera;

import java.nio.ByteBuffer;

/** The offscreen OpenGL ES renderer shares the JPEG library's native build. */
final class GlesPanorama {
    static {
        System.loadLibrary("sweepjpeg");
    }

    private GlesPanorama() {}

    static native long open(int width, int height, int fullWidth);

    static native boolean draw(long handle, int[] pixels, int width, int height,
                               float[] orientation, float[] calibration, float leftAngle, float topAngle,
                               byte[] columns, float gain);

    static native boolean read(long handle, ByteBuffer pixels);

    static native void close(long handle);
}
