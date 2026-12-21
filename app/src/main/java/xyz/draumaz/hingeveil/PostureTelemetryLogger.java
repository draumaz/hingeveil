package xyz.draumaz.hingeveil;

import android.content.Context;
import android.graphics.Rect;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * On-demand 50 Hz dual-IMU + hinge + rotation + composition telemetry logger
 * for live posture analysis and ML training on Surface Duo.
 *
 * Disabled by default (zero sensor/CPU overhead until started via ADB broadcast).
 */
public final class PostureTelemetryLogger implements SensorEventListener {
    public static final String TAG = "HingeVeilTrain";
    public static final String ACTION_TELEMETRY = "xyz.draumaz.hingeveil.ACTION_TELEMETRY";
    public static final String EXTRA_ENABLED = "enabled";
    public static final String EXTRA_LABEL = "label";

    private static final int IMU_SAMPLING_PERIOD_US = 20_000; // 50 Hz
    private static final long TICK_INTERVAL_MS = 20L;
    private static final String KEY_DUO_COMPOSITION = "duo_display_composition";

    private final Context context;
    private final SensorManager sensorManager;
    private final DisplayManager displayManager;
    private final WindowManager windowManager;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private Sensor accel0;
    private Sensor accel1;
    private Sensor gyro0;
    private Sensor gyro1;

    private boolean active = false;
    private String currentLabel = "unlabeled";

    private final float[] a0 = new float[3];
    private final float[] a1 = new float[3];
    private final float[] g0 = new float[3];
    private final float[] g1 = new float[3];

    private float latestAngle = -1f;
    private float latestVelocity = 0f;
    private long lastAngleTimeMs = 0L;
    private int latestComposition = -1;
    private String latestState = "IDLE";

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            if (!active) return;
            emitRow("tick");
            handler.postDelayed(this, TICK_INTERVAL_MS);
        }
    };

    public PostureTelemetryLogger(Context context) {
        this.context = context.getApplicationContext();
        this.sensorManager = context.getSystemService(SensorManager.class);
        this.displayManager = context.getSystemService(DisplayManager.class);
        this.windowManager = context.getSystemService(WindowManager.class);
        discoverDualImus();
    }

    private void discoverDualImus() {
        if (sensorManager == null) return;
        List<Sensor> accels = new ArrayList<>();
        for (Sensor s : sensorManager.getSensorList(Sensor.TYPE_ACCELEROMETER)) {
            if (!s.isWakeUpSensor()) accels.add(s);
        }
        accels.sort(Comparator.comparing(Sensor::getName));
        for (Sensor s : accels) {
            String n = s.getName();
            if (n.contains("_0") && accel0 == null) accel0 = s;
            else if (n.contains("_1") && accel1 == null) accel1 = s;
        }
        if (accel0 == null && !accels.isEmpty()) accel0 = accels.get(0);
        if (accel1 == null && accels.size() > 1) accel1 = accels.get(1);

        List<Sensor> gyros = new ArrayList<>();
        for (Sensor s : sensorManager.getSensorList(Sensor.TYPE_GYROSCOPE)) {
            if (!s.isWakeUpSensor() && !s.getName().toLowerCase(Locale.US).contains("corrected")) {
                gyros.add(s);
            }
        }
        gyros.sort(Comparator.comparing(Sensor::getName));
        for (Sensor s : gyros) {
            String n = s.getName();
            if (n.contains("_0") && gyro0 == null) gyro0 = s;
            else if (n.contains("_1") && gyro1 == null) gyro1 = s;
        }
        if (gyro0 == null && !gyros.isEmpty()) gyro0 = gyros.get(0);
        if (gyro1 == null && gyros.size() > 1) gyro1 = gyros.get(1);
    }

    public boolean isActive() {
        return active;
    }

    public void setLabel(String label) {
        this.currentLabel = (label == null || label.trim().isEmpty())
                ? "unlabeled"
                : label.trim().replace(',', '_').replace(' ', '_');
        if (active) {
            emitRow("label");
        }
    }

    public void start(String label) {
        setLabel(label);
        if (active) {
            return;
        }
        active = true;
        latestComposition = readComposition();
        if (sensorManager != null) {
            if (accel0 != null) sensorManager.registerListener(this, accel0, IMU_SAMPLING_PERIOD_US);
            if (accel1 != null) sensorManager.registerListener(this, accel1, IMU_SAMPLING_PERIOD_US);
            if (gyro0 != null) sensorManager.registerListener(this, gyro0, IMU_SAMPLING_PERIOD_US);
            if (gyro1 != null) sensorManager.registerListener(this, gyro1, IMU_SAMPLING_PERIOD_US);
        }
        Log.i(TAG, String.format(Locale.US,
                "META accel0=%s | accel1=%s | gyro0=%s | gyro1=%s",
                sensorName(accel0), sensorName(accel1), sensorName(gyro0), sensorName(gyro1)));
        Log.i(TAG, "HEADER t_ms,label,event,angle,vel,comp,rot,w,h,state,"
                + "ax0,ay0,az0,ax1,ay1,az1,gx0,gy0,gz0,gx1,gy1,gz1");
        emitRow("start");
        handler.removeCallbacks(tickRunnable);
        handler.postDelayed(tickRunnable, TICK_INTERVAL_MS);
    }

    public void stop() {
        if (!active) return;
        emitRow("stop");
        active = false;
        handler.removeCallbacks(tickRunnable);
        if (sensorManager != null) {
            sensorManager.unregisterListener(this);
        }
    }

    public void onHingeAngle(float angleDeg, long elapsedMs) {
        if (latestAngle >= 0f && elapsedMs > lastAngleTimeMs) {
            long dt = elapsedMs - lastAngleTimeMs;
            if (dt > 0L && dt < 2000L) {
                latestVelocity = (angleDeg - latestAngle) / (float) dt;
            } else {
                latestVelocity = 0f;
            }
        }
        latestAngle = angleDeg;
        lastAngleTimeMs = elapsedMs;
        if (active) {
            emitRow("hinge");
        }
    }

    public void onCompositionChanged(int comp) {
        latestComposition = comp;
        if (active) {
            emitRow("comp");
        }
    }

    public void onControllerState(String stateName) {
        latestState = stateName != null ? stateName : "UNKNOWN";
        if (active) {
            emitRow("state");
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.values.length < 3) return;
        Sensor s = event.sensor;
        if (s == accel0) {
            a0[0] = event.values[0];
            a0[1] = event.values[1];
            a0[2] = event.values[2];
        } else if (s == accel1) {
            a1[0] = event.values[0];
            a1[1] = event.values[1];
            a1[2] = event.values[2];
        } else if (s == gyro0) {
            g0[0] = event.values[0];
            g0[1] = event.values[1];
            g0[2] = event.values[2];
        } else if (s == gyro1) {
            g1[0] = event.values[0];
            g1[1] = event.values[1];
            g1[2] = event.values[2];
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    private void emitRow(String eventName) {
        int rot = readRotation();
        int w = 0;
        int h = 0;
        try {
            if (windowManager != null) {
                Rect b = windowManager.getCurrentWindowMetrics().getBounds();
                w = b.width();
                h = b.height();
            }
        } catch (Throwable ignored) {
        }
        int comp = latestComposition >= 0 ? latestComposition : readComposition();
        long now = SystemClock.elapsedRealtime();
        Log.i(TAG, String.format(Locale.US,
                "DATA %d,%s,%s,%.2f,%.4f,%d,%d,%d,%d,%s,"
                        + "%.3f,%.3f,%.3f,%.3f,%.3f,%.3f,"
                        + "%.4f,%.4f,%.4f,%.4f,%.4f,%.4f",
                now, currentLabel, eventName, latestAngle, latestVelocity, comp, rot, w, h, latestState,
                a0[0], a0[1], a0[2], a1[0], a1[1], a1[2],
                g0[0], g0[1], g0[2], g1[0], g1[1], g1[2]));
    }

    private int readRotation() {
        try {
            if (displayManager != null) {
                Display d = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
                if (d != null) return d.getRotation();
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private int readComposition() {
        try {
            return Settings.Global.getInt(context.getContentResolver(), KEY_DUO_COMPOSITION, -1);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String sensorName(Sensor s) {
        return s != null ? s.getName() : "MISSING";
    }
}
