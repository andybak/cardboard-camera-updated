package org.ixxyxr.sweepcamera;

import android.Manifest;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

final class QuestCapture {
    private enum State { OPENING, READY, STARTING, CAPTURING, FINISHING, SAVING, UNAVAILABLE }

    private static final String TAG = "QuestCapture";
    private static final PoseTimeline.Quaternion WORLD_FROM_XR = new PoseTimeline.Quaternion(
            Math.sqrt(.5), Math.sqrt(.5), 0, 0);
    private final OpenXrActivity activity;
    private final CaptureSettings settings;
    private final PoseTimeline poses = new PoseTimeline(0);
    private final ExecutorService processing = Executors.newSingleThreadExecutor();
    private final AtomicReference<Bitmap> hud = new AtomicReference<>();
    private SweepCamera camera;
    private State state = State.OPENING;
    private int generation;
    private int sweptDegrees;
    private boolean canFinish;
    private boolean active;
    private boolean closed;
    private String lastTitle;
    private String lastControls;

    QuestCapture(OpenXrActivity activity) {
        this.activity = activity;
        settings = new CaptureSettings(activity);
        show("Opening the headset camera…", "B or Y to go back");
    }

    void recordPose(long monotonicTime, float x, float y, float z, float w, float px, float py, float pz) {
        // The stitcher uses +Z up. OpenXR uses +Y up and -Z forward.
        var orientation = WORLD_FROM_XR.times(new PoseTimeline.Quaternion(w, x, y, z));
        poses.add(monotonicTime + SystemClock.elapsedRealtimeNanos() - System.nanoTime(), orientation,
                new SweepStitcher.Vector(px, -pz, py));
    }

    Bitmap takeHud() { return hud.getAndSet(null); }

    void setActive(boolean active) {
        if (closed || active == this.active) return;
        this.active = active;
        if (active) {
            if (state != State.SAVING) openCamera();
        } else {
            stopCamera();
            poses.clear();
            if (state != State.SAVING) state = State.OPENING;
        }
    }

    void action(boolean back) {
        if (!active || closed || state == State.SAVING) return;
        if (back) {
            if (state == State.CAPTURING || state == State.STARTING || state == State.FINISHING) camera.cancel();
            else activity.finishCapture(null);
            return;
        }
        switch (state) {
            case READY -> {
                state = State.STARTING;
                boolean sound = settings.sound() && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                        == PackageManager.PERMISSION_GRANTED;
                camera.begin(sound, settings.lockExposure());
            }
            case CAPTURING -> {
                if (canFinish) {
                    state = State.FINISHING;
                    show("Finishing capture…", "");
                    camera.finish();
                }
            }
            case UNAVAILABLE -> openCamera();
            default -> {}
        }
    }

    private void openCamera() {
        if (camera != null) return;
        state = State.OPENING;
        show("Opening the headset camera…", "B or Y to go back");
        int request = ++generation;
        camera = new SweepCamera(activity, poses, new SweepCamera.Listener() {
            @Override public void onPreview(Size size, int orientation, boolean rotated) {}

            @Override public void onReady() {
                post(request, () -> ready("Look straight ahead."));
            }

            @Override public void onCaptureStarted() {
                post(request, () -> {
                    state = State.CAPTURING;
                    sweptDegrees = 0;
                    canFinish = false;
                    show("Turn slowly in either direction.", "B or Y to cancel");
                });
            }

            @Override public void onSweep(SweepMotion.Update update) {
                post(request, () -> {
                    if (state != State.CAPTURING) return;
                    sweptDegrees = update.degrees();
                    canFinish = update.canFinish();
                    String hint = switch (update.advice()) {
                        case FILL_GAP -> "Turn back to fill the skipped angle.";
                        case KEEP_LEVEL -> "Keep your head level.";
                        case WAIT_FOR_POSE -> "Hold steady while tracking catches up.";
                        case SLOW_DOWN -> "Turn more slowly.";
                        case RESUME_DIRECTION -> update.direction() > 0 ? "Keep turning right." : "Keep turning left.";
                        case TURN -> "Turn slowly around the scene.";
                    };
                    show(hint, sweptDegrees + "°   " + (canFinish ? "A or X to finish   •   " : "") + "B or Y to cancel");
                });
            }

            @Override public void onFinished(SweepSession.Result result) {
                activity.runOnUiThread(() -> {
                    if (request != generation || closed) SweepSession.deleteScratch(result.directory());
                    else save(result);
                });
            }

            @Override public void onError(String message, boolean canRetry) {
                post(request, () -> {
                    if (canRetry) ready(message);
                    else {
                        stopCamera();
                        state = State.UNAVAILABLE;
                        show(message, "A or X to retry   •   B or Y to go back");
                    }
                });
            }
        });
    }

    private void ready(String hint) {
        state = State.READY;
        show(hint, "A or X to start   •   B or Y to go back");
        Log.i(TAG, "Headset capture ready");
    }

    private void post(int request, Runnable action) {
        activity.runOnUiThread(() -> {
            if (request == generation && !closed) action.run();
        });
    }

    private void stopCamera() {
        generation++;
        if (camera != null) {
            camera.close();
            camera = null;
        }
    }

    private void save(SweepSession.Result result) {
        state = State.SAVING;
        stopCamera();
        Log.i(TAG, "Stitching " + result.frames().size() + " headset camera frames");
        show("Stitching the two panoramas…", "0%");
        processing.execute(() -> {
            boolean archive = settings.saveTestRecording();
            boolean archiveSaved = false;
            if (archive) {
                try {
                    PhotoStore.saveCaptureArchive(activity.getApplicationContext(), result);
                    archiveSaved = true;
                } catch (IOException | RuntimeException error) {
                    Log.w(TAG, "Could not save test recording", error);
                }
            }
            String notice = !archive ? "Panorama saved." : archiveSaved
                    ? "Panorama and test recording saved." : "Panorama saved. Could not save the test recording.";
            try {
                PhotoStore.save(activity.getApplicationContext(), result, percent -> activity.runOnUiThread(() -> {
                    if (!closed) show("Stitching the two panoramas…", percent + "%");
                }));
                Log.i(TAG, "Saved headset panorama");
                activity.runOnUiThread(() -> { if (!closed) activity.finishCapture(notice); });
            } catch (IOException | RuntimeException error) {
                Log.w(TAG, "Could not save headset panorama", error);
                activity.runOnUiThread(() -> {
                    if (closed) return;
                    state = State.UNAVAILABLE;
                    String message = error instanceof IOException && error.getMessage() != null
                            ? error.getMessage() : "The panorama could not be saved.";
                    show(message, "A or X to retry   •   B or Y to go back");
                });
            }
        });
    }

    private void show(String title, String controls) {
        if (title.equals(lastTitle) && controls.equals(lastControls)) return;
        lastTitle = title;
        lastControls = controls;
        Bitmap bitmap = Bitmap.createBitmap(800, 160, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xea151823);
        canvas.drawRoundRect(4, 4, 796, 156, 24, 24, paint);
        paint.setTextAlign(Paint.Align.CENTER);
        paint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        drawLine(canvas, paint, title, 70, Color.WHITE, 34);
        drawLine(canvas, paint, controls, 122, 0xffc8caff, 28);
        Bitmap replaced = hud.getAndSet(bitmap);
        if (replaced != null) replaced.recycle();
    }

    private static void drawLine(Canvas canvas, Paint paint, String text, float baseline, int color, float size) {
        paint.setColor(color);
        paint.setTextSize(size);
        paint.setTextScaleX(1);
        float width = paint.measureText(text);
        if (width > 740) paint.setTextScaleX(740 / width);
        canvas.drawText(text, 400, baseline, paint);
    }

    void close() {
        if (closed) return;
        closed = true;
        stopCamera();
        processing.shutdown();
        Bitmap pending = takeHud();
        if (pending != null) pending.recycle();
    }
}
