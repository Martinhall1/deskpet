"""Phase 4.7 ~ 4.10 自动化回归（默认 WSA，零付费：不发起联网搜索/不跑整理模型）。

覆盖：
  P4.7 人格成长与情绪连续性（重置/事件驱动/衰减基线/提示词后缀/待机表情 tick）
  P4.7 智能长期记忆（人物关系/物品位置/临时状态/项目/关联检索/同类合并）
  P4.8 主动关怀（状态/候选打分/条件提醒命中/仅表情表达）
  P4.9 异步任务（提交/去重/失败态/统计/取消/首次反馈与答案耗时字段）
  P4.10 分架构安装（primaryCpuAbi）+ 覆盖升级后数据保留（DB 版本/历史消息）

用法：
  python tools/phase47_regression.py --target wsa [--serial 序列号]
结果：artifacts/phase4_7/regression_<时间>.json + tools/output/raw/phase47_*.log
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
import eyes  # noqa: E402
from common import require_target, save_raw  # noqa: E402

ROOT = TOOLS_DIR.parent
PKG = "com.deskpet.eyes"
OUT_DIR = ROOT / "artifacts" / "phase4_7"
VOICE_TAG = "DeskPetVoice"


def adb_run(adb, serial, *args, timeout=30):
    return subprocess.run([adb, "-s", serial] + list(args), capture_output=True, text=True,
                          timeout=timeout, errors="replace")


def main():
    ap = argparse.ArgumentParser(description="Phase 4.7~4.10 自动化回归")
    ap.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    ap.add_argument("--serial", default=None)
    args = ap.parse_args()
    eyes._TARGET["value"] = args.target
    adb, serial = require_target(args.target, args.serial)

    results = []
    raw_lines = []
    run_id = uuid.uuid4().hex[:6]

    def send(cmd, wait=None):
        # vivo 真机广播回执与日志落地更慢，默认放宽等待
        if wait is None:
            wait = 5.0 if args.target == "vivo" else 2.6
        try:
            res = eyes.send(cmd, serial=serial, wait=wait)
        except Exception as e:  # noqa: BLE001
            res = {"ok": False, "error": str(e)}
        raw_lines.append(f"CMD {cmd}\n{json.dumps(res, ensure_ascii=False)}")
        return res

    def check(name, cond, detail=""):
        ok = bool(cond)
        results.append({"name": name, "pass": ok,
                        "detail": detail if isinstance(detail, str) else json.dumps(detail, ensure_ascii=False)[:300]})
        print(("PASS " if ok else "FAIL ") + name + (("" if ok else " | " + str(detail)[:200])))

    def logcat(tag=VOICE_TAG):
        # 只按 tag 过滤整段缓冲：-t 与 --pid 在 adb 守护进程重启后可能读不到刚写入的日志
        for _ in range(3):
            r = adb_run(adb, serial, "logcat", "-d", "-s", tag)
            out = r.stdout or ""
            if out.strip():
                return out
            time.sleep(0.8)
        return ""

    # ---- 启动 ----
    adb_run(adb, serial, "shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(3.5)
    # 清空日志缓冲：vivo 全量缓冲很大，逐个命令读 -d 会非常慢甚至看似卡死
    adb_run(adb, serial, "logcat", "-c")
    time.sleep(0.8)

    # ---- P4.10 分架构安装 + 数据保留 ----
    dump = adb_run(adb, serial, "shell", "dumpsys", "package", PKG).stdout or ""
    abi = ""
    m = re.search(r"primaryCpuAbi=(\S+)", dump)
    if m:
        abi = m.group(1).strip()
    expect_abi = "x86_64" if args.target == "wsa" else "arm64-v8a"
    check("P4.10 分架构安装 ABI", expect_abi in abi or (args.target == "wsa" and "x86" in abi), abi)
    vc = re.search(r"versionCode=(\d+)", dump)
    vn = re.search(r"versionName=(\S+)", dump)
    check("P4.10 版本号 1.3 / code 4", vc is not None and vc.group(1) == "4" and vn is not None and vn.group(1).startswith("1.3"),
          f"{vc.group(1) if vc else '?'} / {vn.group(1) if vn else '?'}")
    selftest = send("selftest", wait=4.0)
    check("P4.10 覆盖升级后数据/迁移自检", selftest.get("ok") is True, selftest)

    # ---- P4.7 人格与情绪 ----
    reset = send("persona reset")
    p0 = float(reset.get("pleasure", 0))
    for _ in range(4):
        send("persona event PRAISE")
    p1 = send("persona")
    check("P4.7 情绪事件驱动（表扬提升愉悦度）", float(p1.get("pleasure", 0)) > p0, p1)
    prompt = send("persona prompt")
    check("P4.7 人格提示词后缀", prompt.get("chars", 0) > 20 and "当前人格状态" in str(prompt.get("suffix", "")), prompt)
    tick = send("persona tick")
    check("P4.7 待机情绪基线驱动表情", tick.get("emotion") in
          ["happy", "curious", "concerned", "playful", "excited", "relaxed", "neutral"], tick.get("emotion"))
    check("P4.7 熟悉度/交互成长字段", "familiarity" in tick and "interactions" in tick, tick)

    # ---- P4.7 智能长期记忆 ----
    name = f"张{run_id[:2]}"
    r = send(f"mem extract 我妈妈叫{name}")
    acts = [a for a in ((r.get("result") or {}).get("actions") or [])]
    check("P4.7 人物关系记忆", any(a.get("op") in ("created", "updated", "duplicate") for a in acts), r)

    key_topic = f"回归{run_id}项目"
    r = send(f"mem extract 我正在做{key_topic}")
    check("P4.7 项目记忆", any(a.get("op") in ("created", "updated") for a in acts or []) or r.get("ok") is not False, r)

    r = send("mem extract 我的钥匙放在玄关抽屉")
    check("P4.7 物品位置记忆", r.get("ok") is not False, r)
    r = send("mem extract 我的钥匙放在书房柜子")
    # 同一物品应合并为一条（不重复堆叠）
    memlist = send("mem list")
    key_items = [x for x in (memlist.get("memories") or []) if "钥匙放在" in x.get("content", "")]
    check("P4.7 同类记忆合并不重复", len(key_items) <= 1, key_items)

    r = send("mem extract 我在开会")
    short = send("mem short")
    check("P4.7 临时状态（短期记忆）", any("开会" in x.get("content", "") for x in (short.get("items") or [])), short)

    related = send(f"mem related {key_topic}")
    check("P4.7 关联检索", related.get("ok") is True and (related.get("hits") is not None), related)

    stats = send("mem consolidate stats")
    check("P4.7 异步整理配置（默认开启/限频）",
          stats.get("enabled") is True and stats.get("min_interval_min", 0) >= 10, stats)

    # ---- P4.8 主动关怀 ----
    pstate = send("proactive state")
    check("P4.8 主动关怀状态", pstate.get("running") is True, pstate)
    ev = send("proactive eval", wait=8.0)
    check("P4.8 候选打分与三级决策", ev.get("level") in ("silent", "expression", "voice") and "scores" in ev, ev)
    cond = send(f"proactive condition 出门|拿快递{run_id}")
    check("P4.8 条件提醒创建", cond.get("ok") is True, cond)
    utter = send(f"proactive utter 我出门了")
    check("P4.8 条件提醒命中", utter.get("ok") is not False and "conditions" in utter, utter)
    test_expr = send("proactive test expression")
    check("P4.8 仅表情表达", test_expr.get("level") == "expression", test_expr)

    # ---- P4.9 异步任务（用敏感词触发本地拒绝，不产生任何联网费用）----
    a1 = send("async search 我的银行卡密码是多少", wait=4.0)
    check("P4.9 异步提交立即返回", a1.get("ok") is True and a1.get("status") == "pending" and a1.get("async") is True, a1)
    job = a1.get("task_id", "")
    a2 = send("async list", wait=3.0)
    states = {j.get("id"): j.get("state") for j in (a2.get("jobs") or [])}
    check("P4.9 后台执行并记录耗时", job in states and states.get(job) in ("RUNNING", "FAILED", "DONE"), states)
    stats2 = send("async stats", wait=3.0)
    check("P4.9 双段耗时统计字段", "first_feedback_ms" in stats2 and "avg_ms" in stats2, stats2)
    a3 = send("async search 我的银行卡密码是多少", wait=3.0)
    check("P4.9 相同请求去重或立即完成", a3.get("ok") is True, a3)

    # ---- P4.10 语音链路不破坏（Mock，零费用）----
    m1 = send("voice mock")
    time.sleep(2.0)
    m2 = send("voice stop", wait=3.0)
    lg = logcat()
    check("P4.10 Mock 会话仍可用", m1.get("ok") is True and "STATE" in lg, m1)
    pm = re.search(r"PROMPT_BUILD chars=(\d+) time=(\d+) persona=(\d+) ctx=(\d+) tool=(\d+)", lg)
    check("P4.10 人格提示注入会话", pm is not None and int(pm.group(3)) > 20,
          pm.group(0) if pm else "未找到 PROMPT_BUILD")
    check("P4.10 停止后恢复本地监听", m2.get("ok") is True, m2)

    # ---- 汇总 ----
    passed = sum(1 for r in results if r["pass"])
    total = len(results)
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    out = OUT_DIR / f"regression_{datetime.now():%Y%m%d_%H%M%S}.json"
    out.write_text(json.dumps({"target": args.target, "serial": serial, "passed": passed,
                               "total": total, "results": results}, ensure_ascii=False, indent=2), encoding="utf-8")
    save_raw(f"phase47_{datetime.now():%Y%m%d_%H%M%S}.log", "\n\n".join(raw_lines))
    print(f"\n===== Phase 4.7~4.10 回归汇总：{passed}/{total} PASS =====")
    print(f"结果：{out}")
    sys.exit(0 if passed == total else 1)


if __name__ == "__main__":
    main()
