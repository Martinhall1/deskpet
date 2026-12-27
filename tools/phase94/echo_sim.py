# -*- coding: utf-8 -*-
"""Phase 9.4 回声算法离线仿真（参数筛选，零播放零费用）。

方法：真实 MIC 录音（用户语音）+ 合成房间回声（指数衰减脉冲响应，延迟/增益可调）
混合出双讲场景；按 20ms 帧逐帧运行 AudioEngine 打断逻辑的 Python 移植
（旧基线版 vs 9.4 播放参考版），回答：
  - 纯回声段误打断次数
  - 用户开口 → 打断的检测延迟分布
  - 不同参数（echo_margin / transfer 初值 / 门限公式）的表现

用法：python tools/phase94/echo_sim.py
输出：tools/output/p94/echo_sim.json
"""
import json
import math
import os
import wave

import numpy as np

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(TOOLS, "output", "p94")
SR = 16000
FL = 320  # 20ms
P921 = os.path.join(TOOLS, "output", "p921")
P942 = os.path.join(TOOLS, "output", "p942", "clips")
MATERIAL = os.path.join(os.environ["TEMP"], "p9-diag", "p92-material")


def load(p):
    with wave.open(p, "rb") as w:
        return np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype(np.float64)


def room_echo(x, delay_ms=140, rt60_ms=250, rms_ratio=0.12):
    """指数衰减房间脉冲响应（单抽头延迟 + 衰减尾巴），输出 RMS = 输入 RMS × rms_ratio。"""
    d = int(SR * delay_ms / 1000)
    tail = int(SR * rt60_ms / 1000)
    h = np.zeros(d + tail)
    h[d] = 1.0
    for i in range(1, tail):
        h[d + i] = 10 ** (-3.0 * i / tail) * (0.4 + 0.6 * np.random.random())
    y = np.convolve(x, h)[:len(x) + d + tail]
    src_rms = np.sqrt(np.mean(x * x)) + 1e-9
    out_rms = np.sqrt(np.mean(y * y)) + 1e-9
    return y * (rms_ratio * src_rms / out_rms)


def frame_peaks(x):
    n = len(x) // FL
    fr = np.abs(x[:n * FL].reshape(n, FL)).max(axis=1)
    return fr


class Sim:
    """AudioEngine 打断逻辑移植。variant: 'old' | 'ref'。"""

    def __init__(self, variant="ref", barge_threshold=0.02, confirm_ms=100,
                 echo_margin=1.7, cooldown_ms=900, transfer_init=0.2,
                 delay_ms=140, settled_ms=250):
        self.variant = variant
        self.threshold_peak = max(int(barge_threshold * 32767), 350)
        self.confirm_frames = confirm_ms // 20
        self.echo_margin = echo_margin
        self.cooldown_frames = cooldown_ms // 20
        self.transfer = transfer_init
        self.delay_frames = delay_ms // 20
        self.settled_frames = settled_ms // 20
        self.reset()

    def reset(self):
        self.baseline = 0
        self.seeded = False
        self.run = 0
        self.run_peak = 0
        self.cool = 0
        self.barges = []       # (frame_idx, peak, baseline, est)
        self.playing = False
        self.play_frames = 0

    def feed(self, raw_peak, ref_win_peak, playing):
        """每帧喂入麦克风峰值与播放参考峰值（已含延迟窗口平滑）。"""
        idx = self.play_frames
        self.play_frames += 1
        if not playing:
            self.seeded = False
            self.run = 0
            return
        if not self.seeded:
            self.baseline = max(int(raw_peak), 60)
            self.seeded = True
            self.play_start = idx
        settled = idx - getattr(self, "play_start", 0) > self.settled_frames
        if self.cool > 0:
            self.cool -= 1
        if self.variant == "ref":
            est = ref_win_peak * self.transfer
            # 与 AudioEngine 一致：回声一致性慢速学习（0.03..1.2 区间）
            if ref_win_peak > 300 and raw_peak > 40:
                inst = raw_peak / ref_win_peak
                if 0.03 <= inst <= 1.2:
                    self.transfer += (inst - self.transfer) * 0.02
        else:
            est = 0
        if settled and self.cool == 0:
            gate = max(int(self.baseline * self.echo_margin), self.baseline + 300,
                       int(est * 1.8) if self.variant == "ref" else 0,
                       self.threshold_peak)
            if raw_peak > gate:
                self.run += 1
                self.run_peak = max(self.run_peak, raw_peak)
            else:
                self.run = 0
                self.run_peak = 0
                if self.variant == "ref":
                    if raw_peak <= max(est * 2, self.threshold_peak / 2):
                        self.baseline = int(self.baseline * 0.85 + raw_peak * 0.15)
                    elif raw_peak <= self.threshold_peak * 2:
                        self.baseline = int(self.baseline * 0.98 + raw_peak * 0.02)
                else:
                    self.baseline = int(self.baseline * 0.85 + raw_peak * 0.15)
            if self.run >= self.confirm_frames:
                self.barges.append((idx, self.run_peak, self.baseline, est))
                self.cool = self.cooldown_frames
                self.run = 0
                self.run_peak = 0
        else:
            self.baseline = int(self.baseline * 0.8 + raw_peak * 0.2)
            self.run = 0


def build_scene(user_path, bg_path, echo_gain, echo_delay_ms, user_start_s, user_gain=1.0,
                pad_s=2.0, tail_s=2.0, seed=7):
    """场景合成：播放=背景片段（经回声路径，麦克风只收到其回声），用户在 user_start_s 处插入。
    user_path=None 表示纯回声场景（无用户）。"""
    rng = np.random.RandomState(seed)
    bg = load(bg_path)
    pad, tail = int(pad_s * SR), int(tail_s * SR)
    n = pad + len(bg) + tail
    echo = room_echo(bg, echo_delay_ms, 250, echo_gain)
    mix = np.zeros(n)
    mix[pad:pad + len(echo)] += echo[:min(len(echo), n - pad)]
    u0 = pad + int(user_start_s * SR)
    if user_path is not None:
        user = load(user_path) * user_gain
        if u0 + len(user) > n:
            user = user[:max(0, n - u0)]
        mix[u0:u0 + len(user)] += user
    else:
        u0 = n  # 无用户：起点置于末尾之后
    noise = rng.randn(n) * 6
    mix += noise
    ref = np.zeros(n)
    ref[pad:pad + len(bg)] += bg
    truth = {"user_onset_frame": u0 // FL, "play_start_frame": pad // FL,
             "play_end_frame": (pad + len(bg)) // FL}
    return mix, ref, truth


def run_scene(mix, ref, truth, variant, params):
    mic_pk = frame_peaks(mix)
    ref_pk = frame_peaks(ref)
    # 参考包络延迟窗口平滑（与 AudioEngine 一致：±2 帧）
    ref_smooth = np.zeros(len(ref_pk))
    for i in range(len(ref_pk)):
        ref_smooth[i] = ref_pk[max(0, i - 2):i + 3].max()
    sim = Sim(variant=variant, **params)
    for i in range(len(mic_pk)):
        playing = truth["play_start_frame"] <= i <= truth["play_end_frame"] + 10
        sim.feed(int(mic_pk[i]), int(ref_smooth[i]), playing)
    return sim.barges, truth


def main():
    np.random.seed(7)
    os.makedirs(OUT, exist_ok=True)
    users = [os.path.join(MATERIAL, "mat_question_s476t8.wav"),
             os.path.join(MATERIAL, "mat_clear_short_s463t9.wav"),
             os.path.join(MATERIAL, "mat_name_call_s476t10.wav")]
    bgs = sorted(os.path.join(P942, f) for f in os.listdir(P942) if f.endswith(".wav"))[:6]
    grid = [
        {"label": "old_default", "variant": "old",
         "params": {"barge_threshold": 0.02, "confirm_ms": 100, "echo_margin": 1.7}},
        {"label": "ref_default", "variant": "ref",
         "params": {"barge_threshold": 0.02, "confirm_ms": 100, "echo_margin": 1.7,
                    "transfer_init": 0.2, "delay_ms": 140}},
        {"label": "ref_margin1.4", "variant": "ref",
         "params": {"barge_threshold": 0.02, "confirm_ms": 100, "echo_margin": 1.4,
                    "transfer_init": 0.2, "delay_ms": 140}},
        {"label": "ref_t0.3", "variant": "ref",
         "params": {"barge_threshold": 0.02, "confirm_ms": 100, "echo_margin": 1.7,
                    "transfer_init": 0.3, "delay_ms": 140}},
    ]
    report = {g["label"]: {"false_barge_echo_only": 0, "echo_scenes": 0, "barge_n": 0, "success": 0,
                           "latencies": [], "invalid": 0} for g in grid}
    scenes = []
    # 纯回声场景（误打断）：多种回声强度（RMS 比值）
    for bg in bgs[:3]:
        for eg in (0.08, 0.15, 0.3):
            scenes.append((None, bg, eg, 1.5, 1.0, "echo_only"))
    # 双讲场景（打断延迟）：用户在播放开始后 1.5s/3s 插入；正常与轻声
    for bg in bgs:
        for u in users:
            for us, ug in ((1.5, 1.0), (3.0, 1.0), (2.0, 0.35)):
                scenes.append((u, bg, 0.15, us, ug, "barge"))
    for (u, bg, eg, us, ug, kind) in scenes:
        mix, ref, truth = build_scene(u, bg, eg, 140, us, ug if kind == "barge" else 1.0)
        for g in grid:
            barges, truth = run_scene(mix, ref, truth, g["variant"], g["params"])
            r = report[g["label"]]
            if kind == "echo_only":
                r["false_barge_echo_only"] += len(barges)
                r["echo_scenes"] += 1
            else:
                # 首个打断须落在真实重叠窗内（用户开口后、播放结束前）
                onset = truth["user_onset_frame"]
                pend = truth["play_end_frame"]
                valid = [b for b in barges if onset - 5 <= b[0] <= pend]
                if onset > pend:
                    r["invalid"] += 1
                    continue
                r["barge_n"] += 1
                if valid:
                    r["success"] += 1
                    r["latencies"].append((valid[0][0] - onset) * 20)
    out = {}
    for label, r in report.items():
        lat = sorted(r["latencies"])
        p90 = lat[min(len(lat) - 1, int(len(lat) * 0.9))] if lat else None
        out[label] = {
            "纯回声误打断": f"{r['false_barge_echo_only']}/{r['echo_scenes']}",
            "双讲场景": r["barge_n"], "打断成功": r["success"],
            "无效(无重叠)": r["invalid"],
            "检测延迟P50_ms": lat[len(lat) // 2] if lat else None,
            "检测延迟P90_ms": p90,
        }
    with open(os.path.join(OUT, "echo_sim.json"), "w", encoding="utf-8") as f:
        json.dump({"grid": list(report.keys()), "result": out}, f, ensure_ascii=False, indent=1)
    print(json.dumps(out, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
