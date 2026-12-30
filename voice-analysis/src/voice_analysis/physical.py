from __future__ import annotations

import json
import wave
from pathlib import Path

import numpy as np

from .asr import run_asr
from .common import project_root, read_csv, read_jsonl, sha256_file, stable_id, write_csv, write_json
from .preprocess import generate_variants
from .text import cer, normalize_text

REFERENCES = {
    "single_duoduo": "朵朵",
    "halou_duoduo": "哈喽朵朵",
    "ordinary_chat": "我们明天早上一起去吃早餐吧",
    "nihao_normal": "你好朵朵",
    "duoduo_normal": "朵朵你好",
}
VARIANTS = ["original", "fixed_2x", "fixed_4x", "fixed_4x_hardclip", "android_agc_24x", "android_agc_floor8_24x"]


def _results(path: Path) -> dict[str, dict]:
    return {r.get("content_sha256"): r for r in read_jsonl(path) if r.get("status") == "ok"}


def run_physical_eval(output: Path, device: str = "cuda:0") -> None:
    source_dir = project_root() / "tools" / "output" / "p99" / "physical_audio"
    selected = {}
    for prefix, reference in REFERENCES.items():
        matches = sorted(source_dir.glob(f"{prefix}_s*_raw.wav"), key=lambda p: p.stat().st_mtime, reverse=True)
        if not matches:
            continue
        path = matches[0]
        with wave.open(str(path), "rb") as handle:
            duration = handle.getnframes() * 1000 / handle.getframerate()
        selected[prefix] = {
            "asset_id": stable_id("physical", str(path)), "path": str(path), "file_name": path.name,
            "source_id": prefix, "role": "raw", "derived": False, "readable": True,
            "content_sha256": sha256_file(path), "duration_ms": duration, "audio_scope": "physical_tts",
            "turn_context_json": json.dumps([{"data_class": "physical", "audio_scope": "physical_tts"}]),
            "human_reference_text": reference, "reference_type": "known_tts_script",
        }
    if len(selected) < len(REFERENCES):
        raise RuntimeError(f"物理样本不足: {sorted(selected)}")
    destination = output / "physical"
    selection_path = destination / "physical_selection.csv"
    write_csv(selection_path, list(selected.values()))
    inventory = destination / "ab"
    generate_variants(selection_path, inventory, include_deep_filter=False)
    run_asr(inventory / "experiment_inventory.csv", inventory, ["sensevoice", "paraformer"], device=device,
            roles=set(VARIANTS), include_derived=True, real_only=False)
    models = {name: _results(inventory / f"asr_{name}.jsonl") for name in ("sensevoice", "paraformer")}
    rows = []
    for item in read_csv(inventory / "experiment_inventory.csv"):
        reference = item.get("human_reference_text", "")
        row = {"base_source_id": item.get("base_source_id"), "variant": item.get("variant"), "path": item.get("path"),
               "reference_type": "physical_tts_not_human", "reference_text": reference,
               "rms_dbfs": item.get("rms_dbfs"), "clip_pct": item.get("clip_pct")}
        for name, results in models.items():
            text = results.get(item.get("content_sha256"), {}).get("text", "")
            row[f"{name}_text"] = text
            row[f"{name}_cer"] = cer(reference, text) if reference else None
        rows.append(row)
    write_csv(destination / "physical_ab.csv", rows)
    summary = {"evaluation_type": "物理播放TTS脚本CER，不是真人CER", "scripts": len(selected), "variants": {}}
    for variant in VARIANTS:
        group = [r for r in rows if r["variant"] == variant]
        summary["variants"][variant] = {"rows": len(group)}
        for name in models:
            values = [float(r[f"{name}_cer"]) for r in group if r[f"{name}_cer"] not in (None, "")]
            summary["variants"][variant][f"{name}_cer_mean"] = round(float(np.mean(values)), 6) if values else None
            summary["variants"][variant][f"{name}_exact"] = sum(normalize_text(r[f"{name}_text"]) == normalize_text(r["reference_text"]) for r in group)
    write_json(destination / "physical_ab_summary.json", summary)
