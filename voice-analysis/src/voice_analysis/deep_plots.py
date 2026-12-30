from __future__ import annotations

import json
import math
import textwrap
from collections import Counter
from pathlib import Path

import numpy as np

from .common import read_csv, write_json
from .quality import load_audio


def _float(value, default=0.0):
    try:
        return float(value)
    except (TypeError, ValueError):
        return default


def _plt():
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "Segoe UI Emoji", "DejaVu Sans"]
    plt.rcParams["axes.unicode_minus"] = False
    return plt


def plot_pair_case(case_id: str, raw_path: Path, proc_path: Path, destination: Path,
                   title: str = "", metrics: dict | None = None) -> Path | None:
    plt = _plt()
    try:
        raw, rate, _ = load_audio(raw_path)
        proc, proc_rate, _ = load_audio(proc_path)
    except Exception:
        return None
    fig, axes = plt.subplots(3, 2, figsize=(14, 10))
    for line, (label, samples, sample_rate) in enumerate((("raw", raw, rate), ("proc", proc, proc_rate))):
        stride = max(1, len(samples) // 5000)
        axes[line][0].plot(np.arange(len(samples))[::stride] / sample_rate, samples[::stride], linewidth=0.55)
        axes[line][0].set_title(f"{label} 波形")
        axes[line][0].set_xlabel("秒")
        axes[line][0].set_ylim(-1, 1)
        import warnings
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", RuntimeWarning)
            axes[line][1].specgram(samples, NFFT=512, Fs=sample_rate, noverlap=384, cmap="magma")
        axes[line][1].set_title(f"{label} 时频谱")
        axes[line][1].set_ylim(0, min(8000, sample_rate // 2))
    for label, samples, sample_rate, color in (("raw", raw, rate, "#1976d2"), ("proc", proc, proc_rate, "#d32f2f")):
        from scipy.signal import welch
        freq, power = welch(samples, fs=sample_rate, nperseg=min(2048, len(samples)))
        axes[2][0].semilogy(freq, np.maximum(power, 1e-20), label=label, linewidth=1, color=color)
    axes[2][0].set_title("Welch平均功率谱对照")
    axes[2][0].set_xlabel("Hz")
    axes[2][0].set_xlim(0, min(8000, rate // 2))
    axes[2][0].legend()
    axes[2][1].axis("off")
    if metrics:
        fields = [
            f"全文件RMS：raw {metrics.get('raw_rms_dbfs', '')} dBFS / proc {metrics.get('proc_rms_dbfs', '')} dBFS",
            f"人声区RMS：raw {metrics.get('aligned_voice_rms_raw_dbfs', '')} / proc {metrics.get('aligned_voice_rms_proc_dbfs', '')} dBFS",
            f"Peak：raw {metrics.get('raw_peak_dbfs', '')} / proc {metrics.get('proc_peak_dbfs', '')} dBFS",
            f"人声区逐帧增益中位：{metrics.get('voice_gain_median_db', '')} dB",
            f"削波：raw {metrics.get('raw_clip_pct', '')}% / proc {metrics.get('proc_clip_pct', '')}%",
            f"同源SNR估计：raw {metrics.get('aligned_snr_raw_db', '')} / proc {metrics.get('aligned_snr_proc_db', '')} dB",
            f"对齐：{metrics.get('alignment_method', '生成变体相同样本轴')}；严格共同时间戳=False",
            f"退化候选：{metrics.get('quality_degradation_reasons', '仅供人工试听')}",
            "", "raw SenseVoice：" + str(metrics.get("raw_sensevoice", "")),
            "raw Paraformer：" + str(metrics.get("raw_paraformer", "")),
            "proc SenseVoice：" + str(metrics.get("proc_sensevoice", "")),
            "proc Paraformer：" + str(metrics.get("proc_paraformer", "")),
            "云端：" + str(metrics.get("cloud_transcript", "")),
            "回复：" + str(metrics.get("assistant_response", "")),
        ]
        wrapped = []
        for field in fields:
            wrapped.extend(textwrap.wrap(field, width=48) or [""])
        axes[2][1].text(0, 1, "\n".join(wrapped[:22]), va="top", fontsize=9, family="Microsoft YaHei")
    fig.suptitle(title or case_id, fontsize=11)
    fig.tight_layout()
    destination.mkdir(parents=True, exist_ok=True)
    path = destination / f"{case_id}.png"
    fig.savefig(path, dpi=115)
    plt.close(fig)
    return path


def _save(fig, path: Path):
    fig.tight_layout()
    path.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(path, dpi=130)
    import matplotlib.pyplot as plt
    plt.close(fig)


def run_deep_plots(output: Path) -> dict:
    plt = _plt()
    phase = output / "phase1061"
    destination = phase / "plots"
    pairs = read_csv(phase / "raw_proc_36.csv")
    manifest = []
    for index, row in enumerate(pairs, 1):
        path = plot_pair_case(row["case_id"], Path(row["raw_path"]), Path(row["proc_path"]), destination / "pairs",
                              title=f"{row['case_id']} | {row['source_id']} | {row.get('audio_profile', '')}", metrics=row)
        if path:
            manifest.append({"case_id": row["case_id"], "image": str(path), "source_id": row["source_id"]})
        if index % 12 == 0:
            print(f"phase1061 plots {index}/{len(pairs)}", flush=True)
    write_json(destination / "pairs_manifest.json", manifest)

    fig, axes = plt.subplots(1, 2, figsize=(13, 4.5))
    axes[0].hist([_float(r["raw_rms_dbfs"]) for r in pairs], bins=14, alpha=0.65, label="raw全文件")
    axes[0].hist([_float(r["proc_rms_dbfs"]) for r in pairs], bins=14, alpha=0.65, label="proc全文件")
    axes[0].set_title("36对全文件RMS分布（受静音占比影响）")
    axes[0].set_xlabel("dBFS")
    axes[0].legend()
    axes[1].hist([_float(r["aligned_voice_rms_raw_dbfs"]) for r in pairs], bins=14, alpha=0.65, label="raw人声区")
    axes[1].hist([_float(r["aligned_voice_rms_proc_dbfs"]) for r in pairs], bins=14, alpha=0.65, label="proc人声区")
    axes[1].set_title("估计对齐人声区RMS分布")
    axes[1].set_xlabel("dBFS")
    axes[1].legend()
    _save(fig, destination / "volume_distribution.png")

    fig, axes = plt.subplots(1, 2, figsize=(13, 4.5))
    axes[0].hist([_float(r["rms_delta_db"]) for r in pairs], bins=14, color="#ef6c00")
    axes[0].set_title("全文件RMS增量")
    axes[0].set_xlabel("proc-raw dB")
    axes[1].hist([_float(r["voice_gain_median_db"]) for r in pairs], bins=14, color="#00897b")
    axes[1].set_title("人声区逐帧增益中位数（估计对齐）")
    axes[1].set_xlabel("dB")
    _save(fig, destination / "gain_distribution.png")

    fig, axes = plt.subplots(1, 2, figsize=(13, 4.5))
    axes[0].boxplot([[_float(r["raw_clip_pct"]) for r in pairs], [_float(r["proc_clip_pct"]) for r in pairs]],
                    tick_labels=["raw", "proc"], showfliers=True)
    axes[0].set_title("削波样本比例")
    axes[0].set_ylabel("%")
    axes[1].hist([_float(r["aligned_snr_delta_db"]) for r in pairs], bins=14, color="#5e35b1")
    axes[1].axvline(0, color="black", linewidth=0.8)
    axes[1].set_title("同源SNR估计变化（proc-raw）")
    axes[1].set_xlabel("dB")
    _save(fig, destination / "clip_snr_distribution.png")

    disagreements = read_csv(phase / "model_disagreement_27.csv")
    counts = Counter(r["category_A_H"] for r in disagreements)
    fig, ax = plt.subplots(figsize=(8, 4.5))
    labels = sorted(counts)
    ax.bar(labels, [counts[x] for x in labels], color="#3949ab")
    ax.set_title("27条模型分歧审查分类（不是27条云端错误）")
    ax.set_ylabel("条数")
    _save(fig, destination / "disagreement_categories.png")

    unaccepted = read_csv(phase / "unaccepted_188.csv")
    causes = Counter(r["probable_root_cause"] for r in unaccepted)
    labels = list(causes)
    wrapped = ["\n".join(textwrap.wrap(x, 22)) for x in labels]
    fig, ax = plt.subplots(figsize=(12, 5.5))
    ax.barh(wrapped, [causes[x] for x in labels], color="#00838f")
    ax.invert_yaxis()
    ax.set_title("188条未接受候选事件链分类（不等于188次漏听）")
    _save(fig, destination / "unaccepted_causes.png")

    repeats = [r for r in read_csv(phase / "repetition_cases.csv") if r.get("source") == "capture_turns" and _float(r["review_priority"]) >= 90][:5]
    fig, axes = plt.subplots(len(repeats) or 1, 1, figsize=(15, 3.2 * (len(repeats) or 1)), squeeze=False)
    for ax, row in zip(axes[:, 0], repeats):
        ax.axis("off")
        text = (f"第一次用户：{row['first_user_text']}\n手机/朵朵第一次回复：{row['first_assistant_response'] or '无回复记录'}\n"
                f"↓ {int(_float(row['gap_ms'])) / 1000:.1f}秒\n第二次用户：{row['second_user_text']}\n"
                f"朵朵第二次回复：{row['second_assistant_response'] or '无回复记录'}\n"
                f"证据边界：{row['why_second_succeeded']}；{row['second_louder_evidence']}")
        ax.text(0.01, 0.95, "\n".join(textwrap.wrap(text, 76)), va="top", fontsize=10,
                bbox=dict(boxstyle="round,pad=0.7", facecolor="#fff8e1", edgecolor="#ffb300"))
    if not repeats:
        axes[0][0].text(0.1, 0.5, "无满足条件的有音频重复案例")
    fig.suptitle("典型重复/纠错候选时间轴：仅文本证据，不自动认定系统故障")
    _save(fig, destination / "typical_failure_timelines.png")

    experiment_file = phase / "experiment" / "gain_experiment.csv"
    if experiment_file.is_file():
        rows = read_csv(experiment_file)
        variants = list(dict.fromkeys(r["variant"] for r in rows))
        levels = ("low", "normal", "high")
        fig, axes = plt.subplots(1, 3, figsize=(19, 6), sharey=True)
        for ax, level in zip(axes, levels):
            values = [[_float(r["reference_voice_gain_db"]) for r in rows if r["variant"] == variant and r["level"] == level]
                      for variant in variants]
            ax.boxplot(values, tick_labels=[v.replace("_softlimit", "\nsoft").replace("_agc_", "\nagc ") for v in variants], showfliers=False)
            ax.axhline(0, color="black", linewidth=0.7)
            ax.tick_params(axis="x", rotation=65, labelsize=8)
            ax.set_title(level)
        axes[0].set_ylabel("参考人声区增益 dB")
        fig.suptitle("离线生成变体人声区增益分布（无人工真值，不代表识别准确率）")
        _save(fig, destination / "experiment_gain_by_level.png")
    result = {"pair_plots": len(manifest), "destination": str(destination),
              "experiment_plot": experiment_file.is_file()}
    write_json(destination / "summary.json", result)
    return result
