#!/usr/bin/env python3
"""
Live posture telemetry capture script for Surface Duo (HingeVeil).

Usage:
  python3 training/capture.py --label live_session_1 --duration 45
"""

import argparse
import os
import select
import signal
import subprocess
import sys
import time
from datetime import datetime

ACTION = "xyz.draumaz.hingeveil.ACTION_TELEMETRY"
SERVICE = "xyz.draumaz.hingeveil/xyz.draumaz.hingeveil.HingeVeilAccessibilityService"
TAG = "HingeVeilTrain"
HEADER = (
    "t_ms,label,event,angle,vel,comp,rot,w,h,state,"
    "ax0,ay0,az0,ax1,ay1,az1,gx0,gy0,gz0,gx1,gy1,gz1"
)


def detect_serial(explicit: str | None) -> str:
    if explicit:
        return explicit
    out = subprocess.check_output(["adb", "devices", "-l"], text=True)
    for line in out.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device" and ("device:duo" in line or "Surface_Duo" in line):
            return parts[0]
    raise RuntimeError("No connected Surface Duo ADB device found (checked adb devices -l for device:duo)")


def ensure_service_running(serial: str) -> None:
    ps = subprocess.check_output(["adb", "-s", serial, "shell", "ps -A"], text=True)
    if "xyz.draumaz.hingeveil" in ps:
        return
    print("[capture] HingeVeil service not running; enabling accessibility service...", flush=True)
    cur = subprocess.check_output(
        ["adb", "-s", serial, "shell", "settings get secure enabled_accessibility_services"],
        text=True,
    ).strip()
    if cur in ("", "null"):
        new_val = SERVICE
    elif SERVICE not in cur:
        new_val = f"{cur}:{SERVICE}"
    else:
        new_val = cur
    subprocess.run(
        ["adb", "-s", serial, "shell", "settings", "put", "secure", "enabled_accessibility_services", new_val],
        check=False,
    )
    subprocess.run(
        ["adb", "-s", serial, "shell", "settings", "put", "secure", "accessibility_enabled", "1"],
        check=False,
    )
    time.sleep(1.0)


def send_telemetry_cmd(serial: str, enabled: bool, label: str = "") -> None:
    cmd = [
        "adb", "-s", serial, "shell", "am", "broadcast",
        "-a", ACTION,
        "--ez", "enabled", "true" if enabled else "false",
    ]
    if label:
        cmd += ["--es", "label", label]
    subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=None, help="ADB device serial")
    ap.add_argument("--label", required=True, help="Gesture/session label")
    ap.add_argument("--duration", type=float, default=30.0, help="Capture duration in seconds")
    ap.add_argument("--outdir", default=os.path.join(os.path.dirname(__file__), "data"))
    args = ap.parse_args()

    serial = detect_serial(args.serial)
    ensure_service_running(serial)
    os.makedirs(args.outdir, exist_ok=True)
    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    out_path = os.path.join(args.outdir, f"{ts}_{args.label}.csv")

    subprocess.run(["adb", "-s", serial, "logcat", "-c"], check=False)

    proc = subprocess.Popen(
        ["adb", "-s", serial, "logcat", "-v", "raw", "-s", f"{TAG}:I"],
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        bufsize=1,
    )

    stopping = False

    def handle_sig(signum, frame):
        nonlocal stopping
        stopping = True

    signal.signal(signal.SIGINT, handle_sig)
    signal.signal(signal.SIGTERM, handle_sig)

    send_telemetry_cmd(serial, True, args.label)
    print(f"[capture] Recording '{args.label}' for {args.duration:.1f}s -> {out_path}", flush=True)

    rows = 0
    t_end = time.monotonic() + args.duration
    try:
        with open(out_path, "w", encoding="utf-8") as f:
            f.write(HEADER + "\n")
            assert proc.stdout is not None
            fd = proc.stdout.fileno()
            while not stopping:
                rem = t_end - time.monotonic()
                if rem <= 0:
                    break
                rlist, _, _ = select.select([fd], [], [], min(0.25, rem))
                if not rlist:
                    continue
                line = proc.stdout.readline()
                if not line:
                    break
                line = line.strip()
                if line.startswith("META "):
                    print(f"[capture] {line}", flush=True)
                elif line.startswith("DATA "):
                    f.write(line[5:] + "\n")
                    rows += 1
                    if rows % 100 == 0:
                        f.flush()
    finally:
        try:
            send_telemetry_cmd(serial, False, args.label)
        except Exception:
            pass
        proc.terminate()
        try:
            proc.wait(timeout=2)
        except Exception:
            proc.kill()

    print(f"[capture] Done: {rows} samples saved to {out_path}", flush=True)
    return 0 if rows > 0 else 1


if __name__ == "__main__":
    sys.exit(main())
