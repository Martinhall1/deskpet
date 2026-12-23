# -*- coding: utf-8 -*-
"""拉取设备内部目录中 TTS 生成的 wav 到 artifacts/phase4_12/audio/tts/。"""
import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import phase412_bench as B

OUT = os.path.join(ROOT, "artifacts", "phase4_12", "audio", "tts")


def main():
    adb, serial = B.adb_serial()
    pkg = B.PKG["sherpa"]
    _, out, _ = B.adb_run(adb, serial, ["shell", f"run-as {pkg} ls files/bench/"], timeout=30)
    names = [n.strip() for n in out.splitlines() if n.strip().startswith("tts_") and n.strip().endswith(".wav")]
    os.makedirs(OUT, exist_ok=True)
    ok = 0
    for n in names:
        local = os.path.join(OUT, n)
        if os.path.exists(local) and os.path.getsize(local) > 1000:
            ok += 1
            continue
        with open(local, "wb") as f:
            p = subprocess.run([adb, "-s", serial, "exec-out", "run-as", pkg, "cat", f"files/bench/{n}"],
                               stdout=f, stderr=subprocess.PIPE, timeout=120)
        if p.returncode == 0 and os.path.getsize(local) > 1000:
            ok += 1
        else:
            print("fail", n)
    print("pulled", ok, "/", len(names), "->", OUT)


if __name__ == "__main__":
    main()
