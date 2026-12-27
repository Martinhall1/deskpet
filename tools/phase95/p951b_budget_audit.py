# -*- coding: utf-8 -*-
"""Phase 9.5.1 P0-3 预算对账：逐笔核查 + v1→v2 迁移修正。

步骤：
1. 逐笔重建 reserved_cny 轨迹（用每笔 commit 的 remaining_cny 反推），
   找出预留余额异常区段并关联场景日志归因；
2. reconcile() 使账面与 moves 重放一致（写入显式对账调整，幂等）；
3. 依据轨迹证据释放遗留陈旧预留（保留有证据的 0.05 保守预留）；
4. 输出对账报告（实际/估算/预留/来源分布）。
"""
import collections
import json
import os
import sys

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.join(TOOLS, "phase94"))
import budget  # noqa: E402

EVIDENCE_NOTE = (
    "对账释放：v1账本预留泄漏0.75。轨迹证据：p952各场景尾差后预留均干净回落至0.049995；"
    "p953物理测试阶段（20:56-21:07）失败路径（开场无turn/会话提前终止）预留释放不配对，"
    "reserved_cny滞留0.799995。逐笔核查calls与remaining_cny轨迹确认无对应在途请求，"
    "实际云消耗已全部以local_est入账（Realtime 0.358403），故按证据释放，"
    "保留p943未核实会话s743/s744保守预留0.05。"
)


def audit_trajectory():
    d = budget._load()
    total = d["budget_total_cny"]
    run = 0.0
    rows = []
    for c in d["calls"]:
        run = round(run + c["est_cny"], 6)
        reserved = round(total - c["remaining_cny"] - run, 6)
        rows.append({"ts": c["ts"], "note": c["note"], "est": c["est_cny"], "reserved": reserved})
    # 异常区段：场景尾差后预留未回到基线（基线=有意保留的0.05）
    leaks = []
    base = None
    for r in rows:
        if r["note"].endswith("session尾差"):
            base = r["reserved"]
            if abs(base - 0.05) > 0.01:
                leaks.append({"after_tail": r["note"], "reserved": base})
    return rows, leaks


def main():
    rows, leaks = audit_trajectory()
    print("== 轨迹审计：尾差后预留未回基线(0.05)的场景 ==")
    for l in leaks:
        print(f"  {l['after_tail']}: reserved={l['reserved']:.6f}")

    rep = budget.reconcile()
    print("== reconcile ==")
    print(json.dumps(rep, ensure_ascii=False))

    d = budget._load()
    reserved_now = d.get("reserved_cny", 0.0)
    KEEP = 0.05  # s743/s744 保守预留（有证据保留）
    stale = round(reserved_now - KEEP, 6)
    if stale > 1e-9:
        budget.abort_reserve(stale, EVIDENCE_NOTE)
        print(f"== 释放陈旧预留 {stale}（保留 {KEEP}）==")
    # 幂等验证：重放一致
    d2 = budget._load()
    replay = budget._reserved_from_moves(d2)
    print("reserved_now:", d2["reserved_cny"], "replay:", replay,
          "一致" if abs(replay - d2["reserved_cny"]) < 1e-9 else "不一致!")
    print("== summary ==")
    print(json.dumps(budget.summary(), ensure_ascii=False, indent=1))
    # 重复执行 reconcile 验证幂等
    rep2 = budget.reconcile()
    print("reconcile 二次执行 adjusted:", rep2["adjusted"], "diff:", rep2["diff"])


if __name__ == "__main__":
    main()
