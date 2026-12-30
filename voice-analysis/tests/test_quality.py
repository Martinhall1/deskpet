import numpy as np

from voice_analysis.quality import analyze_samples


def test_quality_detects_tone_and_clipping():
    rate = 16000
    t = np.arange(rate) / rate
    samples = np.sin(2 * np.pi * 440 * t).astype(np.float32)
    samples[:100] = 1.0
    result = analyze_samples(samples, rate)
    assert result["analysis_frame_ms"] == 20
    assert result["energy_voice_pct"] > 99
    assert result["clip_pct"] > 0
    assert result["peak_dbfs"] == 0
    assert 400 < result["spectral_centroid_hz"] < 500


def test_quality_silence_is_not_voice():
    result = analyze_samples(np.zeros(16000, dtype=np.float32), 16000)
    assert result["energy_voice_pct"] == 0
    assert result["silence_pct"] == 100
    assert result["snr_estimate_db"] == 0
