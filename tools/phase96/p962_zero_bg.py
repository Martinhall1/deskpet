# -*- coding: utf-8 -*-
"""Phase 9.6 D：背景声音/零记录测试。

1) 安静模式下，影视/新闻对白素材经离线 KWS 检测（voice kws detect）零误唤醒；
2) 安静窗口 75s 内对照真实状态：新增云端会话=0、采集轮次=0、聊天消息=0、记忆=0、声纹样本=0。
物理音箱播放部分（S12A）若不在线则标记 NOT TESTED，由 p965_physical.py 执行。
"""
import json
import os
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.abspath(os.path.join(HERE, ".."))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import p920_accept  # noqa: E402
from p920_accept import adb_shell, check, dbg_fire_and_forget, dbg_wait_result  # noqa: E402

PKG = p5.PKG
RESULTS = p920_accept.RESULTS
CLIPS_DIR = os.path.join(TOOLS, "output", "p942", "clips")
DEV_DIR = "/sdcard/Android/data/com.deskpet.eyes/files/p96"
CLIPS = [
    "_新闻联播_20250322_19_00_000.wav",
    "_新闻联播_20250322_19_00_004.wav",
    "_新闻联播_20250322_19_00_008.wav",
    "_新闻联播_20250322_19_00_011.wav",
]


def ensure_fg(adb, serial):
    """OriginOS 会杀后台进程：仅在应用不在前台时 am start 拉回，保证广播可达。"""
    r = adb_shell(adb, serial, ["dumpsys", "activity", "activities"], timeout=15)
    if "topResumedActivity=ActivityRecord{" not in (r.stdout or "") or "com.deskpet.eyes/.MainActivity" not in ((r.stdout or "").split("topResumedActivity=ActivityRecord{")[-1][:200]):
        adb_shell(adb, serial, ["am", "start", "-n", "com.deskpet.eyes/.MainActivity"], timeout=10)
        time.sleep(1.5)


def keep_awake(adb, serial, on=True):
    ms = "1800000" if on else "30000"
    adb_shell(adb, serial, ["settings", "put", "system", "screen_off_timeout", ms], timeout=10)


def dbg(adb, serial, cmd, wait=25.0):
    ensure_fg(adb, serial)
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def baseline(adb, serial):
    usage = dbg(adb, serial, "usage")
    cap = dbg(adb, serial, "voice capture state")
    mem = dbg(adb, serial, "mem list")
    speaker = dbg(adb, serial, "speaker state")
    db = dbg(adb, serial, "db list")
    return {
        "today_sessions": usage.get("today_sessions", -1),
        "cap_sessions": cap.get("sessions", -1),
        "cap_turns": cap.get("turns", -1),
        "mem_len": len(mem.get("memories", [])),
        "speaker": speaker,
        "db_top": (db.get("sessions") or [{}])[0].get("id", -1),
    }


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    keep_awake(adb, serial, True)
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"])
    dbg(adb, serial, "voice quiet off")
    time.sleep(1)

    # 素材推送到设备（ASCII 目标名，规避 adb push 非 ASCII 问题）
    adb_shell(adb, serial, ["mkdir", "-p", DEV_DIR], timeout=15)
    pushed = []
    for i, name in enumerate(CLIPS):
        src = os.path.join(CLIPS_DIR, name)
        if not os.path.exists(src):
            print("SKIP missing clip " + name)
            continue
        dst = f"{DEV_DIR}/bg_{i}.wav"
        r = subprocess_run(adb, serial, src, dst)
        if r == 0:
            pushed.append((f"bg_{i}.wav", name))
    check("D0 clips pushed", len(pushed) >= 3, str(pushed))

    # 1) 安静模式 + 离线 KWS 检测：环境对白零误唤醒
    dbg(adb, serial, "voice quiet on")
    time.sleep(1.5)
    total_hits = 0
    for dev_name, orig in pushed:
        r = dbg(adb, serial, f"wake kws {dev_name}", wait=90)
        hit_kw = r.get("keyword") or ""
        if hit_kw:
            total_hits += 1
        print(f"  wake kws {orig}: hit={hit_kw!r} ok={r.get('ok')}")
    check("D1 TV/news dialogue false-wake = 0 (offline KWS)", total_hits == 0, f"total_hits={total_hits}")

    # 2) 安静窗口 75s：真实环境声（含房间环境）下零新增记录
    base = baseline(adb, serial)
    print("baseline: " + json.dumps({k: v for k, v in base.items() if k != "speaker"}, ensure_ascii=False))
    time.sleep(75)
    after = baseline(adb, serial)
    print("after   : " + json.dumps({k: v for k, v in after.items() if k != "speaker"}, ensure_ascii=False))
    check("D2 zero new cloud sessions", after["today_sessions"] == base["today_sessions"],
          f"{base['today_sessions']} -> {after['today_sessions']}")
    check("D2b zero new capture sessions/turns",
          after["cap_sessions"] == base["cap_sessions"] and after["cap_turns"] == base["cap_turns"],
          f"sessions {base['cap_sessions']}->{after['cap_sessions']} turns {base['cap_turns']}->{after['cap_turns']}")
    check("D2c zero new memories", after["mem_len"] == base["mem_len"],
          f"{base['mem_len']} -> {after['mem_len']}")
    check("D2d voiceprint stats unchanged",
          json.dumps(base["speaker"], ensure_ascii=False, sort_keys=True) == json.dumps(after["speaker"], ensure_ascii=False, sort_keys=True),
          "speaker stats json differs")
    check("D2e no new chat session in db list", after["db_top"] == base["db_top"],
          f"{base['db_top']} -> {after['db_top']}")

    # 收尾
    dbg(adb, serial, "voice quiet off")
    adb_shell(adb, serial, ["rm", "-rf", DEV_DIR], timeout=15)
    keep_awake(adb, serial, False)
    fails = sum(1 for r in RESULTS if not r["pass"])
    out = os.path.join(TOOLS, "output", "p96")
    os.makedirs(out, exist_ok=True)
    path = os.path.join(out, "p962_zero_bg.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump({"total": len(RESULTS), "fails": fails, "results": RESULTS,
                   "note": "物理音箱播放对照需 S12A 在线（p965_physical.py）；本条为离线 KWS + 真实环境窗口对照"},
                  f, ensure_ascii=False, indent=1)
    print(f"SUMMARY {len(RESULTS) - fails}/{len(RESULTS)} PASS, fails={fails}, saved={path}")
    return 1 if fails else 0


def subprocess_run(adb, serial, src, dst):
    import subprocess
    r = subprocess.run([adb, "-s", serial, "push", src, dst], capture_output=True, timeout=120)
    return r.returncode


if __name__ == "__main__":
    raise SystemExit(main())
