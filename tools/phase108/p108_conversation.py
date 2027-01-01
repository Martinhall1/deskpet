#!/usr/bin/env python3
"""Phase 10.8 连续交流 A-F/H 第一轮真实物理测试；G(20轮)明确不测。

prepare/preflight 不预留、不播放、不建连。run 每次只执行一个场景，独立原子锁、0.70元预留，
进网失败不重试。输入只经小爱音箱空气传播到 vivo MIC；禁止 voice inject 数字注入。
"""
from __future__ import annotations

import argparse
import array
import json
import math
import re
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
from p920_accept import HttpAudio, lan_ip  # noqa: E402
import p108_dataset as dataset  # noqa: E402
import p108_cloud_physical as cloud  # noqa: E402
from p1080_budget import LEDGER, P108Budget  # noqa: E402
import p108_driver_core as core  # noqa: E402
from task_gate import TaskGate  # noqa: E402

OUT = TOOLS / "output" / "p108" / "conversation"
MATERIALS = OUT / "materials"
MANIFEST = OUT / "manifest.json"
PLAN = OUT / "plan.json"
SUITE_STATE = OUT / "suite_state.json"
PREFLIGHT = OUT / "preflight"
RAW = TOOLS / "output" / "raw"
DATA_WAV = TOOLS / "output" / "p108" / "dataset" / "wavs"
MODEL = "qwen-audio-3.1-realtime-flash"
VOICE = "longanqian_v3.1"
VAD = "smart_turn_v2"
RESERVE_CNY = 0.70
SUBTASK_CAP_CNY = 4.20
MAX_SESSIONS = 5
MAX_SOURCE_S = 6.0
MAX_REPLY_S = 10.0
MAX_WALL_S = 120.0
HTTP_PORT = 18818
SPEAKER_VOLUME = 45
SR = 16000
SCENARIOS = ("bc", "d", "e", "f", "h")
D_DEFS = (
    (300, "你觉得", "这个主意怎么样"),
    (600, "我想知道", "明天天气怎么样"),
    (1000, "请告诉我", "今天适合出门吗"),
    (1500, "我们明天去公园", "散步吧"),
)


def write_json(path: Path, value: object) -> None:
    cloud.write_json(path, value)


def load_json(path: Path, default=None):
    return cloud.load_json(path, default)


def read_pcm(path: Path) -> array.array:
    with wave.open(str(path), "rb") as handle:
        if (handle.getframerate(), handle.getnchannels(), handle.getsampwidth()) != (SR, 1, 2):
            raise RuntimeError("素材必须为16k单声道PCM16: %s" % path)
        samples = array.array("h")
        samples.frombytes(handle.readframes(handle.getnframes()))
    if sys.byteorder != "little":
        samples.byteswap()
    return samples


def write_pcm(path: Path, samples: array.array) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    values = array.array("h", samples)
    if sys.byteorder != "little":
        values.byteswap()
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(SR)
        handle.writeframes(values.tobytes())
    return path


def join_pcm(parts: list[array.array]) -> array.array:
    result = array.array("h")
    for part in parts:
        result.extend(part)
    return result


def step_spec(step_id: str, scenario: str, label: str, reference: str, source_id: str,
              trigger: str = "after_answer", expected_response: bool = True,
              target_delay_ms=None, expects_quiet: bool = False) -> dict:
    return {
        "id": step_id, "scenario": scenario, "label": label, "reference_text": reference,
        "source_id": source_id, "trigger": trigger, "expected_response": expected_response,
        "target_delay_ms": target_delay_ms, "expects_quiet": expects_quiet,
    }


def step_specs() -> list[dict]:
    rows = [
        step_spec("bc_00", "bc", "B0_wake_identity", "你是谁", "wake_identity", "wake"),
        step_spec("bc_01", "bc", "B1_immediate_why", "为什么", "feedback_05", target_delay_ms=0),
        step_spec("bc_02", "bc", "C_0ms_yes", "对", "feedback_01", target_delay_ms=0),
        step_spec("bc_03", "bc", "C_200ms_no", "不对", "feedback_02", target_delay_ms=200),
        step_spec("bc_04", "bc", "C_500ms_ok", "好的", "feedback_03", target_delay_ms=500),
        step_spec("bc_05", "bc", "C_1000ms_dont", "不要", "feedback_04", target_delay_ms=1000),
        step_spec("bc_06", "bc", "C_2000ms_then", "然后呢", "feedback_06", target_delay_ms=2000),
    ]
    for index, (pause_ms, first, second) in enumerate(D_DEFS):
        rows.append(step_spec("d_%02d" % index, "d", "D_%dms_internal_pause" % pause_ms,
                              first + second, "d_pause_%d" % pause_ms,
                              "wake" if index == 0 else "after_answer"))
    rows += [
        step_spec("e_00", "e", "E0_wake_capability", "你会做什么", "wake_capability", "wake"),
        step_spec("e_01", "e", "E1_close_during_playback", "别说了", "close_02",
                  "during_playback", expected_response=False, expects_quiet=True),
        step_spec("f_00", "f", "F0_wake_plan", "我们明天去公园散步吧", "wake_plan", "wake"),
    ]
    for index, source_id in enumerate(("feedback_01", "feedback_02", "feedback_03",
                                       "feedback_04", "feedback_05", "feedback_06"), 1):
        reference = {"feedback_01": "对", "feedback_02": "不对", "feedback_03": "好的",
                     "feedback_04": "不要", "feedback_05": "为什么", "feedback_06": "然后呢"}[source_id]
        rows.append(step_spec("f_%02d" % index, "f", "F%d_%s" % (index, reference), reference, source_id))
    rows.append(step_spec("h_00", "h", "H_hot_household_negative", "周末一起去公园走走吧",
                          "background_household_overlap_01", "direct_hot", expected_response=False))
    return rows


def prepare_materials(output=MATERIALS, manifest_path=MANIFEST) -> dict:
    """只在本机合成/拼接素材；D 的插入静音精确到 PCM 样本，不访问设备或云端。"""
    output = Path(output)
    output.mkdir(parents=True, exist_ok=True)
    rows = []
    cache = {}

    def existing(source_id: str) -> Path:
        path = DATA_WAV / (source_id + ".wav")
        if not path.is_file():
            raise RuntimeError("缺少既有素材: %s" % path)
        return path

    for spec in step_specs():
        source_id = spec["source_id"]
        pause = None
        if source_id.startswith("d_pause_"):
            pause_ms = int(source_id.rsplit("_", 1)[1])
            first, second = next((a, b) for ms, a, b in D_DEFS if ms == pause_ms)
            parts = []
            part_infos = []
            for tag, text in (("a", first), ("b", second)):
                part_id = "d_%d_%s" % (pause_ms, tag)
                part_path = output / (part_id + ".wav")
                if part_id not in cache:
                    definition = {"id": part_id, "reference_text": text, "tts_rate": 0}
                    info = dataset.synth(definition, part_path)
                    cache[part_id] = info
                parts.append(read_pcm(part_path))
                part_infos.append({"text": text, **cloud.wav_info(part_path)})
            silence = array.array("h", [0]) * int(SR * pause_ms // 1000)
            question = join_pcm([parts[0], silence, parts[1]])
            question_path = write_pcm(output / (source_id + "_question.wav"), question)
            source_parts = [read_pcm(existing("wake_nihao_normal"))] if spec["trigger"] == "wake" else []
            source_parts.append(question)
            full = join_pcm(source_parts)
            full_path = write_pcm(output / (spec["id"] + ".wav"), full)
            question_start = len(source_parts[0]) if spec["trigger"] == "wake" else 0
            pause_start = question_start + len(parts[0])
            pause = {
                "inserted_silence_ms": pause_ms, "inserted_silence_samples": len(silence),
                "pause_start_sample_in_full": pause_start,
                "pause_start_ms_in_full": round(pause_start * 1000 / SR, 6),
                "pause_start_sample_in_question": len(parts[0]),
                "question_parts": part_infos,
                "question_wav": str(question_path),
                "actual_zero_region_verified": all(value == 0 for value in full[pause_start:pause_start + len(silence)]),
            }
            mic_match_path = question_path
            full_reference = ("你好朵朵" if spec["trigger"] == "wake" else "") + spec["reference_text"]
        else:
            question_id = source_id.replace("wake_identity", "daily_identity_01").replace(
                "wake_capability", "daily_capability_01").replace("wake_plan", "daily_plan_01")
            question_path = existing(question_id)
            question = read_pcm(question_path)
            if source_id.startswith("wake_"):
                full = join_pcm([read_pcm(existing("wake_nihao_normal")), question])
            else:
                full = question
            full_path = write_pcm(output / (spec["id"] + ".wav"), full)
            mic_match_path = question_path
            full_reference = ("你好朵朵" if spec["trigger"] == "wake" else "") + spec["reference_text"]
        info = cloud.wav_info(full_path)
        if not 0 < info["duration_s"] <= MAX_SOURCE_S:
            raise RuntimeError("输入源超过6秒: %s %.6f" % (spec["id"], info["duration_s"]))
        row = dict(spec)
        row.update(path=str(full_path), full_reference_text=full_reference,
                   mic_match_path=str(mic_match_path), source=info, pause=pause,
                   sha256=info["sha256"], duration_s=info["duration_s"])
        rows.append(row)
    manifest = {
        "schema_version": 1, "phase": "10.8_continuous_A_to_F_H", "count": len(rows),
        "scenario_counts": {name: sum(row["scenario"] == name for row in rows) for name in SCENARIOS},
        "max_source_s": MAX_SOURCE_S, "digital_injection": False,
        "D_pause_policy": "两个独立离线SAPI分段之间插入指定数量的零采样；起止自然静音另行保留，不把插入值冒充完整声学沉默长度",
        "H_negative_policy": "热会话播放两人普通聊天混合源；无命令/唤醒词，未唤醒负样本只引用旧结果",
        "G_status": "NOT TESTED（用户明确不做20轮）", "rows": rows,
    }
    validate_manifest(manifest)
    write_json(Path(manifest_path), manifest)
    return manifest


def validate_manifest(manifest: dict) -> None:
    rows = manifest.get("rows") or []
    if len(rows) != 21 or {row["scenario"] for row in rows} != set(SCENARIOS):
        raise RuntimeError("连续交流必须为5会话/21段")
    if manifest.get("scenario_counts") != {"bc": 7, "d": 4, "e": 2, "f": 7, "h": 1}:
        raise RuntimeError("场景音频数映射错误")
    if any(row["duration_s"] <= 0 or row["duration_s"] > MAX_SOURCE_S for row in rows):
        raise RuntimeError("单段输入必须0~6秒")
    d_rows = [row for row in rows if row["scenario"] == "d"]
    if [row["pause"]["inserted_silence_ms"] for row in d_rows] != [300, 600, 1000, 1500]:
        raise RuntimeError("D停顿序列错误")
    for row in d_rows:
        pause = row["pause"]
        if pause["inserted_silence_samples"] != SR * pause["inserted_silence_ms"] // 1000:
            raise RuntimeError("D停顿样本数不精确")
        if pause["actual_zero_region_verified"] is not True:
            raise RuntimeError("D插入零采样区未验证")
        if not pause.get("question_parts") or len(pause["question_parts"]) != 2:
            raise RuntimeError("D必须保存分段文本与来源")
    if [row["target_delay_ms"] for row in rows if row["label"].startswith("C_")] != [0, 200, 500, 1000, 2000]:
        raise RuntimeError("C目标时序错误")
    if any("voice inject" in str(value) for row in rows for value in row.values()):
        raise RuntimeError("禁止数字注入")


def write_plan() -> dict:
    manifest = load_json(MANIFEST)
    if not manifest:
        raise RuntimeError("先执行 prepare")
    plan = {
        "scenarios": list(SCENARIOS), "real_session_limit": MAX_SESSIONS,
        "physical_audio_plan": len(manifest["rows"]), "reserve_per_session_cny": RESERVE_CNY,
        "planned_reserve_cny": round(RESERVE_CNY * MAX_SESSIONS, 2),
        "subtask_cap_settled_cny": SUBTASK_CAP_CNY,
        "fixed": {"model": MODEL, "voice": VOICE, "vad": VAD, "prompt_minimal": True,
                  "prompt_fixed": True, "wake_hint": False, "tools": False, "search": False,
                  "memory_write": False, "reconnect": 0},
        "per_session": {"max_wall_s": MAX_WALL_S, "max_reply_s": MAX_REPLY_S,
                        "follow_up_s": 15, "physical_mic": True},
        "A": "引用cloud_physical_fix1既有成功，不新增会话/费用",
        "G": "NOT TESTED（20轮不做）",
        "timing_policy": "C的0/200/500/1000/2000ms是调度目标；实际达成由手机raw MIC相关起点与播放结束/FOLLOW_UP锚点计算，命令时间不算0ms；未给容差不伪造通过",
    }
    write_json(PLAN, plan)
    return plan


def scenario_rows(scenario: str) -> list[dict]:
    manifest = load_json(MANIFEST)
    if not manifest:
        raise RuntimeError("先执行 prepare")
    if scenario not in SCENARIOS:
        raise RuntimeError("未知场景")
    validate_manifest(manifest)
    rows = [dict(row) for row in manifest["rows"] if row["scenario"] == scenario]
    for row in rows:
        if row["id"] == "bc_01" and row.get("target_delay_ms") is None:
            row["target_delay_ms"] = 0  # B与C0共用0ms目标；旧manifest不重写素材哈希
    return rows


def max_turns_for(scenario: str) -> int:
    expected = sum(row["expected_response"] for row in scenario_rows(scenario))
    return max(2, expected + 2)


def activate_run(scenario: str, run_label: str | None = None) -> Path:
    run_dir = OUT / (run_label or scenario)
    cloud.OUT = run_dir
    cloud.SOURCE = run_dir / "source.wav"
    cloud.PREPARE = run_dir / "prepare.json"
    cloud.CONFIGURED = run_dir / "configured.json"
    cloud.RUN_STARTED = run_dir / "run_started.json"
    cloud.RUN_RESULT = run_dir / "run_result.json"
    cloud.MODEL, cloud.VOICE, cloud.VAD_MODE = MODEL, VOICE, VAD
    cloud.VAD_SILENCE_MS = None
    cloud.RESERVE_CNY = RESERVE_CNY
    return run_dir


def collect_kws(adb, serial, run_dir: Path) -> dict:
    state = cloud.dbg(adb, serial, "capture kwsinput state", 20)
    if state.get("path") and state.get("saved"):
        cloud.pull(adb, serial, state["path"], run_dir / "kws_input.wav")
        state["local_wav"] = cloud.wav_info(run_dir / "kws_input.wav")
    return state


def stable_preflight_ok(state: dict) -> bool:
    stable = state.get("interrupt_mode") == "stable" and state.get("audio_profile") == "natural_mic"
    # halfDuplex在startSession才应用；IDLE/LOCAL_LISTENING中的旧值不能代表下一次会话。
    return bool(stable and (state.get("half_duplex") is True
                            or state.get("state") in ("IDLE", "LOCAL_LISTENING", "PRIVACY")))


def configure_for(adb, serial, scenario: str) -> dict:
    mode = cloud.dbg(adb, serial, "interrupt mode stable", 20)
    profile = cloud.dbg(adb, serial, "audio profile natural_mic", 20)
    result = cloud.configure(adb, serial, model=MODEL, voice=VOICE, vad=VAD,
                             max_turns=max_turns_for(scenario), max_session_sec=int(MAX_WALL_S))
    state = result.get("state") or {}
    result["checks"]["follow_up_15s"] = (result.get("cfg") or {}).get("follow_up") == 15 and state.get("follow_up_sec") == 15
    result["checks"]["quiet_initially_off"] = state.get("quiet_mode") is False
    result["checks"]["stable_half_duplex_physical"] = stable_preflight_ok(state)
    result["checks"]["stable_profile_writes"] = mode.get("ok") is True and profile.get("ok") is True
    result["half_duplex_preflight"] = {
        "observed_stale_or_active": state.get("half_duplex"), "observed_state": state.get("state"),
        "proof": "stable+natural_mic设置与VoiceSession.applyAudioMode静态证明；实际run poll另强制half_duplex=true"}
    result["ok"] = all(result["checks"].values())
    return result


def http_precheck(port: int, path: Path) -> dict:
    try:
        with urllib.request.urlopen("http://127.0.0.1:%d/%s" % (port, urllib.parse.quote(path.name)), timeout=8) as response:
            body = response.read()
            status = response.status
    except Exception as exc:
        return {"ok": False, "error": "%s: %s" % (type(exc).__name__, str(exc)[:200])}
    return {"ok": status == 200 and len(body) == path.stat().st_size,
            "status": status, "bytes": len(body), "src_bytes": path.stat().st_size}


def cmd_prepare() -> int:
    manifest = prepare_materials()
    plan = write_plan()
    print(json.dumps({"ok": True, "physical_audio": len(manifest["rows"]),
                      "scenario_counts": manifest["scenario_counts"], "plan": plan,
                      "cloud_calls": 0, "physical_playback": 0}, ensure_ascii=False))
    return 0


def cmd_preflight(scenario="all") -> int:
    selected = list(SCENARIOS) if scenario == "all" else [scenario]
    if any(name not in SCENARIOS for name in selected):
        raise RuntimeError("未知preflight场景")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    speaker = cloud.speaker()
    http = HttpAudio(str(MATERIALS), port=HTTP_PORT)
    http.start()
    rows = []
    try:
        for name in selected:
            run_dir = activate_run(name)
            snap = cloud.snapshot(adb, serial)
            row = {"scenario": name, "snapshot": snap, "speaker": speaker,
                   "sources": [], "cloud_calls": 0, "physical_playback": 0}
            try:
                for source in scenario_rows(name):
                    pre = http_precheck(HTTP_PORT, Path(source["path"]))
                    pre.update(id=source["id"], sha256=source["sha256"])
                    row["sources"].append(pre)
                if not all(item["ok"] for item in row["sources"]):
                    raise RuntimeError("本地HTTP素材预检失败")
                row["configuration"] = configure_for(adb, serial, name)
                row["ok"] = row["configuration"]["ok"]
            except Exception as exc:
                row.update(ok=False, error="%s: %s" % (type(exc).__name__, str(exc)[:500]))
            try:
                # preflight只恢复配置，不生成真实运行prepare/锁，也不访问预算。
                row["restore"] = cloud.restore_preflight(adb, serial, snap)
                row["ok"] = bool(row["ok"] and row["restore"].get("ok"))
            except Exception as exc:
                row["restore"] = {"ok": False, "error": str(exc)[:300]}
                row["ok"] = False
            rows.append(row)
            write_json(PREFLIGHT / (name + ".json"), row)
    finally:
        http.stop()
    result = {"ok": all(row.get("ok") for row in rows), "cases": [
        {"scenario": row["scenario"], "ok": row.get("ok"),
         "failed_checks": [key for key, value in ((row.get("configuration") or {}).get("checks") or {}).items() if value is False],
         "restore_ok": (row.get("restore") or {}).get("ok"), "error": row.get("error")}
        for row in rows], "cloud_calls": 0, "real_sessions": 0, "physical_playback": 0,
        "speaker_http_pulls": [hit for hit in http.hits if not str(hit.get("peer", "")).startswith("127.")],
        "reservations_created": 0}
    write_json(PREFLIGHT / "summary.json", result)
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["ok"] and not result["speaker_http_pulls"] else 2


def explicit_capture_terminal(export: dict, baseline_ids: set[str]) -> tuple[bool, list[dict]]:
    """诊断数据库中新session的ended_at是明确终止证据；瞬态LOCAL_LISTENING不算。"""
    rows = export.get("sessions") or []
    if not rows:
        return False, []
    latest = rows[0]
    sid = str(latest.get("id") or "")
    if not sid or sid in baseline_ids or not latest.get("ended_at"):
        return False, []
    return True, [{"session_id": sid, "started_at": latest.get("started_at"),
                   "ended_at": latest.get("ended_at"), "data_class": latest.get("data_class"),
                   "source": "capture_export_explicit_ended_at"}]


def kws_once_closed_without_session(state: dict) -> bool:
    return core.transient_stop_reason({"state": "LOCAL_LISTENING"}, False, "RUNNING", kws_once=state) is not None


def production_defect_poll_class(state: dict, expects_quiet: bool, enabled: bool) -> str | None:
    return core.production_defect_reason(state, "RUNNING" if enabled else "RESTORING", expects_quiet)


def extra_turn_defect(current_turns: int, turns_at_request: int, enabled: bool) -> str | None:
    if enabled and current_turns > turns_at_request + 1:
        return "production_defect_extra_or_self_voice_turn"
    return None


def answer_boundary(state: dict, previous_turns: int) -> bool:
    """只有本轮已落盘且真实播放结束后的FOLLOW_UP才可触发下一段；瞬态IDLE绝不算回答结束。"""
    return bool(int(state.get("turns") or 0) > previous_turns and state.get("state") == "FOLLOW_UP"
                and state.get("playing") is False and state.get("follow_up_awaiting_playback") is False
                and int(state.get("follow_up_start") or 0) > 0)


def timing_result(target_delay_ms, measured_delay_ms, onset_status="observed_candidate") -> dict:
    return core.timing_result(target_delay_ms, measured_delay_ms, onset_status)


def align_turns(steps: list[dict], turns: list[dict]) -> tuple[dict[str, int], list[int]]:
    """单调精确文本对齐；缺失不能导致后续问题错位，未匹配turn单列额外/自我语音候选。"""
    mapping, used = {}, set()
    payloads = [turn.get("payload") or {} for turn in turns]
    for step in steps:
        if not step["expected_response"] or step.get("physical_play_calls", 1) != 1:
            continue
        reference = dataset.normalize_text(step["reference_text"])
        found = None
        for index, payload in enumerate(payloads):
            if index in used:
                continue
            transcript = dataset.normalize_text(str(payload.get("user_text") or ""))
            if transcript == reference:
                found = index
                break
        if found is not None:
            mapping[step["id"]] = found
            used.add(found)
    return mapping, [index for index in range(len(turns)) if index not in used]


def budget_guard(status: dict, baseline_spent: float, new_reserve=RESERVE_CNY) -> None:
    subtask_committed = float(status["spent_cny"]) + float(status["reserved_cny"]) - baseline_spent
    if subtask_committed + new_reserve > SUBTASK_CAP_CNY + 1e-9:
        raise RuntimeError("本子任务4.20元硬停止")
    if status.get("active_reservations") and status.get("reserved_cny", 0) > 0:
        raise RuntimeError("存在其他活动预留，禁止并发真实会话")


def suite_state() -> dict:
    state = load_json(SUITE_STATE)
    if state:
        return state
    status = P108Budget(LEDGER).status()
    state = {"baseline_spent_cny": status["spent_cny"], "cases": [],
             "max_real_sessions": MAX_SESSIONS, "cap_settled_cny": SUBTASK_CAP_CNY}
    write_json(SUITE_STATE, state)
    return state


def finalize_reservation(reserve_id: str, run_dir: Path, result: dict) -> None:
    diagnostic = load_json(run_dir / "diagnostic.json", {}) or {}
    turns = diagnostic.get("turns") or []
    connected = bool(result.get("connected") or result.get("new_capture_sessions"))
    if not connected:
        result["budget_abort"] = P108Budget(LEDGER).abort(reserve_id, "明确未建连/未产生云端会话")
        return
    per_turn, actual_values = [], []
    for turn in turns:
        payload = turn.get("payload") or {}
        played_bytes = int((payload.get("playback") or {}).get("written_bytes") or 0)
        actual, detail = cloud.official_cost(payload.get("usage") or {}, played_bytes)
        per_turn.append({"actual_cny": actual, "detail": detail})
        if actual is not None:
            actual_values.append(actual)
    complete = bool(turns) and len(actual_values) == len(turns)
    actual = round(sum(actual_values), 9) if complete else None
    usage = {"per_turn": per_turn, "all_turns_usage_complete": complete,
             "note": "任一轮usage缺失/不可靠或零轮次均按整笔0.70保守结算"}
    result["budget_commit"] = P108Budget(LEDGER).commit(reserve_id, actual, usage)
    result["cost_detail"] = {"actual_cny": actual, "all_turns_usage_complete": complete, "per_turn": per_turn}


def cmd_run(scenario: str, run_label: str | None = None, campaign_id: str = "legacy") -> int:
    TaskGate(ROOT).authorize_from_env("cloud")
    if scenario not in SCENARIOS:
        raise RuntimeError("未知场景")
    if run_label is not None and not re.fullmatch(r"[a-z][a-z0-9_]{1,40}", run_label):
        raise RuntimeError("run_label格式无效")
    case_id = run_label or scenario
    preflight = load_json(PREFLIGHT / (scenario + ".json"))
    if not preflight or preflight.get("ok") is not True:
        raise RuntimeError("该场景设备preflight未通过，禁止进网")
    steps = scenario_rows(scenario)
    run_dir = activate_run(scenario, run_label)
    if cloud.RUN_STARTED.exists():
        raise RuntimeError("单次运行锁已存在，禁止重跑")
    ledger_path = globals().get("PLAN_REQUEST_LEDGER") or (OUT / ("request_ledger_%s.json" % campaign_id))
    request_ledger = core.PlanRequestLedger(ledger_path, campaign_id)
    duplicates = [step["id"] for step in steps if request_ledger.claimed(step["id"])]
    if duplicates:
        raise core.DuplicatePlanRequest("进网前发现同campaign计划ID已请求: " + ",".join(duplicates))
    state = suite_state()
    if sum(bool((OUT / row.get("run_label", row["scenario"]) / "run_started.json").is_file())
           for row in state["cases"]) >= MAX_SESSIONS:
        raise RuntimeError("最多%d个真实会话" % MAX_SESSIONS)
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    snapshot = cloud.snapshot(adb, serial)
    speaker_before = cloud.speaker()
    baseline_count = int((snapshot.get("capture") or {}).get("sessions") or 0)
    baseline_ids = cloud.new_session_ids(snapshot)
    run_dir.mkdir(parents=True, exist_ok=True)
    write_json(cloud.PREPARE, {"snapshot": snapshot, "speaker": speaker_before,
                              "scenario": scenario, "cloud_calls": 0, "physical_playback": 0})
    configuration = configure_for(adb, serial, scenario)
    configuration.update(cloud_calls=0, physical_playback=0)
    write_json(cloud.CONFIGURED, configuration)
    if not configuration["ok"]:
        raise RuntimeError("运行前配置校验失败: %s" % configuration["checks"])
    http = HttpAudio(str(MATERIALS), port=HTTP_PORT)
    http.start()
    result = {"ok": False, "scenario": scenario, "campaign_id": campaign_id,
              "request_ledger": str(ledger_path), "reserve_cny": RESERVE_CNY,
              "model": MODEL, "voice": VOICE, "vad": VAD, "steps": steps,
              "states": [], "physical_play_calls": 0, "attempted": False,
              "connected": False, "reconnect_attempts": 0, "cloud_calls": 0}
    reserve_id = None
    case = {"scenario": scenario, "run_label": case_id, "status": "planned", "network_attempted": False}
    started_mono = None
    deadline = None
    active_seen = False
    run_phase = "RUNNING"
    trackers = {}
    log_text = ""
    live_logcat = None
    live_handle = None
    try:
        for step in steps:
            pre = http_precheck(HTTP_PORT, Path(step["path"]))
            step["http_precheck"] = pre
            if not pre["ok"]:
                raise RuntimeError("HTTP本地预检失败，未播放: " + step["id"])
        volume = xc.mina("volume", did_tail=cloud.S12A, volume=SPEAKER_VOLUME, timeout=60)
        result["volume_set"] = volume
        if not volume.get("ok"):
            raise RuntimeError("音箱音量设置失败，未播放")
        budget_before = P108Budget(LEDGER).status()
        budget_guard(budget_before, float(state["baseline_spent_cny"]))
        input_s = round(sum(step["duration_s"] for step in steps), 6)
        output_s = round(MAX_REPLY_S * sum(step["expected_response"] for step in steps), 6)
        reserved = P108Budget(LEDGER).reserve(RESERVE_CNY, MODEL, input_s, output_s,
                                               "Phase10.8连续交流 " + case_id)
        reserve_id = reserved["id"]
        result.update(reserve_id=reserve_id, budget_before=budget_before,
                      reserved_input_audio_s=input_s, reserved_output_audio_s=output_s)
        case.update(reserve_id=reserve_id, reserve_cny=RESERVE_CNY, status="reserved")
        state["cases"] = [row for row in state["cases"] if row.get("run_label", row["scenario"]) != case_id] + [case]
        write_json(SUITE_STATE, state)
        # 从这里起任何播放/直接start都可能进网；原子锁存在即禁止同场景重跑。
        with cloud.RUN_STARTED.open("x", encoding="utf-8") as handle:
            json.dump({"ts": int(time.time() * 1000), "scenario": scenario,
                       "reserve_id": reserve_id, "source_sha256": [s["sha256"] for s in steps]}, handle,
                      ensure_ascii=False, indent=2)
        result["attempted"] = True
        case["network_attempted"] = True
        cloud.adb_run(adb, serial, ["logcat", "-c"], 20)
        live_path = RAW / ("p108_conversation_%s_logcat_live.txt" % case_id)
        live_path.parent.mkdir(parents=True, exist_ok=True)
        live_handle = live_path.open("wb")
        live_logcat = subprocess.Popen([adb, "-s", serial, "logcat", "-v", "threadtime"],
                                       stdout=live_handle, stderr=subprocess.STDOUT)
        if scenario != "h":
            armed = cloud.dbg(adb, serial, "capture kwsinput on", 20)
            result["kws_armed"] = armed
            if not armed.get("active"):
                raise RuntimeError("KWS一次性采集未能开启")
        result["privacy_off"] = cloud.dbg(adb, serial, "wake privacy off", 20)
        started_mono = time.monotonic()
        deadline = started_mono + MAX_WALL_S
        result["started_wall_ms"] = int(time.time() * 1000)

        def poll() -> dict:
            nonlocal active_seen
            now_wall = int(time.time() * 1000)
            reply = cloud.dbg(adb, serial, "voice state", 15)
            current = reply.get("session") or {}
            active_seen = active_seen or current.get("state") not in ("IDLE", "LOCAL_LISTENING", "PRIVACY", None)
            record = {"mono_s": round(time.monotonic() - started_mono, 3), "wall_ms": now_wall,
                      "state": current.get("state"), "turns": current.get("turns"),
                      "playing": current.get("playing"), "downlink_ms": current.get("downlink_ms"),
                      "follow_up_start": current.get("follow_up_start"),
                      "follow_up_age_ms": current.get("follow_up_age_ms"),
                      "playback_remaining_ms": current.get("playback_remaining_ms"),
                      "quiet_mode": current.get("quiet_mode")}
            if run_phase == "RUNNING" and globals().get("STOP_ON_PRODUCTION_DEFECT") and current.get("state") in (
                    "LISTENING", "SPEAKING", "FOLLOW_UP") and current.get("interrupt_mode") == "stable" \
                    and current.get("half_duplex") is not True:
                record["poll_class"] = "production_defect_stable_half_duplex_not_applied"
            defect = production_defect_poll_class(
                current, any(step["scenario"] == scenario and step.get("expects_quiet") for step in steps),
                bool(globals().get("STOP_ON_PRODUCTION_DEFECT")) and run_phase == "RUNNING")
            if defect:
                record["poll_class"] = defect
            if current.get("state") == "LOCAL_LISTENING" and not active_seen and scenario != "h":
                kws_once = cloud.dbg(adb, serial, "capture kwsinput state", 15)
                if kws_once_closed_without_session(kws_once):
                    record["poll_class"] = "wake_window_closed_without_session"
                    record["kws_once"] = {key: kws_once.get(key) for key in
                                          ("saved", "reason", "duration_ms", "bytes", "path")}
            if current.get("state") in ("IDLE", "LOCAL_LISTENING") and active_seen:
                terminal, lines = cloud.explicit_session_terminal(adb, serial)
                record["poll_class"] = cloud.classify_session_poll(current, active_seen, terminal)
                if terminal:
                    record["terminal_logs"] = lines
                else:
                    exported = cloud.dbg(adb, serial, "capture export 1", 20)
                    capture_terminal, capture_lines = explicit_capture_terminal(exported, baseline_ids)
                    if capture_terminal:
                        record["poll_class"] = "explicit_terminal"
                        record["terminal_capture"] = capture_lines
            result["states"].append(record)
            # 已完成done的上一回复若随后播放结束，保存真实end供B/C声学时延；不能归给尚未产生turn的下一请求。
            for tracked_id, tracked in trackers.items():
                tracked.observe_playback_end_only(current, time.monotonic() - started_mono)
                if tracked.play_end_mono_ms is not None:
                    tracked_step = next((step for step in steps if step["id"] == tracked_id), None)
                    if tracked_step is not None:
                        tracked_step["actual_play_end_mono_ms"] = tracked.play_end_mono_ms
            # downlink_ms为会话累计值；单回复上限只在wait_boundary的ReplyProgress中按请求基线计算。
            return current

        def expired() -> bool:
            return time.monotonic() >= deadline

        def play(step: dict, state_at_request: dict) -> None:
            nonlocal stop_steps
            try:
                request_ledger.claim(step["id"], case_id)
            except core.DuplicatePlanRequest as exc:
                step["status"] = "duplicate_plan_id_not_attempted"
                step["failure_reason"] = str(exc)
                step["algorithm_status"] = "NOT_TESTED"
                stop_steps = True
                return
            step["request_state"] = {key: state_at_request.get(key) for key in
                                     ("state", "turns", "playing", "follow_up_start", "follow_up_age_ms",
                                      "playback_close_active", "playback_close_fed_ms", "quiet_mode")}
            step["turns_at_request"] = int(state_at_request.get("turns") or 0)
            step["downlink_at_request_ms"] = float(state_at_request.get("downlink_ms") or 0)
            step["http_hit_start_index"] = len(http.hits)
            step["request_start_wall_ms"] = int(time.time() * 1000)
            step["request_start_mono_s"] = round(time.monotonic() - started_mono, 6)
            trackers[step["id"]] = core.ReplyProgress(
                step["turns_at_request"], step["downlink_at_request_ms"], step["request_start_mono_s"])
            url = "http://%s:%d/%s" % (lan_ip(), HTTP_PORT, urllib.parse.quote(Path(step["path"]).name))
            try:
                step["play_url_result"] = xc.mina("play_url", did_tail=cloud.S12A, url=url, timeout=60)
            except Exception as exc:
                step["play_url_error"] = "%s: %s" % (type(exc).__name__, str(exc)[:300])
            finally:
                result["physical_play_calls"] += 1
                step["physical_play_calls"] = 1
                step["request_end_wall_ms"] = int(time.time() * 1000)
                step["status"] = "physical_play_requested_no_retry"

        def response_done_status(previous: dict):
            # done必须来自云端诊断事件；turns/播放结束均不能冒充response.done。
            try:
                exported = cloud.dbg(adb, serial, "capture events 500", 20)
                start_wall = int(previous.get("request_start_wall_ms") or 0)
                return core.done_evidence_from_export(exported, start_wall)
            except Exception as exc:
                previous.setdefault("diagnostic_poll_errors", []).append(str(exc)[:200])
                return None

        def wait_boundary(previous: dict, next_step: dict | None = None) -> tuple[dict | None, dict]:
            tracker = trackers[previous["id"]]
            while not expired():
                current = poll()
                last = result["states"][-1]
                if str(last.get("poll_class") or "").startswith("production_defect_"):
                    return None, {"error": last["poll_class"], "production_defect": True}
                defect = extra_turn_defect(int(current.get("turns") or 0),
                                           int(previous.get("turns_at_request") or 0),
                                           bool(globals().get("STOP_ON_PRODUCTION_DEFECT")))
                if defect:
                    last["poll_class"] = defect
                    return None, {"error": defect, "production_defect": True}
                done_evidence = response_done_status(previous)
                progress = tracker.observe(current, time.monotonic() - started_mono,
                                           (done_evidence or {}).get("status"))
                previous["response_done_evidence"] = done_evidence
                previous["response_progress"] = dict(progress)
                if next_step and next_step.get("target_delay_ms") is not None \
                        and tracker.done_status == "completed" and current.get("playing") is True:
                    now_mono_ms = (time.monotonic() - started_mono) * 1000
                    if isinstance(current.get("playback_remaining_ms"), (int, float)) \
                            and float(current["playback_remaining_ms"]) > 0:
                        predicted_end = now_mono_ms + float(current["playback_remaining_ms"])
                    else:
                        prediction = core.estimate_play_end_from_pcm(
                            (done_evidence or {}).get("first_write_mono_ms"), tracker.audio_ms, now_mono_ms)
                        predicted_end = (prediction or {}).get("predicted_play_end_mono_ms")
                    if predicted_end is None:
                        # 缺T15/PCM证据不能提前发下一条，继续等待真实播放结束。
                        time.sleep(0.08)
                        continue
                    next_step["playback_end_estimate"] = prediction if 'prediction' in locals() else {
                        "source": "state_playback_remaining_ms", "not_actual_playback_end": True}
                    schedule = core.compensation_plan(predicted_end, next_step["target_delay_ms"], now_mono_ms)
                    next_step["schedule"] = schedule
                    return current, {"schedule": schedule, "predicted_play_end_mono_ms": predicted_end,
                                     "measurement": "response.done已完成；仅按预计剩余播放时间提前调度，实际达成仍以mic/播放结束计算"}
                if progress["complete"]:
                    previous["actual_play_end_mono_ms"] = tracker.play_end_mono_ms
                    return current, {"answer_end_mono_ms": tracker.play_end_mono_ms,
                                     "answer_end_wall_ms_estimate": int(time.time() * 1000) - int(current.get("follow_up_age_ms") or 0),
                                     "measurement": "response.done completed + AudioEngine onPlayEnd；不是HTTP请求时刻"}
                if progress["fail"]:
                    previous["status"] = "failed_" + progress["status"]
                    previous["failure_reason"] = progress["status"]
                    return None, {"error": progress["status"], "response_progress": progress}
                if result["states"][-1].get("poll_class") == "wake_window_closed_without_session":
                    previous["status"] = "failed_wake_window_closed_without_session"
                    return None, {"error": "wake_window_closed_without_session"}
                name = current.get("state")
                if name in ("IDLE", "LOCAL_LISTENING") and active_seen and result["states"][-1].get("poll_class") == "explicit_terminal":
                    previous["status"] = "failed_explicit_session_terminal_before_answer"
                    return None, {"error": "explicit_session_terminal_before_answer"}
                time.sleep(0.08)
            progress = tracker.status(time.monotonic() - started_mono, wall_expired=True)
            previous["status"] = "failed_response_boundary_timeout"
            previous["failure_reason"] = progress["status"]
            previous["response_progress"] = dict(progress)
            return None, {"error": "response_boundary_timeout", "response_progress": progress}

        def wait_playing(previous: dict) -> tuple[dict | None, dict]:
            while not expired():
                current = poll()
                if current.get("playing") is True and current.get("playback_close_active") is True and int(current.get("playback_close_fed_ms") or 0) >= 300:
                    return current, {"playing_anchor_observed": True}
                if answer_boundary(current, int(previous.get("turns_at_request") or 0)):
                    return current, {"playing_anchor_observed": False, "timing_not_met": True,
                                     "error": "回答已结束才获得触发机会，仍只播放一次并保留实际状态"}
                if current.get("state") in ("IDLE", "LOCAL_LISTENING") and active_seen and result["states"][-1].get("poll_class") == "explicit_terminal":
                    return None, {"error": "explicit_session_terminal_before_playback"}
                time.sleep(0.06)
            return None, {"error": "playing_anchor_not_observed_before_120s"}

        current = poll()
        previous = None
        stop_steps = False
        for index, step in enumerate(steps):
            if expired():
                step["status"] = "not_attempted_wall_limit"
                stop_steps = True
            if stop_steps:
                step.setdefault("status", "not_attempted_previous_failure")
                continue
            if step["trigger"] == "direct_hot":
                started = cloud.dbg(adb, serial, "voice start", 25)
                step["voice_start_result"] = started
                ready = False
                while not expired():
                    current = poll()
                    if current.get("state") in ("LISTENING", "FOLLOW_UP"):
                        ready = True
                        break
                    if current.get("state") in ("IDLE", "LOCAL_LISTENING") and active_seen and result["states"][-1].get("poll_class") == "explicit_terminal":
                        break
                    time.sleep(0.08)
                step["hot_session_ready"] = ready
                if not ready:
                    step["status"] = "hot_session_not_ready_no_retry"
                    stop_steps = True
                    continue
            elif step["trigger"] == "after_answer":
                current, anchor = wait_boundary(previous, step)
                step["answer_end_anchor"] = anchor
                if current is None:
                    step["status"] = "not_attempted_" + anchor["error"]
                    step["algorithm_status"] = "NOT_TESTED"
                    result["failure_reason"] = anchor["error"]
                    result["failed_step_id"] = previous["id"]
                    stop_steps = True
                    continue
                if step.get("target_delay_ms") is not None:
                    schedule = anchor.get("schedule")
                    if schedule is None and anchor.get("answer_end_mono_ms") is not None:
                        # 真实播放结束后的补偿只能取now，不能把已过去的时刻伪造成提前请求。
                        schedule = core.compensation_plan(
                            float(anchor["answer_end_mono_ms"]), int(step["target_delay_ms"]),
                            (time.monotonic() - started_mono) * 1000)
                        step["schedule"] = schedule
                    if schedule is not None:
                        step["scheduled_request_mono_ms"] = schedule["request_at_mono_ms"]
                        target_wall = int(time.time() * 1000) + max(0, round(
                            schedule["request_at_mono_ms"] - (time.monotonic() - started_mono) * 1000))
                        step["scheduled_request_wall_ms"] = target_wall
                        delay = target_wall / 1000.0 - time.time()
                        if delay > 0:
                            time.sleep(delay)
            elif step["trigger"] == "during_playback":
                current, anchor = wait_playing(previous)
                step["playing_anchor"] = anchor
                if current is None:
                    step["status"] = "not_attempted_" + anchor["error"]
                    stop_steps = True
                    continue
            play(step, current)
            if step["expected_response"]:
                previous = step

        if not stop_steps:
            if scenario == "e":
                while not expired():
                    current = poll()
                    if current.get("quiet_mode") is True:
                        result["quiet_observed"] = True
                        result["scenario_plan_completed"] = True
                        result["quiet_state"] = current
                        if not current.get("playing"):
                            break
                    if current.get("state") in ("IDLE", "LOCAL_LISTENING") and active_seen and result["states"][-1].get("poll_class") == "explicit_terminal":
                        break
                    time.sleep(0.1)
            elif scenario == "h":
                # 负样本需要有限无事件观察窗；这只是场景计划结束，不冒充会话自然终止。
                negative_deadline = time.monotonic() + 8.0
                result["negative_observation_s"] = 8.0
                result["scenario_plan_completed"] = True
                while time.monotonic() < negative_deadline and not expired():
                    current = poll()
                    if int(current.get("turns") or 0) > 0 or current.get("quiet_mode") is True:
                        result["negative_unexpected_event"] = True
                        break
                    time.sleep(0.12)
            elif previous is not None:
                current, anchor = wait_boundary(previous)
                result["final_answer_anchor"] = anchor
                result["scenario_plan_completed"] = current is not None
        result["stop_reason"] = ("wall_clock_120s" if expired() else
                                 "scenario_plan_complete_explicit_debug_stop" if result.get("scenario_plan_completed")
                                 else "scenario_failure_explicit_debug_stop")
    except Exception as exc:
        result["error"] = "%s: %s" % (type(exc).__name__, str(exc)[:600])
        case["error"] = result["error"]
    finally:
        run_phase = "RESTORING"
        result["run_phase"] = run_phase
        result["test_stop_reason"] = "explicit_test_cleanup_not_production_failure"
        result["wall_observed_s"] = round(time.monotonic() - started_mono, 3) if started_mono is not None else 0
        try:
            result["quiet_off_guard"] = cloud.dbg(adb, serial, "voice quiet off", 20)
            result["final_stops"] = [cloud.dbg(adb, serial, "voice stop", 20),
                                     cloud.dbg(adb, serial, "voice stop", 20)]
            result["privacy_guard"] = cloud.dbg(adb, serial, "wake privacy on", 20)
        except Exception as exc:
            result["stop_error"] = str(exc)[:300]
        try:
            if live_logcat is not None:
                live_logcat.terminate()
                try:
                    live_logcat.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    live_logcat.kill()
                    live_logcat.wait(timeout=5)
            if live_handle is not None:
                live_handle.flush()
                live_handle.close()
                live_handle = None
            log = cloud.adb_run(adb, serial, ["shell", "logcat", "-d", "-v", "threadtime"], 60)
            live_bytes = live_path.read_bytes() if live_logcat is not None and live_path.is_file() else b""
            raw_bytes = live_bytes + b"\n--- final logcat dump ---\n" + log.stdout
            log_text = raw_bytes.decode("utf-8", "replace")
            raw_path = RAW / ("p108_conversation_%s_logcat.txt" % case_id)
            raw_path.parent.mkdir(parents=True, exist_ok=True)
            raw_path.write_bytes(raw_bytes)
            (run_dir / "logcat_filtered.txt").write_text(cloud.filtered_log(log_text), encoding="utf-8")
            result["logcat_raw"] = str(raw_path)
            result["ws_open_count"] = len(re.findall(r"\bWS_OPEN\b", log_text))
            result["session_start_count"] = len(re.findall(r"\bSESSION_START\b", log_text))
            result["reconnect_attempts"] = len(re.findall(r"\bRECONNECT attempt=", log_text))
            result["cancel_ack_count"] = len(re.findall(r"\bCANCEL_ACK\b", log_text))
            result["server_error_count"] = len(re.findall(r"\bSERVER_ERROR\b", log_text))
            result["connected"] = bool(result["ws_open_count"] or result["session_start_count"])
        except Exception as exc:
            result["logcat_error"] = str(exc)[:300]
        try:
            capture = cloud.dbg(adb, serial, "capture state", 20)
            result["new_capture_sessions"] = max(0, int(capture.get("sessions") or 0) - baseline_count)
            if result["connected"] or result["new_capture_sessions"]:
                cloud.export_evidence(adb, serial, cloud.new_session_ids(snapshot), result)
            if scenario != "h":
                result["kws_input_state"] = collect_kws(adb, serial, run_dir)
                if (run_dir / "kws_input.wav").is_file():
                    result["kws_input"] = cloud.wav_info(run_dir / "kws_input.wav")
        except Exception as exc:
            result["export_error"] = "%s: %s" % (type(exc).__name__, str(exc)[:500])
        for step in steps:
            if "request_start_wall_ms" not in step:
                step["http_hits"] = []
                step["speaker_http_pulls"] = []
                continue
            start = int(step.get("http_hit_start_index") or 0)
            step["http_hits"] = list(http.hits[start:])
            step["speaker_http_pulls"] = [hit for hit in step["http_hits"]
                                          if not str(hit.get("peer", "")).startswith("127.")]
        result["http_hits"] = list(http.hits)
        result["speaker_http_pulls"] = [hit for hit in http.hits if not str(hit.get("peer", "")).startswith("127.")]
        try:
            result["speaker_volume_restore"] = xc.mina("volume", did_tail=cloud.S12A,
                                                          volume=int(speaker_before["volume"]), timeout=60)
        except Exception as exc:
            result["speaker_volume_restore_error"] = str(exc)[:200]
        http.stop()
        if reserve_id:
            try:
                finalize_reservation(reserve_id, run_dir, result)
            except Exception as exc:
                result["budget_error"] = "%s: %s" % (type(exc).__name__, str(exc)[:500])
        result["budget_after"] = P108Budget(LEDGER).status()
        diagnostic = load_json(run_dir / "diagnostic.json", {}) or {}
        result["cloud_turn_count"] = len(diagnostic.get("turns") or [])
        mapping, extra = align_turns(steps, diagnostic.get("turns") or [])
        result["turn_alignment"] = {"step_to_turn_index": mapping, "extra_turn_indices": extra}
        result["pass_preliminary"] = bool(result["attempted"] and not result.get("error") and not result.get("failure_reason")
                                          and result["reconnect_attempts"] == 0 and result["wall_observed_s"] <= MAX_WALL_S
                                          and result["physical_play_calls"] == len(steps)
                                          and all(step["speaker_http_pulls"] for step in steps))
        write_json(cloud.RUN_RESULT, result)
        try:
            case["restore_exit"] = cloud.cmd_restore()
        except Exception as exc:
            case["restore_error"] = str(exc)[:300]
        case["status"] = "completed" if result["pass_preliminary"] else "failed_no_retry"
        case["run_result_exists"] = cloud.RUN_RESULT.is_file()
        case["budget_after"] = result["budget_after"]
        state["cases"] = [row for row in state["cases"] if row.get("run_label", row["scenario"]) != case_id] + [case]
        write_json(SUITE_STATE, state)
    print(json.dumps({"scenario": scenario, "ok": result["pass_preliminary"],
                      "physical_play_calls": result["physical_play_calls"], "connected": result["connected"],
                      "cloud_turns": result.get("cloud_turn_count"), "stop_reason": result.get("stop_reason"),
                      "error": result.get("error"), "budget": result.get("budget_after"),
                      "evidence": str(run_dir)}, ensure_ascii=False))
    return 0 if result["pass_preliminary"] else 1


def cmd_collect_kws(scenario: str) -> int:
    run_dir = activate_run(scenario)
    if not cloud.RUN_STARTED.exists():
        raise RuntimeError("无单次运行锁，拒绝伪造KWS证据")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    state = collect_kws(adb, serial, run_dir)
    result = {"scenario": scenario, "kws": state, "cloud_calls": 0, "physical_playback": 0}
    write_json(run_dir / "kws_collect.json", result)
    print(json.dumps(result, ensure_ascii=False))
    return 0 if state.get("saved") and (run_dir / "kws_input.wav").is_file() else 1


def cmd_restore(scenario: str) -> int:
    if scenario not in SCENARIOS:
        raise RuntimeError("未知场景")
    activate_run(scenario)
    return cloud.cmd_restore()


def _np_audio(path: Path):
    import numpy as np

    samples = read_pcm(path)
    return np.asarray(samples, dtype=np.float32)


def _load_frames(path: Path) -> list[dict]:
    if not path.is_file():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def _wall_mono_offset(events: list[dict]):
    import numpy as np

    values = [float(row["ts"]) - float(row["data"].get("event_mono_ms")) for row in events
              if isinstance(row.get("ts"), (int, float))
              and isinstance(row.get("data", {}).get("event_mono_ms"), (int, float))]
    return float(np.median(values)) if values else None


def _frame_sample_at(frames: list[dict], mono_ms: float):
    candidates = [row for row in frames if isinstance(row.get("captured_mono_ms"), (int, float))
                  and isinstance(row.get("pcm_start_sample"), (int, float))]
    if not candidates:
        return None, None
    frame = min(candidates, key=lambda row: abs(float(row["captured_mono_ms"]) - mono_ms))
    sample = int(round(frame["pcm_start_sample"] + (mono_ms - frame["captured_mono_ms"]) * SR / 1000))
    return sample, frame


def locate_source_in_recording(step: dict, recording: Path, expected_wall_ms: int, destination: Path,
                               *, events=None, frames=None, recording_start_wall_ms=None) -> dict:
    """源WAV与手机录音做NCC；只在本次HTTP拉动邻域找起点，低分不伪造用户切分。"""
    import numpy as np
    from scipy import signal

    base = {"step_id": step["id"], "recording": str(recording), "segmentation_status": "unknown",
            "ncc_threshold": 0.25, "expected_wall_ms": expected_wall_ms}
    if not recording.is_file():
        base["reason"] = "recording_missing"
        return base
    source = _np_audio(Path(step["mic_match_path"]))
    mic = _np_audio(recording)
    if len(source) < 80 or len(mic) <= len(source):
        base["reason"] = "source_or_recording_too_short"
        return base
    frame = None
    offset = _wall_mono_offset(events or [])
    if recording_start_wall_ms is not None:
        center = int(round((expected_wall_ms - recording_start_wall_ms) * SR / 1000))
    else:
        if offset is None:
            base["reason"] = "wall_mono_offset_missing"
            return base
        expected_mono = expected_wall_ms - offset
        center, frame = _frame_sample_at(frames or [], expected_mono)
        if center is None:
            base["reason"] = "pcm_frame_timeline_missing"
            return base
        base["expected_mono_ms"] = expected_mono
    start = max(0, center - int(0.75 * SR))
    end = min(len(mic), center + int(5.0 * SR))
    search = mic[start:end]
    if len(search) <= len(source):
        base["reason"] = "http_neighborhood_shorter_than_source"
        return base
    src = source - float(source.mean())
    src_energy = float(np.dot(src, src))
    if src_energy <= 0:
        base["reason"] = "zero_source_energy"
        return base
    dots = signal.correlate(search, src, mode="valid", method="fft")
    ones = np.ones(len(src), dtype=np.float32)
    sums = signal.correlate(search, ones, mode="valid", method="fft")
    sums_sq = signal.correlate(search * search, ones, mode="valid", method="fft")
    energy = np.maximum(sums_sq - sums * sums / len(src), 0)
    denom = np.sqrt(np.maximum(energy * src_energy, 1e-12))
    ncc = np.divide(dots, denom, out=np.zeros_like(dots), where=denom > 1e-9)
    best = int(np.argmax(ncc))
    score = round(float(ncc[best]), 6)
    onset = start + best
    base.update(ncc=score, onset_sample=onset,
                search_start_sample=start, search_end_sample=end,
                match_source_duration_s=round(len(source) / SR, 6))
    if score < 0.25:
        base["reason"] = "ncc_below_0.25_do_not_claim_user_segment"
        return base
    if frame is not None:
        onset_mono = float(frame["captured_mono_ms"]) + (onset - frame["pcm_start_sample"]) * 1000 / SR
        base["onset_mono_ms"] = onset_mono
        base["onset_wall_ms_estimate"] = onset_mono + offset
    elif recording_start_wall_ms is not None:
        base["onset_wall_ms_estimate"] = recording_start_wall_ms + onset * 1000 / SR
    pre, post = int(0.1 * SR), int(0.25 * SR)
    crop = mic[max(0, onset - pre):min(len(mic), onset + len(source) + post)]
    destination.parent.mkdir(parents=True, exist_ok=True)
    write_pcm(destination, array.array("h", np.clip(crop, -32768, 32767).astype(np.int16).tolist()))
    base.update(segmentation_status="observed_candidate", crop_path=str(destination),
                crop_sha256=cloud.sha256(destination), crop_duration_s=round(len(crop) / SR, 6))
    return base


def _speaker_hit(step: dict):
    hits = [hit for hit in step.get("speaker_http_pulls", [])
            if not str(hit.get("peer", "")).startswith("127.") and hit.get("status") == 200]
    return hits[0] if hits else None


def prepare_analysis_segments() -> list[dict]:
    samples = []
    for scenario in SCENARIOS:
        run_dir = OUT / scenario
        run = load_json(run_dir / "run_result.json", {}) or {}
        diagnostic = load_json(run_dir / "diagnostic.json", {}) or {}
        events = cloud.event_rows(diagnostic)
        frames = _load_frames(run_dir / "frames.jsonl")
        kws_collect = load_json(run_dir / "kws_collect.json", {}) or {}
        kws_state = run.get("kws_input_state") or kws_collect.get("kws") or {}
        for step in run.get("steps") or []:
            if step.get("physical_play_calls") != 1:
                # BC早期版本未清空未播放步骤的预检hit；只在分析副本纠正，不改原始run_result。
                step["http_hits"] = []
                step["speaker_http_pulls"] = []
                step["acoustic_analysis"] = {"segmentation_status": "not_attempted",
                                             "reason": step.get("status", "physical_audio_not_played")}
                continue
            hit = _speaker_hit(step)
            if not hit:
                step["acoustic_analysis"] = {"segmentation_status": "unknown", "reason": "speaker_http_200_missing"}
                continue
            analysis_dir = run_dir / "analysis"
            if (run_dir / "raw.wav").is_file():
                located = locate_source_in_recording(
                    step, run_dir / "raw.wav", int(hit["ts"]), analysis_dir / (step["id"] + "_user.wav"),
                    events=events, frames=frames)
            else:
                located = locate_source_in_recording(
                    step, run_dir / "kws_input.wav", int(hit["ts"]), analysis_dir / (step["id"] + "_user.wav"),
                    recording_start_wall_ms=kws_state.get("started_at"))
            step["acoustic_analysis"] = located
            if located.get("segmentation_status") == "observed_candidate":
                samples.append({"id": step["id"], "scenario": scenario, "step_id": step["id"],
                                "path": located["crop_path"], "reference_text": step["reference_text"],
                                "segmentation": "ncc_candidate_exact_user_window", "sha256": located["crop_sha256"],
                                "duration_ms": round(located["crop_duration_s"] * 1000, 3)})
        if scenario != "h" and (run_dir / "kws_input.wav").is_file():
            first = (run.get("steps") or [{}])[0]
            samples.append({"id": scenario + "_kws_once_window", "scenario": scenario, "step_id": first.get("id"),
                            "path": str(run_dir / "kws_input.wav"),
                            "reference_text": first.get("full_reference_text") or first.get("reference_text") or "你好朵朵",
                            "segmentation": "whole_kws_once_window_not_exact_user_segment",
                            "sha256": cloud.sha256(run_dir / "kws_input.wav"),
                            "duration_ms": round(cloud.wav_info(run_dir / "kws_input.wav")["duration_s"] * 1000, 3)})
        write_json(run_dir / "analysis" / "steps_with_acoustics.json", run.get("steps") or [])
    return samples


def run_dual_asr(samples: list[dict], device="cuda") -> list[dict]:
    sys.path.insert(0, str(ROOT / "voice-analysis" / "src"))
    from voice_analysis.asr import MODELS, create_backend

    expected = []
    for sample in samples:
        for model in dataset.MODEL_NAMES:
            expected.append({key: sample[key] for key in ("id", "scenario", "step_id", "reference_text", "segmentation")} | {
                "model": model, "model_version": MODELS[model], "device": device,
                "path": sample["path"], "sha256": sample["sha256"], "duration_ms": sample["duration_ms"]})
    destination = OUT / "analysis"
    destination.mkdir(parents=True, exist_ok=True)
    cached = {(row.get("id"), row.get("model")): row for row in dataset.read_jsonl(destination / "dual_asr.jsonl")
              if row.get("status") == "ok"}
    all_rows = []
    for model in dataset.MODEL_NAMES:
        model_samples = [row for row in expected if row["model"] == model]
        pending = [row for row in model_samples if not (
            (row["id"], model) in cached and cached[(row["id"], model)].get("sha256") == row["sha256"]
            and cached[(row["id"], model)].get("device") == device
            and cached[(row["id"], model)].get("model_version") == row["model_version"])]
        backend = None
        init_error = None
        if pending:
            try:
                backend = create_backend(model, device)
            except Exception as exc:
                init_error = "%s: %s" % (type(exc).__name__, str(exc)[:500])
        for sample in model_samples:
            key = (sample["id"], model)
            if sample not in pending:
                row = dict(cached[key])
                row["cache_reused"] = True
            else:
                row = dict(sample)
                if backend is None:
                    row.update(status="not_tested", error=init_error, transcript=None, exact_match=None)
                else:
                    try:
                        result = backend.transcribe(Path(sample["path"]), sample["duration_ms"])
                        row.update(status="ok", transcript=result["text"], latency_ms=result["latency_ms"],
                                   rtf=result["rtf"], gpu_peak_allocated_mib=result.get("gpu_peak_allocated_mib"),
                                   **dataset.metrics(sample, result["text"]))
                    except Exception as exc:
                        row.update(status="error", error="%s: %s" % (type(exc).__name__, str(exc)[:500]),
                                   transcript=None, exact_match=None)
            all_rows.append(row)
            print(json.dumps({"event": "conversation_dual_asr", "model": model, "id": row["id"],
                              "status": row["status"], "cache_reused": row.get("cache_reused", False),
                              "transcript": row.get("transcript")}, ensure_ascii=False), flush=True)
        if backend is not None:
            backend.close()
    # 未能可靠切分的已播放音频必须有双模型unknown，不能用整段uplink转录补齐。
    sample_ids = {sample["id"] for sample in samples}
    for scenario in SCENARIOS:
        run = load_json(OUT / scenario / "run_result.json", {}) or {}
        analyzed_steps = load_json(OUT / scenario / "analysis" / "steps_with_acoustics.json", run.get("steps") or []) or []
        for step in analyzed_steps:
            if step.get("physical_play_calls") == 1 and step["id"] not in sample_ids:
                for model in dataset.MODEL_NAMES:
                    all_rows.append({"id": step["id"], "scenario": scenario, "step_id": step["id"], "model": model,
                                     "status": "unknown", "transcript": None, "exact_match": None,
                                     "reason": (step.get("acoustic_analysis") or {}).get("reason", "no_reliable_user_segment")})
    dataset.write_jsonl(destination / "dual_asr.jsonl", all_rows)
    return all_rows


def _turn_public(turn: dict) -> dict:
    payload = turn.get("payload") or {}
    return {"id": turn.get("id"), "started_at": turn.get("started_at"), "ended_at": turn.get("ended_at"),
            "user_text": payload.get("user_text"), "assistant_text": payload.get("assistant_text"),
            "response_id": payload.get("response_id"), "usage": payload.get("usage"),
            "playback": payload.get("playback"), "completed": payload.get("completed"),
            "memory_result": payload.get("memory_result"), "memory_written": payload.get("memory_written")}


def event_turn_groups(events: list[dict], turns: list[dict]) -> dict:
    preamble, groups, current = [], [], None
    for event in events:
        if event["name"] == "T0_SPEECH_STARTED":
            current = {"event_ordinal": len(groups) + 1,
                       "cloud_turn_id": turns[len(groups)].get("id") if len(groups) < len(turns) else None,
                       "events": []}
            groups.append(current)
        (current["events"] if current is not None else preamble).append(event)
    for group in groups:
        group["timeline_observed"] = sorted({row["name"] for row in group["events"] if row.get("name")})
    return {"session_preamble": preamble, "turn_groups": groups,
            "cloud_turn_without_t0": max(0, len(turns) - len(groups))}


def _reply_s(turn: dict):
    playback = ((turn.get("payload") or {}).get("playback") or {})
    written = playback.get("written_bytes")
    return round(written / 48000.0, 6) if isinstance(written, (int, float)) else None


def _played_end_for_turn(run: dict, turn_index: int):
    for state in run.get("states") or []:
        if int(state.get("turns") or 0) > turn_index and int(state.get("follow_up_start") or 0) > 0:
            return state["follow_up_start"]
    return None


def analyze_scenario(scenario: str, asr_rows: list[dict]) -> dict:
    run_dir = OUT / scenario
    run = load_json(run_dir / "run_result.json", {}) or {}
    kws_collect = load_json(run_dir / "kws_collect.json", {}) or {}
    diagnostic = load_json(run_dir / "diagnostic.json", {}) or {}
    turns = diagnostic.get("turns") or []
    events = cloud.event_rows(diagnostic)
    grouped_events = event_turn_groups(events, turns)
    steps = load_json(run_dir / "analysis" / "steps_with_acoustics.json", run.get("steps") or []) or []
    mapping, extra = align_turns(steps, turns)
    step_results = []
    for step in steps:
        played = step.get("physical_play_calls") == 1
        turn_index = mapping.get(step["id"])
        turn = turns[turn_index] if turn_index is not None else None
        public = _turn_public(turn) if turn else None
        event_group = grouped_events["turn_groups"][turn_index] if turn_index is not None and turn_index < len(grouped_events["turn_groups"]) else None
        if event_group is None and scenario == "h" and grouped_events["turn_groups"]:
            event_group = grouped_events["turn_groups"][0]
        acoustic = step.get("acoustic_analysis") or {}
        t11 = next((row["data"].get("event_mono_ms") for row in (event_group or {}).get("events", [])
                    if row["name"] == "T11_SPEECH_STOPPED"), None)
        onset = acoustic.get("onset_mono_ms")
        if played and onset is not None and t11 is not None and acoustic.get("match_source_duration_s") is not None:
            expected_end = onset + acoustic["match_source_duration_s"] * 1000
            vad = {"status": "measured", "t11_mono_ms": t11, "source_expected_end_mono_ms": expected_end,
                   "premature_stop": bool(t11 < expected_end - 20),
                   "note": "20ms仅为20ms采集帧分辨率，不是用户验收容差"}
        elif played:
            vad = {"status": "unknown", "premature_stop": None,
                   "reason": "NCC起点或同轮T11缺失，不能推断过早/正常判停"}
        else:
            vad = {"status": "not_tested", "premature_stop": None}
        result = {"id": step["id"], "label": step["label"], "reference_text": step["reference_text"],
                  "target_delay_ms": step.get("target_delay_ms"), "pause": step.get("pause"),
                  "planned": True, "physical_played": played, "play_status": step.get("status"),
                  "expected_response": step["expected_response"],
                  "speaker_http_200": bool(_speaker_hit(step)), "cloud_turn_index": turn_index,
                  "cloud": public, "acoustic": step.get("acoustic_analysis"),
                  "asr": [row for row in asr_rows if row.get("step_id") == step["id"] and row["id"] == step["id"]],
                  "first_sentence_complete_cloud": (bool(public and dataset.normalize_text(public.get("user_text") or "")
                                                        == dataset.normalize_text(step["reference_text"])) if played else None),
                  "algorithm_status": core.classify_not_attempted(step.get("status")),
                  "vad_boundary": vad,
                  "needs_rewake_inferred": bool(step.get("explicit_rewake_required") is True),
                  "not_attempted_upstream": bool(not played)}
        if step.get("target_delay_ms") is not None:
            if not played:
                result["timing"] = {"timing_status": "not_tested_upstream_session_ended",
                                    "target_delay_ms": step["target_delay_ms"]}
            else:
                anchor = (step.get("answer_end_anchor") or {}).get("answer_end_mono_ms")
                onset = (step.get("acoustic_analysis") or {}).get("onset_mono_ms")
                measured = round(onset - anchor, 3) if onset is not None and anchor is not None else None
                result["timing"] = {"target_delay_ms": step["target_delay_ms"], "measured_delay_ms": measured,
                                    "played_end_mono_ms": anchor,
                                    **timing_result(step["target_delay_ms"], measured,
                                                    (step.get("acoustic_analysis") or {}).get("segmentation_status", "unknown"))}
        if scenario == "e" and step["id"] == "e_01":
            end = _played_end_for_turn(run, 0)
            onset = (step.get("acoustic_analysis") or {}).get("onset_mono_ms")
            actual = round(onset - end, 3) if onset is not None and end is not None else None
            result["close_playback_timing"] = {
                "played_end_mono_ms": end, "actual_user_minus_played_end_ms": actual,
                "status": "unknown" if actual is None else ("during_playback" if actual < 0 else "timing_not_met_after_playback"),
                "request_state_playing": (step.get("request_state") or {}).get("playing"),
                "request_state_close_active": (step.get("request_state") or {}).get("playback_close_active")}
        step_results.append(result)
    mapped_ids = set(mapping)
    played_expected = [step for step in steps if step.get("physical_play_calls") == 1 and step["expected_response"]]
    unexpected_quiet = any(state.get("quiet_mode") is True for state in run.get("states") or []) and scenario != "e"
    reply_durations = [_reply_s(turn) for turn in turns]
    session = diagnostic.get("session") or {}
    meta = {}
    if session.get("meta_json"):
        try:
            meta = json.loads(session["meta_json"])
        except ValueError:
            pass
    result = {
        "scenario": scenario, "run_lock_exists": (run_dir / "run_started.json").is_file(),
        "new_capture_sessions": run.get("new_capture_sessions"), "session_id": session.get("id"),
        "cloud_connected_evidence": bool(run.get("new_capture_sessions") or run.get("connected")),
        "physical_played": sum(step["physical_played"] for step in step_results),
        "physical_planned": len(steps), "physical_not_played": sum(not step["physical_played"] for step in step_results),
        "cloud_turns_observed": len(turns), "cloud_turns": [_turn_public(turn) for turn in turns],
        "turn_alignment": {"step_to_turn_index": mapping, "extra_turn_indices": extra},
        "first_sentence_complete": {"passed": sum(step["first_sentence_complete_cloud"] is True for step in step_results),
                                    "tested": len(played_expected),
                                    "planned": sum(step["expected_response"] for step in steps)},
        "extra_or_duplicate_turns": len(extra) if scenario not in ("h",) else 0,
        "not_tested_ids": [step["id"] for step in step_results if step["algorithm_status"] == "NOT_TESTED"],
        "algorithm_failure_ids": [step["id"] for step in step_results
                                  if step["physical_played"] and step["expected_response"]
                                  and step["first_sentence_complete_cloud"] is False],
        "followup_audio_not_played_due_upstream": sum(step["not_attempted_upstream"] for step in step_results),
        "requires_rewake_inferred": sum(step["needs_rewake_inferred"] for step in step_results),
        "requires_rewake_note": "not_attempted不等于需重唤醒；只有明确LOCAL_LISTENING/重唤醒事件才计入",
        "unexpected_quiet": unexpected_quiet, "quiet_observed": bool(run.get("quiet_observed")),
        "reconnect_attempts": run.get("reconnect_attempts"), "wall_observed_s": run.get("wall_observed_s"),
        "run_error": run.get("error"), "stop_reason": run.get("stop_reason"),
        "reply_audio_s": reply_durations,
        "reply_over_10s": sum(value is not None and value > MAX_REPLY_S for value in reply_durations),
        "vad_boundary": {"observed_premature": sum(step["vad_boundary"].get("premature_stop") is True for step in step_results),
                         "measured": sum(step["vad_boundary"].get("status") == "measured" for step in step_results),
                         "unknown": sum(step["vad_boundary"].get("status") == "unknown" for step in step_results)},
        "audio_evidence": run.get("audio") or {}, "kws_input": run.get("kws_input") or kws_collect.get("kws", {}).get("local_wav"),
        "kws_dual_asr": [row for row in asr_rows if row.get("id") == scenario + "_kws_once_window"],
        "usage_cost": run.get("cost_detail"), "budget_commit": run.get("budget_commit"),
        "budget_abort": run.get("budget_abort"), "budget_after": run.get("budget_after"),
        "restore_exit": (load_json(run_dir / "restore.json", {}) or {}).get("ok"),
        "configuration": {"model": meta.get("model"), "voice": meta.get("voice"), "vad_silence_ms": meta.get("vad_silence_ms"),
                          "follow_up_sec": meta.get("follow_up_sec"), "tools_enabled": meta.get("tools_enabled"),
                          "reconnect_attempts": run.get("reconnect_attempts")},
        "steps": step_results,
        "G_status": "NOT TESTED" if scenario == "g" else None,
    }
    if scenario == "bc":
        result["B_immediate_followup_success"] = int(mapping.get("bc_01") is not None)
        result["C_timing_counts"] = {"planned": 5, "physically_tested": sum(step["physical_played"] and step.get("target_delay_ms") is not None
                                                                         for step in step_results),
                                     "timing_not_met": sum((step.get("timing") or {}).get("timing_not_met") is True
                                                          for step in step_results)}
    if scenario == "d":
        result["D_pause_results"] = [{"label": step["label"], "inserted_silence_ms": step.get("pause", {}).get("inserted_silence_ms"),
                                      "physical_played": step["physical_played"], "cloud_turn_index": step["cloud_turn_index"]}
                                     for step in step_results]
    if scenario == "e":
        result["E_quiet_success"] = int(bool(run.get("quiet_observed")))
    if scenario == "f":
        result["F_short_reply_success"] = sum(mapping.get("f_%02d" % index) is not None for index in range(1, 7))
        result["F_short_reply_planned"] = 6
    if scenario == "h":
        result["H_unwanted_hot_response"] = len(turns)
        result["H_negative_pass"] = not turns and not any(state.get("quiet_mode") for state in run.get("states") or [])
        result["H_interpretation"] = "无命令两人普通聊天在热会话中只要产生turn即计误插话；与未唤醒KWS负样本分开"
    write_json(run_dir / "analysis" / "t0_t15.json", {"session_id": session.get("id"),
                                                        "events": events, **grouped_events})
    write_json(run_dir / "analysis" / "summary.json", result)
    return result


def cmd_analyze(device="cuda") -> int:
    samples = prepare_analysis_segments()
    write_json(OUT / "analysis" / "segments.json", samples)
    asr_rows = run_dual_asr(samples, device)
    cases = [analyze_scenario(scenario, asr_rows) for scenario in SCENARIOS]
    baseline = (load_json(SUITE_STATE, {}) or {}).get("baseline_spent_cny", 0)
    final_status = P108Budget(LEDGER).status()
    planned_followups = 15
    total_played = sum(case["physical_played"] for case in cases)
    expected_played = sum(case["first_sentence_complete"]["tested"] for case in cases)
    exact_cloud = sum(case["first_sentence_complete"]["passed"] for case in cases)
    old_negative = []
    for name in ("20261231_033730_final_phone7_negative_speech", "20261231_033916_final_phone7_background_news"):
        path = TOOLS / "output" / "p108" / "close_physical" / name / "summary.json"
        old = load_json(path, {}) or {}
        old_negative.append({"path": str(path), "scenario": old.get("scenario"), "paid_api": old.get("paid_api"),
                             "pass_count": old.get("pass_count"), "requested": old.get("requested"),
                             "scope": "旧物理播放KWS负样本；非本轮热会话，不与H混算"})
    a_old = load_json(TOOLS / "output" / "p108" / "cloud_physical_fix1" / "analysis" / "summary.json", {}) or {}
    summary = {
        "phase": "10.8_continuous_A_to_F_H", "overall_pass": False,
        "A_reference": {"path": "tools/output/p108/cloud_physical_fix1/analysis/summary.json",
                        "pass_final": a_old.get("pass_final"), "new_cost": 0.0},
        "G_status": "NOT TESTED（20轮按用户要求不做）",
        "scenario_results": {case["scenario"]: {
            "physical": "%d/%d" % (case["physical_played"], case["physical_planned"]),
            "cloud_turns": case["cloud_turns_observed"],
            "first_sentence_complete": case["first_sentence_complete"],
            "extra_or_duplicate_turns": case["extra_or_duplicate_turns"],
            "unexpected_quiet": case["unexpected_quiet"], "quiet_observed": case["quiet_observed"],
            "reply_over_10s": case["reply_over_10s"], "restore_ok": case["restore_exit"],
            "pass": False} for case in cases},
        "totals": {"scenario_attempts": len(cases), "cloud_sessions": sum(bool(case["new_capture_sessions"]) for case in cases),
                   "physical_audio_played": total_played, "physical_audio_planned": 21,
                   "physical_audio_not_played": 21 - total_played,
                   "first_sentence_complete_cloud": {"passed": exact_cloud, "tested": expected_played},
                   "valid_detection": {"passed": exact_cloud, "tested": total_played,
                                       "note": "只计预期问题的完整云端转录；H误插话与E未命中quiet不算有效"},
                   "followup_planned": planned_followups,
                   "followup_audio_not_played_due_upstream": sum(case["followup_audio_not_played_due_upstream"] for case in cases),
                   "requires_rewake_inferred": sum(case["requires_rewake_inferred"] for case in cases),
                   "extra_or_duplicate_turns": sum(case["extra_or_duplicate_turns"] for case in cases),
                   "unwanted_hot_negative_responses": sum(case.get("H_unwanted_hot_response", 0) for case in cases),
                   "unexpected_quiet_sessions": sum(case["unexpected_quiet"] for case in cases),
                   "premature_vad_stop": {
                       "observed": sum(case["vad_boundary"]["observed_premature"] for case in cases),
                       "measured": sum(case["vad_boundary"]["measured"] for case in cases),
                       "unknown": sum(case["vad_boundary"]["unknown"] for case in cases),
                       "note": "只对有NCC源起点且同轮T11的物理音频判定；缺失不推断过早判停"},
                   "irrelevant_answers": {"definite_undesired": sum(case["extra_or_duplicate_turns"] for case in cases)
                                                                 + sum(case.get("H_unwanted_hot_response", 0) for case in cases),
                                          "semantic_unknown": "其余短回复未执行，已执行身份/能力回答未判无关"},
                   "E_quiet_success": next(case["E_quiet_success"] for case in cases if case["scenario"] == "e"),
                   "F_short_reply_success": next(case["F_short_reply_success"] for case in cases if case["scenario"] == "f"),
                   "C_physical_timing_tested": next(case["C_timing_counts"]["physically_tested"] for case in cases if case["scenario"] == "bc")},
        "budget": {"baseline_spent_cny": baseline, "final_spent_cny": final_status["spent_cny"],
                   "subtask_new_settled_cny": round(final_status["spent_cny"] - baseline, 9),
                   "reserved_cny": final_status["reserved_cny"], "active_reservations": final_status["active_reservations"],
                   "cap_settled_cny": SUBTASK_CAP_CNY,
                   "within_cap": final_status["spent_cny"] - baseline <= SUBTASK_CAP_CNY + 1e-9},
        "old_unwoken_negative_references": old_negative,
        "dual_asr": {"path": "tools/output/p108/conversation/analysis/dual_asr.jsonl",
                     "models": list(dataset.MODEL_NAMES), "device": device,
                     "reliable_user_segments": sum(sample["segmentation"] == "ncc_candidate_exact_user_window" for sample in samples),
                     "whole_kws_windows_not_exact_segments": sum(sample["segmentation"] != "ncc_candidate_exact_user_window" for sample in samples),
                     "unknown_policy": "NCC<0.25或缺raw/timeline时不伪造用户段"},
        "minimal_repair_suggestions": {
            "BC": "先复盘非预期quiet的播放关闭候选及第二路自我语音；确认实际播放结束事件后再谈B/C时序，禁止为提高通过率改阈值",
            "D/F": "用一次性KWS录音双ASR和源起点核对唤醒词是否完整到达；未唤醒时不进入云端VAD归因",
            "E": "先以raw MIC源起点对播放头终点判定是否真在播放中，再查播放关闭候选/命中链；请求时playing=true不等于声学到达时仍播放",
            "H": "热会话对普通两人聊天产生回复，需单独评审热会话是否应接所有语音；不得与未唤醒KWS负样本混为一谈"},
        "cases": cases,
    }
    write_json(OUT / "analysis" / "summary.json", summary)
    print(json.dumps({"overall_pass": False, "physical_played": total_played, "physical_planned": 21,
                      "cloud_sessions": summary["totals"]["cloud_sessions"], "new_settled_cny": summary["budget"]["subtask_new_settled_cny"],
                      "within_cap": summary["budget"]["within_cap"], "A_pass": a_old.get("pass_final"),
                      "B_followup": next(case["B_immediate_followup_success"] for case in cases if case["scenario"] == "bc"),
                      "C_tested": summary["totals"]["C_physical_timing_tested"],
                      "E_quiet": summary["totals"]["E_quiet_success"], "F_short": summary["totals"]["F_short_reply_success"],
                      "H_unwanted": summary["totals"]["unwanted_hot_negative_responses"],
                      "evidence": str(OUT / "analysis" / "summary.json")}, ensure_ascii=False))
    return 1


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("prepare", help="离线生成21段manifest/D精确停顿素材，无设备/云端")
    pre = sub.add_parser("preflight", help="设备配置/素材/音箱零云端预检并恢复")
    pre.add_argument("--scenario", choices=["all"] + list(SCENARIOS), default="all")
    run = sub.add_parser("run", help="单场景一次性真实物理会话，0.70元预留")
    run.add_argument("--scenario", choices=list(SCENARIOS), required=True)
    analyze = sub.add_parser("analyze", help="离线raw/KWS相关定位、双GPU ASR、逐轮事件/费用汇总")
    analyze.add_argument("--device", default="cuda", help="ASR设备，默认cuda；失败不伪报CPU/GPU实测")
    collect = sub.add_parser("collect-kws", help="仅补拉已结束场景的一次性KWS证据，不进网/不播放")
    collect.add_argument("--scenario", choices=list(SCENARIOS), required=True)
    restore = sub.add_parser("restore", help="按该场景prepare快照恢复")
    restore.add_argument("--scenario", choices=list(SCENARIOS), required=True)
    args = parser.parse_args(argv)
    if args.command == "prepare":
        return cmd_prepare()
    if args.command == "preflight":
        return cmd_preflight(args.scenario)
    if args.command == "run":
        return cmd_run(args.scenario)
    if args.command == "analyze":
        return cmd_analyze(args.device)
    if args.command == "collect-kws":
        return cmd_collect_kws(args.scenario)
    return cmd_restore(args.scenario)


if __name__ == "__main__":
    raise SystemExit(main())
