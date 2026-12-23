# -*- coding: utf-8 -*-
"""生成离线指令 / KWS / 并发 / 文本情绪 测试 spec。"""
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
A = os.path.join(ROOT, "artifacts", "phase4_12", "audio")
OUT = os.path.join(ROOT, "artifacts", "phase4_12", "specs")
os.makedirs(OUT, exist_ok=True)

ASR_14M = {
    "model_type": "zipformer",
    "encoder": "models/asr/encoder-epoch-99-avg-1.int8.onnx",
    "decoder": "models/asr/decoder-epoch-99-avg-1.int8.onnx",
    "joiner": "models/asr/joiner-epoch-99-avg-1.int8.onnx",
    "tokens": "models/asr/tokens.txt",
    "threads": 2,
}
ASR_CTC = {
    "model_type": "zipformer2_ctc",
    "encoder": "models/asr_ctc/model.int8.onnx",
    "tokens": "models/asr_ctc/tokens.txt",
    "threads": 2,
}
TTS = {"model_dir": "models/tts", "threads": 2}

GOLD = {
    "cmd_time": ("time", ""),
    "cmd_weather": ("weather_offline_fallback", ""),
    "cmd_alarm_7": ("alarm", "07:00"),
    "cmd_remind_10": ("reminder", ""),
    "cmd_remind_meeting": ("reminder", "15:00"),
    "cmd_stop": ("stop_playback", ""),
    "cmd_volume_up": ("volume", "up"),
    "cmd_volume_30": ("volume", "30"),
    "cmd_mem_save": ("memory_save", ""),
    "cmd_mem_query": ("memory_query", "无糖豆浆"),
    "cmd_mem_birthday": ("memory_query", ""),
    "cmd_alarm_wake": ("alarm", "08:00"),
    "cmd_countdown": ("countdown", ""),
    "cmd_stop2": ("stop_playback", ""),
    "cmd_mem_keys": ("memory_query", ""),
    "cmd_weekday": ("time", ""),
}
ORDER = ["cmd_mem_save", "cmd_mem_query", "cmd_mem_birthday", "cmd_mem_keys", "cmd_time", "cmd_weekday",
         "cmd_weather", "cmd_alarm_7", "cmd_alarm_wake", "cmd_countdown", "cmd_remind_10",
         "cmd_remind_meeting", "cmd_stop", "cmd_stop2", "cmd_volume_up", "cmd_volume_30",
         "cmd_alarm_7_noise10", "cmd_alarm_7_noise15", "cmd_alarm_7_fast", "cmd_alarm_7_far"]


def offline_spec(asr, prefix, source_dir="wavs/asr"):
    cmds = []
    for cid in ORDER:
        if prefix:
            local = os.path.join(A, "asr16", f"{prefix}{cid}.wav")
            if not os.path.exists(local):
                continue
        gold = GOLD.get(cid, ("alarm", "07:00"))
        cmds.append({
            "id": cid,
            "path": f"{source_dir}/{prefix}{cid}.wav",
            "gold_action": gold[0],
            "gold_slot": gold[1],
        })
    return {"asr": asr, "tts": TTS, "sid": 0, "speed": 1.0, "chunk_ms": 100, "tail_pad_ms": 500,
            "reset_memory": True, "commands": cmds}


def main():
    json.dump(offline_spec(ASR_14M, ""), open(os.path.join(OUT, "spec_offline_14m.json"), "w", encoding="utf-8"), ensure_ascii=False)
    json.dump(offline_spec(ASR_CTC, ""), open(os.path.join(OUT, "spec_offline_ctc.json"), "w", encoding="utf-8"), ensure_ascii=False)
    # Huihui 16k 版本（prefix hh_）
    json.dump(offline_spec(ASR_14M, "hh_", "wavs/asr16"), open(os.path.join(OUT, "spec_offline_14m_hh.json"), "w", encoding="utf-8"), ensure_ascii=False)
    json.dump(offline_spec(ASR_CTC, "hh_", "wavs/asr16"), open(os.path.join(OUT, "spec_offline_ctc_hh.json"), "w", encoding="utf-8"), ensure_ascii=False)

    # KWS：正例 = 设备 TTS 合成的“朵朵你好呀”（5 个说话人），负例 = 现有命令/句子 wav
    refs = json.load(open(os.path.join(A, "asr_refs.json"), encoding="utf-8"))
    kws_wavs = []
    for i, sid in enumerate([0, 10, 30, 60, 90]):
        kws_wavs.append({"id": f"pos_{sid}", "path": f"wavs/kws/pos_{sid}.wav", "positive": True})
    negs = [k for k in sorted(refs) if k.startswith("cmd_") and "_noise" not in k and "_fast" not in k and "_far" not in k][:12]
    negs += [k for k in sorted(refs) if k.startswith("s0") and "_noise" not in k][:8]
    for k in negs:
        kws_wavs.append({"id": k.replace(".wav", ""), "path": "wavs/asr/" + k, "positive": False})
    kws = {
        "encoder": "models/kws/encoder.onnx", "decoder": "models/kws/decoder.onnx",
        "joiner": "models/kws/joiner.onnx", "tokens": "models/kws/tokens.txt",
        "keywords": "models/kws/keywords.txt", "keywords_pinyin": "d uǒ d uǒ @朵朵 #0.58/",
        "threads": 1, "chunk_ms": 100, "wavs": kws_wavs,
    }
    json.dump(kws, open(os.path.join(OUT, "spec_kws.json"), "w", encoding="utf-8"), ensure_ascii=False)

    # 并发：sherpa 全链路
    conc_s = {
        "duration_ms": 20000, "asr": ASR_CTC, "tts": TTS,
        "vad_model": "models/silero_vad_v5.onnx",
        "speaker_model": "models/speaker_campplus_zh_en.onnx",
        "asr_wav": "wavs/asr/cmd_alarm_7.wav",
        "vad_wav": "wavs/turn/s01_complete_sil800.wav",
        "spk_wav": "wavs/speaker/spk0_a.wav",
        "tts_text": "好的，我在呢，已经帮你定好闹钟。",
        "kws": {
            "encoder": "models/kws/encoder.onnx", "decoder": "models/kws/decoder.onnx",
            "joiner": "models/kws/joiner.onnx", "tokens": "models/kws/tokens.txt",
            "keywords": "models/kws/keywords.txt", "threads": 1,
        },
        "kws_wav": "wavs/kws/pos_h0.wav",
        "keywords_pinyin": "d uǒ d uǒ @朵朵 #0.58/",
    }
    json.dump(conc_s, open(os.path.join(OUT, "spec_conc_sherpa.json"), "w", encoding="utf-8"), ensure_ascii=False)
    conc_o = {
        "duration_ms": 20000,
        "model": "models/bge-small-zh-v1.5/model_quantized.onnx",
        "vocab": "models/bge-small-zh-v1.5/vocab.txt",
        "embed_threads": 4, "turn_threads": 1,
        "turn_model": "models/smart-turn/smart-turn-v3.2-cpu.onnx",
        "mel_filters": "models/smart-turn/mel_filters.bin",
        "wav": "wavs/turn/s01_complete_sil800.wav",
        "text": "帮我定一个早上七点的闹钟",
    }
    json.dump(conc_o, open(os.path.join(OUT, "spec_conc_ort.json"), "w", encoding="utf-8"), ensure_ascii=False)
    print("specs written", sorted(os.listdir(OUT)))


if __name__ == "__main__":
    main()
