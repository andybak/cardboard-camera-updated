package com.google.android.apps.cyclops.processing;

import com.google.geo.lightfield.processing.ProgressCallback;

public final class NativePoseEstimatorImpl {
    static { System.loadLibrary("cyclops"); }

    public native boolean computePose(String directory, ProgressCallback callback);
}
