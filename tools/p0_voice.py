#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""语音全链路专项：真机现场保存与离线诊断（真实数据默认写仓库外）。"""
import argparse
import csv
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import subprocess
import sys
import time

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
sys.path.insert(0, str(TOOLS))
from common import require_target, run  # noqa: E402
import phase5_tests as p5  # noqa: E402

PKG = "com.deskpet.eyes"
EXTERNAL = f"/sdcard/Android/data/{PKG}/files"
DEFAULT_OUT = ROOT.parent / "22-手机宠物-data" / "voice_p0"


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2, default=str), encoding="utf-8")


def redact(text):
    text = re.sub(
        r'(?i)(api[_-]?key(?:_cipher)?|authorization|access[_-]?token|secret)(["\s:=]+)([^"<\s,}]+)',
        r'\1\2<REDACTED>', text or "",
    )
    return re.sub(
        r'(?i)(<string name="[^"]*(?:api[_-]?key|token|secret|authorization)[^"]*">).*?(</string>)',
        r'\1&lt;REDACTED&gt;\2', text,
    )


def scene(args):
    adb, serial = require_target(args.target, args.serial)
    stamp = time.strftime("%Y%m%d_%H%M%S")
    out = Path(args.output) / stamp if args.output else DEFAULT_OUT / stamp
    out.mkdir(parents=True, exist_ok=False)
    manifest = {
        "started_at": time.strftime("%Y-%m-%d %H:%M:%S"),
        "target": args.target,
        "device_fingerprint": hashlib.sha256(serial.encode()).hexdigest()[:16],
        "output": str(out), "operations": [], "warnings": [],
        "mutations": "仅 speaker backup/dump 生成诊断副本；未安装、重启、清日志或改业务数据",
    }

    def command(name, cmd, timeout=60, binary=False):
        dest = out / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        started = time.time()
        try:
            if binary:
                with open(dest, "wb") as fh:
                    p = subprocess.run(cmd, stdout=fh, stderr=subprocess.PIPE, timeout=timeout)
                stdout, stderr = "", p.stderr.decode("utf-8", errors="replace")
            else:
                p = subprocess.run(cmd, capture_output=True, text=True, errors="replace", timeout=timeout)
                stdout, stderr = p.stdout or "", p.stderr or ""
                dest.write_text(redact(stdout), encoding="utf-8", errors="replace")
            rec = {"name": name, "exit": p.returncode, "seconds": round(time.time() - started, 3),
                   "bytes": dest.stat().st_size if dest.exists() else 0}
            if p.returncode != 0:
                rec["stderr"] = redact(stderr)[-500:]
                manifest["warnings"].append(name)
            manifest["operations"].append(rec)
            return stdout
        except Exception as exc:
            manifest["operations"].append({"name": name, "error": type(exc).__name__})
            manifest["warnings"].append(name)
            return ""

    shell = lambda name, shell_args, timeout=60: command(
        name, [adb, "-s", serial, "shell"] + shell_args, timeout)
    shell_script = lambda name, script, timeout=60: command(
        name, [adb, "-s", serial, "shell", script], timeout)

    # 在任何诊断广播之前先保存原始日志、版本和进程现场。
    command("logcat/logcat_existing.txt", [adb, "-s", serial, "logcat", "-d", "-v", "threadtime"], 120)
    shell("device/package.txt", ["dumpsys", "package", PKG])
    shell("device/activity.txt", ["dumpsys", "activity", "activities"])
    shell("device/cpuinfo.txt", ["dumpsys", "cpuinfo"])
    shell("device/meminfo.txt", ["dumpsys", "meminfo", PKG])
    shell("device/gfxinfo.txt", ["dumpsys", "gfxinfo", PKG])
    shell("device/battery.txt", ["dumpsys", "battery"])
    shell("device/thermalservice.txt", ["dumpsys", "thermalservice"])
    shell("device/processes.txt", ["dumpsys", "activity", "processes"])
    pid = shell("device/pid.txt", ["pidof", PKG]).strip().split()
    if pid:
        shell("device/proc_status.txt", ["cat", f"/proc/{pid[0]}/status"])
        shell("device/proc_sched.txt", ["cat", f"/proc/{pid[0]}/sched"])
        shell_script("device/threads.txt", f"for t in /proc/{pid[0]}/task/*; do echo ===$t; cat $t/comm; cat $t/stat; done")
    shell("device/database_files.txt", ["run-as", PKG, "ls", "-la", "databases"])
    shell("device/shared_pref_files.txt", ["run-as", PKG, "ls", "-la", "shared_prefs"])

    debug_commands = {
        "voice_state": "voice state", "voice_uplink": "voice uplink",
        "voice_capture": "voice capture state", "devconfig_export": "devconfig export",
        "devconfig_list": "devconfig list", "wake_stats": "wake test stats",
        "speaker_state": "speaker state", "speaker_segments": "speaker seginfo",
        "speaker_backup": "speaker backup", "speaker_dump": "speaker dump",
        "capture_state": "capture state", "capture_export_1000": "capture export 1000",
        "capture_events_500": "capture events 500", "stats_export": "stats export",
        "stats_24h": "stats 24h", "stats_7d": "stats 7d",
    }
    for name, cmd in debug_commands.items():
        started = time.time()
        result = p5.debug_cmd(adb, serial, cmd, wait=90 if name == "capture_export_1000" else 20)
        write_json(out / "debug" / f"{name}.json", result)
        manifest["operations"].append({"name": f"debug/{name}", "seconds": round(time.time() - started, 3),
                                       "ok": not (isinstance(result, dict) and result.get("error") == "timeout")})

    # 保留 SQLite 主文件及 WAL/SHM；只复制，不覆盖设备原库。
    for db in ("deskpet_capture.db", "deskpet_stats.db", "deskpet_chat.db"):
        for suffix in ("", "-wal", "-shm"):
            remote = f"databases/{db}{suffix}"
            command(f"databases/{db}{suffix}", [adb, "-s", serial, "exec-out", "run-as", PKG, "cat", remote], 90, True)
    for pref in ("deskpet_voice.xml", "deskpet_devconfig.xml", "household_prefs.xml"):
        shell(f"shared_prefs/{pref}", ["run-as", PKG, "cat", f"shared_prefs/{pref}"])

    vp_dir = out / "voiceprints" / "vp_external"
    vp_dir.mkdir(parents=True, exist_ok=True)
    command("voiceprints/vp_pull.txt", [adb, "-s", serial, "pull", f"{EXTERNAL}/vp/.", str(vp_dir)], 180)
    shell_script("voiceprints/capture_files.txt", f"find {EXTERNAL}/captures -maxdepth 3 -type f -print 2>/dev/null", 120)
    recorder_dirs = "/sdcard/Music /sdcard/Record /sdcard/Records /sdcard/Recorder /sdcard/Recordings /sdcard/Sounds /sdcard/MIUI/sound_recorder /sdcard/录音"
    shell_script("recorders/files.txt", f"for d in {recorder_dirs}; do if [ -d \"$d\" ]; then find \"$d\" -maxdepth 4 -type f -print; fi; done", 120)

    for name, cmd in (("git_status", ["git", "status", "--short", "--branch"]),
                      ("git_head", ["git", "log", "-12", "--oneline", "--decorate"]),
                      ("git_diff_stat", ["git", "diff", "--stat"])):
        command(f"code/{name}.txt", cmd, 30)
    manifest["finished_at"] = time.strftime("%Y-%m-%d %H:%M:%S")
    write_json(out / "manifest.json", manifest)
    print(json.dumps({"ok": not manifest["warnings"], "output": str(out),
                      "warnings": manifest["warnings"], "operations": len(manifest["operations"])},
                     ensure_ascii=False, indent=2))
    return 0


def inspect_scene(args):
    scene_dir = Path(args.scene)
    result = {"scene": str(scene_dir), "databases": {}}
    for name in ("deskpet_capture.db", "deskpet_stats.db", "deskpet_chat.db"):
        path = scene_dir / "databases" / name
        if not path.exists():
            continue
        # 现场副本的 SHM 可能来自不同瞬态；immutable 只读主库与已归档 WAL，避免副本 SHM 干扰。
        conn = sqlite3.connect(f"file:{path.as_posix()}?mode=ro&immutable=1", uri=True)
        tables = {}
        for (table,) in conn.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'"):
            safe = table.replace('"', '""')
            tables[table] = {
                "columns": [r[1] for r in conn.execute(f'PRAGMA table_info("{safe}")')],
                "count": conn.execute(f'SELECT count(*) FROM "{safe}"').fetchone()[0],
            }
        result["databases"][name] = tables
        conn.close()
    write_json(scene_dir / "analysis" / "db_schema.json", result)
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


def _json(value):
    try:
        return json.loads(value or "{}")
    except (TypeError, ValueError):
        return {"_unparsed": str(value or "")}


def _pct(values, q):
    values = sorted(v for v in values if isinstance(v, (int, float)) and v >= 0)
    if not values:
        return None
    pos = (len(values) - 1) * q
    lo = int(pos)
    hi = min(lo + 1, len(values) - 1)
    return round(values[lo] + (values[hi] - values[lo]) * (pos - lo), 1)


def _dist(values):
    return {"n": len(values), "p50": _pct(values, 0.50), "p95": _pct(values, 0.95),
            "max": round(max(values), 1) if values else None}


def _safe(value):
    if isinstance(value, dict):
        return {k: ("<REDACTED>" if re.search(r"(?i)api[_-]?key|authorization|token|secret", k)
                    else _safe(v)) for k, v in value.items()}
    if isinstance(value, list):
        return [_safe(v) for v in value]
    return redact(value) if isinstance(value, str) else value


def _capture_connection(scene_dir):
    """优先用完整索引进内存库；无归档索引时回退SQLite现场副本。"""
    index_dir = scene_dir / "capture_archive" / "index"
    if not index_dir.exists():
        path = scene_dir / "databases" / "deskpet_capture.db"
        return sqlite3.connect(f"file:{path.as_posix()}?mode=ro&immutable=1", uri=True), "sqlite_immutable"
    conn = sqlite3.connect(":memory:")
    conn.execute("CREATE TABLE sessions(id TEXT PRIMARY KEY,started_at INTEGER,ended_at INTEGER,data_class TEXT,meta TEXT)")
    conn.execute("CREATE TABLE turns(id TEXT PRIMARY KEY,session_id TEXT,idx INTEGER,started_at INTEGER,ended_at INTEGER,data_class TEXT,status TEXT,payload TEXT)")
    conn.execute("CREATE TABLE events(id INTEGER PRIMARY KEY AUTOINCREMENT,ts INTEGER,session_id TEXT,turn_id TEXT,name TEXT,data TEXT)")
    speaker_updates = {}
    for path in sorted(index_dir.glob("*.jsonl")):
        for line in path.read_text(encoding="utf-8").splitlines():
            try:
                item = json.loads(line)
            except ValueError:
                continue
            kind = item.get("type")
            if kind == "session":
                conn.execute("INSERT OR REPLACE INTO sessions VALUES(?,?,?,?,?)",
                             (item.get("id"), item.get("started_at", 0), 0, item.get("data_class", "real"),
                              json.dumps(item.get("meta") or {}, ensure_ascii=False)))
            elif kind == "session_end":
                conn.execute("UPDATE sessions SET ended_at=? WHERE id=?", (item.get("ended_at", 0), item.get("id")))
            elif kind == "turn":
                conn.execute("INSERT OR REPLACE INTO turns VALUES(?,?,?,?,?,?,?,?)",
                             (item.get("id"), item.get("session_id", ""), item.get("idx", 0),
                              item.get("started_at", 0), item.get("ended_at", 0), item.get("data_class", "real"),
                              item.get("status", ""), json.dumps(item.get("payload") or {}, ensure_ascii=False)))
            elif kind == "event":
                conn.execute("INSERT INTO events(ts,session_id,turn_id,name,data) VALUES(?,?,?,?,?)",
                             (item.get("ts", 0), item.get("session_id", ""), item.get("turn_id", ""),
                              item.get("name", ""), json.dumps(item.get("data") or {}, ensure_ascii=False)))
            elif kind == "turn_speaker":
                speaker_updates[item.get("turn_id")] = (item, item.get("speaker") or {})
    for turn_id, (item, speaker) in speaker_updates.items():
        row = conn.execute("SELECT payload FROM turns WHERE id=?", (turn_id,)).fetchone()
        if row:
            payload = _json(row[0])
            payload["speaker"] = speaker
            payload["identity_result"] = speaker.get("speaker", "unknown")
            conn.execute("UPDATE turns SET payload=? WHERE id=?", (json.dumps(payload, ensure_ascii=False), turn_id))
        conn.execute("INSERT INTO events(ts,session_id,turn_id,name,data) VALUES(?,?,?,?,?)",
                     (item.get("ts", 0), item.get("session_id", ""), turn_id, "speaker_result",
                      json.dumps({"speaker": speaker}, ensure_ascii=False)))
    return conn, "archive_index"


def report_scene(args):
    """从只读现场副本生成诊断报告；私人正文仅写仓库外，不打印到终端。"""
    scene_dir = Path(args.scene)
    capture_path = scene_dir / "databases" / "deskpet_capture.db"
    stats_path = scene_dir / "databases" / "deskpet_stats.db"
    if not capture_path.exists():
        raise FileNotFoundError(capture_path)
    latest = 0
    conn, capture_source = _capture_connection(scene_dir)
    conn.row_factory = sqlite3.Row
    latest = conn.execute(
        "SELECT MAX(v) FROM (SELECT COALESCE(MAX(started_at),0) AS v FROM sessions "
        "UNION ALL SELECT COALESCE(MAX(started_at),0) FROM turns "
        "UNION ALL SELECT COALESCE(MAX(ts),0) FROM events)"
    ).fetchone()[0] or 0
    reference_ms = args.around_ms or args.reference_ms or latest or int(time.time() * 1000)
    if args.around_ms:
        since_ms = args.around_ms - args.window_minutes * 60_000
        until_ms = args.around_ms + args.window_minutes * 60_000 + 1
    else:
        since_ms = reference_ms - args.hours * 3600_000
        until_ms = reference_ms + 1
    sessions = {r["id"]: dict(r) for r in conn.execute(
        "SELECT id,started_at,ended_at,data_class,meta FROM sessions WHERE started_at>=? AND started_at<?",
        (since_ms, until_ms))}
    rows = list(conn.execute(
        "SELECT id,session_id,idx,started_at,ended_at,data_class,status,payload FROM turns "
        "WHERE started_at>=? AND started_at<? ORDER BY started_at", (since_ms, until_ms)))
    event_rows = list(conn.execute(
        "SELECT id,ts,session_id,turn_id,name,data FROM events WHERE ts>=? AND ts<? ORDER BY ts,id",
        (since_ms - 30_000, until_ms + 15_000)))
    events = []
    for r in event_rows:
        item = dict(r)
        item["data"] = _safe(_json(item["data"]))
        events.append(item)
    by_session = {}
    for event in events:
        by_session.setdefault(event["session_id"] or "", []).append(event)

    classes = {}
    models = {}
    statuses = {}
    speaker_decisions = {}
    speaker_missing = {}
    latencies = {"speech_stop_to_first_audio_ms": [], "speech_stop_to_response_ms": [],
                 "speech_stop_to_final_transcript_ms": [], "turn_total_ms": []}
    speaker_observations = []
    if args.vp:
        turns_log = Path(args.vp) / "speaker_turns.jsonl"
        if turns_log.exists():
            for line in turns_log.read_text(encoding="utf-8").splitlines():
                try:
                    speaker_observations.append(json.loads(line))
                except ValueError:
                    pass
    turn_items = []
    real_turn_ids = set()
    previous_finals = {}
    for row in rows:
        payload = _json(row["payload"])
        cls = row["data_class"] or payload.get("data_class") or sessions.get(row["session_id"], {}).get("data_class") or "unknown"
        classes[cls] = classes.get(cls, 0) + 1
        statuses[f"{cls}:{row['status'] or 'unknown'}"] = statuses.get(f"{cls}:{row['status'] or 'unknown'}", 0) + 1
        model = payload.get("model") or "unknown"
        models[f"{cls}:{model}"] = models.get(f"{cls}:{model}", 0) + 1
        if cls != "real":
            continue
        real_turn_ids.add(row["id"])
        timings = payload.get("timings") if isinstance(payload.get("timings"), dict) else {}
        stop = timings.get("speech_stopped_at") or 0
        first = timings.get("first_audio_at") or 0
        response = timings.get("response_started_at") or 0
        if stop and first:
            latencies["speech_stop_to_first_audio_ms"].append(first - stop)
        if stop and response:
            latencies["speech_stop_to_response_ms"].append(response - stop)
        if timings.get("total_ms") is not None:
            latencies["turn_total_ms"].append(timings["total_ms"])
        transcript_at = 0
        if stop:
            candidates = [e for e in by_session.get(row["session_id"], [])
                          if e["name"] == "user_transcript_final" and stop <= e["ts"] <= (row["ended_at"] or stop) + 5000]
            if candidates:
                transcript_at = min(candidates, key=lambda e: abs(e["ts"] - stop))["ts"]
                latencies["speech_stop_to_final_transcript_ms"].append(transcript_at - stop)
        speaker = payload.get("speaker") if isinstance(payload.get("speaker"), dict) else {}
        decision = str(speaker.get("decision") or "NO_RESULT")
        speaker_decisions[decision] = speaker_decisions.get(decision, 0) + 1
        capture_gap = ""
        observation = None
        if speaker_observations:
            center = stop or row["started_at"]
            obs_candidates = [o for o in speaker_observations if row["started_at"] - 5000 <= o.get("ts", 0) <= (row["ended_at"] or center) + 1000]
            if obs_candidates:
                observation = min(obs_candidates, key=lambda o: abs(o.get("ts", 0) - center))
        if decision == "NO_RESULT":
            if not payload.get("user_text"):
                reason = "no_user_transcript"
            elif payload.get("ambient_discarded"):
                reason = "ambient_discarded"
            else:
                boundary = transcript_at or row["started_at"]
                previous_final = previous_finals.get(row["session_id"], 0)
                session_events = by_session.get(row["session_id"], [])
                stop_ts = stop or 0
                starts = [] if stop_ts <= 0 else [e for e in session_events if e["name"] == "srv_speech_started" and
                            previous_final < e["ts"] <= boundary + 1000 and e["ts"] <= stop_ts + 1000]
                if stop_ts <= 0:
                    capture_gap = "no_speech_stopped_timestamp"
                elif not starts:
                    capture_gap = "no_speech_started_event"
                else:
                    capture_gap = "capture_events_present_result_missing"
                if speaker_observations:
                    capture_gap = ("snapshot_missing_observation_present" if observation is not None
                                   else "no_engine_observation")
                reason = capture_gap
            speaker_missing[reason] = speaker_missing.get(reason, 0) + 1
        boundary = transcript_at or row["started_at"]
        previous_finals[row["session_id"]] = max(previous_finals.get(row["session_id"], 0), boundary)
        turn_items.append({
            "id": row["id"], "session_id": row["session_id"], "started_at": row["started_at"],
            "ended_at": row["ended_at"], "status": row["status"], "model": model,
            "timings": timings, "transcript_final_at": transcript_at or None,
            "speaker": _safe(speaker), "identity_result": payload.get("identity_result"),
            "capture_gap": capture_gap,
            "engine_observation": None if observation is None else {"ts": observation.get("ts"),
                "decision": observation.get("decision"), "speaker": observation.get("speaker"),
                "similarity": observation.get("similarity")},
            "error": _safe(payload.get("error")), "interrupted": payload.get("interrupted"),
            "has_user_text": bool(payload.get("user_text")),
            "has_assistant_text": bool(payload.get("assistant_text")),
            "user_text": payload.get("user_text") if args.include_text else None,
            "assistant_text": payload.get("assistant_text") if args.include_text else None,
        })

    mono_latencies = {"speech_stop_to_response_ms": [], "speech_stop_to_first_audio_ms": [],
                      "speech_stop_to_track_write_ms": [], "speech_stop_to_playback_head_ms": []}
    wake_latencies = {"word_end_to_hit_estimated_ms": [], "hit_to_main_ms": [],
                      "hit_to_frame_ms": [], "hit_to_tone_accept_ms": []}

    def event_mono(event):
        data = event.get("data") if isinstance(event.get("data"), dict) else {}
        value = data.get("event_mono_ms", data.get("recorded_mono_ms"))
        return value if isinstance(value, (int, float)) else None

    for turn in turn_items:
        session_events = by_session.get(turn["session_id"], [])
        finals = [e for e in session_events if e["name"] == "T12_ASR_FINAL" and abs(e["ts"] - turn["started_at"]) <= 3000]
        if not finals:
            continue
        final = min(finals, key=lambda e: abs(e["ts"] - turn["started_at"]))
        final_mono = event_mono(final)
        stops = [e for e in session_events if e["name"] == "T11_SPEECH_STOPPED" and e["ts"] <= final["ts"] and final["ts"] - e["ts"] <= 30_000]
        if not stops or final_mono is None:
            continue
        stop = max(stops, key=lambda e: e["ts"])
        stop_mono = event_mono(stop)
        if stop_mono is None:
            continue
        for name, key in (("T13_RESPONSE_CREATED", "speech_stop_to_response_ms"),
                          ("T14_FIRST_CLOUD_AUDIO", "speech_stop_to_first_audio_ms"),
                          ("T15_AUDIO_TRACK_WRITE", "speech_stop_to_track_write_ms"),
                          ("T16_PLAYBACK_HEAD", "speech_stop_to_playback_head_ms")):
            candidates = [e for e in session_events if e["name"] == name and 0 <= e["ts"] - final["ts"] <= 60_000]
            if candidates:
                value = event_mono(min(candidates, key=lambda e: e["ts"]))
                if value is not None and value >= stop_mono:
                    mono_latencies[key].append(value - stop_mono)
    wake_hits = [e for e in events if e["name"] == "T2_KWS_HIT"]
    for hit in wake_hits:
        hit_mono = event_mono(hit)
        if hit_mono is None:
            continue
        nearby = [e for e in events if abs(e["ts"] - hit["ts"]) <= 2000]
        for name, key in (("T3_WAKE_MAIN", "hit_to_main_ms"), ("T4_WAKE_FRAME", "hit_to_frame_ms"),
                          ("T5_WAKE_TONE", "hit_to_tone_accept_ms")):
            candidates = [e for e in nearby if e["name"] == name]
            if candidates:
                value = event_mono(min(candidates, key=lambda e: abs(e["ts"] - hit["ts"])))
                if value is not None and value >= hit_mono:
                    wake_latencies[key].append(value - hit_mono)
        ends = [e for e in nearby if e["name"] == "T1_WAKEWORD_END"]
        if ends:
            value = event_mono(min(ends, key=lambda e: abs(e["ts"] - hit["ts"])))
            if value is not None and hit_mono >= value:
                wake_latencies["word_end_to_hit_estimated_ms"].append(hit_mono - value)

    playback_head_samples = []
    playback_head_latencies = []
    for write in [e for e in events if e["name"] == "T15_AUDIO_TRACK_WRITE"]:
        write_mono = event_mono(write)
        if write_mono is None:
            continue
        response_seq = write["data"].get("response_seq") if isinstance(write["data"], dict) else None
        heads = [e for e in by_session.get(write["session_id"], []) if e["name"] == "T16_PLAYBACK_HEAD" and
                 e["ts"] >= write["ts"] and e["ts"] - write["ts"] <= 5000 and
                 (not isinstance(e["data"], dict) or e["data"].get("response_seq") == response_seq)]
        if not heads:
            continue
        head = min(heads, key=lambda e: e["ts"])
        head_mono = event_mono(head)
        if head_mono is None:
            continue
        delay = head_mono - write_mono
        playback_head_latencies.append(delay)
        first_audios = [e for e in by_session.get(write["session_id"], []) if e["name"] == "T14_FIRST_CLOUD_AUDIO" and
                        e["turn_id"] == write["turn_id"] and 0 <= write["ts"] - e["ts"] <= 5000]
        first_to_write = None
        if first_audios:
            first_mono = event_mono(first_audios[-1])
            if first_mono is not None:
                first_to_write = write_mono - first_mono
        playback_head_samples.append({"session_id": write["session_id"], "turn_id": write["turn_id"],
                                      "response_seq": response_seq, "write_to_head_ms": delay,
                                      "first_audio_to_write_ms": first_to_write,
                                      "data_class": sessions.get(write["session_id"], {}).get("data_class", "unknown")})

    error_needle = re.compile(r"(?i)response|server_error|session_error|ws_fail|cancel|tool_call|tool_output|inject_notice")
    response_failure = re.compile(r"(?i)cannot|error|failed|invalid|active response|in progress")
    turn_classes = {r["id"]: (r["data_class"] or "unknown") for r in rows}
    errors = []
    error_classes = {}
    error_messages = {}
    for event in events:
        raw = json.dumps(event["data"], ensure_ascii=False)
        if event["name"] == "error" or re.search(r"(?i)(?:^|_)error|ws_fail", event["name"]) or (
                "response" in raw.lower() and response_failure.search(raw)):
            cls = turn_classes.get(event["turn_id"]) or sessions.get(event["session_id"], {}).get("data_class") or "unknown"
            event["data_class"] = cls
            error_classes[cls] = error_classes.get(cls, 0) + 1
            msg = str(event["data"].get("msg") or event["data"].get("error") or event["name"]) if isinstance(event["data"], dict) else event["name"]
            error_messages[f"{cls}:{msg}"] = error_messages.get(f"{cls}:{msg}", 0) + 1
            context = [e for e in by_session.get(event["session_id"] or "", [])
                       if event["ts"] - 30_000 <= e["ts"] <= event["ts"] + 15_000]
            errors.append({"error": event, "timeline": [
                e for e in context if e["name"] == "error" or error_needle.search(e["name"] or "") or error_needle.search(
                    json.dumps(e["data"], ensure_ascii=False))][-100:]})
    event_counts = {}
    for event in events:
        if since_ms <= event["ts"] < until_ms:
            event_counts[event["name"]] = event_counts.get(event["name"], 0) + 1

    stats_summary = {"available": False}
    if stats_path.exists():
        sconn = sqlite3.connect(f"file:{stats_path.as_posix()}?mode=ro&immutable=1", uri=True)
        sconn.row_factory = sqlite3.Row
        stat_rows = list(sconn.execute(
            "SELECT ts,name,ms,source,meta FROM events WHERE ts>=? AND ts<? ORDER BY ts", (since_ms, until_ms)))
        stat_counts = {}
        stat_lat = {}
        for r in stat_rows:
            key = f"{r['source'] or 'unknown'}:{r['name']}"
            stat_counts[key] = stat_counts.get(key, 0) + 1
            if r["ms"] is not None and r["ms"] >= 0:
                stat_lat.setdefault(key, []).append(r["ms"])
        stats_summary = {"available": True, "event_counts": stat_counts,
                         "latency_ms": {k: _dist(v) for k, v in sorted(stat_lat.items())}}
        sconn.close()
    conn.close()
    result = {
        "scene": str(scene_dir), "capture_source": capture_source,
        "window": {"hours": args.hours, "since_ms": since_ms,
            "reference_ms": reference_ms, "reference_time": time.strftime("%Y-%m-%d %H:%M:%S", time.localtime(reference_ms / 1000))},
        "classification": {"turns": classes, "status": statuses, "models": models,
                           "real_turns": len(turn_items), "real_sessions": sum(1 for s in sessions.values() if s.get("data_class") == "real")},
        "latency_ms": {k: _dist(v) for k, v in latencies.items()},
        "monotonic_latency_ms": {k: _dist(v) for k, v in mono_latencies.items()},
        "wake_latency_ms": {k: _dist(v) for k, v in wake_latencies.items()},
        "playback_write_to_head_ms": _dist(playback_head_latencies),
        "playback_head_samples": playback_head_samples,
        "speaker": {"decisions": speaker_decisions, "missing_reasons": speaker_missing,
                    "coverage": round((len(turn_items) - speaker_decisions.get("NO_RESULT", 0)) / len(turn_items), 4) if turn_items else None},
        "capture_event_counts": dict(sorted(event_counts.items())), "runtime_stats": stats_summary,
        "error_summary": {"by_class": error_classes, "messages": error_messages},
        "errors": errors, "real_turns": turn_items,
        "notes": ["延迟只使用已有墙钟戳，负数保留在明细但不纳入分位数；不等于统一单调时钟全链路测量。",
                  "response_seq 是本地序号，历史数据未绑定服务端 response_id。",
                  "完整用户/助手正文未放入摘要；错误及事件原文保存在本仓库外报告。"],
    }
    # 分位数排除跨轮错配造成的负值；明细保留原始时间戳供追查。
    for values in latencies.values():
        values[:] = [v for v in values if v >= 0]
    result["latency_ms"] = {k: _dist(v) for k, v in latencies.items()}
    default_name = f"report_around_{args.around_ms}.json" if args.around_ms else f"report_{args.hours}h.json"
    out = Path(args.output) if args.output else scene_dir / "analysis" / default_name
    write_json(out, result)
    summary = {"ok": True, "output": str(out), "capture_source": capture_source, "window": result["window"],
               "classification": result["classification"], "latency_ms": result["latency_ms"],
               "monotonic_latency_ms": result["monotonic_latency_ms"], "wake_latency_ms": result["wake_latency_ms"],
               "playback_write_to_head_ms": result["playback_write_to_head_ms"],
               "playback_head_samples": playback_head_samples,
               "speaker": result["speaker"], "error_summary": result["error_summary"]}
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


def _signed_pct(values, q, digits=4):
    values = sorted(v for v in values if isinstance(v, (int, float)))
    if not values:
        return None
    pos = (len(values) - 1) * q
    lo = int(pos)
    hi = min(lo + 1, len(values) - 1)
    return round(values[lo] + (values[hi] - values[lo]) * (pos - lo), digits)


def _read_wav(path):
    import wave
    import numpy as np
    with wave.open(str(path), "rb") as w:
        if w.getnchannels() != 1 or w.getframerate() != 16000 or w.getsampwidth() != 2:
            raise ValueError(f"需要16kHz单声道PCM16: {path}")
        return np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").copy()


def _write_wav(path, samples):
    import wave
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(samples.astype("<i2", copy=False).tobytes())


def _quality(samples):
    import numpy as np
    x = samples.astype(np.float64) / 32768.0
    frame = 320
    usable = len(x) // frame * frame
    frames = x[:usable].reshape(-1, frame)
    rms_frames = np.sqrt(np.mean(frames * frames, axis=1) + 1e-12)
    rms = float(np.sqrt(np.mean(x * x) + 1e-12))
    noise = float(np.percentile(rms_frames, 20))
    active = rms_frames >= max(noise * 2.5, 10 ** (-45 / 20))
    strong = float(np.percentile(rms_frames, 75))
    snr = 20 * np.log10((strong + 1e-9) / (noise + 1e-9))
    clip = float(np.mean(np.abs(samples) >= 32000) * 100)
    rms_db = 20 * np.log10(rms + 1e-9)
    speech_ratio = float(np.mean(active))
    return {"rms_dbfs": round(rms_db, 2), "snr_db": round(float(snr), 2),
            "speech_ratio": round(speech_ratio, 3), "clip_pct": round(clip, 3),
            "quality_ok": bool(rms_db >= -45 and snr >= 5 and speech_ratio >= 0.25 and clip <= 2.0)}


def audio_prepare(args):
    """解码、真机Silero VAD、不重叠分段及连续时间70/30隔离。"""
    import numpy as np
    import imageio_ffmpeg
    import phase412_bench as bench
    src = Path(args.recording).resolve()
    out = Path(args.output).resolve() if args.output else src.parent / "prepared"
    (out / "wavs" / "clips").mkdir(parents=True, exist_ok=True)
    (out / "results").mkdir(parents=True, exist_ok=True)
    full = out / "wavs" / "source_16k.wav"
    ffmpeg = imageio_ffmpeg.get_ffmpeg_exe()
    p = subprocess.run([ffmpeg, "-y", "-hide_banner", "-loglevel", "error", "-i", str(src),
                        "-vn", "-ac", "1", "-ar", "16000", "-acodec", "pcm_s16le", str(full)],
                       capture_output=True, text=True, errors="replace", timeout=300)
    if p.returncode != 0:
        raise RuntimeError(p.stderr[-1000:])
    samples = _read_wav(full)
    duration_s = len(samples) / 16000
    vad_spec = {"model": "models/silero_vad_v5.onnx", "threshold": 0.5,
                "min_silence": 0.25, "min_speech": 0.25, "window_size": 512,
                "wavs": [{"id": "p0_source", "path": "wavs/source_16k.wav"}]}
    spec_path = out / "spec_vad.json"
    write_json(spec_path, vad_spec)
    if bench.push_file("sherpa", str(full), "wavs/source_16k.wav") != 0:
        raise RuntimeError("推送完整录音失败")
    bench.RESULTS_DIR = str(out / "results")
    result_path = bench.run_task("sherpa", "vad", str(spec_path), timeout=900, tag="p0_source")
    if not result_path:
        raise RuntimeError("VAD未完成")
    vad_result = json.loads(Path(result_path).read_text(encoding="utf-8"))
    flags = vad_result["result"]["results"][0]["flags"]
    window_s = 512 / 16000
    bits = [c == "1" for c in flags]
    # 连接不超过0.32秒的短停顿，随后合并间隔不超过0.75秒的语音区。
    gap = 0
    for i, bit in enumerate(bits):
        if bit:
            if 0 < gap <= 10:
                for j in range(i - gap, i):
                    bits[j] = True
            gap = 0
        else:
            gap += 1
    regions = []
    start = None
    for i, bit in enumerate(bits + [False]):
        if bit and start is None:
            start = i
        elif not bit and start is not None:
            regions.append([start * window_s, i * window_s])
            start = None
    merged = []
    for region in regions:
        if merged and region[0] - merged[-1][1] <= 0.75:
            merged[-1][1] = region[1]
        else:
            merged.append(region)
    pieces = []
    for start_s, end_s in merged:
        dur = end_s - start_s
        if dur < 3.0:
            continue
        count = max(1, int(np.ceil(dur / 8.0)))
        bounds = np.linspace(start_s, end_s, count + 1)
        for a, b in zip(bounds[:-1], bounds[1:]):
            if b - a >= 3.0:
                pieces.append((float(a), float(b)))
    split_s = duration_s * 0.70
    guard_s = 8.0
    segments = []
    for idx, (start_s, end_s) in enumerate(pieces):
        seg_samples = samples[int(start_s * 16000):int(end_s * 16000)]
        seg_id = f"p0_{idx:03d}"
        rel = f"wavs/clips/{seg_id}.wav"
        _write_wav(out / rel, seg_samples)
        split = "reference" if end_s <= split_s - guard_s else (
            "validation" if start_s >= split_s + guard_s else "guard")
        item = {"id": seg_id, "path": rel, "start_s": round(start_s, 3), "end_s": round(end_s, 3),
                "duration_s": round(end_s - start_s, 3), "split": split,
                "source_sha256": hashlib.sha256(src.read_bytes()).hexdigest()}
        item.update(_quality(seg_samples))
        segments.append(item)
    speaker_spec = {"model": "models/speaker_campplus_zh_en.onnx", "threads": 2,
                    "wavs": [{"id": s["id"], "path": s["path"]} for s in segments]}
    write_json(out / "spec_speaker.json", speaker_spec)
    metadata = {"source": str(src), "source_sha256": hashlib.sha256(src.read_bytes()).hexdigest(),
                "duration_s": round(duration_s, 3), "vad_result": result_path,
                "split_time_s": round(split_s, 3), "guard_seconds_each_side": guard_s,
                "segments": segments,
                "notes": ["片段之间无音频重叠；reference/validation按连续时间且边界两侧各8秒排除。",
                          "quality_ok只是声学质量门控；其他说话人/背景音乐需结合后续嵌入分布，未人工试听。"]}
    write_json(out / "segments.json", metadata)
    summary = {"ok": True, "output": str(out), "duration_s": round(duration_s, 3),
               "segments": len(segments), "quality_ok": sum(s["quality_ok"] for s in segments),
               "splits": {k: sum(s["split"] == k for s in segments) for k in ("reference", "validation", "guard")},
               "speaker_spec": str(out / "spec_speaker.json")}
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


def audio_embed(args):
    import phase412_bench as bench
    dataset = Path(args.dataset).resolve()
    metadata = json.loads((dataset / "segments.json").read_text(encoding="utf-8"))
    adb, serial = bench.adb_serial()
    for idx, seg in enumerate(metadata["segments"]):
        ok = bench.app_copy(adb, serial, bench.PKG["sherpa"], str(dataset / seg["path"]), seg["path"])
        if not ok:
            raise RuntimeError(f"推送片段失败 {seg['id']}")
        if (idx + 1) % 10 == 0:
            print(f"push {idx + 1}/{len(metadata['segments'])}", flush=True)
    bench.RESULTS_DIR = str(dataset / "results")
    result_path = bench.run_task("sherpa", "speaker", str(dataset / "spec_speaker.json"),
                                 timeout=900, tag="p0_segments")
    if not result_path:
        raise RuntimeError("声纹特征提取未完成")
    result = json.loads(Path(result_path).read_text(encoding="utf-8"))
    write_json(dataset / "embeddings.json", result)
    rows = result["result"]["results"]
    print(json.dumps({"ok": result.get("ok"), "output": str(dataset / "embeddings.json"),
                      "embeddings": len(rows), "dim": result["result"].get("dim"),
                      "infer_ms_p50": _pct([r.get("ms") for r in rows], 0.5)}, ensure_ascii=False, indent=2))
    return 0


def _speaker_cases(include_missing=False):
    """历史独立验证集：男主人14条、陌生人/回放；不参与参考库或参数选择。"""
    p921 = ROOT / "tools" / "output" / "p921"
    material = ROOT / "tools" / "output" / "p95" / "material"
    p92 = ROOT / "tools" / "output" / "p92_recordings"
    cases = []
    for name in [
        "p921_m1_mic_mat_question_s476t8_0.wav", "p921_m1_mic_mat_question_s476t8_1.wav",
        "p921_m1_vc_mat_question_s476t8_0.wav", "p921_m1_vr_mat_question_s476t8_0.wav",
        "p921_m2_mic_mat_clear_short_s463t9_0.wav", "p921_m2_mic_mat_question_s476t8_normal.wav",
        "p921_m2_mic_mat_name_call_s476t10_normal.wav", "p921_m2_mic_mat_list_chat_s498t12_normal.wav",
        "p921_m2_mic_mat_ask_s481t3_normal.wav", "p921_m2_mic_mat_clear_short_s463t9_weak.wav",
        "p921_m2_mic_mat_clear_short_s463t9_strong.wav", "p921_lvl_weak.wav",
        "p921_lvl_normal.wav", "p921_lvl_strong.wav",
    ]:
        cases.append({"id": "male_" + Path(name).stem, "path": p921 / name, "truth": "owner_male", "group": "cross_male"})
    for name in ["B_0.wav", "B_1.wav", "B_3.wav", "C_0.wav", "C_1.wav", "C_5.wav",
                 "D_0.wav", "D_2.wav", "E_0.wav", "E_3.wav", "smoke_0.wav"]:
        cases.append({"id": "unknown_" + Path(name).stem, "path": material / name,
                      "truth": "unknown", "group": "negative"})
    for name in ["p92_S12A_0.wav", "p92_S12A_1.wav"]:
        cases.append({"id": "replay_" + Path(name).stem, "path": p92 / name,
                      "truth": "unknown", "group": "negative"})
    return cases if include_missing else [c for c in cases if c["path"].exists()]


def speaker_evaluate(args):
    import numpy as np
    import phase412_bench as bench
    dataset = Path(args.dataset).resolve()
    metadata = json.loads((dataset / "segments.json").read_text(encoding="utf-8"))
    emb_result = json.loads((dataset / "embeddings.json").read_text(encoding="utf-8"))
    emb_by_id = {r["id"]: np.array(r["embedding"], dtype=np.float64) for r in emb_result["result"]["results"]}
    enrolled_path = Path(args.enrolled).resolve() if args.enrolled else ROOT / "tools" / "output" / "p97" / "emb_dump_quarantined.json"
    enrolled_raw = json.loads(enrolled_path.read_text(encoding="utf-8"))
    enrolled = {m: [np.array(e, dtype=np.float64) for e in enrolled_raw.get(m, [])]
                for m in ("owner_male", "owner_female")}

    def unit(x):
        return x / max(float(np.linalg.norm(x)), 1e-12)

    def cos(a, b):
        return float(np.dot(unit(a), unit(b)))

    def ensure_cross():
        path = dataset / "cross_embeddings.json"
        if path.exists():
            return json.loads(path.read_text(encoding="utf-8"))
        cases = _speaker_cases()
        spec = {"model": "models/speaker_campplus_zh_en.onnx", "threads": 2,
                "wavs": [{"id": c["id"], "path": f"wavs/cross/{c['id']}.wav"} for c in cases]}
        spec_path = dataset / "spec_cross.json"
        write_json(spec_path, spec)
        adb, serial = bench.adb_serial()
        for case in cases:
            remote = f"wavs/cross/{case['id']}.wav"
            if not bench.app_copy(adb, serial, bench.PKG["sherpa"], str(case["path"]), remote):
                raise RuntimeError(f"推送历史验证样本失败 {case['id']}")
        bench.RESULTS_DIR = str(dataset / "results")
        result_path = bench.run_task("sherpa", "speaker", str(spec_path), timeout=900, tag="p0_cross")
        if not result_path:
            raise RuntimeError("历史验证集特征提取失败")
        result = json.loads(Path(result_path).read_text(encoding="utf-8"))
        write_json(path, result)
        return result

    cross_result = ensure_cross()
    cross_by_id = {r["id"]: np.array(r["embedding"], dtype=np.float64) for r in cross_result["result"]["results"]}

    def ensure_recent():
        if not args.recent:
            return [], {}
        recent_dir = Path(args.recent).resolve()
        rows = []
        turns_path = recent_dir / "speaker_turns.jsonl"
        if turns_path.exists():
            for line in turns_path.read_text(encoding="utf-8").splitlines():
                try:
                    row = json.loads(line)
                    if row.get("sample") and (recent_dir / "recent" / row["sample"]).exists():
                        rows.append(row)
                except ValueError:
                    pass
        real_rows = []
        if args.scene:
            index_dir = Path(args.scene) / "capture_archive" / "index"
            report_path = Path(args.scene) / "analysis" / "report_72h.json"
            if index_dir.exists():
                turns = []
                for index_path in index_dir.glob("*.jsonl"):
                    for line in index_path.read_text(encoding="utf-8").splitlines():
                        try:
                            item = json.loads(line)
                            if item.get("type") == "turn" and item.get("data_class") == "real" and item.get("ended_at", 0) > 0:
                                turns.append({"id": item["id"], "started_at": item["started_at"], "ended_at": item["ended_at"]})
                        except (ValueError, KeyError):
                            pass
            elif report_path.exists():
                prior = json.loads(report_path.read_text(encoding="utf-8"))
                turns = [{"id": t["id"], "started_at": t["started_at"], "ended_at": t["ended_at"]}
                         for t in prior.get("real_turns", [])]
            else:
                db_path = Path(args.scene) / "databases" / "deskpet_capture.db"
                conn = sqlite3.connect(f"file:{db_path.as_posix()}?mode=ro&immutable=1", uri=True)
                conn.row_factory = sqlite3.Row
                min_ts = min((row.get("ts", 0) for row in rows), default=0) - 10_000
                turns = [dict(r) for r in conn.execute(
                    "SELECT id,started_at,ended_at FROM turns WHERE data_class='real' AND ended_at>0 AND started_at>=?",
                    (min_ts,))]
                conn.close()
            for row in rows:
                ts = row.get("ts", 0)
                candidates = [t for t in turns if t["started_at"] - 5000 <= ts <= t["ended_at"] + 1000]
                if candidates:
                    nearest = min(candidates, key=lambda t: abs(t["started_at"] - ts))
                    real_rows.append((row, nearest["id"]))
        signature = hashlib.sha256("|".join(f"{row.get('sample')}:{turn_id}" for row, turn_id in real_rows).encode()).hexdigest()[:12]
        recent_cache = dataset / f"recent_embeddings_{signature}.json"
        if recent_cache.exists():
            result = json.loads(recent_cache.read_text(encoding="utf-8"))
        else:
            spec = {"model": "models/speaker_campplus_zh_en.onnx", "threads": 2,
                    "wavs": [{"id": f"recent_{i:02d}", "path": f"wavs/recent/{row['sample']}"}
                             for i, (row, _) in enumerate(real_rows)]}
            spec_path = dataset / "spec_recent.json"
            write_json(spec_path, spec)
            adb, serial = bench.adb_serial()
            for row, _ in real_rows:
                remote = f"wavs/recent/{row['sample']}"
                if not bench.app_copy(adb, serial, bench.PKG["sherpa"], str(recent_dir / "recent" / row["sample"]), remote):
                    raise RuntimeError(f"推送真实近期样本失败 {row['sample']}")
            bench.RESULTS_DIR = str(dataset / "results")
            result_path = bench.run_task("sherpa", "speaker", str(spec_path), timeout=900, tag="p0_recent")
            if not result_path:
                raise RuntimeError("真实近期样本特征提取失败")
            result = json.loads(Path(result_path).read_text(encoding="utf-8"))
            write_json(recent_cache, result)
        ids = {f"recent_{i:02d}": (row, turn_id) for i, (row, turn_id) in enumerate(real_rows)}
        embeddings = {r["id"]: np.array(r["embedding"], dtype=np.float64) for r in result["result"]["results"]}
        samples = []
        for sample_id, emb in embeddings.items():
            row, turn_id = ids[sample_id]
            samples.append({"id": sample_id, "turn_id": turn_id, "truth": "unlabeled", "group": "recent_real_unlabeled",
                            "embedding": emb, "observed": row})
        return samples, embeddings

    recent_samples, _ = ensure_recent()
    real_anchor = next((s for s in sorted(recent_samples, key=lambda x: x["observed"].get("similarity", 0), reverse=True)
                        if s["observed"].get("decision") == "MATCH" and
                        s["observed"].get("speaker") == "owner_male" and s["observed"].get("q_ok")), None)
    segments = [s for s in metadata["segments"] if s["id"] in emb_by_id]
    reference = [s for s in segments if s["split"] == "reference"]
    validation = [s for s in segments if s["split"] == "validation"]
    eligible = []
    for seg in reference:
        if not seg["quality_ok"]:
            continue
        others = [cos(emb_by_id[seg["id"]], emb_by_id[o["id"]]) for o in reference if o["id"] != seg["id"]]
        top3 = sorted(others, reverse=True)[:3]
        seg["ref_neighbor_top3"] = round(sum(top3) / len(top3), 4) if top3 else 0
        if not top3 or sum(top3) / len(top3) >= 0.30:
            eligible.append(seg)
    # 只用reference做k-center覆盖选样；validation完全不参与。
    selected = []
    if eligible:
        first = max(eligible, key=lambda s: np.median([cos(emb_by_id[s["id"]], emb_by_id[o["id"]]) for o in eligible]))
        selected.append(first)
        while len(selected) < min(4, len(eligible)):
            remaining = [s for s in eligible if s["id"] not in {x["id"] for x in selected}]
            if not remaining:
                break
            def distance(candidate):
                covered = max(cos(emb_by_id[candidate["id"]], emb_by_id[x["id"]]) for x in selected)
                return (covered, candidate["ref_neighbor_top3"])
            selected.append(min(remaining, key=distance))
    selected_ids = [s["id"] for s in selected]

    base_samples = []
    for member in ("owner_male", "owner_female"):
        for idx, emb in enumerate(enrolled[member]):
            base_samples.append({"id": f"{member}_core_{idx}", "truth": member, "group": "reference", "embedding": emb})
    for seg in reference:
        base_samples.append({"id": seg["id"], "truth": "owner_male", "group": "reference",
                             "embedding": emb_by_id[seg["id"]], "start_s": seg["start_s"], "end_s": seg["end_s"]})
    val_samples = [{"id": s["id"], "truth": "owner_male", "group": "validation_new",
                    "embedding": emb_by_id[s["id"]], "start_s": s["start_s"], "end_s": s["end_s"]} for s in validation]
    cross_samples = []
    for case in _speaker_cases():
        if case["id"] in cross_by_id:
            cross_samples.append({"id": case["id"], "truth": case["truth"], "group": case["group"],
                                  "embedding": cross_by_id[case["id"]]})

    def refs_for(method, exclude):
        refs = {}
        for member in ("owner_male", "owner_female"):
            refs[member] = []
            for idx, emb in enumerate(enrolled[member]):
                if exclude != f"{member}_core_{idx}":
                    refs[member].append(emb)
        if method != "original_max":
            natural_ids = selected_ids[1:] if method == "production_max" else selected_ids
            for sid in natural_ids:
                if sid != exclude:
                    refs["owner_male"].append(emb_by_id[sid])
        if method in ("real_anchor_max", "production_max") and real_anchor is not None and real_anchor["id"] != exclude:
            refs["owner_male"].append(real_anchor["embedding"])
        return refs

    def member_score(emb, refs, method):
        if not refs:
            return -1.0
        scores = sorted([cos(emb, ref) for ref in refs], reverse=True)
        if method in ("original_max", "augmented_max", "augmented_fused", "augmented_joint", "real_anchor_max", "production_max"):
            return scores[0]
        if method == "augmented_top2":
            return sum(scores[:2]) / len(scores[:2])
        if method == "augmented_weighted":
            weights = [max(0.0, s) ** 2 for s in scores]
            return sum(s * w for s, w in zip(scores, weights)) / max(sum(weights), 1e-12)
        if method == "augmented_centers":
            # reference内单链聚类，簇中心评分，避免大量近似段主导TopK。
            clusters = []
            for ref in refs:
                attached = False
                for cluster in clusters:
                    if any(cos(ref, old) >= 0.45 for old in cluster):
                        cluster.append(ref)
                        attached = True
                        break
                if not attached:
                    clusters.append([ref])
            # 合并因后续样本桥接的簇。
            changed = True
            while changed:
                changed = False
                for i in range(len(clusters)):
                    for j in range(i + 1, len(clusters)):
                        if any(cos(a, b) >= 0.45 for a in clusters[i] for b in clusters[j]):
                            clusters[i].extend(clusters.pop(j))
                            changed = True
                            break
                    if changed:
                        break
            centers = [np.mean(np.stack(c), axis=0) for c in clusters]
            return max(cos(emb, center) for center in centers)
        raise ValueError(method)

    methods = ["original_max", "augmented_max", "augmented_top2", "augmented_weighted",
               "augmented_centers", "augmented_fused"]

    def classify(emb, method, exclude=None, threshold=0.56, margin=0.04):
        refs = refs_for(method, exclude)
        scores = {m: member_score(emb, refs[m], method) for m in refs}
        order = sorted(scores, key=scores.get, reverse=True)
        top, runner = order[0], order[1]
        sim, other = scores[top], scores[runner]
        if sim < threshold:
            decision = "UNKNOWN_LOW"
        elif method == "augmented_fused":
            decision = "MATCH" if sim - other >= margin else "UNKNOWN_MARGIN"
        elif other >= threshold and sim - runner < margin:
            decision = "UNKNOWN_MARGIN"
        else:
            decision = "MATCH"
        return {"speaker": top if decision == "MATCH" else "unknown", "decision": decision,
                "similarity": sim, "runner": other, "scores": scores}

    def metrics(samples, method, joint=False):
        details = []
        source = samples
        if joint:
            grouped = []
            i = 0
            while i < len(samples):
                group = [samples[i]]
                j = i + 1
                while j < len(samples) and len(group) < 3 and samples[j]["truth"] == samples[i]["truth"] and \
                        samples[j].get("start_s", 1e9) - samples[j - 1].get("end_s", -1e9) <= 2.0:
                    group.append(samples[j])
                    j += 1
                if len(group) > 1:
                    grouped.append({"id": "+".join(x["id"] for x in group), "truth": group[0]["truth"],
                                    "group": group[0]["group"], "embedding": unit(np.mean(np.stack([x["embedding"] for x in group]), axis=0))})
                else:
                    grouped.append(group[0])
                i = j
            source = grouped
        for sample in source:
            result = classify(sample["embedding"], method, exclude=sample["id"] if sample["group"] == "reference" else None)
            details.append({"id": sample["id"], "truth": sample["truth"], **result})
        known = [d for d in details if d["truth"] != "unknown"]
        unknown = [d for d in details if d["truth"] == "unknown"]
        correct = sum(d["decision"] == "MATCH" and d["speaker"] == d["truth"] for d in known)
        wrong = sum(d["decision"] == "MATCH" and d["speaker"] != d["truth"] for d in known)
        rejected = len(known) - correct - wrong
        false_accept = sum(d["decision"] == "MATCH" for d in unknown)
        return {"n": len(details), "known_n": len(known), "unknown_n": len(unknown),
                "correct": correct, "wrong": wrong, "rejected": rejected,
                "known_match_rate": round(correct / len(known), 4) if known else None,
                "false_accept": false_accept, "false_accept_rate": round(false_accept / len(unknown), 4) if unknown else None,
                "details": details}

    groups = {"reference": base_samples, "validation_new": val_samples,
              "cross_male": [s for s in cross_samples if s["group"] == "cross_male"],
              "negative": [s for s in cross_samples if s["group"] == "negative"]}
    results = {}
    for method in methods:
        results[method] = {name: metrics(samples, method) for name, samples in groups.items() if samples}
    # 分组内按时间排序，禁止跨reference/validation联合。
    reference_new_samples = [s for s in base_samples if s["id"].startswith("p0_")]
    joint_results = {
        "reference": metrics(reference_new_samples, "augmented_joint", joint=True),
        "validation_new": metrics(val_samples, "augmented_joint", joint=True),
    }
    new_distribution = []
    for seg in segments:
        emb = emb_by_id[seg["id"]]
        own = [cos(emb, emb_by_id[o["id"]]) for o in reference if o["id"] != seg["id"]]
        new_distribution.append({"id": seg["id"], "split": seg["split"], "quality_ok": seg["quality_ok"],
                                 "male_core_max": max(cos(emb, e) for e in enrolled["owner_male"]),
                                 "female_core_max": max(cos(emb, e) for e in enrolled["owner_female"]),
                                 "new_ref_max": max(own) if own else None,
                                 "selected": seg["id"] in selected_ids})
    recent_results = {}
    for method in ("original_max", "augmented_max", "real_anchor_max", "production_max"):
        details = []
        for sample in recent_samples:
            classified = classify(sample["embedding"], method,
                                  exclude=sample["id"] if method in ("real_anchor_max", "production_max") else None)
            details.append({"turn_id": sample["turn_id"], "observed_decision": sample["observed"].get("decision"),
                            "observed_similarity": sample["observed"].get("similarity"), **classified})
        male_scores = [d["scores"].get("owner_male", 0) for d in details]
        recent_results[method] = {"n": len(details), "match_count": sum(d["decision"] == "MATCH" for d in details),
                                  "male_score_p50": _pct(male_scores, 0.5), "male_score_p95": _pct(male_scores, 0.95),
                                  "accuracy": "UNLABELED_NOT_REPORTED", "details": details}
    real_anchor_validation = {}
    production_validation = {}
    if real_anchor is not None:
        for name in ("cross_male", "negative"):
            real_anchor_validation[name] = metrics(groups[name], "real_anchor_max")
        for name in ("validation_new", "cross_male", "negative"):
            production_validation[name] = metrics(groups[name], "production_max")
    result = {"dataset": str(dataset), "enrolled": str(enrolled_path),
              "selection": {"method": "reference-only quality + top3-neighbor>=0.30 + kcenter4",
                            "eligible": [s["id"] for s in eligible], "representatives": selected_ids},
              "decision_rule": {"threshold": 0.56, "margin": 0.04,
                                "note": "阈值未调低；方法选择只看reference，其余为独立报告"},
              "distribution": new_distribution, "methods": results, "augmented_joint": joint_results,
              "recent_real_unlabeled": recent_results,
              "real_anchor_simulation": None if real_anchor is None else {
                  "id": real_anchor["id"], "turn_id": real_anchor["turn_id"],
                  "similarity": real_anchor["observed"].get("similarity"), "self_excluded": True,
                  "independent_validation": real_anchor_validation},
              "production_candidate": {"natural": selected_ids[1:],
                                       "real_anchor": real_anchor["turn_id"] if real_anchor else None,
                                       "validation": production_validation}}
    out = dataset / "speaker_evaluation.json"
    write_json(out, result)
    summary = {"output": str(out), "representatives": selected_ids, "methods": {}}
    for method, groups_result in results.items():
        summary["methods"][method] = {name: {k: v[k] for k in ("n", "correct", "wrong", "rejected", "known_match_rate", "false_accept")}
                                      for name, v in groups_result.items()}
    summary["augmented_joint"] = {name: {k: v[k] for k in ("n", "correct", "wrong", "rejected", "known_match_rate")}
                                  for name, v in joint_results.items()}
    summary["recent_real_unlabeled"] = {k: {x: v[x] for x in ("n", "match_count", "male_score_p50", "male_score_p95", "accuracy")}
                                        for k, v in recent_results.items()}
    summary["real_anchor_simulation"] = None if real_anchor is None else {
        "turn_id": real_anchor["turn_id"], "similarity": real_anchor["observed"].get("similarity"),
        "independent_validation": {name: {k: v[k] for k in ("n", "correct", "wrong", "rejected", "false_accept")}
                                   for name, v in real_anchor_validation.items()}}
    summary["production_candidate"] = {"natural": selected_ids[1:], "validation": {
        name: {k: v[k] for k in ("n", "correct", "wrong", "rejected", "false_accept")}
        for name, v in production_validation.items()}}
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    return 0


def speaker_import(args):
    """备份后导入经离线验证的3个录音器代表段+1个真实MATCH锚点；失败自动回滚。"""
    dataset = Path(args.dataset).resolve()
    vp_dir = Path(args.vp).resolve()
    scene_dir = Path(args.scene).resolve()
    evaluation = json.loads((dataset / "speaker_evaluation.json").read_text(encoding="utf-8"))
    production = evaluation["production_candidate"]
    natural_ids = production["natural"]
    anchor_turn = production["real_anchor"]
    if not anchor_turn:
        raise RuntimeError("缺少可信真实锚点")
    metadata = json.loads((dataset / "segments.json").read_text(encoding="utf-8"))
    by_id = {s["id"]: s for s in metadata["segments"]}
    real_turns = []
    for path in (scene_dir / "capture_archive" / "index").glob("*.jsonl"):
        for line in path.read_text(encoding="utf-8").splitlines():
            try:
                item = json.loads(line)
                if item.get("type") == "turn" and item.get("data_class") == "real":
                    real_turns.append(item)
            except ValueError:
                pass
    anchor_sample = None
    for line in (vp_dir / "speaker_turns.jsonl").read_text(encoding="utf-8").splitlines():
        try:
            row = json.loads(line)
            if row.get("decision") != "MATCH" or row.get("speaker") != "owner_male" or not row.get("q_ok"):
                continue
            ts = row.get("ts", 0)
            if any(t.get("id") == anchor_turn and t.get("started_at", 0) - 5000 <= ts <= t.get("ended_at", 0) + 1000
                   for t in real_turns):
                anchor_sample = row
                break
        except ValueError:
            pass
    if not anchor_sample:
        raise RuntimeError(f"真实锚点未匹配到样本 {anchor_turn}")
    imports = [(f"speaker enroll_natural male", dataset / by_id[sid]["path"], sid) for sid in natural_ids]
    imports.append(("speaker enroll_learn male", vp_dir / "recent" / anchor_sample["sample"], anchor_turn))
    plan = [{"command": cmd, "file": str(path), "ref": ref} for cmd, path, ref in imports]
    if not args.apply:
        print(json.dumps({"ok": True, "dry_run": True, "imports": plan}, ensure_ascii=False, indent=2))
        return 0
    adb, serial = require_target(args.target, args.serial)

    def debug(cmd, wait=30):
        return p5.debug_cmd(adb, serial, cmd, wait=wait)

    initial = debug("speaker seginfo")
    if not initial.get("ok"):
        raise RuntimeError(f"无法读取初始声纹库: {initial}")
    male = initial.get("male") or []
    female = initial.get("female") or []
    refs = {s.get("ref") for s in male}
    pending = [item for item in imports if ("recorder_p0" if "natural" in item[0] else "real_match_p0") not in refs]
    if not pending:
        print(json.dumps({"ok": True, "already_imported": True, "male_segments": len(male),
                          "female_segments": len(female)}, ensure_ascii=False, indent=2))
        return 0
    backup = debug("speaker backup")
    backup_name = backup.get("backup") or Path(backup.get("path", "")).name
    if not backup.get("ok") or not backup_name:
        raise RuntimeError(f"导入前备份失败，未写入: {backup}")
    remote_dir = f"{EXTERNAL}/vp/imports"
    subprocess.run([adb, "-s", serial, "shell", "mkdir", "-p", remote_dir], check=True, timeout=30)
    results = []
    try:
        for command, local, ref in pending:
            remote = f"{remote_dir}/{local.name}"
            subprocess.run([adb, "-s", serial, "push", str(local), remote], check=True,
                           capture_output=True, timeout=120)
            result = debug(f"{command} {remote}")
            results.append({"ref": ref, "result": result})
            if not result.get("ok"):
                raise RuntimeError(f"导入失败 {ref}: {result}")
        final = debug("speaker seginfo")
        if not final.get("ok"):
            raise RuntimeError(f"导入后审计失败: {final}")
        if final.get("female") != female:
            raise RuntimeError("女主人声纹元信息发生变化，执行回滚")
        male_final = final.get("male") or []
        src_counts = {}
        for seg in male_final:
            if not seg.get("quar"):
                src_counts[seg.get("src", "core")] = src_counts.get(seg.get("src", "core"), 0) + 1
        if src_counts.get("natural", 0) < 3 or src_counts.get("learn", 0) < 1:
            raise RuntimeError(f"导入后来源数量不符: {src_counts}")
        output = {"ok": True, "backup": backup_name, "imports": results,
                  "male_segments": len(male_final), "male_active_sources": src_counts,
                  "female_segments_unchanged": len(female)}
        write_json(dataset / "import_result.json", output)
        print(json.dumps(output, ensure_ascii=False, indent=2))
        return 0
    except Exception as exc:
        rollback = debug(f"speaker restore {backup_name}")
        error = {"ok": False, "error": str(exc), "backup": backup_name, "rollback": rollback}
        write_json(dataset / "import_result.json", error)
        print(json.dumps(error, ensure_ascii=False, indent=2))
        return 2


def _dump_vectors(path):
    raw = json.loads(Path(path).read_text(encoding="utf-8"))
    return {m: raw.get(m, []) for m in ("owner_male", "owner_female")}


def _plain_vectors(vectors):
    return {"owner_male": list(vectors.get("owner_male", [])),
            "owner_female": list(vectors.get("owner_female", []))}


def replay_prepare(args):
    """构造正式SpeakerEngine只读回放spec；会话拼接与精确单轮明确分组。"""
    inventory_path = Path(args.inventory).resolve()
    rows = list(csv.DictReader(inventory_path.open(encoding="utf-8-sig")))
    by_session = {}
    for row in rows:
        by_session.setdefault(row["session_id"], []).append(row)
    cases = []
    segment_path = Path(args.segment_inventory).resolve() if args.segment_inventory else inventory_path.with_name("segment_inventory.csv")
    if segment_path.exists():
        for seg in csv.DictReader(segment_path.open(encoding="utf-8-sig")):
            if seg.get("raw_available") != "True":
                continue
            for kind in ("raw", "proc"):
                path = Path(seg[f"{kind}_path"]) if seg[f"{kind}_path"] else None
                if not path or not path.exists():
                    continue
                speech_ms = int(seg[f"{kind}_ms"] or 0)
                cases.append({"id": f"segment_{seg['segment_id']}_{kind}", "path": str(path),
                              "group": f"segment:{seg['segment_id']}", "set": "segment_real", "source": "capture_segment",
                              "session_id": seg["session_id"], "turn_id": "", "started_at": int(seg["ts"] or 0),
                              "kind": kind, "truth": "", "split": "unlabeled", "speech_ms": speech_ms,
                              "capture_speech_ms": speech_ms, "segment_kind": seg["segment_kind"], "outcome": seg["outcome"],
                              "preprocess": "original"})
    seen_audio = set()
    for sid, items in sorted(by_session.items()):
        exact = len(items) == 1
        row = items[0]
        for kind in ("raw", "proc"):
            path = Path(row[f"{kind}_path"]) if row[f"{kind}_path"] else None
            if not path or not path.exists() or str(path) in seen_audio:
                continue
            seen_audio.add(str(path))
            duration_ms = len(_read_wav(path)) // 16
            speech_ms = int(row["speech_ms"] or row["capture_speech_ms"] or 0) if exact else duration_ms
            cases.append({"id": f"real_{sid}_{kind}", "path": str(path), "group": f"real:{sid}",
                          "set": "real_single" if exact else "real_multi", "source": "capture",
                          "session_id": sid, "turn_id": row["turn_id"] if exact else "",
                          "started_at": int(row["started_at"] or 0), "kind": kind,
                          "truth": row["reliable_label"] if exact else "", "split": "unlabeled" if not row["reliable_label"] else "labeled",
                          "speech_ms": speech_ms, "capture_speech_ms": int(row["capture_speech_ms"] or 0),
                          "from_wake": row.get("from_wake") == "True", "first_audio_at": int(row["first_audio_at"] or 0),
                          "audio_done_at": int(row["audio_done_at"] or 0), "preprocess": "original"})
    if args.vp_dir:
        vp = Path(args.vp_dir).resolve()
        observations = []
        turns_log = vp / "speaker_turns.jsonl"
        if turns_log.exists():
            for line in turns_log.read_text(encoding="utf-8").splitlines():
                try:
                    observations.append(json.loads(line))
                except ValueError:
                    pass
        for oi, obs in enumerate(observations):
            sample = obs.get("sample")
            path = vp / "recent" / sample if sample else None
            if not path or not path.exists():
                continue
            candidates = [r for r in rows if int(r["turn_idx"] or 0) == obs.get("turn") and
                          int(r["started_at"] or 0) - 5000 <= obs.get("ts", 0) <=
                          max(int(r["ended_at"] or 0), int(r["started_at"] or 0)) + 15000]
            row = candidates[0] if len(candidates) == 1 else None
            sid = row["session_id"] if row else ""
            cases.append({"id": f"recent_{oi:03d}_{Path(sample).stem}", "path": str(path),
                          "group": f"real:{sid}" if sid else f"recent_unmapped:{Path(sample).stem}",
                          "set": "recent_mapped" if row else "recent_unmapped", "source": "recent",
                          "session_id": sid, "turn_id": row["turn_id"] if row else "",
                          "started_at": int(row["started_at"] if row else obs.get("ts", 0)), "kind": "exact_turn",
                          "truth": row["reliable_label"] if row else "", "split": "labeled" if row and row["reliable_label"] else "unlabeled",
                          "speech_ms": int(obs.get("speech_ms") or 0), "capture_speech_ms": int(obs.get("speech_ms") or 0),
                          "from_wake": row.get("from_wake") == "True" if row else False,
                          "first_audio_at": int(row["first_audio_at"] or 0) if row else 0,
                          "audio_done_at": int(row["audio_done_at"] or 0) if row else 0, "preprocess": "original"})
    for case in _speaker_cases():
        group = case["id"]
        for token in ("s476t8", "s463t9"):
            if token in group:
                group = f"cross:{token}"
        if "lvl_" in group:
            group = "cross:level_recording"
        is_guard = case["id"].startswith("replay_")
        is_male_development = group in ("cross:s476t8", "cross:s463t9")
        case_set = "dev_guard" if is_guard else ("labeled_development" if is_male_development else "labeled_external")
        case_split = "dev_guard" if is_guard else ("development" if is_male_development else "final_test")
        cases.append({**case, "path": str(case["path"]), "group": group, "set": case_set,
                      "source": case["group"], "split": case_split, "speech_ms": 0, "preprocess": "original"})
    recorder = None
    if args.recorder_dataset:
        recorder = Path(args.recorder_dataset).resolve()
    else:
        candidates = sorted(DEFAULT_OUT.rglob("segments.json"), key=lambda p: p.stat().st_mtime)
        recorder = next((p.parent for p in reversed(candidates)
                         if "man_1229" in str(json.loads(p.read_text(encoding="utf-8")).get("source", ""))), None)
    if recorder:
        metadata = json.loads((recorder / "segments.json").read_text(encoding="utf-8"))
        for seg in metadata["segments"]:
            path = recorder / seg["path"]
            if path.exists():
                cases.append({"id": f"recorder_{seg['id']}", "path": str(path), "group": "recorder:man_1229",
                              "set": "labeled_recorder", "source": "phone_recorder", "truth": "owner_male",
                              "split": seg["split"], "speech_ms": 0, "preprocess": "original",
                              "base_case_id": seg["id"]})

    for case in cases:
        parts = Path(case["path"]).parts
        if "capture_archive" in parts:
            idx = parts.index("capture_archive")
            rel = Path(*parts[idx + 1:])
            if rel.parts and rel.parts[0] == "audio":
                case["device_rel"] = rel.as_posix()

    current_dump = Path(args.current_dump).resolve()
    current = _dump_vectors(current_dump)
    seginfo = json.loads(Path(args.current_seginfo).read_text(encoding="utf-8")) if args.current_seginfo else {}
    current_annotated = {"owner_male": [], "owner_female": []}
    for member in current_annotated:
        infos = [s for s in seginfo.get("male" if member == "owner_male" else "female", []) if not s.get("quar")]
        for i, vector in enumerate(current[member]):
            info = infos[i] if i < len(infos) else {}
            group = ""
            if info.get("ref") == "recorder_p0":
                group = "recorder:man_1229"
            elif info.get("ref") == "real_match_p0":
                group = "real:s1104"
            current_annotated[member].append({"embedding": vector, "source_group": group})
    original_path = Path(args.original_dump).resolve() if args.original_dump else ROOT / "tools" / "output" / "p97" / "emb_dump_before.json"
    original = _plain_vectors(_dump_vectors(original_path)) if original_path.exists() else _plain_vectors(current)
    male_core = current_annotated["owner_male"][:8]
    female = current_annotated["owner_female"]
    def make_lib(male, female_vectors):
        return {"owner_male": {"vectors": male}, "owner_female": {"vectors": female_vectors}}
    libraries = {
        "A_original": make_lib(original["owner_male"], original["owner_female"]),
        "B_current": make_lib(current_annotated["owner_male"], female),
        "C_recorder": make_lib(male_core + current_annotated["owner_male"][8:11], female),
        "D_natural": make_lib(male_core + current_annotated["owner_male"][11:12], female),
        "E_joint": make_lib(current_annotated["owner_male"], female),
        "core_sanitized": make_lib(male_core, female),
    }
    experiments = [{"name": name, "library": lib, "exclude_same_group": True}
                   for name, lib in (("A_original", "A_original"), ("B_current", "B_current"),
                                     ("C_recorder", "C_recorder"), ("D_natural", "D_natural"),
                                     ("E_joint", "E_joint"), ("G_top2", "E_joint"))]
    experiments[-1]["top_k"] = 2
    experiments.append({"name": "C_recorder_within_source_nonindependent", "library": "C_recorder",
                        "case_set": "labeled_recorder", "exclude_same_group": False})
    spec = {"version": 1, "mode": "offline_no_business_side_effects", "cases": cases,
            "libraries": libraries, "experiments": experiments,
            "notes": ["real_multi是同会话拼接音频，仅统计分布，不作为单轮准确率。",
                      "同一原始录音及增益/麦克风派生版本使用共同group；引用库命中同组时排除。",
                      "D_natural候选来自历史MATCH但无可靠身份标签，只允许分布分析，不作为准确率或新增注册依据。"]}
    out = Path(args.output).resolve() if args.output else inventory_path.parent / "replay"
    out.mkdir(parents=True, exist_ok=True)
    spec_path = out / "replay_spec.json"
    write_json(spec_path, spec)
    print(json.dumps({"ok": True, "spec": str(spec_path), "cases": len(cases),
                      "case_sets": {s: sum(c["set"] == s for c in cases) for s in sorted({c["set"] for c in cases})},
                      "experiments": len(experiments)}, ensure_ascii=False, indent=2))
    return 0


def replay_preprocess(args):
    """生成20ms分帧的归一化/VAD/实时截取对照；保留原文件，同组派生不算新验证样本。"""
    import numpy as np
    spec_path = Path(args.spec).resolve()
    spec = json.loads(spec_path.read_text(encoding="utf-8"))
    out = Path(args.output).resolve() if args.output else spec_path.parent / "preprocessed"
    wav_dir = out / "wavs"
    wav_dir.mkdir(parents=True, exist_ok=True)

    def normalize(samples):
        x = samples.astype(np.float64)
        rms = float(np.sqrt(np.mean(x * x) + 1e-9))
        gain = 1.0 if rms < 1.0 else min(8.0, max(0.25, (10 ** (-23 / 20) * 32768.0) / rms))
        peak = float(np.max(np.abs(x)) + 1e-9)
        gain = min(gain, 0.89 * 32768.0 / peak)
        return np.clip(np.rint(x * gain), -32768, 32767).astype("<i2")

    def vad_cut(samples, preroll_ms, max_ms):
        frame = 320
        usable = len(samples) // frame * frame
        if usable < frame:
            return samples
        x = samples[:usable].astype(np.float64)
        frames = x.reshape(-1, frame)
        rms = np.sqrt(np.mean(frames * frames, axis=1) + 1e-9)
        db = 20 * np.log10((rms + 1e-9) / 32768.0)
        noise = float(np.percentile(db, 20))
        active = db > max(noise + 9.0, -52.0)
        # 20ms帧；桥接300ms短停顿，保留显式前缀，模拟正式12秒采集上限。
        gap = 0
        for i, bit in enumerate(active):
            if bit:
                if 0 < gap <= 15:
                    active[i - gap:i] = True
                gap = 0
            else:
                gap += 1
        pre = int(preroll_ms // 20)
        post = 15
        regions = []
        start = None
        for i, bit in enumerate(np.r_[active, False]):
            if bit and start is None:
                start = i
            elif not bit and start is not None:
                regions.append((max(0, start - pre), min(len(active), i + post)))
                start = None
        if not regions:
            return samples[:usable]
        merged = []
        for a, b in regions:
            if merged and a <= merged[-1][1]:
                merged[-1][1] = max(merged[-1][1], b)
            else:
                merged.append([a, b])
        cut = np.concatenate([samples[a * frame:b * frame] for a, b in merged])
        limit = int(max_ms * 16 // frame * frame)
        return cut[:limit] if limit > 0 else cut

    variants = {"normalized": lambda x: normalize(x),
                "vad_trim": lambda x: vad_cut(x, 200, 12000),
                "normalized_vad": lambda x: vad_cut(normalize(x), 200, 12000),
                "capture_sim": lambda x: vad_cut(x, 2000, 12000)}
    new_cases = []
    for case in spec.get("cases", []):
        if case.get("preprocess", "original") != "original" or case.get("set") == "segment_real":
            continue
        if case.get("split") == "final_test" and not args.include_final:
            continue
        path = Path(case["path"])
        if not path.exists():
            continue
        samples = _read_wav(path)
        if case.get("set") == "real_multi":
            chunk_samples = 12000 * 16
            chunk_index = 0
            for start in range(0, len(samples), chunk_samples):
                chunk = samples[start:start + chunk_samples]
                if len(chunk) == 0:
                    continue
                usable = len(chunk) // 320 * 320
                if usable:
                    chunk = chunk[:usable]
                name = "stream_12s"
                target = wav_dir / f"{case['id']}_{name}_{chunk_index:03d}.wav"
                _write_wav(target, chunk)
                new_cases.append({**case, "id": f"{case['id']}_{name}_{chunk_index:03d}", "path": str(target),
                                  "set": "real_multi_stream", "base_case_id": case["id"], "preprocess": name,
                                  "speech_ms": len(chunk) // 16, "capture_speech_ms": len(chunk) // 16,
                                  "chunk_index": chunk_index, "chunk_start_ms": start // 16,
                                  "chunk_end_ms": (start + len(chunk)) // 16, "derived_same_group": True})
                chunk_index += 1
            continue
        for name, transform in variants.items():
            rel = f"{case['id']}_{name}.wav"
            target = wav_dir / rel
            transformed = transform(samples)
            _write_wav(target, transformed)
            new_cases.append({**case, "id": f"{case['id']}_{name}", "path": str(target),
                              "base_case_id": case.get("base_case_id") or case["id"],
                              "speech_ms": len(transformed) // 16 if name != "normalized" else case.get("speech_ms", 0),
                              "preprocess": name, "derived_same_group": True})
    out_spec = dict(spec)
    out_spec["cases"] = new_cases
    experiments = [dict(e) for e in spec.get("experiments", []) if e.get("preprocess", "original") == "original"]
    for name, preprocess in (("F_normalize", "normalized"), ("F_vad", "vad_trim"),
                             ("F_normalized_vad", "normalized_vad"), ("G_capture_sim", "capture_sim")):
        experiments.append({"name": name, "library": "B_current", "preprocess": preprocess,
                            "exclude_same_group": True})
    out_spec["experiments"] = experiments
    target = out / "preprocessed_spec.json"
    write_json(target, out_spec)
    print(json.dumps({"ok": True, "spec": str(target), "derived_cases": len(new_cases),
                      "final_test_included": bool(args.include_final),
                      "framing": "20ms/320 samples", "capture_sim": "VAD+2000ms preroll+12000ms cap"},
                     ensure_ascii=False, indent=2))
    return 0


def _replay_snapshot(adb, serial):
    commands = {
        "databases": [adb, "-s", serial, "shell", "run-as", PKG, "sha256sum",
                      "databases/deskpet.db", "databases/deskpet.db-wal", "databases/deskpet_chat.db",
                      "databases/deskpet_chat.db-wal", "databases/deskpet_capture.db", "databases/deskpet_capture.db-wal",
                      "shared_prefs/household_prefs.xml"],
        "speaker_observations": [adb, "-s", serial, "shell", "sha256sum", f"{EXTERNAL}/vp/speaker_turns.jsonl",
                                 f"{EXTERNAL}/vp/learning_audit.jsonl"],
        "recent": [adb, "-s", serial, "shell", "sha256sum", f"{EXTERNAL}/vp/recent/*.wav"],
    }
    result = {}
    for name, cmd in commands.items():
        p = subprocess.run(cmd, capture_output=True, text=True, errors="replace", timeout=120)
        result[name] = {"exit": p.returncode, "stdout": (p.stdout or "").strip(),
                        "stderr": (p.stderr or "").strip()[-500:]}
    result["voiceprint_fingerprint"] = p5.debug_cmd(adb, serial, "speaker fingerprint")
    return result


def speaker_replay(args):
    if not getattr(args, "pause_listening", False):
        return _speaker_replay_impl(args)
    adb, serial = require_target(args.target, args.serial)
    desktop = p5.debug_cmd(adb, serial, "voice desktop state")
    kws = p5.debug_cmd(adb, serial, "voice desktop kws state")
    desktop_enabled = bool((desktop.get("session") or {}).get("desktop_mode", True))
    kws_enabled = bool(kws.get("desktop_kws_enabled", True))
    p5.debug_cmd(adb, serial, "voice desktop off")
    p5.debug_cmd(adb, serial, "voice desktop kws off")
    try:
        return _speaker_replay_impl(args)
    finally:
        p5.debug_cmd(adb, serial, "voice desktop on" if desktop_enabled else "voice desktop off")
        p5.debug_cmd(adb, serial, "voice desktop kws on" if kws_enabled else "voice desktop kws off")


def _speaker_replay_impl(args):
    """在vivo执行正式核心只读回放，并验证业务数据前后哈希不变。"""
    spec_path = Path(args.spec).resolve()
    spec = json.loads(spec_path.read_text(encoding="utf-8"))
    if args.experiments:
        selected = set(args.experiments.split(","))
        spec["experiments"] = [e for e in spec.get("experiments", []) if e.get("name") in selected]
    if args.case_sets:
        selected_sets = set(args.case_sets.split(","))
        spec["cases"] = [c for c in spec.get("cases", []) if c.get("set", "default") in selected_sets]
    if args.case_ids:
        selected_ids = set(args.case_ids.split(","))
        spec["cases"] = [c for c in spec.get("cases", []) if c.get("id") in selected_ids]
    if args.exclude_case_sets:
        excluded_sets = set(args.exclude_case_sets.split(","))
        spec["cases"] = [c for c in spec.get("cases", []) if c.get("set", "default") not in excluded_sets]
    if args.preprocess:
        spec["cases"] = [c for c in spec.get("cases", []) if c.get("preprocess", "original") == args.preprocess]
        for exp in spec.get("experiments", []):
            exp["preprocess"] = args.preprocess
    out = Path(args.output).resolve() if args.output else spec_path.parent / "replay_run"
    out.mkdir(parents=True, exist_ok=True)
    adb, serial = require_target(args.target, args.serial)
    before = _replay_snapshot(adb, serial)
    remote_root = f"{EXTERNAL}/vp/replay"
    subprocess.run([adb, "-s", serial, "shell", "mkdir", "-p", f"{remote_root}/inputs", f"{remote_root}/results"],
                   check=True, timeout=30)
    staging = out / "device_inputs"
    staging.mkdir(parents=True, exist_ok=True)
    device_audio = set()
    if any(c.get("device_rel") for c in spec.get("cases", [])):
        p = subprocess.run([adb, "-s", serial, "shell", "find", f"{EXTERNAL}/audio", "-type", "f"],
                           capture_output=True, text=True, errors="replace", timeout=180)
        device_audio = {line.strip() for line in (p.stdout or "").splitlines() if line.strip().startswith(EXTERNAL + "/audio/")}
    for i, case in enumerate(spec.get("cases", [])):
        device_rel = case.get("device_rel")
        if device_rel and f"{EXTERNAL}/{device_rel}" in device_audio:
            case["path"] = f"{EXTERNAL}/{device_rel}"
            continue
        local = Path(case["path"]).resolve()
        if not local.exists():
            continue
        safe = re.sub(r"[^A-Za-z0-9_.-]", "_", case.get("id") or f"case_{i}")
        remote_name = f"{i:04d}_{safe}.wav"
        staged = staging / remote_name
        if not staged.exists():
            try:
                os.link(local, staged)
            except OSError:
                shutil.copyfile(local, staged)
        case["path"] = f"{remote_root}/inputs/{remote_name}"
    if any(staging.iterdir()):
        subprocess.run([adb, "-s", serial, "push", str(staging) + "/.", f"{remote_root}/inputs/"],
                       check=True, capture_output=True, timeout=1800)
    runtime_spec = out / "runtime_spec.json"
    reused_audio = sum(str(c.get("path", "")).startswith(EXTERNAL + "/audio/") for c in spec.get("cases", []))
    pushed_audio = sum(str(c.get("path", "")).startswith(remote_root + "/inputs/") for c in spec.get("cases", []))
    write_json(runtime_spec, spec)
    remote_spec = f"{remote_root}/{runtime_spec.name}"
    subprocess.run([adb, "-s", serial, "push", str(runtime_spec), remote_spec], check=True,
                   capture_output=True, timeout=120)
    reply = p5.debug_cmd(adb, serial, f"speaker replay {remote_spec}", wait=args.timeout, poll=1.0)
    if not reply.get("ok") or not reply.get("path"):
        write_json(out / "replay_run.json", {"ok": False, "reply": reply})
        print(json.dumps({"ok": False, "reply": reply}, ensure_ascii=False, indent=2))
        return 2
    local_result = out / (spec_path.stem + "_result.json")
    with local_result.open("w", encoding="utf-8") as fh:
        p = subprocess.run([adb, "-s", serial, "exec-out", "cat", reply["path"]], stdout=fh,
                           stderr=subprocess.PIPE, timeout=180)
    if p.returncode != 0:
        raise RuntimeError(p.stderr.decode("utf-8", errors="replace")[-500:])
    after = _replay_snapshot(adb, serial)
    unchanged = before == after
    result = json.loads(local_result.read_text(encoding="utf-8"))
    summary = {"ok": bool(result.get("ok")) and unchanged, "result": str(local_result),
               "cases": result.get("cases"), "experiments": result.get("experiments"),
               "result_rows": len(result.get("results") or []), "business_snapshot_unchanged": unchanged,
               "device_audio_reused": reused_audio, "audio_files_pushed": pushed_audio,
               "before": before, "after": after, "reply": reply}
    write_json(out / "replay_run.json", summary)
    print(json.dumps({k: v for k, v in summary.items() if k not in ("before", "after", "reply")},
                     ensure_ascii=False, indent=2))
    return 0 if summary["ok"] else 2


def _audio_quality_detail(path, case):
    import numpy as np
    samples = _read_wav(Path(path))
    x = samples.astype(np.float64)
    frame = 320
    usable = len(x) // frame * frame
    frames = x[:usable].reshape(-1, frame) if usable else np.zeros((0, frame))
    rms_frames = np.sqrt(np.mean(frames * frames, axis=1) + 1e-9) if len(frames) else np.zeros(0)
    db = 20 * np.log10((rms_frames + 1e-9) / 32768.0) if len(frames) else np.zeros(0)
    noise = float(np.percentile(db, 20)) if len(db) else -99.0
    active = db > max(noise + 9.0, -52.0) if len(db) else np.zeros(0, dtype=bool)
    rms = float(np.sqrt(np.mean(x * x) + 1e-9)) if len(x) else 0.0
    peak = int(np.max(np.abs(samples))) if len(samples) else 0
    gain_step = 0.0
    if len(db) >= 11:
        smooth = np.array([np.median(db[max(0, i - 2):min(len(db), i + 3)]) for i in range(len(db))])
        gain_step = float(np.max(np.abs(np.diff(smooth))))
    start = int(case.get("started_at") or 0)
    speech_ms = int(case.get("speech_ms") or 0)
    first_audio = int(case.get("first_audio_at") or 0)
    audio_done = int(case.get("audio_done_at") or 0)
    overlap = bool(start and speech_ms and first_audio and audio_done and
                   start <= audio_done and start + speech_ms >= first_audio)
    return {
        "duration_ms": len(samples) // 16,
        "voiced_ms_local": int(np.sum(active) * 20),
        "rms_dbfs": round(20 * np.log10((rms + 1e-9) / 32768.0), 3),
        "peak": peak, "peak_dbfs": round(20 * np.log10((peak + 1e-9) / 32768.0), 3),
        "clipping_ratio": round(float(np.mean(np.abs(samples) >= 32000)), 7) if len(samples) else 0.0,
        "silence_ratio": round(1.0 - float(np.mean(active)), 5) if len(active) else 1.0,
        "snr_db_local": round(float(np.percentile(db[active], 50) - noise), 3) if np.any(active) else 0.0,
        "noise_dbfs_local": round(noise, 3),
        "possible_head_cut": bool(len(active) >= 2 and np.all(active[:2])),
        "possible_tail_cut": bool(len(active) >= 2 and np.all(active[-2:])),
        "max_gain_step_db": round(gain_step, 3), "gain_step_possible": gain_step >= 15.0,
        "assistant_overlap_possible": overlap,
    }


def replay_report(args):
    """合并正式回放与逐文件质量；无标签音频只报分布，不报准确率。"""
    result_path = Path(args.result).resolve()
    spec_path = Path(args.spec).resolve()
    result = json.loads(result_path.read_text(encoding="utf-8"))
    spec = json.loads(spec_path.read_text(encoding="utf-8"))
    cases = {c["id"]: c for c in spec.get("cases", [])}
    runtime_path = result_path.parent / "runtime_spec.json"
    runtime_cases = {}
    if runtime_path.exists():
        runtime = json.loads(runtime_path.read_text(encoding="utf-8"))
        runtime_cases = {c["id"]: c for c in runtime.get("cases", [])}
    out = Path(args.output).resolve() if args.output else result_path.parent / "report"
    out.mkdir(parents=True, exist_ok=True)
    quality_cache = {}
    rows = []
    for raw in result.get("results", []):
        cid = raw.get("id", "")
        case = cases.get(cid) or runtime_cases.get(cid) or {}
        if cid not in quality_cache:
            path = case.get("path", "")
            try:
                quality_cache[cid] = _audio_quality_detail(path, case) if path and Path(path).exists() else {}
            except (OSError, ValueError):
                quality_cache[cid] = {"quality_error": "local_audio_read_failed"}
        quality = quality_cache[cid]
        scores = raw.get("scores") or {}
        android_q = raw.get("quality") or {}
        decision = raw.get("decision", "ERROR" if raw.get("error") else "NO_RESULT")
        failure = {"MATCH": "", "UNKNOWN_SHORT": "below_min_speech", "UNKNOWN_LOW": "below_threshold",
                   "UNKNOWN_MARGIN": "ambiguous_margin", "NO_REF": "no_reference", "ERROR": "model_or_audio_error",
                   "NO_RESULT": "no_result"}.get(decision, "audio_read_failed" if raw.get("error") else "other")
        row = {k: raw.get(k, case.get(k, "")) for k in
               ("experiment", "id", "group", "set", "source", "session_id", "turn_id", "started_at", "kind",
                "truth", "split", "preprocess", "base_case_id", "capture_speech_ms", "from_wake", "segment_kind", "outcome",
                "chunk_index", "chunk_start_ms", "chunk_end_ms")}
        row.update(quality)
        row.update({"speech_ms": raw.get("speech_ms", case.get("speech_ms", "")),
                    "voiced_ms_android": android_q.get("voiced_ms", ""),
                    "android_quality_ok": android_q.get("ok", ""), "android_quality_reason": android_q.get("reason", ""),
                    "male_score": scores.get("owner_male", ""), "female_score": scores.get("owner_female", ""),
                    "similarity": raw.get("similarity", ""), "runner_up": raw.get("runner_up", ""),
                    "score_margin": raw.get("margin", ""), "decision": decision,
                    "speaker": raw.get("speaker", "unknown"), "failure_reason": failure,
                    "infer_ms": raw.get("infer_ms", 0), "model_result_covered": bool(raw.get("infer_ms", 0)),
                    "first_turn": str(case.get("turn_id", "")).endswith("_t1") if case.get("turn_id") else "",
                    "distance_truth": "UNAVAILABLE"})
        rows.append(row)
    fields = []
    for row in rows:
        for key in row:
            if key not in fields:
                fields.append(key)
    for name, selected in (("all_replay_results.csv", rows),
                           ("real_recording_results.csv", [r for r in rows if r.get("source") in ("capture", "recent", "capture_segment")])):
        with (out / name).open("w", encoding="utf-8-sig", newline="") as fh:
            writer = csv.DictWriter(fh, fieldnames=fields, extrasaction="ignore")
            writer.writeheader()
            writer.writerows(selected)
    failures = {}
    for row in rows:
        if row["failure_reason"]:
            key = f"{row['experiment']}:{row['failure_reason']}"
            failures[key] = failures.get(key, 0) + 1
    comparison = []
    for exp in sorted({r["experiment"] for r in rows}):
        selected = [r for r in rows if r["experiment"] == exp]
        labeled = [r for r in selected if r.get("truth")]
        male = [r for r in labeled if r["truth"] == "owner_male"]
        female = [r for r in labeled if r["truth"] == "owner_female"]
        negative = [r for r in labeled if r["truth"] == "unknown"]
        natural = [r for r in selected if r.get("set") in ("real_single", "recent_mapped", "recent_unmapped")]
        multi_stream = [r for r in selected if r.get("set") == "real_multi_stream"]
        segment_rows_for_exp = [r for r in selected if r.get("source") == "capture_segment"]
        final_male = [r for r in male if r.get("split") == "final_test"]
        development_male = [r for r in male if r.get("split") == "development"]
        final_negative = [r for r in negative if r.get("split") == "final_test"]
        eligible = [r for r in selected if int(r.get("speech_ms") or 0) >= 1200]
        final_male_groups = {}
        for r in final_male:
            final_male_groups.setdefault(r.get("group") or r.get("id"), []).append(r)
        comparison.append({
            "experiment": exp, "rows": len(selected),
            "model_coverage": round(sum(r["model_result_covered"] for r in selected) / max(1, len(selected)), 5),
            "eligible_n": len(eligible),
            "eligible_model_coverage": round(sum(r["model_result_covered"] for r in eligible) / max(1, len(eligible)), 5),
            "natural_unlabeled_n": sum(not r.get("truth") for r in natural),
            "natural_match_male_distribution": sum(r["decision"] == "MATCH" and r["speaker"] == "owner_male" for r in natural),
            "natural_match_female_distribution": sum(r["decision"] == "MATCH" and r["speaker"] == "owner_female" for r in natural),
            "multi_stream_n": len(multi_stream),
            "multi_stream_match_male": sum(r["decision"] == "MATCH" and r["speaker"] == "owner_male" for r in multi_stream),
            "multi_stream_match_female": sum(r["decision"] == "MATCH" and r["speaker"] == "owner_female" for r in multi_stream),
            "multi_stream_short": sum(r["decision"] == "UNKNOWN_SHORT" for r in multi_stream),
            "segment_unlabeled_n": len(segment_rows_for_exp),
            "segment_match_male_distribution": sum(r["decision"] == "MATCH" and r["speaker"] == "owner_male" for r in segment_rows_for_exp),
            "segment_match_female_distribution": sum(r["decision"] == "MATCH" and r["speaker"] == "owner_female" for r in segment_rows_for_exp),
            "segment_short": sum(r["decision"] == "UNKNOWN_SHORT" for r in segment_rows_for_exp),
            "all_labeled_male_n": len(male), "all_labeled_male_correct": sum(r["speaker"] == "owner_male" and r["decision"] == "MATCH" for r in male),
            "all_labeled_female_n": len(female), "all_labeled_female_correct": sum(r["speaker"] == "owner_female" and r["decision"] == "MATCH" for r in female),
            "development_male_n": len(development_male),
            "development_male_correct": sum(r["speaker"] == "owner_male" and r["decision"] == "MATCH" for r in development_male),
            "final_male_n": len(final_male), "final_male_correct": sum(r["speaker"] == "owner_male" and r["decision"] == "MATCH" for r in final_male),
            "final_male_independent_groups": len(final_male_groups),
            "final_male_groups_all_variants_correct": sum(all(x["speaker"] == "owner_male" and x["decision"] == "MATCH" for x in items)
                for items in final_male_groups.values()),
            "negative_n": len(negative), "negative_false_accept": sum(r["decision"] == "MATCH" for r in negative),
            "final_negative_n": len(final_negative),
            "final_negative_false_accept": sum(r["decision"] == "MATCH" for r in final_negative),
            "cross_member_false_accept": sum(r["truth"] in ("owner_male", "owner_female") and r["decision"] == "MATCH" and
                                               r["speaker"] not in (r["truth"], "unknown") for r in labeled),
            "accuracy_note": "同一原始录音reference/validation只作组内对照；real_multi及无标签recent不算准确率",
        })
    with (out / "experiment_comparison.csv").open("w", encoding="utf-8-sig", newline="") as fh:
        writer = csv.DictWriter(fh, fieldnames=list(comparison[0]) if comparison else ["experiment"])
        writer.writeheader()
        writer.writerows(comparison)
    baseline = [r for r in rows if r["experiment"] == "B_current" and r.get("source") in ("capture", "recent") and
                r.get("preprocess") == "original" and isinstance(r.get("male_score"), (int, float))]
    analysis_rows = baseline or [r for r in rows if r["experiment"] == "B_current" and r.get("source") == "capture_segment"]
    analysis_rows = [r for r in analysis_rows if isinstance(r.get("male_score"), (int, float))]
    correlations = {}
    for key in ("rms_dbfs", "snr_db_local", "duration_ms", "silence_ratio"):
        pairs = [(float(r["male_score"]), float(r[key])) for r in analysis_rows if isinstance(r.get(key), (int, float))]
        if len(pairs) >= 3:
            import numpy as np
            correlations[f"male_score_vs_{key}"] = round(float(np.corrcoef(np.array(pairs).T)[0, 1]), 5)
    group_rows = []

    def add_group(exp, category, value, selected):
        if not selected:
            return
        male_scores = sorted(float(r["male_score"]) for r in selected if isinstance(r.get("male_score"), (int, float)))
        labeled = [r for r in selected if r.get("truth")]
        group_rows.append({"experiment": exp, "category": category, "group": value, "n": len(selected),
                           "match_male": sum(r["decision"] == "MATCH" and r["speaker"] == "owner_male" for r in selected),
                           "match_female": sum(r["decision"] == "MATCH" and r["speaker"] == "owner_female" for r in selected),
                           "unknown_low": sum(r["decision"] == "UNKNOWN_LOW" for r in selected),
                           "unknown_short": sum(r["decision"] == "UNKNOWN_SHORT" for r in selected),
                           "male_score_p50": _signed_pct(male_scores, 0.5) if male_scores else "",
                           "infer_ms_p50": _pct([float(r["infer_ms"]) for r in selected], 0.5),
                           "model_infer_ms_p50": _pct([float(r["infer_ms"]) for r in selected if float(r["infer_ms"]) > 0], 0.5),
                           "labeled_n": len(labeled),
                           "labeled_correct": sum(r["decision"] == "MATCH" and r["speaker"] == r["truth"] for r in labeled)})

    real_rms = sorted(float(r["rms_dbfs"]) for r in rows if r.get("source") in ("capture", "recent") and
                      isinstance(r.get("rms_dbfs"), (int, float)))
    rms_q = [_signed_pct(real_rms, q) for q in (0.25, 0.5, 0.75)] if real_rms else []
    for exp in sorted({r["experiment"] for r in rows}):
        selected = [r for r in rows if r["experiment"] == exp]
        add_group(exp, "source", "dedicated_phone_recorder", [r for r in selected if r.get("source") == "phone_recorder"])
        add_group(exp, "source", "natural_exact_single", [r for r in selected if r.get("set") == "real_single"])
        add_group(exp, "source", "natural_recent_exact", [r for r in selected if r.get("set") in ("recent_mapped", "recent_unmapped")])
        add_group(exp, "source", "natural_multi_concatenated", [r for r in selected if r.get("set") == "real_multi"])
        add_group(exp, "source", "standalone_segments_unlabeled", [r for r in selected if r.get("set") == "segment_real"])
        for outcome in sorted({str(r.get("outcome")) for r in selected if r.get("set") == "segment_real"}):
            add_group(exp, "segment_outcome", outcome, [r for r in selected if r.get("set") == "segment_real" and str(r.get("outcome")) == outcome])
        for segment_kind in sorted({str(r.get("segment_kind")) for r in selected if r.get("set") == "segment_real"}):
            add_group(exp, "segment_kind", segment_kind, [r for r in selected if r.get("set") == "segment_real" and str(r.get("segment_kind")) == segment_kind])
        for kind in sorted({str(r.get("kind")) for r in selected}):
            add_group(exp, "capture_chain", kind, [r for r in selected if str(r.get("kind")) == kind])
        for label, predicate in (("lt_1200ms", lambda ms: ms < 1200), ("1200_2499ms", lambda ms: 1200 <= ms < 2500),
                                 ("ge_2500ms", lambda ms: ms >= 2500)):
            add_group(exp, "speech_length", label, [r for r in selected if predicate(int(r.get("speech_ms") or r.get("duration_ms") or 0))])
        add_group(exp, "turn_position", "first_turn", [r for r in selected if r.get("first_turn") is True])
        add_group(exp, "turn_position", "follow_up", [r for r in selected if r.get("first_turn") is False])
        add_group(exp, "background", "snr_lt_12db", [r for r in selected if isinstance(r.get("snr_db_local"), (int, float)) and r["snr_db_local"] < 12])
        add_group(exp, "background", "snr_ge_12db", [r for r in selected if isinstance(r.get("snr_db_local"), (int, float)) and r["snr_db_local"] >= 12])
        if rms_q:
            for qi in range(4):
                def in_quartile(r):
                    if r.get("source") not in ("capture", "recent") or not isinstance(r.get("rms_dbfs"), (int, float)):
                        return False
                    value = float(r["rms_dbfs"])
                    lo = -float("inf") if qi == 0 else rms_q[qi - 1]
                    hi = float("inf") if qi == 3 else rms_q[qi]
                    return lo <= value < hi
                add_group(exp, "rms_proxy_not_distance", f"q{qi + 1}", [r for r in selected if in_quartile(r)])
    with (out / "quality_group_analysis.csv").open("w", encoding="utf-8-sig", newline="") as fh:
        writer = csv.DictWriter(fh, fieldnames=list(group_rows[0]) if group_rows else ["experiment"])
        writer.writeheader()
        writer.writerows(group_rows)
    pair_rows = []
    for exp in sorted({r["experiment"] for r in rows}):
        by_group = {}
        for r in rows:
            if r["experiment"] == exp and r.get("kind") in ("raw", "proc"):
                by_group.setdefault(r.get("group"), {})[r["kind"]] = r
        for group, pair in sorted(by_group.items()):
            if "raw" not in pair or "proc" not in pair:
                continue
            raw, proc = pair["raw"], pair["proc"]
            pair_rows.append({"experiment": exp, "group": group, "set": raw.get("set"),
                              "raw_duration_ms": raw.get("duration_ms"), "proc_duration_ms": proc.get("duration_ms"),
                              "raw_rms_dbfs": raw.get("rms_dbfs"), "proc_rms_dbfs": proc.get("rms_dbfs"),
                              "raw_male_score": raw.get("male_score"), "proc_male_score": proc.get("male_score"),
                              "male_score_proc_minus_raw": (float(proc["male_score"]) - float(raw["male_score"]))
                                  if isinstance(raw.get("male_score"), (int, float)) and isinstance(proc.get("male_score"), (int, float)) else "",
                              "raw_decision": raw.get("decision"), "proc_decision": proc.get("decision"),
                              "decision_changed": raw.get("decision") != proc.get("decision")})
    with (out / "raw_proc_pair_analysis.csv").open("w", encoding="utf-8-sig", newline="") as fh:
        writer = csv.DictWriter(fh, fieldnames=list(pair_rows[0]) if pair_rows else ["experiment"])
        writer.writeheader()
        writer.writerows(pair_rows)
    summary = {"rows": len(rows), "real_rows": sum(r.get("source") in ("capture", "recent", "capture_segment") for r in rows),
               "failure_reason_counts": failures, "quality_correlations": correlations,
               "distance_labels_available": False,
               "assistant_overlap_possible": sum(r.get("assistant_overlap_possible") is True for r in rows),
               "head_tail_cut_note": "边界高能量只能标记可能截断，不能代替人工听音",
               "gain_step_note": "15dB平滑帧跳变只是增益突变筛查，正常语音动态也可能触发",
               "unlabeled_policy": "真实无标签样本仅统计MATCH分布；multi-turn会话拼接不用于单轮准确率"}
    write_json(out / "failure_summary.json", summary)
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
        if analysis_rows:
            fig, ax = plt.subplots(figsize=(8, 5))
            ax.hist([float(r["male_score"]) for r in analysis_rows], bins=20, alpha=0.65, label="male max")
            ax.hist([float(r["female_score"]) for r in analysis_rows if isinstance(r.get("female_score"), (int, float))],
                    bins=20, alpha=0.55, label="female max")
            ax.set(xlabel="cosine similarity", ylabel="recording count", title="B_current real-recording score distribution")
            ax.legend()
            fig.tight_layout()
            fig.savefig(out / "similarity_distribution.png", dpi=150)
            plt.close(fig)
            fig, axes = plt.subplots(1, 2, figsize=(11, 4.5))
            for ax, key in zip(axes, ("rms_dbfs", "snr_db_local")):
                ax.scatter([float(r[key]) for r in analysis_rows], [float(r["male_score"]) for r in analysis_rows],
                           c=["tab:red" if r["decision"] == "MATCH" else "tab:blue" for r in analysis_rows], alpha=0.65)
                ax.set(xlabel=key, ylabel="male max similarity")
            fig.tight_layout()
            fig.savefig(out / "quality_similarity.png", dpi=150)
            plt.close(fig)
    except ImportError:
        summary["plots"] = "NOT_GENERATED_MATPLOTLIB_MISSING"
        write_json(out / "failure_summary.json", summary)
    print(json.dumps({"ok": True, "output": str(out), "rows": len(rows),
                      "real_rows": summary["real_rows"], "experiments": len(comparison),
                      "plots": (out / "similarity_distribution.png").exists()}, ensure_ascii=False, indent=2))
    return 0


def speaker_dump(args):
    """只读导出当前声纹诊断到仓库外，用于与任务前备份校验；不上传、不修改注册库。"""
    adb, serial = require_target(args.target, args.serial)
    out = Path(args.output).resolve()
    out.mkdir(parents=True, exist_ok=True)
    dump = p5.debug_cmd(adb, serial, "speaker dump", wait=30)
    if dump.get("ok") and dump.get("path"):
        with (out / "emb_dump.json").open("w", encoding="utf-8") as fh:
            p = subprocess.run([adb, "-s", serial, "exec-out", "cat", dump["path"]], stdout=fh,
                               stderr=subprocess.PIPE, timeout=60)
        if p.returncode != 0:
            raise RuntimeError(p.stderr.decode("utf-8", errors="replace")[-300:])
    else:
        write_json(out / "emb_dump_error.json", dump)
    seg = p5.debug_cmd(adb, serial, "speaker seginfo")
    write_json(out / "seginfo.json", seg)
    fingerprint = p5.debug_cmd(adb, serial, "speaker fingerprint")
    write_json(out / "fingerprint.json", fingerprint)
    print(json.dumps({"ok": bool(dump.get("ok")) and bool(seg.get("ok")),
                      "output": str(out), "male": len(seg.get("male") or []),
                      "female": len(seg.get("female") or []), "fingerprint": fingerprint}, ensure_ascii=False, indent=2))
    return 0


def speaker_verify(args):
    """正式SpeakerEngine回放独立正负样本：复用设备动态参数，不在Python重复判定。"""
    dataset = Path(args.dataset).resolve()
    metadata = json.loads((dataset / "segments.json").read_text(encoding="utf-8"))
    cases = []
    for seg in metadata["segments"]:
        if seg["split"] == "validation":
            cases.append({"id": seg["id"], "path": str((dataset / seg["path"]).resolve()),
                          "truth": "owner_male", "group": "recorder:man_1229", "set": "labeled"})
    for case in _speaker_cases():
        if case["group"] == "negative":
            cases.append({"id": case["id"], "path": str(case["path"].resolve()), "truth": "unknown",
                          "group": case["id"], "set": "labeled"})
    spec = {"cases": cases, "libraries": {"current": {"current": True}},
            "experiments": [{"name": "current_formal", "library": "current", "exclude_same_group": False}]}
    spec_path = dataset / "formal_replay_spec.json"
    write_json(spec_path, spec)
    run_args = argparse.Namespace(spec=str(spec_path), output=str(dataset / "formal_replay"),
                                  experiments="current_formal", target=args.target, serial=args.serial, timeout=900,
                                  case_sets=None, exclude_case_sets=None, preprocess=None, pause_listening=True, case_ids=None)
    rc = speaker_replay(run_args)
    result_path = dataset / "formal_replay" / "formal_replay_spec_result.json"
    if not result_path.exists():
        return rc
    raw = json.loads(result_path.read_text(encoding="utf-8"))
    rows = raw.get("results") or []
    results = []
    for case in cases:
        row = next((r for r in rows if r.get("id") == case["id"]), {"id": case["id"], "error": "missing_result"})
        speaker = row.get("speaker", "unknown")
        decision = row.get("decision", "ERROR")
        passed = (speaker == case["truth"]) if case["truth"] != "unknown" else decision != "MATCH"
        results.append({"id": case["id"], "truth": case["truth"], "pass": bool(row.get("ok")) and passed,
                        "decision": decision, "speaker": speaker, "similarity": row.get("similarity"),
                        "runner": row.get("runner_up"), "scores": row.get("scores"),
                        "infer_ms": row.get("infer_ms"), "quality": row.get("quality")})
    positives = [r for r in results if r["truth"] == "owner_male"]
    negatives = [r for r in results if r["truth"] == "unknown"]
    output = {"ok": all(r.get("pass") for r in results),
              "positive_pass": sum(bool(r.get("pass")) for r in positives), "positive_n": len(positives),
              "negative_false_accept": sum(r.get("decision") == "MATCH" for r in negatives),
              "negative_n": len(negatives), "results": results,
              "note": "正式SpeakerEngine只读回放；动态threshold/margin/minSpeechMs与质量/最短时长一致；无自动学习或业务库写入",
              "same_original_recording_group": "recorder:man_1229；4条validation不是独立跨场景集"}
    write_json(dataset / "device_verification.json", output)
    print(json.dumps({k: v for k, v in output.items() if k != "results"}, ensure_ascii=False, indent=2))
    return 0 if output["ok"] else 2


def capture_index_pull(args):
    """只读拉取采集索引（不扫描/复制音频、不改exported标记）。"""
    adb, serial = require_target(args.target, args.serial)
    out = Path(args.scene).resolve() / "capture_archive" / "index"
    out.mkdir(parents=True, exist_ok=True)
    remote_root = f"{EXTERNAL}/captures/index"
    p = subprocess.run([adb, "-s", serial, "shell", "ls", remote_root],
                       capture_output=True, text=True, errors="replace", timeout=60)
    names = [x.strip() for x in (p.stdout or "").splitlines() if x.strip().endswith(".jsonl")]
    pulled = []
    for name in names:
        local = out / name
        tmp = out / (name + ".tmp")
        with open(tmp, "wb") as fh:
            cp = subprocess.run([adb, "-s", serial, "exec-out", "cat", f"{remote_root}/{name}"],
                                stdout=fh, stderr=subprocess.PIPE, timeout=120)
        if cp.returncode != 0:
            tmp.unlink(missing_ok=True)
            raise RuntimeError(cp.stderr.decode("utf-8", errors="replace")[-500:])
        os.replace(tmp, local)
        pulled.append({"name": name, "bytes": local.stat().st_size})
    print(json.dumps({"ok": True, "output": str(out), "files": pulled}, ensure_ascii=False, indent=2))
    return 0 if pulled else 2


def voiceprint_pull(args):
    """逐文件复制声纹诊断目录，避免 adb pull remote/. 在 Windows 的目录异常。"""
    adb, serial = require_target(args.target, args.serial)
    stamp = time.strftime("%Y%m%d_%H%M%S")
    out = Path(args.output).resolve() if args.output else DEFAULT_OUT / "voiceprints" / stamp
    out.mkdir(parents=True, exist_ok=True)
    remote_root = f"{EXTERNAL}/vp"
    p = subprocess.run([adb, "-s", serial, "shell", "find", remote_root, "-maxdepth", "3", "-type", "f"],
                       capture_output=True, text=True, errors="replace", timeout=120)
    files = [x.strip() for x in (p.stdout or "").splitlines() if x.strip().startswith(remote_root + "/")]
    pulled = []
    warnings = []
    for remote in files:
        rel = remote[len(remote_root):].lstrip("/")
        local = out / rel
        local.parent.mkdir(parents=True, exist_ok=True)
        try:
            with open(local, "wb") as fh:
                cp = subprocess.run([adb, "-s", serial, "exec-out", "cat", remote],
                                    stdout=fh, stderr=subprocess.PIPE, timeout=120)
            if cp.returncode == 0:
                pulled.append({"path": rel, "bytes": local.stat().st_size})
            else:
                warnings.append({"path": rel, "stderr": cp.stderr.decode("utf-8", errors="replace")[-300:]})
                local.unlink(missing_ok=True)
        except Exception as exc:
            warnings.append({"path": rel, "error": type(exc).__name__})
            local.unlink(missing_ok=True)
    write_json(out / "pull_manifest.json", {"source": remote_root, "files": pulled, "warnings": warnings})
    print(json.dumps({"ok": not warnings, "output": str(out), "files": len(pulled),
                      "bytes": sum(x["bytes"] for x in pulled), "warnings": warnings}, ensure_ascii=False, indent=2))
    return 0 if pulled else 2


def media_scan(args):
    """定位并复制最近一段约三分钟的录音；设备原文件保持不变。"""
    adb, serial = require_target(args.target, args.serial)
    stamp = time.strftime("%Y%m%d_%H%M%S")
    out = Path(args.output) if args.output else DEFAULT_OUT / "recorder" / stamp
    out.mkdir(parents=True, exist_ok=True)
    warnings = []

    def query(name, shell_args, timeout=90):
        try:
            p = subprocess.run([adb, "-s", serial, "shell"] + shell_args,
                               capture_output=True, text=True, errors="replace", timeout=timeout)
            text = p.stdout or ""
            (out / name).write_text(text, encoding="utf-8", errors="replace")
            if p.returncode != 0:
                warnings.append({"name": name, "stderr": (p.stderr or "")[-300:]})
            return text
        except Exception as exc:
            warnings.append({"name": name, "error": type(exc).__name__})
            return ""

    raw = query("mediastore_audio.txt", [
        "content", "query", "--uri", "content://media/external/audio/media",
        "--projection", "_display_name:date_modified:duration:_size:_data", "--sort", "date_modified",
    ])
    candidates = {}
    for line in raw.splitlines():
        if not line.startswith("Row:"):
            continue
        fields = {}
        body = line.split(" ", 2)[-1]
        parts = re.split(r",\s*(?=[A-Za-z_][A-Za-z0-9_]*=)", body)
        for part in parts:
            if "=" in part:
                k, v = part.split("=", 1)
                fields[k.strip()] = v.strip()
        path = fields.get("_data", "")
        if not path:
            continue
        try:
            modified = int(fields.get("date_modified", "0")) * 1000
        except ValueError:
            modified = 0
        try:
            duration = int(fields.get("duration", "0"))
        except ValueError:
            duration = 0
        try:
            size = int(fields.get("_size", "0"))
        except ValueError:
            size = 0
        candidates[path] = {"path": path, "name": fields.get("_display_name", ""),
                            "modified_ms": modified, "duration_ms": duration, "size": size,
                            "source": "mediastore"}

    roots = [
        "/sdcard/Music", "/sdcard/Record", "/sdcard/Records", "/sdcard/Recorder",
        "/sdcard/Recordings", "/sdcard/Sounds", "/sdcard/MIUI/sound_recorder",
        "/sdcard/录音", "/sdcard/vivo", "/sdcard/Android/data/com.vivo.recorder",
    ]
    ext_re = re.compile(r"(?i)\.(?:m4a|aac|amr|wav|mp3|ogg|opus|3gp|flac)$")
    for idx, root in enumerate(roots):
        text = query(f"find_{idx:02d}.txt", ["find", root, "-maxdepth", "5", "-type", "f"], 60)
        for path in text.splitlines():
            path = path.strip()
            if not ext_re.search(path) or path in candidates:
                continue
            stat = query("stat_tmp.txt", ["stat", "-c", "%Y|%s", path], 15).strip()
            modified = size = 0
            if "|" in stat:
                a, b = stat.rsplit("|", 1)
                try:
                    modified, size = int(a) * 1000, int(b)
                except ValueError:
                    pass
            candidates[path] = {"path": path, "name": path.rsplit("/", 1)[-1],
                                "modified_ms": modified, "duration_ms": 0, "size": size,
                                "source": "filesystem"}
    (out / "stat_tmp.txt").unlink(missing_ok=True)
    ordered = sorted(candidates.values(), key=lambda x: (x["modified_ms"], x["duration_ms"]), reverse=True)
    matches = [c for c in ordered if 150_000 <= c["duration_ms"] <= 300_000]
    result = {"output": str(out), "audio_files": len(ordered), "duration_matches": len(matches),
              "warnings": warnings, "selected": None, "candidates": ordered[:100]}
    if matches:
        selected = matches[0]
        remote = selected["path"]
        local = out / (Path(remote).name or "recording.bin")
        p = subprocess.run([adb, "-s", serial, "pull", remote, str(local)],
                           capture_output=True, text=True, errors="replace", timeout=180)
        if p.returncode == 0 and local.exists():
            digest = hashlib.sha256(local.read_bytes()).hexdigest()
            selected = dict(selected)
            selected.update({"local": str(local), "local_bytes": local.stat().st_size, "sha256": digest})
            result["selected"] = selected
        else:
            warnings.append({"name": "pull", "stderr": (p.stderr or p.stdout or "")[-500:]})
    result["warnings"] = warnings
    write_json(out / "media_scan.json", result)
    print(json.dumps({"ok": result["selected"] is not None, "output": str(out),
                      "audio_files": len(ordered), "duration_matches": len(matches),
                      "selected": result["selected"], "warnings": len(warnings)},
                     ensure_ascii=False, indent=2))
    return 0 if result["selected"] else 2


def _legacy_empty_audit(roots):
    for root in roots:
        path = root.parent / "analysis" / "report_72h.json"
        if not path.exists():
            continue
        try:
            report = json.loads(path.read_text(encoding="utf-8"))
            speaker = report.get("speaker") or {}
            if (speaker.get("decisions") or {}).get("NO_RESULT") == 62:
                return {"source": str(path), "no_result": 62,
                        "reasons": speaker.get("missing_reasons") or {},
                        "note": "这是旧72小时窗口的62轮，不是全量92轮空结果"}
        except (OSError, ValueError):
            pass
    return {}


def _chat_history_stats(scene_dir):
    path = scene_dir / "databases" / "deskpet_chat.db"
    if not path.exists():
        return {}
    try:
        conn = sqlite3.connect(f"file:{path.as_posix()}?mode=ro&immutable=1", uri=True)
        by_class_role = {"|".join(str(v) for v in row[:2]): row[2] for row in conn.execute(
            "SELECT data_class,role,COUNT(*) FROM messages GROUP BY data_class,role")}
        real_user = conn.execute("SELECT COUNT(*) FROM messages WHERE role='user' AND data_class='real'").fetchone()[0]
        real_sessions = conn.execute("SELECT COUNT(DISTINCT session_id) FROM messages WHERE role='user' AND data_class='real'").fetchone()[0]
        speakers = {str(row[0] or "EMPTY"): row[1] for row in conn.execute(
            "SELECT speaker,COUNT(*) FROM messages WHERE role='user' AND data_class='real' GROUP BY speaker")}
        conn.close()
        return {"source": str(path), "real_user_messages": real_user, "real_user_sessions": real_sessions,
                "real_user_speaker_values": speakers, "messages_by_class_role": by_class_role,
                "note": "聊天库用户消息与Capture轮次不是同一口径；Capture还包含无最终转录轮次"}
    except sqlite3.Error as exc:
        return {"source": str(path), "error": type(exc).__name__}


def history_inventory(args):
    """只读盘点真实轮次、会话音频与声纹落盘；不输出对话正文或原始声纹。"""
    scene_dir = Path(args.scene).resolve()
    roots = [scene_dir / "capture_archive"]
    if args.old_archive:
        roots.append(Path(args.old_archive).resolve())
    index_dir = roots[0] / "index"
    sessions, turns, late = {}, {}, {}
    segments = []
    for path in sorted(index_dir.glob("*.jsonl")):
        for line in path.read_text(encoding="utf-8").splitlines():
            try:
                item = json.loads(line)
            except ValueError:
                continue
            kind = item.get("type")
            if kind == "session":
                sessions[item.get("id")] = item
            elif kind == "session_end":
                sid = item.get("id")
                if sid in sessions:
                    sessions[sid] = {**sessions[sid], "ended_at": item.get("ended_at", 0),
                                     "end_meta": item.get("meta") or {}}
            elif kind == "turn":
                turns[item.get("id")] = item
            elif kind == "turn_speaker":
                late[item.get("turn_id")] = item
            elif kind == "segment":
                segments.append(item)

    def audio_file(sid, kind):
        rel = ((sessions.get(sid, {}).get("end_meta") or {}).get("audio") or {}).get(kind, "")
        candidates = []
        if rel:
            candidates.extend(root / rel for root in roots)
        for root in roots:
            candidates.extend((root / "audio").glob(f"*/{sid}_{kind}.wav"))
        return next((p for p in candidates if p.exists() and p.stat().st_size > 44), None)

    observations = []
    if args.p97:
        p = Path(args.p97)
        if p.exists():
            for line in p.read_text(encoding="utf-8").splitlines():
                try:
                    observations.append(json.loads(line))
                except ValueError:
                    pass
    current_vp = scene_dir.parent / "voiceprints" / "20261230_074058" / "speaker_turns.jsonl"
    vp_arg = Path(args.observations).resolve() if args.observations else current_vp
    vp_root = vp_arg.parent
    current_observations = []
    if vp_arg.exists():
        for line in vp_arg.read_text(encoding="utf-8").splitlines():
            try:
                current_observations.append(json.loads(line))
            except ValueError:
                pass

    real = [t for t in turns.values() if (t.get("data_class") or
            (t.get("payload") or {}).get("data_class") or
            (sessions.get(t.get("session_id")) or {}).get("data_class")) == "real"]
    real.sort(key=lambda t: (t.get("started_at", 0), t.get("id", "")))
    # 旧观察没有sessionId/turnKey：仅当turnIdx和时间窗在全量真实轮次中唯一时才映射。
    all_obs = current_observations + observations
    obs_links = {}
    for oi, obs in enumerate(all_obs):
        candidates = [t for t in real if t.get("idx") == obs.get("turn") and
                      t.get("started_at", 0) - 5000 <= obs.get("ts", 0) <=
                      max(t.get("ended_at", 0), t.get("started_at", 0)) + 15000]
        if len(candidates) == 1:
            obs_links.setdefault(candidates[0]["id"], []).append(oi)

    rows = []
    for t in real:
        p = t.get("payload") or {}
        sp = p.get("speaker") if isinstance(p.get("speaker"), dict) else {}
        if not sp and t["id"] in late:
            sp = late[t["id"]].get("speaker") or {}
        decision = str(sp.get("decision") or "")
        timings = p.get("timings") or {}
        speech_ms = int(sp.get("speech_ms") or 0)
        capture_speech_ms = speech_ms
        if not capture_speech_ms:
            a, b = timings.get("speech_started_at", 0), timings.get("speech_stopped_at", 0)
            capture_speech_ms = max(0, b - a) if a and b else 0
        sid = t.get("session_id", "")
        raw, proc, assistant = (audio_file(sid, k) for k in ("raw", "proc", "assistant"))
        linked_obs = obs_links.get(t["id"], [])
        recent_samples = [all_obs[i].get("sample") for i in linked_obs
                          if all_obs[i].get("sample") and (vp_root / "recent" / all_obs[i].get("sample")).exists()]
        reliable_label = ""
        label_source = ""
        if decision == "SELF_INTRO" and sp.get("speaker") in ("owner_male", "owner_female"):
            reliable_label = sp["speaker"]
            label_source = "direct_self_intro"
        missing = []
        if raw is None:
            missing.append("raw_missing")
        if proc is None:
            missing.append("proc_missing")
        if not decision:
            missing.append("speaker_snapshot_empty")
            missing.append("engine_observed_but_not_backfilled" if linked_obs else "no_uniquely_mapped_engine_observation")
        scores = sp.get("scores") or {}
        rows.append({
            "turn_id": t["id"], "session_id": sid, "turn_idx": t.get("idx", 0),
            "started_at": t.get("started_at", 0), "ended_at": t.get("ended_at", 0),
            "audio_scope": "session_concatenated", "raw_path": str(raw or ""), "proc_path": str(proc or ""),
            "assistant_path": str(assistant or ""), "raw_bytes": raw.stat().st_size if raw else 0,
            "raw_from_current_archive": bool(raw and str(raw).startswith(str(roots[0]))),
            "proc_from_current_archive": bool(proc and str(proc).startswith(str(roots[0]))),
            "proc_bytes": proc.stat().st_size if proc else 0, "speech_ms": speech_ms,
            "capture_speech_ms": capture_speech_ms,
            "speaker_payload_present": bool(sp), "decision": decision or "NO_RESULT",
            "speaker": sp.get("speaker", ""), "male_score": scores.get("owner_male", ""),
            "female_score": scores.get("owner_female", ""), "similarity": sp.get("similarity", ""),
            "runner_up": sp.get("runner_up", ""), "infer_ms": sp.get("infer_ms", ""),
            "identified_at": sp.get("identified_at", ""), "late_turn_speaker_record": t["id"] in late,
            "first_audio_at": timings.get("first_audio_at", ""), "audio_done_at": timings.get("audio_done_at", ""),
            "from_wake": bool((sessions.get(sid, {}).get("meta") or {}).get("from_wake", False)),
            "unique_engine_observations": len(linked_obs), "recent_exact_samples": ";".join(recent_samples),
            "reliable_label": reliable_label,
            "label_source": label_source, "missing_reasons": ";".join(missing),
        })

    segment_rows = []
    for si, item in enumerate(segments):
        if item.get("data_class") != "real":
            continue
        data = item.get("data") or {}
        def segment_file(key):
            rel = data.get(key) or ""
            return next((root / rel for root in roots if rel and (root / rel).exists()), None)
        raw = segment_file("raw_path")
        proc = segment_file("proc_path")
        raw_ms = int(data.get("raw_ms") or 0)
        segment_rows.append({"segment_id": Path(data.get("raw_path") or f"segment_{si}").stem.removesuffix("_raw"),
                             "ts": item.get("ts", 0), "session_id": item.get("session_id", ""),
                             "segment_kind": data.get("kind", ""), "outcome": data.get("outcome", ""),
                             "raw_path": str(raw or ""), "proc_path": str(proc or ""),
                             "raw_ms": raw_ms, "proc_ms": int(data.get("proc_ms") or 0),
                             "raw_bytes": raw.stat().st_size if raw else 0, "proc_bytes": proc.stat().st_size if proc else 0,
                             "raw_available": bool(raw), "proc_available": bool(proc),
                             "usable_500ms": bool(raw) and raw_ms >= 500,
                             "speaker_eligible_1200ms": bool(raw) and raw_ms >= 1200,
                             "reliable_label": "", "label_source": "UNLABELED_SEGMENT"})
    out = Path(args.output).resolve() if args.output else scene_dir / "analysis"
    out.mkdir(parents=True, exist_ok=True)
    with (out / "turn_inventory.csv").open("w", encoding="utf-8-sig", newline="") as fh:
        writer = csv.DictWriter(fh, fieldnames=list(rows[0]) if rows else ["turn_id"])
        writer.writeheader()
        writer.writerows(rows)
    with (out / "segment_inventory.csv").open("w", encoding="utf-8-sig", newline="") as fh:
        writer = csv.DictWriter(fh, fieldnames=list(segment_rows[0]) if segment_rows else ["segment_id"])
        writer.writeheader()
        writer.writerows(segment_rows)
    decision_counts = {}
    for r in rows:
        decision_counts[r["decision"]] = decision_counts.get(r["decision"], 0) + 1
    labeled_cases = _speaker_cases()
    recorder_segments = []
    for meta in DEFAULT_OUT.rglob("segments.json"):
        try:
            value = json.loads(meta.read_text(encoding="utf-8"))
            if "man_1229" in str(value.get("source", "")):
                recorder_segments.extend(value.get("segments") or [])
        except (OSError, ValueError):
            pass
    pc_roots = [DEFAULT_OUT, ROOT / "tools" / "output"]
    pc_audio = {}
    for ext in ("*.wav", "*.pcm", "*.m4a"):
        files = []
        seen = set()
        for root in pc_roots:
            if root.exists():
                for p in root.rglob(ext):
                    resolved = str(p.resolve())
                    if resolved not in seen:
                        seen.add(resolved)
                        files.append(p)
        original_files = [p for p in files if "preprocessed" not in p.parts]
        pc_audio[ext[2:]] = {"files": len(original_files), "bytes": sum(p.stat().st_size for p in original_files),
                             "derived_replay_files_excluded": len(files) - len(original_files)}
    session_counts = {}
    for r in rows:
        session_counts[r["session_id"]] = session_counts.get(r["session_id"], 0) + 1
    exact_turn_ids = {r["turn_id"] for r in rows if session_counts[r["session_id"]] == 1 or r["recent_exact_samples"]}
    db_files = {}
    for root in [scene_dir] + [r.parent for r in roots[1:]]:
        if root.exists():
            for p in root.rglob("*.db"):
                db_files[str(p.resolve())] = p.stat().st_size
    library_info = {}
    seginfo_path = scene_dir / "analysis" / "current_library" / "seginfo_current.json"
    if seginfo_path.exists():
        seg = json.loads(seginfo_path.read_text(encoding="utf-8"))
        for name in ("male", "female"):
            items = seg.get(name) or []
            sources = {}
            for item in items:
                src = item.get("src", "core")
                sources[src] = sources.get(src, 0) + 1
            library_info[name] = {"total": len(items), "active": sum(not i.get("quar") for i in items),
                                  "quarantined": sum(bool(i.get("quar")) for i in items), "sources": sources}
    backup_manifest = scene_dir / "analysis" / "audio_backup_manifest.json"
    audio_refs = {}
    if backup_manifest.exists():
        manifest = json.loads(backup_manifest.read_text(encoding="utf-8"))
        unavailable = manifest.get("device_unavailable") or []
        audio_refs = {"indexed_refs": manifest.get("indexed_refs"), "device_files": manifest.get("device_files"),
                      "supplement_pulled": len(manifest.get("pulled") or []),
                      "supplement_failed": len(manifest.get("failed") or []),
                      "device_unavailable": len(unavailable),
                      "device_unavailable_raw": sum(str(p).endswith("_raw.wav") for p in unavailable),
                      "device_unavailable_proc": sum(str(p).endswith("_proc.wav") for p in unavailable),
                      "device_unavailable_assistant": sum(str(p).endswith("_assistant.wav") for p in unavailable)}
    stats = {
        "chat_history": _chat_history_stats(scene_dir),
        "database_copies": {"files": len(db_files), "bytes": sum(db_files.values()),
                            "paths": sorted(db_files)},
        "current_voiceprint_library": library_info,
        "voiceprint_recent_wavs": len(list((vp_root / "recent").glob("*.wav"))) if (vp_root / "recent").exists() else 0,
        "voiceprint_backup_files": len(list((vp_root / "backup").glob("*.json"))) if (vp_root / "backup").exists() else 0,
        "speaker_observation_lines": {"current": len(current_observations), "legacy_p97": len(observations)},
        "audio_reference_backup": audio_refs,
        "real_standalone_segments": {"records": len(segment_rows),
            "raw_available": sum(r["raw_available"] for r in segment_rows),
            "raw_and_proc_available": sum(r["raw_available"] and r["proc_available"] for r in segment_rows),
            "usable_raw_ge_500ms": sum(r["usable_500ms"] for r in segment_rows),
            "speaker_eligible_raw_ge_1200ms": sum(r["speaker_eligible_1200ms"] for r in segment_rows),
            "identity_labels": 0},
        "real_dialog_turns": len(rows),
        "real_sessions": len(session_counts),
        "single_turn_sessions_with_exact_replay_scope": sum(n == 1 for n in session_counts.values()),
        "recent_uniquely_mapped_exact_turns": sum(bool(r["recent_exact_samples"]) for r in rows),
        "unique_exact_turn_recordings": len(exact_turn_ids),
        "recent_unmapped_exact_wavs": max(0, len(list((vp_root / "recent").glob("*.wav"))) - sum(len(r["recent_exact_samples"].split(";")) for r in rows if r["recent_exact_samples"])) if (vp_root / "recent").exists() else 0,
        "turns_in_multi_turn_sessions_requiring_slice": sum(n for n in session_counts.values() if n > 1),
        "turns_in_sessions_with_raw_and_proc": sum(bool(r["raw_path"] and r["proc_path"]) for r in rows),
        "turns_with_raw_and_proc_in_current_archive": sum(r["raw_from_current_archive"] and r["proc_from_current_archive"] for r in rows),
        "turns_only_recoverable_from_old_archive": sum(not (r["raw_from_current_archive"] and r["proc_from_current_archive"]) and bool(r["raw_path"] and r["proc_path"]) for r in rows),
        "turns_with_recorded_vad_ge_500ms": sum(bool(r["raw_path"]) and r["speech_ms"] >= 500 for r in rows),
        "turns_with_recorded_vad_ge_1200ms": sum(bool(r["raw_path"]) and r["speech_ms"] >= 1200 for r in rows),
        "turns_with_timing_estimated_speech_ge_500ms": sum(bool(r["raw_path"]) and r["capture_speech_ms"] >= 500 for r in rows),
        "turns_with_timing_estimated_speech_ge_1200ms": sum(bool(r["raw_path"]) and r["capture_speech_ms"] >= 1200 for r in rows),
        "turns_with_usable_raw_vad_ge_500ms": sum(bool(r["raw_path"]) and r["speech_ms"] >= 500 for r in rows),
        "turns_eligible_raw_vad_ge_1200ms": sum(bool(r["raw_path"]) and r["speech_ms"] >= 1200 for r in rows),
        "turns_with_model_inference_result": sum(r["decision"] in ("MATCH", "UNKNOWN_LOW", "UNKNOWN_MARGIN") for r in rows),
        "turns_with_speaker_payload": sum(r["speaker_payload_present"] for r in rows),
        "turns_with_late_turn_speaker_record": sum(r["late_turn_speaker_record"] for r in rows),
        "real_turns_with_direct_reliable_identity_label": sum(bool(r["reliable_label"]) for r in rows),
        "labeled_external_assets": {
            "male_cross_link": sum(c["group"] == "cross_male" for c in labeled_cases),
            "male_cross_expected": sum(c["group"] == "cross_male" for c in _speaker_cases(include_missing=True)),
            "missing_external_assets": [c["id"] for c in _speaker_cases(include_missing=True) if not c["path"].exists()],
            "male_recorder_validation_same_original_group": sum(s.get("split") == "validation" for s in recorder_segments),
            "male_recorder_reference_same_original_group": sum(s.get("split") == "reference" for s in recorder_segments),
            "stranger_or_replay_negative": sum(c["group"] == "negative" for c in labeled_cases),
            "independent_female": 0,
        },
        "decision_counts": decision_counts,
        "empty_result_causes": {
            "engine_observed_snapshot_empty": sum("engine_observed_but_not_backfilled" in r["missing_reasons"] for r in rows),
            "no_uniquely_mapped_engine_observation": sum("no_uniquely_mapped_engine_observation" in r["missing_reasons"] for r in rows),
        },
        "old_303_claim": {"observation_records": len(observations),
                          "meaning": "滚动speaker_turns观察数，不是303个唯一对话；无sessionId/turnKey，旧身份标签不可直接采用"},
        "legacy_72h_empty_result_audit": _legacy_empty_audit(roots),
        "audio_caveat": "raw/proc按session连续拼接；多轮会话不能把整段文件冒充单轮精确切片",
        "pc_audio": pc_audio,
        "archives": [str(r) for r in roots],
    }
    write_json(out / "asset_inventory.json", stats)
    print(json.dumps(stats, ensure_ascii=False, indent=2))
    return 0


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    sub = ap.add_subparsers(dest="cmd", required=True)
    ps = sub.add_parser("scene", help="只读保存真机语音现场（另生成声纹诊断备份）")
    ps.add_argument("--target", default="vivo", choices=["vivo"])
    ps.add_argument("--serial")
    ps.add_argument("--output", help="场景归档根目录；默认仓库外 voice_p0")
    ps.set_defaults(func=scene)
    pi = sub.add_parser("inspect", help="检查已保存现场的 SQLite 结构")
    pi.add_argument("scene")
    pi.set_defaults(func=inspect_scene)
    pr = sub.add_parser("report", help="分析现场最近 N 小时真实/测试对话、错误、延迟与声纹覆盖")
    pr.add_argument("scene")
    pr.add_argument("--hours", type=int, default=72)
    pr.add_argument("--reference-ms", type=int, help="窗口结束墙钟毫秒；默认现场最新事件")
    pr.add_argument("--around-ms", type=int, help="故障中心墙钟毫秒，导出前后窗口")
    pr.add_argument("--window-minutes", type=int, default=15)
    pr.add_argument("--include-text", action="store_true", help="仓库外报告包含对话正文")
    pr.add_argument("--vp", help="声纹拉取目录，用于对照引擎观察与档案快照")
    pr.add_argument("--output")
    pr.set_defaults(func=report_scene)
    pm = sub.add_parser("media", help="只读定位并复制手机录音器最近约三分钟录音")
    pm.add_argument("--target", default="vivo", choices=["vivo"])
    pm.add_argument("--serial")
    pm.add_argument("--output")
    pm.set_defaults(func=media_scan)
    pp = sub.add_parser("prepare", help="录音解码、真机VAD、质量分段及70/30连续时间隔离")
    pp.add_argument("recording")
    pp.add_argument("--output")
    pp.set_defaults(func=audio_prepare)
    pe = sub.add_parser("embed", help="批量提取已分段的Android CAM++特征（仓库外）")
    pe.add_argument("dataset")
    pe.set_defaults(func=audio_embed)
    pv = sub.add_parser("evaluate", help="比较原库/增样/多中心/TopK/融合/联合声纹算法")
    pv.add_argument("dataset")
    pv.add_argument("--enrolled", help="已有注册向量dump；默认Phase9.7隔离后13段快照")
    pv.add_argument("--recent", help="vp拉取目录，分析recent真实PCM分布")
    pv.add_argument("--scene", help="capture现场，过滤recent中的Mock/注入/回放")
    pv.set_defaults(func=speaker_evaluate)
    pvp = sub.add_parser("vp", help="逐文件只读复制声纹记录、近期PCM和诊断备份")
    pvp.add_argument("--target", default="vivo", choices=["vivo"])
    pvp.add_argument("--serial")
    pvp.add_argument("--output")
    pvp.set_defaults(func=voiceprint_pull)
    psi = sub.add_parser("speaker-import", help="备份后导入离线选定的男主人代表样本，失败回滚")
    psi.add_argument("dataset")
    psi.add_argument("vp")
    psi.add_argument("scene")
    psi.add_argument("--target", default="vivo", choices=["vivo"])
    psi.add_argument("--serial")
    psi.add_argument("--apply", action="store_true", help="确认写入；缺省仅展示计划")
    psi.set_defaults(func=speaker_import)
    prp = sub.add_parser("replay-prepare", help="构造历史音频、候选库和A-G实验的正式核心回放spec")
    prp.add_argument("inventory")
    prp.add_argument("--vp-dir")
    prp.add_argument("--recorder-dataset")
    prp.add_argument("--segment-inventory")
    prp.add_argument("--current-dump", required=True)
    prp.add_argument("--current-seginfo")
    prp.add_argument("--original-dump")
    prp.add_argument("--output")
    prp.set_defaults(func=replay_prepare)
    ppr = sub.add_parser("replay-preprocess", help="生成归一化、20ms VAD及2s前缀/12s上限派生对照")
    ppr.add_argument("spec")
    ppr.add_argument("--output")
    ppr.add_argument("--include-final", action="store_true", help="缺省排除最终测试集，防止预处理参与最终集调参")
    ppr.set_defaults(func=replay_preprocess)
    pre = sub.add_parser("speaker-replay", help="vivo正式SpeakerEngine无副作用批量回放并做前后快照校验")
    pre.add_argument("spec")
    pre.add_argument("--experiments", help="逗号分隔；缺省运行spec全部实验")
    pre.add_argument("--case-sets", help="仅运行指定case set，逗号分隔")
    pre.add_argument("--case-ids", help="仅运行指定案例ID，逗号分隔，用于边界复验")
    pre.add_argument("--exclude-case-sets", help="排除case set，逗号分隔；开发实验应排除labeled_external")
    pre.add_argument("--preprocess", help="仅运行指定预处理变体，并同步实验过滤")
    pre.add_argument("--pause-listening", action="store_true", help="回放期间暂停desktop/KWS，finally恢复此前状态")
    pre.add_argument("--output")
    pre.add_argument("--target", default="vivo", choices=["vivo"])
    pre.add_argument("--serial")
    pre.add_argument("--timeout", type=float, default=1800)
    pre.set_defaults(func=speaker_replay)
    prr = sub.add_parser("replay-report", help="逐条质量/识别CSV、失败分类、对照表及相似度质量图")
    prr.add_argument("result")
    prr.add_argument("spec")
    prr.add_argument("--output")
    prr.set_defaults(func=replay_report)
    psd = sub.add_parser("speaker-dump", help="只读导出当前声纹向量/元信息/密文指纹到仓库外做备份对照")
    psd.add_argument("--output", required=True)
    psd.add_argument("--target", default="vivo", choices=["vivo"])
    psd.add_argument("--serial")
    psd.set_defaults(func=speaker_dump)
    psv = sub.add_parser("speaker-verify", help="Android正式声纹链路独立正负样本验证")
    psv.add_argument("dataset")
    psv.add_argument("--target", default="vivo", choices=["vivo"])
    psv.add_argument("--serial")
    psv.set_defaults(func=speaker_verify)
    pci = sub.add_parser("index", help="只读拉取最新采集索引，不复制音频或改导出标记")
    pci.add_argument("scene")
    pci.add_argument("--target", default="vivo", choices=["vivo"])
    pci.add_argument("--serial")
    pci.set_defaults(func=capture_index_pull)
    phi = sub.add_parser("inventory", help="只读盘点历史真实轮次、音频、声纹结果及可靠标签")
    phi.add_argument("scene")
    phi.add_argument("--old-archive")
    phi.add_argument("--p97", help="旧303条speaker_turns.jsonl")
    phi.add_argument("--observations", help="当前speaker_turns.jsonl")
    phi.add_argument("--output")
    phi.set_defaults(func=history_inventory)
    args = ap.parse_args()
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
