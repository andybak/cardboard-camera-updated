package com.google.android.apps.cyclops.audio;

/** Audio fields accessed by the reference JPEG writer through JNI. */
public final class AudioTrack {
    public final byte[] audioData;
    public final String mime;

    public AudioTrack(String mime, byte[] audioData) {
        this.mime = mime;
        this.audioData = audioData;
    }
}
