# -*- coding: utf-8 -*-
"""Phase 4.12：下载轻量评测模型到 bench/models/（不入 APK、不入 git），记录大小与 sha256。

用法：python tools/phase412_fetch_models.py [name ...]
"""
import hashlib
import json
import os
import sys
import tarfile
import time
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MODELS = os.path.join(ROOT, "bench", "models")
MANIFEST = os.path.join(MODELS, "MANIFEST.json")

HF = "https://huggingface.co"
GH = "https://github.com/k2-fsa/sherpa-onnx/releases/download"

ITEMS = [
    # name, url, 目标相对路径, 解压目录（可选）
    ("bge_model", f"{HF}/Xenova/bge-small-zh-v1.5/resolve/main/onnx/model_quantized.onnx", "bge-small-zh-v1.5/model_quantized.onnx", None),
    ("bge_vocab", f"{HF}/Xenova/bge-small-zh-v1.5/resolve/main/vocab.txt", "bge-small-zh-v1.5/vocab.txt", None),
    ("bge_tokcfg", f"{HF}/Xenova/bge-small-zh-v1.5/resolve/main/tokenizer_config.json", "bge-small-zh-v1.5/tokenizer_config.json", None),
    ("smart_turn", f"{HF}/pipecat-ai/smart-turn-v3/resolve/main/smart-turn-v3.2-cpu.onnx", "smart-turn/smart-turn-v3.2-cpu.onnx", None),
    ("smart_turn_readme", f"{HF}/pipecat-ai/smart-turn-v3/resolve/main/README.md", "smart-turn/README.md", None),
    ("asr_zh_14m", f"{GH}/asr-models/sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23.tar.bz2", "_arch/asr_zh_14m.tar.bz2", "sherpa/asr_zh_14m"),
    ("tts_zh_icefall", f"{GH}/tts-models/vits-icefall-zh-aishell3.tar.bz2", "_arch/tts_zh_icefall.tar.bz2", "sherpa/tts_zh_icefall"),
    ("speaker_campplus", f"{GH}/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx", "sherpa/speaker_campplus_zh_en.onnx", None),
    ("silero_vad_v5", f"{GH}/asr-models/silero_vad_v5.onnx", "sherpa/silero_vad_v5.onnx", None),
    ("silero_vad_v4", f"{GH}/asr-models/silero_vad.onnx", "sherpa/silero_vad.onnx", None),
]


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def load_manifest():
    if os.path.exists(MANIFEST):
        return json.load(open(MANIFEST, encoding="utf-8"))
    return {}


def save_manifest(m):
    os.makedirs(MODELS, exist_ok=True)
    json.dump(m, open(MANIFEST, "w", encoding="utf-8"), ensure_ascii=False, indent=2)


def fetch(name, url, rel, extract_to):
    dst = os.path.join(MODELS, rel)
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    if os.path.exists(dst) and os.path.getsize(dst) > 0 and extract_to is None:
        print(f"[skip] {name} exists {os.path.getsize(dst)/1e6:.2f}MB", flush=True)
        return dst
    if os.path.exists(dst) and extract_to is not None and os.path.isdir(os.path.join(MODELS, extract_to)):
        print(f"[skip] {name} extracted", flush=True)
        return dst
    tmp = dst + ".part"
    t0 = time.time()
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
    total = 0
    with urllib.request.urlopen(req, timeout=120) as r, open(tmp, "wb") as f:
        clen = int(r.headers.get("Content-Length") or 0)
        while True:
            chunk = r.read(1 << 20)
            if not chunk:
                break
            f.write(chunk)
            total += len(chunk)
            if total % (20 << 20) < (1 << 20):
                print(f"  {name} {total/1e6:.0f}/{clen/1e6:.0f}MB", flush=True)
    os.replace(tmp, dst)
    print(f"[ok] {name} {total/1e6:.2f}MB in {time.time()-t0:.1f}s", flush=True)
    if extract_to is not None:
        out_dir = os.path.join(MODELS, extract_to)
        os.makedirs(out_dir, exist_ok=True)
        with tarfile.open(dst, "r:bz2") as tf:
            tf.extractall(out_dir)
        print(f"[extract] {name} -> {out_dir}", flush=True)
    return dst


def main():
    want = set(sys.argv[1:])
    manifest = load_manifest()
    for name, url, rel, extract_to in ITEMS:
        if want and name not in want:
            continue
        try:
            p = fetch(name, url, rel, extract_to)
            dst = os.path.join(MODELS, rel)
            entry = {"url": url, "path": rel, "size": os.path.getsize(dst) if os.path.exists(dst) else 0,
                     "sha256": sha256(dst) if os.path.exists(dst) else ""}
            manifest[name] = entry
            save_manifest(manifest)
        except Exception as e:
            print(f"[ERR] {name}: {type(e).__name__}: {e}", flush=True)
    print("DONE", flush=True)


if __name__ == "__main__":
    main()
