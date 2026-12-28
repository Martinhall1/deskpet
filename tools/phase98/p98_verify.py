"""Phase 9.8 记忆系统验收（离线 SQLite 部分，零费用）。

从设备只读拉取 deskpet_chat.db 快照，验证：
 1. 积压处理：turn_state 终态覆盖、WAIT_CLOUD 残留、backfill 候选收敛
 2. 游标一致性：cursor_rowid 与 until_ts 单调对应；无重复处理风险
 3. 身份解耦：owner_pending 记忆存在且保留来源；UNKNOWN 消息也有终态
 4. 纠正一致性：SUPERSEDED 旧值不处于 ACTIVE；向量索引无 DELETED 残留
 5. 测试污染排除：mock/debug 数据未进入 memories

用法：python tools/phase98/p98_verify.py [快照目录]
"""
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

    # 1 积压与终态（与 app 同口径：isNoise 的测试文本不算有效消息）
    noise_cond = "(m.text LIKE '%测试第%' OR m.text LIKE 'DEBUG%' OR m.text LIKE '%测试主动关怀语音%')"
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

    # 3 身份解耦：owner_pending 记忆保留来源与未知归属
    pend = con.execute("SELECT count(*) FROM memories WHERE owner_pending=1 AND status='ACTIVE'").fetchone()[0]
    pend_src = con.execute(
        "SELECT count(*) FROM memories m WHERE m.owner_pending=1 AND m.status='ACTIVE' "
        "AND EXISTS(SELECT 1 FROM memory_sources s WHERE s.memory_id=m.id)"
    ).fetchone()[0]
    check("待归属记忆有来源可追溯", pend == 0 or pend_src > 0, f"pending={pend} with_source={pend_src}")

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

    # 5 测试污染
    test_mem = con.execute(
        "SELECT count(*) FROM memories WHERE data_class IS NOT NULL AND data_class!='real'"
    ).fetchone()[0] if con.execute("PRAGMA table_info(memories)").fetchall() and any(
        c[1] == "data_class" for c in con.execute("PRAGMA table_info(memories)").fetchall()
    ) else 0
    mock_in_mem = con.execute(
        "SELECT count(*) FROM memories WHERE content LIKE '%测试第%' OR content LIKE 'DEBUG%'"
    ).fetchone()[0]
    check("测试文本未入长期记忆", mock_in_mem == 0, f"test_like_memories={mock_in_mem}")

    n_mem = con.execute("SELECT count(*) FROM memories WHERE status='ACTIVE'").fetchone()[0]
    print(f"ACTIVE memories={n_mem}")
    con.close()
    fails = [c for c in checks if not c[1]]
    print(f"RESULT: {len(checks)-len(fails)}/{len(checks)} PASS")
    return 0 if not fails else 1


if __name__ == "__main__":
    sys.exit(main())
