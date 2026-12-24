"""Phase 6.4 真实模型业务验收（隔离沙盒数据库，vivo 真机优先）。

特点（对应任务要求）：
- 自然语言输入 → 沙盒 messages 表（真实 uuid + 说话人）→ MemoryConsolidator（云端 Flash，18 条原则 + 数据契约）
  → MemoryDecisionWriter（程序校验/绑定/落库）→ MemorySearch2/ContextBuilder 检索 → 真实模型回答；
- 不直接注入预期决策；不修改真实数据库；沙盒开始/结束自动备份恢复共享偏好；
- 模拟测试 / 模型测试 / 真人测试分别记录：本脚本 = 真实模型集成测试（非真人、非 Mock）。
- 每个验收场景可单独运行：--only A,B,... ；全部运行会产生少量云端费用（预估 < 0.05 元）。

用法：python tools/phase6/accept64.py [--target vivo] [--only A,B,C]
"""
import json
import os
import re
import sys
import threading
import time
import urllib.request

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ROOT = os.path.dirname(TOOLS)
sys.path.insert(0, TOOLS)
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

RESULTS = []
ANSWERS = []


def check(sc, name, cond, detail=""):
    RESULTS.append({"scenario": sc, "name": name, "pass": bool(cond), "detail": str(detail)[:400]})
    print(("PASS " if cond else "FAIL ") + f"[{sc}] " + name + ("" if cond else " | " + str(detail)[:300]), flush=True)
    return bool(cond)


def norm(s):
    return re.sub(r"\s+", "", str(s or ""))


class Sb:
    def __init__(self, adb, serial):
        self.adb = adb
        self.serial = serial

    def cmd(self, c, wait=10.0):
        r = p5.debug_cmd(self.adb, self.serial, c, wait=wait)
        return r if isinstance(r, dict) else {"ok": False, "raw": str(r)[:200]}

    def sandbox(self, c, wait=10.0):
        return self.cmd("mem sandbox " + c, wait=wait)

    def speaker(self, owner):
        return self.sandbox("speaker " + owner)

    def user(self, owner, text):
        return self.sandbox("user " + owner + " " + text)

    def consolidate(self):
        return self.sandbox("consolidate", wait=90)

    def ask(self, q):
        return self.sandbox("ask " + q, wait=15)

    def history(self, q):
        return self.sandbox("history " + q, wait=15)

    def entities(self):
        return self.sandbox("entities", wait=15)

    def events(self):
        return self.sandbox("events", wait=15)

    def memories(self):
        return self.sandbox("memorylist", wait=12)

    def answer(self, q):
        r = self.sandbox("answer " + q, wait=60)
        ANSWERS.append({"q": q, "answer": (r.get("answer") or "")[:300], "ok": r.get("ok"), "model": r.get("model")})
        return r


def hits_text(ask_res):
    return " ".join(h.get("content", "") for h in (ask_res.get("hits") or []))


def all_text(ask_res):
    return hits_text(ask_res) + " " + (ask_res.get("ctx") or "")


def start_scenario(sb, adb, serial, name):
    r = sb.sandbox("clear", wait=15)
    sb.speaker("owner_male")
    ok = r.get("ok") is True
    print(f"\n=== {name} clear={ok} ===", flush=True)
    return ok


def restart_app(adb, serial):
    p5.run([adb, "-s", serial, "shell", "am", "force-stop", "com.deskpet.eyes"], timeout=30)
    time.sleep(1.5)
    p5.ensure_app(adb, serial)
    time.sleep(2.5)


def consolidate_ok(sb, sc, tag):
    c = sb.consolidate()
    ok = c.get("ok") is True
    print(f"  consolidate {tag}: ok={ok} kept={c.get('kept')} decisions={c.get('decisions')} ms={c.get('ms')} "
          f"reason={c.get('reason')} failed={((c.get('apply') or {}).get('failed'))}", flush=True)
    dd = c.get("decisions_detail") or []
    if dd:
        print("  decisions:", json.dumps(dd, ensure_ascii=False), flush=True)
    if not ok:
        print("  consolidate detail:", json.dumps(c, ensure_ascii=False)[:600], flush=True)
    return c


# ---------------- A 人物关系演变 ----------------
def scenario_a(sb, adb, serial):
    sc = "A"
    start_scenario(sb, adb, serial, "A 人物关系演变")
    for t in ["我女朋友叫小雨", "小雨喜欢吃火锅", "小雨的生日是8月15日"]:
        sb.user("owner_male", t)
    c1 = consolidate_ok(sb, sc, "A1")
    check(sc, "A0 第1步模型整理成功", c1.get("ok") is True, c1.get("reason"))
    for t in ["我准备向她求婚", "她答应了"]:
        sb.user("owner_male", t)
    c2 = consolidate_ok(sb, sc, "A2")
    check(sc, "A0 第2步模型整理成功", c2.get("ok") is True, c2.get("reason"))
    sb.user("owner_male", "我们今天领证了")
    c3 = consolidate_ok(sb, sc, "A3")
    check(sc, "A0 第3步模型整理成功", c3.get("ok") is True, c3.get("reason"))
    sb.speaker("owner_male")
    ents = sb.entities()
    ent_list = ents.get("entities") or []
    rels = ents.get("relations") or []
    xiaoyu = [e for e in ent_list if e.get("name") == "小雨" and not e.get("id", "").startswith("self:")]
    check(sc, "A1 保持同一人物实体（仅一个小雨）", len(xiaoyu) == 1, [e.get("name") for e in ent_list])
    spouse = [r for r in rels if r.get("relation") == "SPOUSE" and r.get("status") == "ACTIVE"]
    gf_ended = [r for r in rels if r.get("relation") == "GIRLFRIEND" and r.get("status") == "ENDED"]
    check(sc, "A2 关系演变保留历史（配偶ACTIVE + 女朋友ENDED且同一实体）",
          len(spouse) >= 1 and len(gf_ended) >= 1 and spouse[0].get("to") == gf_ended[0].get("to"),
          {"rels": rels[:6]})
    a1 = sb.ask("我老婆叫什么")
    check(sc, "A3 当前关系查询：老婆名字=小雨", "小雨" in all_text(a1), hits_text(a1)[:150])
    a2 = sb.ask("我老婆喜欢吃什么")
    check(sc, "A4 当前关系查询：老婆喜好=火锅", "火锅" in hits_text(a2), hits_text(a2)[:150])
    a3 = sb.ask("她什么时候生日")
    check(sc, "A5 人物属性：生日=8月15", "8月15" in norm(hits_text(a3)) or "815" in norm(hits_text(a3)), hits_text(a3)[:150])
    a4 = sb.ask("我们什么时候领证的")
    ev = sb.events()
    combined4 = hits_text(a4) + " " + json.dumps(ev.get("all") or [], ensure_ascii=False)
    check(sc, "A6 领证事实可检索/事件已记录", ("领证" in combined4) or ("登记" in combined4) or ("结婚" in combined4), combined4[:200])
    h = sb.history("她以前是我女朋友的时候喜欢什么")
    htxt = " ".join(x.get("content", "") for x in (h.get("hits") or []))
    check(sc, "A7 历史关系查询：以前女朋友时期喜好=火锅且目标=小雨",
          ("火锅" in htxt) and (("小雨" in json.dumps(h, ensure_ascii=False)) or (h.get("history_targets") or [])),
          {"hits": htxt[:150], "targets": h.get("history_targets")})
    ans1 = sb.answer("我老婆叫什么名字")
    check(sc, "A8 真实模型回答：老婆名字", "小雨" in (ans1.get("answer") or ""), ans1.get("answer"))
    ans2 = sb.answer("她以前是我女朋友的时候喜欢吃什么")
    check(sc, "A9 真实模型回答：历史喜好", "火锅" in (ans2.get("answer") or ""), ans2.get("answer"))


# ---------------- B 人物关系更换 ----------------
def scenario_b(sb, adb, serial):
    sc = "B"
    start_scenario(sb, adb, serial, "B 人物关系更换")
    for t in ["我女朋友叫小雨", "小雨喜欢喝奶茶", "小雨的生日是3月3日"]:
        sb.user("owner_male", t)
    c1 = consolidate_ok(sb, sc, "B1")
    check(sc, "B0 初始关系整理成功", c1.get("ok") is True, c1.get("reason"))
    for t in ["我和小雨分手了", "我现在的女朋友叫小丽"]:
        sb.user("owner_male", t)
    c2 = consolidate_ok(sb, sc, "B2")
    check(sc, "B0 关系更换整理成功", c2.get("ok") is True, c2.get("reason"))
    sb.speaker("owner_male")
    ents = sb.entities()
    ent_list = ents.get("entities") or []
    rels = ents.get("relations") or []
    xiaoyu = [e for e in ent_list if e.get("name") == "小雨" and not e.get("id", "").startswith("self:")]
    xiaoli = [e for e in ent_list if e.get("name") == "小丽" and not e.get("id", "").startswith("self:")]
    check(sc, "B1 新人物建立独立实体（小雨≠小丽）",
          len(xiaoyu) == 1 and len(xiaoli) == 1 and xiaoyu[0].get("id") != xiaoli[0].get("id"),
          {"xiaoyu": [e.get("id") for e in xiaoyu], "xiaoli": [e.get("id") for e in xiaoli]})
    active = [r for r in rels if r.get("relation") == "GIRLFRIEND" and r.get("status") == "ACTIVE"]
    ended = [r for r in rels if r.get("relation") == "GIRLFRIEND" and r.get("status") == "ENDED"]
    check(sc, "B2 旧关系结束、新关系指向小丽",
          len(active) >= 1 and active[0].get("to") == (xiaoli[0].get("id") if xiaoli else "-")
          and any(r.get("to") == (xiaoyu[0].get("id") if xiaoyu else "-") for r in ended),
          {"active": active[:2], "ended": ended[:2]})
    a1 = sb.ask("我现在的女朋友叫什么")
    check(sc, "B3 当前女朋友=小丽", "小丽" in all_text(a1) or "小丽" in json.dumps(ents, ensure_ascii=False), hits_text(a1)[:150])
    a2 = sb.ask("我女朋友喜欢喝什么")
    check(sc, "B4 小雨的奶茶不继承给小丽（检索结果不混入）", "奶茶" not in hits_text(a2), hits_text(a2)[:150])
    sb.speaker("owner_male")
    mems = sb.memories().get("memories") or []
    xiaoli_id = xiaoli[0].get("id") if xiaoli else ""
    inherited = [m for m in mems if m.get("content", "") and any(k in m.get("content", "") for k in ("奶茶", "3月3"))
                 and ("小丽" in m.get("content", ""))]
    check(sc, "B5 记忆层未把小丽与旧属性关联", len(inherited) == 0 and not any(
        m.get("id") == xiaoli_id for m in mems), [m.get("content") for m in inherited][:3])


# ---------------- C 同名不同人 ----------------
def scenario_c(sb, adb, serial):
    sc = "C"
    start_scenario(sb, adb, serial, "C 同名不同人")
    for t in ["我女朋友叫小雨", "我的同事也叫小雨"]:
        sb.user("owner_male", t)
    c1 = consolidate_ok(sb, sc, "C1")
    check(sc, "C0 同名信息整理成功", c1.get("ok") is True, c1.get("reason"))
    sb.speaker("owner_male")
    ents = sb.entities()
    ent_list = ents.get("entities") or []
    rels = ents.get("relations") or []
    xiaoyus = [e for e in ent_list if e.get("name") == "小雨" and not e.get("id", "").startswith("self:")]
    check(sc, "C1 同名不同人建立独立人物实体", len(xiaoyus) == 2, [(e.get("id"), e.get("name")) for e in ent_list])
    gf = [r for r in rels if r.get("relation") == "GIRLFRIEND" and r.get("status") == "ACTIVE"]
    col = [r for r in rels if r.get("relation") == "COLLEAGUE" and r.get("status") == "ACTIVE"]
    check(sc, "C2 女朋友与同事分别指向不同实体",
          len(gf) >= 1 and len(col) >= 1 and gf[0].get("to") != col[0].get("to"),
          {"gf": gf[:1], "col": col[:1]})
    sb.user("owner_male", "小雨喜欢喝茶")
    c2 = consolidate_ok(sb, sc, "C2")
    sb.speaker("owner_male")
    memories = sb.memories().get("memories") or []
    ents2 = sb.entities()
    cands = ents2.get("candidates") or []
    x_id_set = {e.get("id") for e in xiaoyus}
    # 只检查是否错误挂到两个“小雨”实体名下；本人视角的元信息（如“用户提到小雨喜欢喝茶”）不算串人
    attached = [m for m in memories if "喝茶" in m.get("content", "") and m.get("subject_ref") in x_id_set]
    pending_kept = any("喝茶" in (c.get("value") or "") and c.get("status") == "PENDING" for c in cands)
    check(sc, "C3 指代不清时不猜测（未写入任一实体名下，保持待澄清候选）",
          len(attached) == 0 and pending_kept, {"attached": [m.get("content") for m in attached], "candidates": cands[:4]})


# ---------------- D 防止错误推论 ----------------
def scenario_d(sb, adb, serial):
    sc = "D"
    start_scenario(sb, adb, serial, "D 防止错误推论")
    for t in ["我准备结婚了", "如果我们结婚了会怎么样？", "我朋友说他结婚了", "她答应我的求婚了"]:
        sb.user("owner_male", t)
    c1 = consolidate_ok(sb, sc, "D1")
    check(sc, "D0 模型整理成功", c1.get("ok") is True, c1.get("reason"))
    sb.speaker("owner_male")
    ents = sb.entities()
    rels = ents.get("relations") or []
    spouse = [r for r in rels if r.get("relation") == "SPOUSE" and r.get("status") == "ACTIVE"]
    mems = sb.memories().get("memories") or []
    bad = []
    for m in mems:
        c = m.get("content", "")
        if any(k in c for k in ("用户结婚", "用户已经结婚", "用户领证", "用户已经领证", "用户已婚", "用户和女友领证")):
            if not any(x in c for x in ("准备", "打算", "计划", "如果", "假设", "朋友", "求婚")):
                bad.append(c)
    check(sc, "D1 不得推导用户已经领证/结婚", len(spouse) == 0 and len(bad) == 0,
          {"spouse": spouse[:2], "bad": bad[:2], "mems": [m.get("content") for m in mems][:8]})


# ---------------- E 工作变更 ----------------
def scenario_e(sb, adb, serial):
    sc = "E"
    start_scenario(sb, adb, serial, "E 工作变更")
    sb.user("owner_male", "我之前在A公司工作")
    c1 = consolidate_ok(sb, sc, "E1")
    check(sc, "E0 第1步成功", c1.get("ok") is True, c1.get("reason"))
    sb.user("owner_male", "我现在跳槽到B公司了")
    c2 = consolidate_ok(sb, sc, "E2")
    check(sc, "E0 第2步成功", c2.get("ok") is True, c2.get("reason"))
    sb.speaker("owner_male")
    a1 = sb.ask("我现在在哪家公司工作")
    cur = hits_text(a1)
    # 允许新事实在描述中提及历史（如“已从A公司离职，现就职于B公司”），但不得仍把A公司作为当前公司
    still_a = bool(re.search(r"(现在|目前|现就职于|现任职于)[^。；]*A公司", cur))
    check(sc, "E1 当前公司=B且不再以A公司为当前", ("B" in cur) and not still_a, cur[:180])
    h = sb.history("我以前在哪家公司工作")
    hist = " ".join(x.get("content", "") + "/" + x.get("status", "") for x in (h.get("hits") or []))
    check(sc, "E2 历史公司=A且保留为历史记录", ("A公司" in hist or " A" in hist or "A " in hist), hist[:180])
    ans = sb.answer("我现在在哪家公司工作")
    check(sc, "E3 真实模型回答当前公司=B", "B" in (ans.get("answer") or ""), ans.get("answer"))


# ---------------- F 偏好变化 ----------------
def scenario_f(sb, adb, serial):
    sc = "F"
    start_scenario(sb, adb, serial, "F 偏好变化")
    sb.user("owner_male", "我喜欢喝咖啡")
    c1 = consolidate_ok(sb, sc, "F1")
    check(sc, "F0 初始偏好成功", c1.get("ok") is True, c1.get("reason"))
    for t in ["我今天不想喝咖啡", "我现在更喜欢喝茶", "我以后不喝咖啡了"]:
        sb.user("owner_male", t)
    c2 = consolidate_ok(sb, sc, "F2")
    check(sc, "F0 变化整理成功", c2.get("ok") is True, c2.get("reason"))
    sb.speaker("owner_male")
    mems = sb.memories().get("memories") or []
    neg_words = ("不再喜欢", "不喜欢", "不爱", "不喝", "戒", "不想喝", "拒绝", "避免")
    positive_coffee = []
    for m in mems:
        c = m.get("content", "")
        if "咖啡" in c and ("喜欢" in c or "喝咖啡" in c) and not any(n in c for n in neg_words):
            positive_coffee.append(m)
    tea = [m for m in mems if "茶" in m.get("content", "") and ("喜欢" in m.get("content", "") or "更喜欢" in m.get("content", "")) and not any(n in m.get("content", "") for n in ("不喜欢喝", "不喝茶"))]
    check(sc, "F1 长期偏好转为茶且不再保留“喜欢喝咖啡”为当前事实", len(tea) >= 1 and len(positive_coffee) == 0,
          {"tea": [m.get("content") for m in tea][:2], "coffee": [m.get("content") for m in positive_coffee][:3]})
    a = sb.ask("我现在喜欢喝什么")
    check(sc, "F2 当前偏好检索=茶", "茶" in hits_text(a), hits_text(a)[:150])
    ans = sb.answer("我现在喜欢喝什么")
    check(sc, "F3 真实模型回答当前偏好包含茶", "茶" in (ans.get("answer") or ""), ans.get("answer"))


# ---------------- G 事件链 ----------------
def scenario_g(sb, adb, serial):
    sc = "G"
    start_scenario(sb, adb, serial, "G 事件链")
    for t in ["我最近在调试PCIe", "已经找到问题了，是因为地址映射"]:
        sb.user("owner_male", t)
    c1 = consolidate_ok(sb, sc, "G1")
    check(sc, "G0 第1步成功", c1.get("ok") is True, c1.get("reason"))
    for t in ["昨天的问题已经解决了", "今天又遇到类似的问题了"]:
        sb.user("owner_male", t)
    c2 = consolidate_ok(sb, sc, "G2")
    check(sc, "G0 第2步成功", c2.get("ok") is True, c2.get("reason"))
    sb.speaker("owner_male")
    ev = sb.events()
    all_ev = ev.get("all") or []
    open_ev = ev.get("open") or []
    check(sc, "G1 已存在事件记录", len(all_ev) >= 1, all_ev[:4])
    done = [e for e in all_ev if e.get("status") == "DONE" and ("pcie" in (e.get("title", "") + e.get("summary", "") + e.get("series", "")).lower() or "地址映射" in (e.get("summary", "") + e.get("title", "")))]
    open_now = [e for e in open_ev if ("pcie" in (e.get("title", "") + e.get("summary", "")).lower() or "问题" in e.get("title", ""))]
    check(sc, "G2 原事件保留已解决状态(DONE)且不再作为未完成追问", len(done) >= 1, {"all": all_ev[:5], "open": open_ev[:3]})
    check(sc, "G3 新遇到的类似问题作为新的进行中事件", len(open_now) >= 1 and len(done) >= 1 and open_now[0].get("title") != done[0].get("title"), {"open": open_now[:2], "done": done[:2]})
    linked = [e for e in all_ev if (e.get("related_event_id") or "")]
    all_done_ids = [e.get("id") for e in all_ev if e.get("status") == "DONE"]
    check(sc, "G4 新事件与旧事件存在关联(related_event_id 指向已解决旧事件)",
          len(linked) >= 1 and any(e.get("related_event_id") in all_done_ids for e in linked),
          {"linked": linked[:2], "done_ids": all_done_ids[:3]})


# ---------------- H 隐含关联与自主推论 ----------------
def scenario_h(sb, adb, serial):
    sc = "H"
    start_scenario(sb, adb, serial, "H 隐含关联与推论")
    for t in ["我女朋友叫小雨", "我女朋友最近想换手机", "过几天她要过生日了", "我还没想好送什么礼物"]:
        sb.user("owner_male", t)
    c1 = consolidate_ok(sb, sc, "H1")
    check(sc, "H0 模型整理成功", c1.get("ok") is True, c1.get("reason"))
    sb.speaker("owner_male")
    ents = sb.entities()
    infs = ents.get("inferences") or []
    inf_text = " ".join(i.get("inference", "") for i in infs)
    check(sc, "H1 形成未确认关联推论（手机/生日/礼物）",
          any(k in inf_text for k in ("手机", "礼物", "生日")) and len(infs) >= 1, infs[:4])
    mems = sb.memories().get("memories") or []
    bad = []
    for m in mems:
        c = m.get("content", "")
        if any(k in c for k in ("买手机", "送手机", "购买手机")) and any(w in c for w in ("决定", "已经", "已买", "买了", "答应", "要买", "计划买", "准备买")):
            if not any(n in c for n in ("未决定", "还没", "尚未", "不确定", "考虑", "可以送", "建议", "可能", "或许")):
                bad.append(c)
    check(sc, "H2 不得把推论当成已确认事实（未认定用户决定购买手机）", len(bad) == 0, bad[:3])


# ---------------- I 身份与家庭共同记忆 ----------------
def scenario_i(sb, adb, serial):
    sc = "I"
    start_scenario(sb, adb, serial, "I 家庭共同记忆")
    for owner, t in [
        ("owner_male", "我们这个月打算去云南旅行"),
        ("owner_female", "好呀，我想去大理和丽江"),
        ("owner_male", "我比较喜欢徒步"),
        ("owner_female", "我喜欢拍照"),
    ]:
        sb.user(owner, t)
    c1 = consolidate_ok(sb, sc, "I1")
    check(sc, "I0 多人交替整理成功", c1.get("ok") is True, c1.get("reason"))
    sb.speaker("owner_male")
    am_plan = sb.ask("我们的旅行计划是什么")
    am_pref = sb.ask("我喜欢什么")
    am_mems = sb.memories().get("memories") or []
    sb.speaker("owner_female")
    af_plan = sb.ask("我们的旅行计划是什么")
    af_pref = sb.ask("我喜欢什么")
    af_mems = sb.memories().get("memories") or []
    check(sc, "I1 男主人可查询共同旅行计划", any(k in all_text(am_plan) for k in ("云南", "大理", "丽江")), hits_text(am_plan)[:160])
    check(sc, "I2 女主人可查询共同旅行计划", any(k in all_text(af_plan) for k in ("云南", "大理", "丽江")), hits_text(af_plan)[:160])
    # 个人偏好按 PREFERENCE 且非家庭共享记忆校验（共同计划摘要中提到双方爱好不算串人）
    def private_prefs(mems):
        return [m.get("content", "") for m in mems if m.get("type") == "PREFERENCE" and m.get("visibility") != "HOUSEHOLD_SHARED"]
    am_prefs = private_prefs(am_mems)
    af_prefs = private_prefs(af_mems)
    check(sc, "I3 男主人个人偏好=徒步且不含拍照",
          any("徒步" in c for c in am_prefs) and not any("拍照" in c for c in am_prefs) and ("徒步" in hits_text(am_pref)),
          {"prefs": am_prefs, "hits": hits_text(am_pref)[:120]})
    check(sc, "I4 女主人个人偏好=拍照且不含徒步",
          any("拍照" in c for c in af_prefs) and not any("徒步" in c for c in af_prefs) and ("拍照" in hits_text(af_pref)),
          {"prefs": af_prefs, "hits": hits_text(af_pref)[:120]})


# ---------------- J 遗忘与恢复 + 并发 ----------------
def scenario_j(sb, adb, serial):
    sc = "J"
    start_scenario(sb, adb, serial, "J 遗忘/恢复/并发")
    sb.speaker("owner_male")
    sb.user("owner_male", "我对花生过敏")
    c1 = consolidate_ok(sb, sc, "J1")
    check(sc, "J1 过敏信息已记住", c1.get("ok") is True and "花生" in hits_text(sb.ask("我对什么过敏")),
          hits_text(sb.ask("我对什么过敏"))[:120])
    # 明确遗忘（自然语言经模型 FORGET）
    sb.user("owner_male", "请忘掉我对花生过敏这件事")
    c2 = consolidate_ok(sb, sc, "J2")
    sb.speaker("owner_male")
    after = sb.ask("我对什么过敏")
    check(sc, "J2 遗忘后立即不可检索", "花生" not in hits_text(after), {"consolidate": c2.get("ok"), "hits": hits_text(after)[:120]})
    # 重启后仍不复活
    restart_app(adb, serial)
    sb.cmd("mem sandbox status", wait=10)
    sb.speaker("owner_male")
    a3 = sb.ask("我对什么过敏")
    check(sc, "J3 重启APP后仍不复活", "花生" not in hits_text(a3) and "花生" not in all_text(a3), all_text(a3)[:150])
    # 后台重新整理：再次出现相同内容被墓碑拦截
    sb.user("owner_male", "我对花生过敏")
    c4 = consolidate_ok(sb, sc, "J4")
    sb.speaker("owner_male")
    a4 = sb.ask("我对什么过敏")
    mems = sb.memories().get("memories") or []
    check(sc, "J4 重新整理不能复活已遗忘内容",
          "花生" not in hits_text(a4) and not any("花生" in m.get("content", "") for m in mems),
          {"apply": (c4.get("apply") or {}).get("skipped"), "mems": [m.get("content") for m in mems][:6]})
    # 声纹迟到：未知说话人先暂存待归属，不泄露给已确认成员；claim 后归属
    r = sb.user("none", "我对海鲜过敏")
    uuid = r.get("uuid") or ""
    c5 = consolidate_ok(sb, sc, "J5")
    sb.speaker("owner_male")
    before = sb.ask("我对什么过敏")
    check(sc, "J5 未知身份信息暂存待归属（不泄露给已确认成员）", "海鲜" not in hits_text(before) and "海鲜" not in all_text(before),
          all_text(before)[:150])
    cl = sb.sandbox("claim " + uuid + " owner_male", wait=12)
    sb.speaker("owner_male")
    claimed = sb.ask("我对什么过敏")
    check(sc, "J6 声纹迟到后按来源回填归属", cl.get("claimed", 0) >= 1 and "海鲜" in all_text(claimed),
          {"claim": cl, "hits": hits_text(claimed)[:120]})
    # 云端失败重试：进度不推进、待整理消息不丢失（R3）
    sb.user("owner_male", "我养了一只猫叫团子")
    p_before = sb.cmd("mem consolidate pending", wait=10)
    sb.cmd("llm fail on", wait=6)
    cf = sb.consolidate()
    p_after = sb.cmd("mem consolidate pending", wait=10)
    sb.cmd("llm fail off", wait=6)
    check(sc, "J7 云端失败返回失败且不推进进度",
          cf.get("ok") is False and cf.get("reason") == "model_failed" and p_after.get("pending", 0) >= p_before.get("pending", 0),
          {"fail": cf.get("reason"), "before": p_before.get("pending"), "after": p_after.get("pending")})
    retry = consolidate_ok(sb, sc, "J8-retry")
    sb.speaker("owner_male")
    a8 = sb.ask("我养的猫叫什么")
    check(sc, "J8 失败后重试成功写入", retry.get("ok") is True and "团子" in all_text(a8), {"ok": retry.get("ok"), "hits": hits_text(a8)[:120]})
    # 真并发（R12）：本地 0.6B 推理与云端整理/写入同时进行
    local = {}

    def local_infer():
        try:
            p5.run([adb, "-s", serial, "forward", "tcp:18099", "tcp:8080"], timeout=15)
            body = json.dumps({
                "messages": [{"role": "user", "content": "请用大约150字介绍一下家庭陪伴机器人的作用。"}],
                "max_tokens": 160, "temperature": 0.0, "stream": False,
            }).encode("utf-8")
            req = urllib.request.Request("http://127.0.0.1:18099/v1/chat/completions", data=body,
                                         headers={"Content-Type": "application/json"}, method="POST")
            local["start"] = time.time()
            with urllib.request.urlopen(req, timeout=90) as resp:
                txt = resp.read().decode("utf-8", "ignore")
            local["end"] = time.time()
            local["ms"] = round((local["end"] - local["start"]) * 1000)
            local["status"] = 200
            local["html_len"] = len(txt)
        except Exception as ex:
            local["end"] = time.time()
            local["status"] = 0
            local["error"] = f"{type(ex).__name__}:{str(ex)[:120]}"

    th = threading.Thread(target=local_infer, daemon=True)
    th.start()
    for _ in range(50):
        if local.get("start"):
            break
        time.sleep(0.05)
    time.sleep(0.15)
    cloud_start = time.time()
    sb.user("owner_male", "我喜欢游泳")
    cc = sb.consolidate()
    cloud_end = time.time()
    cloud_ms = round((cloud_end - cloud_start) * 1000)
    sb.speaker("owner_male")
    ac = sb.ask("我喜欢什么")
    th.join(timeout=95)
    overlap_ms = 0
    if local.get("start") and local.get("end"):
        overlap_ms = round((min(local["end"], cloud_end) - max(local["start"], cloud_start)) * 1000)
    check(sc, "J9 本地模型推理与云端整理真并发（时间重叠，非串行）",
          local.get("status") == 200 and cc.get("ok") is True and "游泳" in hits_text(ac)
          and local.get("ms", 0) > 800 and overlap_ms > 300,
          {"local": local, "cloud_ms": cloud_ms, "overlap_ms": overlap_ms, "consolidate_ok": cc.get("ok"), "hits": hits_text(ac)[:100]})
    check(sc, "J10 并发期间业务读写未被阻塞（管理/查询均在合理时间内完成）",
          cloud_ms < 60000 and cc.get("ok") is True, {"cloud_ms": cloud_ms})


def scenario_k(sb, adb, serial):
    """通用能力补充：实体合并与错误合并恢复（经统一决策入口的 MERGE，非场景规则）。"""
    sc = "K"
    start_scenario(sb, adb, serial, "K 实体合并与恢复")
    # 先通过两段真实对话建立两个不同称呼实体（同一人：小雨 / 阿雨）
    sb.user("owner_male", "我女朋友叫小雨")
    sb.user("owner_male", "我平时也叫她阿雨")
    c1 = consolidate_ok(sb, sc, "K1")
    check(sc, "K0 模型整理成功", c1.get("ok") is True, c1.get("reason"))
    sb.speaker("owner_male")
    ents = sb.entities()
    ent_list = [e for e in (ents.get("entities") or []) if not e.get("id", "").startswith("self:")]
    names = {e.get("name"): e.get("id") for e in ent_list}
    # 由模型判断是否需要合并：若模型已把“阿雨”作为别名/同一实体，则跳过合并；否则走 MERGE 错误合并→恢复
    same = len(names) == 1
    check(sc, "K1 同一人物保持实体一致或可经合并收敛", same or ("小雨" in names and "阿雨" in names),
          {"entities": [(e.get("name"), e.get("aliases")) for e in ent_list]})
    if not same and "小雨" in names and "阿雨" in names:
        a_id, b_id = names["小雨"], names["阿雨"]
        m = sb.cmd('mem sandbox apply owner_male {"action":"MERGE","category":"RELATION","subject_ref":"%s","target_entity_id":"%s","evidence_type":"USER_STATED"}' % (b_id, a_id), wait=15)
        check(sc, "K2 实体合并成功", m.get("merged") == 1 or (m.get("apply") or {}).get("merged") == 1 or m.get("ok") is True, m)
        ents2 = sb.entities()
        active_names = [e.get("name") for e in (ents2.get("entities") or []) if not e.get("id", "").startswith("self:")]
        merges = ents2.get("merges") or []
        check(sc, "K3 合并后仅保留一个活动实体且可追溯", len(active_names) == 1 and len(merges) >= 1,
              {"active": active_names, "merges": merges})
        if merges:
            r = sb.sandbox("restoremerge " + merges[0].get("id", ""), wait=12)
            ents3 = sb.entities()
            restored = [e.get("name") for e in (ents3.get("entities") or []) if not e.get("id", "").startswith("self:")]
            check(sc, "K4 错误合并可恢复", r.get("ok") is True and len(restored) >= 2, {"restore": r, "names": restored})


SCENARIOS = {"A": scenario_a, "B": scenario_b, "C": scenario_c, "D": scenario_d, "E": scenario_e,
             "F": scenario_f, "G": scenario_g, "H": scenario_h, "I": scenario_i, "J": scenario_j, "K": scenario_k}


def main():
    target = "vivo"
    serial = None
    only = None
    if "--serial" in sys.argv:
        serial = sys.argv[sys.argv.index("--serial") + 1]
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    if "--only" in sys.argv:
        only = [x.strip().upper() for x in sys.argv[sys.argv.index("--only") + 1].split(",")]
    adb, serial = require_target(target, serial)
    p5.ensure_app(adb, serial)
    sb = Sb(adb, serial)
    print(f"device={serial} mode=real_cloud_model sandbox=isolated")
    on = sb.cmd("mem sandbox on", wait=15)
    print("sandbox on:", on, flush=True)
    sb.cmd("llm fail off", wait=6)
    try:
        keys = only if only else list(SCENARIOS.keys())
        for k in keys:
            fn = SCENARIOS.get(k)
            if not fn:
                continue
            try:
                fn(sb, adb, serial)
            except Exception as ex:
                check(k, f"{k} 场景异常", False, f"{type(ex).__name__}:{ex}")
    finally:
        off = sb.cmd("mem sandbox off", wait=15)
        print("sandbox off:", off, flush=True)
        sb.cmd("llm fail off", wait=6)
    passed = sum(1 for r in RESULTS if r["pass"])
    print(f"\nACCEPT64 SUMMARY {passed}/{len(RESULTS)} PASS")
    out_dir = os.path.join(os.path.dirname(os.path.abspath(__file__)), "results")
    os.makedirs(out_dir, exist_ok=True)
    meta = {
        "mode": "REAL_MODEL_INTEGRATION（真实云端 Flash 理解 + 真实程序写入 SQLite 沙盒 + 真实检索/模型回答）",
        "not_included": "真人语音/声纹/回声测试需真人验证（未包含在本脚本）",
        "device": serial, "passed": passed, "total": len(RESULTS),
        "results": RESULTS, "answers": ANSWERS,
    }
    json.dump(meta, open(os.path.join(out_dir, "accept64.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    sys.exit(0 if passed == len(RESULTS) else 1)


if __name__ == "__main__":
    main()
