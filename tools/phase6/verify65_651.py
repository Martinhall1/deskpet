"""Phase 6.5.1 确定性缺陷与一致性验证（隔离沙盒 SQLite，vivo 真机）。

覆盖：
- A MemoryRules：不再用语义正则直接新增/删除/修改记忆；疑问/质疑不改删已有记忆；
- B resolveQuery：关系起点/终点/方向/时间/当前成员范围；自己/配偶/朋友/朋友配偶；历史关系；
- C 一致性：修改/删除/合并/回滚/并发写入后事实、画像、关系、别名、版本、索引、来源一致。

用法：python tools/phase6/verify65_651.py [--target vivo]
"""
import json
import os
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append({"name": name, "pass": bool(cond), "detail": str(detail)[:400]})
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else " | " + str(detail)[:300]), flush=True)
    return bool(cond)


class Sb:
    def __init__(self, adb, serial):
        self.adb = adb
        self.serial = serial

    def cmd(self, c, wait=15.0):
        r = p5.debug_cmd(self.adb, self.serial, c, wait=wait)
        return r if isinstance(r, dict) else {"ok": False, "raw": str(r)[:300]}

    def sandbox(self, c, wait=15.0):
        return self.cmd("mem sandbox " + c, wait=wait)

    def apply(self, owner, decision, origin="test"):
        compact = json.dumps(decision, ensure_ascii=False, separators=(",", ":"))
        return self.sandbox(f"apply {owner} {compact}", wait=20)

    def entities(self):
        return self.sandbox("entities", wait=15)

    def history(self, q):
        return self.sandbox("history " + q, wait=15)

    def memories(self):
        return self.sandbox("memorylist", wait=12)

    def consistency(self):
        return self.sandbox("consistency", wait=15)

    def ask(self, q):
        return self.sandbox("ask " + q, wait=15)


def main():
    target = "vivo"
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    adb, serial = require_target(target, None)
    p5.ensure_app(adb, serial)
    sb = Sb(adb, serial)
    try:
        sb.sandbox("on", wait=15)
        sb.sandbox("clear", wait=15)
        sb.sandbox("speaker owner_male", wait=10)

        # ---------------- A MemoryRules ----------------
        r = sb.apply("owner_male", {
            "action": "ADD", "category": "PROFILE", "subject_ref": "SELF", "key": "姓名",
            "predicate": "name", "value": "用户的名字是安德", "evidence_type": "USER_STATED",
            "importance": 0.9, "confidence": 0.9,
        })
        check("A0 seed memory created", (r.get("created") or 0) >= 1, r)
        for q in ["你是不是记错了", "你说错了吧", "你记得我叫什么吗", "你记得我老婆叫什么吗", "你记得我喜欢喝咖啡吗"]:
            rr = sb.sandbox("say " + q, wait=12)
            check(f"A1 say no-op: {q}", rr.get("model_required") is True and (rr.get("actions") or []) == [], rr)
        mems = sb.memories()
        items = mems.get("memories") or []
        check("A2 existing memory preserved", len(items) == 1 and "安德" in (items[0].get("content") or ""), mems)
        cons = sb.consistency()
        check("A3 consistency after say", cons.get("total") == 0, cons)

        # ---------------- B resolveQuery ----------------
        sb.sandbox("clear", wait=15)
        sb.sandbox("speaker owner_male", wait=10)
        seed = [
            {"action": "LINK", "category": "RELATION", "subject_ref": "SELF", "predicate": "GIRLFRIEND",
             "object_ref": "小雨", "label": "女朋友", "value": "用户的女朋友是小雨", "evidence_type": "USER_STATED"},
            {"action": "LINK", "category": "RELATION", "subject_ref": "阿强", "predicate": "GIRLFRIEND",
             "object_ref": "小丽", "label": "女朋友", "value": "阿强的女朋友是小丽", "evidence_type": "USER_STATED"},
            {"action": "LINK", "category": "RELATION", "subject_ref": "SELF", "predicate": "FRIEND",
             "object_ref": "大伟", "label": "朋友", "value": "用户的朋友是大伟", "evidence_type": "USER_STATED"},
            {"action": "LINK", "category": "RELATION", "subject_ref": "大伟", "predicate": "SPOUSE",
             "object_ref": "小芳", "label": "老婆", "value": "大伟的老婆是小芳", "evidence_type": "USER_STATED"},
            {"action": "LINK", "category": "RELATION", "subject_ref": "SELF", "predicate": "FRIEND",
             "object_ref": "小刚", "label": "朋友", "value": "用户的朋友是小刚", "evidence_type": "USER_STATED"},
            {"action": "LINK", "category": "RELATION", "subject_ref": "小刚", "predicate": "SPOUSE",
             "object_ref": "小美", "label": "老婆", "value": "小刚的老婆是小美", "evidence_type": "USER_STATED"},
        ]
        for d in seed:
            rr = sb.apply("owner_male", d)
            check("B0 seed link " + d["subject_ref"] + "->" + d["object_ref"], (rr.get("linked") or 0) >= 1 or (rr.get("updated") or 0) >= 1, rr)

        def hi(q):
            h = sb.history(q)
            return h, set(h.get("current_targets") or []), set(h.get("history_targets") or []), bool(h.get("historical"))

        h, cur, hist, _ = hi("我女朋友叫什么")
        check("B1 我女朋友 only 小雨 (from/to filter)", cur == {"小雨"}, h)
        h, cur, hist, _ = hi("阿强的女朋友叫什么")
        check("B2 阿强的女朋友 only 小丽", cur == {"小丽"}, h)
        h, cur, hist, _ = hi("大伟的老婆叫什么")
        check("B3 大伟的老婆 only 小芳", cur == {"小芳"}, h)
        h, cur, hist, _ = hi("我朋友的老婆叫什么")
        check("B4 我朋友的老婆 multi-hop", cur == {"小芳", "小美"}, h)

        # 关系变化：女朋友 -> 老婆（同一实体，保留历史）
        rr = sb.apply("owner_male", {
            "action": "LINK", "category": "RELATION", "subject_ref": "SELF", "predicate": "SPOUSE",
            "object_ref": "小雨", "label": "老婆", "value": "用户的老婆是小雨", "evidence_type": "USER_STATED",
        })
        check("B5 女朋友->老婆 linked", (rr.get("linked") or 0) + (rr.get("updated") or 0) >= 1, rr)
        h, cur, hist, _ = hi("我老婆叫什么")
        check("B6 我老婆 only 小雨", cur == {"小雨"}, h)
        h, cur, hist, _ = hi("我以前的女朋友叫什么")
        check("B7 以前的女朋友 history 小雨", hist == {"小雨"} and h.get("historical") is True, h)
        h, cur, hist, _ = hi("前女友叫什么")
        check("B8 前女友 history 小雨", hist == {"小雨"} and h.get("historical") is True, h)
        h, cur, hist, _ = hi("我老婆以前喜欢什么")
        check("B9 我老婆以前(属性历史) 仍是当前人物 小雨", cur == {"小雨"} and hist == set() and h.get("historical") is True, h)
        h, cur, hist, _ = hi("小雨的老公叫什么")
        check("B10 反向查询 小雨的老公=用户", "用户" in cur, h)
        cons = sb.consistency()
        check("B11 consistency after relations", cons.get("total") == 0, cons)

        # ---------------- C 一致性 ----------------
        sb.sandbox("clear", wait=15)
        sb.sandbox("speaker owner_male", wait=10)
        r = sb.apply("owner_male", {
            "action": "ADD", "category": "PROFILE", "subject_ref": "SELF", "key": "姓名",
            "predicate": "name", "value": "用户的名字是安德", "evidence_type": "USER_STATED", "confidence": 0.9,
        })
        check("C0 add name 安德", (r.get("created") or 0) == 1, r)
        ask = sb.ask("我叫什么")
        check("C1 profile 姓名=安德", (ask.get("profile") or {}).get("姓名") == "安德", ask)
        r = sb.apply("owner_male", {
            "action": "ADD", "category": "PROFILE", "subject_ref": "SELF", "key": "姓名",
            "predicate": "name", "value": "用户的名字是小德", "evidence_type": "USER_STATED", "confidence": 0.9,
        })
        mems = sb.memories().get("memories") or []
        names = [m.get("content") for m in mems if "的名字是" in (m.get("content") or "")]
        ask = sb.ask("我叫什么")
        cons = sb.consistency()
        check("C2 functional supersede only 小德 active", names == ["用户的名字是小德"], mems)
        check("C3 profile synced to 小德", (ask.get("profile") or {}).get("姓名") == "小德", ask)
        check("C4 consistency after supersede", cons.get("total") == 0, cons)
        target_id = next((m["id"] for m in mems if m.get("content") == "用户的名字是小德"), "")
        fr = sb.sandbox("forgetid " + target_id, wait=12)
        mems2 = sb.memories().get("memories") or []
        ask2 = sb.ask("我叫什么")
        cons = sb.consistency()
        vers = sb.sandbox("versions " + target_id, wait=12)
        check("C5 forget memory", (fr.get("forgotten") or 0) == 1, fr)
        check("C6 deleted memory not active", all(m.get("id") != target_id for m in mems2), mems2)
        check("C7 deleted memory profile cleaned", "姓名" not in (ask2.get("profile") or {}), ask2)
        check("C8 consistency after delete", cons.get("total") == 0, cons)
        check("C9 forget version recorded", any(v.get("op") == "forget" for v in (vers.get("versions") or [])), vers)

        # 实体合并/回滚一致性（含记忆/别名/关系/推论/方向）
        r1 = sb.apply("owner_male", {
            "action": "ADD", "category": "FACT", "subject_ref": "小明", "predicate": "likes",
            "value": "小明喜欢篮球", "evidence_type": "USER_STATED", "confidence": 0.9,
        })
        r2 = sb.apply("owner_male", {
            "action": "ADD", "category": "FACT", "subject_ref": "明明", "predicate": "likes",
            "value": "明明喜欢足球", "evidence_type": "USER_STATED", "confidence": 0.9,
        })
        ents = (sb.entities().get("entities") or [])
        xm = next((e["id"] for e in ents if e.get("name") == "小明"), "")
        mm = next((e["id"] for e in ents if e.get("name") == "明明"), "")
        check("C10 entities created", bool(xm) and bool(mm) and xm != mm, ents)
        ri = sb.apply("owner_male", {
            "action": "ADD", "category": "FACT", "subject_ref": mm, "object_ref": xm,
            "value": "明明可能喜欢运动", "evidence_type": "INFERRED", "confidence": 0.5,
        })
        rl = sb.apply("owner_male", {
            "action": "LINK", "category": "RELATION", "subject_ref": xm, "predicate": "FRIEND",
            "object_ref": mm, "label": "朋友", "value": "小明和明明是朋友", "evidence_type": "USER_STATED",
        })
        check("C11 inference/link seeded", (ri.get("inferred") or 0) == 1 and ((rl.get("linked") or 0) + (rl.get("updated") or 0) >= 1), {"inf": ri, "link": rl})
        rm = sb.apply("owner_male", {
            "action": "MERGE", "category": "RELATION", "subject_ref": mm, "target_entity_id": xm,
            "evidence_type": "USER_STATED",
        })
        mid = ((rm.get("results") or [{}])[0]).get("merge_id") or ""
        ents_after = sb.entities()
        merges = ents_after.get("merges") or []
        infs = ents_after.get("inferences") or []
        rels = ents_after.get("relations") or []
        cons = sb.consistency()
        check("C12 merge ok with moved counts", bool(mid) and merges and merges[0].get("moved_memories", 0) >= 1
              and merges[0].get("moved_aliases", 0) >= 1 and merges[0].get("moved_relations", 0) >= 1
              and merges[0].get("moved_inferences", 0) >= 1,
              {"res": rm, "merges": merges})
        xm_alias = [a.get("alias") for a in (next((e for e in ents_after.get("entities") or [] if e["id"] == xm), {}) or {}).get("aliases", [])]
        check("C13 merged alias & inference moved", "明明" in xm_alias and any(i.get("subject_ref") == xm for i in infs),
              {"aliases": xm_alias, "infs": infs})
        self_rels = [x for x in rels if x.get("from") == xm and x.get("to") == xm]
        check("C14 merged self-loop relation ended", all(x.get("status") == "ENDED" for x in self_rels) and len(self_rels) >= 1, rels)
        check("C15 consistency after merge", cons.get("total") == 0, cons)
        rr = sb.sandbox("restoremerge " + mid, wait=15)
        ents_rest = sb.entities()
        xm_e = next((e for e in ents_rest.get("entities") or [] if e["id"] == xm), {}) or {}
        xm_alias2 = [a.get("alias") for a in xm_e.get("aliases", [])]
        infs2 = ents_rest.get("inferences") or []
        rels2 = ents_rest.get("relations") or []
        cons2 = sb.consistency()
        check("C16 restore ok", rr.get("ok") is True, rr)
        check("C17 restored entity & alias cleaned", any(e.get("name") == "明明" for e in ents_rest.get("entities") or [])
              and "明明" not in xm_alias2, {"entities": ents_rest.get("entities"), "aliases": xm_alias2})
        check("C18 restored inference & relation", any(i.get("subject_ref") == mm for i in infs2)
              and any(x.get("from") == xm and x.get("to") == mm and x.get("status") == "ACTIVE" for x in rels2),
              {"infs": infs2, "rels": rels2})
        check("C19 consistency after restore", cons2.get("total") == 0, cons2)

        # 并发写入一致性
        rc = sb.sandbox("racetest 8", wait=40)
        check("C20 concurrent functional writes", rc.get("ok") is True and rc.get("consistency_total") == 0, rc)
    finally:
        try:
            sb.sandbox("off", wait=15)
        except Exception:
            pass
    passed = sum(1 for r in RESULTS if r["pass"])
    print(f"\n=== verify65_651: {passed}/{len(RESULTS)} PASS ===", flush=True)
    fails = [r for r in RESULTS if not r["pass"]]
    if fails:
        print("FAILED:", json.dumps(fails, ensure_ascii=False)[:2000], flush=True)
    sys.exit(0 if not fails else 1)


if __name__ == "__main__":
    main()
