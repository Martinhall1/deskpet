import wave
from pathlib import Path

from voice_analysis.inventory import build_inventory


def test_inventory_deduplicates_without_deleting(tmp_path: Path):
    import numpy as np
    samples = (np.sin(np.arange(1600) * 0.1) * 10000).astype("<i2")
    for name in ("s1_raw.wav", "copy.wav"):
        with wave.open(str(tmp_path / name), "wb") as handle:
            handle.setnchannels(1)
            handle.setsampwidth(2)
            handle.setframerate(16000)
            handle.writeframes(samples.tobytes())
    rows, summary = build_inventory([tmp_path], tmp_path / "out", tmp_path / "missing", workers=1)
    assert len(rows) == 2
    assert summary["unique_file_contents"] == 1
    assert summary["exact_duplicate_files"] == 1
    assert all((tmp_path / name).exists() for name in ("s1_raw.wav", "copy.wav"))
