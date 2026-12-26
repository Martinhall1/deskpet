# -*- coding: utf-8 -*-
"""Phase 9.3 复用录音重分析（不重新播放）：
1) 修正后 AGC 六方案对照（agc_offline 修复版）
2) VC 语音缺失定量：源定义有效语音区间 → 互相关对齐 → 区间内涵盖/零切/句首尾/低电平可恢复比例
3) 各音源通过率统计（含失败样本，防选择偏差）

用法：python tools/phase92/p930_reanalysis.py
输出：tools/output/p930_reanalysis.json + figs
"""
import json
import math
import os
import wave

import numpy as np
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys_path = os.path.join(TOOLS, "tools") if False else TOOLS
import sys
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import agc_offline  # noqa: E402

OUT = os.path.join(TOOLS, "output")
RES = os.path.join(OUT, "p921")
FIGS = os.path.join(OUT, "p930_figs")
CKPT = os.path.join(OUT, "p921_checkpoint.json")
MATERIAL = os.path.join(os.environ["TEMP"], "p9-diag", "p92-material")
SR = 16000
FL = 320


def load(p):
    with wave.open(p, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    return np.frombuffer(raw, dtype="<i2").astype(np.float64), sr


def src_voice_frames(x):
    """源音频定义有效语音区间（帧级）：峰值>-34dBFS 且 RMS>-50dBFS（与 agc_offline 同量纲）。"""
    n = len(x) // FL
    fr = x[:n * FL].reshape(n, FL)
    rms = np.sqrt(np.mean(fr * fr, axis=1))
    pk = np.max(np.abs(fr), axis=1)
    return (pk > 650) & (rms > 104)


def best_lag_frames(src, rec, max_lag=8000):
    """降采样波形互相关定滞后（1ms 分辨率，±max_lag ms）。
    返回 (lag_ms, corr)；lag>0 = 源内容在录音中滞后出现（播放延迟场景）。"""
    def dec(a, f=16):
        n = len(a) // f
        return a[:n * f].reshape(n, f).mean(axis=1)
    s = dec(src)
    r = dec(rec)
    s = s - s.mean()
    r = r - r.mean()
    nf = 1 << int(math.ceil(math.log2(len(s) + len(r))))
    c = np.fft.irfft(np.fft.rfft(s, nf) * np.conj(np.fft.rfft(r, nf)), nf)
    ml = min(max_lag, nf // 2 - 1)
    pos, neg = c[:ml], c[-ml:]
    if pos.max() >= neg.max():
        # c[k]=Σ s[n]r[n-k]：源在录音中延迟 τ 时峰值在 k=-τ（见验证），取反得到正滞后 ms
        return -int(np.argmax(pos)), float(pos.max() / (np.linalg.norm(s) * np.linalg.norm(r) + 1e-12))
    return (ml - int(np.argmax(neg))), float(neg.max() / (np.linalg.norm(s) * np.linalg.norm(r) + 1e-12))


def vc_loss_quant(src_path, rec_path):
    """源区间映射后的缺失定量。返回 dict。"""
    s, _ = load(src_path)
    r, _ = load(rec_path)
    sv = src_voice_frames(s)
    if sv.sum() < 5:
        return {"error": "src_voice_too_short"}
    lag_ms, corr = best_lag_frames(s, r)
    # lag_ms>0 = 源内容在录音中滞后（播放延迟）；源帧 i(20ms) → 录音帧 j = i + lag_ms/20
    n_src = len(sv)
    n_rec = len(r) // FL
    stats = []
    zero_frames = 0
    low_frames = 0
    present_frames = 0
    gain_ratios = []
    zero_runs = []
    cur = 0
    # 录音帧级零检测
    fr_r = r[:n_rec * FL].reshape(n_rec, FL)
    rec_zero = (np.max(np.abs(fr_r), axis=1) == 0)
    rec_rms = np.sqrt(np.mean(fr_r * fr_r, axis=1))
    src_rms_full = np.sqrt(np.mean((s[:n_src * FL].reshape(n_src, FL)) ** 2, axis=1))
    j0 = lag_ms  # ms
    for i in range(n_src):
        if not sv[i]:
            continue
        j = int(i + round(lag_ms / 20.0))
        if j < 0 or j >= n_rec:
            continue
        if rec_zero[j]:
            zero_frames += 1
            cur += 1
        else:
            if cur:
                zero_runs.append(cur)
                cur = 0
            if rec_rms[j] > 1e-9:
                ratio = rec_rms[j] / (src_rms_full[i] + 1e-9)
                gain_ratios.append(ratio)
                # 低电平：补偿增益后低于源 20dB 视为不可恢复低电平
                if ratio < 0.1:
                    low_frames += 1
                else:
                    present_frames += 1
    if cur:
        zero_runs.append(cur)
    total = zero_frames + low_frames + present_frames
    gr = np.array(gain_ratios)
    return {
        "src_voice_frames": int(sv.sum()),
        "mapped_frames": total,
        "zero_frame_pct": round(zero_frames / max(1, total) * 100, 1),
        "low_level_pct": round(low_frames / max(1, total) * 100, 1),
        "present_pct": round(present_frames / max(1, total) * 100, 1),
        "zero_runs_n": len(zero_runs),
        "zero_longest_ms": int(max(zero_runs) * 20) if zero_runs else 0,
        "median_gain_ratio": round(float(np.median(gr)), 4) if len(gr) else None,
        "lag_ms": lag_ms,
        "wave_corr": round(corr, 3),
    }


def classify(q):
    if "error" in q:
        return "C"
    z = q["zero_frame_pct"]
    l = q["low_level_pct"]
    if z >= 30:
        return "B"
    if l >= 50 and z < 30:
        return "A"
    if z < 10 and l < 50:
        return "OK"
    return "D"


def main():
    os.makedirs(FIGS, exist_ok=True)
    ck = json.load(open(CKPT, encoding="utf-8"))
    D = ck.get("data", {})

    # ---------- 1. AGC 六方案（复用 m1+m2 verified 录音） ----------
    agc_rows = []
    for step in ("s4_matrix1", "s5_matrix2"):
        for r in D.get(step, {}).get("rows", []):
            if not r.get("file"):
                continue
            p = os.path.join(RES, r["file"])
            if not os.path.exists(p):
                continue
            with wave.open(p, "rb") as w:
                raw = w.readframes(w.getnframes())
            x = np.frombuffer(raw, dtype="<i2")
            cmp_res = agc_offline.run_comparison(x)
            agc_rows.append({"file": r["file"], "source": r["source"],
                             "clip": r.get("clip") or r.get("item"), "level": r.get("level", "normal"),
                             "agc": cmp_res})
    agg = {}
    for r in agc_rows:
        for m, v in r["agc"].items():
            agg.setdefault(m, []).append(v)
    agc_summary = {}
    for m, lst in agg.items():
        def med(k):
            vs = [x.get(k) for x in lst if x.get(k) is not None]
            return round(float(np.median(vs)), 3) if vs else None
        agc_summary[m] = {
            "n": len(lst),
            "voice_rms_db_med": med("voice_rms_db"),
            "clip_pct_max": max((x.get("clip_pct") or 0 for x in lst), default=None),
            "clip_longest_max": max((x.get("clip_longest_samples") or 0 for x in lst), default=None),
            "flat_top_longest_max": max((x.get("flat_top_longest_samples") or 0 for x in lst), default=None),
            "gain_step_gt3db_med": med("gain_step_gt3db_pct"),
            "pre_overload_pct_med": med("pre_overload_pct"),
            "engage_pct_med": med("engage_pct"),
            "peak_compress_db_med": med("peak_compress_db"),
            "proc_ms_per_min_med": med("proc_ms_per_min"),
        }
    if agc_summary:
        ms = list(agc_summary)
        fig, ax = plt.subplots(1, 3, figsize=(15, 4))
        ax[0].bar(ms, [agc_summary[m]["voice_rms_db_med"] or 0 for m in ms]); ax[0].set_title("voice RMS dB")
        ax[1].bar(ms, [agc_summary[m]["clip_pct_max"] or 0 for m in ms]); ax[1].set_title("max clip %")
        ax[2].bar(ms, [(agc_summary[m]["flat_top_longest_max"] or 0) for m in ms]); ax[2].set_title("flat-top longest (samples)")
        for a in ax:
            a.tick_params(axis="x", rotation=30)
        plt.tight_layout(); plt.savefig(os.path.join(FIGS, "agc6.png"), dpi=90); plt.close()

    # ---------- 2. VC 缺失定量（m1 全部行：含未通过，防选择偏差） ----------
    loss = {}
    pass_stat = {}
    for step in ("s4_matrix1", "s5_matrix2"):
        for r in D.get(step, {}).get("rows", []):
            src = r["source"]
            st = pass_stat.setdefault(src, {"total": 0, "verified": 0, "failed": 0})
            st["total"] += 1
            if r.get("verified"):
                st["verified"] += 1
            else:
                st["failed"] += 1
                continue
            clip = r.get("clip") or r.get("item")
            srcp = os.path.join(MATERIAL, clip)
            recp = os.path.join(RES, r["file"])
            if not (os.path.exists(srcp) and os.path.exists(recp)):
                continue
            q = vc_loss_quant(srcp, recp)
            q["class"] = classify(q)
            q["clip"] = clip
            q["level"] = r.get("level", "normal")
            loss.setdefault(src, []).append(q)
    loss_summary = {}
    for src, lst in loss.items():
        zs = [x.get("zero_frame_pct", 100) for x in lst if "error" not in x]
        ls = [x.get("low_level_pct", 0) for x in lst if "error" not in x]
        ps = [x.get("present_pct", 0) for x in lst if "error" not in x]
        cls = {}
        for x in lst:
            cls[x.get("class", "?")] = cls.get(x.get("class", "?"), 0) + 1
        loss_summary[src] = {
            "n": len(lst),
            "zero_frame_pct_med": round(float(np.median(zs)), 1) if zs else None,
            "low_level_pct_med": round(float(np.median(ls)), 1) if ls else None,
            "present_pct_med": round(float(np.median(ps)), 1) if ps else None,
            "zero_longest_ms_max": max((x.get("zero_longest_ms", 0) for x in lst), default=None),
            "class_counts": cls,
        }

    out = {"agc_summary": agc_summary, "vc_loss": loss_summary, "vc_loss_detail": loss,
           "pass_stats": pass_stat}
    with open(os.path.join(OUT, "p930_reanalysis.json"), "w", encoding="utf-8") as f:
        json.dump(out, f, ensure_ascii=False, indent=1, default=str)
    print(json.dumps({"agc": agc_summary, "vc_loss": loss_summary, "pass": pass_stat},
                     ensure_ascii=False, indent=1)[:2600])
    print("saved", os.path.join(OUT, "p930_reanalysis.json"))


if __name__ == "__main__":
    main()
