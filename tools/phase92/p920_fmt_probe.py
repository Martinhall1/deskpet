# -*- coding: utf-8 -*-
"""Phase 9.2.0 格式/电平探测：S12A 依次播放 tone/原始素材/响度统一版/44.1k 重采样版，手机录音对比。"""
import json
import os
import sys
import time
import wave

import numpy as np

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
from p920_accept import HttpAudio, analyze_wav, dbg_fire_and_forget, lan_ip, make_tone, pull_wav  # noqa: E402
from p920_diag import wait_full  # noqa: E402

PKG = p5.PKG
TMP = os.environ["TEMP"]
MATERIAL = os.path.join(TMP, "p9-diag", "p92-material")
HTTP_DIR = os.path.join(TMP, "p9-diag", "p92-http")
OUT_DIR = os.path.join(TOOLS, "output", "p92_recordings")
TAIL = "49b9"


def resample_wav(src, dst, sr_out=44100):
    with wave.open(src, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2").astype(np.float64)
    n_out = int(len(x) * sr_out / sr)
    xi = np.arange(len(x))
    xo = np.linspace(0, len(x) - 1, n_out)
    y = np.interp(xo, xi, x).astype("<i2")
    with wave.open(dst, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(sr_out)
        w.writeframes(y.tobytes())


def norm_peak(src, dst, peak=0.9):
    with wave.open(src, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2").astype(np.float64)
    g = peak * 32767.0 / max(1.0, float(np.max(np.abs(x))))
    y = np.clip(x * g, -32767, 32767).astype("<i2")
    with wave.open(dst, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(sr)
        w.writeframes(y.tobytes())


def main():
    target = "vivo"
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    adb, serial = require_target(target, None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT_DIR, exist_ok=True)
    os.makedirs(HTTP_DIR, exist_ok=True)

    src = os.path.join(MATERIAL, "mat_clear_short_s463t9.wav")
    variants = {
        "tone": None,
        "orig": src,
        "loud": None,
        "r44k": None,
    }
    make_tone(os.path.join(HTTP_DIR, "p_tone.wav"))
    variants["tone"] = os.path.join(HTTP_DIR, "p_tone.wav")
    norm_peak(src, os.path.join(HTTP_DIR, "p_loud.wav"))
    variants["loud"] = os.path.join(HTTP_DIR, "p_loud.wav")
    resample_wav(src, os.path.join(HTTP_DIR, "p_r44k.wav"))
    variants["r44k"] = os.path.join(HTTP_DIR, "p_r44k.wav")

    p5.debug_cmd(adb, serial, "voice stop", wait=8)
    p5.debug_cmd(adb, serial, "voice desktop off", wait=8)
    p5.debug_cmd(adb, serial, "wake off", wait=8)
    report = {}
    http = None
    try:
        http = HttpAudio(HTTP_DIR)
        http.start()
        ip = lan_ip()
        xc.mina("volume", did_tail=TAIL, volume=50)
        time.sleep(0.5)
        for tag, path in variants.items():
            name = os.path.basename(path)
            rec_name = f"p92_fmt_{tag}.wav"
            full_cmd = f"speaker record 14000 {rec_name} vr"
            prev = p5._read_result(adb, serial)
            dbg_fire_and_forget(adb, serial, full_cmd)
            time.sleep(1.2)
            req_ms = int(time.time() * 1000)
            hits0 = len(http.hits)
            ru = xc.mina("play_url", did_tail=TAIL, url=f"http://{ip}:18799/{name}")
            time.sleep(4)
            mid = xc.mina("status", did_tail=TAIL)
            time.sleep(9.5)
            rec = wait_full(adb, serial, full_cmd, prev)
            local = pull_wav(adb, serial, rec_name, OUT_DIR)
            entry = {"file": name, "play": {k: ru.get(k) for k in ("ok", "result", "error")},
                     "status_mid": mid.get("result"), "pulls": http.hits[hits0:],
                     "request_ms": req_ms, "record": rec}
            if local:
                entry["audio"] = analyze_wav(local)
            report[tag] = entry
            print(f"FMT-{tag} {json.dumps(entry, ensure_ascii=False)[:380]}", flush=True)
            xc.mina("stop", did_tail=TAIL)
            time.sleep(1.5)
    finally:
        if http:
            http.stop()
        xc.mina("volume", did_tail=TAIL, volume=12)
        p5.debug_cmd(adb, serial, "voice stop", wait=8)
        p5.debug_cmd(adb, serial, "voice desktop on", wait=8)
        p5.debug_cmd(adb, serial, "wake on", wait=8)
    with open(os.path.join(TOOLS, "output", "p92_fmt.json"), "w", encoding="utf-8") as fp:
        json.dump(report, fp, ensure_ascii=False, indent=1)
    print("saved tools/output/p92_fmt.json")


if __name__ == "__main__":
    main()
