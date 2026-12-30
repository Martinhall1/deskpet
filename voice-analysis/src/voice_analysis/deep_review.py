from __future__ import annotations

import json
import math
import sqlite3
from collections import Counter, defaultdict
from pathlib import Path

import numpy as np

from .common import project_root, read_csv, read_jsonl, stable_id, write_csv, write_json
from .inventory import is_real_asset
from .quality import analyze_samples, load_audio
from .text import normalized_distance, normalize_text

REASON_DISAGREE = "至少两个本地模型一致但云端转录显著不同"
REASON_CHANGED = "双模型均显示预处理前后内容显著变化"
REASON_UNACCEPTED = "本地识别有明确文本或Silero人声但历史VAD/门控未接受"


def _float(value, default=0.0):
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _int(value, default=0):
    try:
        return int(float(value))
    except (TypeError, ValueError):
        return default


def _json(value, default=None):
    try:
        return json.loads(value) if isinstance(value, str) else (value or (default if default is not None else {}))
    except (json.JSONDecodeError, TypeError):
        return default if default is not None else {}


def _contexts(row):
    return _json(row.get("turn_context_json"), [])


def _dedup(rows):
    result = {}
    for row in rows:
        result[(row.get("source_id"), row.get("role"))] = row
    return list(result.values())


def _case_id(row):
    return "case_" + stable_id("p1061", f"{row.get('source_id')}|{row.get('role')}").split("_", 1)[1][:12]


def _db_payload(payload):
    return _json(payload, {})


def load_context(output: Path) -> dict:
    data_root = project_root().parent / "22-手机宠物-data"
    delivery = sorted(data_root.glob("voice_p0/*/analysis/delivery"), reverse=True)[0]
    capture_db = sorted(data_root.glob("voice_p0/*/databases/deskpet_capture.db"), reverse=True)[0]
    chat_db = capture_db.with_name("deskpet_chat.db")
    comparison = read_csv(output / "asr_comparison.csv")
    quality = {r["asset_id"]: r for r in read_csv(output / "audio_quality.csv")}
    paired = {r["source_id"]: r for r in read_csv(output / "paired_quality.csv")}
    segments = {r["segment_id"]: r for r in read_csv(delivery / "segment_inventory.csv")}
    turns_csv = {r["turn_id"]: r for r in read_csv(delivery / "turn_inventory.csv")}
    vad = {r.get("content_sha256"): r for r in read_jsonl(output / "silero_vad_0_35.jsonl") if r.get("status") == "ok"}
    conn = sqlite3.connect(f"file:{capture_db.as_posix()}?mode=ro&immutable=1", uri=True)
    conn.row_factory = sqlite3.Row
    sessions, turns, events = {}, {}, []
    events_by_turn, events_by_session = defaultdict(list), defaultdict(list)
    for item in conn.execute("SELECT * FROM sessions WHERE data_class='real'"):
        row = dict(item)
        row["meta_dict"] = _db_payload(row.get("meta"))
        sessions[row["id"]] = row
    for item in conn.execute("SELECT * FROM turns WHERE data_class='real' ORDER BY session_id,idx"):
        row = dict(item)
        row["payload_dict"] = _db_payload(row.get("payload"))
        row["turn_inventory"] = turns_csv.get(row["id"], {})
        turns[row["id"]] = row
    for item in conn.execute("SELECT * FROM events ORDER BY ts,id"):
        row = dict(item)
        if row["session_id"] not in sessions:
            continue
        row["data_dict"] = _db_payload(row.get("data"))
        events.append(row)
        events_by_session[row["session_id"]].append(row)
        if row.get("turn_id"):
            events_by_turn[row["turn_id"]].append(row)
    conn.close()
    chat = []
    if chat_db.is_file():
        conn = sqlite3.connect(f"file:{chat_db.as_posix()}?mode=ro&immutable=1", uri=True)
        conn.row_factory = sqlite3.Row
        for item in conn.execute("SELECT id,session_id,ts,role,text,uuid,conversation_id,speaker FROM messages WHERE data_class='real' AND COALESCE(deleted_at,0)=0 ORDER BY ts,id"):
            chat.append(dict(item))
        conn.close()
    return dict(output=output, delivery=delivery, comparison=comparison, quality=quality, paired=paired,
                segments=segments, turns_csv=turns_csv, vad=vad, sessions=sessions, turns=turns,
                events=events, events_by_turn=events_by_turn, events_by_session=events_by_session, chat=chat)


def _row_turns(row, data):
    result = {}
    for context in _contexts(row):
        turn = data["turns"].get(context.get("turn_id"))
        if turn:
            result[turn["id"]] = turn
    return list(result.values())


def _row_events(row, data):
    turns = _row_turns(row, data)
    result = []
    for turn in turns:
        result.extend(data["events_by_turn"].get(turn["id"], []))
        if not data["events_by_turn"].get(turn["id"]):
            siblings = [x for x in data["turns"].values() if x["session_id"] == turn["session_id"]]
            if len(siblings) == 1:
                result.extend(data["events_by_session"].get(turn["session_id"], []))
    return sorted({event["id"]: event for event in result}.values(), key=lambda x: (x["ts"], x["id"]))


def _model_config(row, data):
    turns = _row_turns(row, data)
    turn = turns[0] if len(turns) == 1 else None
    session_id = turn["session_id"] if turn else (_contexts(row)[0].get("session_id") if _contexts(row) else "")
    session = data["sessions"].get(session_id, {})
    meta = dict(session.get("meta_dict", {}))
    payload = turn.get("payload_dict", {}) if turn else {}
    model = payload.get("model") or meta.get("model") or ""
    for event in data["events_by_session"].get(session_id, []):
        if event["name"] == "prompt_build" and event["data_dict"].get("model"):
            model = event["data_dict"]["model"]
    return {"realtime_model": model or "UNKNOWN", "audio_profile": meta.get("audio_profile", "UNKNOWN"),
            "vad_silence_ms": meta.get("vad_silence_ms", "UNKNOWN"), "follow_up_sec": meta.get("follow_up_sec", "UNKNOWN"),
            "gate_armed": meta.get("gate_armed", payload.get("gate_armed", "UNKNOWN")),
            "from_wake": meta.get("from_wake", "UNKNOWN"), "session_id": session_id,
            "turn_id": turn["id"] if turn else "", "turn_status": payload.get("status", ""),
            "turn_started_at": turn.get("started_at", "") if turn else "", "turn_ended_at": turn.get("ended_at", "") if turn else ""}


def _frame_metrics(samples, rate):
    size = int(rate * 0.02)
    count = int(np.ceil(len(samples) / size))
    padded = np.pad(samples, (0, count * size - len(samples)))
    frames = padded.reshape(count, size).astype(np.float64)
    rms = np.sqrt(np.mean(frames ** 2, axis=1) + 1e-16)
    peak = np.max(np.abs(frames), axis=1)
    return frames, 20 * np.log10(np.maximum(rms, 1e-8)), peak


def _align(raw, proc, rate):
    """等长时按样本序号；否则用20ms包络DTW。两种都没有历史共同时间戳。"""
    rf, rdb, _ = _frame_metrics(raw, rate)
    pf, pdb, _ = _frame_metrics(proc, rate)
    if len(rf) == len(pf):
        pairs = [(index, index) for index in range(len(pf))]
        denominator = float(np.sqrt(np.sum(raw.astype(np.float64) ** 2) * np.sum(proc.astype(np.float64) ** 2)))
        correlation = float(np.sum(raw.astype(np.float64) * proc.astype(np.float64)) / denominator) if denominator > 1e-12 else 0.0
        return rf, pf, pairs, max(0.0, min(1.0, correlation)), "same_frame_count_sample_index_estimated"
    import librosa
    band = max(0.15, min(0.6, 3.0 * rate * 0.02 / max(len(rdb), len(pdb), 1)))
    _, path = librosa.sequence.dtw(X=rdb[None, :], Y=pdb[None, :], metric="euclidean",
                                   global_constraints=True, band_rad=band, backtrack=True)
    path = path[::-1]
    best = {}
    for ri, pi in path:
        value = abs(float(rdb[ri] - pdb[pi]))
        if pi not in best or value < best[pi][0]:
            best[pi] = (value, int(ri))
    pairs = [(ri, pi) for pi, (_, ri) in sorted(best.items())]
    if not pairs:
        return rf, pf, pairs, 0.0, "20ms_envelope_banded_dtw_estimated"
    errors = [abs(rdb[ri] - pdb[pi]) for ri, pi in pairs]
    confidence = max(0.0, 1.0 - float(np.median(errors)) / 30.0)
    return rf, pf, pairs, confidence, "20ms_envelope_banded_dtw_estimated"


def _pair_detail(row, data):
    raw_path = Path(row["path"])
    proc_path = Path(row.get("counterpart_path") or "")
    result = {"case_id": _case_id(row), "source_id": row.get("source_id"), "turn_id": _model_config(row, data)["turn_id"],
              "raw_file": raw_path.name, "proc_file": proc_path.name, "raw_path": str(raw_path), "proc_path": str(proc_path),
              "raw_rms_dbfs": row.get("rms_dbfs"), "raw_snr_db": row.get("snr_estimate_db"),
              "raw_silero_speech_ms": row.get("silero_speech_ms"), "raw_sensevoice": row.get("sensevoice_text"),
              "raw_paraformer": row.get("paraformer_text"), "proc_sensevoice": row.get("counterpart_sensevoice_text"),
              "proc_paraformer": row.get("counterpart_paraformer_text"), "cloud_transcript": row.get("cloud_transcript"),
              "assistant_response": row.get("assistant_response")}
    result.update(_model_config(row, data))
    try:
        raw, rate, _ = load_audio(raw_path)
        proc, proc_rate, _ = load_audio(proc_path)
        if rate != proc_rate:
            raise ValueError("采样率不同")
        raw_q, proc_q = analyze_samples(raw, rate), analyze_samples(proc, rate)
        for prefix, metrics in (("raw", raw_q), ("proc", proc_q)):
            for key, value in metrics.items():
                result[f"{prefix}_{key}"] = value
        rf, pf, pairs, confidence, alignment_method = _align(raw, proc, rate)
        if not pairs:
            raise ValueError("raw/proc无法对齐")
        ri = np.array([x[0] for x in pairs], dtype=int)
        pi = np.array([x[1] for x in pairs], dtype=int)
        rrms = np.sqrt(np.mean(rf[ri] ** 2, axis=1) + 1e-16)
        prms = np.sqrt(np.mean(pf[pi] ** 2, axis=1) + 1e-16)
        rdb = 20 * np.log10(np.maximum(rrms, 1e-8))
        pdb = 20 * np.log10(np.maximum(prms, 1e-8))
        active = (rdb > -45) | (pdb > -45)
        quality = data["quality"].get(row["asset_id"], {})
        vad = data["vad"].get(quality.get("content_sha256"), {})
        raw_voice_frames = np.zeros(len(rf), dtype=bool)
        for segment in vad.get("segments", []):
            start = max(0, int(_float(segment.get("start_ms")) // 20))
            end = min(len(rf), int(math.ceil(_float(segment.get("end_ms")) / 20)))
            raw_voice_frames[start:end] = True
        voice = raw_voice_frames[ri]
        voice_mask_source = "raw_silero_vad_0_35_model_estimate"
        if not voice.any():
            voice = active
            voice_mask_source = "no_silero_frames_fallback_energy_active_not_human_reference"
        noise = (~raw_voice_frames[ri]) & (rdb <= -45)
        gains = pdb - rdb

        def rms_db(values):
            return round(20 * math.log10(max(math.sqrt(float(np.mean(values ** 2))), 1e-8)), 4) if len(values) else ""

        raw_voice_rms = rms_db(rrms[voice])
        proc_voice_rms = rms_db(prms[voice])
        raw_noise_rms = rms_db(rrms[noise])
        proc_noise_rms = rms_db(prms[noise])
        aligned_snr_raw = round(_float(raw_voice_rms) - _float(raw_noise_rms), 4) if raw_voice_rms != "" and raw_noise_rms != "" else ""
        aligned_snr_proc = round(_float(proc_voice_rms) - _float(proc_noise_rms), 4) if proc_voice_rms != "" and proc_noise_rms != "" else ""
        result.update(
            rms_delta_db=round(_float(proc_q["rms_dbfs"]) - _float(raw_q["rms_dbfs"]), 4),
            alignment_method=alignment_method, strict_common_timestamp=False,
            aligned_frames=len(pairs), raw_frames=len(rf), proc_frames=len(pf),
            aligned_coverage_pct=round(100 * len(pairs) / max(1, len(pf)), 3), alignment_confidence=round(confidence, 4),
            alignment_note="等长样本序号或DTW均为估计对齐；历史无逐帧共同时间戳，不能称严格时间同步",
            voice_mask_source=voice_mask_source, aligned_voice_frames=int(voice.sum()), aligned_noise_frames=int(noise.sum()),
            aligned_active_gain_median_db=round(float(np.median(gains[active])), 4) if active.any() else "",
            aligned_voice_rms_raw_dbfs=raw_voice_rms, aligned_voice_rms_proc_dbfs=proc_voice_rms,
            voice_gain_median_db=round(float(np.median(gains[voice])), 4) if voice.any() else "",
            voice_gain_p10_db=round(float(np.percentile(gains[voice], 10)), 4) if voice.any() else "",
            voice_gain_p90_db=round(float(np.percentile(gains[voice], 90)), 4) if voice.any() else "",
            noise_gain_median_db=round(float(np.median(gains[noise])), 4) if noise.any() else "",
            aligned_noise_rms_raw_dbfs=raw_noise_rms, aligned_noise_rms_proc_dbfs=proc_noise_rms,
            aligned_snr_raw_db=aligned_snr_raw, aligned_snr_proc_db=aligned_snr_proc,
            aligned_snr_delta_db=round(_float(aligned_snr_proc) - _float(aligned_snr_raw), 4) if aligned_snr_raw != "" and aligned_snr_proc != "" else "",
            snr_delta_db=round(_float(proc_q["snr_estimate_db"]) - _float(raw_q["snr_estimate_db"]), 4),
            clip_delta_pct=round(_float(proc_q["clip_pct"]) - _float(raw_q["clip_pct"]), 6),
            duration_delta_ms=round((len(proc) - len(raw)) * 1000 / rate, 3),
            voice_gain_instability_db=round(float(np.percentile(gains[voice], 90) - np.percentile(gains[voice], 10)), 4) if voice.any() else "",
        )
        signal_flags = []
        other_flags = []
        if _float(result["clip_delta_pct"]) > 0.01 or _float(proc_q["clip_pct"]) > 0.1:
            signal_flags.append("削波增加/偏高")
        if _float(result["aligned_snr_delta_db"] or result["snr_delta_db"]) < -1:
            signal_flags.append("同源SNR估计下降")
        if _float(result["voice_gain_instability_db"]) > 12:
            signal_flags.append("人声音量突变")
        if _float(row.get("raw_proc_text_distance")) >= 0.5:
            other_flags.append("双模型文本显著变化")
        if result["duration_delta_ms"] < -100:
            other_flags.append("proc时长缩短（不单独证明有效人声截断）")
        result["signal_degradation_candidate"] = bool(signal_flags)
        result["quality_degradation_candidate"] = bool(signal_flags or other_flags)
        result["signal_degradation_reasons"] = "|".join(signal_flags)
        result["quality_degradation_reasons"] = "|".join(signal_flags + other_flags) or "未发现明确信号退化"
        result["analysis_ok"] = True
    except Exception as exc:
        result.update(analysis_ok=False, analysis_error=f"{type(exc).__name__}: {exc}"[:500])
    return result


def _event_summary(events):
    names = Counter(event["name"] for event in events)
    speech_started = [event["ts"] for event in events if "speech_started" in event["name"].lower()]
    speech_stopped = [event["ts"] for event in events if "speech_stopped" in event["name"].lower()]
    quiet = [event for event in events if event["name"] == "stay_quiet"]
    errors = [event for event in events if "error" in event["name"].lower() or "failed" in event["name"].lower()]
    return {"event_count": len(events), "event_names": "|".join(sorted(names)),
            "speech_started_count": len(speech_started), "speech_stopped_count": len(speech_stopped),
            "speech_started_at": min(speech_started) if speech_started else "",
            "speech_stopped_at": max(speech_stopped) if speech_stopped else "",
            "stay_quiet_count": len(quiet), "stay_quiet_reasons": "|".join(str(x["data_dict"].get("reason", "")) for x in quiet),
            "error_count": len(errors), "error_events": "|".join(x["name"] for x in errors),
            "handoff_count": names.get("handoff", 0), "barge_count": names.get("barge", 0),
            "playhead_event_count": sum(count for name, count in names.items() if "play" in name.lower()),
            "uplink_rejected_count": names.get("uplink_rejected", 0)}


def _speech_evidence(row, data):
    quality = data["quality"].get(row["asset_id"], {})
    vad = data["vad"].get(quality.get("content_sha256"), {})
    local_texts = [row.get("sensevoice_text", ""), row.get("paraformer_text", "")]
    if row.get("role") != "raw":
        local_texts = [row.get("counterpart_sensevoice_text", ""), row.get("counterpart_paraformer_text", "")] + local_texts
    nonempty = sum(bool(text.strip()) for text in local_texts[:2])
    speech_ms = _float(vad.get("speech_ms", row.get("silero_speech_ms")))
    if nonempty >= 2 and normalized_distance(local_texts[0], local_texts[1]) < 0.5:
        level = "双本地模型相近（仍非人工真值）"
    elif speech_ms >= 300 and nonempty:
        level = "Silero与至少一个本地ASR支持含人声"
    elif speech_ms >= 300:
        level = "仅Silero支持，可能噪声/非中文/识别失败"
    else:
        level = "有效人声证据不足"
    return {"silero_speech_ms_actual": speech_ms, "local_nonempty_models": nonempty,
            "speech_evidence": level, "raw_rms_dbfs_actual": quality.get("rms_dbfs", row.get("rms_dbfs")),
            "snr_db_actual": quality.get("snr_estimate_db", row.get("snr_estimate_db"))}


def _directedness(row, events):
    text = row.get("cloud_transcript") or row.get("sensevoice_text") or ""
    quiet = [event for event in events if event["name"] == "stay_quiet"]
    if quiet:
        return "模型判为背景/非对朵朵；是否误判需人工听音"
    if any(word in normalize_text(text) for word in ("朵朵", "你好朵朵")):
        return "含唤醒/称呼，可能主动对朵朵"
    if row.get("assistant_response"):
        return "已有朵朵回复，是否主动讲话需结合语义"
    if row.get("audio_scope") == "standalone_segment":
        return "缺少对话上下文，无法判断是否主动对朵朵"
    return "无法确认"


def _unique_context_texts(row, field):
    result = {}
    for context in _contexts(row):
        text = str(context.get(field) or "").strip()
        if text:
            result[(context.get("turn_id"), text)] = text
    return list(result.values())


def _classify_disagreement(row, data, pair):
    scope = row.get("audio_scope")
    raw_text = normalize_text(row.get("sensevoice_text") if row.get("role") == "raw" else row.get("counterpart_sensevoice_text"))
    local = normalize_text(row.get("sensevoice_text") or row.get("counterpart_sensevoice_text"))
    cloud = normalize_text(" | ".join(_unique_context_texts(row, "cloud_transcript")))
    responses = _unique_context_texts(row, "assistant_response")
    response = normalize_text(" | ".join(responses))
    events = _row_events(row, data)
    quiet = any(event["name"] == "stay_quiet" for event in events)
    secondary = []
    response_fragments = [normalize_text(item) for item in responses]
    if any(len(item) >= 6 and item in raw_text for item in response_fragments):
        secondary.append("F:raw含朵朵回复/自身播放")
    if pair and pair.get("signal_degradation_candidate"):
        secondary.append("D:" + pair.get("signal_degradation_reasons", "信号退化候选"))
    if pair and _float(pair.get("duration_delta_ms")) < -100:
        secondary.append("E:proc较短但不等于有效人声截断")
    if cloud and response and cloud in raw_text and any(len(item) >= 6 and item in raw_text for item in response_fragments):
        return "A", "直接文本证据+待听音", "云端转录与回答均能在raw文本中对应；整段raw还含朵朵回答，筛选分歧主要来自自身播放/对照范围，而非已证实云端错误", secondary
    if response and raw_text and normalized_distance(response, raw_text) <= 0.25:
        return "F", "高概率推断", "raw与朵朵回复高度相似，存在自身播放/多轮拼接干扰", secondary
    if quiet:
        return "F", "直接事件+待确认", "发生stay_quiet；只能证明模型判为背景/非对朵朵，是否误过滤需人工听音", secondary
    if scope != "exact_turn":
        return "H", "缺少数据", "多轮会话拼接，不能把整段本地识别硬配到单轮云端转录", secondary
    if pair and pair.get("signal_degradation_candidate") and _float(row.get("raw_proc_text_distance")) >= 0.5:
        return "D", "高概率推断", "预处理前后文本显著变化且存在独立信号退化指标；仍无人工真值", secondary
    if pair and _float(pair.get("duration_delta_ms")) < -100 and local and raw_text and len(local) < len(raw_text) * 0.6:
        return "E", "高概率推断", "proc缩短且识别文本明显减少；是否丢失有效人声需听音", secondary
    canonical_local = local.replace("多多", "朵朵")
    canonical_cloud = cloud.replace("多多", "朵朵")
    if canonical_local and canonical_local == canonical_cloud:
        return "G", "直接文本证据", "朵朵/多多等称呼规范化差异，不构成已证实识别或语义错误", secondary
    if cloud and local and (cloud in local or local in cloud) and min(len(cloud), len(local)) <= 2 and max(len(cloud), len(local)) >= 6:
        secondary.append("E/C:短转录可能漏掉后续语音，也可能是本地多出误识别")
        return "H", "尚未证实", "云端仅保留极短语气词而本地另有内容；可能漏识别、切分或本地误识别，不能归为规范化差异", secondary
    return "H", "尚未证实", "无人工真值，无法判定本地或云端哪一方正确；回复存在也不证明语义理解正确", secondary


def _disagreement_rows(data, pairs):
    selected = _dedup([r for r in data["comparison"] if REASON_DISAGREE in r.get("suspected_reasons", "").split("|")])
    result = []
    for row in selected:
        config = _model_config(row, data)
        events = _row_events(row, data)
        pair = pairs.get((row.get("source_id"), row.get("role")), {})
        category, confidence, reason, secondary = _classify_disagreement(row, data, pair)
        contexts = list({(item.get("turn_id"), item.get("audio_scope")): item for item in _contexts(row)}.values())
        cloud_by_turn = _unique_context_texts(row, "cloud_transcript")
        responses_by_turn = _unique_context_texts(row, "assistant_response")
        result.append({"case_id": _case_id(row), "source_id": row.get("source_id"), "role": row.get("role"),
                       "audio_scope": row.get("audio_scope"), "raw_path": row["path"] if row["role"] == "raw" else row.get("counterpart_path", ""),
                       "proc_path": row.get("counterpart_path", "") if row["role"] == "raw" else row["path"],
                       "uplink_path": "", "uplink_evidence": "无独立uplink文件；proc不等于云端接收",
                       "sensevoice_text": row.get("sensevoice_text"), "paraformer_text": row.get("paraformer_text"),
                       "counterpart_sensevoice_text": row.get("counterpart_sensevoice_text"),
                       "counterpart_paraformer_text": row.get("counterpart_paraformer_text"),
                       "cloud_transcript": " | ".join(cloud_by_turn), "assistant_response": " | ".join(responses_by_turn),
                       "cloud_turns_json": json.dumps(cloud_by_turn, ensure_ascii=False),
                       "assistant_responses_json": json.dumps(responses_by_turn, ensure_ascii=False),
                       "realtime_model": config["realtime_model"], "audio_profile": config["audio_profile"],
                       "vad_silence_ms": config["vad_silence_ms"], "gate_armed": config["gate_armed"],
                       "turn_context_json": json.dumps(contexts, ensure_ascii=False),
                       "event_summary_json": json.dumps(_event_summary(events), ensure_ascii=False),
                       "cloud_min_distance": row.get("cloud_min_distance"), "raw_proc_text_distance": row.get("raw_proc_text_distance"),
                       "category_A_H": category, "secondary_labels": "|".join(dict.fromkeys(secondary)),
                       "evidence_level": confidence, "suspected_cause": reason,
                       "screening_caveat": "本地双模型一致不是人工真值；proc不是云端实收PCM；分类是审查优先级而非错误定论",
                       "human_confirmation_required": True})
    result.sort(key=lambda x: (x["audio_scope"] != "exact_turn", -_float(x["cloud_min_distance"]), x["case_id"]))
    return result


def _repair_coverage(row, data, events, config):
    summary = _event_summary(events)
    payload = _db_payload(data["turns"].get(config["turn_id"], {}).get("payload"))
    playback = _db_payload(payload.get("playback"))
    already_answered = payload.get("status") == "answered" or bool(payload.get("assistant_text"))
    stay_direct = summary["stay_quiet_count"] > 0 and not already_answered
    startup = (not already_answered and bool(config["from_wake"] is True or str(config["from_wake"]).lower() == "true")
               and config["turn_id"].endswith("_t1"))
    tail = bool(playback) and any(bool(playback.get(key)) for key in ("visual_tail_blocked", "uplink_tail_blocked", "play_tail_ms"))
    return {"startup_race_coverage": "疑似适用，缺首帧共同时间轴" if startup else "未见适用证据/已有回答",
            "visual_tail_fix_coverage": "可能适用" if tail else "历史播放尾窗字段缺失，无法归因",
            "stay_quiet_fix_coverage": "直接相关；是否误停仍需后续speech事件" if stay_direct else "不适用/无事件/已有回答",
            "repair_directly_proven": False}


def _unaccepted_rows(data):
    selected = _dedup([r for r in data["comparison"] if REASON_UNACCEPTED in r.get("suspected_reasons", "").split("|")])
    result = []
    for row in selected:
        config = _model_config(row, data)
        events = _row_events(row, data)
        event_info = _event_summary(events)
        segment = data["segments"].get(row.get("source_id"), {})
        turns = _row_turns(row, data)
        answered = any(turn.get("status") == "answered" for turn in turns) or bool(row.get("assistant_response"))
        if answered:
            root = "旧候选规则误报：该轮已回答/有转录"
            level = "直接数据证据"
        elif row.get("audio_scope") == "standalone_segment":
            root = "Desktop本地VAD/声纹门控片段；无云端会话证据，不能称上传后漏听"
            level = "直接来源证据"
        elif event_info["stay_quiet_count"]:
            root = "stay_quiet语义过滤；是否误伤需人工确认"
            level = "直接事件证据"
        elif row.get("audio_scope") == "session_concatenated":
            root = "多轮拼接且缺少逐轮事件绑定"
            level = "缺少数据"
        else:
            root = "未接受原因未知"
            level = "缺少数据"
        result.append({"case_id": _case_id(row), "source_id": row.get("source_id"), "role": row.get("role"),
                       "audio_scope": row.get("audio_scope"), "segment_ts": segment.get("ts", ""),
                       "segment_kind": segment.get("segment_kind", ""), "segment_outcome": segment.get("outcome", ""),
                       "vad_outcomes": row.get("vad_outcomes"), "cloud_transcript": row.get("cloud_transcript"),
                       "assistant_response": row.get("assistant_response"), "sensevoice_text": row.get("sensevoice_text"),
                       "paraformer_text": row.get("paraformer_text"), "counterpart_sensevoice_text": row.get("counterpart_sensevoice_text"),
                       "counterpart_paraformer_text": row.get("counterpart_paraformer_text"),
                       "raw_path": row["path"] if row["role"] == "raw" else row.get("counterpart_path", ""),
                       "proc_path": row.get("counterpart_path", "") if row["role"] == "raw" else row["path"],
                       "realtime_model": config["realtime_model"], "audio_profile": config["audio_profile"],
                       "is_answered": answered, "directedness": _directedness(row, events),
                       "playing_state": "有播放相关事件但窗口未知" if event_info["playhead_event_count"] else "缺少逐帧播放状态",
                       "handoff_state": "有handoff事件，缺逐帧映射" if event_info["handoff_count"] else "无交接事件/未覆盖",
                       "proc_present": bool(row.get("counterpart_path") or row["role"] != "raw"),
                       "local_vad_status": row.get("vad_outcomes") or "无历史VAD结果",
                       "cloud_sent_status": "无云端会话/不能证明发送" if row.get("audio_scope") == "standalone_segment" else "有proc也只证明尝试提交provider，云端实收未知",
                       "transcript_status": "有云端转录" if row.get("cloud_transcript") else "无云端转录",
                       "network_timeout_status": event_info["error_events"] or "无关联错误事件；不能证明网络正常",
                       "uplink_closed_window_status": "缺少逐帧上行门控与共同时间轴，无法判断",
                       "other_local_filter_status": event_info["stay_quiet_reasons"] or "未见其他已关联过滤事件",
                       "upload_semantics": "Desktop本地proc，无云端上传证据" if row.get("audio_scope") == "standalone_segment" else "proc仅为尝试/本地队列接受，不代表云端收到",
                       **event_info, **_speech_evidence(row, data), **_repair_coverage(row, data, events, config),
                       "probable_root_cause": root, "evidence_level": level,
                       "review_priority": (0 if answered else 40) + (30 if event_info["stay_quiet_count"] and not answered else 0) + (20 if row.get("audio_scope") == "exact_turn" else 0),
                       "needs_user_listening": True})
    result.sort(key=lambda x: (x["is_answered"], x["audio_scope"] != "standalone_segment", -_float(x["silero_speech_ms_actual"]), x["case_id"]))
    return result


def _turn_text(turn):
    payload = turn.get("payload_dict", {})
    return str(payload.get("user_text") or payload.get("transcript") or "")


def _turn_assistant(turn):
    return str(turn.get("payload_dict", {}).get("assistant_text") or "")


def _is_correction(text):
    normalized = normalize_text(text)
    return any(marker in normalized for marker in ("你听错", "听成", "我说的是", "不是这个", "不对是", "纠正", "你理解错",
                                                   "我不是告诉", "我没让你", "我没有说", "不是叫你", "不是让你", "不是"))


def _turn_repeats(data):
    turns = sorted(data["turns"].values(), key=lambda x: _int(x.get("started_at")))
    quality_by_path = {r["path"]: r for r in data["quality"].values()}
    result = []
    for index, first in enumerate(turns):
        first_text = _turn_text(first)
        if not first_text:
            continue
        for second in turns[index + 1:]:
            gap = _int(second.get("started_at")) - _int(first.get("ended_at") or first.get("started_at"))
            if gap > 180_000:
                break
            if gap < 0 or first["id"] == second["id"]:
                continue
            second_text = _turn_text(second)
            if not second_text:
                continue
            distance = normalized_distance(first_text, second_text)
            wake_repeat = "朵朵" in normalize_text(first_text) and "朵朵" in normalize_text(second_text) and distance <= 0.5
            correction = _is_correction(second_text)
            if distance > 0.35 and not wake_repeat and not correction:
                continue
            first_info = first.get("turn_inventory", {})
            second_info = second.get("turn_inventory", {})
            first_answer, second_answer = _turn_assistant(first), _turn_assistant(second)
            if correction:
                category, level = "用户纠正/反驳候选", "文本直接证据；系统是否先前错误需听音"
            elif not first_answer and second_answer:
                category, level = "第一次无回复、第二次有回复", "高概率推断"
            elif wake_repeat:
                category, level = "连续呼叫朵朵", "文本候选；可能是正常重复"
            else:
                category, level = "近似内容重复", "文本候选；不自动认定故障"
            louder = "缺少独立逐轮音频"
            if first_info.get("audio_scope") == "exact_turn" and second_info.get("audio_scope") == "exact_turn":
                rq = quality_by_path.get(first_info.get("raw_path"), {})
                sq = quality_by_path.get(second_info.get("raw_path"), {})
                if rq and sq:
                    delta = _float(sq.get("rms_dbfs")) - _float(rq.get("rms_dbfs"))
                    louder = f"第二轮整文件RMS变化{delta:+.4f}dB；非对齐人声响度"
            result.append({"case_id": stable_id("repeat", first["id"] + "|" + second["id"]),
                           "first_turn_id": first["id"], "second_turn_id": second["id"], "gap_ms": gap,
                           "first_user_text": first_text, "second_user_text": second_text,
                           "first_assistant_response": first_answer, "second_assistant_response": second_answer,
                           "first_raw_path": first_info.get("raw_path", ""), "second_raw_path": second_info.get("raw_path", ""),
                           "first_proc_path": first_info.get("proc_path", ""), "second_proc_path": second_info.get("proc_path", ""),
                           "first_audio_scope": first_info.get("audio_scope", "session_concatenated"),
                           "second_audio_scope": second_info.get("audio_scope", "session_concatenated"),
                           "text_distance": distance, "second_louder_evidence": louder,
                           "category": category, "evidence_level": level,
                           "why_second_succeeded": "第二次有回复；音频/网络/状态差异需事件或人工确认" if not first_answer and second_answer else "未证明第一次失败",
                           "source": "capture_turns"})
    return result


def _chat_repeats(data):
    chat = data["chat"]
    by_session = defaultdict(list)
    for row in chat:
        by_session[row["session_id"]].append(row)
    result = []
    for messages in by_session.values():
        for index, message in enumerate(messages):
            if message["role"] != "user" or not message.get("text"):
                continue
            following = messages[index + 1:]
            second = next((x for x in following if x["role"] == "user" and x.get("text")), None)
            if not second:
                continue
            first_answer = next((x for x in following if x["role"] == "assistant" and x.get("text")
                                 and _int(x["ts"]) < _int(second["ts"])), None)
            gap = _int(second["ts"]) - _int(message["ts"])
            if not 0 <= gap <= 180_000:
                continue
            distance = normalized_distance(message["text"], second["text"])
            correction = _is_correction(second["text"])
            wake = "朵朵" in normalize_text(message["text"]) and "朵朵" in normalize_text(second["text"]) and distance <= 0.5
            if distance > 0.35 and not correction and not wake:
                continue
            second_answer = next((x for x in messages if x["role"] == "assistant" and _int(x["ts"]) >= _int(second["ts"]) and x.get("text")), None)
            result.append({"case_id": stable_id("chatrepeat", str(message["id"]) + "|" + str(second["id"])),
                           "first_turn_id": "", "second_turn_id": "", "gap_ms": gap,
                           "first_user_text": message["text"], "second_user_text": second["text"],
                           "first_assistant_response": first_answer.get("text", "") if first_answer else "",
                           "second_assistant_response": second_answer.get("text", "") if second_answer else "",
                           "first_raw_path": "", "second_raw_path": "", "first_proc_path": "", "second_proc_path": "",
                           "first_audio_scope": "no_audio_mapping", "second_audio_scope": "no_audio_mapping",
                           "text_distance": distance, "second_louder_evidence": "无配对音频",
                           "category": "用户纠正候选" if correction else ("连续呼叫/重复候选" if wake or distance <= 0.35 else "文本候选"),
                           "evidence_level": "聊天文本候选；不自动认定故障", "why_second_succeeded": "缺少音频事件链，无法判断",
                           "source": "chat_history"})
    return result


def _annotate_repeats(rows):
    for row in rows:
        combined = row["first_user_text"] + row["second_user_text"] + row["first_assistant_response"] + row["second_assistant_response"]
        normalized_first = normalize_text(row["first_user_text"])
        normalized_second = normalize_text(row["second_user_text"])
        row["test_like"] = "测试第" in combined or "本地测试语音" in combined
        row["short_filler_only"] = normalized_first in {"嗯", "啊", "哦", "嗯嗯"} and normalized_second in {"嗯", "啊", "哦", "嗯嗯"}
        strong_correction = any(marker in normalized_second for marker in ("你听错", "我说的是", "我不是告诉", "你理解错", "不是叫你", "不是让你"))
        first_no_response_second_answered = not row["first_assistant_response"] and bool(row["second_assistant_response"])
        if row["test_like"] or row["short_filler_only"]:
            row["failure_candidacy"] = "排除出典型故障审查：测试消息或纯语气词"
            row["review_priority"] = 0
        elif first_no_response_second_answered:
            row["failure_candidacy"] = "典型交互失败候选；第二次成功原因仍未证明"
            row["review_priority"] = 100
        elif strong_correction:
            row["failure_candidacy"] = "用户明确纠错候选；需核对前一轮音频与回复"
            row["review_priority"] = 90
        elif row["source"] == "capture_turns" and row["gap_ms"] <= 120000:
            row["failure_candidacy"] = "真实重复/改述候选；可能为正常强调或追问"
            row["review_priority"] = 50 if row["category"] != "连续呼叫朵朵" else 35
        else:
            row["failure_candidacy"] = "文本候选；无音频或已有正常回答，不认定故障"
            row["review_priority"] = 10
    return rows


def _raw_row(row, by_source):
    if row.get("role") == "raw":
        return row
    return by_source.get((row.get("source_id"), "raw"))


def run_deep_review(output: Path) -> dict:
    data = load_context(output)
    destination = output / "phase1061"
    destination.mkdir(parents=True, exist_ok=True)
    by_source = {(r.get("source_id"), r.get("role")): r for r in data["comparison"]}
    exact = _dedup([r for r in data["comparison"] if r.get("role") == "raw" and r.get("audio_scope") == "exact_turn" and r.get("counterpart_path")])
    changed = _dedup([r for r in data["comparison"] if REASON_CHANGED in r.get("suspected_reasons", "").split("|")])
    disagree_source = _dedup([r for r in data["comparison"] if REASON_DISAGREE in r.get("suspected_reasons", "").split("|")])
    needed = {r["asset_id"]: r for r in exact + changed}
    for row in disagree_source:
        raw = _raw_row(row, by_source)
        if raw and raw.get("counterpart_path"):
            needed[raw["asset_id"]] = raw
    pair_rows = {}
    for index, row in enumerate(needed.values(), 1):
        detail = _pair_detail(row, data)
        pair_rows[row["source_id"]] = detail
        if index % 20 == 0:
            print(f"phase1061 acoustic {index}/{len(needed)}", flush=True)
    exact_rows = [pair_rows[r["source_id"]] for r in exact]
    changed_rows = []
    for row in changed:
        item = dict(row)
        detail = pair_rows.get(row["source_id"], {})
        for key in ("case_id", "raw_peak_dbfs", "proc_peak_dbfs", "raw_clip_pct", "proc_clip_pct", "raw_snr_dbfs", "proc_snr_dbfs",
                    "raw_silence_pct", "proc_silence_pct", "voice_gain_median_db", "noise_gain_median_db", "snr_delta_db",
                    "alignment_confidence", "quality_degradation_candidate", "quality_degradation_reasons"):
            if key == "raw_snr_dbfs":
                item["raw_snr_dbfs"] = detail.get("raw_snr_estimate_db", row.get("snr_estimate_db"))
            elif key == "proc_snr_dbfs":
                item["proc_snr_dbfs"] = detail.get("proc_snr_estimate_db", "")
            else:
                item[key] = detail.get(key, "")
        changed_rows.append(item)
    pair_map = {}
    for row in disagree_source:
        pair_map[(row["source_id"], row["role"])] = pair_rows.get(row["source_id"], {})
    disagreements = _disagreement_rows(data, pair_map)
    unaccepted = _unaccepted_rows(data)
    repeats = _annotate_repeats(_turn_repeats(data) + _chat_repeats(data))
    repeats.sort(key=lambda x: (-x["review_priority"], x["source"] != "capture_turns", x["gap_ms"], x["case_id"]))
    write_csv(destination / "raw_proc_36.csv", exact_rows)
    write_csv(destination / "preprocess_changes_52.csv", changed_rows)
    write_csv(destination / "model_disagreement_27.csv", disagreements)
    write_csv(destination / "unaccepted_188.csv", unaccepted)
    write_csv(destination / "repetition_cases.csv", repeats)
    failures = [{"case_id": x["case_id"], "cohort": "27条模型分歧", "category": x["category_A_H"], "evidence_level": x["evidence_level"],
                 "cause": x["suspected_cause"]} for x in disagreements]
    failures += [{"case_id": x["case_id"], "cohort": "188条未接受候选", "category": x["probable_root_cause"], "evidence_level": x["evidence_level"],
                  "cause": x["directedness"]} for x in unaccepted]
    write_csv(destination / "failure_reason_classification.csv", failures)
    cohorts = {"disagree27": set((r["source_id"], r["role"]) for r in disagree_source),
               "changed52": set((r["source_id"], r["role"]) for r in changed),
               "unaccepted188": set((r["source_id"], r["role"]) for r in _dedup([r for r in data["comparison"] if REASON_UNACCEPTED in r.get("suspected_reasons", "").split("|")]))}
    overlaps = []
    names = sorted(cohorts)
    for i, left in enumerate(names):
        for right in names[i + 1:]:
            overlaps.append({"left": left, "right": right, "shared_source_role": len(cohorts[left] & cohorts[right])})
    write_csv(destination / "cohort_overlaps.csv", overlaps)
    all_paired = [r for r in read_csv(output / "paired_quality.csv") if r.get("pair_analysis_ok") == "True" and r.get("exact_pcm") == "False"]
    def stats(rows):
        gains = [_float(r.get("active_gain_median_db") if r.get("active_gain_median_db") not in ("", None)
                         else r.get("voice_gain_median_db")) for r in rows
                 if (r.get("active_gain_median_db") not in ("", None) or r.get("voice_gain_median_db") not in ("", None))]
        return {"count": len(rows),
                "median_rms_delta_db": round(float(np.median([_float(r.get("rms_delta_db")) for r in rows])), 4) if rows else None,
                "active_or_voice_gain_sample_count": len(gains),
                "median_active_or_voice_gain_db": round(float(np.median(gains)), 4) if gains else None,
                "clip_increased_over_0_01pct": sum(_float(r.get("clip_delta_pct")) > 0.01 for r in rows),
                "note": "RMS是全文件指标；active/voice增益只统计有有效帧的子集，空值不按0dB计入"}
    profile_stats = {profile: stats([r for r in exact_rows if r.get("audio_profile") == profile])
                     for profile in sorted({r.get("audio_profile", "UNKNOWN") for r in exact_rows})}
    alignment_stats = {method: stats([r for r in exact_rows if r.get("alignment_method") == method])
                       for method in sorted({r.get("alignment_method", "UNKNOWN") for r in exact_rows})}
    summary = {"counts": {"exact_pairs": len(exact_rows), "disagreements": len(disagreements), "preprocess_changes": len(changed_rows),
                          "unaccepted": len(unaccepted), "repetition_candidates": len(repeats),
                          "capture_repetition_candidates": sum(x["source"] == "capture_turns" for x in repeats),
                          "chat_repetition_candidates": sum(x["source"] == "chat_history" for x in repeats)},
               "gain_by_scope": {"all_changed": stats(all_paired),
                                 "exact_36_previous_frame_method": stats([r for r in all_paired if "exact_turn" in r.get("audio_scope", "")]),
                                 "standalone_desktop": stats([r for r in all_paired if r.get("audio_scope") == "standalone_segment"]),
                                 "session_only": stats([r for r in all_paired if r.get("audio_scope") == "session_concatenated"])},
               "exact_36_aligned": stats(exact_rows),
               "exact_36_by_profile": profile_stats, "exact_36_by_alignment": alignment_stats,
               "exact_36_snr_improved_full_file_estimate": sum(_float(r.get("snr_delta_db")) > 1 for r in exact_rows),
               "exact_36_snr_decreased_full_file_estimate": sum(_float(r.get("snr_delta_db")) < -1 for r in exact_rows),
               "exact_36_aligned_snr_improved": sum(_float(r.get("aligned_snr_delta_db")) > 1 for r in exact_rows if r.get("aligned_snr_delta_db") != ""),
               "exact_36_aligned_snr_decreased": sum(_float(r.get("aligned_snr_delta_db")) < -1 for r in exact_rows if r.get("aligned_snr_delta_db") != ""),
               "exact_36_aligned_snr_measurable": sum(r.get("aligned_snr_delta_db") != "" for r in exact_rows),
               "exact_36_voice_mask_fallback": sum(str(r.get("voice_mask_source", "")).startswith("no_silero") for r in exact_rows),
               "exact_36_median_raw_silence_pct": round(float(np.median([_float(r.get("raw_silence_pct")) for r in exact_rows])), 4) if exact_rows else None,
               "exact_36_median_proc_silence_pct": round(float(np.median([_float(r.get("proc_silence_pct")) for r in exact_rows])), 4) if exact_rows else None,
               "disagreement_categories": dict(Counter(x["category_A_H"] for x in disagreements)),
               "disagreement_scopes": dict(Counter(x["audio_scope"] for x in disagreements)),
               "repetition_typical_review_candidates": sum(x["review_priority"] >= 35 for x in repeats),
               "repetition_excluded_test_or_filler": sum(x["review_priority"] == 0 for x in repeats),
               "unaccepted_categories": dict(Counter(x["probable_root_cause"] for x in unaccepted)),
               "repair_coverage": {"startup_suspect": sum(x["startup_race_coverage"].startswith("疑似") for x in unaccepted),
                                   "stay_quiet_related": sum(x["stay_quiet_fix_coverage"].startswith("直接") for x in unaccepted),
                                   "visual_tail_possible": sum(x["visual_tail_fix_coverage"] == "可能适用" for x in unaccepted),
                                   "directly_proven": sum(bool(x["repair_directly_proven"]) for x in unaccepted)},
               "evidence_warning": "对齐为估计、本地模型一致非真值、Desktop proc非云端上传证明；无人工标注不统计准确率。"}
    write_json(destination / "summary.json", summary)
    write_json(destination / "review_data.json", {"pairs": exact_rows, "disagreements": disagreements,
                                                   "changed": changed_rows, "unaccepted": unaccepted, "repeats": repeats})
    print(json.dumps(summary, ensure_ascii=False, indent=2), flush=True)
    return summary
