# -*- coding: utf-8 -*-
"""Phase 9.6 B：安静模式状态恢复测试（真机 vivo，零云端费用，除触摸恢复一条短会话）。

覆盖：进入安静 / 会话结束不解除 / 进程重建 / 前后台切换 / 称呼词恢复 /
触摸恢复 / 自动到期 / DevClock 注入验证次日恢复 / 隐私模式优先级 / 闹钟响铃与结束。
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
from p920_accept import adb_shell, check, dbg_fire_and_forget, dbg_wait_result  # noqa: E402

PKG = p5.PKG
RESULTS = p920_accept.RESULTS


def ensure_fg(adb, serial):
    """OriginOS 会杀后台进程：仅在应用不在前台时 am start 拉回，保证广播可达。"""
    r = adb_shell(adb, serial, ["dumpsys", "activity", "activities"], timeout=15)
    if "topResumedActivity=ActivityRecord{" not in (r.stdout or "") or "com.deskpet.eyes/.MainActivity" not in ((r.stdout or "").split("topResumedActivity=ActivityRecord{")[-1][:200]):
        adb_shell(adb, serial, ["am", "start", "-n", "com.deskpet.eyes/.MainActivity"], timeout=10)
        time.sleep(1.5)


def dbg(adb, serial, cmd, wait=20.0):
    ensure_fg(adb, serial)
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def keep_awake(adb, serial, on=True):
    """测试期间延长自动息屏时间（结束前恢复原值），避免息屏冻结广播。"""
    ms = "1800000" if on else "30000"
    adb_shell(adb, serial, ["settings", "put", "system", "screen_off_timeout", ms], timeout=10)


def quiet_state(adb, serial):
    r = dbg(adb, serial, "voice quiet state")
    return r


def session(adb, serial):
    r = dbg(adb, serial, "voice state")
    if isinstance(r, dict) and isinstance(r.get("session"), dict):
        return r["session"]
    return r if isinstance(r, dict) else {}


def wait_for(adb, serial, pred, desc, timeout=25.0):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        s = session(adb, serial)
        last = s
        if pred(s):
            return True, s
        time.sleep(0.6)
    print("TIMEOUT waiting: " + desc + " last=" + json.dumps(last, ensure_ascii=False)[:300])
    return False, last


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    keep_awake(adb, serial, True)
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"])
    time.sleep(1)

    # 0. 前置：确保退出遗留安静状态、时钟归零
    dbg(adb, serial, "voice quiet off")
    dbg(adb, serial, "clock reset")
    dbg(adb, serial, "wake privacy off")

    # 1. 进入安静（debug 强制）
    r = dbg(adb, serial, "voice quiet on")
    check("B1 enter quiet", r.get("active") is True and r.get("computed_active") is True, json.dumps(r, ensure_ascii=False)[:200])
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is True and x.get("quiet_listening") is True,
                     "quiet listening")
    check("B1 quiet listening state", ok and s.get("desktop_listening") is False and s.get("wake_listening") is True,
          json.dumps({k: s.get(k) for k in ("state", "quiet_mode", "quiet_listening", "desktop_listening", "wake_listening")}))

    # 2. 会话结束不解除安静（mock 会话进行中进入安静 → 会话被 quiet_mode 停止，安静保持）
    started = False
    for attempt in range(3):
        dbg(adb, serial, "voice mock")
        ok, s = wait_for(adb, serial, lambda x: x.get("state") not in ("IDLE", "LOCAL_LISTENING"), "mock session start", timeout=15)
        if ok:
            started = True
            break
        dbg(adb, serial, "voice stop")
        time.sleep(1.5)
    check("B2 mock session started", started, s.get("state"))
    r = dbg(adb, serial, "voice quiet on")
    time.sleep(2.5)
    q = quiet_state(adb, serial)
    s = session(adb, serial)
    check("B2 session ended by quiet_mode, quiet kept",
          q.get("computed_active") is True and s.get("state") in ("LOCAL_LISTENING", "IDLE") and not s.get("playing"),
          f"quiet={q.get('computed_active')} state={s.get('state')} playing={s.get('playing')}")
    dbl = dbg(adb, serial, "db list")
    recent = dbl.get("sessions") or []
    reason_hit = any(x.get("end_reason") == "quiet_mode" for x in recent[:5])
    check("B2 end_reason=quiet_mode", reason_hit, json.dumps([x.get("end_reason") for x in recent[:5]]))

    # 3. 进程重建（force-stop + 冷启动）后安静仍有效
    adb_shell(adb, serial, ["am", "force-stop", PKG], timeout=15)
    time.sleep(2)
    adb_shell(adb, serial, ["monkey", "-p", PKG, "1"], timeout=20)
    time.sleep(6)
    q = quiet_state(adb, serial)
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is True and x.get("quiet_listening") is True,
                     "quiet listening after process rebuild", timeout=20)
    check("B3 quiet survives process rebuild", q.get("computed_active") is True and ok,
          json.dumps({k: s.get(k) for k in ("state", "quiet_mode", "quiet_listening")}))

    # 4. 前后台切换后安静仍有效
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_HOME"], timeout=10)
    time.sleep(2)
    adb_shell(adb, serial, ["monkey", "-p", PKG, "1"], timeout=20)
    time.sleep(4)
    q = quiet_state(adb, serial)
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is True and x.get("quiet_listening") is True,
                     "quiet listening after fg/bg", timeout=15)
    check("B4 quiet survives fg/bg switch", q.get("computed_active") is True and ok,
          json.dumps({k: s.get(k) for k in ("state", "quiet_mode", "quiet_listening")}))

    # 5. 称呼词恢复（debug KWS 命中走真实 handleQuietWake→handleWake，mock 供应商零费用）
    r = dbg(adb, serial, "voice kws wake mock")
    time.sleep(2)
    q = quiet_state(adb, serial)
    ok, s = wait_for(adb, serial, lambda x: x.get("state") not in ("IDLE", "LOCAL_LISTENING"), "wake session after name")
    check("B5 name wake exits quiet + session starts", q.get("computed_active") is False and ok,
          f"quiet={q.get('computed_active')} state={s.get('state')}")
    dbg(adb, serial, "voice stop")
    time.sleep(1.5)

    # 6. 触摸恢复（先 voice start 验证 start() 触摸恢复逻辑；再真实 tap 左侧空白区 → onTapEmpty → toggleVoice）
    dbg(adb, serial, "voice quiet on")
    time.sleep(1.5)
    dbg(adb, serial, "voice start")
    time.sleep(2.5)
    q = quiet_state(adb, serial)
    check("B6 voice start exits quiet (touch path logic)", q.get("computed_active") is False,
          json.dumps({k: q.get(k) for k in ("active", "computed_active")}))
    dbg(adb, serial, "voice stop")
    time.sleep(1.5)
    dbg(adb, serial, "voice quiet on")
    time.sleep(1.5)
    size = adb_shell(adb, serial, ["wm", "size"]).stdout.strip()
    w, h = 1080, 2400
    try:
        wh = size.split(":")[-1].strip().split("x")
        w, h = int(wh[0]), int(wh[1])
    except Exception:
        pass
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"], timeout=10)
    time.sleep(0.5)
    # 第一下可能只是从睡眠唤醒（PowerModeManager：碰一下先醒 pet），稍等后再点一下才触发 toggleVoice
    # 顶部中点为可靠空白区：左右中部可能落在眼睛触摸热区（hitTest 命中只会眨眼不启动会话）
    adb_shell(adb, serial, ["input", "tap", str(int(w * 0.5)), str(int(h * 0.12))], timeout=10)
    time.sleep(1.5)
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"], timeout=10)
    time.sleep(0.3)
    adb_shell(adb, serial, ["input", "tap", str(int(w * 0.5)), str(int(h * 0.12))], timeout=10)
    time.sleep(3)
    q = quiet_state(adb, serial)
    s = session(adb, serial)
    check("B6b real screen tap exits quiet", q.get("computed_active") is False,
          f"quiet={q.get('computed_active')} state={s.get('state')}")
    dbg(adb, serial, "voice stop")
    time.sleep(1.5)

    # 7. 自动到期恢复（testuntil = now+12s）
    now_ms = int(time.time() * 1000)
    dbg(adb, serial, "voice quiet on")
    time.sleep(1)
    dbg(adb, serial, f"voice quiet testuntil {now_ms + 12000}")
    time.sleep(15)
    q = quiet_state(adb, serial)
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is False and x.get("desktop_listening") is True,
                     "normal standby after auto expiry", timeout=15)
    check("B7 auto expiry restores normal standby", q.get("computed_active") is False and ok,
          json.dumps({k: s.get(k) for k in ("state", "quiet_mode", "desktop_listening", "wake_listening")}))

    # 8. 次日恢复（DevClock 注入 +1 天，不改系统时间）
    dbg(adb, serial, "voice quiet on")
    time.sleep(1)
    dbg(adb, serial, "clock day 1")
    time.sleep(0.5)
    q = quiet_state(adb, serial)  # isActive 内部到期自动退出
    check("B8 next-day auto resume via injected clock", q.get("computed_active") is False and q.get("active") is False,
          json.dumps({k: q.get(k) for k in ("active", "computed_active", "resume_at", "resume_by", "now")}))
    dbg(adb, serial, "clock reset")
    time.sleep(1)

    # 9. 隐私模式优先级高于安静模式
    dbg(adb, serial, "voice quiet on")
    time.sleep(1.5)
    dbg(adb, serial, "wake privacy on")
    time.sleep(2)
    s = session(adb, serial)
    q = quiet_state(adb, serial)
    check("B9 privacy overrides quiet (mic off)", s.get("state") == "PRIVACY" and q.get("active") is True,
          f"state={s.get('state')} quiet_raw={q.get('active')}")
    dbg(adb, serial, "wake privacy off")
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is True and x.get("quiet_listening") is True,
                     "back to quiet listening after privacy off", timeout=15)
    check("B9b after privacy off, quiet resumes", ok, s.get("state"))
    # 安静到期不应解除隐私的反向验证：重新开隐私 + 等安静到期
    dbg(adb, serial, "wake privacy on")
    now_ms = int(time.time() * 1000)
    dbg(adb, serial, f"voice quiet testuntil {now_ms + 8000}")
    time.sleep(11)
    s = session(adb, serial)
    check("B9c quiet expiry never lifts privacy", s.get("state") == "PRIVACY", s.get("state"))
    dbg(adb, serial, "wake privacy off")
    time.sleep(1.5)
    dbg(adb, serial, "voice quiet off")
    time.sleep(1)

    # 10. 闹钟：安静模式下正常响铃、停止后仍保持安静
    dbg(adb, serial, "voice quiet on")
    time.sleep(1.5)
    dbg(adb, serial, "server alarm ring 测试闹钟")
    time.sleep(2.5)
    s = session(adb, serial)
    a = dbg(adb, serial, "server alarm status")
    q = quiet_state(adb, serial)
    ringing = a.get("active") is True
    check("B10 alarm rings during quiet", ringing, json.dumps(a, ensure_ascii=False)[:200])
    check("B10b quiet kept while ringing", q.get("computed_active") is True, json.dumps({k: q.get(k) for k in ('active', 'computed_active')}))
    dbg(adb, serial, "server alarm stop")
    time.sleep(2.5)
    q = quiet_state(adb, serial)
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is True and x.get("quiet_listening") is True,
                     "quiet listening after alarm stop", timeout=15)
    check("B10c after alarm stop, still quiet (no normal listening)", q.get("computed_active") is True and ok,
          json.dumps({k: s.get(k) for k in ("state", "quiet_mode", "quiet_listening", "desktop_listening")}))

    # 收尾：恢复正常日常待机
    dbg(adb, serial, "voice quiet off")
    dbg(adb, serial, "clock reset")
    keep_awake(adb, serial, False)
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is False and x.get("desktop_listening") is True,
                     "final normal standby", timeout=15)
    check("B99 final normal standby restored", ok, s.get("state"))

    fails = sum(1 for r in RESULTS if not r["pass"])
    out = os.path.join(TOOLS, "output", "p96")
    os.makedirs(out, exist_ok=True)
    path = os.path.join(out, "p961_state.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump({"total": len(RESULTS), "fails": fails, "results": RESULTS}, f, ensure_ascii=False, indent=1)
    print(f"SUMMARY {len(RESULTS) - fails}/{len(RESULTS)} PASS, fails={fails}, saved={path}")
    return 1 if fails else 0


if __name__ == "__main__":
    raise SystemExit(main())
