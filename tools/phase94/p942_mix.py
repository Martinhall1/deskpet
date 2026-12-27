# -*- coding: utf-8 -*-
"""Phase 9.4 影视对白复杂声学环境：数字混音（离线，无播放）。

用户本人语音为目标信号，影视/自然语音片段为背景干扰，按 SNR +20/+10/+5/0 dB 混合。
注意避免削波（背景按目标 RMS 缩放后限幅检查）。

用法：python tools/phase94/p942_mix.py
输出：tools/output/p942/mixed/*.wav + mix_index.json
"""
import json
import os
import wave

import numpy as np

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(TOOLS, "output", "p942")
CLIPS = os.path.join(OUT, "clips")
MIXED = os.path.join(OUT, "mixed")
MATERIAL = os.path.join(os.environ["TEMP"], "p9-diag", "p92-material")
SR = 16000
TARGETS = ["mat_question_s476t8.wav", "mat_clear_short_s463t9.wav", "mat_name_call_s476t10.wav"]
SNRS = [20, 10, 5, 0]


def load(p):
    with wave.open(p, "rb") as w:
        return np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype(np.float64)


def save(p, x):
    with wave.open(p, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
        w.writeframes(np.clip(np.round(x), -32768, 32767).astype("<i2").tobytes())


def speech_rms(x):
    """有效语音 RMS：峰值 > -30dBFS 的 20ms 帧。"""
    fl = SR // 50
    n = len(x) // fl
    if n == 0:
        return float(np.sqrt(np.mean(x * x)) + 1e-9)
    fr = np.abs(x[:n * fl].reshape(n, fl)).max(axis=1)
    vm = fr > 1000
    if vm.any():
        return float(np.sqrt(np.mean(x[:n * fl].reshape(n, fl)[vm] ** 2)))
    return float(np.sqrt(np.mean(x * x)) + 1e-9)


def main():
    os.makedirs(MIXED, exist_ok=True)
    clips = sorted(f for f in os.listdir(CLIPS) if f.endswith(".wav"))
    # 调参集 6 段 + 验收集 3 段（不重复）
    dev_bg, eval_bg = clips[:6], clips[-3:]
    index = []
    for target in TARGETS:
        tx = load(os.path.join(MATERIAL, target))
        trms = speech_rms(tx)
        for split, bgs in (("dev", dev_bg), ("eval", eval_bg)):
            for bg in bgs:
                bx = load(os.path.join(CLIPS, bg))
                brms = speech_rms(bx)
                for snr in SNRS:
                    want_brms = trms / (10 ** (snr / 20))
                    g = want_brms / (brms + 1e-9)
                    # 背景裁剪/补齐到目标长度
                    if len(bx) < len(tx):
                        reps = int(np.ceil(len(tx) / len(bx)))
                        bx = np.tile(bx, reps)
                    bx = bx[:len(tx)]
                    y = tx + bx * g
                    peak = np.max(np.abs(y))
                    clipped = peak > 32767
                    # 混合后整体轻微缩放避免削波（只在该组合过载时）
                    if clipped:
                        y = y * (32767 / peak)
                    name = f"mix_{split}_{target[:-4]}__{bg[:-4]}__snr{snr}.wav"
                    save(os.path.join(MIXED, name), y)
                    index.append({"file": name, "split": split, "target": target, "bg": bg,
                                  "snr_db": snr, "pre_clip_peak": int(peak), "rescaled": bool(clipped)})
    with open(os.path.join(OUT, "mix_index.json"), "w", encoding="utf-8") as f:
        json.dump(index, f, ensure_ascii=False, indent=1)
    n_clip = sum(1 for i in index if i["rescaled"])
    print(f"混合样本 {len(index)}（调参 {sum(1 for i in index if i['split'] == 'dev')}，"
          f"验收 {sum(1 for i in index if i['split'] == 'eval')}），发生过载缩放的 {n_clip}")


if __name__ == "__main__":
    main()
