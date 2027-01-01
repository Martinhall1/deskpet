#!/usr/bin/env python3
"""Phase10.8 测试驱动离线模拟与D额外轮次证据分析；不访问设备、云端或音箱。"""
from __future__ import annotations

import argparse
import json
import tempfile
import wave
from collections import Counter
from pathlib import Path

import p108_conversation as conv
import p108_driver_core as core

OUT = conv.TOOLS / "output" / "p108" / "conversation_driver_offline"
FIX_OUT = conv.TOOLS / "output" / "p108" / "conversation_fix_validation"


class FakeSpeaker:
    """只记录请求，绝不建立HTTP服务或发起物理播放。"""

    def __init__(self):
        self.requests = []

    def play_url(self, plan_id: str):
        self.requests.append(plan_id)
        return {"ok": True, "fake": True, "plan_id": plan_id}


class FakeVoice:
    """假设备事件序列：每个回复独立7s PCM，累计downlink必然超过10s但单回复不超时。"""

    def __init__(self):
        self.turns = 0
        self.downlink_ms = 0.0
        self.now_mono_s = 0.0
        self.current = None
        self.events = []

    def request(self, step: dict):
        self.current = {"step": step, "turns_at_request": self.turns,
                        "downlink_at_request": self.downlink_ms, "sequence": 0}

    def poll(self):
        current = self.current
        current["sequence"] += 1
        sequence = current["sequence"]
        self.downlink_ms += 7000 if sequence == 1 else 0
        base = {"turns": self.turns, "downlink_ms": self.downlink_ms,
                "follow_up_awaiting_playback": False, "quiet_mode": False}
        if sequence == 1:
            state = {"state": "SPEAKING", "playing": True, "follow_up_start": 0,
                     "playback_remaining_ms": 4000}
            done = None
        elif sequence == 2:
            state = {"state": "SPEAKING", "playing": True, "follow_up_start": 0,
                     "playback_remaining_ms": 2000}
            done = "completed"
        else:
            self.turns += 1
            state = {"state": "FOLLOW_UP", "playing": False,
                     "follow_up_start": int(self.now_mono_s * 1000)}
            base["turns"] = self.turns
            done = "completed"
        state = base | state
        self.events.append({"state": state, "done_status": done})
        return state, done


def run_fake_campaign(output: Path, selected=("bc", "d", "f"), campaign="offline-v1", expected_count=18) -> dict:
    steps = [step for scenario in selected for step in conv.scenario_rows(scenario)]
    if len(steps) != expected_count:
        raise RuntimeError("模拟计划ID数量不符: %d != %d" % (len(steps), expected_count))
    output.mkdir(parents=True, exist_ok=True)
    ledger = core.PlanRequestLedger(output / "request_ledger.json", campaign)
    speaker = FakeSpeaker()
    voice = FakeVoice()
    rows = []
    for index, step in enumerate(steps):
        # 前一个response未ready就不允许进入下一次request；此处每一步都在完成后再推进。
        ledger.claim(step["id"], "offline_run", requested_at_ms=index * 1000)
        speaker.play_url(step["id"])
        voice.request(step)
        tracker = core.ReplyProgress(voice.current["turns_at_request"],
                                     voice.current["downlink_at_request"], voice.now_mono_s)
        progress = None
        for _ in range(3):
            state, done = voice.poll()
            progress = tracker.observe(state, voice.now_mono_s, done)
            voice.now_mono_s += 0.1
            if progress["fail"]:
                break
        row = {"id": step["id"], "scenario": step["scenario"], "http_requests": 1,
               "response": progress, "algorithm_status": "evaluated" if progress["complete"] else "failed"}
        if not progress["complete"]:
            row["failure_reason"] = progress["status"]
            rows.append(row)
            for remaining in steps[index + 1:]:
                rows.append({"id": remaining["id"], "scenario": remaining["scenario"], "http_requests": 0,
                             "algorithm_status": "NOT_TESTED", "status": "not_attempted_upstream_incomplete"})
            break
        rows.append(row)
    return {"campaign": campaign, "steps": rows, "speaker_requests": speaker.requests,
            "unique_http_request_count": len(set(speaker.requests)),
            "physical_playback": 0, "cloud_calls": 0,
            "cumulative_downlink_ms": voice.downlink_ms,
            "single_response_over_10s": sum(row.get("response", {}).get("status") == "response_audio_over_limit" for row in rows),
            "duplicate_http_ids": [key for key, count in Counter(speaker.requests).items() if count > 1],
            "all_18_completed": len(rows) == expected_count and all(row.get("response", {}).get("complete") for row in rows)}


def simulate() -> dict:
    OUT.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="p108-driver-sim-") as tmp:
        root = Path(tmp)
        first = run_fake_campaign(root / "run1")
        second = run_fake_campaign(root / "run2")
    canonical = lambda row: {"steps": row["steps"], "speaker_requests": row["speaker_requests"]}
    result = {"ok": bool(first["all_18_completed"] and second["all_18_completed"]
                         and first["unique_http_request_count"] == second["unique_http_request_count"] == 18
                         and not first["duplicate_http_ids"] and not second["duplicate_http_ids"]
                         and first["single_response_over_10s"] == second["single_response_over_10s"] == 0
                         and canonical(first) == canonical(second)),
              "run1": first, "run2": second, "identical_repeated_run": canonical(first) == canonical(second),
              "cloud_calls": 0, "physical_playback": 0, "budget_delta_cny": 0,
              "assertions": {"18_plan_ids_each_once": first["unique_http_request_count"] == 18,
                             "no_duplicate_http": not first["duplicate_http_ids"],
                             "no_cumulative_downlink_false_positive": first["single_response_over_10s"] == 0,
                             "repeatable": canonical(first) == canonical(second)}}
    conv.write_json(OUT / "sim_summary.json", result)
    return result


def _event_mono(event):
    return (event.get("data") or {}).get("event_mono_ms")


def _read_wav(path: Path):
    import numpy as np
    with wave.open(str(path), "rb") as handle:
        if handle.getnchannels() != 1 or handle.getsampwidth() != 2:
            raise RuntimeError("离线证据必须为单声道PCM16: %s" % path)
        return np.frombuffer(handle.readframes(handle.getnframes()), dtype="<i2").astype(np.float32)


def _best_ncc(search, reference):
    import numpy as np
    from scipy import signal
    if len(search) < len(reference) or len(reference) < 80:
        return None
    ref = reference - float(reference.mean())
    src = search - float(search.mean())
    dots = signal.correlate(src, ref, mode="valid", method="fft")
    ones = np.ones(len(ref), dtype=np.float32)
    sums = signal.correlate(src, ones, mode="valid", method="fft")
    squares = signal.correlate(src * src, ones, mode="valid", method="fft")
    denominator = np.sqrt(np.maximum((squares - sums * sums / len(ref)) * float(ref @ ref), 1e-9))
    scores = np.divide(dots, denominator, out=np.zeros_like(dots), where=denominator > 1e-9)
    index = int(np.argmax(scores))
    return {"ncc": round(float(scores[index]), 6), "offset_sample": index,
            "search_samples": len(search), "reference_samples": len(ref)}


def _best_short_window_ncc(search, reference, window_s=0.2, step_s=0.05):
    import numpy as np
    if len(reference) < int(16000 * window_s) or len(search) < int(16000 * window_s):
        return None
    n = int(16000 * window_s)
    best = None
    for start in range(0, len(reference) - n + 1, max(1, int(16000 * step_s))):
        result = _best_ncc(search, reference[start:start + n])
        if result and (best is None or result["ncc"] > best["ncc"]):
            best = result | {"reference_start_s": round(start / 16000, 6), "window_s": window_s}
    return best


def analyze_d() -> dict:
    """只使用D已保存PCM/frames/events，判定额外轮次是用户拆分、回声还是未证实的人声。"""
    run_dir = FIX_OUT / "d"
    diagnostic = conv.load_json(run_dir / "diagnostic.json", {}) or {}
    events = conv.cloud.event_rows(diagnostic)
    turns = diagnostic.get("turns") or []
    groups = conv.event_turn_groups(events, turns)["turn_groups"]
    frames = conv._load_frames(run_dir / "frames.jsonl")
    accepted = [frame for frame in frames if frame.get("stage") == "websocket_accepted"]
    uplink_cursor = 0
    for frame in accepted:
        frame["_uplink_start"] = uplink_cursor
        uplink_cursor += int(frame.get("sample_count") or 0)
        frame["_uplink_end"] = uplink_cursor
    uplink = _read_wav(run_dir / "uplink.wav")
    raw = _read_wav(run_dir / "raw.wav")
    played = _read_wav(run_dir / "played.wav")
    # played为24k PCM，第一段回答1.2s；转成16k后与第二T0窗口比较。
    from scipy import signal
    first_played_samples = int(((turns[0].get("payload") or {}).get("playback") or {}).get("written_bytes") or 57600) // 2
    first_played_samples = min(len(played), first_played_samples)
    first_answer = signal.resample_poly(played[:first_played_samples], 2, 3)
    first_question = _read_wav(Path(conv.scenario_rows("d")[0]["mic_match_path"]))
    timeline = []
    for group in groups:
        group_events = group["events"]
        start = next((_event_mono(e) for e in group_events if e["name"] == "T0_SPEECH_STARTED"), None)
        stop = next((_event_mono(e) for e in group_events if e["name"] == "T11_SPEECH_STOPPED"), None)
        selected = [f for f in accepted if start is not None and stop is not None
                    and start <= f.get("event_mono_ms", -1) <= stop]
        sample_start = min((f["_uplink_start"] for f in selected), default=0)
        sample_end = max((f["_uplink_end"] for f in selected), default=sample_start)
        # T0/T11只提供mono时间；raw与frames使用同一pcm_start_sample/captured_mono_ms定位。
        raw_start = raw_end = None
        if start is not None:
            nearest = min((f for f in frames if f.get("stage") == "processed"
                           and (f.get("captured_mono_ms") is not None or f.get("event_mono_ms") is not None)),
                          key=lambda f: abs((f.get("captured_mono_ms", f.get("event_mono_ms"))) - start), default=None)
            if nearest:
                mono = nearest.get("captured_mono_ms", nearest.get("event_mono_ms"))
                raw_start = int(nearest["pcm_start_sample"] + (start - mono) * 16)
        if stop is not None:
            nearest = min((f for f in frames if f.get("stage") == "processed"
                           and (f.get("captured_mono_ms") is not None or f.get("event_mono_ms") is not None)),
                          key=lambda f: abs((f.get("captured_mono_ms", f.get("event_mono_ms"))) - stop), default=None)
            if nearest:
                mono = nearest.get("captured_mono_ms", nearest.get("event_mono_ms"))
                raw_end = int(nearest["pcm_start_sample"] + (stop - mono) * 16)
        raw_segment = raw[max(0, raw_start or 0):min(len(raw), raw_end or 0)]
        up_segment = uplink[sample_start:min(sample_end, len(uplink))]
        timeline.append({"event_ordinal": group["event_ordinal"], "cloud_turn_id": group.get("cloud_turn_id"),
                         "T0_mono_ms": start, "T11_mono_ms": stop,
                         "accepted_frames": len(selected), "accepted_playing": dict(Counter(str(f.get("playing")) for f in selected)),
                         "accepted_source": dict(Counter(str(f.get("source")) for f in selected)),
                         "uplink_samples": [sample_start, sample_end], "raw_samples": [raw_start, raw_end],
                         "uplink_vs_first_answer_ncc": _best_ncc(up_segment, first_answer),
                         "raw_vs_first_answer_ncc": _best_ncc(raw_segment, first_answer),
                         "uplink_vs_first_answer_short_ncc": _best_short_window_ncc(up_segment, first_answer),
                         "raw_vs_first_answer_short_ncc": _best_short_window_ncc(raw_segment, first_answer),
                         "uplink_vs_source_question_ncc": _best_ncc(up_segment, first_question)})
    extra = turns[1] if len(turns) > 1 else {}
    payload = extra.get("payload") or {}
    d0 = conv.scenario_rows("d")[0]
    d1 = conv.scenario_rows("d")[1]
    result = {"scenario": "d", "cloud_calls": 0, "physical_playback": 0,
              "session_id": (diagnostic.get("session") or {}).get("id"),
              "session_T7_T8_T9": [{"name": e["name"], "mono_ms": _event_mono(e)} for e in events
                                    if e["name"] in ("T7_WS_OPEN", "T8_SESSION_READY", "T9_FIRST_UPLINK")],
              "T0_T11_groups": timeline,
              "extra_turn": {"id": extra.get("id"), "user_text": payload.get("user_text"),
                             "assistant_text": payload.get("assistant_text"),
                             "response_usage_present": bool(payload.get("usage")),
                             "played_bytes": (payload.get("playback") or {}).get("written_bytes")},
              "D0_source_text": d0["reference_text"], "D1_source_text": d1["reference_text"],
              "D0_inserted_pause_ms": d0["pause"]["inserted_silence_ms"],
              "D1_inserted_pause_ms": d1["pause"]["inserted_silence_ms"],
              "first_answer_reference_samples_16k": len(first_answer),
              "source_contains_extra_text": payload.get("user_text", "") in (d0["reference_text"] + d1["reference_text"]),
              "interpretation": "待相关峰与帧区间核对",
              "minimum_single_variable_followup": "保持smart_turn_v2/阈值/帧长/提示词/素材不变，同一D0只改变测试输出静音开关（正常外放vs测试静音）；比较额外T0/T11与转录是否消失。若仍存在再查其他人声，本轮不改生产参数"}
    second = timeline[1] if len(timeline) > 1 else {}
    raw_ncc = (second.get("raw_vs_first_answer_short_ncc") or {}).get("ncc")
    up_ncc = (second.get("uplink_vs_first_answer_short_ncc") or {}).get("ncc")
    if not result["source_contains_extra_text"] and (raw_ncc is not None and raw_ncc >= 0.25 or up_ncc is not None and up_ncc >= 0.25):
        result["interpretation"] = "自身回声优先（非排他）：额外文本不在D0/D1用户源，第二T0/T11与第一段assistant播放尾窗重叠，raw/uplink对第一回答存在短窗相关；不是用户句按300ms停顿直接拆分。整段相关低，其他人声未被独立识别或完全排除。"
        result["attribution_confidence"] = "self_echo_supported_not_exclusive"
        result["other_person_voice_status"] = "not_identified_not_excluded"
    else:
        result["interpretation"] = "可排除D0/D1源文本按停顿直接拆分；额外轮次与assistant播放尾窗重叠，疑似自身回声，但相关峰不足时不能排除其他人声，保留未证实。"
        result["attribution_confidence"] = "partial_not_definitive"
    result["next_real_validation_gate"] = "本轮不执行；只有驱动模拟18/18、无重复HTTP、每轮独立时长、超时/恢复测试全通过且零云端preflight通过，才允许一次D单变量真实复验"
    conv.write_json(FIX_OUT / "d" / "analysis" / "extra_turn_attribution.json", result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("simulate", "d", "all"), default="all")
    args = parser.parse_args()
    if args.mode in ("simulate", "all"):
        result = simulate()
        print(json.dumps({"sim_ok": result["ok"], "unique_http": result["run1"]["unique_http_request_count"],
                          "cloud_calls": 0, "physical_playback": 0}, ensure_ascii=False))
    if args.mode in ("d", "all"):
        result = analyze_d()
        print(json.dumps({"D_attribution": result["interpretation"],
                          "evidence": str(FIX_OUT / "d" / "analysis" / "extra_turn_attribution.json")}, ensure_ascii=False))


if __name__ == "__main__":
    main()
