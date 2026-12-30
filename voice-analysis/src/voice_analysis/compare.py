from __future__ import annotations

import json
from collections import defaultdict
from pathlib import Path

from .common import read_csv, read_jsonl, write_csv, write_json
from .inventory import is_real_asset
from .text import cer, normalized_distance, normalize_text


def _latest_results(path: Path) -> dict[str, dict]:
    results = {}
    for row in read_jsonl(path):
        if row.get("content_sha256"):
            results[row["content_sha256"]] = row
    return results


def _context(row: dict) -> list[dict]:
    try:
        return json.loads(row.get("turn_context_json") or "[]")
    except (json.JSONDecodeError, TypeError):
        return []


def build_comparison(output: Path, max_regression: int = 100) -> list[dict]:
    inventory = read_csv(output / "asset_inventory.csv")
    quality = {r["asset_id"]: r for r in read_csv(output / "audio_quality.csv")} if (output / "audio_quality.csv").exists() else {}
    results = {name: _latest_results(output / f"asr_{name}.jsonl") for name in ("sensevoice", "paraformer", "whisper")}
    vad = {r.get("content_sha256"): r for r in read_jsonl(output / "silero_vad_0_35.jsonl") if r.get("status") == "ok"}
    by_source: dict[str, list[dict]] = defaultdict(list)
    for row in inventory:
        by_source[row.get("source_id", "")].append(row)
    comparisons = []
    for row in inventory:
        if row.get("role") not in {"raw", "proc_attempted_upload", "recorder_original"} or not is_real_asset(row):
            continue
        asset_id = row["asset_id"]
        content = row.get("content_sha256", "")
        sense = results["sensevoice"].get(content, {})
        para = results["paraformer"].get(content, {})
        whisper = results["whisper"].get(content, {})
        if not sense and not para and not whisper:
            continue
        counterparts = by_source.get(row.get("source_id", ""), [])
        target_role = "proc_attempted_upload" if row.get("role") == "raw" else "raw"
        other = next((x for x in counterparts if x.get("role") == target_role), {})
        other_sense = results["sensevoice"].get(other.get("content_sha256", ""), {})
        other_para = results["paraformer"].get(other.get("content_sha256", ""), {})
        other_whisper = results["whisper"].get(other.get("content_sha256", ""), {})
        contexts = _context(row)
        exact_contexts = [x for x in contexts if x.get("audio_scope") in {"exact_turn", "standalone_segment"}]
        usable_contexts = exact_contexts or contexts
        cloud_items = [{"turn_id": x.get("turn_id"), "text": x.get("cloud_transcript", ""),
                        "audio_scope": x.get("audio_scope")} for x in usable_contexts if x.get("cloud_transcript")]
        response_items = [{"turn_id": x.get("turn_id"), "text": x.get("assistant_response", "")}
                          for x in usable_contexts if x.get("assistant_response")]
        outcomes = sorted({x.get("wake_vad_outcome", "") for x in contexts if x.get("wake_vad_outcome")})
        sense_text = sense.get("text", "")
        para_text = para.get("text", "")
        whisper_text = whisper.get("text", "")
        other_sense_text = other_sense.get("text", "")
        other_para_text = other_para.get("text", "")
        other_whisper_text = other_whisper.get("text", "")
        cloud_text = " | ".join(x["text"] for x in cloud_items)
        human_reference = row.get("human_reference_text", "")
        model_distance = normalized_distance(sense_text, para_text) if sense and para else None
        cloud_distances = [normalized_distance(cloud_text, x) for x in (sense_text, para_text, whisper_text) if x] if cloud_text else []
        raw_proc_distance = None
        if sense and other_sense:
            raw_proc_distance = normalized_distance(sense_text, other_sense_text)
        reasons = []
        score = 0
        speech_ms = float(vad.get(content, {}).get("speech_ms") or 0)
        normalized_local = [normalize_text(x) for x in (sense_text, para_text, whisper_text)]
        nonempty_models = sum(bool(x) for x in normalized_local)
        local_clear_speech = max((len(x) for x in normalized_local), default=0) >= 4 and (
            nonempty_models >= 2 or speech_ms >= 300
        )
        local_consensus = False
        local_texts = [x for x in (sense_text, para_text, whisper_text) if normalize_text(x)]
        for i, left in enumerate(local_texts):
            for right in local_texts[i + 1:]:
                if normalized_distance(left, right) <= 0.35:
                    local_consensus = True
                    break
        exact_scope = bool(exact_contexts)
        audio_scope = row.get("audio_scope", "")
        if exact_contexts:
            audio_scope = ("exact_turn" if any(x.get("audio_scope") == "exact_turn" for x in exact_contexts)
                           else "standalone_segment")
        if local_consensus and cloud_distances and min(cloud_distances) >= 0.5:
            reasons.append("至少两个本地模型一致但云端转录显著不同")
            score += 6
        if row.get("role") == "raw" and other and exact_scope and sense and other_sense:
            if normalize_text(sense_text) and not normalize_text(other_sense_text):
                reasons.append("原始可识别而预处理后为空")
                score += 8
            elif raw_proc_distance is not None and raw_proc_distance >= 0.5 and para and other_para:
                other_distance = normalized_distance(para_text, other_para_text)
                if other_distance >= 0.5:
                    reasons.append("双模型均显示预处理前后内容显著变化")
                    score += 5
        if row.get("role") == "raw" and other and exact_scope:
            raw_ms = float(row.get("duration_ms") or 0)
            other_ms = float(other.get("duration_ms") or 0)
            if raw_ms >= 500 and other_ms + 100 < raw_ms:
                reasons.append("预处理/尝试上传音频时长短于原始")
                score += 5
            if normalize_text(sense_text) and len(normalize_text(other_sense_text)) < len(normalize_text(sense_text)) * 0.6:
                reasons.append("尝试上传音频识别内容疑似缺失")
                score += 4
        if any(x in {"noise_only", "rejected_short", "UNKNOWN_SHORT", "UNKNOWN_LOW"} for x in outcomes):
            if local_clear_speech:
                reasons.append("本地识别有明确文本或Silero人声但历史VAD/门控未接受")
                score += 7
        q = quality.get(asset_id, {})
        if q and (float(q.get("analysis_duration_ms") or 0) < 1500 or float(q.get("rms_dbfs") or -100) < -32):
            if local_clear_speech and (not cloud_text or (cloud_distances and min(cloud_distances) > 0.4)):
                reasons.append("短句或低电平样本云端缺失/分歧")
                score += 3
        if response_items and cloud_text:
            for response in response_items:
                if normalized_distance(cloud_text, response["text"]) <= 0.2:
                    reasons.append("用户转录与助手回复高度相似，需排查自播放回采")
                    score += 4
                    break
        if not exact_scope and cloud_items:
            reasons.append("会话拼接音频，仅作线索不作单轮因果结论")
            score = max(0, score - 3)
        human_cer = {}
        if human_reference:
            if sense_text:
                human_cer["sensevoice_cer"] = cer(human_reference, sense_text)
            if para_text:
                human_cer["paraformer_cer"] = cer(human_reference, para_text)
            if whisper_text:
                human_cer["whisper_cer"] = cer(human_reference, whisper_text)
            if cloud_text:
                human_cer["cloud_cer"] = cer(human_reference, cloud_text)
        comparisons.append({
            "asset_id": asset_id, "path": row["path"], "source_id": row.get("source_id"), "role": row.get("role"),
            "counterpart_asset_id": other.get("asset_id", ""), "counterpart_path": other.get("path", ""),
            "session_ids": row.get("session_ids", ""), "turn_ids": row.get("turn_ids", ""),
            "audio_scope": audio_scope, "duration_ms": row.get("duration_ms", ""),
            "turn_context_json": row.get("turn_context_json", "[]"),
            "recent_exact_slice": row.get("recent_exact_slice", False),
            "rms_dbfs": q.get("rms_dbfs", ""), "snr_estimate_db": q.get("snr_estimate_db", ""),
            "silero_speech_ms": speech_ms, "local_clear_speech_suspect": local_clear_speech,
            "sensevoice_text": sense_text, "paraformer_text": para_text, "whisper_text": whisper_text,
            "counterpart_sensevoice_text": other_sense_text, "counterpart_paraformer_text": other_para_text,
            "counterpart_whisper_text": other_whisper_text,
            "cloud_transcript": cloud_text, "cloud_turns_json": json.dumps(cloud_items, ensure_ascii=False),
            "assistant_response": " | ".join(x["text"] for x in response_items),
            "vad_outcomes": "|".join(outcomes), "human_reference_text": human_reference,
            "human_cer_json": json.dumps(human_cer, ensure_ascii=False),
            "local_model_distance": model_distance, "cloud_min_distance": min(cloud_distances) if cloud_distances else None,
            "raw_proc_text_distance": raw_proc_distance, "suspected_reasons": "|".join(reasons),
            "strict_causal_comparison": bool(exact_scope and other), "failure_score": score,
        })
    comparisons.sort(key=lambda x: (-x["failure_score"], x["path"]))
    write_csv(output / "asr_comparison.csv", comparisons)
    regression = []
    seen_sources = set()
    for row in comparisons:
        if row["failure_score"] < 4 or row["source_id"] in seen_sources:
            continue
        if row["role"] != "raw" and row["role"] != "recorder_original":
            continue
        regression.append(row)
        seen_sources.add(row["source_id"])
        if len(regression) >= max_regression:
            break
    write_csv(output / "regression_set.csv", regression)
    write_json(output / "comparison_summary.json", {
        "rows": len(comparisons), "regression_candidates": len(regression),
        "strict_causal_rows": sum(bool(x["strict_causal_comparison"]) for x in comparisons),
        "rows_with_human_reference": sum(bool(x["human_reference_text"]) for x in comparisons),
        "warning": "模型一致率、模型分歧和云端距离均不是真人准确率；无人工参考文本不统计真实CER。",
    })
    return comparisons
