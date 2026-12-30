from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

import numpy as np

from .common import read_csv, write_csv, write_json
from .inventory import is_real_asset
from .quality import load_audio


def _pair_metrics(raw: dict, proc: dict) -> dict:
    row = {
        "source_id": raw.get("source_id"), "raw_asset_id": raw["asset_id"], "proc_asset_id": proc["asset_id"],
        "raw_path": raw["path"], "proc_path": proc["path"], "audio_scope": raw.get("audio_scope", ""),
        "raw_duration_ms": raw.get("analysis_duration_ms"), "proc_duration_ms": proc.get("analysis_duration_ms"),
        "raw_rms_dbfs": raw.get("rms_dbfs"), "proc_rms_dbfs": proc.get("rms_dbfs"),
        "rms_delta_db": round(float(proc.get("rms_dbfs") or 0) - float(raw.get("rms_dbfs") or 0), 4),
        "snr_delta_db": round(float(proc.get("snr_estimate_db") or 0) - float(raw.get("snr_estimate_db") or 0), 4),
        "clip_delta_pct": round(float(proc.get("clip_pct") or 0) - float(raw.get("clip_pct") or 0), 6),
        "exact_pcm": raw.get("pcm_sha256") == proc.get("pcm_sha256"),
        "duration_delta_ms": round(float(proc.get("analysis_duration_ms") or 0) - float(raw.get("analysis_duration_ms") or 0), 3),
        "head_rms_delta_db": "", "tail_rms_delta_db": "", "active_gain_median_db": "",
        "active_gain_p10_db": "", "active_gain_p90_db": "", "waveform_correlation": "", "pair_analysis_ok": False,
    }
    try:
        raw_samples, raw_rate, _ = load_audio(Path(raw["path"]))
        proc_samples, proc_rate, _ = load_audio(Path(proc["path"]))
        if raw_rate != proc_rate:
            raise ValueError("采样率不同")
        count = min(len(raw_samples), len(proc_samples))
        if count < 320:
            raise ValueError("配对音频过短")
        raw_samples = raw_samples[:count]
        proc_samples = proc_samples[:count]
        frame_count = count // 320
        raw_frames = raw_samples[:frame_count * 320].reshape(frame_count, 320).astype(np.float64)
        proc_frames = proc_samples[:frame_count * 320].reshape(frame_count, 320).astype(np.float64)
        raw_rms = np.sqrt(np.mean(raw_frames ** 2, axis=1) + 1e-16)
        proc_rms = np.sqrt(np.mean(proc_frames ** 2, axis=1) + 1e-16)
        raw_db = 20 * np.log10(np.maximum(raw_rms, 1e-8))
        proc_db = 20 * np.log10(np.maximum(proc_rms, 1e-8))
        active = raw_db > -45
        if active.any():
            gains = proc_db[active] - raw_db[active]
            row.update(active_gain_median_db=round(float(np.median(gains)), 4),
                       active_gain_p10_db=round(float(np.percentile(gains, 10)), 4),
                       active_gain_p90_db=round(float(np.percentile(gains, 90)), 4))
        for name, indices in (("head", slice(0, min(10, frame_count))), ("tail", slice(max(0, frame_count - 10), frame_count))):
            r = float(np.sqrt(np.mean(raw_frames[indices] ** 2)))
            p = float(np.sqrt(np.mean(proc_frames[indices] ** 2)))
            row[f"{name}_rms_delta_db"] = round(20 * np.log10(max(p, 1e-8) / max(r, 1e-8)), 4)
        denominator = float(np.sqrt(np.sum(raw_samples ** 2) * np.sum(proc_samples ** 2)))
        row["waveform_correlation"] = round(float(np.sum(raw_samples * proc_samples) / denominator), 6) if denominator > 1e-12 else ""
        row["pair_analysis_ok"] = True
    except Exception as exc:
        row["pair_error"] = f"{type(exc).__name__}: {exc}"[:500]
    return row


def run_paired_quality(output: Path, workers: int = 4) -> None:
    rows = read_csv(output / "audio_quality.csv")
    groups = {}
    for row in rows:
        if row.get("role") in {"raw", "proc_attempted_upload"} and is_real_asset(row) and row.get("analysis_ok") == "True":
            groups.setdefault(row.get("source_id"), {})[row["role"]] = row
    unique = {}
    for source, pair in groups.items():
        if "raw" not in pair or "proc_attempted_upload" not in pair:
            continue
        raw = pair["raw"]
        proc = pair["proc_attempted_upload"]
        unique[(raw.get("pcm_sha256"), proc.get("pcm_sha256"))] = (raw, proc)
    pairs = list(unique.values())
    pairs.sort(key=lambda x: x[0].get("source_id", ""))
    results = []
    with ThreadPoolExecutor(max_workers=workers) as pool:
        futures = [pool.submit(_pair_metrics, raw, proc) for raw, proc in pairs]
        for index, future in enumerate(as_completed(futures), 1):
            results.append(future.result())
            if index % 200 == 0:
                print(f"paired {index}/{len(pairs)}", flush=True)
    results.sort(key=lambda x: x["source_id"])
    write_csv(output / "paired_quality.csv", results)
    ok = [r for r in results if r["pair_analysis_ok"]]
    changed = [r for r in ok if not r["exact_pcm"]]
    low = [r for r in ok if float(r["raw_rms_dbfs"] or 0) < -35]
    summary = {
        "real_unique_raw_proc_pairs": len(results), "pair_analysis_ok": len(ok),
        "exact_pcm_pairs": sum(r["exact_pcm"] for r in ok), "changed_pcm_pairs": len(changed),
        "median_rms_delta_db_changed": round(float(np.median([r["rms_delta_db"] for r in changed])), 4) if changed else None,
        "median_active_gain_db_changed": round(float(np.median([r["active_gain_median_db"] for r in changed if r["active_gain_median_db"] != ""])), 4) if changed else None,
        "clip_increased_over_0_01pct": sum(r["clip_delta_pct"] > 0.01 for r in changed),
        "proc_shorter_over_100ms_all_scopes": sum(r["duration_delta_ms"] < -100 for r in ok),
        "proc_shorter_over_100ms_standalone_segments": sum(r["duration_delta_ms"] < -100 and r.get("audio_scope") == "standalone_segment" for r in ok),
        "raw_quieter_than_minus35db_pairs": len(low),
        "low_volume_median_rms_delta_db": round(float(np.median([r["rms_delta_db"] for r in low])), 4) if low else None,
        "note": "这些指标描述信号变化，不等于识别准确率；最终结论需结合同源ASR和人工参考文本。",
    }
    write_json(output / "paired_quality_summary.json", summary)
