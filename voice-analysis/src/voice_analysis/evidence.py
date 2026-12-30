from __future__ import annotations

from collections import Counter, defaultdict
from pathlib import Path
import json

import numpy as np

from .common import read_csv, write_json
from .text import normalize_text


def _nonempty(row: dict) -> int:
    return sum(bool(normalize_text(row.get(name, ""))) for name in ("sensevoice_text", "paraformer_text", "whisper_text"))


def run_evidence(output: Path) -> None:
    rows = read_csv(output / "asr_comparison.csv")
    # 同一source可能出现在多轮归档；优先保留有云端上下文、可严格配对的一条。
    rows.sort(key=lambda r: (bool(r.get("cloud_transcript")), r.get("strict_causal_comparison") == "True", r.get("path", "")), reverse=True)
    unique = {}
    for row in rows:
        unique.setdefault((row.get("source_id"), row.get("role")), row)
    rows = list(unique.values())
    by_source = {}
    for row in rows:
        by_source.setdefault(row.get("source_id"), {})[row.get("role")] = row
    pairs = [(x["raw"], x["proc_attempted_upload"]) for x in by_source.values()
             if "raw" in x and "proc_attempted_upload" in x]
    reason_counts = Counter()
    for row in rows:
        for reason in row.get("suspected_reasons", "").split("|"):
            if reason:
                reason_counts[reason] += 1
    clear_pairs = [(raw, proc) for raw, proc in pairs
                   if float(raw.get("silero_speech_ms") or 0) >= 300 or bool(raw.get("cloud_transcript"))]
    raw_lost = []
    proc_lost = []
    raw_better_cloud = 0
    proc_better_cloud = 0
    exact_cloud_pairs = 0
    exact_turn_pairs = [(raw, proc) for raw, proc in pairs if raw.get("audio_scope") == "exact_turn"]
    exact_turn_raw = [r for r in rows if r.get("role") == "raw" and r.get("audio_scope") == "exact_turn"]
    for raw, proc in exact_turn_pairs:
        if raw.get("cloud_transcript"):
            exact_cloud_pairs += 1
    for raw, proc in clear_pairs:
        raw_models = _nonempty(raw)
        proc_models = _nonempty(proc)
        if raw_models >= 2 and proc_models == 0:
            raw_lost.append((raw, proc))
        if proc_models >= 2 and raw_models == 0:
            proc_lost.append((raw, proc))
        if raw.get("strict_causal_comparison") == "True" and raw.get("cloud_transcript"):
            raw_distance = float(raw.get("cloud_min_distance") or 1)
            proc_distance = float(proc.get("cloud_min_distance") or 1)
            if raw_distance + 0.2 < proc_distance:
                raw_better_cloud += 1
            elif proc_distance + 0.2 < raw_distance:
                proc_better_cloud += 1
    raw_rows = [x["raw"] for x in by_source.values() if "raw" in x]
    clear_raw = [r for r in raw_rows if float(r.get("silero_speech_ms") or 0) >= 300 or r.get("cloud_transcript")]
    numeric_events = defaultdict(lambda: {"nonzero_events": 0, "max_observed": 0})
    event_path = output / "real_event_timeline.csv"
    if event_path.exists():
        for event in read_csv(event_path):
            try:
                data = json.loads(event.get("data") or "{}")
            except json.JSONDecodeError:
                continue
            if not isinstance(data, dict):
                continue
            for key, value in data.items():
                low = key.lower()
                if isinstance(value, (int, float)) and any(token in low for token in ("drop", "reject", "trunc")):
                    item = numeric_events[key]
                    item["nonzero_events"] += int(value != 0)
                    item["max_observed"] = max(item["max_observed"], value)
    result = {
        "unique_source_role_rows": len(rows), "unique_raw_proc_pairs": len(pairs), "clear_raw_proc_pairs": len(clear_pairs),
        "failure_reason_counts": dict(reason_counts),
        "raw_has_two_models_proc_empty_candidates": len(raw_lost),
        "proc_has_two_models_raw_empty_candidates": len(proc_lost),
        "exact_cloud_pairs": exact_cloud_pairs,
        "exact_turn_raw_recordings": len(exact_turn_raw),
        "exact_turn_raw_proc_pairs": len(exact_turn_pairs),
        "exact_turn_recent_raw_recordings": sum(r.get("recent_exact_slice") == "True" for r in exact_turn_raw),
        "exact_turn_raw_recordings_with_cloud": sum(bool(r.get("cloud_transcript")) for r in exact_turn_raw),
        "raw_closer_than_proc_to_cloud_candidates": raw_better_cloud,
        "proc_closer_than_raw_to_cloud_candidates": proc_better_cloud,
        "clear_raw_rows": len(clear_raw),
        "clear_raw_with_any_local_text": sum(_nonempty(r) > 0 for r in clear_raw),
        "clear_raw_with_two_local_texts": sum(_nonempty(r) >= 2 for r in clear_raw),
        "human_reference_rows": sum(bool(r.get("human_reference_text")) for r in rows),
        "real_event_drop_reject_trunc_fields": dict(numeric_events),
        "limitations": [
            "本地文本非空不等于识别正确；空文本也可能是正确拒绝噪声。",
            "cloud_min_distance是筛选指标，不是CER或语义准确率。",
            "严格云端对照只使用exact_turn/独立segment；多轮会话拼接不用于单轮因果判断。",
            " proc是WebSocket本地队列接受的PCM（历史版本为尝试提交），均无云端逐字节接收确认。",
        ],
    }
    write_json(output / "evidence_summary.json", result)
