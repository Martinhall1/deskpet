from __future__ import annotations

import json
from collections import defaultdict
from pathlib import Path

import numpy as np

from .common import read_csv, read_jsonl, write_csv, write_json
from .text import cer, normalized_distance


def _results(path: Path) -> dict[str, dict]:
    rows = {}
    for row in read_jsonl(path):
        if row.get("status") == "ok":
            rows[row.get("content_sha256")] = row
    return rows


def run_ab_report(output: Path) -> None:
    ab = output / "ab"
    inventory = read_csv(ab / "experiment_inventory.csv")
    models = {name: _results(ab / f"asr_{name}.jsonl") for name in ("sensevoice", "paraformer", "whisper")}
    annotations = {}
    for row in read_jsonl(output / "annotations.jsonl"):
        annotations[row.get("asset_id")] = row.get("reference_text", "")
    rows = []
    for item in inventory:
        if item.get("role") == "error":
            continue
        texts = {name: results.get(item.get("content_sha256"), {}).get("text", "") for name, results in models.items()}
        rows.append({"item": item, "texts": texts})
    by_base = defaultdict(list)
    for row in rows:
        by_base[row["item"].get("base_asset_id")].append(row)
    output_rows = []
    for base, group in by_base.items():
        original = next((x for x in group if x["item"].get("variant") == "original"), None)
        if not original:
            continue
        for row in group:
            item = row["item"]
            texts = row["texts"]
            original_texts = original["texts"]
            distances = [normalized_distance(texts[name], original_texts[name]) for name in texts
                         if texts[name] and original_texts.get(name)]
            original_nonempty = sum(bool(original_texts.get(name)) for name in models)
            variant_nonempty = sum(bool(texts.get(name)) for name in models)
            reference = annotations.get(base) or item.get("human_reference_text", "")
            cers = {name: cer(reference, texts[name]) for name in models if reference and texts.get(name)}
            pairwise = [normalized_distance(texts[left], texts[right]) for i, left in enumerate(models)
                        for right in list(models)[i + 1:] if texts.get(left) and texts.get(right)]
            output_rows.append({
                "base_asset_id": base, "base_source_id": item.get("base_source_id"), "variant": item.get("variant"),
                "asset_id": item.get("asset_id"), "path": item.get("path"), "duration_ms": item.get("duration_ms"),
                "rms_dbfs": item.get("rms_dbfs"), "clip_pct": item.get("clip_pct"),
                "snr_estimate_db": item.get("snr_estimate_db"),
                "sensevoice_text": texts.get("sensevoice", ""), "paraformer_text": texts.get("paraformer", ""),
                "whisper_text": texts.get("whisper", ""),
                "original_sensevoice_text": original_texts.get("sensevoice", ""),
                "original_paraformer_text": original_texts.get("paraformer", ""),
                "original_whisper_text": original_texts.get("whisper", ""),
                "median_original_text_distance": round(float(np.median(distances)), 6) if distances else "",
                "model_mean_pairwise_distance": round(float(np.mean(pairwise)), 6) if pairwise else "",
                "original_nonempty_models": original_nonempty, "variant_nonempty_models": variant_nonempty,
                "content_lost_candidate": original_nonempty >= 2 and variant_nonempty == 0,
                "content_gained_candidate": original_nonempty == 0 and variant_nonempty >= 2,
                "human_reference_text": reference, "human_cer_json": json.dumps(cers, ensure_ascii=False),
                "accuracy_claim_allowed": bool(reference),
            })
    write_csv(ab / "ab_report.csv", output_rows)
    variants = sorted({r["variant"] for r in output_rows})
    summary = {"rows": len(output_rows), "bases": len(by_base), "variants": {}}
    for variant in variants:
        group = [r for r in output_rows if r["variant"] == variant]
        labeled = [r for r in group if r["accuracy_claim_allowed"]]
        summary["variants"][variant] = {
            "rows": len(group), "median_rms_dbfs": round(float(np.median([float(r["rms_dbfs"]) for r in group])), 4),
            "median_clip_pct": round(float(np.median([float(r["clip_pct"]) for r in group])), 6),
            "content_lost_candidates": sum(r["content_lost_candidate"] for r in group),
            "content_gained_candidates": sum(r["content_gained_candidate"] for r in group),
            "median_original_text_distance": round(float(np.median([float(r["median_original_text_distance"]) for r in group if r["median_original_text_distance"] != ""])), 6)
                if any(r["median_original_text_distance"] != "" for r in group) else None,
            "median_model_pairwise_distance": round(float(np.median([float(r["model_mean_pairwise_distance"]) for r in group if r["model_mean_pairwise_distance"] != ""])), 6)
                if any(r["model_mean_pairwise_distance"] != "" for r in group) else None,
            "text_changed_over_0_5_candidates": sum(r["median_original_text_distance"] != "" and float(r["median_original_text_distance"]) >= 0.5 for r in group),
            "near_silent_but_nonempty_hallucination_candidates": sum(float(r["rms_dbfs"]) < -80 and r["variant_nonempty_models"] > 0 for r in group),
            "human_labeled_rows": len(labeled),
            "human_cer_by_model": {
                name: round(float(np.mean([json.loads(r["human_cer_json"])[name] for r in labeled if name in json.loads(r["human_cer_json"])])), 6)
                for name in models if any(name in json.loads(r["human_cer_json"]) for r in labeled)
            },
        }
    summary["warning"] = "无人工作参考时仅报告内容变化候选和信号指标，不声称真实准确率提升，不自动选择生产增益方案。"
    write_json(ab / "ab_summary.json", summary)
