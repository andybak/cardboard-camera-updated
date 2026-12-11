package com.google.android.apps.cyclops.image;

import com.google.android.apps.cyclops.metadata.PanoMeta;

/** Return object constructed by libcyclops when both eyes have rendered. */
public final class StereoPanorama {
    public final byte[] leftData;
    public final byte[] rightData;
    public final PanoMeta panoMeta;

    public StereoPanorama(byte[] left, byte[] right, PanoMeta panoMeta) {
        this.leftData = left;
        this.rightData = right;
        this.panoMeta = panoMeta;
    }
}
