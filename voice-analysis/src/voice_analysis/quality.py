from __future__ import annotations

import hashlib
import math
import subprocess
import wave
from concurrent.futures import ThreadPoolExecutor, as_completed
from pathlib import Path

import numpy as np

from .common import read_csv, write_csv, write_json


def load_audio(path: Path, target_rate: int = 16000) -> tuple[np.ndarray, int, str]:
    suffix = path.suffix.lower()
    if suffix == ".wav":
        with wave.open(str(path), "rb") as handle:
            rate = handle.getframerate()
            channels = handle.getnchannels()
            width = handle.getsampwidth()
            raw = handle.readframes(handle.getnframes())
        if width == 2:
            samples = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
        elif width == 1:
            samples = (np.frombuffer(raw, dtype=np.uint8).astype(np.float32) - 128) / 128.0
        elif width == 4:
            samples = np.frombuffer(raw, dtype="<i4").astype(np.float32) / 2147483648.0
        else:
            raise ValueError(f"不支持WAV位宽: {width}")
        if channels > 1:
            samples = samples.reshape(-1, channels).mean(axis=1)
    elif suffix == ".pcm":
        samples = np.frombuffer(path.read_bytes(), dtype="<i2").astype(np.float32) / 32768.0
        rate = target_rate
    else:
        import imageio_ffmpeg
        command = [imageio_ffmpeg.get_ffmpeg_exe(), "-v", "error", "-i", str(path),
                   "-f", "s16le", "-acodec", "pcm_s16le", "-ac", "1", "-ar", str(target_rate), "-"]
        result = subprocess.run(command, capture_output=True, check=False, timeout=120)
        if result.returncode != 0:
            raise ValueError(result.stderr.decode("utf-8", errors="replace")[-500:])
        samples = np.frombuffer(result.stdout, dtype="<i2").astype(np.float32) / 32768.0
        rate = target_rate
    if rate != target_rate:
        import librosa
        samples = librosa.resample(samples, orig_sr=rate, target_sr=target_rate)
        rate = target_rate
    return np.nan_to_num(samples), rate, ""


def _db(value: float) -> float:
    return round(20 * math.log10(max(float(value), 1e-8)), 4)


def analyze_samples(samples: np.ndarray, rate: int) -> dict:
    if samples.size == 0:
        raise ValueError("空音频")
    frame_size = max(1, int(rate * 0.02))
    frame_count = int(np.ceil(len(samples) / frame_size))
    padded = np.pad(samples, (0, frame_count * frame_size - len(samples)))
    frames = padded.reshape(frame_count, frame_size)
    rms = np.sqrt(np.mean(frames.astype(np.float64) ** 2, axis=1) + 1e-16)
    peaks = np.max(np.abs(frames), axis=1)
    frame_db = 20 * np.log10(np.maximum(rms, 1e-8))
    active = frame_db > -45
    strong = frame_db > -35
    noise_db = float(np.percentile(frame_db, 10))
    voice_db = float(np.percentile(frame_db, 90))
    window = np.hanning(frame_size).astype(np.float32)
    spectrum = np.abs(np.fft.rfft(frames * window, axis=1))
    freqs = np.fft.rfftfreq(frame_size, 1 / rate)
    spectrum_sum = spectrum.sum(axis=1) + 1e-12
    centroid = (spectrum * freqs).sum(axis=1) / spectrum_sum
    centroid_active = centroid[active] if active.any() else centroid
    normalized = np.cumsum(spectrum, axis=1) / spectrum_sum[:, None]
    rolloff_indices = np.argmax(normalized >= 0.85, axis=1)
    rolloff = freqs[rolloff_indices]
    active_diff = np.abs(np.diff(frame_db))
    jump_mask = active[:-1] & active[1:] & (active_diff >= 12)
    frame_bytes = (np.clip(frames, -1, 1) * 32767).astype("<i2").tobytes()
    hashes = [hashlib.blake2b(frame_bytes[i * frame_size * 2:(i + 1) * frame_size * 2], digest_size=8).digest()
              for i in range(frame_count)]
    repeats = sum(hashes[i] == hashes[i - 1] and active[i] and active[i - 1] for i in range(1, frame_count))
    zero_frames = peaks <= 1e-7
    first_energy = bool(active[0])
    last_energy = bool(active[-1])
    return {
        "rms_dbfs": _db(np.sqrt(np.mean(samples.astype(np.float64) ** 2))),
        "peak_dbfs": _db(np.max(np.abs(samples))),
        "clip_pct": round(float(np.mean(np.abs(samples) >= 0.999)) * 100, 6),
        "silence_pct": round(float(np.mean(frame_db < -50)) * 100, 4),
        "energy_voice_pct": round(float(np.mean(active)) * 100, 4),
        "strong_voice_pct": round(float(np.mean(strong)) * 100, 4),
        "snr_estimate_db": round(max(0.0, voice_db - noise_db), 4),
        "noise_floor_dbfs_estimate": round(noise_db, 4),
        "active_dynamic_range_db": round(float(np.percentile(frame_db[active], 95) - np.percentile(frame_db[active], 5)), 4) if active.any() else 0,
        "spectral_centroid_hz": round(float(np.mean(centroid_active)), 3),
        "spectral_rolloff85_hz": round(float(np.mean(rolloff[active] if active.any() else rolloff)), 3),
        "volume_jump_count": int(jump_mask.sum()), "max_volume_jump_db": round(float(active_diff[jump_mask].max()), 4) if jump_mask.any() else 0,
        "repeated_active_frame_pct": round(repeats * 100 / max(1, frame_count - 1), 4),
        "zero_frame_pct": round(float(zero_frames.mean()) * 100, 4),
        "mid_audio_zero_run_ms": int(_longest_true_run(zero_frames[1:-1]) * 20),
        "possible_head_clip": bool(first_energy and frame_db[0] > -35),
        "possible_tail_clip": bool(last_energy and frame_db[-1] > -35),
        "analysis_frame_ms": 20,
    }


def _longest_true_run(values: np.ndarray) -> int:
    best = current = 0
    for value in values:
        current = current + 1 if value else 0
        best = max(best, current)
    return best


def _pcm_fingerprint(samples: np.ndarray, rate: int) -> tuple[str, str]:
    pcm = (np.clip(samples, -1, 1) * 32767).astype("<i2")
    pcm_hash = hashlib.sha256(pcm.tobytes()).hexdigest()
    bins = 128
    if len(samples) < bins:
        return pcm_hash, ""
    envelope = np.sqrt(np.mean(samples[:len(samples) // bins * bins].reshape(bins, -1) ** 2, axis=1) + 1e-12)
    db = 20 * np.log10(envelope + 1e-8)
    shape = np.clip(np.round((db - np.median(db)) / 3), -12, 12).astype(np.int8)
    similarity = hashlib.sha256(shape.tobytes()).hexdigest()[:24]
    return pcm_hash, f"{round(len(samples) / rate * 20)}:{similarity}"


def analyze_file(row: dict) -> dict:
    result = dict(row)
    path = Path(row["path"])
    try:
        samples, rate, _ = load_audio(path)
        result.update(analyze_samples(samples, rate))
        result["analysis_sample_rate"] = rate
        result["analysis_channels"] = 1
        result["analysis_duration_ms"] = round(len(samples) * 1000 / rate, 3)
        result["analysis_ok"] = True
        result["analysis_error"] = ""
        result["pcm_sha256"], result["similarity_key"] = _pcm_fingerprint(samples, rate)
    except Exception as exc:
        result.update(analysis_ok=False, analysis_error=f"{type(exc).__name__}: {exc}"[:500])
    return result


def _merge_metrics(base: dict, analyzed: dict) -> dict:
    merged = dict(base)
    metric_prefixes = ("analysis_", "pcm_", "similarity_")
    metric_names = {"rms_dbfs", "peak_dbfs", "clip_pct", "silence_pct", "energy_voice_pct",
                    "strong_voice_pct", "snr_estimate_db", "noise_floor_dbfs_estimate",
                    "active_dynamic_range_db", "spectral_centroid_hz", "spectral_rolloff85_hz",
                    "volume_jump_count", "max_volume_jump_db", "repeated_active_frame_pct",
                    "zero_frame_pct", "mid_audio_zero_run_ms", "possible_head_clip", "possible_tail_clip"}
    for key, value in analyzed.items():
        if key in metric_names or key.startswith(metric_prefixes):
            merged[key] = value
    return merged


def run_quality(inventory_csv: Path, output: Path, workers: int = 4, limit: int = 0) -> list[dict]:
    rows = read_csv(inventory_csv)
    if limit > 0:
        rows = rows[:limit]
    cache_path = output / "quality_cache.jsonl"
    from .common import append_jsonl, read_jsonl
    cached = {x.get("content_sha256"): x for x in read_jsonl(cache_path) if x.get("analysis_ok")}
    groups = {}
    for row in rows:
        groups.setdefault(row.get("content_sha256") or row["asset_id"], []).append(row)
    results = []
    pending = []
    for content, group in groups.items():
        hit = cached.get(content)
        if hit:
            results.extend(_merge_metrics(row, hit) for row in group)
        else:
            pending.append(group[0])
    print(f"quality total={len(rows)} unique={len(groups)} cached={len(groups)-len(pending)} pending={len(pending)}", flush=True)
    with ThreadPoolExecutor(max_workers=workers) as pool:
        futures = {pool.submit(analyze_file, row): row for row in pending}
        for index, future in enumerate(as_completed(futures), 1):
            row = futures[future]
            try:
                result = future.result()
            except Exception as exc:
                result = dict(row)
                result.update(analysis_ok=False, analysis_error=f"{type(exc).__name__}: {exc}"[:500])
            append_jsonl(cache_path, result)
            content = row.get("content_sha256") or row["asset_id"]
            results.extend(_merge_metrics(alias, result) for alias in groups[content])
            if index % 200 == 0:
                print(f"quality {index}/{len(pending)}", flush=True)
    results.sort(key=lambda x: x["path"])
    write_csv(output / "audio_quality.csv", results)
    by_similarity = {}
    pcm_by_group = {}
    for row in results:
        if row.get("similarity_key") and float(row.get("energy_voice_pct") or 0) >= 5 and float(row.get("rms_dbfs") or -100) > -50:
            key = row["similarity_key"]
            by_similarity.setdefault(key, []).append(row["asset_id"])
            pcm_by_group.setdefault(key, set()).add(row.get("pcm_sha256"))
    similar_groups = [sorted(set(by_similarity[key])) for key in by_similarity if len(pcm_by_group[key]) > 1]
    analyzed = [r for r in results if r.get("analysis_ok")]
    original_candidates = [r for r in analyzed if str(r.get("derived")) == "False" and str(r.get("recent_exact_slice")) != "True"
                           and r.get("role") in {"raw", "recorder_original", "unknown"}]
    original = list({r.get("pcm_sha256"): r for r in original_candidates}.values())
    from .inventory import is_real_asset
    real_original = list({r.get("pcm_sha256"): r for r in original_candidates if is_real_asset(r)}.values())
    summary = {
        "rows": len(results), "analysis_ok": sum(bool(r.get("analysis_ok")) for r in results),
        "analysis_failed": sum(not bool(r.get("analysis_ok")) for r in results),
        "independent_original_duration_ms_pcm_exact_dedup": sum(float(r.get("analysis_duration_ms") or 0) for r in original),
        "real_independent_original_count_pcm_exact_dedup": len({r.get("pcm_sha256") for r in real_original}),
        "real_independent_original_duration_ms_pcm_exact_dedup": sum(float(r.get("analysis_duration_ms") or 0) for r in real_original),
        "similarity_candidate_groups_not_auto_deleted": len(similar_groups),
        "similarity_candidate_group_members": sum(len(x) for x in similar_groups),
        "clipped_files_over_0_1pct": sum(float(r.get("clip_pct") or 0) > 0.1 for r in results),
        "possible_head_clip_files": sum(str(r.get("possible_head_clip")) == "True" for r in results),
        "possible_tail_clip_files": sum(str(r.get("possible_tail_clip")) == "True" for r in results),
    }
    write_json(output / "quality_summary.json", summary)
    write_json(output / "similarity_candidates.json", similar_groups)
    return results
