from __future__ import annotations

from pathlib import Path

from .asr import FunASRBackend, select_assets
from .common import read_jsonl, write_json


def run_benchmark(inventory_csv: Path, output: Path, model_names: list[str], device: str = "cuda:0",
                  items: int = 32) -> None:
    speech = {r.get("content_sha256"): float(r.get("speech_ms") or 0)
              for r in read_jsonl(output / "silero_vad_0_35.jsonl") if r.get("status") == "ok"}
    candidates = [r for r in select_assets(inventory_csv, {"raw"})
                  if r.get("source_id", "").startswith("seg_")
                  and 500 <= float(r.get("duration_ms") or 0) <= 15000
                  and speech.get(r.get("content_sha256"), 0) >= 300]
    if not candidates:
        raise RuntimeError("没有Silero确认的人声样本，拒绝用全噪声批次冒充有效ASR基准")
    # 内容唯一后覆盖短句和中长句，避免只测最方便的一批。
    unique = list({r["content_sha256"]: r for r in candidates}.values())
    unique.sort(key=lambda r: float(r.get("duration_ms") or 0))
    if len(unique) > items:
        indices = [round(i * (len(unique) - 1) / (items - 1)) for i in range(items)] if items > 1 else [0]
        selected = [unique[i] for i in sorted(set(indices))]
    else:
        selected = unique
    report = {"device": device, "selection_count": len(selected), "models": {}}
    for name in model_names:
        backend = FunASRBackend(name, device)
        try:
            paths = [Path(r["path"]) for r in selected]
            duration = sum(float(r.get("duration_ms") or 0) for r in selected)
            cold = backend.transcribe_batch(paths, duration)
            warm = backend.transcribe_batch(paths, duration)
            report["models"][name] = {
                "load_seconds": backend.load_seconds, "cold": cold, "warm": warm,
                "records": [{"asset_id": row["asset_id"], "path": row["path"], "duration_ms": row["duration_ms"],
                             "cold_text": cold["texts"][i] if i < len(cold["texts"]) else "",
                             "warm_text": warm["texts"][i] if i < len(warm["texts"]) else ""}
                            for i, row in enumerate(selected)],
            }
            print(f"benchmark {name} cold_xRT={cold['batch_audio_x_realtime']} warm_xRT={warm['batch_audio_x_realtime']} "
                  f"peakMiB={warm['gpu_peak_reserved_mib']}", flush=True)
        finally:
            backend.close()
        write_json(output / "gpu_benchmark.json", report)
