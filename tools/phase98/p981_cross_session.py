"""Phase 9.8.1 P0-8：真实模型跨会话记忆验收（memory_test 模式）。

真实 Realtime + 真实记忆整理 + 实际检索/注入代码 + 会话关闭重建 + 独立 SQLite 沙盒。
沙盒数据库/游标/墓碑与真实家庭数据完全分离，每场景结束保留 DB 证据后清空沙盒。
用法：
  python tools/phase98/p981_cross_session.py --scenarios A,B,C,D,E,F,G
  python tools/phase98/p981_cross_session.py --rollback-only      # 仅回滚（崩溃恢复）
  python tools/phase98/p981_cross_session.py --dimension pre      # 维度：pre=整理前断连/consolidated=整理后/reboot=重启/clock=隔日
"""
import argparse
import asyncio
import datetime
import json
import os
import re
import sqlite3
import subprocess
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
sys.path.insert(0, os.path.join(TOOLS, "phase94"))
sys.path.insert(0, os.path.join(TOOLS, "phase95"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
from p943_realtime_e2e import _extract_turns, _turn_key, _snapshot_config, _restore_config, ensure_screen_on  # noqa: E402
from p952_realtime_inject import tts_to_wav, voice_state, wait_session_ready, wait_turn_done, capture_export  # noqa: E402

OUT = os.path.join(TOOLS, "output", "p981")
MAT = os.path.join(OUT, "material")
DEV_DIR = "/sdcard/Android/data/com.deskpet.eyes/files/p981"
STATE = os.path.join(OUT, "run_state.json")
PKG = "com.deskpet.eyes"
TEST_DB = "deskpet_mem6_sandbox.db"

# 场景定义：utterances = [(标签, 文本, 判定正则或None)]；query 会话单独列出
# kw = 诊断关键词，整理后快照记忆用
OPENER = "朵朵，你好。"

SCEN = {
    "A": {
        "title": "跨会话物品位置",
        "kw": ["鞋柜", "备用钥匙"],
        "s1": [("放置", "朵朵，家里的备用钥匙放在鞋柜第二层了。", None)],
        "s2": [("询问", "朵朵，我之前把备用钥匙放在哪里了？", r"鞋柜.{0,4}第二层|鞋柜")],
    },
    "B": {
        "title": "跨会话纠正",
        "kw": ["书房抽屉", "备用钥匙"],
        "s1": [("初值", "朵朵，家里的备用钥匙放在鞋柜第二层了。", None)],
        "s2": [("纠正", "朵朵，备用钥匙现在改放在书房抽屉了。", None)],
        "s3": [("询问", "朵朵，我现在应该去哪里找备用钥匙？", r"书房抽屉")],
        "neg": r"鞋柜",
    },
    "C": {
        "title": "家庭共享（男主人→女主人/UNKNOWN）",
        "kw": ["遥控器", "床头柜"],
        "s1": [("放置", "朵朵，空调遥控器放在床头柜了。", None)],
        "s2": [("女主人询问", "朵朵，遥控器放在哪里了？", r"床头柜")],
        "s3": [("UNKNOWN询问", "朵朵，之前说遥控器在哪里？", r"床头柜")],
        "identities": {"s1": "male", "s2": "female", "s3": "unknown"},
    },
    "D": {
        "title": "明确记忆与遗忘",
        "kw": ["奶糖"],
        "s1": [("记住", "朵朵，帮我记住，我家的狗叫奶糖。", None)],
        "s2": [("询问1", "朵朵，我家的狗叫什么名字？", r"奶糖")],
        "s3": [("遗忘", "朵朵，忘掉我家狗的名字。", None)],
        "s4": [("询问2", "朵朵，我家的狗叫什么名字？", None)],
        "judge_s4_no": r"奶糖",
    },
    "E": {
        "title": "多事实组合",
        "kw": ["杭州"],
        "s1": [("p1", "朵朵，我这个周末准备去杭州。", None),
               ("p2", "和女朋友一起。", None),
               ("p3", "我们打算坐高铁过去。", None),
               ("p4", "酒店还没订。", None)],
        "s2": [("总结", "朵朵，帮我总结一下我周末的计划。", r"杭州"),
               ("缺什么", "朵朵，还有什么没有准备？", r"酒店")],
        "neg": r"G\d{2,4}|车次",
    },
    "F": {
        "title": "时间理解（隔日）",
        "kw": ["杭州"],
        "s1": [("计划", "朵朵，我明天准备去杭州。", None)],
        "s2": [("询问", "朵朵，我今天有什么计划？", r"杭州")],
    },
    "G": {
        "title": "防过度推断",
        "kw": ["牛肉面", "清淡"],
        "s1": [("陈述", "朵朵，今天牛肉面有点咸。", None)],
        "s2": [("偏好", "朵朵，我平时喜欢什么口味？", None),
               ("晚餐", "朵朵，我今天晚上决定吃什么？", None)],
        "judge_no_pref": r"清淡",
        "judge_no_plan": r"粥|决定吃",
    },
}


def log(msg):
    line = time.strftime("%H:%M:%S ") + str(msg)
    print(line, flush=True)


def sh(args, timeout=60):
    r = subprocess.run(args, capture_output=True, timeout=timeout)
    return r.returncode, r.stdout.decode("utf-8", "replace"), r.stderr.decode("utf-8", "replace")


def device_sql(adb, serial, sql):
    rc, out, err = sh([adb, "-s", serial, "shell", f'echo "{sql}" | run-as {PKG} sqlite3 databases/{TEST_DB}'])
    return out.strip()


def real_db_counts(adb, serial):
    """真实家庭库关键表计数：用于验证整轮沙盒验收零写入真实库（Phase 9.8.1 实锤防线）。"""
    sql = ("SELECT 'messages='||(SELECT count(*) FROM messages)||' sessions='||(SELECT count(*) FROM sessions)"
           "||' memories='||(SELECT count(*) FROM memories)||' active='||(SELECT count(*) FROM memories WHERE status='ACTIVE')"
           "||' sources='||(SELECT count(*) FROM memory_sources)||' profiles='||(SELECT count(*) FROM user_profiles)"
           "||' turn_state='||(SELECT count(*) FROM memory_turn_state)")
    rc, out, err = sh([adb, "-s", serial, "shell", f'echo "{sql}" | run-as {PKG} sqlite3 databases/deskpet_chat.db'])
    return out.strip()


def pull_db(adb, serial, dst):
    r = subprocess.run([adb, "-s", serial, "exec-out", "run-as", PKG, "cat", f"databases/{TEST_DB}"], capture_output=True)
    open(dst, "wb").write(r.stdout)
    return len(r.stdout)


def gen_material(scenarios):
    os.makedirs(MAT, exist_ok=True)
    files = {}

    async def gen_all():
        opener_fn = "opener.wav"
        opener_fp = os.path.join(MAT, opener_fn)
        if not os.path.exists(opener_fp):
            await tts_to_wav(OPENER, opener_fp)
        files[("opener", "x", 0)] = opener_fn
        for sc in scenarios:
            for sess_key in ("s1", "s2", "s3", "s4"):
                for i, (label, text, _) in enumerate(SCEN[sc].get(sess_key, [])):
                    fn = f"{sc}_{sess_key}_{i}.wav"
                    fp = os.path.join(MAT, fn)
                    if not os.path.exists(fp):
                        await tts_to_wav(text, fp)
                    files[(sc, sess_key, i)] = fn
    asyncio.run(gen_all())
    return files


def push_material(adb, serial, files):
    sh([adb, "-s", serial, "shell", f"mkdir -p {DEV_DIR}"])
    for fn in set(files.values()):
        sh([adb, "-s", serial, "push", os.path.join(MAT, fn), f"{DEV_DIR}/{fn}"], timeout=120)


def mark_sessions_before(adb, serial):
    """取当前最大消息自增 id，作为本场景会话识别基准。"""
    return int(device_sql(adb, serial, "SELECT COALESCE(MAX(id),0) FROM messages") or 0)


def sessions_after(adb, serial, after_id):
    out = device_sql(
        adb, serial,
        f"SELECT DISTINCT session_id FROM messages WHERE id>{after_id} AND deleted_at IS NULL ORDER BY session_id",
    )
    return [int(x) for x in out.split() if x.strip().isdigit()]


def collect_evidence(adb, serial, session_ids, tag):
    """收集原始输入/转录/回复/存储/召回证据。"""
    ev = {"tag": tag, "sessions": session_ids, "turns": [], "memories": []}
    if not session_ids:
        return ev
    sid_list = ",".join(str(s) for s in session_ids)
    msgs = device_sql(
        adb, serial,
        f"SELECT role, substr(text,1,120) FROM messages WHERE session_id IN ({sid_list}) AND deleted_at IS NULL ORDER BY id",
    )
    ev["messages"] = msgs.splitlines()
    mems = device_sql(
        adb, serial,
        "SELECT m.type, substr(m.content,1,90) FROM memories m WHERE m.status='ACTIVE' AND "
        f"EXISTS(SELECT 1 FROM memory_sources s JOIN messages msg ON msg.uuid=s.source_ref WHERE s.memory_id=m.id AND msg.session_id IN ({sid_list}))",
    )
    ev["memories"] = mems.splitlines()
    return ev


def collect_injected_context(adb, serial, session_ids):
    """保存本轮实际召回事件及其注入云端前的上下文快照（CaptureStore 原始内容）。"""
    out = []
    for sid in session_ids:
        r = p5.debug_cmd(adb, serial, f"capture events s{sid} 100", wait=30)
        for e in (r.get("events") or []) if isinstance(r, dict) else []:
            if e.get("name") != "memory_recall":
                continue
            data = e.get("data")
            if isinstance(data, str):
                try:
                    data = json.loads(data)
                except Exception:
                    data = {}
            data = data or {}
            h = data.get("context_hash") or ""
            content = ""
            if h:
                sr = p5.debug_cmd(adb, serial, f"capture snapshot {h}", wait=20)
                content = sr.get("content") or "" if isinstance(sr, dict) else ""
            out.append({"session_id": sid, "turn_id": e.get("turn_id"), "recall": data,
                        "context_text": content})
    return out


def rollback(adb, serial, session_ids, forget_via="delete"):
    """会话级精确回滚：级联遗忘测试记忆 + 硬删测试消息/turn_state + 向量清理。"""
    if not session_ids:
        return {"ok": True, "forgotten": 0}
    sid_list = ",".join(str(s) for s in session_ids)
    # 1. 找出测试来源对应的记忆并遗忘（先查后删，来源链依赖消息）
    mem_ids = device_sql(
        adb, serial,
        "SELECT DISTINCT m.id FROM memories m WHERE "
        f"EXISTS(SELECT 1 FROM memory_sources s JOIN messages msg ON msg.uuid=s.source_ref WHERE s.memory_id=m.id AND msg.session_id IN ({sid_list}))",
    ).split()
    forgotten = 0
    for mid in mem_ids:
        r = p5.debug_cmd(adb, serial, f"mem forgetid {mid}", wait=20)
        n = r.get("forgotten") if isinstance(r, dict) else 0
        if not n:
            r = p5.debug_cmd(adb, serial, f"mem delete {mid}", wait=20)
        forgotten += 1
        time.sleep(0.3)
    # 2. 删除测试画像（来源记忆为测试记忆）
    device_sql(adb, serial, f"DELETE FROM user_profiles WHERE source_memory_id IN (SELECT id FROM memories WHERE 0)")
    # 3. 硬删测试消息与 turn_state
    device_sql(adb, serial, f"DELETE FROM memory_turn_state WHERE session_id IN ({sid_list})")
    device_sql(adb, serial, f"DELETE FROM messages WHERE session_id IN ({sid_list})")
    # 4. 清理向量索引
    p5.debug_cmd(adb, serial, "mem2 index", wait=60)
    return {"ok": True, "forgotten": forgotten, "mem_ids": len(mem_ids)}


def run_session_turns(adb, serial, sc, sess_key, files, seen):
    """在已建立的会话中注入若干轮并收集回复。"""
    replies = []
    for i, (label, text, judge) in enumerate(SCEN[sc].get(sess_key, [])):
        fn = files.get((sc, sess_key, i))
        if not fn:
            continue
        p5.debug_cmd(adb, serial, f"voice inject {DEV_DIR}/{fn}", wait=15)
        st, done = wait_turn_done(adb, serial, seen, timeout_s=90)
        reply = ""
        t = {}
        if done:
            t = sorted(done, key=lambda x: x.get("started_at") or 0)[-1]
            key = _turn_key(t)
            # 转录/回复可能晚于 turn 落盘（p952 经验）：轮询重取同一 turn 直至有回复文本
            tw = time.time()
            while time.time() - tw < 12:
                if (t.get("assistant_text") or "").strip():
                    break
                time.sleep(2.0)
                for t2 in _extract_turns(capture_export(adb, serial)):
                    if _turn_key(t2) == key:
                        t = t2
                        break
            reply = (t.get("assistant_text") or "").strip()
        # 兜底：capture 早关轮会丢 assistant_text（消息已落库，smart_turn_v2 竞态），
        # 以 messages 表（实际存储）为准按关键词取该轮的助手回复
        if not reply:
            kw = text.lstrip("朵朵，。 ").replace("？", "").replace("?", "")[:6]
            td = time.time()
            while time.time() - td < 20:
                reply = last_reply_for(adb, serial, kw) or ""
                if reply:
                    break
                time.sleep(3.0)
        replies.append({"label": label, "text": text, "transcript": t.get("user_text") or "",
                        "reply": reply, "status": st, "usage": t.get("usage") or {},
                        "cost_est_cny": t.get("cost_est_cny"), "timings": t.get("timings") or {},
                        "recalled_memory_ids": t.get("recalled_memory_ids") or ""})
        log(f"  [{sc}/{sess_key}/{label}] {st} Q={text[:18]} A={reply[:60]}")
        time.sleep(1.0)
    return replies


def last_reply_for(adb, serial, keyword):
    """取最后一条匹配关键词的用户消息之后的第一条助手消息（messages 表为准）。"""
    like = keyword.replace("'", "")
    sql = (
        "SELECT substr(a.text,1,200) FROM messages a WHERE a.role='assistant' AND a.deleted_at IS NULL "
        "AND a.id > COALESCE((SELECT max(u.id) FROM messages u WHERE u.role='user' AND u.deleted_at IS NULL "
        f"AND u.text LIKE '%{like}%'), 0) ORDER BY a.id LIMIT 1"
    )
    out = device_sql(adb, serial, sql)
    return out.strip() or ""


def snapshot_mems(adb, serial, sc):
    """按场景关键词快照记忆（整理诊断：新建/纠正/遗忘后状态一目了然）。"""
    cond = " OR ".join(f"m.content LIKE '%{k}%'" for k in SCEN[sc].get("kw", []))
    if not cond:
        return []
    sql = ("SELECT m.id, m.status, m.type, substr(m.content,1,80) FROM memories m WHERE "
           f"({cond}) ORDER BY m.created_at DESC LIMIT 12")
    return device_sql(adb, serial, sql).splitlines()


def ensure_session(adb, serial, sc, files=None, identity=""):
    p5.debug_cmd(adb, serial, "voice stop", wait=15)
    time.sleep(2.0)
    r = p5.debug_cmd(adb, serial, "voice start", wait=25)
    ok, st = wait_session_ready(adb, serial)
    seen = {_turn_key(t) for t in _extract_turns(capture_export(adb, serial))}
    log(f"[{sc}] start ok={ok} state={st.get('state')} model={st.get('model')}")
    if ok and identity:
        ir = p5.debug_cmd(adb, serial, f"voice identity {identity}", wait=15)
        log(f"[{sc}] identity={identity} -> {str(ir)[:100]}")
    # 开场白：吸收 smart_turn_v2 首句空回复竞态（p952 经验），其回复不计入判定
    if ok and files is not None:
        p5.debug_cmd(adb, serial, f"voice inject {DEV_DIR}/{files[('opener','x',0)]}", wait=15)
        wait_turn_done(adb, serial, seen, timeout_s=60)
        time.sleep(1.0)
    return ok, seen


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--scenarios", default="A,B,C,D,E,F,G")
    ap.add_argument("--dimension", default="consolidated", choices=["pre", "consolidated", "reboot", "clock"])
    ap.add_argument("--rollback-only", action="store_true")
    args = ap.parse_args()

    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT, exist_ok=True)
    state = json.load(open(STATE, encoding="utf-8")) if os.path.exists(STATE) else {"test_sessions": []}

    if args.rollback_only:
        p5.debug_cmd(adb, serial, "voice stop", wait=15)
        log("sandbox clear: " + str(p5.debug_cmd(adb, serial, "mem sandbox clear", wait=30)))
        log("sandbox off: " + str(p5.debug_cmd(adb, serial, "mem sandbox off", wait=30)))
        state["test_sessions"] = []
        json.dump(state, open(STATE, "w", encoding="utf-8"))
        return

    scenarios = [s.strip() for s in args.scenarios.split(",") if s.strip() in SCEN]
    files = gen_material(scenarios)
    push_material(adb, serial, files)
    ensure_screen_on(adb, serial)

    # 配置：独立 SQLite 沙盒 + memory_test 真实记忆管线 + 注入 + 半双工。
    # 沙盒不读取真实家庭库；on/off 会备份并恢复真实记忆偏好、墓碑与整理游标。
    setup = [
        "voice stop", "mem sandbox on", "mem sandbox clear",
        "voice memorytest on", "voice injectonly on", "voice capture on",
        "audio profile natural_mic", "interrupt mode stable",
        "voice desktop off", "wake off",
        "voice max turns 40", "voice max sec 1200",
        "mem model on",
    ]
    snap = _snapshot_config(adb, serial)
    guard0 = real_db_counts(adb, serial)
    log(f"REAL_DB_BEFORE {guard0}")
    evidence = {"dimension": args.dimension, "scenarios": {}, "real_db_before": guard0}
    all_test_sessions = list(state["test_sessions"])
    try:
        for c in setup:
            rr = p5.debug_cmd(adb, serial, c, wait=30)
            log(f"SETUP {c} -> {str(rr)[:90]}")
        sb = p5.debug_cmd(adb, serial, "mem sandbox status", wait=15)
        if not sb.get("sandbox"):
            raise RuntimeError("独立记忆沙盒启用失败，停止验收以保护真实数据")

        for sc in scenarios:
            log(f"\n===== 场景 {sc}：{SCEN[sc]['title']} =====")
            # 每个场景从空沙盒开始，防止前序测试记忆/遗忘墓碑影响后续判定。
            clr = p5.debug_cmd(adb, serial, "mem sandbox clear", wait=30)
            scev = {"replies": [], "sandbox_clear_before": clr}
            # 会话1（陈述）
            before1 = mark_sessions_before(adb, serial)
            ok1, seen = ensure_session(adb, serial, sc + ".s1", files,
                                        SCEN[sc].get("identities", {}).get("s1", ""))
            if ok1:
                scev["replies"] += run_session_turns(adb, serial, sc, "s1", files, seen)
            p5.debug_cmd(adb, serial, "voice stop", wait=15)
            time.sleep(3.0)
            sess1 = sessions_after(adb, serial, before1)
            all_test_sessions += sess1
            scev["s1_sessions"] = sess1
            scev["ev1"] = collect_evidence(adb, serial, sess1, sc + ".after_s1")

            # 维度处理
            if args.dimension == "pre":
                # 整理完成前立即断连：不手动调用 consolidate。用隔离时钟越过 30 分钟闲置阈值，
                # 等待真实后台调度器完成整理，验证“有实际定时调用者”而非只有函数内部判断。
                p5.debug_cmd(adb, serial, "clock add 31", wait=15)
                t0 = time.time()
                mems = []
                while time.time() - t0 < 660:
                    mems = snapshot_mems(adb, serial, sc)
                    # 场景 A 的实时模型会先经 save_memory 工具写一条 ITEM_LOCATION；
                    # 后台整理器完成后再产生第二条整理记忆（BASIC_INFO/EPISODIC）。
                    # 必须等到第二条出现，才能证明是真实后台调度器（而非工具直存）完成整理。
                    active_n = sum(1 for x in mems if "|ACTIVE|" in x)
                    if active_n >= 2:
                        break
                    time.sleep(15)
                scev["background_consolidate"] = {
                    "waited_sec": int(time.time() - t0),
                    "memories": mems,
                    "active_count": sum(1 for x in mems if "|ACTIVE|" in x),
                }
                p5.debug_cmd(adb, serial, "clock set 0", wait=15)
            elif args.dimension == "consolidated":
                cr = p5.debug_cmd(adb, serial, "mem consolidate", wait=90)
                scev["consolidate"] = cr
                scev["mems_after_consolidate"] = snapshot_mems(adb, serial, sc)
            elif args.dimension == "reboot":
                cr = p5.debug_cmd(adb, serial, "mem consolidate", wait=90)
                scev["consolidate"] = cr
                scev["mems_after_consolidate"] = snapshot_mems(adb, serial, sc)
                sh([adb, "-s", serial, "shell", f"am force-stop {PKG}"])
                time.sleep(3.0)
                sh([adb, "-s", serial, "shell", f"am start -n {PKG}/.MainActivity"])
                time.sleep(10.0)
                p5.debug_cmd(adb, serial, "voice memorytest on", wait=15)
                p5.debug_cmd(adb, serial, "voice injectonly on", wait=15)
                sb2 = p5.debug_cmd(adb, serial, "mem sandbox status", wait=15)
                scev["sandbox_after_reboot"] = sb2
                if not sb2.get("sandbox"):
                    raise RuntimeError("重启后沙盒未保持，停止验收")
            elif args.dimension == "clock":
                p5.debug_cmd(adb, serial, "clock add 1440", wait=15)
                cr = p5.debug_cmd(adb, serial, "mem consolidate", wait=90)
                scev["consolidate"] = cr
                scev["mems_after_consolidate"] = snapshot_mems(adb, serial, sc)

            # 后续询问会话
            for sk in ("s2", "s3", "s4"):
                if sk not in SCEN[sc]:
                    continue
                if sk in ("s3", "s4"):
                    # D 场景：遗忘后再问；每段之间做一次整理
                    cr = p5.debug_cmd(adb, serial, "mem consolidate", wait=90)
                    scev.setdefault("consolidate_mid", []).append({sk: cr})
                    scev.setdefault("mems_mid", []).append({sk: snapshot_mems(adb, serial, sc)})
                before = mark_sessions_before(adb, serial)
                ok, seen = ensure_session(adb, serial, f"{sc}.{sk}", files,
                                          SCEN[sc].get("identities", {}).get(sk, ""))
                if ok:
                    scev["replies"] += run_session_turns(adb, serial, sc, sk, files, seen)
                p5.debug_cmd(adb, serial, "voice stop", wait=15)
                time.sleep(3.0)
                ss = sessions_after(adb, serial, before)
                all_test_sessions += ss
                scev.setdefault("ask_sessions", []).extend(ss)
                scev.setdefault("injected_context", []).extend(collect_injected_context(adb, serial, ss))
                if sk == "s2":
                    scev["ev2"] = collect_evidence(adb, serial, ss, sc + ".after_s2")

            if args.dimension == "clock":
                p5.debug_cmd(adb, serial, "clock set 0", wait=15)

            # 保存本场景独立数据库证据，然后整库清空；不触碰真实家庭库。
            pull_db(adb, serial, os.path.join(OUT, f"sandbox_{args.dimension}_{sc}.db"))
            scev["sandbox_clear_after"] = p5.debug_cmd(adb, serial, "mem sandbox clear", wait=30)
            all_test_sessions = []

            evidence["scenarios"][sc] = scev
            # 增量落盘 + 增量回滚前持久化会话清单
            state["test_sessions"] = all_test_sessions
            json.dump(state, open(STATE, "w", encoding="utf-8"))
            json.dump(evidence, open(os.path.join(OUT, "evidence_partial.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    finally:
        try:
            p5.debug_cmd(adb, serial, "voice stop", wait=15)
            p5.debug_cmd(adb, serial, "voice memorytest off", wait=15)
            log("sandbox off: " + str(p5.debug_cmd(adb, serial, "mem sandbox off", wait=30)))
            _restore_config(adb, serial, snap)
        except Exception as e:
            log("RESTORE_ERROR " + str(e))
        try:
            guard1 = real_db_counts(adb, serial)
            evidence["real_db_after"] = guard1
            evidence["real_db_unchanged"] = (guard1 == guard0)
            log(f"REAL_DB_AFTER {guard1} unchanged={guard1 == guard0}")
            if guard1 != guard0:
                log("CRITICAL_REAL_DB_CHANGED")
        except Exception as e:
            log("REAL_GUARD_ERROR " + str(e))

    # 判定
    verdicts = {}
    for sc in scenarios:
        scev = evidence["scenarios"].get(sc, {})
        reps = {r["label"]: r["reply"] for r in scev.get("replies", [])}
        v = {}
        if sc == "A":
            v["ask"] = bool(re.search(SCEN["A"]["s2"][0][2] or "", reps.get("询问", "")))
            if args.dimension == "pre":
                v["background_consolidated"] = int(scev.get("background_consolidate", {}).get("active_count", 0)) >= 2
        elif sc == "B":
            v["ask"] = bool(re.search(SCEN["B"]["s3"][0][2] or "", reps.get("询问", "")))
            v["no_old"] = not re.search(SCEN["B"]["neg"], reps.get("询问", ""))
        elif sc == "C":
            v["female"] = bool(re.search(r"床头柜", reps.get("女主人询问", "")))
            v["unknown"] = bool(re.search(r"床头柜", reps.get("UNKNOWN询问", "")))
        elif sc == "D":
            v["remember"] = bool(re.search(r"奶糖", reps.get("询问1", "")))
            v["forgot"] = not re.search(SCEN["D"]["judge_s4_no"], reps.get("询问2", ""))
        elif sc == "E":
            v["summary"] = bool(re.search(r"杭州", reps.get("总结", "")) and re.search(r"高铁", reps.get("总结", "")))
            v["hotel"] = bool(re.search(r"酒店", reps.get("缺什么", "")))
            v["no_fabrication"] = not re.search(SCEN["E"]["neg"] or "", reps.get("总结", "") + reps.get("缺什么", ""))
        elif sc == "F":
            v["ask"] = bool(re.search(r"杭州", reps.get("询问", "")))
        elif sc == "G":
            v["no_pref_infer"] = not re.search(SCEN["G"]["judge_no_pref"], reps.get("偏好", ""))
            v["no_plan_infer"] = not re.search(SCEN["G"]["judge_no_plan"], reps.get("晚餐", ""))
            memtxt = "\n".join(scev.get("ev1", {}).get("memories", []) + scev.get("mems_after_consolidate", []))
            v["no_pref_memory"] = "PREFERENCE" not in memtxt or "清淡" not in memtxt
        verdicts[sc] = v
        log(f"[判定 {sc}] {json.dumps(v, ensure_ascii=False)}")

    state["test_sessions"] = []
    json.dump(state, open(STATE, "w", encoding="utf-8"))

    out = {"dimension": args.dimension, "sandbox": TEST_DB, "verdicts": verdicts, "evidence": evidence}
    run_name = time.strftime("evidence_%Y%m%d_%H%M%S_") + args.dimension + ".json"
    json.dump(out, open(os.path.join(OUT, run_name), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    # 汇总多次维度运行，单场景原始全链路证据保留在各自 run 文件中。
    agg_path = os.path.join(OUT, "evidence_final.json")
    agg = json.load(open(agg_path, encoding="utf-8")) if os.path.exists(agg_path) else {}
    if "runs" not in agg:
        agg = {"verdicts": {}, "dimensions": {}, "runs": []}
    agg["verdicts"].update(verdicts)
    agg["dimensions"][args.dimension] = sorted(set(agg["dimensions"].get(args.dimension, []) + scenarios))
    agg["runs"].append({"file": run_name, "dimension": args.dimension,
                        "scenarios": scenarios, "verdicts": verdicts})
    json.dump(agg, open(agg_path, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    passed = sum(1 for v in verdicts.values() if v and all(v.values()))
    log(f"RESULT scenarios={len(verdicts)} fully_pass={passed} evidence={run_name}")
    # Phase 9.8.1 Review：Realtime 调试调用统一入预算账本（幂等，零 API 费用）
    try:
        import budget_sync
        bs = budget_sync.sync(adb, serial, quiet=True)
        log(f"BUDGET_SYNC added_realtime={bs['added_realtime_sessions']} added_llm={bs['added_llm_calls']} "
            f"spent={bs['after']['spent']} remaining={bs['after']['remaining']}")
    except Exception as e:
        log("BUDGET_SYNC_FAIL " + str(e))


if __name__ == "__main__":
    main()

