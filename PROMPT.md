# Starting a Fresh Session on HingeVeil (Surface Duo 1)

1. Read `/mnt/external/duo-de-a17/hingeveil/HANDOFF.md` first for current architecture, build/install commands, and pending verification items.
2. If you are also working on the Kuu Android 17 ROM (not just HingeVeil), read `/mnt/external/duo-de-a17/kuu/docs/kernel-port/PROMPT.md` and see the plans in `/mnt/external/duo-de-a17/implementation_plans/`.

## Hard Rules
- **Always pass `-s <serial>`** to `adb` / `fastboot` (multiple Android devices are connected; verify the Surface Duo serial via `adb devices -l` first).
- The Duo's current `system.img` is **not rooted** — use `adb -s <serial>` or **Shizuku** (`moe.shizuku.privileged.api`) for privileged setup.
- Never flash `dtbo` or wipe userdata (`fastboot -w`).

## Immediate Next Steps for HingeVeil
1. Ask the user how the latest `18:52` build felt on a physical `0° → 180°` unfold (and when tapping **Test Veil Animation**).
2. Inspect live logs:
   ```bash
   adb -s <serial> logcat -d -s HingeVeilService HingeVeil
   ```
3. Tune the blur/scrim curve, `START_ANGLE_DEG`/`END_ANGLE_DEG`, stop-motion detection, or `FLAG_BLUR_BEHIND` rendering based on user feedback, then rebuild & reinstall:
   ```bash
   cd /mnt/external/duo-de-a17/hingeveil && ./gradlew assembleDebug
   adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
   ```
