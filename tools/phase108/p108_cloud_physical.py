#!/usr/bin/env python3
"""Phase 10.8 唯一一次真实物理 Realtime 会话：小爱 WAV→空气→vivo MIC→KWS→云端→AudioTrack。

prepare/check 不连接云端；run 有单次运行锁，建连失败后绝不重试；restore 恢复原配置与监听。
预算只消费已存在的 p108 预留，不新建预留。原始证据和分析均写 tools/output/p108/cloud_physical。
"""
from __future__ import annotations

import argparse
import csv
import datetime
import hashlib
import json
import math
import os
import re
import struct
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import wave
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
TOOLS = ROOT / "tools"
for path in (TOOLS, TOOLS / "phase92", TOOLS / "phase94", HERE):
    if str(path) not in sys.path:
        sys.path.insert(0, str(path))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
from p920_accept import HttpAudio, dbg_fire_and_forget, dbg_wait_result, lan_ip  # noqa: E402
from p1080_budget import FIRST_RESERVE_CNY, LEDGER, P108Budget  # noqa: E402
import p108_dataset as dataset  # noqa: E402

OUT = TOOLS / "output" / "p108" / "cloud_physical"
RAW = TOOLS / "output" / "raw"
SOURCE = OUT / "source_wake_identity.wav"
PREPARE = OUT / "prepare.json"
CONFIGURED = OUT / "configured.json"
RUN_STARTED = OUT / "run_started.json"
RUN_RESULT = OUT / "run_result.json"
PREFLIGHT_OUT = TOOLS / "output" / "p108" / "preflight"
RESERVE_ID = "p108-6f8113d8fe6d486aa861e641d3af0d3b"
MODEL = "qwen-audio-3.1-realtime-flash"
VOICE = "longanqian_v3.1"
VAD_MODE = "smart_turn_v2"
VAD_SILENCE_MS = None
C2_OUT = TOOLS / "output" / "p108" / "c2_a_followup"
RESERVE_CNY = FIRST_RESERVE_CNY
QUESTION_TEXT = "你是谁"
S12A = "49b9"
TEST_VOLUME = 45
SOURCE_PARTS = (
    TOOLS / "output" / "p108" / "dataset" / "wavs" / "wake_nihao_normal.wav",
    TOOLS / "output" / "p108" / "dataset" / "wavs" / "daily_identity_01.wav",
)
REFERENCE_TEXT = "你好朵朵你是谁"
EXPECTED_SOURCE_S = 3.348
MAX_SOURCE_S = 4.0
MAX_OUTPUT_S = 8.0
MAX_WALL_S = 60.0
PRICES = {"input_text": 1.5, "input_audio": 6.0, "output_text": 4.5, "output_audio": 12.0}


def write_json(path: Path, value: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")


def load_json(path: Path, default=None):
    if not path.is_file():
        return default
    return json.loads(path.read_text(encoding="utf-8"))


def dbg(adb, serial, command, wait=30):
    previous = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, command)
    return dbg_wait_result(adb, serial, command, timeout=wait, prev=previous)


def adb_run(adb, serial, args, timeout=30):
    return subprocess.run([adb, "-s", serial] + list(args), capture_output=True, timeout=timeout)


def pull(adb, serial, remote, local):
    local.parent.mkdir(parents=True, exist_ok=True)
    result = subprocess.run([adb, "-s", serial, "pull", remote, str(local)], capture_output=True, timeout=120)
    if result.returncode != 0 or not local.is_file():
        raise RuntimeError("pull failed: %s: %s" % (remote, result.stderr.decode("utf-8", "replace")[-200:]))
    return str(local)


def sha256(path: Path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def wav_info(path: Path):
    with wave.open(str(path), "rb") as handle:
        rate, channels, width, frames = handle.getframerate(), handle.getnchannels(), handle.getsampwidth(), handle.getnframes()
        pcm = handle.readframes(frames)
    result = {"path": str(path), "sha256": sha256(path), "bytes": path.stat().st_size,
              "sample_rate": rate, "channels": channels, "sample_width": width,
              "frames": frames, "duration_s": round(frames / rate, 6)}
    if pcm and channels == 1 and width == 2:
        values = struct.unpack("<" + "h" * (len(pcm) // 2), pcm)
        result.update(peak=max(abs(v) for v in values),
                      rms=round(math.sqrt(sum(v * v for v in values) / len(values)), 3))
    return result


def prepare_source():
    pcms = []
    params = None
    for path in SOURCE_PARTS:
        if not path.is_file():
            raise RuntimeError("素材缺失: %s" % path)
        with wave.open(str(path), "rb") as handle:
            current = (handle.getframerate(), handle.getnchannels(), handle.getsampwidth())
            if current != (16000, 1, 2):
                raise RuntimeError("素材必须为 16k 单声道 PCM16: %s" % path)
            if params is not None and current != params:
                raise RuntimeError("拼接素材格式不一致")
            params = current
            pcms.append(handle.readframes(handle.getnframes()))
    SOURCE.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(SOURCE), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(16000)
        handle.writeframes(b"".join(pcms))
    info = wav_info(SOURCE)
    if not (0 < info["duration_s"] <= MAX_SOURCE_S) or abs(info["duration_s"] - EXPECTED_SOURCE_S) > 0.002:
        raise RuntimeError("输入源时长硬校验失败: %s" % info["duration_s"])
    info.update(reference_text=REFERENCE_TEXT, parts=[wav_info(path) for path in SOURCE_PARTS],
                max_source_s=MAX_SOURCE_S, max_output_s=MAX_OUTPUT_S, max_wall_s=MAX_WALL_S)
    write_json(OUT / "source.json", info)
    return info


def reservation():
    ledger = load_json(LEDGER, {}) or {}
    found = next((row for row in ledger.get("reservations", []) if row.get("id") == RESERVE_ID), None)
    if not found:
        raise RuntimeError("既有预算预留不存在，禁止重新 reserve")
    if found.get("model") != MODEL or abs(float(found.get("est_cny", 0)) - RESERVE_CNY) > 1e-9:
        raise RuntimeError("预算预留模型或金额不符")
    if abs(float(found.get("input_audio_s", 0)) - EXPECTED_SOURCE_S) > 0.002 or found.get("output_audio_s") != 8:
        raise RuntimeError("预算预留音频边界不符")
    status = P108Budget(LEDGER).status()
    if status["committed_plus_reserved_cny"] > 20 + 1e-9:
        raise RuntimeError("预算账本异常")
    return found, status


def snapshot(adb, serial, include_recent=True):
    result = {"cfg": dbg(adb, serial, "voice cfg", 20),
              "debug_flags": {name: dbg(adb, serial, name, 20) for name in
                              ("voice promptminimal", "voice promptfixed", "voice wakehint")},
              "state": dbg(adb, serial, "voice state", 20).get("session", {}),
              "memorytest": dbg(adb, serial, "voice memorytest", 20),
              "capture": dbg(adb, serial, "capture state", 20)}
    if include_recent:
        result["recent"] = dbg(adb, serial, "capture export 1", 20)
    return result


def speaker():
    result = xc.mina("list", timeout=60)
    for device in result.get("devices") or []:
        if str(device.get("did_tail", "")).endswith(S12A):
            row = {"did_tail": S12A, "presence": device.get("presence"), "volume": device.get("volume")}
            if row["presence"] != "online":
                raise RuntimeError("S12A 不在线")
            return row
    raise RuntimeError("S12A 不在设备列表或 mina 调用失败: %s" % str(result.get("error", ""))[:100])


def cmd_prepare():
    source = prepare_source()
    _, budget_status = reservation()
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    snap = snapshot(adb, serial)
    speaker_before = speaker()
    stopped = dbg(adb, serial, "voice stop", 20)
    privacy = dbg(adb, serial, "wake privacy on", 20)
    after = dbg(adb, serial, "voice state", 20)
    result = {"ok": True, "target": "vivo", "serial": serial, "source": source,
              "snapshot": snap, "speaker": speaker_before, "stop": stopped,
              "privacy_on": privacy, "after": after, "budget": budget_status,
              "cloud_calls": 0, "physical_playback": 0}
    write_json(PREPARE, result)
    print(json.dumps({"ok": True, "source_s": source["duration_s"], "privacy": after.get("session", {}).get("privacy"),
                      "original_volume": speaker_before["volume"], "budget": budget_status}, ensure_ascii=False))
    return 0


def configure(adb, serial, model=None, voice=None, vad=None, max_turns=1, max_session_sec=60):
    model, voice, vad = model or MODEL, voice or VOICE, vad or VAD_MODE
    if VAD_SILENCE_MS is not None and (vad != "server_vad" or not isinstance(VAD_SILENCE_MS, int)
                                       or not 400 <= VAD_SILENCE_MS <= 2000):
        raise RuntimeError("vad_silence_ms 仅允许 server_vad 的 400..2000ms 整数单变量")
    expected_silence = VAD_SILENCE_MS if VAD_SILENCE_MS is not None else 600
    commands = ["voice stop", "wake privacy on", "voice audiotest on", "voice injectonly off",
                "voice memorytest off", "voice tools off", "voice max turns %d" % max_turns,
                "voice max sec %d" % max_session_sec, "voice reconnect 0"]
    if VAD_SILENCE_MS is not None:
        commands.append("cfg vad_silence_ms %d" % VAD_SILENCE_MS)
    commands += ["voice model " + model, "voice voice " + voice, "voice vad " + vad,
                "voice promptminimal on", "voice promptfixed on", "voice wakehint off",
                "capture on", "capture diag on"]
    replies = {}
    for command in commands:
        replies[command] = dbg(adb, serial, command, 25)
    cfg = dbg(adb, serial, "voice cfg", 20)
    state = dbg(adb, serial, "voice state", 20).get("session", {})
    memory_test = dbg(adb, serial, "voice memorytest", 20)
    kws_on = dbg(adb, serial, "capture kwsinput on", 20)
    kws_off = dbg(adb, serial, "capture kwsinput off", 20)
    prompt_flags = {}
    for key, command, expected in (("minimal", "voice promptminimal", True),
                                   ("fixed", "voice promptfixed", True),
                                   ("wake_hint", "voice wakehint", False)):
        raw = dbg(adb, serial, command, 20)
        actual = raw.get("enabled") if "enabled" in raw else None
        prompt_flags[key] = {"actual": actual, "expected": expected,
                             "pass": actual is expected, "raw": raw}
    memory_write_guard = {
        "raw_global_memory_enabled": cfg.get("memory"),
        "audio_test": state.get("audio_test"),
        "memory_test": memory_test,
        "effective_write_protected": state.get("audio_test") is True and memory_test.get("effective") is False,
        "proof_scope": "静态VoiceSession/CaptureStore保护链+设备标志回读；未启动会话，未实测记忆写入",
    }
    search_guard = {
        "raw_tools_enabled": cfg.get("tools"),
        "audio_test": state.get("audio_test"),
        "effective_extra_tools": cfg.get("tools") is True and state.get("audio_test") is not True,
        "provider_enable_search_field": "absent_by_static_QwenOmniProvider_session_update",
        "effective_search_enabled": False if cfg.get("tools") is False and state.get("audio_test") is True else None,
        "proof_scope": "静态工具构造证明；未建连，云端搜索行为NOT TESTED",
    }
    checks = {
        "configured": cfg.get("configured") is True,
        "model": cfg.get("model") == model,
        "voice": cfg.get("voice") == voice,
        "vad": cfg.get("turn_detection") == vad,
        "production_vad_silence": cfg.get("vad_silence_ms") == expected_silence,
        "tools_off": cfg.get("tools") is False,
        "effective_tools_off": search_guard["effective_extra_tools"] is False,
        "search_disabled_static": search_guard["effective_search_enabled"] is False,
        "memory_write_protected_static": memory_write_guard["effective_write_protected"] is True,
        "max_turns": cfg.get("max_turns") == max_turns,
        "max_sec": cfg.get("max_session_sec") == max_session_sec,
        "reconnect_zero": cfg.get("reconnect_max") == 0,
        "audio_test": state.get("audio_test") is True,
        "physical_mic": state.get("inject_only") is False,
        "privacy_blocked_before_run": state.get("privacy") is True,
        "kws_once_interface": kws_on.get("ok") is True and kws_off.get("active") is False,
        "write_replies_ok": all(reply.get("ok") is True for reply in replies.values()),
        "prompt_minimal": prompt_flags["minimal"]["pass"],
        "prompt_fixed": prompt_flags["fixed"]["pass"],
        "wake_hint_off": prompt_flags["wake_hint"]["pass"],
        "fixed_prompt": all(row["pass"] for row in prompt_flags.values()),
    }
    return {"requested": {"model": model, "voice": voice, "vad": vad},
            "commands": replies, "cfg": cfg, "state": state, "kws_on": kws_on,
            "kws_off": kws_off, "prompt_flags": prompt_flags,
            "memory_write_guard": memory_write_guard, "search_guard": search_guard,
            "checks": checks, "ok": all(checks.values())}


def cmd_check():
    prepared = load_json(PREPARE)
    if not prepared:
        raise RuntimeError("先执行 prepare")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    result = configure(adb, serial)
    result.update(target="vivo", cloud_calls=0, physical_playback=0)
    write_json(CONFIGURED, result)
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["ok"] else 2


def new_session_ids(snapshot_json):
    recent = snapshot_json.get("recent") or {}
    return {str(row.get("id")) for row in recent.get("sessions") or [] if row.get("id")}


def official_cost(usage, played_bytes):
    if not isinstance(usage, dict):
        return None, {"reliable": False, "reason": "usage_missing"}
    details = {}
    for prefix in ("input", "output"):
        item = usage.get(prefix + "_tokens_details")
        if not isinstance(item, dict):
            return None, {"reliable": False, "reason": prefix + "_token_details_missing", "usage": usage}
        values = {}
        for kind in ("text", "audio"):
            value = item.get(kind + "_tokens")
            if not isinstance(value, (int, float)) or isinstance(value, bool) or value < 0:
                return None, {"reliable": False, "reason": prefix + "_" + kind + "_tokens_invalid", "usage": usage}
            values[kind] = value
        details[prefix] = values
    if played_bytes > 44 and details["output"]["audio"] <= 0:
        return None, {"reliable": False, "reason": "played_audio_but_zero_output_audio_tokens", "usage": usage}
    cost = sum(details[side][kind] * PRICES[side + "_" + kind] / 1_000_000
               for side in ("input", "output") for kind in ("text", "audio"))
    return round(cost, 9), {"reliable": True, "price_cny_per_million_tokens": PRICES,
                           "token_details": details, "actual_cny": round(cost, 9),
                            "free_quota_applied": False, "pricing_basis": "paid_list_price"}


def extract_usage(diagnostic):
    turns = diagnostic.get("turns") or []
    for turn in turns:
        payload = turn.get("payload") or {}
        if isinstance(payload.get("usage"), dict):
            return payload["usage"], turn
    return {}, turns[-1] if turns else {}


def filtered_log(text):
    keys = ("SESSION_START", "SESSION_READY", "SESSION_STOP", "WS_OPEN", "WS_FAIL", "WS_CLOSED",
            "WAKE_DETECTED", "WAKE_READY", "WAKE_LISTENING", "RECONNECT", "SRV_SPEECH", "SRV_USER_ASR",
            "SRV_RESPONSE", "CANCEL", "SERVER_ERROR", "MEMORY_", "HOUSEHOLD", "CAPTURE_KWS_INPUT",
            "TURN_DONE", "PLAY_", "AUDIO_TRACK", "AUDIO_RELEASED")
    return "\n".join(line for line in text.splitlines() if any(key in line for key in keys)) + "\n"


def export_evidence(adb, serial, baseline_ids, result):
    latest = dbg(adb, serial, "capture latest", 30)
    result["capture_latest"] = latest
    if not latest.get("ok"):
        return
    pull(adb, serial, latest["path"], OUT / "diagnostic.json")
    diagnostic = load_json(OUT / "diagnostic.json", {}) or {}
    session_id = str((diagnostic.get("session") or {}).get("id", ""))
    result["diagnostic_is_new"] = bool(session_id and session_id not in baseline_ids)
    root = latest.get("root") or ""
    for kind, item in (latest.get("audio") or {}).items():
        if item.get("exists"):
            local = OUT / (kind + ".wav")
            pull(adb, serial, root + "/" + item["relative_path"], local)
            result.setdefault("audio", {})[kind] = wav_info(local)
    timeline = latest.get("timeline") or {}
    if timeline.get("exists"):
        pull(adb, serial, root + "/" + timeline["relative_path"], OUT / "frames.jsonl")
    kws = dbg(adb, serial, "capture kwsinput state", 20)
    result["kws_input_state"] = kws
    if kws.get("path") and kws.get("saved"):
        pull(adb, serial, kws["path"], OUT / "kws_input.wav")
        result["kws_input"] = wav_info(OUT / "kws_input.wav")


def classify_session_poll(state, active_seen, explicit_terminal):
    """区分尚未建立/瞬态待机/活跃/播放/明确终止；IDLE本身绝不是停止证据。"""
    name = (state or {}).get("state")
    if state.get("playing"):
        return "playing"
    if name in ("IDLE", "LOCAL_LISTENING", "PRIVACY", None):
        if active_seen and explicit_terminal:
            return "explicit_terminal"
        return "transient_idle" if active_seen else "not_established"
    return "active"


def explicit_session_terminal(adb, serial):
    """只在候选待机状态读取日志；必须有真实终止事件，不能用固定sleep推断结束。"""
    result = adb_run(adb, serial, ["shell", "logcat", "-d", "-v", "threadtime", "-s", "DeskPetVoice:I"], 30)
    text = result.stdout.decode("utf-8", "replace")
    markers = ("SESSION_STOP reason=", "SESSION_MAX_DURATION", "FOLLOWUP_TIMEOUT",
               "QUIET_MODE_ENTER", "WS_CLOSED code=")
    lines = [line.strip() for line in text.splitlines() if any(marker in line for marker in markers)]
    # WS_CLOSED可能跟随本地debug停止；只在已有会话终止/安静/超时证据时确认。
    decisive = [line for line in lines if "WS_CLOSED code=" not in line]
    return bool(decisive), decisive[-8:]


def cmd_run():
    if RUN_STARTED.exists():
        raise RuntimeError("单次运行锁已存在，禁止任何重跑/重连")
    prepared = load_json(PREPARE)
    configured = load_json(CONFIGURED)
    if not prepared or not configured or not configured.get("ok"):
        raise RuntimeError("prepare/check 未通过")
    source = prepare_source()
    reserved, budget_before = reservation()
    if reserved.get("status") != "reserved":
        raise RuntimeError("预算预留不是 reserved，禁止再次真实调用")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    current = configure(adb, serial)
    if not current["ok"]:
        raise RuntimeError("运行前配置校验失败: %s" % current["checks"])
    speaker_before = speaker()
    baseline_ids = new_session_ids(prepared["snapshot"])
    baseline_capture_count = int((prepared["snapshot"].get("capture") or {}).get("sessions") or 0)
    OUT.mkdir(parents=True, exist_ok=True)
    RAW.mkdir(parents=True, exist_ok=True)
    http = HttpAudio(str(OUT), port=18808)
    http.start()
    result = {"ok": False, "target": "vivo", "serial": serial, "reserve_id": RESERVE_ID,
              "model": MODEL, "voice": VOICE, "vad": VAD_MODE, "question_reference": QUESTION_TEXT,
              "source": source, "attempted": False, "connected": False,
              "physical_play_calls": 0, "reconnect_attempts": 0, "budget_before": budget_before}
    play_error = None
    try:
        with urllib.request.urlopen("http://127.0.0.1:18808/" + SOURCE.name, timeout=8) as response:
            pre = {"status": response.status, "bytes": len(response.read())}
        pre["src_bytes"] = SOURCE.stat().st_size
        pre["ok"] = pre["status"] == 200 and pre["bytes"] == pre["src_bytes"]
        result["http_precheck"] = pre
        if not pre["ok"]:
            raise RuntimeError("HTTP 本地预检失败，未播放、未解除隐私")
        volume = xc.mina("volume", did_tail=S12A, volume=TEST_VOLUME, timeout=60)
        result["volume_set"] = volume
        if not volume.get("ok"):
            raise RuntimeError("音箱音量设置失败，未播放")
        # 原子单次锁：从此刻起，即使异常也禁止重跑。
        with RUN_STARTED.open("x", encoding="utf-8") as handle:
            json.dump({"ts": int(time.time() * 1000), "reserve_id": RESERVE_ID, "model": MODEL,
                       "source_sha256": source["sha256"]}, handle, ensure_ascii=False, indent=2)
        result["attempted"] = True
        adb_run(adb, serial, ["logcat", "-c"], 20)
        armed = dbg(adb, serial, "capture kwsinput on", 20)
        if not armed.get("active"):
            raise RuntimeError("KWS 一次性采集未能开启")
        result["kws_armed"] = armed
        result["privacy_off"] = dbg(adb, serial, "wake privacy off", 20)
        trigger_wall = int(time.time() * 1000)
        trigger_mono = time.monotonic()
        result["trigger_wall_ms"] = trigger_wall
        url = "http://%s:18808/%s" % (lan_ip(), urllib.parse.quote(SOURCE.name))
        try:
            played = xc.mina("play_url", did_tail=S12A, url=url, timeout=60)
            result["physical_play_calls"] = 1
            result["play_url_result"] = played
        except Exception as exc:  # 已发出播放，禁止重试
            result["physical_play_calls"] = 1
            play_error = "%s: %s" % (type(exc).__name__, str(exc)[:200])
            result["play_url_error"] = play_error
        monitor_start = trigger_mono
        deadline = trigger_mono + MAX_WALL_S
        active_seen = False
        response_seen = False
        session_keys = set()
        max_downlink_ms = 0
        max_capture_count = baseline_capture_count
        states = []
        while time.monotonic() < deadline:
            state_reply = dbg(adb, serial, "voice state", 15)
            state = state_reply.get("session") or {}
            name = state.get("state")
            if name not in ("LOCAL_LISTENING", "IDLE", "PRIVACY", None):
                active_seen = True
            if int(state.get("turns") or 0) > 0:
                response_seen = True
            max_downlink_ms = max(max_downlink_ms, int(state.get("downlink_ms") or 0))
            states.append({"mono_s": round(time.monotonic() - monitor_start, 3), "state": name,
                           "turns": state.get("turns"), "playing": state.get("playing"),
                           "uplink_ms": state.get("uplink_ms"), "downlink_ms": state.get("downlink_ms")})
            capture = dbg(adb, serial, "capture state", 15)
            key = str(capture.get("session") or "")
            if key:
                session_keys.add(key)
                active_seen = True
            max_capture_count = max(max_capture_count, int(capture.get("sessions") or 0))
            if max_downlink_ms > MAX_OUTPUT_S * 1000:
                result["stop_reason"] = "output_audio_over_8s"
                break
            terminal, terminal_logs = (False, [])
            if name in ("IDLE", "LOCAL_LISTENING"):
                terminal, terminal_logs = explicit_session_terminal(adb, serial)
            poll_class = classify_session_poll(state, active_seen, terminal)
            states[-1]["poll_class"] = poll_class
            if poll_class == "explicit_terminal":
                result["stop_reason"] = "explicit_session_terminal"
                result["terminal_logs"] = terminal_logs
                break
            # 瞬态IDLE/LOCAL_LISTENING、未建连、活跃或播放中均继续等待；旧response_seen分支不得截断。
            time.sleep(0.3)
        else:
            result["stop_reason"] = "wall_clock_60s"
        result["wall_observed_s"] = round(time.monotonic() - monitor_start, 3)
        result["states"] = states
        result["session_keys_observed"] = sorted(session_keys)
        result["new_capture_sessions"] = max_capture_count - baseline_capture_count
        result["max_downlink_ms"] = max_downlink_ms
        result["active_seen"] = active_seen
        result["response_seen"] = response_seen
    except Exception as exc:
        result["error"] = "%s: %s" % (type(exc).__name__, str(exc)[:500])
    finally:
        # 两次 stop 分别覆盖活跃会话与其自动恢复的本地监听；不启动任何新会话。
        try:
            stop1 = dbg(adb, serial, "voice stop", 20)
            stop2 = dbg(adb, serial, "voice stop", 20)
            privacy = dbg(adb, serial, "wake privacy on", 20)
            result["final_stops"] = [stop1, stop2]
            result["privacy_restored_guard"] = privacy
        except Exception as exc:
            result["stop_error"] = str(exc)[:300]
        try:
            time.sleep(0.4)
            log = adb_run(adb, serial, ["shell", "logcat", "-d", "-v", "threadtime"], 60)
            raw = log.stdout.decode("utf-8", "replace")
            raw_path = RAW / ("p108_%s_logcat.txt" % OUT.name)
            raw_path.write_bytes(log.stdout)
            (OUT / "logcat_filtered.txt").write_text(filtered_log(raw), encoding="utf-8")
            result["logcat_raw"] = str(raw_path)
            result["ws_open_count"] = len(re.findall(r"\bWS_OPEN\b", raw))
            result["session_start_count"] = len(re.findall(r"\bSESSION_START\b", raw))
            result["reconnect_attempts"] = len(re.findall(r"\bRECONNECT attempt=", raw))
            result["connected"] = result["ws_open_count"] > 0 or result["session_start_count"] > 0 or bool(result.get("session_keys_observed"))
            result["cancel_ack_count"] = len(re.findall(r"\bCANCEL_ACK\b", raw))
            result["server_error_count"] = len(re.findall(r"\bSERVER_ERROR\b", raw))
        except Exception as exc:
            result["logcat_error"] = str(exc)[:300]
        try:
            if result["connected"] or int(result.get("new_capture_sessions") or 0) > 0:
                export_evidence(adb, serial, baseline_ids, result)
        except Exception as exc:
            result["export_error"] = "%s: %s" % (type(exc).__name__, str(exc)[:500])
        try:
            result["speaker_volume_restore"] = xc.mina("volume", did_tail=S12A,
                                                          volume=int(speaker_before["volume"]), timeout=60)
        except Exception as exc:
            result["speaker_volume_restore_error"] = str(exc)[:200]
        http.stop()
        result["http_hits"] = list(http.hits)
        result["speaker_http_pulls"] = [hit for hit in http.hits if not str(hit.get("peer", "")).startswith("127.")]
        # 只有明确未建连才释放；一旦建连/已创建云端会话，无 usage 也按 0.60 保守结算。
        try:
            if result["attempted"]:
                diagnostic = load_json(OUT / "diagnostic.json", {}) or {}
                usage, turn = extract_usage(diagnostic) if result.get("diagnostic_is_new") else ({}, {})
                played_bytes = int(((result.get("audio") or {}).get("played") or {}).get("bytes") or 0)
                actual, cost_detail = official_cost(usage, played_bytes)
                result["cost_detail"] = cost_detail
                result["cloud_turn"] = turn
                if result.get("diagnostic_is_new"):
                    turn_payloads = [item.get("payload") or {} for item in diagnostic.get("turns") or []]
                    turn_costs = [official_cost(payload.get("usage") or {}, played_bytes) for payload in turn_payloads]
                    if turn_costs and all(detail.get("reliable") for _, detail in turn_costs):
                        actual = round(sum(value for value, _ in turn_costs), 9)
                        cost_detail = {"reliable": True, "all_turns_usage_complete": True,
                                       "actual_cny": actual, "per_turn": [detail for _, detail in turn_costs]}
                    elif turn_payloads:
                        actual = None
                        cost_detail = {"reliable": False, "all_turns_usage_complete": False,
                                       "reason": "one_or_more_turn_usage_missing_or_unreliable",
                                       "per_turn": [detail for _, detail in turn_costs]}
                    result["cost_detail"] = cost_detail
                if result["connected"] or int(result.get("new_capture_sessions") or 0) > 0:
                    result["budget_commit"] = P108Budget(LEDGER).commit(RESERVE_ID, actual, usage)
                else:
                    result["budget_abort"] = P108Budget(LEDGER).abort(RESERVE_ID, "明确未建连：KWS/物理链未进入云端")
            result["budget_after"] = P108Budget(LEDGER).status()
        except Exception as exc:
            result["budget_error"] = "%s: %s" % (type(exc).__name__, str(exc)[:500])
        final_diagnostic = load_json(OUT / "diagnostic.json", {}) or {}
        result["turn_count"] = len(final_diagnostic.get("turns") or []) if result.get("diagnostic_is_new") else 0
        audio = result.get("audio") or {}
        required_audio = all(kind in audio and audio[kind].get("bytes", 0) > 44 for kind in ("raw", "proc", "uplink", "assistant", "played"))
        result["pass_preliminary"] = bool(result.get("connected") and result.get("diagnostic_is_new") and result.get("turn_count") == 1 and
                                          result.get("new_capture_sessions") == 1 and result.get("physical_play_calls") == 1 and
                                          result.get("speaker_http_pulls") and result.get("kws_input") and required_audio and
                                          result.get("reconnect_attempts") == 0 and result.get("max_downlink_ms", 0) <= 8000 and
                                          result.get("wall_observed_s", MAX_WALL_S + 1) <= MAX_WALL_S)
        write_json(RUN_RESULT, result)
    print(json.dumps({"ok": result["pass_preliminary"], "attempted": result["attempted"],
                      "connected": result["connected"], "play_error": play_error,
                      "stop_reason": result.get("stop_reason"), "cost": result.get("cost_detail"),
                      "budget": result.get("budget_after"), "evidence": str(OUT)}, ensure_ascii=False))
    return 0 if result["pass_preliminary"] else 1


def event_rows(diagnostic):
    rows = []
    for event in reversed(diagnostic.get("events_desc") or []):
        try:
            data = json.loads(event.get("data") or "{}")
        except ValueError:
            data = {}
        rows.append({"name": event.get("name"), "ts": event.get("ts"), "turn_id": event.get("turn_id"), "data": data})
    return rows


def crop_user_segment(diagnostic):
    """仅切首轮问题，绝不跨两个 turn 拼接云端回答/回声；完整唤醒源另用 KWS 输入做 ASR。"""
    destination = OUT / "analysis"
    destination.mkdir(parents=True, exist_ok=True)
    events = event_rows(diagnostic)
    starts = [row for row in events if row["name"] == "T0_SPEECH_STARTED"]
    stops = [row for row in events if row["name"] == "T11_SPEECH_STOPPED"]
    turns = diagnostic.get("turns") or []
    expected_s = wav_info(SOURCE_PARTS[1])["duration_s"]
    base = {"status": "unknown", "reference_text": QUESTION_TEXT, "turn_index": 1,
            "observed_turn_count": len(turns), "expected_source_s": expected_s,
            "policy": "只配首轮 T0/T11 与逐帧 captured_mono_ms；不把后续助手回声拼入用户段"}
    if not starts or not stops or not (OUT / "frames.jsonl").is_file() or not (OUT / "uplink.wav").is_file():
        base["reason"] = "speech_event_or_uplink_timeline_missing"
        return base
    start = starts[0]["data"].get("event_mono_ms")
    stop = next((row["data"].get("event_mono_ms") for row in stops
                 if isinstance(row["data"].get("event_mono_ms"), (int, float))
                 and row["data"]["event_mono_ms"] > start), None)
    if not isinstance(start, (int, float)) or not isinstance(stop, (int, float)):
        base["reason"] = "invalid_first_turn_speech_event_time"
        return base
    if starts[0]["data"].get("estimated") or "not_acoustic_onset" in str(starts[0]["data"].get("measurement")):
        base["reason"] = "server_callback_is_not_acoustic_onset_and_preroll_makes_crop_unreliable"
        return base
    frames = [json.loads(line) for line in (OUT / "frames.jsonl").read_text(encoding="utf-8").splitlines() if line.strip()]
    accepted = [row for row in frames if row.get("stage") == "websocket_accepted" and isinstance(row.get("captured_mono_ms"), (int, float))]
    selected = [row for row in accepted if row["captured_mono_ms"] + row.get("sample_count", 0) / 16 >= start - 200
                and row["captured_mono_ms"] <= stop + 300]
    if not selected:
        base["reason"] = "no_aligned_uplink_frames"
        return base
    with wave.open(str(OUT / "uplink.wav"), "rb") as handle:
        params = handle.getparams()
        pcm = handle.readframes(handle.getnframes())
    offsets = {}
    indices_by_id = {}
    cursor = 0
    for index, row in enumerate(accepted):
        offsets[id(row)] = cursor
        indices_by_id[id(row)] = index
        cursor += int(row.get("sample_count") or 0) * 2
    chunks = []
    for row in selected:
        count = int(row.get("sample_count") or 0) * 2
        offset = offsets[id(row)]
        chunks.append(pcm[offset:offset + count])
    data = b"".join(chunks)
    duration_s = len(data) / 32000
    indices = [indices_by_id[id(row)] for row in selected]
    contiguous = indices == list(range(indices[0], indices[-1] + 1))
    base.update(start_event_mono_ms=start, stop_event_mono_ms=stop, padding_ms=[200, 300],
                selected_frames=len(selected), contiguous=contiguous, duration_s=round(duration_s, 6))
    reliable = contiguous and 0.5 <= duration_s <= 3.5 and 0.45 <= duration_s / expected_s <= 2.1
    if not reliable:
        base["reason"] = "first_turn_segment_not_reliable"
        return base
    path = destination / "actual_user_segment.wav"
    with wave.open(str(path), "wb") as handle:
        handle.setparams(params)
        handle.writeframes(data)
    base.update(status="ok", path=str(path), sha256=sha256(path))
    return base


def analyze_timeline(diagnostic, run_result):
    events = event_rows(diagnostic)
    by_name = {}
    for row in events:
        by_name.setdefault(row["name"], row)
    names = {
        0: "T0_SPEECH_STARTED", 3: "T3_WAKE_MAIN", 4: "T4_WAKE_FRAME", 5: "T5_WAKE_TONE",
        6: "T6_WS_CONNECT_START", 7: "T7_WS_OPEN", 8: "T8_SESSION_READY", 9: "T9_FIRST_UPLINK",
        10: "T10_LOCAL_LAST_SPEECH", 11: "T11_SPEECH_STOPPED", 12: "T12_ASR_FINAL",
        13: "T13_RESPONSE_CREATED", 14: "T14_FIRST_CLOUD_AUDIO", 15: "T15_AUDIO_TRACK_WRITE",
    }
    timeline = []
    for index in range(16):
        if index == 1:
            hits = run_result.get("speaker_http_pulls") or []
            timeline.append({"T": "T1", "name": "PHYSICAL_SOURCE_HTTP_GET", "status": "observed" if hits else "unknown",
                             "pc_wall_ms": hits[0].get("ts") if hits else None,
                             "measurement": "PC HTTP GET，近似拉流起点，不是人耳可闻起点"})
            continue
        if index == 2:
            timeline.append({"T": "T2", "name": "LOCAL_KWS_ACCEPTED", "status": "observed" if run_result.get("kws_input") else "unknown",
                             "event_mono_ms": None,
                             "measurement": "有实际 KWS 输入 WAV；logcat 为 threadtime，未伪造与单调时钟换算"})
            continue
        name = names[index]
        row = by_name.get(name)
        timeline.append({"T": "T%d" % index, "name": name, "status": "observed" if row else "unknown",
                         "wall_ms": row["ts"] if row else None,
                         "event_mono_ms": row["data"].get("event_mono_ms") if row else None,
                         "data": row["data"] if row else {}})
    return timeline


def cmd_analyze():
    run_result = load_json(RUN_RESULT)
    diagnostic = load_json(OUT / "diagnostic.json")
    if not run_result or not diagnostic:
        raise RuntimeError("缺少运行结果或 diagnostic，无法分析")
    destination = OUT / "analysis"
    destination.mkdir(parents=True, exist_ok=True)
    timeline = analyze_timeline(diagnostic, run_result)
    write_json(destination / "t0_t15.json", timeline)
    segment = crop_user_segment(diagnostic)
    turns = diagnostic.get("turns") or []
    payloads = [turn.get("payload") or {} for turn in turns]
    cloud_text = str(payloads[0].get("user_text") or "") if payloads else ""
    question_sample = {"reference_text": QUESTION_TEXT, "keywords": [QUESTION_TEXT], "entities": []}
    wake_sample = {"reference_text": "你好朵朵", "keywords": ["你好朵朵"], "entities": []}
    cloud_turns = []
    for index, payload in enumerate(payloads):
        transcript = str(payload.get("user_text") or "")
        row = {"turn_id": payload.get("turn"), "status": payload.get("status"),
               "transcript": transcript, "assistant_text": payload.get("assistant_text") or "",
               "response_usage": payload.get("usage") or {}}
        if index == 0:
            row.update(reference_text=QUESTION_TEXT, **dataset.metrics(question_sample, transcript))
        else:
            row.update(reference_text=None, cer=None, keywords=[], entities=[],
                       reason="非物理源的新增用户轮次，疑似助手播报尾音；无对应参考文本")
        cloud_turns.append(row)
    kws_path = OUT / "kws_input.wav"
    asr = {"actual_user_segment": segment, "reference_text": QUESTION_TEXT,
           "cloud_realtime": {"transcript": cloud_text, **dataset.metrics(question_sample, cloud_text)},
           "models": [], "cloud_turns": cloud_turns,
           "full_source_cloud_cer": None,
           "full_source_cloud_cer_note": "云端只接收 KWS 后问题且出现第二个回声轮次，不对整段源伪造 CER",
           "kws_input": {"path": str(kws_path) if kws_path.is_file() else None,
                         "reference_text": "你好朵朵", "models": []}}
    sys.path.insert(0, str(dataset.VOICE_ANALYSIS / "src"))
    from voice_analysis.asr import create_backend
    for name in ("sensevoice", "paraformer"):
        user_row = {"model": name, "device": "cuda:0"}
        kws_row = {"model": name, "device": "cuda:0"}
        backend = None
        try:
            backend = create_backend(name, "cuda:0")
            if kws_path.is_file():
                kws_info = wav_info(kws_path)
                kws_result = backend.transcribe(kws_path, kws_info["duration_s"] * 1000)
                kws_row.update(status="ok", transcript=kws_result.get("text", ""),
                               backend=kws_result, **dataset.metrics(wake_sample, kws_result.get("text", "")))
            else:
                kws_row.update(status="unknown", cer=None, reason="kws_input_missing")
            if segment.get("status") == "ok":
                user_result = backend.transcribe(Path(segment["path"]), segment["duration_s"] * 1000)
                user_row.update(status="ok", transcript=user_result.get("text", ""),
                                backend=user_result, **dataset.metrics(question_sample, user_result.get("text", "")))
            else:
                user_row.update(status="unknown", cer=None, reason="actual_user_segment_unreliable")
        except Exception as exc:
            error = "%s: %s" % (type(exc).__name__, str(exc)[:500])
            if "status" not in user_row:
                user_row.update(status="error", error=error, cer=None)
            if "status" not in kws_row:
                kws_row.update(status="error", error=error, cer=None)
        finally:
            if backend is not None:
                backend.close()
        asr["models"].append(user_row)
        asr["kws_input"]["models"].append(kws_row)
        write_json(destination / "asr_dual.json", asr)
    write_json(destination / "asr_dual.json", asr)

    played_bytes = int(((run_result.get("audio") or {}).get("played") or {}).get("bytes") or 0)
    cost_turns = []
    for payload in payloads:
        actual, detail = official_cost(payload.get("usage") or {}, played_bytes)
        cost_turns.append({"turn_id": payload.get("turn"), "status": payload.get("status"),
                           "usage": payload.get("usage") or {}, "known_actual_cny": actual, "detail": detail})
    total_usage_reliable = bool(cost_turns) and all(row["detail"].get("reliable") for row in cost_turns)
    settled_cny = (run_result.get("budget_commit") or {}).get("est_cny", RESERVE_CNY)
    cost_evidence = {"per_turn": cost_turns,
                     "known_partial_cny": round(sum(row["known_actual_cny"] or 0 for row in cost_turns), 9),
                     "total_usage_reliable": total_usage_reliable,
                     "settled_cny": settled_cny,
                     "cost_source": (run_result.get("budget_commit") or {}).get("cost_source", "reserved_conservative"),
                     "note": "所有实际轮次usage完整，按官方价结算" if total_usage_reliable else
                             "存在实际轮次缺usage，不能用其他轮次价格代替总费用；保留%s元保守结算" % settled_cny}
    write_json(destination / "usage_cost.json", cost_evidence)

    strict_single_turn = len(turns) == 1
    run_result["turn_count"] = len(turns)
    run_result["pass_final"] = bool(run_result.get("pass_preliminary") and strict_single_turn)
    run_result["ok"] = run_result["pass_final"]
    run_result["constraint_violations"] = [] if strict_single_turn else [
        "严格单轮问答 FAIL：实际云端用户轮次=%d，要求恰好1轮" % len(turns)]
    write_json(RUN_RESULT, run_result)
    audio = run_result.get("audio") or {}
    attribution = {
        "first_sentence": {"source_reference": REFERENCE_TEXT, "first_cloud_transcript": cloud_text,
                           "all_cloud_turns": cloud_turns, "kws_input_present": bool(run_result.get("kws_input")),
                           "uplink_present": "uplink" in audio, "segment_status": segment.get("status"),
                           "cause": "KWS 后问题进入首轮；首轮回答后自身播报尾音进入第二轮，首轮 response 因 turn_detected 取消"},
        "playback_head": {"status": "unknown_actual_speaker_head",
                          "evidence": "T15 仅 first_write_returned；played.wav 是 AudioTrack 写入 PCM，不是扬声器声学输出录音",
                          "assistant_s": (audio.get("assistant") or {}).get("duration_s"),
                          "played_s": (audio.get("played") or {}).get("duration_s"),
                          "t15_observed": next((row["status"] == "observed" for row in timeline if row["T"] == "T15"), False)},
        "duplicate_cancel": {"cancel_ack_count": run_result.get("cancel_ack_count", 0),
                             "server_error_count": run_result.get("server_error_count", 0),
                             "reconnect_attempts": run_result.get("reconnect_attempts", 0),
                             "session_start_count": run_result.get("session_start_count", 0),
                             "response_created_count": sum(row["name"] == "T13_RESPONSE_CREATED" for row in event_rows(diagnostic)),
                             "note": "同一 WS 内两个 response；首轮由 turn_detected 取消，不是断线重连或第二会话"},
    }
    write_json(destination / "attribution.json", attribution)
    summary = {"pass_final": run_result["pass_final"], "pass_preliminary": run_result.get("pass_preliminary"),
               "constraint_violations": run_result["constraint_violations"],
               "timeline_observed": [row["T"] for row in timeline if row["status"] == "observed"],
               "timeline_unknown": [row["T"] for row in timeline if row["status"] != "observed"],
               "segment_status": segment.get("status"), "cloud_turns": cloud_turns,
               "question_dual_asr": [{key: row.get(key) for key in ("model", "status", "transcript", "cer", "error")} for row in asr["models"]],
               "kws_input_dual_asr": [{key: row.get(key) for key in ("model", "status", "transcript", "cer", "error")} for row in asr["kws_input"]["models"]],
               "cost_evidence": cost_evidence, "budget_after": run_result.get("budget_after")}
    write_json(destination / "summary.json", summary)
    print(json.dumps(summary, ensure_ascii=False))
    return 0


def cmd_rootcause():
    """只读首轮既有证据，精确核对回声帧坐标、播放状态和 FIFO，不访问设备/云端。"""
    diagnostic = load_json(OUT / "diagnostic.json")
    run_result = load_json(RUN_RESULT)
    if not diagnostic or not run_result:
        raise RuntimeError("缺少既有真实会话证据")
    events = event_rows(diagnostic)
    starts = [row for row in events if row["name"] == "T0_SPEECH_STARTED"]
    writes = [row for row in events if row["name"] == "T15_AUDIO_TRACK_WRITE"]
    heads = [row for row in events if row["name"] == "T16_PLAYBACK_HEAD"]
    if len(starts) < 2 or not writes:
        raise RuntimeError("该证据目录没有两轮/播放事件")
    second_t0 = starts[1]["data"]["event_mono_ms"]
    first_write = writes[0]["data"]["event_mono_ms"]
    frames = [json.loads(line) for line in (OUT / "frames.jsonl").read_text(encoding="utf-8").splitlines() if line.strip()]
    processed = [row for row in frames if row.get("stage") == "processed"]
    accepted = [row for row in frames if row.get("stage") == "websocket_accepted"]
    by_key = {(row.get("capture_generation"), row.get("frame_sequence"), row.get("source")): row for row in processed}
    with wave.open(str(OUT / "proc.wav"), "rb") as handle:
        proc_pcm = handle.readframes(handle.getnframes())
    with wave.open(str(OUT / "uplink.wav"), "rb") as handle:
        uplink_pcm = handle.readframes(handle.getnframes())
    offsets = {}
    cursor = 0
    for row in accepted:
        offsets[id(row)] = cursor
        cursor += int(row.get("sample_count") or 0) * 2
    leaked = []
    for row in accepted:
        captured = row.get("captured_mono_ms") or 0
        if not (first_write <= captured < second_t0 and row.get("source") == "realtime"
                and not row.get("playing") and int(row.get("raw_peak") or 0) >= 1000):
            continue
        source = by_key.get((row.get("capture_generation"), row.get("frame_sequence"), row.get("source")))
        pcm_match = None
        if source:
            start_byte = int(source.get("pcm_start_sample") or 0) * 2
            size = int(source.get("sample_count") or 0) * 2
            uplink_at = offsets[id(row)]
            pcm_match = proc_pcm[start_byte:start_byte + size] == uplink_pcm[uplink_at:uplink_at + size]
        leaked.append({"frame_sequence": row.get("frame_sequence"), "captured_mono_ms": captured,
                       "event_mono_ms": row.get("event_mono_ms"), "raw_peak": row.get("raw_peak"),
                       "processed_peak": row.get("processed_peak"), "playing": row.get("playing"),
                       "uplink_pcm_exact_match": pcm_match,
                       "queue_delay_ms": (row.get("event_mono_ms") or 0) - captured})
    post_play = [row for row in accepted if row.get("source") == "realtime" and (row.get("captured_mono_ms") or 0) >= first_write]
    lags = sorted((row.get("event_mono_ms") or 0) - (row.get("captured_mono_ms") or 0) for row in post_play)
    turns = diagnostic.get("turns") or []
    first_turn = (turns[0].get("payload") or {}) if turns else {}
    playback_ncc = {"status": "unknown", "reason": "numpy/scipy_unavailable"}
    try:
        import numpy as np
        from scipy import signal
        if leaked:
            # accepted.event_mono_ms 是接受时刻；用 frame_sequence 找回 processed 的实际采集坐标。
            source_rows = [by_key[(row.get("capture_generation"), row.get("frame_sequence"), row.get("source"))]
                           for row in accepted if row.get("source") == "realtime"
                           and first_write <= (row.get("captured_mono_ms") or 0) < second_t0
                           and not row.get("playing") and int(row.get("raw_peak") or 0) >= 1000]
            first_sample = min(int(row["pcm_start_sample"]) for row in source_rows)
            last_sample = max(int(row["pcm_start_sample"]) + int(row["sample_count"]) for row in source_rows)
            played_bytes = int((first_turn.get("playback") or {}).get("written_bytes") or 0)
            with wave.open(str(OUT / "raw.wav"), "rb") as handle:
                raw_pcm = handle.readframes(handle.getnframes())
            with wave.open(str(OUT / "played.wav"), "rb") as handle:
                played = np.frombuffer(handle.readframes(handle.getnframes()), dtype="<i2")[:played_bytes // 2].astype(np.float64)
            played = signal.resample_poly(played, 2, 3)
            correlations = {}
            for name, pcm in (("raw", raw_pcm), ("proc", proc_pcm)):
                mic = np.frombuffer(pcm[first_sample * 2:last_sample * 2], dtype="<i2").astype(np.float64)
                mic -= mic.mean()
                if len(played) <= len(mic) or np.linalg.norm(mic) == 0:
                    continue
                dot = signal.correlate(played, mic, mode="valid", method="fft")
                ones = np.ones(len(mic), dtype=np.float64)
                sums = signal.fftconvolve(played, ones, mode="valid")
                squares = signal.fftconvolve(played * played, ones, mode="valid")
                denominator = np.linalg.norm(mic) * np.sqrt(np.maximum(squares - sums * sums / len(mic), 0))
                ncc = np.divide(dot, denominator, out=np.zeros_like(dot), where=denominator > 1e-9)
                best = int(np.argmax(ncc))
                correlations[name] = {"best_ncc": round(float(ncc[best]), 6),
                                      "best_offset_ms_in_first_playback": round(best * 1000 / 16000, 3)}
            playback_ncc = {"status": "ok", "mic_frames": [source_rows[0]["frame_sequence"], source_rows[-1]["frame_sequence"]],
                            "mic_duration_ms": (last_sample - first_sample) * 1000 // 16000,
                            "reference": "首轮played的前written_bytes，24k→16k；离线NCC仅作同源佐证，不冒充生产NCC",
                            "correlations": correlations}
    except ImportError:
        pass
    # processed.event_mono_ms 直接取 AudioFrameMetadata.capturedAtMonoMs；accepted 另有独立接受时刻。
    playing_frames = [row for row in processed if first_write <= (row.get("event_mono_ms") or 0) < second_t0]
    transitions = []
    previous = None
    for row in playing_frames:
        current = bool(row.get("playing"))
        if current != previous:
            transitions.append({"frame_sequence": row.get("frame_sequence"), "event_mono_ms": row.get("event_mono_ms"),
                                "playing": current, "queued": row.get("queued"), "drop_reason": row.get("drop_reason")})
            previous = current
    report = {
        "cloud_calls": 0,
        "session_id": (diagnostic.get("session") or {}).get("id"),
        "second_t0_mono_ms": second_t0,
        "first_audio_track_write_mono_ms": first_write,
        "play_writes": [{"event_mono_ms": row["data"].get("event_mono_ms"), "response_seq": row["data"].get("response_seq")}
                        for row in writes if (row["data"].get("event_mono_ms") or 0) <= second_t0],
        "playback_heads_before_second_t0": [row["data"] for row in heads if (row["data"].get("event_mono_ms") or 0) <= second_t0],
        "first_response_received_bytes": (first_turn.get("playback") or {}).get("received_bytes"),
        "first_response_written_bytes": (first_turn.get("playback") or {}).get("written_bytes"),
        "first_response_pcm_ms_at_24k": round(int((first_turn.get("playback") or {}).get("written_bytes") or 0) / 48, 3),
        "offline_playback_ncc": playback_ncc,
        "playing_transitions": transitions,
        "leaked_echo_frames": leaked,
        "leaked_summary": {"count": len(leaked), "all_pcm_exact_in_uplink": bool(leaked) and all(row["uplink_pcm_exact_match"] for row in leaked),
                           "max_raw_peak": max((row["raw_peak"] for row in leaked), default=0),
                           "max_queue_delay_ms": max((row["queue_delay_ms"] for row in leaked), default=None)},
        "post_play_uplink_delay_ms": {"count": len(lags), "median": lags[len(lags) // 2] if lags else None,
                                      "max": max(lags) if lags else None, "over_100ms": sum(value > 100 for value in lags)},
        "fifo": {"pending_ms_at_end": (run_result.get("states") or [{}])[-1].get("uplink", {}).get("pending_ms"),
                 "reconnect_attempts": run_result.get("reconnect_attempts"),
                 "conclusion": "不是FIFO恢复补发：泄漏帧逐字节存在于uplink且即时接受；播放后实时帧无>100ms积压" if lags and max(lags) <= 100 else "需结合逐帧延迟"},
        "event_causality": {
            "response_done_status": "cancelled/turn_detected",
            "audio_track_pause_flush": "第二轮onSpeechStarted后performBarge执行；logcat 04:59:37.372~37.375",
            "conclusion": "turn_detected是漏传自身回声的结果；response.done本身不清isPlaying，清门控的是随后server barge的suppressOutput",
        },
        "mechanism_before_fix": {
            "stable_half_duplex": "AudioEngine allowed=(uploading||buffered)&&!(halfDuplex&&isPlaying)",
            "actual_tail": "队列空时由PlaybackWriteClock当前代次写入量和AudioTrack playbackHeadPosition计算remainingPlaybackMs，无固定sleep",
            "failure": "updateLevel在视觉level<0.02时直接isPlaying=false，绕过播放头；高幅回声帧被标playing=false并上传",
            "ncc": "存在播放参考NCC，但natural本地barge与stable关闭KWS候选辅助使用；stable通用上行没有NCC回声过滤，且本次关闭候选为0",
        },
        "files": {name: (run_result.get("audio") or {}).get(name) for name in ("raw", "proc", "uplink", "assistant", "played")},
    }
    write_json(OUT / "analysis" / "root_cause.json", report)
    print(json.dumps({"leaked": report["leaked_summary"], "post_play_delay": report["post_play_uplink_delay_ms"],
                      "play_writes": report["play_writes"], "transitions": transitions,
                      "root": report["mechanism_before_fix"]["failure"]}, ensure_ascii=False))
    return 0


def gate_verification_stats(directory: Path):
    diagnostic = load_json(directory / "diagnostic.json", {}) or {}
    run_result = load_json(directory / "run_result.json", {}) or {}
    events = event_rows(diagnostic)
    frames = [json.loads(line) for line in (directory / "frames.jsonl").read_text(encoding="utf-8").splitlines()
              if line.strip()]
    accepted = [row for row in frames if row.get("stage") == "websocket_accepted" and row.get("source") == "realtime"]
    processed = [row for row in frames if row.get("stage") == "processed" and row.get("source") == "realtime"]
    writes = [row["data"].get("event_mono_ms") for row in events if row["name"] == "T15_AUDIO_TRACK_WRITE"]
    first_write = min((value for value in writes if isinstance(value, (int, float))), default=None)
    high_false = [row for row in accepted if first_write is not None and (row.get("captured_mono_ms") or 0) >= first_write
                  and not row.get("playing") and int(row.get("raw_peak") or 0) >= 1000]
    high_gated = [row for row in processed if first_write is not None and (row.get("event_mono_ms") or 0) >= first_write
                  and row.get("playing") and not row.get("queued") and int(row.get("raw_peak") or 0) >= 1000]
    return {"session_id": (diagnostic.get("session") or {}).get("id"),
            "turns": len(diagnostic.get("turns") or []),
            "speech_started_events": sum(row["name"] == "T0_SPEECH_STARTED" for row in events),
            "response_created_events": sum(row["name"] == "T13_RESPONSE_CREATED" for row in events),
            "cancel_ack_count": run_result.get("cancel_ack_count"),
            "server_error_count": run_result.get("server_error_count"),
            "ws_open_count": run_result.get("ws_open_count"),
            "reconnect_attempts": run_result.get("reconnect_attempts"),
            "high_energy_playing_false_accepted_frames": len(high_false),
            "high_energy_playing_true_gated_frames": len(high_gated),
            "wall_observed_s": run_result.get("wall_observed_s"),
            "max_downlink_ms": run_result.get("max_downlink_ms"),
            "source_s": (run_result.get("source") or {}).get("duration_s"),
            "played_s": ((run_result.get("audio") or {}).get("played") or {}).get("duration_s"),
            "pass_final": run_result.get("pass_final")}


def cmd_verify():
    """修复前后使用完全相同的轮次/事件/高幅漏帧口径，不删除任何原始结果。"""
    baseline = gate_verification_stats(OUT.parent / "cloud_physical")
    fixed = gate_verification_stats(OUT)
    eliminated = (baseline["turns"] == 2 and fixed["turns"] == 1 and fixed["speech_started_events"] == 1
                  and fixed["response_created_events"] == 1 and fixed["cancel_ack_count"] == 0
                  and fixed["ws_open_count"] == 1 and fixed["reconnect_attempts"] == 0
                  and fixed["high_energy_playing_false_accepted_frames"] == 0)
    result = {"cloud_calls": 0, "same_metric_policy": True, "baseline": baseline, "fixed": fixed,
              "second_turn_eliminated": eliminated, "pass": bool(eliminated and fixed["pass_final"]),
              "limits": {"input_max_s": 4, "output_max_s": 8, "wall_max_s": 60},
              "within_limits": bool((fixed["source_s"] or 99) <= 4 and (fixed["played_s"] or 99) <= 8
                                    and (fixed["wall_observed_s"] or 99) <= 60),
              "actual_speaker_audibility": "unknown；played.wav仍是AudioTrack写入证据，不是声学录音"}
    write_json(OUT / "analysis" / "fix_verification.json", result)
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["pass"] and result["within_limits"] else 1


def cmd_restore():
    prepared = load_json(PREPARE)
    if not prepared:
        raise RuntimeError("无 prepare 快照，拒绝猜测恢复值")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    snap = prepared["snapshot"]
    cfg, state, capture = snap["cfg"], snap["state"], snap["capture"]
    replies = {}
    commands = ["voice stop", "wake privacy on", "capture kwsinput off", "voice audiotest off",
                "voice injectonly " + ("on" if state.get("inject_only") else "off"),
                "voice tools " + ("on" if cfg.get("tools") else "off"),
                "voice max turns %s" % cfg.get("max_turns", 30),
                "voice max sec %s" % cfg.get("max_session_sec", 300),
                "voice reconnect %s" % cfg.get("reconnect_max", 3),
                "voice vad %s" % cfg.get("turn_detection", "auto"),
                "voice promptminimal " + ("on" if (snap.get("debug_flags") or {}).get("voice promptminimal", {}).get("enabled") else "off"),
                "voice promptfixed " + ("on" if (snap.get("debug_flags") or {}).get("voice promptfixed", {}).get("enabled") else "off"),
                "voice wakehint " + ("on" if (snap.get("debug_flags") or {}).get("voice wakehint", {}).get("enabled", True) else "off"),
                "voice model %s" % cfg.get("model", "auto"),
                "voice voice %s" % cfg.get("voice", "Tina"),
                "capture " + ("on" if capture.get("enabled") else "off"),
                "capture diag " + ("on" if capture.get("full_diagnostics") else "off")]
    if "memorytest" in snap:
        commands.insert(4, "voice memorytest " + ("on" if snap["memorytest"].get("memory_test") else "off"))
    for command in commands:
        replies[command] = dbg(adb, serial, command, 25)
    original_volume = prepared["speaker"]["volume"]
    volume = xc.mina("volume", did_tail=S12A, volume=int(original_volume), timeout=60)
    if cfg.get("wake", {}).get("privacy"):
        final_privacy = dbg(adb, serial, "wake privacy on", 20)
    elif state.get("wake_listening") or state.get("desktop_listening") or state.get("state") == "LOCAL_LISTENING":
        final_privacy = dbg(adb, serial, "wake privacy off", 20)
    else:
        final_privacy = dbg(adb, serial, "voice stop", 20)
    final_state = dbg(adb, serial, "voice state", 20)
    final_cfg = dbg(adb, serial, "voice cfg", 20)
    final_capture = dbg(adb, serial, "capture state", 20)
    final_memorytest = dbg(adb, serial, "voice memorytest", 20) if "memorytest" in snap else None
    checks = {"model": final_cfg.get("model") == cfg.get("model"),
              "voice": final_cfg.get("voice") == cfg.get("voice"),
              "tools": final_cfg.get("tools") == cfg.get("tools"),
              "max_turns": final_cfg.get("max_turns") == cfg.get("max_turns"),
              "max_sec": final_cfg.get("max_session_sec") == cfg.get("max_session_sec"),
              "reconnect": final_cfg.get("reconnect_max") == cfg.get("reconnect_max", 3),
              "vad_silence_ms": final_cfg.get("vad_silence_ms") == cfg.get("vad_silence_ms", 600),
              "vad": final_cfg.get("turn_detection") == cfg.get("turn_detection", "auto"),
              "capture": final_capture.get("enabled") == capture.get("enabled"),
              "diag": final_capture.get("full_diagnostics") == capture.get("full_diagnostics"),
              "audio_test_off": (final_state.get("session") or {}).get("audio_test") is False,
              "privacy": final_cfg.get("wake", {}).get("privacy") == cfg.get("wake", {}).get("privacy")}
    if final_memorytest is not None:
        checks["memorytest"] = final_memorytest.get("memory_test") == snap["memorytest"].get("memory_test", False)
    result = {"ok": all(checks.values()) and volume.get("ok") is True, "commands": replies,
              "speaker_volume": volume, "final_privacy": final_privacy, "final_state": final_state,
              "final_cfg": final_cfg, "final_capture": final_capture, "checks": checks,
              "budget": P108Budget(LEDGER).status()}
    write_json(OUT / "restore.json", result)
    print(json.dumps({"ok": result["ok"], "checks": checks, "state": (final_state.get("session") or {}).get("state"),
                      "wake_listening": (final_state.get("session") or {}).get("wake_listening"),
                      "volume": original_volume, "budget": result["budget"]}, ensure_ascii=False))
    return 0 if result["ok"] else 2


def restore_preflight(adb, serial, snap):
    """只恢复 preflight 修改的应用配置；不访问预算、素材、扬声器或真实运行锁。"""
    cfg, state, capture = snap["cfg"], snap["state"], snap["capture"]
    flags = snap.get("debug_flags") or {}
    original_memorytest = (snap.get("memorytest") or {}).get("memory_test", False)
    commands = ["voice stop", "wake privacy on", "capture kwsinput off", "voice audiotest off",
                "voice memorytest " + ("on" if original_memorytest else "off"),
                "voice injectonly " + ("on" if state.get("inject_only") else "off"),
                "voice tools " + ("on" if cfg.get("tools") else "off"),
                "voice max turns %s" % cfg.get("max_turns", 30),
                "voice max sec %s" % cfg.get("max_session_sec", 300),
                "voice reconnect %s" % cfg.get("reconnect_max", 3),
                "voice vad %s" % cfg.get("turn_detection", "auto"),
                "voice promptminimal " + ("on" if flags.get("voice promptminimal", {}).get("enabled") else "off"),
                "voice promptfixed " + ("on" if flags.get("voice promptfixed", {}).get("enabled") else "off"),
                "voice wakehint " + ("on" if flags.get("voice wakehint", {}).get("enabled", True) else "off"),
                "voice model %s" % cfg.get("model", "auto"),
                "voice voice %s" % cfg.get("voice", "Tina"),
                "capture " + ("on" if capture.get("enabled") else "off"),
                "capture diag " + ("on" if capture.get("full_diagnostics") else "off")]
    replies = {command: dbg(adb, serial, command, 25) for command in commands}
    if cfg.get("wake", {}).get("privacy"):
        dbg(adb, serial, "wake privacy on", 20)
    elif state.get("wake_listening") or state.get("desktop_listening") or state.get("state") == "LOCAL_LISTENING":
        dbg(adb, serial, "wake privacy off", 20)
    else:
        dbg(adb, serial, "voice stop", 20)
    final_state = dbg(adb, serial, "voice state", 20).get("session", {})
    final_cfg = dbg(adb, serial, "voice cfg", 20)
    final_capture = dbg(adb, serial, "capture state", 20)
    final_memorytest = dbg(adb, serial, "voice memorytest", 20)
    final_flags = {command: dbg(adb, serial, command, 20) for command in
                   ("voice promptminimal", "voice promptfixed", "voice wakehint")}
    checks = {
        "write_replies_ok": all(reply.get("ok") is True for reply in replies.values()),
        "model": final_cfg.get("model") == cfg.get("model"),
        "voice": final_cfg.get("voice") == cfg.get("voice"),
        "vad": final_cfg.get("turn_detection") == cfg.get("turn_detection"),
        "tools": final_cfg.get("tools") == cfg.get("tools"),
        "max_turns": final_cfg.get("max_turns") == cfg.get("max_turns"),
        "max_sec": final_cfg.get("max_session_sec") == cfg.get("max_session_sec"),
        "reconnect": final_cfg.get("reconnect_max") == cfg.get("reconnect_max"),
        "vad_silence_preserved": final_state.get("vad_silence_ms", 600) == state.get(
            "vad_silence_ms", cfg.get("vad_silence_ms", 600)),
        "capture": final_capture.get("enabled") == capture.get("enabled"),
        "diag": final_capture.get("full_diagnostics") == capture.get("full_diagnostics"),
        "audio_test_off": final_state.get("audio_test") is False,
        "inject_only": final_state.get("inject_only") == state.get("inject_only"),
        "privacy": final_cfg.get("wake", {}).get("privacy") == cfg.get("wake", {}).get("privacy"),
        "memorytest": final_memorytest.get("memory_test") == original_memorytest,
    }
    for command in final_flags:
        checks[command] = final_flags[command].get("enabled") == flags.get(command, {}).get(
            "enabled", True if command == "voice wakehint" else False)
    return {"ok": all(checks.values()), "commands": replies, "checks": checks,
            "final_cfg": final_cfg, "final_state": final_state, "final_capture": final_capture,
            "final_memorytest": final_memorytest, "final_debug_flags": final_flags,
            "cloud_calls": 0, "physical_playback": 0}


def cmd_preflight(config_id="all"):
    """可重复的零云端配置回读；无reserve、无prepare、无speaker、无run锁、无真实会话。"""
    selected = list(MATRIX_CONFIGS) if config_id == "all" else [row for row in MATRIX_CONFIGS if row["id"] == config_id]
    if not selected:
        raise RuntimeError("未知 preflight 配置")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    snap = snapshot(adb, serial, include_recent=False)
    cases = []
    try:
        for config in selected:
            try:
                row = configure(adb, serial, model=config["model"], voice=config["voice"], vad=config["vad"])
            except Exception as exc:
                row = {"ok": False, "error": "%s: %s" % (type(exc).__name__, str(exc)[:500])}
            row.update(config_id=config["id"], target="vivo", cloud_calls=0,
                       real_sessions=0, physical_playback=0)
            cases.append(row)
            write_json(PREFLIGHT_OUT / (config["id"] + ".json"), row)
    finally:
        try:
            restoration = restore_preflight(adb, serial, snap)
        except Exception as exc:
            restoration = {"ok": False, "error": "%s: %s" % (type(exc).__name__, str(exc)[:500])}
    configuration_pass = len(cases) == len(selected) and all(row.get("ok") is True for row in cases)
    result = {
        "ok": configuration_pass and restoration.get("ok") is True,
        "config_ids": [row["id"] for row in selected], "cases": cases, "restore": restoration,
        "cloud_calls": 0, "real_sessions": 0, "physical_playback": 0,
        "reservations_created": 0, "run_locks_created": 0,
        "historical_r2": {
            "fixed_prompt": False,
            "prompt_flags": {"minimal": "unknown", "fixed": "unknown", "wake_hint": "unknown"},
            "static_root_cause": "DevConfig.SPECS缺voice_prompt_fixed；DebugReceiver丢弃set失败并伪报成功",
            "note": "R2未保存三分项查询回包，禁止由静态代码反填历史actual",
        },
        "real_matrix_readiness": {
            "configuration_preflight": configuration_pass,
            "source_speaker_budget": "NOT TESTED（preflight禁止访问）",
            "real_model_vad_sessions": "NOT TESTED",
            "cloud_search_behavior": "NOT TESTED（仅静态构造证明）",
            "memory_write_behavior": "NOT TESTED（仅静态保护链与设备标志证明）",
        },
    }
    write_json(PREFLIGHT_OUT / "summary.json", result)
    print(json.dumps({"ok": result["ok"], "configs": {row["config_id"]: row["ok"] for row in cases},
                      "restore_ok": restoration.get("ok"), "cloud_calls": 0,
                      "real_sessions": 0, "physical_playback": 0}, ensure_ascii=False))
    return 0 if result["ok"] else 2


def c2_static_case(directory):
    run = load_json(directory / "run_result.json", {}) or {}
    diagnostic = load_json(directory / "diagnostic.json", {}) or {}
    configured = load_json(directory / "configured.json", {}) or {}
    timeline = load_json(directory / "analysis" / "t0_t15.json", None)
    if timeline is None:
        timeline = analyze_timeline(diagnostic, run)
    events = event_rows(diagnostic)
    frames_path = directory / "frames.jsonl"
    frames = [json.loads(line) for line in frames_path.read_text(encoding="utf-8").splitlines() if line.strip()]
    accepted = [row for row in frames if row.get("stage") == "websocket_accepted"]
    processed = [row for row in frames if row.get("stage") == "processed"]
    uplink_path = directory / "uplink.wav"
    pcm_info = wav_info(uplink_path)
    with wave.open(str(uplink_path), "rb") as handle:
        pcm = handle.readframes(handle.getnframes())
    import numpy as np
    samples = np.frombuffer(pcm, dtype="<i2")
    per_source = {}
    frame_rows = []
    offset = 0
    for row in accepted:
        count = int(row.get("sample_count") or 0)
        chunk = samples[offset:offset + count]
        offset += count
        actual_peak = int(np.max(np.abs(chunk.astype(np.int32)))) if len(chunk) else 0
        actual_rms = round(float(np.sqrt(np.mean(chunk.astype(np.float64) ** 2))), 3) if len(chunk) else 0
        source = str(row.get("source"))
        bucket = per_source.setdefault(source, {"frames": 0, "samples": 0, "first_captured_mono_ms": None,
                                               "last_captured_mono_ms": None, "max_raw_peak": 0,
                                               "max_processed_peak": 0, "max_actual_peak": 0, "max_queue_delay_ms": None})
        bucket["frames"] += 1
        bucket["samples"] += count
        captured = row.get("captured_mono_ms")
        if isinstance(captured, (int, float)):
            bucket["first_captured_mono_ms"] = captured if bucket["first_captured_mono_ms"] is None else min(bucket["first_captured_mono_ms"], captured)
            bucket["last_captured_mono_ms"] = captured if bucket["last_captured_mono_ms"] is None else max(bucket["last_captured_mono_ms"], captured)
        bucket["max_raw_peak"] = max(bucket["max_raw_peak"], int(row.get("raw_peak") or 0))
        bucket["max_processed_peak"] = max(bucket["max_processed_peak"], int(row.get("processed_peak") or 0))
        bucket["max_actual_peak"] = max(bucket["max_actual_peak"], actual_peak)
        delay = (row.get("event_mono_ms") or 0) - (captured or 0)
        bucket["max_queue_delay_ms"] = delay if bucket["max_queue_delay_ms"] is None else max(bucket["max_queue_delay_ms"], delay)
        frame_rows.append({"source": source, "capture_generation": row.get("capture_generation"),
                           "frame_sequence": row.get("frame_sequence"), "captured_mono_ms": captured,
                           "event_mono_ms": row.get("event_mono_ms"), "sample_count": count,
                           "duration_ms": round(count / 16.0, 3), "raw_peak": row.get("raw_peak"),
                           "processed_peak": row.get("processed_peak"), "actual_peak": actual_peak,
                           "actual_rms": actual_rms, "gain": row.get("gain"), "playing": row.get("playing"),
                           "queue_delay_ms": delay})
    for row in per_source.values():
        row["duration_s"] = round(row.pop("samples") / 16000.0, 6)
    log_path = TOOLS / "output" / "raw" / ("p108_%s_logcat.txt" % directory.name)
    log = log_path.read_text(encoding="utf-8", errors="replace") if log_path.is_file() else ""
    log_lines = [line.strip() for line in log.splitlines() if re.search(
        r"WAKE_TEST_HIT|WAKE_DETECTED|WAKE_HANDOFF|WAKE_FRAME_CALLBACK|SESSION_UPDATE|SESSION_READY|"
        r"SRV_SPEECH_START|SRV_SPEECH_STOP|STATE DISCONNECTING|IDLE_TIMEOUT|SESSION_MAX_DURATION|"
        r"FOLLOWUP_TIMEOUT|WS_CLOSED|SESSION_STOP|CANCEL_ACK", line)]
    dropped = [row for row in events if row["name"] == "uplink_dropped"]
    drop_reasons = {}
    for row in dropped:
        reason = str(row["data"].get("reason"))
        drop_reasons[reason] = drop_reasons.get(reason, 0) + 1
    t0 = next((row for row in timeline if row["T"] == "T0" and row["status"] == "observed"), None)
    t11 = next((row for row in timeline if row["T"] == "T11" and row["status"] == "observed"), None)
    local_stop = bool(t0 and not t11 and run.get("stop_reason") == "session_ended"
                      and "STATE DISCONNECTING" in log and "SESSION_STOP reason=debug" in log)
    return {"run_name": directory.name, "question_reference": run.get("question_reference"),
            "model": run.get("model"), "voice": run.get("voice"), "vad": run.get("vad"),
            "vad_silence_ms": ((configured.get("cfg") or {}).get("vad_silence_ms")),
            "pass_preliminary": run.get("pass_preliminary"), "turn_count": len(diagnostic.get("turns") or []),
            "stop_reason": run.get("stop_reason"), "wall_observed_s": run.get("wall_observed_s"),
            "states": run.get("states") or [], "timeline_t0_t15": timeline,
            "kws_handoff_and_session_logs": log_lines,
            "uplink": {"path": str(uplink_path), "sha256": sha256(uplink_path), **pcm_info,
                       "accepted_pcm_samples": offset, "accepted_pcm_exact_sample_count": offset == len(samples),
                       "accepted_frames": len(accepted), "by_source": per_source},
            "processed": {"frames": len(processed), "gated_frames": sum(bool(row.get("gated")) for row in processed),
                          "not_queued_frames": sum(row.get("queued") is False for row in processed),
                          "high_energy_not_queued": sum(row.get("queued") is False and int(row.get("raw_peak") or 0) >= 1000
                                                         for row in processed)},
            "local_cancel_timeout": {"uplink_dropped_frames": len(dropped), "drop_reasons": drop_reasons,
                                     "cancel_ack_count": run.get("cancel_ack_count"),
                                     "server_error_count": run.get("server_error_count"),
                                     "ws_open_count": run.get("ws_open_count"),
                                     "reconnect_attempts": run.get("reconnect_attempts"),
                                     "local_debug_stop_before_t11": local_stop},
            "t11_observed": t11 is not None, "local_debug_stop_before_t11": local_stop,
            "cloud_turns": [{"transcript": (row.get("payload") or {}).get("user_text"),
                             "assistant_text": (row.get("payload") or {}).get("assistant_text"),
                             "usage": (row.get("payload") or {}).get("usage") or {}} for row in diagnostic.get("turns") or []],
            "budget_commit": run.get("budget_commit"), "budget_after": run.get("budget_after")}


def c2_classification(case):
    local = case["local_cancel_timeout"]
    complete = case.get("complete_question_up")
    classes = {
        "采集": "not_indicated：KWS与accepted PCM均有非零有效帧",
        "KWS": "not_indicated：有accepted_hit/WAKE_HANDOFF与session.ready",
        "截断": "unknown",
        "本地门控": "confirmed：T0后、T11前发生debug/session_ended停止并取消后续上行" if case["local_debug_stop_before_t11"] else "not_confirmed",
        "上行": "accepted PCM仅为本地WebSocket队列接受，不是云端逐字节ACK",
        "云VAD": "candidate：完整问题双ASR一致上行但无T11" if complete is True and not case["t11_observed"] else "not_confirmed",
        "网络": "not_indicated：无SERVER_ERROR/重连；WS_CLOSE在本地停止后" if not local["server_error_count"] and not local["reconnect_attempts"] else "unknown",
    }
    if complete is False or complete is None:
        classes["截断"] = "candidate：双ASR未一致确认完整问题，结合实际上行长度与本地取消复核"
    primary = "本地门控" if case["local_debug_stop_before_t11"] else (
        "云VAD" if complete is True and not case["t11_observed"] else
        "截断" if complete is False else "unknown")
    return {"primary": primary, "classes": classes,
            "complete_question_up": complete,
            "note": "分类只针对本条证据；双ASR分歧、云端ACK或声学起点不足均保留unknown"}


def cmd_c2_evidence():
    """仅分析既有物理PCM，不访问设备/云端；必须用voice-analysis GPU Python执行。"""
    directories = [TOOLS / "output" / "p108" / name for name in ("vad_r3_c2_a", "vad_r3_c1_a", "vad_r3_c2_b")]
    for pattern in ("c2a_r4_default", "c2a_r4_silence*"):
        directories.extend(path for path in (TOOLS / "output" / "p108").glob(pattern)
                           if path.is_dir() and (path / "run_result.json").is_file())
    cases = [c2_static_case(path) for path in directories]
    import numpy as np
    import torch
    import silero_vad
    from silero_vad import get_speech_timestamps
    vad_source = Path(silero_vad.__file__).parent / "data" / "silero_vad.jit"
    vad_cached = Path.home() / ".cache" / "deskpet-voice" / "models" / "silero_vad.jit"
    if not vad_cached.is_file():
        import shutil
        vad_cached.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(vad_source, vad_cached)
    vad_model = torch.jit.load(str(vad_cached), map_location="cpu")
    sys.path.insert(0, str(dataset.VOICE_ANALYSIS / "src"))
    from voice_analysis.asr import create_backend
    for case in cases:
        path = Path(case["uplink"]["path"])
        with wave.open(str(path), "rb") as handle:
            rate = handle.getframerate()
            samples = np.frombuffer(handle.readframes(handle.getnframes()), dtype="<i2").astype(np.float32) / 32768.0
        segments = get_speech_timestamps(torch.from_numpy(samples), vad_model, sampling_rate=rate,
                                         threshold=0.35, min_speech_duration_ms=100,
                                         min_silence_duration_ms=100, speech_pad_ms=80, return_seconds=False)
        mask = np.zeros(len(samples), dtype=bool)
        vad_segments = []
        for segment in segments:
            start, end = int(segment["start"]), int(segment["end"])
            mask[start:end] = True
            vad_segments.append({"start_ms": round(start * 1000 / rate, 3), "end_ms": round(end * 1000 / rate, 3)})
        speech = samples[mask]
        noise = samples[~mask]
        speech_rms = float(np.sqrt(np.mean(speech.astype(np.float64) ** 2))) if len(speech) else 0.0
        noise_rms = float(np.sqrt(np.mean(noise.astype(np.float64) ** 2))) if len(noise) else 0.0
        case["local_vad"] = {"model": "silero_vad", "threshold": 0.35, "device": "cpu", "segments": vad_segments,
                             "speech_ms": round(sum(row["end_ms"] - row["start_ms"] for row in vad_segments), 3),
                             "speech_rms_estimate": speech_rms, "noise_rms_estimate": noise_rms,
                             "snr_estimate_db": round(20 * math.log10(speech_rms / noise_rms), 6)
                             if speech_rms > 0 and noise_rms > 0 else None,
                             "note": "Silero分段RMS估计，不是人工声学SNR真值"}
        case["actual_uplink_dual_asr"] = []
    for name in ("sensevoice", "paraformer"):
        backend = create_backend(name, "cuda:0")
        try:
            for case in cases:
                result = backend.transcribe(Path(case["uplink"]["path"]), case["uplink"]["duration_s"] * 1000)
                transcript = result.get("text", "")
                question = case["question_reference"] or ""
                contains = dataset.normalize_text(question) in dataset.normalize_text(transcript)
                case["actual_uplink_dual_asr"].append({"model": name, "device": "cuda:0", "status": "ok",
                                                       "transcript": transcript, "contains_complete_question": contains,
                                                       "backend": result,
                                                       **dataset.metrics({"reference_text": question, "keywords": [question], "entities": []}, transcript)})
        finally:
            backend.close()
    for case in cases:
        matches = [row["contains_complete_question"] for row in case["actual_uplink_dual_asr"]]
        case["complete_question_up"] = True if all(matches) else False if not any(matches) else None
        case["classification"] = c2_classification(case)
        write_json(C2_OUT / "cases" / (case["run_name"] + ".json"), case)
        frame_path = C2_OUT / "frames" / (case["run_name"] + ".csv")
        frame_path.parent.mkdir(parents=True, exist_ok=True)
        directory = TOOLS / "output" / "p108" / case["run_name"]
        frames = [json.loads(line) for line in (directory / "frames.jsonl").read_text(encoding="utf-8").splitlines() if line.strip()]
        accepted = [row for row in frames if row.get("stage") == "websocket_accepted"]
        with wave.open(str(directory / "uplink.wav"), "rb") as handle:
            pcm = handle.readframes(handle.getnframes())
        samples = np.frombuffer(pcm, dtype="<i2")
        fields = ["source", "capture_generation", "frame_sequence", "captured_mono_ms", "event_mono_ms",
                  "sample_count", "duration_ms", "raw_peak", "processed_peak", "actual_peak", "actual_rms", "gain", "playing", "queue_delay_ms"]
        with frame_path.open("w", encoding="utf-8-sig", newline="") as handle:
            writer = csv.DictWriter(handle, fieldnames=fields)
            writer.writeheader()
            offset = 0
            for row in accepted:
                count = int(row.get("sample_count") or 0)
                chunk = samples[offset:offset + count].astype(np.float64)
                offset += count
                writer.writerow({"source": row.get("source"), "capture_generation": row.get("capture_generation"),
                                 "frame_sequence": row.get("frame_sequence"), "captured_mono_ms": row.get("captured_mono_ms"),
                                 "event_mono_ms": row.get("event_mono_ms"), "sample_count": count,
                                 "duration_ms": count / 16.0, "raw_peak": row.get("raw_peak"),
                                 "processed_peak": row.get("processed_peak"),
                                 "actual_peak": int(np.max(np.abs(chunk))) if len(chunk) else 0,
                                 "actual_rms": float(np.sqrt(np.mean(chunk ** 2))) if len(chunk) else 0,
                                 "gain": row.get("gain"), "playing": row.get("playing"),
                                 "queue_delay_ms": (row.get("event_mono_ms") or 0) - (row.get("captured_mono_ms") or 0)})
    baseline = next(case for case in cases if case["run_name"] == "vad_r3_c2_a")
    default = next((case for case in cases if case["run_name"] == "c2a_r4_default"), None)
    variant = next((case for case in cases if case["run_name"].startswith("c2a_r4_silence")), None)
    decision = c2_second_decision(default, default) if default else {
        "action": "run_default_once", "second_allowed": False, "reason": "先完成同参数默认复测"}
    recommendation = {"change_server_vad_production": False, "status": decision["action"], "reason": decision["reason"]}
    if variant:
        recommendation.update(single_parameter="vad_silence_ms", candidate_value=variant["vad_silence_ms"],
                              variant_pass=variant["pass_preliminary"],
                              status="single_variable_candidate_only" if variant["pass_preliminary"] else "variant_not_supported",
                              reason="n=1默认+n=1单变量，不能推广为生产或长期结论")
    default_outcome = None
    if default:
        default_outcome = {
            "original_zero_turn_symptom_reproduced": int(default["turn_count"]) == 0,
            "complete_question_up": default["complete_question_up"],
            "question_answered": any(bool(row.get("assistant_text")) and
                                     dataset.normalize_text(default["question_reference"] or "") in
                                     dataset.normalize_text(row.get("transcript") or "") for row in default["cloud_turns"]),
            "strict_pass_preliminary": default["pass_preliminary"],
            "turn_count": default["turn_count"],
            "extra_turns_beyond_single_turn_limit": max(0, int(default["turn_count"]) - 1),
            "note": "原零轮次症状未复现但严格单轮检查失败时，不得称整条PASS，也不得借调VAD掩盖额外轮次",
        }
    result = {"cloud_calls": 0, "baseline_run": "vad_r3_c2_a", "cases": cases,
              "default_reproduction": default, "default_outcome": default_outcome,
              "single_variable_variant": variant,
              "second_session_decision": decision, "server_vad_recommendation": recommendation,
              "limits": {"max_new_real_sessions": 2, "cap_cny": 0.60, "reserve_per_case": 0.30}}
    write_json(C2_OUT / "evidence_comparison.json", result)
    write_json(C2_OUT / "rootcause.json", {"baseline": baseline["classification"],
                                            "exact_local_stop_trigger": "unknown：状态仅为轮询采样，不能伪造具体IDLE/LOCAL_LISTENING分支",
                                            "candidate_local_stop_code": "cmd_run在active_seen后遇IDLE/LOCAL_LISTENING会voice stop(debug)，需另证，不改写历史",
                                            "default_outcome": default_outcome, "decision": decision,
                                            "recommendation": recommendation})
    print(json.dumps({"cases": [{"run": case["run_name"], "complete_question_up": case["complete_question_up"],
                                 "asr": [{"model": row["model"], "text": row["transcript"], "contains": row["contains_complete_question"]}
                                         for row in case["actual_uplink_dual_asr"]],
                                 "primary": case["classification"]["primary"], "t11": case["t11_observed"]} for case in cases],
                      "decision": decision}, ensure_ascii=False))
    return 0


def c2_second_decision(default_run, default_evidence):
    if default_run.get("pass_preliminary") is True:
        return {"action": "stop_default_success", "second_allowed": False,
                "reason": "默认参数成功，只记录波动，不为优化追加会话"}
    if int(default_run.get("turn_count") or 0) != 0 or default_evidence.get("t11_observed") is True:
        return {"action": "stop_not_cloud_vad_candidate", "second_allowed": False,
                "reason": "已有speech_stopped或云端轮次，失败不属于缺少VAD收尾的直接证据"}
    if default_evidence.get("local_debug_stop_before_t11") is True:
        return {"action": "stop_local_chain", "second_allowed": False,
                "reason": "debug停止发生在VAD收尾前，应修本地停止条件，不调云VAD"}
    if default_evidence.get("complete_question_up") is not True:
        return {"action": "stop_local_chain", "second_allowed": False,
                "reason": "完整问题未获双ASR一致证明，禁止第二次云端调用和云VAD调参"}
    return {"action": "allow_single_silence_variant", "second_allowed": True,
            "parameter": "vad_silence_ms", "reason": "默认仍无云轮次且完整问题已上行，只允许一个silence单变量"}


def cmd_c2_followup(stage="default", silence_ms=None):
    """c2_a限定两条：默认复测与证据门控的单一silence验证；每条独立锁，进网失败不重试。"""
    global VAD_SILENCE_MS
    C2_OUT.mkdir(parents=True, exist_ok=True)
    plan_path = C2_OUT / "plan.json"
    plan = load_json(plan_path, {"cap_cny": 0.60, "max_sessions": 2, "cases": []}) or {"cap_cny": 0.60, "max_sessions": 2, "cases": []}
    if len(plan["cases"]) >= 2:
        raise RuntimeError("c2_a子任务两条硬停止")
    run_name = "c2a_r4_default" if stage == "default" else "c2a_r4_silence%s" % silence_ms
    if stage == "default":
        if silence_ms is not None or plan["cases"]:
            raise RuntimeError("default必须首先执行且不得改变默认参数")
        lock = C2_OUT / "followup_started.json"
        with lock.open("x", encoding="utf-8") as handle:
            json.dump({"max_sessions": 2, "cap_cny": 0.60, "reserve_per_case": 0.30}, handle)
    elif stage == "silence":
        default_case = next((row for row in plan["cases"] if row["run_name"] == "c2a_r4_default"), None)
        if not default_case:
            raise RuntimeError("缺少默认复测结果")
        default_run = load_json(TOOLS / "output" / "p108" / "c2a_r4_default" / "run_result.json", {}) or {}
        default_evidence = load_json(C2_OUT / "cases" / "c2a_r4_default.json", {}) or {}
        decision = c2_second_decision(default_run, default_evidence)
        if not decision["second_allowed"]:
            raise RuntimeError("第二条被证据门控拒绝: " + decision["reason"])
        if not isinstance(silence_ms, int) or not 400 <= silence_ms <= 2000 or silence_ms == 600:
            raise RuntimeError("silence单变量必须为400..2000且不同于默认600")
    else:
        raise RuntimeError("未知c2阶段")
    committed = sum(float(row.get("reserve_cny") or 0) for row in plan["cases"] if row["status"] != "aborted_pre_network")
    if committed + 0.30 > 0.60 + 1e-9:
        raise RuntimeError("c2_a子任务0.60元硬停止")
    activate_experiment(run_name, "", MATRIX_CONFIGS[1]["model"], MATRIX_CONFIGS[1]["voice"], "server_vad", "a", 0.30)
    if stage == "silence":
        VAD_SILENCE_MS = silence_ms
    case = {"run_name": run_name, "stage": stage, "vad_silence_ms": silence_ms or 600,
            "reserve_cny": 0.30, "network_attempted": False, "status": "planned"}
    plan["cases"].append(case)
    write_json(plan_path, plan)
    reserved = P108Budget(LEDGER).reserve(0.30, MODEL, EXPECTED_SOURCE_S, 8, "c2_a证据复测 " + run_name)
    case["reserve_id"] = reserved["id"]
    globals()["RESERVE_ID"] = reserved["id"]
    case["status"] = "reserved"
    write_json(plan_path, plan)
    try:
        if cmd_prepare() != 0 or cmd_check() != 0:
            raise RuntimeError("进网前prepare/check失败")
        case["network_attempted"] = True
        case["run_exit"] = cmd_run()
        case["status"] = "completed" if case["run_exit"] == 0 else "failed_no_retry"
    except Exception as exc:
        case["status"] = "failed_no_retry"
        case["error"] = "%s: %s" % (type(exc).__name__, str(exc)[:500])
    finally:
        try:
            ledger = load_json(LEDGER, {}) or {}
            reservation_row = next(row for row in ledger.get("reservations", []) if row.get("id") == case["reserve_id"])
            if reservation_row.get("status") == "reserved":
                if RUN_STARTED.exists():
                    case["budget_commit"] = P108Budget(LEDGER).commit(case["reserve_id"], None, {})
                else:
                    case["budget_abort"] = P108Budget(LEDGER).abort(case["reserve_id"], "进网前失败，未重试")
                    case["status"] = "aborted_pre_network"
                    case["network_attempted"] = False
        except Exception as exc:
            case["budget_finalize_error"] = str(exc)[:300]
        if PREPARE.is_file():
            try:
                case["restore_exit"] = cmd_restore()
            except Exception as exc:
                case["restore_error"] = str(exc)[:300]
        case["run_result_exists"] = RUN_RESULT.is_file()
        case["budget_after"] = P108Budget(LEDGER).status()
        write_json(plan_path, plan)
    print(json.dumps({"case": case, "next": "用voice-analysis GPU环境执行c2-evidence后再决定"},
                     ensure_ascii=False))
    return 0


MATRIX_OUT = TOOLS / "output" / "p108" / "vad_matrix"
MATRIX_RUN_PREFIX = "vad"
MATRIX_CONFIGS = (
    {"id": "c1", "model": "qwen-audio-3.1-realtime-flash", "voice": "longanqian_v3.1", "vad": "smart_turn_v2"},
    {"id": "c2", "model": "qwen-audio-3.1-realtime-flash", "voice": "longanqian_v3.1", "vad": "server_vad"},
    {"id": "c3", "model": "qwen3.8-omni-flash-realtime", "voice": "Tina", "vad": "server_vad"},
)
MATRIX_SOURCES = {
    "a": {"question": "你是谁", "parts": ("wake_nihao_normal.wav", "daily_identity_01.wav")},
    "b": {"question": "为什么", "parts": ("wake_nihao_normal.wav", "feedback_05.wav")},
}


def activate_experiment(run_name, reserve_id, model, voice, vad, source, reserve_cny):
    global OUT, SOURCE, PREPARE, CONFIGURED, RUN_STARTED, RUN_RESULT
    global RESERVE_ID, MODEL, VOICE, VAD_MODE, RESERVE_CNY, SOURCE_PARTS, QUESTION_TEXT, REFERENCE_TEXT, EXPECTED_SOURCE_S
    global VAD_SILENCE_MS
    VAD_SILENCE_MS = None
    if not re.fullmatch(r"[a-z0-9_]+", run_name):
        raise RuntimeError("run-name 只能包含小写字母/数字/下划线")
    if source not in MATRIX_SOURCES or vad not in ("smart_turn_v2", "server_vad"):
        raise RuntimeError("source/vad 超出固定矩阵")
    if model == "qwen3.8-omni-flash-realtime" and vad != "server_vad":
        raise RuntimeError("Omni 固定 server_vad")
    if model == "qwen-audio-3.1-realtime-flash" and vad not in ("smart_turn_v2", "server_vad"):
        raise RuntimeError("Audio VAD 组合不受支持")
    OUT = TOOLS / "output" / "p108" / run_name
    SOURCE = OUT / "source_wake_identity.wav"
    PREPARE = OUT / "prepare.json"
    CONFIGURED = OUT / "configured.json"
    RUN_STARTED = OUT / "run_started.json"
    RUN_RESULT = OUT / "run_result.json"
    RESERVE_ID = reserve_id
    MODEL, VOICE, VAD_MODE, RESERVE_CNY = model, voice, vad, float(reserve_cny)
    selected = MATRIX_SOURCES[source]
    QUESTION_TEXT = selected["question"]
    SOURCE_PARTS = tuple(TOOLS / "output" / "p108" / "dataset" / "wavs" / name for name in selected["parts"])
    REFERENCE_TEXT = "你好朵朵" + QUESTION_TEXT
    EXPECTED_SOURCE_S = round(sum(wav_info(path)["duration_s"] for path in SOURCE_PARTS), 6)
    if EXPECTED_SOURCE_S > MAX_SOURCE_S or reserve_cny not in (0.30, 0.60):
        raise RuntimeError("输入/预留边界不符")


def activate_matrix_attempt(attempt):
    global MATRIX_OUT, MATRIX_RUN_PREFIX
    if attempt not in ("r1", "r2", "r3"):
        raise RuntimeError("未知矩阵轮次")
    names = {"r1": ("vad_matrix", "vad"), "r2": ("vad_matrix_r2", "vad_r2"),
             "r3": ("vad_matrix_r3", "vad_r3")}
    directory, prefix = names[attempt]
    MATRIX_OUT = TOOLS / "output" / "p108" / directory
    MATRIX_RUN_PREFIX = prefix


def cmd_matrix():
    """固定 3 配置×2 源；每条 reserve=0.30，总预留/结算最多1.80，失败绝不重跑。"""
    global RESERVE_ID
    MATRIX_OUT.mkdir(parents=True, exist_ok=True)
    lock = MATRIX_OUT / "matrix_started.json"
    plan = {"cap_cny": 1.80, "reserve_per_case_cny": 0.30, "max_sessions": 6,
            "per_session": {"turns": 1, "input_max_s": 4, "output_max_s": 8, "wall_max_s": 60, "reconnect": 0},
            "protocol": {"audio_server_vad": "SUPPORTED：官方Qwen-Audio客户端事件明确列出且适用于3.1 Flash",
                         "omni_server_vad": "SUPPORTED：官方Omni协议turn_detection=server_vad",
                         "audio_url": "https://help.aliyun.com/zh/model-studio/fun-audiochat-client-events",
                         "omni_reference": "docs/refs/realtime-ai/qwen-omni-realtime.md"},
            "prompt": "audio_test + voice_prompt_fixed：固定MINIMAL_CHAT_PROMPT，无动态时间/人格/记忆后缀",
            "stop_on_preparation_error": True,
            "sources": MATRIX_SOURCES, "configs": MATRIX_CONFIGS, "cases": []}
    with lock.open("x", encoding="utf-8") as handle:
        json.dump({"started_at": int(time.time() * 1000), "no_rerun": True}, handle, ensure_ascii=False, indent=2)
    write_json(MATRIX_OUT / "plan.json", plan)
    state_path = MATRIX_OUT / "matrix_state.json"
    for config in MATRIX_CONFIGS:
        for source_name in MATRIX_SOURCES:
            run_name = "%s_%s_%s" % (MATRIX_RUN_PREFIX, config["id"], source_name)
            case = {"run_name": run_name, "config": config, "source": source_name,
                    "reserve_cny": 0.30, "status": "planned", "network_attempted": False}
            plan["cases"].append(case)
            write_json(state_path, plan)
            subtask_committed_reserved = sum(float(row.get("reserve_cny") or 0) for row in plan["cases"][:-1]
                                             if row.get("status") != "aborted_pre_network")
            if len(plan["cases"]) > 6 or subtask_committed_reserved + 0.30 > 1.80 + 1e-9:
                raise RuntimeError("子任务1.80元/6会话硬停止")
            activate_experiment(run_name, "", config["model"], config["voice"], config["vad"], source_name, 0.30)
            reserved = P108Budget(LEDGER).reserve(0.30, config["model"], EXPECTED_SOURCE_S, 8,
                                                  "Phase10.8 VAD矩阵 " + run_name)
            case["reserve_id"] = reserved["id"]
            RESERVE_ID = reserved["id"]
            case["status"] = "reserved"
            write_json(state_path, plan)
            try:
                if cmd_prepare() != 0 or cmd_check() != 0:
                    raise RuntimeError("进网前 prepare/check 失败")
                case["network_attempted"] = True
                case["run_exit"] = cmd_run()
                case["status"] = "completed" if case["run_exit"] == 0 else "failed_no_retry"
            except Exception as exc:
                case["status"] = "failed_no_retry"
                case["error"] = "%s: %s" % (type(exc).__name__, str(exc)[:500])
                if not RUN_STARTED.exists():
                    case["stop_matrix_preparation_error"] = True
                    if "既有预算预留不存在" in str(exc):
                        case["stop_matrix_same_preparation_error"] = True
            finally:
                try:
                    ledger = load_json(LEDGER, {}) or {}
                    reservation_row = next(row for row in ledger.get("reservations", []) if row.get("id") == case["reserve_id"])
                    if reservation_row.get("status") == "reserved":
                        if RUN_STARTED.exists():
                            case["budget_commit"] = P108Budget(LEDGER).commit(case["reserve_id"], None, {})
                        else:
                            case["budget_abort"] = P108Budget(LEDGER).abort(case["reserve_id"], "进网前失败，未重试")
                            case["status"] = "aborted_pre_network"
                except Exception as exc:
                    case["budget_finalize_error"] = str(exc)[:300]
                if PREPARE.is_file():
                    try:
                        case["restore_exit"] = cmd_restore()
                    except Exception as exc:
                        case["restore_error"] = str(exc)[:300]
                case["source_s"] = EXPECTED_SOURCE_S
                case["run_result_exists"] = RUN_RESULT.is_file()
                case["budget_after"] = P108Budget(LEDGER).status()
                write_json(state_path, plan)
                print(json.dumps({"case": run_name, "status": case["status"],
                                  "run_result": case["run_result_exists"], "reserve_id": case["reserve_id"]}, ensure_ascii=False))
                if case.get("stop_matrix_preparation_error"):
                    plan["stopped_preparation_error"] = run_name
                    if case.get("stop_matrix_same_preparation_error"):
                        plan["stopped_same_preparation_error"] = True
                    write_json(state_path, plan)
                    break
        if plan.get("stopped_preparation_error"):
            break
    plan["sessions_with_run_lock"] = sum((TOOLS / "output" / "p108" / row["run_name"] / "run_started.json").is_file()
                                         for row in plan["cases"])
    plan["max_sessions_respected"] = plan["sessions_with_run_lock"] <= 6
    write_json(state_path, plan)
    print(json.dumps({"ok": plan["max_sessions_respected"], "cases": len(plan["cases"]),
                      "sessions": plan["sessions_with_run_lock"], "state": str(state_path)}, ensure_ascii=False))
    return 0


def _median(values):
    values = sorted(value for value in values if isinstance(value, (int, float)))
    if not values:
        return None
    middle = len(values) // 2
    return values[middle] if len(values) % 2 else (values[middle - 1] + values[middle]) / 2


def _semantic_rule(question, transcript, assistant_text):
    """运行前声明的对应规则；只是文本规则，不冒充人工语义/听感评审。"""
    question_normalized = dataset.normalize_text(question)
    transcript_normalized = dataset.normalize_text(transcript)
    answer_normalized = dataset.normalize_text(assistant_text)
    question_match = bool(question_normalized and transcript_normalized == question_normalized)
    if not answer_normalized:
        relevance = None
    elif question == "你是谁":
        relevance = "朵朵" in answer_normalized and any(word in answer_normalized for word in ("机器人", "桌面"))
    elif question == "为什么":
        # 单独“为什么”缺少上下文，给出原因或请求补充语境都算对应；不评价原因是否真实。
        relevance = any(word in answer_normalized for word in ("因为", "由于", "原因是", "所以", "什么", "哪件", "哪个", "具体"))
    else:
        relevance = None
    return {"question_exact_normalized_match": question_match,
            "answer_rule_relevance": relevance,
            "semantic_rule_pass": bool(question_match and relevance is True),
            "manual_semantic_review": "not_reviewed",
            "policy": "用户问题去标点/空白后精确匹配；身份回答须含朵朵且含机器人或桌面；单独为什么允许原因标记或请求补充语境。规则通过不等于事实正确或人工听感通过。"}


def _matrix_group(rows, keys):
    sessions = [row for row in rows if row["run_lock"]]
    known = [row for row in sessions if row["usage_priced_actual_cny"] is not None]
    latencies = [row["first_audio_proxy_ms"] for row in sessions]
    writes = [row["track_write_proxy_ms"] for row in sessions]
    result = {key: rows[0][key] for key in keys}
    result.update(requested_n=len(rows), planned_n=sum(row["matrix_status"] != "not_planned_due_stop" for row in rows),
                  observed_session_n=len(sessions),
                  pass_final_n=sum(row["pass_final"] is True for row in sessions),
                  semantic_rule_pass_n=sum(row["semantic_rule_pass"] is True for row in sessions),
                  question_match_n=sum(row["question_exact_normalized_match"] is True for row in sessions),
                  first_audio_proxy_median_ms=_median(latencies),
                  track_write_proxy_median_ms=_median(writes),
                  usage_priced_actual_sum_cny=round(sum(row["usage_priced_actual_cny"] or 0 for row in known), 9),
                  usage_priced_actual_complete=bool(sessions) and len(known) == len(sessions),
                  usage_priced_actual_cny=(round(sum(row["usage_priced_actual_cny"] for row in known), 9)
                                           if sessions and len(known) == len(sessions) else None),
                  conservative_ledger_settled_cny=round(sum(row["ledger_settled_cny"] or 0 for row in rows), 6),
                  missing_or_incomplete_usage_cases=[row["run_name"] for row in sessions
                                                     if row["usage_priced_actual_cny"] is None],
                  failed_cases=[row["run_name"] for row in rows if row["pass_final"] is not True])
    return result


def cmd_matrix_summary():
    """只读六条既有证据，生成逐会话/每配置/每模型汇总；不访问设备或云端。"""
    state = load_json(MATRIX_OUT / "matrix_state.json")
    if not state or not 1 <= len(state.get("cases") or []) <= 6:
        raise RuntimeError("matrix_state 缺失或案例数越界，拒绝生成误导性总表")
    state_by_name = {row["run_name"]: row for row in state["cases"]}
    rows, details = [], []
    for config in MATRIX_CONFIGS:
        for source_name, source_spec in MATRIX_SOURCES.items():
            run_name = "%s_%s_%s" % (MATRIX_RUN_PREFIX, config["id"], source_name)
            directory = TOOLS / "output" / "p108" / run_name
            case_state = state_by_name.get(run_name) or {}
            run = load_json(directory / "run_result.json", {}) or {}
            diagnostic = load_json(directory / "diagnostic.json", {}) or {}
            configured = load_json(directory / "configured.json", {}) or {}
            timeline = load_json(directory / "analysis" / "t0_t15.json", []) or []
            asr = load_json(directory / "analysis" / "asr_dual.json", {}) or {}
            usage_cost = load_json(directory / "analysis" / "usage_cost.json", {}) or {}
            turns = diagnostic.get("turns") or []
            payloads = [turn.get("payload") or {} for turn in turns]
            first = payloads[0] if payloads else {}
            transcript = str(first.get("user_text") or "")
            assistant_text = str(first.get("assistant_text") or "")
            semantic = _semantic_rule(source_spec["question"], transcript, assistant_text)
            events = event_rows(diagnostic)
            by_t = {row.get("T"): row for row in timeline}

            def mono(name):
                value = (by_t.get(name) or {}).get("event_mono_ms")
                return value if isinstance(value, (int, float)) else None

            def delta(end, start):
                return round(end - start, 3) if end is not None and start is not None else None

            t11, t14, t15 = mono("T11"), mono("T14"), mono("T15")
            audio = run.get("audio") or {}
            commit = run.get("budget_commit") or {}
            actual = commit.get("actual_cny") if commit.get("actual_known") is True else None
            user_models = {row.get("model"): row for row in asr.get("models") or []}
            kws_models = {row.get("model"): row for row in (asr.get("kws_input") or {}).get("models") or []}
            failures = []
            for value in (case_state.get("error"), run.get("error"), run.get("export_error"), run.get("budget_error")):
                if value:
                    failures.append(str(value))
            failures.extend(run.get("constraint_violations") or [])
            failed_checks = [name for name, passed in (configured.get("checks") or {}).items() if passed is False]
            if failed_checks:
                failures.append("进网前检查失败：" + ",".join(failed_checks))
            if not case_state:
                failures.append("矩阵因重复预备失败停止，本案例未规划/未预留/未进网")
            if run and run.get("pass_final") is not True and not failures:
                failures.append("pass_final=false；详见run_result/analysis")
            if case_state.get("restore_exit") not in (None, 0):
                failures.append("restore_exit=%s" % case_state.get("restore_exit"))
            row = {
                "case_id": run_name, "run_name": run_name, "config_id": config["id"], "source": source_name,
                "model": config["model"], "voice": config["voice"], "vad": config["vad"],
                "matrix_status": case_state.get("status", "not_planned_due_stop"), "reserve_id": case_state.get("reserve_id"),
                "run_lock": (directory / "run_started.json").is_file(),
                "attempted": run.get("attempted"), "connected": run.get("connected"),
                "pass_preliminary": run.get("pass_preliminary"), "pass_final": run.get("pass_final"),
                "strict_single_turn": len(turns) == 1 if diagnostic else False,
                "stop_reason": run.get("stop_reason"), "wall_observed_s": run.get("wall_observed_s"),
                "input_source_s": (run.get("source") or {}).get("duration_s") or case_state.get("source_s"),
                "raw_s": (audio.get("raw") or {}).get("duration_s"),
                "proc_s": (audio.get("proc") or {}).get("duration_s"),
                "uplink_s": (audio.get("uplink") or {}).get("duration_s"),
                "kws_input_s": (run.get("kws_input") or {}).get("duration_s"),
                "assistant_s": (audio.get("assistant") or {}).get("duration_s"),
                "played_s": (audio.get("played") or {}).get("duration_s"),
                "cloud_turn_count": len(turns),
                "speech_started_events": sum(event["name"] == "T0_SPEECH_STARTED" for event in events),
                "response_created_events": sum(event["name"] == "T13_RESPONSE_CREATED" for event in events),
                "ws_open_count": run.get("ws_open_count"), "reconnect_attempts": run.get("reconnect_attempts"),
                "cancel_ack_count": run.get("cancel_ack_count"), "server_error_count": run.get("server_error_count"),
                "question_reference": source_spec["question"], "cloud_user_text": transcript,
                "assistant_text": assistant_text, **semantic,
                "actual_user_segment_status": (asr.get("actual_user_segment") or {}).get("status"),
                "t11_mono_ms": t11, "t14_mono_ms": t14, "t15_mono_ms": t15,
                "first_audio_proxy_ms": delta(t14, t11), "track_write_proxy_ms": delta(t15, t11),
                "actual_speaker_head": "unknown；T14/T15与played.wav均不是扬声器声学输出",
                "usage_priced_actual_cny": actual,
                "usage_priced_known_partial_cny": usage_cost.get("known_partial_cny"),
                "total_usage_reliable": usage_cost.get("total_usage_reliable"),
                "ledger_settled_cny": commit.get("est_cny", 0 if case_state.get("budget_abort") else None),
                "cost_source": commit.get("cost_source"), "restore_exit": case_state.get("restore_exit"),
                "failures": " | ".join(dict.fromkeys(failures)),
                "evidence_dir": str(directory),
            }
            if not row["run_lock"]:
                row.update(question_exact_normalized_match=None, answer_rule_relevance=None,
                           semantic_rule_pass=None, manual_semantic_review="not_tested_no_session")
            for model_name in ("sensevoice", "paraformer"):
                for prefix, indexed in (("user", user_models), ("kws", kws_models)):
                    model_row = indexed.get(model_name) or {}
                    for field in ("status", "transcript", "cer", "error"):
                        row["%s_%s_%s" % (prefix, model_name, field)] = model_row.get(field)
            rows.append(row)
            details.append({**row,
                            "all_cloud_turns": [{"turn": payload.get("turn"), "status": payload.get("status"),
                                                 "user_text": payload.get("user_text"),
                                                 "assistant_text": payload.get("assistant_text"),
                                                 "usage": payload.get("usage") or {}} for payload in payloads],
                            "timeline": timeline, "dual_asr": {"actual_user_segment": asr.get("models") or [],
                                                                "kws_input": (asr.get("kws_input") or {}).get("models") or []},
                            "usage_cost": usage_cost,
                            "run_result_path": str(directory / "run_result.json"),
                            "diagnostic_path": str(directory / "diagnostic.json")})
    per_config = [_matrix_group([row for row in rows if row["config_id"] == config["id"]], ("config_id", "model", "vad"))
                  for config in MATRIX_CONFIGS]
    per_model = [_matrix_group([row for row in rows if row["model"] == model], ("model",))
                 for model in dict.fromkeys(config["model"] for config in MATRIX_CONFIGS)]
    eligible = []
    for group in per_config:
        members = [row for row in rows if row["config_id"] == group["config_id"]]
        if (group["observed_session_n"] == 2 and group["pass_final_n"] == 2
                and group["question_match_n"] == 2 and group["semantic_rule_pass_n"] == 2
                and all((row["reconnect_attempts"] or 0) == 0 for row in members)):
            eligible.append(group)
    if not any(group["observed_session_n"] for group in per_model):
        if any("fixed_prompt" in row["failures"] for row in rows):
            basis = "0个实际云端会话；c1_a/c1_b/c2_a均fixed_prompt=false，c2_b停止时收尾，c3未规划；无模型/VAD对照证据"
        else:
            basis = "0个实际云端会话；六条均因驱动预留ID作用域错误在进网前中止，无任何模型/VAD对照证据"
        recommendation = {"candidate_config": None, "next_sensitive_parameter": None, "basis": basis,
                          "limits": "真实模型/VAD对照及离线双ASR均NOT TESTED；禁止从驱动失败推荐敏感参数"}
    elif eligible:
        candidate = min(eligible, key=lambda group: (group["first_audio_proxy_median_ms"] is None,
                                                    group["first_audio_proxy_median_ms"] or float("inf"),
                                                    group["conservative_ledger_settled_cny"]))
        if candidate["vad"] == "server_vad":
            parameter = {"name": "server_vad.silence_duration_ms", "current_ms": 600,
                         "next_candidates_ms": [400, 600, 800]}
        else:
            parameter = {"name": "smart_turn_v2.threshold", "current": "模型默认，未单独测定",
                         "next_candidates": [-0.2, 0.0, 0.2]}
        recommendation = {"candidate_config": candidate["config_id"],
                          "basis": "仅两条均满足严格单轮/问题匹配/显式回答规则的配置中，按首音代理中位数与账本成本排序",
                          "next_sensitive_parameter": parameter,
                          "limits": "n=2/配置，仅下一轮单变量候选；未测参数方向，不宣称长期、真人或全面最优"}
    else:
        recommendation = {"candidate_config": None, "next_sensitive_parameter": None,
                          "basis": "没有配置的两条样本同时满足严格单轮、问题匹配和显式回答规则；先处理失败，不据失败小样本调参",
                          "limits": "不宣称长期、真人或全面最优"}
    not_tested = ["真人语音与长期稳定性", "实际扬声器可闻播放头", "阈值/静音参数扫描", "人工听感与事实正确性"]
    if not any(row["run_lock"] for row in rows):
        not_tested[:0] = ["三配置双源真实模型/VAD对照（0实际会话）", "实际会话离线双ASR（无会话音频）"]
    incomplete = [row["run_name"] for row in rows if not row["run_lock"]]
    if incomplete and any(row["run_lock"] for row in rows):
        not_tested.insert(0, "未形成实际会话的案例：" + ",".join(incomplete))
    result = {"cloud_calls": 0, "analysis_only": True, "case_count": len(rows),
              "matrix_state_case_count": len(state.get("cases") or []),
              "actual_session_count": sum(row["run_lock"] for row in rows),
              "semantic_policy": "预先固定的文本对应规则；未做人工听感，规则通过不证明回答事实正确",
              "latency_policy": "首音代理=T14-T11；AudioTrack写入代理=T15-T11；实际可闻播放头unknown",
              "cost_policy": "usage完整才给实际估算；任一实际轮次缺usage则保留0.30元/会话保守账本，不记0元；每模型Audio计划n=4、Omni计划n=2，另列实际会话数",
              "per_config": per_config, "per_model": per_model,
              "preliminary_recommendation": recommendation,
              "not_tested": not_tested,
              "budget_after": P108Budget(LEDGER).status(), "cases": details}
    MATRIX_OUT.mkdir(parents=True, exist_ok=True)
    dataset.write_csv(MATRIX_OUT / "results.csv", rows)
    write_json(MATRIX_OUT / "results.json", result)
    summary = {key: result[key] for key in ("case_count", "matrix_state_case_count", "actual_session_count",
                                            "per_config", "per_model", "preliminary_recommendation",
                                            "not_tested", "budget_after")}
    summary["cases"] = [{key: row.get(key) for key in
                         ("run_name", "pass_final", "cloud_turn_count", "cloud_user_text", "assistant_text",
                          "semantic_rule_pass", "first_audio_proxy_ms", "track_write_proxy_ms", "played_s",
                          "usage_priced_actual_cny", "ledger_settled_cny", "failures")} for row in rows]
    write_json(MATRIX_OUT / "summary.json", summary)
    print(json.dumps(summary, ensure_ascii=False))
    return 0


def cmd_matrix_finalize_stop():
    """外部停止后的只读证据/账本收尾；只对无 run 锁的 active 预留执行 abort。"""
    state_path = MATRIX_OUT / "matrix_state.json"
    state = load_json(state_path)
    if not state:
        raise RuntimeError("matrix_state 不存在")
    finalized = []
    for case in state.get("cases") or []:
        run_lock = TOOLS / "output" / "p108" / case["run_name"] / "run_started.json"
        if case.get("status") != "reserved" or run_lock.exists():
            continue
        reservation_id = case["reserve_id"]
        case["budget_abort"] = P108Budget(LEDGER).abort(
            reservation_id, "R2重复fixed_prompt预备失败，外部停止且无run锁")
        case["status"] = "aborted_pre_network"
        case["error"] = "matrix_stopped_repeated_fixed_prompt_preparation_failure"
        case["run_result_exists"] = (TOOLS / "output" / "p108" / case["run_name"] / "run_result.json").is_file()
        finalized.append(reservation_id)
    observed = [case["run_name"] for case in state.get("cases") or []
                if ((load_json(TOOLS / "output" / "p108" / case["run_name"] / "configured.json", {}) or {})
                    .get("checks") or {}).get("fixed_prompt") is False]
    state["stopped_repeated_preparation_error"] = {
        "check": "fixed_prompt", "observed_run_names": observed,
        "reason": "连续三个案例fixed_prompt=false；按用户要求停止，未继续规划c3",
        "finalized_reservations": finalized, "cloud_sessions": 0}
    state["sessions_with_run_lock"] = sum(
        (TOOLS / "output" / "p108" / case["run_name"] / "run_started.json").is_file()
        for case in state.get("cases") or [])
    write_json(state_path, state)
    write_json(MATRIX_OUT / "stop.json", state["stopped_repeated_preparation_error"])
    print(json.dumps({"ok": True, "finalized": finalized,
                      "budget": P108Budget(LEDGER).status()}, ensure_ascii=False))
    return 0


def cmd_matrix_analyze():
    """按 matrix_state 逐条离线分析；无会话证据不伪造 ASR，失败不阻断其余案例。"""
    state = load_json(MATRIX_OUT / "matrix_state.json")
    if not state:
        raise RuntimeError("matrix_state 不存在，拒绝分析")
    results = []
    for case in state.get("cases") or []:
        run_name = case["run_name"]
        directory = TOOLS / "output" / "p108" / run_name
        row = {"run_name": run_name, "reserve_id": case.get("reserve_id")}
        if not (directory / "run_result.json").is_file() or not (directory / "diagnostic.json").is_file():
            row.update(status="not_tested", reason="run_result_or_diagnostic_missing")
            results.append(row)
            continue
        config = case["config"]
        activate_experiment(run_name, case["reserve_id"], config["model"], config["voice"],
                            config["vad"], case["source"], 0.30)
        try:
            cmd_analyze()
            row["status"] = "ok"
        except Exception as exc:
            row.update(status="error", error="%s: %s" % (type(exc).__name__, str(exc)[:1000]))
            write_json(directory / "analysis" / "driver_error.json", row)
        results.append(row)
        write_json(MATRIX_OUT / "analysis_index.json", {"cloud_calls": 0, "cases": results})
    write_json(MATRIX_OUT / "analysis_index.json", {"cloud_calls": 0, "cases": results})
    print(json.dumps({"cases": results}, ensure_ascii=False))
    return 0 if all(row["status"] in ("ok", "not_tested") for row in results) else 1


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-name", default="cloud_physical", help="独立证据目录；各目录均有不可重跑锁")
    parser.add_argument("--reserve-id", default="p108-6f8113d8fe6d486aa861e641d3af0d3b", help="既有预留 ID")
    parser.add_argument("--reserve-cny", type=float, default=0.60, choices=[0.30, 0.60])
    parser.add_argument("--source", choices=["a", "b"], default="a")
    parser.add_argument("--model", choices=[row["model"] for row in MATRIX_CONFIGS], default=MATRIX_CONFIGS[0]["model"])
    parser.add_argument("--voice", default="")
    parser.add_argument("--vad", choices=["smart_turn_v2", "server_vad"], default="smart_turn_v2")
    parser.add_argument("--matrix-attempt", choices=["r1", "r2", "r3"], default="r1", help="仅切换独立证据目录，不改变矩阵口径")
    sub = parser.add_subparsers(dest="command", required=True)
    for name in ("prepare", "check", "run", "analyze", "rootcause", "verify", "restore", "matrix", "matrix-finalize-stop", "matrix-analyze", "matrix-summary"):
        sub.add_parser(name)
    preflight_parser = sub.add_parser("preflight", help="仅配置/逐项回读/恢复；默认三配置，无reserve/run锁/真实会话")
    preflight_parser.add_argument("--config", choices=["all"] + [row["id"] for row in MATRIX_CONFIGS], default="all")
    sub.add_parser("c2-evidence", help="仅既有PCM的逐帧/T0-T15/GPU双ASR/Silero VAD分析")
    followup_parser = sub.add_parser("c2-followup", help="默认复测或证据门控的silence单变量，每次调用最多一条")
    followup_parser.add_argument("--stage", choices=["default", "silence"], default="default")
    followup_parser.add_argument("--silence-ms", type=int, default=None)
    args = parser.parse_args(argv)
    if args.command == "c2-evidence":
        return cmd_c2_evidence()
    if args.command == "c2-followup":
        return cmd_c2_followup(args.stage, args.silence_ms)
    if args.command == "preflight":
        return cmd_preflight(args.config)
    if args.command in ("matrix", "matrix-finalize-stop", "matrix-analyze", "matrix-summary"):
        activate_matrix_attempt(args.matrix_attempt)
    if args.command == "matrix":
        return cmd_matrix()
    if args.command == "matrix-finalize-stop":
        return cmd_matrix_finalize_stop()
    if args.command == "matrix-analyze":
        return cmd_matrix_analyze()
    if args.command == "matrix-summary":
        return cmd_matrix_summary()
    default_voice = "Tina" if args.model == MATRIX_CONFIGS[2]["model"] else "longanqian_v3.1"
    activate_experiment(args.run_name, args.reserve_id, args.model, args.voice or default_voice,
                        args.vad, args.source, args.reserve_cny)
    return {"prepare": cmd_prepare, "check": cmd_check, "run": cmd_run,
            "analyze": cmd_analyze, "rootcause": cmd_rootcause, "verify": cmd_verify,
            "restore": cmd_restore}[args.command]()


if __name__ == "__main__":
    raise SystemExit(main())
