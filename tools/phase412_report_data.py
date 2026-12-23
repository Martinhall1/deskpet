# -*- coding: utf-8 -*-
"""汇总 Phase 4.12 各评测资源/性能数据，输出 artifacts/phase4_12/report_data.json 与打印摘要。"""
import glob
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
R = os.path.join(ROOT, "artifacts", "phase4_12", "results")
OUT = os.path.join(ROOT, "artifacts", "phase4_12", "report_data.json")


def latest(pat):
    fs = sorted(glob.glob(os.path.join(R, pat)), key=os.path.getmtime)
    return json.load(open(fs[-1], encoding="utf-8")) if fs else None


def task_res(pat, name):
    x = latest(pat)
    if not x:
        return None
    b = x.get("mem_before", {})
    a = x.get("mem_after", {})
    res = x.get("result") or {}
    d = {
        "file": os.path.basename(sorted(glob.glob(os.path.join(R, pat)), key=os.path.getmtime)[-1]),
        "ok": x.get("ok"), "elapsed_ms": x.get("elapsed_ms"),
        "load_ms": res.get("load_ms") or res.get("asr_load_ms") or res.get("tts_load_ms"),
        "pss_before_kb": b.get("pss_kb"), "pss_after_kb": a.get("pss_kb"),
        "pss_delta_kb": (a.get("pss_kb") - b.get("pss_kb")) if b.get("pss_kb") and a.get("pss_kb") else None,
        "vm_hwm_kb": a.get("vm_hwm_kb"),
        "cpu_self_ms_delta": (a.get("cpu_self_ms") - b.get("cpu_self_ms")) if b.get("cpu_self_ms") is not None and a.get("cpu_self_ms") is not None else None,
        "temp_before": x.get("_meta", {}).get("device_before", {}).get("temp_c"),
        "temp_after": x.get("_meta", {}).get("device_after", {}).get("temp_c"),
        "battery_level": x.get("_meta", {}).get("device_before", {}).get("level"),
    }
    return d


def dir_size_mb(path, suffix=None):
    tot = 0
    for root, _, fs in os.walk(path):
        for f in fs:
            if suffix is None or f.endswith(suffix):
                tot += os.path.getsize(os.path.join(root, f))
    return round(tot / 1048576, 2)


def main():
    out = {}
    # 设备探测
    p = latest("ort_probe_*.json")["result"]
    out["device"] = {
        "model": p["model"], "manufacturer": p["manufacturer"], "android": p["android"], "sdk": p["sdk"],
        "cores": p["cores"], "cpu_freq": p["cpu_freq"],
        "mem_total_mb": round(p["mem_total_kb"] / 1024, 1), "mem_avail_mb": round(p["mem_avail_kb"] / 1024, 1),
        "features": {f["name"]: f["has"] for f in p["features"]},
        "nnapi_error": p.get("nnapi_error"),
        "refresh_hz": p.get("display_refresh_hz"),
        "engine": p.get("engine"),
        "battery": p.get("battery"),
        "peak_thermal_c": max(z["temp_c"] for z in p["thermal_zones"]),
    }
    # 各任务资源
    tasks = {}
    for name, pat in [
        ("embed_bge", "ort_embed_full_t4_20*.json"), ("embed_bge_instruct", "ort_embed_full_t4_inst_*.json"),
        ("embed_timing_t1", "ort_embed_timing_t1_*.json"), ("embed_timing_t2", "ort_embed_timing_t2_*.json"),
        ("embed_timing_t4", "ort_embed_timing_t4_20*.json"), ("embed_timing_t4_nnapi", "ort_embed_timing_t4_nnapi_*.json"),
        ("turn_smart", "ort_turn_smart_full2_*.json"), ("text_intent", "ort_text_intent_full_*.json"),
        ("embed_intent", "ort_embed_intent_*.json"), ("embed_emotion", "ort_embed_emotion_*.json"),
        ("asr_14m_t2", "sherpa_asr_t2b_*.json"), ("asr_ctc_t2", "sherpa_asr_ctc_t2_*.json"),
        ("tts", "sherpa_tts_s0e_*.json"), ("speaker", "sherpa_speaker_full_*.json"),
        ("vad_silero", "sherpa_vad_full_*.json"), ("turn_energy", "sherpa_turn_vad_energy_full_*.json"),
        ("acoustic", "sherpa_acoustic_full_*.json"), ("keyword_search", "sherpa_keyword_search_*.json"),
        ("kws", "sherpa_kws_full3_*.json"), ("conc_sherpa", "sherpa_concurrency_full_*.json"),
        ("conc_ort", "ort_concurrency_full_*.json"),
    ]:
        t = task_res(pat, name)
        if t:
            tasks[name] = t
    out["tasks"] = tasks
    # 模型体积
    sizes = {
        "bge_small_zh_quantized_mb": round(os.path.getsize(os.path.join(ROOT, "bench/models/bge-small-zh-v1.5/model_quantized.onnx")) / 1048576, 2),
        "smart_turn_v32_int8_mb": round(os.path.getsize(os.path.join(ROOT, "bench/models/smart-turn/smart-turn-v3.2-cpu.onnx")) / 1048576, 2),
        "asr_14m_int8_mb": dir_size_mb(os.path.join(ROOT, "bench/models/sherpa/asr_zh_14m"), ".int8.onnx"),
        "asr_small_ctc_int8_mb": round(os.path.getsize(os.path.join(ROOT, "bench/models/sherpa/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01/model.int8.onnx")) / 1048576, 2),
        "speaker_campplus_mb": round(os.path.getsize(os.path.join(ROOT, "bench/models/sherpa/speaker_campplus_zh_en.onnx")) / 1048576, 2),
        "silero_vad_v5_mb": round(os.path.getsize(os.path.join(ROOT, "bench/models/sherpa/silero_vad_v5.onnx")) / 1048576, 2),
        "tts_vits_icefall_mb": dir_size_mb(os.path.join(ROOT, "bench/models/sherpa/tts_zh_icefall")),
        "kws_mb": round(sum(os.path.getsize(os.path.join(ROOT, "app/src/main/assets/kws", f)) for f in os.listdir(os.path.join(ROOT, "app/src/main/assets/kws"))) / 1048576, 2),
        "libsherpa_jni_so_mb": round(os.path.getsize(os.path.join(ROOT, "app/src/main/jniLibs/arm64-v8a/libsherpa-onnx-jni.so")) / 1048576, 2),
        "libonnxruntime_so_mb": round(os.path.getsize(os.path.join(ROOT, "app/src/main/jniLibs/arm64-v8a/libonnxruntime.so")) / 1048576, 2),
        "bench_apk_ort_mb": round(os.path.getsize(os.path.join(ROOT, "bench/app/build/outputs/apk/ort/debug/app-ort-arm64-v8a-debug.apk")) / 1048576, 2),
        "bench_apk_sherpa_mb": round(os.path.getsize(os.path.join(ROOT, "bench/app/build/outputs/apk/sherpa/debug/app-sherpa-arm64-v8a-debug.apk")) / 1048576, 2),
    }
    out["sizes_mb"] = sizes
    json.dump(out, open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("device:", {k: out["device"][k] for k in ("model", "android", "sdk", "cores", "mem_total_mb", "mem_avail_mb", "nnapi_error", "engine", "peak_thermal_c")})
    print("features:", out["device"]["features"])
    print("sizes:", sizes)
    for k, t in tasks.items():
        print(f"{k:20s} load={t['load_ms']} pss_before={t['pss_before_kb']} pss_after={t['pss_after_kb']} hwm={t['vm_hwm_kb']}KB cpuΔ={t['cpu_self_ms_delta']}ms elapsed={t['elapsed_ms']} temp={t['temp_before']}->{t['temp_after']}")


if __name__ == "__main__":
    main()
