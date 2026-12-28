# -*- coding: utf-8 -*-
"""Phase 9.8.1 Review：统一预算账本同步（唯一账本 tools/output/budget_94.json，零 API 费用）。

根因：预算账本只记录显式调用 budget.reserve/commit 的脚本；Realtime 调试入口（voice start + inject，
如 p981 跨会话/试点）只在设备 capture 留估算、未入账；设备 usage_records 又只有 tokens 无 CNY，
形成多账本遗漏/口径不一。

同步规则（幂等，按 ref 去重，不重复记账）：
1. Realtime 会话：从设备 capture 库按会话取“最后/最大累计 cost_est_cny”（turn 值为会话累计，不能逐轮相加）；
   已有手工账本同时间窗覆盖的会话跳过；已有 ref=capture:<sid> 跳过；其余按 capture:<sid> 入账。
2. 非 Realtime 云端文本调用：从设备 usage_records 读取 tokens，按预算价目表折算；已有 ref=usage:<id> 或
   同模型手工账本 ±180s 覆盖的跳过；无价目模型只统计不编造金额。
3. 幂等：重复运行不会重复记账。
"""
import argparse
import collections
import datetime
import json
import os
import sqlite3
import subprocess
import sys

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase94"))
import budget  # noqa: E402

SERIAL = "10AD141NKB0011G"
PKG = "com.deskpet.eyes"
TMP = os.path.join(TOOLS, "output", "p981", "review")
os.makedirs(TMP, exist_ok=True)


def _pull(adb, remote, local):
    r = subprocess.run([adb, "-s", SERIAL, "exec-out", "run-as", PKG, "cat", remote],
                       capture_output=True, timeout=180)
    if r.returncode != 0 or len(r.stdout) < 100:
        raise RuntimeError(f"pull failed: {remote}")
    open(local, "wb").write(r.stdout)
    return local


def _fmt(ms):
    return datetime.datetime.fromtimestamp(ms / 1000).strftime("%m-%d %H:%M")


def collect(adb):
    cap_path = _pull(adb, "databases/deskpet_capture.db", os.path.join(TMP, "_budget_sync_capture.db"))
    chat_path = _pull(adb, "databases/deskpet_chat.db", os.path.join(TMP, "_budget_sync_chat.db"))
    records = []
    covered_sessions = 0
    covered_cost = 0.0
    ledger = budget._load()
    refs = {c.get("ref") for c in ledger.get("calls", []) if c.get("ref")}
    manual_rt = [c for c in ledger.get("calls", []) if c.get("kind") == "realtime" and not c.get("ref")
                 and str(c.get("model", "")).startswith("qwen-audio")]
    manual_rt_ms = [int(c["ts"]) * 1000 for c in manual_rt]
    manual_other = collections.defaultdict(list)
    for c in ledger.get("calls", []):
        if not c.get("ref"):
            manual_other[str(c.get("model", ""))].append(int(c["ts"]))

    # 1) Realtime capture sessions（会话累计费用取 max；不逐轮相加）
    cap = sqlite3.connect(cap_path)
    cap.row_factory = sqlite3.Row
    sess = {r["id"]: dict(r) for r in cap.execute("SELECT * FROM sessions")}
    turns = collections.defaultdict(list)
    best = {}
    for r in cap.execute("SELECT * FROM turns ORDER BY started_at"):
        sid = r["session_id"]
        turns[sid].append(r["started_at"])
        try:
            p = json.loads(r["payload"] or "{}")
        except Exception:
            continue
        c = p.get("cost_est_cny")
        model = str(p.get("model") or "")
        if isinstance(c, (int, float)) and c > 0 and model.startswith("qwen"):
            prev = best.get(sid)
            if prev is None or c > prev[0]:
                best[sid] = (float(c), model, p.get("usage") or {}, r["started_at"], r["id"])
    for sid, (cost, model, usage, ts, tid) in sorted(best.items(), key=lambda kv: kv[1][3]):
        ref = f"capture:{sid}"
        if ref in refs:
            continue
        t0, t1 = min(turns[sid]), max(turns[sid])
        if any(t0 - 180000 <= mt <= t1 + 180000 for mt in manual_rt_ms):
            covered_sessions += 1
            covered_cost += cost
            continue
        cls = (sess.get(sid) or {}).get("data_class", "?")
        records.append({
            "ref": ref, "ts": int(ts / 1000), "kind": "realtime", "model": model,
            "note": f"sync/capture/{sid}/{cls}/{tid}"[:120], "usage": usage,
            "est_cny": round(cost, 6), "cost_source": "local_est", "ms": None,
        })
    cap.close()

    # 2) 非 Realtime 云端文本调用（usage_records tokens → 价目折算）
    chat = sqlite3.connect(chat_path)
    chat.row_factory = sqlite3.Row
    unpriced = collections.Counter()
    prices = {}
    for name, p in budget.PRICE.items():
        if p.get("unit") == "tok":
            prices[name] = p
    for r in chat.execute("SELECT id,session_id,model,input_tokens,output_tokens,total_tokens,cost_status,created_at FROM usage_records"):
        model_full = str(r["model"] or "")
        if "realtime" in model_full.lower() or "audio" in model_full.lower():
            unpriced["realtime_usage_records(由 capture 计)"] += 1
            continue
        base = model_full.split(":")[-1] if ":" in model_full else model_full
        p = prices.get(base)
        if p is None:
            unpriced[model_full] += 1
            continue
        tin = int(r["input_tokens"] or 0)
        tout = int(r["output_tokens"] or 0)
        if tin + tout <= 0:
            continue
        ref = f"usage:{r['id']}"
        if ref in refs:
            continue
        ts = int((r["created_at"] or 0) / 1000)
        if any(abs(ts - mts) <= 180 for mts in manual_other.get(base, [])):
            continue
        cost = round((tin * float(p["in"]) + tout * float(p["out"])) / 1000.0, 6)
        records.append({
            "ref": ref, "ts": ts, "kind": "llm", "model": base,
            "note": f"sync/usage/{r['session_id']}/{model_full}"[:120],
            "usage": {"input_tokens": tin, "output_tokens": tout, "total_tokens": int(r["total_tokens"] or tin + tout)},
            "est_cny": cost, "cost_source": "official_price", "ms": None,
        })
    chat.close()
    return records, {"covered_sessions": covered_sessions, "covered_cost": round(covered_cost, 6),
                     "unpriced": dict(unpriced)}


def sync(adb, dry_run=False, quiet=False):
    records, meta = collect(adb)
    rt = [r for r in records if r["kind"] == "realtime"]
    llm = [r for r in records if r["kind"] != "realtime"]
    before = budget.summary()
    if not dry_run:
        budget.import_calls(records)
    after = budget.summary()
    out = {
        "dry_run": dry_run,
        "added_realtime_sessions": len(rt),
        "added_realtime_cny": round(sum(r["est_cny"] for r in rt), 6),
        "added_llm_calls": len(llm),
        "added_llm_cny": round(sum(r["est_cny"] for r in llm), 6),
        "added_total_cny": round(sum(r["est_cny"] for r in records), 6),
        "covered_sessions_skipped": meta["covered_sessions"],
        "covered_cost_skipped": meta["covered_cost"],
        "unpriced": meta["unpriced"],
        "before": before,
        "after": after,
    }
    if not quiet:
        print(json.dumps(out, ensure_ascii=False, indent=1))
    return out


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()
    from common import require_target
    adb, _ = require_target("vivo", None)
    sync(adb, dry_run=args.dry_run)
