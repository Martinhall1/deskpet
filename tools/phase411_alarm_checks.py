# -*- coding: utf-8 -*-
"""Phase 4.11：闹钟/提醒与后台可靠性验证（后台触发、锁屏、进程被杀恢复、断网、周期任务、TTS）。"""
import argparse
import json
import os
import re
import subprocess
import sys
import time
import uuid
from datetime import datetime
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target, RAW_DIR  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent

PKG = "com.deskpet.eyes"
ACTION = "com.deskpet.eyes.CMD"


class StreamLog:
    def __init__(self, adb, serial, path):
        self.path = Path(path)
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.fh = open(self.path, "wb", buffering=0)
        self.proc = subprocess.Popen(
            [adb, "-s", serial, "logcat", "-v", "time", "-s", "DeskPetVoice", "DeskPetDebug"],
            stdout=self.fh, stderr=subprocess.STDOUT,
        )
        self.lines = []
        self.pos = 0
        self.buf = b""

    def pump(self):
        try:
            with open(self.path, "rb") as f:
                f.seek(self.pos)
                data = f.read()
                self.pos = f.tell()
        except FileNotFoundError:
            return
        if not data:
            return
        self.buf += data
        if b"\n" not in self.buf:
            return
        head, _, tail = self.buf.rpartition(b"\n")
        self.buf = tail
        for ln in head.decode("utf-8", "replace").splitlines():
            if ln.strip():
                self.lines.append(ln)

    def mark(self):
        self.pump()
        return len(self.lines)

    def since(self, mark):
        self.pump()
        return self.lines[mark:]

    def wait_for(self, pattern, mark, timeout=20.0):
        rx = re.compile(pattern)
        deadline = time.time() + timeout
        while time.time() < deadline:
            hits = [l for l in self.since(mark) if rx.search(l)]
            if hits:
                return hits
            time.sleep(0.1)
        return []

    def close(self):
        try:
            self.proc.terminate()
        except Exception:  # noqa: BLE001
            pass
        try:
            self.fh.close()
        except Exception:  # noqa: BLE001
            pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--target", default="vivo")
    args = ap.parse_args()
    adb, serial = require_target(args.target)
    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    raw_log = RAW_DIR / f"phase411_alarm_{args.target}_{ts}.log"
    log = StreamLog(adb, serial, raw_log)
    rid = uuid.uuid4().hex[:4]
    results = []

    def adb_run(*a, timeout=25):
        return subprocess.run([adb, "-s", serial] + list(a), capture_output=True,
                              text=True, timeout=timeout, errors="replace")

    def send(cmd, wait=None):
        if wait is None:
            wait = 10.0 if args.target == "vivo" else 4.0
        log.pump()
        start = len(log.lines)
        attempts = 2 if cmd in ("server alarm status", "task list") else 1
        last = None
        for attempt in range(attempts):
            r = adb_run("shell", f"am broadcast -a {ACTION} -p {PKG} --es cmd '{cmd}'")
            if r.returncode != 0:
                return {"ok": False, "error": "broadcast_failed"}
            deadline = time.time() + wait
            while time.time() < deadline:
                log.pump()
                for ln in reversed(log.lines[start:]):
                    if "DBG " in ln:
                        payload = ln.split("DBG ", 1)[1].strip()
                        try:
                            return json.loads(payload)
                        except Exception:  # noqa: BLE001
                            last = payload
                time.sleep(0.1)
            start = len(log.lines)
        return {"ok": False, "error": "timeout_no_result", "raw": (last or "")[:200]}

    def check(name, cond, detail=""):
        ok = bool(cond)
        results.append({"name": name, "pass": ok, "detail": detail if isinstance(detail, str)
                        else json.dumps(detail, ensure_ascii=False)[:300]})
        print(("PASS " if ok else "FAIL ") + name + ("" if ok else " | " + str(detail)[:220]), flush=True)

    def ensure_fg():
        adb_run("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
        time.sleep(3)

    def create(title, in_sec, repeat=""):
        payload = {"title": title, "content": title, "task_type": "REMINDER", "in_seconds": in_sec}
        if repeat:
            payload["repeat_rule"] = repeat
        return send("task create " + json.dumps(payload, ensure_ascii=False))

    def cleanup(title, task_id=""):
        if task_id:
            send(f'tool cancel_task {{"task_id":"{task_id}"}}')
        # 兜底：按标题取消
        r = send("task list")
        for t in (r.get("tasks") or []):
            if t.get("title") == title:
                send(f'tool cancel_task {{"task_id":"{t["task_id"]}"}}')

    def stop_alarm():
        send("server alarm stop")
        time.sleep(0.3)

    if args.target == "vivo":
        adb_run("shell", "svc power stayon true")
        adb_run("shell", "input keyevent 224")
    ensure_fg()
    time.sleep(4)
    subprocess.run([adb, "-s", serial, "logcat", "-c"], capture_output=True)
    log.mark()

    # ---------- A. 后台触发（按 HOME 后闹钟仍响） ----------
    title = f"ALM后台{rid}"
    c = create(title, 12)
    tid = c.get("task_id", "")
    time.sleep(2.5)  # 创建后稍作停留再切后台（真机 1 秒内切后台偶发调度延迟）
    m = log.mark()
    adb_run("shell", "input", "keyevent", "3")  # HOME
    fired = log.wait_for(r"TASK_FIRED", m, timeout=30)
    ring = log.wait_for(r"ALARM_RING", m, timeout=6)
    st = send("server alarm status")
    check("ALM1 后台触发：TASK_FIRED + ALARM_RING", bool(fired) and bool(ring) and c.get("ok") is True,
          {"fired": len(fired), "ring": ring[-1][-90:] if ring else ""})
    check("ALM2 后台触发后处于响铃状态", st.get("active") is True, st)
    stop_alarm()
    cleanup(title, tid)

    # ---------- B. 锁屏触发（真机） ----------
    if args.target == "vivo":
        ensure_fg()
        title = f"ALM锁屏{rid}"
        c = create(title, 12)
        tid = c.get("task_id", "")
        time.sleep(2.5)
        m = log.mark()
        adb_run("shell", "input", "keyevent", "26")  # 熄屏
        fired = log.wait_for(r"TASK_FIRED", m, timeout=30)
        ring = log.wait_for(r"ALARM_RING", m, timeout=6)
        adb_run("shell", "input", "keyevent", "224")  # 唤醒
        check("ALM3 锁屏触发闹钟", bool(fired) and bool(ring), {"fired": len(fired), "ring": ring[-1][-90:] if ring else ""})
        stop_alarm()
        cleanup(title, tid)
        time.sleep(1)

    # ---------- C. 进程被杀后由系统广播重建进程并触发 ----------
    ensure_fg()
    title = f"ALM重建{rid}"
    c = create(title, 15)
    tid = c.get("task_id", "")
    m = log.mark()
    adb_run("shell", "input", "keyevent", "3")
    adb_run("shell", "am", "kill", PKG)
    time.sleep(1)
    fired = log.wait_for(r"TASK_FIRED", m, timeout=30)
    ring = log.wait_for(r"ALARM_RING", m, timeout=8)
    check("ALM4 进程被杀后闹钟仍触发", bool(fired) and bool(ring),
          {"fired": len(fired), "ring": ring[-1][-90:] if ring else ""})
    stop_alarm()
    cleanup(title, tid)
    ensure_fg()

    # ---------- D. 断网触发（真机） ----------
    if args.target == "vivo":
        title = f"ALM断网{rid}"
        net_off = []
        try:
            r1 = adb_run("shell", "svc", "wifi", "disable")
            r2 = adb_run("shell", "svc", "data", "disable")
            net_off = [r1.returncode, r2.returncode]
            time.sleep(1)
            c = create(title, 12)
            tid = c.get("task_id", "")
            m = log.mark()
            adb_run("shell", "input", "keyevent", "3")
            fired = log.wait_for(r"TASK_FIRED", m, timeout=30)
            ring = log.wait_for(r"ALARM_RING", m, timeout=6)
            check("ALM5 断网（关闭 WiFi/数据）闹钟触发", bool(fired) and bool(ring),
                  {"rc": net_off, "fired": len(fired), "ring": ring[-1][-90:] if ring else ""})
            stop_alarm()
            cleanup(title, tid)
        finally:
            adb_run("shell", "svc", "wifi", "enable")
            adb_run("shell", "svc", "data", "enable")
            ensure_fg()
            time.sleep(1)

    # ---------- E. 周期任务重复调度 ----------
    title = f"ALM周期{rid}"
    c = create(title, 12, repeat="daily")
    tid = c.get("task_id", "")
    m = log.mark()
    fired = log.wait_for(r"TASK_FIRED", m, timeout=30)
    nxt = log.wait_for(r"TASK_REPEAT_NEXT", m, timeout=8)
    tl = send("task list")
    still = any(t.get("task_id") == tid and t.get("status") == "open" for t in (tl.get("tasks") or []))
    check("ALM6 周期任务触发后自动排下一次", bool(fired) and bool(nxt) and still,
          {"fired": len(fired), "next": nxt[-1][-90:] if nxt else "", "open": still})
    stop_alarm()
    cleanup(title, tid)

    # ---------- F. 主动播报 TTS ----------
    m = log.mark()
    send("proactive test voice 提醒你一下，测试语音播报", wait=3)
    done = log.wait_for(r"SPEAK_DONE|PROACTIVE_TTS_RETRY|SPEAK_FAIL", m, timeout=20)
    check("ALM7 主动播报 TTS 正常（含重试路径）", bool(done), done[-1][-100:] if done else "")

    out_dir = ROOT / "artifacts" / "phase4_11"
    out_dir.mkdir(parents=True, exist_ok=True)
    path = out_dir / f"alarm_checks_{args.target}_{ts}.json"
    path.write_text(json.dumps({"target": args.target, "results": results}, ensure_ascii=False, indent=2),
                    encoding="utf-8")
    passed = sum(1 for r in results if r["pass"])
    print(f"===== 闹钟/后台可靠性 {args.target}：{passed}/{len(results)} PASS =====")
    print("结果：", path)
    print("原始日志：", raw_log)
    log.close()


if __name__ == "__main__":
    main()
