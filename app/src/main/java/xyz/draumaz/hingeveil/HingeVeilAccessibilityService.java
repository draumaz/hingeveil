package xyz.draumaz.hingeveil;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.PowerManager;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

/**
 * AccessibilityService hosting the TYPE_ACCESSIBILITY_OVERLAY veil so it renders above
 * the lockscreen (Keyguard), status bar, nav bar, and apps as the Duo opens from 0° to 180°.
 */
public final class HingeVeilAccessibilityService extends AccessibilityService implements SensorEventListener {
    private static final String TAG = "HingeVeilService";

    private static volatile HingeVeilAccessibilityService sInstance;

    private VeilOverlayController overlayController;
    private SensorManager sensorManager;
    private Sensor hingeSensor;
    private boolean hingeRegistered = false;
    private volatile float lastKnownAngle = -1f;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                Log.d(TAG, "ACTION_SCREEN_ON (lastKnownAngle=" + lastKnownAngle + ")");
                registerHingeSensor();
                if (overlayController != null) {
                    overlayController.onScreenOn(lastKnownAngle);
                }
            } else if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                Log.d(TAG, "ACTION_SCREEN_OFF");
                if (overlayController != null) {
                    overlayController.onScreenOff();
                }
                unregisterHingeSensor();
            }
        }
    };

    public static HingeVeilAccessibilityService getInstance() {
        return sInstance;
    }

    public static boolean isRunning() {
        return sInstance != null;
    }

    public float getLastKnownAngle() {
        return lastKnownAngle;
    }

    public void playDemo() {
        if (overlayController != null) {
            overlayController.playDemo();
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        overlayController = new VeilOverlayController(this, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
        overlayController.setScreenshotProvider(callback -> {
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult screenshot) {
                        Bitmap hw = null;
                        try {
                            hw = Bitmap.wrapHardwareBuffer(screenshot.getHardwareBuffer(), screenshot.getColorSpace());
                            if (hw != null) {
                                // Copy to a dedicated hardware bitmap before closing the ScreenshotResult buffer.
                                Bitmap copy = hw.copy(Bitmap.Config.HARDWARE, false);
                                callback.onScreenshot(copy);
                            } else {
                                callback.onScreenshot(null);
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "wrapHardwareBuffer failed", t);
                            callback.onScreenshot(null);
                        } finally {
                            try {
                                screenshot.getHardwareBuffer().close();
                            } catch (Throwable ignored) {
                            }
                            if (hw != null) {
                                hw.recycle();
                            }
                        }
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        Log.w(TAG, "takeScreenshot failed: " + errorCode);
                        callback.onScreenshot(null);
                    }
                });
            } catch (Throwable t) {
                Log.w(TAG, "takeScreenshot threw", t);
                callback.onScreenshot(null);
            }
        });

        sensorManager = getSystemService(SensorManager.class);
        if (sensorManager != null) {
            // Use the default hinge angle sensor (same as HingePos / SystemUI) for fast, responsive updates.
            // Unregistered on ACTION_SCREEN_OFF so it has zero wake impact while closed.
            hingeSensor = sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE);
        }

        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        registerReceiver(screenReceiver, filter);

        PowerManager pm = getSystemService(PowerManager.class);
        if (pm != null && pm.isInteractive()) {
            registerHingeSensor();
        }
        Log.i(TAG, "HingeVeilAccessibilityService connected (hingeSensor=" + (hingeSensor != null) + ")");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Unused; we only need TYPE_ACCESSIBILITY_OVERLAY above Keyguard.
    }

    @Override
    public void onInterrupt() {
        if (overlayController != null) {
            overlayController.onScreenOff();
        }
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        try {
            unregisterReceiver(screenReceiver);
        } catch (Exception ignored) {
        }
        unregisterHingeSensor();
        if (overlayController != null) {
            overlayController.destroy();
            overlayController = null;
        }
        super.onDestroy();
    }

    private void registerHingeSensor() {
        if (sensorManager != null && hingeSensor != null && !hingeRegistered) {
            hingeRegistered = sensorManager.registerListener(
                    this, hingeSensor, SensorManager.SENSOR_DELAY_FASTEST);
        }
    }

    private void unregisterHingeSensor() {
        if (sensorManager != null && hingeRegistered) {
            sensorManager.unregisterListener(this);
            hingeRegistered = false;
        }
    }

    @Override
    public void onSensorChanged(SensorEvent event) {
        if (event.sensor.getType() != Sensor.TYPE_HINGE_ANGLE || event.values.length == 0) {
            return;
        }
        float angle = event.values[0];
        lastKnownAngle = angle;
        if (overlayController != null) {
            overlayController.onHingeAngle(angle);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
