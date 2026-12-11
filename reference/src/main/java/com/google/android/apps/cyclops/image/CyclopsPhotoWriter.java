package com.google.android.apps.cyclops.image;

import com.google.android.apps.cyclops.audio.AudioTrack;
import com.google.android.apps.cyclops.metadata.PanoMeta;

public final class CyclopsPhotoWriter {
    static { System.loadLibrary("cyclops"); }

    private CyclopsPhotoWriter() {}

    public static native boolean writeToFile(byte[] left, byte[] right, PanoMeta metadata, AudioTrack sound,
                                             String destination);
}
