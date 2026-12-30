from __future__ import annotations

import json
import sqlite3
from collections import defaultdict
from pathlib import Path

from .common import project_root, read_csv, write_csv, write_json
from .text import normalized_distance, normalize_text


def _texts(payload: dict) -> tuple[str, str]:
    user = payload.get("user_text") or payload.get("userText") or payload.get("transcript") or ""
    assistant = (payload.get("assistant_text") or payload.get("assistantText") or payload.get("answer_text")
                 or payload.get("response_text") or "")
    return str(user), str(assistant)


def run_timeline(output: Path) -> None:
    data_root = project_root().parent / "22-手机宠物-data"
    db_path = sorted(data_root.glob("voice_p0/*/databases/deskpet_capture.db"), reverse=True)[0]
    turn_inventory = sorted(data_root.glob("voice_p0/*/analysis/delivery/turn_inventory.csv"), reverse=True)[0]
    audio = {r["turn_id"]: r for r in read_csv(turn_inventory)}
    conn = sqlite3.connect(f"file:{db_path.as_posix()}?mode=ro", uri=True)
    conn.row_factory = sqlite3.Row
    real_sessions = {r[0] for r in conn.execute("SELECT id FROM sessions WHERE data_class='real'")}
    events_by_turn = defaultdict(list)
    events_by_session = defaultdict(list)
    event_rows = []
    for event in conn.execute("SELECT id,ts,session_id,turn_id,name,data FROM events ORDER BY ts,id"):
        if event["session_id"] not in real_sessions:
            continue
        item = dict(event)
        events_by_session[event["session_id"]].append(item)
        if event["turn_id"]:
            events_by_turn[event["turn_id"]].append(item)
        event_rows.append(item)
    turns = []
    for row in conn.execute("SELECT id,session_id,idx,started_at,ended_at,status,payload FROM turns WHERE data_class='real' ORDER BY session_id,idx"):
        payload = json.loads(row["payload"] or "{}")
        user, assistant = _texts(payload)
        info = audio.get(row["id"], {})
        turn = {"turn_id": row["id"], "session_id": row["session_id"], "turn_idx": row["idx"],
                "started_at": row["started_at"], "ended_at": row["ended_at"], "status": row["status"],
                "cloud_transcript": user, "assistant_response": assistant,
                "audio_scope": info.get("audio_scope", "session_concatenated"),
                "raw_path": info.get("raw_path", ""), "proc_path": info.get("proc_path", ""),
                "assistant_path": info.get("assistant_path", ""), "events": events_by_turn.get(row["id"], [])}
        turns.append(turn)
    # 老数据turn_id可能为空：仅在会话仅一轮时安全关联，避免把多轮事件硬配给某一轮。
    for turn in turns:
        if not turn["events"]:
            siblings = [x for x in turns if x["session_id"] == turn["session_id"]]
            if len(siblings) == 1:
                turn["events"] = events_by_session.get(turn["session_id"], [])

    timeline = []
    suspects = []
    for turn in turns:
        times = defaultdict(list)
        errors = []
        for event in turn["events"]:
            name = event["name"]
            low = name.lower()
            if "speech_started" in low:
                times["speech_started"].append(event["ts"])
            if "speech_stopped" in low:
                times["speech_stopped"].append(event["ts"])
            if "user_transcript" in low and "final" in low:
                times["transcript_final"].append(event["ts"])
            if "playhead" in low or "first_audio" in low:
                times["first_play"].append(event["ts"])
            if "play_end" in low:
                times["play_end"].append(event["ts"])
            if "response.done" in low or low in {"t12_done", "response_done"}:
                times["response_done"].append(event["ts"])
            if "error" in low or "failed" in low:
                errors.append(name)
        item = {k: v for k, v in turn.items() if k != "events"}
        for name, values in times.items():
            item[name + "_at"] = min(values)
            item[name + "_count"] = len(values)
        item["event_count"] = len(turn["events"])
        item["errors"] = "|".join(errors)
        timeline.append(item)
        first_play = min(times.get("first_play", [0])) if times.get("first_play") else 0
        speech_stop = max(times.get("speech_stopped", [0])) if times.get("speech_stopped") else 0
        if first_play and speech_stop and first_play < speech_stop and turn["assistant_response"]:
            suspects.append({"category": "用户讲话未结束可能提前回答", "turn_id": turn["turn_id"],
                             "session_id": turn["session_id"], "evidence": f"first_play={first_play}<speech_stop={speech_stop}",
                             "confidence": "event_candidate", "cloud_transcript": turn["cloud_transcript"],
                             "assistant_response": turn["assistant_response"], "raw_path": turn["raw_path"]})
        if turn["assistant_response"] and turn["cloud_transcript"] and normalized_distance(turn["assistant_response"], turn["cloud_transcript"]) <= 0.2:
            suspects.append({"category": "用户转录与助手回复高度相似疑似回采", "turn_id": turn["turn_id"],
                             "session_id": turn["session_id"], "evidence": "normalized_distance<=0.2",
                             "confidence": "text_candidate", "cloud_transcript": turn["cloud_transcript"],
                             "assistant_response": turn["assistant_response"], "raw_path": turn["raw_path"]})
        if not turn["cloud_transcript"] and turn["raw_path"]:
            suspects.append({"category": "有会话音频但该轮无云端转录", "turn_id": turn["turn_id"],
                             "session_id": turn["session_id"], "evidence": turn["audio_scope"],
                             "confidence": "needs_per_turn_audio", "cloud_transcript": "",
                             "assistant_response": turn["assistant_response"], "raw_path": turn["raw_path"]})

    by_session = defaultdict(list)
    for turn in timeline:
        by_session[turn["session_id"]].append(turn)
    for session_turns in by_session.values():
        session_turns.sort(key=lambda x: x["turn_idx"])
        for previous, current in zip(session_turns, session_turns[1:]):
            gap = (current.get("speech_started_at") or current["started_at"]) - (previous.get("speech_stopped_at") or previous["ended_at"] or previous["started_at"])
            if previous["cloud_transcript"] and current["cloud_transcript"] and 0 <= gap <= 600:
                suspects.append({"category": "连续讲话可能被错误拆成两轮", "turn_id": current["turn_id"],
                                 "session_id": current["session_id"], "evidence": f"gap_ms={gap}",
                                 "confidence": "timing_candidate", "cloud_transcript": previous["cloud_transcript"] + " / " + current["cloud_transcript"],
                                 "assistant_response": current["assistant_response"], "raw_path": current["raw_path"]})
            if previous["cloud_transcript"] and current["cloud_transcript"]:
                distance = normalized_distance(previous["cloud_transcript"], current["cloud_transcript"])
                if distance <= 0.3:
                    suspects.append({"category": "用户重复相近内容后才被处理候选", "turn_id": current["turn_id"],
                                     "session_id": current["session_id"], "evidence": f"distance={distance}",
                                     "confidence": "text_candidate", "cloud_transcript": previous["cloud_transcript"] + " / " + current["cloud_transcript"],
                                     "assistant_response": current["assistant_response"], "raw_path": current["raw_path"]})
            if previous["assistant_response"] and current["cloud_transcript"] and normalized_distance(previous["assistant_response"], current["cloud_transcript"]) <= 0.25:
                suspects.append({"category": "下一轮用户转录与上一轮播放相似", "turn_id": current["turn_id"],
                                 "session_id": current["session_id"], "evidence": "previous assistant vs current user",
                                 "confidence": "echo_candidate", "cloud_transcript": current["cloud_transcript"],
                                 "assistant_response": previous["assistant_response"], "raw_path": current["raw_path"]})
    write_csv(output / "turn_timeline.csv", timeline)
    write_csv(output / "real_event_timeline.csv", event_rows)
    write_csv(output / "timeline_suspects.csv", suspects)
    counts = defaultdict(int)
    for item in suspects:
        counts[item["category"]] += 1
    write_json(output / "timeline_summary.json", {"real_sessions": len(real_sessions), "real_turns": len(turns),
                                                   "real_events": len(event_rows), "suspects_by_category": dict(counts),
                                                   "note": "事件与文本候选不等于真实失败；需同源单轮音频或人工参考复核。"})
