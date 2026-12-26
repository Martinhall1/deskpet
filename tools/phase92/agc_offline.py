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
import os
import time

import numpy as np

SR = 16000
FL = 320  # 20ms


def frames(x):
    n = len(x) // FL
    return x[:n * FL].reshape(n, FL), n


def voice_mask(x, peak_thr=0.02, rms_db_thr=-50):
    fr, n = frames(x)
    rms = np.sqrt(np.mean(fr * fr, axis=1))
    pk = np.max(np.abs(fr), axis=1)
    return (pk > peak_thr) & (20 * np.log10(rms + 1e-12) > rms_db_thr)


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


def agc_smooth(x, agc_max=24.0, agc_target=7000.0, max_step_ratio=0.20):
    """D：目标同 B，但每帧增益向目标收敛时限幅（≤20%/帧 ≈ 7dB/s），抑制突变。"""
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
            out[i] = np.clip((f * g).astype(np.int64), -32768, 32767)
        else:
            out[i] = f
        gains[i] = agc_gain
    return out.reshape(-1), gains


def agc_smooth_limited(x, agc_max=24.0, agc_target=7000.0, max_step_ratio=0.20, ceiling=31000.0):
    """E：D + 软峰值限制（分段线性压限到 ceiling，避免硬削波）。"""
    y, gains = agc_smooth(x, agc_max, agc_target, max_step_ratio)
    a = np.abs(y)
    over = a > ceiling
    if over.any():
        scale = np.ones_like(y)
        scale[over] = ceiling / a[over]
        # 平滑过渡：over 附近按比例
        y = y * scale
    return y, gains


def eval_agc(x_raw, y, gains):
    """输入 x_raw/y 均为 float(-32768..32767)。返回指标 dict。"""
    vm = voice_mask(x_raw)
    fr_r, _ = frames(x_raw)
    fr_y, n = frames(y)
    rms_y = np.sqrt(np.mean(fr_y * fr_y, axis=1))
    rms_r = np.sqrt(np.mean(fr_r * fr_r, axis=1))
    clip = (np.abs(y) >= 32700)
    clip_pct = float(clip.mean()) * 100
    # 连续削波（采样点游程）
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
    }
    if gains is not None and len(gains) > 1:
        d = 20 * np.log10(gains[1:] / gains[:-1] + 1e-12)
        out["gain_step_gt3db_pct"] = round(float((np.abs(d) > 3).mean()) * 100, 1)
        out["gain_step_gt6db_pct"] = round(float((np.abs(d) > 6).mean()) * 100, 1)
        out["gain_final"] = round(float(gains[-1]), 2)
    # 句首句尾保留：首个/末个语音帧与处理后的能量比（>0.9 视为保留）
    idx = np.where(vm)[0]
    if len(idx) >= 2:
        i0, i1 = idx[0], idx[-1]
        keep0 = float(rms_y[i0] / (rms_r[i0] + 1e-9))
        keep1 = float(rms_y[i1] / (rms_r[i1] + 1e-9))
        out["edge_keep_ratio"] = [round(keep0, 2), round(keep1, 2)]
    return out


def run_comparison(x_raw_i16, methods=None):
    x = x_raw_i16.astype(np.float64)
    methods = methods or {
        "A_none": lambda x: (x, None),
        "B_engine": agc_engine,
        "C_fixed8x": agc_fixed,
        "D_smooth": agc_smooth,
        "E_smooth_limited": agc_smooth_limited,
    }
    out = {}
    for name, fn in methods.items():
        t0 = time.time()
        y, gains = fn(x)
        dt = (time.time() - t0) * 1000
        m = eval_agc(x, y, gains)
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
