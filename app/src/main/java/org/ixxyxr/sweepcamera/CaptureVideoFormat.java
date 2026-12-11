package org.ixxyxr.sweepcamera;

final class CaptureVideoFormat {
    static final int FRAME_RATE = 30;
    static final int KEYFRAME_INTERVAL_SECONDS = 10;

    private CaptureVideoFormat() {}

    static int bitrate(int height) {
        float scale = height / 1080f;
        return (int) (((scale + scale * scale) * .5f) * 12_000_000);
    }

    static long timeUs(long exposureNanos, long firstExposureNanos) {
        return (exposureNanos - firstExposureNanos) / 1000;
    }

    static void useSensorAxes(float[] textureTransform) {
        // Camera2 can attach a preview rotation to the texture. Keep its crop
        // and OpenGL's vertical flip while sampling along the sensor axes.
        float xu = textureTransform[0];
        float yu = textureTransform[1];
        float xv = textureTransform[4];
        float yv = textureTransform[5];
        textureTransform[12] += Math.min(0, xu) + Math.min(0, xv);
        textureTransform[13] += Math.max(0, yu) + Math.max(0, yv);
        textureTransform[0] = Math.abs(xu) + Math.abs(xv);
        textureTransform[1] = 0;
        textureTransform[4] = 0;
        textureTransform[5] = -Math.abs(yu) - Math.abs(yv);
    }
}
