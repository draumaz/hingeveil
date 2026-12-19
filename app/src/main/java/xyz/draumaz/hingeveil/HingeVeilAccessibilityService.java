package xyz.draumaz.hingeveil;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * AccessibilityService hosting the TYPE_ACCESSIBILITY_OVERLAY veil so it renders above
 * the lockscreen (Keyguard), status bar, nav bar, and apps as the Duo opens from 0° to 180°.
 */
public final class HingeVeilAccessibilityService extends AccessibilityService implements SensorEventListener {
    private static final String TAG = "HingeVeilService";

    private static volatile HingeVeilAccessibilityService sInstance;

    private static final long SLEEP_WATCHDOG_MS = 1800L;
    private static final String KEY_DUO_COMPOSITION = "duo_display_composition";

    private VeilOverlayController overlayController;
    private VeilPrefs prefs;
    private PowerKeyBridge powerKeyBridge;
    private final Handler watchdogHandler = new Handler(Looper.getMainLooper());
    private Runnable sleepWatchdog;
    private final ExecutorService screenshotExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "hv-screenshot");
        t.setDaemon(true);
        return t;
    });
    private ContentObserver compositionObserver;
    private int lastObservedComposition = -1;
    private SensorManager sensorManager;
    private Sensor hingeSensor;
    private boolean hingeRegistered = false;
    private volatile float lastKnownAngle = -1f;

    private final PowerKeyBridge.Listener powerKeyListener = new PowerKeyBridge.Listener() {
        @Override
        public void onPowerShortPress() {
            Log.d(TAG, "Power key short press (intercepted)");
            if (overlayController == null || prefs == null || !prefs.isEnabled()) return;
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null && !pm.isInteractive()) return;
            if (overlayController.isPowerClosing()) {
                // Second press during the close animation: abort and replay a double-tap to system.
                cancelSleepWatchdog();
                overlayController.abortPowerClose();
                if (powerKeyBridge != null) powerKeyBridge.requestDoubleTapReplay();
            } else {
                overlayController.onPowerOffRequested();
            }
        }

        @Override
        public void onPowerLongPress() {
            Log.d(TAG, "Power key long press (power menu replayed by daemon)");
            cancelSleepWatchdog();
            if (overlayController != null) overlayController.abortPowerClose();
        }

        @Override
        public void onPowerChord() {
            Log.d(TAG, "Power+VolumeDown chord (screenshot replayed by daemon)");
            cancelSleepWatchdog();
            if (overlayController != null) overlayController.abortPowerClose();
        }
    };

    private final VeilOverlayController.PowerListener powerCloseListener =
            new VeilOverlayController.PowerListener() {
                @Override
                public void onPowerCloseComplete() {
                    boolean sent = powerKeyBridge != null && powerKeyBridge.requestSleep();
                    if (!sent) {
                        Log.w(TAG, "Sleep request failed: daemon unavailable, revealing");
                        if (overlayController != null) overlayController.abortPowerClose();
                        return;
                    }
                    Log.d(TAG, "Power-off curtain complete, sleep injected");
                    armSleepWatchdog();
                }

                @Override
                public void onPowerCloseFailed() {
                    Log.w(TAG, "Power-off overlay failed, replaying power press");
                    boolean replayed = powerKeyBridge != null && powerKeyBridge.replayShortPress();
                    if (!replayed && overlayController != null) {
                        overlayController.abortPowerClose();
                    }
                }
            };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            if (Intent.ACTION_SCREEN_ON.equals(intent.getAction())) {
                Log.d(TAG, "ACTION_SCREEN_ON (lastKnownAngle=" + lastKnownAngle + ")");
                cancelSleepWatchdog();
                registerHingeSensor();
                if (overlayController != null) {
                    overlayController.onScreenOn(lastKnownAngle);
                }
                if (powerKeyBridge != null && prefs != null && prefs.isEnabled()
                        && prefs.isPowerKeyEnabled()) {
                    powerKeyBridge.onScreenOn();
                }
                notifyComposition();
            } else if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) {
                Log.d(TAG, "ACTION_SCREEN_OFF");
                cancelSleepWatchdog();
                if (powerKeyBridge != null) {
                    powerKeyBridge.onScreenOff();
                }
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

    public void playPowerClosePreview() {
        if (overlayController != null) {
            overlayController.playPowerClosePreview();
        }
    }

    public void playCurlPreview() {
        if (overlayController != null) {
            overlayController.playCurlPreview();
        }
    }

    public String getPowerKeyStatus() {
        PowerKeyBridge b = powerKeyBridge;
        return b != null ? b.getStatus() : "INACTIVE (service not connected)";
    }

    /** Called by MainActivity when the power-button toggle changes. */
    public void refreshFromPrefs() {
        if (powerKeyBridge == null || prefs == null) return;
        if (prefs.isEnabled() && prefs.isPowerKeyEnabled()) {
            powerKeyBridge.start();
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null && pm.isInteractive()) {
                powerKeyBridge.refreshGrabState();
            }
        } else {
            powerKeyBridge.onScreenOff();
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        prefs = new VeilPrefs(this);
        overlayController = new VeilOverlayController(this, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY);
        overlayController.setPowerListener(powerCloseListener);
        overlayController.setScreenshotProvider(callback -> {
            final long tReq = SystemClock.uptimeMillis();
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor, new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult screenshot) {
                        Bitmap hw = null;
                        try {
                            long tCb = SystemClock.uptimeMillis();
                            hw = Bitmap.wrapHardwareBuffer(screenshot.getHardwareBuffer(), screenshot.getColorSpace());
                            if (hw != null) {
                                // Copy to a dedicated hardware bitmap before closing the ScreenshotResult buffer.
                                Bitmap copy = hw.copy(Bitmap.Config.HARDWARE, false);
                                Log.d(TAG, "takeScreenshot latency: capture=" + (tCb - tReq)
                                        + "ms copy=" + (SystemClock.uptimeMillis() - tCb)
                                        + "ms size=" + copy.getWidth() + "x" + copy.getHeight());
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

        powerKeyBridge = new PowerKeyBridge(this, powerKeyListener,
                () -> prefs != null && prefs.isEnabled() && prefs.isPowerKeyEnabled());
        if (prefs.isEnabled() && prefs.isPowerKeyEnabled()) {
            powerKeyBridge.start();
        }
        registerCompositionObserver();
        Log.i(TAG, "HingeVeilAccessibilityService connected (hingeSensor=" + (hingeSensor != null) + ")");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Unused; we only need TYPE_ACCESSIBILITY_OVERLAY above Keyguard.
    }

    @Override
    public void onInterrupt() {
        cancelSleepWatchdog();
        if (overlayController != null) {
            overlayController.destroy();
        }
    }

    @Override
    public void onDestroy() {
        sInstance = null;
        cancelSleepWatchdog();
        if (compositionObserver != null) {
            try {
                getContentResolver().unregisterContentObserver(compositionObserver);
            } catch (Throwable ignored) {
            }
            compositionObserver = null;
        }
        screenshotExecutor.shutdown();
        try {
            unregisterReceiver(screenReceiver);
        } catch (Exception ignored) {
        }
        unregisterHingeSensor();
        if (powerKeyBridge != null) {
            powerKeyBridge.stop();
            powerKeyBridge = null;
        }
        if (overlayController != null) {
            overlayController.destroy();
            overlayController = null;
        }
        super.onDestroy();
    }

    private void armSleepWatchdog() {
        cancelSleepWatchdog();
        sleepWatchdog = () -> {
            if (overlayController == null) return;
            PowerManager pm = getSystemService(PowerManager.class);
            if (overlayController.isHoldingClosed() && pm != null && pm.isInteractive()) {
                Log.w(TAG, "Sleep injection timed out; revealing veil to avoid stuck black screen");
                overlayController.abortPowerClose();
            }
        };
        watchdogHandler.postDelayed(sleepWatchdog, SLEEP_WATCHDOG_MS);
    }

    private void cancelSleepWatchdog() {
        if (sleepWatchdog != null) {
            watchdogHandler.removeCallbacks(sleepWatchdog);
            sleepWatchdog = null;
        }
    }

    private void registerCompositionObserver() {
        if (compositionObserver == null) {
            compositionObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    notifyComposition();
                }
            };
            try {
                getContentResolver().registerContentObserver(
                        Settings.Global.getUriFor(KEY_DUO_COMPOSITION), false, compositionObserver);
            } catch (Throwable t) {
                Log.w(TAG, "composition observer failed", t);
            }
        }
        notifyComposition();
    }

    private void notifyComposition() {
        int comp;
        try {
            comp = Settings.Global.getInt(getContentResolver(), KEY_DUO_COMPOSITION, -1);
        } catch (Throwable t) {
            comp = -1;
        }
        if (comp < 0) return;
        if (comp != lastObservedComposition) {
            lastObservedComposition = comp;
            Log.d(TAG, "duo_display_composition=" + comp);
            if (overlayController != null) {
                overlayController.onDisplayCompositionChanged(comp);
            }
        }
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
            overlayController.onHingeAngle(angle, event.timestamp / 1_000_000L);
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }
}
