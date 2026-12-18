# HingeVeil — Session Handoff

_Last updated: 2026-12-17 ~18:54 PST_

## 1. What HingeVeil Is

**HingeVeil** (`xyz.draumaz.hingeveil`, at `/mnt/external/duo-de-a17/hingeveil`) is a lightweight Android app for the **Surface Duo 1** (Android 17 / Kuu `5.4.302-kuu-5.4+`) that masks the brief black screen / panel wake flicker as the hinge opens:

- When the display turns on from closed (`angle < 170°`), it immediately attaches a fullscreen `TYPE_ACCESSIBILITY_OVERLAY` window (renders **above Keyguard/lockscreen**, status bar, nav bar, and apps).
- As the hinge traverses **`5° → 145°`** (opening) or **`145° → 5°`** (closing), it maps progress bidirectionally: lifts/applies a dark scrim (`alpha = (1 - t)^2.2`, subtle cool-black tint) while keeping heavy hardware SurfaceFlinger Gaussian blur (`FLAG_BLUR_BEHIND` + `setBlurBehindRadius()`, `KawaseDualFilterV2`, `300 px` default, `(1 - t)^0.72` curve) lingering for a glassy frosted reveal/close, interpolated via `Choreographer`.
- Dismisses with a smooth ease-out fade when **either**:
  - Opening reaches `≥ 142°` (`145°` target), **or**
  - Hinge stops moving (`< 0.5°` delta for `stopTimeoutMs`, default `600 ms`, unless held nearly closed `≤ 12°` waiting for hall `SCREEN_OFF`).
- Supports **Shizuku** (`dev.rikka.shizuku:api` + `provider` 13.1.5 + `ShellUserService` AIDL) and **Root (`su`)**, plus manual Accessibility Settings fallback.

## 2. Project Layout & Build

- Path: `/mnt/external/duo-de-a17/hingeveil`
- Stack: Pure Java 11, AGP `9.5.2`, Gradle `9.8.2` wrapper, `compileSdk 37`, `minSdk 31`, `targetSdk 37`, AIDL enabled, zero AndroidX bloat.
- Key files:
  - `app/src/main/AndroidManifest.xml` — declares `HingeVeilAccessibilityService`, `rikka.shizuku.ShizukuProvider` (`${applicationId}.shizuku`), and `<queries><package android:name="moe.shizuku.privileged.api" /></queries>`.
  - `app/src/main/java/xyz/draumaz/hingeveil/HingeVeilAccessibilityService.java` — listens for `ACTION_SCREEN_ON`/`ACTION_SCREEN_OFF`, registers `Sensor.TYPE_HINGE_ANGLE` (`getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)`, `SENSOR_DELAY_FASTEST`) only while screen is on, unregisters on `SCREEN_OFF`.
  - `app/src/main/java/xyz/draumaz/hingeveil/VeilOverlayController.java` — state machine (`IDLE`, `TRACKING`, `DEMO`, `FINISHING`), Choreographer smoothing (`SMOOTHING_RATE = 22f`), `Color.argb(scrimAlphaInt, 0, 0, 0)` + `lp.setBlurBehindRadius(blurPx)`.
  - `app/src/main/java/xyz/draumaz/hingeveil/VeilPrefs.java` — `enabled`, `maxBlurPx` (300, range 20–500), `stopTimeoutMs` (600), `finishFadeMs` (260).
  - `app/src/main/java/xyz/draumaz/hingeveil/RootHelper.java` — `su` check + shared `buildSetupCommand(Context)` (appends AccessibilityService without clobbering existing ones, grants `SYSTEM_ALERT_WINDOW`, Doze whitelist, `disable_window_blurs 0`).
  - `app/src/main/java/xyz/draumaz/hingeveil/ShizukuHelper.java` + `ShellUserService.java` + `app/src/main/aidl/xyz/draumaz/hingeveil/IShellService.aidl` — Shizuku 13 `UserService` runner.
  - `app/src/main/java/xyz/draumaz/hingeveil/MainActivity.java` — live status card, enable switch, tuning sliders, **Setup with Shizuku**, **Setup with Root**, **Test Veil Animation**, and manual Accessibility button.

### Build & Install Commands
Always pass `-s <serial>` to `adb` (multiple devices are connected; Duo serial: `adb-900225303067-HgY6Yp._adb-tls-connect._tcp`).

```bash
cd /mnt/external/duo-de-a17/hingeveil
./gradlew assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> logcat -d -s HingeVeilService HingeVeil
```

## 3. Current State & Pending Verification

- **Verified:**
  - Builds cleanly (`./gradlew assembleDebug`, ~2–5s).
  - Installed on Surface Duo; `HingeVeilAccessibilityService` is enabled and connected (`hingeSensor=true`).
  - `ShizukuProvider` + `queriesPackages=[moe.shizuku.privileged.api]` verified via `dumpsys package xyz.draumaz.hingeveil`.
  - Fixed premature dismiss bug (old non-wakeup sensor at `SENSOR_DELAY_GAME` delivered ~380 ms gaps that tripped the 350 ms idle timer at ~20°). Switched to `getDefaultSensor(Sensor.TYPE_HINGE_ANGLE)` + `SENSOR_DELAY_FASTEST`, `START_ANGLE_DEG = 5f`, `MOTION_THRESHOLD_DEG = 0.5f`, `DEFAULT_STOP_TIMEOUT_MS = 600`.
- **Pending user hardware verification:**
  - User has NOT yet tested the latest build (`18:52:40` install) on a full `0° → 180°` unfold sweep.
  - **First thing to check if blur/tracking still feels off:**
    1. Run `adb -s <serial> logcat -d -s HingeVeilService HingeVeil` after an unfold to see `First wake hinge sample`, `Hinge motion armed`, and `Veil finishing from progress=... (lastAngle=...)`.
    2. Note: if the user already opened `MainActivity` before `DEFAULT_STOP_TIMEOUT_MS` was bumped from 350 → 600 ms, `SharedPreferences` only stores `stop_timeout_ms` if the user moved the slider; otherwise it reads the new `600 ms` default.
    3. Verify visually via **Test Veil Animation** whether `FLAG_BLUR_BEHIND` + `setBlurBehindRadius()` renders a visible Gaussian blur on the Duo (if `windowManager.isCrossWindowBlurEnabled()` is `false` or blur looks faint, check `settings get global disable_window_blurs` and whether `WindowManager.LayoutParams.setBlurBehindRadius` needs `dimAmount` or `backgroundBlurRadius` on Android 17).
    4. Consider adding a `Log.d` (throttled every ~100 ms) of `angle -> progress / blurPx / alpha` if further tuning is needed.
    5. Verify Shizuku authorization flow end-to-end on device (the Duo's current `system.img` is not rooted).

## 4. Other Artifacts Created This Session (`/mnt/external/duo-de-a17/implementation_plans/`)

Four Kuu ROM implementation plans are ready for handoff:
1. `implementation_plans/turn-on-second-display-at-300-instead-of-215.md` — Power second panel on at 300° (330° hysteresis) in `PostureProcessorService.kt`.
2. `implementation_plans/launch-app-on-tapped-panel-plan.md` — Enable & harden existing `DuoDisplayAreaPolicyProvider` (`0008`/`0015`) + remove conflicting `Launcher3/ActivityOptionsWrapper` freeform override + Taskbar `sourceBounds`.
3. `implementation_plans/remove-peek-mode-plan.md` — Full removal inventory across `PostureProcessor`, `treble_app`, `device/phh/treble`, and `vendor/gapps`.
4. `implementation_plans/fix-hall-closed-spam-plan.md` — Edge-gate `HallSensorListener` in `PostureProcessorService.kt` to stop ~1–2 Hz `hall value: 0` / `goToSleep` / sensor-deregister spam while closed.
