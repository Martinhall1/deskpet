# -*- coding: utf-8 -*-
"""Phase 9.2.1 软件AGC离线对照。

B 方案逐行复现 AudioEngine.kt（504-517行 + applyGain 615-624行）：
- 20ms 帧(320样本)；rawPeak=帧内绝对值峰值
- upRawFloor 初始 max(rawPeak,8)；speechLike = rawPeak > max(40, floor*2.2) && rawPeak <= 6000
- want = speechLike ? clamp(agcTarget/rawPeak, 1, agcMax) : 1
- floor 更新（!speechLike 时）：rawPeak<floor → 0.9f+0.1p；否则 0.995f+0.005p；下限 8
- agcGain += (want-agcGain)*0.25（初值 1.0）；agcGain>1.05 时应用
- 应用：v = trunc(s*gain) 后 clamp(-32768,32767)（与 Kotlin (s*gain).toInt().coerceIn 一致）
- profile natural: agcMax=24, agcTarget=7000；播放冻结 offline 不适用（playingNow=False）

方案：A 无增益 / B 正式AGC复现 / C 固定增益 / D 平滑AGC(变化率限幅) / E 平滑AGC+峰值限制
"""
import json
import math
import os
import time

import numpy as np

SR = 16000
FL = 320  # 20ms


def frames(x):
    n = len(x) // FL
    return x[:n * FL].reshape(n, FL), n


def voice_mask(x, peak_thr=0.02, rms_db_thr=-50):
    """输入为 PCM16 幅度 float64（±32767）。
    量纲修正：峰值阈值换算到 PCM16 域；dB 以 32768 为满量程。"""
    fr, n = frames(x)
    rms = np.sqrt(np.mean(fr * fr, axis=1))
    pk = np.max(np.abs(fr), axis=1)
    pk_thr_pcm = peak_thr * 32768.0
    rms_thr_pcm = 10 ** (rms_db_thr / 20) * 32768.0
    return (pk > pk_thr_pcm) & (rms > rms_thr_pcm)


def agc_engine(x, agc_max=24.0, agc_target=7000.0):
    """AudioEngine 正式 AGC 逐行复现（输入输出均为 int16 域 float）。"""
    fr, n = frames(x.astype(np.float64))
    out = np.empty_like(fr)
    gains = np.zeros(n)
    up_raw_floor = 0.0
    agc_gain = 1.0
    for i in range(n):
        f = fr[i]
        raw_peak = float(np.max(np.abs(f)))
        if up_raw_floor <= 0.0:
            up_raw_floor = max(raw_peak, 8.0)
        speech_like = raw_peak > max(40.0, up_raw_floor * 2.2) and raw_peak <= 6000.0
        if speech_like:
            want = min(agc_max, max(1.0, agc_target / raw_peak))
        else:
            want = 1.0
        if not speech_like:
            if raw_peak < up_raw_floor:
                up_raw_floor = up_raw_floor * 0.9 + raw_peak * 0.1
            else:
                up_raw_floor = up_raw_floor * 0.995 + raw_peak * 0.005
            if up_raw_floor < 8.0:
                up_raw_floor = 8.0
        agc_gain += (want - agc_gain) * 0.25
        g = agc_gain
        if g > 1.05:
            v = (f * g).astype(np.int64)  # trunc 向零取整（正数 floor）
            v = np.clip(v, -32768, 32767)
            out[i] = v
        else:
            out[i] = f
        gains[i] = agc_gain
    return out.reshape(-1), gains


def agc_fixed(x, g=8.0):
    y = x.astype(np.float64) * g
    return np.clip(y, -32768, 32767), None


def agc_smooth(x, agc_max=24.0, agc_target=7000.0, max_step_ratio=0.20, to_int=False):
    """D：目标同 B，但每帧增益向目标收敛时限幅（≤20%/帧 ≈ 7dB/s），抑制突变。
    to_int=False 返回 float（供后续软限幅在 PCM16 量化前处理）。"""
    fr, n = frames(x.astype(np.float64))
    out = np.empty_like(fr)
    gains = np.zeros(n)
    agc_gain = 1.0
    for i in range(n):
        f = fr[i]
        raw_peak = float(np.max(np.abs(f)))
        speech_like = raw_peak > 40.0
        want = min(agc_max, max(1.0, agc_target / max(raw_peak, 1.0))) if speech_like else 1.0
        delta = want - agc_gain
        max_step = agc_gain * max_step_ratio
        agc_gain += np.clip(delta, -max_step, max_step)
        g = agc_gain
        if g > 1.05:
            y = f * g
            out[i] = np.clip(y, -32768, 32767).astype(np.int64) if to_int else y
        else:
            out[i] = f
        gains[i] = agc_gain
    return out.reshape(-1), gains


def soft_limiter(x, thr=30000.0, knee=4000.0, ratio=20.0, sr=16000,
                 attack_ms=5.0, release_ms=200.0):
    """真软拐点峰值限制（PCM16 float 域，量化与硬截断之前执行）。
    返回 (y, stats)：stats 含 预计过载比例/介入比例/峰值压缩量。"""
    x = x.astype(np.float64)
    a_a = math.exp(-1.0 / (attack_ms * sr / 1000.0))
    a_r = math.exp(-1.0 / (release_ms * sr / 1000.0))
    g_s = 1.0
    y = np.empty_like(x)
    engaged = 0
    for i in range(len(x)):
        l = abs(x[i])
        if l < thr - knee / 2:
            g = 1.0
        elif l < thr + knee / 2:
            # 软拐点：二次插值到 (thr + (knee/2)/ratio)/(thr+knee/2)
            t = (l - (thr - knee / 2)) / knee
            g_end = (thr + (knee / 2) / ratio) / (thr + knee / 2)
            g = 1.0 + (g_end - 1.0) * t * t
        else:
            g = (thr + (l - thr) / ratio) / l
        if g < g_s:
            g_s = a_a * g_s + (1 - a_a) * g
        else:
            g_s = a_r * g_s + (1 - a_r) * g
        if g_s < 0.999:
            engaged += 1
        y[i] = x[i] * g_s
    peak_in = float(np.max(np.abs(x))) if len(x) else 0.0
    peak_out = float(np.max(np.abs(y))) if len(y) else 0.0
    stats = {
        "pre_overload_pct": round(float((np.abs(x) > 32767).mean()) * 100, 4),
        "engage_pct": round(engaged / max(1, len(x)) * 100, 3),
        "peak_in": round(peak_in, 0),
        "peak_out": round(peak_out, 0),
        "peak_compress_db": round(20 * math.log10((peak_in + 1e-9) / (peak_out + 1e-9)), 2),
    }
    return y, stats


def agc_smooth_limited(x, agc_max=24.0, agc_target=7000.0, max_step_ratio=0.20):
    """E：平滑AGC（float）→ 软拐点限幅 → 一次性量化。"""
    y, gains = agc_smooth(x, agc_max, agc_target, max_step_ratio, to_int=False)
    y2, lst = soft_limiter(y)
    return y2, gains, lst


def agc_engine_soft(x, agc_max=24.0, agc_target=7000.0, **kw):
    """F：正式 AudioEngine AGC 增益调度（复现 504-513 行）+ 软拐点限幅。
    增益调度与 B 完全一致（含逐帧 int 量化误差可忽略），限幅在量化前执行。"""
    fr, n = frames(x.astype(np.float64))
    gains = np.zeros(n)
    up_raw_floor = 0.0
    agc_gain = 1.0
    y = np.empty_like(fr)
    for i in range(n):
        f = fr[i]
        raw_peak = float(np.max(np.abs(f)))
        if up_raw_floor <= 0.0:
            up_raw_floor = max(raw_peak, 8.0)
        speech_like = raw_peak > max(40.0, up_raw_floor * 2.2) and raw_peak <= 6000.0
        want = min(agc_max, max(1.0, agc_target / raw_peak)) if speech_like else 1.0
        if not speech_like:
            if raw_peak < up_raw_floor:
                up_raw_floor = up_raw_floor * 0.9 + raw_peak * 0.1
            else:
                up_raw_floor = up_raw_floor * 0.995 + raw_peak * 0.005
            if up_raw_floor < 8.0:
                up_raw_floor = 8.0
        agc_gain += (want - agc_gain) * 0.25
        gains[i] = agc_gain
        y[i] = f * agc_gain if agc_gain > 1.05 else f
    y2, lst = soft_limiter(y.reshape(-1))
    return y2, gains, lst


def _flat_top_runs(y_i16):
    """连续平顶长度（相邻样本同值且处于极端 ±32767 附近）的最长游程。"""
    longest = 0
    run = 1
    prev = y_i16[0] if len(y_i16) else 0
    for v in y_i16[1:]:
        if v == prev and abs(v) >= 32000:
            run += 1
            longest = max(longest, run)
        else:
            run = 1
        prev = v
    return int(longest)


def eval_agc(x_raw, y, gains, limiter_stats=None):
    """输入 x_raw PCM16 float；y 可为 float（量化前）或已 int16 域。
    统一量化一次后评估；返回指标 dict。"""
    vm = voice_mask(x_raw)
    fr_r, _ = frames(x_raw)
    y_i16 = np.clip(np.round(y), -32768, 32767).astype(np.int64) if y.dtype != np.int64 else y
    fr_y, n = frames(y_i16.astype(np.float64))
    rms_y = np.sqrt(np.mean(fr_y * fr_y, axis=1))
    rms_r = np.sqrt(np.mean(fr_r * fr_r, axis=1))
    clip = (np.abs(y_i16) >= 32700)
    clip_pct = float(clip.mean()) * 100
    longest = 0
    run = 0
    for c in clip:
        run = run + 1 if c else 0
        longest = max(longest, run)
    out = {
        "voice_rms_db": round(float(20 * np.log10(np.sqrt(np.mean(fr_y[vm] ** 2)) / 32768 + 1e-12)), 1) if vm.any() else None,
        "noise_amplify_db": round(float(20 * np.log10((np.sqrt(np.mean(fr_y[~vm] ** 2)) + 1e-9) / (np.sqrt(np.mean(fr_r[~vm] ** 2)) + 1e-9))), 2) if (~vm).any() else None,
        "clip_pct": round(clip_pct, 4),
        "clip_longest_samples": int(longest),
        "flat_top_longest_samples": _flat_top_runs(y_i16),
        "peak_final": int(np.max(np.abs(y_i16))),
    }
    if limiter_stats:
        out.update(limiter_stats)
    if isinstance(gains, np.ndarray) and len(gains) > 1:
        d = 20 * np.log10(gains[1:] / gains[:-1] + 1e-12)
        out["gain_step_gt3db_pct"] = round(float((np.abs(d) > 3).mean()) * 100, 1)
        out["gain_step_gt6db_pct"] = round(float((np.abs(d) > 6).mean()) * 100, 1)
        out["gain_final"] = round(float(gains[-1]), 2)
    # 句首句尾保留
    idx = np.where(vm)[0]
    if len(idx) >= 2:
        i0, i1 = idx[0], idx[-1]
        out["edge_keep_ratio"] = [round(float(rms_y[i0] / (rms_r[i0] + 1e-9)), 2),
                                  round(float(rms_y[i1] / (rms_r[i1] + 1e-9)), 2)]
    return out


def run_comparison(x_raw_i16, methods=None):
    x = x_raw_i16.astype(np.float64)
    methods = methods or {
        "A_none": lambda x: (x, None, None),
        "B_engine": lambda x: agc_engine(x) + (None,),
        "C_fixed8x": lambda x: agc_fixed(x) + (None,),
        "D_smooth": lambda x: agc_smooth(x, to_int=False) + (None,),
        "E_smooth_softlimit": lambda x: agc_smooth_limited(x),
        "F_engine_softlimit": lambda x: agc_engine_soft(x),
    }
    out = {}
    for name, fn in methods.items():
        t0 = time.time()
        y, gains, lst = fn(x)
        dt = (time.time() - t0) * 1000
        if name == "A_none":
            m = eval_agc(x, x, None, None)
        else:
            m = eval_agc(x, y, gains, lst)
        m["proc_ms_per_min"] = round(dt / (len(x) / SR / 60), 1)
        out[name] = m
    return out


if __name__ == "__main__":
    import sys
    import wave
    path = sys.argv[1]
    with wave.open(path, "rb") as w:
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2")
    print(json.dumps(run_comparison(x), ensure_ascii=False, indent=1))
