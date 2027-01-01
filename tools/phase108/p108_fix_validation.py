#!/usr/bin/env python3
"""Phase 10.8 B/C/D/F 修复后真实物理复验；复用首轮18段素材，不改生产逻辑。"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

import p108_conversation as conv

SELECTED = ("bc", "d", "f")
OLD = conv.OUT
OUT = conv.TOOLS / "output" / "p108" / "conversation_fix_validation"
CAP_CNY = 2.80
MAX_REAL_SESSIONS = 4


def configure() -> None:
    conv.OUT = OUT
    conv.PREFLIGHT = OUT / "preflight"
    conv.SUITE_STATE = OUT / "suite_state.json"
    conv.PLAN = OUT / "plan.json"
    conv.SUBTASK_CAP_CNY = CAP_CNY
    conv.MAX_SESSIONS = MAX_REAL_SESSIONS
    conv.STOP_ON_PRODUCTION_DEFECT = True


def prepare() -> int:
    configure()
    rows = [row for name in SELECTED for row in conv.scenario_rows(name)]
    if len(rows) != 18 or any(row["duration_s"] > 6 for row in rows):
        raise RuntimeError("B/C/D/F必须复用首轮18段且每段<=6s")
    if any(conv.cloud.sha256(Path(row["path"])) != row["sha256"] for row in rows):
        raise RuntimeError("首轮素材哈希变化，禁止用新素材冒充同条件")
    budget = conv.P108Budget(conv.LEDGER).status()
    if budget["active_reservations"]:
        raise RuntimeError("存在活动预留")
    plan = {
        "phase": "10.8_fix_validation_B_C_D_F", "scenarios": list(SELECTED),
        "physical_audio_plan": len(rows), "max_real_sessions": 4,
        "expected_sessions": 3, "reserve_per_session_cny": 0.70,
        "max_planned_reserve_cny": 2.10, "cap_settled_cny": 2.80,
        "baseline_spent_cny": budget["spent_cny"],
        "source_manifest": str(conv.MANIFEST),
        "source_sha256": {row["id"]: row["sha256"] for row in rows},
        "production_code_changes_allowed": False,
        "production_defect_policy": "unexpected quiet或额外云端turn立即停止相关场景；后续段NOT TESTED；不重试",
        "timing_policy": "C/B只以raw MIC源相关起点与AudioEngine onPlayEnd/FOLLOW_UP起点计算，命令时间不算；未知不伪造达成",
        "E_H_G_status": "NOT TESTED（本轮不执行）",
    }
    conv.write_json(conv.PLAN, plan)
    conv.write_json(conv.SUITE_STATE, {
        "baseline_spent_cny": budget["spent_cny"], "cases": [],
        "max_real_sessions": 4, "cap_settled_cny": 2.80,
    })
    print(json.dumps({"ok": True, "sessions_expected": 3, "physical_audio": 18,
                      "baseline_spent_cny": budget["spent_cny"], "cloud_calls": 0}, ensure_ascii=False))
    return 0


def preflight() -> int:
    configure()
    cases = []
    for scenario in SELECTED:
        exit_code = conv.cmd_preflight(scenario)
        row = conv.load_json(conv.PREFLIGHT / (scenario + ".json"), {}) or {}
        cases.append({"scenario": scenario, "ok": row.get("ok") is True, "exit_code": exit_code,
                      "restore_ok": (row.get("restore") or {}).get("ok")})
    result = {"ok": all(row["ok"] and row["restore_ok"] for row in cases), "cases": cases,
              "cloud_calls": 0, "real_sessions": 0, "physical_playback": 0, "reservations_created": 0}
    conv.write_json(conv.PREFLIGHT / "all_summary.json", result)
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result["ok"] else 2


def run(scenario: str, run_label: str | None = None) -> int:
    if scenario not in SELECTED:
        raise RuntimeError("本轮只允许bc/d/f")
    if run_label is not None and (scenario != "bc" or run_label != "bc_r2"):
        raise RuntimeError("仅允许BC驱动误判修正后的bc_r2独立会话")
    configure()
    return conv.cmd_run(scenario, run_label)


def analyze(device: str) -> int:
    configure()
    labels = tuple("bc_r2" if scenario == "bc" and (OUT / "bc_r2" / "run_started.json").is_file() else scenario
                   for scenario in SELECTED)
    conv.SCENARIOS = labels
    samples = conv.prepare_analysis_segments()
    conv.write_json(OUT / "analysis" / "segments.json", samples)
    asr_rows = conv.run_dual_asr(samples, device)
    cases = []
    for label in labels:
        case = conv.analyze_scenario(label, asr_rows)
        case["scenario"] = "bc" if label.startswith("bc") else label
        case["run_label"] = label
        cases.append(case)
    for case in cases:
        for step in case["steps"]:
            if step["id"] == "bc_01" and step["physical_played"]:
                acoustic = step.get("acoustic") or {}
                onset = acoustic.get("onset_mono_ms")
                anchor = ((conv.load_json(OUT / case["run_label"] / "run_result.json", {}) or {}).get("steps") or [])[1]
                end = (anchor.get("answer_end_anchor") or {}).get("answer_end_mono_ms")
                measured = round(onset - end, 3) if onset is not None and end is not None else None
                step["timing"] = {"target_delay_ms": 0, "measured_delay_ms": measured,
                                  "played_end_mono_ms": end,
                                  **conv.timing_result(0, measured, acoustic.get("segmentation_status", "unknown"))}
        conv.write_json(OUT / case["run_label"] / "analysis" / "summary.json", case)

    old_summary = conv.load_json(OLD / "analysis" / "summary.json", {}) or {}
    baseline = (conv.load_json(conv.SUITE_STATE, {}) or {}).get("baseline_spent_cny", 0)
    final_budget = conv.P108Budget(conv.LEDGER).status()
    physical_played = sum(case["physical_played"] for case in cases)
    expected_cloud_turns = sum(case["first_sentence_complete"]["planned"] for case in cases)
    mapped_turns = sum(case["first_sentence_complete"]["passed"] for case in cases)
    extra_turns = sum(case["extra_or_duplicate_turns"] for case in cases)
    quiet_sessions = sum(case["unexpected_quiet"] for case in cases)
    reconnects = sum(int(case.get("reconnect_attempts") or 0) for case in cases)
    bc = next(case for case in cases if case["scenario"] == "bc")
    f_case = next(case for case in cases if case["scenario"] == "f")
    d_case = next(case for case in cases if case["scenario"] == "d")
    c_steps = [step for step in bc["steps"] if step["label"].startswith("C_")]
    timing_unknown = sum(step.get("physical_played") and (step.get("timing") or {}).get("timing_status") == "unknown"
                         for step in c_steps)
    b_step = next(step for step in bc["steps"] if step["id"] == "bc_01")
    b_cloud_ok = bool(b_step["physical_played"] and b_step["cloud_turn_index"] is not None
                      and b_step["first_sentence_complete_cloud"])
    b_ok = bool(b_cloud_ok and not (b_step.get("timing") or {}).get("timing_not_met")
                and (b_step.get("timing") or {}).get("timing_status") != "unknown")
    defects = []
    for case in cases:
        if case["extra_or_duplicate_turns"]:
            defects.append(case["scenario"] + ":extra_or_duplicate_turn")
        if case["unexpected_quiet"]:
            defects.append(case["scenario"] + ":unexpected_quiet")
        if case["reply_over_10s"]:
            defects.append(case["scenario"] + ":reply_over_10s")
    can_g = bool(physical_played == 18 and mapped_turns == expected_cloud_turns and extra_turns == 0
                 and quiet_sessions == 0 and reconnects == 0 and b_ok and f_case["F_short_reply_success"] == 6
                 and all(step["cloud_turn_index"] is not None for step in d_case["steps"])
                 and not timing_unknown
                 and not any((step.get("timing") or {}).get("timing_not_met") for step in c_steps))
    g_reasons = []
    if physical_played != 18:
        g_reasons.append("物理音频%d/18，未播放段NOT TESTED" % physical_played)
    if mapped_turns != expected_cloud_turns:
        g_reasons.append("预期问题完整云端转录%d/%d" % (mapped_turns, expected_cloud_turns))
    if extra_turns:
        g_reasons.append("额外/自我语音轮次%d" % extra_turns)
    if quiet_sessions:
        g_reasons.append("非预期quiet会话%d" % quiet_sessions)
    if not b_ok:
        g_reasons.append("B立即追问未通过")
    if f_case["F_short_reply_success"] != 6:
        g_reasons.append("F短句%d/6" % f_case["F_short_reply_success"])
    if any((step.get("timing") or {}).get("timing_not_met") for step in c_steps):
        g_reasons.append("C存在timing_not_met")
    if timing_unknown:
        g_reasons.append("C有%d个声学起点unknown" % timing_unknown)
    if reconnects:
        g_reasons.append("重连尝试%d" % reconnects)
    if defects and not g_reasons:
        g_reasons.extend(defects)
    if not g_reasons and not can_g:
        g_reasons.append("场景验收条件未全部满足")

    per_scenario = {}
    for case in cases:
        per_scenario[case["scenario"]] = {
            "physical_played": case["physical_played"], "physical_planned": case["physical_planned"],
            "not_played_NOT_TESTED": case["physical_not_played"],
            "cloud_turns": case["cloud_turns_observed"],
            "first_sentence_complete": case["first_sentence_complete"],
            "extra_or_duplicate_turns": case["extra_or_duplicate_turns"],
            "unexpected_quiet": case["unexpected_quiet"],
            "reply_over_10s": case["reply_over_10s"],
            "run_error": case.get("run_error"), "stop_reason": case.get("stop_reason"),
            "driver_guard_scope": "会话累计downlink_ms；不是单回复PCM时长" if "单回复下行超过10秒" in str(case.get("run_error") or "") else None,
            "single_reply_pcm_over_10s": case["reply_over_10s"],
            "wall_observed_s": case.get("wall_observed_s"),
            "restore_ok": case["restore_exit"],
            "usage_cost": case["usage_cost"], "budget_abort": case["budget_abort"],
            "pass": bool(case["physical_played"] == case["physical_planned"]
                         and case["first_sentence_complete"]["passed"] == case["first_sentence_complete"]["planned"]
                         and case["extra_or_duplicate_turns"] == 0 and not case["unexpected_quiet"]
                         and not case.get("run_error")),
        }
    per_scenario["bc"].update(
        B_immediate_followup_success=int(b_ok), B_cloud_reply_success=int(b_cloud_ok),
        B_actual_delay=(b_step.get("timing") or {}),
        self_voice_second_turn_count=bc["extra_or_duplicate_turns"],
        C_timing=[{"target_delay_ms": step.get("target_delay_ms"),
                   "status": (step.get("timing") or {}).get("timing_status"),
                   "physical_played": step["physical_played"],
                   "measured_delay_ms": (step.get("timing") or {}).get("measured_delay_ms"),
                   "delay_error_ms": (step.get("timing") or {}).get("delay_error_ms"),
                   "ncc": (step.get("acoustic") or {}).get("ncc")} for step in c_steps])
    per_scenario["d"]["D_pause_results"] = d_case["D_pause_results"]
    per_scenario["f"]["F_short_reply_success"] = f_case["F_short_reply_success"]

    summary = {
        "phase": "10.8_fix_validation_B_C_D_F", "overall_pass": can_g,
        "production_code_changed_by_this_validation": False,
        "scenario_results": per_scenario,
        "before_after": {
            "before": {"physical_played": 3, "physical_planned": 18,
                       "B_immediate_followup_success": 0, "C_physically_tested": 0,
                       "D_cloud_success": 0, "F_short_reply_success": 0,
                       "self_voice_second_turn_count": 1, "unexpected_quiet_sessions": 1},
            "after": {"physical_played": physical_played, "physical_planned": 18,
                      "B_immediate_followup_success": int(b_ok),
                      "C_physically_tested": sum(step["physical_played"] for step in c_steps),
                      "D_cloud_success": sum(step["cloud_turn_index"] is not None for step in d_case["steps"]),
                      "F_short_reply_success": f_case["F_short_reply_success"],
                      "self_voice_second_turn_count": bc["extra_or_duplicate_turns"],
                      "unexpected_quiet_sessions": quiet_sessions},
            "before_evidence": str(OLD / "analysis" / "summary.json"),
        },
        "budget": {"baseline_spent_cny": baseline, "final_spent_cny": final_budget["spent_cny"],
                   "new_settled_cny": round(final_budget["spent_cny"] - baseline, 9),
                   "reserved_cny": final_budget["reserved_cny"], "active_reservations": final_budget["active_reservations"],
                   "cap_cny": 2.80, "reserve_per_session_cny": 0.70,
                   "within_cap": final_budget["spent_cny"] - baseline <= 2.80 + 1e-9},
        "dual_asr": {"device": device, "models": list(conv.dataset.MODEL_NAMES),
                     "reliable_user_segments": sum(sample["segmentation"] == "ncc_candidate_exact_user_window" for sample in samples),
                     "played_user_segments_unknown": physical_played - sum(sample["segmentation"] == "ncc_candidate_exact_user_window" for sample in samples),
                     "whole_kws_windows_not_exact_user_segments": sum(sample["segmentation"] != "ncc_candidate_exact_user_window" for sample in samples),
                     "per_model_reliable_user_CER": {
                         model: {"segments": len([row for row in asr_rows if row.get("model") == model
                                                  and row.get("segmentation") == "ncc_candidate_exact_user_window" and row.get("status") == "ok"]),
                                 "exact_match": sum(row.get("exact_match") is True for row in asr_rows
                                                    if row.get("model") == model and row.get("segmentation") == "ncc_candidate_exact_user_window"),
                                 "mean_cer": round(sum(float(row.get("cer") or 0) for row in asr_rows
                                                       if row.get("model") == model and row.get("segmentation") == "ncc_candidate_exact_user_window"
                                                       and row.get("status") == "ok") /
                                                   max(1, len([row for row in asr_rows if row.get("model") == model
                                                               and row.get("segmentation") == "ncc_candidate_exact_user_window"
                                                               and row.get("status") == "ok"])), 6)}
                         for model in conv.dataset.MODEL_NAMES},
                     "CER_denominator_only_reliable_segments": True},
        "G_20_rounds": {"status": "NOT TESTED", "can_enter": can_g,
                        "reasons": g_reasons or ["B/C/D/F本轮验收全通过才可进入"]},
        "E_H": "NOT TESTED（本轮未执行）",
        "cases": cases,
    }
    conv.write_json(OUT / "analysis" / "summary.json", summary)
    print(json.dumps({"overall_pass": can_g, "physical_played": physical_played,
                      "B": int(b_ok), "F_short": f_case["F_short_reply_success"],
                      "extra_turns": extra_turns, "quiet_sessions": quiet_sessions,
                      "new_settled_cny": summary["budget"]["new_settled_cny"],
                      "can_enter_G": can_g, "G_reasons": g_reasons,
                      "evidence": str(OUT / "analysis" / "summary.json")}, ensure_ascii=False))
    return 0 if can_g else 1


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("prepare")
    sub.add_parser("preflight")
    run_parser = sub.add_parser("run")
    run_parser.add_argument("--scenario", choices=list(SELECTED), required=True)
    run_parser.add_argument("--run-label", choices=["bc_r2"])
    analyze_parser = sub.add_parser("analyze")
    analyze_parser.add_argument("--device", default="cuda")
    restore_parser = sub.add_parser("restore")
    restore_parser.add_argument("--scenario", choices=list(SELECTED), required=True)
    restore_parser.add_argument("--run-label", choices=["bc_r2"])
    args = parser.parse_args()
    if args.command == "prepare":
        return prepare()
    if args.command == "preflight":
        return preflight()
    if args.command == "run":
        return run(args.scenario, args.run_label)
    if args.command == "analyze":
        return analyze(args.device)
    configure()
    conv.activate_run(args.scenario, args.run_label)
    return conv.cloud.cmd_restore()


if __name__ == "__main__":
    raise SystemExit(main())
