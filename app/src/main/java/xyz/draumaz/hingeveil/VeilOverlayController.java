package xyz.draumaz.hingeveil;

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
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Choreographer;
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

    private enum State {
        IDLE,
        CAPTURING_FOR_CLOSE,
        TRACKING,
        DEMO,
        FINISHING
    }

    private final Context context;
    private final WindowManager windowManager;
    private final VeilPrefs prefs;
    private final int windowType;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private ScreenshotProvider screenshotProvider;

    private FrameLayout rootContainer;
    private DepthSceneView depthSceneView;
    private WakeFrameView wakeFrameView;
    private HingeVeilView veilView;
    private WindowManager.LayoutParams layoutParams;
    private boolean attached = false;
    private Bitmap capturedBitmap;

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

    // Tracks downward closing motion while IDLE so folding 145° -> 0° engages the reverse 3D veil.
    private float idleAnchorAngle = -1f;
    private long idleAnchorTimeMs = 0L;

    private long finishStartMs = 0L;
    private float finishStartProgress = 0f;

    public VeilOverlayController(Context context, int windowType) {
        this.context = context;
        this.windowManager = context.getSystemService(WindowManager.class);
        this.prefs = new VeilPrefs(context);
        this.windowType = windowType;
    }

    public void setScreenshotProvider(ScreenshotProvider provider) {
        this.screenshotProvider = provider;
    }

    public boolean isShowing() {
        return attached;
    }

    /**
     * Called immediately when ACTION_SCREEN_ON fires.
     * Shows a solid black + max-blur veil if the Duo was closed (or angle unknown).
     */
    public void onScreenOn(float lastKnownAngle) {
        mainHandler.post(() -> {
            if (!prefs.isEnabled()) {
                return;
            }
            if (lastKnownAngle >= SKIP_IF_ALREADY_OPEN_DEG) {
                Log.d(TAG, "Skip veil on wake; lastKnownAngle=" + lastKnownAngle);
                return;
            }
            float initialProgress = angleToProgress(lastKnownAngle);
            beginTracking(initialProgress);
        });
    }

    public void onScreenOff() {
        mainHandler.post(() -> {
            idleAnchorAngle = -1f;
            idleAnchorTimeMs = 0L;
            dismissImmediately();
        });
    }

    public void onHingeAngle(float angleDeg) {
        mainHandler.post(() -> {
            latestAngleDeg = angleDeg;
            long now = SystemClock.uptimeMillis();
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
        mainHandler.post(this::dismissImmediately);
    }

    private void beginTracking(float initialProgress) {
        dismissImmediately();
        float inv = 1f - clamp01(initialProgress);
        int initBlur = Math.max(1, Math.round(prefs.getMaxBlurPx() * (float) Math.pow(inv, 2.1)));
        float initDim = Math.max(0.005f, (float) Math.pow(inv, 2.6) * 0.45f);
        attachOverlay(initBlur, initDim, null);
        if (!attached) return;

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
        lastFrameNanos = 0L;

        applyVisuals(initialProgress, true);
        Choreographer.getInstance().postFrameCallback(this);
        Log.d(TAG, "Veil attached for OPEN (initialProgress=" + initialProgress + ")");
    }

    private void beginClosing(float currentAngle, long nowMs) {
        dismissImmediately();
        if (screenshotProvider != null) {
            state = State.CAPTURING_FOR_CLOSE;
            firstWakeAngle = currentAngle;
            lastMotionAngle = currentAngle;
            lastMotionTimeMs = nowMs;
            targetProgress = angleToProgress(currentAngle);
            screenshotProvider.capture(bmp -> mainHandler.post(() -> {
                if (state != State.CAPTURING_FOR_CLOSE) {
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
        long nowMs = SystemClock.uptimeMillis();
        float dtSec = lastFrameNanos == 0L ? (1f / 60f) : (frameTimeNanos - lastFrameNanos) / 1_000_000_000f;
        dtSec = Math.max(0.001f, Math.min(0.1f, dtSec));
        lastFrameNanos = frameTimeNanos;

        if (state == State.TRACKING) {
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
            if (state == State.TRACKING) {
                openBlurPx = Math.max(1, openBlurPx);
                baseDim = Math.max(0.005f, baseDim);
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

    private void dismissImmediately() {
        Choreographer.getInstance().removeFrameCallback(this);
        state = State.IDLE;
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
