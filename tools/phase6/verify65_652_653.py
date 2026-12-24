"""Phase 6.5.2 即时/持续记忆 + 6.5.3 身份与实体关系验证（隔离沙盒，vivo 真机）。

6.5.2：单条重要信息未整理跨会话/重启可回忆（姓名/女友姓名/物品位置/近期计划）、候选不直接当事实、
       工具即时保存、工具已保存避免重复提取、模型失败保留待处理并恢复。
6.5.3：未知身份自然姓名建立临时成员档案、双未知说话人画像隔离不互相覆盖/丢失、迟到声纹按来源归属
       且不串人、双人交替个人偏好隔离、家庭共享记忆、成员姓名自然填充。

用法：python tools/phase6/verify65_652_653.py [--target vivo]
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
    RESULTS.append({"name": name, "pass": bool(cond), "detail": str(detail)[:500]})
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else " | " + str(detail)[:350]), flush=True)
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

    def speaker(self, owner):
        return self.sandbox("speaker " + owner)

    def user(self, owner, text):
        return self.sandbox("user " + owner + " " + text)

    def apply(self, owner, decision):
        compact = json.dumps(decision, ensure_ascii=False, separators=(",", ":"))
        return self.sandbox(f"apply {owner} {compact}", wait=20)

    def ask(self, q):
        return self.sandbox("ask " + q, wait=15)

    def answer(self, q):
        return self.sandbox("answer " + q, wait=60)

    def history(self, q):
        return self.sandbox("history " + q, wait=15)

    def memories(self):
        return self.sandbox("memorylist", wait=12)

    def members(self):
        return self.sandbox("members", wait=12)

    def consistency(self):
        return self.sandbox("consistency", wait=15)

    def consolidate(self):
        return self.sandbox("consolidate", wait=90)


def restart_app(adb, serial):
    p5.run([adb, "-s", serial, "shell", "am", "force-stop", "com.deskpet.eyes"], timeout=30)
    time.sleep(1.5)
    p5.ensure_app(adb, serial)
    time.sleep(2.5)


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
        sb.speaker("owner_male")

        # ---------------- 6.5.2 单条重要信息即时回忆 ----------------
        u = sb.user("owner_male", "我叫安德")
        check("A1 user msg persisted with uuid", bool(u.get("uuid")), u)
        a = sb.ask("我叫什么")
        check("A2 pending recall ctx has raw msg (no consolidate)", "待整理" in (a.get("ctx") or "") and "我叫安德" in (a.get("ctx") or ""), a)
        mems = sb.memories().get("memories") or []
        check("A3 pending msg not confirmed as long-term fact", len(mems) == 0, mems)
        ans = sb.answer("我叫什么")
        check("A4 reopen answer name 安德", "安德" in (ans.get("answer") or ""), ans)

        restart_app(adb, serial)
        sb.speaker("owner_male")
        a2 = sb.ask("我叫什么")
        check("A5 after restart pending recall still available", "我叫安德" in (a2.get("ctx") or ""), a2)
        ans2 = sb.answer("我叫什么")
        check("A6 after restart answer name 安德", "安德" in (ans2.get("answer") or ""), ans2)

        # 女友姓名 / 物品位置 / 近期计划
        sb.sandbox("clear", wait=15)
        sb.speaker("owner_male")
        sb.user("owner_male", "我女朋友叫小雨")
        ans = sb.answer("我女朋友叫什么名字")
        check("A7 girlfriend name recall", "小雨" in (ans.get("answer") or ""), ans)

        sb.sandbox("clear", wait=15)
        sb.speaker("owner_male")
        sb.user("owner_male", "我的钥匙放在客厅抽屉里了")
        ans = sb.answer("我的钥匙放在哪里")
        check("A8 item location recall", ("抽屉" in (ans.get("answer") or "")) or ("客厅" in (ans.get("answer") or "")), ans)

        sb.sandbox("clear", wait=15)
        sb.speaker("owner_male")
        sb.user("owner_male", "我下周三要去北京出差")
        ans = sb.answer("我最近有什么计划")
        check("A9 recent plan recall", ("北京" in (ans.get("answer") or "")) or ("出差" in (ans.get("answer") or "")), ans)

        # 工具即时保存（明确记忆/重要自我介绍）+ 疑问不保存
        sb.sandbox("clear", wait=15)
        sb.speaker("owner_male")
        r = sb.cmd('tool save_memory {"content":"我叫安德","type":"BASIC_INFO"}', wait=15)
        check("A10 tool save explicit self-intro immediate", r.get("ok") is True and r.get("status") == "created", r)
        ask = sb.ask("我叫什么")
        check("A11 tool saved updates profile", (ask.get("profile") or {}).get("姓名") == "安德", ask)
        rq = sb.cmd('tool save_memory {"content":"你记得我叫什么吗"}', wait=15)
        check("A12 tool rejects question as fact", rq.get("ok") is False, rq)

        # 工具/模型已保存的信息参与整理时不重复提取
        sb.sandbox("clear", wait=15)
        sb.speaker("owner_male")
        um = sb.user("owner_male", "记住我叫安德")
        uid = um.get("uuid") or ""
        r = sb.apply("owner_male", {
            "action": "ADD", "category": "PROFILE", "subject_ref": "SELF", "key": "姓名",
            "predicate": "name", "value": "用户的名字是安德", "evidence_type": "USER_STATED",
            "source_msg_id": uid, "confidence": 0.9,
        })
        check("A13 seed saved-from-source memory", (r.get("created") or 0) == 1, r)
        cons = sb.consolidate()
        mems = sb.memories().get("memories") or []
        names = [m.get("content") for m in mems if "的名字是" in (m.get("content") or "")]
        check("A14 consolidate no duplicate extraction", cons.get("ok") is True and len(names) == 1, {"cons": cons, "names": names})

        # 模型失败保留待处理，恢复后继续
        sb.sandbox("clear", wait=15)
        sb.speaker("owner_male")
        sb.user("owner_male", "我下周三要去上海出差")
        f1 = sb.cmd("llm fail on", wait=10)
        c1 = sb.consolidate()
        a3 = sb.ask("我最近有什么计划")
        check("A15 model failure keeps pending", c1.get("ok") is False and c1.get("reason") == "model_failed"
              and "上海" in (a3.get("ctx") or ""), {"fail": f1, "cons": c1, "ctx": (a3.get("ctx") or "")[:200]})
        sb.cmd("llm fail off", wait=10)
        c2 = sb.consolidate()
        h = sb.history("上海出差")
        hit_text = " ".join(x.get("content", "") for x in (h.get("hits") or []))
        check("A16 recovery consolidates pending", c2.get("ok") is True and c2.get("pending_left", 1) == 0
              and (("上海" in hit_text) or ("出差" in hit_text)), {"cons": c2, "hits": h.get("hits")})

        # ---------------- 6.5.3 身份与实体关系 ----------------
        # 双未知说话人：姓名介绍分别建立临时档案与待归属画像，不互相覆盖；迟到声纹分别归属且不串人
        sb.sandbox("clear", wait=15)
        sb.speaker("unknown")
        ua = sb.user("none", "我叫安德")
        ub = sb.user("none", "我叫小丽")
        uid_a, uid_b = ua.get("uuid") or "", ub.get("uuid") or ""
        ra = sb.apply("owner_male", {
            "action": "ADD", "category": "PROFILE", "subject_ref": "SELF", "key": "姓名",
            "predicate": "name", "value": "用户的名字是安德", "evidence_type": "USER_STATED",
            "source_msg_id": uid_a, "confidence": 0.9,
        })
        rb = sb.apply("owner_male", {
            "action": "ADD", "category": "PROFILE", "subject_ref": "SELF", "key": "姓名",
            "predicate": "name", "value": "用户的名字是小丽", "evidence_type": "USER_STATED",
            "source_msg_id": uid_b, "confidence": 0.9,
        })
        m1 = sb.members()
        temps = m1.get("temps") or []
        tnames = {t.get("name") for t in temps}
        rsa = (ra.get("results") or [{}])[0]
        rsb = (rb.get("results") or [{}])[0]
        check("B1 two unknown speakers create two temp profiles",
              rsa.get("owner_pending") is True and rsb.get("owner_pending") is True
              and {"安德", "小丽"}.issubset(tnames), {"ra": rsa, "rb": rsb, "temps": temps})
        # 声纹迟到：分别按来源归属
        ca = sb.sandbox(f"claim {uid_a} owner_male", wait=15)
        cb = sb.sandbox(f"claim {uid_b} owner_female", wait=15)
        ms = sb.members()
        members = {m.get("speaker_id"): m for m in (ms.get("members") or [])}
        check("B2 late voiceprint claims to corresponding members", (ca.get("claimed") or 0) >= 1 and (cb.get("claimed") or 0) >= 1
              and members.get("owner_male", {}).get("name") == "安德" and members.get("owner_female", {}).get("name") == "小丽",
              {"ca": ca, "cb": cb, "members": ms})
        sb.speaker("owner_male")
        am = sb.ask("我叫什么")
        mm = sb.memories().get("memories") or []
        check("B3 owner_male profile only 安德", (am.get("profile") or {}).get("姓名") == "安德"
              and any("安德" in (m.get("content") or "") for m in mm)
              and not any("小丽" in (m.get("content") or "") for m in mm), {"ask": am, "mems": mm})
        check("B4 owner_male self entity rewritten (not self:shared)",
              any(m.get("subject_ref") == "self:owner_male" for m in mm), mm)
        sb.speaker("owner_female")
        af = sb.ask("我叫什么")
        mf = sb.memories().get("memories") or []
        check("B5 owner_female profile only 小丽", (af.get("profile") or {}).get("姓名") == "小丽"
              and any("小丽" in (m.get("content") or "") for m in mf)
              and not any("安德" in (m.get("content") or "") for m in mf), {"ask": af, "mems": mf})
        check("B6 consistency after two-member claim", sb.consistency().get("total") == 0, sb.consistency())

        # 双人交替聊天：个人偏好隔离 + 家庭共享
        sb.sandbox("clear", wait=15)
        sb.speaker("owner_male")
        um = sb.user("owner_male", "我喜欢喝咖啡")
        uf = sb.user("owner_female", "我喜欢喝茶")
        r1 = sb.apply("owner_male", {
            "action": "ADD", "category": "PREFERENCE", "subject_ref": "SELF", "predicate": "likes",
            "value": "用户喜欢喝咖啡", "evidence_type": "USER_STATED", "source_msg_id": um.get("uuid"), "confidence": 0.9,
        })
        r2 = sb.apply("owner_male", {
            "action": "ADD", "category": "PREFERENCE", "subject_ref": "SELF", "predicate": "likes",
            "value": "用户喜欢喝茶", "evidence_type": "USER_STATED", "source_msg_id": uf.get("uuid"), "confidence": 0.9,
        })
        # 家庭共享：两名成员共同讨论
        um2 = sb.user("owner_male", "我们家下个月去云南旅行")
        uf2 = sb.user("owner_female", "好呀我们一起去")
        r3 = sb.apply("owner_male", {
            "action": "ADD", "category": "PLAN", "subject_ref": "SELF", "predicate": "travel_plan",
            "value": "全家下个月去云南旅行", "evidence_type": "USER_STATED",
            "source_message_ids": [um2.get("uuid"), uf2.get("uuid")], "confidence": 0.85,
        })
        check("B7 two-person decisions written", (r1.get("created") or 0) == 1 and (r2.get("created") or 0) == 1
              and (r3.get("created") or 0) == 1, {"r1": r1, "r2": r2, "r3": r3})
        sb.speaker("owner_male")
        hm = sb.memories().get("memories") or []
        sb.speaker("owner_female")
        hf = sb.memories().get("memories") or []
        mem_m = [m.get("content") for m in hm]
        mem_f = [m.get("content") for m in hf]
        check("B8 personal preference isolated", any("咖啡" in c for c in mem_m) and not any("茶" in c for c in mem_m)
              and any("喝茶" in c for c in mem_f) and not any("咖啡" in c for c in mem_f), {"male": mem_m, "female": mem_f})
        hm2 = sb.memories().get("memories") or []
        vis = [m.get("visibility") for m in hm2 if "云南" in (m.get("content") or "")]
        check("B9 shared memory visible to both", any("云南" in c for c in mem_m) and any("云南" in c for c in mem_f)
              and "HOUSEHOLD_SHARED" in vis, {"male": mem_m, "female": mem_f, "vis": vis})
        sb.speaker("owner_male")
        hq = sb.history("云南旅行")
        hits = " ".join(x.get("content", "") for x in (hq.get("hits") or []))
        check("B10 shared memory retrievable", "云南" in hits, hq)
        check("B11 consistency after alternating chat", sb.consistency().get("total") == 0, sb.consistency())
    finally:
        try:
            sb.cmd("llm fail off", wait=8)
        except Exception:
            pass
        try:
            sb.sandbox("off", wait=15)
        except Exception:
            pass
    passed = sum(1 for r in RESULTS if r["pass"])
    print(f"\n=== verify65_652_653: {passed}/{len(RESULTS)} PASS ===", flush=True)
    fails = [r for r in RESULTS if not r["pass"]]
    if fails:
        print("FAILED:", json.dumps(fails, ensure_ascii=False)[:2500], flush=True)
    sys.exit(0 if not fails else 1)


if __name__ == "__main__":
    main()
