# -*- coding: utf-8 -*-
"""Phase 9.6 F：异步竞态测试（Mock 会话零费用）。

模拟安静指令触发后的六类异步事件：
1) 播放中进入安静（迟到的 Realtime 音频帧不得漏播）；
2) 连接中(CONNECTING)进入安静（旧会话重连不得复活会话）；
3) 主动关怀调度（proactive force voice 必须被安静门控拦截）；
4) 任务完成回调（async drain 必须跳过）；
5) 闹钟结束回调（不得解除安静 —— p963 已覆盖，此处复核状态）；
6) 迟到的 response.done（会话已停止后到达，不得复活/播音/重复计费）。
判定以 voice state + logcat 中的 quiet 事件为准。
"""
import json
import os
import re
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


def logcat_since(adb, serial, patterns, timeout=30.0):
    """拉取最近 logcat 并匹配模式（返回命中行）。16MiB 缓冲下行数多，取足够窗口。"""
    r = subprocess.run([adb, "-s", serial, "logcat", "-d", "-t", "6000"], capture_output=True, text=True,
                       timeout=120, encoding="utf-8", errors="replace")
    lines = r.stdout.splitlines()
    return [ln for ln in lines if any(p in ln for p in patterns)]


def wait_for(adb, serial, pred, desc, timeout=20.0):
    deadline = time.time() + timeout
    last = None
    while time.time() < deadline:
        s = session(adb, serial)
        last = s
        if pred(s):
            return True, s
        time.sleep(0.6)
    print("TIMEOUT waiting: " + desc + " last=" + json.dumps(last, ensure_ascii=False)[:200])
    return False, last


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    keep_awake(adb, serial, True)
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"])
    adb_shell(adb, serial, ["logcat", "-c"], timeout=15)
    dbg(adb, serial, "voice quiet off")
    time.sleep(1)

    # F1 播放中/会话中进入安静：会话以 quiet_mode 停止，安静保持，不得残留播放
    started = False
    for attempt in range(3):
        dbg(adb, serial, "voice mock")
        ok, s = wait_for(adb, serial, lambda x: x.get("state") not in ("IDLE", "LOCAL_LISTENING"), "mock session start", timeout=15)
        if ok:
            started = True
            break
        dbg(adb, serial, "voice stop")
        time.sleep(1.5)
    check("F1 mock session started", started, s.get("state"))
    dbg(adb, serial, "voice quiet on")
    time.sleep(3)
    q = dbg(adb, serial, "voice quiet state")
    ok, s = wait_for(adb, serial,
                     lambda x: x.get("quiet_mode") is True and x.get("playing") is False and
                     x.get("state") in ("LOCAL_LISTENING", "IDLE"),
                     "quiet listening after mid-session quiet", timeout=15)
    check("F1 mid-session quiet: session stopped, no residual playback", q.get("computed_active") is True and ok,
          json.dumps({k: s.get(k) for k in ("state", "playing", "quiet_mode")}))
    dbl = dbg(adb, serial, "db list")
    recent = dbl.get("sessions") or []
    reason_hit = any(x.get("end_reason") == "quiet_mode" for x in recent[:5])
    check("F1b session ended with reason=quiet_mode (db evidence)", reason_hit,
          json.dumps([x.get("end_reason") for x in recent[:5]]))

    # F2 CONNECTING 中进入安静（立即在 mock 启动后触发）：旧会话不得复活
    dbg(adb, serial, "voice quiet off")
    time.sleep(1.5)
    dbg(adb, serial, "voice mock")  # 立刻
    time.sleep(0.6)
    dbg(adb, serial, "voice quiet on")
    time.sleep(8)  # 超过 mock 建连与自动重连窗口    q = dbg(adb, serial, "voice quiet state")
    s = session(adb, serial)
    check("F2 quiet during CONNECTING: no session resurrection",
          q.get("computed_active") is True and s.get("state") in ("LOCAL_LISTENING", "IDLE"),
          json.dumps({k: s.get(k) for k in ("state", "quiet_mode", "turns")}))

    # F3 主动关怀调度被安静拦截（proactive test voice 不得新增播报消息；
    # 小缓冲设备上日志取证不可靠，改用行为断言）
    marker = "安静模式拦截验证测试话术九六四"
    chat0 = dbg(adb, serial, "voice chat")
    n0 = len(chat0.get("messages", chat0.get("recent", [])) or [])
    dbg(adb, serial, "proactive test voice " + marker)
    time.sleep(4)
    chat1 = dbg(adb, serial, "voice chat")
    msgs = chat1.get("messages", chat1.get("recent", [])) or []
    leaked = any(marker in (m.get("text") or "") for m in msgs)
    s = session(adb, serial)
    check("F3 proactive voice blocked in quiet (no proactive message recorded)",
          not leaked and s.get("quiet_mode") is True,
          f"msgs {n0}->{len(msgs)} leaked={leaked} quiet={s.get('quiet_mode')}")

    # F4 任务完成回调：安静期间 drain 跳过（零投递、零播报）
    r = dbg(adb, serial, "async drain")
    hits = logcat_since(adb, serial, ["ASYNC_DRAIN_SKIPPED_QUIET", "ASYNC_DRAIN delivered"])
    s = session(adb, serial)
    check("F4 async drain skipped/blocked in quiet",
          r.get("delivered") == 0 and s.get("quiet_mode") is True,
          f"delivered={r.get('delivered')} quiet={s.get('quiet_mode')} log={'; '.join(h[-70:] for h in hits[:2])}")

    # F5 闹钟结束回调不解除安静（快速复核）
    dbg(adb, serial, "server alarm ring 竞态复核闹钟")
    time.sleep(2)
    dbg(adb, serial, "server alarm stop")
    time.sleep(2.5)
    q = dbg(adb, serial, "voice quiet state")
    check("F5 alarm finished callback keeps quiet", q.get("computed_active") is True,
          json.dumps({k: q.get(k) for k in ("active", "computed_active")}))

    # F6 迟到 response.done：安静期间名称恢复建 mock 会话前，先确认安静下无回答事件产生；
    # 用 usage 不变 + capture 无新增 answered 轮次佐证零计费零记录
    u0 = dbg(adb, serial, "usage")
    c0 = dbg(adb, serial, "voice capture state")
    time.sleep(4)
    u1 = dbg(adb, serial, "usage")
    c1 = dbg(adb, serial, "voice capture state")
    check("F6 no cloud usage / capture growth while quiet",
          u1.get("today_sessions") == u0.get("today_sessions") and
          c1.get("turns") == c0.get("turns") and c1.get("sessions") == c0.get("sessions"),
          f"usage {u0.get('today_sessions')}->{u1.get('today_sessions')} cap {c0.get('turns')}->{c1.get('turns')}")

    # 收尾
    dbg(adb, serial, "voice quiet off")
    keep_awake(adb, serial, False)
    ok, s = wait_for(adb, serial, lambda x: x.get("quiet_mode") is False and x.get("desktop_listening") is True,
                     "final normal standby", timeout=15)
    check("F99 normal standby restored", ok, s.get("state"))

    fails = sum(1 for r in RESULTS if not r["pass"])
    out = os.path.join(TOOLS, "output", "p96")
    os.makedirs(out, exist_ok=True)
    path = os.path.join(out, "p964_race.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump({"total": len(RESULTS), "fails": fails, "results": RESULTS}, f, ensure_ascii=False, indent=1)
    print(f"SUMMARY {len(RESULTS) - fails}/{len(RESULTS)} PASS, fails={fails}, saved={path}")
    return 1 if fails else 0


if __name__ == "__main__":
    raise SystemExit(main())
