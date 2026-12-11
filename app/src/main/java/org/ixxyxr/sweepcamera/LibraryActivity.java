package org.ixxyxr.sweepcamera;

import android.app.Activity;
import android.content.Context;
import android.content.ContentUris;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class LibraryActivity extends Activity {
    private static final int TAKE_PANORAMA = 1;
    private static final int BACKGROUND = 0xff151823;
    private static final int ACCENT = 0xffc8caff;
    private static final String TITLE = "Cardboard Camera";
    static final String CAPTURE_NOTICE = "captureNotice";

    record Photo(Uri uri, String date) {}

    private final ExecutorService media = Executors.newSingleThreadExecutor();
    private final LruCache<Uri, Bitmap> thumbnails = new LruCache<>(24);
    private final PhotoGrid photos = new PhotoGrid();
    private TextView empty;
    private Button capture;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);

        LinearLayout root = new LinearLayout(this);
        root.setBackgroundColor(BACKGROUND);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                root.setPadding(dp(20) + safe.left, safe.top, dp(20) + safe.right, safe.bottom);
            } else {
                root.setPadding(dp(20), insets.getSystemWindowInsetTop(), dp(20), insets.getSystemWindowInsetBottom());
            }
            return insets;
        });

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(TITLE, 24);
        title.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        header.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        Button settings = button("Settings", 0xff292d40, Color.WHITE);
        settings.setOnClickListener(v -> new CaptureSettings(this).show(this));
        header.addView(settings, new LinearLayout.LayoutParams(dp(100), dp(48)));
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(72)));

        FrameLayout library = new FrameLayout(this);
        GridView grid = new GridView(this);
        grid.setNumColumns(2);
        grid.setHorizontalSpacing(dp(12));
        grid.setVerticalSpacing(dp(12));
        grid.setClipToPadding(false);
        grid.setPadding(0, dp(8), 0, dp(10));
        grid.setAdapter(photos);
        grid.setOnItemClickListener((parent, view, index, id) -> openPhoto(photos.getItem(index).uri()));
        library.addView(grid, new FrameLayout.LayoutParams(-1, -1));
        empty = text("Your panoramas will appear here", 16);
        empty.setTextColor(0xffb9bfce);
        empty.setGravity(Gravity.CENTER);
        library.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        grid.setEmptyView(empty);
        root.addView(library, new LinearLayout.LayoutParams(-1, 0, 1));

        capture = button("New panorama", ACCENT, BACKGROUND);
        capture.setOnClickListener(v -> {
            capture.setEnabled(false);
            startActivityForResult(new Intent(this, CaptureActivity.class), TAKE_PANORAMA);
        });
        var actionLayout = new LinearLayout.LayoutParams(-1, dp(56));
        actionLayout.setMargins(0, dp(14), 0, dp(18));
        root.addView(capture, actionLayout);
        setContentView(root);
    }

    @Override protected void onResume() {
        super.onResume();
        capture.setEnabled(true);
        media.execute(() -> {
            List<Photo> images = readLibrary(this);
            runOnUiThread(() -> {
                if (!isDestroyed()) {
                    photos.items = images;
                    photos.notifyDataSetChanged();
                }
            });
        });
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == TAKE_PANORAMA && result == RESULT_OK) {
            String notice = data == null ? null : data.getStringExtra(CAPTURE_NOTICE);
            Toast.makeText(this, notice == null ? "Panorama saved" : notice, Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onDestroy() {
        media.shutdownNow();
        super.onDestroy();
    }

    static List<Photo> readLibrary(Context context) {
        Uri images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String[] columns = {MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_TAKEN};
        String path = MediaStore.Images.Media.RELATIVE_PATH;
        String selection = "(" + path + "=? OR " + path + "=?) AND " + MediaStore.Images.Media.DISPLAY_NAME + " LIKE ?";
        String[] paths = {Environment.DIRECTORY_PICTURES + "/" + PhotoStore.CAPTURE_FOLDER + "/",
                Environment.DIRECTORY_PICTURES + "/Sweep Camera/", "%.vr.jpg"};
        var results = new ArrayList<Photo>();
        var dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        try (var cursor = context.getContentResolver().query(images, columns, selection, paths,
                MediaStore.Images.Media.DATE_TAKEN + " DESC")) {
            while (cursor != null && cursor.moveToNext()) {
                Uri uri = ContentUris.withAppendedId(images, cursor.getLong(0));
                results.add(new Photo(uri, dates.format(new Date(cursor.getLong(1)))));
            }
        }
        return results;
    }

    private void openPhoto(Uri photo) {
        startActivity(new Intent(this, PanoramaActivity.class).setData(photo));
    }

    private TextView text(String copy, int size) {
        TextView text = new TextView(this);
        text.setText(copy);
        text.setTextColor(Color.WHITE);
        text.setTextSize(size);
        return text;
    }

    private Button button(String copy, int background, int color) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(copy);
        button.setTextColor(color);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(background);
        shape.setCornerRadius(dp(16));
        button.setBackground(shape);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class PhotoGrid extends BaseAdapter {
        private List<Photo> items = List.of();

        @Override public int getCount() { return items.size(); }

        @Override public Photo getItem(int position) { return items.get(position); }

        @Override public long getItemId(int position) { return ContentUris.parseId(getItem(position).uri()); }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            ImageView image = recycled instanceof ImageView view ? view : new ImageView(LibraryActivity.this);
            image.setLayoutParams(new android.widget.AbsListView.LayoutParams(-1, dp(112)));
            image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            image.setBackgroundColor(0xff292d40);
            Photo photo = getItem(position);
            image.setContentDescription("Panorama from " + photo.date());
            image.setTag(photo.uri());
            Bitmap cached = thumbnails.get(photo.uri());
            image.setImageBitmap(cached);
            if (cached == null) {
                media.execute(() -> {
                    try {
                        Bitmap thumbnail = getContentResolver().loadThumbnail(photo.uri(), new Size(dp(200), dp(112)), null);
                        thumbnails.put(photo.uri(), thumbnail);
                        runOnUiThread(() -> {
                            if (!isDestroyed() && photo.uri().equals(image.getTag())) image.setImageBitmap(thumbnail);
                        });
                    } catch (IOException ignored) {
                        // Keep the tile available when Android cannot generate a thumbnail.
                    }
                });
            }
            return image;
        }
    }
}
