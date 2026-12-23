# -*- coding: utf-8 -*-
"""用 Huihui 16k 中文语音合成 KWS 正例唤醒词。"""
import json
import os
import subprocess

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
A = os.path.join(ROOT, "artifacts", "phase4_12", "audio")
OUT = os.path.join(A, "kws")
os.makedirs(OUT, exist_ok=True)
PS1 = os.path.join(ROOT, "tools", "phase412_huihui_tts.ps1")
TEXTS = [("w0", "朵朵你好呀"), ("w1", "朵朵"), ("w2", "你好朵朵"), ("w3", "嗨朵朵"), ("w4", "朵朵你好呀")]


def synth(text, path):
    tf = path + ".txt"
    open(tf, "w", encoding="utf-8").write(text)
    try:
        p = subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", PS1, tf, path],
                           capture_output=True, text=True, timeout=25)
    except subprocess.TimeoutExpired:
        print("timeout", text, flush=True)
        return False
    return os.path.exists(path) and os.path.getsize(path) > 1000


if __name__ == "__main__":
    for wid, text in TEXTS:
        p = os.path.join(OUT, f"huihui_{wid}.wav")
        if not os.path.exists(p):
            print(wid, synth(text, p), flush=True)
    print("done", len(os.listdir(OUT)))
