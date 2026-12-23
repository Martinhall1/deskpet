import inspect
import numpy as np
from transformers.audio_utils import spectrogram, mel_filter_bank, window_function

s = inspect.getsource(spectrogram)
i = s.find("    if center")
print("=== spectrogram core ===")
print(s[i:i + 4200])
print("=== mel_filter_bank core ===")
m = inspect.getsource(mel_filter_bank)
j = m.find("mel_min")
if j < 0:
    j = m.find("min_log_mel")
print(m[max(0, j - 600):j + 2200])
print("=== window hann ===")
w = inspect.getsource(window_function)
k = w.find('if name == "hann"')
print(w[max(0, k - 100):k + 500])
print("=== mel filters shape ===")
mf = mel_filter_bank(num_frequency_bins=201, num_mel_filters=80, min_frequency=0.0, max_frequency=8000.0, sampling_rate=16000, norm="slaney", mel_scale="slaney")
print(mf.shape, mf.dtype, float(mf.sum()), mf[0, :5], mf[-1, :5])
np.save("models/smart-turn/mel_filters.npy", mf.astype(np.float32))
