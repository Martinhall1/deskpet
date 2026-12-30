from __future__ import annotations

import json
import math
import shutil
import time
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np

from .asr import create_backend
from .common import append_jsonl, read_csv, read_jsonl, sha256_file, write_csv, write_json
from .preprocess import android_agc, deep_filter, fixed_gain, save_wav
from .quality import analyze_samples, load_audio
from .text import normalized_distance


def _float(value, default=0.0):
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _level(value: float) -> str:
    if value < -45:
        return "low"
    if value < -30:
        return "normal"
    return "high"


def _frames(samples: np.ndarray, rate: int) -> tuple[np.ndarray, np.ndarray]:
    size = int(rate * 0.02)
    count = int(np.ceil(len(samples) / size))
    padded = np.pad(samples, (0, count * size - len(samples)))
    frames = padded.reshape(count, size).astype(np.float64)
    rms = np.sqrt(np.mean(frames ** 2, axis=1) + 1e-16)
    return frames, 20 * np.log10(np.maximum(rms, 1e-8))


def _masked_voice_rms(samples: np.ndarray, rate: int, segments: list[dict]) -> tuple[float, str]:
    frames, db = _frames(samples, rate)
    mask = np.zeros(len(frames), dtype=bool)
    for segment in segments:
        start = max(0, int(_float(segment.get("start_ms")) // 20))
        end = min(len(frames), int(math.ceil(_float(segment.get("end_ms")) / 20)))
        mask[start:end] = True
    source = "original_silero_mask"
    if not mask.any():
        mask = db > -45
        source = "original_energy_active_fallback"
    if not mask.any():
        mask[:] = True
        source = "whole_file_no_active_frame_fallback"
    value = 20 * math.log10(max(math.sqrt(float(np.mean(frames[mask] ** 2))), 1e-8))
    return round(value, 4), source


def _selection(output: Path, per_source_per_level: int) -> list[dict]:
    phase = output / "phase1061"
    quality_by_path = {r["path"]: r for r in read_csv(output / "audio_quality.csv")}
    vad = {r.get("content_sha256"): r for r in read_jsonl(output / "silero_vad_0_35.jsonl") if r.get("status") == "ok"}
    candidates = []
    for row in read_csv(phase / "raw_proc_36.csv"):
        if row.get("analysis_ok") == "True":
            candidates.append({"case_id": row["case_id"], "source_id": row["source_id"], "path": row["raw_path"],
                               "cohort": "exact_turn", "issue": row.get("quality_degradation_candidate") == "True",
                               "answered": bool(row.get("assistant_response")), "cloud_transcript": row.get("cloud_transcript", ""),
                               "assistant_response": row.get("assistant_response", "")})
    for row in read_csv(phase / "unaccepted_188.csv"):
        if row.get("audio_scope") == "standalone_segment" and row.get("raw_path"):
            candidates.append({"case_id": row["case_id"], "source_id": row["source_id"], "path": row["raw_path"],
                               "cohort": "standalone_segment", "issue": True, "answered": False,
                               "cloud_transcript": "", "assistant_response": "",
                               "speech_evidence": row.get("speech_evidence", ""), "vad_outcomes": row.get("vad_outcomes", "")})
    unique = {}
    for row in candidates:
        unique[row["path"]] = row
    prepared = []
    for row in unique.values():
        path = Path(row["path"])
        if not path.is_file():
            continue
        samples, rate, _ = load_audio(path)
        quality = quality_by_path.get(str(path), {})
        content = quality.get("content_sha256") or sha256_file(path)
        segments = vad.get(content, {}).get("segments", [])
        voice_rms, mask_source = _masked_voice_rms(samples, rate, segments)
        row.update(raw_rms_dbfs=round(20 * math.log10(max(math.sqrt(float(np.mean(samples.astype(np.float64) ** 2))), 1e-8)), 4),
                   reference_voice_rms_dbfs=voice_rms, level=_level(voice_rms), voice_mask_source=mask_source,
                   duration_ms=round(len(samples) * 1000 / rate, 3), content_sha256=content,
                   original_silero_segments_json=json.dumps(segments, ensure_ascii=False))
        prepared.append(row)
    selected = []
    for level in ("low", "normal", "high"):
        group = [r for r in prepared if r["level"] == level]
        chosen = []
        for cohort in ("exact_turn", "standalone_segment"):
            rows = [r for r in group if r["cohort"] == cohort]
            rows.sort(key=lambda r: (not r["issue"], r["case_id"]))
            normal = [r for r in rows if not r["issue"] and r["answered"]]
            issue = [r for r in rows if r not in normal]
            take = []
            if cohort == "exact_turn":
                take.extend(normal[:2])
            take.extend(issue[:max(0, per_source_per_level - len(take))])
            if len(take) < per_source_per_level:
                take.extend(r for r in normal if r not in take)
            chosen.extend(take[:per_source_per_level])
        if len(chosen) < per_source_per_level * 2:
            remainder = sorted((r for r in group if r not in chosen), key=lambda r: (not r["issue"], r["case_id"]))
            chosen.extend(remainder[:per_source_per_level * 2 - len(chosen)])
        selected.extend(chosen)
    selected.sort(key=lambda r: (("low", "normal", "high").index(r["level"]), r["cohort"], r["case_id"]))
    write_csv(phase / "experiment_selection.csv", selected)
    return selected


def _variants(samples: np.ndarray, rate: int, include_deep_filter: bool) -> dict[str, tuple[np.ndarray, list[float]]]:
    production, production_gains = android_agc(samples, rate, agc_max=24.0)
    cap4, cap4_gains = android_agc(samples, rate, agc_max=4.0)
    cap8, cap8_gains = android_agc(samples, rate, agc_max=8.0)
    smooth_source, smooth_gains = android_agc(samples, rate, agc_max=8.0, hard_clip=False)
    result = {
        "original": (samples, [1.0]),
        "production_agc_24x": (production, production_gains),
        "agc_cap4": (cap4, cap4_gains),
        "agc_cap8": (cap8, cap8_gains),
        "fixed_2x_softlimit": (fixed_gain(samples, 2.0), [2.0]),
        "fixed_4x_softlimit": (fixed_gain(samples, 4.0), [4.0]),
        "fixed_8x_softlimit": (fixed_gain(samples, 8.0), [8.0]),
        "smooth_agc_cap8_softlimit": (fixed_gain(smooth_source, 1.0), smooth_gains),
        "fixed_4x_hardclip": (fixed_gain(samples, 4.0, smooth_limit=False), [4.0]),
    }
    if include_deep_filter:
        result["deepfilternet_no_gain"] = (deep_filter(samples, rate), [1.0])
    return result


def _run_vad(rows: list[dict], destination: Path, output: Path) -> dict[str, dict]:
    import silero_vad
    import torch
    from silero_vad import get_speech_timestamps

    cache_path = destination / "experiment_vad.jsonl"
    cached = {r.get("content_sha256"): r for r in read_jsonl(cache_path) if r.get("status") == "ok"}
    for row in read_jsonl(output / "silero_vad_0_35.jsonl"):
        if row.get("status") == "ok":
            cached.setdefault(row.get("content_sha256"), row)
    source_model = Path(silero_vad.__file__).parent / "data" / "silero_vad.jit"
    model_path = Path.home() / ".cache" / "deskpet-voice" / "models" / "silero_vad.jit"
    model_path.parent.mkdir(parents=True, exist_ok=True)
    if not model_path.exists():
        shutil.copy2(source_model, model_path)
    model = torch.jit.load(str(model_path), map_location="cpu")
    pending = [r for r in rows if r["content_sha256"] not in cached]
    for index, row in enumerate(pending, 1):
        result = {"content_sha256": row["content_sha256"], "path": row["path"], "status": "ok"}
        try:
            samples, rate, _ = load_audio(Path(row["path"]))
            started = time.perf_counter()
            segments = get_speech_timestamps(torch.from_numpy(samples), model, sampling_rate=rate,
                                             threshold=0.35, min_speech_duration_ms=100,
                                             min_silence_duration_ms=100, speech_pad_ms=80, return_seconds=False)
            speech_samples = sum(max(0, int(x["end"]) - int(x["start"])) for x in segments)
            result.update(speech_ms=round(speech_samples * 1000 / rate, 3),
                          segments=[{"start_ms": round(x["start"] * 1000 / rate, 3),
                                     "end_ms": round(x["end"] * 1000 / rate, 3)} for x in segments],
                          latency_ms=round((time.perf_counter() - started) * 1000, 3), threshold=0.35, device="cpu")
        except Exception as exc:
            result.update(status="error", error=f"{type(exc).__name__}: {exc}"[:500])
        append_jsonl(cache_path, result)
        if result["status"] == "ok":
            cached[row["content_sha256"]] = result
        if index % 100 == 0 or index == len(pending):
            print(f"phase1061 experiment vad {index}/{len(pending)}", flush=True)
    return cached


def _run_asr(rows: list[dict], destination: Path, output: Path, model_name: str, device: str) -> dict[str, dict]:
    cache_path = destination / f"experiment_asr_{model_name}.jsonl"
    cached = {r.get("content_sha256"): r for r in read_jsonl(cache_path) if r.get("status") == "ok"}
    for row in read_jsonl(output / f"asr_{model_name}.jsonl"):
        if row.get("status") == "ok":
            cached.setdefault(row.get("content_sha256"), row)
    pending = [r for r in rows if r["content_sha256"] not in cached]
    print(f"phase1061 experiment asr model={model_name} total={len(rows)} cached={len(rows)-len(pending)} pending={len(pending)}", flush=True)
    if not pending:
        return cached
    backend = create_backend(model_name, device)
    try:
        for index, row in enumerate(pending, 1):
            result = {"content_sha256": row["content_sha256"], "path": row["path"], "model": model_name,
                      "duration_ms": row["duration_ms"], "status": "ok"}
            try:
                result.update(backend.transcribe(Path(row["path"]), _float(row["duration_ms"])))
            except Exception as exc:
                result.update(status="error", error=f"{type(exc).__name__}: {exc}"[:1000])
            append_jsonl(cache_path, result)
            if result["status"] == "ok":
                cached[row["content_sha256"]] = result
            if index % 25 == 0 or index == len(pending):
                print(f"phase1061 experiment asr model={model_name} {index}/{len(pending)}", flush=True)
    finally:
        backend.close()
    return cached


def _candidate_label(base_texts: dict[str, str], variant_texts: dict[str, str]) -> str:
    base_nonempty = sum(bool(x.strip()) for x in base_texts.values())
    variant_nonempty = sum(bool(x.strip()) for x in variant_texts.values())
    base_distance = normalized_distance(base_texts["sensevoice"], base_texts["paraformer"])
    variant_distance = normalized_distance(variant_texts["sensevoice"], variant_texts["paraformer"])
    if base_nonempty == 2 and variant_nonempty < 2:
        return "candidate_degraded_content_lost"
    if variant_nonempty > base_nonempty:
        return "candidate_improved_content_recovered_not_truth"
    if base_distance >= 0.35 and variant_distance <= base_distance - 0.2 and variant_nonempty >= base_nonempty:
        return "candidate_improved_model_consistency_not_truth"
    if base_distance <= 0.35 and variant_distance >= base_distance + 0.2:
        return "candidate_degraded_model_consistency_not_truth"
    if any(normalized_distance(base_texts[m], variant_texts[m]) >= 0.2 for m in base_texts):
        return "text_changed_no_truth_conclusion"
    return "no_material_text_change"


def _summarize(rows: list[dict], destination: Path, selection_count: int, include_deep_filter: bool) -> dict:
    groups = defaultdict(list)
    for row in rows:
        groups[(row["variant"], row["level"])].append(row)
    by_level = []
    for (variant, level), items in sorted(groups.items()):
        by_level.append({"variant": variant, "level": level, "items": len(items),
                         "median_rms_delta_db": round(float(np.median([_float(x["rms_delta_db"]) for x in items])), 4),
                         "median_reference_voice_gain_db": round(float(np.median([_float(x["reference_voice_gain_db"]) for x in items])), 4),
                         "clip_increased_items": sum(_float(x["clip_delta_pct"]) > 0.01 for x in items),
                         "candidate_improved_vs_original": sum(x["candidate_vs_original"].startswith("candidate_improved") for x in items),
                         "candidate_degraded_vs_original": sum(x["candidate_vs_original"].startswith("candidate_degraded") for x in items),
                         "candidate_improved_vs_production": sum(x["candidate_vs_production"].startswith("candidate_improved") for x in items),
                         "candidate_degraded_vs_production": sum(x["candidate_vs_production"].startswith("candidate_degraded") for x in items),
                         "median_silero_retention": round(float(np.median([_float(x["silero_retention"]) for x in items if x["silero_retention"] != ""])), 4)
                         if any(x["silero_retention"] != "" for x in items) else ""})
    write_csv(destination / "gain_experiment_by_level.csv", by_level)
    summary = {"selected_originals": selection_count, "variant_rows": len(rows),
               "variants": sorted({r["variant"] for r in rows}), "deep_filter_included": include_deep_filter,
               "level_counts": dict(Counter(r["level"] for r in rows if r["variant"] == "original")),
               "cohort_counts": dict(Counter(r["cohort"] for r in rows if r["variant"] == "original")),
               "asr_errors": {model: sum(r.get(f"{model}_status") != "ok" for r in rows) for model in ("sensevoice", "paraformer")},
               "level_definition": "low < -45dBFS；normal [-45,-30)；high >= -30dBFS。电平为原始Silero人声区RMS，无Silero帧时回退到>-45dBFS能量帧，不是人工声压级。",
               "production_definition": "production_agc_24x为当前AudioEngine无播放期20ms软件AGC离线复刻；历史proc还受播放冻结、起止状态和系统音源影响，二者不强制逐样本一致。",
               "candidate_warning": "改进/退化仅指本地双模型内容恢复或一致性变化，不是准确率提升/下降；无人工参考文本，所有候选需试听。",
               "alignment": "生成变体与original使用相同样本时间轴；reference_voice_gain复用原始Silero/能量掩码。DeepFilterNet仍按生成后等长时间轴分析。",
               "by_level": by_level}
    write_json(destination / "gain_experiment_summary.json", summary)
    return summary


def run_deep_experiment(output: Path, device: str = "cuda:0", per_source_per_level: int = 8,
                        include_deep_filter: bool = False) -> dict:
    destination = output / "phase1061" / "experiment"
    audio_destination = destination / "audio"
    audio_destination.mkdir(parents=True, exist_ok=True)
    selection = _selection(output, per_source_per_level)
    generated = []
    for index, selected in enumerate(selection, 1):
        samples, rate, _ = load_audio(Path(selected["path"]))
        original_segments = json.loads(selected["original_silero_segments_json"])
        original_voice_rms = _float(selected["reference_voice_rms_dbfs"])
        for variant, (audio, gains) in _variants(samples, rate, include_deep_filter).items():
            path = audio_destination / f"{selected['case_id']}_{variant}.wav"
            if variant == "original" and Path(selected["path"]).suffix.lower() == ".wav":
                shutil.copyfile(selected["path"], path)
            else:
                save_wav(path, audio, rate)
            decoded, decoded_rate, _ = load_audio(path)
            metrics = analyze_samples(decoded, decoded_rate)
            voice_rms, _ = _masked_voice_rms(decoded, decoded_rate, original_segments)
            row = {k: v for k, v in selected.items() if k not in {"path", "content_sha256", "original_silero_segments_json"}}
            row.update(raw_path=selected["path"], variant=variant, path=str(path), content_sha256=sha256_file(path),
                       sample_rate=decoded_rate, duration_ms=round(len(decoded) * 1000 / decoded_rate, 3),
                       gain_min=round(min(gains), 6), gain_max=round(max(gains), 6),
                       gain_median=round(float(np.median(gains)), 6), reference_voice_rms_dbfs=voice_rms,
                       reference_voice_gain_db=round(voice_rms - original_voice_rms, 4),
                       rms_delta_db=round(_float(metrics["rms_dbfs"]) - _float(selected["raw_rms_dbfs"]), 4),
                       alignment="same_sample_timeline_generated")
            row.update(metrics)
            generated.append(row)
        print(f"phase1061 experiment variants {index}/{len(selection)}", flush=True)
    vad = _run_vad(generated, destination, output)
    asr = {name: _run_asr(generated, destination, output, name, device) for name in ("sensevoice", "paraformer")}
    by_case_variant = {(r["case_id"], r["variant"]): r for r in generated}
    originals = {r["case_id"]: r for r in generated if r["variant"] == "original"}
    original_texts = {}
    production_texts = {}
    for case_id, row in originals.items():
        original_texts[case_id] = {m: asr[m].get(row["content_sha256"], {}).get("text", "") for m in asr}
        production = by_case_variant[(case_id, "production_agc_24x")]
        production_texts[case_id] = {m: asr[m].get(production["content_sha256"], {}).get("text", "") for m in asr}
    original_speech = {case_id: _float(vad.get(row["content_sha256"], {}).get("speech_ms")) for case_id, row in originals.items()}
    for row in generated:
        case_id = row["case_id"]
        for model in asr:
            result = asr[model].get(row["content_sha256"], {})
            row[f"{model}_status"] = result.get("status", "missing")
            row[f"{model}_text"] = result.get("text", "")
            row[f"{model}_distance_to_original"] = normalized_distance(original_texts[case_id][model], row[f"{model}_text"])
        texts = {m: row[f"{m}_text"] for m in asr}
        row["inter_model_distance"] = normalized_distance(texts["sensevoice"], texts["paraformer"])
        row["nonempty_asr_models"] = sum(bool(x.strip()) for x in texts.values())
        row["candidate_vs_original"] = "baseline" if row["variant"] == "original" else _candidate_label(original_texts[case_id], texts)
        row["candidate_vs_production"] = ("production_baseline" if row["variant"] == "production_agc_24x"
                                                else _candidate_label(production_texts[case_id], texts))
        speech_ms = _float(vad.get(row["content_sha256"], {}).get("speech_ms"))
        row["silero_speech_ms"] = speech_ms
        row["silero_retention"] = round(speech_ms / original_speech[case_id], 6) if original_speech[case_id] > 0 else ""
        row["silero_segments_json"] = json.dumps(vad.get(row["content_sha256"], {}).get("segments", []), ensure_ascii=False)
        raw_metrics = analyze_samples(load_audio(Path(row["raw_path"]))[0], row["sample_rate"])
        row["clip_delta_pct"] = round(_float(row["clip_pct"]) - _float(raw_metrics["clip_pct"]), 6)
    write_csv(destination / "gain_experiment.csv", generated)
    write_csv(output / "phase1061" / "gain_experiment.csv", generated)
    summary = _summarize(generated, destination, len(selection), include_deep_filter)
    print(json.dumps({k: v for k, v in summary.items() if k != "by_level"}, ensure_ascii=False, indent=2), flush=True)
    return summary
