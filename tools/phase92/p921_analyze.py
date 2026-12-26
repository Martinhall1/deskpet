# -*- coding: utf-8 -*-
"""Phase 9.2.1 离线分析与报告生成。

读取 p921_checkpoint.json + tools/output/p921/*.wav，产出：
- p921_analysis.json（全部对比表）
- figs: explore_curve / source_waveforms / source_bar / agc_bar / level_waveforms
不做 ASR 评测，不输出 CER/WER（无人工标准答案）。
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
OUT = os.path.join(TOOLS, "output")
RES = os.path.join(OUT, "p921")
FIGS = os.path.join(RES, "figs")
CKPT = os.path.join(OUT, "p921_checkpoint.json")
SR = 16000


def load_wav(p):
    with wave.open(p, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    return np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0, sr


def envelope_db(x, fl=320):
    n = len(x) // fl
    fr = x[:n * fl].reshape(n, fl)
    rms = np.sqrt(np.mean(fr * fr, axis=1))
    return 20 * np.log10(rms + 1e-12)


def main():
    os.makedirs(FIGS, exist_ok=True)
    ck = json.load(open(CKPT, encoding="utf-8"))
    D = ck.get("data", {})
    analysis = {}

    # ---- 1. 音量响应曲线 ----
    exp = D.get("s1_explore", {}).get("results", {})
    curve = {}
    fig, ax = plt.subplots(1, 2, figsize=(13, 4.5))
    for hw, pack in exp.items():
        rows = [r for r in pack.get("rows", []) if r.get("audio")]
        curve[hw] = [{"vol": r["vol_actual"], "voice_rms_db": r["audio"].get("voice_rms_db"),
                      "peak": r["audio"].get("peak"), "xcorr": r.get("xcorr"), "verified": r.get("verified")} for r in rows]
        xs = [r["vol_actual"] for r in rows]
        ys = [r["audio"].get("voice_rms_db") for r in rows]
        ax[0].plot(xs, ys, "o-", label=hw)
        ax[1].plot(xs, [r["audio"].get("zero_pct") for r in rows], "s--", label=hw)
    ax[0].set_title("volume -> recorded voice RMS (dB)")
    ax[0].set_xlabel("speaker volume"); ax[0].legend(); ax[0].grid(alpha=0.3)
    ax[1].set_title("volume -> digital silence %"); ax[1].set_xlabel("speaker volume")
    ax[1].legend(); ax[1].grid(alpha=0.3)
    plt.tight_layout(); plt.savefig(os.path.join(FIGS, "explore_curve.png"), dpi=90); plt.close()
    analysis["volume_curve"] = curve

    # ---- 2. 选源 ----
    analysis["select"] = D.get("s2_select", {})

    # ---- 3. 定标 ----
    cal = D.get("s3_calibrate", {})
    analysis["calibrate"] = {"src_stats": cal.get("src_stats"), "variants": cal.get("variants"),
                             "levels": cal.get("levels"), "frozen_vol": cal.get("frozen_vol")}

    # ---- 4/5. 矩阵汇总 ----
    def agg(rows):
        by = {}
        for r in rows:
            if not r.get("verified") or not r.get("audio"):
                continue
            a = r["audio"]
            by.setdefault(r["source"], []).append(a)
        out = {}
        for s, lst in by.items():
            def med(k):
                v = [x.get(k) for x in lst if x.get(k) is not None]
                return round(float(np.median(v)), 2) if v else None
            out[s] = {
                "n": len(lst),
                "voice_rms_db_med": med("voice_rms_db"),
                "peak_med": med("peak"),
                "zero_pct_med": med("zero_pct"),
                "clip_pct_max": max((x.get("clip_pct") or 0 for x in lst), default=None),
                "floor_db_med": med("floor_db"),
                "voice_ms_med": med("voice_ms"),
            }
        return out

    m1 = D.get("s4_matrix1", {}).get("rows", [])
    m2 = D.get("s5_matrix2", {}).get("rows", [])
    analysis["matrix1"] = agg(m1)
    analysis["matrix2"] = agg(m2)
    analysis["matrix2_levels"] = {}
    for r in m2:
        if r.get("verified") and r.get("audio"):
            analysis["matrix2_levels"].setdefault(r["source"], {})[r["level"]] = {
                "voice_rms_db": r["audio"].get("voice_rms_db"), "peak": r["audio"].get("peak"),
                "zero_pct": r["audio"].get("zero_pct")}

    # 音源波形图（clear_short rep0）
    fig, ax = plt.subplots(4, 1, figsize=(14, 10))
    i = 0
    for r in m1:
        if r.get("rep") == 0 and "clear_short" in (r.get("clip") or "") and r.get("file"):
            p = os.path.join(RES, r["file"])
            if os.path.exists(p):
                x, _ = load_wav(p)
                t = np.arange(len(x)) / SR
                ax[i].plot(t, x, lw=0.3)
                ax[i].set_ylim(-0.25, 0.25)
                au = r["audio"]
                ax[i].set_title(f"{r['source']}  voice_rms={au.get('voice_rms_db')}dB  zero={au.get('zero_pct')}%  corr={r.get('xcorr') and round(r['xcorr'],2)}")
                i += 1
        if i >= 4:
            break
    plt.tight_layout(); plt.savefig(os.path.join(FIGS, "source_waveforms.png"), dpi=90); plt.close()

    # 音源对比柱状图
    srcs = list(analysis["matrix1"].keys())
    if srcs:
        fig, ax = plt.subplots(1, 3, figsize=(13, 4))
        keys = ("voice_rms_db_med", "zero_pct_med", "peak_med")
        for idx, (k, ttl) in enumerate(zip(keys, ("voice RMS dB (median)", "digital silence % (median)", "peak (median)"))):
            vals = [analysis["matrix1"][s][k] if analysis["matrix1"][s][k] is not None else 0 for s in srcs]
            ax[idx].bar(srcs, vals)
            ax[idx].set_title(ttl)
            ax[idx].tick_params(axis="x", rotation=20)
        plt.tight_layout(); plt.savefig(os.path.join(FIGS, "source_bar.png"), dpi=90); plt.close()

    # ---- 6. AGC 汇总 ----
    agc_rows = D.get("s6_agc", {}).get("rows", [])
    agc_agg = {}
    for r in agc_rows:
        for method, m in (r.get("agc") or {}).items():
            agc_agg.setdefault(method, []).append(m)
    agc_summary = {}
    for method, lst in agc_agg.items():
        def medm(k):
            v = [x.get(k) for x in lst if x.get(k) is not None]
            return round(float(np.median(v)), 2) if v else None
        agc_summary[method] = {
            "n": len(lst),
            "voice_rms_db_med": medm("voice_rms_db"),
            "noise_amplify_db_med": medm("noise_amplify_db"),
            "clip_pct_max": max((x.get("clip_pct") or 0 for x in lst), default=None),
            "clip_longest_max": max((x.get("clip_longest_samples") or 0 for x in lst), default=None),
            "gain_step_gt3db_med": medm("gain_step_gt3db_pct"),
            "proc_ms_per_min_med": medm("proc_ms_per_min"),
        }
    analysis["agc_summary"] = agc_summary
    if agc_summary:
        methods = list(agc_summary.keys())
        fig, ax = plt.subplots(1, 2, figsize=(11, 4))
        ax[0].bar(methods, [agc_summary[m]["voice_rms_db_med"] for m in methods])
        ax[0].set_title("AGC output voice RMS dB (median)")
        ax[1].bar(methods, [agc_summary[m]["clip_pct_max"] or 0 for m in methods])
        ax[1].set_title("AGC max clip %")
        for a in ax:
            a.tick_params(axis="x", rotation=30)
        plt.tight_layout(); plt.savefig(os.path.join(FIGS, "agc_bar.png"), dpi=90); plt.close()

    # ---- 7. 推荐逻辑 ----
    # 音源：voice_rms 最接近 -33dB（历史正常语音参考）、zero 低、floor 低
    rec_source = None
    if analysis["matrix1"]:
        def score(s):
            m = analysis["matrix1"][s]
            if m["voice_rms_db_med"] is None:
                return -999
            return -abs(m["voice_rms_db_med"] + 33) - 0.3 * (m["zero_pct_med"] or 0) - 0.1 * abs((m["floor_db_med"] or -85) + 85)
        rec_source = max(analysis["matrix1"], key=score)
    # AGC：voice_rms 接近 -20dBFS 舒适区、clip≈0、增益步进小
    rec_agc = None
    if agc_summary:
        def ascore(m):
            if m["voice_rms_db_med"] is None:
                return -999
            s = -abs(m["voice_rms_db_med"] + 20) - 50 * (m["clip_pct_max"] or 0) - 0.2 * (m["gain_step_gt3db_med"] or 0)
            return s
        rec_agc = max(agc_summary, key=lambda k: ascore(agc_summary[k]))
    analysis["recommend"] = {"source": rec_source, "agc": rec_agc,
                             "note": "音频指标推荐；识别率提升需云端ASR或真人验收验证"}

    with open(os.path.join(OUT, "p921_analysis.json"), "w", encoding="utf-8") as f:
        json.dump(analysis, f, ensure_ascii=False, indent=1)
    print(json.dumps({"select": analysis["select"].get("best_hw"),
                      "matrix1": analysis["matrix1"],
                      "agc": agc_summary,
                      "recommend": analysis["recommend"]}, ensure_ascii=False, indent=1)[:2000])
    print("figs ->", FIGS)


if __name__ == "__main__":
    main()
