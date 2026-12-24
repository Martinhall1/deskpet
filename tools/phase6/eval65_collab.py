"""Phase 6.5.6 模型协作策略 A/B/C 对比（真实云端 Flash + 应用内 JNI 0.6B + 隔离沙盒）。

A: Flash 直接批量理解原始聊天（不提供本地候选）
B: 本地 0.6B 提取候选（真实业务 localturnex）→ Flash 审核后落库（当前默认生产链路）
C: 模拟混合路由：本地可靠简单任务直接落库（程序守卫：单条、简单类别、无疑问/条件/遗忘、与原文有内容重叠），
   其余复杂推论/冲突/更新/关系/事件交 Flash（复用 B 的 Flash 结果，避免重复付费调用）

统一测试数据：cases30.json 中 16 条单用户消息代表性用例（覆盖姓名/称呼/偏好/位置/计划/疑问/遗忘/闲聊/否定/城市/过敏）。
另复用已有 200 条本地评测结果与 JNI30/perf65 指标做汇总参考。

用法：python tools/phase6/eval65_collab.py
"""
import json
import os
import re
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ROOT = os.path.dirname(TOOLS)
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, TOOLS)
sys.path.insert(0, HERE)
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

CASES = ["F01", "F02", "F03", "F04", "F05", "F06", "F08", "F09", "F11", "F14", "F15", "F19", "F23", "F25", "F26", "F30"]
QFLASH_IN = 0.00015
QFLASH_OUT = 0.0015


def norm(s):
    return re.sub(r"\s+", "", str(s or ""))


NEG_WORDS = ("不", "没有", "避免", "拒绝", "忌", "别再", "改掉", "不要")


def item_text(it):
    return norm(it.get("key", "")) + norm(it.get("value", "")) + norm(" ".join(it.get("tags") or [])) + norm(it.get("subject_ref", "")) + norm(it.get("object_ref", "")) + norm(it.get("label", ""))


def match_expect(it, e):
    text = item_text(it)
    for c in e.get("contains", []):
        if norm(c) not in text:
            return False
    for c in e.get("contains2", []):
        if norm(c) not in text:
            return False
    if e.get("negated") and not any(w in text for w in NEG_WORDS):
        return False
    subj = e.get("subject", "SELF")
    if subj != "SELF" and norm(subj) not in text:
        return False
    return True


def est_cost(tin, tout):
    return round(tin / 1000.0 * QFLASH_IN + tout / 1000.0 * QFLASH_OUT, 6)


def c_simple(user_text, cands):
    if len(cands) != 1:
        return False
    c = cands[0]
    if str(c.get("action", "ADD")).upper() != "ADD":
        return False
    if c.get("category") not in ("PROFILE", "PREFERENCE", "FACT"):
        return False
    t = user_text or ""
    for x in ["什么", "吗", "谁", "哪", "多少", "怎么", "是不是", "？", "?", "如果", "假如", "要是",
              "忘掉", "忘记", "记错", "说错", "假设", "准备", "打算", "计划", "分手", "结婚"]:
        if x in t:
            return False
    val = c.get("value", "") or ""
    if len(val) < 4:
        return False
    bigrams = {t[i:i + 2] for i in range(len(t) - 1) if '\u4e00' <= t[i] <= '\u9fff' and '\u4e00' <= t[i + 1] <= '\u9fff'}
    toks = set(re.findall(r"[A-Za-z0-9]{2,}", t))
    overlap = any(bg in val for bg in bigrams) or any(tok in val for tok in toks)
    return overlap


class Sb:
    def __init__(self, adb, serial):
        self.adb = adb
        self.serial = serial

    def cmd(self, c, wait=20.0):
        r = p5.debug_cmd(self.adb, self.serial, c, wait=wait)
        return r if isinstance(r, dict) else {"ok": False, "raw": str(r)[:300]}

    def sandbox(self, c, wait=20.0):
        return self.cmd("mem sandbox " + c, wait=wait)

    def memories(self):
        return (self.sandbox("memorylist", wait=12).get("memories") or [])

    def entities(self):
        return self.sandbox("entities", wait=12)

    def history(self, q):
        t0 = time.time()
        r = self.sandbox("history " + q, wait=15)
        return r, int((time.time() - t0) * 1000)


def score(case, mems, entities, ok):
    name_map = {e.get("id"): e.get("name", "") for e in (entities.get("entities") or [])}
    items = []
    owner_bad = 0
    for m in mems:
        sref = m.get("subject_ref") or ""
        if sref in name_map:
            sref = name_map[sref]
        if m.get("owner") != "owner_male":
            owner_bad += 1
        items.append({"key": "", "value": m.get("content", ""), "tags": [], "subject_ref": sref,
                      "object_ref": "", "label": "", "memory_type": m.get("type", "")})
    expects = case.get("expect") or []
    forbids = case.get("forbid") or []
    matched = set()
    exp_hits = []
    for e in expects:
        hit = None
        for idx, it in enumerate(items):
            if match_expect(it, e):
                hit = idx
                break
        exp_hits.append(hit is not None)
        if hit is not None:
            matched.add(hit)
    forbid_hit = False
    for f in forbids:
        for it in items:
            if str(f) in item_text(it):
                forbid_hit = True
                break
        if forbid_hit:
            break
    case_pass = False
    if expects:
        case_pass = all(exp_hits) and not forbid_hit and ok
    else:
        case_pass = len(items) == 0 and ok
    return {
        "ok": bool(ok), "schema_ok": bool(ok), "items": len(items), "matched": len(matched),
        "expects": len(expects), "expect_hits": sum(1 for x in exp_hits if x),
        "forbid_hit": forbid_hit, "case_pass": case_pass, "owner_bad": owner_bad,
        "wrong_write": (len(expects) == 0 and len(items) > 0),
        "empty_case": len(expects) == 0,
        "item_preview": [it["value"][:60] for it in items],
    }


def aggregate(rows, key="strategy"):
    n = len(rows)
    te = sum(r["expects"] for r in rows)
    th = sum(r["expect_hits"] for r in rows)
    ti = sum(r["items"] for r in rows)
    mi = sum(r["matched"] for r in rows)
    empty = [r for r in rows if r["empty_case"]]
    cp = sum(1 for r in rows if r["case_pass"])
    lats = sorted([r["pipeline_ms"] / 1000.0 for r in rows if r.get("pipeline_ms")])
    ql = sorted([r["query_ms"] for r in rows if r.get("query_ms") is not None])
    return {
        "cases": n,
        "struct_success_rate": round(sum(1 for r in rows if r["schema_ok"]) / max(1, n), 4),
        "recall": round(th / max(1, te), 4),
        "fact_precision": round(mi / max(1, ti), 4),
        "case_pass_rate": round(cp / max(1, n), 4),
        "empty_cases": len(empty),
        "wrong_write_empty": round(sum(1 for r in empty if r["wrong_write"]) / max(1, len(empty)), 4),
        "forbid_violations": sum(1 for r in rows if r["forbid_hit"]),
        "owner_attribution_error_items": sum(r["owner_bad"] for r in rows),
        "cloud_calls": sum(r.get("cloud_calls", 0) for r in rows),
        "cloud_tokens_in": sum(r.get("cloud_tin", 0) for r in rows),
        "cloud_tokens_out": sum(r.get("cloud_tout", 0) for r in rows),
        "cost_est_yuan": est_cost(sum(r.get("cloud_tin", 0) for r in rows), sum(r.get("cloud_tout", 0) for r in rows)),
        "pipeline_p50_s": round(lats[int(round(0.5 * (len(lats) - 1)))], 3) if lats else None,
        "pipeline_p95_s": round(lats[int(round(0.95 * (len(lats) - 1)))], 3) if lats else None,
        "query_hit_rate": round(sum(1 for r in rows if r.get("query_hit")) / max(1, sum(1 for r in rows if r.get("query_ms") is not None)), 4),
        "query_ms_p50": ql[int(round(0.5 * (len(ql) - 1)))] if ql else None,
        "query_ms_p95": ql[int(round(0.95 * (len(ql) - 1)))] if ql else None,
    }


def main():
    cases = {c["id"]: c for c in json.load(open(os.path.join(HERE, "cases30.json"), encoding="utf-8"))}
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    sb = Sb(adb, serial)
    rows_a, rows_b = [], []
    local_info = {}
    try:
        p5.debug_cmd(adb, serial, "mem local release", wait=20)
        p5.debug_cmd(adb, serial, "mem local threads 4", wait=10)
        p5.debug_cmd(adb, serial, "mem local opt 1 1 0", wait=10)
        p5.debug_cmd(adb, serial, "mem local load", wait=40)
        sb.sandbox("on", wait=15)
        # warm local model with one trivial call via engine later
        for idx, cid in enumerate(CASES):
            case = cases[cid]
            user_text = next((m["content"] for m in case["messages"] if m.get("role") == "user"), "")
            expect_token = (case.get("expect") or [{}])[0].get("contains", [""])[0] if case.get("expect") else ""
            query = expect_token if expect_token else user_text[:12]

            # ---------------- A Flash 直接理解原始聊天 ----------------
            sb.sandbox("clear", wait=15)
            sb.sandbox("speaker owner_male", wait=10)
            u = sb.sandbox("user owner_male " + user_text, wait=12)
            t0 = time.time()
            cA = sb.sandbox("consolidate", wait=90)
            wall_a = int((time.time() - t0) * 1000)
            tokA = sb.cmd("llm tokens", wait=10)
            memsA = sb.memories()
            entA = sb.entities()
            scA = score(case, memsA, entA, cA.get("ok") is True)
            qmsA = qhitA = None
            if case.get("expect"):
                hA, qwallA = sb.history(query)
                qmsA = qwallA
                qhitA = any(expect_token in (x.get("content") or "") for x in (hA.get("hits") or []))
            scA.update({"id": cid, "pipeline_ms": wall_a, "cloud_ms": cA.get("ms", wall_a),
                        "cloud_calls": tokA.get("calls", 0), "cloud_tin": tokA.get("input_tokens", 0),
                        "cloud_tout": tokA.get("output_tokens", 0), "query_ms": qmsA, "query_hit": qhitA})
            rows_a.append(scA)
            print(f"A {cid} ok={cA.get('ok')} pass={scA['case_pass']} items={scA['items']} calls={scA['cloud_calls']} "
                  f"tok={scA['cloud_tin']}/{scA['cloud_tout']} wall={wall_a}ms", flush=True)

            # ---------------- B 本地候选 -> Flash 审核 ----------------
            sb.sandbox("clear", wait=15)
            sb.sandbox("speaker owner_male", wait=10)
            ub = sb.sandbox("user owner_male " + user_text, wait=12)
            uuid = ub.get("uuid") or ""
            tl0 = time.time()
            sb.sandbox(f"localturnex {uuid} owner_male {user_text}", wait=12)
            local_ms = None
            cands = []
            deadline = time.time() + 25
            while time.time() < deadline:
                time.sleep(0.25)
                dm = sb.cmd("mem decisions " + uuid, wait=10)
                st = dm.get("state") or ""
                cands = dm.get("candidate_list") or []
                if st in ("CANDIDATES", "NO_CANDIDATE", "WAIT_CLOUD", "FAILED_RETRY", "SKIPPED"):
                    local_ms = dm.get("local_latency_ms") or int((time.time() - tl0) * 1000)
                    if st == "CANDIDATES" or st == "NO_CANDIDATE":
                        break
            local_wait = int((time.time() - tl0) * 1000)
            if not local_ms:
                local_ms = local_wait
            local_info[cid] = {"local_ms": local_ms, "local_wait_ms": local_wait, "cands": cands}
            t1 = time.time()
            cB = sb.sandbox("consolidate", wait=90)
            wall_b_cloud = int((time.time() - t1) * 1000)
            tokB = sb.cmd("llm tokens", wait=10)
            memsB = sb.memories()
            entB = sb.entities()
            scB = score(case, memsB, entB, cB.get("ok") is True)
            qmsB = qhitB = None
            if case.get("expect"):
                hB, qwallB = sb.history(query)
                qmsB = qwallB
                qhitB = any(expect_token in (x.get("content") or "") for x in (hB.get("hits") or []))
            scB.update({"id": cid, "pipeline_ms": local_wait + wall_b_cloud, "local_ms": local_ms,
                        "cloud_ms": cB.get("ms", wall_b_cloud), "cloud_calls": tokB.get("calls", 0),
                        "cloud_tin": tokB.get("input_tokens", 0), "cloud_tout": tokB.get("output_tokens", 0),
                        "query_ms": qmsB, "query_hit": qhitB, "local_candidates": len(cands)})
            rows_b.append(scB)
            print(f"B {cid} local={local_ms}ms cands={len(cands)} ok={cB.get('ok')} pass={scB['case_pass']} items={scB['items']} "
                  f"calls={scB['cloud_calls']} tok={scB['cloud_tin']}/{scB['cloud_tout']} wall={scB['pipeline_ms']}ms", flush=True)

        # ---------------- C 混合路由模拟 ----------------
        rows_c = []
        for cid in CASES:
            case = cases[cid]
            user_text = next((m["content"] for m in case["messages"] if m.get("role") == "user"), "")
            expect_token = (case.get("expect") or [{}])[0].get("contains", [""])[0] if case.get("expect") else ""
            query = expect_token if expect_token else user_text[:12]
            li = local_info[cid]
            cands = li["cands"]
            simple = c_simple(user_text, cands)
            if simple:
                c = cands[0]
                sb.sandbox("clear", wait=15)
                sb.sandbox("speaker owner_male", wait=10)
                u = sb.sandbox("user owner_male " + user_text, wait=12)
                uuid = u.get("uuid") or ""
                dec = {
                    "action": "ADD", "category": c.get("category", "FACT"), "subject_ref": "SELF",
                    "predicate": c.get("key", ""), "key": c.get("key", ""), "value": c.get("value", ""),
                    "evidence_type": "USER_STATED", "source_msg_id": uuid, "confidence": 0.55, "importance": 0.55,
                }
                aj = json.dumps(dec, ensure_ascii=False, separators=(",", ":"))
                t0 = time.time()
                ap = sb.sandbox(f"apply owner_male {aj}", wait=20)
                apply_ms = int((time.time() - t0) * 1000)
                memsC = sb.memories()
                entC = sb.entities()
                okC = (ap.get("created", 0) + ap.get("updated", 0) + ap.get("linked", 0)) >= 1
                scC = score(case, memsC, entC, okC)
                qmsC = qhitC = None
                if case.get("expect"):
                    hC, qwallC = sb.history(query)
                    qmsC = qwallC
                    qhitC = any(expect_token in (x.get("content") or "") for x in (hC.get("hits") or []))
                scC.update({"id": cid, "route": "local_direct", "pipeline_ms": li["local_ms"] + apply_ms,
                            "local_ms": li["local_ms"], "cloud_ms": 0, "cloud_calls": 0,
                            "cloud_tin": 0, "cloud_tout": 0, "query_ms": qmsC, "query_hit": qhitC})
                rows_c.append(scC)
                print(f"C {cid} route=local_direct pass={scC['case_pass']} items={scC['items']} local={li['local_ms']}ms", flush=True)
            else:
                b = next(r for r in rows_b if r["id"] == cid)
                scC = dict(b)
                scC["route"] = "cloud_flash"
                rows_c.append(scC)
                print(f"C {cid} route=cloud_flash pass={scC['case_pass']}", flush=True)

        summary = {
            "cases": CASES,
            "A_flash_direct": aggregate(rows_a),
            "B_local_candidates_flash_review": aggregate(rows_b),
            "C_hybrid_routing": aggregate(rows_c),
            "local_component": {
                "jni30_from_results": "tools/phase6/results/jni30.json",
                "jni_local_ms_p50": round(sorted([local_info[c]["local_ms"] for c in CASES])[len(CASES) // 2], 1),
                "local_candidates_total": sum(len(local_info[c]["cands"]) for c in CASES),
                "simple_routed_cases": sum(1 for c in CASES if c_simple(next((m["content"] for m in cases[c]["messages"] if m.get("role") == "user"), ""), local_info[c]["cands"])),
                "detailed": {c: {"local_ms": local_info[c]["local_ms"], "candidates": len(local_info[c]["cands"])} for c in CASES},
            },
            "details": {"A": rows_a, "B": rows_b, "C": rows_c},
        }
        print("\n=== SUMMARY ===")
        print(json.dumps({k: v for k, v in summary.items() if k != "details"}, ensure_ascii=False, indent=1))
        out = os.path.join(HERE, "results", "collab65.json")
        json.dump(summary, open(out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        print("saved", out, flush=True)
    finally:
        try:
            sb.sandbox("off", wait=15)
        except Exception:
            pass


if __name__ == "__main__":
    main()
