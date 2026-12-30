from __future__ import annotations

import json
import os
import re
import sqlite3
import subprocess
import wave
from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime
from pathlib import Path

from .common import iter_audio_files, read_csv, sha256_file, stable_id, write_csv, write_json


def _norm(path: str | Path) -> str:
    return os.path.normcase(os.path.normpath(str(path)))


def _role(path: Path) -> tuple[str, str, bool]:
    stem = path.stem.lower()
    role = "unknown"
    for suffix, name in (("_raw", "raw"), ("_proc", "proc_attempted_upload"),
                         ("_assistant", "assistant_received"), ("_upload", "upload"),
                         ("_denoise", "denoised"), ("_normalized", "normalized")):
        if stem.endswith(suffix):
            role = name
            stem = stem[:-len(suffix)]
            break
    if stem.startswith("turn_") and path.parent.name.lower() == "recent":
        return "raw", stem, False
    if path.suffix.lower() in {".m4a", ".mp3", ".flac", ".ogg", ".opus"}:
        role = "recorder_original"
    source_id = stem
    derived_markers = ("replay", "chunk", "slice", "derived", "preprocess", "dataset", "farfield_sim", "normalized")
    derived = role not in {"raw", "recorder_original"} or any(
        marker in part.lower() for part in path.parent.parts for marker in derived_markers
    )
    return role, source_id, derived


def is_real_asset(row: dict) -> bool:
    if row.get("role") == "recorder_original":
        return True
    try:
        contexts = json.loads(row.get("turn_context_json") or "[]")
    except (json.JSONDecodeError, TypeError):
        contexts = []
    non_real = {"mock", "audio_inject", "physical", "physical_wake", "physical_play", "p0_physical", "debug", "eval_real"}
    if any(item.get("data_class") in non_real for item in contexts):
        return False
    return any(item.get("data_class", "real") == "real" for item in contexts)


def _metadata(path: Path) -> dict:
    result = {"sample_rate": "", "channels": "", "duration_ms": "", "encoding": path.suffix.lower()[1:],
              "readable": False, "read_error": ""}
    try:
        if path.suffix.lower() == ".wav":
            with wave.open(str(path), "rb") as handle:
                rate = handle.getframerate()
                frames = handle.getnframes()
                result.update(sample_rate=rate, channels=handle.getnchannels(),
                              duration_ms=round(frames * 1000 / rate, 3) if rate else 0,
                              encoding=f"pcm_{handle.getsampwidth() * 8}", readable=True)
        elif path.suffix.lower() == ".pcm":
            result.update(sample_rate=16000, channels=1, duration_ms=round(path.stat().st_size * 1000 / 32000, 3),
                          encoding="pcm_16_assumed_16k_mono", readable=True,
                          read_error="PCM无头文件，参数按项目约定假设，需质量阶段复核")
        else:
            try:
                import soundfile as sf
                info = sf.info(str(path))
                result.update(sample_rate=info.samplerate, channels=info.channels,
                              duration_ms=round(info.frames * 1000 / info.samplerate, 3),
                              encoding=str(info.subtype), readable=True)
            except Exception:
                import imageio_ffmpeg
                probe = subprocess.run([imageio_ffmpeg.get_ffmpeg_exe(), "-hide_banner", "-i", str(path)],
                                       capture_output=True, timeout=30)
                text = probe.stderr.decode("utf-8", errors="replace")
                duration = re.search(r"Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)", text)
                audio = re.search(r"Audio:\s*([^,\s]+)[^,]*,\s*(\d+)\s*Hz,\s*(mono|stereo|\d+)", text)
                if not duration or not audio:
                    raise ValueError("FFmpeg无法读取源音频元数据")
                hours, minutes, seconds = int(duration.group(1)), int(duration.group(2)), float(duration.group(3))
                channels_text = audio.group(3)
                result.update(sample_rate=int(audio.group(2)),
                              channels={"mono": 1, "stereo": 2}.get(channels_text, int(channels_text) if channels_text.isdigit() else 0),
                              duration_ms=round((hours * 3600 + minutes * 60 + seconds) * 1000, 3),
                              encoding=f"{path.suffix.lower()[1:]}:{audio.group(1)}", readable=True,
                              read_error="libsndfile不支持该封装，已用FFmpeg读取源元数据")
    except Exception as exc:
        result["read_error"] = f"{type(exc).__name__}: {exc}"[:500]
    return result


def _reference_text(path: Path) -> str:
    candidates = [path.with_suffix(".reference.txt"), path.with_name(path.name + ".reference.txt")]
    for candidate in candidates:
        if candidate.is_file():
            try:
                return candidate.read_text(encoding="utf-8").strip()
            except OSError:
                pass
    return ""


def _turn_texts(payload: dict) -> tuple[str, str]:
    user = payload.get("user_text") or payload.get("userText") or payload.get("transcript") or ""
    assistant = (payload.get("assistant_text") or payload.get("assistantText")
                 or payload.get("answer_text") or payload.get("response_text") or "")
    return str(user), str(assistant)


def load_turn_context(data_root: Path, explicit: Path | None = None) -> tuple[dict[str, list[dict]], list[Path]]:
    candidates = [explicit] if explicit else sorted(data_root.glob("voice_p0/*/analysis/delivery/turn_inventory.csv"))
    mapping: dict[str, list[dict]] = defaultdict(list)
    sources: list[Path] = []
    for csv_path in [p for p in candidates if p and p.is_file()]:
        sources.append(csv_path)
        turn_rows = read_csv(csv_path)
        session_counts = Counter(row.get("session_id", "") for row in turn_rows)
        for row in turn_rows:
            user = row.get("cloud_transcript") or row.get("user_text") or ""
            assistant = row.get("assistant_text") or row.get("response_text") or ""
            item = {
                "turn_id": row.get("turn_id", ""), "session_id": row.get("session_id", ""),
                "turn_idx": row.get("turn_idx", ""), "started_at": row.get("started_at", ""),
                "data_class": row.get("data_class", "real"),
                "ended_at": row.get("ended_at", ""),
                "audio_scope": "exact_turn" if session_counts[row.get("session_id", "")] == 1 else "session_concatenated",
                "cloud_transcript": user, "assistant_response": assistant,
                "wake_vad_outcome": row.get("decision", ""),
                "sample_complete": session_counts[row.get("session_id", "")] == 1,
                "reliable_reference_text": row.get("reference_text", "") if row.get("reliable_reference") == "True" else "",
            }
            for key in ("raw_path", "proc_path", "assistant_path"):
                if row.get(key):
                    mapping[_norm(row[key])].append(item)
            for name in (row.get("recent_exact_samples") or "").split(";"):
                if not name.strip():
                    continue
                for recent in data_root.glob(f"voice_p0/voiceprints/*/recent/{Path(name).name}"):
                    recent_item = dict(item)
                    recent_item.update(audio_scope="exact_turn", sample_complete=True, recent_exact=True)
                    mapping[_norm(recent)].append(recent_item)
        segment_csv = csv_path.with_name("segment_inventory.csv")
        if segment_csv.is_file():
            sources.append(segment_csv)
            for segment in read_csv(segment_csv):
                item = {
                    "turn_id": "", "session_id": segment.get("session_id", ""), "turn_idx": "",
                    "started_at": segment.get("ts", ""), "ended_at": "", "audio_scope": "standalone_segment",
                    "cloud_transcript": "", "assistant_response": "",
                    "wake_vad_outcome": segment.get("outcome", ""), "segment_kind": segment.get("segment_kind", ""),
                    "data_class": "real", "sample_complete": True, "reliable_reference_text": segment.get("reference_text", "")
                    if segment.get("reliable_label") == "True" else "",
                }
                for key in ("raw_path", "proc_path"):
                    if segment.get(key):
                        mapping[_norm(segment[key])].append(item)
        break

    db_candidates = sorted(data_root.glob("voice_p0/*/databases/deskpet_capture.db"), reverse=True)
    for db_path in db_candidates[:1]:
        try:
            conn = sqlite3.connect(f"file:{db_path.as_posix()}?mode=ro", uri=True)
            rows = conn.execute("SELECT id,session_id,idx,started_at,ended_at,data_class,payload FROM turns").fetchall()
            conn.close()
            by_session: dict[str, list[dict]] = defaultdict(list)
            by_turn: dict[str, dict] = {}
            for turn_id, session_id, idx, started, ended, data_class, raw_payload in rows:
                try:
                    payload = json.loads(raw_payload or "{}")
                except json.JSONDecodeError:
                    payload = {}
                user, assistant = _turn_texts(payload)
                db_item = {
                    "turn_id": turn_id, "session_id": session_id, "turn_idx": idx,
                    "started_at": started, "ended_at": ended, "audio_scope": "session_concatenated",
                    "data_class": data_class or "unknown",
                    "cloud_transcript": user, "assistant_response": assistant,
                    "wake_vad_outcome": str(payload.get("status") or ""), "sample_complete": False,
                    "reliable_reference_text": "",
                }
                by_session[session_id].append(db_item)
                by_turn[turn_id] = db_item
            if by_session:
                sources.append(db_path)
            for session_id, items in by_session.items():
                for role in ("raw", "proc", "assistant"):
                    matches = list(data_root.glob(f"voice_p0/*/capture_archive/audio/*/{session_id}_{role}.wav"))
                    for match in matches:
                        key = _norm(match)
                        existing = {(x["turn_id"], x["cloud_transcript"]) for x in mapping[key]}
                        for item in items:
                            if (item["turn_id"], item["cloud_transcript"]) not in existing:
                                mapping[key].append(item)
            for items in mapping.values():
                for item in items:
                    source = by_turn.get(item.get("turn_id", ""))
                    if not source:
                        continue
                    if not item.get("cloud_transcript"):
                        item["cloud_transcript"] = source.get("cloud_transcript", "")
                    if not item.get("assistant_response"):
                        item["assistant_response"] = source.get("assistant_response", "")
                    item["data_class"] = source.get("data_class", "unknown")
        except (sqlite3.Error, OSError):
            continue
    return mapping, sources


def inspect(path: Path, turn_map: dict[str, list[dict]]) -> dict:
    role, source_id, derived = _role(path)
    stat = path.stat()
    row = {
        "asset_id": stable_id("aud", _norm(path)), "path": str(path), "file_name": path.name,
        "source_id": source_id, "role": role, "derived": derived,
        "source_root": str(path.parent), "modified_at": datetime.fromtimestamp(stat.st_mtime).isoformat(timespec="seconds"),
        "bytes": stat.st_size, "content_sha256": sha256_file(path),
        "human_reference_text": _reference_text(path),
    }
    row.update(_metadata(path))
    turns = turn_map.get(_norm(path), [])
    row.update({
        "session_ids": "|".join(sorted({str(x.get("session_id", "")) for x in turns if x.get("session_id")})),
        "turn_ids": "|".join(sorted({str(x.get("turn_id", "")) for x in turns if x.get("turn_id")})),
        "capture_started_at": "|".join(sorted({str(x.get("started_at", "")) for x in turns if x.get("started_at")})),
        "audio_scope": "|".join(sorted({str(x.get("audio_scope", "")) for x in turns if x.get("audio_scope")})),
        "sample_complete_from_metadata": bool(turns) and any(x.get("sample_complete") for x in turns),
        "recent_exact_slice": any(x.get("recent_exact") for x in turns),
        "turn_context_json": json.dumps(turns, ensure_ascii=False),
        "cloud_transcript_pair_count": sum(bool(x.get("cloud_transcript")) for x in turns),
        "assistant_response_pair_count": sum(bool(x.get("assistant_response")) for x in turns),
        "has_reliable_human_reference": bool(row["human_reference_text"]) or any(x.get("reliable_reference_text") for x in turns),
    })
    return row


def build_inventory(roots: list[Path], output: Path, data_root: Path, turn_inventory: Path | None = None,
                    workers: int = 4) -> tuple[list[dict], dict]:
    turn_map, context_sources = load_turn_context(data_root, turn_inventory)
    files = list(iter_audio_files(roots))
    rows: list[dict] = []
    with ThreadPoolExecutor(max_workers=workers) as pool:
        futures = {pool.submit(inspect, path, turn_map): path for path in files}
        for index, future in enumerate(as_completed(futures), 1):
            path = futures[future]
            try:
                rows.append(future.result())
            except Exception as exc:
                rows.append({"asset_id": stable_id("aud", _norm(path)), "path": str(path), "file_name": path.name,
                             "readable": False, "read_error": f"{type(exc).__name__}: {exc}"[:500]})
            if index % 500 == 0:
                print(f"inventory {index}/{len(files)}", flush=True)
    rows.sort(key=lambda x: x["path"])

    by_hash: dict[str, list[dict]] = defaultdict(list)
    for row in rows:
        by_hash[row.get("content_sha256", "")].append(row)
    duplicate_of = {}
    for content_hash, group in by_hash.items():
        if not content_hash:
            continue
        canonical = sorted(group, key=lambda x: (x.get("derived", True), len(x["path"]), x["path"]))[0]
        for row in group:
            duplicate_of[row["asset_id"]] = canonical["asset_id"] if row is not canonical else ""
            row["content_id"] = f"sha256_{content_hash[:20]}"
            row["duplicate_of"] = duplicate_of[row["asset_id"]]

    pair_groups: dict[str, set[str]] = defaultdict(set)
    for row in rows:
        if row.get("source_id"):
            pair_groups[row["source_id"]].add(row.get("role", "unknown"))
    original_candidates = [r for r in rows if not r.get("derived", True) and not r.get("recent_exact_slice")
                           and r.get("role") in {"raw", "recorder_original", "unknown"}]
    original_rows = list({r.get("content_sha256"): r for r in original_candidates}.values())
    real_original_rows = list({r.get("content_sha256"): r for r in original_candidates if is_real_asset(r)}.values())
    exact_raw = [r for r in rows if r.get("role") == "raw" and any(
        x.get("audio_scope") == "exact_turn" for x in json.loads(r.get("turn_context_json") or "[]"))]
    exact_raw_by_source = {r.get("source_id"): r for r in exact_raw}
    real_exact_raw_by_source = {source: r for source, r in exact_raw_by_source.items() if is_real_asset(r)}
    exact_pair_sources = {source for source, roles in pair_groups.items()
                          if {"raw", "proc_attempted_upload"}.issubset(roles)}
    paired_turn_ids = {turn for r in rows for turn in r.get("turn_ids", "").split("|") if turn}
    cloud_turns = set()
    response_turns = set()
    real_cloud_turns = set()
    real_response_turns = set()
    real_turns_with_audio = set()
    for row in rows:
        try:
            contexts = json.loads(row.get("turn_context_json") or "[]")
        except json.JSONDecodeError:
            contexts = []
        for item in contexts:
            turn_id = item.get("turn_id")
            is_real = item.get("data_class", "real") == "real"
            if turn_id and is_real:
                real_turns_with_audio.add(turn_id)
            if item.get("cloud_transcript"):
                cloud_turns.add(turn_id)
                if is_real:
                    real_cloud_turns.add(turn_id)
            if item.get("assistant_response"):
                response_turns.add(turn_id)
                if is_real:
                    real_response_turns.add(turn_id)
    summary = {
        "roots": [str(p.resolve()) for p in roots], "context_sources": [str(p) for p in context_sources],
        "files": len(rows), "bytes": sum(int(r.get("bytes") or 0) for r in rows),
        "readable_files": sum(bool(r.get("readable")) for r in rows),
        "unreadable_files": sum(not bool(r.get("readable")) for r in rows),
        "unique_file_contents": len({r.get("content_sha256") for r in rows if r.get("content_sha256")}),
        "exact_duplicate_files": sum(bool(r.get("duplicate_of")) for r in rows),
        "independent_original_recordings_by_exact_content": len({r.get("content_sha256") for r in original_rows}),
        "independent_original_duration_ms_exact_dedup": sum(float(r.get("duration_ms") or 0) for r in original_rows),
        "real_independent_original_recordings_by_exact_content": len({r.get("content_sha256") for r in real_original_rows}),
        "real_independent_original_duration_ms_exact_dedup": sum(float(r.get("duration_ms") or 0) for r in real_original_rows),
        "recent_exact_turn_slice_assets_not_counted_in_independent_duration": sum(bool(r.get("recent_exact_slice")) for r in rows),
        "exact_turn_audio_assets": sum(any(x.get("audio_scope") == "exact_turn" for x in json.loads(r.get("turn_context_json") or "[]")) for r in rows),
        "exact_turn_raw_recordings_all_classes": len(exact_raw_by_source),
        "exact_turn_raw_proc_pairs_all_classes": len(set(exact_raw_by_source) & exact_pair_sources),
        "real_exact_turn_raw_recordings": len(real_exact_raw_by_source),
        "real_exact_turn_raw_proc_pairs": len(set(real_exact_raw_by_source) & exact_pair_sources),
        "audio_inject_exact_turn_raw_proc_pairs": sum(
            source in exact_pair_sources and any(
                x.get("data_class") == "audio_inject"
                for x in json.loads(row.get("turn_context_json") or "[]"))
            for source, row in exact_raw_by_source.items()),
        "raw_proc_source_pairs": sum({"raw", "proc_attempted_upload"}.issubset(roles) for roles in pair_groups.values()),
        "turns_with_audio_path_all_classes": len(paired_turn_ids),
        "turns_with_cloud_transcript_and_audio_all_classes": len(cloud_turns),
        "turns_with_assistant_response_and_audio_all_classes": len(response_turns),
        "real_turns_with_audio_path": len(real_turns_with_audio),
        "real_turns_with_cloud_transcript_and_audio": len(real_cloud_turns),
        "real_turns_with_assistant_response_and_audio": len(real_response_turns),
        "files_with_reliable_human_reference": sum(bool(r.get("has_reliable_human_reference")) for r in rows),
        "retained_rejected_or_weak_segments": sum(r.get("role") == "raw" and r.get("source_id", "").startswith("seg_") for r in rows),
        "valid_speech_duration_ms": None, "similarity_duplicate_groups": None,
        "notes": [
            "有效人声总时长由Silero VAD阶段计算；音频相似性去重由质量阶段的PCM指纹完成。",
            "proc_attempted_upload仅表示提交给provider，不证明WebSocket或云端实际接收。",
            "session_concatenated音频包含多轮，不可冒充单轮精确对照。",
            "无.reference.txt或可靠参考字段的数据不用于真人CER统计。",
            "原始文件只读，未修改、移动或删除。",
        ],
    }
    write_csv(output / "asset_inventory.csv", rows)
    write_json(output / "asset_summary.json", summary)
    return rows, summary
