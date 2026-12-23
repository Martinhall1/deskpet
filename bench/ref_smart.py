"""本地参考：验证 smart-turn 预处理与输出范围（仅用于核对 Kotlin 实现，不参与设备评测）。"""
import json
import sys
import wave

import numpy as np
import onnxruntime as ort
from transformers import WhisperFeatureExtractor

ROOT = "models"


def read_wav(path):
    with wave.open(path, "rb") as w:
        assert w.getsampwidth() == 2
        n = w.getnframes()
        ch = w.getnchannels()
        sr = w.getframerate()
        raw = w.readframes(n)
    x = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
    if ch > 1:
        x = x.reshape(-1, ch).mean(axis=1)
    if sr != 16000:
        # 线性重采样（与 Kotlin 一致）
        out_len = int(len(x) * 16000 / sr)
        idx = np.arange(out_len) * (sr / 16000.0)
        i0 = idx.astype(np.int32)
        frac = (idx - i0).astype(np.float32)
        a = x[np.clip(i0, 0, len(x) - 1)]
        b = x[np.clip(i0 + 1, 0, len(x) - 1)]
        x = a + (b - a) * frac
    return x


def main():
    fe = WhisperFeatureExtractor(chunk_length=8)
    so = ort.SessionOptions()
    so.intra_op_num_threads = 4
    sess = ort.InferenceSession(f"{ROOT}/smart-turn/smart-turn-v3.2-cpu.onnx", sess_options=so, providers=["CPUExecutionProvider"])
    for p in sys.argv[1:]:
        x = read_wav(p)
        maxn = 8 * 16000
        if len(x) > maxn:
            x = x[-maxn:]
        elif len(x) < maxn:
            x = np.pad(x, (maxn - len(x), 0))
        f = fe(x, sampling_rate=16000, return_tensors="np", padding="max_length", max_length=maxn, truncation=True, do_normalize=True).input_features[0].astype(np.float32)
        out = sess.run(None, {"input_features": f[None, :, :]})[0][0][0]
        print(p, "frames_nonzero", int((f.sum(axis=0) != 0).sum()), "out", float(out), "sigmoid", float(1 / (1 + np.exp(-out))))


if __name__ == "__main__":
    main()
