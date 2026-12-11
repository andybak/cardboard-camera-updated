package org.ixxyxr.sweepcamera;

/** Camera2 selection and exposure values recovered from the original capture app. */
final class CaptureCameraSettings {
    record ManualExposure(long nanos, int iso, long frameNanos) {}

    private static final int MAX_NORMAL_PIXELS = 1920 * 1080;
    private static final int MAX_PROJECTED_WIDTH = 8192;
    private static final long BLUR_TARGET_NANOS = 8_000_000;
    private static final int MAX_SWEEP_ISO = 1600;

    private CaptureCameraSettings() {}

    static boolean allowsSize(int width, int height, float focalOverWidth) {
        return (long) width * height <= MAX_NORMAL_PIXELS
                || (focalOverWidth > 0 && (width * focalOverWidth * 2f) * Math.PI <= MAX_PROJECTED_WIDTH);
    }

    static boolean prefersFps(int lower, int upper, int currentLower, int currentUpper) {
        int target = CaptureVideoFormat.FRAME_RATE;
        return lower * currentUpper >= currentLower * upper
                && Math.abs(upper - target) < Math.abs(currentUpper - target);
    }

    static ManualExposure shortenExposure(long nanos, int iso, int maxIso) {
        int ceiling = Math.min(MAX_SWEEP_ISO, maxIso);
        if (nanos <= BLUR_TARGET_NANOS || iso <= 0 || iso >= ceiling) return null;
        long brightness = nanos * iso;
        long idealIso = brightness / BLUR_TARGET_NANOS;
        int fasterIso = (int) Math.min(ceiling, idealIso);
        long shorter = idealIso > ceiling ? brightness / ceiling : BLUR_TARGET_NANOS;
        return new ManualExposure(shorter, fasterIso,
                Math.max(1_000_000_000L / CaptureVideoFormat.FRAME_RATE, shorter));
    }
}
