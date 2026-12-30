from __future__ import annotations

import time
from pathlib import Path

import numpy as np

from .common import append_jsonl, read_csv, read_jsonl, write_json
from .quality import load_audio
from .inventory import is_real_asset


def run_vad(inventory_csv: Path, output: Path, threshold: float = 0.35, device: str = "cpu",
            limit: int = 0) -> None:
    import shutil
    import silero_vad
    import torch
    from silero_vad import get_speech_timestamps
    rows = [r for r in read_csv(inventory_csv)
            if r.get("role") in {"raw", "recorder_original"} and str(r.get("readable")) == "True"
            and str(r.get("derived")) == "False" and str(r.get("recent_exact_slice")) != "True" and is_real_asset(r)]
    if limit:
        rows = rows[:limit]
    path = output / f"silero_vad_{str(threshold).replace('.', '_')}.jsonl"
    cached = {r.get("content_sha256"): r for r in read_jsonl(path) if r.get("status") == "ok"}
    pending = [r for r in rows if r.get("content_sha256") not in cached]
    print(f"vad selected={len(rows)} cached={len(rows)-len(pending)} pending={len(pending)}", flush=True)
    source_model = Path(silero_vad.__file__).parent / "data" / "silero_vad.jit"
    cached_model = Path.home() / ".cache" / "deskpet-voice" / "models" / "silero_vad.jit"
    cached_model.parent.mkdir(parents=True, exist_ok=True)
    if not cached_model.exists():
        shutil.copy2(source_model, cached_model)
    model = torch.jit.load(str(cached_model), map_location=device)
    if device.startswith("cuda") and not torch.cuda.is_available():
        raise RuntimeError("CUDA不可用")
    speech_total = 0.0
    unique_total = 0.0
    seen_content = set()
    for index, row in enumerate(rows, 1):
        if row.get("content_sha256") in cached:
            result = dict(cached[row["content_sha256"]])
            result.update(asset_id=row["asset_id"], path=row["path"], cache_hit=True)
        else:
            result = {"asset_id": row["asset_id"], "content_sha256": row.get("content_sha256"),
                      "path": row["path"], "source_id": row.get("source_id"), "status": "ok", "cache_hit": False}
            try:
                samples, rate, _ = load_audio(Path(row["path"]))
                import torch
                started = time.perf_counter()
                segments = get_speech_timestamps(torch.from_numpy(samples), model, sampling_rate=rate,
                                                 threshold=threshold, min_speech_duration_ms=100,
                                                 min_silence_duration_ms=100, speech_pad_ms=80,
                                                 return_seconds=False)
                speech_samples = sum(max(0, int(x["end"]) - int(x["start"])) for x in segments)
                result.update(speech_ms=round(speech_samples * 1000 / rate, 3),
                              duration_ms=round(len(samples) * 1000 / rate, 3),
                              speech_ratio=round(speech_samples / max(1, len(samples)), 6),
                              segments=[{"start_ms": round(x["start"] * 1000 / rate, 3),
                                         "end_ms": round(x["end"] * 1000 / rate, 3)} for x in segments],
                              latency_ms=round((time.perf_counter() - started) * 1000, 3),
                              threshold=threshold, device=device)
            except Exception as exc:
                result.update(status="error", error=f"{type(exc).__name__}: {exc}"[:500])
            append_jsonl(path, result)
        if result.get("status") == "ok" and row.get("content_sha256") not in seen_content:
            seen_content.add(row.get("content_sha256"))
            speech_total += float(result["speech_ms"])
            unique_total += float(result["duration_ms"])
        if index % 250 == 0 or index == len(rows):
            print(f"vad {index}/{len(rows)} speech_min={speech_total/60000:.2f}", flush=True)
    write_json(output / "vad_summary.json", {
        "model": "silero-vad", "threshold": threshold, "device": device, "rows": len(rows),
        "unique_contents": len(seen_content), "unique_original_duration_ms": unique_total,
        "valid_speech_duration_ms": speech_total,
        "note": "仅原始raw/recorder且按PCM内容去重；Silero结果是模型估计，不等于人工有效人声标注。",
    })
