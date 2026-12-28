"""Phase 9.8.1 P0-1/P0-3：记忆污染溯源扫描（本地只读）。

判定口径：
- 测试素材标记（与 p955b TEST_MARKERS 及 p952 场景脚本逐字比对）
- 会话级证据：同一会话出现 >=2 条标记消息 → 测试会话；
  或 capture 库同 id 会话 class != real → 测试会话
- 记忆分类：
  confirmed = 全部来源消息都属于测试会话/标记消息
  mixed     = 部分来源测试、部分真实
  real      = 无任何测试来源
"""
import sqlite3, json, datetime, re, os, sys

SNAP = sys.argv[1] if len(sys.argv) > 1 else "tools/output/p98/snap_final"
DB = os.path.join(SNAP, "deskpet_chat.db")
CAP = os.path.join(SNAP, "deskpet_capture.db")

TEST_MARKERS = ["三加五", "乘以二", "减掉六", "牛肉面", "去杭州", "七十二",
                "我叫小明", "我叫小张", "请记住一个数字", "测试第", "时间问句"]
# p952 场景逐字台词（比宽泛标记更精确）
VERBATIM = ["朵朵，我今天中午吃了牛肉面。", "但是有点咸。", "那我晚上应该吃什么比较好？",
            "朵朵，我准备明天去杭州玩。", "和我女朋友一起。", "我们两个人坐高铁过去。",
            "朵朵，请记住一个数字，七十二。", "我中午吃了什么？", "再乘以二呢？", "再减掉六呢？"]

chat = sqlite3.connect(DB)
chat.row_factory = sqlite3.Row
cap = sqlite3.connect(CAP)
cap.row_factory = sqlite3.Row


def ts(ms):
    return datetime.datetime.fromtimestamp(ms / 1000).strftime("%m-%d %H:%M")


# 1. capture 非真实会话集合
cap_bad_sessions = set()
for r in cap.execute("SELECT id, data_class FROM sessions"):
    if r["data_class"] and r["data_class"] != "real":
        cap_bad_sessions.add(r["id"])

# 2. 消息级测试判定
test_msgs = {}   # uuid -> (session_id, 命中依据)
sess_hits = {}   # session_id -> [uuid]
for r in chat.execute("SELECT uuid, session_id, text, data_class, ts FROM messages WHERE deleted_at IS NULL AND role='user'"):
    t = (r["text"] or "").strip()
    hit = None
    if any(m in t for m in TEST_MARKERS):
        hit = "marker"
    elif t in VERBATIM:
        hit = "verbatim"
    elif r["data_class"] and r["data_class"] != "real":
        hit = "class:" + r["data_class"]
    if hit:
        test_msgs[r["uuid"]] = (r["session_id"], hit, ts(r["ts"]))
        sess_hits.setdefault(r["session_id"], []).append(r["uuid"])

test_sessions = set()
for sid, uuids in sess_hits.items():
    if sid in cap_bad_sessions or len(uuids) >= 2:
        test_sessions.add(sid)
# 单条标记消息的会话：仅标记为疑似
suspect_sessions = set(s for s in sess_hits if s not in test_sessions)

print(f"测试消息 {len(test_msgs)} 条；确认测试会话 {len(test_sessions)} 个；疑似会话 {len(suspect_sessions)} 个")

# 3. 记忆分类
mems = chat.execute("SELECT id, type, owner, owner_pending, content, created_at, status FROM memories").fetchall()
report = {"confirmed": [], "mixed": [], "suspect": [], "real": [], "no_source": []}
for m in mems:
    srcs = chat.execute("SELECT source_ref FROM memory_sources WHERE memory_id=?", (m["id"],)).fetchall()
    src_msgs = []
    for s in srcs:
        msg = chat.execute(
            "SELECT uuid, session_id, text, ts, data_class FROM messages WHERE uuid=?", (s["source_ref"],),
        ).fetchone()
        if msg:
            src_msgs.append(msg)
    if not src_msgs:
        if m["status"] == "ACTIVE":
            report["no_source"].append(m)
        continue
    # 关键词/逐字台词只构成疑似；确认污染必须有测试会话或非 real data_class 证据。
    def source_state(x):
        if x["session_id"] in test_sessions or (x["data_class"] and x["data_class"] != "real"):
            return "test"
        return "suspect" if x["uuid"] in test_msgs else "real"

    states = [source_state(x) for x in src_msgs]
    entry = {
        "id": m["id"], "type": m["type"], "owner": m["owner"], "status": m["status"],
        "content": m["content"][:90], "created": ts(m["created_at"]),
        "sources": [{"source_ref": x["uuid"], "session": x["session_id"],
                     "text": (x["text"] or "")[:40], "test": state == "test", "state": state}
                    for x, state in zip(src_msgs, states)],
    }
    if states and all(x == "test" for x in states):
        report["confirmed"].append(entry)
    elif "test" in states:
        report["mixed"].append(entry)
    elif "suspect" in states:
        report["suspect"].append(entry)
    else:
        report["real"].append(entry)

print(f"\n记忆分类: confirmed={len(report['confirmed'])} mixed={len(report['mixed'])} suspect={len(report['suspect'])} real={len(report['real'])} no_source_active={len(report['no_source'])}")
print("\n== 确认污染（全部来源为测试）==")
for e in report["confirmed"]:
    print(f"{e['created']} {e['type'][:4]} {e['owner'] or '-'} | {e['content']}")
print("\n== 混合来源 ==")
for e in report["mixed"]:
    print(f"{e['created']} {e['type'][:4]} {e['owner'] or '-'} | {e['content']}")
    for s in e["sources"]:
        tag = "TEST" if s["test"] else "real"
        print(f"    [{tag}] sess={s['session']} {s['text']}")

json.dump({k: [dict(x) if isinstance(x, dict) else {"id": x["id"], "content": x["content"]} for x in v]
           for k, v in report.items()},
          open("tools/output/p98/pollution_report.json", "w", encoding="utf-8"),
          ensure_ascii=False, indent=1)
chat.close()
cap.close()
print("\nsaved pollution_report.json")
