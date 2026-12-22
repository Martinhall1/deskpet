"""Phase 4.11 少量真实付费验证（仅 WSA，费用可控，约 0.01~0.02 元）：
1. 真实调用 qwen-flash 做一次记忆整理（4 条累计消息）→ 校验提取结果、费用 token、耗时；
2. 重复整理不重复处理、遗忘后不被整理/规则复活；
3. 语义检索对比：旧 SQL 关键词 / 本地扩展 / 低成本模型重排（命中率与耗时）；
4. 真实联网查询（qwen-flash）两条：验证后台完成耗时、来源数、结果摘要。

用法：python tools/phase411_paid_checks.py --target wsa
结果：artifacts/phase4_11/paid_checks_<时间>.json
"""
import argparse
import json
import subprocess
import sys
import time
import uuid
from datetime import datetime
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
import eyes  # noqa: E402
from common import require_target  # noqa: E402

ROOT = TOOLS_DIR.parent
OUT_DIR = ROOT / "artifacts" / "phase4_11"
PKG = "com.deskpet.eyes"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    ap.add_argument("--serial", default=None)
    args = ap.parse_args()
    adb, serial = require_target(args.target, args.serial)
    eyes._TARGET["value"] = args.target
    rid = uuid.uuid4().hex[:4]
    out = {"run_id": rid, "target": args.target, "steps": []}

    def logcat(tag="DeskPetVoice", lines=300):
        r = subprocess.run([adb, "-s", serial, "logcat", "-d", "-t", str(lines), "-s", tag],
                           capture_output=True, text=True, errors="replace")
        return r.stdout or ""

    def send(cmd, wait=4.0):
        r = eyes.send(cmd, serial=serial, wait=wait)
        print(cmd[:60], "=>", json.dumps(r, ensure_ascii=False)[:220], flush=True)
        return r

    subprocess.run([adb, "-s", serial, "shell", "am", "start", "-n", f"{PKG}/.MainActivity"],
                   capture_output=True)
    time.sleep(3.5)

    # ---------------- 1. 真实记忆整理（qwen-flash） ----------------
    subprocess.run([adb, "-s", serial, "logcat", "-c"], capture_output=True)
    msgs = [
        f"我叫欧阳明{rid}",
        f"我妈妈叫王芳{rid}",
        f"我的备用钥匙放在客厅电视柜第二个抽屉{rid}",
        f"最近在调试PCIe链路降速问题{rid}",
    ]
    for m in msgs:
        send(f"mem testadd {m}")
    before_pending = send("mem consolidate pending").get("pending")
    t0 = time.time()
    cons = send("mem consolidate", wait=40.0)
    cons_wall_ms = int((time.time() - t0) * 1000)
    lg = logcat()
    usage_line = next((l for l in lg.splitlines() if "MEM_CONSOLIDATE_USAGE" in l), "")
    cons_line = next((l for l in lg.splitlines() if "MEM_CONSOLIDATE ok=true" in l), "")
    out["consolidate"] = {"result": cons, "wall_ms": cons_wall_ms, "usage_log": usage_line,
                          "consolidate_log": cons_line, "pending_before": before_pending}
    send(f"mem search2 备用钥匙{rid}", wait=5)
    hits = send(f"mem related 钥匙{rid}", wait=4).get("hits") or []
    out["consolidate"]["verify_hits"] = [h.get("content") for h in hits][:5]

    # 重复整理不应重复处理
    again = send("mem consolidate", wait=8)
    out["consolidate"]["second_run"] = again

    # ---------------- 2. 遗忘后不被复活 ----------------
    # 先用规则创建一条关系记忆，再按 id 精确遗忘（避免 query 误删其它记忆）
    ex = send(f"mem extract 我妈妈叫王芳{rid}", wait=3)
    mem_id = None
    for a in ((ex.get("result") or {}).get("actions") or []):
        if a.get("id"):
            mem_id = a["id"]
    if not mem_id:
        hs = send(f"mem related 王芳{rid}", wait=4).get("hits") or []
        mem_id = hs[0].get("id") if hs else None
    fg = send(f'tool forget_memory {{"id":"{mem_id}"}}', wait=4) if mem_id else {"ok": False, "error": "no_mem_id"}
    after_forget = send(f"mem search2 王芳{rid}", wait=5)
    rule_re = send(f"mem extract 我妈妈叫王芳{rid}", wait=3)
    send(f"mem testadd 我妈妈叫王芳{rid}")
    re_cons = send("mem consolidate", wait=40)
    lg2 = logcat()
    after_re = send(f"mem related 王芳{rid}", wait=4)
    out["tombstone"] = {
        "forget": fg, "after_forget_hits": after_forget.get("hits"),
        "rule_reextract": rule_re.get("result"), "reconsolidate": re_cons,
        "reconsolidate_log": next((l for l in lg2.splitlines() if "MEM_CONSOLIDATE ok=true" in l), ""),
        "after_re_hits": after_re.get("hits"),
    }

    # ---------------- 3. 语义检索对比 ----------------
    seeds = [
        ("ITEM_LOCATION", "备用钥匙放在客厅电视柜第二个抽屉"),
        ("PROJECT", "最近在调试PCIe链路降速问题"),
        ("GOAL", "准备元旦去温州旅游"),
        ("PREFERENCE", "用户喜欢喝冰美式不加糖"),
        ("RELATIONSHIP", "用户的妈妈叫王芳"),
        ("ITEM_LOCATION", "充电器放在书房桌子左边抽屉"),
        ("HABIT", "用户习惯每天晚上跑步三公里"),
        ("EVENT", "用户上周去了杭州出差"),
        ("PROJECT", "用户在做手机宠物项目朵朵"),
        ("PREFERENCE", "用户不喜欢吃香菜"),
    ]
    for typ, content in seeds:
        send('tool save_memory {"content":"%s","type":"%s"}' % (content, typ))
    seed_ids = []
    for typ, content in seeds:
        hs = send(f"mem search2 {content}", wait=5).get("hits") or []
        for h in hs:
            if h.get("content") == content and h.get("id"):
                seed_ids.append(h["id"])
                break
    send("mem semantic on")
    queries = [
        ("之前那把备用的开门钥匙放哪了？", ["钥匙"]),
        ("我前几天一直在搞的板子问题是什么？", ["PCIe", "链路", "板子"]),
        ("我之前假期打算去哪里来着？", ["温州"]),
        ("我平时爱喝什么咖啡？", ["冰美式", "咖啡"]),
        ("我妈叫什么名字？", ["王芳"]),
        ("我的充电器搁哪儿了", ["充电器", "书房"]),
        ("我每天晚上有什么习惯", ["跑步"]),
        ("我上周去哪出差了", ["杭州"]),
        ("我在做的那个宠物项目叫什么", ["朵朵", "手机宠物"]),
        ("我忌口什么", ["香菜"]),
    ]
    subprocess.run([adb, "-s", serial, "logcat", "-c"], capture_output=True)
    rows = []
    for q, expected in queries:
        leg = send(f"mem searchlegacy {q}", wait=3)
        loc = send(f"mem searchlocal {q}", wait=4)
        sem = send(f"mem search2 {q}", wait=12)
        def hit3(r):
            return any(any(e in (h.get("content") or "") for e in expected) for h in (r.get("hits") or [])[:3])
        def hit1(r):
            hs = r.get("hits") or []
            return bool(hs) and any(e in (hs[0].get("content") or "") for e in expected)
        rows.append({
            "query": q, "expected": expected,
            "legacy": {"hit3": hit3(leg), "hit1": hit1(leg), "ms": leg.get("elapsed_ms")},
            "local": {"hit3": hit3(loc), "hit1": hit1(loc), "ms": loc.get("elapsed_ms")},
            "semantic": {"hit3": hit3(sem), "hit1": hit1(sem), "ms": sem.get("elapsed_ms"),
                         "retrieval": sem.get("retrieval")},
        })
    lg3 = logcat(lines=400)
    sem_logs = [l for l in lg3.splitlines() if "MEM_SEMANTIC " in l]
    def rate(key, f):
        return round(sum(1 for r in rows if f(r[key])) / len(rows), 2)
    out["semantic_eval"] = {
        "rows": rows,
        "recall_at3": {
            "legacy": rate("legacy", lambda x: x["hit3"]),
            "local": rate("local", lambda x: x["hit3"]),
            "semantic": rate("semantic", lambda x: x["hit3"]),
        },
        "top1": {
            "legacy": rate("legacy", lambda x: x["hit1"]),
            "local": rate("local", lambda x: x["hit1"]),
            "semantic": rate("semantic", lambda x: x["hit1"]),
        },
        "semantic_logs": sem_logs[-8:],
        "semantic_calls": sum(1 for r in rows if r["semantic"].get("retrieval") == "semantic"),
    }

    # ---------------- 4. 真实联网查询（qwen-flash） ----------------
    subprocess.run([adb, "-s", serial, "logcat", "-c"], capture_output=True)
    q1 = send("async search 2026年元旦放假安排", wait=4)
    q2 = send("async search 上海今天黄金价格", wait=4)
    time.sleep(14)
    lst = send("async list", wait=4)
    stats = send("async stats", wait=4)
    lg4 = logcat(lines=500)
    out["real_search"] = {
        "submit": [q1, q2], "list": lst, "stats": stats,
        "done_logs": [l for l in lg4.splitlines() if "ASYNC_DONE" in l or "INFO_SEARCH" in l][-6:],
    }

    # 清理测试记忆（按 id 精确清理，避免误删其它记忆）
    cleanup_ids = set(seed_ids)
    for q in [f"欧阳明{rid}", f"王芳{rid}", f"备用钥匙放在客厅电视柜第二个抽屉{rid}", f"PCIe链路降速问题{rid}"]:
        for h in (send(f"mem search2 {q}", wait=5).get("hits") or []):
            if h.get("id") and (rid in (h.get("content") or "") or q in (h.get("content") or "")):
                cleanup_ids.add(h["id"])
    out["cleanup"] = []
    for cid in cleanup_ids:
        r = send(f'tool forget_memory {{"id":"{cid}"}}', wait=4)
        out["cleanup"].append({"id": cid, "ok": r.get("ok"), "forgotten": r.get("forgotten")})
    send("async clear", wait=3)
    send("mem semantic on", wait=3)

    OUT_DIR.mkdir(parents=True, exist_ok=True)
    path = OUT_DIR / f"paid_checks_{datetime.now():%Y%m%d_%H%M%S}.json"
    path.write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print("\n===== 付费验证汇总 =====")
    print(json.dumps({
        "consolidate_ok": out["consolidate"]["result"].get("ok"),
        "consolidate_kept": out["consolidate"]["result"].get("kept"),
        "consolidate_ms": out["consolidate"]["result"].get("ms"),
        "usage": usage_line,
        "recall@3": out["semantic_eval"]["recall_at3"],
        "top1": out["semantic_eval"]["top1"],
        "semantic_calls": out["semantic_eval"]["semantic_calls"],
    }, ensure_ascii=False, indent=2))
    print("结果：", path)


if __name__ == "__main__":
    main()
