package com.google.geo.lightfield.processing;

public interface ProgressCallback {
    void setProgress(float progress);
    void setRange(float start, float end);
    boolean wasCancelled();
}
