# -*- coding: utf-8 -*-
"""Phase 9.5.1 第四节：真实记忆数据库只读统计与遗忘案例分析（续 p955 结构勘察）。

统计项：真实用户消息/已整理/未整理积压/长期记忆/画像/关系/事件/归属分布/
模型调用成功率/检索与注入/遗忘投诉案例/纠正未失效/重复保存。
私人内容脱敏（姓名掩码）；仅本地分析。
"""
import collections
import json
import os
import re
import sqlite3

DB = os.path.join(os.environ["TEMP"], "p95mem", "chat.db")
CAP = os.path.join(os.environ["TEMP"], "p95mem", "capture.db")
OUT = os.path.join("tools", "output", "p95", "mem_audit")

TEST_MARKERS = ["三加五", "乘以二", "减掉六", "牛肉面", "去杭州", "七十二", "我叫小明", "我叫小张",
                "请记住一个数字", "测试第", "坐的", "时间问句"]
COMPLAINT_RE = re.compile(r"我刚才说了什么|我之前说过|你还记得吗|你怎么又忘了|我不是告诉过你|你忘了|还记得我|说过什么")
CORRECT_RE = re.compile(r"说错了|不是[，,]|记错了|改一下|更正|其实是|应该是")


def mask(text, n=60):
    if not text:
        return ""
    t = str(text)[:n]
    # 常见姓名脱敏：2-3字中文名（保守：仅掩码已知称呼）
    for name in ("安导",):
        t = t.replace(name, name[0] + "*")
    return t


def main():
    os.makedirs(OUT, exist_ok=True)
    db = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    db.row_factory = sqlite3.Row
    report = {}

    # ---------- 0. 会话与消息总量 ----------
    sessions = db.execute("select id, uuid, model, started_at, turns, end_reason from sessions").fetchall()
    mock_sess = {s["id"] for s in sessions if "mock" in (s["model"] or "")}
    msgs = db.execute("select id, session_id, ts, role, text, uuid, speaker, deleted_at from messages").fetchall()
    user_msgs = [m for m in msgs if m["role"] == "user" and not m["deleted_at"]
                 and m["session_id"] not in mock_sess
                 and not any(k in (m["text"] or "") for k in TEST_MARKERS)]
    # 排除今日数字注入/物理测试时间窗内的真实模型测试消息（audio_test 用真模型，文本特征已过滤）
    print(f"消息总量={len(msgs)} 真实用户消息(排除mock/测试标记)={len(user_msgs)}")

    # ---------- 1. 整理状态（memory_turn_state） ----------
    ts_rows = db.execute("select message_id, state, attempts, last_error, candidate_count from memory_turn_state").fetchall()
    ts_by_msg = {t["message_id"]: t for t in ts_rows}
    states = collections.Counter(t["state"] for t in ts_rows)
    msg_uuid_by_id = {m["id"]: m["uuid"] for m in msgs}
    user_uuids = {m["uuid"] for m in user_msgs}
    consolidated = [u for u in user_uuids if u in ts_by_msg and ts_by_msg[u]["state"] in ("DONE", "done", "CONSOLIDATED")]
    pending_msgs = [u for u in user_uuids if u not in ts_by_msg]
    err_msgs = [t for t in ts_rows if t["last_error"]]
    print(f"turn_state 状态分布: {dict(states)}")
    print(f"真实用户消息已整理(有turn_state): {len(user_uuids & set(ts_by_msg))} 未整理: {len(pending_msgs)}")
    print(f"整理出错记录: {len(err_msgs)}")
    report["states"] = dict(states)

    # 未整理积压时间：最近 N 条未整理消息的时间跨度
    if pending_msgs:
        rows = db.execute(
            "select max(ts), min(ts), count(*) from messages where uuid in (%s) and deleted_at is null"
            % ",".join("?" * len(pending_msgs)), list(pending_msgs)).fetchone()
        print(f"未整理消息 {rows[2]} 条，时间跨度 ms={rows[0] - rows[1] if rows[0] and rows[1] else '?'}")

    # ---------- 2. 记忆/画像/关系/事件 ----------
    mems = db.execute("select id, owner, owner_pending, type, status, content, created_at, last_used_at, expires_at, subject_ref from memories").fetchall()
    owners = collections.Counter()
    for m in mems:
        if m["owner_pending"]:
            owners["待归属"] += 1
        elif not m["owner"]:
            owners["家庭共享/无归属"] += 1
        else:
            owners[f"成员[{m['owner'][:6]}]"] += 1
    active = [m for m in mems if m["status"] == "ACTIVE"]
    never_used = [m for m in active if not m["last_used_at"]]
    expired = [m for m in mems if m["expires_at"] and m["expires_at"] < max(x["created_at"] or 0 for x in mems)]
    print(f"长期记忆: total={len(mems)} active={len(active)} 从未被使用/召回(last_used_at空)={len(never_used)} 已过期={len(expired)}")
    print(f"归属分布: {dict(owners)}")
    print(f"类型分布: {dict(collections.Counter(m['type'] for m in mems))}")

    profs = db.execute("select owner, owner_pending, key, confirmed from user_profiles").fetchall()
    print(f"用户画像: {len(profs)}  confirmed={sum(1 for p in profs if p['confirmed'])}")
    rels = db.execute("select owner, owner_pending, from_entity, relation, to_entity, status from memory_relations").fetchall()
    print(f"实体关系: {len(rels)}")
    ents = db.execute("select owner, owner_pending, kind, name, status from memory_entities").fetchall()
    print(f"实体: {len(ents)}  别名: {db.execute('select count(*) from memory_entity_aliases').fetchone()[0]}")
    evts = db.execute("select owner, owner_pending, status, valid from memory_events").fetchall()
    print(f"事件: {len(evts)}  归属: {dict(collections.Counter(('待归属' if e['owner_pending'] else ('共享' if not e['owner'] else '成员')) for e in evts))}")

    # ---------- 3. 记忆模型调用成功率 ----------
    decs = db.execute("select status, latency_ms, origin, created_at from memory_decisions").fetchall()
    dec_status = collections.Counter(d["status"] for d in decs)
    print(f"记忆决策调用: n={len(decs)} 状态={dict(dec_status)}")
    usage = db.execute("select model, count(*), sum(total_tokens) from usage_records group by model").fetchall()
    print("usage_records by model:", [(u[0], u[1], u[2]) for u in usage])
    lat = [d["latency_ms"] for d in decs if d["latency_ms"]]
    if lat:
        lat.sort()
        print(f"决策延迟ms: p50={lat[len(lat)//2]} p90={lat[int(len(lat)*0.9)]} max={lat[-1]}")

    # ---------- 4. 检索与注入 ----------
    vec = db.execute("select count(*) from memory_vectors").fetchone()[0]
    print(f"向量索引: {vec}/{len(mems)} 条记忆有向量")
    used = [m for m in active if m["last_used_at"]]
    print(f"被召回/注入过的记忆: {len(used)}；保存但从未召回: {len(never_used)}")
    for m in never_used[:8]:
        print(f"  [未召回] type={m['type']} owner={'pending' if m['owner_pending'] else m['owner'] or 'shared'} {mask(m['content'], 50)}")

    # ---------- 5. 遗忘投诉案例 ----------
    complaints = [m for m in user_msgs if COMPLAINT_RE.search(m["text"] or "")]
    print(f"\n== 遗忘/回忆诉求表达 {len(complaints)} 条 ==")
    ctx_rows = []
    for m in complaints:
        around = db.execute(
            "select role, text from messages where session_id=? and ts<=? and deleted_at is null order by ts desc limit 3",
            (m["session_id"], m["ts"])).fetchall()
        ctx = " | ".join(f"{r['role']}:{mask(r['text'], 30)}" for r in reversed(around))
        print(f"  [{m['ts']}] spk={m['speaker']} user={mask(m['text'], 50)}")
        print(f"      上下文: {ctx}")
        ctx_rows.append({"ts": m["ts"], "text": m["text"], "speaker": m["speaker"], "ctx": ctx})

    # ---------- 6. 纠正未失效 ----------
    vers = db.execute("select memory_id, op, content, created_at from memory_versions").fetchall()
    supersede_pairs = collections.defaultdict(list)
    for v in vers:
        if v["op"] in ("UPDATE", "SUPERSEDE", "CLOSE"):
            supersede_pairs[v["memory_id"]].append(v)
    corrected = [(mid, vs) for mid, vs in supersede_pairs.items()]
    print(f"\n== 被更新/纠错的记忆: {len(corrected)} 条 ==")
    corrected_samples = 0
    for mid, vs in corrected:
        cur = db.execute("select status, content, owner_pending from memories where id=?", (mid,)).fetchone()
        if cur and cur["status"] == "ACTIVE" and corrected_samples < 6:
            print(f"  [纠错后旧记忆仍ACTIVE] id={mid[:8]} {mask(cur['content'], 60)} (versions={len(vs)})")
            corrected_samples += 1

    # ---------- 7. 重复保存 ----------
    norm = collections.defaultdict(list)
    for m in active:
        key = re.sub(r"\s+", "", (m["content"] or ""))[:40]
        if len(key) >= 6:
            norm[key].append(m)
    dups = {k: v for k, v in norm.items() if len(v) > 1}
    print(f"\n== 同内容 ACTIVE 重复记忆: {len(dups)} 组 ==")
    for k, v in list(dups.items())[:8]:
        owners = ["pending" if x["owner_pending"] else (x["owner"][:6] or "shared") for x in v]
        print(f"  [{len(v)}条 owner={owners}] {mask(v[0]['content'], 50)}")

    # ---------- 8. 待归属长期悬置 ----------
    pend = [m for m in mems if m["owner_pending"]]
    print(f"\n待归属记忆 {len(pend)} 条（长期无人认领则无法进入成员私人作用域）")

    with open(os.path.join(OUT, "mem_audit.json"), "w", encoding="utf-8") as f:
        json.dump({
            "n_user_msgs_real": len(user_msgs),
            "turn_states": dict(states),
            "memories": {"total": len(mems), "active": len(active), "never_used": len(never_used)},
            "owner_dist": {k: v for k, v in owners.items()},
            "decisions": {"n": len(decs), "status": dict(dec_status)},
            "complaints": [{"ts": c["ts"], "text": mask(c["text"], 80), "speaker": c["speaker"]} for c in complaints],
            "dup_groups": len(dups),
        }, f, ensure_ascii=False, indent=1)
    print("\nreport saved:", os.path.join(OUT, "mem_audit.json"))


if __name__ == "__main__":
    main()
