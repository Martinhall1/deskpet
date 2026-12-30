from __future__ import annotations

import gc
import json
import os
import time
from pathlib import Path

from .common import append_jsonl, read_csv, read_jsonl, write_json
from .inventory import is_real_asset

# Windows原生模型加载器不能可靠读取非ASCII路径，默认使用纯英文用户缓存。
os.environ.setdefault("MODELSCOPE_CACHE", str(Path.home() / ".cache" / "deskpet-voice" / "models"))
os.environ.setdefault("HF_HOME", str(Path.home() / ".cache" / "deskpet-voice" / "hf"))

MODELS = {
    "sensevoice": "iic/SenseVoiceSmall",
    "paraformer": "iic/speech_paraformer-large-vad-punc_asr_nat-zh-cn-16k-common-vocab8404-pytorch",
    "whisper": "large-v3-turbo",
}


def _cached_model(model_id: str) -> str:
    base = Path(os.environ["MODELSCOPE_CACHE"]) / "models" / model_id.replace("/", "--") / "snapshots"
    for directory in [base / "master"] + sorted(base.glob("*")):
        if directory.is_dir() and (directory / "config.yaml").is_file() and (directory / "model.pt").is_file():
            return str(directory)
    return model_id


def _clean_text(model_name: str, result: list[dict]) -> str:
    if not result:
        return ""
    item = result[0]
    text = str(item.get("text") or "")
    if model_name == "sensevoice":
        try:
            from funasr.utils.postprocess_utils import rich_transcription_postprocess
            text = rich_transcription_postprocess(text)
        except Exception:
            pass
    return text.strip()


class FunASRBackend:
    def __init__(self, name: str, device: str = "cuda:0"):
        if name not in MODELS:
            raise ValueError(f"未知模型: {name}")
        import torch
        if device.startswith("cuda") and not torch.cuda.is_available():
            raise RuntimeError("CUDA不可用，拒绝静默回退CPU")
        from funasr import AutoModel
        self.name = name
        self.device = device
        self.torch = torch
        self.model_id = MODELS[name]
        torch.cuda.reset_peak_memory_stats() if device.startswith("cuda") else None
        started = time.perf_counter()
        self.model_source = _cached_model(self.model_id)
        kwargs = dict(model=self.model_source, device=device, disable_update=True)
        if name == "sensevoice":
            vad_id = "iic/speech_fsmn_vad_zh-cn-16k-common-pytorch"
            kwargs.update(trust_remote_code=True, vad_model=_cached_model(vad_id),
                          vad_kwargs={"max_single_segment_time": 30000})
        self.model = AutoModel(**kwargs)
        self.load_seconds = time.perf_counter() - started
        if device.startswith("cuda"):
            allocated = torch.cuda.memory_allocated() / 1024 / 1024
            if allocated <= 0:
                raise RuntimeError("模型加载后CUDA显存为0，拒绝把CPU运行记录为GPU证据")
        print(json.dumps({"event": "model_loaded", "model": name, "model_id": self.model_id,
                          "model_source": self.model_source, "device": device, "load_seconds": round(self.load_seconds, 3),
                          "gpu": torch.cuda.get_device_name(0) if device.startswith("cuda") else "cpu",
                          "memory_allocated_mib": round(torch.cuda.memory_allocated() / 1048576, 2) if device.startswith("cuda") else 0,
                          "memory_reserved_mib": round(torch.cuda.memory_reserved() / 1048576, 2) if device.startswith("cuda") else 0},
                         ensure_ascii=False), flush=True)

    def transcribe(self, path: Path, duration_ms: float, batch_size_s: int = 60) -> dict:
        kwargs = dict(input=str(path), batch_size_s=batch_size_s)
        if self.name == "sensevoice":
            kwargs.update(cache={}, language="zh", use_itn=True, merge_vad=True, merge_length_s=15)
        else:
            kwargs.update(use_itn=True)
        started = time.perf_counter()
        result = self.model.generate(**kwargs)
        elapsed_ms = (time.perf_counter() - started) * 1000
        text = _clean_text(self.name, result)
        raw_key = result[0].get("key", "") if result else ""
        return {
            "text": text, "raw_result_key": raw_key, "latency_ms": round(elapsed_ms, 3),
            "rtf": round(elapsed_ms / duration_ms, 6) if duration_ms > 0 else None,
            "gpu_peak_allocated_mib": round(self.torch.cuda.max_memory_allocated() / 1048576, 2) if self.device.startswith("cuda") else 0,
            "gpu_peak_reserved_mib": round(self.torch.cuda.max_memory_reserved() / 1048576, 2) if self.device.startswith("cuda") else 0,
        }

    def transcribe_batch(self, paths: list[Path], total_duration_ms: float, batch_size_s: int = 60) -> dict:
        kwargs = dict(input=[str(path) for path in paths], batch_size_s=batch_size_s)
        if self.name == "sensevoice":
            kwargs.update(cache={}, language="zh", use_itn=True, merge_vad=True, merge_length_s=15)
        else:
            kwargs.update(use_itn=True)
        started = time.perf_counter()
        result = self.model.generate(**kwargs)
        elapsed_ms = (time.perf_counter() - started) * 1000
        texts = [_clean_text(self.name, [item]) for item in result]
        return {
            "texts": texts, "items": len(paths), "latency_ms": round(elapsed_ms, 3),
            "audio_ms": total_duration_ms, "batch_audio_x_realtime": round(total_duration_ms / elapsed_ms, 4),
            "mean_item_latency_ms": round(elapsed_ms / max(1, len(paths)), 3),
            "gpu_peak_allocated_mib": round(self.torch.cuda.max_memory_allocated() / 1048576, 2) if self.device.startswith("cuda") else 0,
            "gpu_peak_reserved_mib": round(self.torch.cuda.max_memory_reserved() / 1048576, 2) if self.device.startswith("cuda") else 0,
        }

    def close(self) -> None:
        del self.model
        gc.collect()
        if self.device.startswith("cuda"):
            self.torch.cuda.empty_cache()


class WhisperBackend:
    def __init__(self, device: str = "cuda:0"):
        import torch
        from faster_whisper import WhisperModel
        if device.startswith("cuda") and not torch.cuda.is_available():
            raise RuntimeError("CUDA不可用，拒绝静默回退CPU")
        self.name = "whisper"
        self.model_id = MODELS["whisper"]
        self.device = device
        self.torch = torch
        download_root = Path(os.environ["HF_HOME"]) / "whisper"
        started = time.perf_counter()
        self.model = WhisperModel(self.model_id, device="cuda" if device.startswith("cuda") else "cpu",
                                  device_index=0, compute_type="float16" if device.startswith("cuda") else "int8",
                                  download_root=str(download_root))
        self.load_seconds = time.perf_counter() - started
        print(json.dumps({"event": "model_loaded", "model": self.name, "model_id": self.model_id,
                          "device": device, "load_seconds": round(self.load_seconds, 3),
                          "gpu": torch.cuda.get_device_name(0) if device.startswith("cuda") else "cpu"},
                         ensure_ascii=False), flush=True)

    def transcribe(self, path: Path, duration_ms: float, batch_size_s: int = 60) -> dict:
        started = time.perf_counter()
        segments, info = self.model.transcribe(str(path), language="zh", beam_size=1, vad_filter=True,
                                               condition_on_previous_text=False)
        text = "".join(segment.text for segment in segments).strip()
        elapsed_ms = (time.perf_counter() - started) * 1000
        return {"text": text, "raw_result_key": getattr(info, "language", "zh"),
                "latency_ms": round(elapsed_ms, 3), "rtf": round(elapsed_ms / duration_ms, 6) if duration_ms > 0 else None,
                "gpu_peak_allocated_mib": 0, "gpu_peak_reserved_mib": 0,
                "memory_note": "CTranslate2显存不经PyTorch分配，两个FunASR模型提供精确峰值；Whisper以CUDA推理日志和nvidia-smi复核。"}

    def close(self) -> None:
        del self.model
        gc.collect()
        if self.device.startswith("cuda"):
            self.torch.cuda.empty_cache()


def create_backend(name: str, device: str):
    return WhisperBackend(device) if name == "whisper" else FunASRBackend(name, device)


def select_assets(inventory_csv: Path, roles: set[str], include_derived: bool = False,
                  real_only: bool = True) -> list[dict]:
    selected = []
    for row in read_csv(inventory_csv):
        if row.get("role") not in roles or str(row.get("readable")) != "True":
            continue
        if real_only and not is_real_asset(row):
            continue
        if not include_derived and str(row.get("derived")) == "True" and row.get("role") != "proc_attempted_upload":
            continue
        selected.append(row)
    selected.sort(key=lambda x: (x.get("role"), x.get("path")))
    return selected


def run_asr(inventory_csv: Path, output: Path, model_names: list[str], device: str = "cuda:0",
            roles: set[str] | None = None, limit: int = 0, batch_size_s: int = 60,
            include_derived: bool = False, retry_failed: bool = True, real_only: bool = True) -> None:
    roles = roles or {"raw", "proc_attempted_upload", "recorder_original"}
    assets = select_assets(inventory_csv, roles, include_derived, real_only)
    unique_assets = list({row.get("content_sha256") or row["asset_id"]: row for row in assets}.values())
    if limit:
        unique_assets = unique_assets[:limit]
    output.mkdir(parents=True, exist_ok=True)
    assets = unique_assets
    summary = {"selected_file_references": len(select_assets(inventory_csv, roles, include_derived, real_only)),
               "selection_count_unique_content": len(assets), "models": {}}
    for name in model_names:
        result_path = output / f"asr_{name}.jsonl"
        cached = {}
        for item in read_jsonl(result_path):
            if item.get("status") == "ok" or (not retry_failed and item.get("status") == "error"):
                cached[item.get("content_sha256")] = item
        pending = [x for x in assets if x.get("content_sha256") not in cached]
        print(f"asr model={name} selected={len(assets)} cached={len(assets)-len(pending)} pending={len(pending)}", flush=True)
        if not pending:
            summary["models"][name] = {"selected": len(assets), "new_inference": 0, "cached": len(assets), "errors": 0}
            write_json(output / "asr_summary.json", summary)
            continue
        backend = None
        completed = errors = 0
        total_audio_ms = total_latency_ms = 0.0
        try:
            backend = create_backend(name, device)
            for index, row in enumerate(pending, 1):
                result = {
                    "asset_id": row["asset_id"], "content_sha256": row.get("content_sha256"),
                    "path": row["path"], "role": row.get("role"), "source_id": row.get("source_id"),
                    "session_ids": row.get("session_ids", ""), "turn_ids": row.get("turn_ids", ""),
                    "model": name, "model_id": MODELS[name], "device": device,
                    "duration_ms": float(row.get("duration_ms") or 0),
                }
                try:
                    inference_path = Path(row["path"])
                    if inference_path.suffix.lower() != ".wav":
                        from .preprocess import save_wav
                        from .quality import load_audio
                        decoded_path = output / "decoded" / f"{row['content_sha256']}.wav"
                        if not decoded_path.exists():
                            samples, rate, _ = load_audio(inference_path)
                            save_wav(decoded_path, samples, rate)
                        inference_path = decoded_path
                        import wave
                        with wave.open(str(decoded_path), "rb") as handle:
                            result["duration_ms"] = handle.getnframes() * 1000 / handle.getframerate()
                        result["inference_path"] = str(inference_path)
                    inference = backend.transcribe(inference_path, result["duration_ms"], batch_size_s)
                    result.update(status="ok", **inference)
                    completed += 1
                    total_audio_ms += result["duration_ms"]
                    total_latency_ms += inference["latency_ms"]
                except Exception as exc:
                    result.update(status="error", error=f"{type(exc).__name__}: {exc}"[:1000])
                    errors += 1
                result["finished_at"] = time.strftime("%Y-%m-%dT%H:%M:%S")
                append_jsonl(result_path, result)
                if index % 25 == 0 or index == len(pending):
                    print(f"asr model={name} {index}/{len(pending)} ok={completed} error={errors}", flush=True)
        finally:
            if backend is not None:
                backend.close()
        stats = {
            "selected": len(assets), "new_inference": completed, "cached": len(assets) - len(pending),
            "errors": errors, "audio_seconds_new": round(total_audio_ms / 1000, 3),
            "latency_seconds_new": round(total_latency_ms / 1000, 3),
            "throughput_audio_x_realtime_new": round(total_audio_ms / total_latency_ms, 4) if total_latency_ms else None,
            "mean_single_latency_ms_new": round(total_latency_ms / completed, 3) if completed else None,
            "note": "吞吐与延迟仅统计本次非缓存推理；错误和缓存命中不计入。",
        }
        summary["models"][name] = stats
        write_json(output / "asr_summary.json", summary)
