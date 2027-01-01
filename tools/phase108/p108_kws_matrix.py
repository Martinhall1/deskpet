#!/usr/bin/env python3
"""Phase 10.8 主唤醒离线/物理 KWS 矩阵；wake test 不进入云端。"""
import argparse
import json
import math
import shutil
from pathlib import Path
import sys
import time
import urllib.parse
import urllib.request
import wave

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
TOOLS = ROOT / "tools"
for path in (TOOLS, TOOLS / "phase92", TOOLS / "phase94", TOOLS / "phase96", TOOLS / "phase99"):
    sys.path.insert(0, str(path))
from common import require_target, run  # noqa: E402
import phase5_tests as p5  # noqa: E402
import p941_echo_accept as cap  # noqa: E402
import p965_physical as phy  # noqa: E402

OUT = TOOLS / "output" / "p108" / "kws_matrix"
DATASET = TOOLS / "output" / "p108" / "dataset"
MANIFEST = DATASET / "manifest.json"
VARIANTS = (
    {"name": "main_100ms", "frame_bytes": 3200, "threshold": 0.25, "score": 1.5},
    {"name": "frame_20ms", "frame_bytes": 640, "threshold": 0.25, "score": 1.5},
    {"name": "desktop_20ms", "frame_bytes": 640, "threshold": 0.20, "score": 1.5},
)
POSITIVE_IDS = [
    "wake_nihao_normal", "wake_duoduo_normal", "wake_nihao_fast", "wake_duoduo_fast",
    "wake_nihao_slow", "wake_duoduo_slow", "wake_nihao_normal_gain_minus12dB",
    "wake_duoduo_normal_gain_plus6dB", "wake_nihao_question", "wake_duoduo_question",
    "wake_nihao_pause800", "wake_nihao_twice_gain_minus6dB",
]
NEGATIVE_IDS = [f"negative_near_{i:02d}" for i in range(1, 7)] + [
    f"negative_ordinary_{i:02d}" for i in range(1, 6)
] + ["background_household_overlap_01"]
EXTRA = {
    "conversation_D_300": (TOOLS / "output/p108/conversation/materials/d_00.wav", True, "你好朵朵你觉得这个主意怎么样"),
    "conversation_F0": (TOOLS / "output/p108/conversation/materials/f_00.wav", True, "你好朵朵我们明天去公园散步吧"),
    "legacy_single_duoduo": (TOOLS / "output/p99/material/single_duoduo.wav", False, "朵朵"),
    "legacy_halou_duoduo": (TOOLS / "output/p99/material/halou_duoduo.wav", False, "哈喽朵朵"),
}


def write_json(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")


def dbg(adb, serial, command, wait=30):
    return p5.debug_cmd(adb, serial, command, wait)


def load_samples():
    return json.loads(MANIFEST.read_text(encoding="utf-8"))["samples"]


def event_summary(result):
    return [{
        "frame_index": row.get("frame_index"), "feed_start_ms": row.get("feed_start_ms"),
        "feed_end_ms": row.get("feed_end_ms"), "input_sample_start": row.get("input_sample_start"),
        "input_sample_end": row.get("input_sample_end"), "keyword": row.get("keyword"),
        "decision": row.get("decision"), "tokens": row.get("tokens"), "timestamps": row.get("timestamps"),
        "configured_score": row.get("configured_score"), "configured_threshold": row.get("configured_threshold"),
        "path_score": None,
    } for row in result.get("trace", []) if row.get("keyword")]


def run_trace(adb, serial, remote, variant, wait=120):
    return dbg(adb, serial, "wake kwstrace {} {} {} {}".format(
        remote, variant["frame_bytes"], variant["threshold"], variant["score"]), wait)


def extra_traces(adb, serial):
    items = {
        "D_actual": TOOLS / "output/p108/conversation/d/kws_input.wav",
        "F_actual": TOOLS / "output/p108/conversation/f/kws_input.wav",
        "D_actual_crop": OUT / "extra_traces/D_actual_matched_crop.wav",
        "F_actual_crop": OUT / "extra_traces/F_actual_matched_crop.wav",
        "D_source": TOOLS / "output/p108/conversation/materials/d_00.wav",
        "F_source": TOOLS / "output/p108/conversation/materials/f_00.wav",
        "normal_actual": TOOLS / "output/p108/conversation/bc/kws_input.wav",
        "normal_source": TOOLS / "output/p99/material/nihao_normal.wav",
        "single_source": TOOLS / "output/p99/material/single_duoduo.wav",
        "halou_source": TOOLS / "output/p99/material/halou_duoduo.wav",
    }
    out = OUT / "extra_traces"
    rows = []
    for name, path in items.items():
        remote = "/sdcard/Android/data/com.deskpet.eyes/files/p108_trace_" + name + ".wav"
        result = run([adb, "-s", serial, "push", str(path), remote], timeout=60)
        if result[0] != 0:
            raise RuntimeError("push failed: " + name)
        for variant in VARIANTS:
            trace = run_trace(adb, serial, remote, variant)
            row = {"name": name, "source": str(path), "remote": remote, "config": variant,
                   "official_hits": trace.get("official_hits"), "guard_hits": trace.get("guard_hits"),
                   "events": event_summary(trace), "ok": trace.get("ok")}
            rows.append(row)
            write_json(out / (name + "_" + variant["name"] + ".json"), trace)
            print("EXTRA_TRACE", name, variant["name"], trace.get("official_hits"), trace.get("guard_hits"),
                  [event["keyword"] for event in row["events"]], flush=True)
    result = {"target": "vivo", "paid_api": False, "unique_remote_paths": True,
              "path_score_available": False, "rows": rows}
    write_json(out / "summary.json", result)
    return 0 if all(row["ok"] for row in rows) else 1


def offline(adb, serial):
    out = OUT / "offline"
    rows = []
    samples = load_samples()
    for index, sample in enumerate(samples, 1):
        local = DATASET / sample["file"]
        sample_path = out / "samples" / (sample["id"] + ".json")
        if sample_path.is_file():
            try:
                existing = json.loads(sample_path.read_text(encoding="utf-8"))
                if existing.get("source_sha256") == sample["sha256"] and len(existing.get("variants", [])) == len(VARIANTS) and all(v.get("trace", {}).get("ok") for v in existing["variants"]):
                    existing["summary"]["expected_wake"] = sample["target"] == "wake_word" and sample["is_positive"]
                    rows.append(existing["summary"])
                    print(f"OFFLINE {index}/112 {sample['id']} cached", flush=True)
                    continue
            except Exception:
                pass
        remote = p5.push_wav(adb, serial, str(local))
        variants = []
        summary = {"id": sample["id"], "expected_wake": sample["target"] == "wake_word" and sample["is_positive"],
                   "reference_text": sample["reference_text"], "category": sample["category"],
                   "subcategory": sample["subcategory"], "duration_ms": sample["duration_ms"],
                   "rms": sample["rms"], "peak": sample["peak"], "gain_db": sample.get("gain_db"),
                   "tts_rate": sample.get("tts_rate"), "composition": sample.get("composition"), "variants": {}}
        for variant in VARIANTS:
            trace = run_trace(adb, serial, remote, variant)
            item = {"config": variant, "trace": trace, "events": event_summary(trace)}
            variants.append(item)
            summary["variants"][variant["name"]] = {
                "ok": trace.get("ok"), "official_hits": trace.get("official_hits"),
                "guard_hits": trace.get("guard_hits"), "events": item["events"],
                "frames": trace.get("frames"), "path_score_available": False,
            }
        record = {"id": sample["id"], "source_sha256": sample["sha256"], "source": str(local),
                  "expected_wake": summary["expected_wake"], "sample": sample, "summary": summary, "variants": variants}
        write_json(sample_path, record)
        rows.append(summary)
        print("OFFLINE {}/112 {} expected={} {}".format(index, sample["id"], summary["expected_wake"], {
            name: (values["official_hits"], values["guard_hits"]) for name, values in summary["variants"].items()
        }), flush=True)
        write_json(out / "summary.json", summarize_offline(rows, len(samples)))
    result = summarize_offline(rows, len(samples))
    write_json(out / "summary.json", result)
    print("OFFLINE_SUMMARY", json.dumps(result["aggregate"], ensure_ascii=False), flush=True)
    return 0 if result["complete"] and not result["errors"] else 1


def summarize_offline(rows, requested):
    variants = {}
    errors = []
    for variant in VARIANTS:
        name = variant["name"]
        selected = [(row, row["variants"].get(name, {})) for row in rows]
        positives = [item for item in selected if item[0]["expected_wake"]]
        negatives = [item for item in selected if not item[0]["expected_wake"]]
        variants[name] = {
            "positive_hit": sum(1 for _, values in positives if values.get("official_hits", 0) > 0),
            "positive_total": len(positives),
            "negative_official_hit": sum(1 for _, values in negatives if values.get("official_hits", 0) > 0),
            "negative_total": len(negatives),
            "negative_guard_hit": sum(1 for _, values in negatives if values.get("guard_hits", 0) > 0),
        }
        errors.extend(row["id"] + ":" + name for row, values in selected if not values.get("ok"))
    return {"schema": 1, "digital_offline_only": True, "physical_substitute": False,
            "path_score_available": False, "score_semantics": "keywordsScore配置，不是逐帧路径置信度",
            "requested": requested, "completed": len(rows), "complete": len(rows) == requested,
            "errors": errors, "aggregate": variants, "rows": rows}


def offset_diagnostics(adb, serial):
    out = OUT / "offsets"
    out.mkdir(parents=True, exist_ok=True)
    rows = []
    for name, path in (("D", TOOLS / "output/p108/conversation/d/kws_input.wav"),
                       ("F", TOOLS / "output/p108/conversation/f/kws_input.wav")):
        with wave.open(str(path), "rb") as handle:
            params = handle.getparams()
            pcm = handle.readframes(handle.getnframes())
        for offset_ms in (0, 20, 40, 60, 80):
            local = out / f"{name}_offset_{offset_ms}ms.wav"
            with wave.open(str(local), "wb") as handle:
                handle.setparams(params)
                handle.writeframes(pcm[offset_ms * 32:])
            remote = "/sdcard/Android/data/com.deskpet.eyes/files/p108_offset_" + local.name
            pushed = run([adb, "-s", serial, "push", str(local), remote], timeout=60)
            if pushed[0] != 0:
                raise RuntimeError("offset push failed")
            for variant in VARIANTS[:2]:
                trace = run_trace(adb, serial, remote, variant)
                row = {"name": name, "offset_ms": offset_ms, "config": variant,
                       "official_hits": trace.get("official_hits"), "guard_hits": trace.get("guard_hits"),
                       "events": event_summary(trace), "ok": trace.get("ok")}
                rows.append(row)
                write_json(out / f"{name}_{offset_ms}_{variant['name']}.json", trace)
                print("OFFSET", name, offset_ms, variant["name"], trace.get("official_hits"),
                      [event["feed_end_ms"] for event in row["events"]], flush=True)
    result = {"target": "vivo", "paid_api": False, "scope": "实际D/F PCM仅改变送样起点，保留长尾",
              "path_score_available": False, "rows": rows}
    write_json(out / "summary.json", result)
    return 0 if all(row["ok"] for row in rows) else 1


def feed_regression(adb, serial):
    cases = [
        ("normal", TOOLS / "output/p99/material/nihao_normal.wav", True),
        ("D_actual", TOOLS / "output/p108/conversation/d/kws_input.wav", True),
        ("single", TOOLS / "output/p99/material/single_duoduo.wav", False),
        ("halou", TOOLS / "output/p99/material/halou_duoduo.wav", False),
    ]
    rows = []
    for name, path, expected_hit in cases:
        remote = "/sdcard/Android/data/com.deskpet.eyes/files/p108_feed_" + name + ".wav"
        pushed = run([adb, "-s", serial, "push", str(path), remote], timeout=60)
        if pushed[0] != 0:
            raise RuntimeError("push failed: " + name)
        result = dbg(adb, serial, "voice kws feed " + remote, 120)
        hit = bool(result.get("keyword"))
        passed = hit if expected_hit else not hit
        rows.append({"name": name, "expected_hit": expected_hit,
                     "pass": passed, "result": result})
        print("FEED_REGRESSION", name, passed, result.get("keyword"), flush=True)
    report = {"target": "vivo", "paid_api": False, "scope": "Desktop共享路径正式词保留+single/halou guard",
              "before_evidence": str(TOOLS / "output/p108/kws_df_detailed/baseline_current.json"),
              "pass": all(row["pass"] for row in rows), "rows": rows}
    write_json(OUT / "desktop_feed_regression.json", report)
    return 0 if report["pass"] else 1


def selected_samples():
    by_id = {sample["id"]: sample for sample in load_samples()}
    rows = []
    for sample_id in POSITIVE_IDS + list(EXTRA):
        if sample_id in by_id:
            sample = by_id[sample_id]
            rows.append({"id": sample_id, "path": DATASET / sample["file"], "expected": True,
                         "reference_text": sample["reference_text"], "sample": sample})
        elif sample_id in EXTRA and EXTRA[sample_id][1]:
            path, expected, text = EXTRA[sample_id]
            rows.append({"id": sample_id, "path": path, "expected": expected, "reference_text": text, "sample": {}})
    for sample_id in NEGATIVE_IDS + list(EXTRA):
        if sample_id in by_id and not by_id[sample_id]["is_positive"]:
            sample = by_id[sample_id]
            rows.append({"id": sample_id, "path": DATASET / sample["file"], "expected": False,
                         "reference_text": sample["reference_text"], "sample": sample})
        elif sample_id in EXTRA and not EXTRA[sample_id][1]:
            path, expected, text = EXTRA[sample_id]
            rows.append({"id": sample_id, "path": path, "expected": expected, "reference_text": text, "sample": {}})
    # id 去重，D/F 只保留正样本，旧 single/halou 只保留负样本。
    return list({row["id"]: row for row in rows}.values())


def play_relative(http, path):
    # 既有 HttpAudio 为安全只取 basename；物理素材先复制到独立平铺目录。
    phy.xc.mina("stop", did_tail=phy.S12A)
    time.sleep(0.2)
    url = "http://{}:{}/{}".format(phy.lan_ip(), http.port, urllib.parse.quote(path.name))
    result = phy.xc.mina("play_url", did_tail=phy.S12A, url=url)
    if not result.get("ok"):
        raise RuntimeError("speaker play_url failed: " + str(result)[:160])
    return result


def wait_saved(adb, serial, timeout):
    deadline = time.monotonic() + timeout
    latest = {}
    while time.monotonic() < deadline:
        latest = dbg(adb, serial, "capture kwsinput state", 10)
        if latest.get("saved"):
            return latest
        time.sleep(0.15)
    return latest


def pull(adb, serial, remote, local):
    local.parent.mkdir(parents=True, exist_ok=True)
    result = run([adb, "-s", serial, "pull", remote, str(local)], timeout=90)
    return result[0] == 0 and local.is_file()


def physical(adb, serial, rounds, ids=None):
    run_id = time.strftime("%Y%m%d_%H%M%S") + "_wake_physical"
    out = OUT / run_id
    out.mkdir(parents=True, exist_ok=True)
    online, status, detail = phy.check_s12a()
    if online is not True:
        write_json(out / "summary.json", {"pass": None, "reason": status + ":" + detail})
        return 2
    devices = phy.xc.mina("list").get("devices") or []
    original_volume = next((d.get("volume") for d in devices if str(d.get("did_tail", "")).endswith(phy.S12A)), None)
    capture_before = dbg(adb, serial, "capture state", 15)
    capture_enabled = capture_before.get("enabled", True)
    samples = selected_samples()
    if ids:
        selected_ids = set(ids.split(","))
        samples = [row for row in samples if row["id"] in selected_ids]
    if not samples:
        raise ValueError("no selected physical samples")
    asset_dir = OUT / "physical_assets"
    asset_dir.mkdir(parents=True, exist_ok=True)
    for row in samples:
        row["source_path"] = row["path"]
        staged = asset_dir / (row["id"] + ".wav")
        shutil.copyfile(row["path"], staged)
        row["path"] = staged
    write_json(out / "selection.json", {"positive": sum(row["expected"] for row in samples),
        "negative": sum(not row["expected"] for row in samples),
        "ids": [{"id": row["id"], "expected": row["expected"], "reference_text": row["reference_text"]} for row in samples]})
    http = phy.HttpAudio(str(asset_dir), port=18829)
    http.start()
    rows = []
    try:
        preflight = []
        for row in samples:
            url = "http://127.0.0.1:{}/{}".format(http.port, urllib.parse.quote(row["path"].name))
            with urllib.request.urlopen(url, timeout=5) as response:
                data = response.read()
            preflight.append({"id": row["id"], "status": response.status, "bytes": len(data),
                              "pass": response.status == 200 and len(data) == row["path"].stat().st_size})
        write_json(out / "http_preflight.json", preflight)
        if not all(row["pass"] for row in preflight):
            raise RuntimeError("HTTP asset preflight failed")
        phy.xc.mina("volume", did_tail=phy.S12A, volume=45)
        for sample_index, sample in enumerate(samples, 1):
            for round_index in range(1, rounds + 1):
                directory = out / sample["id"] / f"round_{round_index}"
                directory.mkdir(parents=True, exist_ok=True)
                cap.logcat_clear(adb, serial)
                for command in ("voice quiet off", "voice stop", "voice capture on"):
                    dbg(adb, serial, command, 20)
                started = dbg(adb, serial, "wake test start 1 speaker45 physical capture", 30)
                # capture 由 startWakeTest 在 stop 旧引擎后、start 新引擎前 arm，避免丢失口令前缀。
                armed = dbg(adb, serial, "capture kwsinput state", 15)
                if not started.get("ok") or not armed.get("active"):
                    raise RuntimeError("wake capture arm failed: " + str(started)[:160] + " " + str(armed)[:160])
                before_hits = len(http.hits)
                request_start = int(time.time() * 1000)
                play_error = ""
                try:
                    play_result = play_relative(http, sample["path"])
                except Exception as exc:
                    play_result = {"ok": False}
                    play_error = type(exc).__name__ + ": " + str(exc)
                deadline = time.monotonic() + sample["path"].stat().st_size / 32000.0 + 3.0
                live_stats = {}
                while time.monotonic() < deadline:
                    live_stats = dbg(adb, serial, "wake test stats", 10).get("stats", {})
                    once = dbg(adb, serial, "capture kwsinput state", 10)
                    if once.get("saved") or (sample["expected"] and live_stats.get("hits", 0) > 0):
                        break
                    time.sleep(0.2)
                active_once = dbg(adb, serial, "capture kwsinput state", 10)
                if active_once.get("active"):
                    dbg(adb, serial, "capture kwsinput finish", 15)
                saved = wait_saved(adb, serial, 4)
                stopped = dbg(adb, serial, "wake test stop", 30)
                live_stats = stopped.get("stats") or live_stats
                actual_path = directory / "actual_kws_input.wav"
                pulled = bool(saved.get("path")) and pull(adb, serial, saved["path"], actual_path)
                trace = run_trace(adb, serial, saved["path"], VARIANTS[0]) if pulled else {"ok": False, "error": "actual_input_missing"}
                write_json(directory / "actual_trace.json", trace)
                hits = live_stats.get("hits", 0)
                http_hits = http.hits[before_hits:]
                http_valid = any(hit.get("status") == 200 and hit.get("bytes") == sample["path"].stat().st_size for hit in http_hits)
                passed = (hits > 0) if sample["expected"] else (hits == 0)
                if not http_valid:
                    passed = None
                row = {"id": sample["id"], "round": round_index, "expected": sample["expected"],
                       "reference_text": sample["reference_text"], "pass": passed, "http_valid": http_valid,
                       "http_hits": http_hits, "request_start_wall_ms": request_start, "play_result": play_result,
                       "play_error": play_error, "wake_test_started": started, "armed": armed,
                       "live_stats": live_stats, "live_configured_threshold": 0.25, "live_configured_score": 1.5,
                       "live_path_score_available": False, "actual_input_saved": saved, "actual_input_pulled": pulled,
                       "actual_offline_events": event_summary(trace), "actual_offline_ok": trace.get("ok"),
                       "raw_semantics": "actual_kws_input为主唤醒软件增益后的实际送模型PCM；live_stats.raw_peak/gain是命中帧增益前统计，源前增益raw未落盘",
                       "source_meta": sample["sample"], "state_after": dbg(adb, serial, "voice state", 15).get("session", {})}
                log_text = cap.logcat_dump(adb, serial)
                raw_dir = TOOLS / "output" / "raw"
                raw_dir.mkdir(parents=True, exist_ok=True)
                raw_log = raw_dir / f"p108_kws_{run_id}_{sample['id']}_r{round_index}.log"
                raw_log.write_text(log_text, encoding="utf-8")
                keys = ("WAKE_", "KWS_", "CAPTURE_KWS", "WS_OPEN", "SESSION_START", "WAKE_GUARD")
                (directory / "key_logcat.log").write_text("\n".join(line for line in log_text.splitlines() if any(k in line for k in keys)) + "\n", encoding="utf-8")
                row["raw_logcat"] = str(raw_log)
                write_json(directory / "round.json", row)
                rows.append({"id": sample["id"], "round": round_index, "expected": sample["expected"],
                             "pass": passed, "hits": hits, "hits_by_keyword": live_stats.get("hits_by_keyword"),
                             "http_valid": http_valid, "actual_offline_events": row["actual_offline_events"],
                             "path": str(directory / "round.json")})
                write_json(out / "summary.json", summarize_physical(rows, len(samples) * rounds))
                print("PHYSICAL {}/{} {} r{} expected={} pass={} hits={} offline={}".format(
                    len(rows), len(samples) * rounds, sample["id"], round_index, sample["expected"], passed,
                    live_stats.get("hits_by_keyword"), [event["keyword"] for event in row["actual_offline_events"]]), flush=True)
    finally:
        for command in ("wake test stop", "voice stop", "capture kwsinput off", "wake on"):
            try:
                dbg(adb, serial, command, 20)
            except Exception:
                pass
        dbg(adb, serial, "voice capture on" if capture_enabled else "voice capture off", 20)
        if original_volume is not None:
            phy.xc.mina("volume", did_tail=phy.S12A, volume=int(original_volume))
        phy.xc.mina("stop", did_tail=phy.S12A)
        http.stop()
        write_json(out / "final_state.json", dbg(adb, serial, "voice state", 20))
    result = summarize_physical(rows, len(samples) * rounds)
    print("PHYSICAL_SUMMARY", json.dumps(result["aggregate"], ensure_ascii=False), flush=True)
    return 0 if result["complete"] and not result["aggregate"]["not_tested"] and not result["aggregate"]["fail"] else 1


def summarize_physical(rows, requested):
    positives = [row for row in rows if row["expected"]]
    negatives = [row for row in rows if not row["expected"]]
    aggregate = {
        "positive_pass": sum(row["pass"] is True for row in positives), "positive_total": len(positives),
        "negative_pass": sum(row["pass"] is True for row in negatives), "negative_total": len(negatives),
        "fail": sum(row["pass"] is False for row in rows), "not_tested": sum(row["pass"] is None for row in rows),
    }
    by_id = {}
    for row in rows:
        group = by_id.setdefault(row["id"], {"expected": row["expected"], "total": 0, "pass": 0, "fail": 0, "not_tested": 0, "hits": []})
        group["total"] += 1
        group["hits"].append(row["hits"])
        key = "pass" if row["pass"] is True else ("not_tested" if row["pass"] is None else "fail")
        group[key] += 1
    return {"target": "vivo", "paid_api": False, "cloud_sessions": 0, "mode": "wake_test",
            "requested": requested, "completed": len(rows), "complete": len(rows) == requested,
            "aggregate": aggregate, "by_id": by_id, "rows": rows}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", required=True, choices=["vivo"])
    parser.add_argument("mode", choices=["offline", "physical", "extra-traces", "offsets", "feed-regression", "select"])
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--ids", help="仅补跑指定逗号分隔样本")
    args = parser.parse_args()
    if args.mode == "select":
        rows = selected_samples()
        print(json.dumps({"positive": sum(row["expected"] for row in rows), "negative": sum(not row["expected"] for row in rows),
                          "ids": [row["id"] for row in rows]}, ensure_ascii=False, indent=2))
        return 0
    adb, serial = require_target(args.target, None)
    p5.ensure_app(adb, serial)
    if args.mode == "offline":
        return offline(adb, serial)
    if args.mode == "extra-traces":
        return extra_traces(adb, serial)
    if args.mode == "offsets":
        return offset_diagnostics(adb, serial)
    if args.mode == "feed-regression":
        return feed_regression(adb, serial)
    return physical(adb, serial, args.rounds, args.ids)


if __name__ == "__main__":
    raise SystemExit(main())
