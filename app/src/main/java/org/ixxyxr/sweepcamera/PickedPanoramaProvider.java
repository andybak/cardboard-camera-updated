package org.ixxyxr.sweepcamera;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.FileNotFoundException;

public final class PickedPanoramaProvider extends ContentProvider {
    static final String FOLDER = "selected-panoramas";
    private static final String AUTHORITY = "org.ixxyxr.sweepcamera.selected";

    static Uri uri(String id) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(id).build();
    }

    @Override public boolean onCreate() { return true; }

    @Override public String getType(Uri uri) { return "image/jpeg"; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String id = uri.getLastPathSegment();
        if (!"r".equals(mode) || uri.getPathSegments().size() != 1 || id == null || !id.matches("[a-f0-9-]{36}")) {
            throw new FileNotFoundException("Invalid panorama file.");
        }
        var file = getContext().getCacheDir().toPath().resolve(FOLDER).resolve(id);
        return ParcelFileDescriptor.open(file.toFile(), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public Cursor query(Uri uri, String[] columns, String where, String[] args, String order) { return null; }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }

    @Override public int update(Uri uri, ContentValues values, String where, String[] args) { throw new UnsupportedOperationException(); }

    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
}
