# HingeVeil — Session Handoff

_Last updated: 2026-12-17 ~20:27 PST_

## 1. Current State

- Repo: `https://github.com/draumaz/hingeveil.git`, branch `3d-experiment`.
- Latest code (`VeilOverlayController.java`):
  - **Opening (`5° → 180°`)**: live `FLAG_DIM_BEHIND` + `FLAG_BLUR_BEHIND` (`1.35× maxBlurPx * inv^1.75`, `baseDim = inv^2.5 * 0.48f`, `SMOOTHING_RATE = 8.5f`, `0.001f` dim threshold, `1 px / 0.005` floor for zero-latency `DimmerAnimationHelper.setCurrentState()`) + **`WakeFrameView`** (GPU `RenderEffect.createBlurEffect(max(18, blurPx * 0.42f))` on the 3D book-fold perspective black frame, eliminating sharp edges) + **`HingeVeilView`** (symmetric dark 5-stop hinge-emanating gradient + pure-black hinge crease shadow).
  - **Closing (`180° → 0°`) & Test Demo**: now uses the same live non-3D opening visuals in reverse (`FLAG_DIM_BEHIND` + `FLAG_BLUR_BEHIND`, `WakeFrameView` blurred book-fold border, `HingeVeilView` gradient/crease) driven by predicted hinge angle; no hinge-close screenshot/`DepthSceneView` 3D fold. Closing starts from a completely clear frame and maps progress relative to `closingStartAngleDeg` (the angle where close detection confirmed), so late detection/confirmation no longer jumps straight into a mid-strength blur/frame; it ramps in subtly over the remaining fold. `DepthSceneView` remains only for the power-button screen off/on and the 3D demo preview.
  - **Setup**: Shizuku 13 (`dev.rikka.shizuku:api` + `provider` + `ShellUserService`/`KeyDaemonService` AIDL), Root (`su`), and manual Accessibility Settings. Power-button screen off/on takeover requires root or Shizuku; screen-on dormant reveal works without either.
- Latest APK built cleanly (`./gradlew assembleDebug` -> `app/build/outputs/apk/debug/app-debug.apk`).

## 1b. Power-Button Screen Off/On Takeover

- `HingeVeilAccessibilityService` owns a `PowerKeyBridge` that launches the bundled arm64 `hvkeyd` helper via root (`su`) or Shizuku (`KeyDaemonService` UserService). The helper `EVIOCGRAB`s the input node advertising `KEY_POWER` (Duo: `/dev/input/event0` `qpnp_pon`, which also carries `KEY_VOLUMEDOWN`) **only while the display is interactive**.
- Short press -> `VeilOverlayController.onPowerOffRequested()`: async `takeScreenshot()` -> `DepthSceneView` at progress 1 -> 420 ms smoothstep fold to fully opaque black -> `KEYCODE_SLEEP` injection. If the overlay or sleep injection fails the controller reveals again and the daemon replays the power press, so the screen can never stick black. Volume-down is forwarded via `input keyevent --duration`; long-press (`power_button_long_press_duration_ms`) replays the power menu; Power+Vol-Down replays `input keycombination ...`; a second press aborts and replays `--doubletap`.
- While the display is off the daemon is ungrabbed (physical power key wakes stock). `onScreenOff()` stashes the power-off frame as `wakeSceneBitmap` and attaches a fully-dark `DORMANT` overlay above Keyguard so the first lit frame has no flash. `onScreenOn()`: hinge-closed wakes keep angle `TRACKING` (cache recycled); open/unknown wakes start the reveal as soon as `Display.STATE_ON` is reported (0 ms settle; no blocking fresh `takeScreenshot()`), playing the reverse 3D unfold (`DepthSceneView`, ~460 ms) of the cached frame even when the keyguard is locked, or the non-3D blur/frame reveal immediately when no cache exists. The "Test Power-Off Animation (3D Fold)" button now runs the full fold → dormant → cached 3D unfold path.
- New prefs key `power_key_enabled` (default on) + MainActivity status line and "Test Power-Off Animation (3D Fold)" preview. Native helper source: `app/src/main/cpp/hvkeyd.c`; rebuild asset with `./gradlew rebuildKeyDaemon` (prebuilt asset is checked in so `assembleDebug` needs no NDK).

## 1c. Folded-Back Second-Panel Curl / Uncurl (180° ↔ 360°)

- Kuu `PostureProcessor` switches logical display/composition via settings key `duo_display_composition` (0 = left panel on, 1 = right panel on, 2 = dual) and forced display size (`1350x1800` single vs `2784x1800` dual). `HingeVeilAccessibilityService` registers a `ContentObserver` on that key (plus controller polls it on hinge samples and listens to overlay layout-size changes as a fallback).
- **Curl (dual → single)**: when dual and angle rises past `180°` (armed by folding-back velocity `> 8°/s`; exits below `180.5°`) with positive velocity, `FOLD_CURL` starts. Hinge angle `180°..300°` maps to curl progress (`1 = flat`, `0 = fully curled`) with prediction + smoothing at 60 fps. It is now a reversed, single-panel adaptation of the standard opening animation: a half-display translucent window (`HingeVeilSinglePanel`, positioned over only the moving panel, with no `FLAG_DIM_BEHIND`/`FLAG_BLUR_BEHIND` because those affect the whole screen) whose `SinglePanelVeilView` applies the same live opening blur strength (`1.35× maxBlurPx × inv^1.75`, RenderEffect scale 0.42) as a panel-bound SurfaceFlinger blur region via `SurfaceView.setBlurRegions` on a transparent SurfaceView in the half-display overlay, plus local dim, `SinglePanelFrameView` (blurred 3D wake-frame half with own `RenderEffect`), and hinge-edge gradient/crease. Only the moving panel is blurred and its touches are blocked while the overlay is up (single-panel window drops `FLAG_NOT_TOUCHABLE`, adds `FLAG_NOT_TOUCH_MODAL`, and consumes touch events); stationary panel stays sharp and touchable. No screenshot/`CurlSceneView` anymore. On single-panel switch (composition change or moving-half window shrinking to single width), overlay is dismissed and `PANEL_REVEAL` fades a full-screen black curtain into the relaid-out single UI. Reopening to flat or 2 s idle reverts.
- **Curl-forward / uncurl (300° → 180°)**: on composition 0/1 → 2 (or from IDLE when dual and angle is decreasing through the folded-back range), `UNCURL` attaches the same single-panel veil over the returning panel initialized to `curlProgressForAngle(current angle)` (300° = fully dark/curled, 180° = clear). It runs angle-driven with prediction/smoothing in reverse of curl-back; rewinding darkens it again, idle timeout (2 s) or angle ≤180° clears/dismisses to live dual screen, and switching back to single cancels into `PANEL_REVEAL`. Stationary side comes from last observed single composition. (Preview demo keeps the 460 ms scripted timing.)
- Power-button and hinge paths cancel panel transitions via `dismissImmediately()`. `MainActivity` has `Test Panel Curl Animation (Fold-Back)`; on-device preview confirms stationary half stays constant while curling half executes blur/dim/frame/veil and reverses.

## 2. Direct Kuu ROM Porting

See **`KUU_INTEGRATION.md`** in this repo (and `kuu/docs/kernel-port/HINGE_VEIL_PLAN.md` in `draumaz/kuu`) for the exact mapping into `aosp/packages/thain/services/PostureProcessor` + `packages/thain/rro_overlays/DuoDisplayFeaturesOverlay` (`DisplayRotation.FoldController` rotation pause) + optional `treble_app` toggle.

## 3. Build & Test Commands

Always pass `-s <serial>` to `adb` (verify Surface Duo serial with `adb devices -l` first).

```bash
./gradlew assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> logcat -d -s HingeVeilService HingeVeil
```
