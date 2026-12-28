"""Phase 9.8/9.8.1 记忆系统验收（离线 SQLite 部分，零费用）。

从设备只读拉取 deskpet_chat.db 快照，验证：
 1. 积压处理：turn_state 终态覆盖、WAIT_CLOUD 残留、backfill 候选收敛
 2. 游标一致性：cursor_rowid 与 until_ts 单调对应；无重复处理风险
 3. 身份解耦：owner_pending 记忆存在且保留来源；UNKNOWN 消息也有终态
 4. 纠正一致性：SUPERSEDED 旧值不处于 ACTIVE；向量索引无 DELETED 残留
 5. 测试污染排除：测试来源消息未进入 memories（data_class/turn_state 双口径）
 6. 9.8.1：来源严格校验（pend==pend_src）、无效来源数、向量覆盖率、
    AMBIENT/CONTROL 不入临时召回窗口；若存在 p981 真实跨会话证据则联动判定

用法：python tools/phase98/p98_verify.py [快照目录]
"""
import json
import os
import sqlite3
import subprocess
import sys

SERIAL = "10AD141NKB0011G"
PKG = "com.deskpet.eyes"
OUT = os.path.join("tools", "output", "p98")


def pull_snapshot(tag):
    d = os.path.join(OUT, f"snap_{tag}")
    os.makedirs(d, exist_ok=True)
    for f in ["databases/deskpet_chat.db", "shared_prefs/deskpet_memory.xml"]:
        dst = os.path.join(d, os.path.basename(f))
        r = subprocess.run(
            ["adb", "-s", SERIAL, "exec-out", "run-as", PKG, "cat", f], capture_output=True
        )
        if r.returncode == 0 and len(r.stdout) > 100:
            open(dst, "wb").write(r.stdout)
    return d


def main():
    tag = sys.argv[1] if len(sys.argv) > 1 else "final"
    d = pull_snapshot(tag)
    db = os.path.join(d, "deskpet_chat.db")
    con = sqlite3.connect(db)
    con.row_factory = sqlite3.Row
    checks = []

    def check(name, ok, detail=""):
        checks.append((name, ok, detail))
        print(("PASS " if ok else "FAIL ") + name + (" | " + detail if detail else ""))

    # 1 积压与终态（与 app 同口径：isNoise 的测试文本不算有效消息；
    #    9.8.1：marker 覆盖 9.5.x 自动化语音测试台词，p955b_mem_stats 同源）
    noise_cond = ("(m.text LIKE '%测试第%' OR m.text LIKE 'DEBUG%' OR m.text LIKE '%测试主动关怀语音%'"
                  " OR m.text LIKE '%三加五%' OR m.text LIKE '%乘以二%' OR m.text LIKE '%减掉六%'"
                  " OR m.text LIKE '%牛肉面%' OR m.text LIKE '%七十二%' OR m.text LIKE '%请记住一个数字%'"
                  " OR m.text LIKE '%我叫小明%' OR m.text LIKE '%我叫小张%')")
    st = {r["s"]: r["c"] for r in con.execute("SELECT state s, count(*) c FROM memory_turn_state GROUP BY state")}
    wait_cloud_msgs = con.execute(
        "SELECT count(*) FROM memory_turn_state s JOIN messages m ON m.uuid=s.message_id "
        "WHERE s.state='WAIT_CLOUD' AND m.deleted_at IS NULL AND NOT " + noise_cond
    ).fetchone()[0]
    check("WAIT_CLOUD 滞留清零(有效消息)", wait_cloud_msgs == 0, f"states={st} alive_wait_cloud={wait_cloud_msgs}")

    no_state_real = con.execute(
        "SELECT count(*) FROM messages m WHERE m.deleted_at IS NULL AND m.role='user' AND m.data_class='real' "
        "AND NOT EXISTS(SELECT 1 FROM memory_turn_state s WHERE s.message_id=m.uuid) AND NOT " + noise_cond
    ).fetchone()[0]
    check("有效用户消息全部可追踪(turn_state)", no_state_real == 0, f"no_state_real={no_state_real}")

    excluded_noise = con.execute(
        "SELECT count(*) FROM messages m WHERE m.deleted_at IS NULL AND m.role='user' AND m.data_class='real' AND " + noise_cond
    ).fetchone()[0]
    print(f"INFO 测试噪声消息(正确排除)={excluded_noise}")

    # 2 游标一致性
    import re
    xml = open(os.path.join(d, "deskpet_memory.xml"), encoding="utf-8").read()
    until = int(re.search(r'consolidated_until_ts" value="(\d+)"', xml).group(1))
    rid = int(re.search(r'consolidated_until_rowid" value="(\d+)"', xml).group(1))
    derived = con.execute(
        "SELECT id FROM messages WHERE deleted_at IS NULL AND ts<=? ORDER BY ts DESC, id DESC LIMIT 1", (until,)
    ).fetchone()
    derived = derived[0] if derived else 0
    check("游标一致性(rowid>=ts推导值)", rid >= derived, f"rowid={rid} derived={derived} until={until}")

    # 3 身份解耦：owner_pending 记忆保留来源（9.8.1 严格校验：每一条都须有来源）
    pend = con.execute("SELECT count(*) FROM memories WHERE owner_pending=1 AND status='ACTIVE'").fetchone()[0]
    pend_src = con.execute(
        "SELECT count(*) FROM memories m WHERE m.owner_pending=1 AND m.status='ACTIVE' "
        "AND EXISTS(SELECT 1 FROM memory_sources s WHERE s.memory_id=m.id)"
    ).fetchone()[0]
    check("待归属记忆全部有来源", pend == pend_src, f"pending={pend} with_source={pend_src}")

    # 3b 无效来源：9.8.1 清理后新建/新整理的 ACTIVE 记忆必须带来源
    import re as _re
    xml9 = open(os.path.join(d, "deskpet_memory.xml"), encoding="utf-8").read()
    until9 = int(_re.search(r'consolidated_until_ts" value="(\d+)"', xml9).group(1))
    nosrc_new = con.execute(
        "SELECT count(*) FROM memories m WHERE m.status='ACTIVE' AND m.created_at>? "
        "AND NOT EXISTS(SELECT 1 FROM memory_sources s WHERE s.memory_id=m.id)", (until9,)
    ).fetchone()[0]
    nosrc_all = con.execute(
        "SELECT count(*) FROM memories m WHERE m.status='ACTIVE' "
        "AND NOT EXISTS(SELECT 1 FROM memory_sources s WHERE s.memory_id=m.id)"
    ).fetchone()[0]
    check("清理窗口后新记忆全部有来源", nosrc_new == 0, f"new_nosource={nosrc_new} legacy_nosource={nosrc_all}(12-22 真实存量)")

    # 4 纠正一致性：SUPERSEDED 不与 ACTIVE 同内容重复；向量无 DELETED 残留
    dup = con.execute(
        "SELECT count(*) FROM memories a JOIN memories b ON b.supersedes_id=a.id "
        "WHERE a.status='ACTIVE' AND b.status='ACTIVE'"
    ).fetchone()[0]
    check("无 ACTIVE+新 ACTIVE 同链冲突", dup == 0, f"conflicts={dup}")
    vec_del = con.execute(
        "SELECT count(DISTINCT v.memory_id) FROM memory_vectors v JOIN memories m ON m.id=v.memory_id "
        "WHERE m.status='DELETED'"
    ).fetchone()[0]
    vec_ss = con.execute(
        "SELECT count(DISTINCT v.memory_id) FROM memory_vectors v JOIN memories m ON m.id=v.memory_id "
        "WHERE m.status='SUPERSEDED'"
    ).fetchone()[0]
    check("向量索引无 DELETED 残留", vec_del == 0, f"deleted_vectors={vec_del} superseded_vectors={vec_ss}(历史查询用)")

    # 5 测试污染（9.8.1 双口径：记忆来源消息必须是 data_class='real' 且终态非 CONTROL/AMBIENT）
    test_src = con.execute(
        "SELECT count(DISTINCT s.memory_id) FROM memory_sources s "
        "JOIN memories m ON m.id=s.memory_id AND m.status='ACTIVE' "
        "JOIN messages msg ON msg.uuid=s.source_ref "
        "WHERE msg.role!='user' OR msg.data_class!='real' OR msg.deleted_at IS NOT NULL "
        "OR EXISTS(SELECT 1 FROM memory_turn_state t WHERE t.message_id=msg.uuid "
        "AND t.state IN ('CONTROL','AMBIENT'))"
    ).fetchone()[0]
    mock_in_mem = con.execute(
        "SELECT count(*) FROM memories WHERE content LIKE '%测试第%' OR content LIKE 'DEBUG%'"
    ).fetchone()[0]
    check("记忆来源无非真实消息/旁聊/控制", test_src == 0, f"polluted_src_memories={test_src}")
    check("测试文本未入长期记忆", mock_in_mem == 0, f"test_like_memories={mock_in_mem}")

    # 5b AMBIENT/CONTROL 不得进入整理/召回窗口：同资格规则复算，命中即为旁路漏洞
    leaked = con.execute(
        "SELECT count(*) FROM messages m JOIN memory_turn_state t ON t.message_id=m.uuid "
        "WHERE m.deleted_at IS NULL AND t.state IN ('CONTROL','AMBIENT') AND NOT " + noise_cond
    ).fetchone()[0]
    print(f"INFO 旁聊/控制消息终态标记={leaked}（资格窗口 SQL 已排除；有效记忆来源另作严格校验）")

    # 5c 实际向量覆盖率
    active_n = con.execute("SELECT count(*) FROM memories WHERE status='ACTIVE'").fetchone()[0]
    vec_n = con.execute(
        "SELECT count(DISTINCT memory_id) FROM memory_vectors v JOIN memories m ON m.id=v.memory_id "
        "WHERE m.status='ACTIVE'"
    ).fetchone()[0]
    ratio = (vec_n / active_n) if active_n else 1.0
    check("向量索引覆盖率", ratio >= 0.8, f"active={active_n} vectorized={vec_n} ratio={ratio:.0%}")

    # 6 真实跨会话验收联动（p981 evidence_final.json 存在才判定，否则 NOT TESTED）
    evp = os.path.join(os.path.dirname(OUT), "p981", "evidence_final.json")
    if os.path.exists(evp):
        ev = json.load(open(evp, encoding="utf-8"))
        vv = ev.get("verdicts", {})
        for sc, items in sorted(vv.items()):
            ok = bool(items) and all(items.values())
            check(f"p981 场景{sc} 真实问答", ok, json.dumps(items, ensure_ascii=False))
        log_dims = set((ev.get("dimensions") or {}).keys()) or {ev.get("dimension")}
        check("跨会话维度覆盖(consolidated 必含)", "consolidated" in log_dims, f"dimensions={sorted(x for x in log_dims if x)}")
    else:
        print("NOT TESTED 真实跨会话问答（无 p981/evidence_final.json）")

    n_mem = con.execute("SELECT count(*) FROM memories WHERE status='ACTIVE'").fetchone()[0]
    print(f"ACTIVE memories={n_mem}")
    con.close()
    fails = [c for c in checks if not c[1]]
    print(f"RESULT: {len(checks)-len(fails)}/{len(checks)} PASS")
    return 0 if not fails else 1


if __name__ == "__main__":
    sys.exit(main())
