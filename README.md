# HingeVeil

Standalone prototype Android app (`xyz.draumaz.hingeveil`) for the **Surface Duo 1** (Android 17 / Kuu `5.4.302-kuu-5.4+`) implementing a bidirectional **`5° ↔ 180°`** hinge-tracked dark-glass Gaussian blur + 3D perspective depth veil, designed to mask the brief black wake flash and serve as the reference implementation for direct integration into the **Kuu** ROM.

## Features

- **Opening (`5° → 180°`)**:
  - Attaches immediately on `ACTION_SCREEN_ON` (when waking from closed, `< 175°`) using `TYPE_ACCESSIBILITY_OVERLAY` (renders above Keyguard/lockscreen, status bar, nav bar, and apps).
  - Combines live SurfaceFlinger `KawaseDualFilterV2` Gaussian blur (`FLAG_BLUR_BEHIND` + `FLAG_DIM_BEHIND`, `1.35× maxBlurPx * inv^1.75`, `SMOOTHING_RATE = 8.5f`) with a GPU-blurred 3D book-fold perspective frame (`WakeFrameView`, `RenderEffect.createBlurEffect`) and directional dark hinge-emanating gradient (`HingeVeilView`).
- **Closing (`180° → 0°`) & Test Demo**:
  - Detects active closing below `180°` (`≥ 4°` drop within `500 ms`, ignoring folded-back `180°–360°`) using hysteresis (effective 176°, 60 ms confirmation).
  - Reverses the same live opening visuals (no screenshot / 3D `DepthSceneView`): `FLAG_DIM_BEHIND` + `FLAG_BLUR_BEHIND` live blur, `WakeFrameView` blurred book-fold border and `HingeVeilView` hinge gradient/crease, driven by predicted hinge angle.
  - Holds dark near closed (`≤ 12°`) until `ACTION_SCREEN_OFF`; stopping mid-close (`600 ms`) or reopening smoothly swings back to clear.
- **Power Button (`root` / `Shizuku`)**:
  - **Screen off**: a tiny evdev helper (`app/src/main/cpp/hvkeyd.c`, prebuilt `app/src/main/assets/hvkeyd`) `EVIOCGRAB`s the `KEY_POWER` input node while interactive, so a short power press plays the same 3D `DepthSceneView` fold-to-black (~420 ms), then injects `KEYCODE_SLEEP`. Volume keys are forwarded, long-press replays the power menu, Power+Vol-Down replays screenshot, and a double press aborts the fold and replays a double-tap.
  - **Screen on**: on `ACTION_SCREEN_OFF` a fully-dark dormant overlay is kept attached (above Keyguard/apps) and the power-off 3D frame is cached; on `ACTION_SCREEN_ON` the reveal starts as soon as the display reports ON (no 120 ms settle and no blocking fresh `takeScreenshot()` while SurfaceFlinger powers the panels), playing the reverse 3D unfold of the cached frame even on the lockscreen, or the dark→clear blur/frame reveal immediately when no cache exists. Hinge-closed wakes still use angle tracking.
  - Rebuild the helper after editing C with `./gradlew rebuildKeyDaemon` (needs NDK).
- **Folded-back Curl / Uncurl (180° ↔ 360°, single panel)**:
  - Curl-back (`FOLD_CURL`) attaches at 0 ms with panel-bound `SurfaceView.setBlurRegions` and crossfades into a single-pass 60 fps **`SinglePanel3DView`** + **`BlurPyramid`** (pre-blurred `1/6×` / `1/10×` mipmaps, zero per-frame `RenderEffect`/`saveLayer`): a morphing rounded glass card (`0 → 42 px` corners + hairline frosted rim) pivoting up to `28°` backward around the physical hinge edge, a heavily blurred ambient color wash fading to OLED black, spatially progressive heavy outer-edge blur via cached `ComposeShader`, and a 3-stop physical hinge cast shadow, tracked smoothly at **50 Hz via dual-gyro complementary angle integration** (`smoothCurlAngle`). The stationary panel stays sharp, untouched, and touchable; touches on the moving panel are blocked while active.
  - Curl-forward / uncurl (`UNCURL`, folded-back 300° → 180°) is the reverse of curl-back, driven by predicted hinge angle from 300° (fully curled/dark) to 180° (clear) on the returning panel; triggered on single→dual composition (or directly when dual in the folded-back range). Rewinding folds it back; idle timeout or return to single clears/reveals cleanly.
  - **Dual-IMU ML posture, panel & jostle classifier (`PostureClassifier`)**: reads both Surface Duo panels' IMUs (`Accelerometer_0/1`, `Gyroscope_0/1`, interactive-only at 50 Hz) through a compact `17 → 20 → 6` MLP trained on live Duo captures (`training/capture.py`, `training/train_posture_model.py`) to detect which physical panel is curling/uncurling at ~184°, reject jostles/shakes on `180° → 0°` close detection (`isIntentionalClose`), and map `(physicalPanel, display.getRotation())` accurately across all four screen orientations (`0°/90°/180°/270°`).
  - Tracks `duo_display_composition` via `Settings.Global` observer + polling + overlay resize; `Test Panel Curl Animation (Fold-Back)` previews fold + unfold in MainActivity.
- **Hinge motion smoothing**: the Duo hinge sensor only reports sparse on-change samples; `VeilOverlayController` estimates angular velocity from sample timestamps and extrapolates the hinge angle at Choreographer rate between samples (eased back if a sample is missed) so open/close glides smoothly.
- **Brightness hold during animations**: while any veil/curl/power overlay or snapshot curtain is animating, its window sets `screenBrightness` to the current display brightness so auto-brightness cannot adjust mid-animation; the override is cleared when the animation completes and auto-brightness resumes.
- **Zero-root / Root setup**:
  - Supports **Shizuku** (`dev.rikka.shizuku:api` + `provider` 13.1.5 + `ShellUserService` AIDL), **Root (`su`)**, or manual Accessibility Settings.

## Build & Install

Requires JDK 11 and Android SDK 37 (`local.properties` -> `sdk.dir=...`):

```bash
./gradlew assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> logcat -d -s HingeVeilService HingeVeil
```

## Direct Integration into Kuu ROM

See **[KUU_INTEGRATION.md](KUU_INTEGRATION.md)** for the complete, step-by-step guide to porting HingeVeil directly into `aosp/packages/thain/services/PostureProcessor` (zero AccessibilityService, zero Root/Shizuku, pre-wake attachment before `powerManager.wakeUp()`, plus `DisplayRotation.FoldController` hinge-motion rotation blocking and optional `treble_app` toggle).
