# Starting a Fresh Session on HingeVeil (Surface Duo 1)

1. Read `HANDOFF.md` and `README.md` in this repo first.
2. When porting directly into the **Kuu** Android 17 GSI ROM, follow `KUU_INTEGRATION.md` in this repo and `<workspace>/kuu/docs/kernel-port/PROMPT.md`.

## Hard Rules
- **Always pass `-s <serial>`** to `adb` / `fastboot` (multiple devices may be connected; verify the Surface Duo serial via `adb devices -l`).
- Never push to `upstream` in `kuu/`; push only to `origin`. Never flash `dtbo` or wipe userdata (`fastboot -w`).

## Quick Loop
```bash
./gradlew assembleDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
adb -s <serial> logcat -d -s HingeVeilService HingeVeil
```
