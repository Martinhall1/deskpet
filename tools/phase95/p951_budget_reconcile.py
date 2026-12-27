# -*- coding: utf-8 -*-
"""Phase 9.5 P0-2 预算账本修正。

证据：tools/output/p95_capture_export.json（vivo 真机 capture export）。
发现 Phase 9.4 实际建立了 5 个真实云端 Realtime 会话（s738-s742，
qwen-audio-3.1-realtime-flash，data_class=mock 为 audio_test 隔离标记），
共 14 条 turn 带真实 usage；p943 因解析 bug 未读到，账本漏记。

修正规则：
  - turn 级 cost_est_cny 为会话累计值（costEstimateCny 用累计 token），
    每会话实际消耗取该会话最后一轮的累计值，不逐 turn 相加（防重复计数）；
  - 账本内 reserved_cny=0.3 为 p943 中断后未释放的预留，先全额释放；
  - s743/s744（真实数据类会话，无 turn 记录，开销无法核实）按任务要求
    保守保留 0.05 元，不简单释放。
"""
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.dirname(HERE)
sys.path.insert(0, os.path.join(TOOLS, "phase94"))
import budget  # noqa: E402

EXPORT = os.path.join(TOOLS, "output", "p95_capture_export.json")
UNVERIFIED_RESERVE = 0.05


def main():
    exp = json.load(open(EXPORT, encoding="utf-8"))
    turns = exp.get("turns") or []
    # 每会话取最后一条 turn 的累计费用作为该会话实际消耗
    by_sess = {}
    for t in turns:
        p = t.get("payload") or {}
        if not str(p.get("model", "")).startswith("qwen"):
            continue
        cost = p.get("cost_est_cny")
        if not isinstance(cost, (int, float)):
            continue
        sid = t.get("session_id") or "?"
        by_sess.setdefault(sid, []).append((t.get("started_at") or 0, t.get("id"), p))

    print("修正前:", json.dumps(budget.summary(), ensure_ascii=False))
    stale_reserve = budget._load().get("reserved_cny", 0.0)
    if stale_reserve > 0:
        budget.abort_reserve(stale_reserve)
        print(f"释放陈旧预留 {stale_reserve} 元")

    total = 0.0
    for sid, items in sorted(by_sess.items()):
        items.sort(key=lambda x: x[0])
        _, tid, p = items[-1]
        cost = round(float(p["cost_est_cny"]), 6)
        total += cost
        usage = p.get("usage") or {}
        budget.commit("realtime", p.get("model", "qwen-audio-3.1-realtime-flash"),
                      note=f"p943补记账/{sid}（最后turn {tid} 会话累计）",
                      usage=usage, actual_cny=cost, reserved_cny=0,
                      ms=(p.get("timings") or {}).get("total_ms"))
        print(f"补记账 {sid}: {cost} 元 tokens={usage.get('total_tokens')}")

    budget.reserve("realtime", UNVERIFIED_RESERVE, "p943未核实会话s743/s744保守保留")
    print(f"新增保守预留 {UNVERIFIED_RESERVE} 元（s743/s744 无 turn 记录，开销不可核实）")
    print(f"核实实际消耗合计: {round(total, 6)} 元（5 个真实云端会话）")
    print("修正后:", json.dumps(budget.summary(), ensure_ascii=False))


if __name__ == "__main__":
    main()
