package xyz.draumaz.hingeveil;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Camera;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ComposeShader;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.RenderEffect;
import android.graphics.Shader;
import android.hardware.display.DisplayManager;
import android.provider.Settings;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
import android.view.Display;
import android.view.RoundedRectBlurRegion;
import android.view.SurfaceView;
import android.view.View;
import java.util.Collections;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.view.Gravity;

/**
 * Fullscreen black + hardware Gaussian blur + 3D receding-into-space perspective veil
 * synchronized to the Surface Duo hinge across 5° <-> 180° (both opening and closing).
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
    // Wake broadcasts can arrive before the panel/backlight is actually visible; start the
    // reveal as soon as the display reports ON so it is not held behind a display settle or
    // a blocking fresh screenshot while SurfaceFlinger is still powering the panels.
    private static final int POWER_OPEN_DISPLAY_SETTLE_MS = 0;
    private static final int POWER_OPEN_DISPLAY_TIMEOUT_MS = 1400;

    private static final float START_ANGLE_DEG = 5f;
    private static final float END_ANGLE_DEG = 180f;
    private static final float COMPLETE_ANGLE_DEG = 177f;
    private static final float SKIP_IF_ALREADY_OPEN_DEG = 175f;
    private static final float CLOSE_TRIGGER_ANGLE_DEG = 180f;
    // Flat-rest jitter around 180° must not fire the close: require crossing below
    // 180° - 4° and staying past it for 60 ms (continuous samples or prediction).
    private static final float CLOSE_HYSTERESIS_DEG = 4f;
    private static final long CLOSE_HYSTERESIS_CONFIRM_MS = 60L;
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

    // Folded-back (180°..360°) single-panel curl/uncurl animation.
    // Curl track follows the hinge from flat (180°) to fully folded back (~300°), where the
    // second panel is gone; the system then switches to the single-panel composition.
    private static final float CURL_START_ANGLE_DEG = 180f;
    private static final float CURL_END_ANGLE_DEG = 300f;
    private static final float CURL_TRIGGER_ANGLE_DEG = 180f;
    private static final float CURL_EXIT_ANGLE_DEG = 180.5f;
    // Arm the curl-back trigger on a real folding-back velocity so flat-rest jitter at 180°
    // cannot start the animation.
    private static final float CURL_TRIGGER_MIN_VELOCITY_DEG_PER_MS = 0.008f;
    private static final long CURL_IDLE_REVERT_MS = 2000L;
    private static final int UNCURL_DURATION_MS = 460;
    private static final int PANEL_REVEAL_DURATION_MS = 380;
    private static final int HINGE_EDGE_LEFT = 0;
    private static final int HINGE_EDGE_RIGHT = 1;
    private static final int HINGE_EDGE_TOP = 2;
    private static final int HINGE_EDGE_BOTTOM = 3;
    private static final long PANEL_REVEAL_HOLD_MS = 90L;
    private static final String KEY_DUO_COMPOSITION = "duo_display_composition";
    private static final int COMPOSITION_LEFT = 0;
    private static final int COMPOSITION_RIGHT = 1;
    private static final int COMPOSITION_DUAL = 2;

    private enum State {
        IDLE,
        DORMANT,
        CAPTURING_FOR_CLOSE,
        TRACKING,
        POWER_CLOSING,
        POWER_CLOSED,
        POWER_OPENING,
        FOLD_CURL,
        UNCURL,
        PANEL_REVEAL,
        DEMO,
        FINISHING
    }

    private final Context context;
    private final WindowManager windowManager;
    private final DisplayManager displayManager;
    private final KeyguardManager keyguardManager;
    private final PowerManager powerManager;
    private final VeilPrefs prefs;
    private final int windowType;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService blurExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "hv-blur");
                t.setDaemon(true);
                return t;
            });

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

    // Folded-back panel curl/uncurl state.
    private final PostureClassifier postureClassifier = new PostureClassifier();
    private static final float ML_TRIGGER_CONFIDENCE = 0.68f;
    private static final float ML_FLIP_CONFIDENCE = 0.85f;
    private static final long ML_FLIP_WINDOW_MS = 280L;
    private int lastKnownComposition = -1;
    private int lastSingleComposition = COMPOSITION_LEFT;
    private long lastCompositionPollMs = 0L;
    private int curlStationarySide = COMPOSITION_LEFT; // 0 = physical LEFT stays, 1 = physical RIGHT stays
    private boolean curlSideCorrected = false;
    private boolean curlReverting = false;
    private boolean curlDemo = false;
    private boolean uncurlDemo = false;
    private boolean uncurlReverting = false;
    private int sfBlurRadiusApplied = -1;
    private int sfBlurWidth = -1;
    private int sfBlurHeight = -1;
    private boolean sfBlurLogged = false;
    private long curlDemoStartMs = 0L;
    private long panelRevealStartMs = 0L;
    private final Runnable idleClosePredictor = this::runIdleClosePredictor;
    private boolean idleClosePredictorScheduled = false;
    private long closeHysteresisSinceElapsedMs = 0L;

    private FrameLayout rootContainer;
    private DepthSceneView depthSceneView;
    private WakeFrameView wakeFrameView;
    private HingeVeilView veilView;
    private SinglePanelFrameView singleFrameView;
    private SinglePanelVeilView singleVeilView;
    private SinglePanel3DView single3dView;
    private SurfaceView blurSurfaceView;
    private WindowManager.LayoutParams layoutParams;
    private boolean attached = false;
    // Hold the current screen brightness via the overlay window while a veil/curl animation runs;
    // window screenBrightness overrides automatic brightness until the animation window is
    // released, after which the system's normal auto-brightness resumes.
    private boolean brightnessLockActive = false;
    private float lockedScreenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
    private Bitmap capturedBitmap;
    private Bitmap curlCapturedBitmap;
    private BlurPyramid curlBlurPyramid;
    private int curlCaptureGeneration = 0;
    private long curl3dFadeStartMs = 0L;
    private static final long CURL_3D_FADE_MS = 90L;

    private FrameLayout curtainContainer;
    private CurtainView curtainView;
    private WindowManager.LayoutParams curtainLayoutParams;
    private boolean curtainAttached = false;
    private Bitmap curtainSnapshot;
    private Bitmap wakeSceneBitmap;
    private boolean singlePanelVerticalHinge = true;
    private boolean singlePanelMovingFirst = false;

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
    private float closingStartAngleDeg = 0f;
    private float hingeSampleAngle = -1f;
    private long hingeSampleTimeMs = 0L;
    private float hingeVelocityDegPerMs = 0f;
    private float hingeSampleIntervalMs = HINGE_DEFAULT_INTERVAL_MS;
    private float hingePredictedAngle = -1f;
    // 50 Hz dual-gyro complementary angle tracker (integrates (gy0 - gy1) between sparse hinge HAL samples).
    private float gyroIntegratedAngle = -1f;
    private long lastGyroIntegrateMs = 0L;
    private static final float RAD_TO_DEG = 57.2957795f;

    // Tracks downward closing motion while IDLE so folding 180° -> 0° engages the reverse 3D veil.
    private float idleAnchorAngle = -1f;
    private long idleAnchorTimeMs = 0L;

    private long finishStartMs = 0L;
    private float finishStartProgress = 0f;

    public VeilOverlayController(Context context, int windowType) {
        this.context = context;
        this.windowManager = context.getSystemService(WindowManager.class);
        this.displayManager = context.getSystemService(DisplayManager.class);
        this.keyguardManager = context.getSystemService(KeyguardManager.class);
        this.powerManager = context.getSystemService(PowerManager.class);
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
            postureClassifier.reset();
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

    /** Feed 50 Hz dual-IMU samples (IMU_0 = physical RIGHT, IMU_1 = physical LEFT) into ML classifier. */
    public void onDualImuSample(long elapsedMs,
                                float gx0, float gy0, float gz0,
                                float gx1, float gy1, float gz1,
                                float az0, float az1) {
        mainHandler.post(() -> {
            postureClassifier.pushImuSample(elapsedMs, gx0, gy0, gz0, gx1, gy1, gz1, az0, az1);
            // Integrate 50 Hz relative hinge angular velocity (gy0 - gy1) for zero-step 60 fps curl tracking.
            if (gyroIntegratedAngle >= 0f && lastGyroIntegrateMs > 0L) {
                long dtMs = elapsedMs - lastGyroIntegrateMs;
                if (dtMs > 0L && dtMs < 150L) {
                    float dDeg = (gy0 - gy1) * RAD_TO_DEG * (dtMs / 1000f);
                    gyroIntegratedAngle = Math.max(0f, Math.min(360f, gyroIntegratedAngle + dDeg));
                }
            }
            lastGyroIntegrateMs = elapsedMs;
            if (!prefs.isEnabled() || !isInteractive() || latestAngleDeg < 0f) return;

            if (state == State.IDLE && isDualDisplayNow()) {
                float angle = predictHingeAngle(elapsedMs);
                if (angle > CURL_TRIGGER_ANGLE_DEG) {
                    PostureClassifier.Prediction p =
                            postureClassifier.classify(elapsedMs, angle, lastKnownComposition);
                    if ((p.predictedClass == PostureClassifier.CLASS_CURL_BACK_RIGHT
                            || p.predictedClass == PostureClassifier.CLASS_CURL_BACK_LEFT)
                            && p.confidence >= ML_TRIGGER_CONFIDENCE
                            && p.hingeGyroDiff > 0.35f
                            && p.foldPurity >= 0.40f) {
                        Log.d(TAG, String.format(java.util.Locale.US,
                                "ML CURL_BACK trigger: %s (conf=%.2f, dom=%.2f, diff=%.2f, purity=%.2f, ang=%.1f°)",
                                PostureClassifier.className(p.predictedClass),
                                p.confidence, p.gyroDominance, p.hingeGyroDiff, p.foldPurity, angle));
                        startFoldBackCurl(p.stationaryPhysicalPanel);
                        return;
                    }
                    if ((p.predictedClass == PostureClassifier.CLASS_UNCURL_RIGHT
                            || p.predictedClass == PostureClassifier.CLASS_UNCURL_LEFT)
                            && p.confidence >= ML_TRIGGER_CONFIDENCE
                            && angle > CURL_START_ANGLE_DEG + 10f
                            && angle <= CURL_END_ANGLE_DEG
                            && p.hingeGyroDiff < -0.35f) {
                        Log.d(TAG, String.format(java.util.Locale.US,
                                "ML UNCURL trigger: %s (conf=%.2f, dom=%.2f, diff=%.2f, ang=%.1f°)",
                                PostureClassifier.className(p.predictedClass),
                                p.confidence, p.gyroDominance, p.hingeGyroDiff, angle));
                        startUncurl(p.stationaryPhysicalPanel);
                    }
                }
            } else if (state == State.FOLD_CURL && !curlDemo && !curlSideCorrected) {
                long ageMs = SystemClock.uptimeMillis() - startTimeMs;
                if (ageMs <= ML_FLIP_WINDOW_MS) {
                    float angle = predictHingeAngle(elapsedMs);
                    PostureClassifier.Prediction p =
                            postureClassifier.classify(elapsedMs, angle, lastKnownComposition);
                    if ((p.predictedClass == PostureClassifier.CLASS_CURL_BACK_RIGHT
                            || p.predictedClass == PostureClassifier.CLASS_CURL_BACK_LEFT)
                            && p.confidence >= ML_FLIP_CONFIDENCE
                            && p.stationaryPhysicalPanel >= 0
                            && p.stationaryPhysicalPanel != curlStationarySide) {
                        curlSideCorrected = true;
                        curlStationarySide = p.stationaryPhysicalPanel;
                        Log.d(TAG, String.format(java.util.Locale.US,
                                "ML CURL_BACK side corrected -> stationary=%d (%s conf=%.2f)",
                                curlStationarySide, PostureClassifier.className(p.predictedClass), p.confidence));
                        Bitmap keepBmp = curlCapturedBitmap;
                        BlurPyramid keepPyr = curlBlurPyramid;
                        curlCapturedBitmap = null;
                        curlBlurPyramid = null;
                        attachSinglePanelOverlay(curlStationarySide, keepBmp, keepPyr);
                        if (keepBmp == null) {
                            requestCurl3dScreenshot();
                        }
                        applyCurlVisuals(displayProgress);
                    }
                }
            }
        });
    }

    public void onHingeAngle(float angleDeg, long sampleTimeMs) {
        mainHandler.post(() -> {
            latestAngleDeg = angleDeg;
            long now = SystemClock.uptimeMillis();
            updateHingeSample(angleDeg, sampleTimeMs > 0L ? sampleTimeMs : SystemClock.elapsedRealtime());
            pollDisplayComposition(now);
            if (state == State.IDLE) {
                if (maybeStartFoldBackCurl(angleDeg)) {
                    return;
                }
                if (maybeStartCurlForward(angleDeg)) {
                    return;
                }
                handleIdleAngleForClose(angleDeg, now);
                if (state == State.IDLE) {
                    scheduleIdleClosePrediction();
                }
                return;
            }
            if (state == State.FOLD_CURL || state == State.UNCURL || state == State.PANEL_REVEAL) {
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

            targetProgress = trackingProgressForAngle(angleDeg);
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
        // Anchor complementary gyro-integrated angle gently toward each real hinge HAL sample.
        if (gyroIntegratedAngle < 0f || Math.abs(angleDeg - gyroIntegratedAngle) > 25f) {
            gyroIntegratedAngle = angleDeg;
        } else {
            gyroIntegratedAngle = gyroIntegratedAngle * 0.45f + angleDeg * 0.55f;
        }
    }

    private void resetHingePrediction() {
        closingStartAngleDeg = 0f;
        hingeSampleAngle = -1f;
        hingeSampleTimeMs = 0L;
        hingeVelocityDegPerMs = 0f;
        hingeSampleIntervalMs = HINGE_DEFAULT_INTERVAL_MS;
        hingePredictedAngle = -1f;
        gyroIntegratedAngle = -1f;
        lastGyroIntegrateMs = 0L;
    }

    /** High-frequency (50 Hz gyro-integrated) hinge angle for silky curl/uncurl tracking. */
    private float smoothCurlAngle(long nowElapsedMs) {
        if (gyroIntegratedAngle >= 0f && lastGyroIntegrateMs > 0L
                && (nowElapsedMs - lastGyroIntegrateMs) < 150L) {
            return gyroIntegratedAngle;
        }
        return predictHingeAngle(nowElapsedMs);
    }

    /**
     * Advance targetProgress between sparse hinge samples by extrapolating the angle with the
     * smoothed angular velocity. After the expected sample interval (plus a short grace window)
     * the extrapolation eases back to the last real sample so stopping does not overshoot.
     */
    private void applyHingePrediction(long nowElapsedMs) {
        if (state != State.TRACKING) return;
        targetProgress = trackingProgressForAngle(predictHingeAngle(nowElapsedMs));
    }

    private float trackingProgressForAngle(float angleDeg) {
        if (closingSession && closingStartAngleDeg > START_ANGLE_DEG + 1f) {
            return clamp01((angleDeg - START_ANGLE_DEG)
                    / (closingStartAngleDeg - START_ANGLE_DEG));
        }
        return angleToProgress(angleDeg);
    }

    /** Extrapolated hinge angle at now (or the last sample when motion is quiet). */
    private float predictHingeAngle(long nowElapsedMs) {
        if (hingeSampleAngle < 0f || hingeSampleTimeMs <= 0L) return latestAngleDeg;
        float velocity = hingeVelocityDegPerMs;
        if (Math.abs(velocity) < HINGE_MIN_VELOCITY_DEG_PER_MS) return hingeSampleAngle;
        long gap = nowElapsedMs - hingeSampleTimeMs;
        if (gap <= 0L || gap > 2500L) return hingeSampleAngle;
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
        return predictedAngle;
    }

    private static float curlProgressForAngle(float angleDeg) {
        return clamp01((CURL_END_ANGLE_DEG - angleDeg)
                / (CURL_END_ANGLE_DEG - CURL_START_ANGLE_DEG));
    }

    // ---------------------------------------------------------------------------------------
    // Folded-back single-panel curl/uncurl (180° <-> 360°)
    // ---------------------------------------------------------------------------------------

    /** Service forwards the Kuu composition setting observer (0 left, 1 right, 2 dual). */
    public void onDisplayCompositionChanged(int composition) {
        mainHandler.post(() -> applyDisplayComposition(composition, true));
    }

    public void setInitialDisplayComposition(int composition) {
        mainHandler.post(() -> applyDisplayComposition(composition, false));
    }

    private int readDuoComposition() {
        try {
            return Settings.Global.getInt(context.getContentResolver(), KEY_DUO_COMPOSITION, -1);
        } catch (Throwable t) {
            return -1;
        }
    }

    private void pollDisplayComposition(long nowMs) {
        if (nowMs - lastCompositionPollMs < 100L) return;
        lastCompositionPollMs = nowMs;
        int comp = readDuoComposition();
        if (comp >= 0 && comp != lastKnownComposition) {
            applyDisplayComposition(comp, lastKnownComposition >= 0);
        }
    }

    private void applyDisplayComposition(int composition, boolean notify) {
        if (composition < 0 || composition > 2) return;
        int prev = lastKnownComposition;
        if (composition == prev) {
            if (composition == 0 || composition == 1) lastSingleComposition = composition;
            return;
        }
        lastKnownComposition = composition;
        if (composition == COMPOSITION_LEFT || composition == COMPOSITION_RIGHT) {
            lastSingleComposition = composition;
        }
        Log.d(TAG, "Display composition " + prev + " -> " + composition);
        if (notify && prev >= 0) {
            if (composition != COMPOSITION_DUAL) {
                if (state == State.FOLD_CURL || state == State.UNCURL) {
                    onSwitchedToSingle();
                }
            } else if (prev != COMPOSITION_DUAL) {
                if (state == State.PANEL_REVEAL) {
                    dismissImmediately();
                }
                if (state == State.IDLE && isInteractive()) {
                    startUncurl();
                }
            }
        }
    }

    private boolean isMetricsDual(int w, int h) {
        return Math.max(w, h) >= 2200;
    }

    private boolean isDualDisplayNow() {
        if (lastKnownComposition == COMPOSITION_DUAL) return true;
        if (lastKnownComposition == COMPOSITION_LEFT || lastKnownComposition == COMPOSITION_RIGHT) {
            return false;
        }
        try {
            android.graphics.Rect bounds = windowManager.getCurrentWindowMetrics().getBounds();
            return isMetricsDual(bounds.width(), bounds.height());
        } catch (Throwable t) {
            return true;
        }
    }

    private boolean isSingleDisplayMetricsNow() {
        try {
            android.graphics.Rect bounds = windowManager.getCurrentWindowMetrics().getBounds();
            return !isMetricsDual(bounds.width(), bounds.height());
        } catch (Throwable t) {
            return false;
        }
    }

    private boolean isInteractive() {
        return powerManager == null || powerManager.isInteractive();
    }

    private boolean maybeStartFoldBackCurl(float angleDeg) {
        if (!prefs.isEnabled() || !isInteractive()) return false;
        if (!isDualDisplayNow()) return false;
        if (angleDeg <= CURL_TRIGGER_ANGLE_DEG) return false;
        if (hingeVelocityDegPerMs <= CURL_TRIGGER_MIN_VELOCITY_DEG_PER_MS) return false;
        startFoldBackCurl();
        return true;
    }

    /** Unfolding in the folded-back range (300° -> 180°) without a composition event. */
    private boolean maybeStartCurlForward(float angleDeg) {
        if (!prefs.isEnabled() || !isInteractive()) return false;
        if (!isDualDisplayNow()) return false;
        if (angleDeg <= CURL_START_ANGLE_DEG + 10f || angleDeg > CURL_END_ANGLE_DEG) return false;
        if (hingeVelocityDegPerMs >= -CURL_TRIGGER_MIN_VELOCITY_DEG_PER_MS) return false;
        startUncurl();
        return true;
    }

    private void startFoldBackCurl() {
        mainHandler.removeCallbacks(idleClosePredictor);
        idleClosePredictorScheduled = false;
        closeHysteresisSinceElapsedMs = 0L;
        hideCurtain();
        removeMainOverlay();
        curlDemo = false;
        curlReverting = false;
        curlSideCorrected = false;
        long nowElapsed = SystemClock.elapsedRealtime();
        float angleNow = predictHingeAngle(nowElapsed);
        int inferred = postureClassifier.inferStationaryPhysicalPanel(
                nowElapsed, angleNow, lastKnownComposition, true, lastSingleComposition);
        startFoldBackCurl(inferred);
    }

    private void startFoldBackCurl(int stationaryPhysicalPanel) {
        mainHandler.removeCallbacks(idleClosePredictor);
        idleClosePredictorScheduled = false;
        closeHysteresisSinceElapsedMs = 0L;
        hideCurtain();
        removeMainOverlay();
        curlDemo = false;
        curlReverting = false;
        curlSideCorrected = false;
        curlStationarySide = (stationaryPhysicalPanel == COMPOSITION_LEFT || stationaryPhysicalPanel == COMPOSITION_RIGHT)
                ? stationaryPhysicalPanel : lastSingleComposition;
        Choreographer.getInstance().removeFrameCallback(this);
        state = State.FOLD_CURL;
        displayProgress = 1f;
        long now = SystemClock.uptimeMillis();
        startTimeMs = now;
        lastFrameNanos = 0L;
        startBrightnessLock();
        // Reversed, single-panel adaptation of the standard opening veil: live blur/dim +
        // subtle hinge-tracked 3D perspective fold + blurred wake frame + hinge gradient/crease.
        attachSinglePanelOverlay(curlStationarySide, null, null);
        requestCurl3dScreenshot();
        targetProgress = curlProgressForAngle(predictHingeAngle(SystemClock.elapsedRealtime()));
        Log.d(TAG, String.format(java.util.Locale.US,
                "FOLD CURL start angle=%.1f° stationary=%d rot=%d target=%.2f",
                predictHingeAngle(SystemClock.elapsedRealtime()), curlStationarySide, currentDisplayRotation(), targetProgress));
        applyCurlVisuals(displayProgress);
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void requestCurl3dScreenshot() {
        if (screenshotProvider == null) return;
        final int gen = ++curlCaptureGeneration;
        screenshotProvider.capture(bmp -> {
            if (bmp == null) return;
            blurExecutor.execute(() -> {
                BlurPyramid pyr = BlurPyramid.build(bmp);
                mainHandler.post(() -> {
                    if (gen != curlCaptureGeneration || !attached || single3dView == null
                            || (state != State.FOLD_CURL && state != State.UNCURL)) {
                        if (pyr != null) pyr.recycle();
                        if (!bmp.isRecycled()) bmp.recycle();
                        return;
                    }
                    if (curlBlurPyramid != null) curlBlurPyramid.recycle();
                    if (curlCapturedBitmap != null && !curlCapturedBitmap.isRecycled()) {
                        curlCapturedBitmap.recycle();
                    }
                    curlCapturedBitmap = bmp;
                    curlBlurPyramid = pyr;
                    curl3dFadeStartMs = SystemClock.uptimeMillis();
                    single3dView.setSource(bmp, pyr);
                    applyCurlVisuals(displayProgress);
                    Log.d(TAG, "Single-panel 3D curl pyramid attached (" + bmp.getWidth() + "x" + bmp.getHeight() + ")");
                });
            });
        });
    }

    /**
     * Once the moving panel is nearly fully curled (angle >= ~297°) freeze the stationary panel
     * with its pre-curl screenshot before the display composition switches to single panel.
     * The still-live dual-screen UI can then resize/reflow underneath this cover invisibly.
     */
    private void maybeAttachStationaryRevealCover() {
        if (state != State.FOLD_CURL || curlDemo || curlReverting || curtainAttached) return;
        if (targetProgress > 0.05f) return;
        Bitmap snapshot = curlCapturedBitmap;
        if (snapshot == null || snapshot.isRecycled()) return;
        singlePanelMovingFirst = isMovingPanelFirstOnScreen(curlStationarySide,
                snapshot.getWidth() >= snapshot.getHeight());
        singlePanelVerticalHinge = snapshot.getWidth() >= snapshot.getHeight();
        showStationaryCurtain(1f, snapshot, curlStationarySide,
                singlePanelMovingFirst, singlePanelVerticalHinge);
    }

    private void finishFoldCurl(boolean reveal) {
        curlReverting = false;
        curlDemo = false;
        hideCurtain();
        dismissImmediately();
        state = State.IDLE;
        idleAnchorAngle = latestAngleDeg;
        idleAnchorTimeMs = SystemClock.uptimeMillis();
        Log.d(TAG, "FOLD CURL reverted to flat");
    }

    private void onSwitchedToSingle() {
        curlReverting = false;
        curlDemo = false;
        // Cover the stationary panel with the pre-switch screenshot BEFORE removing the curl
        // overlay / allowing the single-panel reflow to show. This prevents both the brief
        // black flash (old full-screen black curtain) and visible text-size reflow during the
        // display resize.
        if (!prefs.isEnabled()) {
            dismissImmediately();
            return;
        }
        if (!curtainAttached) {
            showStationaryCurtain(1f, curlCapturedBitmap, curlStationarySide,
                    singlePanelMovingFirst, singlePanelVerticalHinge);
        }
        // Reset curl state and remove the moving-panel overlay, but keep the snapshot curtain.
        dismissForPanelReveal();
        startPanelReveal();
    }

    /** Cross-fade the pre-switch stationary-panel snapshot into the freshly laid out single UI. */
    private void startPanelReveal() {
        if (!prefs.isEnabled()) {
            dismissImmediately();
            return;
        }
        state = State.PANEL_REVEAL;
        displayProgress = 0f;
        targetProgress = 1f;
        startBrightnessLock();
        panelRevealStartMs = SystemClock.uptimeMillis() + PANEL_REVEAL_HOLD_MS;
        startTimeMs = panelRevealStartMs;
        lastFrameNanos = 0L;
        if (curtainAttached) {
            curtainView.setCoverAllAlpha(1f);
        } else {
            showStationaryCurtain(1f, null, curlStationarySide,
                    singlePanelMovingFirst, singlePanelVerticalHinge);
        }
        Choreographer.getInstance().postFrameCallback(this);
        Log.d(TAG, "Panel switch -> single; revealing single-screen UI");
    }

    private void startUncurl() {
        startUncurl(-1);
    }

    private void startUncurl(int explicitStationarySide) {
        if (!prefs.isEnabled() || !isInteractive()) return;
        if (state != State.IDLE) return;
        if (lastKnownComposition != COMPOSITION_DUAL) return;
        if (isSingleDisplayMetricsNow()) {
            // Display metrics may trail the composition setting by a frame; retry shortly.
            mainHandler.postDelayed(() -> {
                if (state == State.IDLE && lastKnownComposition == COMPOSITION_DUAL
                        && isInteractive()) {
                    startUncurl(explicitStationarySide);
                }
            }, 24L);
            return;
        }
        hideCurtain();
        removeMainOverlay();
        uncurlDemo = false;
        uncurlReverting = false;
        long nowElapsed = SystemClock.elapsedRealtime();
        float angleNow = predictHingeAngle(nowElapsed);
        if (explicitStationarySide == COMPOSITION_LEFT || explicitStationarySide == COMPOSITION_RIGHT) {
            curlStationarySide = explicitStationarySide;
        } else {
            curlStationarySide = postureClassifier.inferStationaryPhysicalPanel(
                    nowElapsed, angleNow, lastKnownComposition, false, lastSingleComposition);
        }
        state = State.UNCURL;
        // Reverse of curl-back, driven by hinge angle from 300° (curled) to 180° (flat).
        float initialProgress = curlProgressForAngle(angleNow);
        displayProgress = initialProgress;
        targetProgress = initialProgress;
        startTimeMs = SystemClock.uptimeMillis();
        lastFrameNanos = 0L;
        startBrightnessLock();
        attachSinglePanelOverlay(curlStationarySide, null, null);
        applyCurlVisuals(displayProgress);
        Choreographer.getInstance().postFrameCallback(this);
        Log.d(TAG, String.format(java.util.Locale.US,
                "UNCURL start angle=%.1f° stationary=%d rot=%d progress=%.2f",
                angleNow, curlStationarySide, currentDisplayRotation(), initialProgress));
    }

    private void finishUncurl() {
        uncurlDemo = false;
        uncurlReverting = false;
        hideCurtain();
        dismissImmediately();
        state = State.IDLE;
        idleAnchorAngle = latestAngleDeg;
        idleAnchorTimeMs = SystemClock.uptimeMillis();
        Log.d(TAG, "UNCURL complete");
    }

    private float closeTriggerEffectiveDeg() {
        return CLOSE_TRIGGER_ANGLE_DEG - CLOSE_HYSTERESIS_DEG;
    }

    /**
     * The hinge HAL samples sparsely (~100-250 ms) while folding quickly, so a hard 180°
     * threshold on raw samples can first be seen far lower. Extrapolate the in-flight fold at
     * 16 ms intervals while IDLE so the close is confirmed as it crosses the hysteresis
     * threshold just below 180°.
     */
    private void scheduleIdleClosePrediction() {
        if (state != State.IDLE || !prefs.isEnabled() || !isInteractive()) return;
        if (hingeSampleAngle < 0f || hingeSampleAngle > END_ANGLE_DEG + 45f) return;
        if (idleAnchorAngle < 0f) return;
        boolean velocityDown = hingeVelocityDegPerMs <= -HINGE_MIN_VELOCITY_DEG_PER_MS;
        boolean confirming = closeHysteresisSinceElapsedMs > 0L;
        if (!velocityDown && !confirming) return;
        if (!confirming && (idleAnchorAngle - hingeSampleAngle) < -90f) return;
        if (!idleClosePredictorScheduled) {
            idleClosePredictorScheduled = true;
            mainHandler.postDelayed(idleClosePredictor, 16L);
        }
    }

    private void runIdleClosePredictor() {
        idleClosePredictorScheduled = false;
        if (state != State.IDLE || !prefs.isEnabled() || !isInteractive()) {
            closeHysteresisSinceElapsedMs = 0L;
            return;
        }
        if (hingeSampleAngle < 0f) return;
        long nowElapsed = SystemClock.elapsedRealtime();
        long gap = nowElapsed - hingeSampleTimeMs;
        long cap = (long) (hingeSampleIntervalMs * HINGE_PREDICT_HOLD_FACTOR);
        boolean velocityDown = hingeVelocityDegPerMs <= -HINGE_MIN_VELOCITY_DEG_PER_MS;
        boolean withinPredict = velocityDown && gap > 0L
                && gap <= cap + (long) HINGE_PREDICT_FADE_MS + 40L;
        if (!withinPredict && closeHysteresisSinceElapsedMs == 0L) return;
        float angle = withinPredict ? predictHingeAngle(nowElapsed) : hingeSampleAngle;
        if (angle > END_ANGLE_DEG + 45f) {
            closeHysteresisSinceElapsedMs = 0L;
            return;
        }
        long nowMs = SystemClock.uptimeMillis();
        if (evaluateIdleCloseCandidate(angle, nowMs)) return;
        if (state == State.IDLE
                && (closeHysteresisSinceElapsedMs > 0L || withinPredict)) {
            idleClosePredictorScheduled = true;
            mainHandler.postDelayed(idleClosePredictor, 16L);
        }
    }

    /** Returns true once the close animation has been started. */
    private boolean evaluateIdleCloseCandidate(float angleDeg, long nowMs) {
        if (!prefs.isEnabled() || !isInteractive()) {
            closeHysteresisSinceElapsedMs = 0L;
            return false;
        }
        float effective = closeTriggerEffectiveDeg();
        boolean candidate = angleDeg <= effective
                && idleAnchorAngle >= 0f
                && (nowMs - idleAnchorTimeMs) <= IDLE_WINDOW_RESET_MS
                && (idleAnchorAngle - angleDeg) >= CLOSE_ARM_DROP_DEG;
        if (!candidate) {
            closeHysteresisSinceElapsedMs = 0L;
            return false;
        }
        long nowElapsed = SystemClock.elapsedRealtime();
        if (!postureClassifier.isIntentionalClose(nowElapsed, angleDeg, lastKnownComposition)) {
            if (closeHysteresisSinceElapsedMs != 0L) {
                Log.d(TAG, String.format(java.util.Locale.US,
                        "Close candidate %.1f° rejected by ML jostle filter", angleDeg));
                closeHysteresisSinceElapsedMs = 0L;
            }
            return false;
        }
        if (closeHysteresisSinceElapsedMs == 0L) {
            closeHysteresisSinceElapsedMs = nowElapsed;
            Log.d(TAG, String.format(java.util.Locale.US,
                    "Close candidate %.1f° (anchor=%.1f°, threshold=%.1f°), confirming %dms",
                    angleDeg, idleAnchorAngle, effective, CLOSE_HYSTERESIS_CONFIRM_MS));
            return false;
        }
        if (nowElapsed - closeHysteresisSinceElapsedMs >= CLOSE_HYSTERESIS_CONFIRM_MS) {
            closeHysteresisSinceElapsedMs = 0L;
            Log.d(TAG, String.format(java.util.Locale.US,
                    "ML-verified CLOSE trigger at %.1f° after %dms hysteresis",
                    angleDeg, CLOSE_HYSTERESIS_CONFIRM_MS));
            beginClosing(angleDeg, nowMs);
            return true;
        }
        return false;
    }

    private void handleIdleAngleForClose(float angleDeg, long nowMs) {
        if (!prefs.isEnabled()) {
            idleAnchorAngle = angleDeg;
            idleAnchorTimeMs = nowMs;
            closeHysteresisSinceElapsedMs = 0L;
            return;
        }
        if (angleDeg > END_ANGLE_DEG + 45f) {
            idleAnchorAngle = angleDeg;
            idleAnchorTimeMs = nowMs;
            closeHysteresisSinceElapsedMs = 0L;
            return;
        }
        if (idleAnchorAngle < 0f || angleDeg > idleAnchorAngle || (nowMs - idleAnchorTimeMs) > IDLE_WINDOW_RESET_MS) {
            idleAnchorAngle = angleDeg;
            idleAnchorTimeMs = nowMs;
            closeHysteresisSinceElapsedMs = 0L;
            return;
        }
        evaluateIdleCloseCandidate(angleDeg, nowMs);
    }

    /** Preview the folded-back second-panel curl (dual -> single) and reverse uncurl. */
    public void playCurlPreview() {
        mainHandler.post(() -> {
            hideCurtain();
            removeMainOverlay();
            endBrightnessLock();
            powerOpenGeneration++;
            mainHandler.removeCallbacks(powerOpenDisplayCheck);
            mainHandler.removeCallbacks(powerOpenScreenshotTimeout);
            mainHandler.removeCallbacks(idleClosePredictor);
            idleClosePredictorScheduled = false;
            closeHysteresisSinceElapsedMs = 0L;
            Choreographer.getInstance().removeFrameCallback(this);
            state = State.IDLE;
            startCurlPreview();
        });
    }

    private void startCurlPreview() {
        hideCurtain();
        removeMainOverlay();
        if (screenshotProvider != null) {
            final int gen = ++curlCaptureGeneration;
            screenshotProvider.capture(bmp -> blurExecutor.execute(() -> {
                BlurPyramid pyr = bmp != null ? BlurPyramid.build(bmp) : null;
                mainHandler.post(() -> {
                    if (gen != curlCaptureGeneration) {
                        if (pyr != null) pyr.recycle();
                        if (bmp != null && !bmp.isRecycled()) bmp.recycle();
                        return;
                    }
                    startCurlPreviewWithBitmap(bmp, pyr);
                });
            }));
        } else {
            startCurlPreviewWithBitmap(null, null);
        }
    }

    private void startCurlPreviewWithBitmap(Bitmap bmp, BlurPyramid pyr) {
        hideCurtain();
        removeMainOverlay();
        curlStationarySide = lastSingleComposition;
        curlDemo = true;
        curlReverting = false;
        state = State.FOLD_CURL;
        displayProgress = 1f;
        targetProgress = 0f;
        curlDemoStartMs = SystemClock.uptimeMillis();
        curl3dFadeStartMs = curlDemoStartMs - CURL_3D_FADE_MS;
        startTimeMs = curlDemoStartMs;
        lastFrameNanos = 0L;
        startBrightnessLock();
        attachSinglePanelOverlay(curlStationarySide, bmp, pyr);
        applyCurlVisuals(displayProgress);
        Choreographer.getInstance().postFrameCallback(this);
        Log.d(TAG, "CURL preview start (3d=" + (bmp != null) + ")");
    }

    private void beginUncurlDemo() {
        hideCurtain();
        state = State.UNCURL;
        uncurlDemo = true;
        displayProgress = 0f;
        targetProgress = 1f;
        startTimeMs = SystemClock.uptimeMillis();
        lastFrameNanos = 0L;
        startBrightnessLock();
        applyCurlVisuals(0f);
        Choreographer.getInstance().postFrameCallback(this);
        Log.d(TAG, "UNCURL preview start");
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
        startBrightnessLock();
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
            blurExecutor.shutdownNow();
        });
    }

    private void beginTracking(float initialProgress) {
        dismissImmediately();
        startBrightnessLock();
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
        startBrightnessLock();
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
        closingStartAngleDeg = 0f;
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
        if (state == State.FOLD_CURL || state == State.UNCURL || state == State.PANEL_REVEAL) {
            dismissImmediately();
        }
        powerOpenGeneration++;
        powerOpenWaitingForScreenshot = false;
        powerOpenWaitingForDisplay = false;
        mainHandler.removeCallbacks(powerOpenDisplayCheck);
        mainHandler.removeCallbacks(powerOpenScreenshotTimeout);
        previewPendingReopen = false;
        recycleWakeScene();
        hideCurtain();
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
        startBrightnessLock();
        powerCloseStartProgress = clamp01(displayProgress);
        displayProgress = powerCloseStartProgress;
        startTimeMs = SystemClock.uptimeMillis();
        lastFrameNanos = 0L;
        applyVisuals(displayProgress, true);
        Choreographer.getInstance().postFrameCallback(this);
    }

    private void startPowerClosingWithBitmap(Bitmap bmp, float startProgress, boolean preview) {
        dismissImmediately();
        startBrightnessLock();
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
            startBrightnessLock();
            attachOverlay(1, 0.005f, null);
        } else {
            startBrightnessLock();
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
            // instantly even on the lockscreen; never block the wake reveal on a fresh
            // takeScreenshot() (ScreenCapture waits for SurfaceFlinger while it powers the
            // panels, which added ~0.5 s to screen-on).
            Bitmap cached = wakeSceneBitmap;
            if (cached != null && !cached.isRecycled()) {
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
        dismissKeepingBrightnessLock();
        startBrightnessLock();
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
        mainHandler.removeCallbacks(idleClosePredictor);
        idleClosePredictorScheduled = false;
        closeHysteresisSinceElapsedMs = 0L;
        attachClosingOverlay(currentAngle, nowMs);
    }

    /**
     * Hinge closing uses the same live dark-glass opening visuals in reverse (live
     * FLAG_BLUR_BEHIND/FLAG_DIM_BEHIND, WakeFrameView and HingeVeilView) instead of a
     * screenshot / DepthSceneView 3D fold, so closing mirrors opening.
     */
    private void attachClosingOverlay(float currentAngle, long nowMs) {
        dismissImmediately();
        startBrightnessLock();
        attachOverlay(1, 0.005f, null);
        if (!attached) {
            state = State.IDLE;
            return;
        }
        state = State.TRACKING;
        // Start from a completely clear frame and map closing progress relative to the angle at
        // which closing began; avoids jumping straight into a mid-strength blur/frame when the
        // detection/confirmation lags the physical fold.
        closingStartAngleDeg = Math.max(currentAngle, START_ANGLE_DEG + 1f);
        displayProgress = 1f;
        targetProgress = 1f;
        startTimeMs = nowMs;
        lastMotionTimeMs = nowMs;
        firstWakeAngle = currentAngle;
        lastMotionAngle = currentAngle;
        receivedSampleSinceWake = true;
        hasSeenMotion = true;
        closingSession = true;
        previewPowerClose = false;
        lastFrameNanos = 0L;
        applyVisuals(displayProgress, true);
        Choreographer.getInstance().postFrameCallback(this);
        Log.d(TAG, String.format(java.util.Locale.US,
                "Veil attached for CLOSE at %.2f° (live, non-3D, subtle start)", currentAngle));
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
        if (state == State.IDLE) {
            return;
        }
        boolean panelAnim = state == State.FOLD_CURL || state == State.UNCURL
                || state == State.PANEL_REVEAL;
        if (!attached && !curtainAttached && !panelAnim) {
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
                endBrightnessLock();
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
        } else if (state == State.FOLD_CURL) {
            if (curlDemo) {
                float t = clamp01((nowMs - curlDemoStartMs) / 520f);
                float eased = t * t * (3f - 2f * t);
                displayProgress = 1f - eased;
                applyCurlVisuals(displayProgress);
                if (t >= 1f) {
                    beginUncurlDemo();
                } else {
                    Choreographer.getInstance().postFrameCallback(this);
                }
            } else {
                long elapsed = SystemClock.elapsedRealtime();
                float angle = smoothCurlAngle(elapsed);
                if (!curlReverting && (elapsed - hingeSampleTimeMs) > CURL_IDLE_REVERT_MS) {
                    curlReverting = true;
                    Log.d(TAG, "Fold curl idle timeout; reverting");
                }
                if (curlReverting || angle < CURL_EXIT_ANGLE_DEG) {
                    targetProgress = 1f;
                } else {
                    targetProgress = curlProgressForAngle(angle);
                }
                float factor = 1f - (float) Math.exp(-dtSec * 14f);
                displayProgress += (targetProgress - displayProgress) * factor;
                displayProgress = clamp01(displayProgress);
                applyCurlVisuals(displayProgress);
                maybeAttachStationaryRevealCover();
                if (targetProgress >= 0.999f && displayProgress >= 0.992f) {
                    finishFoldCurl(true);
                    return;
                }
                Choreographer.getInstance().postFrameCallback(this);
            }
        } else if (state == State.UNCURL) {
            if (uncurlDemo) {
                float t = clamp01((nowMs - startTimeMs) / (float) UNCURL_DURATION_MS);
                float eased = t * t * (3f - 2f * t);
                displayProgress = eased;
                applyCurlVisuals(displayProgress);
                if (t >= 1f) {
                    finishUncurl();
                    return;
                }
                Choreographer.getInstance().postFrameCallback(this);
            } else {
                long elapsed = SystemClock.elapsedRealtime();
                float angle = smoothCurlAngle(elapsed);
                if (!uncurlReverting
                        && (elapsed - hingeSampleTimeMs) > CURL_IDLE_REVERT_MS) {
                    uncurlReverting = true;
                    Log.d(TAG, "Curl forward idle timeout; clearing");
                }
                if (uncurlReverting || angle <= CURL_START_ANGLE_DEG) {
                    targetProgress = 1f;
                } else {
                    targetProgress = curlProgressForAngle(angle);
                }
                float factor = 1f - (float) Math.exp(-dtSec * 14f);
                displayProgress += (targetProgress - displayProgress) * factor;
                displayProgress = clamp01(displayProgress);
                applyCurlVisuals(displayProgress);
                if (targetProgress >= 0.999f && displayProgress >= 0.992f) {
                    finishUncurl();
                    return;
                }
                Choreographer.getInstance().postFrameCallback(this);
            }
        } else if (state == State.PANEL_REVEAL) {
            float t = clamp01((nowMs - startTimeMs) / (float) PANEL_REVEAL_DURATION_MS);
            float eased = t * t * (3f - 2f * t);
            displayProgress = eased;
            if (curtainAttached && curtainView != null) {
                curtainView.setCoverAllAlpha(clamp01(1f - eased));
            }
            if (t >= 1f) {
                dismissImmediately();
                idleAnchorAngle = latestAngleDeg;
                idleAnchorTimeMs = nowMs;
                Log.d(TAG, "PANEL_REVEAL complete");
                return;
            }
            Choreographer.getInstance().postFrameCallback(this);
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

    /** Reversed/forward single-panel adaptation with single-pass 60fps progressive 3D blur. */
    private void applyCurlVisuals(float progress) {
        float inv = 1f - clamp01(progress);
        float maxBlur = prefs.getMaxBlurPx();
        int baseBlurPx = Math.round(maxBlur * 1.10f * (float) Math.pow(inv, 1.30));
        int openBlurPx = Math.round(maxBlur * 2.10f * (float) Math.pow(inv, 1.25));
        if (state == State.FOLD_CURL || state == State.UNCURL) {
            openBlurPx = Math.max(1, openBlurPx);
        }
        boolean has3d = single3dView != null && single3dView.hasBitmap();
        float sceneAlpha = 0f;
        if (has3d) {
            float fadeIn = clamp01((SystemClock.uptimeMillis() - curl3dFadeStartMs) / (float) CURL_3D_FADE_MS);
            float flatBlend = clamp01(inv / 0.045f);
            sceneAlpha = fadeIn * flatBlend;
            single3dView.setState(inv, sceneAlpha);
            if (singleFrameView != null) {
                singleFrameView.setDepthAndBlur(inv * (1f - sceneAlpha), baseBlurPx);
            }
        } else if (singleFrameView != null) {
            singleFrameView.setDepthAndBlur(inv, baseBlurPx);
        }
        if (singleVeilView != null) {
            singleVeilView.setVeilIntensity(inv);
        }
        // Disable redundant SurfaceFlinger blur once the opaque 3D glass scene fully covers the panel.
        applySinglePanelSfBlur(sceneAlpha >= 0.99f ? 0 : openBlurPx);
    }

    private void applySinglePanelSfBlur(int blurRadius) {
        if (blurSurfaceView == null || singleVeilView == null) return;
        int w = singleVeilView.getWidth();
        int h = singleVeilView.getHeight();
        if (w <= 0 || h <= 0) return;
        if (blurRadius == sfBlurRadiusApplied && w == sfBlurWidth && h == sfBlurHeight) return;
        if (w == sfBlurWidth && h == sfBlurHeight && sfBlurRadiusApplied >= 1) {
            int step = Math.max(1, sfBlurRadiusApplied / 16);
            if (Math.abs(blurRadius - sfBlurRadiusApplied) < step) return;
        }
        java.util.List<android.view.BlurRegion> regions = null;
        if (blurRadius >= 1) {
            RoundedRectBlurRegion region = new RoundedRectBlurRegion(
                    new RectF(0f, 0f, w, h), new float[8], 1.0f, (float) blurRadius);
            regions = Collections.singletonList(region);
        }
        try {
            blurSurfaceView.setBlurRegions(regions);
            sfBlurRadiusApplied = blurRadius;
            sfBlurWidth = w;
            sfBlurHeight = h;
            if (!sfBlurLogged) {
                sfBlurLogged = true;
                Log.d(TAG, "Single-panel SF blur region active (radius=" + blurRadius
                        + ", panel=" + w + "x" + h + ")");
            }
        } catch (Throwable t) {
            Log.w(TAG, "Single-panel SF blur region update failed", t);
            sfBlurRadiusApplied = -1;
        }
    }

    private int currentDisplayRotation() {
        try {
            if (displayManager != null) {
                Display d = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
                if (d != null) return d.getRotation();
            }
        } catch (Throwable ignored) {
        }
        return android.view.Surface.ROTATION_0;
    }

    /**
     * Maps physical stationary panel (0 = physical LEFT, 1 = physical RIGHT) and current
     * display rotation into whether the MOVING panel occupies the first screen half
     * (screen-left when vertical hinge, screen-top when horizontal hinge).
     */
    private boolean isMovingPanelFirstOnScreen(int stationaryPhysicalPanel, boolean verticalHinge) {
        int movingPhysical = (stationaryPhysicalPanel == COMPOSITION_LEFT)
                ? COMPOSITION_RIGHT : COMPOSITION_LEFT;
        int rot = currentDisplayRotation();
        if (verticalHinge) {
            // ROTATION_0: physical LEFT (0) is screen-left; ROTATION_180: physical RIGHT (1) is screen-left.
            return rot == android.view.Surface.ROTATION_180
                    ? (movingPhysical == COMPOSITION_RIGHT)
                    : (movingPhysical == COMPOSITION_LEFT);
        } else {
            // ROTATION_90 (CCW 90°): physical RIGHT (1) is screen-top;
            // ROTATION_270 (CW 90°): physical LEFT (0) is screen-top.
            return rot == android.view.Surface.ROTATION_270
                    ? (movingPhysical == COMPOSITION_LEFT)
                    : (movingPhysical == COMPOSITION_RIGHT);
        }
    }

    /**
     * Freeze the display brightness at its current value for the duration of a veil animation.
     * Setting screenBrightness on the overlay window makes Android's DisplayPowerController pick
     * the window-override brightness strategy instead of automatic brightness; removing the
     * override (or the window at animation end) hands control back to auto-brightness.
     */
    private void startBrightnessLock() {
        if (brightnessLockActive) return;
        float current;
        try {
            int setting = Settings.System.getInt(context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS, -1);
            if (setting < 0) {
                return;
            }
            current = Math.max(0f, Math.min(1f, setting / 255f));
        } catch (Throwable t) {
            Log.w(TAG, "Could not read current brightness for animation lock", t);
            return;
        }
        brightnessLockActive = true;
        lockedScreenBrightness = current;
        applyBrightnessLockToOverlays();
        Log.d(TAG, "Brightness locked at " + current + " until animation completes");
    }

    private void endBrightnessLock() {
        if (!brightnessLockActive) return;
        brightnessLockActive = false;
        lockedScreenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        applyBrightnessLockToOverlays();
        Log.d(TAG, "Brightness lock released; auto-brightness resumed");
    }

    private void applyBrightnessLockToOverlays() {
        float value = brightnessLockActive
                ? lockedScreenBrightness : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        if (attached && rootContainer != null && layoutParams != null && windowManager != null) {
            if (layoutParams.screenBrightness != value) {
                layoutParams.screenBrightness = value;
                try {
                    windowManager.updateViewLayout(rootContainer, layoutParams);
                } catch (Throwable t) {
                    Log.w(TAG, "updateViewLayout for brightness lock failed", t);
                }
            }
        }
        if (curtainAttached && curtainContainer != null && curtainLayoutParams != null
                && windowManager != null) {
            if (curtainLayoutParams.screenBrightness != value) {
                curtainLayoutParams.screenBrightness = value;
                try {
                    windowManager.updateViewLayout(curtainContainer, curtainLayoutParams);
                } catch (Throwable t) {
                    Log.w(TAG, "updateViewLayout curtain brightness lock failed", t);
                }
            }
        }
    }

    private void attachSinglePanelOverlay(int stationarySide, Bitmap sceneBitmap, BlurPyramid pyramid) {
        removeMainOverlay();
        if (windowManager == null) {
            if (pyramid != null) pyramid.recycle();
            if (sceneBitmap != null && !sceneBitmap.isRecycled()) sceneBitmap.recycle();
            return;
        }
        int fullW = 0;
        int fullH = 0;
        try {
            android.graphics.Rect b = windowManager.getCurrentWindowMetrics().getBounds();
            fullW = b.width();
            fullH = b.height();
        } catch (Throwable ignored) {
        }
        if (fullW <= 0 || fullH <= 0) {
            if (pyramid != null) pyramid.recycle();
            if (sceneBitmap != null && !sceneBitmap.isRecycled()) sceneBitmap.recycle();
            Log.w(TAG, "Single-panel overlay: missing display metrics");
            return;
        }
        boolean verticalHinge = fullW >= fullH;
        boolean movingFirst = isMovingPanelFirstOnScreen(stationarySide, verticalHinge);
        singlePanelVerticalHinge = verticalHinge;
        singlePanelMovingFirst = movingFirst;
        int panelW;
        int panelH;
        int x;
        int y;
        int hingeEdge;
        if (verticalHinge) {
            panelW = fullW / 2;
            panelH = fullH;
            x = movingFirst ? 0 : panelW;
            y = 0;
            hingeEdge = movingFirst ? HINGE_EDGE_RIGHT : HINGE_EDGE_LEFT;
        } else {
            panelW = fullW;
            panelH = fullH / 2;
            x = 0;
            y = movingFirst ? 0 : panelH;
            hingeEdge = movingFirst ? HINGE_EDGE_BOTTOM : HINGE_EDGE_TOP;
        }
        sfBlurRadiusApplied = -1;
        sfBlurWidth = -1;
        sfBlurHeight = -1;
        sfBlurLogged = false;
        FrameLayout container = new FrameLayout(context);
        container.setBackgroundColor(Color.TRANSPARENT);
        SurfaceView blurView = new SurfaceView(context);
        blurView.setBackgroundColor(Color.TRANSPARENT);
        blurView.getHolder().setFormat(PixelFormat.TRANSLUCENT);
        container.addView(blurView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        SinglePanel3DView panel3d = new SinglePanel3DView(context, hingeEdge, movingFirst, verticalHinge);
        if (sceneBitmap != null && !sceneBitmap.isRecycled()) {
            panel3d.setSource(sceneBitmap, pyramid);
        }
        container.addView(panel3d, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        SinglePanelFrameView frame = new SinglePanelFrameView(context, hingeEdge);
        SinglePanelVeilView veil = new SinglePanelVeilView(context, hingeEdge);
        container.addView(frame, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        container.addView(veil, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // Touchable only within the moved panel (NOT_TOUCH_MODAL lets the stationary panel
        // keep receiving touches); consume all touches so the curling panel is input-blocked.
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                panelW, panelH, x, y, windowType, flags, PixelFormat.TRANSLUCENT);
        container.setOnTouchListener((v, event) -> true);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.screenBrightness = brightnessLockActive
                ? lockedScreenBrightness : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setTitle("HingeVeilSinglePanel");
        container.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int nw = r - l;
            int nh = b - t;
            int ow = or - ol;
            int oh = ob - ot;
            if (ow <= 0 || oh <= 0) return;
            if ((nw != ow || nh != oh)
                    && (state == State.FOLD_CURL || state == State.UNCURL)
                    && Math.max(nw, nh) < 2200) {
                // Display shrank to a single panel while curling/uncurling. Keep the overlay
                // visible (do not blank it) until the stationary snapshot curtain replaces it.
                mainHandler.post(() -> {
                    if (state == State.FOLD_CURL || state == State.UNCURL) {
                        onSwitchedToSingle();
                    }
                });
            }
        });
        try {
            windowManager.addView(container, lp);
            rootContainer = container;
            single3dView = panel3d;
            singleFrameView = frame;
            singleVeilView = veil;
            blurSurfaceView = blurView;
            layoutParams = lp;
            capturedBitmap = null;
            curlCapturedBitmap = sceneBitmap;
            curlBlurPyramid = pyramid;
            lastAppliedBlurPx = -1;
            lastAppliedDim = -1f;
            attached = true;
        } catch (Exception e) {
            if (pyramid != null) pyramid.recycle();
            if (sceneBitmap != null && !sceneBitmap.isRecycled()) sceneBitmap.recycle();
            Log.e(TAG, "Failed to attach single-panel veil overlay", e);
            attached = false;
        }
    }

    private void showCurtainCoverAll(float alpha) {
        showStationaryCurtain(alpha, null, COMPOSITION_LEFT, false, true);
    }

    /**
     * Attach a full-screen cover showing the old stationary panel snapshot (or black when
     * snapshot is null). While the display is still dual, only the stationary half is drawn
     * (the moving-panel curl overlay already covers the other half); once the display shrinks to
     * one panel the same window fills the single panel, hiding its relayout/reflow until reveal.
     */
    private void showStationaryCurtain(float alpha, Bitmap snapshot, int stationarySide,
            boolean movingFirst, boolean verticalHinge) {
        if (windowManager == null) return;
        if (!curtainAttached) {
            FrameLayout c = new FrameLayout(context);
            c.setBackgroundColor(Color.TRANSPARENT);
            CurtainView v = new CurtainView(context);
            c.addView(v, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    windowType,
                    flags,
                    PixelFormat.TRANSLUCENT);
            lp.screenBrightness = brightnessLockActive
                    ? lockedScreenBrightness : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setTitle("HingeVeilCurtain");
            try {
                windowManager.addView(c, lp);
                curtainContainer = c;
                curtainView = v;
                curtainLayoutParams = lp;
                curtainAttached = true;
            } catch (Exception e) {
                Log.w(TAG, "Failed to attach curtain overlay", e);
                return;
            }
        }
        if (snapshot != null && !snapshot.isRecycled()) {
            curtainSnapshot = snapshot;
            curtainView.setSnapshot(snapshot, stationarySide, movingFirst, verticalHinge);
        }
        curtainView.setCoverAllAlpha(clamp01(alpha));
    }

    private void hideCurtain() {
        if (curtainAttached && curtainContainer != null && windowManager != null) {
            try {
                windowManager.removeViewImmediate(curtainContainer);
            } catch (Exception e) {
                Log.w(TAG, "removeViewImmediate curtain failed", e);
            }
        }
        curtainContainer = null;
        curtainView = null;
        curtainLayoutParams = null;
        curtainAttached = false;
        if (curtainSnapshot != null) {
            if (curlCapturedBitmap == curtainSnapshot) curlCapturedBitmap = null;
            if (!curtainSnapshot.isRecycled()) curtainSnapshot.recycle();
            curtainSnapshot = null;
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
        lp.screenBrightness = brightnessLockActive
                ? lockedScreenBrightness : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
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
        dismissCore(true, false);
    }

    /** Replace an overlay mid-animation without releasing the brightness lock. */
    private void dismissKeepingBrightnessLock() {
        dismissCore(true, true);
    }

    private void dismissForPanelReveal() {
        dismissCore(false, true);
    }

    private void dismissCore(boolean hideCurtain, boolean keepBrightnessLock) {
        Choreographer.getInstance().removeFrameCallback(this);
        flushFrameStat();
        powerOpenGeneration++;
        mainHandler.removeCallbacks(powerOpenDisplayCheck);
        mainHandler.removeCallbacks(powerOpenScreenshotTimeout);
        mainHandler.removeCallbacks(idleClosePredictor);
        idleClosePredictorScheduled = false;
        closeHysteresisSinceElapsedMs = 0L;
        if (!keepBrightnessLock) {
            endBrightnessLock();
        }
        state = State.IDLE;
        capturingForPowerClose = false;
        previewPowerClose = false;
        powerOpenWaitingForDisplay = false;
        powerOpenWaitingForScreenshot = false;
        powerOpenCaptureRequested = false;
        curlReverting = false;
        curlDemo = false;
        uncurlDemo = false;
        uncurlReverting = false;
        if (hideCurtain) hideCurtain();
        removeMainOverlay();
    }

    /** Removes the current main overlay window/bitmap without touching animation state. */
    private void removeMainOverlay() {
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
            if (!capturedBitmap.isRecycled()) capturedBitmap.recycle();
            capturedBitmap = null;
        }
        curlCaptureGeneration++;
        if (curlBlurPyramid != null) {
            curlBlurPyramid.recycle();
            curlBlurPyramid = null;
        }
        if (curlCapturedBitmap != null) {
            if (curlCapturedBitmap != curtainSnapshot && !curlCapturedBitmap.isRecycled()) {
                curlCapturedBitmap.recycle();
            }
            curlCapturedBitmap = null;
        }
        rootContainer = null;
        depthSceneView = null;
        wakeFrameView = null;
        veilView = null;
        single3dView = null;
        singleFrameView = null;
        singleVeilView = null;
        blurSurfaceView = null;
        sfBlurRadiusApplied = -1;
        sfBlurWidth = -1;
        sfBlurHeight = -1;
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
     * Adapted single-panel half of the standard opening HingeVeilView: a dark glassy gradient
     * emanating from the hinge edge toward the outer edge plus a hinge crease shadow.
     */
    private static final class SinglePanelVeilView extends View {
        private final int hingeEdge;
        private final Paint gradientPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint creasePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float intensity = 0f;

        SinglePanelVeilView(Context context, int hingeEdge) {
            super(context);
            this.hingeEdge = hingeEdge;
            setWillNotDraw(false);
        }

        void setVeilIntensity(float inv) {
            float clamped = clamp01(inv);
            if (Math.abs(clamped - intensity) < 0.0005f) return;
            intensity = clamped;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0 || intensity <= 0.001f) return;
            float inv = intensity;
            boolean vertical = hingeEdge == HINGE_EDGE_LEFT || hingeEdge == HINGE_EDGE_RIGHT;
            // Local counterpart of the standard opening's FLAG_DIM_BEHIND dim (inv^2.5 * 0.48),
            // painted only over the moving panel.
            int dimAlpha = Math.round(255f * (float) Math.pow(inv, 2.5) * 0.48f);
            if (dimAlpha > 0) {
                gradientPaint.setShader(null);
                gradientPaint.setColor(Color.argb(dimAlpha, 0, 0, 0));
                canvas.drawRect(0f, 0f, w, h, gradientPaint);
            }
            int hingeAlpha = Math.round(255f * (float) Math.pow(inv, 1.15));
            int midAlpha = Math.round(255f * (float) Math.pow(inv, 1.85));
            int edgeAlpha = Math.round(255f * (float) Math.pow(inv, 3.0));
            float spread = 0.08f + 0.40f * (float) Math.pow(inv, 0.85);
            float midStop = Math.min(0.96f, 2f * spread);
            int hingeColor = Color.argb(hingeAlpha, 0, 0, 0);
            int midColor = Color.argb(midAlpha, 2, 3, 5);
            int edgeColor = Color.argb(edgeAlpha, 0, 0, 0);
            boolean hingeAtStart = hingeEdge == HINGE_EDGE_LEFT || hingeEdge == HINGE_EDGE_TOP;
            int[] colors = hingeAtStart
                    ? new int[]{hingeColor, midColor, edgeColor}
                    : new int[]{edgeColor, midColor, hingeColor};
            float[] stops = hingeAtStart
                    ? new float[]{0f, midStop, 1f}
                    : new float[]{0f, 1f - midStop, 1f};
            gradientPaint.setShader(vertical
                    ? new LinearGradient(0f, 0f, w, 0f, colors, stops, Shader.TileMode.CLAMP)
                    : new LinearGradient(0f, 0f, 0f, h, colors, stops, Shader.TileMode.CLAMP));
            canvas.drawRect(0f, 0f, w, h, gradientPaint);

            // Physical hinge cast shadow: stationary panel casts a soft elevation shadow onto
            // the receding curling panel as it swings behind the crease.
            float creaseStrength = (float) Math.pow(inv, 0.78) * 0.68f;
            int creaseAlpha = Math.round(255f * creaseStrength);
            if (creaseAlpha > 1) {
                float span = Math.min(1f, 0.10f + 0.40f * inv);
                int clear = Color.argb(0, 0, 0, 0);
                int midDark = Color.argb(Math.round(creaseAlpha * 0.42f), 0, 0, 0);
                int dark = Color.argb(creaseAlpha, 0, 0, 0);
                int[] cc = hingeAtStart ? new int[]{dark, midDark, clear} : new int[]{clear, midDark, dark};
                float[] cs = hingeAtStart
                        ? new float[]{0f, span * 0.35f, span}
                        : new float[]{1f - span, 1f - span * 0.35f, 1f};
                creasePaint.setShader(vertical
                        ? new LinearGradient(0f, 0f, w, 0f, cc, cs, Shader.TileMode.CLAMP)
                        : new LinearGradient(0f, 0f, 0f, h, cc, cs, Shader.TileMode.CLAMP));
                canvas.drawRect(0f, 0f, w, h, creasePaint);
            }
        }
    }

    /**
     * Single-pass 60 fps hinge-tracked 3D glass-card view for the curling single panel.
     * Renders ambient color wash + morphing rounded 3D card + pre-blurred BlurPyramid progressive
     * outer-edge blur (via cached ComposeShader, zero per-frame RenderEffect or saveLayer).
     */
    private static final class SinglePanel3DView extends View {
        private static final float MAX_CURL_Z_DEPTH = 140f;
        private static final float MAX_CURL_TILT_DEG = 28f;
        private static final float MAX_CARD_CORNER_RADIUS_PX = 42f;
        private static final float AMBIENT_SCALE = 1.14f;

        private final int hingeEdge;
        private final boolean movingFirst;
        private final boolean verticalHinge;
        private final Camera camera = new Camera();
        private final Matrix matrix = new Matrix();
        private final Matrix shaderMatrix = new Matrix();
        private final Paint backdropPaint = new Paint();
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint medPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint heavyPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint rimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path cardClipPath = new Path();
        private final Rect srcRect = new Rect();
        private final Rect medSrcRect = new Rect();
        private final Rect heavySrcRect = new Rect();
        private final Rect dstRect = new Rect();
        private final RectF cardRectF = new RectF();
        private final RectF ambientDst = new RectF();

        private Bitmap bitmap;
        private BlurPyramid pyramid;
        private Bitmap cachedShaderHeavy;
        private int cachedShaderW = -1;
        private int cachedShaderH = -1;
        private float intensity = 0f;
        private float sceneAlpha = 0f;

        SinglePanel3DView(Context context, int hingeEdge, boolean movingFirst, boolean verticalHinge) {
            super(context);
            this.hingeEdge = hingeEdge;
            this.movingFirst = movingFirst;
            this.verticalHinge = verticalHinge;
            setWillNotDraw(false);
            backdropPaint.setColor(Color.BLACK);
            rimPaint.setStyle(Paint.Style.STROKE);
            rimPaint.setStrokeWidth(2.2f);
        }

        void setSource(Bitmap bmp, BlurPyramid pyr) {
            this.bitmap = bmp;
            this.pyramid = pyr;
            this.cachedShaderHeavy = null;
            invalidate();
        }

        boolean hasBitmap() {
            return bitmap != null && !bitmap.isRecycled();
        }

        void setState(float inv, float alpha) {
            float clampedInv = clamp01(inv);
            float clampedAlpha = clamp01(alpha);
            if (Math.abs(clampedInv - intensity) >= 0.0005f
                    || Math.abs(clampedAlpha - sceneAlpha) >= 0.002f) {
                intensity = clampedInv;
                sceneAlpha = clampedAlpha;
                invalidate();
            }
        }

        private void ensureHeavyShader(Bitmap heavyBmp, int w, int h) {
            if (heavyBmp == cachedShaderHeavy && w == cachedShaderW && h == cachedShaderH) return;
            cachedShaderHeavy = heavyBmp;
            cachedShaderW = w;
            cachedShaderH = h;
            int hbw = heavyBmp.getWidth();
            int hbh = heavyBmp.getHeight();
            int sx, sy, sw, sh;
            if (verticalHinge) {
                sw = hbw / 2;
                sh = hbh;
                sx = movingFirst ? 0 : sw;
                sy = 0;
            } else {
                sw = hbw;
                sh = hbh / 2;
                sx = 0;
                sy = movingFirst ? 0 : sh;
            }
            BitmapShader bs = new BitmapShader(heavyBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
            shaderMatrix.reset();
            shaderMatrix.setTranslate(-sx, -sy);
            shaderMatrix.postScale(w / (float) Math.max(1, sw), h / (float) Math.max(1, sh));
            bs.setLocalMatrix(shaderMatrix);

            boolean vertical = hingeEdge == HINGE_EDGE_LEFT || hingeEdge == HINGE_EDGE_RIGHT;
            boolean hingeAtStart = hingeEdge == HINGE_EDGE_LEFT || hingeEdge == HINGE_EDGE_TOP;
            int clear = Color.argb(0, 0, 0, 0);
            int mid = Color.argb(175, 0, 0, 0);
            int full = Color.argb(255, 0, 0, 0);
            int[] colors = hingeAtStart
                    ? new int[]{clear, mid, full, full}
                    : new int[]{full, full, mid, clear};
            float[] stops = hingeAtStart
                    ? new float[]{0.0f, 0.35f, 0.72f, 1.0f}
                    : new float[]{0.0f, 0.28f, 0.65f, 1.0f};
            LinearGradient mask = vertical
                    ? new LinearGradient(0f, 0f, w, 0f, colors, stops, Shader.TileMode.CLAMP)
                    : new LinearGradient(0f, 0f, 0f, h, colors, stops, Shader.TileMode.CLAMP);
            heavyPaint.setShader(new ComposeShader(bs, mask, PorterDuff.Mode.DST_IN));
        }

        private void fillHalfRect(Rect r, int bw, int bh) {
            if (verticalHinge) {
                int halfBw = bw / 2;
                if (movingFirst) r.set(0, 0, halfBw, bh);
                else r.set(halfBw, 0, bw, bh);
            } else {
                int halfBh = bh / 2;
                if (movingFirst) r.set(0, 0, bw, halfBh);
                else r.set(0, halfBh, bw, bh);
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (bitmap == null || bitmap.isRecycled() || sceneAlpha <= 0.005f) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            int alphaInt = Math.round(255f * sceneAlpha);
            // 1. Pure OLED black backdrop + subtle ambient color wash from tiny 1/10x blurred texture
            backdropPaint.setAlpha(alphaInt);
            canvas.drawRect(0f, 0f, w, h, backdropPaint);

            boolean hasPyr = pyramid != null && pyramid.isValid();
            if (hasPyr) {
                float rise = clamp01(intensity / 0.12f);
                float fadeToBlack = 1f - clamp01((intensity - 0.28f) / 0.58f);
                int glowInt = Math.round(255f * sceneAlpha * rise * fadeToBlack * 0.32f);
                if (glowInt > 1) {
                    fillHalfRect(heavySrcRect, pyramid.heavy.getWidth(), pyramid.heavy.getHeight());
                    float padX = w * (AMBIENT_SCALE - 1f) * 0.5f;
                    float padY = h * (AMBIENT_SCALE - 1f) * 0.5f;
                    ambientDst.set(-padX, -padY, w + padX, h + padY);
                    medPaint.setAlpha(glowInt);
                    canvas.drawBitmap(pyramid.heavy, heavySrcRect, ambientDst, medPaint);
                }
            }

            // 2. Hinge-pivoted 3D perspective transform
            fillHalfRect(srcRect, bitmap.getWidth(), bitmap.getHeight());
            dstRect.set(0, 0, w, h);

            float depth = (float) Math.pow(intensity, 1.15);
            float zDepth = depth * MAX_CURL_Z_DEPTH;
            float tiltDeg = depth * MAX_CURL_TILT_DEG;

            float pivotX, pivotY, signedTilt;
            boolean rotateY;
            switch (hingeEdge) {
                case HINGE_EDGE_LEFT:
                    pivotX = 0f; pivotY = h * 0.5f; rotateY = true; signedTilt = tiltDeg; break;
                case HINGE_EDGE_RIGHT:
                    pivotX = w; pivotY = h * 0.5f; rotateY = true; signedTilt = -tiltDeg; break;
                case HINGE_EDGE_TOP:
                    pivotX = w * 0.5f; pivotY = 0f; rotateY = false; signedTilt = -tiltDeg; break;
                default:
                    pivotX = w * 0.5f; pivotY = h; rotateY = false; signedTilt = tiltDeg; break;
            }

            camera.save();
            camera.setLocation(0f, 0f, -18f);
            camera.translate(0f, 0f, zDepth);
            if (rotateY) camera.rotateY(signedTilt);
            else camera.rotateX(signedTilt);
            camera.getMatrix(matrix);
            camera.restore();
            matrix.preTranslate(-pivotX, -pivotY);
            matrix.postTranslate(pivotX, pivotY);

            canvas.save();
            canvas.concat(matrix);
            float radius = MAX_CARD_CORNER_RADIUS_PX * clamp01(intensity / 0.25f);
            cardRectF.set(0f, 0f, w, h);
            if (radius > 0.5f) {
                cardClipPath.reset();
                cardClipPath.addRoundRect(cardRectF, radius, radius, Path.Direction.CW);
                canvas.clipPath(cardClipPath);
            }

            bitmapPaint.setAlpha(alphaInt);
            canvas.drawBitmap(bitmap, srcRect, dstRect, bitmapPaint);

            if (hasPyr) {
                // Progressive temporal + spatial frosted blur (zero per-frame GPU blur passes!)
                float medMix = clamp01(intensity * 2.1f) * sceneAlpha;
                int medAlpha = Math.round(255f * medMix);
                if (medAlpha > 2) {
                    fillHalfRect(medSrcRect, pyramid.med.getWidth(), pyramid.med.getHeight());
                    medPaint.setAlpha(medAlpha);
                    canvas.drawBitmap(pyramid.med, medSrcRect, dstRect, medPaint);
                }
                float heavyMix = clamp01((intensity - 0.03f) * 1.65f) * sceneAlpha;
                int heavyAlpha = Math.round(255f * heavyMix);
                if (heavyAlpha > 2) {
                    ensureHeavyShader(pyramid.heavy, w, h);
                    heavyPaint.setAlpha(heavyAlpha);
                    canvas.drawRect(0f, 0f, w, h, heavyPaint);
                }
            }

            // Hairline translucent frosted-glass rim around the rounded 3D card
            float rimStrength = (float) Math.sin(intensity * Math.PI) * 0.24f * sceneAlpha;
            int rimAlpha = Math.round(255f * rimStrength);
            if (rimAlpha > 2) {
                rimPaint.setColor(Color.argb(rimAlpha, 255, 255, 255));
                cardRectF.inset(1.1f, 1.1f);
                canvas.drawRoundRect(cardRectF, radius, radius, rimPaint);
            }
            canvas.restore();
        }
    }

    /**
     * Adapted single-panel half of the standard opening blurred 3D WakeFrameView: the black
     * book-fold border drawn on the curling panel, pinched toward its hinge edge.
     */
    private static final class SinglePanelFrameView extends View {
        private final int hingeEdge;
        private final Paint framePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path framePath = new Path();
        private float intensity = 0f;
        private int appliedRenderBlur = -1;

        SinglePanelFrameView(Context context, int hingeEdge) {
            super(context);
            this.hingeEdge = hingeEdge;
            setWillNotDraw(false);
            framePaint.setColor(Color.BLACK);
            framePaint.setStyle(Paint.Style.FILL);
        }

        void setDepthAndBlur(float inv, int blurPx) {
            float clamped = clamp01(inv);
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
            if (w <= 0 || h <= 0 || intensity <= 0.001f) return;
            float depth = (float) Math.pow(intensity, 1.35);
            boolean vertical = hingeEdge == HINGE_EDGE_LEFT || hingeEdge == HINGE_EDGE_RIGHT;
            float outerInsetX = w * (vertical ? 0.18f : 0.09f) * depth;
            float outerInsetY = h * (vertical ? 0.11f : 0.22f) * depth;
            float hingeInsetY = h * 0.04f * depth;
            float hingeInsetX = w * 0.04f * depth;
            framePath.reset();
            framePath.setFillType(Path.FillType.EVEN_ODD);
            framePath.addRect(0f, 0f, w, h, Path.Direction.CW);
            switch (hingeEdge) {
                case HINGE_EDGE_LEFT:
                    framePath.moveTo(0f, hingeInsetY);
                    framePath.lineTo(w - outerInsetX, outerInsetY);
                    framePath.lineTo(w - outerInsetX, h - outerInsetY);
                    framePath.lineTo(0f, h - hingeInsetY);
                    framePath.close();
                    break;
                case HINGE_EDGE_RIGHT:
                    framePath.moveTo(w, hingeInsetY);
                    framePath.lineTo(outerInsetX, outerInsetY);
                    framePath.lineTo(outerInsetX, h - outerInsetY);
                    framePath.lineTo(w, h - hingeInsetY);
                    framePath.close();
                    break;
                case HINGE_EDGE_TOP:
                    framePath.moveTo(hingeInsetX, 0f);
                    framePath.lineTo(w - hingeInsetX, 0f);
                    framePath.lineTo(w - outerInsetX, h - outerInsetY);
                    framePath.lineTo(outerInsetX, h - outerInsetY);
                    framePath.close();
                    break;
                default:
                    framePath.moveTo(outerInsetX, outerInsetY);
                    framePath.lineTo(w - outerInsetX, outerInsetY);
                    framePath.lineTo(w - hingeInsetX, h);
                    framePath.lineTo(hingeInsetX, h);
                    framePath.close();
                    break;
            }
            canvas.drawPath(framePath, framePaint);
        }
    }

    /**
     * Discoverable cover for the panel switch: draws the old stationary panel snapshot so the
     * live single-panel relayout/reflow happens hidden behind it, then cross-fades it out.
     * Falls back to solid black only when no screenshot was available.
     */
    private static final class CurtainView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Rect srcRect = new Rect();
        private final Rect dstRect = new Rect();
        private Bitmap snapshot;
        private boolean movingFirst = false;
        private boolean verticalHinge = true;
        private float coverAlpha = 0f;

        CurtainView(Context context) {
            super(context);
            setWillNotDraw(false);
        }

        void setSnapshot(Bitmap bmp, int stationarySide, boolean movingFirst,
                boolean verticalHinge) {
            this.snapshot = bmp;
            this.movingFirst = movingFirst;
            this.verticalHinge = verticalHinge;
            invalidate();
        }

        void setCoverAllAlpha(float alpha) {
            float clamped = clamp01(alpha);
            if (Math.abs(clamped - coverAlpha) < 0.0005f) return;
            coverAlpha = clamped;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0 || coverAlpha <= 0.001f) return;
            int alpha = Math.round(255f * coverAlpha);
            if (snapshot != null && !snapshot.isRecycled()) {
                int bw = snapshot.getWidth();
                int bh = snapshot.getHeight();
                boolean oldDualView = (w == bw && h == bh);
                if (oldDualView) {
                    if (verticalHinge) {
                        int half = bw / 2;
                        if (movingFirst) srcRect.set(half, 0, bw, bh);
                        else srcRect.set(0, 0, half, bh);
                    } else {
                        int half = bh / 2;
                        if (movingFirst) srcRect.set(0, half, bw, bh);
                        else srcRect.set(0, 0, bw, half);
                    }
                    dstRect.set(srcRect);
                } else {
                    if (verticalHinge) {
                        int sw = Math.min(w, bw);
                        if (movingFirst) srcRect.set(bw - sw, 0, bw, bh);
                        else srcRect.set(0, 0, sw, bh);
                    } else {
                        int sh = Math.min(h, bh);
                        if (movingFirst) srcRect.set(0, bh - sh, bw, bh);
                        else srcRect.set(0, 0, bw, sh);
                    }
                    dstRect.set(0, 0, w, h);
                }
                paint.setAlpha(alpha);
                canvas.drawBitmap(snapshot, srcRect, dstRect, paint);
            } else {
                paint.setColor(Color.argb(alpha, 0, 0, 0));
                canvas.drawRect(0f, 0f, w, h, paint);
            }
        }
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
