package com.roadsense.collector.sensor;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;

import com.roadsense.collector.RecordingConfig;
import com.roadsense.collector.session.RecordingSession;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * 加速度計 + 陀螺儀（角速度）+ 羅盤。在自己的 HandlerThread 收資料，session 不為 null 時才寫檔。
 */
public class ImuRecorder implements SensorEventListener {

    /** 即時統計（不可變）。 */
    public static final class Stats {
        public final int accHz;
        public final int gyroHz;
        /** 過去 1 秒 |a| 的標準差 (m/s²)，即去重力後的震動強度近似值。 */
        public final float vibrationRms;
        public final boolean hasGyro;
        /** 後鏡頭朝向（磁北 0、東 90）；沒有羅盤或還沒有資料時為 null。 */
        public final Float headingDeg;

        public Stats(int accHz, int gyroHz, float vibrationRms, boolean hasGyro, Float headingDeg) {
            this.accHz = accHz;
            this.gyroHz = gyroHz;
            this.vibrationRms = vibrationRms;
            this.hasGyro = hasGyro;
            this.headingDeg = headingDeg;
        }
    }

    private final SensorManager sensorManager;
    private final Sensor accelerometer;
    private final Sensor gyroscope;
    private final Sensor magnetometer;
    private final Sensor rotationVector;
    private final MutableLiveData<Stats> stats;

    private HandlerThread thread;
    private volatile RecordingSession session;

    // 統計視窗（只在 sensor 執行緒存取）
    private long windowStartNs = 0L;
    private int accCount = 0;
    private int gyroCount = 0;
    private double magSum = 0.0;
    private double magSqSum = 0.0;

    // 羅盤（只在 sensor 執行緒存取）
    private final float[] rotationMatrix = new float[9];
    private Float heading;

    public ImuRecorder(Context context) {
        sensorManager = context.getSystemService(SensorManager.class);
        accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
        magnetometer = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD);
        rotationVector = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
        stats = new MutableLiveData<>(new Stats(0, 0, 0f, gyroscope != null, null));
    }

    public LiveData<Stats> getStats() {
        return stats;
    }

    public void setSession(RecordingSession session) {
        this.session = session;
    }

    public void start() {
        if (thread != null) return;
        thread = new HandlerThread("imu");
        thread.start();
        Handler handler = new Handler(thread.getLooper());
        if (accelerometer != null) {
            sensorManager.registerListener(this, accelerometer, RecordingConfig.IMU_SAMPLING_PERIOD_US, handler);
        }
        if (gyroscope != null) {
            sensorManager.registerListener(this, gyroscope, RecordingConfig.IMU_SAMPLING_PERIOD_US, handler);
        }
        if (magnetometer != null) {
            sensorManager.registerListener(this, magnetometer, RecordingConfig.COMPASS_SAMPLING_PERIOD_US, handler);
        }
        if (rotationVector != null) {
            sensorManager.registerListener(this, rotationVector, RecordingConfig.COMPASS_SAMPLING_PERIOD_US, handler);
        }
    }

    public void stop() {
        sensorManager.unregisterListener(this);
        if (thread != null) {
            thread.quitSafely();
            thread = null;
        }
        windowStartNs = 0L;
        heading = null;
        stats.postValue(new Stats(0, 0, 0f, gyroscope != null, null));
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        float[] v = event.values;
        RecordingSession s = session;
        if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
            if (s != null) s.acc.writeLine(xyzRow(s, event));
            double mag = Math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
            magSum += mag;
            magSqSum += mag * mag;
            accCount++;
        } else if (event.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            if (s != null) s.gyro.writeLine(xyzRow(s, event));
            gyroCount++;
        } else if (event.sensor.getType() == Sensor.TYPE_ROTATION_VECTOR) {
            heading = cameraHeading(v);
        } else if (event.sensor.getType() == Sensor.TYPE_MAGNETIC_FIELD) {
            if (s != null) {
                String h = heading != null ? String.format(Locale.US, "%.1f", heading) : "";
                s.compass.writeLine(s.time(event.timestamp) + "," + h + "," + v[0] + "," + v[1] + "," + v[2]
                        + "," + event.accuracy + "," + event.timestamp);
            }
        }
        updateWindow(event.timestamp);
    }

    private static String xyzRow(RecordingSession s, SensorEvent e) {
        return s.time(e.timestamp) + "," + e.values[0] + "," + e.values[1] + "," + e.values[2] + "," + e.timestamp;
    }

    /**
     * 後鏡頭（機身 -Z 軸）投影到水平面後的方位角。用鏡頭方向而不是手機頂端，
     * 手機直立或傾斜在支架上時才等於行進方向。
     */
    private float cameraHeading(float[] rotation) {
        SensorManager.getRotationMatrixFromVector(rotationMatrix, rotation);
        double east = -rotationMatrix[2];
        double north = -rotationMatrix[5];
        double deg = Math.toDegrees(Math.atan2(east, north)) + 360.0;
        return (float) (Math.round(deg * 10) / 10.0 % 360.0); // 先四捨五入再取餘數，避免出現 360.0
    }

    private void updateWindow(long nowNs) {
        if (windowStartNs == 0L) {
            windowStartNs = nowNs;
            return;
        }
        long elapsedNs = nowNs - windowStartNs;
        if (elapsedNs < RecordingConfig.STATS_WINDOW_MS * 1_000_000L) return;
        double seconds = elapsedNs / 1e9;
        double rms = 0.0;
        if (accCount > 1) {
            double mean = magSum / accCount;
            rms = Math.sqrt(Math.max(0.0, magSqSum / accCount - mean * mean));
        }
        stats.postValue(new Stats(
                (int) (accCount / seconds),
                (int) (gyroCount / seconds),
                (float) rms,
                gyroscope != null,
                heading));
        windowStartNs = nowNs;
        accCount = 0;
        gyroCount = 0;
        magSum = 0.0;
        magSqSum = 0.0;
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    public JSONObject describe() {
        JSONObject o = new JSONObject();
        try {
            o.put("accelerometer", accelerometer != null ? sensorJson(accelerometer) : JSONObject.NULL);
            o.put("gyroscope", gyroscope != null ? sensorJson(gyroscope) : JSONObject.NULL);
            o.put("magnetometer", magnetometer != null ? sensorJson(magnetometer) : JSONObject.NULL);
            o.put("rotation_vector", rotationVector != null ? sensorJson(rotationVector) : JSONObject.NULL);
        } catch (JSONException ignored) {
        }
        return o;
    }

    private static JSONObject sensorJson(Sensor s) throws JSONException {
        JSONObject o = new JSONObject();
        o.put("name", s.getName());
        o.put("vendor", s.getVendor());
        o.put("resolution", (double) s.getResolution());
        o.put("max_range", (double) s.getMaximumRange());
        o.put("min_delay_us", s.getMinDelay());
        return o;
    }
}
