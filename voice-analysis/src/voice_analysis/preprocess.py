from __future__ import annotations

import wave
from pathlib import Path

import numpy as np

from .common import read_csv, sha256_file, stable_id, write_csv
from .quality import analyze_samples, load_audio


def save_wav(path: Path, samples: np.ndarray, rate: int = 16000) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    pcm = (np.clip(samples, -1, 1) * 32767).astype("<i2")
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(rate)
        handle.writeframes(pcm.tobytes())


def fixed_gain(samples: np.ndarray, gain: float, smooth_limit: bool = True) -> np.ndarray:
    gained = samples.astype(np.float32) * gain
    if not smooth_limit:
        return np.clip(gained, -1, 1)
    threshold = 0.8
    magnitude = np.abs(gained)
    excess = magnitude > threshold
    limited = gained.copy()
    limited[excess] = np.sign(gained[excess]) * (
        threshold + 0.18 * np.tanh((magnitude[excess] - threshold) / 0.18)
    )
    return limited


def android_agc(samples: np.ndarray, rate: int = 16000, agc_max: float = 24.0,
                target: float = 7000.0, initial_noise_floor: float | None = None,
                hard_clip: bool = True) -> tuple[np.ndarray, list[float]]:
    """逐20ms复刻当前无播放期软件AGC，用于同源离线对照，不代表系统AEC/NS。"""
    source = np.round(samples.astype(np.float64) * 32768).astype(np.int32)
    output = source.copy()
    frame_size = int(rate * 0.02)
    noise_floor = max(8.0, initial_noise_floor) if initial_noise_floor is not None else 0.0
    gain = 1.0
    gains = []
    for start in range(0, len(source), frame_size):
        frame = source[start:start + frame_size]
        if not len(frame):
            continue
        peak = int(np.max(np.abs(frame)))
        if noise_floor <= 0:
            noise_floor = max(float(peak), 8.0)
        speech_like = peak > max(40.0, noise_floor * 2.2) and peak <= 6000
        want = min(max(target / peak, 1.0), agc_max) if speech_like and peak else 1.0
        if not speech_like:
            noise_floor = noise_floor * 0.9 + peak * 0.1 if peak < noise_floor else noise_floor * 0.995 + peak * 0.005
            noise_floor = max(noise_floor, 8.0)
        gain += (want - gain) * 0.25
        if gain > 1.05:
            gained = (frame * gain).astype(np.int32)
            output[start:start + len(frame)] = np.clip(gained, -32768, 32767) if hard_clip else gained
        gains.append(gain)
    return (output / 32768.0).astype(np.float32), gains


_DF_STATE = None


def deep_filter(samples: np.ndarray, rate: int = 16000) -> np.ndarray:
    global _DF_STATE
    import torch
    from df.enhance import enhance, init_df
    import librosa
    if _DF_STATE is None:
        _DF_STATE = init_df()
    model, state, _ = _DF_STATE
    audio_48k = librosa.resample(samples, orig_sr=rate, target_sr=48000)
    with torch.no_grad():
        enhanced = enhance(model, state, torch.from_numpy(audio_48k).unsqueeze(0)).squeeze(0).numpy()
    return librosa.resample(enhanced, orig_sr=48000, target_sr=rate).astype(np.float32)


def generate_variants(selection_csv: Path, output: Path, include_deep_filter: bool = False) -> list[dict]:
    selected = read_csv(selection_csv)
    raw_rows = [r for r in selected if r.get("role") == "raw"]
    rows = []
    for index, raw in enumerate(raw_rows, 1):
        source_path = Path(raw["path"])
        try:
            samples, rate, _ = load_audio(source_path)
            variants = {
                "original": samples,
                "fixed_2x": fixed_gain(samples, 2.0),
                "fixed_4x": fixed_gain(samples, 4.0),
                "fixed_4x_hardclip": fixed_gain(samples, 4.0, smooth_limit=False),
            }
            agc, gains = android_agc(samples, rate)
            variants["android_agc_24x"] = agc
            variants["android_agc_floor8_24x"] = android_agc(samples, rate, initial_noise_floor=8.0)[0]
            if include_deep_filter:
                variants["deepfilternet"] = deep_filter(samples, rate)
                variants["fixed_4x_deepfilternet"] = deep_filter(variants["fixed_4x"], rate)
            for variant, audio in variants.items():
                path = output / "audio" / f"{raw['source_id']}_{variant}.wav"
                save_wav(path, audio, rate)
                metrics = analyze_samples(audio, rate)
                row = {
                    "asset_id": stable_id("ab", f"{raw['asset_id']}:{variant}"),
                    "path": str(path), "file_name": path.name, "source_id": f"{raw['source_id']}_{variant}",
                    "base_asset_id": raw["asset_id"], "base_source_id": raw["source_id"], "variant": variant,
                    "role": variant, "derived": True, "readable": True, "bytes": path.stat().st_size,
                    "content_sha256": sha256_file(path), "sample_rate": rate, "channels": 1,
                    "duration_ms": len(audio) * 1000 / rate, "turn_context_json": raw.get("turn_context_json", "[]"),
                    "session_ids": raw.get("session_ids", ""), "turn_ids": raw.get("turn_ids", ""),
                    "audio_scope": raw.get("audio_scope", ""), "human_reference_text": raw.get("human_reference_text", ""),
                    "analysis_ok": True, "agc_gain_min": min(gains) if variant == "android_agc_24x" and gains else "",
                    "agc_gain_max": max(gains) if variant == "android_agc_24x" and gains else "",
                }
                row.update(metrics)
                rows.append(row)
            print(f"variants {index}/{len(raw_rows)}", flush=True)
        except Exception as exc:
            rows.append({"asset_id": stable_id("aberr", raw["asset_id"]), "path": str(source_path),
                         "base_asset_id": raw["asset_id"], "role": "error", "derived": True,
                         "readable": False, "analysis_ok": False, "analysis_error": f"{type(exc).__name__}: {exc}"[:500]})
    write_csv(output / "experiment_inventory.csv", rows)
    return rows
