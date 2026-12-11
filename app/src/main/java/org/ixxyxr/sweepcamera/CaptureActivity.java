package org.ixxyxr.sweepcamera;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class CaptureActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final String TAG = "SweepCamera";
    private static final int CAMERA_PERMISSION = 1;
    private static final int AUDIO_PERMISSION = 2;
    private static final int ACCENT = 0xffc8caff;

    private enum State { UNAVAILABLE, OPENING, READY, CAPTURING, PROCESSING }

    private final ExecutorService processing = Executors.newSingleThreadExecutor();
    private TextureView preview;
    private TextView hint;
    private TextView directionCue;
    private ProgressBar progress;
    private Button shutter;
    private Button back;
    private Button sound;
    private CaptureSettings settings;
    private SweepCamera camera;
    private Size previewSize;
    private int sensorOrientation;
    private boolean previewIncludesSensorRotation;
    private int cameraGeneration;
    private int sweptDegrees;
    private boolean resumed;
    private boolean startWhenReady;
    private State state = State.OPENING;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
        }
        settings = new CaptureSettings(this);
        buildUi();
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::leaveCapture);
        }
        show(State.OPENING, "Opening the rear camera…");
        if (!granted(Manifest.permission.CAMERA) && saved == null) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        openCamera();
    }

    @Override protected void onPause() {
        resumed = false;
        closeCamera();
        if (state != State.PROCESSING) {
            show(State.OPENING, "Opening the rear camera…");
        }
        super.onPause();
    }

    @Override protected void onDestroy() {
        processing.shutdown();
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        leaveCapture();
    }

    private void leaveCapture() {
        if (state == State.PROCESSING) return;
        if (state == State.CAPTURING && camera != null) {
            back.setEnabled(false);
            shutter.setEnabled(false);
            camera.cancel();
        } else {
            finish();
        }
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CAMERA_PERMISSION) {
            openCamera();
        } else if (request == AUDIO_PERMISSION) {
            settings.setSound(granted(Manifest.permission.RECORD_AUDIO));
            updateSoundLabel();
            startWhenReady = true;
            startIfReady();
        }
    }

    private void openCamera() {
        if (!resumed || camera != null || !preview.isAvailable()) {
            return;
        }
        if (!granted(Manifest.permission.CAMERA)) {
            show(State.UNAVAILABLE, "Allow camera access to take a 3D panorama.");
            return;
        }
        if (state != State.PROCESSING) {
            show(State.OPENING, "Opening the rear camera…");
        }
        int generation = ++cameraGeneration;
        camera = new SweepCamera(this, preview.getSurfaceTexture(), new SweepCamera.Listener() {
            @Override public void onPreview(Size size, int orientation, boolean includesSensorRotation) {
                postCamera(generation, () -> {
                    previewSize = size;
                    sensorOrientation = orientation;
                    previewIncludesSensorRotation = includesSensorRotation;
                    configurePreview();
                });
            }

            @Override public void onReady() {
                postCamera(generation, () -> {
                    if (state != State.PROCESSING) {
                        show(State.READY, "Hold upright and tap Start.");
                        startIfReady();
                    }
                });
            }

            @Override public void onCaptureStarted() {
                postCamera(generation, () -> {
                    sweptDegrees = 0;
                    show(State.CAPTURING, "Turn slowly in either direction.");
                });
            }

            @Override public void onSweep(SweepMotion.Update update) {
                postCamera(generation, () -> {
                    sweptDegrees = update.degrees();
                    progress.setProgress(sweptDegrees);
                    shutter.setEnabled(update.canFinish());
                    directionCue.setText(update.direction() == 0 ? "↔" : update.direction() > 0 ? "→" : "←");
                    String instruction = switch (update.advice()) {
                        case FILL_GAP -> "Turn back to fill the skipped angle.";
                        case KEEP_LEVEL -> "Keep the phone level.";
                        case WAIT_FOR_POSE -> "Hold steady while the motion sensor catches up.";
                        case SLOW_DOWN -> "Turn more slowly.";
                        case RESUME_DIRECTION -> update.direction() > 0 ? "Continue towards the right."
                                : "Continue towards the left.";
                        case TURN -> update.canFinish() ? "Finish here or keep turning."
                                : "Turn slowly around the scene.";
                    };
                    if (!instruction.contentEquals(hint.getText())) {
                        hint.setText(instruction);
                    }
                });
            }

            @Override public void onFinished(SweepSession.Result result) {
                runOnUiThread(() -> {
                    if (generation == cameraGeneration && !isDestroyed()) {
                        stitch(result);
                    } else {
                        SweepSession.deleteScratch(result.directory());
                    }
                });
            }

            @Override public void onError(String message, boolean canRetry) {
                postCamera(generation, () -> {
                    if (!canRetry) {
                        closeCamera();
                    }
                    if (state != State.PROCESSING) {
                        show(canRetry ? State.READY : State.UNAVAILABLE, message);
                    }
                });
            }
        });
    }

    private void postCamera(int generation, Runnable action) {
        runOnUiThread(() -> {
            if (generation == cameraGeneration && !isDestroyed()) {
                action.run();
            }
        });
    }

    private void closeCamera() {
        ++cameraGeneration;
        if (camera != null) {
            camera.close();
            camera = null;
        }
    }

    private void shutterPressed() {
        switch (state) {
            case UNAVAILABLE -> {
                if (granted(Manifest.permission.CAMERA)) {
                    openCamera();
                } else {
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA_PERMISSION);
                }
            }
            case READY -> {
                if (settings.sound() && !granted(Manifest.permission.RECORD_AUDIO)) {
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO_PERMISSION);
                } else {
                    startSweep();
                }
            }
            case CAPTURING -> {
                shutter.setEnabled(false);
                back.setEnabled(false);
                camera.finish();
            }
            default -> {}
        }
    }

    private void startSweep() {
        if (camera != null) {
            shutter.setEnabled(false);
            camera.begin(settings.sound() && granted(Manifest.permission.RECORD_AUDIO), settings.lockExposure());
        }
    }

    private void startIfReady() {
        if (startWhenReady && resumed && state == State.READY) {
            startWhenReady = false;
            startSweep();
        }
    }

    private void stitch(SweepSession.Result result) {
        boolean exportRecording = settings.saveTestRecording();
        show(State.PROCESSING, exportRecording ? "Saving the test recording…" : "Stitching the two panoramas…");
        processing.execute(() -> {
            boolean recordingSaved = false;
            if (exportRecording) {
                try {
                    PhotoStore.saveCaptureArchive(getApplicationContext(), result);
                    recordingSaved = true;
                } catch (IOException | RuntimeException error) {
                    Log.e(TAG, "Could not save test recording", error);
                }
                runOnUiThread(() -> {
                    if (!isDestroyed() && state == State.PROCESSING) {
                        hint.setText("Stitching the two panoramas…");
                    }
                });
            }
            String recordingStatus = !exportRecording ? "" : recordingSaved
                    ? " Test recording saved in Downloads." : " The test recording could not be saved.";
            try {
                Uri uri = PhotoStore.save(getApplicationContext(), result, percent ->
                        runOnUiThread(() -> {
                            if (!isDestroyed() && state == State.PROCESSING) {
                                progress.setProgress(percent);
                            }
                        }));
                runOnUiThread(() -> {
                    if (!isDestroyed()) {
                        setResult(RESULT_OK, new Intent().setData(uri)
                                .putExtra(LibraryActivity.CAPTURE_NOTICE, "Panorama saved." + recordingStatus));
                        finish();
                    }
                });
            } catch (IOException | RuntimeException error) {
                Log.e(TAG, "Could not save panorama", error);
                String details = error instanceof IOException && error.getMessage() != null
                        ? error.getMessage() : "The panorama could not be saved.";
                runOnUiThread(() -> {
                    if (!isDestroyed()) {
                        show(camera != null ? State.READY : State.UNAVAILABLE, details + recordingStatus);
                    }
                });
            }
        });
    }

    private void show(State next, String message) {
        state = next;
        boolean ready = next == State.READY;
        boolean recording = next == State.CAPTURING;
        boolean busy = next == State.PROCESSING;
        hint.setText(message);
        shutter.setText(switch (next) {
            case READY -> "Start";
            case CAPTURING -> "Finish";
            case PROCESSING -> "Saving";
            case OPENING -> "Opening";
            case UNAVAILABLE -> granted(Manifest.permission.CAMERA) ? "Retry" : "Allow";
        });
        shutter.setContentDescription(switch (next) {
            case READY -> "Start panorama";
            case CAPTURING -> "Finish panorama";
            case PROCESSING -> "Saving panorama";
            case OPENING -> "Opening the camera";
            case UNAVAILABLE -> granted(Manifest.permission.CAMERA) ? "Retry camera" : "Allow camera access";
        });
        shutter.setEnabled(ready || (recording && sweptDegrees >= 30) || next == State.UNAVAILABLE);
        back.setText(recording ? "Cancel" : "Library");
        back.setEnabled(!busy);
        directionCue.setVisibility(recording ? View.VISIBLE : View.GONE);
        directionCue.setText("↔");
        progress.setVisibility(recording || busy ? View.VISIBLE : View.GONE);
        progress.setMax(recording ? 360 : 100);
        progress.setProgress(0);
        sound.setVisibility(ready ? View.VISIBLE : View.INVISIBLE);
        updateSoundLabel();
    }

    private boolean granted(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void updateSoundLabel() {
        sound.setText(settings.sound() ? "Sound on" : "Sound off");
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xad000000, 0x00000000}));
        back = button("Library");
        back.setOnClickListener(v -> leaveCapture());
        header.addView(back, new LinearLayout.LayoutParams(dp(96), dp(48)));
        header.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        sound = button("Sound on");
        sound.setOnClickListener(v -> {
            settings.setSound(!settings.sound());
            updateSoundLabel();
        });
        header.addView(sound, new LinearLayout.LayoutParams(dp(104), dp(48)));
        root.addView(header, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        directionCue = new TextView(this);
        directionCue.setTextColor(Color.WHITE);
        directionCue.setTextSize(30);
        directionCue.setGravity(Gravity.CENTER);
        directionCue.setBackground(badge(0x990f131d, 24));
        directionCue.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        root.addView(directionCue, new FrameLayout.LayoutParams(dp(88), dp(48), Gravity.CENTER));

        LinearLayout panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(dp(24), dp(28), dp(24), dp(14));
        panel.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0xed000000, 0xff111411}));
        FrameLayout.LayoutParams panelLayout = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        root.addView(panel, panelLayout);
        hint = new TextView(this);
        hint.setTextColor(Color.WHITE);
        hint.setTextSize(16);
        hint.setGravity(Gravity.CENTER);
        hint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(hint, new LinearLayout.LayoutParams(-1, -2));
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(ACCENT));
        var progressLayout = new LinearLayout.LayoutParams(-1, dp(10));
        progressLayout.topMargin = dp(8);
        panel.addView(progress, progressLayout);

        shutter = button("Start");
        shutter.setBackground(badge(ACCENT, 40));
        shutter.setBackgroundTintList(new ColorStateList(new int[][]{
                new int[]{android.R.attr.state_enabled}, new int[0]},
                new int[]{ACCENT, 0xff76798b}));
        shutter.setTextColor(0xff181b28);
        shutter.setOnClickListener(v -> shutterPressed());
        var shutterLayout = new LinearLayout.LayoutParams(dp(76), dp(76));
        shutterLayout.topMargin = dp(14);
        panel.addView(shutter, shutterLayout);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                header.setPadding(dp(16) + safe.left, dp(10) + safe.top, dp(16) + safe.right, dp(10));
                panel.setPadding(dp(24) + safe.left, dp(28), dp(24) + safe.right, dp(14) + safe.bottom);
            } else {
                header.setPadding(dp(16), dp(10) + insets.getSystemWindowInsetTop(), dp(16), dp(10));
                panel.setPadding(dp(24), dp(28), dp(24), dp(14) + insets.getSystemWindowInsetBottom());
            }
            return insets;
        });
        setContentView(root);
    }

    private GradientDrawable badge(int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }

    private Button button(String label) {
        Button button = new Button(this);
        button.setAllCaps(false);
        button.setText(label);
        button.setTextColor(Color.WHITE);
        button.setBackground(badge(0xc01b1e2c, 16));
        return button;
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + .5f);
    }

    private void configurePreview() {
        if (previewSize == null || preview.getWidth() == 0 || preview.getHeight() == 0) {
            return;
        }
        int displayRotation = switch (preview.getDisplay().getRotation()) {
            case Surface.ROTATION_90 -> 90;
            case Surface.ROTATION_180 -> 180;
            case Surface.ROTATION_270 -> 270;
            default -> 0;
        };
        int appliedRotation = previewIncludesSensorRotation ? sensorOrientation : 0;
        int rotation = (sensorOrientation - appliedRotation - displayRotation + 360) % 360;
        float viewWidth = preview.getWidth();
        float viewHeight = preview.getHeight();
        boolean bufferSwapped = appliedRotation % 180 != 0;
        float w = bufferSwapped ? previewSize.getHeight() : previewSize.getWidth();
        float h = bufferSwapped ? previewSize.getWidth() : previewSize.getHeight();
        boolean swap = rotation == 90 || rotation == 270;
        float scale = Math.max(viewWidth / (swap ? h : w), viewHeight / (swap ? w : h));
        float[] source = {0, 0, viewWidth, 0, 0, viewHeight};
        float[] target = {-w / 2, -h / 2, w / 2, -h / 2, -w / 2, h / 2};
        Matrix rotated = new Matrix();
        rotated.postRotate(rotation);
        rotated.postScale(scale, scale);
        rotated.postTranslate(viewWidth / 2, viewHeight / 2);
        rotated.mapPoints(target);
        Matrix transform = new Matrix();
        transform.setPolyToPoly(source, 0, target, 0, 3);
        preview.setTransform(transform);
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture surface, int width, int height) {
        openCamera();
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int width, int height) {
        configurePreview();
    }

    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
        closeCamera();
        return true;
    }

    @Override public void onSurfaceTextureUpdated(SurfaceTexture surface) {}
}
