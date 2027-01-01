#!/usr/bin/env python3
"""Phase10.8 连续交流测试驱动的纯状态规则；不包含设备、HTTP或云端调用。"""
from __future__ import annotations

import json
import os
import time
from pathlib import Path

INITIAL_PHYSICAL_STARTUP_MS = 3903.75  # B1=4036.25/C0=3771.25的中位数，仅调度估计
TIMING_TOLERANCES_MS = {0: 500, 200: 300, 500: 300, 1000: 300, 2000: 300}
DEFAULT_DONE_GRACE_MS = 2000
MAX_REPLY_AUDIO_MS = 10000


class DuplicatePlanRequest(RuntimeError):
    """同一campaign内计划ID已发出过一次，禁止重试或重复HTTP。"""


def timing_tolerance_ms(target_delay_ms: int | float) -> int:
    try:
        target = int(target_delay_ms)
    except (TypeError, ValueError):
        raise ValueError("目标时延必须为整数ms")
    if target not in TIMING_TOLERANCES_MS:
        raise ValueError("目标时延不在事先声明的B/C计划内")
    return TIMING_TOLERANCES_MS[target]


def timing_result(target_delay_ms, measured_delay_ms, onset_status="observed_candidate") -> dict:
    tolerance = timing_tolerance_ms(target_delay_ms)
    if measured_delay_ms is None or onset_status not in ("observed_candidate", "observed"):
        return {"timing_status": "unknown", "timing_not_met": False,
                "target_delay_ms": target_delay_ms, "tolerance_ms": tolerance,
                "reason": "手机MIC声学起点或真实播放结束锚点不可靠，不能用命令时间补齐"}
    error = round(measured_delay_ms - target_delay_ms, 3)
    met = abs(error) <= tolerance
    return {"timing_status": "within_declared_tolerance" if met else "timing_not_met",
            "timing_not_met": not met, "target_delay_ms": target_delay_ms,
            "measured_delay_ms": measured_delay_ms, "delay_error_ms": error,
            "tolerance_ms": tolerance,
            "tolerance_note": "事先声明：0ms±500ms；200/500/1000/2000ms±300ms；结果出来后不得调整"}


def compensation_plan(predicted_play_end_mono_ms: float, target_delay_ms: int,
                      now_mono_ms: float, startup_delay_ms: float = INITIAL_PHYSICAL_STARTUP_MS) -> dict:
    """只计算play_url调度，不代表实际声学起点；必须等response.done后才允许调用本计划。"""
    tolerance = timing_tolerance_ms(target_delay_ms)
    desired_start = float(predicted_play_end_mono_ms) + int(target_delay_ms)
    request_at = max(float(now_mono_ms), desired_start - float(startup_delay_ms))
    return {"target_delay_ms": int(target_delay_ms), "tolerance_ms": tolerance,
            "startup_delay_estimate_ms": float(startup_delay_ms),
            "predicted_play_end_mono_ms": float(predicted_play_end_mono_ms),
            "desired_acoustic_start_mono_ms": desired_start,
            "request_at_mono_ms": request_at,
            "predicted_acoustic_start_mono_ms": request_at + float(startup_delay_ms),
            "clamped_to_now": request_at == float(now_mono_ms),
            "schedule_only_not_a_measurement": True}


def _event_data(row: dict) -> dict:
    value = row.get("data") or {}
    if isinstance(value, str):
        try:
            value = json.loads(value)
        except ValueError:
            return {}
    return value if isinstance(value, dict) else {}


def done_evidence_from_export(exported: dict, request_start_wall_ms: int):
    """capture events返回的事件流；exportJson只有turns/marks，不能用于done判定。"""
    events = exported.get("events") or []
    candidates = [row for row in events if row.get("name") == "SRV_RESPONSE_DONE"
                  and int(row.get("ts") or 0) >= int(request_start_wall_ms)]
    if not candidates:
        return None
    done = candidates[-1]
    response_seq = _event_data(done).get("response_seq")
    # T15与response.done的response_seq在现有埋点中可能相差1；请求开始时间已排除上一回复，不能因此丢弃T15。
    writes = [row for row in events if row.get("name") == "T15_AUDIO_TRACK_WRITE"
              and int(row.get("ts") or 0) >= int(request_start_wall_ms)]
    first_write = min((_event_data(row).get("event_mono_ms") for row in writes
                       if isinstance(_event_data(row).get("event_mono_ms"), (int, float))), default=None)
    return {"status": _event_data(done).get("status") or "completed",
            "response_seq": response_seq, "first_write_mono_ms": first_write}


def estimate_play_end_from_pcm(first_write_mono_ms, response_audio_ms: float, now_mono_ms: float):
    """只用已有T15和本回复PCM估计播放结束；估计值只用于调度，不能替代真实播放结束事件。"""
    if not isinstance(first_write_mono_ms, (int, float)) or response_audio_ms <= 0:
        return None
    predicted = float(first_write_mono_ms) + float(response_audio_ms)
    return {"predicted_play_end_mono_ms": predicted,
            "estimated_remaining_ms": max(0.0, predicted - float(now_mono_ms)),
            "source": "T15_first_write + per_response_PCM_duration",
            "not_actual_playback_end": True}


class SimClock:
    """模拟时钟：sleep只推进数值，绝不调用真实sleep或播放。"""

    def __init__(self, now_mono_ms: float = 0.0):
        self.now_mono_ms = float(now_mono_ms)
        self.sleeps_ms = []

    def sleep_ms(self, duration_ms: float) -> None:
        duration = max(0.0, float(duration_ms))
        self.sleeps_ms.append(duration)
        self.now_mono_ms += duration

    def wait_until(self, target_mono_ms: float) -> None:
        self.sleep_ms(float(target_mono_ms) - self.now_mono_ms)


class PlanRequestLedger:
    """campaign内计划ID一次性请求账本；先落盘claim，再允许HTTP请求。"""

    def __init__(self, path: Path, campaign_id: str = "default"):
        self.path = Path(path)
        self.campaign_id = campaign_id
        self.data = self._load()

    def _load(self) -> dict:
        if not self.path.is_file():
            return {"campaign_id": self.campaign_id, "requests": {}}
        value = json.loads(self.path.read_text(encoding="utf-8"))
        if value.get("campaign_id") != self.campaign_id:
            raise RuntimeError("请求账本campaign不匹配")
        value.setdefault("requests", {})
        return value

    def claimed(self, plan_id: str) -> bool:
        return plan_id in self.data["requests"]

    def claim(self, plan_id: str, run_label: str, requested_at_ms: int | None = None) -> dict:
        if self.claimed(plan_id):
            raise DuplicatePlanRequest("同计划ID已请求，禁止重复HTTP: " + plan_id)
        row = {"plan_id": plan_id, "run_label": run_label,
               "requested_at_ms": int(requested_at_ms if requested_at_ms is not None else time.time() * 1000),
               "status": "claimed_before_http"}
        self.data["requests"][plan_id] = row
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_name(self.path.name + ".tmp")
        tmp.write_text(json.dumps(self.data, ensure_ascii=False, indent=2), encoding="utf-8")
        os.replace(tmp, self.path)
        return row


class ReplyProgress:
    """一个物理计划ID对应的response；downlink_ms只在request时取基线，绝不使用会话累计值。"""

    def __init__(self, turns_at_request: int, downlink_at_request_ms: float,
                 request_mono_s: float, done_grace_ms: int = DEFAULT_DONE_GRACE_MS):
        self.turns_at_request = int(turns_at_request)
        self.downlink_at_request_ms = float(downlink_at_request_ms or 0)
        self.request_mono_s = float(request_mono_s)
        self.done_grace_ms = int(done_grace_ms)
        self.audio_ms = 0.0
        self.done_status = None
        self.play_end_mono_ms = None
        self.play_end_observed_mono_s = None
        self.last_state = None

    def _update_play_end(self, state: dict, now_mono_s: float) -> None:
        # 提前调度下一条时，上一回复的FOLLOW_UP不能被当前请求当成自己的播放结束。
        if int(state.get("turns") or 0) <= self.turns_at_request:
            return
        if state.get("state") == "FOLLOW_UP" and state.get("playing") is False \
                and state.get("follow_up_awaiting_playback", False) is False \
                and int(state.get("follow_up_start") or 0) > 0:
            if self.play_end_mono_ms is None:
                self.play_end_mono_ms = int(state["follow_up_start"])
                self.play_end_observed_mono_s = float(now_mono_s)

    def observe_playback_end_only(self, state: dict, now_mono_s: float) -> None:
        if self.done_status == "completed":
            self._update_play_end(state, now_mono_s)

    def observe(self, state: dict, now_mono_s: float, done_status: str | None = None) -> dict:
        self.last_state = state.get("state")
        cumulative = float(state.get("downlink_ms") or 0)
        self.audio_ms = max(0.0, cumulative - self.downlink_at_request_ms)
        if done_status is not None:
            self.done_status = done_status
        self._update_play_end(state, now_mono_s)
        return self.status(now_mono_s)

    def status(self, now_mono_s: float, wall_expired: bool = False) -> dict:
        base = {"audio_ms_this_response": round(self.audio_ms, 3),
                "done_status": self.done_status, "play_end_mono_ms": self.play_end_mono_ms,
                "turns_at_request": self.turns_at_request,
                "downlink_at_request_ms": self.downlink_at_request_ms}
        if self.audio_ms > MAX_REPLY_AUDIO_MS:
            return base | {"status": "response_audio_over_limit", "complete": False, "fail": True}
        if self.done_status == "completed" and self.play_end_mono_ms is not None:
            return base | {"status": "ready", "complete": True, "fail": False}
        if self.done_status not in (None, "completed") and self.play_end_mono_ms is not None:
            return base | {"status": "response_not_completed", "complete": False, "fail": True}
        if self.play_end_mono_ms is not None and self.done_status is None:
            waited_ms = (float(now_mono_s) - self.play_end_observed_mono_s) * 1000
            if waited_ms >= self.done_grace_ms:
                return base | {"status": "response_done_missing_after_playback", "complete": False, "fail": True}
            return base | {"status": "waiting_response_done", "complete": False, "fail": False}
        if wall_expired:
            return base | {"status": "response_boundary_timeout", "complete": False, "fail": True}
        if self.done_status == "completed":
            return base | {"status": "waiting_playback_end", "complete": False, "fail": False}
        return base | {"status": "waiting_response", "complete": False, "fail": False}


def transient_stop_reason(state: dict, active_seen: bool, phase: str,
                          explicit_terminal: bool = False, kws_once: dict | None = None) -> str | None:
    """LOCAL_LISTENING/IDLE本身永不终止；accepted_hit是已唤醒证据。RESTORING完全排除故障判定。"""
    if phase == "RESTORING":
        return None
    if state.get("state") not in ("IDLE", "LOCAL_LISTENING"):
        return None
    if active_seen and explicit_terminal:
        return "explicit_session_terminal"
    if not active_seen and kws_once and kws_once.get("saved") \
            and kws_once.get("reason") not in (None, "accepted_hit"):
        return "wake_window_closed_without_session"
    return None


def production_defect_reason(state: dict, phase: str, expects_quiet: bool = False) -> str | None:
    if phase != "RUNNING":
        return None
    if state.get("quiet_mode") is True and not expects_quiet:
        return "production_defect_unexpected_quiet"
    return None


def classify_not_attempted(status: str | None) -> str:
    if status and (status.startswith("not_attempted") or status.startswith("duplicate_plan")):
        return "NOT_TESTED"
    return "evaluated"
