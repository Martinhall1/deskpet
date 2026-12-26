# -*- coding: utf-8 -*-
"""Phase 9.3 AudioEngine 正式链路离线分析：proc 完整性（源区间映射）+ raw/proc 增益曲线 + 削波/零切。"""
import json
import math
import os
import wave

import numpy as np

FL = 320
SR = 16000


def load(p):
    with wave.open(p, "rb") as w:
        return np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype(np.float64)


def src_voice_frames(x):
    n = len(x) // FL
    fr = x[:n * FL].reshape(n, FL)
    rms = np.sqrt(np.mean(fr * fr, axis=1))
    pk = np.max(np.abs(fr), axis=1)
    return (pk > 650) & (rms > 104)


def best_lag_ms(src, rec, max_lag=8000):
    def dec(a, f=16):
        n = len(a) // f
        return a[:n * f].reshape(n, f).mean(axis=1)
    s = dec(src) - dec(src).mean()
    r = dec(rec) - dec(rec).mean()
    nf = 1 << int(math.ceil(math.log2(len(s) + len(r))))
    c = np.fft.irfft(np.fft.rfft(s, nf) * np.conj(np.fft.rfft(r, nf)), nf)
    ml = min(max_lag, nf // 2 - 1)
    pos, neg = c[:ml], c[-ml:]
    if pos.max() >= neg.max():
        return -int(np.argmax(pos)), float(pos.max() / (np.linalg.norm(s) * np.linalg.norm(r) + 1e-12))
    return (ml - int(np.argmax(neg))), float(neg.max() / (np.linalg.norm(s) * np.linalg.norm(r) + 1e-12))


def quant(src_path, rec_path):
    s = load(src_path)
    r = load(rec_path)
    sv = src_voice_frames(s)
    if sv.sum() < 5:
        return {"error": "src_voice_too_short"}
    lag, corr = best_lag_ms(s, r)
    n_rec = len(r) // FL
    fr_r = r[:n_rec * FL].reshape(n_rec, FL)
    zero = (np.max(np.abs(fr_r), axis=1) == 0)
    rms_r = np.sqrt(np.mean(fr_r * fr_r, axis=1))
    fr_s = s[:len(sv) * FL].reshape(len(sv), FL)
    rms_s = np.sqrt(np.mean(fr_s * fr_s, axis=1))
    tot = z = low = present = 0
    ratios = []
    for i in range(len(sv)):
        if not sv[i]:
            continue
        j = int(i + round(lag / 20.0))
        if j < 0 or j >= n_rec:
            continue
        tot += 1
        if zero[j]:
            z += 1
        elif rms_r[j] > 1e-9:
            ratios.append(rms_r[j] / (rms_s[i] + 1e-9))
            if ratios[-1] < 0.1:
                low += 1
            else:
                present += 1
        else:
            z += 1
    return {
        "src_voice_frames": int(sv.sum()), "mapped": tot,
        "zero_pct": round(z / max(1, tot) * 100, 1),
        "low_pct": round(low / max(1, tot) * 100, 1),
        "present_pct": round(present / max(1, tot) * 100, 1),
        "lag_ms": lag, "wave_corr": round(corr, 3),
        "median_ratio": round(float(np.median(ratios)), 3) if ratios else None,
    }


def gain_curve_stats(raw_path, proc_path):
    x = load(raw_path)
    y = load(proc_path)
    n = min(len(x), len(y)) // FL
    fr_x = x[:n * FL].reshape(n, FL)
    fr_y = y[:n * FL].reshape(n, FL)
    gains = []
    for i in range(n):
        rx = np.sqrt(np.mean(fr_x[i] ** 2))
        ry = np.sqrt(np.mean(fr_y[i] ** 2))
        if rx > 200 and ry > 0:
            gains.append(min(40.0, ry / rx))
    g = np.array(gains)
    clip = float((np.abs(y[:n * FL]) >= 32700).mean()) * 100
    return {
        "gain_med": round(float(np.median(g)), 2) if len(g) else None,
        "gain_max": round(float(g.max()), 2) if len(g) else None,
        "proc_clip_pct": round(clip, 4),
        "raw_voice_rms": None,
    }


def analyze_chain(res_dir, material_dir, chain_report):
    out = {}
    for prof, rows in (chain_report or {}).items():
        stats = []
        for r in rows:
            if not r.get("proc"):
                continue
            src = os.path.join(material_dir, r["clip"])
            rec = os.path.join(res_dir, r["proc"])
            if not os.path.exists(rec):
                continue
            q = quant(src, rec)
            q["clip"] = r["clip"]
            raw = os.path.join(res_dir, r["raw"]) if r.get("raw") else None
            if raw and os.path.exists(raw):
                q.update(gain_curve_stats(raw, rec))
            stats.append(q)
        ok = [s for s in stats if "error" not in s]
        if ok:
            out[prof] = {
                "n": len(ok),
                "present_pct_med": round(float(np.median([s["present_pct"] for s in ok])), 1),
                "zero_pct_med": round(float(np.median([s["zero_pct"] for s in ok])), 1),
                "wave_corr_med": round(float(np.median([s["wave_corr"] for s in ok])), 3),
                "gain_med": round(float(np.median([s.get("gain_med") or 1 for s in ok])), 2),
                "proc_clip_pct_max": max((s.get("proc_clip_pct") or 0 for s in ok), default=0),
            }
    a = out.get("natural", {})
    b = out.get("natural_mic", {})
    mic_better = bool(b and a and b.get("present_pct_med", 0) > a.get("present_pct_med", 0) + 20
                       and b.get("zero_pct_med", 100) < a.get("zero_pct_med", 0))
    return {"per_profile": out, "mic_better": mic_better,
            "reason": f"mic present {b.get('present_pct_med')} vs vc {a.get('present_pct_med')}" if a and b else "数据不足"}
