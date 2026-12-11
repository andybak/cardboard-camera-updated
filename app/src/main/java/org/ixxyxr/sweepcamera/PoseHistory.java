package org.ixxyxr.sweepcamera;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

final class PoseHistory implements SensorEventListener {
    private final SensorManager manager;
    private final PoseTimeline timeline;
    private final float[] quaternion = new float[4];
    private HandlerThread thread;
    private SweepImu imu;
    private volatile boolean active;

    PoseHistory(SensorManager manager, int sensorOrientation) {
        this.manager = manager;
        timeline = new PoseTimeline(sensorOrientation);
    }

    boolean start() {
        thread = new HandlerThread("Sweep orientation");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        Sensor acceleration = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        Sensor gyroscope = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        if (acceleration != null && gyroscope != null
                && manager.registerListener(this, acceleration, SensorManager.SENSOR_DELAY_GAME, handler)
                && manager.registerListener(this, gyroscope, SensorManager.SENSOR_DELAY_GAME, handler)) {
            imu = new SweepImu();
            active = true;
            return true;
        }
        manager.unregisterListener(this);
        if (register(Sensor.TYPE_GAME_ROTATION_VECTOR, handler) || register(Sensor.TYPE_ROTATION_VECTOR, handler)) {
            active = true;
            return true;
        }
        close();
        return false;
    }

    private boolean register(int type, Handler handler) {
        Sensor sensor = manager.getDefaultSensor(type);
        return sensor != null && manager.registerListener(this, sensor, 10_000, handler);
    }

    void close() {
        active = false;
        manager.unregisterListener(this);
        timeline.clear();
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
    }

    PoseTimeline.Pose at(long time, long callbackNow) {
        return imu == null ? timeline.at(time) : timeline.latestForFrame(time, callbackNow);
    }

    @Override public void onSensorChanged(SensorEvent event) {
        if (!active) return;
        if (imu == null) {
            SensorManager.getQuaternionFromVector(quaternion, event.values);
            timeline.add(event.timestamp,
                    new PoseTimeline.Quaternion(quaternion[0], quaternion[1], quaternion[2], quaternion[3]));
        } else {
            float[] values = event.values;
            if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                imu.accelerometer(values[0], values[1], values[2]);
            } else if (event.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
                imu.gyro(values[0], values[1], values[2], event.timestamp);
            }
            var orientation = imu.orientation();
            if (orientation != null) timeline.add(SystemClock.elapsedRealtimeNanos(), orientation);
        }
    }

    @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
}
