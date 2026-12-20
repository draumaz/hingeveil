# Porting HingeVeil Directly into Kuu (Android 17 GSI ROM)

This document maps every piece of the verified `HingeVeil` prototype (`xyz.draumaz.hingeveil`, branch `3d-experiment`) directly into the **Kuu** AOSP 17 tree (`<workspace>/aosp` + `<workspace>/kuu`).

## 1. What Drops Out When Built Into Kuu

In the standalone prototype, `AccessibilityService`, `RootHelper`, `ShizukuHelper`, `ShellUserService`, `IShellService.aidl`, and `MainActivity` exist **only** to let an unprivileged APK draw above Keyguard and capture screenshots. Inside Kuu, **all of that is deleted**:

| Prototype Component | Kuu ROM Replacement |
|---|---|
| `HingeVeilAccessibilityService` (`TYPE_ACCESSIBILITY_OVERLAY`) | `PostureProcessorService` (`aosp/packages/thain/services/PostureProcessor`), already `privileged: true`, `certificate: "platform"`, `platform_apis: true`, `persistent="true"`, `sharedUserId="android.uid.system"`. Use `TYPE_DISPLAY_OVERLAY` (or `TYPE_SECURE_SYSTEM_OVERLAY`) + `PRIVATE_FLAG_TRUSTED_OVERLAY`. |
| `ACTION_SCREEN_ON` wake trigger | `PostureProcessorService.HallSensorListener` calls `powerManager?.wakeUp(..., WAKE_REASON_LID, "hall opened")` directly (`PostureProcessorService.kt:760`). Attach the veil **immediately before** `powerManager.wakeUp()` for zero wake-flash race. Keep `ScreenStateBroadcastReceiver` `ACTION_SCREEN_ON` as a fallback for power-button wake while partially open. |
| `AccessibilityService.takeScreenshot()` (for 3D `DepthSceneView` on close) | `android.window.ScreenCapture.captureDisplay(...)` (or `SurfaceControl.captureDisplay` via platform APIs, already available with `platform_apis: true` in `PostureProcessor`'s `Android.bp`). |
| `VeilPrefs` (`SharedPreferences`) | `SystemProperties` (`persist.sys.phh.duo.hinge_veil`, default `1` on Duo; optional tuning props `hinge_veil_blur`, `hinge_veil_stop_ms`, `hinge_veil_fade_ms`, `hinge_veil_3d`) + optional `SwitchPreference` in `aosp/treble_app`. |
| `RootHelper` / `ShizukuHelper` / `IShellService.aidl` | Not needed at all. |

## 2. Exact Verified Visual & Motion Parameters (`VeilOverlayController.java`)

Port `VeilOverlayController.java` (including `DepthSceneView`, `WakeFrameView`, and `HingeVeilView`) to `aosp/packages/thain/services/PostureProcessor/src/main/kotlin/com/thain/duo/controllers/HingeVeilController.kt` (or keep as Java directly in `src/main/java/com/thain/duo/controllers/` — `Android.bp` already compiles `src/main/**/*.java` and `src/main/**/*.kt` with zero extra deps!).

### Tuned constants (hardware-verified on Duo 1)
- **Angle range**: `START_ANGLE_DEG = 5f`, `END_ANGLE_DEG = 180f`, `COMPLETE_ANGLE_DEG = 177f`, `SKIP_IF_ALREADY_OPEN_DEG = 175f`.
- **Closing trigger**: `CLOSE_TRIGGER_ANGLE_DEG = 180f`, `CLOSE_HYSTERESIS_DEG = 4f` (effective 176°), `CLOSE_HYSTERESIS_CONFIRM_MS = 60L`, `CLOSE_ARM_DROP_DEG = 4f`, `IDLE_WINDOW_RESET_MS = 500L`, `NEAR_CLOSED_HOLD_DEG = 12f` (ignores `> 225°` folded-back single-screen range; curl animation handles 180°–360°). While IDLE, a 16 ms predictive extrapolator samples the in-flight fold and starts the close only after the angle stays ≤176° with anchor drop ≥4° for 60 ms, filtering flat-rest jitter around 180°.
- **Motion & smoothing**: `MOTION_THRESHOLD_DEG = 0.5f`, `MOTION_ARM_DELTA_DEG = 4f`, `DEFAULT_STOP_TIMEOUT_MS = 600`, `DEFAULT_FINISH_FADE_MS = 260`, `NO_MOTION_FALLBACK_MS = 2200L`, `SMOOTHING_RATE = 8.5f`, dim update epsilon `0.001f`.
- **Sensor**: `sensorManager.getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)` at `SensorManager.SENSOR_DELAY_FASTEST` **only while interactive**; unregister on `ACTION_SCREEN_OFF` / `MSG_TURN_OFF_SENSORS` for zero idle drain.
- **Opening visual layers (`5° → 180°`)**:
  - Live `FLAG_DIM_BEHIND | FLAG_BLUR_BEHIND` on `mDimSurface` (`openBlurPx = maxBlurPx * 1.35f * inv^1.75`, `baseDim = inv^2.5 * 0.48f`, live floor `1 px / 0.005` so AOSP `DimmerAnimationHelper` hits its zero-latency `setCurrentState()` fast path).
  - `WakeFrameView`: 3D perspective book-fold black border blurred with GPU `RenderEffect.createBlurEffect(max(18, blurPx * 0.42f))` (eliminates sharp vector edges and matches closing softness).
  - `HingeVeilView`: symmetric 5-stop dark gradient (`edgeAlpha = inv^3.0`, `midAlpha = inv^1.85`, `hingeAlpha = inv^1.15`, `spread = 0.08 + 0.40 * inv^0.85`, `rgb(0,0,0)` / `rgb(2,3,5)`) + pure-black hinge crease shadow (`creaseAlpha = inv^0.9 * 0.55`, span `0.04 + 0.22 * inv`), auto vertical in landscape and horizontal in portrait.
- **Closing visual layers (`180° → 0°`)**:
  - Reversed live opening visuals (no screenshot / 3D `DepthSceneView`): live `FLAG_DIM_BEHIND` + `FLAG_BLUR_BEHIND`, `WakeFrameView` blurred book-fold border and `HingeVeilView` gradient/crease, driven by predicted hinge angle with 60 ms close hysteresis (`CLOSE_TRIGGER_ANGLE_DEG = 180`, `CLOSE_HYSTERESIS_DEG = 4`).
  - `DepthSceneView` 3D perspective remains for the power-button screen off/on animations and the demo preview only.

### Standalone Power-Button Takeover (reference for porting)

The standalone app now also takes over power-button screen off/on:
- **Off**: `PowerKeyBridge` launches the bundled arm64 `hvkeyd` (root or Shizuku `KeyDaemonService`) which `EVIOCGRAB`s the `KEY_POWER` node only while interactive, plays the 3D `DepthSceneView` fold-to-black (`POWER_CLOSING`, 420 ms), then injects `KEYCODE_SLEEP`. Because `ColorFade` (`layer 0x40000001`, 400 ms) sits above app overlays, the veil must be fully opaque black before sleep is injected.
- **On**: on `ACTION_SCREEN_OFF` the overlay is kept attached as a fully-dark `DORMANT` layer and the power-off 3D screenshot is cached so the first lit frame is covered; on `ACTION_SCREEN_ON` the reveal waits for display ON + settle and plays the reverse 3D unfold (`DepthSceneView`) of the cached frame (fresh wake screenshot if locked/no cache, non-3D fallback), while hinge-closed wakes keep angle `TRACKING`. The helper is ungrabbed while screen off so the physical key wakes stock.
- **ROM port**: replace the evdev daemon with a `PhoneWindowManager`/`PowerManagerService` hook before `sleepDefaultDisplayFromPowerButton` (play `POWER_CLOSING`, then `goToSleep`) and pre-attach/keep the dormant veil before waking; keep the same controller states/durations. Preserve long-press power menu, Power+VolumeDown screenshot, and multi-press behaviors.

### Folded-Back Single-Panel Curl / Uncurl

Standalone `HingeVeil` animates the 180° ↔ 360° folded-back range by adapting the standard opening animation to one panel:
- **Curl (dual → single)**: angle rises past 180° (armed by folding-back velocity > 8°/s; exits below 180.5°). A half-display overlay window over the moving panel applies the same live blur strength (`1.35× maxBlurPx * inv^1.75`, RenderEffect scale 0.42) through `SurfaceView.setBlurRegions` on a transparent SurfaceView in the panel window (SurfaceFlinger blur region instead of full-screen `FLAG_BLUR_BEHIND`), local dim (`inv^2.5 * 0.48`), blurred 3D wake frame and hinge gradient/crease, reversed from clear at 180° to dark at 300° while the stationary panel stays sharp and live. When `duo_display_composition` switches to 0/1 (or the moving-half window resizes to single), `PANEL_REVEAL` fades a dark curtain into the single-screen UI.
- **Curl-forward / uncurl (300° → 180°)**: composition 0/1 → 2 (or IDLE dual decreasing in folded-back range) attaches the single-panel adapted opening veil on the returning panel and drives it angle-based from 300° (curled/dark) to 180° (clear) in reverse of curl-back, with prediction/smoothing; rewinding reverses, idle timeout clears, <=180° dismisses, switching single uses PANEL_REVEAL.
- **ROM port**: drive the same controller states directly from `PostureProcessor` around `setForcedDisplaySize`/`setComposition`; no screenshots or CurtainView half-curtain needed for the curl itself.

## 3. Companion ROM Changes

1. **Block screen rotation while hinge is in motion** (`aosp/packages/thain/rro_overlays/DuoDisplayFeaturesOverlay/res/values/config.xml`):
   - Extend existing `DisplayRotation.FoldController` config (do **not** use `IWindowManager.freezeRotation()`, which modifies `ACCELEROMETER_ROTATION`):
     - `config_pauseRotationWhenUnfolding_maxHingeAngle`: `330` → **`355`**
     - `config_pauseRotationWhenUnfolding_hingeEventTimeout`: `400` → **`700`** ms
   - Optional: if stationary hinge jitter blocks rotation on hardware, add a `0.5°` delta guard in `DisplayRotation.FoldController.onHingeAngleChanged` (`frameworks/base/services/core/java/com/android/server/wm/DisplayRotation.java:2017–2029`).
2. **Optional Treble Settings toggle** (`aosp/treble_app`):
   - Add `SwitchPreference` `key_duo_hinge_veil` in `pref_duo.xml`, key in `DuoSettings.kt`, and `persist.sys.phh.duo.hinge_veil` handler in `Duo.kt`; rebuild `TrebleApp.apk` and copy to `aosp/vendor/hardware_overlay/TrebleApp/app.apk`.
3. **GSI Safety**:
   - Gate activation on Surface Duo (`!isDuo2` / `Build.DEVICE == "duo"`, `persist.sys.phh.duo.hinge_veil=1` default) so non-Duo GSI devices are unaffected.

## 4. Build, Verify & Export in Kuu

```bash
<workspace>/kuu/skills/kuu-system-image-build/scripts/build-image.sh <workspace>/aosp fast
<workspace>/kuu/skills/kuu-system-image-build/scripts/verify-image.sh <workspace>/aosp  # require IMAGE_OK
adb -s <serial> reboot fastboot
fastboot -s <serial> flash system <workspace>/aosp/out/target/product/tdgsi_arm64_ab/system.img
fastboot -s <serial> reboot
adb -s <serial> uninstall xyz.draumaz.hingeveil  # remove standalone prototype
```

Export git-format patches into `kuu/patches/duo/packages_thain_services_PostureProcessor/` and `kuu/patches/duo/packages_thain_rro_overlays/`, update `kuu/docs/kernel-port/HANDOFF.md` & `PORT_HISTORY.md`, and push `dev-17` to `origin` only (never `upstream`).
