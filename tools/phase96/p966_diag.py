# -*- coding: utf-8 -*-
"""Phase 9.6 诊断：B5 称呼词恢复 / B6b 触摸恢复 专项复现。

全程后台流式保存 logcat，结束后离线分析 WAKE/QUIET/TAP 事件链。
"""
import json
import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.abspath(os.path.join(HERE, ".."))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import p920_accept  # noqa: E402
from p920_accept import adb_shell, dbg_fire_and_forget, dbg_wait_result  # noqa: E402

PKG = p5.PKG
LOGFILE = os.path.join(TOOLS, "output", "p96", "p966_logcat.txt")


def ensure_fg(adb, serial):
    r = adb_shell(adb, serial, ["dumpsys", "activity", "activities"], timeout=15)
    if "topResumedActivity=ActivityRecord{" not in (r.stdout or "") or "com.deskpet.eyes/.MainActivity" not in ((r.stdout or "").split("topResumedActivity=ActivityRecord{")[-1][:200]):
        adb_shell(adb, serial, ["am", "start", "-n", "com.deskpet.eyes/.MainActivity"], timeout=10)
        time.sleep(1.5)


def dbg(adb, serial, cmd, wait=20.0):
    ensure_fg(adb, serial)
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def session(adb, serial):
    r = dbg(adb, serial, "voice state")
    if isinstance(r, dict) and isinstance(r.get("session"), dict):
        return r["session"]
    return r if isinstance(r, dict) else {}


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    adb_shell(adb, serial, ["settings", "put", "system", "screen_off_timeout", "1800000"], timeout=10)
        adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"])
    os.makedirs(os.path.dirname(LOGFILE), exist_ok=True)
    logf = open(LOGFILE, "w", encoding="utf-8", errors="replace")
    logproc = subprocess.Popen([adb, "-s", serial, "logcat"], stdout=logf, stderr=subprocess.DEVNULL)
    try:
        dbg(adb, serial, "voice quiet off")
        time.sleep(1)

        # --- D1: 称呼词恢复（debug kws wake） ---
        dbg(adb, serial, "voice quiet on")
        time.sleep(3)
        print("D1 pre:", json.dumps({k: session(adb, serial).get(k) for k in ("state", "quiet_mode", "quiet_listening")}))
        dbg(adb, serial, "voice kws wake mock")
        for i in range(10):
            time.sleep(1.5)
            s = session(adb, serial)
            print(f"D1 +{(i+1)*1.5:.0f}s:", s.get("state"), "quiet=", s.get("quiet_mode"), flush=True)
            if s.get("state") not in ("IDLE", "LOCAL_LISTENING"):
                break
        dbg(adb, serial, "voice stop")
        time.sleep(2)

        # --- D2: 触摸恢复（真实 tap，多点候选） ---
        dbg(adb, serial, "voice quiet on")
        time.sleep(3)
        size = adb_shell(adb, serial, ["wm", "size"]).stdout.strip()
        w, h = 1080, 2400
        try:
            wh = size.split(":")[-1].strip().split("x")
            w, h = int(wh[0]), int(wh[1])
        except Exception:
            pass
        print("screen:", size)
        for label, fx, fy in [("left-mid", 0.08, 0.5), ("top-mid", 0.5, 0.12), ("right-mid", 0.92, 0.5)]:
            adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"], timeout=10)
            time.sleep(0.4)
            adb_shell(adb, serial, ["input", "tap", str(int(w * fx)), str(int(h * fy))], timeout=10)
            time.sleep(1.2)
            adb_shell(adb, serial, ["input", "tap", str(int(w * fx)), str(int(h * fy))], timeout=10)
            time.sleep(2.5)
            s = session(adb, serial)
            q = dbg(adb, serial, "voice quiet state")
            print(f"D2 tap {label}: state={s.get('state')} quiet={q.get('computed_active')}", flush=True)
            if q.get("computed_active") is False:
                break
        dbg(adb, serial, "voice stop")
        time.sleep(1)
        dbg(adb, serial, "voice quiet off")
    finally:
        time.sleep(2)
        logproc.terminate()
        logf.close()
        adb_shell(adb, serial, ["settings", "put", "system", "screen_off_timeout", "30000"], timeout=10)
    print("log saved:", LOGFILE)


if __name__ == "__main__":
    main()
