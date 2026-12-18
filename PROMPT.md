# Starting a Fresh Session on HingeVeil (Surface Duo 1)

1. Read `/mnt/external/duo-de-a17/hingeveil/HANDOFF.md` first for current architecture, build/install commands, branch state, and pending verification items.
2. If you are also working on the Kuu Android 17 ROM, read `/mnt/external/duo-de-a17/kuu/docs/kernel-port/PROMPT.md` and see `/mnt/external/duo-de-a17/kuu/docs/kernel-port/HINGE_VEIL_PLAN.md` (plus `/mnt/external/duo-de-a17/implementation_plans/`).

## Hard Rules
- **Always pass `-s <serial>`** to `adb` / `fastboot` (multiple Android devices are connected; verify the Surface Duo serial via `adb devices -l` first).
- The Duo's current `system.img` is **not rooted** — use `adb -s <serial>` or **Shizuku** (`moe.shizuku.privileged.api`) for privileged setup.
- Never push to `upstream` in `kuu/`; push only to `origin` (`draumaz/kuu`). Never flash `dtbo` or wipe userdata (`fastboot -w`).

## Immediate Next Steps for HingeVeil (`3d-experiment`)
1. When the user is ready, install the already-built 3D APK (`app/build/outputs/apk/debug/app-debug.apk`) onto the Duo (`adb -s <serial> install -r ...`) and verify `HingeVeilAccessibilityService` reconnects with `canTakeScreenshot=true`.
2. Inspect live logs after an open/close sweep:
   ```bash
   adb -s <serial> logcat -d -s HingeVeilService HingeVeil
   ```
   Confirm `Veil attached for CLOSE ... (3dBitmap=true)` and tune 3D depth (`MAX_Z_DEPTH`, `MAX_FOLD_TILT_DEG`, `effectBlur` scale) or wake frame geometry based on user feedback.
3. Rebuild & reinstall as needed:
   ```bash
   cd /mnt/external/duo-de-a17/hingeveil && ./gradlew assembleDebug
   adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
   ```
