# HingeVeil — Session Handoff

_Last updated: 2026-12-17 ~20:27 PST_

## 1. Current State

- Repo: `https://github.com/draumaz/hingeveil.git`, branch `3d-experiment`.
- Latest code (`VeilOverlayController.java`):
  - **Opening (`5° → 145°`)**: live `FLAG_DIM_BEHIND` + `FLAG_BLUR_BEHIND` (`1.35× maxBlurPx * inv^1.75`, `baseDim = inv^2.5 * 0.48f`, `SMOOTHING_RATE = 8.5f`, `0.001f` dim threshold, `1 px / 0.005` floor for zero-latency `DimmerAnimationHelper.setCurrentState()`) + **`WakeFrameView`** (GPU `RenderEffect.createBlurEffect(max(18, blurPx * 0.42f))` on the 3D book-fold perspective black frame, eliminating sharp edges) + **`HingeVeilView`** (symmetric dark 5-stop hinge-emanating gradient + pure-black hinge crease shadow).
  - **Closing (`145° → 0°`) & Test Demo**: `AccessibilityService.takeScreenshot()` (`canTakeScreenshot="true"`) -> **`DepthSceneView`** (`android.graphics.Camera`: `zDepth = inv^1.25 * 460`, `±24°` symmetric book-fold tilt around center hinge + GPU `RenderEffect.createBlurEffect(blurPx * 0.42f)`) over pure `Color.BLACK` void + `HingeVeilView` dark hinge crease shadow.
  - **Setup**: Shizuku 13 (`dev.rikka.shizuku:api` + `provider` + `ShellUserService` AIDL), Root (`su`), and manual Accessibility Settings.
- Latest APK built cleanly (`./gradlew assembleDebug` -> `app/build/outputs/apk/debug/app-debug.apk`).

## 2. Direct Kuu ROM Porting

See **`KUU_INTEGRATION.md`** in this repo (and `kuu/docs/kernel-port/HINGE_VEIL_PLAN.md` in `draumaz/kuu`) for the exact mapping into `aosp/packages/thain/services/PostureProcessor` + `packages/thain/rro_overlays/DuoDisplayFeaturesOverlay` (`DisplayRotation.FoldController` rotation pause) + optional `treble_app` toggle.

## 3. Build & Test Commands

Always pass `-s <serial>` to `adb` (verify Surface Duo serial with `adb devices -l` first).

```bash
./gradlew assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> logcat -d -s HingeVeilService HingeVeil
```
