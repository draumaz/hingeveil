#!/usr/bin/env python3
"""
Analyze captured Surface Duo dual-IMU + hinge + composition telemetry.
"""

import csv
import glob
import os
import sys
import numpy as np


def load_csv(path: str):
    rows = []
    with open(path, "r", encoding="utf-8") as f:
        r = csv.DictReader(f)
        for row in r:
            try:
                rows.append({
                    "t": int(row["t_ms"]),
                    "label": row["label"],
                    "event": row["event"],
                    "angle": float(row["angle"]),
                    "vel": float(row["vel"]),
                    "comp": int(row["comp"]),
                    "rot": int(row["rot"]),
                    "w": int(row["w"]),
                    "h": int(row["h"]),
                    "a0": np.array([float(row["ax0"]), float(row["ay0"]), float(row["az0"])]),
                    "a1": np.array([float(row["ax1"]), float(row["ay1"]), float(row["az1"])]),
                    "g0": np.array([float(row["gx0"]), float(row["gy0"]), float(row["gz0"])]),
                    "g1": np.array([float(row["gx1"]), float(row["gy1"]), float(row["gz1"])]),
                })
            except Exception:
                continue
    return rows


def analyze_file(path: str):
    rows = load_csv(path)
    print(f"=== {os.path.basename(path)}: {len(rows)} rows ===")
    if not rows:
        return
    t0 = rows[0]["t"]
    dur = (rows[-1]["t"] - t0) / 1000.0
    angles = np.array([r["angle"] for r in rows])
    comps = sorted(set(r["comp"] for r in rows))
    rots = sorted(set(r["rot"] for r in rows))
    dims = sorted(set((r["w"], r["h"]) for r in rows))
    print(f"Duration: {dur:.2f}s | Angle range: {angles.min():.1f}..{angles.max():.1f}°")
    print(f"Compositions seen: {comps} | Rotations seen: {rots} | Bounds seen: {dims}")

    # Find composition transitions (0=left, 1=right, 2=dual)
    transitions = []
    for i in range(1, len(rows)):
        if rows[i]["comp"] != rows[i - 1]["comp"]:
            transitions.append((i, rows[i - 1]["comp"], rows[i]["comp"]))

    print(f"\nComposition transitions ({len(transitions)}):")
    for idx, prev_c, new_c in transitions:
        r = rows[idx]
        t_rel = (r["t"] - t0) / 1000.0
        # Look at 1.2s window BEFORE transition for curl-back (2 -> 0/1)
        # and 0.6s before + 0.6s after for uncurl (0/1 -> 2)
        if prev_c == 2 and new_c in (0, 1):
            win = [x for x in rows if r["t"] - 1200 <= x["t"] <= r["t"]]
            kind = f"CURL_BACK (stay=comp{new_c}, moved=panel{1 - new_c})"
        elif prev_c in (0, 1) and new_c == 2:
            win = [x for x in rows if r["t"] - 600 <= x["t"] <= r["t"] + 600]
            kind = f"UNCURL    (was=comp{prev_c}, returning=panel{1 - prev_c})"
        else:
            win = [x for x in rows if r["t"] - 600 <= x["t"] <= r["t"] + 200]
            kind = f"SWITCH    ({prev_c} -> {new_c})"

        g0_mag = np.mean([np.linalg.norm(x["g0"]) for x in win]) if win else 0.0
        g1_mag = np.mean([np.linalg.norm(x["g1"]) for x in win]) if win else 0.0
        g0_axes = np.mean([np.abs(x["g0"]) for x in win], axis=0) if win else np.zeros(3)
        g1_axes = np.mean([np.abs(x["g1"]) for x in win], axis=0) if win else np.zeros(3)
        a0_mean = np.mean([x["a0"] for x in win], axis=0) if win else np.zeros(3)
        a1_mean = np.mean([x["a1"] for x in win], axis=0) if win else np.zeros(3)
        # Also check last 200ms before transition for static orientation (facing user -> az > 0?)
        end_win = [x for x in rows if r["t"] - 200 <= x["t"] <= r["t"]]
        a0_end = np.mean([x["a0"] for x in end_win], axis=0) if end_win else np.zeros(3)
        a1_end = np.mean([x["a1"] for x in end_win], axis=0) if end_win else np.zeros(3)
        print(
            f"  t={t_rel:5.2f}s {kind} | ang={r['angle']:6.1f}° rot={r['rot']} "
            f"| |g0|={g0_mag:.2f} |g1|={g1_mag:.2f} (ratio g0/g1={g0_mag/(g1_mag+1e-4):.2f})"
        )
        print(
            f"         |g0|xyz=({g0_axes[0]:.2f},{g0_axes[1]:.2f},{g0_axes[2]:.2f}) "
            f"|g1|xyz=({g1_axes[0]:.2f},{g1_axes[1]:.2f},{g1_axes[2]:.2f})"
        )
        print(
            f"         a0_end=({a0_end[0]:+.2f},{a0_end[1]:+.2f},{a0_end[2]:+.2f}) "
            f"a1_end=({a1_end[0]:+.2f},{a1_end[1]:+.2f},{a1_end[2]:+.2f})"
        )

    # Also find hinge angle excursions > 185° and < 170°
    print("\nAngle timeline summary (1s buckets):")
    max_s = int(dur) + 1
    for s in range(max_s):
        b = [x for x in rows if t0 + s * 1000 <= x["t"] < t0 + (s + 1) * 1000]
        if not b:
            continue
        ang_min = min(x["angle"] for x in b)
        ang_max = max(x["angle"] for x in b)
        c_set = sorted(set(x["comp"] for x in b))
        r_set = sorted(set(x["rot"] for x in b))
        g0m = np.mean([np.linalg.norm(x["g0"]) for x in b])
        g1m = np.mean([np.linalg.norm(x["g1"]) for x in b])
        az0 = np.mean([x["a0"][2] for x in b])
        az1 = np.mean([x["a1"][2] for x in b])
        if ang_max > 183 or ang_min < 172 or len(c_set) > 1 or c_set != [2]:
            print(
                f"  {s:2d}-{s+1:2d}s: ang={ang_min:5.1f}..{ang_max:5.1f}° comp={c_set} rot={r_set} "
                f"|g0|={g0m:.2f} |g1|={g1m:.2f} az0={az0:+.1f} az1={az1:+.1f}"
            )


def main():
    files = sys.argv[1:] or sorted(glob.glob(os.path.join(os.path.dirname(__file__), "data", "*.csv")))
    for path in files:
        analyze_file(path)


if __name__ == "__main__":
    main()
