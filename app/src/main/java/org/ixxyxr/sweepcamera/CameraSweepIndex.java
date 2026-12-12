package org.ixxyxr.sweepcamera;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.provider.MediaStore;

import java.util.HashMap;
import java.util.Map;

/** Caches the result of reading a JPEG's camera mode until MediaStore changes that row. */
final class CameraSweepIndex implements AutoCloseable {
    private final Context context;
    private final Map<String, Volume> volumes = new HashMap<>();

    CameraSweepIndex(Context context) {
        this.context = context;
    }

    Boolean find(String volume, String id, long revision) {
        if (volume == null || revision < 0) return null;
        var cache = volumes.computeIfAbsent(volume, this::open);
        if (!cache.readable) return null;
        long value = cache.values.getLong(id, -1);
        return value != -1 && value >>> 1 == revision ? (value & 1) != 0 : null;
    }

    void put(String volume, String id, long revision, boolean isPanorama) {
        if (volume == null || revision < 0) return;
        var cache = volumes.computeIfAbsent(volume, this::open);
        if (cache.values == null) return;
        if (cache.editor == null) cache.editor = cache.values.edit();
        cache.editor.putLong(id, (revision << 1) | (isPanorama ? 1 : 0));
    }

    private Volume open(String name) {
        String version;
        try {
            version = MediaStore.getVersion(context, name);
        } catch (IllegalArgumentException | SecurityException unavailable) {
            version = null;
        }
        if (version == null) return new Volume(null, false);
        SharedPreferences values = context.getSharedPreferences("camera-sweeps-" + Uri.encode(name), Context.MODE_PRIVATE);
        boolean readable = version.equals(values.getString("version", null));
        var cache = new Volume(values, readable);
        if (!readable) cache.editor = values.edit().clear().putString("version", version);
        return cache;
    }

    @Override public void close() {
        for (Volume cache : volumes.values()) {
            if (cache.editor != null) cache.editor.apply();
        }
    }

    private static final class Volume {
        final SharedPreferences values;
        final boolean readable;
        SharedPreferences.Editor editor;

        Volume(SharedPreferences values, boolean readable) {
            this.values = values;
            this.readable = readable;
        }
    }
}
