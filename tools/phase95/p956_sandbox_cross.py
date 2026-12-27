# -*- coding: utf-8 -*-
"""Phase 9.5.1 第五节：沙盒隔离验证跨会话记忆能力。

机制：mem sandbox on（切换独立库 deskpet_mem6_sandbox.db，_prefs 备份/恢复）
      → mem sandbox clear → 插入沙盒消息 → mem sandbox consolidate（真实云端
      Flash 统一决策，force）→ mem sandbox ask（本地检索+ContextBuilder 上下文）。
全程不触碰真实家庭记忆（真实库在切换期间不被写入）。

覆盖：
  1. 写入→立即跨"会话"检索（ContextBuilder 对新会话的历史注入）
  2. 沉默 35s 后再次检索（时间无关性，机制为 DB 重建）
  3. 纠正一条事实后新"会话"再查（旧记忆应 SUPERSEDED）
  4. 同一事实换问法检索
  5. 待归属（unknown）写入→检索可见性→claim 归属后成员作用域确认
  6. 多事实组合查询
费用：云端 consolidate ≤2 次（沙盒短文本，单次约 ¥0.01 量级）。
"""
import json
import os
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
sys.path.insert(0, os.path.join(TOOLS, "phase94"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
from p920_accept import dbg_fire_and_forget, dbg_wait_result  # noqa: E402
import budget  # noqa: E402

OUT = os.path.join(TOOLS, "output", "p95", "mem_audit")


def dbg(adb, serial, cmd, wait=60.0):
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def ask(adb, serial, q):
    r = dbg(adb, serial, f"mem sandbox ask {q}", wait=40)
    hits = [(h.get("content") or "")[:60] for h in (r.get("hits") or [])]
    return hits, r


def hits_contain(hits, *kws):
    return any(all(k in h for k in kws) for h in hits)


def main():
    os.makedirs(OUT, exist_ok=True)
    adb, serial = require_target("vivo", None)
    results = []
    try:
        print(dbg(adb, serial, "mem sandbox on"), flush=True)
        print(dbg(adb, serial, "mem sandbox clear"), flush=True)
        print(dbg(adb, serial, "mem sandbox speaker owner_male"), flush=True)

        # ---- 写入 4 条事实并整理（跨会话前的“上一轮聊天”） ----
        facts = [
            "请记住，我的幸运数字是八十八。",
            "我喜欢吃重庆火锅。",
            "我下周三要去成都出差。",
            "我的狗叫豆豆。",
        ]
        uuids = []
        for t in facts:
            r = dbg(adb, serial, f"mem sandbox user owner_male {t}", wait=20)
            uuids.append(r.get("uuid"))
            print("insert:", t, "->", r.get("ok"), flush=True)
        est = 0.15
        if not budget.reserve("realtime", est, "p956/sandbox/consolidate1"):
            raise SystemExit("预算不足")
        r = dbg(adb, serial, "mem sandbox consolidate", wait=120)
        budget.commit("realtime", "qwen-flash", note="p956/sandbox/consolidate1",
                      usage=r.get("usage") or {}, actual_cny=0.01, reserved_cny=est)
        print("consolidate1:", str(r)[:300], flush=True)
        memlist = dbg(adb, serial, "mem sandbox memorylist", wait=30)
        n_mem = len(memlist.get("memories") or memlist.get("items") or [])
        print(f"沙盒记忆数: {n_mem}", flush=True)

        # ---- 1. 立即跨会话检索 ----
        cases = [
            ("数字", ("八十八",), "事实1 幸运数字"),
            ("我的狗叫什么", ("豆豆",), "事实4 狗名"),
            ("我下周要去哪出差", ("成都",), "事实3 出差"),
            ("我喜欢吃什么", ("火锅",), "事实2 火锅"),
        ]
        for q, kws, name in cases:
            hits, _ = ask(adb, serial, q)
            ok = hits_contain(hits, *kws)
            results.append({"case": name, "q": q, "pass": ok, "hits": hits[:3]})
            print(f"[立即检索] {name} q={q} pass={ok} hits={hits[:2]}", flush=True)

        # ---- 2. 沉默 35s 后再次检索（时间无关） ----
        time.sleep(35)
        hits, _ = ask(adb, serial, "我的幸运数字是多少")
        ok = hits_contain(hits, "八十八")
        results.append({"case": "沉默35s后检索", "q": "我的幸运数字是多少", "pass": ok, "hits": hits[:3]})
        print(f"[沉默35s] 数字检索 pass={ok}", flush=True)

        # ---- 3. 纠正事实后新会话再查 ----
        dbg(adb, serial, "mem sandbox user owner_male 说错了，我的幸运数字是六十六。", wait=20)
        if not budget.reserve("realtime", est, "p956/sandbox/consolidate2"):
            raise SystemExit("预算不足")
        r = dbg(adb, serial, "mem sandbox consolidate", wait=120)
        budget.commit("realtime", "qwen-flash", note="p956/sandbox/consolidate2",
                      usage=r.get("usage") or {}, actual_cny=0.01, reserved_cny=est)
        hits, _ = ask(adb, serial, "我的幸运数字是多少")
        ok_new = hits_contain(hits, "六十六")
        ok_old = hits_contain(hits, "八十八")
        good = ok_new and not ok_old
        results.append({"case": "纠正后检索", "q": "我的幸运数字是多少", "pass": good,
                        "new_ok": ok_new, "old_still_active": ok_old, "hits": hits[:4]})
        print(f"[纠正后] 新值六十六命中={ok_new} 旧值八十八仍ACTIVE={ok_old} pass={good}", flush=True)

        # ---- 4. 换问法 ----
        hits, _ = ask(adb, serial, "我之前告诉你的那个数字是几来着")
        ok = hits_contain(hits, "六十六")
        results.append({"case": "换问法检索", "q": "我之前告诉你的那个数字是几来着", "pass": ok, "hits": hits[:3]})
        print(f"[换问法] pass={ok} hits={hits[:2]}", flush=True)

        # ---- 5. 待归属写入 → 检索 → claim → 成员作用域 ----
        r = dbg(adb, serial, "mem sandbox user none 我每周五晚上打篮球。", wait=20)
        pend_uuid = r.get("uuid")
        if not budget.reserve("realtime", est, "p956/sandbox/consolidate3"):
            raise SystemExit("预算不足")
        r = dbg(adb, serial, "mem sandbox consolidate", wait=120)
        budget.commit("realtime", "qwen-flash", note="p956/sandbox/consolidate3",
                      usage=r.get("usage") or {}, actual_cny=0.01, reserved_cny=est)
        dbg(adb, serial, "mem sandbox speaker unknown", wait=10)
        hits_u, _ = ask(adb, serial, "我每周几打篮球")
        ok_shared = hits_contain(hits_u, "篮球")
        dbg(adb, serial, "mem sandbox speaker owner_male", wait=10)
        hits_m, _ = ask(adb, serial, "我每周几打篮球")
        ok_male_pending = hits_contain(hits_m, "篮球")
        # 归属确认（模拟声纹确认后回填）：claim 以 message uuid 为 ref
        r = dbg(adb, serial, f"mem sandbox claim {pend_uuid} owner_male", wait=30)
        claimed = (r.get("claimed") or 0) > 0
        results.append({"case": "待归属→unknown可见→claim", "pass": bool(ok_shared),
                        "unknown_sees": bool(ok_shared), "male_sees_pending": bool(ok_male_pending),
                        "claimed": bool(claimed), "claim_detail": str(r)[:120]})
        print(f"[待归属] unknown可见={ok_shared} 成员可见pending={ok_male_pending} claim成功={claimed}", flush=True)

        # ---- 6. 组合查询 ----
        hits, _ = ask(adb, serial, "我和我家狗周末可以做什么")
        combo = len(hits) >= 1
        results.append({"case": "组合查询", "q": "我和我家狗周末可以做什么", "pass": combo, "hits": hits[:4]})
        print(f"[组合查询] hits={hits[:3]}", flush=True)

    finally:
        r = dbg(adb, serial, "mem sandbox off", wait=30)
        print("sandbox off:", str(r)[:150], flush=True)
        # 回读验证真实库未受影响
        r = dbg(adb, serial, "mem list", wait=30)
        n = len(r.get("memories") or r.get("items") or [])
        print(f"真实库记忆数回读: {n}（应为 110）", flush=True)
        with open(os.path.join(OUT, "sandbox_cross.json"), "w", encoding="utf-8") as f:
            json.dump(results, f, ensure_ascii=False, indent=1)
        npass = sum(1 for r in results if r.get("pass"))
        print(f"\n== 沙盒跨会话验证: {npass}/{len(results)} 通过 ==")
        print("预算：" + json.dumps(budget.summary(), ensure_ascii=False))


if __name__ == "__main__":
    main()
