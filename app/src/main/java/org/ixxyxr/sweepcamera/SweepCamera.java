package org.ixxyxr.sweepcamera;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.view.Surface;

import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class SweepCamera implements AutoCloseable {
    private static final long FRAME_TIMEOUT_MS = 3_000;

    private record CameraStreams(Size frame, Size preview) {}
    private record CaptureOptions(boolean sound, boolean lockExposure) {}

    interface Listener {
        void onPreview(Size preview, int sensorOrientation, boolean previewIncludesSensorRotation);
        void onReady();
        void onCaptureStarted();
        void onSweep(SweepMotion.Update update);
        void onFinished(SweepSession.Result result);
        void onError(String message, boolean canRetry);
    }

    private final Context context;
    private final SurfaceTexture texture;
    private final Listener listener;
    private final PoseTimeline headsetPoses;
    private final HandlerThread thread = new HandlerThread("Sweep camera");
    private final Handler worker;
    private final FrameClock frameClock = new FrameClock();

    private volatile boolean closed;
    private CameraDevice device;
    private CameraCaptureSession session;
    private CameraCharacteristics characteristics;
    private CameraStreams activeStreams;
    private CameraStreams planarStreams;
    private CameraStreams fallbackStreams;
    private Range<Integer> frameRate;
    private int sensorOrientation;
    private Surface preview;
    private boolean useCameraTexture;
    private boolean allowPlanarAvc;
    private CameraFrameSurface cameraTexture;
    private ImageReader reader;
    private PoseHistory poses;
    private SweepStitcher.Calibration calibration;
    private SweepSession capture;
    private CaptureOptions activeOptions;
    private CaptureOptions retryCapture;
    private String failedCapture;
    private CaptureRequest captureRequest;
    private long firstCaptureTimestamp;
    private long lastCaptureTimestamp;
    private long frameDeadlineMs;
    private long previewExposureNanos;
    private int previewIso;
    private boolean sensorTimestampIsRealtime;
    private boolean openingDevice;
    private SweepMotion.Advice lastAdvice;
    private int lastShownDegrees;

    SweepCamera(Context context, SurfaceTexture texture, Listener listener) {
        this(context, texture, null, listener);
    }

    SweepCamera(Context context, PoseTimeline headsetPoses, Listener listener) {
        this(context, null, headsetPoses, listener);
    }

    private SweepCamera(Context context, SurfaceTexture texture, PoseTimeline headsetPoses, Listener listener) {
        this.context = context.getApplicationContext();
        this.texture = texture;
        this.listener = listener;
        this.headsetPoses = headsetPoses;
        useCameraTexture = texture != null;
        // Keep each headset pose paired with its own image across the vendor's camera and codec clocks.
        allowPlanarAvc = headsetPoses == null;
        thread.start();
        worker = new Handler(thread.getLooper());
        worker.post(this::open);
    }

    @SuppressLint("MissingPermission")
    private void open() {
        if (closed) {
            return;
        }
        try {
            CameraManager manager = context.getSystemService(CameraManager.class);
            String cameraId = null;
            float widest = Float.POSITIVE_INFINITY;
            int priority = 0;
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                if (headsetPoses != null) {
                    int candidate = QuestCamera.priority(info);
                    if (candidate <= priority) continue;
                    StreamConfigurationMap streams = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (streams == null) continue;
                    Size[] sizes = streams.getOutputSizes(ImageFormat.YUV_420_888);
                    Size size = chooseSize(sizes, 1728, 1728, 1);
                    var mount = QuestCamera.mount(info);
                    if (size == null || mount == null || QuestCamera.calibration(info, size, null) == null) continue;
                    cameraId = id;
                    priority = candidate;
                    characteristics = info;
                    headsetPoses.setCameraMount(mount);
                    activeStreams = new CameraStreams(size, null);
                    Size smaller = chooseSize(sizes, 1280, 960, 4.0 / 3);
                    fallbackStreams = smaller == null || smaller.equals(size) ? null : new CameraStreams(smaller, null);
                    continue;
                }
                if (!Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(
                        info.get(CameraCharacteristics.LENS_FACING))) {
                    continue;
                }
                StreamConfigurationMap streams = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if (streams == null) {
                    continue;
                }
                float ratio = focalOverWidth(info);
                if (cameraId != null && ratio >= widest) continue;
                CameraStreams initial = selectOriginalStreams(streams, ratio, false);
                CameraStreams planar = selectOriginalStreams(streams, ratio, true);
                if (planar == null) planar = selectStreams(streams, 1920, 1080);
                if (initial == null) initial = planar;
                if (initial == null) {
                    continue;
                }
                cameraId = id;
                widest = ratio;
                characteristics = info;
                activeStreams = initial;
                planarStreams = planar;
                CameraStreams smaller = selectStreams(streams, 1280, 720);
                if (smaller != null && smaller.equals(planar)) {
                    smaller = selectStreams(streams, 960, 720);
                }
                fallbackStreams = smaller != null && smaller.equals(planar) ? null : smaller;
            }
            if (cameraId == null) {
                fail(headsetPoses == null ? "No supported rear camera was found."
                        : "No calibrated passthrough camera was found. Check camera access and passthrough.", false);
                return;
            }
            frameRate = selectFps(characteristics.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES));
            Integer mount = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = mount == null ? 90 : mount;
            sensorTimestampIsRealtime = Integer.valueOf(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME)
                    .equals(characteristics.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE));
            if (headsetPoses == null) {
                SensorManager sensors = context.getSystemService(SensorManager.class);
                poses = new PoseHistory(sensors, sensorOrientation);
                if (!poses.start()) {
                    fail("This phone has no usable rotation sensor.", false);
                    return;
                }
            } else {
                Log.i("SweepCamera", "Opening headset camera " + cameraId + " at " + activeStreams.frame());
            }
            openingDevice = true;
            manager.openCamera(cameraId, deviceCallback, worker);
        } catch (CameraAccessException | RuntimeException error) {
            openingDevice = false;
            Log.w("SweepCamera", "Could not open the sweep camera", error);
            fail(headsetPoses == null ? "The rear camera could not be opened."
                    : "The headset camera could not be opened.", false);
        }
    }

    private final CameraDevice.StateCallback deviceCallback = new CameraDevice.StateCallback() {
        @Override public void onOpened(CameraDevice camera) {
            openingDevice = false;
            if (closed) {
                camera.close();
                thread.quitSafely();
                return;
            }
            device = camera;
            configureStreams();
        }

        @Override public void onDisconnected(CameraDevice camera) {
            deviceLost(camera, "The camera disconnected.");
        }

        @Override public void onError(CameraDevice camera, int code) {
            deviceLost(camera, "The camera is unavailable. Close other camera apps and try again.");
        }
    };

    private void configureStreams() {
        if (closed) {
            return;
        }
        try {
            Size imageSize = activeStreams.frame();
            Size viewSize = activeStreams.preview();
            if (useCameraTexture) {
                double scale = Math.min((double) viewSize.getWidth() / imageSize.getWidth(),
                        (double) viewSize.getHeight() / imageSize.getHeight());
                viewSize = new Size((int) Math.round(imageSize.getWidth() * scale),
                        (int) Math.round(imageSize.getHeight() * scale));
            }
            calibration = headsetPoses == null ? calibration(characteristics, imageSize, null, null)
                    : QuestCamera.calibration(characteristics, imageSize, null);
            if (texture != null) {
                texture.setDefaultBufferSize(viewSize.getWidth(), viewSize.getHeight());
                preview = new Surface(texture);
            }
            List<OutputConfiguration> outputs;
            if (useCameraTexture) {
                cameraTexture = new CameraFrameSurface(preview, imageSize, viewSize, worker, this::frameAvailable);
                OutputConfiguration cameraOutput = new OutputConfiguration(cameraTexture.cameraSurface());
                if (Build.VERSION.SDK_INT >= 33) {
                    cameraOutput.setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_SENSOR);
                }
                outputs = Collections.singletonList(cameraOutput);
            } else {
                reader = ImageReader.newInstance(imageSize.getWidth(), imageSize.getHeight(), ImageFormat.YUV_420_888, 3);
                reader.setOnImageAvailableListener(this::frameAvailable, worker);
                OutputConfiguration image = new OutputConfiguration(reader.getSurface());
                if (Build.VERSION.SDK_INT >= 33) {
                    image.setTimestampBase(OutputConfiguration.TIMESTAMP_BASE_SENSOR);
                }
                outputs = preview == null ? Collections.singletonList(image)
                        : Arrays.asList(new OutputConfiguration(preview), image);
            }
            // The planar path sends Camera2 buffers directly to the TextureView.
            if (viewSize != null) listener.onPreview(viewSize, sensorOrientation, !useCameraTexture);
            var configuration = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    outputs, worker::post, sessionCallback);
            List<CaptureRequest.Key<?>> sessionKeys = characteristics.getAvailableSessionKeys();
            if (frameRate != null && sessionKeys != null && sessionKeys.contains(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE)) {
                var parameters = device.createCaptureRequest(requestTemplate());
                parameters.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, frameRate);
                configuration.setSessionParameters(parameters.build());
            }
            device.createCaptureSession(configuration);
        } catch (IOException | CameraAccessException | RuntimeException error) {
            retryStreams(error);
        }
    }

    private void retryStreams(Exception error) {
        if (useCameraTexture) {
            usePlanarCamera(error);
            return;
        }
        releaseStreams();
        if (fallbackStreams == null) {
            fail("This camera could not run the preview and capture streams together.", false);
            return;
        }
        activeStreams = fallbackStreams;
        fallbackStreams = null;
        worker.post(this::configureStreams);
    }

    private void usePlanarCamera(Exception error) {
        Log.w("SweepCamera", "Camera texture path failed. Reopening with planar capture.", error);
        useCameraTexture = false;
        if (capture != null) {
            if (capture.hasFrames()) {
                failedCapture = "The surface recording stopped. Start a new sweep.";
            } else {
                retryCapture = activeOptions;
            }
            capture.discard();
            capture = null;
        }
        activeOptions = null;
        captureRequest = null;
        if (session != null) {
            session.close();
            session = null;
        }
        releaseStreams();
        activeStreams = planarStreams;
        if (activeStreams == null) {
            fail("This camera has no supported capture stream.", false);
            return;
        }
        worker.post(this::configureStreams);
    }

    private void releaseStreams() {
        if (cameraTexture != null) {
            cameraTexture.close();
            cameraTexture = null;
        }
        if (reader != null) {
            reader.close();
            reader = null;
        }
        if (preview != null) {
            preview.release();
            preview = null;
        }
    }

    private void deviceLost(CameraDevice camera, String message) {
        openingDevice = false;
        camera.close();
        if (closed) {
            thread.quitSafely();
        } else {
            fail(message, false);
        }
    }

    private final CameraCaptureSession.StateCallback sessionCallback = new CameraCaptureSession.StateCallback() {
        @Override public void onConfigured(CameraCaptureSession configured) {
            if (closed) {
                configured.close();
                return;
            }
            session = configured;
            try {
                repeat(false, false);
                CameraFrameSurface waiting = cameraTexture;
                if (waiting != null) {
                    worker.postDelayed(() -> {
                        if (!closed && cameraTexture == waiting && waiting.timestamp() == Long.MIN_VALUE) {
                            usePlanarCamera(new IOException("The camera did not deliver preview textures."));
                        }
                    }, FRAME_TIMEOUT_MS);
                }
                if (retryCapture != null) {
                    CaptureOptions options = retryCapture;
                    retryCapture = null;
                    beginCapture(options);
                } else if (failedCapture != null) {
                    listener.onError(failedCapture, true);
                    failedCapture = null;
                } else {
                    listener.onReady();
                }
            } catch (CameraAccessException | RuntimeException error) {
                if (useCameraTexture) {
                    usePlanarCamera(error);
                } else {
                    fail("The camera preview could not be started.", false);
                }
            }
        }

        @Override public void onConfigureFailed(CameraCaptureSession configured) {
            configured.close();
            if (!closed) {
                retryStreams(new IOException("The camera rejected the configured outputs."));
            }
        }
    };

    void begin(boolean sound, boolean exposureLock) {
        worker.post(() -> beginCapture(new CaptureOptions(sound, exposureLock)));
    }

    private void beginCapture(CaptureOptions options) {
        if (closed || capture != null || session == null) return;
        try {
            firstCaptureTimestamp = Long.MAX_VALUE;
            lastCaptureTimestamp = Long.MIN_VALUE;
            captureRequest = repeat(true, options.lockExposure());
            boolean exposureLocked = Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_OFF)
                    .equals(captureRequest.get(CaptureRequest.CONTROL_AE_MODE))
                    || Boolean.TRUE.equals(captureRequest.get(CaptureRequest.CONTROL_AE_LOCK));
            capture = new SweepSession(context, calibration, cameraTexture, allowPlanarAvc,
                    options.sound(), exposureLocked);
            activeOptions = options;
            CaptureRequest waiting = captureRequest;
            frameDeadlineMs = SystemClock.uptimeMillis() + FRAME_TIMEOUT_MS;
            worker.postDelayed(() -> watchCaptureDelivery(waiting), FRAME_TIMEOUT_MS);
            lastAdvice = null;
            lastShownDegrees = -1;
            listener.onCaptureStarted();
        } catch (SweepSession.VideoRecordingUnavailable error) {
            retryCapture = options;
            usePlanarCamera(error);
        } catch (IOException error) {
            fail(error.getMessage(), true);
        } catch (CameraAccessException | RuntimeException error) {
            if (useCameraTexture) {
                retryCapture = options;
                usePlanarCamera(error);
            } else {
                fail("The camera could not begin the sweep.", true);
            }
        }
    }

    private void watchCaptureDelivery(CaptureRequest request) {
        if (closed || capture == null || captureRequest != request) return;
        long remaining = frameDeadlineMs - SystemClock.uptimeMillis();
        if (remaining > 0) {
            worker.postDelayed(() -> watchCaptureDelivery(request), remaining);
        } else if (cameraTexture != null) {
            usePlanarCamera(new IOException("The camera stopped delivering sweep textures."));
        } else {
            fail("The camera stopped delivering sweep frames. Start a new sweep.", true);
        }
    }

    void finish() {
        worker.post(this::finishCapture);
    }

    void cancel() {
        worker.post(() -> {
            retryCapture = null;
            if (!closed && capture != null) {
                capture.discard();
                capture = null;
                resetExposure();
                listener.onReady();
            }
        });
    }

    private void finishCapture() {
        if (closed || capture == null) {
            return;
        }
        SweepSession completed = capture;
        capture = null;
        SweepSession.Result result;
        try {
            result = completed.finish();
        } catch (SweepSession.VideoRecordingUnavailable error) {
            completed.discard();
            if (useCameraTexture) {
                failedCapture = "The surface recording could not be saved. Start a new sweep.";
                usePlanarCamera(error);
            } else {
                retryWithJpeg(error);
            }
            return;
        } catch (IOException error) {
            completed.discard();
            fail(error.getMessage(), true);
            return;
        }
        resetExposure();
        listener.onFinished(result);
    }

    private void frameAvailable(ImageReader source) {
        if (source != reader || closed) {
            return;
        }
        try (Image image = source.acquireLatestImage()) {
            if (image == null || closed) {
                return;
            }
            captureFrame(image, image.getTimestamp());
        } catch (SweepSession.VideoRecordingUnavailable error) {
            if (!closed) retryWithJpeg(error);
        } catch (IOException | RuntimeException error) {
            if (!closed) {
                fail(error instanceof IOException ? error.getMessage() : "A camera frame could not be read.", true);
            }
        }
    }

    private void retryWithJpeg(IOException error) {
        Log.w("SweepCamera", "Planar AVC recording failed. The next sweep will use JPEG frames.", error);
        allowPlanarAvc = false;
        fail("The video encoder stopped. Start a new sweep.", true);
    }

    private void frameAvailable(CameraFrameSurface source) {
        if (source != cameraTexture || closed) return;
        try {
            if (source.updatePreview()) captureFrame(null, source.timestamp());
        } catch (IOException | RuntimeException error) {
            if (!closed) usePlanarCamera(error);
        }
    }

    private void captureFrame(Image image, long timestamp) throws IOException {
        if (capture == null || timestamp < firstCaptureTimestamp || timestamp <= lastCaptureTimestamp) return;
        lastCaptureTimestamp = timestamp;
        frameDeadlineMs = SystemClock.uptimeMillis() + FRAME_TIMEOUT_MS;
        long callbackNow = SystemClock.elapsedRealtimeNanos();
        long exposureTime = frameClock.exposureCenter(timestamp, sensorTimestampIsRealtime, callbackNow, System.nanoTime());
        PoseTimeline.Pose pose = headsetPoses == null ? poses.at(exposureTime, callbackNow) : headsetPoses.at(exposureTime);
        boolean firstHeadsetFrame = headsetPoses != null && !capture.hasFrames();
        SweepMotion.Update update = capture.add(image, pose);
        if (firstHeadsetFrame && update.takeFrame()) Log.i("SweepCamera", "Recorded the first tracked headset camera frame");
        if (update.degrees() != lastShownDegrees || update.advice() != lastAdvice) {
            listener.onSweep(update);
            lastShownDegrees = update.degrees();
            lastAdvice = update.advice();
        }
        if (update.complete()) finishCapture();
    }

    private final CameraCaptureSession.CaptureCallback timing = new CameraCaptureSession.CaptureCallback() {
        @Override public void onCaptureStarted(CameraCaptureSession session, CaptureRequest request,
                                               long timestamp, long frameNumber) {
            if (closed || session != SweepCamera.this.session) return;
            if (!sensorTimestampIsRealtime) {
                frameClock.observeCameraArrival(timestamp, SystemClock.elapsedRealtimeNanos());
            }
            if (captureRequest != null && request.getTag() == captureRequest.getTag()
                    && firstCaptureTimestamp == Long.MAX_VALUE) {
                firstCaptureTimestamp = timestamp;
            }
        }

        @Override public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request,
                                                 TotalCaptureResult result) {
            if (closed || session != SweepCamera.this.session) return;
            Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
            Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Long readout = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
            if (timestamp != null) {
                frameClock.rememberExposure(timestamp, exposure == null ? 0 : exposure, readout == null ? 0 : readout);
            }
            if (capture == null && !Boolean.TRUE.equals(request.get(CaptureRequest.CONTROL_AE_LOCK))
                    && !Integer.valueOf(CaptureRequest.CONTROL_AE_MODE_OFF)
                            .equals(request.get(CaptureRequest.CONTROL_AE_MODE))) {
                Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
                previewExposureNanos = exposure == null ? 0 : exposure;
                previewIso = iso == null ? 0 : iso;
            }
            Float focal = result.get(CaptureResult.LENS_FOCAL_LENGTH);
            if (capture == null && headsetPoses != null) {
                var updated = QuestCamera.calibration(characteristics, activeStreams.frame(),
                        result.get(CaptureResult.SCALER_CROP_REGION));
                if (updated != null) calibration = updated;
            } else if (capture == null && focal != null && focal > 0) {
                calibration = calibration(characteristics, activeStreams.frame(), focal, result.get(CaptureResult.SCALER_CROP_REGION));
            }
        }
    };

    private int requestTemplate() {
        return headsetPoses == null ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW;
    }

    private CaptureRequest repeat(boolean takingSweep, boolean exposureLock) throws CameraAccessException {
        CaptureRequest.Builder request = device.createCaptureRequest(requestTemplate());
        request.setTag(new Object());
        if (cameraTexture != null) {
            request.addTarget(cameraTexture.cameraSurface());
        } else {
            if (preview != null) request.addTarget(preview);
            request.addTarget(reader.getSurface());
        }
        if (frameRate != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, frameRate);
        float[] focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        if (headsetPoses == null && focalLengths != null && focalLengths.length > 0) {
            request.set(CaptureRequest.LENS_FOCAL_LENGTH, focalLengths[0]);
        }
        int[] focusModes = characteristics.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        List<CaptureRequest.Key<?>> requestKeys = characteristics.getAvailableCaptureRequestKeys();
        if (Build.VERSION.SDK_INT >= 31 && requestKeys.contains(CaptureRequest.SCALER_ROTATE_AND_CROP)
                && contains(characteristics.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES),
                        CaptureRequest.SCALER_ROTATE_AND_CROP_NONE)) {
            request.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE);
        }
        if (requestKeys.contains(CaptureRequest.LENS_FOCUS_DISTANCE)
                && contains(focusModes, CaptureRequest.CONTROL_AF_MODE_OFF)) {
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
            Float hyperfocal = characteristics.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE);
            request.set(CaptureRequest.LENS_FOCUS_DISTANCE, hyperfocal == null ? 0f : hyperfocal);
        } else if (contains(focusModes,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        }
        boolean canLockExposure = Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE));
        if (canLockExposure) {
            request.set(CaptureRequest.CONTROL_AE_LOCK, exposureLock);
        }
        if (Boolean.TRUE.equals(characteristics.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE))) {
            request.set(CaptureRequest.CONTROL_AWB_LOCK, takingSweep);
        }
        if (contains(characteristics.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF)) {
            request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }
        if (contains(characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION),
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)) {
            request.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF);
        }
        var manual = exposureLock ? manualExposure() : null;
        if (manual != null) {
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF);
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, manual.nanos());
            request.set(CaptureRequest.SENSOR_SENSITIVITY, manual.iso());
            request.set(CaptureRequest.SENSOR_FRAME_DURATION, manual.frameNanos());
            CaptureRequest fixed = request.build();
            try {
                session.setRepeatingRequest(fixed, timing, worker);
                return fixed;
            } catch (IllegalArgumentException unsupported) {
                request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
                request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, null);
                request.set(CaptureRequest.SENSOR_SENSITIVITY, null);
                request.set(CaptureRequest.SENSOR_FRAME_DURATION, null);
            }
        }
        CaptureRequest configured = request.build();
        session.setRepeatingRequest(configured, timing, worker);
        return configured;
    }

    private CaptureCameraSettings.ManualExposure manualExposure() {
        if (!contains(characteristics.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) return null;
        Range<Integer> iso = characteristics.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> time = characteristics.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Long maximumFrame = characteristics.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION);
        if (iso == null || time == null || maximumFrame == null) return null;
        var exposure = CaptureCameraSettings.shortenExposure(previewExposureNanos, previewIso, iso.getUpper());
        return exposure != null && iso.contains(exposure.iso()) && time.contains(exposure.nanos())
                && exposure.frameNanos() <= maximumFrame ? exposure : null;
    }

    private void resetExposure() {
        activeOptions = null;
        captureRequest = null;
        previewExposureNanos = 0;
        previewIso = 0;
        if (session != null && !closed) {
            try {
                repeat(false, false);
            } catch (CameraAccessException | RuntimeException ignored) {
                // CameraDevice.StateCallback reports a camera disconnect.
            }
        }
    }

    private void fail(String message, boolean canRetry) {
        if (closed) {
            return;
        }
        if (capture != null) {
            capture.discard();
            capture = null;
        }
        if (canRetry) {
            resetExposure();
        }
        listener.onError(message, canRetry);
    }

    @Override public void close() {
        if (closed) {
            return;
        }
        closed = true;
        worker.post(() -> {
            if (capture != null) {
                capture.discard();
                capture = null;
            }
            if (poses != null) {
                poses.close();
            }
            if (session != null) {
                session.close();
            }
            if (device != null) {
                device.close();
            }
            releaseStreams();
            if (!openingDevice) {
                thread.quitSafely();
            }
        });
    }

    private static CameraStreams selectStreams(StreamConfigurationMap streams, int width, int height) {
        Size frame = chooseSize(streams.getOutputSizes(ImageFormat.YUV_420_888), width, height, 16.0 / 9);
        if (frame == null) {
            return null;
        }
        Size preview = chooseSize(streams.getOutputSizes(SurfaceTexture.class), Math.min(width, 1280), Math.min(height, 960),
                (double) frame.getWidth() / frame.getHeight());
        return preview == null ? null : new CameraStreams(frame, preview);
    }

    private static float focalOverWidth(CameraCharacteristics info) {
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        float[] focal = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        return physical != null && physical.getWidth() > 0 && focal != null && focal.length > 0 && focal[0] > 0
                ? focal[0] / physical.getWidth() : Float.POSITIVE_INFINITY;
    }

    private static CameraStreams selectOriginalStreams(StreamConfigurationMap streams, float focalOverWidth,
                                                       boolean requireYuv) {
        Size[] views = streams.getOutputSizes(SurfaceTexture.class);
        if (views == null || views.length == 0) return null;
        Size[] frames = requireYuv ? streams.getOutputSizes(ImageFormat.YUV_420_888) : views;
        if (frames == null) return null;
        List<Size> frameSizes = Arrays.asList(frames);
        Size best = null;
        for (Size view : views) {
            int width = view.getWidth();
            int height = view.getHeight();
            if (((width | height) & 1) != 0 || !CaptureCameraSettings.allowsSize(width, height, focalOverWidth)
                    || !frameSizes.contains(view)) continue;
            if (best == null || width > best.getWidth() || width == best.getWidth() && height > best.getHeight()) {
                best = view;
            }
        }
        if (best == null) return null;
        Size preview = chooseSize(views, Math.min(best.getWidth(), 1280), Math.min(best.getHeight(), 960),
                (double) best.getWidth() / best.getHeight());
        return preview == null ? null : new CameraStreams(best, preview);
    }

    private static Range<Integer> selectFps(Range<Integer>[] options) {
        if (options == null || options.length == 0) return null;
        Range<Integer> selected = options[options.length - 1];
        for (Range<Integer> candidate : options) {
            if (CaptureCameraSettings.prefersFps(candidate.getLower(), candidate.getUpper(),
                    selected.getLower(), selected.getUpper())) selected = candidate;
        }
        return selected;
    }

    private static boolean contains(int[] values, int value) {
        if (values != null) {
            for (int option : values) {
                if (option == value) {
                    return true;
                }
            }
        }
        return false;
    }

    private static Size chooseSize(Size[] options, int maxWidth, int maxHeight, double aspect) {
        if (options == null || options.length == 0) {
            return null;
        }
        Size best = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Size size : options) {
            int w = size.getWidth();
            int h = size.getHeight();
            if (w > maxWidth || h > maxHeight || (w & 1) != 0 || (h & 1) != 0) {
                continue;
            }
            double ratio = (double) w / h;
            double score = Math.log((double) w * h) - 4 * Math.abs(Math.log(ratio / aspect));
            if (score > bestScore) {
                best = size;
                bestScore = score;
            }
        }
        return best;
    }

    private static SweepStitcher.Calibration calibration(CameraCharacteristics info, Size size,
                                                          Float reportedFocal, Rect reportedCrop) {
        int w = size.getWidth();
        int h = size.getHeight();
        Rect active = reportedCrop != null && !reportedCrop.isEmpty() ? reportedCrop :
                info.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        Size full = info.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        SizeF physical = info.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        float[] lensOptions = info.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        float focal = reportedFocal != null ? reportedFocal :
                lensOptions == null || lensOptions.length == 0 ? 0 : lensOptions[0];
        double fx = w / (2 * Math.tan(Math.toRadians(34)));
        double fy = fx;
        if (active != null && !active.isEmpty() && full != null && physical != null && focal > 0
                && physical.getWidth() > 0 && physical.getHeight() > 0) {
            double streamScale = Math.max((double) w / active.width(), (double) h / active.height());
            fx = streamScale * focal * full.getWidth() / physical.getWidth();
            fy = streamScale * focal * full.getHeight() / physical.getHeight();
        }
        return new SweepStitcher.Calibration(w, h, fx, fy, (w - 1) / 2.0, (h - 1) / 2.0);
    }
}
