"""Phase 4.11 完整自动化回归（WSA / vivo 通用；零付费：不触发真实联网查询/记忆整理/语义重排）。

与旧脚本相比：
- 全程使用「持续 logcat 流」采集（一个 adb logcat 子进程写文件），调试命令结果从流里解析，
  避免 vivo 上每条命令都 logcat -d 导致 5~8 秒等待；日志统一留存 tools/output/raw/。
- 覆盖 Phase 4.7~4.10 原有 26 项 + Phase 4.11 新增：自然打断/停一下指令/稳定模式回退/条件误触发过滤/
  提议确认与作废/记忆审计/延迟统计等。

用法：
  python tools/phase411_regression.py --target wsa
  python tools/phase411_regression.py --target vivo
结果：artifacts/phase4_11/regression_<target>_<时间>.json
"""
import argparse
import json
import re
import subprocess
import sys
import time
import uuid
from datetime import datetime
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
from common import require_target  # noqa: E402

ROOT = TOOLS_DIR.parent
PKG = "com.deskpet.eyes"
ACTION = "com.deskpet.eyes.CMD"
OUT_DIR = ROOT / "artifacts" / "phase4_11"
RAW_DIR = TOOLS_DIR / "output" / "raw"


class StreamLog:
    """持续采集 logcat 到文件，并支持增量读取（避免反复 adb logcat -d）。"""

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

    def wait_for(self, pattern, mark, timeout=8.0, flags=0):
        rx = re.compile(pattern, flags)
        deadline = time.time() + timeout
        while time.time() < deadline:
            hits = [l for l in self.since(mark) if rx.search(l)]
            if hits:
                return hits
            time.sleep(0.08)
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
    ap = argparse.ArgumentParser(description="Phase 4.11 完整回归")
    ap.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    ap.add_argument("--serial", default=None)
    args = ap.parse_args()
    adb, serial = require_target(args.target, args.serial)
    # 回归期间保持亮屏，避免真机熄屏降频导致广播/日志延迟
    if args.target == "vivo":
        subprocess.run([adb, "-s", serial, "shell", "svc power stayon true"], capture_output=True, timeout=15)
        subprocess.run([adb, "-s", serial, "shell", "input keyevent 224"], capture_output=True, timeout=15)
        subprocess.run([adb, "-s", serial, "shell", "input swipe 540 1900 540 600 200"], capture_output=True, timeout=15)
        time.sleep(1.5)
    ts = datetime.now().strftime("%Y%m%d_%H%M%S")
    raw_log = RAW_DIR / f"phase411_{args.target}_{ts}.log"
    log = StreamLog(adb, serial, raw_log)
    results = []
    run_id = uuid.uuid4().hex[:4]

    def adb_run(*a, timeout=20):
        return subprocess.run([adb, "-s", serial] + list(a), capture_output=True, text=True,
                              timeout=timeout, errors="replace")

    def send(cmd, wait=None):
        if wait is None:
            wait = 8.0 if args.target == "vivo" else 3.0
        log.pump()
        start = len(log.lines)
        last = None
        # 真机 logcat 偶发延迟：仅对只读/幂等查询命令自动重发一次，非幂等命令不重发
        retryable = re.match(
            r"^(persona$|persona prompt|persona classify |voice state|voice stats|latency$|interrupt stats|"
            r"selftest$|mem short|mem related|mem search|mem recent|mem consolidate stats|mem consolidate pending|"
            r"proactive state|proactive shouldtrigger|proactive test expression|async list|async stats|"
            r"task list|task pending|info |diag|mem semantic |interrupt mode |proactive offerclear|voice stop$)",
            cmd,
        ) is not None
        attempts = 2 if (args.target == "vivo" and retryable) else 1
        for attempt in range(attempts):
            r = subprocess.run(
                [adb, "-s", serial, "shell", f"am broadcast -a {ACTION} -p {PKG} --es cmd '{cmd}'"],
                capture_output=True, text=True, timeout=25, errors="replace",
            )
            if r.returncode != 0:
                return {"ok": False, "error": "broadcast_failed", "raw": (r.stderr or r.stdout or "")[:160]}
            deadline = time.time() + wait
            while time.time() < deadline:
                log.pump()
                fresh = log.lines[start:]
                for ln in reversed(fresh):
                    if "DBG " in ln:
                        payload = ln.split("DBG ", 1)[1].strip()
                        try:
                            return json.loads(payload)
                        except Exception:  # noqa: BLE001
                            last = payload
                time.sleep(0.08)
            if attempt + 1 < attempts:
                start = len(log.lines)
        return {"ok": False, "error": "timeout_no_result", "raw": (last or "")[:300]}

    def check(name, cond, detail=""):
        ok = bool(cond)
        results.append({"name": name, "pass": ok, "detail": detail if isinstance(detail, str)
                        else json.dumps(detail, ensure_ascii=False)[:400]})
        print(("PASS " if ok else "FAIL ") + name + ("" if ok else " | " + str(detail)[:220]), flush=True)

    # ---- 启动应用 ----
    adb_run("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(4.0)
    log.pump()

    # ============ A. 安装 / 版本 / 数据保留 ============
    dump = adb_run("shell", "dumpsys", "package", PKG).stdout or ""
    m = re.search(r"primaryCpuAbi=(\S+)", dump)
    abi = m.group(1).strip() if m else ""
    expect_abi = "x86_64" if args.target == "wsa" else "arm64-v8a"
    check("A1 分架构安装 ABI", expect_abi in abi or (args.target == "wsa" and "x86" in abi), abi)
    vc = re.search(r"versionCode=(\d+)", dump)
    vn = re.search(r"versionName=(\S+)", dump)
    check("A2 版本号 1.4 / code 5",
          vc is not None and vc.group(1) == "5" and vn is not None and vn.group(1).startswith("1.4"),
          f"{vc.group(1) if vc else '?'} / {vn.group(1) if vn else '?'}")
    selftest = send("selftest", wait=10 if args.target == "vivo" else 5)
    check("A3 升级后数据/迁移自检", selftest.get("ok") is True, selftest)

    # ============ B. 人格与情绪（P4.7） ============
    reset = send("persona reset")
    p0 = float(reset.get("pleasure", 0))
    for _ in range(4):
        send("persona event PRAISE")
    p1 = send("persona")
    check("B1 情绪事件驱动（表扬提升愉悦度）", float(p1.get("pleasure", 0)) > p0, p1)
    prompt = send("persona prompt", wait=10 if args.target == "vivo" else 4)
    check("B2 人格提示词后缀", prompt.get("chars", 0) > 20 and "当前人格状态" in str(prompt.get("suffix", "")), prompt)
    tick = send("persona tick")
    check("B3 待机情绪基线驱动表情",
          tick.get("emotion") in ["happy", "curious", "concerned", "playful", "excited", "relaxed", "neutral", "shy"],
          tick.get("emotion"))
    check("B4 熟悉度/交互成长字段", "familiarity" in tick and "interactions" in tick, tick)
    cls = send("persona classify 今天累死了加班到很晚")
    check("B5 对话事件分类（疲惫/疑惑/开心）",
          cls.get("event") == "USER_TIRED", cls.get("event"))
    cls2 = send("persona classify 哈哈太好笑了")
    check("B6 对话事件分类（玩笑）", cls2.get("event") == "LAUGH", cls2.get("event"))
    # 重启后人格连续：在 H 段重启前再抓取状态比对

    # ============ C. 智能记忆（P4.7 / P4.11） ============
    name = f"张{run_id}"
    r = send(f"mem extract 我妈妈叫{name}")
    check("C1 人物关系记忆", r.get("ok") is not False, r)
    key_topic = f"回归{run_id}项目"
    r = send(f"mem extract 我正在做{key_topic}")
    check("C2 项目记忆", r.get("ok") is not False, r)
    r = send(f"mem extract 我的充电器放在玄关抽屉{run_id}")
    check("C3 物品位置记忆", r.get("ok") is not False, r)
    send(f"mem extract 我的充电器放在书房柜子{run_id}")
    # 用本地关联检索（避免 mem list 在真机数据多时日志过长被截断）
    memlist = send(f"mem related 充电器{run_id}")
    key_items = [x for x in (memlist.get("hits") or []) if "充电器放在" in x.get("content", "") and run_id in x.get("content", "")]
    check("C4 同类记忆合并不重复", len(key_items) == 1, key_items)
    send("mem extract 我在开会")
    short = send("mem short")
    check("C5 临时状态（短期记忆）", any("开会" in x.get("content", "") for x in (short.get("items") or [])), short)
    related = send(f"mem related {key_topic}")
    check("C6 关联检索", related.get("ok") is True and (related.get("hits") is not None), related)
    stats = send("mem consolidate stats")
    check("C7 异步整理配置（默认开启/≥4条累计）",
          stats.get("enabled") is True and stats.get("need") == 4 and "pending_users" in stats, stats)
    recent = send("mem recent")
    check("C8 记忆变更审计（新增/修改/遗忘可查）",
          recent.get("ok") is True and len(recent.get("changes") or []) > 0,
          len(recent.get("changes") or []))
    # 本地语义检索（先关语义模型，保证零付费）
    send("mem semantic off")
    send('tool save_memory {"content":"备用钥匙放在客厅电视柜第二个抽屉","type":"ITEM_LOCATION"}')
    send('tool save_memory {"content":"最近在调试PCIe链路降速问题","type":"PROJECT"}')
    send('tool save_memory {"content":"准备元旦去温州旅游","type":"GOAL"}')
    q1 = send("mem search2 之前那把备用的开门钥匙放哪了？")
    check("C9 自然语言检索：钥匙位置", any("钥匙" in h.get("content", "") for h in (q1.get("hits") or [])),
          [h.get("content") for h in (q1.get("hits") or [])][:3])
    q2 = send("mem search2 我前几天一直在搞的板子问题是什么？")
    check("C10 自然语言检索：项目问题（模糊描述）",
          any(("PCIe" in h.get("content", "") or "链路" in h.get("content", "")) for h in (q2.get("hits") or [])),
          [h.get("content") for h in (q2.get("hits") or [])][:3])
    q3 = send("mem search2 我之前假期打算去哪里来着？")
    check("C11 自然语言检索：旅游计划（口语代词）",
          any("温州" in h.get("content", "") for h in (q3.get("hits") or [])),
          [h.get("content") for h in (q3.get("hits") or [])][:3])
    check("C12 本地检索耗时字段", isinstance(q1.get("elapsed_ms"), int) and q1.get("retrieval") == "local", q1.get("retrieval"))
    send("mem semantic on")

    # ============ D. 主动关怀与分类（P4.8 / P4.11） ============
    pstate = send("proactive state")
    check("D1 主动关怀状态", pstate.get("running") is True, pstate)
    ev = send("proactive eval", wait=10 if args.target == "vivo" else 6)
    check("D2 候选打分与三级决策", ev.get("level") in ("silent", "expression", "voice") and "scores" in ev, ev)
    cond = send(f"proactive condition 出门|拿快递{run_id}")
    check("D3 条件提醒创建", cond.get("ok") is True, cond)
    send("proactive offerclear")
    # 误触发过滤
    for i, (txt, expect) in enumerate([
        ("我今天不出门", False),
        ("如果我出门的话", False),
        ("昨天出门忘了带伞", False),
        ("下次我说出门时提醒我拿快递", False),
        ("我准备出门了", True),
    ]):
        r = send(f"proactive shouldtrigger 出门|{txt}")
        check(f"D4.{i + 1} 条件触发判定：{txt}", r.get("triggered") is expect, r)
    u1 = send("proactive utter 我今天不出门")
    check("D5 否定句不触发条件提醒", not any(f"拿快递{run_id}" in str(x) for x in (u1.get("conditions") or [])), u1)
    u2 = send("proactive utter 我准备出门了", wait=14 if args.target == "vivo" else 3.0)
    check("D6 肯定句触发条件提醒", any(f"拿快递{run_id}" in str(x) for x in (u2.get("conditions") or [])), u2)
    test_expr = send("proactive test expression")
    check("D7 仅表情表达", test_expr.get("level") == "expression", test_expr)
    # 提议确认流程
    send(f"proactive setoffer 30|取快递{run_id}|要不要提醒你取快递？")
    a = send("proactive utter 好啊")
    check("D8 提议确认「好啊」创建提醒", a.get("offer") == "accepted" and a.get("task_id"), a)
    if a.get("task_id"):
        send(f'tool cancel_task {{"task_id":"{a.get("task_id")}"}}')
    send(f"proactive setoffer 30|测试提醒B{run_id}|要不要提醒你？")
    b = send("proactive utter 不用了")
    check("D9 提议拒绝「不用了」", b.get("offer") == "rejected", b)
    send(f"proactive setoffer 30|测试提醒C{run_id}|要不要提醒你？")
    c = send("proactive utter 等会再说")
    check("D10 提议延后「等会再说」", c.get("offer") == "postponed", c)
    send(f"proactive setoffer 30|测试提醒D{run_id}|要不要提醒你？")
    d = send("proactive utter 今天天气真不错我打算下午去公园散散步顺便买点水果回来",
             wait=14 if args.target == "vivo" else 3.0)
    check("D11 话题切换后作废旧提议", d.get("offer") == "topic_switched", d)
    pstate2 = send("proactive state")
    check("D12 动态频率与回应统计字段", "willingness" in pstate2 and "outcomes" in pstate2, pstate2.get("willingness"))

    # ============ E. 异步任务（P4.9） ============
    a1 = send("async search 我的银行卡密码是多少", wait=5 if args.target == "vivo" else 3.5)
    check("E1 异步提交立即返回", a1.get("ok") is True and a1.get("status") == "pending" and a1.get("async") is True, a1)
    job = a1.get("task_id", "")
    time.sleep(1.5)
    a2 = send("async list")
    states = {j.get("id"): j.get("state") for j in (a2.get("jobs") or [])}
    check("E2 后台执行并记录耗时", job in states and states.get(job) in ("RUNNING", "FAILED", "DONE"), states)
    stats2 = send("async stats")
    check("E3 双段耗时统计字段", "first_feedback_ms" in stats2 and "avg_ms" in stats2, stats2)
    a3 = send("async search 我的银行卡密码是多少")
    check("E4 相同请求去重或立即完成", a3.get("ok") is True, a3)

    # ============ F. 语音链路与打断（P4.11 核心） ============
    send("interrupt mode natural")
    st = send("voice state")
    sess = st.get("session") or {}
    check("F1 自然打断模式配置（非半双工）",
          sess.get("interrupt_mode") == "natural" and sess.get("audio_profile") == "natural" and sess.get("vad_silence_ms") == 800,
          {k: sess.get(k) for k in ("interrupt_mode", "audio_profile", "vad_silence_ms", "half_duplex")})

    # F2/F3 本地打断：Mock 播放中触发，验证停播/取消/迟到帧丢弃
    mark = log.mark()
    r = send("voice mockbarge 2700 local", wait=5 if args.target == "vivo" else 3.5)
    hits_barge = log.wait_for(r"TURN_BARGE source=local", mark, timeout=10)
    time.sleep(1.2)
    istat = send("interrupt stats")
    stop_ms = istat.get("last_stop_ms", 9999)
    check("F2 本地打断触发并快速停播（≤200ms）",
          bool(hits_barge) and isinstance(stop_ms, (int, float)) and stop_ms <= 200, {"stop_ms": stop_ms, "hits": len(hits_barge)})
    check("F3 打断后取消云端回答", bool(log.wait_for(r"MOCK_RESPONSE_CANCELLED", mark, timeout=8)), "MOCK_RESPONSE_CANCELLED")
    lines_all = log.since(mark)
    check("F4 迟到音频帧被丢弃（不再播放）",
          istat.get("stale_dropped", 0) >= 1,
          {"stale_dropped": istat.get("stale_dropped")})
    check("F5 被打断回答不进入连续交流/不计数",
          any("RESPONSE_INTERRUPTED_DONE state=LISTENING" in l for l in lines_all),
          "RESPONSE_INTERRUPTED_DONE state=LISTENING")
    send("voice stop")
    time.sleep(0.6)
    st2 = send("voice state")
    check("F6 打断后停止会话回到本地监听", (st2.get("session") or {}).get("state") == "LOCAL_LISTENING",
          (st2.get("session") or {}).get("state"))

    # F7/F8 停一下指令
    mark = log.mark()
    send("voice mockstopcmd 2700 停一下", wait=5 if args.target == "vivo" else 3.5)
    hits_stop = log.wait_for(r"STOP_COMMAND ", mark, timeout=10)
    mute_hits = log.wait_for(r"STOP_COMMAND_MUTE_RESPONSE", mark, timeout=6)
    istat2 = send("interrupt stats")
    check("F7 停一下指令立即停播（≤200ms）",
          bool(hits_stop) and istat2.get("stop_command_count", 0) >= 1 and istat2.get("last_stop_ms", 9999) <= 200,
          {"stop_count": istat2.get("stop_command_count"), "stop_ms": istat2.get("last_stop_ms")})
    check("F8 停一下后取消紧随其后的回答", bool(mute_hits), "STOP_COMMAND_MUTE_RESPONSE")
    send("voice stop")
    time.sleep(0.6)

    # F9 稳定模式回退
    send("interrupt mode stable")
    mark = log.mark()
    send("voice mock", wait=5 if args.target == "vivo" else 3.0)
    echo = log.wait_for(r"ECHO mode=stable", mark, timeout=6)
    time.sleep(1.0)
    st_stable = send("voice state")
    check("F9 稳定模式（半双工）可回退",
          bool(echo) and "halfDuplex=true" in (echo[0] if echo else "") and (st_stable.get("session") or {}).get("half_duplex") is True,
          echo[0] if echo else "no ECHO log")
    send("voice stop")
    time.sleep(0.6)
    send("interrupt mode natural")

    # F10 普通 Mock 会话与提示词注入
    mark = log.mark()
    m1 = send("voice mock", wait=5 if args.target == "vivo" else 3.0)
    lg = log.wait_for(r"PROMPT_BUILD", mark, timeout=16 if args.target == "vivo" else 8)
    time.sleep(2.0)
    m2 = send("voice stop")
    check("F10 Mock 会话与人格提示注入", m1.get("ok") is True and bool(lg) and int(re.search(r"persona=(\d+)", lg[0]).group(1)) > 20,
          lg[0] if lg else "no PROMPT_BUILD")
    check("F11 停止后恢复本地监听", m2.get("ok") is True, m2)

    # ============ G. 延迟统计 ============
    lat = send("latency")
    keys = ["turn_first_audio", "turn_play_start", "turn_done", "barge_stop", "mem_local"]
    check("G1 跨会话延迟统计可用", all(k in lat for k in keys) and lat.get("barge_stop", {}).get("n", 0) >= 1, {k: lat.get(k) for k in keys})

    # ============ H. 重启后连续性（人格/情绪/记忆/待整理状态） ============
    before_restart = send("persona")
    adb_run("shell", "am", "force-stop", PKG)
    time.sleep(1.5)
    adb_run("shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(7.0)
    log.pump()
    after_restart = send("persona")
    check("H1 重启后人格/情绪/熟悉度保留",
          abs(float(after_restart.get("familiarity", -1)) - float(before_restart.get("familiarity", 0))) < 0.001
          and abs(float(after_restart.get("pleasure", -1)) - float(before_restart.get("pleasure", 0))) < 0.08,
          {"before": before_restart.get("familiarity"), "after": after_restart.get("familiarity")})
    cstats = send("mem consolidate stats")
    check("H2 重启后待整理记忆状态保留", cstats.get("ok") is not False and "pending_users" in cstats, cstats.get("pending_users"))
    rel2 = send("mem related 钥匙")
    check("H3 重启后记忆仍在", any("钥匙" in (x.get("content") or "") for x in (rel2.get("hits") or [])),
          [x.get("content") for x in (rel2.get("hits") or [])][:3])
    send("mem semantic on")
    send("interrupt mode natural")

    # ============ 汇总 ============
    passed = sum(1 for r in results if r["pass"])
    total = len(results)
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    out = OUT_DIR / f"regression_{args.target}_{ts}.json"
    out.write_text(json.dumps({
        "target": args.target, "serial": serial, "passed": passed, "total": total,
        "raw_log": str(raw_log), "results": results,
    }, ensure_ascii=False, indent=2), encoding="utf-8")
    log.close()
    print(f"\n===== Phase 4.11 {args.target} 回归汇总：{passed}/{total} PASS =====")
    print(f"结果：{out}")
    print(f"原始日志：{raw_log}")
    sys.exit(0 if passed == total else 1)


if __name__ == "__main__":
    main()
