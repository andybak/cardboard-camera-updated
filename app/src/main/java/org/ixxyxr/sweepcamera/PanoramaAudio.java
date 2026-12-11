package org.ixxyxr.sweepcamera;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;

import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;

/** Plays the embedded recording within the viewer's visible lifecycle. */
final class PanoramaAudio implements AutoCloseable {
    private final Context context;
    private MediaPlayer player;
    private boolean ready;
    private boolean playingRequested;

    PanoramaAudio(Context context) {
        this.context = context;
    }

    void open(byte[] bytes) {
        close();
        if (bytes == null || bytes.length == 0) return;
        try {
            var file = Files.createTempFile(context.getCacheDir().toPath(), "panorama-", ".m4a");
            try {
                Files.write(file, bytes);
                player = new MediaPlayer();
                player.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).build());
                try (var source = new FileInputStream(file.toFile())) {
                    player.setDataSource(source.getFD());
                }
                player.setOnPreparedListener(prepared -> {
                    if (prepared != player) return;
                    ready = true;
                    prepared.setLooping(true);
                    setPlaying(playingRequested);
                });
                player.setOnErrorListener((failed, what, extra) -> {
                    if (failed == player) close();
                    return true;
                });
                player.prepareAsync();
            } finally {
                Files.deleteIfExists(file);
            }
        } catch (IOException | RuntimeException failure) {
            close();
        }
    }

    void setPlaying(boolean play) {
        playingRequested = play;
        if (!ready) return;
        try {
            if (play && !player.isPlaying()) player.start();
            if (!play && player.isPlaying()) player.pause();
        } catch (IllegalStateException failed) {
            close();
        }
    }

    @Override public void close() {
        ready = false;
        if (player != null) player.release();
        player = null;
    }
}
