#!/usr/bin/env python3
"""Phase 10.8 已保存真实 PCM 的受控离线 KWS 网格；不连接云端。"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import wave

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
TOOLS = ROOT / "tools"
for path in (TOOLS, TOOLS / "phase92", TOOLS / "phase94", TOOLS / "phase96", TOOLS / "phase99"):
    sys.path.insert(0, str(path))
from common import require_target, run  # noqa: E402
import phase5_tests as p5  # noqa: E402
import p108_kws_matrix as kws  # noqa: E402
import p108_close_physical as close  # noqa: E402

OUT = TOOLS / "output" / "p108" / "saved_pcm"
WAKE_RUN = TOOLS / "output" / "p108" / "kws_matrix" / "20261231_151231_wake_physical"
CLOSE_RUNS = TOOLS / "output" / "p108" / "close_physical"
THRESHOLDS = (0.15, 0.20, 0.25, 0.30, 0.35)
FRAMES = (3200, 640)
OFFSETS = (0, 20, 40, 60, 80)
BASELINE = {"wake": "100ms_t0.25", "close": "20ms_t0.25"}


def safe_name(value):
    return re.sub(r"[^A-Za-z0-9_.-]", "_", value)


def config_name(config):
    return "{}ms_t{}".format(config["frame_bytes"] // 32, config["threshold"])


def configs():
    return [{"frame_bytes": frame, "threshold": threshold, "score": 1.5}
            for frame in FRAMES for threshold in THRESHOLDS]


def sha256(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def wake_samples():
    rows = []
    for report_path in sorted(WAKE_RUN.glob("*/round_*/round.json")):
        report = json.loads(report_path.read_text(encoding="utf-8"))
        pcm = report_path.parent / "actual_kws_input.wav"
        if not pcm.is_file():
            continue
        sample_id = report["id"]
        rows.append({
            "key": safe_name(sample_id + "_" + report_path.parent.name),
            "id": sample_id, "round": report["round"], "path": str(pcm),
            "expected": bool(report["expected"]),
            "group": "D_F" if sample_id.startswith("conversation_") else "standard",
            "reference_text": report.get("reference_text", ""),
            "http_valid": report.get("http_valid") is True,
            "physical_pass": report.get("pass"),
            "prefix_complete": False,
            "decision_eligible": True,
            "note": "startWakeTest后才arm，开头约600–800ms可能缺失；仅离线诊断，不冒充物理通过",
        })
    return rows


def offset_samples():
    rows = []
    for name in ("d", "f"):
        path = TOOLS / "output" / "p108" / "conversation" / name / "kws_input.wav"
        rows.append({"key": name.upper() + "_actual_full", "id": "conversation_" + name.upper(),
                     "round": 1, "path": str(path), "expected": True, "group": "D_F",
                     "reference_text": "D/F实际会话PCM", "http_valid": True, "physical_pass": None,
                     "prefix_complete": True, "decision_eligible": True,
                     "note": "既有D/F实际KWS输入的起点相位诊断；只有2份，不冒充物理通过率"})
    return rows


def close_samples():
    audit_path = CLOSE_RUNS / "physical_audit.json"
    audit = json.loads(audit_path.read_text(encoding="utf-8"))
    audited = {str(Path(row["round_path"])): row for row in audit["rows"]}
    rows = []
    for report_path in sorted(CLOSE_RUNS.glob("*/round_*/round.json")):
        pcm = report_path.parent / "kws_input_playing_only.wav"
        if not pcm.is_file():
            continue
        report = json.loads(report_path.read_text(encoding="utf-8"))
        scenario = report.get("scenario", "external")
        # 本轮决策集：新八条件24份正词 + 自身复述8 + 普通负词3 + 背景新闻3；旧正词不重复解码。
        if scenario == "external" and "_cont_phone" not in report_path.parent.parent.name:
            continue
        audit_row = audited.get(str(report_path), {})
        evidence = report.get("frame_input_evidence", {})
        timing = evidence.get("physical_timing", {})
        runs = evidence.get("playing_runs") or []
        expected = scenario == "external"
        onset = None
        if timing.get("http_ms_from_capture") is not None and runs:
            onset = timing["http_ms_from_capture"] - runs[0].get("start_ms_from_capture", 0)
        text_consistent = audit_row.get("reason") != "reference_text_mismatch"
        final_fixed = report_path.parent.parent.name.startswith("20261231_031623_after_text_snapshot")
        # 外部正负样本必须有有效HTTP拉流；正词还必须有近似起点，才能判断命中窗口。
        eligible = bool(audit_row.get("http_valid", report.get("physical_play", {}).get("valid_trial")))
        if expected:
            eligible = eligible and onset is not None
        elif scenario == "self_replay":
            eligible = final_fixed
        note = "离线playing=true实际KWS输入；不替代物理判定"
        if scenario == "self_replay":
            note = "自身复述只评价raw acoustic candidate；最终文本守卫以修复后物理轮为准"
            if not text_consistent:
                note += "；参考文本不一致，NOT_TESTED，不进入支配筛选"
            elif not final_fixed:
                note += "；修复前结果仅诊断，不作为最终PASS"
        rows.append({
            "key": safe_name(report_path.parent.parent.name + "_" + report_path.parent.name),
            "id": report_path.parent.parent.name, "round": int(report_path.parent.name.rsplit("_", 1)[-1]), "path": str(pcm),
            "scenario": scenario, "clip": report.get("clip"), "expected": expected,
            "group": scenario, "reference_text": report.get("reference_text", ""),
            "window_ms": [onset + 200, onset + 2200] if onset is not None else None,
            "http_valid": audit_row.get("http_valid"), "physical_pass": audit_row.get("pass"),
            "text_consistent": text_consistent, "final_fixed": final_fixed,
            "physical_candidates": report.get("final_state", {}).get("playback_close_candidates"),
            "physical_hits": report.get("final_state", {}).get("playback_close_hits"),
            "text_rejected": report.get("final_state", {}).get("playback_close_text_rejected"),
            "decision_eligible": eligible, "prefix_complete": True, "note": note,
        })
    return rows


def evaluate(sample, result):
    if not result.get("ok"):
        return {"status": "NOT_TESTED", "hit": None, "reason": result.get("error", "decode_failed")}
    hits = result.get("hits", result.get("official_hits", 0)) or 0
    keyword = result.get("keyword") or ""
    first_hit_ms = result.get("first_hit_ms")
    if sample["expected"]:
        in_window = bool(keyword) and sample.get("window_ms") is not None and sample["window_ms"][0] <= first_hit_ms <= sample["window_ms"][1]
        return {"status": "PASS" if in_window else "FAIL", "hit": in_window,
                "keyword": keyword, "hits": hits, "first_hit_ms": first_hit_ms,
                "outside_window_candidate": bool(keyword) and not in_window,
                "reason": "hit_in_window" if in_window else ("outside_window" if keyword else "miss")}
    false_positive = bool(keyword) or hits > 0
    return {"status": "FAIL" if false_positive else "PASS", "hit": false_positive,
            "keyword": keyword, "hits": hits, "first_hit_ms": first_hit_ms,
            "reason": "false_positive" if false_positive else "no_candidate"}


def wake_evaluate(sample, result):
    if not result.get("ok"):
        return {"status": "NOT_TESTED", "hit": None, "reason": result.get("error", "decode_failed")}
    hits = result.get("official_hits", 0) or 0
    events = kws.event_summary(result)
    keyword = events[0]["keyword"] if events else ""
    positive = bool(sample["expected"])
    hit = hits > 0
    passed = hit if positive else not hit
    return {"status": "PASS" if passed else "FAIL", "hit": hit,
            "keyword": keyword, "hits": hits, "events": events,
            "first_hit_ms": events[0].get("feed_end_ms") if events else None,
            "reason": "hit" if hit else "no_hit"}


def summarize(samples, records, kind):
    eligible_keys = {sample["key"] for sample in samples if sample.get("decision_eligible")}
    selected = [r for r in records if r["sample_key"] in eligible_keys]
    names = [config_name(c) for c in configs()]
    aggregate = {}
    for name in names:
        rows = [r for r in selected if r["config"] == name]
        positives = [r for r in rows if r["expected"]]
        negatives = [r for r in rows if not r["expected"]]
        item = {
            "positive_hit": sum(r["evaluation"].get("hit") is True for r in positives),
            "positive_total": len(positives),
            "negative_false_positive": sum(r["evaluation"].get("hit") is True for r in negatives),
            "negative_total": len(negatives),
            "not_tested": sum(r["evaluation"]["status"] == "NOT_TESTED" for r in rows),
        }
        item["tpr"] = round(item["positive_hit"] / item["positive_total"], 4) if item["positive_total"] else None
        item["fpr"] = round(item["negative_false_positive"] / item["negative_total"], 4) if item["negative_total"] else None
        if kind == "wake":
            df = [r for r in positives if r["group"] == "D_F"]
            standard = [r for r in positives if r["group"] == "standard"]
            item["df_positive_hit"] = sum(r["evaluation"].get("hit") is True for r in df)
            item["df_positive_total"] = len(df)
            item["standard_positive_hit"] = sum(r["evaluation"].get("hit") is True for r in standard)
            item["standard_positive_total"] = len(standard)
        else:
            for group in ("negative_speech", "background_news", "self_replay"):
                group_rows = [r for r in negatives if r["group"] == group]
                item[group + "_false_positive"] = sum(r["evaluation"].get("hit") is True for r in group_rows)
                item[group + "_total"] = len(group_rows)
            for volume in (0, 2, 7, 15):
                selected_positive = [r for r in positives if "phone{}_".format(volume) in r["sample_id"]]
                key = "phone" + str(volume) + "_positive"
                item[key + "_hit"] = sum(r["evaluation"].get("hit") is True for r in selected_positive)
                item[key + "_total"] = len(selected_positive)
            for group, needle in (("new_cont", "_cont_phone"), ("close_bie", "close_bie")):
                selected_positive = [r for r in positives if needle in r["sample_id"]]
                item[group + "_positive_hit"] = sum(r["evaluation"].get("hit") is True for r in selected_positive)
                item[group + "_positive_total"] = len(selected_positive)
        aggregate[name] = item
    baseline = aggregate.get(BASELINE[kind])
    candidates = []
    if baseline:
        for name, values in aggregate.items():
            if name == BASELINE[kind] or values["not_tested"]:
                continue
            comparison = compare_configs(values, baseline, kind)
            if comparison["dominates"]:
                candidates.append({"config": name, **comparison})
    return {
        "schema": 1, "kind": kind, "target": "vivo", "paid_api": False,
        "offline_only": True, "physical_substitute": False,
        "path_score_available": False, "score_semantics": "keywordsScore是解码bonus配置，不是路径声学置信度",
        "sample_total": len(samples), "decision_eligible_total": len(eligible_keys),
        "excluded_samples": [{"key": s["key"], "reason": s["note"]} for s in samples if not s.get("decision_eligible")],
        "baseline": BASELINE[kind], "aggregate": aggregate,
        "dominating_candidates": candidates,
        "selection_rule": "正词TPR不降低、各类负样本FPR不恶化；主唤醒要求负样本或D/F改善，close要求正词或负样本改善。离线不构成物理PASS。",
        "records": records,
    }


def compare_configs(candidate, baseline, kind):
    positive_not_worse = candidate["positive_hit"] >= baseline["positive_hit"]
    negative_not_worse = candidate["negative_false_positive"] <= baseline["negative_false_positive"]
    negative_improved = candidate["negative_false_positive"] < baseline["negative_false_positive"]
    positive_improved = candidate["positive_hit"] > baseline["positive_hit"]
    df_improved = False
    group_checks = {}
    positive_group_checks = {}
    if kind == "wake":
        df_improved = candidate.get("df_positive_hit", 0) > baseline.get("df_positive_hit", 0)
        if baseline.get("standard_positive_total", 0):
            positive_group_checks["standard"] = candidate.get("standard_positive_hit", 0) >= baseline.get("standard_positive_hit", 0)
    else:
        for group in ("negative_speech", "background_news", "self_replay"):
            key = group + "_false_positive"
            group_checks[group] = candidate.get(key, 0) <= baseline.get(key, 0)
        negative_not_worse = negative_not_worse and all(group_checks.values())
        for group in ("phone0", "phone2", "phone7", "phone15", "new_cont", "close_bie"):
            total_key = group + "_positive_total"
            if baseline.get(total_key, 0):
                key = group + "_positive_hit"
                positive_group_checks[group] = candidate.get(key, 0) >= baseline.get(key, 0)
    positive_not_worse = positive_not_worse and all(positive_group_checks.values())
    return {"positive_not_worse": positive_not_worse, "negative_not_worse": negative_not_worse,
            "positive_improved": positive_improved, "negative_improved": negative_improved, "df_improved": df_improved,
            "negative_groups_not_worse": group_checks, "positive_groups_not_worse": positive_group_checks,
            "dominates": positive_not_worse and negative_not_worse and (
                negative_improved or df_improved or (kind == "close" and positive_improved))}


def write_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def cached_decode(sample, config, kind, offset_ms=0):
    name = config_name(config)
    digest = sha256(sample["path"])
    cache = OUT / "cache" / (kind + ("_offsets" if offset_ms else "")) / (
        sample["key"] + "_" + name + "_offset" + str(offset_ms) + ".json")
    if cache.is_file():
        try:
            old = json.loads(cache.read_text(encoding="utf-8"))
            if old.get("source_sha256") == digest and old.get("result", {}).get("ok"):
                old["cache_path"] = str(cache)
                return old
        except Exception:
            pass
    return {"cache_path": str(cache), "source_sha256": digest, "config": config, "name": name}


def run_grid(adb, serial, kind, limit=0, offset_ms=0):
    samples = wake_samples() if kind == "wake" else close_samples()
    if offset_ms:
        samples = offset_samples()
    if limit:
        samples = samples[:limit]
    records = []
    requested = len(samples) * len(configs())
    for index, sample in enumerate(samples, 1):
        source = Path(sample["path"])
        decode_path = source
        if offset_ms:
            decode_path = OUT / "offset_assets" / (sample["key"] + "_" + str(offset_ms) + "ms.wav")
            decode_path.parent.mkdir(parents=True, exist_ok=True)
            with wave.open(str(source), "rb") as handle:
                params = handle.getparams()
                pcm = handle.readframes(handle.getnframes())
            with wave.open(str(decode_path), "wb") as handle:
                handle.setparams(params)
                handle.writeframes(pcm[offset_ms * 32:])
        token = hashlib.sha256((str(decode_path) + str(offset_ms)).encode("utf-8")).hexdigest()[:12]
        remote = "/sdcard/Android/data/com.deskpet.eyes/files/p108_saved_{}_{}_{}.wav".format(
            kind, safe_name(sample["key"]), token)
        pushed = run([adb, "-s", serial, "push", str(decode_path), remote], timeout=90)
        if pushed[0] != 0:
            raise RuntimeError("push failed: " + sample["key"])
        for config in configs():
            name = config_name(config)
            work_sample = dict(sample)
            work_sample["path"] = str(decode_path)
            cache = cached_decode(work_sample, config, kind, offset_ms)
            if "result" not in cache:
                if kind == "wake":
                    result = kws.run_trace(adb, serial, remote, config, 120)
                    evaluation = wake_evaluate(sample, result)
                else:
                    result = close.dbg(adb, serial, "playback close feed {} {} {} {}".format(
                        remote, config["frame_bytes"], config["threshold"], config["score"]), 120)
                    evaluation = evaluate(sample, result)
                cache = {"sample_key": sample["key"], "source_sha256": cache["source_sha256"],
                         "source": str(decode_path), "remote": remote, "config": config,
                         "offset_ms": offset_ms, "result": result, "evaluation": evaluation}
                write_json(Path(cached_decode(work_sample, config, kind, offset_ms)["cache_path"]), cache)
            row = {"sample_key": sample["key"], "sample_id": sample["id"], "round": sample["round"],
                   "expected": sample["expected"], "group": sample["group"], "config": name,
                   "offset_ms": offset_ms, "evaluation": cache["evaluation"],
                   "prefix_complete": sample["prefix_complete"], "physical_pass": sample.get("physical_pass"),
                   "window_ms": sample.get("window_ms"), "note": sample["note"],
                   "cache": cache.get("cache_path", "")}
            records.append(row)
            print("SAVED_PCM {}/{} {} {} offset={} {} {}".format(
                len(records), requested, sample["key"], name, offset_ms,
                cache["evaluation"]["status"], cache["evaluation"].get("keyword", "")), flush=True)
        if index % 3 == 0 or index == len(samples):
            result = summarize(samples, records, kind)
            result["requested_decodes"] = requested
            result["completed_decodes"] = len(records)
            result["complete"] = len(records) == requested
            if offset_ms:
                result["offset_diagnostics_only"] = True
            filename = kind + ("_offsets_{}ms".format(offset_ms) if offset_ms else "") + "_summary.json"
            write_json(OUT / filename, result)
    return 0


def inventory():
    wake = wake_samples()
    close_rows = close_samples()
    result = {
        "wake": {"total": len(wake), "positive": sum(s["expected"] for s in wake),
                 "negative": sum(not s["expected"] for s in wake),
                 "D_F": sum(s["group"] == "D_F" for s in wake),
                 "prefix_complete": False, "samples": wake},
        "close": {"total": len(close_rows), "eligible": sum(s["decision_eligible"] for s in close_rows),
                  "positive": sum(s["expected"] and s["decision_eligible"] for s in close_rows),
                  "negative": sum(not s["expected"] and s["decision_eligible"] for s in close_rows),
                  "by_scenario": {name: sum(s["scenario"] == name for s in close_rows)
                                  for name in ("external", "self_replay", "negative_speech", "background_news")},
                  "samples": close_rows},
    }
    write_json(OUT / "inventory.json", result)
    print(json.dumps({"wake": {k: v for k, v in result["wake"].items() if k != "samples"},
                      "close": {k: v for k, v in result["close"].items() if k != "samples"}}, ensure_ascii=False, indent=2))
    return 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", choices=["vivo"])
    parser.add_argument("mode", choices=["inventory", "wake", "close", "wake-offsets"])
    parser.add_argument("--limit", type=int, default=0, help="仅小规模验证脚本，最终报告会标为不完整")
    parser.add_argument("--offset-ms", type=int, default=0, choices=OFFSETS)
    args = parser.parse_args()
    if args.mode == "inventory":
        return inventory()
    if not args.target:
        parser.error("设备模式必须显式 --target vivo")
    adb, serial = require_target(args.target, None)
    p5.ensure_app(adb, serial)
    if args.mode == "wake-offsets":
        return run_grid(adb, serial, "wake", args.limit, args.offset_ms or 20)
    return run_grid(adb, serial, args.mode, args.limit)


if __name__ == "__main__":
    raise SystemExit(main())
