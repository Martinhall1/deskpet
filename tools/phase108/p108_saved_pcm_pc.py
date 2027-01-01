#!/usr/bin/env python3
"""使用同版本 sherpa-onnx 在 PC 复核保存 PCM；只作离线矩阵，不替代 vivo 物理判定。"""
import argparse
import json
import os
from pathlib import Path
import wave

import numpy as np
import sherpa_onnx

import p108_saved_pcm as saved

ASSETS = Path(os.environ.get("DESKPET_KWS_ASSETS", str(saved.ROOT / "app" / "src" / "main" / "assets" / "kws")))
WAKE_KEYWORDS = (
    "n ǐ h ǎo d uǒ d uǒ @你好朵朵/"
    "d uǒ d uǒ n ǐ h ǎo @朵朵你好/"
    "h ā l óu d uǒ d uǒ @__REJECT_HALLOU #0.20/"
    "h ā l uō d uǒ d uǒ @__REJECT_HALUO #0.20/"
    "h ā l uó d uǒ d uǒ @__REJECT_HALUO2 #0.20/"
    "h āi l óu d uǒ d uǒ @__REJECT_HAILOU #0.20/"
    "n ǐ h ǎo y a d uǒ d uǒ @__REJECT_NIHAOYA #0.20"
)
CLOSE_KEYWORDS = "b ì z uǐ @闭嘴/b ié sh uō l e @别说了"


def load_wav(path):
    with wave.open(str(path), "rb") as handle:
        if handle.getnchannels() != 1 or handle.getframerate() != 16000 or handle.getsampwidth() != 2:
            raise ValueError("expected 16k mono pcm16: " + str(path))
        raw = handle.readframes(handle.getnframes())
    return np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0


def make_spotter(config):
    return sherpa_onnx.KeywordSpotter(
        tokens=str(ASSETS / "tokens.txt"),
        encoder=str(ASSETS / "encoder-epoch-99-avg-1-chunk-16-left-64.int8.onnx"),
        decoder=str(ASSETS / "decoder-epoch-99-avg-1-chunk-16-left-64.int8.onnx"),
        joiner=str(ASSETS / "joiner-epoch-99-avg-1-chunk-16-left-64.int8.onnx"),
        keywords_file=str(ASSETS / "keywords.txt"),
        num_threads=1, sample_rate=16000, feature_dim=80,
        max_active_paths=64, keywords_score=config["score"],
        keywords_threshold=config["threshold"], num_trailing_blanks=1, provider="cpu",
    )


def decode_file(spotter, pcm, keywords, config, kind):
    stream = spotter.create_stream(keywords)
    frame_samples = config["frame_bytes"] // 2
    official = guard = unlisted = 0
    hits = 0
    first_keyword = ""
    first_hit_ms = 0
    events = []
    for off in range(0, len(pcm), frame_samples):
        chunk = pcm[off:off + frame_samples]
        if not len(chunk):
            continue
        stream.accept_waveform(16000, chunk)
        decodes = 0
        while spotter.is_ready(stream):
            spotter.decode_stream(stream)
            decodes += 1
            keyword = spotter.get_result(stream)
            if keyword:
                event = {"keyword": keyword, "tokens": list(spotter.tokens(stream)),
                         "timestamps": list(spotter.timestamps(stream)),
                         "feed_start_ms": off * 1000 // 16000,
                         "feed_end_ms": (off + len(chunk)) * 1000 // 16000,
                         "frame_index": off // frame_samples,
                         "decode_count": decodes, "path_score": None}
                if keyword.startswith("__REJECT_"):
                    decision = "guard_reject"
                    guard += 1
                elif kind == "wake" and keyword not in ("你好朵朵", "朵朵你好"):
                    decision = "unlisted_reject"
                    unlisted += 1
                else:
                    decision = "official_hit" if kind == "wake" else "close_candidate"
                    if kind == "wake":
                        official += 1
                event["decision"] = decision
                events.append(event)
                hits += 1
                if not first_keyword:
                    first_keyword = keyword
                    first_hit_ms = event["feed_end_ms"]
                spotter.reset_stream(stream)
                break
    result = {"ok": True, "keyword": first_keyword, "hits": hits,
              "first_hit_ms": first_hit_ms, "first_hit_frame": first_hit_ms // (config["frame_bytes"] // 32) if first_keyword else 0,
              "frame_bytes": config["frame_bytes"], "threshold": config["threshold"], "score": config["score"],
              "events": events, "path_score_available": False}
    if kind == "wake":
        result.update({"official_hits": official, "guard_hits": guard, "unlisted_hits": unlisted,
                       "trace": events, "frames": (len(pcm) + frame_samples - 1) // frame_samples})
    return result


def android_cache(sample, config, kind):
    path = saved.OUT / "cache" / kind / (sample["key"] + "_" + saved.config_name(config) + "_offset0.json")
    if not path.is_file():
        return None
    try:
        result = json.loads(path.read_text(encoding="utf-8"))
        return result if result.get("result", {}).get("ok") else None
    except Exception:
        return None


def same_outcome(pc, android):
    if not android:
        return None
    left = pc["evaluation"]
    right = android["evaluation"]
    return (left.get("status") == right.get("status") and left.get("hit") == right.get("hit")
            and left.get("keyword", "") == right.get("keyword", "")
            and left.get("first_hit_ms") == right.get("first_hit_ms"))


def run(kind, limit=0):
    samples = saved.wake_samples() if kind == "wake" else saved.close_samples()
    if limit:
        samples = samples[:limit]
    pcm = {sample["key"]: load_wav(sample["path"]) for sample in samples}
    records = []
    comparisons = []
    for config in saved.configs():
        spotter = make_spotter(config)
        keywords = WAKE_KEYWORDS if kind == "wake" else CLOSE_KEYWORDS
        for sample in samples:
            name = saved.config_name(config)
            cache_path = saved.OUT / "pc_cache" / kind / (sample["key"] + "_" + name + ".json")
            cached = None
            if cache_path.is_file():
                try:
                    cached = json.loads(cache_path.read_text(encoding="utf-8"))
                except Exception:
                    cached = None
            if cached and cached.get("result", {}).get("ok"):
                result = cached["result"]
                evaluation = cached["evaluation"]
            else:
                result = decode_file(spotter, pcm[sample["key"]], keywords, config, kind)
                evaluation = saved.wake_evaluate(sample, result) if kind == "wake" else saved.evaluate(sample, result)
                saved.write_json(cache_path, {"sample_key": sample["key"], "config": config,
                                              "result": result, "evaluation": evaluation,
                                              "sherpa_onnx": sherpa_onnx.__version__})
            row = {"sample_key": sample["key"], "sample_id": sample["id"], "round": sample["round"],
                   "expected": sample["expected"], "group": sample["group"], "config": name,
                   "offset_ms": 0, "evaluation": evaluation, "prefix_complete": sample["prefix_complete"],
                   "physical_pass": sample.get("physical_pass"), "window_ms": sample.get("window_ms"),
                   "note": sample["note"], "cache": str(cache_path)}
            records.append(row)
            android = android_cache(sample, config, kind)
            matched = same_outcome(row, android)
            if matched is not None:
                comparisons.append({"sample_key": sample["key"], "config": name, "match": matched,
                                    "pc": evaluation, "android": android["evaluation"]})
            print("PC_SAVED_PCM {} {} {} {} android_match={}".format(
                len(records), sample["key"], name, evaluation["status"], matched), flush=True)
        del spotter
    result = saved.summarize(samples, records, kind)
    result.update({"host": "PC", "sherpa_onnx": sherpa_onnx.__version__,
                   "model": "与Android相同kws int8模型和运行时词表", "max_active_paths": 64,
                   "completed_decodes": len(records), "requested_decodes": len(samples) * len(saved.configs()),
                   "complete": len(records) == len(samples) * len(saved.configs()),
                   "android_crosscheck_total": len(comparisons),
                   "android_crosscheck_match": sum(row["match"] for row in comparisons),
                   "android_crosscheck_mismatches": [row for row in comparisons if not row["match"]]})
    saved.write_json(saved.OUT / ("pc_" + kind + "_summary.json"), result)
    print("PC_SUMMARY", kind, json.dumps(result["aggregate"], ensure_ascii=False),
          "crosscheck", result["android_crosscheck_match"], "/", result["android_crosscheck_total"], flush=True)
    return 0 if result["complete"] and not result["android_crosscheck_mismatches"] else 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("kind", choices=["wake", "close"])
    parser.add_argument("--limit", type=int, default=0)
    args = parser.parse_args()
    return run(args.kind, args.limit)


if __name__ == "__main__":
    raise SystemExit(main())
