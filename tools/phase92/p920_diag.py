# -*- coding: utf-8 -*-
"""Phase 9.2.0 聚焦诊断：音量设置验证 + 播放中状态查询 + 正确录音结果读取。

针对一轮全量验证中「手机几乎录不到声音」的问题，逐台音箱：
- 设置音量 50 并立即回读确认
- 先快照 last_result，再发录音广播，再请求 tone URL 播放
- 播放中途查询 player_get_status
- 正确匹配录音结果（peak/rms_dbfs 来自 AudioRecord 实测）
"""
import json
import os
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
from p920_accept import (HttpAudio, analyze_wav, dbg_fire_and_forget, lan_ip,
                         make_tone, pull_wav)

PKG = p5.PKG
TMP = os.environ["TEMP"]
HTTP_DIR = os.path.join(TMP, "p9-diag", "p92-http")
OUT_DIR = os.path.join(TOOLS, "output", "p92_recordings")


def wait_full(adb, serial, full_cmd, prev, timeout=40.0):
    deadline = time.time() + timeout
    while time.time() < deadline:
        out = p5._read_result(adb, serial)
        if out.startswith("{") and out != prev:
            try:
                wrap = json.loads(out)
                if wrap.get("cmd") == full_cmd:
                    res = wrap.get("result")
                    return json.loads(res) if isinstance(res, str) else res
            except Exception:
                pass
        time.sleep(0.3)
    return {"ok": False, "error": "timeout"}


def main():
    target = "vivo"
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    adb, serial = require_target(target, None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT_DIR, exist_ok=True)

    devices = xc.mina("list").get("devices") or []
    online = [d for d in devices if str(d.get("presence")).lower() == "online" and d.get("volume") is not None]
    orig = {d["did_tail"]: d.get("volume") for d in online}

    p5.debug_cmd(adb, serial, "voice stop", wait=8)
    p5.debug_cmd(adb, serial, "voice desktop off", wait=8)
    p5.debug_cmd(adb, serial, "wake off", wait=8)
    report = {}
    try:
        os.makedirs(HTTP_DIR, exist_ok=True)
        make_tone(os.path.join(HTTP_DIR, "p92_tone.wav"))
        http = HttpAudio(HTTP_DIR)
        http.start()
        ip = lan_ip()
        for d in online:
            tail, hw = d["did_tail"], d.get("hardware") or d["did_tail"]
            rv = xc.mina("volume", did_tail=tail, volume=50)
            time.sleep(0.6)
            rb = xc.mina("status", did_tail=tail)
            name = f"p92_diag_{hw}.wav"
            full_cmd = f"speaker record 15000 {name} vr"
            prev = p5._read_result(adb, serial)
            dbg_fire_and_forget(adb, serial, full_cmd)
            time.sleep(1.5)
            req_ms = int(time.time() * 1000)
            hits0 = len(http.hits)
            ru = xc.mina("play_url", did_tail=tail, url=f"http://{ip}:18799/p92_tone.wav")
            time.sleep(2.5)
            mid = xc.mina("status", did_tail=tail)
            time.sleep(11.5)
            rec = wait_full(adb, serial, full_cmd, prev)
            local = pull_wav(adb, serial, name, OUT_DIR)
            entry = {
                "set_volume": {k: rv.get(k) for k in ("ok", "result", "error")},
                "volume_readback": {k: rb.get(k) for k in ("ok", "result", "error")},
                "play_url": {k: ru.get(k) for k in ("ok", "result", "error")},
                "status_during_play": mid.get("result"),
                "pulls": http.hits[hits0:],
                "request_ms": req_ms,
                "record": rec,
            }
            if local:
                entry["audio"] = analyze_wav(local)
            report[hw] = entry
            print(f"DIAG-{hw} {json.dumps(entry, ensure_ascii=False)[:420]}", flush=True)
            xc.mina("stop", did_tail=tail)
            time.sleep(1.5)
        http.stop()
    finally:
        for tail, vol in orig.items():
            xc.mina("volume", did_tail=tail, volume=int(vol or 12))
        p5.debug_cmd(adb, serial, "voice stop", wait=8)
        p5.debug_cmd(adb, serial, "voice desktop on", wait=8)
        p5.debug_cmd(adb, serial, "wake on", wait=8)
    with open(os.path.join(TOOLS, "output", "p92_diag.json"), "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=1)
    print("saved tools/output/p92_diag.json")


if __name__ == "__main__":
    main()
