package org.ixxyxr.sweepcamera;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.SQLException;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.ext.SdkExtensions;
import android.provider.MediaStore;
import android.provider.Settings;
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
import java.security.GeneralSecurityException;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import org.json.JSONException;

public final class LibraryActivity extends Activity {
    private static final int TAKE_PANORAMA = 1;
    private static final int READ_PHOTOS = 2;
    private static final int PICK_PANORAMA = 3;
    private static final int QUEST_CAMERA_ACCESS = 4;
    private static final int QUEST_AUDIO_ACCESS = 5;
    private static final String ASKED_PHOTO_ACCESS = "askedPhotoAccess";
    private static final int BACKGROUND = 0xff151823;
    private static final int ACCENT = 0xffc8caff;
    private static final String TITLE = "Cardboard Camera";
    static final String CAPTURE_NOTICE = "captureNotice";
    private static final ExecutorService PHOTO_SCAN = Executors.newSingleThreadExecutor();

    record Photo(Uri uri, String date) {}
    private record CameraMode(long revision, boolean panorama) {}
    private enum ScanStatus { SEARCHING, COMPLETE, FAILED }

    private final ExecutorService thumbnailWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService cloud = Executors.newSingleThreadExecutor();
    private final LruCache<Uri, Bitmap> thumbnails = new LruCache<>(24);
    private Map<Long, CameraMode> cameraModes = Map.of();
    private final PhotoGrid photos = new PhotoGrid();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable refreshChangedPhotos = this::refreshPhotos;
    private final ContentObserver mediaObserver = new ContentObserver(main) {
        @Override public void onChange(boolean selfChange) {
            if (galleryVisible) {
                main.removeCallbacks(refreshChangedPhotos);
                main.postDelayed(refreshChangedPhotos, 200);
            }
        }
    };
    private TextView empty;
    private Button capture;
    private Button photoAccess;
    private boolean galleryVisible;
    private int refreshRequest;
    private Future<?> photoScan;
    private int cloudRequest;
    private Future<?> cloudTask;
    private Uri readyCloudPhoto;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        PackageManager packages = getPackageManager();
        boolean headset = OpenXrActivity.isSupported(this);
        boolean questCapture = headset && QuestCamera.isSupported();
        boolean canCapture = questCapture || (!headset && packages.hasSystemFeature(PackageManager.FEATURE_CAMERA)
                && packages.hasSystemFeature(PackageManager.FEATURE_SENSOR_GYROSCOPE));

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
        if (canCapture) {
            Button settings = button("Settings", 0xff292d40, Color.WHITE);
            settings.setOnClickListener(v -> new CaptureSettings(this).show(this));
            header.addView(settings, new LinearLayout.LayoutParams(dp(100), dp(48)));
        }
        root.addView(header, new LinearLayout.LayoutParams(-1, dp(72)));

        LinearLayout galleryActions = new LinearLayout(this);
        galleryActions.setGravity(Gravity.END);
        boolean platformCloud = hasPhotoPicker() && GooglePhotosPicker.hasAndroidCloudPicker(this);
        if (!platformCloud && hasPhotoPicker()) {
            Button browse = button("Browse photos", 0xff292d40, Color.WHITE);
            browse.setOnClickListener(v -> openPhotoPicker());
            var openLayout = new LinearLayout.LayoutParams(0, dp(48), 1);
            openLayout.setMarginEnd(dp(8));
            galleryActions.addView(browse, openLayout);
        }
        Button cloudPhotos = button("Cloud photos", 0xff292d40, Color.WHITE);
        cloudPhotos.setOnClickListener(v -> {
            if (platformCloud) openPhotoPicker();
            else openGooglePhotos();
        });
        var cloudLayout = new LinearLayout.LayoutParams(0, dp(48), 1);
        cloudLayout.setMarginEnd(dp(8));
        galleryActions.addView(cloudPhotos, cloudLayout);
        photoAccess = button("Allow photo access", 0xff292d40, Color.WHITE);
        photoAccess.setOnClickListener(v -> requestPhotoAccess());
        galleryActions.addView(photoAccess, new LinearLayout.LayoutParams(-2, dp(48)));
        root.addView(galleryActions, new LinearLayout.LayoutParams(-1, -2));

        FrameLayout library = new FrameLayout(this);
        GridView grid = new GridView(this);
        grid.setNumColumns(2);
        grid.setHorizontalSpacing(dp(12));
        grid.setVerticalSpacing(dp(12));
        grid.setClipToPadding(false);
        grid.setPadding(0, dp(8), 0, dp(10));
        grid.setAdapter(photos);
        grid.setOnItemClickListener((parent, view, index, id) -> openPhoto(photos.getItem(index).uri(), false));
        library.addView(grid, new FrameLayout.LayoutParams(-1, -1));
        empty = text("Looking for panoramas…", 16);
        empty.setTextColor(0xffb9bfce);
        empty.setGravity(Gravity.CENTER);
        empty.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        library.addView(empty, new FrameLayout.LayoutParams(-1, -1));
        grid.setEmptyView(empty);
        root.addView(library, new LinearLayout.LayoutParams(-1, 0, 1));

        if (canCapture) {
            capture = button("New panorama", ACCENT, BACKGROUND);
            capture.setOnClickListener(v -> {
                if (questCapture) openQuestCapture();
                else {
                    capture.setEnabled(false);
                    startActivityForResult(new Intent(this, CaptureActivity.class), TAKE_PANORAMA);
                }
            });
            var actionLayout = new LinearLayout.LayoutParams(-1, dp(56));
            actionLayout.setMargins(0, dp(14), 0, dp(18));
            root.addView(capture, actionLayout);
        }
        setContentView(root);

        if (state == null && !GooglePhotosPicker.isReturn(getIntent().getData()) && !hasFullPhotoAccess()
                && !hasSelectedPhotoAccess()
                && !getPreferences(MODE_PRIVATE).getBoolean(ASKED_PHOTO_ACCESS, false)) {
            requestPhotoAccess();
        }
        if (state == null) handleViewerIntent(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleViewerIntent(intent);
    }

    private void handleViewerIntent(Intent request) {
        String notice = request.getStringExtra(CAPTURE_NOTICE);
        if (notice != null) Toast.makeText(this, notice, Toast.LENGTH_LONG).show();
        if (GooglePhotosPicker.isReturn(request.getData())) {
            openGooglePhotos(request.getData());
            return;
        }
        if (!request.getBooleanExtra(OpenXrActivity.SHOW_FLAT_FALLBACK, false) || request.getData() == null) return;
        Toast.makeText(this, "OpenXR is unavailable. Opening in flat view.", Toast.LENGTH_SHORT).show();
        startActivity(new Intent(this, PanoramaActivity.class).setData(request.getData())
                .addFlags(request.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(PanoramaActivity.FROM_PHOTO_PICKER,
                        request.getBooleanExtra(PanoramaActivity.FROM_PHOTO_PICKER, false)));
    }

    @Override protected void onStart() {
        super.onStart();
        galleryVisible = true;
        getContentResolver().registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver);
    }

    @Override protected void onResume() {
        super.onResume();
        if (capture != null) capture.setEnabled(true);
        updatePhotoAccess();
        refreshPhotos();
        openCloudPhotoIfVisible();
    }

    @Override protected void onStop() {
        galleryVisible = false;
        main.removeCallbacks(refreshChangedPhotos);
        getContentResolver().unregisterContentObserver(mediaObserver);
        super.onStop();
    }

    private void refreshPhotos() {
        main.removeCallbacks(refreshChangedPhotos);
        int request = ++refreshRequest;
        if (photoScan != null) photoScan.cancel(true);
        empty.setText("Looking for panoramas…");
        boolean showEarlyMatches = photos.items.isEmpty();
        photoScan = PHOTO_SCAN.submit(() -> {
            Consumer<List<Photo>> earlyMatches = images -> {
                if (showEarlyMatches && !images.isEmpty()) publishPhotos(request, images, ScanStatus.SEARCHING);
            };
            List<Photo> images = List.of();
            ScanStatus status = ScanStatus.COMPLETE;
            try {
                images = readLibrary(this, earlyMatches);
                if (Thread.currentThread().isInterrupted()) return;
                earlyMatches.accept(images);
                addCameraSweeps(images, earlyMatches);
            } catch (SecurityException | SQLException inaccessible) {
                status = ScanStatus.FAILED;
            }
            publishPhotos(request, images, status);
        });
    }

    private void publishPhotos(int request, List<Photo> images, ScanStatus status) {
        if (Thread.currentThread().isInterrupted()) return;
        List<Photo> result = List.copyOf(images);
        runOnUiThread(() -> {
            if (isDestroyed() || isFinishing() || request != refreshRequest) return;
            if (status != ScanStatus.SEARCHING) {
                empty.setText(status == ScanStatus.FAILED ? "Couldn’t check local photos."
                        : hasFullPhotoAccess() ? "No panoramas found"
                        : hasSelectedPhotoAccess() ? "No panoramas in the selected photos" : "Your panoramas will appear here");
            }
            if (!photos.items.equals(result)) {
                photos.items = result;
                photos.notifyDataSetChanged();
            }
        });
    }

    private void requestPhotoAccess() {
        String permission = fullPhotoPermission();
        var preferences = getPreferences(MODE_PRIVATE);
        if (preferences.getBoolean(ASKED_PHOTO_ACCESS, false) && !hasSelectedPhotoAccess()
                && !shouldShowRequestPermissionRationale(permission)) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
            return;
        }
        preferences.edit().putBoolean(ASKED_PHOTO_ACCESS, true).apply();
        String[] permissions = Build.VERSION.SDK_INT >= 34
                ? new String[]{permission, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED}
                : new String[]{permission};
        requestPermissions(permissions, READ_PHOTOS);
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == READ_PHOTOS) {
            photos.items = List.of();
            thumbnails.evictAll();
            updatePhotoAccess();
            refreshPhotos();
            photos.notifyDataSetChanged();
        } else if (request == QUEST_CAMERA_ACCESS) {
            if (hasQuestCameraAccess()) openQuestCapture();
            else Toast.makeText(this, "Allow headset camera access to take a panorama.", Toast.LENGTH_LONG).show();
        } else if (request == QUEST_AUDIO_ACCESS && hasQuestCameraAccess()) {
            launchQuestCapture();
        }
    }

    private boolean hasQuestCameraAccess() {
        return checkSelfPermission(QuestCamera.PERMISSION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void openQuestCapture() {
        if (!hasQuestCameraAccess()) {
            requestPermissions(new String[]{QuestCamera.PERMISSION}, QUEST_CAMERA_ACCESS);
        } else if (new CaptureSettings(this).sound()
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, QUEST_AUDIO_ACCESS);
        } else {
            launchQuestCapture();
        }
    }

    private void launchQuestCapture() {
        capture.setEnabled(false);
        OpenXrActivity.launch(this, new Intent(this, OpenXrActivity.class).putExtra(OpenXrActivity.CAPTURE, true));
    }

    private void updatePhotoAccess() {
        boolean full = hasFullPhotoAccess();
        boolean selected = hasSelectedPhotoAccess();
        photoAccess.setVisibility(full ? View.GONE : View.VISIBLE);
        photoAccess.setText(selected ? "Manage photo access" : "Allow photo access");
    }

    private static String fullPhotoPermission() {
        return Build.VERSION.SDK_INT >= 33
                ? Manifest.permission.READ_MEDIA_IMAGES : Manifest.permission.READ_EXTERNAL_STORAGE;
    }

    private boolean hasFullPhotoAccess() {
        return checkSelfPermission(fullPhotoPermission()) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasSelectedPhotoAccess() {
        return Build.VERSION.SDK_INT >= 34
                && checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean hasPhotoPicker() {
        return Build.VERSION.SDK_INT >= 33 || (Build.VERSION.SDK_INT >= 30
                && SdkExtensions.getExtensionVersion(Build.VERSION_CODES.R) >= 2);
    }

    private void openGooglePhotos() {
        openGooglePhotos(null);
    }

    private void openGooglePhotos(Uri response) {
        int request = ++cloudRequest;
        readyCloudPhoto = null;
        if (cloudTask != null) cloudTask.cancel(true);
        cloudTask = cloud.submit(() -> {
            GooglePhotosPicker.Session session = null;
            try {
                var authorization = response == null ? GooglePhotosPicker.currentAuthorization()
                        : GooglePhotosPicker.authorize(response);
                if (authorization != null) {
                    try {
                        session = GooglePhotosPicker.createSession(authorization);
                    } catch (GooglePhotosPicker.AuthorizationExpired expired) {
                        // Open the sign-in page again when Google rejects cached authorization.
                    }
                }
                if (Thread.currentThread().isInterrupted()) return;
                if (session == null) {
                    showGooglePhotosPage(request, GooglePhotosPicker.start(), false);
                    return;
                }
                showGooglePhotosPage(request, session.picker(), true);
                Uri photo = GooglePhotosPicker.awaitSelection(this, session);
                runOnUiThread(() -> {
                    if (!isCurrentCloudRequest(request)) return;
                    readyCloudPhoto = photo;
                    openCloudPhotoIfVisible();
                });
            } catch (InterruptedException cancelled) {
                Thread.currentThread().interrupt();
            } catch (IOException | GeneralSecurityException | JSONException | RuntimeException unavailable) {
                android.util.Log.w(GooglePhotosPicker.TAG, "Picker failed: " + unavailable.getClass().getSimpleName());
                runOnUiThread(() -> {
                    if (isCurrentCloudRequest(request) && galleryVisible) {
                        Toast.makeText(this, "Could not open the Google Photos selection.", Toast.LENGTH_LONG).show();
                    }
                });
            } finally {
                if (session != null) GooglePhotosPicker.deleteSession(session);
            }
        });
    }

    private boolean isCurrentCloudRequest(int request) {
        return request == cloudRequest && !isFinishing() && !isDestroyed();
    }

    private void showGooglePhotosPage(int request, Uri page, boolean picker) {
        runOnUiThread(() -> {
            if (!isCurrentCloudRequest(request)) return;
            Intent browser = new Intent(Intent.ACTION_VIEW, page);
            if (picker) {
                // A Custom Tab shares the browser's Google sign-in and can return to this activity.
                Bundle tab = new Bundle();
                tab.putBinder("android.support.customtabs.extra.SESSION", null);
                browser.putExtras(tab);
            }
            try {
                startActivity(browser);
            } catch (ActivityNotFoundException unavailable) {
                cloudTask.cancel(true);
                Toast.makeText(this, "A browser is needed to open Google Photos.", Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void openCloudPhotoIfVisible() {
        if (readyCloudPhoto == null || !galleryVisible || isFinishing() || isDestroyed()) return;
        Uri photo = readyCloudPhoto;
        readyCloudPhoto = null;
        android.util.Log.d(GooglePhotosPicker.TAG, "Opening selected panorama");
        openPhoto(photo, true);
    }

    private void openPhotoPicker() {
        Intent picker = new Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/jpeg");
        if (Build.VERSION.SDK_INT >= 36 && Build.VERSION.SDK_INT_FULL >= 3_600_001) {
            // Use the public Android 36.1 intent keys while building against SDK 36.0.
            Bundle search = new Bundle();
            search.putString("android.provider.media.key.PICK_IMAGES_HIGHLIGHT_SEARCH_TEXT_QUERY", "\".vr.jpg\"");
            search.putInt("android.provider.media.key.PICK_IMAGES_HIGHLIGHT_TYPE", 1); // Expanded results
            picker.putExtra("android.provider.extra.PICK_IMAGES_HIGHLIGHT_SEARCH_RESULTS", search);
        }
        try {
            startActivityForResult(picker, PICK_PANORAMA);
        } catch (ActivityNotFoundException unavailable) {
            Toast.makeText(this, "The Android photo picker is unavailable.", Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == TAKE_PANORAMA && result == RESULT_OK) {
            String notice = data == null ? null : data.getStringExtra(CAPTURE_NOTICE);
            Toast.makeText(this, notice == null ? "Panorama saved" : notice, Toast.LENGTH_SHORT).show();
        }
        if (request == PICK_PANORAMA && result == RESULT_OK && data != null && data.getData() != null) {
            openPhoto(data.getData(), true);
        }
    }

    @Override protected void onDestroy() {
        if (photoScan != null) photoScan.cancel(true);
        thumbnailWorker.shutdownNow();
        cloud.shutdownNow();
        super.onDestroy();
    }

    private void addCameraSweeps(List<Photo> results, Consumer<List<Photo>> earlyMatches) {
        var alreadyListed = new HashSet<Uri>();
        for (Photo photo : results) alreadyListed.add(photo.uri());

        Uri images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        boolean hasGenerations = Build.VERSION.SDK_INT >= 30;
        String revision = hasGenerations ? MediaStore.Images.Media.GENERATION_MODIFIED
                : MediaStore.Images.Media.DATE_MODIFIED;
        String[] columns = {MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_ADDED, revision, MediaStore.Images.Media.VOLUME_NAME};
        var currentModes = new HashMap<Long, CameraMode>();
        var dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        try (var index = new CameraSweepIndex(this);
             var cursor = getContentResolver().query(images, columns, MediaStore.Images.Media.MIME_TYPE + " = ?",
                     new String[]{"image/jpeg"}, MediaStore.Images.Media._ID + " DESC")) {
            if (cursor == null) throw new SQLException("Could not query local JPEGs.");
            while (!Thread.currentThread().isInterrupted() && cursor.moveToNext()) {
                long id = cursor.getLong(0);
                Uri uri = ContentUris.withAppendedId(images, id);
                if (alreadyListed.contains(uri)) continue;
                long modified = cursor.isNull(3) ? -1 : cursor.getLong(3);
                String volume = cursor.getString(4);
                String key = Long.toString(id);
                CameraMode memory = modified < 0 ? null : cameraModes.get(id);
                Boolean detected = hasGenerations ? index.find(volume, key, modified)
                        : memory != null && memory.revision() == modified ? memory.panorama() : null;
                if (detected == null) {
                    try {
                        detected = PanoramaPhoto.isNothingSweep(this, uri);
                    } catch (IOException | SecurityException inaccessible) {
                        continue;
                    }
                    if (hasGenerations) index.put(volume, key, modified, detected);
                }
                if (!hasGenerations && modified >= 0) currentModes.put(id, new CameraMode(modified, detected));
                if (detected) {
                    boolean first = results.isEmpty();
                    long date = cursor.getLong(1);
                    if (date <= 0) date = cursor.getLong(2) * 1000;
                    results.add(new Photo(uri, dates.format(new Date(date))));
                    if (first) earlyMatches.accept(results);
                }
            }
        }
        if (!Thread.currentThread().isInterrupted()) cameraModes = currentModes;
        results.sort(Comparator.comparingLong((Photo photo) -> ContentUris.parseId(photo.uri())).reversed());
    }

    static List<Photo> readLibrary(Context context) {
        return readLibrary(context, ignored -> {});
    }

    private static List<Photo> readLibrary(Context context, Consumer<List<Photo>> earlyMatches) {
        Uri images = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
        String[] columns = {MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_TAKEN,
                MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.DISPLAY_NAME};
        String name = MediaStore.Images.Media.DISPLAY_NAME;
        String path = MediaStore.Images.Media.RELATIVE_PATH;
        String selection = name + " LIKE ? OR (" + path + " LIKE ? AND " + name + " LIKE ?) OR ("
                + path + " = ? AND " + name + " LIKE ?)";
        String[] matches = {"%.vr%.jpg", Environment.DIRECTORY_DCIM + "/CardboardCamera%", "%.jpg",
                Environment.DIRECTORY_PICTURES + "/", "PANO________________.jpg"};
        var results = new ArrayList<Photo>();
        var readMetadata = new ArrayList<Photo>();
        var dates = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT);
        try (var cursor = context.getContentResolver().query(images, columns, selection, matches,
                MediaStore.Images.Media._ID + " DESC")) {
            if (cursor == null) throw new SQLException("Could not query local panoramas.");
            while (!Thread.currentThread().isInterrupted() && cursor.moveToNext()) {
                Uri uri = ContentUris.withAppendedId(images, cursor.getLong(0));
                String filename = cursor.getString(3);
                long date = cursor.getLong(1);
                if (date <= 0) date = cursor.getLong(2) * 1000;
                var photo = new Photo(uri, dates.format(new Date(date)));
                if (filename != null && filename.toLowerCase(Locale.ROOT).contains(".vr")) results.add(photo);
                else readMetadata.add(photo);
            }
        }
        earlyMatches.accept(results);
        for (Photo photo : readMetadata) {
            if (Thread.currentThread().isInterrupted()) break;
            if (canReadPanorama(context, photo.uri())) results.add(photo);
        }
        results.sort(Comparator.comparingLong((Photo photo) -> ContentUris.parseId(photo.uri())).reversed());
        return results;
    }

    private static boolean canReadPanorama(Context context, Uri uri) {
        try {
            PanoramaPhoto.read(PanoramaPhoto.open(context, uri));
            return true;
        } catch (IOException | SecurityException inaccessible) {
            return false;
        }
    }

    private void openPhoto(Uri photo, boolean fromPicker) {
        boolean openXr = OpenXrActivity.isSupported(this);
        boolean handheld = !openXr && CardboardActivity.isSupported()
                && getPackageManager().hasSystemFeature(PackageManager.FEATURE_SENSOR_GYROSCOPE);
        Class<? extends Activity> target = openXr ? OpenXrActivity.class
                : handheld ? CardboardActivity.class : PanoramaActivity.class;
        Intent viewer = new Intent(this, target)
                .setData(photo).putExtra(CardboardActivity.HANDHELD, handheld);
        if (fromPicker) {
            viewer.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .putExtra(PanoramaActivity.FROM_PHOTO_PICKER, true);
        }
        if (openXr) OpenXrActivity.launch(this, viewer);
        else startActivity(viewer);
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
                thumbnailWorker.execute(() -> {
                    try {
                        Bitmap thumbnail = getContentResolver().loadThumbnail(photo.uri(), new Size(dp(200), dp(112)), null);
                        thumbnails.put(photo.uri(), thumbnail);
                        runOnUiThread(() -> {
                            if (!isDestroyed() && photo.uri().equals(image.getTag())) image.setImageBitmap(thumbnail);
                        });
                    } catch (IOException | SecurityException ignored) {
                        // Keep the tile available when Android cannot generate a thumbnail.
                    }
                });
            }
            return image;
        }
    }
}
