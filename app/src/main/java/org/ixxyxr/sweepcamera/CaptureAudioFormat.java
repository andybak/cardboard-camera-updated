package org.ixxyxr.sweepcamera;

/** The audio settings and first-frame clock used by the sweep recorder. */
final class CaptureAudioFormat {
    static final int SAMPLE_RATE = 44_100;
    static final int CHANNELS = 1;
    static final int BITRATE = 128_000;
    static final int SAMPLES_PER_BLOCK = 1_024;
    static final int MAX_INPUT_BYTES = 16_384;
    static final long BLOCK_DURATION_US = SAMPLES_PER_BLOCK * 1_000_000L / SAMPLE_RATE;

    private CaptureAudioFormat() {}

    static final class Clock {
        private volatile long startUs = Long.MIN_VALUE;

        void firstFrame(long nowNanos) {
            if (startUs == Long.MIN_VALUE) startUs = nowNanos / 1_000;
        }

        long sampleTimeUs(long nowNanos) {
            long start = startUs;
            return start == Long.MIN_VALUE ? -1 : nowNanos / 1_000 - start;
        }
    }
}
