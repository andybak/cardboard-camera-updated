package org.ixxyxr.sweepcamera;

import java.util.ArrayDeque;
import java.util.Iterator;

/** Maps Camera2 image times to the rotation sensor's elapsed-realtime clock. */
final class FrameClock {
    private record Exposure(long cameraTime, long centerOffset) {}

    private final ArrayDeque<Exposure> exposures = new ArrayDeque<>();
    private long earliestArrivalOffset = Long.MAX_VALUE;

    void observeCameraArrival(long cameraTime, long elapsedAtArrival) {
        if (cameraTime > 0) {
            earliestArrivalOffset = Math.min(earliestArrivalOffset, elapsedAtArrival - cameraTime);
        }
    }

    void rememberExposure(long cameraTime, long exposureNanos, long rowReadoutNanos) {
        long centerOffset = Math.min(65_000_000,
                (Math.max(0, Math.min(100_000_000, exposureNanos))
                        + Math.max(0, Math.min(50_000_000, rowReadoutNanos))) / 2);
        exposures.addLast(new Exposure(cameraTime, centerOffset));
        if (exposures.size() > 24) {
            exposures.removeFirst();
        }
    }

    long exposureCenter(long cameraTime, boolean realtimeOutput, long elapsedNow, long monotonicNow) {
        long start = elapsedNow;
        if (cameraTime > 0 && realtimeOutput && Math.abs(elapsedNow - cameraTime) < 1_000_000_000) {
            start = cameraTime;
        } else if (cameraTime > 0) {
            // Some older cameras report monotonic timestamps (which exclude sleep).
            // If that base is implausible, use the lowest observed delivery delay.
            long monotonicCandidate = cameraTime + elapsedNow - monotonicNow;
            if (monotonicCandidate <= elapsedNow && elapsedNow - monotonicCandidate <= 160_000_000) {
                start = monotonicCandidate;
            } else {
                observeCameraArrival(cameraTime, elapsedNow);
                start = cameraTime + earliestArrivalOffset;
            }
        }
        long offset = 0;
        if (!exposures.isEmpty()) {
            offset = exposures.getLast().centerOffset();
            for (Iterator<Exposure> it = exposures.descendingIterator(); it.hasNext();) {
                Exposure exposure = it.next();
                if (exposure.cameraTime() == cameraTime) {
                    offset = exposure.centerOffset();
                    break;
                }
            }
        }
        return Math.min(elapsedNow, start + offset);
    }
}
