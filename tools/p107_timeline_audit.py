#!/usr/bin/env python3
"""复核外部7组历史raw/proc偏移；输出不含对话文本，历史相关只作估计证据。"""
import json
import math
from pathlib import Path
import sys

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "voice-analysis" / "src"))
from voice_analysis.common import read_csv, read_jsonl, write_csv, write_json  # noqa: E402
from voice_analysis.quality import load_audio  # noqa: E402

DATA = ROOT.parent / "22-手机宠物-data" / "voice-analysis" / "run"
OUT = DATA / "phase107"
ARCHIVE = ROOT.parent / "22-手机宠物-data" / "voice_p0" / "20261229_233807" / "capture_archive"
EXTERNAL = {"s936": 1900, "s909": 1580, "s794": 1880, "s795": 1740, "s944": 1900, "s943": 1300, "s953": 1420}


def envelope(samples: np.ndarray) -> np.ndarray:
    count = int(math.ceil(len(samples) / 320))
    padded = np.pad(samples.astype(np.float64), (0, count * 320 - len(samples)))
    return np.sqrt(np.mean(padded.reshape(count, 320) ** 2, axis=1) + 1e-12)


def correlate(raw: np.ndarray, proc: np.ndarray) -> dict:
    # lag>0：proc 首帧与 raw 的 lag 帧对齐；lag<0 则相反。历史文件没有共同时间戳。
    scores = []
    for lag in range(-250, 251):
        if lag >= 0:
            left, right = raw[lag:], proc
        else:
            left, right = raw, proc[-lag:]
        n = min(len(left), len(right))
        if n < 20:
            scores.append((float("nan"), lag, n))
            continue
        a = left[:n]
        b = right[:n]
        a = a - np.mean(a)
        b = b - np.mean(b)
        denominator = float(np.std(a) * np.std(b))
        score = float(np.dot(a, b) / len(a) / denominator) if denominator > 1e-12 else 0.0
        scores.append((score, lag, n))
    ordered = sorted(scores, key=lambda item: item[0] if math.isfinite(item[0]) else -2, reverse=True)
    best = ordered[0]
    # 排除±2帧邻域后的次峰，用于标记不可靠周期/静音对齐。
    alternatives = [row for row in ordered[1:] if abs(row[1] - best[1]) > 2 and math.isfinite(row[0])]
    second = alternatives[0][0] if alternatives else 0.0
    # 与外部审查一致：正值表示 proc 相对 raw 向后移；同时保留本文相关器的原始lag符号。
    return {"estimated_offset_ms": -best[1] * 20, "correlation_lag_ms": best[1] * 20, "correlation": round(best[0], 4),
            "second_peak_correlation": round(second, 4), "peak_margin": round(best[0] - second, 4),
            "overlap_frames": best[2], "reliable": bool(best[0] >= 0.65 and best[0] - second >= 0.03 and best[2] >= 40)}


def session_events(source: str) -> list[dict]:
    events = []
    for path in (ARCHIVE / "index").glob("*.jsonl"):
        for row in read_jsonl(path):
            identities = {row.get("id"), row.get("session_id"), row.get("session_key"), row.get("sessionKey")}
            if source in identities:
                events.append(row)
    return events


def compact_event(row: dict) -> dict:
    data = row.get("data") or row.get("payload") or row.get("meta") or {}
    allowed = ["preroll_ms", "handoff_ms", "trunc_pre_ms", "trunc_handoff_ms", "gap_ms", "connect_ready_ms",
               "ring_dropped_ms", "source", "bytes", "reason", "capture_ms", "realtime_ms"]
    return {"type": row.get("type"), "name": row.get("name") or row.get("event"),
            "event_mono_ms": row.get("event_mono_ms"), "timestamp": row.get("timestamp") or row.get("created_at"),
            "data": {key: data.get(key) for key in allowed if key in data}}


def main() -> int:
    OUT.mkdir(parents=True, exist_ok=True)
    rows = {row["source_id"]: row for row in read_csv(DATA / "phase1061" / "raw_proc_36.csv") if row["source_id"] in EXTERNAL}
    report = []
    for source, external in EXTERNAL.items():
        row = rows.get(source)
        if not row:
            report.append({"source_id": source, "status": "MISSING_HISTORY", "external_offset_ms": external})
            continue
        raw, _, _ = load_audio(Path(row["raw_path"]))
        proc, _, _ = load_audio(Path(row["proc_path"]))
        correlation = correlate(envelope(raw), envelope(proc))
        events = [compact_event(item) for item in session_events(source)]
        useful = [item for item in events if item.get("name") in {
            "handoff", "uplink_rejected", "uplink_dropped", "T9_FIRST_UPLINK", "srv_speech_started", "srv_speech_stopped",
            "T10_LOCAL_LAST_SPEECH", "T11_SPEECH_STOPPED", "T12_RESPONSE_CREATED", "T18_RESPONSE_DONE",
            "session_stop", "session_end", "audio_start", "audio_stop"} or item.get("type") in {"session", "session_end"}]
        delta = correlation["estimated_offset_ms"] - external
        report.append({
            "source_id": source, "status": "OK", "external_offset_ms": external,
            **correlation, "delta_from_external_ms": delta,
            "external_reproduced_within_80ms": bool(correlation["reliable"] and abs(delta) <= 80),
            "raw_duration_ms": round(len(raw) * 1000 / 16000, 3),
            "proc_duration_ms": round(len(proc) * 1000 / 16000, 3),
            "duration_delta_ms": round((len(raw) - len(proc)) * 1000 / 16000, 3),
            "duration_delta_is_pcm_loss": False,
            "duration_note": "旧proc仅WebSocket本地接受子集，且可含pre/handoff；raw/proc长度差不能证明真实PCM缺失",
            "historical_alignment": "20ms_envelope_cross_correlation_estimate_not_exact_frame_match",
            "events": useful,
        })
    write_json(OUT / "timeline_audit.json", {"external_offsets_are_not_network_latency": True,
        "new_capture_exact_key": "sessionId+turnId+captureGeneration+frameSequence", "cases": report})
    write_csv(OUT / "timeline_audit.csv", [{key: value for key, value in row.items() if key != "events"} for row in report])
    print(json.dumps({"ok": True, "cases": len(report), "reproduced": sum(bool(row.get("external_reproduced_within_80ms")) for row in report),
                      "reliable": sum(bool(row.get("reliable")) for row in report), "output": str(OUT / "timeline_audit.json")}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
