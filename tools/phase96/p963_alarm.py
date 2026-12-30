# -*- coding: utf-8 -*-
"""Phase 9.6 E：真实闹钟隔离测试（短测试闹钟，安静模式下）。

验证：安静模式下闹钟正常响铃 → 可停止/贪睡 → 停止后不恢复普通聊天 → 仍保持安静；
原有用户闹钟与提醒不改动（只使用 alarm ring/stop/snooze 调试接口触发隔离响铃）。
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

RESULTS = p920_accept.RESULTS


def ensure_fg(adb, serial):
    """OriginOS 会杀后台进程：仅在应用不在前台时 am start 拉回，保证广播可达。"""
    r = adb_shell(adb, serial, ["dumpsys", "activity", "activities"], timeout=15)
    if "topResumedActivity=ActivityRecord{" not in (r.stdout or "") or "com.deskpet.eyes/.MainActivity" not in ((r.stdout or "").split("topResumedActivity=ActivityRecord{")[-1][:200]):
        adb_shell(adb, serial, ["am", "start", "-n", "com.deskpet.eyes/.MainActivity"], timeout=10)
        time.sleep(1.5)


def keep_awake(adb, serial, on=True):
    ms = "1800000" if on else "30000"
    adb_shell(adb, serial, ["settings", "put", "system", "screen_off_timeout", ms], timeout=10)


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


def quiet_state(adb, serial):
    return dbg(adb, serial, "voice quiet state")


def wait_for(adb, serial, pred, desc, timeout=20.0):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        s = session(adb, serial)
        last = s
        if pred(s):
            return True, s
        time.sleep(0.6)
    print("TIMEOUT waiting: " + desc)
    return False, last


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    initial_cfg = dbg(adb, serial, "voice cfg")
    expect_desktop = initial_cfg.get("desktop_mode") is True
    keep_awake(adb, serial, True)
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"])
    dbg(adb, serial, "voice quiet off")
    time.sleep(1)

    # 进入安静
    dbg(adb, serial, "voice quiet on")
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is True and x.get("quiet_listening") is True, "quiet listening")
    check("E0 quiet entered", ok, s.get("state"))

    # 响铃
    dbg(adb, serial, "server alarm ring 测试闹钟九六三")
    time.sleep(3)
    a = dbg(adb, serial, "server alarm status")
    s = session(adb, serial)
    ringing = a.get("active") is True
    check("E1 alarm rings in quiet mode", ringing, json.dumps(a, ensure_ascii=False)[:200])
    check("E1b voice session suppressed during ring (no self Q&A)",
          s.get("state") in ("IDLE", "LOCAL_LISTENING", "PRIVACY") and s.get("playing") is False,
          json.dumps({k: s.get(k) for k in ("state", "playing", "alarm_ringing")}))

    # 贪睡（1 分钟隔离测试闹钟；随后列出并取消贪睡计划，避免遗留真实闹钟）
    dbg(adb, serial, "server alarm snooze 1")
    time.sleep(2)
    a = dbg(adb, serial, "server alarm status")
    check("E2 snooze works in quiet", a.get("active") is False,
          json.dumps(a, ensure_ascii=False)[:160])
    tasks = dbg(adb, serial, "task list")
    snoozed = None
    for t in tasks.get("tasks", []):
        if "测试闹钟九六三" in (t.get("title") or ""):
            snoozed = t
            break
    if snoozed and snoozed.get("task_id"):
        dbg(adb, serial, "task cancel " + json.dumps({"task_id": snoozed["task_id"]}))
        time.sleep(1)
        print("  snoozed test task cancelled: " + str(snoozed["task_id"]))
    else:
        print("  WARN: snoozed test task not found: " + json.dumps(tasks, ensure_ascii=False)[:200])

    # 再次响铃 → 停止 → 仍保持安静
    dbg(adb, serial, "server alarm ring 测试闹钟九六三")
    time.sleep(2.5)
    dbg(adb, serial, "server alarm stop")
    time.sleep(2.5)
    q = quiet_state(adb, serial)
    ok, s = wait_for(adb, serial,
                     lambda x: x.get("quiet_mode") is True and x.get("quiet_listening") is True and x.get("desktop_listening") is False,
                     "quiet listening after alarm stop", timeout=15)
    check("E3 after alarm stop: still quiet, no normal chat listening",
          q.get("computed_active") is True and ok,
          json.dumps({k: s.get(k) for k in ("state", "quiet_mode", "quiet_listening", "desktop_listening")}))
    a = dbg(adb, serial, "server alarm status")
    check("E3b alarm fully stopped", a.get("active") is False,
          json.dumps(a, ensure_ascii=False)[:160])

    # 收尾恢复
    dbg(adb, serial, "voice quiet off")
    keep_awake(adb, serial, False)
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is False and (
        x.get("desktop_listening") is True if expect_desktop else
        x.get("wake_listening") is True and x.get("desktop_listening") is False
    ), "final normal standby", timeout=15)
    check("E99 normal standby restored", ok,
          json.dumps({"state": s.get("state"), "expected_desktop": expect_desktop,
                      "wake_listening": s.get("wake_listening"), "desktop_listening": s.get("desktop_listening")}))

    fails = sum(1 for r in RESULTS if not r["pass"])
    out = os.path.join(TOOLS, "output", "p96")
    os.makedirs(out, exist_ok=True)
    path = os.path.join(out, "p963_alarm.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump({"total": len(RESULTS), "fails": fails, "results": RESULTS}, f, ensure_ascii=False, indent=1)
    print(f"SUMMARY {len(RESULTS) - fails}/{len(RESULTS)} PASS, fails={fails}, saved={path}")
    return 1 if fails else 0


if __name__ == "__main__":
    raise SystemExit(main())
