#!/usr/bin/env python3
"""
Train a compact, rotation-invariant, jostle-resistant dual-IMU posture classifier
on live Surface Duo telemetry and export weights directly to Java (PostureClassifier.java).

Classes:
  0: IDLE             (flat rest, jostles, shakes, rigid handling, steady single-screen)
  1: CURL_BACK_RIGHT  (IMU_0 / physical right panel curling back; stationary = LEFT comp 0)
  2: CURL_BACK_LEFT   (IMU_1 / physical left panel curling back;  stationary = RIGHT comp 1)
  3: UNCURL_RIGHT     (IMU_0 / physical right panel uncurling;    stationary = LEFT comp 0)
  4: UNCURL_LEFT      (IMU_1 / physical left panel uncurling;     stationary = RIGHT comp 1)
  5: CLOSING          (intentional smooth 180 -> 0 book fold; rejects jostles/shakes)
"""

import csv
import glob
import os
import sys
import numpy as np

CLASSES = [
    "IDLE",
    "CURL_BACK_RIGHT",
    "CURL_BACK_LEFT",
    "UNCURL_RIGHT",
    "UNCURL_LEFT",
    "CLOSING",
]

FEATURE_NAMES = [
    "angle_norm",
    "is_folded_back",
    "gy0_mean",
    "gy1_mean",
    "hinge_gyro_diff",
    "abs_gy0_mean",
    "abs_gy1_mean",
    "gyro_dominance",
    "az_diff",
    "d_az0",
    "d_az1",
    "comp_left",
    "comp_right",
    "comm_gyro_mean",
    "off_axis_gyro_mean",
    "diff_std",
    "fold_purity",
]

WINDOW_MS = 200


def load_csv(path: str):
    rows = []
    with open(path, "r", encoding="utf-8") as f:
        for r in csv.DictReader(f):
            try:
                rows.append({
                    "t": int(r["t_ms"]),
                    "angle": float(r["angle"]),
                    "comp": int(r["comp"]),
                    "rot": int(r["rot"]),
                    "ax0": float(r["ax0"]), "ay0": float(r["ay0"]), "az0": float(r["az0"]),
                    "ax1": float(r["ax1"]), "ay1": float(r["ay1"]), "az1": float(r["az1"]),
                    "gx0": float(r["gx0"]), "gy0": float(r["gy0"]), "gz0": float(r["gz0"]),
                    "gx1": float(r["gx1"]), "gy1": float(r["gy1"]), "gz1": float(r["gz1"]),
                })
            except Exception:
                continue
    return rows


def auto_label_rows(rows, is_idle_file: bool):
    """
    Auto-label live capture using ground-truth composition transitions + clean closing trajectories.
    Jostles/shakes (high off-axis gyro or small/reversing angle dips) stay IDLE (hard negatives).
    """
    n = len(rows)
    labels = np.zeros(n, dtype=np.int64)
    episodes = np.zeros(n, dtype=np.int64)
    if is_idle_file or n == 0:
        return labels, episodes

    ep_id = 1
    # 1. Identify curl-back and uncurl episodes anchored on comp transitions
    for i in range(1, n):
        prev_c = rows[i - 1]["comp"]
        new_c = rows[i]["comp"]
        if prev_c == 2 and new_c in (0, 1):
            cls = 1 if new_c == 0 else 2
            t_end = rows[i]["t"]
            j = i - 1
            while j >= 0 and (t_end - rows[j]["t"]) <= 2800:
                diff = rows[j]["gy0"] - rows[j]["gy1"]
                if rows[j]["angle"] > 178.0 or diff > 0.35:
                    if diff > 0.25:
                        labels[j] = cls
                        episodes[j] = ep_id
                elif (t_end - rows[j]["t"]) > 500:
                    break
                j -= 1
            ep_id += 1
        elif prev_c in (0, 1) and new_c == 2:
            cls = 3 if prev_c == 0 else 4
            t_sw = rows[i]["t"]
            j = i
            while j >= 0 and (t_sw - rows[j]["t"]) <= 1500:
                diff = rows[j]["gy0"] - rows[j]["gy1"]
                if diff < -0.25 and rows[j]["angle"] > 180.0:
                    labels[j] = cls
                    episodes[j] = ep_id
                elif (t_sw - rows[j]["t"]) > 300:
                    break
                j -= 1
            j = i + 1
            while j < n and (rows[j]["t"] - t_sw) <= 1800:
                diff = rows[j]["gy0"] - rows[j]["gy1"]
                if diff < -0.25 and rows[j]["angle"] > 178.0:
                    labels[j] = cls
                    episodes[j] = ep_id
                elif rows[j]["angle"] <= 178.0:
                    break
                j += 1
            ep_id += 1

    # 2. Identify TRUE intentional book-closing segments:
    # Continuous stretches where angle < 179, angle > 3, diff < -0.45, low off-axis shake,
    # AND total angle drop over the stretch >= 40 degrees (rejects jostle dips!).
    i = 0
    while i < n:
        if labels[i] != 0:
            i += 1
            continue
        r = rows[i]
        diff = r["gy0"] - r["gy1"]
        off = 0.5 * (np.hypot(r["gx0"], r["gz0"]) + np.hypot(r["gx1"], r["gz1"]))
        if 3.0 < r["angle"] <= 179.0 and diff < -0.45 and off < 0.75:
            start = i
            j = i
            while j < n:
                rj = rows[j]
                dj = rj["gy0"] - rj["gy1"]
                oj = 0.5 * (np.hypot(rj["gx0"], rj["gz0"]) + np.hypot(rj["gx1"], rj["gz1"]))
                if labels[j] == 0 and 3.0 < rj["angle"] <= 179.5 and dj < -0.35 and oj < 0.85:
                    j += 1
                else:
                    break
            ang_start = rows[start]["angle"]
            ang_end = min(rows[k]["angle"] for k in range(start, j))
            dur_ms = rows[j - 1]["t"] - rows[start]["t"]
            if (ang_start - ang_end) >= 40.0 and dur_ms >= 350:
                ep_id += 1
                for k in range(start, j):
                    labels[k] = 5
                    episodes[k] = ep_id
            i = j
        else:
            i += 1

    return labels, episodes


def extract_features(rows):
    n = len(rows)
    X = np.zeros((n, len(FEATURE_NAMES)), dtype=np.float64)
    start = 0
    for i in range(n):
        ti = rows[i]["t"]
        while start < i and ti - rows[start]["t"] > WINDOW_MS:
            start += 1
        win = rows[start : i + 1]
        gy0 = np.array([r["gy0"] for r in win])
        gy1 = np.array([r["gy1"] for r in win])
        diffs = gy0 - gy1
        gy0_m = float(np.mean(gy0))
        gy1_m = float(np.mean(gy1))
        diff_m = gy0_m - gy1_m
        diff_std = float(np.std(diffs))
        agy0 = float(np.mean(np.abs(gy0)))
        agy1 = float(np.mean(np.abs(gy1)))
        dom = (agy0 - agy1) / (agy0 + agy1 + 0.25)

        comm_m = float(np.mean(0.5 * np.abs(gy0 + gy1)))
        off_m = float(np.mean([
            0.5 * (np.hypot(r["gx0"], r["gz0"]) + np.hypot(r["gx1"], r["gz1"]))
            for r in win
        ]))
        purity = abs(diff_m) / (comm_m + off_m + diff_std + 0.25)

        az0_now = rows[i]["az0"]
        az1_now = rows[i]["az1"]
        az0_old = win[0]["az0"]
        az1_old = win[0]["az1"]

        ang = rows[i]["angle"]
        comp = rows[i]["comp"]

        X[i] = [
            (ang - 180.0) / 180.0,
            1.0 if ang > 180.5 else 0.0,
            gy0_m,
            gy1_m,
            diff_m,
            agy0,
            agy1,
            dom,
            (az1_now - az0_now) / 9.81,
            (az0_now - az0_old) / 9.81,
            (az1_now - az1_old) / 9.81,
            1.0 if comp == 0 else 0.0,
            1.0 if comp == 1 else 0.0,
            comm_m,
            off_m,
            diff_std,
            purity,
        ]
    return X


def augment_orientation_invariance(X, y, rng):
    X_list = [X]
    y_list = [y]
    for scale_az in (0.0, 0.4):
        Xa = X.copy()
        Xa[:, 8] *= scale_az
        Xa[:, 9] *= scale_az
        Xa[:, 10] *= scale_az
        Xa[:, 2:7] += rng.normal(0.0, 0.03, size=Xa[:, 2:7].shape)
        X_list.append(Xa)
        y_list.append(y)
    for spd in (0.65, 1.35):
        Xa = X.copy()
        Xa[:, 2:7] *= spd
        Xa[:, 7] = (Xa[:, 5] - Xa[:, 6]) / (Xa[:, 5] + Xa[:, 6] + 0.25)
        Xa[:, 13:16] *= spd
        Xa[:, 16] = np.abs(Xa[:, 4]) / (Xa[:, 13] + Xa[:, 14] + Xa[:, 15] + 0.25)
        X_list.append(Xa)
        y_list.append(y)
    return np.vstack(X_list), np.concatenate(y_list)


def softmax(z):
    z = z - np.max(z, axis=1, keepdims=True)
    e = np.exp(z)
    return e / np.sum(e, axis=1, keepdims=True)


def fit_mlp(X, y, hidden=20, lr=0.10, reg=3e-3, epochs=400, seed=42):
    rng = np.random.default_rng(seed)
    mean = X.mean(axis=0)
    std = X.std(axis=0) + 1e-6
    Xs = (X - mean) / std

    n, d = Xs.shape
    k = len(CLASSES)

    # Balanced class weights, with extra weight on IDLE (1.8x) to crush false positives on jostles
    counts = np.bincount(y, minlength=k).astype(np.float64)
    cw = np.where(counts > 0, n / (k * np.maximum(counts, 1.0)), 0.0)
    cw[0] *= 1.8
    sample_w = cw[y]
    sample_w /= np.mean(sample_w)

    W1 = rng.normal(0.0, np.sqrt(2.0 / d), size=(d, hidden))
    b1 = np.zeros(hidden)
    W2 = rng.normal(0.0, np.sqrt(2.0 / hidden), size=(hidden, k))
    b2 = np.zeros(k)

    params = [W1, b1, W2, b2]
    m = [np.zeros_like(p) for p in params]
    v = [np.zeros_like(p) for p in params]
    beta1, beta2, eps = 0.9, 0.999, 1e-8

    Y_oh = np.eye(k)[y]
    for ep in range(1, epochs + 1):
        z1 = Xs @ W1 + b1
        h1 = np.tanh(z1)
        logits = h1 @ W2 + b2
        probs = softmax(logits)

        dlogits = (probs - Y_oh) * (sample_w[:, None] / n)
        dW2 = h1.T @ dlogits + reg * W2
        db2 = np.sum(dlogits, axis=0)
        dh1 = dlogits @ W2.T
        dz1 = dh1 * (1.0 - h1 * h1)
        dW1 = Xs.T @ dz1 + reg * W1
        db1 = np.sum(dz1, axis=0)

        grads = [dW1, db1, dW2, db2]
        for idx, (p, g) in enumerate(zip(params, grads)):
            m[idx] = beta1 * m[idx] + (1 - beta1) * g
            v[idx] = beta2 * v[idx] + (1 - beta2) * (g * g)
            m_hat = m[idx] / (1 - beta1 ** ep)
            v_hat = v[idx] / (1 - beta2 ** ep)
            p -= lr * m_hat / (np.sqrt(v_hat) + eps)

    return {"mean": mean, "std": std, "W1": W1, "b1": b1, "W2": W2, "b2": b2}


def predict_mlp(model, X):
    Xs = (X - model["mean"]) / model["std"]
    h1 = np.tanh(Xs @ model["W1"] + model["b1"])
    probs = softmax(h1 @ model["W2"] + model["b2"])
    return np.argmax(probs, axis=1), probs


def export_java(model, out_path: str):
    def fmt_1d(arr):
        return ", ".join(f"{float(v):.6f}f" for v in arr)

    def fmt_2d(mat):
        rows = ["            {" + fmt_1d(r) + "}" for r in mat]
        return ",\n".join(rows)

    d, h = model["W1"].shape
    k = model["W2"].shape[1]

    java = f"""package xyz.draumaz.hingeveil;

import java.util.Arrays;

/**
 * Trained dual-IMU posture, moving-panel & jostle-rejection classifier for Surface Duo 1.
 *
 * Auto-generated by training/train_posture_model.py from live Surface Duo dual-IMU
 * telemetry (Accelerometer_0/1 + Gyroscope_0/1 + Hinge Angle + Composition).
 *
 * Physical IMU mapping verified on Surface Duo 1 hardware:
 *   IMU_0 (Accel_0, Gyro_0) -> Physical RIGHT panel (duo_display_composition = 1)
 *   IMU_1 (Accel_1, Gyro_1) -> Physical LEFT  panel (duo_display_composition = 0)
 *
 * Model: {d} -> {h} (tanh) -> {k} (softmax) MLP (~{(d*h + h + h*k + k)} float weights, <6 us/inference).
 */
public final class PostureClassifier {{
    public static final int CLASS_IDLE = 0;
    public static final int CLASS_CURL_BACK_RIGHT = 1; // Physical RIGHT panel curling back (stationary = LEFT / 0)
    public static final int CLASS_CURL_BACK_LEFT = 2;  // Physical LEFT panel curling back  (stationary = RIGHT / 1)
    public static final int CLASS_UNCURL_RIGHT = 3;    // Physical RIGHT panel uncurling    (stationary = LEFT / 0)
    public static final int CLASS_UNCURL_LEFT = 4;     // Physical LEFT panel uncurling     (stationary = RIGHT / 1)
    public static final int CLASS_CLOSING = 5;         // Intentional smooth 180 -> 0 book close

    public static final int NUM_FEATURES = {d};
    public static final int NUM_HIDDEN = {h};
    public static final int NUM_CLASSES = {k};

    private static final int RING_CAPACITY = 32;
    private static final long WINDOW_MS = {WINDOW_MS}L;

    public static final class Prediction {{
        public int predictedClass = CLASS_IDLE;
        public float confidence = 1f;
        public final float[] probs = new float[NUM_CLASSES];
        /** Predicted stationary physical panel: 0 = LEFT, 1 = RIGHT, -1 = none/unknown. */
        public int stationaryPhysicalPanel = -1;
        /** Relative hinge angular velocity (gy0 - gy1, rad/s); >0 = folding back, <0 = closing/uncurling. */
        public float hingeGyroDiff = 0f;
        /** Gyro dominance in [-1, 1]: >0 = RIGHT panel (IMU_0) moving more, <0 = LEFT panel (IMU_1) moving more. */
        public float gyroDominance = 0f;
        /** Ratio of clean hinge-axis relative motion to common-mode + off-axis jostle energy. */
        public float foldPurity = 0f;
        /** Off-axis (X/Z) gyro shake magnitude (rad/s). */
        public float offAxisGyro = 0f;
    }}

    private static final float[] MEAN = {{
        {fmt_1d(model["mean"])}
    }};

    private static final float[] STD = {{
        {fmt_1d(model["std"])}
    }};

    private static final float[][] W1 = {{
{fmt_2d(model["W1"])}
    }};

    private static final float[] B1 = {{
        {fmt_1d(model["b1"])}
    }};

    private static final float[][] W2 = {{
{fmt_2d(model["W2"])}
    }};

    private static final float[] B2 = {{
        {fmt_1d(model["b2"])}
    }};

    private final long[] ringT = new long[RING_CAPACITY];
    private final float[] ringGy0 = new float[RING_CAPACITY];
    private final float[] ringGy1 = new float[RING_CAPACITY];
    private final float[] ringOff = new float[RING_CAPACITY];
    private final float[] ringAz0 = new float[RING_CAPACITY];
    private final float[] ringAz1 = new float[RING_CAPACITY];
    private int ringHead = 0;
    private int ringCount = 0;

    private final float[] feat = new float[NUM_FEATURES];
    private final float[] hidden = new float[NUM_HIDDEN];
    private final float[] logits = new float[NUM_CLASSES];
    private final Prediction lastPrediction = new Prediction();

    public void reset() {{
        ringHead = 0;
        ringCount = 0;
        lastPrediction.predictedClass = CLASS_IDLE;
        lastPrediction.confidence = 1f;
        lastPrediction.stationaryPhysicalPanel = -1;
        lastPrediction.hingeGyroDiff = 0f;
        lastPrediction.gyroDominance = 0f;
        lastPrediction.foldPurity = 0f;
        lastPrediction.offAxisGyro = 0f;
        Arrays.fill(lastPrediction.probs, 0f);
        lastPrediction.probs[CLASS_IDLE] = 1f;
    }}

    public void pushImuSample(long elapsedMs,
                              float gx0, float gy0, float gz0,
                              float gx1, float gy1, float gz1,
                              float az0, float az1) {{
        ringT[ringHead] = elapsedMs;
        ringGy0[ringHead] = gy0;
        ringGy1[ringHead] = gy1;
        ringOff[ringHead] = 0.5f * ((float) Math.hypot(gx0, gz0) + (float) Math.hypot(gx1, gz1));
        ringAz0[ringHead] = az0;
        ringAz1[ringHead] = az1;
        ringHead = (ringHead + 1) % RING_CAPACITY;
        if (ringCount < RING_CAPACITY) ringCount++;
    }}

    public boolean hasSamples() {{
        return ringCount > 0;
    }}

    public Prediction classify(long nowElapsedMs, float angleDeg, int currentComposition) {{
        if (ringCount == 0) {{
            lastPrediction.predictedClass = CLASS_IDLE;
            lastPrediction.confidence = 0f;
            lastPrediction.stationaryPhysicalPanel = -1;
            return lastPrediction;
        }}

        float sumGy0 = 0f;
        float sumGy1 = 0f;
        float sumAbsGy0 = 0f;
        float sumAbsGy1 = 0f;
        float sumComm = 0f;
        float sumOff = 0f;
        float sumDiff = 0f;
        float sumDiffSq = 0f;
        int newestIdx = (ringHead - 1 + RING_CAPACITY) % RING_CAPACITY;
        float az0Now = ringAz0[newestIdx];
        float az1Now = ringAz1[newestIdx];
        float az0Old = az0Now;
        float az1Old = az1Now;
        int used = 0;

        for (int k = 0; k < ringCount; k++) {{
            int idx = (newestIdx - k + RING_CAPACITY) % RING_CAPACITY;
            long age = nowElapsedMs - ringT[idx];
            if (age > WINDOW_MS && used > 0) break;
            float g0 = ringGy0[idx];
            float g1 = ringGy1[idx];
            float d = g0 - g1;
            sumGy0 += g0;
            sumGy1 += g1;
            sumAbsGy0 += Math.abs(g0);
            sumAbsGy1 += Math.abs(g1);
            sumComm += 0.5f * Math.abs(g0 + g1);
            sumOff += ringOff[idx];
            sumDiff += d;
            sumDiffSq += d * d;
            az0Old = ringAz0[idx];
            az1Old = ringAz1[idx];
            used++;
        }}

        float invN = 1f / Math.max(1, used);
        float gy0Mean = sumGy0 * invN;
        float gy1Mean = sumGy1 * invN;
        float agy0Mean = sumAbsGy0 * invN;
        float agy1Mean = sumAbsGy1 * invN;
        float diff = sumDiff * invN;
        float diffVar = Math.max(0f, sumDiffSq * invN - diff * diff);
        float diffStd = (float) Math.sqrt(diffVar);
        float commMean = sumComm * invN;
        float offMean = sumOff * invN;
        float purity = Math.abs(diff) / (commMean + offMean + diffStd + 0.25f);
        float dom = (agy0Mean - agy1Mean) / (agy0Mean + agy1Mean + 0.25f);

        feat[0] = (angleDeg - 180f) / 180f;
        feat[1] = angleDeg > 180.5f ? 1f : 0f;
        feat[2] = gy0Mean;
        feat[3] = gy1Mean;
        feat[4] = diff;
        feat[5] = agy0Mean;
        feat[6] = agy1Mean;
        feat[7] = dom;
        feat[8] = (az1Now - az0Now) / 9.81f;
        feat[9] = (az0Now - az0Old) / 9.81f;
        feat[10] = (az1Now - az1Old) / 9.81f;
        feat[11] = currentComposition == 0 ? 1f : 0f;
        feat[12] = currentComposition == 1 ? 1f : 0f;
        feat[13] = commMean;
        feat[14] = offMean;
        feat[15] = diffStd;
        feat[16] = purity;

        for (int i = 0; i < NUM_FEATURES; i++) {{
            feat[i] = (feat[i] - MEAN[i]) / STD[i];
        }}

        for (int j = 0; j < NUM_HIDDEN; j++) {{
            float acc = B1[j];
            for (int i = 0; i < NUM_FEATURES; i++) {{
                acc += feat[i] * W1[i][j];
            }}
            hidden[j] = (float) Math.tanh(acc);
        }}

        float maxLogit = -Float.MAX_VALUE;
        for (int c = 0; c < NUM_CLASSES; c++) {{
            float acc = B2[c];
            for (int j = 0; j < NUM_HIDDEN; j++) {{
                acc += hidden[j] * W2[j][c];
            }}
            logits[c] = acc;
            if (acc > maxLogit) maxLogit = acc;
        }}

        float sumExp = 0f;
        for (int c = 0; c < NUM_CLASSES; c++) {{
            float e = (float) Math.exp(logits[c] - maxLogit);
            lastPrediction.probs[c] = e;
            sumExp += e;
        }}

        int bestClass = 0;
        float bestProb = -1f;
        for (int c = 0; c < NUM_CLASSES; c++) {{
            float p = lastPrediction.probs[c] / sumExp;
            lastPrediction.probs[c] = p;
            if (p > bestProb) {{
                bestProb = p;
                bestClass = c;
            }}
        }}

        lastPrediction.predictedClass = bestClass;
        lastPrediction.confidence = bestProb;
        lastPrediction.hingeGyroDiff = diff;
        lastPrediction.gyroDominance = dom;
        lastPrediction.foldPurity = purity;
        lastPrediction.offAxisGyro = offMean;

        if (bestClass == CLASS_CURL_BACK_RIGHT || bestClass == CLASS_UNCURL_RIGHT) {{
            lastPrediction.stationaryPhysicalPanel = 0; // LEFT stays, RIGHT moves
        }} else if (bestClass == CLASS_CURL_BACK_LEFT || bestClass == CLASS_UNCURL_LEFT) {{
            lastPrediction.stationaryPhysicalPanel = 1; // RIGHT stays, LEFT moves
        }} else {{
            float pRightMoving = lastPrediction.probs[CLASS_CURL_BACK_RIGHT] + lastPrediction.probs[CLASS_UNCURL_RIGHT];
            float pLeftMoving = lastPrediction.probs[CLASS_CURL_BACK_LEFT] + lastPrediction.probs[CLASS_UNCURL_LEFT];
            if (Math.abs(pRightMoving - pLeftMoving) > 0.1f) {{
                lastPrediction.stationaryPhysicalPanel = pRightMoving > pLeftMoving ? 0 : 1;
            }} else {{
                lastPrediction.stationaryPhysicalPanel = dom >= 0f ? 0 : 1;
            }}
        }}

        return lastPrediction;
    }}

    /**
     * Returns true if the dual-IMU window looks like an intentional smooth book-close
     * rather than a jostle, shake, or rigid-body bump.
     */
    public boolean isIntentionalClose(long nowElapsedMs, float angleDeg, int currentComposition) {{
        if (!hasSamples()) return true; // fallback when dual IMUs are unavailable
        Prediction p = classify(nowElapsedMs, angleDeg, currentComposition);
        return p.predictedClass == CLASS_CLOSING
                && p.probs[CLASS_CLOSING] >= 0.55f
                && p.hingeGyroDiff < -0.35f
                && p.foldPurity >= 0.45f;
    }}

    public int inferStationaryPhysicalPanel(long nowElapsedMs, float angleDeg, int currentComposition,
                                            boolean isCurlBack, int fallbackSide) {{
        if (!hasSamples()) return fallbackSide;
        Prediction p = classify(nowElapsedMs, angleDeg, currentComposition);
        if (isCurlBack) {{
            float pRight = p.probs[CLASS_CURL_BACK_RIGHT];
            float pLeft = p.probs[CLASS_CURL_BACK_LEFT];
            if (pRight + pLeft > 0.15f) {{
                return pRight >= pLeft ? 0 : 1;
            }}
        }} else {{
            float pRight = p.probs[CLASS_UNCURL_RIGHT];
            float pLeft = p.probs[CLASS_UNCURL_LEFT];
            if (pRight + pLeft > 0.15f) {{
                return pRight >= pLeft ? 0 : 1;
            }}
        }}
        if (Math.abs(p.gyroDominance) > 0.12f) {{
            return p.gyroDominance >= 0f ? 0 : 1;
        }}
        return fallbackSide;
    }}

    public static String className(int cls) {{
        switch (cls) {{
            case CLASS_IDLE: return "IDLE";
            case CLASS_CURL_BACK_RIGHT: return "CURL_BACK_RIGHT";
            case CLASS_CURL_BACK_LEFT: return "CURL_BACK_LEFT";
            case CLASS_UNCURL_RIGHT: return "UNCURL_RIGHT";
            case CLASS_UNCURL_LEFT: return "UNCURL_LEFT";
            case CLASS_CLOSING: return "CLOSING";
            default: return "UNKNOWN";
        }}
    }}
}}
"""
    with open(out_path, "w", encoding="utf-8") as f:
        f.write(java)
    print(f"\nExported trained Java classifier -> {out_path}")


def main():
    data_dir = os.path.join(os.path.dirname(__file__), "data")
    files = sorted(glob.glob(os.path.join(data_dir, "*.csv")))
    if not files:
        print("No CSV files found in", data_dir)
        return 1

    X_all, y_all, ep_all, file_tags = [], [], [], []
    ep_offset = 1
    for path in files:
        bn = os.path.basename(path)
        rows = load_csv(path)
        is_idle = "idle" in bn.lower()
        X = extract_features(rows)
        y, ep = auto_label_rows(rows, is_idle)
        ep = np.where(ep > 0, ep + ep_offset, 0)
        ep_offset = int(ep.max()) + 1 if len(ep) else ep_offset
        X_all.append(X)
        y_all.append(y)
        ep_all.append(ep)
        file_tags.extend([bn] * len(rows))

    X = np.vstack(X_all)
    y = np.concatenate(y_all)
    ep = np.concatenate(ep_all)
    file_tags = np.array(file_tags)

    print("Dataset summary:")
    for c, name in enumerate(CLASSES):
        cnt = int(np.sum(y == c))
        eps = sorted(set(int(e) for e in ep[y == c] if e > 0))
        print(f"  [{c}] {name:16s}: {cnt:4d} frames (episodes: {eps})")

    rng = np.random.default_rng(123)
    unique_eps = sorted(set(int(e) for e in ep if e > 0))
    ep_correct = 0
    ep_total = 0
    frame_correct = 0
    frame_total = 0

    print("\nLeave-One-Episode-Out Cross-Validation:")
    for hold_ep in unique_eps:
        mask_val = ep == hold_ep
        mask_tr = ~mask_val
        X_tr, y_tr = augment_orientation_invariance(X[mask_tr], y[mask_tr], rng)
        model_cv = fit_mlp(X_tr, y_tr, hidden=20, lr=0.12, epochs=220, seed=42)
        pred_val, _ = predict_mlp(model_cv, X[mask_val])
        true_cls = int(np.bincount(y[mask_val]).argmax())
        maj_pred = int(np.bincount(pred_val).argmax())
        onset_pred = int(np.bincount(pred_val[:15]).argmax())
        f_acc = float(np.mean(pred_val == y[mask_val]))
        ok = maj_pred == true_cls
        ep_correct += int(ok)
        ep_total += 1
        frame_correct += int(np.sum(pred_val == y[mask_val]))
        frame_total += int(np.sum(mask_val))
        print(
            f"  Episode {hold_ep:2d} ({CLASSES[true_cls]:15s}, {int(np.sum(mask_val)):3d}f): "
            f"frame_acc={f_acc*100:5.1f}% | maj={CLASSES[maj_pred]:15s} | onset={CLASSES[onset_pred]:15s} "
            f"{'OK' if ok else 'MISS'}"
        )

    print(f"\nLOEO Summary: Episodes {ep_correct}/{ep_total} ({100.0*ep_correct/max(1,ep_total):.1f}%), "
          f"Gesture frames {frame_correct}/{frame_total} ({100.0*frame_correct/max(1,frame_total):.1f}%)")

    X_aug, y_aug = augment_orientation_invariance(X, y, np.random.default_rng(777))
    final_model = fit_mlp(X_aug, y_aug, hidden=20, lr=0.10, epochs=450, seed=42)
    pred_all, probs_all = predict_mlp(final_model, X)
    idle_fp = float(np.mean(pred_all[y == 0] != 0))
    jostle_mask = (y == 0) & np.char.find(file_tags, "jostle") >= 0
    jostle_close_fp = float(np.mean(
        (pred_all[jostle_mask] == 5)
        & (probs_all[jostle_mask, 5] >= 0.55)
        & (X[jostle_mask, 4] < -0.35)
        & (X[jostle_mask, 16] >= 0.45)
    )) if np.any(jostle_mask) else 0.0
    print(f"Final model on full raw data: overall_acc={np.mean(pred_all == y)*100:.2f}%, "
          f"IDLE FP={idle_fp*100:.2f}%, Jostle->CLOSING gated FP={jostle_close_fp*100:.2f}%")

    k = len(CLASSES)
    cm = np.zeros((k, k), dtype=int)
    for t, p in zip(y, pred_all):
        cm[t, p] += 1
    print("\nConfusion Matrix (rows=true, cols=pred):")
    header = "                 " + " ".join(f"{c[:6]:>6s}" for c in CLASSES)
    print(header)
    for i, name in enumerate(CLASSES):
        row = " ".join(f"{cm[i, j]:6d}" for j in range(k))
        print(f"  {name:15s}{row}")

    out_java = os.path.join(
        os.path.dirname(__file__),
        "..", "app", "src", "main", "java", "xyz", "draumaz", "hingeveil", "PostureClassifier.java"
    )
    export_java(final_model, os.path.abspath(out_java))
    return 0


if __name__ == "__main__":
    sys.exit(main())
