#!/usr/bin/env python3
"""Phase 10.7：同一 Kotlin AGC 的真实录音回放、分段统计、双 ASR 与图表。"""
import argparse
import csv
import html
import json
import math
import os
from pathlib import Path
import statistics
import subprocess
import sys

import numpy as np

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "voice-analysis" / "src"))
from voice_analysis.asr import create_backend  # noqa: E402
from voice_analysis.common import append_jsonl, read_csv, read_jsonl, sha256_file, write_csv, write_json  # noqa: E402
from voice_analysis.quality import load_audio  # noqa: E402
from run_jvm_tests import jar  # noqa: E402

DATA = ROOT.parent / "22-手机宠物-data" / "voice-analysis" / "run"
SELECTION = DATA / "phase1061" / "experiment_selection.csv"
OUTPUT = DATA / "phase107"
VARIANTS = [
    "A_legacy_24x", "B_legacy_safe_24x", "C_asymmetric_24x", "D_asymmetric_soft_24x",
    "E_legacy_safe_4x", "E_legacy_safe_8x", "E_asymmetric_8x", "F_original",
]
FOCUS = {"s936", "s909", "s794", "s795", "s944", "s943", "s953"}


def f(value, default=0.0):
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def i(value):
    return int(f(value))


def truth(value) -> bool:
    return value is True or str(value).strip().lower() == "true"


def db_ratio(output, original):
    return round(20 * math.log10(max(output, 1e-8) / max(original, 1e-8)), 4)


def runtime() -> tuple[str, str]:
    gradle = Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle")))
    java = Path(os.environ.get("JAVA_HOME", str(Path.home() / ".jdks" / "temurin-17"))) / "bin" / "java.exe"
    if not java.exists():
        java = Path(os.environ.get("LOCALAPPDATA", "")) / "Temp" / "android-build" / "jdk" / "jdk-17.0.21.1+2" / "bin" / "java.exe"
    app = ROOT / "app"
    audio = ROOT / "modules" / "audio"
    if (audio / "build.gradle").is_file():
        entries = [
            audio / "build" / "classes" / "kotlin" / "main",
            audio / "build" / "classes" / "kotlin" / "test",
        ]
    else:
        entries = [
            app / "build" / "tmp" / "kotlin-classes" / "debug",
            app / "build" / "tmp" / "kotlin-classes" / "debugUnitTest",
        ]
    entries.append(jar(gradle, "org.jetbrains.kotlin", "kotlin-stdlib", "1.9.22"))
    return str(java), os.pathsep.join(map(str, entries))


def load_selection() -> list[dict]:
    rows = read_csv(SELECTION)
    present = {row["source_id"] for row in rows}
    missing = FOCUS - present
    if not missing:
        return rows
    vad = {row.get("content_sha256"): row for row in read_jsonl(DATA / "silero_vad_0_35.jsonl") if row.get("status") == "ok"}
    for source in sorted(missing):
        matches = [row for row in read_csv(DATA / "phase1061" / "raw_proc_36.csv") if row["source_id"] == source]
        if len(matches) != 1:
            raise RuntimeError(f"重点样本 {source} 在36对清单中不是唯一记录")
        raw = matches[0]
        path = Path(raw["raw_path"])
        digest = sha256_file(path)
        cached = vad.get(digest)
        if cached is None:
            import silero_vad
            import torch
            from silero_vad import get_speech_timestamps
            samples, rate, _ = load_audio(path)
            model_file = Path.home() / ".cache" / "deskpet-voice" / "models" / "silero_vad.jit"
            if not model_file.exists():
                model_file.parent.mkdir(parents=True, exist_ok=True)
                model_file.write_bytes((Path(silero_vad.__file__).parent / "data" / "silero_vad.jit").read_bytes())
            model = torch.jit.load(str(model_file), map_location="cpu")
            segments = get_speech_timestamps(torch.from_numpy(samples), model, sampling_rate=rate,
                                             threshold=0.35, min_speech_duration_ms=100,
                                             min_silence_duration_ms=100, speech_pad_ms=80, return_seconds=False)
            cached = {"segments": [{"start_ms": round(x["start"] * 1000 / rate, 3),
                                    "end_ms": round(x["end"] * 1000 / rate, 3)} for x in segments]}
        rows.append({
            "case_id": f"focus_{source}", "source_id": source, "path": str(path),
            "cohort": "focus_from_raw_proc_36", "issue": "", "answered": "False",
            "cloud_transcript": "", "assistant_response": "", "raw_rms_dbfs": "",
            "reference_voice_rms_dbfs": "", "level": "focus", "voice_mask_source": "original_silero_mask",
            "duration_ms": raw.get("raw_duration_ms", ""), "content_sha256": digest,
            "original_silero_segments_json": json.dumps(cached.get("segments", []), ensure_ascii=False),
            "speech_evidence": "", "vad_outcomes": "",
        })
    write_csv(OUTPUT / "selection_36.csv", rows)
    return rows


def replay(rows: list[dict], destination: Path, force: bool) -> list[dict]:
    summary_path = destination / "kotlin_summary.csv"
    if summary_path.exists() and not force:
        existing = read_csv(summary_path)
        if {row["case_id"] for row in rows} <= {row["case_id"] for row in existing}:
            return existing
    manifest = destination / "kotlin_input.tsv"
    manifest.write_text("".join(f"{row['case_id']}\t{Path(row['path']).resolve()}\n" for row in rows), encoding="utf-8")
    java, classpath = runtime()
    command = [java, "-Dfile.encoding=UTF-8", "-cp", classpath, "com.deskpet.eyes.voice.AgcReplayCli", str(manifest), str(destination)]
    print(json.dumps({"event": "kotlin_replay_start", "cases": len(rows), "variants_per_case": len(VARIANTS)}), flush=True)
    subprocess.run(command, cwd=ROOT, check=True)
    return read_csv(summary_path)


def region_rms(frames: list[dict], segments: list[dict], field: str, region: str) -> tuple[float, int]:
    square = 0.0
    count = 0
    for frame in frames:
        start = i(frame["pcm_start_sample"])
        end = start + i(frame["sample_count"])
        voiced = any(start < round(f(seg["end_ms"]) * 16) and end > round(f(seg["start_ms"]) * 16) for seg in segments)
        selected = voiced if region == "voice" else not voiced if region == "noise" else f(frame["raw_rms"]) >= 1000
        if not selected:
            continue
        n = i(frame["sample_count"])
        square += f(frame[field]) ** 2 * n
        count += n
    return (math.sqrt(square / count) if count else 0.0), count


def analyze(selection: dict, summary: dict, destination: Path) -> dict:
    case = summary["case_id"]
    variant = summary["variant"]
    frames = list(csv.DictReader((destination / case / f"{variant}_frames.csv").open("r", encoding="utf-8", newline="")))
    segments = json.loads(selection.get("original_silero_segments_json") or "[]")
    raw_voice, voice_samples = region_rms(frames, segments, "raw_rms", "voice")
    out_voice, _ = region_rms(frames, segments, "output_rms", "voice")
    raw_noise, noise_samples = region_rms(frames, segments, "raw_rms", "noise")
    out_noise, _ = region_rms(frames, segments, "output_rms", "noise")
    raw_high, high_samples = region_rms(frames, segments, "raw_rms", "high")
    out_high, _ = region_rms(frames, segments, "output_rms", "high")
    original, rate, _ = load_audio(Path(selection["path"]))
    processed, out_rate, _ = load_audio(Path(summary["output_path"]))
    assert rate == out_rate == 16000 and len(original) == len(processed)
    correlation = float(np.corrcoef(original, processed)[0, 1]) if np.std(processed) > 0 else 0.0
    if not math.isfinite(correlation):
        correlation = 0.0
    raw_near = int(np.count_nonzero(np.abs(original * 32768) >= 32760))
    out_near = int(np.count_nonzero(np.abs(processed * 32768) >= 32760))
    gains = np.asarray([f(frame["gain"]) for frame in frames], dtype=np.float64)
    changes = np.diff(gains) if len(gains) > 1 else np.asarray([0.0])
    return {
        **summary, "session_id": selection["source_id"], "focus_case": selection["source_id"] in FOCUS,
        "raw_voice_rms": raw_voice, "output_voice_rms": out_voice, "voice_samples": voice_samples,
        "voice_gain_db": db_ratio(out_voice, raw_voice) if voice_samples > 0 else "",
        "raw_noise_rms": raw_noise, "output_noise_rms": out_noise, "noise_samples": noise_samples,
        "noise_gain_db": db_ratio(out_noise, raw_noise) if noise_samples > 0 else "",
        "raw_high_energy_rms": raw_high, "output_high_energy_rms": out_high, "high_energy_samples": high_samples,
        "high_energy_gain_db": db_ratio(out_high, raw_high) if high_samples > 0 else "",
        "raw_near_full_samples": raw_near, "output_near_full_samples": out_near,
        "added_near_full_samples": max(0, out_near - raw_near),
        "waveform_correlation": correlation,
        "gain_max_up_per_20ms": float(np.max(changes)) if len(changes) else 0.0,
        "gain_max_down_per_20ms": float(np.min(changes)) if len(changes) else 0.0,
        "gain_p95_abs_change": float(np.percentile(np.abs(changes), 95)) if len(changes) else 0.0,
        "alignment": "same_kotlin_frame_sequence_and_pcm_start_sample",
    }


def asr_rows(report: list[dict]) -> list[dict]:
    return [{"content_sha256": sha256_file(Path(row["output_path"])), "path": row["output_path"],
             "duration_ms": f(row["duration_ms"])} for row in report]


def run_asr(rows: list[dict], destination: Path, output_name: str, model_name: str) -> None:
    output = destination / output_name
    completed = {row.get("content_sha256"): row for row in read_jsonl(output) if row.get("content_sha256")}
    for cache_path in [DATA / f"asr_{model_name}.jsonl", DATA / "phase1061" / "experiment" / f"experiment_asr_{model_name}.jsonl"]:
        for row in read_jsonl(cache_path):
            if row.get("content_sha256") and row["content_sha256"] not in completed:
                completed[row["content_sha256"]] = row
    pending = [row for row in rows if row["content_sha256"] not in completed]
    print(json.dumps({"event": "asr_start", "model": model_name, "total": len(rows), "pending": len(pending)}), flush=True)
    if pending:
        backend = create_backend(model_name, "cuda:0")
        try:
            for index, row in enumerate(pending, 1):
                result = backend.transcribe(Path(row["path"]), row["duration_ms"])
                record = {**row, "model": model_name, "device": "cuda:0", **result}
                append_jsonl(output, record)
                completed[row["content_sha256"]] = record
                print(json.dumps({"event": "asr_progress", "model": model_name, "done": index, "total": len(pending),
                                  "latency_ms": result["latency_ms"], "rtf": result["rtf"]}), flush=True)
        finally:
            backend.close()
    with output.open("w", encoding="utf-8") as handle:
        for row in rows:
            record = completed.get(row["content_sha256"])
            if record is not None:
                handle.write(json.dumps(record, ensure_ascii=False) + "\n")
    write_json(destination / f"asr_{model_name}_summary.json", {"total": len(rows), "pending_before": len(pending), "done": len(rows)})


def attach_asr(report: list[dict], destination: Path) -> None:
    indexed = {}
    for model in ["sensevoice", "paraformer"]:
        for row in read_jsonl(destination / f"experiment_asr_{model}.jsonl"):
            indexed[(row.get("content_sha256"), model)] = row
    for row in report:
        digest = sha256_file(Path(row["output_path"]))
        row["content_sha256"] = digest
        for model in ["sensevoice", "paraformer"]:
            result = indexed.get((digest, model), {})
            row[f"{model}_text"] = result.get("text", "")
            row[f"{model}_latency_ms"] = result.get("latency_ms", "")
            row[f"{model}_rtf"] = result.get("rtf", "")
        base = next(item for item in report if item["case_id"] == row["case_id"] and item["variant"] == "A_legacy_24x")
        for model in ["sensevoice", "paraformer"]:
            row[f"{model}_changed_vs_legacy"] = row.get(f"{model}_text", "") != base.get(f"{model}_text", "")
        row["recognition_assessment"] = "REQUIRES_HUMAN_REFERENCE" if any(row.get(f"{m}_changed_vs_legacy") for m in ["sensevoice", "paraformer"]) else "UNCHANGED_NOT_PROOF_OF_QUALITY"


def plots(report: list[dict], destination: Path) -> None:
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    figure_dir = destination / "figures"
    figure_dir.mkdir(exist_ok=True)
    totals = {variant: sum(i(row["added_near_full_samples"]) for row in report if row["variant"] == variant) for variant in VARIANTS}
    fig, ax = plt.subplots(figsize=(11, 4))
    ax.bar(totals.keys(), totals.values(), color="steelblue")
    ax.set_ylabel("Added near-full samples")
    ax.tick_params(axis="x", rotation=35)
    fig.tight_layout()
    fig.savefig(figure_dir / "aggregate_added_near_full.png", dpi=140)
    plt.close(fig)
    for case in sorted(FOCUS):
        case_rows = {row["variant"]: row for row in report if row["session_id"] == case}
        if len(case_rows) != len(VARIANTS):
            continue
        case_id = case_rows["F_original"]["case_id"]
        raw, rate, _ = load_audio(Path(case_rows["F_original"]["output_path"]))
        time = np.arange(len(raw)) / rate
        fig, axes = plt.subplots(3, 1, figsize=(12, 9), sharex=True)
        for variant, color in [("A_legacy_24x", "#d62728"), ("B_legacy_safe_24x", "#2ca02c"), ("C_asymmetric_24x", "#1f77b4")]:
            samples, _, _ = load_audio(Path(case_rows[variant]["output_path"]))
            axes[0].plot(time, samples, linewidth=0.55, alpha=0.65, label=variant, color=color)
        axes[0].plot(time, raw, linewidth=0.6, alpha=0.7, label="original", color="black")
        axes[0].legend(loc="upper right", fontsize=8)
        axes[0].set_ylabel("PCM normalized")
        for variant in ["A_legacy_24x", "B_legacy_safe_24x", "C_asymmetric_24x", "D_asymmetric_soft_24x"]:
            frames = read_csv(destination / case_id / f"{variant}_frames.csv")
            axes[1].plot([i(x["pcm_start_sample"]) / rate for x in frames], [f(x["gain"]) for x in frames], label=variant, linewidth=1)
        axes[1].set_ylabel("Gain")
        axes[1].legend(loc="upper right", fontsize=8)
        labels = ["A", "B", "C", "D", "E4", "E8", "C8", "F"]
        values = [i(case_rows[v]["added_near_full_samples"]) for v in VARIANTS]
        axes[2].bar(labels, values)
        axes[2].set_ylabel("Added near-full")
        axes[2].set_xlabel("Seconds / variant")
        fig.suptitle(f"{case}: same-sample Kotlin replay")
        fig.tight_layout()
        fig.savefig(figure_dir / f"{case}_wave_gain_clip.png", dpi=140)
        plt.close(fig)


def low_voice_assessment(report: list[dict], selected: list[dict], destination: Path) -> None:
    low_ids = {row["case_id"] for row in selected if row.get("level") == "low"}
    pairs = []
    for case in sorted(low_ids):
        rows = {row["variant"]: row for row in report if row["case_id"] == case}
        a = rows.get("A_legacy_24x")
        b = rows.get("B_legacy_safe_24x")
        c = rows.get("C_asymmetric_24x")
        if not a or not b or not c or i(a["voice_samples"]) <= 0:
            continue
        pairs.append({"case_id": case, "source_id": a["session_id"],
                      "safe_minus_legacy_voice_db": f(b["voice_gain_db"]) - f(a["voice_gain_db"]),
                      "asymmetric_minus_safe_voice_db": f(c["voice_gain_db"]) - f(b["voice_gain_db"]),
                      "safe_sensevoice_changed": truth(b.get("sensevoice_changed_vs_legacy")),
                      "safe_paraformer_changed": truth(b.get("paraformer_changed_vs_legacy"))})
    deltas = [row["safe_minus_legacy_voice_db"] for row in pairs]
    asym = [row["asymmetric_minus_safe_voice_db"] for row in pairs]
    result = {
        "definition": "phase1061_selection level=low with non-empty original Silero voice mask",
        "cases": len(pairs), "safe_minus_legacy_voice_db_median": statistics.median(deltas) if deltas else None,
        "safe_minus_legacy_voice_db_min": min(deltas) if deltas else None,
        "safe_cases_loss_over_0_5db": sum(value < -0.5 for value in deltas),
        "asymmetric_minus_safe_voice_db_median": statistics.median(asym) if asym else None,
        "safe_sensevoice_changed": sum(row["safe_sensevoice_changed"] for row in pairs),
        "safe_paraformer_changed": sum(row["safe_paraformer_changed"] for row in pairs),
        "human_intelligibility": "NOT_TESTED",
        "note": "Silero掩码和本地ASR不是人工标准；只报告是否有系统性低音量退化证据，不宣称真人CER。",
        "samples": pairs,
    }
    write_json(destination / "low_voice_assessment.json", result)


def listening_page(report: list[dict], destination: Path) -> None:
    sections = []
    for source in sorted(FOCUS):
        rows = {row["variant"]: row for row in report if row["session_id"] == source}
        if len(rows) != len(VARIANTS):
            continue
        case = rows["F_original"]["case_id"]
        cards = []
        for variant, title in [("F_original", "F 原始PCM"), ("A_legacy_24x", "A 旧AGC"),
                               ("B_legacy_safe_24x", "B 峰值安全（默认）"), ("C_asymmetric_24x", "C 非对称"),
                               ("D_asymmetric_soft_24x", "D 非对称+软限幅")]:
            row = rows[variant]
            cards.append(f"<article><h3>{title}</h3><audio controls preload='none' src='{case}/{variant}.wav'></audio>"
                         f"<p>峰值 {row['raw_peak']}→{row['output_peak']}；硬截断 {row['hard_clipped_samples']}；"
                         f"新增近满幅 {row['added_near_full_samples']}；人声 {row['voice_gain_db']}dB；噪声 {row['noise_gain_db']}dB</p>"
                         f"<details><summary>双ASR文本（非人工标准）</summary><p>SenseVoice：{html.escape(row.get('sensevoice_text', ''))}</p>"
                         f"<p>Paraformer：{html.escape(row.get('paraformer_text', ''))}</p></details></article>")
        figure = f"figures/{source}_wave_gain_clip.png"
        sections.append(f"<section><h2>{source}</h2><img src='{figure}' alt='{source}波形增益削波图'><div class='grid'>{''.join(cards)}</div></section>")
    page = """<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'><meta name='viewport' content='width=device-width'>
<title>Phase 10.7 AGC 本地试听</title><style>body{font-family:system-ui;background:#10151d;color:#e9eef5;max-width:1400px;margin:auto;padding:20px}
section{border-top:1px solid #334155;padding:20px 0}.grid{display:grid;grid-template-columns:repeat(auto-fit,minmax(260px,1fr));gap:12px}
article{background:#182230;border-radius:10px;padding:12px}audio{width:100%}img{max-width:100%;background:white;border-radius:8px}p{line-height:1.5;color:#bbc7d6}
.warning{background:#3b2d13;padding:12px;border-radius:8px}</style></head><body><h1>Phase 10.7 真实录音 A/B</h1>
<p class='warning'>所有音频与文本仅本地保存。ASR文本变化不等于改善；人工听感、真人唤醒率、首句完整率与CER均 NOT TESTED。</p>
""" + "".join(sections) + "</body></html>"
    (destination / "listen.html").write_text(page, encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--force-replay", action="store_true")
    parser.add_argument("--skip-asr", action="store_true")
    parser.add_argument("--limit", type=int, default=0)
    args = parser.parse_args()
    OUTPUT.mkdir(parents=True, exist_ok=True)
    selected = load_selection()
    if args.limit:
        selected = selected[:args.limit]
    replay(selected, OUTPUT, args.force_replay)
    summaries = [row for row in read_csv(OUTPUT / "kotlin_summary.csv") if row["case_id"] in {x["case_id"] for x in selected}]
    selected_by_id = {row["case_id"]: row for row in selected}
    report = [analyze(selected_by_id[row["case_id"]], row, OUTPUT) for row in summaries]
    if not args.skip_asr:
        assets = asr_rows(report)
        for model in ["sensevoice", "paraformer"]:
            run_asr(assets, OUTPUT, f"experiment_asr_{model}.jsonl", model)
        attach_asr(report, OUTPUT)
    else:
        for row in report:
            row["recognition_assessment"] = "NOT_TESTED_ASR_SKIPPED"
    write_csv(OUTPUT / "ab_report.csv", report)
    low_voice_assessment(report, selected, OUTPUT)
    focus = [row for row in report if row["session_id"] in FOCUS]
    write_csv(OUTPUT / "focus_7_cases.csv", focus)
    focus_fields = ["session_id", "case_id", "variant", "raw_peak", "output_peak", "hard_clipped_samples",
                    "peak_protected_samples", "peak_protected_frames", "soft_limited_samples", "raw_near_full_samples",
                    "output_near_full_samples", "added_near_full_samples", "voice_gain_db", "noise_gain_db",
                    "high_energy_gain_db", "waveform_correlation", "process_avg_ns", "process_max_ns",
                    "sensevoice_changed_vs_legacy", "paraformer_changed_vs_legacy"]
    write_csv(OUTPUT / "focus_metrics.csv", focus, fieldnames=focus_fields)
    aggregate = []
    for variant in VARIANTS:
        rows = [row for row in report if row["variant"] == variant]
        aggregate.append({
            "variant": variant, "cases": len(rows),
            "hard_clipped_samples": sum(i(row["hard_clipped_samples"]) for row in rows),
            "added_near_full_samples": sum(i(row["added_near_full_samples"]) for row in rows),
            "voice_mask_cases": sum(i(row["voice_samples"]) > 0 for row in rows),
            "voice_gain_db_median": statistics.median(f(row["voice_gain_db"]) for row in rows if i(row["voice_samples"]) > 0),
            "noise_gain_db_median": statistics.median(f(row["noise_gain_db"]) for row in rows if i(row["noise_samples"]) > 0),
            "waveform_correlation_median": statistics.median(f(row["waveform_correlation"]) for row in rows),
            "process_avg_ns_median": statistics.median(f(row["process_avg_ns"]) for row in rows),
            "process_max_ns_max": max(f(row["process_max_ns"]) for row in rows),
            "sensevoice_changed_vs_legacy": sum(bool(row.get("sensevoice_changed_vs_legacy")) for row in rows),
            "paraformer_changed_vs_legacy": sum(bool(row.get("paraformer_changed_vs_legacy")) for row in rows),
            "both_models_changed_vs_legacy": sum(bool(row.get("sensevoice_changed_vs_legacy")) and bool(row.get("paraformer_changed_vs_legacy")) for row in rows),
            "sensevoice_empty": sum(not row.get("sensevoice_text") for row in rows),
            "paraformer_empty": sum(not row.get("paraformer_text") for row in rows),
            "asr_assessment": "NOT_TESTED" if args.skip_asr else "TEXT_CHANGES_REQUIRE_HUMAN_REFERENCE",
        })
    write_csv(OUTPUT / "aggregate.csv", aggregate)
    write_json(OUTPUT / "experiment_summary.json", {
        "schema": "phase107_agc_v1", "cases": len(selected), "variants": VARIANTS,
        "production_algorithm": "modules/audio/src/main/java/com/deskpet/eyes/voice/SoftwareAgc.kt",
        "focus_cases": sorted(FOCUS), "alignment": "exact_same_input_sample_coordinates",
        "human_listening": "NOT_TESTED", "aggregate": aggregate,
    })
    plots(report, OUTPUT)
    listening_page(report, OUTPUT)
    print(json.dumps({"ok": True, "cases": len(selected), "rows": len(report), "output": str(OUTPUT)}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
