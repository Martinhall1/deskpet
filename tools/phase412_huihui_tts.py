# -*- coding: utf-8 -*-
"""用 Windows 自带中文语音（Microsoft Huihui Desktop，16k）合成 16k 中文测试音频，用于核对 ASR 模型真实水平。"""
import json
import os
import subprocess

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
A = os.path.join(ROOT, "artifacts", "phase4_12", "audio")
OUT = os.path.join(A, "asr16")
os.makedirs(OUT, exist_ok=True)

PS1 = os.path.join(ROOT, "tools", "phase412_huihui_tts.ps1")


def synth(text, path):
    tf = path + ".txt"
    with open(tf, "w", encoding="utf-8") as f:
        f.write(text)
    try:
        p = subprocess.run(["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", PS1, tf, path],
                           capture_output=True, text=True, timeout=25)
    except subprocess.TimeoutExpired:
        print("timeout", text, flush=True)
        return False
    if p.returncode != 0:
        print("fail", text, p.stderr[:200], flush=True)
        return False
    return os.path.exists(path) and os.path.getsize(path) > 1000


def main():
    meta = json.load(open(os.path.join(A, "tts_texts.json"), encoding="utf-8"))
    ids = [k for k in meta if not k.startswith("sp") and not k.startswith("think") and k != "cmd_stop2"]
    refs = {}
    ok = 0
    for tid in ids:
        text = meta[tid]["text"]
        name = f"hh_{tid}.wav"
        path = os.path.join(OUT, name)
        if os.path.exists(path) and os.path.getsize(path) > 1000:
            ok += 1
        elif synth(text, path):
            ok += 1
        refs[name] = {"text": text, "cond": "huihui16k"}
    json.dump(refs, open(os.path.join(A, "asr16_refs.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("synth", ok, "/", len(ids))


if __name__ == "__main__":
    main()
