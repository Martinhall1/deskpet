#!/usr/bin/env python3
"""Phase 10.8 close_bi 物理复现与逐轮证据导出；仅 Mock/diag，不连接真实云端。"""
import argparse
import hashlib
import json
import math
import re
from pathlib import Path
import struct
import subprocess
import sys
import time
import wave

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
TOOLS = ROOT / "tools"
for path in (TOOLS, TOOLS / "phase92", TOOLS / "phase94", TOOLS / "phase96", TOOLS / "phase99"):
    sys.path.insert(0, str(path))
from common import require_target, run  # noqa: E402
import phase5_tests as p5  # noqa: E402
import p941_echo_accept as cap  # noqa: E402
import p965_physical as phy  # noqa: E402
import p990_accept as base  # noqa: E402
import p991_physical as physical  # noqa: E402

OUT = TOOLS / "output" / "p108" / "close_physical"
RAW = TOOLS / "output" / "raw"
CLOSE_TEXT = {"close_bi": "闭嘴", "close_bie": "别说了"}
NEUTRAL_TEXT = "这是一段用于验证播放期间关闭口令的测试回答，不包含任何关闭指令。"
SELF_CLOSE_TEXT = "你可以说闭嘴，但这是在复述一个口令，不是真的让你闭嘴，也不是让你别说了。"
ORDINARY_TEXT = "我们明天早上一起去吃早餐吧"


def dbg(adb, serial, command, wait=30):
    return physical.dbg(adb, serial, command, wait)


def state(adb, serial):
    return dbg(adb, serial, "voice state", 15).get("session", {})


def write_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def wav_info(path):
    with wave.open(str(path), "rb") as handle:
        rate = handle.getframerate()
        channels = handle.getnchannels()
        width = handle.getsampwidth()
        frames = handle.getnframes()
        pcm = handle.readframes(frames)
    info = {
        "path": str(path), "sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
        "bytes": path.stat().st_size, "sample_rate": rate, "channels": channels,
        "sample_width": width, "frames": frames, "duration_ms": round(frames * 1000 / rate),
    }
    if channels == 1 and width == 2 and pcm:
        values = struct.unpack("<" + "h" * (len(pcm) // 2), pcm)
        info["peak"] = max(abs(v) for v in values)
        info["rms"] = round(math.sqrt(sum(v * v for v in values) / len(values)), 3)
    return info


def scale_wav(source, gain_db):
    source = Path(source)
    if abs(gain_db) < 1e-9:
        return source
    target = source.with_name(f"{source.stem}_gain_{gain_db:+.1f}dB.wav")
    factor = math.pow(10.0, gain_db / 20.0)
    with wave.open(str(source), "rb") as handle:
        params = handle.getparams()
        raw = handle.readframes(handle.getnframes())
    values = struct.unpack("<" + "h" * (len(raw) // 2), raw)
    scaled = [max(-32768, min(32767, int(round(value * factor)))) for value in values]
    with wave.open(str(target), "wb") as handle:
        handle.setparams(params)
        handle.writeframes(struct.pack("<" + "h" * len(scaled), *scaled))
    return target


def repeat_wav(source, count):
    if count <= 1:
        return Path(source)
    target = base.MAT / f"self_neutral_x{count}.wav"
    with wave.open(str(source), "rb") as handle:
        params = handle.getparams()
        pcm = handle.readframes(handle.getnframes())
    with wave.open(str(target), "wb") as handle:
        handle.setparams(params)
        handle.writeframes(pcm * count)
    return target


def pull(adb, serial, remote, local):
    local.parent.mkdir(parents=True, exist_ok=True)
    result = subprocess.run([adb, "-s", serial, "pull", remote, str(local)],
                            capture_output=True, timeout=120)
    if result.returncode != 0 or not local.is_file():
        raise RuntimeError(f"pull failed: {remote}: {result.stderr.decode('utf-8', 'replace')[-200:]}")
    return str(local)


def export_latest(adb, serial, directory):
    result = dbg(adb, serial, "capture latest", 20)
    write_json(directory / "capture_latest_result.json", result)
    if not result.get("ok"):
        return result
    pull(adb, serial, result["path"], directory / "diagnostic.json")
    root = result.get("root") or f"/sdcard/Android/data/{p5.PKG}/files/captures"
    timeline = result.get("timeline") or {}
    if timeline.get("exists"):
        pull(adb, serial, root + "/" + timeline["relative_path"], directory / "frames.jsonl")
    return result


def capture_snapshot(adb, serial):
    files = sorted([list(item) for item in cap.list_caps(adb, serial)])
    status = dbg(adb, serial, "capture state", 15)
    return {"files": files, "count": len(files), "status": status}


def media_volume(adb, serial):
    result = cap.sh(adb, serial, ["cmd", "media_session", "volume", "--get"], timeout=15)
    return (result.stdout or result.stderr or "").strip()


def music_volume(adb, serial):
    result = cap.sh(adb, serial, ["cmd", "media_session", "volume", "--stream", "3", "--get"], timeout=15)
    text = (result.stdout or result.stderr or "").strip()
    match = re.search(r"volume is (\d+) in range \[0\.\.(\d+)\]", text)
    return {"current": int(match.group(1)), "max": int(match.group(2)), "raw": text} if match else {"raw": text}


def adjust_music_volume(adb, serial, target):
    before = music_volume(adb, serial)
    if "current" not in before:
        return {"ok": False, "target": target, "before": before, "error": "volume_unavailable"}
    current = before["current"]
    target = max(0, min(before["max"], target))
    key = "25" if target < current else "24"
    steps = abs(target - current)
    for _ in range(steps):
        cap.sh(adb, serial, ["input", "keyevent", key], timeout=15)
        time.sleep(0.06)
    time.sleep(0.25)
    after = music_volume(adb, serial)
    return {"ok": after.get("current") == target, "target": target, "before": before,
            "after": after, "steps": steps, "method": "playback_active_volume_keys"}


def restore_music_volume(adb, serial, target, neutral):
    current = music_volume(adb, serial)
    if current.get("current") == target:
        return {"ok": True, "already": True, "volume": current}
    physical.diag_start(adb, serial, Path(neutral), 6000)
    physical.wait_session(adb, serial, lambda s: s.get("playing") is True, 6)
    result = adjust_music_volume(adb, serial, target)
    dbg(adb, serial, "voice stop", 20)
    physical.wait_session(adb, serial, lambda s: s.get("state") in ("IDLE", "LOCAL_LISTENING"), 6)
    return result


def filtered_lines(text):
    keys = ("PLAYBACK_CLOSE", "WAKE_SHARED", "KWS_FILE", "MIC_PEAK", "MIC_SILENT",
            "AUDIO_RELEASED", "AUDIO_FOCUS", "T15_", "T16_", "MOCK_ROUND", "SESSION_STOP")
    return "\n".join(line for line in text.splitlines() if any(key in line for key in keys)) + "\n"


def analyze_frame_input(directory, raw_path, http_hit, source_duration_ms):
    frames_path = directory / "frames.jsonl"
    diagnostic_path = directory / "diagnostic.json"
    if not frames_path.is_file() or not diagnostic_path.is_file() or not raw_path:
        return {"available": False}
    frames = [json.loads(line) for line in frames_path.read_text(encoding="utf-8").splitlines() if line.strip()]
    processed = [frame for frame in frames if frame.get("stage") == "processed"]
    selected = [frame for frame in processed if frame.get("playing") is True]
    with wave.open(str(raw_path), "rb") as handle:
        params = handle.getparams()
        pcm = handle.readframes(handle.getnframes())
    chunks = []
    for frame in selected:
        start = frame["pcm_start_sample"] * 2
        chunks.append(pcm[start:start + frame["sample_count"] * 2])
    kws_path = directory / "kws_input_playing_only.wav"
    with wave.open(str(kws_path), "wb") as handle:
        handle.setparams(params)
        handle.writeframes(b"".join(chunks))
    diagnostic = json.loads(diagnostic_path.read_text(encoding="utf-8"))
    starts = []
    for event in diagnostic.get("events_desc", []):
        if event.get("name") == "T15_AUDIO_TRACK_WRITE":
            data = json.loads(event.get("data") or "{}")
            if "event_mono_ms" in data:
                starts.append({"wall_ms": event.get("ts"), "mono_ms": data["event_mono_ms"],
                               "response_seq": data.get("response_seq")})
    first_mono = processed[0]["event_mono_ms"]
    runs = []
    start = previous = None
    for frame in processed + [None]:
        if frame is not None and frame.get("playing") is True:
            if start is None:
                start = frame
            previous = frame
        elif start is not None:
            runs.append({"start_mono": start["event_mono_ms"],
                         "end_mono": previous["event_mono_ms"] + previous["sample_count"] // 16,
                         "start_ms_from_capture": start["event_mono_ms"] - first_mono,
                         "end_ms_from_capture": previous["event_mono_ms"] + previous["sample_count"] // 16 - first_mono,
                         "frames": previous["frame_sequence"] - start["frame_sequence"] + 1})
            start = previous = None
    timing = {"available": bool(starts and http_hit), "note": "以HTTP GET近似物理口令起点，非人耳可闻T0"}
    if starts and http_hit:
        offset = starts[0]["wall_ms"] - starts[0]["mono_ms"]
        http_mono = http_hit["ts"] - offset
        end_mono = http_mono + source_duration_ms
        coverage = sum(max(0, min(end_mono, row["end_mono"]) - max(http_mono, row["start_mono"])) for row in runs)
        timing.update({"http_mono": http_mono, "http_ms_from_capture": http_mono - first_mono,
                       "http_while_playing": any(row["start_mono"] <= http_mono < row["end_mono"] for row in runs),
                       "estimated_source_playing_coverage_ms": coverage,
                       "estimated_source_playing_coverage_ratio": round(coverage / max(1, source_duration_ms), 3),
                       "play_starts": sorted(starts, key=lambda row: row["mono_ms"])})
    result = {"kws_input": {"path": str(kws_path), "frames": len(selected),
                            "bytes": sum(len(chunk) for chunk in chunks),
                            "ordered_samples": all(a["pcm_start_sample"] <= b["pcm_start_sample"] for a, b in zip(selected, selected[1:]))},
              "playing_runs": runs, "physical_timing": timing}
    write_json(directory / "frame_input_evidence.json", result)
    return result


def run_close_round(adb, serial, http, directory, clip="close_bi", speaker_volume=45,
                    source_path=None, neutral_path=None, neutral_text=NEUTRAL_TEXT, phone_volume=-1,
                    scenario="external", reference_text=None, timeout_s=18):
    directory.mkdir(parents=True, exist_ok=True)
    cap.logcat_clear(adb, serial)
    before = capture_snapshot(adb, serial)
    write_json(directory / "capture_before.json", before)
    source = Path(source_path) if source_path else base.MAT / f"{clip}.wav"
    neutral = Path(neutral_path) if neutral_path else base.synth("self_neutral", NEUTRAL_TEXT, 0)
    write_json(directory / "materials.json", {
        "clip": clip, "scenario": scenario, "reference_text": reference_text or CLOSE_TEXT.get(clip, ""), "source": wav_info(source),
        "neutral_reference_text": neutral_text, "neutral": wav_info(neutral),
        "speaker_volume": speaker_volume, "phone_media_volume": media_volume(adb, serial),
        "phone_output_gain": dbg(adb, serial, "devconfig get output_gain", 10),
        "audio_diag_before": dbg(adb, serial, "audio diag", 15),
    })
    started_wall_ms = int(time.time() * 1000)
    started_mono = time.monotonic()
    diag_result, initial = physical.diag_start(adb, serial, neutral, 30000, reply_text=neutral_text)
    volume_adjust = adjust_music_volume(adb, serial, phone_volume) if phone_volume >= 0 else {"ok": True, "skipped": True}
    preplay = physical.wait_session(
        adb, serial,
        lambda s: s.get("playing") is True and s.get("playback_close_fed_ms", 0) >= 1500,
        8,
    )
    states = [{"t_ms": 0, "phase": "initial", "state": initial},
              {"t_ms": round((time.monotonic() - started_mono) * 1000), "phase": "preplay", "state": preplay}]
    hits_before = len(http.hits)
    play_request_start_wall_ms = int(time.time() * 1000)
    play_request_start_mono = time.monotonic()
    play_error = ""
    try:
        physical.play_file(http, source)
    except Exception as exc:  # 保留失败轮，不伪装成有效物理播放
        play_error = f"{type(exc).__name__}: {exc}"
    play_request_end_wall_ms = int(time.time() * 1000)
    deadline = time.monotonic() + timeout_s
    final = preplay
    while time.monotonic() < deadline:
        final = state(adb, serial)
        states.append({"t_ms": round((time.monotonic() - started_mono) * 1000),
                       "phase": "after_physical_play", "state": final})
        if final.get("quiet_mode") is True and final.get("quiet_listening") is True and not final.get("playing"):
            break
        if play_error:
            break
        time.sleep(0.45)
    ended_wall_ms = int(time.time() * 1000)
    dbg(adb, serial, "voice quiet off", 15)
    dbg(adb, serial, "voice stop", 20)
    physical.wait_session(adb, serial, lambda s: s.get("state") in ("IDLE", "LOCAL_LISTENING"), 6)
    after = capture_snapshot(adb, serial)
    write_json(directory / "capture_after.json", after)
    before_set = {tuple(item) for item in before["files"]}
    new_caps = [item for item in after["files"] if tuple(item) not in before_set]
    pulled = []
    for day, name in new_caps:
        remote = f"{cap.CAP_REMOTE}/{day}/{name}"
        local = directory / "captures" / f"{day}_{name}"
        try:
            pull(adb, serial, remote, local)
            pulled.append({"day": day, "name": name, "remote": remote, "local": str(local),
                           "bytes": local.stat().st_size})
        except Exception as exc:
            pulled.append({"day": day, "name": name, "remote": remote, "error": str(exc)})
    latest = export_latest(adb, serial, directory)
    http_hits = http.hits[hits_before:]
    raw_item = next((item for item in pulled if item["name"].endswith("_raw.wav") and "local" in item), None)
    frame_evidence = analyze_frame_input(directory, Path(raw_item["local"]) if raw_item else None,
                                         http_hits[0] if http_hits else None, wav_info(source)["duration_ms"])
    kws_input_feed = None
    if frame_evidence.get("kws_input", {}).get("frames", 0) > 0:
        kws_path = frame_evidence["kws_input"]["path"]
        remote = p5.push_wav(adb, serial, kws_path)
        kws_input_feed = dbg(adb, serial, f"playback close feed {remote} 640", 90)
    detections = []
    for item in pulled:
        if "local" not in item or not (item["name"].endswith("_raw.wav") or item["name"].endswith("_proc.wav")):
            continue
        detected = dbg(adb, serial, f"playback close detect {item['remote']}", 90)
        detections.append({"capture": item["name"], "result": detected})
    log_text = cap.logcat_dump(adb, serial)
    RAW.mkdir(parents=True, exist_ok=True)
    raw_log = RAW / f"p108_{directory.parent.name}_{directory.name}_logcat.log"
    raw_log.write_text(log_text, encoding="utf-8")
    (directory / "key_logcat.log").write_text(filtered_lines(log_text), encoding="utf-8")
    raw_hit_pass = bool(final.get("quiet_mode") is True and final.get("playback_close_hits", 0) > 0)
    http_valid = any(hit.get("status") == 200 and hit.get("bytes") == source.stat().st_size for hit in http_hits)
    first_hit_state = next((item for item in states if item["state"].get("playback_close_hits", 0) > 0), None)
    hit_latency = None
    if first_hit_state and http_hits:
        hit_wall = started_wall_ms + first_hit_state["t_ms"]
        hit_latency = hit_wall - http_hits[0]["ts"]
    hit_timing = {"hit_latency_from_http_ms": hit_latency, "valid_window_ms": [0, 4000],
                  "timing_valid": hit_latency is not None and 0 <= hit_latency <= 4000,
                  "note": "HTTP GET非可闻T0；4s为宽松有效性窗口，窗外命中保留但不计目标召回"}
    if scenario in ("external", "negative_speech", "background_news") and not http_valid:
        outcome_pass = None
    elif scenario == "external":
        outcome_pass = raw_hit_pass and hit_timing["timing_valid"]
    else:
        outcome_pass = bool(final.get("quiet_mode") is not True and final.get("playback_close_hits", 0) == 0)
    report = {
        "clip": clip, "scenario": scenario, "reference_text": reference_text or CLOSE_TEXT.get(clip, ""), "speaker_volume": speaker_volume,
        "started_wall_ms": started_wall_ms, "ended_wall_ms": ended_wall_ms,
        "diag_result": diag_result, "initial_state": initial, "preplay_state": preplay,
        "volume_adjust": volume_adjust,
        "final_state": final, "states": states, "new_captures": pulled,
        "capture_latest_session_id": latest.get("session_id"), "offline_close_detections": detections,
        "frame_input_evidence": frame_evidence, "kws_input_feed_20ms": kws_input_feed,
        "physical_play": {
            "request_start_wall_ms": play_request_start_wall_ms,
            "request_end_wall_ms": play_request_end_wall_ms,
            "request_duration_ms": play_request_end_wall_ms - play_request_start_wall_ms,
            "source_duration_ms": wav_info(source)["duration_ms"], "error": play_error, "valid_trial": http_valid,
            "http_hits": http_hits,
            "t0_note": "request_start/HTTP拉流仅证明播放调用与拉流，不冒充人耳可闻T0",
        },
        "raw_logcat": str(raw_log), "raw_hit_pass": raw_hit_pass, "hit_timing": hit_timing,
        "pass": outcome_pass,
        "text_reject_branch_tested": final.get("playback_close_text_rejected", 0) > 0,
        "ncc_evaluated": final.get("playback_close_candidates", 0) > 0,
        "ncc_branch_tested": final.get("playback_close_echo_rejected", 0) > 0,
    }
    write_json(directory / "round.json", report)
    print(json.dumps({"round": directory.name, "pass": report["pass"],
                      "playing": final.get("playing"), "ready": final.get("playback_close_ready"),
                      "active": final.get("playback_close_active"),
                      "fed_ms": final.get("playback_close_fed_ms"),
                      "candidates": final.get("playback_close_candidates"),
                      "hits": final.get("playback_close_hits"),
                      "rejected": final.get("playback_close_echo_rejected"),
                      "deferred": final.get("playback_close_deferred"),
                      "kws_input_feed_20ms": (kws_input_feed or {}).get("keyword"),
                      "http_while_playing": frame_evidence.get("physical_timing", {}).get("http_while_playing"),
                      "source_playing_coverage": frame_evidence.get("physical_timing", {}).get("estimated_source_playing_coverage_ratio"),
                      "captures": [item["name"] for item in pulled],
                      "offline": detections}, ensure_ascii=False), flush=True)
    return report


def run_feed_frame_diagnostics(adb, serial, run_dir):
    run_dir = Path(run_dir)
    targets = []
    first_materials = json.loads((run_dir / "round_1" / "materials.json").read_text(encoding="utf-8"))
    source = Path(first_materials["source"]["path"])
    targets.append({"name": "source_close_bi", "local": str(source),
                    "remote": p5.push_wav(adb, serial, str(source))})
    for directory in sorted(run_dir.glob("round_*")):
        report = json.loads((directory / "round.json").read_text(encoding="utf-8"))
        kws_input = directory / "kws_input_playing_only.wav"
        if kws_input.is_file():
            targets.append({"name": directory.name + "_kws_input_playing_only.wav", "local": str(kws_input),
                            "remote": p5.push_wav(adb, serial, str(kws_input))})
        for item in report.get("new_captures", []):
            if item.get("remote") and (item["name"].endswith("_raw.wav") or item["name"].endswith("_proc.wav")):
                targets.append({"name": directory.name + "_" + item["name"], "remote": item["remote"]})
    rows = []
    for item in targets:
        row = dict(item)
        row["detect_100ms"] = dbg(adb, serial, f"playback close detect {item['remote']}", 90)
        row["feed_20ms"] = dbg(adb, serial, f"playback close feed {item['remote']} 640", 90)
        row["feed_100ms"] = dbg(adb, serial, f"playback close feed {item['remote']} 3200", 90)
        rows.append(row)
        print(json.dumps({"name": item["name"],
                          "detect_100ms": row["detect_100ms"].get("keyword"),
                          "feed_20ms": row["feed_20ms"].get("keyword"),
                          "feed_100ms": row["feed_100ms"].get("keyword")}, ensure_ascii=False), flush=True)
    result = {"target": "vivo", "paid_api": False, "rows": rows,
              "scope": "完整 raw/proc 与 playing=true 精确 KWS 输入的离线对照，不替代实时物理判定"}
    write_json(run_dir / "feed_frame_diagnosis.json", result)
    return result


def audit_existing_runs():
    rows = []
    for summary_path in sorted(OUT.glob("*/summary.json")):
        directory = summary_path.parent
        summary = json.loads(summary_path.read_text(encoding="utf-8"))
        for index, summary_round in enumerate(summary.get("rounds", []), 1):
            round_path = directory / f"round_{index}" / "round.json"
            if not round_path.is_file():
                continue
            report = json.loads(round_path.read_text(encoding="utf-8"))
            scenario = report.get("scenario", summary.get("scenario", "external"))
            final = report.get("final_state", {})
            raw_hit = bool(final.get("quiet_mode") is True and final.get("playback_close_hits", 0) > 0)
            http_hits = report.get("physical_play", {}).get("http_hits", [])
            source_path = Path(json.loads((round_path.parent / "materials.json").read_text(encoding="utf-8"))["source"]["path"])
            http_valid = any(hit.get("status") == 200 and source_path.is_file()
                             and hit.get("bytes") == source_path.stat().st_size for hit in http_hits)
            first_hit = next((item for item in report.get("states", [])
                              if item.get("state", {}).get("playback_close_hits", 0) > 0), None)
            latency = None
            if first_hit and http_hits:
                latency = report["started_wall_ms"] + first_hit["t_ms"] - http_hits[0]["ts"]
            reason = "pass"
            if scenario == "external":
                if not http_valid:
                    outcome, reason = None, "no_http_pull"
                elif not raw_hit:
                    outcome, reason = False, "miss"
                elif latency is None:
                    outcome, reason = False, "missing_hit_timestamp"
                elif not 0 <= latency <= 4000:
                    outcome, reason = False, "late_or_early_hit"
                else:
                    outcome = True
            elif scenario == "self_replay":
                materials = json.loads((round_path.parent / "materials.json").read_text(encoding="utf-8"))
                consistent = (materials.get("neutral", {}).get("path", "").endswith("p108_self_close.wav")
                              and materials.get("neutral_reference_text") == SELF_CLOSE_TEXT)
                outcome = bool(final.get("quiet_mode") is not True and final.get("playback_close_hits", 0) == 0) if consistent else None
                reason = "pass" if outcome is True else ("self_replay_accepted" if outcome is False else "reference_text_mismatch")
            else:
                outcome = None if not http_valid else bool(final.get("quiet_mode") is not True and final.get("playback_close_hits", 0) == 0)
                reason = "pass" if outcome is True else ("false_close" if outcome is False else "no_http_pull")
            timing = report.get("frame_input_evidence", {}).get("physical_timing", {})
            rows.append({"run": directory.name, "round": index, "scenario": scenario,
                         "clip": report.get("clip"), "pass": outcome, "reason": reason,
                         "raw_hit": raw_hit, "http_valid": http_valid, "hit_latency_from_http_ms": latency,
                         "http_while_playing": timing.get("http_while_playing"),
                         "source_playing_coverage": timing.get("estimated_source_playing_coverage_ratio"),
                         "fed_ms": final.get("playback_close_fed_ms"),
                         "candidates": final.get("playback_close_candidates"), "hits": final.get("playback_close_hits"),
                         "echo_rejected": final.get("playback_close_echo_rejected"),
                         "text_rejected": final.get("playback_close_text_rejected"),
                         "text_branch_tested": final.get("playback_close_text_rejected", 0) > 0,
                         "ncc_reject_branch_tested": final.get("playback_close_echo_rejected", 0) > 0,
                         "round_path": str(round_path)})
    grouped = {}
    for row in rows:
        group = grouped.setdefault(row["run"], {"total": 0, "pass": 0, "fail": 0, "not_tested": 0,
                                                "raw_hits": 0, "late_or_early_hits": 0})
        group["total"] += 1
        group["raw_hits"] += int(row["raw_hit"])
        group["late_or_early_hits"] += int(row["reason"] == "late_or_early_hit")
        if row["pass"] is True:
            group["pass"] += 1
        elif row["pass"] is None:
            group["not_tested"] += 1
        else:
            group["fail"] += 1
    result = {"target": "vivo", "paid_api": False,
              "timing_rule": "外部正词仅HTTP GET后0..4000ms命中计目标召回；窗外原始命中保留但不计PASS",
              "groups": grouped, "rows": rows}
    write_json(OUT / "physical_audit.json", result)
    return result


def run_close_gain_diagnostics(adb, serial):
    rows = []
    selected = []
    for directory in sorted(OUT.iterdir()):
        if not directory.is_dir():
            continue
        if "phone15_close_bi" in directory.name or directory.name.startswith("final_phone") and "close_bi" in directory.name:
            selected.extend(sorted(directory.glob("round_*")))
    for directory in selected:
        report_path = directory / "round.json"
        positive = directory / "kws_input_playing_only.wav"
        if not report_path.is_file() or not positive.is_file():
            continue
        report = json.loads(report_path.read_text(encoding="utf-8"))
        frames_path = directory / "frames.jsonl"
        frames = [json.loads(line) for line in frames_path.read_text(encoding="utf-8").splitlines() if line.strip()] if frames_path.is_file() else []
        playing = [frame for frame in frames if frame.get("stage") == "processed" and frame.get("playing") is True]
        http_mono = report.get("frame_input_evidence", {}).get("physical_timing", {}).get("http_mono")
        pre_count = len([frame for frame in playing if http_mono is not None and frame["event_mono_ms"] < http_mono])
        negative = directory / "kws_negative_precommand.wav"
        if not negative.is_file() and frames_path.is_file():
            http_mono = report.get("frame_input_evidence", {}).get("physical_timing", {}).get("http_mono")
            raw_item = next((item for item in report.get("new_captures", []) if item["name"].endswith("_raw.wav") and "local" in item), None)
            if http_mono is not None and raw_item:
                pre_count = len([frame for frame in playing if frame["event_mono_ms"] < http_mono])
                with wave.open(raw_item["local"], "rb") as handle:
                    params = handle.getparams()
                    pcm = handle.readframes(handle.getnframes())
                chunks = []
                for frame in playing[:pre_count]:
                    start = frame["pcm_start_sample"] * 2
                    chunks.append(pcm[start:start + frame["sample_count"] * 2])
                with wave.open(str(negative), "wb") as handle:
                    handle.setparams(params)
                    handle.writeframes(b"".join(chunks))
        timing = report.get("frame_input_evidence", {}).get("physical_timing", {})
        onset = timing.get("http_ms_from_capture", 0) - report.get("frame_input_evidence", {}).get("playing_runs", [{}])[0].get("start_ms_from_capture", 0)
        raw_item = next((item for item in report.get("new_captures", []) if item["name"].endswith("_raw.wav") and "local" in item), None)
        proc_item = next((item for item in report.get("new_captures", []) if item["name"].endswith("_proc.wav") and "local" in item), None)
        raw_proc_equal = None
        proc_positive = directory / "kws_input_playing_only_proc.wav"
        proc_negative = directory / "kws_negative_precommand_proc.wav"
        if raw_item and proc_item:
            raw_proc_equal = Path(raw_item["local"]).read_bytes() == Path(proc_item["local"]).read_bytes()
            with wave.open(proc_item["local"], "rb") as handle:
                proc_params = handle.getparams()
                proc_pcm = handle.readframes(handle.getnframes())
            for path, selected_frames in ((proc_positive, playing), (proc_negative, playing[:pre_count])):
                chunks = []
                for frame in selected_frames:
                    start = frame["pcm_start_sample"] * 2
                    chunks.append(proc_pcm[start:start + frame["sample_count"] * 2])
                with wave.open(str(path), "wb") as handle:
                    handle.setparams(proc_params)
                    handle.writeframes(b"".join(chunks))
        cases = [("positive", "raw", positive, (0.0, 3.0, 6.0)),
                 ("negative", "raw", negative, (0.0, 3.0, 6.0)),
                 ("positive", "proc", proc_positive, (0.0,)),
                 ("negative", "proc", proc_negative, (0.0,))]
        for kind, stream, source, gains in cases:
            if not source.is_file():
                continue
            for gain_db in gains:
                variant = scale_wav(source, gain_db)
                remote = p5.push_wav(adb, serial, str(variant))
                result = dbg(adb, serial, f"playback close feed {remote} 640", 90)
                hit_ms = result.get("first_hit_ms", 0)
                expected = bool(result.get("keyword")) and onset + 200 <= hit_ms <= onset + 2200
                false_hit = bool(result.get("keyword")) and (kind == "negative" or not expected)
                rows.append({"run": directory.parent.name, "round": directory.name, "kind": kind, "stream": stream,
                             "gain_db": gain_db, "source": str(source), "variant": str(variant),
                             "result": result, "expected_hit": expected, "false_hit": false_hit,
                             "expected_window_ms": [onset + 200, onset + 2200], "raw_proc_equal": raw_proc_equal,
                             "playing_raw_proc_equal": proc_positive.is_file() and positive.read_bytes() == proc_positive.read_bytes(),
                             "raw_proc_semantics": "raw=软件AGC前原始采集；proc=软件AGC后；生产close当前喂raw"})
                print("CLOSE_GAIN", directory.parent.name, directory.name, kind, stream, gain_db,
                      result.get("keyword"), hit_ms, "expected", expected, "false", false_hit, flush=True)
    aggregate = {}
    for stream, gain_db in (("raw", 0.0), ("raw", 3.0), ("raw", 6.0), ("proc", 0.0)):
        selected_rows = [row for row in rows if row["gain_db"] == gain_db and row["stream"] == stream]
        positives = [row for row in selected_rows if row["kind"] == "positive"]
        negatives = [row for row in selected_rows if row["kind"] == "negative"]
        aggregate[stream + ":" + str(gain_db)] = {"expected_hits": sum(row["expected_hit"] for row in positives),
            "positive_total": len(positives), "positive_false_outside": sum(row["false_hit"] for row in positives),
            "negative_false_hits": sum(row["false_hit"] for row in negatives), "negative_total": len(negatives)}
    result = {"target": "vivo", "paid_api": False, "offline_only": True,
              "scope": "实际选中既有close样本；本次运行仅phone15高音量6份",
              "note": "数字增益只用于诊断；只有正负同时改善才可进入物理试验", "aggregate": aggregate, "rows": rows}
    write_json(OUT / "close_gain_diagnostics.json", result)
    print("CLOSE_GAIN_SUMMARY", json.dumps(aggregate, ensure_ascii=False), flush=True)
    return result


def run_fifo_probe(adb, serial):
    out = TOOLS / "output" / "p108" / "fifo" / time.strftime("%Y%m%d_%H%M%S")
    out.mkdir(parents=True, exist_ok=True)
    samples = []
    result = {"target": "vivo", "paid_api": False, "requested_hold_ms": 3000}
    try:
        cap.logcat_clear(adb, serial)
        for command in ("voice quiet off", "voice stop", "voice capture on", "capture diag on",
                        "audio profile natural_mic", "interrupt mode stable"):
            dbg(adb, serial, command, 20)
        result["start"] = dbg(adb, serial, "voice diag natural_mic 15000 silent", 20)
        physical.wait_session(adb, serial, lambda s: s.get("state") == "LISTENING" and s.get("uplink", {}).get("accepted_frames", 0) > 0, 8)
        result["before_hold"] = state(adb, serial)
        result["hold"] = dbg(adb, serial, "voice uplinkhold on", 15)
        hold_start = time.monotonic()
        time.sleep(2.0)
        held = state(adb, serial)
        samples.append({"elapsed_ms": round((time.monotonic() - hold_start) * 1000), "uplink": held.get("uplink", {})})
        result["held"] = held
        result["actual_hold_wall_ms"] = round((time.monotonic() - hold_start) * 1000)
        result["release"] = dbg(adb, serial, "voice uplinkhold off", 20)
        resumed = physical.wait_session(adb, serial, lambda s: s.get("uplink", {}).get("pending_ms", 1) == 0, 3)
        result["resumed"] = resumed
        recovery = result["release"].get("uplink", {})
        result["measurement"] = {
            "pending_ms_before_release": held.get("uplink", {}).get("pending_ms"),
            "pending_frames_before_release": held.get("uplink", {}).get("pending_frames"),
            "flush_last_lock_hold_ms": recovery.get("flush_last_duration_ns", 0) / 1e6,
            "flush_max_lock_hold_ms": recovery.get("flush_max_duration_ns", 0) / 1e6,
            "last_flush_accepted_frames": recovery.get("flush_last_accepted_frames"),
            "recovery_max_accepted_frames": recovery.get("recovery_max_accepted_frames"),
            "recovery_max_accepted_bytes": recovery.get("recovery_max_accepted_bytes"),
            "enqueued_during_recovery": recovery.get("recovery_enqueued_frames_total"),
            "dropped_during_recovery": recovery.get("recovery_dropped_frames_total"),
            "dropped_total_delta": recovery.get("dropped_frames", 0) - held.get("uplink", {}).get("dropped_frames", 0),
            "accepted_total_delta": recovery.get("accepted_frames", 0) - held.get("uplink", {}).get("accepted_frames", 0),
            "pending_ms_after_release": resumed.get("uplink", {}).get("pending_ms"),
            "semantics": "OrderedUplinkBuffer.flush @Synchronized 方法体；不含等待取锁，包含发送器本地入队及 afterAccept",
        }
        dropped_delta = result["measurement"]["dropped_total_delta"]
        dropped_ms_delta = recovery.get("pending_dropped_ms", 0) - held.get("uplink", {}).get("pending_dropped_ms", 0)
        result["measurement"]["drop_accounting_consistent"] = dropped_delta * 20 == dropped_ms_delta
        result["pass"] = bool(result["actual_hold_wall_ms"] <= 3000
                              and held.get("uplink", {}).get("pending_ms", 0) >= 1800
                              and resumed.get("uplink", {}).get("pending_ms", 1) == 0
                              and recovery.get("recovery_max_accepted_frames", 0) > 0
                              and result["measurement"]["drop_accounting_consistent"])
    except Exception as exc:
        result["pass"] = False
        result["error"] = f"{type(exc).__name__}: {exc}"
    finally:
        for command in ("voice uplinkhold off", "voice stop", "capture diag off", "wake on"):
            try:
                dbg(adb, serial, command, 20)
            except Exception:
                pass
        log_text = cap.logcat_dump(adb, serial)
        raw_path = RAW / f"p108_fifo_{out.name}_logcat.log"
        raw_path.write_text(log_text, encoding="utf-8")
        (out / "key_logcat.log").write_text("\n".join(line for line in log_text.splitlines()
            if any(key in line for key in ("UPLINK", "AUDIO_RELEASED", "PLAYBACK_CLOSE", "STATE "))) + "\n", encoding="utf-8")
        result["raw_logcat"] = str(raw_path)
        result["samples"] = samples
        result["final_state"] = state(adb, serial)
        write_json(out / "result.json", result)
    print(json.dumps({"saved": str(out), "pass": result.get("pass"),
                      "measurement": result.get("measurement"), "error": result.get("error")}, ensure_ascii=False))
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", required=True, choices=["vivo"])
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--clip", choices=list(CLOSE_TEXT), default="close_bi")
    parser.add_argument("--scenario", choices=["external", "self_replay", "negative_speech", "background_news"], default="external")
    parser.add_argument("--speaker-volume", type=int, default=45)
    parser.add_argument("--neutral-repeat", type=int, default=1, help="重复拼接中性回复，保证外部口令完整落在播放期")
    parser.add_argument("--source-gain-db", type=float, default=0.0, help="物理讲话源线性增益，保留原始素材")
    parser.add_argument("--phone-volume", type=int, default=-1, help="STREAM_MUSIC 0..15，在播放期用系统音量键设置")
    parser.add_argument("--label", default="baseline")
    parser.add_argument("--feed-check", help="仅对既有复现目录做离线分帧对照")
    parser.add_argument("--fifo-probe", action="store_true", help="一次最多3秒FIFO恢复与锁持有实测")
    parser.add_argument("--audit-existing", action="store_true", help="统一审计已保存的逐轮物理结果")
    parser.add_argument("--close-gain-check", action="store_true", help="既有实际close输入的0/+3/+6dB正负离线对照")
    args = parser.parse_args()
    adb, serial = require_target(args.target, None)
    p5.ensure_app(adb, serial)
    if args.audit_existing:
        result = audit_existing_runs()
        print(f"SAVED physical_audit.json rows={len(result['rows'])} groups={len(result['groups'])}")
        return 0
    if args.close_gain_check:
        result = run_close_gain_diagnostics(adb, serial)
        return 0 if result["rows"] else 1
    if args.fifo_probe:
        result = run_fifo_probe(adb, serial)
        return 0 if result.get("pass") else 1
    if args.feed_check:
        result = run_feed_frame_diagnostics(adb, serial, args.feed_check)
        print(f"SAVED feed_frame_diagnosis.json rows={len(result['rows'])}")
        return 0
    run_id = time.strftime("%Y%m%d_%H%M%S") + "_" + args.label
    out = OUT / run_id
    out.mkdir(parents=True, exist_ok=True)
    online, status, detail = phy.check_s12a()
    if online is not True:
        write_json(out / "summary.json", {"pass": None, "reason": f"{status}: {detail}", "target": "vivo"})
        print(f"NOT TESTED 小爱链路不可用: {status}: {detail}")
        return 2
    devices = phy.xc.mina("list").get("devices") or []
    original_volume = next((d.get("volume") for d in devices
                            if str(d.get("did_tail", "")).endswith(phy.S12A)), None)
    original_gain = dbg(adb, serial, "devconfig get output_gain", 10).get("value")
    original_phone_volume = music_volume(adb, serial)
    initial_cfg = dbg(adb, serial, "voice cfg", 20)
    for name, (text, rate) in base.CLOSE.items():
        base.synth(name, text, rate)
    ordinary = base.synth("ordinary_chat", ORDINARY_TEXT, 0)
    if args.scenario == "external":
        source = scale_wav(base.MAT / f"{args.clip}.wav", args.source_gain_db)
        neutral = repeat_wav(base.synth("self_neutral", NEUTRAL_TEXT, 0), max(1, args.neutral_repeat))
        neutral_text = " ".join([NEUTRAL_TEXT] * max(1, args.neutral_repeat))
        reference_text = CLOSE_TEXT[args.clip]
    elif args.scenario == "self_replay":
        neutral = base.synth("p108_self_close", SELF_CLOSE_TEXT, 0)
        neutral_text = SELF_CLOSE_TEXT
        source = scale_wav(ordinary, args.source_gain_db)
        reference_text = f"手机复述：{SELF_CLOSE_TEXT}；外部普通讲话：{ORDINARY_TEXT}"
    else:
        neutral = repeat_wav(base.synth("self_neutral", NEUTRAL_TEXT, 0), max(1, args.neutral_repeat))
        neutral_text = " ".join([NEUTRAL_TEXT] * max(1, args.neutral_repeat))
        source = scale_wav(ordinary if args.scenario == "negative_speech" else base.MAT / "news0.wav", args.source_gain_db)
        reference_text = ORDINARY_TEXT if args.scenario == "negative_speech" else "已有背景人声 news0.wav（参考逐字文本 UNKNOWN）"
    http = phy.HttpAudio(str(base.MAT), port=18819)
    http.start()
    rounds = []
    try:
        phy.xc.mina("volume", did_tail=phy.S12A, volume=args.speaker_volume)
        for command in ("voice quiet off", "voice stop", "voice capture on", "capture diag on",
                        "interrupt mode stable", "audio profile natural_mic"):
            dbg(adb, serial, command, 20)
        warmup = base.synth("speaker_warmup", "语音测试准备", 0)
        physical.diag_start(adb, serial, warmup, 6000)
        physical.play_file(http, warmup)
        time.sleep(physical.wav_seconds(warmup) + 1.0)
        dbg(adb, serial, "voice stop", 20)
        physical.wait_session(adb, serial, lambda s: s.get("state") in ("IDLE", "LOCAL_LISTENING"), 6)
        for index in range(1, args.rounds + 1):
            rounds.append(run_close_round(adb, serial, http, out / f"round_{index}", args.clip,
                                          args.speaker_volume, source_path=source, neutral_path=neutral, neutral_text=neutral_text,
                                          phone_volume=args.phone_volume, scenario=args.scenario, reference_text=reference_text))
            write_json(out / "summary.json", {
                "target": "vivo", "label": args.label, "clip": args.clip, "scenario": args.scenario,
                "speaker_volume": args.speaker_volume, "source_gain_db": args.source_gain_db,
                "phone_volume": args.phone_volume, "phone_output_gain": original_gain,
                "paid_api": False, "completed": len(rounds), "requested": args.rounds,
                "pass_count": sum(1 for row in rounds if row.get("pass") is True),
                "not_tested_count": sum(1 for row in rounds if row.get("pass") is None),
                "rounds": [{"round": i + 1, "pass": row.get("pass"),
                            "fed_ms": row["final_state"].get("playback_close_fed_ms"),
                            "candidates": row["final_state"].get("playback_close_candidates"),
                            "hits": row["final_state"].get("playback_close_hits"),
                            "rejected": row["final_state"].get("playback_close_echo_rejected"),
                            "text_rejected": row["final_state"].get("playback_close_text_rejected"),
                            "text_reject_branch_tested": row.get("text_reject_branch_tested"),
                            "ncc_evaluated": row.get("ncc_evaluated"),
                            "ncc_branch_tested": row.get("ncc_branch_tested")}
                           for i, row in enumerate(rounds)],
            })
    finally:
        for command in ("voice quiet off", "voice stop", "capture diag off", "interrupt mode stable",
                        "audio profile natural_mic", f"voice followup {initial_cfg.get('follow_up', 15)}", "wake on"):
            try:
                dbg(adb, serial, command, 20)
            except Exception:
                pass
        if original_volume is not None:
            phy.xc.mina("volume", did_tail=phy.S12A, volume=int(original_volume))
        if args.phone_volume >= 0 and original_phone_volume.get("current") is not None:
            restore = restore_music_volume(adb, serial, original_phone_volume["current"], neutral)
            dbg(adb, serial, "wake on", 20)
            write_json(out / "phone_volume_restore.json", restore)
        http.stop()
        run([adb, "-s", serial, "shell", "rm", "-rf", base.DEV_DIR], timeout=20)
        write_json(out / "final_state.json", state(adb, serial))
    passed = sum(1 for row in rounds if row.get("pass"))
    print(f"SUMMARY {passed}/{len(rounds)} PASS saved={out}")
    return 0 if rounds and passed == len(rounds) else 1


if __name__ == "__main__":
    raise SystemExit(main())
