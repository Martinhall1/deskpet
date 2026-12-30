#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Phase 5.0/5.1 功能验证脚本（WSA 优先，Mock/注入驱动，零费用）。

用法：
  python tools/phase5_tests.py speaker            # 声纹：注册/识别/未知判定
  python tools/phase5_tests.py household          # 留言：创建/投递/回执/确认/取消
  python tools/phase5_tests.py all
依赖：tools/common.py 设备解析；测试 WAV 默认取 artifacts/phase4_12/audio 下的 16k 样本。
"""
import json
import sys
import time
from pathlib import Path

TOOLS = Path(__file__).resolve().parent.parent / "tools"
sys.path.insert(0, str(TOOLS))
from common import require_target, run  # noqa: E402

PKG = "com.deskpet.eyes"

# 16k 测试样本（同说话人不同句）：用于注册与识别
SAMPLES = [
    "artifacts/phase4_12/audio/asr/cmd_alarm_7.wav",
    "artifacts/phase4_12/audio/asr/cmd_alarm_7_fast.wav",
    "artifacts/phase4_12/audio/asr/cmd_alarm_7_far.wav",
]
OTHER = "artifacts/phase4_12/audio/asr/cmd_weather_now.wav"  # 异样本（另句/说话人）
UNKNOWN = "artifacts/phase4_12/audio/t0.wav"


def _read_result(adb, serial):
    """读结果文件：两个通道都取，按设备侧时间戳取最新（外部文件可能停止更新而残留旧 JSON，不能优先即返回）。"""
    def _ts(s):
        try:
            return json.loads(s).get("ts", 0)
        except Exception:
            return -1

    _, out_ext, _ = run([adb, "-s", serial, "shell",
                         f"cat /sdcard/Android/data/{PKG}/files/last_result.json 2>/dev/null"], timeout=30)
    out_ext = (out_ext or "").strip()
    _, out_int, _ = run([adb, "-s", serial, "shell",
                         f"run-as {PKG} cat files/last_result.json 2>/dev/null"], timeout=30)
    out_int = (out_int or "").strip()
    cands = [o for o in (out_ext, out_int) if o.startswith("{")]
    if not cands:
        return ""
    # Phase 9.8.1：新值优先；完全同值时去重（重复行取首个）
    return max(cands, key=_ts)


def debug_cmd(adb, serial, cmd, wait=8.0, poll=0.25):
    """发送 debug 广播并等待结果。

    只轮询结果文件（外部/内部双通道）：logcat -d 在 WSA 上单次可能耗时数秒，
    放进轮询循环会吃光等待窗口；内容变化判定也不依赖设备时钟。
    """
    prev = _read_result(adb, serial)
    run([adb, "-s", serial, "shell",
         f"am broadcast -a com.deskpet.eyes.CMD -p {PKG} --es cmd '{cmd}'"], timeout=30)
    deadline = time.time() + wait
    while time.time() < deadline:
        out = _read_result(adb, serial)
        if out.startswith("{") and out != prev:
            try:
                wrap = json.loads(out)
                if wrap.get("cmd") == cmd:
                    res = wrap.get("result")
                    return json.loads(res) if isinstance(res, str) else res
            except (json.JSONDecodeError, TypeError):
                pass
        time.sleep(max(0.05, poll))
    return {"ok": False, "error": "timeout", "cmd": cmd}


def push_wav(adb, serial, local: str) -> str:
    """推送 WAV 到应用外部目录，返回设备端路径。"""
    name = Path(local).name
    remote = f"/sdcard/Android/data/{PKG}/files/{name}"
    run([adb, "-s", serial, "push", local, remote], timeout=60)
    return remote


def ensure_app(adb, serial):
    """应用进程存在且主界面在前台才直接返回；否则启动并等待（安装后进程会被杀死）。"""
    _, pid, _ = run([adb, "-s", serial, "shell", "pidof", PKG], timeout=15)
    if (pid or "").strip():
        _, out, _ = run([adb, "-s", serial, "shell", "dumpsys", "activity", "activities"], timeout=20)
        if f"{PKG}/.MainActivity" in (out or "") and ("mResumedActivity" in (out or "") or "ResumedActivity" in (out or "")):
            return
    run([adb, "-s", serial, "shell", "am", "start", "-n", f"{PKG}/.MainActivity"], timeout=60)
    # 冷启动等待首帧，最多 12s（每 0.5s 探测一次进程）
    for _ in range(24):
        time.sleep(0.5)
        _, pid, _ = run([adb, "-s", serial, "shell", "pidof", PKG], timeout=10)
        if (pid or "").strip():
            return


def test_speaker(args):
    adb, serial = require_target(args.target, args.serial)
    ensure_app(adb, serial)
    results = []
    destructive = bool(getattr(args, "allow_destructive", False)) and args.target == "wsa"

    # 1) 引擎加载（assets 首次加载在 WSA 上可达 30s，轮询等待）
    loaded = False
    r = {}
    for _ in range(20):
        r = debug_cmd(adb, serial, "speaker state", wait=6)
        if r.get("loaded") or r.get("dim"):
            loaded = True
            break
        time.sleep(2)
    results.append(("声纹引擎加载", loaded, r))

    if not destructive:
        # 真实数据保护：vivo（或未显式授权）只做只读检查，不清空/覆盖任何声纹
        st = debug_cmd(adb, serial, "household members", wait=6)
        results.append(("成员名单可读", st.get("ok") is not False, st))
        results.append(("注册/清空步骤", None, {"skipped": "需要 --target wsa --allow-destructive"}))
        return results

    # 2) 清空注册（仅 WSA 测试环境）
    debug_cmd(adb, serial, "speaker reset all")

    # 3) 注册 male：3 段样本
    segs = 0
    for s in SAMPLES:
        remote = push_wav(adb, serial, s)
        r = debug_cmd(adb, serial, f"speaker enroll male {remote}", wait=20)
        if r.get("segments"):
            segs = r["segments"]
    results.append(("男主注册≥3段", segs >= 3, {"segments": segs}))

    # 4) 同人样本识别 → owner_male
    remote = push_wav(adb, serial, SAMPLES[0])
    r = debug_cmd(adb, serial, f"speaker feed {remote}", wait=20)
    match_ok = r.get("speaker") == "owner_male" and r.get("decision") == "MATCH"
    results.append(("同人识别=owner_male", match_ok, r))

    # 5) 异样本识别（未注册）→ UNKNOWN
    remote = push_wav(adb, serial, UNKNOWN)
    r = debug_cmd(adb, serial, f"speaker feed {remote}", wait=20)
    unk_ok = r.get("speaker") == "unknown"
    results.append(("未注册样本=UNKNOWN", unk_ok, r))

    # 6) 分差判定参数可调（float 精度用近似比较）
    r = debug_cmd(adb, serial, "speaker params t=0.55 m=0.05 ms=800")
    results.append(("参数调整生效", abs((r.get("threshold") or 0) - 0.55) < 1e-3, r))

    return results


def test_household(args):
    adb, serial = require_target(args.target, args.serial)
    ensure_app(adb, serial)
    results = []
    destructive = bool(getattr(args, "allow_destructive", False)) and args.target == "wsa"

    if not destructive:
        # 真实数据保护：只读查询，不创建/不投递/不确认任何留言
        r = debug_cmd(adb, serial, "household state", wait=6)
        results.append(("留言状态机可读", r.get("current_speaker") is not None, r.get("counts")))
        r = debug_cmd(adb, serial, "household list", wait=6)
        results.append(("留言列表可读", isinstance(r.get("messages"), list), {"count": len(r.get("messages", []))}))
        st = debug_cmd(adb, serial, "household members", wait=6)
        results.append(("成员名单可读", st.get("ok") is not False, {"count": len(st.get("members", []))}))
        results.append(("创建/投递/确认步骤", None, {"skipped": "需要 --target wsa --allow-destructive"}))
        return results

    stamp = str(int(time.time()))  # 唯一内容，避免历史数据干扰去重判断

    # 0) 安装调试投递接收器：让 READY→DELIVERING→DELIVERED 走完整生产状态机（不出声）
    #    真实音频播放仍由人工/真机验收，这里是状态机自动测试（MOCK 投递通道）
    r = debug_cmd(adb, serial, "household sink on")
    results.append(("调试投递接收器", r.get("sink") is True, r.get("sink")))

    # 1) 创建留言（male → female）
    content1 = f"今晚我加班不回来吃饭{stamp}"
    r = debug_cmd(adb, serial, f"household create owner_male owner_female {content1}")
    mid = r.get("message", {}).get("id", "")
    results.append(("创建留言", r.get("ok") is True and bool(mid), r))

    # 2) 去重（同内容 10 分钟内）
    r2 = debug_cmd(adb, serial, f"household create owner_male owner_female {content1}")
    results.append(("10分钟去重", r2.get("dedup") is True, r2))

    # 3) 列表
    r = debug_cmd(adb, serial, "household list")
    lst = r.get("messages", [])
    results.append(("列表含新留言", any(m.get("id") == mid for m in lst), {"count": len(lst)}))

    # 4) 未知声音轮次：UNKNOWN 不得继承上一人身份（修复1）
    debug_cmd(adb, serial, "household checkdue owner_male")
    r = debug_cmd(adb, serial, "household checkdue unknown")
    cur = r.get("state", {}).get("current_speaker")
    results.append(("UNKNOWN不继承上一人", cur == "unknown", {"current_speaker": cur}))

    # 5) 接收人出现 → 完整状态机自动投递（不手动设置 DELIVERING）
    r = debug_cmd(adb, serial, "household checkdue owner_female")
    results.append(("接收人触发检查", r.get("triggered") is True, r.get("state", {}).get("counts")))
    m = {}
    for _ in range(20):
        r = debug_cmd(adb, serial, f"household status {mid} owner_female", wait=6)
        m = r.get("message", {})
        if m.get("status") in ("DELIVERED", "ACKNOWLEDGED"):
            break
        time.sleep(0.4)
    results.append(("状态机自动投递=DELIVERED", m.get("status") in ("DELIVERED", "ACKNOWLEDGED"),
                     {"status": m.get("status"), "attempts": m.get("attempts")}))

    # 6) 状态+回执（含 DELIVERING_STARTED 与 DELIVERED）
    evs = [e.get("event") for e in r.get("receipts", [])]
    results.append(("回执CREATED+DELIVERED", "CREATED" in evs and "DELIVERED" in evs, evs))

    # 7) 接收人确认（仅 DELIVERED 可确认）
    r = debug_cmd(adb, serial, "household ack owner_female")
    results.append(("确认=ACKNOWLEDGED", r.get("ok") is True, r))

    # 8) 第二条：接收人不能撤回他人留言（归属校验，修复7）
    r = debug_cmd(adb, serial, f"household create owner_female owner_male 明天早上记得带电脑{stamp}")
    mid2 = r.get("message", {}).get("id", "")
    r = debug_cmd(adb, serial, f"household cancel {mid2} male")
    deny_ok = r.get("ok") is False and r.get("error") == "not_owner"
    results.append(("非本人不能撤回", deny_ok, r))
    r = debug_cmd(adb, serial, f"household cancel {mid2} female")
    results.append(("本人撤回=CANCELLED", r.get("ok") is True, r))

    # 9) 定时留言 → WAITING_TIME（走 ToolExecutor 时间解析）
    debug_cmd(adb, serial, "household checkdue owner_male")
    time.sleep(0.5)
    r = debug_cmd(adb, serial, f"household create2 owner_male owner_female 2099-01-01T08:00 测试定时投递{stamp}")
    st = r.get("message", {}).get("status", "") if r.get("ok") else ""
    results.append(("定时留言=WAITING_TIME", st == "WAITING_TIME", r))

    # 10) 关闭调试接收器，恢复真实投递通道
    debug_cmd(adb, serial, "household sink off")

    return results


def test_memory2(args):
    """P5.4 记忆 2.0 只读验证：向量索引状态、混合召回、事件时间线、日记。"""
    adb, serial = require_target(args.target, args.serial)
    ensure_app(adb, serial)
    results = []

    st = debug_cmd(adb, serial, "mem2 status", wait=12)
    vec = (st or {}).get("vectors") or {}
    results.append(("向量索引状态", bool(st and st.get("ok")) and vec.get("dim", 0) > 0
                    and vec.get("missing", 1) == 0,
                    {"vectors": vec.get("vectors_current"), "missing": vec.get("missing"),
                     "dim": vec.get("dim"), "loaded": (vec.get("embedder") or {}).get("loaded")}))

    ev = debug_cmd(adb, serial, "event list")
    results.append(("事件时间线读取", bool(ev and ev.get("ok")),
                    {"count": (ev or {}).get("count"), "open": (ev or {}).get("open")}))

    # 严格断言：ok 但无命中不算通过——用真实记忆中必含的词「用户」验证混合召回真实工作
    sr = debug_cmd(adb, serial, "mem2 search 用户", wait=15)
    hits = len((sr or {}).get("hits") or [])
    results.append(("混合召回（必须有命中）", bool(sr and sr.get("ok")) and hits > 0
                    and (sr or {}).get("ms", 0) > 0,
                    {"retrieval": (sr or {}).get("retrieval"), "hits": hits,
                     "vector_hits": (sr or {}).get("vector_hits"), "ms": (sr or {}).get("ms")}))

    dy = debug_cmd(adb, serial, "diary list")
    results.append(("日记读取", bool(dy and dy.get("ok")), {"count": (dy or {}).get("count")}))

    ck = debug_cmd(adb, serial, "clock state")
    results.append(("可注入时钟", bool(ck and "day" in (ck or {})),
                    {"offset_ms": (ck or {}).get("offset_ms"), "day": (ck or {}).get("day")}))
    return results


def test_agent(args):
    """P5.5/P5.6 自主智能体只读验证：运行时状态、世界状态、目标、反思、模型网关。"""
    adb, serial = require_target(args.target, args.serial)
    ensure_app(adb, serial)
    results = []
    allow_model = bool(getattr(args, "allow_model", False))

    st = debug_cmd(adb, serial, "agent state", wait=15)
    cfg = (st or {}).get("config") or {}
    # 严格断言：running=false 不能通过
    results.append(("智能体运行状态", (st or {}).get("running") is True and (st or {}).get("enabled") is True,
                    {"running": (st or {}).get("running"), "enabled": (st or {}).get("enabled"),
                     "think_interval_min": cfg.get("think_interval_min"),
                     "last_skipped": (st or {}).get("last_skipped")}))

    wd = debug_cmd(adb, serial, "agent world", wait=15)
    results.append(("世界状态构建", bool(wd and "day" in wd),
                    {"hour": (wd or {}).get("hour"), "open_events": len((wd or {}).get("open_events") or []),
                     "goals": len((wd or {}).get("goals") or [])}))

    gl = debug_cmd(adb, serial, "agent goals")
    results.append(("目标列表", bool(gl and gl.get("ok")), {"count": len((gl or {}).get("goals") or [])}))

    llm = debug_cmd(adb, serial, "llm state", wait=12)
    results.append(("模型网关状态", bool(llm and (llm or {}).get("tasks")),
                    {"has_key": (llm or {}).get("has_key"),
                     "budget": ((llm or {}).get("budget") or {}).get("spent_today_yuan")}))

    rf = debug_cmd(adb, serial, "agent state", wait=10)
    results.append(("每日反思状态", bool(rf and (rf or {}).get("reflection")),
                    {"reflected_today": ((rf or {}).get("reflection") or {}).get("reflected_today"),
                     "should_run": ((rf or {}).get("reflection") or {}).get("should_run")}))

    if allow_model:
        tk = debug_cmd(adb, serial, "agent tick", wait=75)
        res = (tk or {}).get("result") or {}
        action = res.get("decision_action")
        # 严格断言：被跳过（skipped 非空）不能算完成思考
        results.append(("自主思考一次（真实模型）", bool(tk and tk.get("ok")) and bool(action)
                        and not (tk or {}).get("skipped"),
                        {"skipped": (tk or {}).get("skipped"), "action": action,
                         "ms": (tk or {}).get("ms")}))
    else:
        results.append(("自主思考一次（真实模型）", None, {"note": "需 --allow-model 才调用真实模型"}))
    return results


def main():
    import argparse
    p = argparse.ArgumentParser(description="Phase 5 功能验证")
    p.add_argument("suite", nargs="?", default="all",
                   choices=["speaker", "household", "memory2", "agent", "all"])
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    p.add_argument("-s", "--serial")
    p.add_argument("--allow-destructive", action="store_true",
                   help="允许清空/覆盖声纹、写入测试留言（仅 --target wsa 生效；vivo 永远只读）")
    p.add_argument("--allow-model", action="store_true",
                   help="允许消耗少量真实模型调用（自主思考/复盘默认跳过）")
    args = p.parse_args()

    suites = []
    if args.suite in ("speaker", "all"):
        suites.append(("speaker", test_speaker))
    if args.suite in ("household", "all"):
        suites.append(("household", test_household))
    if args.suite in ("memory2", "all"):
        suites.append(("memory2", test_memory2))
    if args.suite in ("agent", "all"):
        suites.append(("agent", test_agent))

    t0 = time.time()
    all_ok = True
    for name, fn in suites:
        print(f"\n===== {name} =====")
        for label, ok, detail in fn(args):
            if ok is None:
                print(f"  SKIP  {label}  {json.dumps(detail, ensure_ascii=False)[:200] if detail else ''}")
                continue
            print(f"  {'PASS' if ok else 'FAIL'}  {label}  {json.dumps(detail, ensure_ascii=False)[:200] if not ok else ''}")
            all_ok = all_ok and ok
    print(f"\n===== Phase5 汇总（{time.time()-t0:.1f}s）=====")
    print("RESULT:", "PASS" if all_ok else "FAIL")
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
