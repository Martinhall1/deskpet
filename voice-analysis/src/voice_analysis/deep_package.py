from __future__ import annotations

import csv
import hashlib
import json
import math
import re
import shutil
import subprocess
import zipfile
from collections import OrderedDict
from pathlib import Path

import numpy as np

from .common import project_root, read_csv, read_jsonl, sha256_file, stable_id, write_csv, write_json
from .deep_plots import plot_pair_case
from .quality import analyze_samples, load_audio
from .text import normalized_distance

KIND_NAMES = {"disagreement": "模型分歧复核", "preprocess": "预处理退化候选", "unaccepted": "未接受候选",
              "repeat": "重复/纠错候选", "normal": "正常成功对照"}


def _json(path: Path, default=None):
    if not path.is_file():
        return default if default is not None else {}
    return json.loads(path.read_text(encoding="utf-8"))


def _float(value, default=0.0):
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _md(value) -> str:
    return str(value or "").replace("|", "\\|").replace("\n", "<br>")


def _source_from_path(path: str) -> str:
    name = Path(path).stem
    return re.sub(r"_(raw|proc)$", "", name)


def _select_cases(phase: Path) -> tuple[dict, dict, dict]:
    pairs = read_csv(phase / "raw_proc_36.csv")
    disagreements = read_csv(phase / "model_disagreement_27.csv")
    unaccepted = read_csv(phase / "unaccepted_188.csv")
    repeats = read_csv(phase / "repetition_cases.csv")
    selected, category_keys = OrderedDict(), {k: [] for k in KIND_NAMES}

    def add(kind: str, key: str):
        if key not in category_keys[kind]:
            category_keys[kind].append(key)
        selected[key]["categories"].add(kind)

    def source_case(row: dict, kind: str):
        key = "source:" + row["source_id"]
        if key not in selected:
            selected[key] = {"key": key, "source_id": row["source_id"], "categories": set(), "rows": {}, "repeats": []}
        selected[key]["rows"][kind] = row
        add(kind, key)
        return key

    for row in disagreements[:10]:
        source_case(row, "disagreement")
    degradation = [r for r in pairs if r.get("quality_degradation_candidate") == "True"]
    degradation.sort(key=lambda r: (_float(r.get("clip_delta_pct")) > 0.01, _float(r.get("aligned_snr_delta_db")) < -1,
                                    abs(_float(r.get("raw_proc_text_distance"))), abs(_float(r.get("aligned_snr_delta_db")))), reverse=True)
    for row in degradation[:10]:
        key = "source:" + row["source_id"]
        if key not in selected:
            selected[key] = {"key": key, "source_id": row["source_id"], "categories": set(), "rows": {}, "repeats": []}
        selected[key]["rows"]["pair"] = row
        add("preprocess", key)
    missed = [r for r in unaccepted if r.get("is_answered") != "True" and r.get("raw_path")]
    missed.sort(key=lambda r: ("双本地模型" not in r.get("speech_evidence", ""), -_float(r.get("silero_speech_ms_actual")), r["case_id"]))
    for row in missed[:10]:
        source_case(row, "unaccepted")
    repeat_rows = [r for r in repeats if r.get("source") == "capture_turns" and _float(r.get("review_priority")) >= 90
                   and r.get("first_raw_path") and r.get("test_like") != "True" and r.get("short_filler_only") != "True"]
    for row in repeat_rows[:5]:
        source_id = _source_from_path(row["first_raw_path"])
        source_key = "source:" + source_id
        if source_key in selected:
            key = source_key
        else:
            key = "repeat:" + row["case_id"]
            selected[key] = {"key": key, "source_id": source_id, "categories": set(), "rows": {}, "repeats": []}
        selected[key]["repeats"].append(row)
        add("repeat", key)
    excluded = {r["source_id"] for r in disagreements} | {r["source_id"] for r in unaccepted}
    pair_by_source = {r["source_id"]: r for r in pairs}
    normal = []
    unclear = ("听不太清", "没听清", "没跟上", "没接上", "你是想问", "嗯？")
    for item in read_csv(phase.parent / "asr_comparison.csv"):
        if item.get("role") != "raw" or not item.get("assistant_response") or not item.get("cloud_transcript") or not item.get("counterpart_path"):
            continue
        if len(item.get("cloud_transcript", "")) < 4 or any(x in item.get("assistant_response", "") for x in unclear):
            continue
        distance = min(normalized_distance(item.get("cloud_transcript", ""), item.get(key, ""))
                       for key in ("sensevoice_text", "paraformer_text", "counterpart_sensevoice_text", "counterpart_paraformer_text"))
        previous = pair_by_source.get(item["source_id"], {})
        row = dict(previous)
        row.update(case_id=previous.get("case_id") or stable_id("normal", item["source_id"]), source_id=item["source_id"],
                   raw_path=item["path"], proc_path=item["counterpart_path"], raw_sensevoice=item.get("sensevoice_text", ""),
                   raw_paraformer=item.get("paraformer_text", ""), proc_sensevoice=item.get("counterpart_sensevoice_text", ""),
                   proc_paraformer=item.get("counterpart_paraformer_text", ""), cloud_transcript=item.get("cloud_transcript", ""),
                   assistant_response=item.get("assistant_response", ""), audio_scope=item.get("audio_scope", ""),
                   normal_cloud_local_distance=distance,
                   normal_success_basis="cloud_response_coherent_candidate" if distance > 0.45 else "local_near_and_cloud_response_coherent")
        normal.append(row)
    preferred_normal = ["s256", "s901", "s936", "s260", "s829"]
    normal.sort(key=lambda r: (preferred_normal.index(r["source_id"]) if r["source_id"] in preferred_normal else 100,
                               "source:" + r["source_id"] in selected, r["source_id"] in excluded,
                               r.get("audio_scope") != "exact_turn", _float(r.get("normal_cloud_local_distance")), r["case_id"]))
    used_normal = set()
    for row in normal:
        if row["source_id"] in used_normal:
            continue
        used_normal.add(row["source_id"])
        key = "source:" + row["source_id"]
        if key not in selected:
            selected[key] = {"key": key, "source_id": row["source_id"], "categories": set(), "rows": {}, "repeats": []}
        if "pair" not in selected[key]["rows"]:
            selected[key]["rows"]["pair"] = row
        selected[key]["rows"]["normal"] = row
        add("normal", key)
        if len(used_normal) >= 5:
            break
    normal = [r for r in normal if r["source_id"] in used_normal]

    priority = set()
    for round_index in range(4):
        for kind in KIND_NAMES:
            for key in category_keys[kind]:
                if key not in priority:
                    priority.add(key)
                    break
    for key, case in selected.items():
        rows = case["rows"]
        identity = rows.get("pair") or rows.get("disagreement") or rows.get("unaccepted")
        case["case_id"] = identity["case_id"] if identity else (case["repeats"][0]["case_id"] if case["repeats"] else stable_id("case", key))
        case["priority"] = key in priority
    return selected, category_keys, {"pairs": pairs, "disagreements": disagreements, "unaccepted": unaccepted,
                                    "repeats": repeats, "normal_available": len(normal), "repeat_available": len(repeat_rows),
                                    "priority_count": len(priority)}


def _loudness(path: Path) -> float | None:
    try:
        import imageio_ffmpeg
        command = [imageio_ffmpeg.get_ffmpeg_exe(), "-hide_banner", "-nostats", "-i", str(path),
                   "-filter_complex", "ebur128=peak=true", "-f", "null", "-"]
        result = subprocess.run(command, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120)
        matches = re.findall(r"^\s*I:\s*(-?\d+(?:\.\d+)?)\s+LUFS", result.stderr, re.MULTILINE)
        return float(matches[-1]) if matches else None
    except Exception:
        return None


def _copy_audio(source: str, destination: Path, flac_threshold: int) -> dict:
    if not source or not Path(source).is_file():
        return {"exists": False, "src": "", "lufs": None, "rms_dbfs": None, "sample_rate": None, "duration_ms": None}
    source_path = Path(source)
    destination.parent.mkdir(parents=True, exist_ok=True)
    target = destination.with_suffix(".wav")
    if source_path.suffix.lower() == ".wav":
        shutil.copyfile(source_path, target)
    else:
        import imageio_ffmpeg
        command = [imageio_ffmpeg.get_ffmpeg_exe(), "-v", "error", "-y", "-i", str(source_path), "-c:a", "pcm_s16le", str(target)]
        result = subprocess.run(command, capture_output=True, timeout=120)
        if result.returncode != 0:
            raise RuntimeError(f"音频转换失败: {source_path.name}")
    if flac_threshold >= 0 and target.stat().st_size > flac_threshold:
        import soundfile as sf
        data, rate = sf.read(target, dtype="int16", always_2d=False)
        flac = target.with_suffix(".flac")
        sf.write(flac, data, rate, subtype="PCM_16")
        target.unlink()
        target = flac
    samples, rate, _ = load_audio(target)
    quality = analyze_samples(samples, rate)
    return {"exists": True, "src": target.name, "lufs": _loudness(target), "rms_dbfs": quality["rms_dbfs"],
            "peak_dbfs": quality["peak_dbfs"], "clip_pct": quality["clip_pct"], "sample_rate": rate,
            "duration_ms": round(len(samples) * 1000 / rate, 3), "format": target.suffix.lower().lstrip("."),
            "lossless": True, "source_sha256": sha256_file(source_path), "package_sha256": sha256_file(target)}


def _common_transcript(case: dict) -> dict:
    rows = case["rows"]
    pair = rows.get("pair", {})
    dis = rows.get("disagreement", {})
    un = rows.get("unaccepted", {})
    result = {"cloud_transcript": pair.get("cloud_transcript") or dis.get("cloud_transcript") or un.get("cloud_transcript", ""),
              "assistant_response": pair.get("assistant_response") or dis.get("assistant_response") or un.get("assistant_response", ""),
              "realtime_model": pair.get("realtime_model") or dis.get("realtime_model") or un.get("realtime_model", "UNKNOWN"),
              "audio_profile": pair.get("audio_profile") or dis.get("audio_profile") or un.get("audio_profile", "UNKNOWN"),
              "audio_scope": pair.get("audio_scope") or dis.get("audio_scope") or un.get("audio_scope", ""),
              "vad": pair.get("vad_silence_ms") or dis.get("vad_silence_ms") or "UNKNOWN"}
    if pair:
        result.update(raw_sensevoice=pair.get("raw_sensevoice", ""), raw_paraformer=pair.get("raw_paraformer", ""),
                      proc_sensevoice=pair.get("proc_sensevoice", ""), proc_paraformer=pair.get("proc_paraformer", ""))
    else:
        row = dis or un
        role = row.get("role")
        if role == "raw":
            result.update(raw_sensevoice=row.get("sensevoice_text", ""), raw_paraformer=row.get("paraformer_text", ""),
                          proc_sensevoice=row.get("counterpart_sensevoice_text", ""), proc_paraformer=row.get("counterpart_paraformer_text", ""))
        else:
            result.update(proc_sensevoice=row.get("sensevoice_text", ""), proc_paraformer=row.get("paraformer_text", ""),
                          raw_sensevoice=row.get("counterpart_sensevoice_text", ""), raw_paraformer=row.get("counterpart_paraformer_text", ""))
    return result


def _reason(case: dict) -> str:
    parts = []
    rows = case["rows"]
    if rows.get("disagreement"):
        row = rows["disagreement"]
        parts.append(f"模型分歧{row.get('category_A_H')}类（{row.get('evidence_level')}）：{row.get('suspected_cause')}")
    if rows.get("pair") and "preprocess" in case["categories"]:
        parts.append("预处理候选：" + rows["pair"].get("quality_degradation_reasons", ""))
    if rows.get("unaccepted"):
        row = rows["unaccepted"]
        parts.append(f"未接受候选：{row.get('probable_root_cause')}；{row.get('directedness')}；{row.get('upload_semantics')}")
    for repeat in case["repeats"]:
        parts.append(f"重复/纠错：{repeat.get('failure_candidacy')}；{repeat.get('why_second_succeeded')}")
    if "normal" in case["categories"]:
        parts.append("正常成功对照候选：已有云端转录与连贯回复；不排除同时带有其他候选标签，音质与语义仍需人工确认。")
    return "\n".join(parts)


def _timeline(case: dict) -> list[str]:
    rows = case["rows"]
    result = []
    dis = rows.get("disagreement", {})
    un = rows.get("unaccepted", {})
    pair = rows.get("pair", {})
    if dis.get("turn_context_json"):
        try:
            contexts = json.loads(dis["turn_context_json"])
            seen = set()
            for item in contexts:
                key = item.get("turn_id")
                if key in seen:
                    continue
                seen.add(key)
                result.append(f"轮次 {key}：start={item.get('started_at', '未知')}，end={item.get('ended_at', '未知')}，范围={item.get('audio_scope')}")
                if item.get("cloud_transcript"):
                    result.append(f"云端转录：{item['cloud_transcript']}")
                if item.get("assistant_response"):
                    result.append(f"朵朵回复：{item['assistant_response']}")
        except Exception:
            pass
        try:
            event = json.loads(dis.get("event_summary_json", "{}"))
            result.append(f"speech_started={event.get('speech_started_count', 0)}，speech_stopped={event.get('speech_stopped_count', 0)}，stay_quiet={event.get('stay_quiet_count', 0)}，错误事件={event.get('error_events') or '无关联记录'}")
        except Exception:
            pass
    if un:
        result.append(f"独立segment时间={un.get('segment_ts') or '未知'}；历史VAD={un.get('local_vad_status')}；播放={un.get('playing_state')}；交接={un.get('handoff_state')}")
        result.append(f"发送={un.get('cloud_sent_status')}；转录={un.get('transcript_status')}；stay_quiet={un.get('stay_quiet_count')}；上行关闭窗口={un.get('uplink_closed_window_status')}")
    if pair and not result:
        result.append(f"轮次={pair.get('turn_id') or '未知'}；start={pair.get('turn_started_at') or '未知'}；end={pair.get('turn_ended_at') or '未知'}")
    for repeat in case["repeats"]:
        result.append(f"第一次用户：{repeat.get('first_user_text')}；朵朵：{repeat.get('first_assistant_response') or '无回复记录'}")
        result.append(f"间隔 {_float(repeat.get('gap_ms')) / 1000:.3f} 秒；第二次用户：{repeat.get('second_user_text')}；朵朵：{repeat.get('second_assistant_response') or '无回复记录'}")
        result.append(f"第二次音量证据：{repeat.get('second_louder_evidence')}；成功原因：{repeat.get('why_second_succeeded')}")
    return result


def _case_metrics(case: dict) -> dict:
    pair = case["rows"].get("pair", {})
    if not pair:
        un = case["rows"].get("unaccepted", {})
        return {"Silero人声ms": un.get("silero_speech_ms_actual", "未知"), "raw RMS dBFS": un.get("raw_rms_dbfs_actual", "未知"),
                "SNR估计dB": un.get("snr_db_actual", "未知"), "有效人声证据": un.get("speech_evidence", "未知")}
    return {"raw/proc RMS dBFS": f"{pair.get('raw_rms_dbfs')} / {pair.get('proc_rms_dbfs')}",
            "raw/proc人声RMS dBFS": f"{pair.get('aligned_voice_rms_raw_dbfs')} / {pair.get('aligned_voice_rms_proc_dbfs')}",
            "raw/proc Peak dBFS": f"{pair.get('raw_peak_dbfs')} / {pair.get('proc_peak_dbfs')}",
            "人声增益中位dB": pair.get("voice_gain_median_db"), "raw/proc削波%": f"{pair.get('raw_clip_pct')} / {pair.get('proc_clip_pct')}",
            "同源SNR估计raw/proc dB": f"{pair.get('aligned_snr_raw_db')} / {pair.get('aligned_snr_proc_db')}",
            "对齐置信度": pair.get("alignment_confidence"), "严格共同时间戳": False}


def _uplink_candidates(inventory: list[dict]) -> dict[str, str]:
    result = {}
    for row in inventory:
        role = row.get("role", "").lower()
        if ("uplink" in role or "websocket" in role or role in {"actual_upload", "uploaded_pcm"}) and "attempted" not in role:
            result.setdefault(row.get("source_id"), row.get("path"))
    return result


def _build_cases(staging: Path, selected: dict, category_keys: dict, inventory: list[dict], flac_threshold: int) -> tuple[list[dict], dict]:
    page_cases = []
    path_map = {}
    uplinks = _uplink_candidates(inventory)
    for index, case in enumerate(selected.values(), 1):
        case_id = case["case_id"]
        case_dir = staging / "03_典型录音" / case_id
        case_dir.mkdir(parents=True, exist_ok=True)
        pair = case["rows"].get("pair", {})
        dis = case["rows"].get("disagreement", {})
        un = case["rows"].get("unaccepted", {})
        repeat = case["repeats"][0] if case["repeats"] else {}
        raw_path = pair.get("raw_path") or dis.get("raw_path") or un.get("raw_path") or repeat.get("first_raw_path", "")
        proc_path = pair.get("proc_path") or dis.get("proc_path") or un.get("proc_path") or repeat.get("first_proc_path", "")
        uplink_path = uplinks.get(case["source_id"], "")
        versions = {}
        for name, path in (("raw", raw_path), ("proc", proc_path), ("uplink", uplink_path)):
            versions[name] = _copy_audio(path, case_dir / f"{name}.wav", flac_threshold)
            if path and versions[name]["exists"]:
                versions[name]["src"] = f"../03_典型录音/{case_id}/{versions[name]['src']}"
                path_map[str(Path(path))] = f"03_典型录音/{case_id}/{Path(versions[name]['src']).name}"
        second_raw = repeat.get("second_raw_path", "")
        if second_raw and second_raw != raw_path:
            versions["second_raw"] = _copy_audio(second_raw, case_dir / "second_raw.wav", flac_threshold)
            if versions["second_raw"]["exists"]:
                versions["second_raw"]["src"] = f"../03_典型录音/{case_id}/{versions['second_raw']['src']}"
                path_map[str(Path(second_raw))] = f"03_典型录音/{case_id}/{Path(versions['second_raw']['src']).name}"
            second_proc = repeat.get("second_proc_path", "")
            if second_proc:
                second = _copy_audio(second_proc, case_dir / "second_proc.wav", flac_threshold)
                if second["exists"]:
                    path_map[str(Path(second_proc))] = f"03_典型录音/{case_id}/{Path(second['src']).name}"
        transcript = _common_transcript(case)
        transcript.update(case_id=case_id, source_id=case["source_id"], categories=[KIND_NAMES[x] for x in sorted(case["categories"])],
                          priority_review=case["priority"], raw_source_present=bool(raw_path), proc_source_present=bool(proc_path),
                          uplink_source_present=bool(uplink_path), uplink_note="无独立uplink文件；proc不等于云端实际接收" if not uplink_path else "角色字段标识uplink，仍无云端逐字节确认",
                          versions=versions, review_case_ids={kind: row.get("case_id") for kind, row in case["rows"].items()},
                          repeats=_sanitize_rows(case["repeats"], path_map), evidence_warning="无人工参考文本；本地模型一致非真值；分类为审查优先级，不是错误定论。")
        (case_dir / "transcript.json").write_text(json.dumps(transcript, ensure_ascii=False, indent=2), encoding="utf-8")
        timeline = _timeline(case)
        (case_dir / "timeline.json").write_text(json.dumps(timeline, ensure_ascii=False, indent=2), encoding="utf-8")
        context = [f"# {case_id}", "", f"来源ID：{case['source_id']}", f"类别：{', '.join(KIND_NAMES[x] for x in sorted(case['categories']))}",
                   f"优先20条：{'是' if case['priority'] else '否'}", "", "## 审查原因", "", _reason(case), "", "## 识别与回复", ""]
        for label, key in (("raw SenseVoice", "raw_sensevoice"), ("raw Paraformer", "raw_paraformer"),
                           ("proc SenseVoice", "proc_sensevoice"), ("proc Paraformer", "proc_paraformer"),
                           ("千问历史转录", "cloud_transcript"), ("朵朵实际回复", "assistant_response")):
            context += [f"- {label}：{transcript.get(key) or '无记录'}"]
        context += ["", "## 时间轴", ""] + [f"- {item}" for item in timeline]
        context += ["", "## 文件与证据边界", "", "- raw.wav/proc.wav为无损PCM；较大文件可能使用raw.flac/proc.flac，仍为无损PCM。",
                    "- 没有独立uplink时明确缺失，不以proc冒充云端实收。", "- 多轮拼接、自身播放、背景讲话和模型幻觉均需人工听音排除。"]
        (case_dir / "context.md").write_text("\n".join(context) + "\n", encoding="utf-8")
        plot_relative = ""
        if raw_path and proc_path and Path(raw_path).is_file() and Path(proc_path).is_file():
            metrics = pair or {**transcript, "quality_degradation_reasons": _reason(case)}
            image = plot_pair_case(case_id, Path(raw_path), Path(proc_path), staging / "04_图表" / "cases",
                                   title=f"{case_id} | {case['source_id']} | {', '.join(KIND_NAMES[x] for x in sorted(case['categories']))}", metrics=metrics)
            if image:
                plot_relative = f"../04_图表/cases/{image.name}"
        page_cases.append({**transcript, "id": case_id, "categories": [KIND_NAMES[x] for x in sorted(case["categories"])],
                           "priority": case["priority"], "reason": _reason(case), "timeline": timeline,
                           "metrics": _case_metrics(case), "versions": versions, "plot": plot_relative,
                           "evidence": "人工确认前均为候选；正常对照也不是人工真值"})
        print(f"phase1061 package cases {index}/{len(selected)}", flush=True)
    write_csv(staging / "02_统计数据" / "典型录音清单.csv", [
        {"case_id": c["id"], "source_id": c["source_id"], "priority20": c["priority"], "categories": "|".join(c["categories"]),
         "raw": c["versions"]["raw"].get("src"), "proc": c["versions"]["proc"].get("src"),
         "uplink": c["versions"]["uplink"].get("src"), "cloud_transcript": c.get("cloud_transcript"),
         "assistant_response": c.get("assistant_response"), "reason": c["reason"]} for c in page_cases])
    return page_cases, path_map


def _sanitize_rows(rows: list[dict], path_map: dict) -> list[dict]:
    result = []
    for row in rows:
        clean = {}
        for key, value in row.items():
            if any(secret in key.lower() for secret in ("api_key", "token", "password", "voiceprint", "embedding")):
                continue
            if "path" in key.lower() and value:
                text = str(value)
                clean[key] = path_map.get(text, Path(text).name)
            else:
                clean[key] = value
        result.append(clean)
    return result


def _sanitize_obj(value, key: str = ""):
    if isinstance(value, dict):
        return {k: _sanitize_obj(v, k) for k, v in value.items()
                if not any(secret in k.lower() for secret in ("api_key", "token", "password", "voiceprint", "embedding"))}
    if isinstance(value, list):
        return [_sanitize_obj(item, key) for item in value]
    if isinstance(value, str) and value and ("path" in key.lower() or re.search(r"(?:\b[A-Za-z]:[\\/]|/home/|/Users/)", value)):
        return Path(value).name
    return value


def _experiment_markdown(summary: dict) -> list[str]:
    lines = ["| 变体 | 电平 | n | 人声增益中位dB | 削波增加n | 相对原音候选改进/退化 | 相对生产候选改进/退化 | Silero保留中位 |",
             "|---|---|---:|---:|---:|---:|---:|---:|"]
    for row in summary.get("by_level", []):
        lines.append(f"| {row['variant']} | {row['level']} | {row['items']} | {row['median_reference_voice_gain_db']} | {row['clip_increased_items']} | {row['candidate_improved_vs_original']}/{row['candidate_degraded_vs_original']} | {row['candidate_improved_vs_production']}/{row['candidate_degraded_vs_production']} | {row['median_silero_retention']} |")
    return lines


def _deep_report(phase: Path, summary: dict, assets: dict, experiment: dict, selection_info: dict) -> str:
    disagreements = read_csv(phase / "model_disagreement_27.csv")
    unaccepted = read_csv(phase / "unaccepted_188.csv")
    repeats = read_csv(phase / "repetition_cases.csv")
    lines = ["# Phase 10.6.1 真实听觉问题深度诊断报告", "", "基线：3955718。仅离线分析，未修改生产音频配置/APK，未新增付费API。", "",
             "## 证据分级", "", "- **直接证据**：代码、音频样本、事件字段或可复算CSV直接支持。", "- **高概率推断**：多项证据一致，但缺人工真值或严格共同时间轴。", "- **尚未证实**：只有候选/模型分歧，不能归责。", "- **缺少数据**：历史未保留所需字段或音频。", "",
             "## 一、集合关联与去重", "", f"- 真实独立原始录音：{assets.get('real_independent_original_recordings_by_exact_content')}条，{assets.get('real_independent_original_duration_ms_exact_dedup', 0) / 60000:.2f}分钟；人工参考文本0。", f"- 36对精确raw/proc、27条模型分歧、52条预处理文本变化、188条未接受候选。交集：changed52∩disagree27=1，changed52∩unaccepted188=18，disagree27∩unaccepted188=19。", "- 重复/纠错扩展候选154条（Capture 71、聊天83）；排除测试/纯语气词64条，剩余50条只是优先审查候选，不是50次故障。", "",
             "## 二、27.4089dB与人声真实增益", "", f"- 27.4089dB来自3242个变更配对的全文件RMS中位数，其中3177个Desktop独立片段为27.5029dB；不能解释为正式会话人声被统一放大27.4dB。", f"- 36对精确样本全文件RMS增幅中位{summary['exact_36_aligned']['median_rms_delta_db']}dB；Silero/能量人声区估计逐帧增益中位{summary['exact_36_aligned']['median_active_or_voice_gain_db']}dB。", f"- raw/proc静音占比中位{summary['exact_36_median_raw_silence_pct']}%/{summary['exact_36_median_proc_silence_pct']}%，全文件RMS明显受静音、底噪和时长影响。", f"- 36对均为估计对齐，无逐帧共同时间戳；同源SNR下降{summary['exact_36_aligned_snr_decreased']}、上升{summary['exact_36_aligned_snr_improved']}，削波增加8对。全量20对削波增加。", "- 结论：27.4dB不是可直接认可的合理人声增益；实际链路存在局部削波、底噪放大和SNR下降候选，但也不能据此断言全部AGC有害。", "", "逐条RMS、Peak、人声RMS、削波、SNR、对齐、文本及频谱见02_统计数据/raw_proc对照.csv与04_图表/pairs。", "",
             "## 三、27条模型分歧逐条审查", "", "分类：H20、F5、A1、G1；exact_turn 9，多轮拼接18。双模型一致不是人工真值，回复存在也不证明云端语义理解正确。", "",
             "| 案例/来源 | 范围 | 本地raw/proc内容 | 云端转录 | 朵朵回复 | 类别 | 证据与可疑原因 |", "|---|---|---|---|---|---|---|"]
    for row in disagreements:
        local = f"raw/当前：{row.get('sensevoice_text')} / {row.get('counterpart_sensevoice_text')}"
        lines.append(f"| {_md(row['case_id']+'/'+row['source_id'])} | {row['audio_scope']} | {_md(local)} | {_md(row['cloud_transcript'])} | {_md(row['assistant_response'])} | {row['category_A_H']} | {_md(row['evidence_level']+'；'+row['suspected_cause']+'；'+row['secondary_labels'])} |")
    lines += ["", "具体含义：s936的raw同时含云端问题和朵朵回答，属于自身播放造成假分歧的A类；s45“多多/朵朵”为G类；s47短“嗯”仍列H，并带截断/本地错误次标签。没有足够证据把其余20条直接判为云端错误。", "",
              "## 四、188条未接受候选事件链", "", "- 66条已有回答或转录，是旧候选规则误报；97条是Desktop本地VAD/声纹门控片段，无云端会话证据；6条直接关联stay_quiet且未回答；19条原因未知。", "- 每条是否含人声、主动对朵朵、播放/交接、VAD、发送、speech_started/stopped、转录、stay_quiet、超时和修复覆盖均在unaccepted_188.csv逐列保留。缺字段写未知，不按失败填充。", "- 三修复历史解释：startup疑似23、stay_quiet相关10、visual tail可判定0；直接证实覆盖0。23和10是解释候选，不可相加为修复33次漏听。", "", "### 优先试听的具体候选", "", "| 来源 | 本地识别内容 | 历史VAD/事件 | 判断 |", "|---|---|---|---|"]
    for row in [r for r in unaccepted if r.get("is_answered") != "True"][:10]:
        lines.append(f"| {_md(row['source_id'])} | {_md(row.get('sensevoice_text')+' / '+row.get('counterpart_sensevoice_text'))} | {_md(row.get('local_vad_status')+'；'+row.get('other_local_filter_status'))} | {_md(row.get('probable_root_cause')+'；'+row.get('directedness'))} |")
    lines += ["", "## 五、用户重复讲话与纠错", "", "以下仅为文本/时间轴候选。正常强调、追问和纠正不自动认定系统故障；没有独立逐轮音频时不能判断第二次是否提高音量。", "", "| 第一次用户 | 第一次回复 | 间隔秒 | 第二次用户 | 第二次回复 | 证据边界 |", "|---|---|---:|---|---|---|"]
    for row in [r for r in repeats if _float(r.get("review_priority")) >= 90][:12]:
        lines.append(f"| {_md(row['first_user_text'])} | {_md(row['first_assistant_response'] or '无')} | {_float(row['gap_ms'])/1000:.3f} | {_md(row['second_user_text'])} | {_md(row['second_assistant_response'] or '无')} | {_md(row['why_second_succeeded'])} |")
    lines += ["", "## 六、离线增益/限幅/降噪实验", "", f"实际覆盖{experiment.get('selected_originals')}条原始录音、{experiment.get('variant_rows')}个音频版本；电平分布{experiment.get('level_counts')}，来源{experiment.get('cohort_counts')}；双模型识别错误{experiment.get('asr_errors')}。", experiment.get("level_definition", ""), experiment.get("production_definition", ""), experiment.get("candidate_warning", ""), ""]
    lines += _experiment_markdown(experiment)
    lines += ["", "DeepFilterNet在低电平样本出现严重电平丢失和Silero保留下降候选，不建议直接用于该链路。固定2×变化较小但仍有候选改进与退化并存；没有人工参考，不能宣称任何方案准确率提升，也不据此改生产参数。", "",
              "## 七、典型试听与资料包", "", f"案例类别候选数量：{ {k: len(v) for k, v in selection_info.get('category_keys', {}).items()} }；优先20条实际{selection_info.get('priority_count')}条。类别允许重叠，按来源去重；不足类别不虚构。", "",
              "## 八、下一轮最值得实施的三项代码修改（本轮未实施）", "", "1. **统一逐帧共同时间轴与实际上行诊断**：raw/proc/WebSocket接受/拒收/重连/speech事件使用同一monotonic坐标，保留实际上传PCM，解决历史无法严格对齐和proc语义不清。", "2. **补齐上行可靠性**：拒收帧有界重排队、退避和连接代次协同，同时保留keyword命中帧并审查handoff/建连缓冲溢出，针对真实首句/第二句丢失风险。", "3. **仅Debug实施分电平增益与软限幅A/B**：记录逐帧gain/noiseFloor/peak，按低/正常/高电平评估cap4/8和软限幅；真人标注前不改变正式默认值。", "",
              "## 九、仍需用户确认", "", "- 优先20条的正确文本、听不到/听错/截断/背景分类；无把握项留未知。", "- 约1米正常音量连续20次交流、第一次/第二次实际内容与音量；不能用离线模型代替真人验收。", "- 后续是否允许在Debug真机上进行分电平增益、软限幅和UNPROCESSED/MIC对照；正式配置保持现状直至有证据。"]
    return "\n".join(lines) + "\n"


def _chain_report(summary: dict) -> str:
    return f"""# 音频处理链路审查

## 流程与参数来源

```text
麦克风/厂商音频HAL（硬件或OriginOS隐式AGC：缺少数据，未证实）
  → AudioRecord PCM16/16kHz/mono
    natural: VOICE_COMMUNICATION；natural_mic: MIC
    AEC=false、NS=false；AutomaticGainControl只查询isAvailable，未create/enable
  → raw（AudioRecord输出，不等于未经系统处理的硬件原始声）
  → 每20ms计算rawPeak/upRawFloor/speechLike
  → 软件AGC：target=7000、max=24×、gain += (want-gain)×0.25
    speechLike: peak > max(40, floor×2.2) 且 peak <= 6000
    非speechLike缓慢更新floor；播放期冻结，播放结束特定条件重置
  → applyGain PCM16硬饱和[-32768,32767]
  → onMicFrame(KWS等) + onInput（上传/建连缓冲门控）
  → VoiceSession.sendUplink（有界pending；proc=本地WebSocket队列接受）
  → QwenOmniProvider WebSocket
  → server_vad或smart_turn_v2（依模型能力）；转录/回复/播放
```

关键代码（资料包内相对路径）：

- `05_关键源码/AudioEngine.kt`：201-258音源与AEC/NS/AGC能力；602-644软件AGC、播放冻结、硬增益和上传门控；782-790硬饱和。
- `05_关键源码/AudioProfile.kt`：natural/natural_mic音源、24×/7000、VAD0.35；其他profile仅实验，不代表全部同时叠加。
- `05_关键源码/DesktopListener.kt`：独立待机链，VOICE_RECOGNITION、40×/9000、UP0.6/DOWN0.15；Desktop proc无云端上传证据。
- `05_关键源码/VoiceSession.kt`：601-668唯一上行入口，pending丢弃计数、拒收和proc真实语义。
- `05_关键源码/QwenOmniProvider.kt`：144-187音频格式与server_vad/smart_turn_v2配置。
- `05_关键源码/AudioTiming.kt`：播放头时间坐标；播放尾窗修复与历史视觉尾窗问题区分。

## 对27.4dB十个问题的回答

1. **如何产生**：3242个全文件RMS差的中位数，不是单帧固定放大；Desktop片段占3177。
2. **参与处理**：正式软件AGC和硬饱和；AudioRecord系统音源可能含厂商处理，具体算法不可见；Desktop是另一独立链。
3. **固定/动态/多级**：正式为逐20ms动态增益、平滑、播放冻结后硬限幅；不是固定27.4dB。系统隐式增益是否叠加缺少数据。
4. **严格对齐**：否。36对均为等长样本序号或20ms包络DTW估计，无共同逐帧时间戳。
5. **静音统计偏差**：直接证据存在。raw/proc静音中位{summary['exact_36_median_raw_silence_pct']}%/{summary['exact_36_median_proc_silence_pct']}%。
6. **有效人声真实增益**：36对Silero/能量掩码估计中位{summary['exact_36_aligned']['median_active_or_voice_gain_db']}dB，不是严格人工人声真值。
7. **背景放大**：逐条noise_gain_median_db在CSV；非speechLike不主动增增益，但前一帧增益平滑和噪声底误判仍会放大底噪。
8. **削波/失真/突变**：精确36对8对削波增加，全量20对；逐条voice_gain_instability_db与volume_jump_count可复核。
9. **SNR是否改善**：同源估计下降{summary['exact_36_aligned_snr_decreased']}、上升{summary['exact_36_aligned_snr_improved']}；不是统一改善。
10. **硬件/系统AGC**：代码未启用Android AutomaticGainControl；硬件或OriginOS隐式AGC缺少可观测证据，不能称已关闭或不存在。

## 结论

27.4089dB作为全文件统计明显不能代表有效人声增益；36对人声区中位{summary['exact_36_aligned']['median_active_or_voice_gain_db']}dB更接近审查目标，但仍受估计对齐和自身播放影响。局部削波和SNR下降是直接风险信号，是否造成某条云端听错必须结合该条试听、上传证据和上下文，不能仅凭dB定罪。
"""


def _core_conclusions(summary: dict, experiment: dict) -> str:
    return f"""# 核心结论与待确认问题

| 问题 | 结论 | 证据等级 |
|---|---|---|
| 听不到前三原因 | 1) 本地门控/状态机未把有效讲话送入完整云端轮次；2) 启动、唤醒交接、播放尾窗造成首句/第二句时序丢失；3) 低电平与VAD/AGC不匹配 | 代码风险与部分事件为直接证据；历史具体覆盖为高概率推断，直接证实0条 |
| 听错前三原因 | 1) 多轮、自身播放、背景/多人声音污染对照与输入；2) 低电平经动态增益、底噪放大和局部削波改变识别条件；3) 云端Realtime转录/切分差异 | 前两项有直接样本/代码证据；云端为主因尚未证实 |
| 27.4dB是否明显有问题 | 该数字作为“人声增益”解释明显不合理；它主要是全文件RMS+静音占比+Desktop集合效应。真实处理仍有局部削波和SNR风险 | 直接统计证据；具体云端损害尚未证实 |
| 原始拾音是否足够 | 部分低电平raw仍可被两个本地模型识别，但不能据此取消全部增益；拾音可用性随样本显著变化 | 高概率推断；真人正常音量清晰度NOT TESTED |
| 千问Realtime是否主要瓶颈 | 27条中H20、F5、A1、G1，18条多轮拼接，无人工真值；不能认定Realtime是主要瓶颈 | 尚未证实 |
| GPU本地ASR价值 | 离线审计、第三意见、回归筛选价值已证实；替代正式Realtime、流式延迟和真人CER未验证 | 辅助价值直接证据；正式替代尚未证实 |
| 上轮修复历史覆盖 | startup疑似23、stay_quiet相关10、visual tail无法判定、直接证实0；不可相加为已修复33次漏听 | 候选覆盖高概率推断；直接历史归因缺数据 |
| 下一轮三项修改 | 共同时间轴/实际上传诊断；拒收重排队与handoff可靠性；Debug分电平增益+软限幅A/B | 建议，尚未在本轮实施 |
| 需要用户确认 | 优先20条标注；1米20次真人连续交流；后续Debug真机A/B授权 | 必需人工/真人数据 |

## 离线实验边界

本轮实际{experiment.get('selected_originals')}条原始录音、{experiment.get('variant_rows')}个版本；分布{experiment.get('level_counts')}。候选改进/退化不是准确率变化。DeepFilterNet退化候选显著，固定增益/AGC各方案未显示可脱离人工标注的统一收益。
"""


def _readme(selection_info: dict) -> str:
    return f"""# Duoduo Phase 10.6.1 Review

本资料包供独立审查。基线3955718，日期2026-12-30。仅本地生成，未上传第三方、未提交Git，不含API Key、Token、密码、声纹向量和本机绝对路径。

## 先读

1. `01_报告/核心结论与待确认问题.md`
2. `01_报告/Phase10.6.1深度诊断报告.md`
3. `01_报告/音频处理链路审查.md`
4. `02_统计数据/`逐条CSV（UTF-8 BOM，可用Excel或文本工具）

## 试听与标注

直接用现代浏览器打开 `06_试听页面/index.html`，无需安装、无需联网。必须保持 `03_典型录音`、`04_图表`、`06_试听页面` 相对目录不变。

也可在解压目录运行 `python 06_试听页面/serve.py`，再访问 `http://127.0.0.1:8766/06_试听页面/`。该服务器仅监听127.0.0.1并支持浏览器音频Range seek；不建议用不支持Range的`python -m http.server`做同步切换验收。

- 默认只显示优先20条，可切换全部案例。
- raw/proc/uplink共享一个播放游标；没有独立uplink时明确标无文件。
- 原音量与EBU R128 LUFS等响度对照明确分离；等响度向组内最低LUFS对齐且只衰减。
- 标注自动保存在浏览器localStorage，请导出JSON/CSV备份；页面不会上传任何内容。

## 典型录音

目录按案例ID组织，含raw、proc、存在的uplink、transcript.json、context.md、timeline.json。大文件可能为FLAC无损PCM，采样率不降低。类别允许重叠并按来源去重，优先20条实际{selection_info.get('priority_count')}条，不足类别按实际数量，不虚构样本。

## 证据边界

- 本地双模型一致不是人工正确文本；模型分歧不等于云端错误。
- proc只代表历史尝试提交或本地WebSocket队列接受，不是云端实收PCM。
- 多轮拼接不能硬配单轮云端转录；自身播放和背景声可能污染识别。
- 36对raw/proc没有严格共同逐帧时间戳；对齐与SNR均为估计。
- 没有人工参考文本，不统计真人CER、语义准确率或“准确率提升”。
"""


def _write_reports(staging: Path, output: Path, selection_info: dict) -> None:
    phase = output / "phase1061"
    summary = _json(phase / "summary.json")
    assets = _json(output / "asset_summary.json")
    experiment = _json(phase / "experiment" / "gain_experiment_summary.json")
    reports = staging / "01_报告"
    reports.mkdir(parents=True, exist_ok=True)
    (reports / "README.md").write_text(_readme(selection_info), encoding="utf-8")
    shutil.copyfile(output / "PHASE106_REPORT.md", reports / "Phase10.6完整分析报告.md")
    (reports / "Phase10.6.1深度诊断报告.md").write_text(_deep_report(phase, summary, assets, experiment, selection_info), encoding="utf-8")
    (reports / "音频处理链路审查.md").write_text(_chain_report(summary), encoding="utf-8")
    (reports / "核心结论与待确认问题.md").write_text(_core_conclusions(summary, experiment), encoding="utf-8")


def _write_statistics(staging: Path, output: Path, path_map: dict) -> None:
    phase = output / "phase1061"
    stats = staging / "02_统计数据"
    stats.mkdir(parents=True, exist_ok=True)
    assets = _json(output / "asset_summary.json")
    vad = _json(output / "vad_summary.json")
    rows = [{"metric": key, "value": value, "scope": "真实独立原始/全量资产，见Phase10.6报告"} for key, value in assets.items()
            if isinstance(value, (str, int, float, bool)) or value is None]
    rows += [{"metric": "silero_valid_speech_duration_ms_model_estimate", "value": vad.get("valid_speech_duration_ms"),
              "scope": "原始raw/recorder内容去重；模型估计，不是人工有效人声"}]
    write_csv(stats / "音频资产统计.csv", rows)
    mappings = {"raw_proc_36.csv": "raw_proc对照.csv", "model_disagreement_27.csv": "27条模型分歧.csv",
                "preprocess_changes_52.csv": "52条预处理差异.csv", "unaccepted_188.csv": "188条未接受候选.csv",
                "repetition_cases.csv": "用户重复讲话案例.csv", "failure_reason_classification.csv": "失败原因分类.csv",
                "cohort_overlaps.csv": "集合重叠.csv"}
    for source, target in mappings.items():
        rows = _sanitize_rows(read_csv(phase / source), path_map)
        if source == "raw_proc_36.csv":
            for row in rows:
                row["spectrum_chart"] = f"04_图表/pairs/{row['case_id']}.png"
        write_csv(stats / target, rows)
    experiment = read_csv(phase / "experiment" / "gain_experiment.csv")
    write_csv(stats / "增益实验对照.csv", _sanitize_rows(experiment, path_map))
    shutil.copyfile(phase / "experiment" / "gain_experiment_by_level.csv", stats / "增益实验分电平汇总.csv")
    write_json(stats / "增益实验摘要.json", _json(phase / "experiment" / "gain_experiment_summary.json"))
    write_json(stats / "Phase10.6.1统计摘要.json", _json(phase / "summary.json"))
    write_json(stats / "GPU基准.json", _sanitize_obj(_json(output / "gpu_benchmark.json")))


def _copy_plots_and_sources(staging: Path, output: Path) -> None:
    phase = output / "phase1061"
    plots = staging / "04_图表"
    plots.mkdir(parents=True, exist_ok=True)
    for path in (phase / "plots").glob("*.png"):
        shutil.copyfile(path, plots / path.name)
    pair_dest = plots / "pairs"
    pair_dest.mkdir(exist_ok=True)
    for path in (phase / "plots" / "pairs").glob("*.png"):
        shutil.copyfile(path, pair_dest / path.name)
    sources = staging / "05_关键源码"
    sources.mkdir(parents=True, exist_ok=True)
    root = project_root() / "app" / "src" / "main" / "java" / "com" / "deskpet" / "eyes"
    names = ["voice/AudioEngine.kt", "voice/AudioTiming.kt", "voice/VoiceSession.kt", "voice/QwenOmniProvider.kt",
             "voice/WakeWordEngine.kt", "voice/AudioProfile.kt", "voice/DesktopListener.kt", "voice/VoiceSettings.kt",
             "voice/ResponseLifecycle.kt", "core/capture/CaptureStore.kt"]
    for name in names:
        source = root / name
        if source.is_file():
            shutil.copyfile(source, sources / source.name)


def _write_page(staging: Path, cases: list[dict]) -> None:
    destination = staging / "06_试听页面"
    destination.mkdir(parents=True, exist_ok=True)
    template = (project_root() / "voice-analysis" / "assets" / "phase1061_review.html").read_text(encoding="utf-8")
    data = json.dumps(cases, ensure_ascii=False).replace("</", "<\\/")
    (destination / "index.html").write_text(template.replace("__DATA__", data), encoding="utf-8")
    (destination / "data.json").write_text(json.dumps(cases, ensure_ascii=False, indent=2), encoding="utf-8")
    shutil.copyfile(project_root() / "voice-analysis" / "src" / "voice_analysis" / "review_server.py", destination / "serve.py")
    (destination / "使用说明.txt").write_text("直接双击index.html，或运行python 06_试听页面/serve.py后打开http://127.0.0.1:8766/06_试听页面/。默认优先20条；原音量/等响度切换；标注自动本地保存，并导出JSON/CSV。不要移动03/04/06目录。除本地Range服务器外页面不联网。\n", encoding="utf-8")


def _validate_and_manifest(staging: Path) -> dict:
    cases = json.loads((staging / "06_试听页面" / "data.json").read_text(encoding="utf-8"))
    if sum(bool(case.get("priority")) for case in cases) != 20:
        raise RuntimeError("优先试听队列不是20条")
    missing = []
    for case in cases:
        case_dir = staging / "03_典型录音" / case["id"]
        for name in ("transcript.json", "context.md", "timeline.json"):
            if not (case_dir / name).is_file():
                missing.append(f"{case['id']}/{name}")
        for version in case.get("versions", {}).values():
            if version.get("exists"):
                target = (staging / "06_试听页面" / version["src"]).resolve()
                if staging.resolve() not in target.parents or not target.is_file():
                    missing.append(f"{case['id']}:{version.get('src')}")
        if case.get("plot"):
            target = (staging / "06_试听页面" / case["plot"]).resolve()
            if staging.resolve() not in target.parents or not target.is_file():
                missing.append(f"{case['id']}:{case['plot']}")
    if missing:
        raise RuntimeError("试听资源断链: " + json.dumps(missing[:20], ensure_ascii=False))
    forbidden = []
    absolute_pattern = re.compile(r"(?:\b[A-Za-z]:[\\/]|/home/|/Users/)")
    secret_pattern = re.compile(r"(?i)(api[_-]?key|access[_-]?token|secret[_-]?key|password)\s*[:=]\s*['\"]?[A-Za-z0-9_\-]{12,}")
    for path in staging.rglob("*"):
        if not path.is_file() or path.suffix.lower() in {".wav", ".flac", ".png"}:
            continue
        text = path.read_text(encoding="utf-8", errors="ignore")
        if absolute_pattern.search(text):
            forbidden.append({"file": str(path.relative_to(staging)), "issue": "absolute_path"})
        if secret_pattern.search(text):
            forbidden.append({"file": str(path.relative_to(staging)), "issue": "possible_secret"})
    if forbidden:
        raise RuntimeError("资料包脱敏校验失败: " + json.dumps(forbidden[:20], ensure_ascii=False))
    files = []
    for path in sorted(staging.rglob("*")):
        if path.is_file() and path.name != "MANIFEST.json":
            files.append({"path": path.relative_to(staging).as_posix(), "bytes": path.stat().st_size, "sha256": sha256_file(path)})
    manifest = {"files": len(files), "bytes": sum(x["bytes"] for x in files), "entries": files,
                "case_count": len(cases), "priority_count": 20, "offline_resource_links": "PASS",
                "privacy_scan": {"absolute_paths": 0, "possible_secrets": 0}, "external_dependencies": "试听页无外部依赖"}
    write_json(staging / "MANIFEST.json", manifest)
    return manifest


def _zip(staging: Path, zip_path: Path) -> dict:
    if zip_path.exists():
        zip_path.unlink()
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6, allowZip64=True) as handle:
        for path in sorted(staging.rglob("*")):
            if path.is_file():
                handle.write(path, path.relative_to(staging).as_posix())
    with zipfile.ZipFile(zip_path, "r") as handle:
        bad = handle.testzip()
        if bad:
            raise RuntimeError(f"ZIP CRC校验失败: {bad}")
        names = handle.namelist()
    digest = sha256_file(zip_path)
    return {"zip_path": str(zip_path), "bytes": zip_path.stat().st_size, "mib": round(zip_path.stat().st_size / 1048576, 3),
            "sha256": digest, "zip_entries": len(names), "crc_test": "PASS", "under_100mb": zip_path.stat().st_size <= 100 * 1024 * 1024}


def run_deep_package(output: Path) -> dict:
    phase = output / "phase1061"
    selected, category_keys, selection_info = _select_cases(phase)
    selection_info["category_keys"] = category_keys
    destination = output.parent / "Duoduo_Phase10.6.1_Review"
    zip_path = output.parent / "Duoduo_Phase10.6.1_Review.zip"
    inventory = read_csv(output / "asset_inventory.csv")
    flac_threshold = 2 * 1024 * 1024
    for attempt in range(2):
        if destination.exists():
            shutil.rmtree(destination)
        destination.mkdir(parents=True, exist_ok=True)
        cases, path_map = _build_cases(destination, selected, category_keys, inventory, flac_threshold)
        _write_reports(destination, output, selection_info)
        _write_statistics(destination, output, path_map)
        _copy_plots_and_sources(destination, output)
        _write_page(destination, cases)
        manifest = _validate_and_manifest(destination)
        result = _zip(destination, zip_path)
        result.update(case_count=len(cases), priority_count=sum(x["priority"] for x in cases),
                      category_candidate_counts={k: len(v) for k, v in category_keys.items()}, staging_path=str(destination),
                      manifest_files=manifest["files"], flac_threshold_bytes=flac_threshold)
        if result["under_100mb"] or attempt == 1:
            break
        flac_threshold = 0
    write_json(phase / "package_summary.json", result)
    print(json.dumps(result, ensure_ascii=False, indent=2), flush=True)
    return result
