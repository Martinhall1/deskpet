# -*- coding: utf-8 -*-
"""生成 ASR / VAD / Speaker / Acoustic / Turn(Smart) 设备 spec。"""
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
A = os.path.join(ROOT, "artifacts", "phase4_12", "audio")


def wav_list(sub, files):
    return [{"id": f.replace(".wav", ""), "path": f"wavs/{sub}/{f}"} for f in files]


def main():
    # ASR
    refs = json.load(open(os.path.join(A, "asr_refs.json"), encoding="utf-8"))
    asr_wavs = []
    for f, meta in sorted(refs.items()):
        asr_wavs.append({"id": f.replace(".wav", ""), "path": f"wavs/asr/{f}", "ref": meta["text"], "cond": meta["cond"]})
    for threads in (1, 2, 4):
        spec = {
            "encoder": "models/asr/encoder-epoch-99-avg-1.int8.onnx",
            "decoder": "models/asr/decoder-epoch-99-avg-1.int8.onnx",
            "joiner": "models/asr/joiner-epoch-99-avg-1.int8.onnx",
            "tokens": "models/asr/tokens.txt",
            "threads": threads,
            "chunk_ms": 100,
            "warmup": 1,
            "repeat": 1,
            "wavs": asr_wavs,
        }
        p = os.path.join(A, f"spec_asr_t{threads}.json")
        json.dump(spec, open(p, "w", encoding="utf-8"), ensure_ascii=False)
        print(p, len(asr_wavs))

    # VAD（silero）+ 能量 VAD（同一 wav 列表）
    turn_meta = json.load(open(os.path.join(A, "turn_meta.json"), encoding="utf-8"))
    turn_wavs = [{"id": m["file"].replace(".wav", ""), "path": f"wavs/turn/{m['file']}"} for m in turn_meta]
    vad_spec = {
        "model": "models/silero_vad_v5.onnx",
        "threshold": 0.5,
        "min_silence": 0.25,
        "min_speech": 0.25,
        "thresholds_ms": [300, 500, 800, 1200],
        "wavs": turn_wavs,
    }
    p = os.path.join(A, "spec_vad_full.json")
    json.dump(vad_spec, open(p, "w", encoding="utf-8"), ensure_ascii=False)
    print(p, len(turn_wavs))
    energy_spec = {"thresholds_ms": [300, 500, 800, 1200], "wavs": turn_wavs}
    p = os.path.join(A, "spec_turn_energy.json")
    json.dump(energy_spec, open(p, "w", encoding="utf-8"), ensure_ascii=False)
    print(p)

    # Smart Turn（每类取子集控制耗时：全部 228 条也可，推理 10ms/条）
    smart_spec = {
        "model": "models/smart-turn/smart-turn-v3.2-cpu.onnx",
        "mel_filters": "models/smart-turn/mel_filters.bin",
        "threads": 4,
        "warmup": 2,
        "repeat": 1,
        "wavs": [{"id": m["file"].replace(".wav", ""), "path": f"wavs/turn/{m['file']}", "label": m["eot"]} for m in turn_meta],
    }
    p = os.path.join(A, "spec_turn_smart.json")
    json.dump(smart_spec, open(p, "w", encoding="utf-8"), ensure_ascii=False)
    print(p, len(turn_meta))

    # Speaker
    spk_meta = json.load(open(os.path.join(A, "speaker_meta.json"), encoding="utf-8"))
    spk_spec = {
        "model": "models/speaker_campplus_zh_en.onnx",
        "threads": 2,
        "wavs": [{"id": m["file"].replace(".wav", ""), "path": f"wavs/speaker/{m['file']}"} for m in spk_meta],
    }
    p = os.path.join(A, "spec_speaker_full.json")
    json.dump(spk_spec, open(p, "w", encoding="utf-8"), ensure_ascii=False)
    print(p, len(spk_meta))

    # Acoustic
    emo_meta = json.load(open(os.path.join(A, "emotion_meta.json"), encoding="utf-8"))
    ac_spec = {"wavs": [{"id": m["file"].replace(".wav", ""), "path": f"wavs/emotion/{m['file']}"} for m in emo_meta]}
    p = os.path.join(A, "spec_acoustic.json")
    json.dump(ac_spec, open(p, "w", encoding="utf-8"), ensure_ascii=False)
    print(p, len(emo_meta))


if __name__ == "__main__":
    main()
