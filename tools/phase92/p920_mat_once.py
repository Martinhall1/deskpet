# -*- coding: utf-8 -*-
"""Phase 9.2.0 补充：S12A（当前更近的音箱）适中音量播放 2 条本人语音素材 + 手机录音闭环。
LAN-only：音频仅由本机临时 HTTP 服务提供给音箱拉流，不经任何云端。"""
import json
import os
import shutil
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
from p920_accept import HttpAudio, analyze_wav, dbg_fire_and_forget, lan_ip, pull_wav  # noqa: E402
from p920_diag import wait_full  # noqa: E402

PKG = p5.PKG
TMP = os.environ["TEMP"]
MATERIAL = os.path.join(TMP, "p9-diag", "p92-material")
HTTP_DIR = os.path.join(TMP, "p9-diag", "p92-http")
OUT_DIR = os.path.join(TOOLS, "output", "p92_recordings")


def main():
    target = "vivo"
    tail = "49b9"          # S12A
    play_vol = 50
    orig_vol = 12
    args = sys.argv[1:]
    if "--target" in args:
        target = args[args.index("--target") + 1]
    if "--tail" in args:
        tail = args[args.index("--tail") + 1]
    if "--vol" in args:
        play_vol = int(args[args.index("--vol") + 1])
    if "--orig-vol" in args:
        orig_vol = int(args[args.index("--orig-vol") + 1])
    adb, serial = require_target(target, None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT_DIR, exist_ok=True)
    os.makedirs(HTTP_DIR, exist_ok=True)

    p5.debug_cmd(adb, serial, "voice stop", wait=8)
    p5.debug_cmd(adb, serial, "voice desktop off", wait=8)
    p5.debug_cmd(adb, serial, "wake off", wait=8)
    files = [f for f in sorted(os.listdir(MATERIAL)) if f.startswith("mat_") and f.endswith(".wav")]
    # 选 1 清晰短句 + 1 普通问句
    picks = [f for f in files if "clear_short" in f or "question" in f][:2]
    report = {}
    http = None
    try:
        for f in picks:
            shutil.copy2(os.path.join(MATERIAL, f), os.path.join(HTTP_DIR, f))
        http = HttpAudio(HTTP_DIR)
        http.start()
        ip = lan_ip()
        xc.mina("volume", did_tail=tail, volume=play_vol)
        time.sleep(0.5)
        for f in picks:
            name = f"p92_mat2_{f}"
            full_cmd = f"speaker record 12000 {name} vr"
            prev = p5._read_result(adb, serial)
            dbg_fire_and_forget(adb, serial, full_cmd)
            time.sleep(1.2)
            req_ms = int(time.time() * 1000)
            hits0 = len(http.hits)
            ru = xc.mina("play_url", did_tail=TAIL, url=f"http://{ip}:18799/{f}")
            time.sleep(12.5)
            rec = wait_full(adb, serial, full_cmd, prev)
            local = pull_wav(adb, serial, name, OUT_DIR)
            entry = {"material": f, "say": {k: ru.get(k) for k in ("ok", "result", "error")},
                     "pulls": http.hits[hits0:], "request_ms": req_ms, "record": rec}
            if local:
                entry["audio"] = analyze_wav(local)
            report[f] = entry
            print(f"MAT2 {json.dumps(entry, ensure_ascii=False)[:380]}", flush=True)
            xc.mina("stop", did_tail=tail)
            time.sleep(1.5)
    finally:
        if http:
            http.stop()
        xc.mina("volume", did_tail=tail, volume=orig_vol)
        p5.debug_cmd(adb, serial, "voice stop", wait=8)
        p5.debug_cmd(adb, serial, "voice desktop on", wait=8)
        p5.debug_cmd(adb, serial, "wake on", wait=8)
    with open(os.path.join(TOOLS, "output", "p92_mat2.json"), "w", encoding="utf-8") as fp:
        json.dump(report, fp, ensure_ascii=False, indent=1)
    print("saved tools/output/p92_mat2.json")


if __name__ == "__main__":
    main()
