package xyz.draumaz.hingeveil;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Camera;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * Fullscreen black + hardware Gaussian blur + 3D receding-into-space perspective veil
 * synchronized to the Surface Duo hinge across 5° <-> 145° (both opening and closing).
 */
public final class VeilOverlayController implements Choreographer.FrameCallback {
    private static final String TAG = "HingeVeil";

    public interface ScreenshotCallback {
        void onScreenshot(Bitmap bitmap);
    }

    public interface ScreenshotProvider {
        void capture(ScreenshotCallback callback);
    }

    public interface PowerListener {
        /** Power-off curtain is fully dark; inject sleep now. */
        void onPowerCloseComplete();

        /** Could not attach the power-off overlay; let the system handle the key normally. */
        void onPowerCloseFailed();
    }

    private static final int POWER_CLOSE_DURATION_MS = 420;
    private static final int POWER_OPEN_DURATION_MS = 460;
    // Wake broadcasts can arrive before the panel/backlight is actually visible; hold the dark
    // dormant veil until the display reports ON, then wait a beat so the reveal is seen.
    private static final int POWER_OPEN_DISPLAY_SETTLE_MS = 120;
    private static final int POWER_OPEN_DISPLAY_TIMEOUT_MS = 1400;

    private static final float START_ANGLE_DEG = 5f;
    private static final float END_ANGLE_DEG = 145f;
    private static final float COMPLETE_ANGLE_DEG = 142f;
    private static final float SKIP_IF_ALREADY_OPEN_DEG = 140f;
    private static final float CLOSE_TRIGGER_ANGLE_DEG = 143f;
    private static final float CLOSE_ARM_DROP_DEG = 4f;
    private static final float NEAR_CLOSED_HOLD_DEG = 12f;
    private static final float MOTION_THRESHOLD_DEG = 0.5f;
    private static final float MOTION_ARM_DELTA_DEG = 4f;
    private static final long NO_MOTION_FALLBACK_MS = 2200L;
    private static final long IDLE_WINDOW_RESET_MS = 500L;
    private static final float SMOOTHING_RATE = 8.5f;
    // Duo's hinge sensor HAL only emits on-change samples roughly every 384 ms while the hinge
    // moves. Extrapolate the angle between samples at Choreographer rate so the veil glides
    // instead of stepping; the prediction eases back if the expected next sample does not arrive.
    private static final float HINGE_DEFAULT_INTERVAL_MS = 384f;
    private static final float HINGE_VELOCITY_BLEND = 0.65f;
    private static final float HINGE_INTERVAL_BLEND = 0.5f;
    private static final float HINGE_PREDICT_HOLD_FACTOR = 1.15f;
    private static final float HINGE_PREDICT_FADE_MS = 220f;
    private static final float HINGE_PREDICT_MAX_LEAD_DEG = 14f;
    private static final float HINGE_MIN_VELOCITY_DEG_PER_MS = 0.0005f;

    private enum State {
        IDLE,
        DORMANT,
        CAPTURING_FOR_CLOSE,
        TRACKING,
        POWER_CLOSING,
        POWER_CLOSED,
        POWER_OPENING,
        DEMO,
        FINISHING
    }

    private final Context context;
    private final WindowManager windowManager;
    private final DisplayManager displayManager;
    private final KeyguardManager keyguardManager;
    private final VeilPrefs prefs;
    private final int windowType;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private ScreenshotProvider screenshotProvider;
    private PowerListener powerListener;
    private boolean capturingForPowerClose = false;
    private float powerCloseStartProgress = 1f;
    private float powerOpenStartProgress = 0f;
    private boolean previewPowerClose = false;
    private boolean previewPendingReopen = false;
    private String frameStatLabel = "";
    private long frameStatLastNs = 0L;
    private long frameStatSumNs = 0L;
    private long frameStatMaxNs = 0L;
    private int frameStatCount = 0;
    private boolean powerOpenWaitingForDisplay = false;
    private boolean powerOpenWaitingForScreenshot = false;
    private boolean powerOpenCaptureRequested = false;
    private boolean powerOpenSawDisplayOn = false;
    private long powerOpenDisplayOnMs = 0L;
    private long powerOpenWaitStartMs = 0L;
    private int powerOpenGeneration = 0;
    private final Runnable powerOpenDisplayCheck = this::checkPowerOpenDisplay;
    private final Runnable powerOpenScreenshotTimeout = this::onPowerOpenScreenshotTimeout;

    private FrameLayout rootContainer;
    private DepthSceneView depthSceneView;
    private WakeFrameView wakeFrameView;
    private HingeVeilView veilView;
    private WindowManager.LayoutParams layoutParams;
    private boolean attached = false;
    private Bitmap capturedBitmap;
    private Bitmap wakeSceneBitmap;

    private State state = State.IDLE;
    private float targetProgress = 0f;
    private float displayProgress = 0f;
    private int lastAppliedBlurPx = -1;
    private float lastAppliedDim = -1f;

    private long startTimeMs = 0L;
    private long lastFrameNanos = 0L;
    private long lastMotionTimeMs = 0L;
    private float firstWakeAngle = -1f;
    private float lastMotionAngle = -1f;
    private boolean receivedSampleSinceWake = false;
    private boolean hasSeenMotion = false;
    private boolean closingSession = false;
    private float latestAngleDeg = -1f;
    private float hingeSampleAngle = -1f;
    private long hingeSampleTimeMs = 0L;
    private float hingeVelocityDegPerMs = 0f;
    private float hingeSampleIntervalMs = HINGE_DEFAULT_INTERVAL_MS;
    private float hingePredictedAngle = -1f;

    // Tracks downward closing motion while IDLE so folding 145° -> 0° engages the reverse 3D veil.
    private float idleAnchorAngle = -1f;
    private long idleAnchorTimeMs = 0L;

    private long finishStartMs = 0L;
    private float finishStartProgress = 0f;

    public VeilOverlayController(Context context, int windowType) {
        this.context = context;
        this.windowManager = context.getSystemService(WindowManager.class);
        this.displayManager = context.getSystemService(DisplayManager.class);
        this.keyguardManager = context.getSystemService(KeyguardManager.class);
        this.prefs = new VeilPrefs(context);
        this.windowType = windowType;
    }

    public void setScreenshotProvider(ScreenshotProvider provider) {
        this.screenshotProvider = provider;
    }

    public void setPowerListener(PowerListener listener) {
        this.powerListener = listener;
    }

    public boolean isShowing() {
        return attached;
    }

    public boolean isPowerClosing() {
        return capturingForPowerClose || state == State.POWER_CLOSING;
    }

    public boolean isHoldingClosed() {
        return state == State.POWER_CLOSED;
    }

    /**
     * Called immediately when ACTION_SCREEN_ON fires.
     * Reuses the dormant dark overlay attached while the display was off: if the Duo was closed,
     * tracks the hinge angle as before; otherwise (e.g. power-button wake while open) plays a
     * scripted opening reveal taking over the stock screen-on animation.
     */
    public void onScreenOn(float lastKnownAngle) {
        mainHandler.post(() -> {
            if (previewPendingReopen) {
                previewPendingReopen = false;
                recycleWakeScene();
            }
            if (!prefs.isEnabled()) {
                recycleWakeScene();
                return;
            }
            if (lastKnownAngle >= 0f && lastKnownAngle < SKIP_IF_ALREADY_OPEN_DEG) {
                recycleWakeScene();
                float initialProgress = angleToProgress(lastKnownAngle);
                beginTrackingFromDormant(initialProgress);
            } else {
                Log.d(TAG, "Power/button wake (lastKnownAngle=" + lastKnownAngle
                        + ", displayState=" + displayStateString() + "), scripted opening reveal");
                startPowerOpening(0f, true);
            }
        });
    }

    /**
     * ACTION_SCREEN_OFF: swap to a dormant fully-dark overlay kept attached while the display is
     * off so the very first lit frame on the next wake is already covered (no stock wake flash).
     */
    public void onScreenOff() {
        mainHandler.post(() -> {
            idleAnchorAngle = -1f;
            idleAnchorTimeMs = 0L;
            previewPendingReopen = false;
            if (!prefs.isEnabled()) {
                recycleWakeScene();
                dismissImmediately();
                return;
            }
            enterDormant();
        });
    }

    /** Short power-button press intercepted while interactive: play the 3D fold-to-black. */
    public void onPowerOffRequested() {
        mainHandler.post(() -> {
            if (!prefs.isEnabled()) {
                if (powerListener != null) powerListener.onPowerCloseFailed();
                return;
            }
            startPowerClosing();
        });
    }

    /** Abort a running power-off animation (sleep failed, long press, chord, second press). */
    public void abortPowerClose() {
        mainHandler.post(() -> {
            if (capturingForPowerClose) {
                capturingForPowerClose = false;
                if (state == State.CAPTURING_FOR_CLOSE) state = State.IDLE;
                return;
            }
            if (state == State.POWER_CLOSING || state == State.POWER_CLOSED) {
                startPowerOpening(state == State.POWER_CLOSED ? 0f : clamp01(displayProgress), false);
            }
        });
    }

    /** Preview the power-button 3D fold-to-black and reveal right from MainActivity. */
    public void playPowerClosePreview() {
        mainHandler.post(() -> {
            Choreographer.getInstance().removeFrameCallback(this);
            if (screenshotProvider != null) {
                screenshotProvider.capture(bmp -> mainHandler.post(
                        () -> startPowerClosingWithBitmap(bmp, 1f, true)));
            } else {
                startPowerClosingWithBitmap(null, 1f, true);
            }
        });
    }

    public void onHingeAngle(float angleDeg, long sampleTimeMs) {
        mainHandler.post(() -> {
            latestAngleDeg = angleDeg;
            long now = SystemClock.uptimeMillis();
            updateHingeSample(angleDeg, sampleTimeMs > 0L ? sampleTimeMs : SystemClock.elapsedRealtime());
            if (state == State.IDLE) {
                handleIdleAngleForClose(angleDeg, now);
                return;
            }
            if (state == State.CAPTURING_FOR_CLOSE) {
                targetProgress = angleToProgress(angleDeg);
                lastMotionAngle = angleDeg;
                lastMotionTimeMs = now;
                return;
            }
            if (state != State.TRACKING) {
                return;
            }
            if (!receivedSampleSinceWake) {
                receivedSampleSinceWake = true;
                if (!closingSession && angleDeg >= SKIP_IF_ALREADY_OPEN_DEG) {
                    Log.d(TAG, "First wake angle=" + angleDeg + " >= " + SKIP_IF_ALREADY_OPEN_DEG + ", dismissing");
                    dismissImmediately();
                    return;
                }
                firstWakeAngle = angleDeg;
                lastMotionAngle = angleDeg;
                lastMotionTimeMs = now;
                Log.d(TAG, "First wake hinge sample: " + angleDeg + "°");
            } else if (Math.abs(angleDeg - lastMotionAngle) >= MOTION_THRESHOLD_DEG) {
                if (angleDeg < lastMotionAngle - MOTION_THRESHOLD_DEG) {
                    closingSession = true;
                } else if (angleDeg > lastMotionAngle + MOTION_THRESHOLD_DEG) {
                    closingSession = false;
                }
                lastMotionAngle = angleDeg;
                lastMotionTimeMs = now;
                if (!hasSeenMotion && (Math.abs(angleDeg - firstWakeAngle) >= MOTION_ARM_DELTA_DEG || angleDeg >= START_ANGLE_DEG + 5f)) {
                    hasSeenMotion = true;
                    Log.d(TAG, "Hinge motion armed at " + angleDeg + "°");
                }
            }

            targetProgress = angleToProgress(angleDeg);
            if (!closingSession && angleDeg >= COMPLETE_ANGLE_DEG) {
                startFinishing(now);
            }
        });
    }

    /** Track sparse hinge samples (Duo HAL ~2.6 Hz) and estimate angular velocity. */
    private void updateHingeSample(float angleDeg, long sampleTimeMs) {
        if (hingeSampleAngle >= 0f && sampleTimeMs > hingeSampleTimeMs) {
            long dtMs = sampleTimeMs - hingeSampleTimeMs;
            float instVel = (angleDeg - hingeSampleAngle) / (float) dtMs;
            if (instVel > 1.5f) instVel = 1.5f;
            if (instVel < -1.5f) instVel = -1.5f;
            if (dtMs > 1000L || Math.abs(instVel) < HINGE_MIN_VELOCITY_DEG_PER_MS) {
                // Stale gap or motion stopped: trust the new (zero/quiet) sample.
                hingeVelocityDegPerMs = instVel;
            } else {
                boolean reversed = hingeVelocityDegPerMs != 0f
                        && ((instVel > 0f) != (hingeVelocityDegPerMs > 0f));
                if (reversed || hingeVelocityDegPerMs == 0f) {
                    hingeVelocityDegPerMs = instVel;
                } else {
                    hingeVelocityDegPerMs = HINGE_VELOCITY_BLEND * instVel
                            + (1f - HINGE_VELOCITY_BLEND) * hingeVelocityDegPerMs;
                }
                if (dtMs >= 40L && dtMs <= 1200L) {
                    hingeSampleIntervalMs = HINGE_INTERVAL_BLEND * dtMs
                            + (1f - HINGE_INTERVAL_BLEND) * hingeSampleIntervalMs;
                }
            }
            if (state == State.TRACKING) {
                Log.d(TAG, String.format(java.util.Locale.US,
                        "Hinge sample %.2f° dt=%dms vel=%.3f°/ms predErr=%.2f°",
                        angleDeg, dtMs, hingeVelocityDegPerMs,
                        hingePredictedAngle >= 0f ? angleDeg - hingePredictedAngle : 0f));
            }
        } else {
            hingeVelocityDegPerMs = 0f;
        }
        hingeSampleAngle = angleDeg;
        hingeSampleTimeMs = sampleTimeMs;
        hingePredictedAngle = -1f;
    }

    private void resetHingePrediction() {
        hingeSampleAngle = -1f;
        hingeSampleTimeMs = 0L;
        hingeVelocityDegPerMs = 0f;
        hingeSampleIntervalMs = HINGE_DEFAULT_INTERVAL_MS;
        hingePredictedAngle = -1f;
    }

    /**
     * Advance targetProgress between sparse hinge samples by extrapolating the angle with the
     * smoothed angular velocity. After the expected sample interval (plus a short grace window)
     * the extrapolation eases back to the last real sample so stopping does not overshoot.
     */
    private void applyHingePrediction(long nowElapsedMs) {
        if (state != State.TRACKING || hingeSampleAngle < 0f || hingeSampleTimeMs <= 0L) return;
        float velocity = hingeVelocityDegPerMs;
        if (Math.abs(velocity) < HINGE_MIN_VELOCITY_DEG_PER_MS) return;
        long gap = nowElapsedMs - hingeSampleTimeMs;
        if (gap <= 0L || gap > 2500L) return;
        float capMs = hingeSampleIntervalMs * HINGE_PREDICT_HOLD_FACTOR;
        float leadMs = Math.min((float) gap, capMs);
        if (gap > capMs) {
            float fade = 1f - clamp01((gap - capMs) / HINGE_PREDICT_FADE_MS);
            leadMs *= fade;
        }
        float leadDeg = velocity * leadMs;
        if (leadDeg > HINGE_PREDICT_MAX_LEAD_DEG) leadDeg = HINGE_PREDICT_MAX_LEAD_DEG;
        if (leadDeg < -HINGE_PREDICT_MAX_LEAD_DEG) leadDeg = -HINGE_PREDICT_MAX_LEAD_DEG;
        float predictedAngle = hingeSampleAngle + leadDeg;
        predictedAngle = Math.max(0f, Math.min(360f, predictedAngle));
        hingePredictedAngle = predictedAngle;
        targetProgress = angleToProgress(predictedAngle);
    }

    private void handleIdleAngleForClose(float angleDeg, long nowMs) {
        if (!prefs.isEnabled()) {
            idleAnchorAngle = angleDeg;
            idleAnchorTimeMs = nowMs;
            return;
        }
        if (angleDeg > END_ANGLE_DEG + 45f) {
            idleAnchorAngle = angleDeg;
            idleAnchorTimeMs = nowMs;
            return;
        }
        if (idleAnchorAngle < 0f || angleDeg > idleAnchorAngle || (nowMs - idleAnchorTimeMs) > IDLE_WINDOW_RESET_MS) {
            idleAnchorAngle = angleDeg;
            idleAnchorTimeMs = nowMs;
            return;
        }
        if (angleDeg <= CLOSE_TRIGGER_ANGLE_DEG && (idleAnchorAngle - angleDeg) >= CLOSE_ARM_DROP_DEG) {
            beginClosing(angleDeg, nowMs);
        }
    }

    /** Preview the 3D forward-from-space + Gaussian de-blur sweep right from MainActivity. */
    public void playDemo() {
        mainHandler.post(() -> {
            dismissImmediately();
            if (screenshotProvider != null) {
                screenshotProvider.capture(bmp -> mainHandler.post(() -> startDemoWithBitmap(bmp)));
            } else {
                startDemoWithBitmap(null);
            }
        });
    }

    private void startDemoWithBitmap(Bitmap bmp) {
        dismissImmediately();
        attachOverlay(prefs.getMaxBlurPx(), 0.45f, bmp);
        if (!attached) {
            if (bmp != null) bmp.recycle();
            return;
        }

        state = State.DEMO;
        targetProgress = 0f;
        displayProgress = 0f;
        startTimeMs = SystemClock.uptimeMillis();
        lastFrameNanos = 0L;
        applyVisuals(0f, true);
        Choreographer.getInstance().postFrameCallback(this);
    }

    public void destroy() {
        mainHandler.post(() -> {
            previewPendingReopen = false;
            recycleWakeScene();
            dismissImmediately();
        });
    }

    private void beginTracking(float initialProgress) {
        dismissImmediately();
        float inv = 1f - clamp01(initialProgress);
        int initBlur = Math.max(1, Math.round(prefs.getMaxBlurPx() * (float) Math.pow(inv, 2.1)));
        float initDim = Math.max(0.005f, (float) Math.pow(inv, 2.6) * 0.45f);
        attachOverlay(initBlur, initDim, null);
        if (!attached) return;
        startTrackingOnAttachedOverlay(initialProgress);
        Log.d(TAG, "Veil attached for OPEN (initialProgress=" + initialProgress + ")");
    }

    /** Reuse the dormant dark overlay that was left attached while the display was off. */
    private void beginTrackingFromDormant(float initialProgress) {
        if (attached && state == State.DORMANT && rootContainer != null) {
            rootContainer.setBackgroundColor(Color.TRANSPARENT);
            startTrackingOnAttachedOverlay(initialProgress);
            Log.d(TAG, "Dormant veil reused for OPEN (initialProgress=" + initialProgress + ")");
            return;
        }
        beginTracking(initialProgress);
    }

    private void startTrackingOnAttachedOverlay(float initialProgress) {
        long now = SystemClock.uptimeMillis();
        state = State.TRACKING;
        targetProgress = initialProgress;
        displayProgress = initialProgress;
        startTimeMs = now;
        lastMotionTimeMs = now;
        firstWakeAngle = -1f;
        lastMotionAngle = -1f;
        receivedSampleSinceWake = false;
        hasSeenMotion = false;
        closingSession = false;
        previewPowerClose = false;
        lastFrameNanos = 0L;

        applyVisuals(initialProgress, true);
        Choreographer.getInstance().postFrameCallback(this);
    }

    /** Attach the fully-dark dormant overlay that covers the first lit frame on wake. */
    private void enterDormant() {
        Choreographer.getInstance().removeFrameCallback(this);
        if (state == State.POWER_CLOSED) {
            stashPowerCloseBitmapForWake();
        }
        capturingForPowerClose = false;
        previewPowerClose = false;
        resetHingePrediction();
        if (attached) {
            dismissImmediately();
        }
        attachOverlay(1, 0.005f, null);
        if (!attached) {
            state = State.IDLE;
            return;
        }
        if (rootContainer != null) {
            rootContainer.setBackgroundColor(Color.BLACK);
        }
        state = State.DORMANT;
        targetProgress = 0f;
        displayProgress = 0f;
        lastFrameNanos = 0L;
        applyVisuals(0f, true);
        Log.d(TAG, "Veil dormant (attached while screen off)");
    }

    private void startPowerClosing() {
        if (state == State.POWER_CLOSING || state == State.POWER_CLOSED) return;
        powerOpenGeneration++;
        powerOpenWaitingForScreenshot = false;
        powerOpenWaitingForDisplay = false;
        mainHandler.removeCallbacks(powerOpenDisplayCheck);
        mainHandler.removeCallbacks(powerOpenScreenshotTimeout);
        previewPendingReopen = false;
        recycleWakeScene();
        // Already rendering a 3D screenshot (e.g. hinge-close in progress): reuse it directly.
        if (attached && capturedBitmap != null && depthSceneView != null
                && (state == State.TRACKING || state == State.FINISHING)) {
            beginPowerCloseFromAttached();
            return;
        }
        float start = (state == State.IDLE || state == State.DORMANT) ? 1f : clamp01(displayProgress);
        Choreographer.getInstance().removeFrameCallback(this);
        if (screenshotProvider != null) {
            state = State.CAPTURING_FOR_CLOSE;
            capturingForPowerClose = true;
            powerCloseStartProgress = start;
            screenshotProvider.capture(bmp -> mainHandler.post(() -> {
                if (state != State.CAPTURING_FOR_CLOSE || !capturingForPowerClose) {
                    if (bmp != null) bmp.recycle();
                    return;
                }
                capturingForPowerClose = false;
                startPowerClosingWithBitmap(bmp, powerCloseStartProgress, false);
            }));
        } else {
            startPowerClosingWithBitmap(null, start, false);
        }
    }

    private void beginPowerCloseFromAttached() {
        if (!attached) {
            if (powerListener != null) powerListener.onPowerCloseFailed();
            return;
        }
        Choreographer.getInstance().removeFrameCallback(this);
        state = State.POWER_CLOSING;
        previewPowerClose = false;
        powerCloseStartProgress = clamp01(displayProgress);
        displayProgress = powerCloseStartProgress;
        startTimeMs = SystemClock.uptimeMillis();
        lastFrameNanos = 0L;
        applyVisuals(displayProgress, true);
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void startPowerClosingWithBitmap(Bitmap bmp, float startProgress, boolean preview) {
        dismissImmediately();
        attachOverlay(1, 0.005f, bmp);
        if (!attached) {
            if (bmp != null) bmp.recycle();
            state = State.IDLE;
            if (!preview && powerListener != null) {
                powerListener.onPowerCloseFailed();
            }
            return;
        }
        state = State.POWER_CLOSING;
        previewPowerClose = preview;
        capturingForPowerClose = false;
        powerCloseStartProgress = clamp01(startProgress);
        displayProgress = powerCloseStartProgress;
        startTimeMs = SystemClock.uptimeMillis();
        lastFrameNanos = 0L;
        applyVisuals(displayProgress, true);
        Choreographer.getInstance().postFrameCallback(this);
        Log.d(TAG, "Veil attached for POWER CLOSE (startProgress=" + powerCloseStartProgress
                + ", 3dBitmap=" + (bmp != null) + ")");
    }

    /** Scripted opening reveal used for power-button wake (and aborting a failed power close). */
    private void startPowerOpening(float startProgress, boolean waitForDisplay) {
        if (!prefs.isEnabled()) return;
        Choreographer.getInstance().removeFrameCallback(this);
        mainHandler.removeCallbacks(powerOpenDisplayCheck);
        mainHandler.removeCallbacks(powerOpenScreenshotTimeout);
        if (!waitForDisplay) {
            recycleWakeScene();
        }
        boolean reuse = attached && (state == State.DORMANT || state == State.POWER_CLOSED
                || state == State.POWER_CLOSING || wakeFrameView != null || depthSceneView != null);
        if (!reuse) {
            dismissImmediately();
            attachOverlay(1, 0.005f, null);
        }
        if (!attached) return;
        powerOpenGeneration++;
        state = State.POWER_OPENING;
        previewPowerClose = false;
        capturingForPowerClose = false;
        powerOpenStartProgress = clamp01(startProgress);
        displayProgress = powerOpenStartProgress;
        powerOpenWaitingForDisplay = waitForDisplay;
        powerOpenWaitingForScreenshot = false;
        powerOpenCaptureRequested = false;
        powerOpenSawDisplayOn = false;
        powerOpenDisplayOnMs = 0L;
        powerOpenWaitStartMs = SystemClock.uptimeMillis();
        startTimeMs = powerOpenWaitStartMs;
        lastFrameNanos = 0L;
        applyVisuals(displayProgress, true);
        Log.d(TAG, "Veil attached for POWER OPEN (startProgress=" + powerOpenStartProgress
                + ", waitForDisplay=" + waitForDisplay
                + ", displayState=" + displayStateString() + ")");
        if (waitForDisplay) {
            checkPowerOpenDisplay();
        } else {
            beginPowerOpeningFrames();
        }
    }

    private void checkPowerOpenDisplay() {
        if (!powerOpenWaitingForDisplay || state != State.POWER_OPENING || !attached) return;
        long now = SystemClock.uptimeMillis();
        boolean displayOn = isDefaultDisplayOn();
        if (displayOn && !powerOpenSawDisplayOn) {
            powerOpenSawDisplayOn = true;
            powerOpenDisplayOnMs = now;
            Log.d(TAG, "POWER OPEN display is ON after " + (now - powerOpenWaitStartMs) + "ms");
        }
        long waited = now - powerOpenWaitStartMs;
        long settled = powerOpenSawDisplayOn ? now - powerOpenDisplayOnMs : 0L;
        boolean ready = powerOpenSawDisplayOn && settled >= POWER_OPEN_DISPLAY_SETTLE_MS;
        boolean timedOut = waited >= POWER_OPEN_DISPLAY_TIMEOUT_MS;
        if (!ready && !timedOut) {
            mainHandler.postDelayed(powerOpenDisplayCheck, 16L);
            return;
        }
        if ((ready || timedOut) && depthSceneView == null) {
            // Preferred: unfold the exact frame that was folded away at power-off. It is available
            // instantly, so no black hold beyond the normal display-on settle.
            Bitmap cached = wakeSceneBitmap;
            if (cached != null && !cached.isRecycled() && !isKeyguardLocked()) {
                wakeSceneBitmap = null;
                Log.d(TAG, "POWER OPEN using cached power-off frame for 3D unfold (waited="
                        + waited + "ms, displayOn=" + powerOpenSawDisplayOn + ")");
                attachPowerOpenScene(cached,
                        "POWER OPEN 3D unfold starting (cached, waited=" + waited + "ms)");
                return;
            }
            if (cached != null) {
                recycleWakeScene();
            }
            if (ready && screenshotProvider != null && !powerOpenCaptureRequested) {
                // No matching cache (wake after timeout/hall sleep, or lockscreen now shown):
                // grab the freshly woken screen, then unfold it in 3D.
                powerOpenCaptureRequested = true;
                powerOpenWaitingForScreenshot = true;
                final int gen = powerOpenGeneration;
                Log.d(TAG, "POWER OPEN requesting wake screenshot (waited=" + waited + "ms)");
                try {
                    screenshotProvider.capture(bmp -> mainHandler.post(
                            () -> onPowerOpenScreenshot(bmp, gen)));
                    mainHandler.postDelayed(powerOpenScreenshotTimeout, 700L);
                    return;
                } catch (Throwable t) {
                    Log.w(TAG, "Wake screenshot threw; using non-3D reveal", t);
                    powerOpenWaitingForScreenshot = false;
                }
            }
        }
        beginPowerOpeningFrames();
    }

    private void onPowerOpenScreenshot(Bitmap bmp, int gen) {
        if (gen != powerOpenGeneration || state != State.POWER_OPENING) {
            if (bmp != null) bmp.recycle();
            return;
        }
        mainHandler.removeCallbacks(powerOpenScreenshotTimeout);
        powerOpenWaitingForScreenshot = false;
        if (bmp == null || depthSceneView != null) {
            if (bmp != null) bmp.recycle();
            Log.d(TAG, "POWER OPEN wake screenshot unavailable; using non-3D reveal");
            beginPowerOpeningFrames();
            return;
        }
        attachPowerOpenScene(bmp, "POWER OPEN 3D unfold starting (fresh screenshot)");
    }

    private void attachPowerOpenScene(Bitmap bmp, String logReason) {
        // Swap the dormant dark overlay for the 3D scene at progress 0 (fully dark/folded).
        dismissImmediately();
        attachOverlay(1, 0.005f, bmp);
        if (!attached) {
            if (bmp != null) bmp.recycle();
            return;
        }
        state = State.POWER_OPENING;
        previewPowerClose = false;
        capturingForPowerClose = false;
        powerOpenStartProgress = 0f;
        displayProgress = 0f;
        powerOpenWaitingForDisplay = false;
        powerOpenWaitingForScreenshot = false;
        powerOpenSawDisplayOn = true;
        powerOpenWaitStartMs = SystemClock.uptimeMillis();
        applyVisuals(0f, true);
        Log.d(TAG, logReason);
        beginPowerOpeningFrames();
    }

    private void stashPowerCloseBitmapForWake() {
        if (capturedBitmap == null || capturedBitmap.isRecycled()) return;
        if (wakeSceneBitmap != null && wakeSceneBitmap != capturedBitmap) {
            if (!wakeSceneBitmap.isRecycled()) wakeSceneBitmap.recycle();
        }
        wakeSceneBitmap = capturedBitmap;
        capturedBitmap = null; // ownership transferred; dismissImmediately must not recycle it
    }

    private void recycleWakeScene() {
        Bitmap b = wakeSceneBitmap;
        wakeSceneBitmap = null;
        if (b != null && !b.isRecycled()) {
            b.recycle();
        }
    }

    private boolean isKeyguardLocked() {
        try {
            return keyguardManager != null && keyguardManager.isKeyguardLocked();
        } catch (Throwable t) {
            return false;
        }
    }

    private void onPowerOpenScreenshotTimeout() {
        if (!powerOpenWaitingForScreenshot || state != State.POWER_OPENING) return;
        powerOpenWaitingForScreenshot = false;
        Log.w(TAG, "POWER OPEN wake screenshot timed out; using non-3D reveal");
        beginPowerOpeningFrames();
    }

    private void beginPowerOpeningFrames() {
        if (!attached || state != State.POWER_OPENING) return;
        mainHandler.removeCallbacks(powerOpenDisplayCheck);
        mainHandler.removeCallbacks(powerOpenScreenshotTimeout);
        powerOpenWaitingForDisplay = false;
        powerOpenWaitingForScreenshot = false;
        if (wakeFrameView != null && rootContainer != null) {
            rootContainer.setBackgroundColor(Color.TRANSPARENT);
        }
        long waited = SystemClock.uptimeMillis() - powerOpenWaitStartMs;
        lastFrameNanos = 0L;
        startTimeMs = SystemClock.uptimeMillis();
        applyVisuals(displayProgress, true);
        Choreographer.getInstance().postFrameCallback(this);
        Log.d(TAG, "POWER OPEN reveal starting (3d=" + (depthSceneView != null)
                + ", waited=" + waited + "ms, displayState=" + displayStateString() + ")");
    }

    private boolean isDefaultDisplayOn() {
        if (displayManager == null) return true;
        Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        return display != null && display.getState() == Display.STATE_ON;
    }

    private String displayStateString() {
        if (displayManager == null) return "unknown";
        Display display = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        if (display == null) return "null";
        switch (display.getState()) {
            case Display.STATE_OFF: return "OFF";
            case Display.STATE_ON: return "ON";
            case Display.STATE_DOZE: return "DOZE";
            case Display.STATE_DOZE_SUSPEND: return "DOZE_SUSPEND";
            case Display.STATE_ON_SUSPEND: return "ON_SUSPEND";
            case Display.STATE_VR: return "VR";
            case Display.STATE_UNKNOWN: return "UNKNOWN";
            default: return "state" + display.getState();
        }
    }

    private void beginClosing(float currentAngle, long nowMs) {
        dismissImmediately();
        if (screenshotProvider != null) {
            state = State.CAPTURING_FOR_CLOSE;
            capturingForPowerClose = false;
            firstWakeAngle = currentAngle;
            lastMotionAngle = currentAngle;
            lastMotionTimeMs = nowMs;
            targetProgress = angleToProgress(currentAngle);
            screenshotProvider.capture(bmp -> mainHandler.post(() -> {
                if (state != State.CAPTURING_FOR_CLOSE || capturingForPowerClose) {
                    if (bmp != null) bmp.recycle();
                    return;
                }
                float angleNow = latestAngleDeg >= 0f ? latestAngleDeg : currentAngle;
                attachClosingOverlay(angleNow, SystemClock.uptimeMillis(), bmp);
            }));
        } else {
            attachClosingOverlay(currentAngle, nowMs, null);
        }
    }

    private void attachClosingOverlay(float currentAngle, long nowMs, Bitmap bmp) {
        attachOverlay(1, 0.005f, bmp);
        if (!attached) {
            if (bmp != null) bmp.recycle();
            state = State.IDLE;
            return;
        }

        state = State.TRACKING;
        displayProgress = 1f;
        targetProgress = angleToProgress(currentAngle);
        startTimeMs = nowMs;
        lastMotionTimeMs = nowMs;
        firstWakeAngle = currentAngle;
        lastMotionAngle = currentAngle;
        receivedSampleSinceWake = true;
        hasSeenMotion = true;
        closingSession = true;
        lastFrameNanos = 0L;

        applyVisuals(displayProgress, true);
        Choreographer.getInstance().postFrameCallback(this);
        Log.d(TAG, "Veil attached for CLOSE at " + currentAngle + "° (3dBitmap=" + (bmp != null) + ")");
    }

    private void startFinishing(long nowMs) {
        if (state == State.FINISHING || state == State.IDLE) return;
        state = State.FINISHING;
        finishStartMs = nowMs;
        finishStartProgress = displayProgress;
        Log.d(TAG, "Veil finishing from progress=" + finishStartProgress + " (lastAngle=" + lastMotionAngle + "°)");
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!attached || state == State.IDLE) {
            return;
        }
        trackFrameStat(frameTimeNanos);
        long nowMs = SystemClock.uptimeMillis();
        float dtSec = lastFrameNanos == 0L ? (1f / 60f) : (frameTimeNanos - lastFrameNanos) / 1_000_000_000f;
        dtSec = Math.max(0.001f, Math.min(0.1f, dtSec));
        lastFrameNanos = frameTimeNanos;

        if (state == State.TRACKING) {
            applyHingePrediction(SystemClock.elapsedRealtime());
            float factor = 1f - (float) Math.exp(-dtSec * SMOOTHING_RATE);
            displayProgress += (targetProgress - displayProgress) * factor;
            applyVisuals(displayProgress, false);

            long elapsedSinceStart = nowMs - startTimeMs;
            long idleDuration = nowMs - lastMotionTimeMs;
            boolean holdDarkNearClosed = closingSession && lastMotionAngle >= 0f && lastMotionAngle <= NEAR_CLOSED_HOLD_DEG;
            if (holdDarkNearClosed) {
                if (idleDuration >= NO_MOTION_FALLBACK_MS) {
                    startFinishing(nowMs);
                }
            } else if (hasSeenMotion && idleDuration >= prefs.getStopTimeoutMs()) {
                startFinishing(nowMs);
            } else if (!hasSeenMotion && elapsedSinceStart >= NO_MOTION_FALLBACK_MS) {
                startFinishing(nowMs);
            }
            Choreographer.getInstance().postFrameCallback(this);
        } else if (state == State.POWER_CLOSING) {
            float t = clamp01((nowMs - startTimeMs) / (float) POWER_CLOSE_DURATION_MS);
            float eased = t * t * (3f - 2f * t);
            displayProgress = powerCloseStartProgress * (1f - eased);
            applyVisuals(displayProgress, false);
            if (t >= 1f) {
                displayProgress = 0f;
                applyVisuals(0f, false);
                if (previewPowerClose) {
                    previewPowerClose = false;
                    // Run the preview through the real dormant handoff so the cached-frame
                    // wake/unfold path is what gets tested.
                    previewPendingReopen = true;
                    state = State.POWER_CLOSED;
                    enterDormant();
                    mainHandler.postDelayed(() -> {
                        if (previewPendingReopen && state == State.DORMANT && prefs.isEnabled()) {
                            previewPendingReopen = false;
                            startPowerOpening(0f, true);
                        }
                    }, 350L);
                } else {
                    state = State.POWER_CLOSED;
                    if (powerListener != null) {
                        powerListener.onPowerCloseComplete();
                    }
                }
            } else {
                Choreographer.getInstance().postFrameCallback(this);
            }
        } else if (state == State.POWER_OPENING) {
            float t = clamp01((nowMs - startTimeMs) / (float) POWER_OPEN_DURATION_MS);
            float eased = t * t * (3f - 2f * t);
            displayProgress = powerOpenStartProgress + (1f - powerOpenStartProgress) * eased;
            applyVisuals(displayProgress, false);
            if (t >= 1f) {
                idleAnchorAngle = latestAngleDeg;
                idleAnchorTimeMs = nowMs;
                Log.d(TAG, "POWER OPEN reveal complete (displayState=" + displayStateString() + ")");
                dismissImmediately();
            } else {
                Choreographer.getInstance().postFrameCallback(this);
            }
        } else if (state == State.DEMO) {
            float demoT = clamp01((nowMs - startTimeMs) / 1500f);
            float eased = demoT * demoT * (3f - 2f * demoT);
            displayProgress = eased;
            applyVisuals(displayProgress, false);
            if (demoT >= 1f) {
                dismissImmediately();
            } else {
                Choreographer.getInstance().postFrameCallback(this);
            }
        } else if (state == State.FINISHING) {
            int fadeMs = prefs.getFinishFadeMs();
            float frac = clamp01((nowMs - finishStartMs) / (float) fadeMs);
            float eased = 1f - (1f - frac) * (1f - frac) * (1f - frac);
            displayProgress = finishStartProgress + (1f - finishStartProgress) * eased;
            applyVisuals(displayProgress, false);
            if (frac >= 1f) {
                idleAnchorAngle = lastMotionAngle;
                idleAnchorTimeMs = nowMs;
                dismissImmediately();
            } else {
                Choreographer.getInstance().postFrameCallback(this);
            }
        }
    }

    private void applyVisuals(float progress, boolean forceLayout) {
        if (!attached || rootContainer == null || veilView == null || layoutParams == null) return;
        float inv = 1f - clamp01(progress);

        boolean has3dScene = capturedBitmap != null && depthSceneView != null;
        int blurPx = Math.round(prefs.getMaxBlurPx() * (float) Math.pow(inv, 2.1));

        if (has3dScene) {
            // Render the live screenshot falling back/forward in true 3D perspective + GPU RenderEffect blur.
            depthSceneView.setDepthAndBlur(inv, blurPx);
            veilView.setVeilIntensity(inv);
        } else {
            // Live underlying screen with hardware SurfaceFlinger blur + blurred 3D perspective wake frame + hinge gradient.
            // Boost opening Kawase blur slightly (1.35x, inv^1.75) to match DepthSceneView's RenderEffect softness on close.
            int openBlurPx = Math.round(prefs.getMaxBlurPx() * 1.35f * (float) Math.pow(inv, 1.75));
            float baseDim = (float) Math.pow(inv, 2.5) * 0.48f;
            boolean liveVeil = state == State.TRACKING
                    || state == State.POWER_CLOSING
                    || state == State.POWER_OPENING;
            if (liveVeil) {
                openBlurPx = Math.max(1, openBlurPx);
                baseDim = Math.max(0.005f, baseDim);
            } else if (state == State.DORMANT) {
                // Fully opaque cover while the display is off so the first lit frame is black.
                openBlurPx = 1;
                baseDim = 1f;
            }
            if (wakeFrameView != null) {
                wakeFrameView.setDepthAndBlur(inv, blurPx);
            }
            veilView.setVeilIntensity(inv);

            boolean blurChanged = openBlurPx != lastAppliedBlurPx;
            boolean dimChanged = Math.abs(baseDim - lastAppliedDim) >= 0.001f;
            if (forceLayout || blurChanged || dimChanged) {
                lastAppliedBlurPx = openBlurPx;
                lastAppliedDim = baseDim;
                layoutParams.dimAmount = baseDim;
                layoutParams.setBlurBehindRadius(openBlurPx);
                try {
                    windowManager.updateViewLayout(rootContainer, layoutParams);
                } catch (Exception e) {
                    Log.w(TAG, "updateViewLayout failed", e);
                }
            }
        }
    }

    private void attachOverlay(int initialBlurPx, float initialDim, Bitmap bmp) {
        if (attached || windowManager == null) return;

        FrameLayout container = new FrameLayout(context);
        boolean has3d = bmp != null;
        container.setBackgroundColor(has3d ? Color.BLACK : Color.TRANSPARENT);

        DepthSceneView sceneView = null;
        WakeFrameView frameView = null;
        if (has3d) {
            sceneView = new DepthSceneView(context, bmp);
            container.addView(sceneView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        } else {
            frameView = new WakeFrameView(context);
            frameView.setDepthAndBlur(initialDim > 0.3f ? 1f : 0f, initialBlurPx);
            container.addView(frameView, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        HingeVeilView overlayView = new HingeVeilView(context);
        overlayView.setVeilIntensity(initialDim > 0.3f ? 1f : 0f);
        container.addView(overlayView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (!has3d) {
            flags |= WindowManager.LayoutParams.FLAG_DIM_BEHIND
                    | WindowManager.LayoutParams.FLAG_BLUR_BEHIND;
        }

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                windowType,
                flags,
                has3d ? PixelFormat.OPAQUE : PixelFormat.TRANSLUCENT
        );
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setTitle("HingeVeilOverlay");
        if (!has3d) {
            lp.dimAmount = initialDim;
            lp.setBlurBehindRadius(initialBlurPx);
        }

        try {
            windowManager.addView(container, lp);
            rootContainer = container;
            depthSceneView = sceneView;
            wakeFrameView = frameView;
            veilView = overlayView;
            layoutParams = lp;
            capturedBitmap = bmp;
            lastAppliedBlurPx = initialBlurPx;
            lastAppliedDim = initialDim;
            attached = true;
        } catch (Exception e) {
            Log.e(TAG, "Failed to attach veil overlay (type=" + windowType + ")", e);
            attached = false;
        }
    }

    private void trackFrameStat(long frameTimeNanos) {
        String label = state.name();
        if (!label.equals(frameStatLabel) || frameStatLastNs == 0L) {
            flushFrameStat();
            frameStatLabel = label;
            frameStatLastNs = frameTimeNanos;
            frameStatSumNs = 0L;
            frameStatMaxNs = 0L;
            frameStatCount = 0;
            return;
        }
        long dt = frameTimeNanos - frameStatLastNs;
        frameStatLastNs = frameTimeNanos;
        if (dt <= 0L || dt > 1_000_000_000L) return;
        frameStatSumNs += dt;
        frameStatMaxNs = Math.max(frameStatMaxNs, dt);
        frameStatCount++;
    }

    private void flushFrameStat() {
        if (frameStatCount > 0) {
            Log.d(TAG, "FrameStats " + frameStatLabel
                    + " frames=" + frameStatCount
                    + " avgMs=" + (frameStatSumNs / (double) frameStatCount / 1_000_000.0)
                    + " maxMs=" + (frameStatMaxNs / 1_000_000.0));
        }
        frameStatLabel = "";
        frameStatLastNs = 0L;
        frameStatSumNs = 0L;
        frameStatMaxNs = 0L;
        frameStatCount = 0;
    }

    private void dismissImmediately() {
        Choreographer.getInstance().removeFrameCallback(this);
        flushFrameStat();
        powerOpenGeneration++;
        mainHandler.removeCallbacks(powerOpenDisplayCheck);
        mainHandler.removeCallbacks(powerOpenScreenshotTimeout);
        state = State.IDLE;
        capturingForPowerClose = false;
        previewPowerClose = false;
        powerOpenWaitingForDisplay = false;
        powerOpenWaitingForScreenshot = false;
        powerOpenCaptureRequested = false;
        lastAppliedBlurPx = -1;
        lastAppliedDim = -1f;
        if (attached && rootContainer != null && windowManager != null) {
            try {
                windowManager.removeViewImmediate(rootContainer);
            } catch (Exception e) {
                Log.w(TAG, "removeViewImmediate failed", e);
            }
        }
        if (capturedBitmap != null) {
            capturedBitmap.recycle();
            capturedBitmap = null;
        }
        rootContainer = null;
        depthSceneView = null;
        wakeFrameView = null;
        veilView = null;
        layoutParams = null;
        attached = false;
    }

    private static float angleToProgress(float angleDeg) {
        if (angleDeg <= START_ANGLE_DEG) return 0f;
        return clamp01((angleDeg - START_ANGLE_DEG) / (END_ANGLE_DEG - START_ANGLE_DEG));
    }

    private static float clamp01(float v) {
        return Math.max(0f, Math.min(1f, v));
    }

    /**
     * Draws the captured live screen split along the center hinge in true 3D perspective using
     * android.graphics.Camera (receding backward along Z into black space + symmetric book-fold
     * rotation around the hinge) with GPU RenderEffect Gaussian blur.
     */
    private static final class DepthSceneView extends View {
        private static final float MAX_Z_DEPTH = 460f;
        private static final float MAX_FOLD_TILT_DEG = 24f;

        private final Bitmap bitmap;
        private final Camera camera = new Camera();
        private final Matrix matrix = new Matrix();
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Rect srcRect = new Rect();
        private final Rect dstRect = new Rect();

        private float intensity = 0f;
        private int appliedRenderBlur = -1;

        DepthSceneView(Context context, Bitmap bitmap) {
            super(context);
            this.bitmap = bitmap;
            setWillNotDraw(false);
        }

        void setDepthAndBlur(float inv, int blurPx) {
            float clamped = clamp01(inv);
            // Scale RenderEffect radius (RenderEffect blur feels ~2.5x stronger than SurfaceFlinger Kawase px).
            int effectBlur = Math.round(blurPx * 0.42f);
            if (effectBlur != appliedRenderBlur) {
                appliedRenderBlur = effectBlur;
                if (effectBlur >= 1) {
                    setRenderEffect(RenderEffect.createBlurEffect(
                            effectBlur, effectBlur, Shader.TileMode.CLAMP));
                } else {
                    setRenderEffect(null);
                }
            }
            if (Math.abs(clamped - intensity) >= 0.0005f) {
                intensity = clamped;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (bitmap == null || bitmap.isRecycled()) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            int bw = bitmap.getWidth();
            int bh = bitmap.getHeight();
            boolean verticalHinge = w >= h;

            float depthCurve = (float) Math.pow(intensity, 1.25);
            float zDepth = depthCurve * MAX_Z_DEPTH;
            float tiltDeg = depthCurve * MAX_FOLD_TILT_DEG;
            float cx = w * 0.5f;
            float cy = h * 0.5f;

            // Keep perspective distance proportional to display size so the 3D fold feels natural.
            camera.setLocation(0f, 0f, -14f);

            if (verticalHinge) {
                int halfW = w / 2;
                int halfBw = bw / 2;

                // Left panel: pivots at center hinge, tilts & falls back into 3D space.
                drawTransformedHalf(canvas, cx, cy, zDepth, tiltDeg, true,
                        0, 0, halfBw, bh, 0, 0, halfW, h);

                // Right panel: mirrors symmetrically around the center hinge.
                drawTransformedHalf(canvas, cx, cy, zDepth, -tiltDeg, true,
                        halfBw, 0, bw, bh, halfW, 0, w, h);
            } else {
                int halfH = h / 2;
                int halfBh = bh / 2;

                // Top panel
                drawTransformedHalf(canvas, cx, cy, zDepth, -tiltDeg, false,
                        0, 0, bw, halfBh, 0, 0, w, halfH);

                // Bottom panel
                drawTransformedHalf(canvas, cx, cy, zDepth, tiltDeg, false,
                        0, halfBh, bw, bh, 0, halfH, w, h);
            }
        }

        private void drawTransformedHalf(
                Canvas canvas,
                float pivotX,
                float pivotY,
                float zDepth,
                float tiltDeg,
                boolean rotateY,
                int srcL, int srcT, int srcR, int srcB,
                int dstL, int dstT, int dstR, int dstB) {
            camera.save();
            camera.translate(0f, 0f, zDepth);
            if (rotateY) {
                camera.rotateY(tiltDeg);
            } else {
                camera.rotateX(tiltDeg);
            }
            camera.getMatrix(matrix);
            camera.restore();

            matrix.preTranslate(-pivotX, -pivotY);
            matrix.postTranslate(pivotX, pivotY);

            canvas.save();
            canvas.concat(matrix);
            srcRect.set(srcL, srcT, srcR, srcB);
            dstRect.set(dstL, dstT, dstR, dstB);
            canvas.drawBitmap(bitmap, srcRect, dstRect, bitmapPaint);
            canvas.restore();
        }
    }

    /**
     * Renders the 3D perspective book-fold black border during live wake OPEN with the exact same
     * GPU RenderEffect Gaussian blur used by DepthSceneView on CLOSE, eliminating any sharp edges.
     */
    private static final class WakeFrameView extends View {
        private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path framePath = new Path();
        private float intensity = 0f;
        private int appliedRenderBlur = -1;

        WakeFrameView(Context context) {
            super(context);
            setWillNotDraw(false);
            framePaint.setColor(Color.BLACK);
            framePaint.setStyle(Paint.Style.FILL);
        }

        void setDepthAndBlur(float inv, int blurPx) {
            float clamped = clamp01(inv);
            // Match DepthSceneView's RenderEffect blur radius (with a generous soft feather floor so edges never look sharp).
            int effectBlur = clamped <= 0.001f ? 0 : Math.max(18, Math.round(blurPx * 0.42f));
            if (effectBlur != appliedRenderBlur) {
                appliedRenderBlur = effectBlur;
                if (effectBlur >= 1) {
                    setRenderEffect(RenderEffect.createBlurEffect(
                            effectBlur, effectBlur, Shader.TileMode.CLAMP));
                } else {
                    setRenderEffect(null);
                }
            }
            if (Math.abs(clamped - intensity) >= 0.0005f) {
                intensity = clamped;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0 || intensity <= 0.001f) {
                return;
            }
            boolean verticalHinge = w >= h;
            float depth = (float) Math.pow(intensity, 1.35);
            float outerInsetX = w * 0.09f * depth;
            float outerInsetY = h * 0.11f * depth;
            float hingeInsetY = h * 0.04f * depth;
            float hingeInsetX = w * 0.04f * depth;

            if (outerInsetX > 0.5f || outerInsetY > 0.5f) {
                framePath.reset();
                framePath.setFillType(Path.FillType.EVEN_ODD);
                framePath.addRect(0f, 0f, w, h, Path.Direction.CW);
                if (verticalHinge) {
                    framePath.moveTo(outerInsetX, outerInsetY);
                    framePath.lineTo(w * 0.5f, hingeInsetY);
                    framePath.lineTo(w - outerInsetX, outerInsetY);
                    framePath.lineTo(w - outerInsetX, h - outerInsetY);
                    framePath.lineTo(w * 0.5f, h - hingeInsetY);
                    framePath.lineTo(outerInsetX, h - outerInsetY);
                    framePath.close();
                } else {
                    framePath.moveTo(outerInsetX, outerInsetY);
                    framePath.lineTo(w - outerInsetX, outerInsetY);
                    framePath.lineTo(w - hingeInsetX, h * 0.5f);
                    framePath.lineTo(w - outerInsetX, h - outerInsetY);
                    framePath.lineTo(outerInsetX, h - outerInsetY);
                    framePath.lineTo(hingeInsetX, h * 0.5f);
                    framePath.close();
                }
                canvas.drawPath(framePath, framePaint);
            }
        }
    }

    /**
     * Renders the directional dark gradient & hinge crease shadow emanating from the center hinge.
     */
    private static final class HingeVeilView extends View {
        private final Paint gradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint creasePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float intensity = 0f;

        HingeVeilView(Context context) {
            super(context);
            setWillNotDraw(false);
        }

        void setVeilIntensity(float inv) {
            float clamped = clamp01(inv);
            if (Math.abs(clamped - intensity) < 0.0005f) {
                return;
            }
            intensity = clamped;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0 || intensity <= 0.001f) {
                return;
            }

            float inv = intensity;
            boolean verticalHinge = w >= h;

            int hingeAlpha = Math.round(255f * (float) Math.pow(inv, 1.15));
            int midAlpha = Math.round(255f * (float) Math.pow(inv, 1.85));
            int edgeAlpha = Math.round(255f * (float) Math.pow(inv, 3.0));

            float spread = 0.08f + 0.40f * (float) Math.pow(inv, 0.85);
            float leftMid = Math.max(0.02f, 0.5f - spread);
            float rightMid = Math.min(0.98f, 0.5f + spread);

            int edgeColor = Color.argb(edgeAlpha, 0, 0, 0);
            int midColor = Color.argb(midAlpha, 2, 3, 5);
            int hingeColor = Color.argb(hingeAlpha, 0, 0, 0);

            int[] colors = new int[] { edgeColor, midColor, hingeColor, midColor, edgeColor };
            float[] stops = new float[] { 0f, leftMid, 0.5f, rightMid, 1f };

            LinearGradient veilShader = verticalHinge
                    ? new LinearGradient(0f, 0f, w, 0f, colors, stops, Shader.TileMode.CLAMP)
                    : new LinearGradient(0f, 0f, 0f, h, colors, stops, Shader.TileMode.CLAMP);
            gradientPaint.setShader(veilShader);
            canvas.drawRect(0f, 0f, w, h, gradientPaint);

            // Deep dark crease shadow concentrated right along the hinge seam.
            float creaseStrength = (float) Math.pow(inv, 0.9) * 0.55f;
            int creaseAlpha = Math.round(255f * creaseStrength);
            if (creaseAlpha > 1) {
                float creaseSpan = 0.04f + 0.22f * inv;
                float cLeft = Math.max(0.01f, 0.5f - creaseSpan);
                float cRight = Math.min(0.99f, 0.5f + creaseSpan);
                int clear = Color.argb(0, 0, 0, 0);
                int darkCore = Color.argb(creaseAlpha, 0, 0, 0);
                int[] creaseColors = new int[] { clear, darkCore, clear };
                float[] creaseStops = new float[] { cLeft, 0.5f, cRight };

                LinearGradient creaseShader = verticalHinge
                        ? new LinearGradient(0f, 0f, w, 0f, creaseColors, creaseStops, Shader.TileMode.CLAMP)
                        : new LinearGradient(0f, 0f, 0f, h, creaseColors, creaseStops, Shader.TileMode.CLAMP);
                creasePaint.setShader(creaseShader);
                canvas.drawRect(0f, 0f, w, h, creasePaint);
            }
        }
    }
}
