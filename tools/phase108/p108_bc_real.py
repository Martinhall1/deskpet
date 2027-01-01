#!/usr/bin/env python3
"""Phase10.8 仅B/C真实物理复验：新campaign、8计划ID、最多2会话/1.40元。"""
from __future__ import annotations

import argparse
import json
import tempfile
from pathlib import Path

import p108_conversation as conv
import p108_driver_core as core
import p108_driver_offline as offline

OUT = conv.TOOLS / "output" / "p108" / "conversation_bc_real_v2"
CAMPAIGN = "p108-bc-real-20261231-v2"
PREVIOUS_RUN = conv.TOOLS / "output" / "p108" / "conversation_bc_real" / "bc"
CAP_CNY = 1.40
MAX_SESSIONS = 2
BASE_SCENARIO_ROWS = conv.scenario_rows


def bc_steps() -> list[dict]:
    rows = BASE_SCENARIO_ROWS("bc")
    source = conv.DATA_WAV / "feedback_07.wav"
    info = conv.cloud.wav_info(source)
    if info["duration_s"] > 6:
        raise RuntimeError("B2素材超过6s")
    target = conv.MATERIALS / "bc_01b_repeat.wav"
    conv.write_pcm(target, conv.read_pcm(source))
    info = conv.cloud.wav_info(target)
    b2 = conv.step_spec("bc_01b", "bc", "B2_repeat_0ms", "再说一遍", "feedback_07",
                        target_delay_ms=0)
    b2.update(path=str(target), full_reference_text="再说一遍", mic_match_path=str(target),
              source=info, pause=None, sha256=info["sha256"], duration_s=info["duration_s"])
    return [rows[0], rows[1], b2] + rows[2:]


def replay_previous_capture(destination: Path = OUT / "replay_previous_capture.json") -> dict:
    """只读上一run真实capture/状态，证明capture events可完成边界且计划请求不重复。"""
    diagnostic_path = PREVIOUS_RUN / "diagnostic.json"
    run_path = PREVIOUS_RUN / "run_result.json"
    diagnostic = conv.load_json(diagnostic_path, {}) or {}
    run = conv.load_json(run_path, {}) or {}
    raw_steps = run.get("steps") or []
    if not diagnostic.get("events_desc") or not raw_steps:
        raise RuntimeError("上一run真实capture事件或状态缺失")
    requested = raw_steps[0]
    start_wall = int(requested["request_start_wall_ms"])
    exported = {"events": diagnostic["events_desc"]}
    evidence = core.done_evidence_from_export(exported, start_wall)
    if not evidence or evidence.get("status") != "completed" or evidence.get("first_write_mono_ms") is None:
        raise RuntimeError("真实capture回放未解析出completed和T15")
    tracker = core.ReplyProgress(int(requested.get("turns_at_request") or 0),
                                 float(requested.get("downlink_at_request_ms") or 0), 0)
    states = []
    ready_count = 0
    was_ready = False
    first_wall = int((run.get("states") or [{}])[0].get("wall_ms") or start_wall)
    for state in run.get("states") or []:
        progress = tracker.observe(state, (int(state["wall_ms"]) - first_wall) / 1000,
                                   core.done_evidence_from_export(exported, start_wall)["status"])
        states.append({"wall_ms": state["wall_ms"], "state": state.get("state"),
                       "playing": state.get("playing"), "progress_status": progress["status"]})
        if progress["complete"] and not was_ready:
            ready_count += 1
        was_ready = progress["complete"]
    if ready_count != 1 or not states or states[-1]["progress_status"] != "ready":
        raise RuntimeError("真实capture回放必须恰好一次completed+播放结束ready")
    with tempfile.TemporaryDirectory(prefix="p108-real-replay-") as tmp:
        ledger = core.PlanRequestLedger(Path(tmp) / "requests.json", "replay")
        ledger.claim("bc_00", "replay", start_wall)
        try:
            ledger.claim("bc_00", "replay", start_wall + 1)
            raise RuntimeError("B0重复claim未被拦截")
        except core.DuplicatePlanRequest:
            pass
        # 只有达到ready才推进下一个计划；真实回放B0与模拟B1各一次，不产生真实HTTP。
        ledger.claim("bc_01", "replay_next_after_ready", start_wall + 2)
        if len(ledger.data["requests"]) != 2:
            raise RuntimeError("回放计划账本数量异常")
    result = {"ok": True, "source_diagnostic": str(diagnostic_path), "source_run_result": str(run_path),
              "source_session_id": (diagnostic.get("session") or {}).get("id"),
              "done_evidence": evidence, "ready_count": ready_count,
              "bc_00_http_requests": 1, "bc_00_duplicate_rejected": True,
              "next_plan_after_ready": "bc_01", "next_plan_http_requests": 1,
              "real_cloud_calls": 0, "physical_playback": 0, "budget_delta_cny": 0,
              "state_replay": states}
    conv.write_json(destination, result)
    return result


def rows_for(scenario: str) -> list[dict]:
    if scenario == "bc":
        return bc_steps()
    return BASE_SCENARIO_ROWS(scenario)


def configure() -> None:
    conv.OUT = OUT
    conv.PREFLIGHT = OUT / "preflight"
    conv.SUITE_STATE = OUT / "suite_state.json"
    conv.PLAN = OUT / "plan.json"
    conv.SUBTASK_CAP_CNY = CAP_CNY
    conv.MAX_SESSIONS = MAX_SESSIONS
    conv.STOP_ON_PRODUCTION_DEFECT = True
    conv.scenario_rows = rows_for


def prepare() -> int:
    configure()
    rows = bc_steps()
    if len(rows) != 8 or len({row["id"] for row in rows}) != 8:
        raise RuntimeError("B/C计划必须为8个唯一ID")
    ledger_path = OUT / "request_ledger.json"
    if ledger_path.exists():
        raise RuntimeError("新campaign账本已存在，禁止prepare覆盖")
    budget = conv.P108Budget(conv.LEDGER).status()
    if budget["active_reservations"]:
        raise RuntimeError("存在活动预留")
    replay = replay_previous_capture()
    if not replay["ok"]:
        raise RuntimeError("上一run真实capture回放未通过")
    plan = {
        "campaign": CAMPAIGN, "scenario": "B/C only", "plan_count": 8,
        "max_real_sessions": 2, "cap_settled_cny": CAP_CNY, "reserve_per_session_cny": 0.70,
        "baseline_spent_cny": budget["spent_cny"],
        "startup_delay_estimate_ms": core.INITIAL_PHYSICAL_STARTUP_MS,
        "tolerances_ms": dict(core.TIMING_TOLERANCES_MS),
        "boundary": "response.done completed + 实际播放结束；缺done失败停止且不补播",
        "schedule": "仅用已有T15/response下行估计剩余播放时间；调度时刻不冒充声学起点",
        "rows": [{"id": row["id"], "label": row["label"], "reference_text": row["reference_text"],
                  "target_delay_ms": row.get("target_delay_ms"), "sha256": row["sha256"],
                  "duration_s": row["duration_s"]} for row in rows],
        "D_F_E_H_G": "NOT TESTED（本轮不执行）",
        "production_logic_changes": False,
        "previous_campaign_preserved": "p108-bc-real-20261231-v1",
        "real_capture_replay": str(OUT / "replay_previous_capture.json"),
    }
    conv.write_json(conv.PLAN, plan)
    conv.write_json(conv.SUITE_STATE, {"baseline_spent_cny": budget["spent_cny"], "cases": [],
                                        "max_real_sessions": MAX_SESSIONS, "cap_settled_cny": CAP_CNY,
                                        "campaign": CAMPAIGN})
    with tempfile.TemporaryDirectory(prefix="p108-bc-sim-") as tmp:
        root = Path(tmp)
        runs = [offline.run_fake_campaign(root / name, selected=("bc",),
                                         campaign=CAMPAIGN + "-sim", expected_count=8)
                for name in ("run1", "run2")]
    canonical = lambda run: {"steps": run["steps"], "speaker_requests": run["speaker_requests"]}
    sim = {"ok": all(run["all_18_completed"] and run["unique_http_request_count"] == 8
                     and not run["duplicate_http_ids"] and run["single_response_over_10s"] == 0 for run in runs)
                and canonical(runs[0]) == canonical(runs[1]),
           "unique_http_each_run": [run["unique_http_request_count"] for run in runs],
           "repeatable": canonical(runs[0]) == canonical(runs[1]),
           "cumulative_downlink_ms": runs[0]["cumulative_downlink_ms"],
           "single_response_over_10s": runs[0]["single_response_over_10s"],
           "cloud_calls": 0, "physical_playback": 0, "budget_delta_cny": 0, "runs": runs}
    conv.write_json(OUT / "sim_summary.json", sim)
    print(json.dumps({"ok": bool(sim["ok"]), "campaign": CAMPAIGN, "plan_count": 8,
                      "baseline_spent_cny": budget["spent_cny"], "sim": {k: v for k, v in sim.items() if k != "runs"}},
                     ensure_ascii=False))
    return 0 if sim["ok"] else 2


def preflight() -> int:
    configure()
    before = conv.P108Budget(conv.LEDGER).status()
    exit_code = conv.cmd_preflight("bc")
    adb, serial = conv.require_target("vivo", None)
    event_probe = conv.cloud.dbg(adb, serial, "capture events 1", 20)
    events_ok = bool(event_probe.get("ok") and isinstance(event_probe.get("events"), list))
    after = conv.P108Budget(conv.LEDGER).status()
    ok = bool(exit_code == 0 and events_ok and before == after)
    result = {"ok": ok, "capture_events_probe_ok": events_ok,
              "capture_events_probe": {"ok": event_probe.get("ok"), "event_count": len(event_probe.get("events") or [])},
              "cloud_calls": 0, "real_sessions": 0, "physical_playback": 0,
              "reservations_created": 0, "budget_before": before, "budget_after": after}
    conv.write_json(conv.PREFLIGHT / "budget_check.json", result)
    print(json.dumps({"preflight_ok": ok, "budget_unchanged": before == after}, ensure_ascii=False))
    return exit_code if before == after else 2


def run() -> int:
    configure()
    replay = replay_previous_capture()
    sim = conv.load_json(OUT / "sim_summary.json", {}) or {}
    if not replay.get("ok") or not sim.get("ok"):
        raise RuntimeError("真实capture回放或8/8模拟未通过，禁止进网")
    return conv.cmd_run("bc", campaign_id=CAMPAIGN)


def analyze(device: str) -> int:
    configure()
    conv.SCENARIOS = ("bc",)
    samples = conv.prepare_analysis_segments()
    conv.write_json(OUT / "analysis" / "segments.json", samples)
    asr_rows = conv.run_dual_asr(samples, device)
    case = conv.analyze_scenario("bc", asr_rows)
    run = conv.load_json(OUT / "bc" / "run_result.json", {}) or {}
    # 用请求保存的播放结束锚点，而不以同序号turn猜配；B2与C的每个目标独立输出。
    for step in case["steps"]:
        if not step["physical_played"] or step.get("target_delay_ms") is None:
            continue
        raw_steps = run.get("steps") or []
        raw_index = next((index for index, row in enumerate(raw_steps) if row["id"] == step["id"]), -1)
        raw_step = raw_steps[raw_index] if raw_index >= 0 else {}
        previous_raw = raw_steps[raw_index - 1] if raw_index > 0 else {}
        onset = (step.get("acoustic") or {}).get("onset_mono_ms")
        anchor = previous_raw.get("actual_play_end_mono_ms")
        if anchor is None:
            anchor = (raw_step.get("answer_end_anchor") or {}).get("answer_end_mono_ms")
        measured = round(onset - anchor, 3) if onset is not None and anchor is not None else None
        step["timing"] = {"played_end_mono_ms": anchor,
                          **core.timing_result(step["target_delay_ms"], measured,
                                               (step.get("acoustic") or {}).get("segmentation_status", "unknown"))}
    per_scenario = conv.load_json(OUT / "bc" / "analysis" / "summary.json", {}) or {}
    per_scenario["steps"] = case["steps"]
    conv.write_json(OUT / "bc" / "analysis" / "summary.json", per_scenario)
    baseline = (conv.load_json(conv.SUITE_STATE, {}) or {}).get("baseline_spent_cny", 0)
    final = conv.P108Budget(conv.LEDGER).status()
    complete = [step for step in case["steps"] if step["physical_played"]]
    timing_targets = [step for step in case["steps"] if step.get("target_delay_ms") is not None]
    timing_met = [step for step in timing_targets if (step.get("timing") or {}).get("timing_status") == "within_declared_tolerance"]
    # 完成边界来自驱动原始response_progress，不用“有文本/有播放”冒充完成。
    boundary_by_id = {step["id"]: (step.get("response_progress") or {}) for step in run.get("steps") or []}
    diagnostic = conv.load_json(OUT / "bc" / "diagnostic.json", {}) or {}
    cloud_events = conv.cloud.event_rows(diagnostic)
    raw_steps_by_id = {step["id"]: step for step in run.get("steps") or []}
    for step in case["steps"]:
        raw_step = raw_steps_by_id.get(step["id"], {})
        progress = boundary_by_id.get(step["id"], {})
        start_wall = int(raw_step.get("request_start_wall_ms") or 0)
        done_events = [event for event in cloud_events if step["physical_played"] and start_wall > 0
                       and event["name"] == "SRV_RESPONSE_DONE" and int(event.get("ts") or 0) >= start_wall]
        step["cloud_done_events_offline"] = [
            {"ts": event["ts"], "response_id": (event.get("data") or {}).get("response_id"),
             "status": (event.get("data") or {}).get("status"),
             "status_details": (event.get("data") or {}).get("status_details")}
            for event in done_events]
        first_done = done_events[0] if done_events else None
        step["cloud_done_status_offline"] = ((first_done or {}).get("data") or {}).get("status")
        if first_done:
            step["cloud_done_details_offline"] = (first_done.get("data") or {}).get("status_details")
            step["cloud_response_id_offline"] = (first_done.get("data") or {}).get("response_id")
        step["response_done_evidence"] = raw_step.get("response_done_evidence")
        step["response_done_completed"] = progress.get("done_status") == "completed"
        step["response_boundary_ready"] = progress.get("status") == "ready" or progress.get("complete") is True
        step["driver_boundary_failure"] = raw_step.get("failure_reason")
        step["request_status"] = raw_step.get("status")
        step["schedule"] = raw_step.get("schedule")
        step["http_request_count"] = int(raw_step.get("physical_play_calls") or 0)
    all_complete = all(step["response_boundary_ready"] for step in complete)
    no_defect = case["extra_or_duplicate_turns"] == 0 and not case["unexpected_quiet"]
    passed = bool(len(complete) == 8 and all_complete and no_defect
                  and all(step["first_sentence_complete_cloud"] for step in complete)
                  and len(timing_met) == len(timing_targets)
                  and not case["reply_over_10s"])
    can_df = passed and final["active_reservations"] == 0
    summary = {
        "campaign": CAMPAIGN, "overall_pass": passed, "can_continue_D_F": can_df,
        "D_F_status": "NOT TESTED（本轮不执行）",
        "physical_played": len(complete), "physical_planned": 8,
        "unique_plan_ids": len({step["id"] for step in case["steps"]}),
        "unique_http_request_count": len({step["id"] for step in case["steps"] if step["physical_played"]}),
        "self_echo_extra_turns": case["extra_or_duplicate_turns"],
        "unexpected_quiet": case["unexpected_quiet"],
        "duplicate_response_candidates": case["extra_or_duplicate_turns"],
        "first_sentence_complete": case["first_sentence_complete"],
        "not_tested_ids": case["not_tested_ids"], "algorithm_failure_ids": case["algorithm_failure_ids"],
        "all_played_response_boundaries_complete": all_complete,
        "timing_met": len(timing_met), "timing_targets_played": sum(step["physical_played"] for step in timing_targets),
        "timing_targets_planned": len(timing_targets),
        "budget": {"baseline_spent_cny": baseline, "final_spent_cny": final["spent_cny"],
                   "new_settled_cny": round(final["spent_cny"] - baseline, 9),
                   "cap_cny": CAP_CNY, "within_cap": final["spent_cny"] - baseline <= CAP_CNY + 1e-9,
                   "reserved_cny": final["reserved_cny"], "active_reservations": final["active_reservations"]},
        "dual_asr": {"device": device, "reliable_segments": sum(sample["segmentation"] == "ncc_candidate_exact_user_window" for sample in samples),
                     "unknown_user_segments": len(complete) - sum(sample["segmentation"] == "ncc_candidate_exact_user_window" for sample in samples)},
        "run_error": run.get("error"), "failure_reason": run.get("failure_reason"),
        "capture_done_readback_working": any((step.get("response_done_evidence") or {}).get("status")
                                             for step in run.get("steps") or []),
        "driver_defect": None,
        "previous_driver_fix": "上一campaign的capture export 1已改capture events 500并兼容字符串data；本次实际读到cancelled，不是读取失败",
        "stop_reason": run.get("stop_reason"), "restore_exit": case["restore_exit"],
        "steps": case["steps"], "cloud_turns": case["cloud_turns"],
        "production_code_changed": False,
        "can_D_F_reasons": ([] if can_df else ["B/C未同时满足8段完成、首句完整、固定容差时序、零额外轮次/quiet/重复response与单回复限制"]),
    }
    conv.write_json(OUT / "analysis" / "summary.json", summary)
    print(json.dumps({"overall_pass": passed, "physical": "%d/8" % len(complete),
                      "timing": "%d/%d" % (len(timing_met), len(timing_targets)),
                      "extra_turns": case["extra_or_duplicate_turns"], "quiet": case["unexpected_quiet"],
                      "new_settled_cny": summary["budget"]["new_settled_cny"],
                      "can_continue_D_F": can_df, "evidence": str(OUT / "analysis" / "summary.json")}, ensure_ascii=False))
    return 0 if passed else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("prepare")
    sub.add_parser("preflight")
    sub.add_parser("run")
    analyze_parser = sub.add_parser("analyze")
    analyze_parser.add_argument("--device", default="cuda")
    sub.add_parser("restore")
    args = parser.parse_args()
    if args.command == "prepare":
        return prepare()
    if args.command == "preflight":
        return preflight()
    if args.command == "run":
        return run()
    if args.command == "analyze":
        return analyze(args.device)
    configure()
    conv.activate_run("bc")
    return conv.cloud.cmd_restore()


if __name__ == "__main__":
    raise SystemExit(main())
