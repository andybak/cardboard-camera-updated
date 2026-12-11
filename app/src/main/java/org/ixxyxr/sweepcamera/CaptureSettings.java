package org.ixxyxr.sweepcamera;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;

final class CaptureSettings {
    private static final String SOUND = "sound";
    private static final String EXPOSURE = "lockExposure";
    private static final String RECORDING = "saveTestRecording";
    private final SharedPreferences values;

    CaptureSettings(Context context) {
        values = context.getSharedPreferences("capture", Context.MODE_PRIVATE);
    }

    boolean sound() { return values.getBoolean(SOUND, true); }

    void setSound(boolean enabled) { values.edit().putBoolean(SOUND, enabled).apply(); }

    boolean lockExposure() { return values.getBoolean(EXPOSURE, false); }

    boolean saveTestRecording() { return values.getBoolean(RECORDING, false); }

    void show(Context context) {
        String[] keys = {SOUND, EXPOSURE, RECORDING};
        new AlertDialog.Builder(context)
                .setTitle("Capture settings")
                .setMultiChoiceItems(new String[]{"Record sound", "Lock exposure", "Save test recording to Downloads"},
                        new boolean[]{sound(), lockExposure(), saveTestRecording()},
                        (dialog, option, checked) -> values.edit().putBoolean(keys[option], checked).apply())
                .setPositiveButton("Done", null)
                .show();
    }
}
