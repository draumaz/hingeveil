# HingeVeil — Session Handoff

_Last updated: 2026-12-17 ~20:09 PST_

## 1. What HingeVeil Is

**HingeVeil** (`xyz.draumaz.hingeveil`, at `/mnt/external/duo-de-a17/hingeveil`, branch `3d-experiment`) is a standalone prototype Android app for the **Surface Duo 1** (Android 17 / Kuu `5.4.302-kuu-5.4+`) that masks the brief black screen / panel wake flicker and adds a hinge-tracked glassy blur + 3D depth reveal/close across **`5° ↔ 145°`**:

- **Overlay window**: fullscreen `TYPE_ACCESSIBILITY_OVERLAY` (renders **above Keyguard/lockscreen**, status bar, nav bar, and apps).
- **Opening from sleep (`5° → 145°`)**:
  - Attaches immediately on `ACTION_SCREEN_ON` (if last angle `< 140°`).
  - Uses `FLAG_DIM_BEHIND` + `FLAG_BLUR_BEHIND` (`KawaseDualFilterV2`, `300 px` default, perceptually linear `inv^2.1` blur curve, `SMOOTHING_RATE = 8.5f`, `0.001f` dim threshold, `1 px / 0.005` live floor so WM `DimmerAnimationHelper` hits its zero-latency `setCurrentState()` fast path).
  - Draws `HingeVeilView` on top: symmetric 5-stop dark gradient (`rgb(0,0,0)` / `rgb(2,3,5)`) + concentrated pure-black hinge crease shadow emanating from the center hinge (auto vertical in landscape, horizontal in portrait) + a matching 3D perspective book-fold black border that expands forward out of dark space to flush screen edges.
- **Closing (`145° → 0°`) & Test Demo**:
  - Detects active closing below `143°` (`≥ 4°` downward drop within `500 ms`, ignoring `180°–360°`).
  - Captures the live screen via `AccessibilityService.takeScreenshot()` (`canTakeScreenshot="true"`), splits it along the center hinge, and renders both halves in **true 3D perspective** (`DepthSceneView` using `android.graphics.Camera`: `zDepth = inv^1.25 * 460`, symmetric `±24°` book-fold `rotateY`/`rotateX` pivoted at the hinge) over a pure black void with GPU `RenderEffect.createBlurEffect(blurPx * 0.42f)` + the dark hinge crease shadow on top.
  - Holds dark near closed (`≤ 12°`) until `ACTION_SCREEN_OFF`; reopening or stopping mid-close (`600 ms`) smoothly swings back to clear.
- **Dismissal**: clears with a cubic ease-out fade (`260 ms` default) at `≥ 142°` (`145°` target) or when hinge movement stops (`< 0.5°` for `600 ms`).
- **Setup**: supports **Shizuku** (`dev.rikka.shizuku:api` + `provider` 13.1.5 + `ShellUserService` AIDL), **Root (`su`)**, and manual Accessibility Settings.

## 2. Project Layout & Build

- Path: `/mnt/external/duo-de-a17/hingeveil` (local git repo on `3d-experiment`, no remote configured yet)
- Stack: Pure Java 11, AGP `9.5.2`, Gradle `9.8.2` wrapper, `compileSdk 37`, `minSdk 31`, `targetSdk 37`, AIDL enabled, zero AndroidX bloat.
- Key files:
  - `app/src/main/AndroidManifest.xml` — `HingeVeilAccessibilityService`, `rikka.shizuku.ShizukuProvider` (`${applicationId}.shizuku`), `<queries><package android:name="moe.shizuku.privileged.api" /></queries>`.
  - `app/src/main/res/xml/accessibility_service_config.xml` — includes `android:canTakeScreenshot="true"`.
  - `app/src/main/java/xyz/draumaz/hingeveil/HingeVeilAccessibilityService.java` — `ACTION_SCREEN_ON`/`OFF`, `getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)` at `SENSOR_DELAY_FASTEST` (unregistered on `SCREEN_OFF`), and `takeScreenshot` provider.
  - `app/src/main/java/xyz/draumaz/hingeveil/VeilOverlayController.java` — state machine (`IDLE`, `CAPTURING_FOR_CLOSE`, `TRACKING`, `DEMO`, `FINISHING`), `DepthSceneView` (3D `Camera` + `RenderEffect`), and `HingeVeilView` (dark hinge-emanation + 3D wake frame).
  - `app/src/main/java/xyz/draumaz/hingeveil/VeilPrefs.java` — `enabled`, `maxBlurPx` (300, range 20–500, key `max_blur_px_v2`), `stopTimeoutMs` (600), `finishFadeMs` (260).
  - `app/src/main/java/xyz/draumaz/hingeveil/RootHelper.java`, `ShizukuHelper.java`, `ShellUserService.java`, `IShellService.aidl`, `MainActivity.java`.

### Build & Install Commands
Always pass `-s <serial>` to `adb` (multiple devices connected; verify Duo serial via `adb devices -l`).

```bash
cd /mnt/external/duo-de-a17/hingeveil
./gradlew assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> logcat -d -s HingeVeilService HingeVeil
```

## 3. Current State & Pending Verification

- **Verified on hardware**:
  - Bidirectional `5° ↔ 145°` smoothed `FLAG_DIM_BEHIND` + `FLAG_BLUR_BEHIND` + dark hinge-emanating `HingeVeilView` verified and approved by user.
  - Shizuku `ShizukuProvider` + `queriesPackages` verified via `dumpsys package`.
- **Built, pending hardware install/test**:
  - Latest 3D perspective APK (`app/build/outputs/apk/debug/app-debug.apk`, `BUILD SUCCESSFUL`) has **not yet been installed** (user asked to hold off on install; Duo was asleep/offline on wireless ADB).
  - Verify on device:
    1. `takeScreenshot` latency and visual feel of `DepthSceneView` during `145° → 0°` close and **Test Veil Animation** (check `logcat -d -s HingeVeil` for `3dBitmap=true`).
    2. Visual feel of the 3D perspective wake frame during `5° → 145°` open.
    3. Tune `MAX_Z_DEPTH` (`460f`), `MAX_FOLD_TILT_DEG` (`24f`), `camera.setLocation(0, 0, -14f)`, or `effectBlur` scale (`0.42f`) based on user feedback.

## 4. Related Branches & ROM Plans

- **`kuu/` (`draumaz/kuu`)**:
  - `dev-17` (`7f97d17`): `docs/kernel-port/HINGE_VEIL_PLAN.md` (2D directional dark hinge-emanation + `DisplayRotation.FoldController` rotation blocking).
  - `3d-experiment` (`305bb2f`): `docs/kernel-port/HINGE_VEIL_PLAN.md` updated with the 3D perspective depth experiment.
- **`/mnt/external/duo-de-a17/implementation_plans/`**:
  1. `turn-on-second-display-at-300-instead-of-215.md`
  2. `launch-app-on-tapped-panel-plan.md`
  3. `remove-peek-mode-plan.md`
  4. `fix-hall-closed-spam-plan.md`
  5. `hinge-veil-rom-integration-plan.md` (mirror of `kuu` `dev-17` `HINGE_VEIL_PLAN.md`)
