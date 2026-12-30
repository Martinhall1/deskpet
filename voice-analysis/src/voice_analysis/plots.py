from __future__ import annotations

from pathlib import Path

import numpy as np

from .common import read_csv, write_json
from .quality import load_audio


def plot_examples(output: Path, limit: int = 12) -> None:
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    plt.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "DejaVu Sans"]
    plt.rcParams["axes.unicode_minus"] = False
    rows = read_csv(output / "regression_set.csv")[:limit]
    destination = output / "examples"
    destination.mkdir(parents=True, exist_ok=True)
    manifest = []
    for index, row in enumerate(rows, 1):
        pairs = [("raw", row["path"])]
        if row.get("counterpart_path"):
            pairs.append(("proc_attempted_upload", row["counterpart_path"]))
        fig, axes = plt.subplots(len(pairs), 2, figsize=(15, 4 * len(pairs)), squeeze=False)
        for line, (label, path_value) in enumerate(pairs):
            try:
                samples, rate, _ = load_audio(Path(path_value))
                time = np.arange(len(samples)) / rate
                axes[line][0].plot(time[::max(1, len(samples) // 4000)], samples[::max(1, len(samples) // 4000)], linewidth=0.6)
                axes[line][0].set_title(f"{label} waveform")
                axes[line][0].set_xlabel("seconds")
                axes[line][0].set_ylim(-1, 1)
                axes[line][1].specgram(samples, NFFT=512, Fs=rate, noverlap=384, cmap="magma")
                axes[line][1].set_title(f"{label} spectrogram")
                axes[line][1].set_ylim(0, 8000)
            except Exception as exc:
                axes[line][0].text(0.1, 0.5, f"{type(exc).__name__}: {exc}")
                axes[line][1].axis("off")
        fig.suptitle(f"{row.get('source_id')} | {row.get('suspected_reasons')}", fontsize=10)
        fig.tight_layout()
        path = destination / f"{index:02d}_{row.get('source_id')}.png"
        fig.savefig(path, dpi=120)
        plt.close(fig)
        manifest.append({"image": str(path), "raw": row["path"], "proc": row.get("counterpart_path", ""),
                         "sensevoice": row.get("sensevoice_text"), "paraformer": row.get("paraformer_text"),
                         "cloud": row.get("cloud_transcript"), "reason": row.get("suspected_reasons")})
    write_json(destination / "manifest.json", manifest)
