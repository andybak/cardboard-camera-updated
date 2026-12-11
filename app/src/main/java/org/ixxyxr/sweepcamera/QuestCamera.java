package org.ixxyxr.sweepcamera;

import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.os.Build;
import android.util.Size;

final class QuestCamera {
    static final String PERMISSION = "horizonos.permission.HEADSET_CAMERA";
    private static final CameraCharacteristics.Key<Integer> SOURCE =
            new CameraCharacteristics.Key<>("com.meta.extra_metadata.camera_source", Integer.class);
    private static final CameraCharacteristics.Key<Integer> POSITION =
            new CameraCharacteristics.Key<>("com.meta.extra_metadata.position", Integer.class);

    static boolean isSupported() {
        return Build.VERSION.SDK_INT >= 34 && ("eureka".equals(Build.DEVICE) || "panther".equals(Build.DEVICE)
                || "Quest 3".equals(Build.MODEL) || "Quest 3S".equals(Build.MODEL));
    }

    static int priority(CameraCharacteristics camera) {
        try {
            if (!Integer.valueOf(0).equals(camera.get(SOURCE))) return 0;
            Integer side = camera.get(POSITION);
            if (Integer.valueOf(0).equals(side)) return 2;
            return Integer.valueOf(1).equals(side) ? 1 : 0;
        } catch (IllegalArgumentException unsupportedTag) {
            return 0;
        }
    }

    static PoseTimeline.CameraMount mount(CameraCharacteristics camera) {
        float[] rotation = camera.get(CameraCharacteristics.LENS_POSE_ROTATION);
        float[] position = camera.get(CameraCharacteristics.LENS_POSE_TRANSLATION);
        Integer reference = camera.get(CameraCharacteristics.LENS_POSE_REFERENCE);
        if (!Integer.valueOf(CameraCharacteristics.LENS_POSE_REFERENCE_GYROSCOPE).equals(reference)
                || rotation == null || rotation.length != 4 || position == null || position.length != 3) return null;
        double norm = 0;
        for (float value : rotation) norm += value * value;
        if (!Double.isFinite(norm) || norm < .5 || norm > 1.5) return null;
        for (float value : position) if (!Float.isFinite(value)) return null;
        var cameraToHead = new PoseTimeline.Quaternion(rotation[3], rotation[0], rotation[1], rotation[2]);
        return new PoseTimeline.CameraMount(cameraToHead.conjugate().normalized(),
                new SweepStitcher.Vector(position[0], position[1], position[2]));
    }

    static SweepStitcher.Calibration calibration(CameraCharacteristics camera, Size output, Rect reportedCrop) {
        float[] lens = camera.get(CameraCharacteristics.LENS_INTRINSIC_CALIBRATION);
        Rect active = camera.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
        if (active == null || active.isEmpty()) active = camera.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        if (lens == null || lens.length < 4 || active == null || active.isEmpty()) return null;
        for (int i = 0; i < 4; i++) if (!Float.isFinite(lens[i])) return null;
        if (lens[0] <= 0 || lens[1] <= 0) return null;
        Rect crop = reportedCrop == null || reportedCrop.isEmpty() ? active : reportedCrop;
        int width = output.getWidth();
        int height = output.getHeight();
        double scale = Math.max((double) width / crop.width(), (double) height / crop.height());
        double cx = (lens[2] + active.left - crop.exactCenterX()) * scale + width / 2.0;
        double cy = (lens[3] + active.top - crop.exactCenterY()) * scale + height / 2.0;
        return new SweepStitcher.Calibration(width, height, lens[0] * scale, lens[1] * scale, cx, cy);
    }
}
