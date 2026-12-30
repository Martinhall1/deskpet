import numpy as np

from voice_analysis.preprocess import android_agc, fixed_gain


def test_fixed_gain_preserves_shape_and_limits_peaks():
    t = np.arange(16000) / 16000
    samples = (np.sin(2 * np.pi * 220 * t) * 0.2).astype(np.float32)
    gained = fixed_gain(samples, 4)
    assert np.max(np.abs(gained)) < 0.98
    assert np.sqrt(np.mean(gained ** 2)) > np.sqrt(np.mean(samples ** 2))


def test_android_agc_silence_stays_silent():
    result, gains = android_agc(np.zeros(16000, dtype=np.float32))
    assert np.max(np.abs(result)) == 0
    assert max(gains) == 1


def test_android_agc_replica_keeps_stationary_first_peak_ungained():
    samples = (np.sin(np.arange(16000) * 0.1) * 0.01).astype(np.float32)
    result, gains = android_agc(samples)
    assert max(gains) == 1
    np.testing.assert_allclose(np.sqrt(np.mean(result ** 2)), np.sqrt(np.mean(samples ** 2)), rtol=1e-4)


def test_experimental_fixed_floor_agc_amplifies_quiet_tone():
    samples = (np.sin(np.arange(16000) * 0.1) * 0.01).astype(np.float32)
    result, gains = android_agc(samples, initial_noise_floor=8)
    assert np.isfinite(result).all()
    assert max(gains) > 1
    assert np.sqrt(np.mean(result ** 2)) > np.sqrt(np.mean(samples ** 2))
