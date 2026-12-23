# -*- coding: utf-8 -*-
"""Phase 4.12 音频测试集构建（使用 bench/.venv 的 numpy）。

输入：artifacts/phase4_12/audio/tts/*.wav（设备端 TTS 合成，8k）与 sherpa test_wavs（真人录音）。
输出：
  audio/asr/        ASR 测试音频（TTS 句子 + 噪声/快语速/远场变体）+ asr_refs.json
  audio/turn/       说话结束判断测试音频（完整句/未完成句/犹豫/噪声）+ turn_meta.json
  audio/speaker/    声纹测试音频（多说话人 + 增益/噪声/低通回放变体）+ speaker_meta.json
  audio/emotion/    声学特征测试音频 + emotion_meta.json
"""
import json
import math
import os
import shutil
import wave

import numpy as np

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
A = os.path.join(ROOT, "artifacts", "phase4_12", "audio")
TTS = os.path.join(A, "tts")
SR = 16000
rng = np.random.default_rng(20261223)


def read_wav(path, target_sr=SR):
    with wave.open(path, "rb") as w:
        ch = w.getnchannels()
        sw = w.getsampwidth()
        sr = w.getframerate()
        n = w.getnframes()
        raw = w.readframes(n)
    assert sw == 2
    x = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    if ch > 1:
        x = x.reshape(-1, ch).mean(axis=1)
    if sr != target_sr:
        out_len = int(len(x) * target_sr / sr)
        idx = np.arange(out_len) * (sr / target_sr)
        i0 = idx.astype(np.int32)
        frac = (idx - i0).astype(np.float32)
        a = x[np.clip(i0, 0, len(x) - 1)]
        b = x[np.clip(i0 + 1, 0, len(x) - 1)]
        x = a + (b - a) * frac
    return x


def write_wav(path, x, sr=SR):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    x = np.clip(x, -1.0, 1.0)
    pcm = (x * 32767.0).astype(np.int16)
    with wave.open(path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm.tobytes())


def silence(ms):
    return np.zeros(int(SR * ms / 1000), dtype=np.float32)


def add_noise(x, snr_db):
    rms = np.sqrt(np.mean(x ** 2) + 1e-12)
    noise_rms = rms / (10 ** (snr_db / 20.0))
    return x + rng.normal(0, noise_rms, len(x)).astype(np.float32)


def lowpass(x, cutoff=3400):
    # 简单一阶低通（模拟小扬声器/电视回放带宽受限）
    a = math.exp(-2 * math.pi * cutoff / SR)
    y = np.zeros_like(x)
    acc = 0.0
    for i in range(len(x)):
        acc = (1 - a) * x[i] + a * acc
        y[i] = acc
    return y.astype(np.float32)


def speed_up(x, factor):
    # 重采样变调变速（factor>1 更快更高）
    n = int(len(x) / factor)
    idx = np.arange(n) * factor
    i0 = idx.astype(np.int32)
    frac = (idx - i0).astype(np.float32)
    a = x[np.clip(i0, 0, len(x) - 1)]
    b = x[np.clip(i0 + 1, 0, len(x) - 1)]
    return (a + (b - a) * frac).astype(np.float32)


def trim_silence(x, thr=0.015):
    idx = np.where(np.abs(x) > thr)[0]
    if len(idx) == 0:
        return x
    return x[max(0, idx[0] - int(0.03 * SR)):min(len(x), idx[-1] + int(0.05 * SR))]


def main():
    texts_meta = json.load(open(os.path.join(A, "tts_texts.json"), encoding="utf-8"))
    wavs = {}
    for name in sorted(os.listdir(TTS)):
        if name.endswith(".wav"):
            wavs[name] = read_wav(os.path.join(TTS, name))

    # ---------- ASR ----------
    asr_dir = os.path.join(A, "asr")
    os.makedirs(asr_dir, exist_ok=True)
    asr_refs = {}
    for tid, meta in texts_meta.items():
        if tid.startswith("sp"):
            continue
        fname = f"tts_s{meta['sid']}_{tid}.wav"
        if fname not in wavs:
            continue
        x = wavs[fname]
        write_wav(os.path.join(asr_dir, f"{tid}.wav"), x)
        asr_refs[f"{tid}.wav"] = {"text": meta["text"], "cond": "clean_tts"}
    # 变体：噪声 / 快语速 / 远场
    variant_ids = ["s01", "s02", "s03", "s04", "s05", "s06", "cmd_alarm_7", "cmd_mem_birthday", "n01", "n02"]
    for tid in variant_ids:
        meta = texts_meta.get(tid)
        if not meta:
            continue
        fname = f"tts_s0_{tid}.wav"
        if fname not in wavs:
            continue
        x = trim_silence(wavs[fname])
        write_wav(os.path.join(asr_dir, f"{tid}_noise15.wav"), add_noise(x, 15))
        asr_refs[f"{tid}_noise15.wav"] = {"text": meta["text"], "cond": "noise15dB"}
        write_wav(os.path.join(asr_dir, f"{tid}_noise10.wav"), add_noise(x, 10))
        asr_refs[f"{tid}_noise10.wav"] = {"text": meta["text"], "cond": "noise10dB"}
        write_wav(os.path.join(asr_dir, f"{tid}_fast.wav"), speed_up(x, 1.25))
        asr_refs[f"{tid}_fast.wav"] = {"text": meta["text"], "cond": "fast1.25x"}
        write_wav(os.path.join(asr_dir, f"{tid}_far.wav"), add_noise(x * 0.22, 20))
        asr_refs[f"{tid}_far.wav"] = {"text": meta["text"], "cond": "far_gain0.22"}
    # 真人录音（无参考文本，仅用于 RTF/稳定性）
    real_dir = os.path.join(ROOT, "bench", "models", "sherpa", "asr_zh_14m",
                            "sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23", "test_wavs")
    for i in range(3):
        p = os.path.join(real_dir, f"{i}.wav")
        if os.path.exists(p):
            x = read_wav(p)
            write_wav(os.path.join(asr_dir, f"real_{i}.wav"), x)
            asr_refs[f"real_{i}.wav"] = {"text": "", "cond": "real_human"}
    json.dump(asr_refs, open(os.path.join(A, "asr_refs.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)

    # ---------- Turn（说话结束判断） ----------
    turn_dir = os.path.join(A, "turn")
    os.makedirs(turn_dir, exist_ok=True)
    turn_meta = []
    sent_ids = [f"s{i:02d}" for i in range(1, 17)]
    filler = trim_silence(wavs.get("tts_filler_think1.wav", np.zeros(1000, dtype=np.float32)))
    for tid in sent_ids:
        fname = f"tts_s0_{tid}.wav"
        if fname not in wavs:
            continue
        x = trim_silence(wavs[fname])
        # 完整句 + 不同尾部静音
        for ms in (300, 500, 800, 1200, 2000):
            name = f"{tid}_complete_sil{ms}.wav"
            write_wav(os.path.join(turn_dir, name), np.concatenate([x, silence(ms)]))
            turn_meta.append({"file": name, "eot": 1, "pause_ms": ms, "type": "complete", "noise": 0})
        # 未完成句：在句中截断 + 尾部静音（语义未结束）
        for frac, ms in ((0.45, 500), (0.45, 1000), (0.55, 800), (0.55, 1500)):
            cut = int(len(x) * frac)
            y = np.concatenate([x[:cut], silence(ms)])
            name = f"{tid}_incomplete_f{int(frac*100)}_sil{ms}.wav"
            write_wav(os.path.join(turn_dir, name), y)
            turn_meta.append({"file": name, "eot": 0, "pause_ms": ms, "type": "incomplete", "noise": 0})
        # 句中犹豫停顿：前缀 + 停顿 700ms + 剩余部分 + 尾部静音 800ms（语义完整，但句中停顿不应结束）
        cut = int(len(x) * 0.4)
        y = np.concatenate([x[:cut], silence(700), x[cut:], silence(800)])
        name = f"{tid}_hesitant_sil800.wav"
        write_wav(os.path.join(turn_dir, name), y)
        turn_meta.append({"file": name, "eot": 1, "pause_ms": 800, "type": "hesitant", "noise": 0})
        # 噪声版本（完整/未完成）
        for ms in (500, 1200):
            write_wav(os.path.join(turn_dir, f"{tid}_complete_sil{ms}_noise15.wav"),
                      add_noise(np.concatenate([x, silence(ms)]), 15))
            turn_meta.append({"file": f"{tid}_complete_sil{ms}_noise15.wav", "eot": 1, "pause_ms": ms,
                              "type": "complete", "noise": 15})
        cut = int(len(x) * 0.5)
        for ms in (500, 1200):
            write_wav(os.path.join(turn_dir, f"{tid}_incomplete_f50_sil{ms}_noise15.wav"),
                      add_noise(np.concatenate([x[:cut], silence(ms)]), 15))
            turn_meta.append({"file": f"{tid}_incomplete_f50_sil{ms}_noise15.wav", "eot": 0, "pause_ms": ms,
                              "type": "incomplete", "noise": 15})
    # 句首犹豫（嗯… + 停顿 + 完整句 + 800ms 静音）：句末才应结束
    for i, tid in enumerate(["s01", "s04", "s08", "s13"]):
        fname = f"tts_s0_{tid}.wav"
        if fname not in wavs:
            continue
        x = trim_silence(wavs[fname])
        y = np.concatenate([filler, silence(500), x, silence(800)])
        name = f"think_{tid}.wav"
        write_wav(os.path.join(turn_dir, name), y)
        turn_meta.append({"file": name, "eot": 1, "pause_ms": 800, "type": "think_prefix", "noise": 0})
    json.dump(turn_meta, open(os.path.join(A, "turn_meta.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)

    # ---------- Speaker（声纹） ----------
    spk_dir = os.path.join(A, "speaker")
    os.makedirs(spk_dir, exist_ok=True)
    spk_meta = []
    for sid in (0, 10, 30, 60, 90):
        for s in ("a", "b", "c", "d"):
            fname = f"tts_s{sid}_sp{sid}_{s}.wav"
            if fname not in wavs:
                continue
            x = trim_silence(wavs[fname])
            name = f"spk{sid}_{s}.wav"
            write_wav(os.path.join(spk_dir, name), x)
            spk_meta.append({"file": name, "speaker": f"tts{sid}", "cond": "clean"})
    # 对主说话人 spk0 与冒充者 spk10/spk30 做变体
    for sid in (0, 10, 30):
        for s in ("a", "b"):
            fname = f"tts_s{sid}_sp{sid}_{s}.wav"
            if fname not in wavs:
                continue
            x = trim_silence(wavs[fname])
            variants = {
                "quiet": x * 0.25,
                "loud": np.clip(x * 1.8, -1, 1),
                "noise15": add_noise(x, 15),
                "noise10": add_noise(x, 10),
                "playback": add_noise(lowpass(x, 3000), 20),
            }
            for cond, y in variants.items():
                name = f"spk{sid}_{s}_{cond}.wav"
                write_wav(os.path.join(spk_dir, name), y)
                spk_meta.append({"file": name, "speaker": f"tts{sid}", "cond": cond})
    json.dump(spk_meta, open(os.path.join(A, "speaker_meta.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)

    # ---------- Emotion 声学特征 ----------
    emo_dir = os.path.join(A, "emotion")
    os.makedirs(emo_dir, exist_ok=True)
    emo_meta = []
    for tid in ["s01", "s02", "s04", "s09", "s13", "s16", "cmd_time", "cmd_weather"]:
        fname = f"tts_s0_{tid}.wav"
        if fname not in wavs:
            continue
        x = trim_silence(wavs[fname])
        variants = {"neutral": x, "excited_sim": speed_up(x, 1.18) * 1.4, "tired_sim": speed_up(x, 0.85) * 0.6}
        for cond, y in variants.items():
            name = f"{tid}_{cond}.wav"
            write_wav(os.path.join(emo_dir, name), np.clip(y, -1, 1))
            emo_meta.append({"file": name, "base": tid, "cond": cond})
    json.dump(emo_meta, open(os.path.join(A, "emotion_meta.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)

    print("asr", len(asr_refs), "turn", len(turn_meta), "speaker", len(spk_meta), "emotion", len(emo_meta))


if __name__ == "__main__":
    main()
