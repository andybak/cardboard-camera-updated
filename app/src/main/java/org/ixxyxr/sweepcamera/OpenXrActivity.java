package org.ixxyxr.sweepcamera;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;
import android.widget.Toast;
import android.window.OnBackInvokedDispatcher;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class OpenXrActivity extends Activity {
    static final String SHOW_FLAT_FALLBACK = "showFlatFallback";
    static final String CAPTURE = "capture";
    private static final String QUEST = "oculus.hardware.standalone_vr";
    private static final String TAG = "PanoramaOpenXR";

    private final ExecutorService viewer = Executors.newSingleThreadExecutor();
    private final PanoramaAudio audio = new PanoramaAudio(this);
    private volatile boolean closeRequested;
    private boolean resumed;
    private boolean focused;
    private QuestCapture questCapture;
    private String captureNotice;

    static boolean isSupported(Context context) {
        PackageManager packages = context.getPackageManager();
        return isQuest(context) || packages.hasSystemFeature("android.software.xr.api.openxr")
                || (packages.hasSystemFeature(PackageManager.FEATURE_VR_HEADTRACKING)
                && packages.resolveContentProvider("org.khronos.openxr.system_runtime_broker", 0) != null);
    }

    private static boolean isQuest(Context context) {
        return context.getPackageManager().hasSystemFeature(QUEST);
    }

    static void launch(Activity browser, Intent selectedPhoto) {
        boolean separateTask = isQuest(browser);
        selectedPhoto.setAction(Intent.ACTION_MAIN);
        if (separateTask) selectedPhoto.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        browser.startActivity(selectedPhoto);
        if (separateTask) browser.finishAndRemoveTask();
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        Uri photo = getIntent().getData();
        boolean capture = getIntent().getBooleanExtra(CAPTURE, false) && QuestCamera.isSupported();
        if (photo == null && !capture) {
            returnToBrowser(false);
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    this::requestClose);
        }
        if (capture) {
            questCapture = new QuestCapture(this);
            viewer.execute(this::showCapture);
        } else {
            viewer.execute(() -> showPanorama(photo));
        }
    }

    private void showCapture() {
        boolean opened = false;
        try {
            System.loadLibrary("panorama_openxr");
            opened = runOpenXrCapture();
        } catch (RuntimeException | LinkageError unavailable) {
            Log.w(TAG, "Could not start immersive capture", unavailable);
        } finally {
            boolean failed = !opened;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                questCapture.close();
                if (failed && captureNotice == null) captureNotice = "Could not start Quest capture. Check that passthrough is enabled.";
                returnToBrowser(false);
            });
        }
    }

    private void showPanorama(Uri photo) {
        boolean opened = false;
        try {
            System.loadLibrary("panorama_openxr");
            boolean fromPicker = getIntent().getBooleanExtra(PanoramaActivity.FROM_PHOTO_PICKER, false);
            PanoramaPhoto.Media media = PanoramaPhoto.load(this, photo, PanoramaPhoto.ViewMode.STEREO, fromPicker);
            try {
                if (closeRequested) return;
                byte[] recording = media.audio();
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed()) audio.open(recording);
                });
                opened = showMedia(media);
            } finally {
                media.left().recycle();
                if (media.right() != media.left()) media.right().recycle();
            }
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            Log.w(TAG, "Could not present this panorama in OpenXR", unavailable);
        } finally {
            boolean useFlatViewer = !opened && !closeRequested;
            runOnUiThread(() -> {
                if (!isFinishing() && !isDestroyed()) returnToBrowser(useFlatViewer);
            });
        }
    }

    private boolean showMedia(PanoramaPhoto.Media media) {
        var geometry = media.geometry();
        // OpenXR centers its spherical layer on the middle of the JPEG crop.
        double center = (geometry.left() + geometry.width() * .5) / geometry.fullWidth();
        float heading = (float) Math.IEEEremainder(center * 2 * Math.PI - Math.toRadians(geometry.heading()), 2 * Math.PI);
        float width = (float) (2 * Math.PI * geometry.width() / geometry.fullWidth());
        float upper = (float) (Math.PI * (.5 - geometry.top() / (double) geometry.fullHeight()));
        float lower = (float) (Math.PI * (.5 - (geometry.top() + (double) geometry.height()) / geometry.fullHeight()));
        Bitmap left = rgba(media.left());
        Bitmap right = left;
        try {
            if (media.left() != media.right()) right = rgba(media.right());
            return runOpenXr(left, right, width, upper, lower, heading);
        } finally {
            if (left != media.left()) left.recycle();
            if (right != left && right != media.right()) right.recycle();
        }
    }

    private static Bitmap rgba(Bitmap image) {
        if (image.getConfig() == Bitmap.Config.ARGB_8888) return image;
        Bitmap copy = image.copy(Bitmap.Config.ARGB_8888, false);
        if (copy == null) throw new IllegalStateException("Cannot prepare panorama texture");
        return copy;
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (questCapture != null) questCapture.setActive(focused);
        audio.setPlaying(focused);
    }

    @Override protected void onPause() {
        resumed = false;
        if (questCapture != null) questCapture.setActive(false);
        audio.setPlaying(false);
        super.onPause();
    }

    @Override protected void onDestroy() {
        closeRequested = true;
        viewer.shutdown();
        if (questCapture != null) questCapture.close();
        audio.close();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        requestClose();
    }

    private void requestClose() {
        if (questCapture != null) questCapture.action(true);
        else closeRequested = true;
    }

    void finishCapture(String notice) {
        captureNotice = notice;
        closeRequested = true;
    }

    // Called from the OpenXR render thread.
    @SuppressWarnings("unused")
    private boolean isCloseRequested() {
        return closeRequested;
    }

    // Called from the OpenXR render thread.
    @SuppressWarnings("unused")
    private void onXrFocusChanged(boolean hasFocus) {
        runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            focused = hasFocus;
            if (questCapture != null) questCapture.setActive(resumed && focused && !closeRequested);
            audio.setPlaying(resumed && focused && !closeRequested);
        });
    }

    // Called from the OpenXR render thread.
    @SuppressWarnings("unused")
    private void onXrCaptureAction(boolean back) {
        runOnUiThread(() -> {
            if (!isFinishing() && !isDestroyed() && !closeRequested) questCapture.action(back);
        });
    }

    @SuppressWarnings("unused")
    private void onXrHeadPose(long monotonicNanos, float x, float y, float z, float w, float px, float py, float pz) {
        questCapture.recordPose(monotonicNanos, x, y, z, w, px, py, pz);
    }

    @SuppressWarnings("unused")
    private Bitmap takeCaptureHud() {
        return questCapture.takeHud();
    }

    private void returnToBrowser(boolean useFlatViewer) {
        audio.setPlaying(false);
        if (isQuest(this)) {
            // Horizon OS restores the browser as a Home panel instead of an immersive overlay.
            var panel = new Intent(this, LibraryActivity.class).setAction(Intent.ACTION_MAIN)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (useFlatViewer) {
                copyPhoto(panel).putExtra(SHOW_FLAT_FALLBACK, true);
            }
            if (captureNotice != null) panel.putExtra(LibraryActivity.CAPTURE_NOTICE, captureNotice);
            var pending = PendingIntent.getActivity(this, 0, panel,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra("extra_launch_in_home_pending_intent", pending));
        } else if (useFlatViewer) {
            Toast.makeText(this, "OpenXR is unavailable. Opening in flat view.", Toast.LENGTH_SHORT).show();
            startActivity(copyPhoto(new Intent(this, PanoramaActivity.class)));
        }
        finish();
    }

    private Intent copyPhoto(Intent destination) {
        return destination.setData(getIntent().getData())
                .addFlags(getIntent().getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra(PanoramaActivity.FROM_PHOTO_PICKER,
                        getIntent().getBooleanExtra(PanoramaActivity.FROM_PHOTO_PICKER, false));
    }

    private native boolean runOpenXr(Bitmap left, Bitmap right, float horizontal, float upper, float lower,
                                     float centerFromHeading);

    private native boolean runOpenXrCapture();
}
