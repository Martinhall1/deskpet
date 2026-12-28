"""Phase 9.8.1 P0-3：清理确认污染记忆（可逆：forgetCascade 软删+墓碑，备份先行）。"""
import json, os, subprocess, sys, time

sys.path.insert(0, "tools")
import phase5_tests as p5
from common import require_target

ADB, SERIAL = require_target("vivo", None)
PKG = "com.deskpet.eyes"
OUT = "tools/output/p98"
rep = json.load(open(os.path.join(OUT, "pollution_report.json"), encoding="utf-8"))

# 0. 备份（操作前重新生成一致性备份）
tag = time.strftime("%Y%m%d_%H%M%S")
bdir = os.path.join(OUT, f"backup_{tag}")
os.makedirs(bdir, exist_ok=True)
for f in ["databases/deskpet_chat.db", "shared_prefs/deskpet_memory.xml"]:
    r = subprocess.run([ADB, "-s", SERIAL, "exec-out", "run-as", PKG, "cat", f], capture_output=True)
    open(os.path.join(bdir, os.path.basename(f)), "wb").write(r.stdout)
print("backup ->", bdir)

# 1. 遗忘确认污染记忆（forgetid 带 owner 作用域重试）
ok_n = fail_ids = 0
for e in rep["confirmed"]:
    mid = e["id"]
    r = p5.debug_cmd(ADB, SERIAL, f"mem forgetid {mid}", wait=20)
    n = r.get("forgotten") if isinstance(r, dict) else None
    if n:
        ok_n += 1
    else:
        fail_ids += 1
        print("forget FAIL/0:", mid[:10], e["content"][:40])
print(f"forgotten={ok_n} failed_or_already_gone={fail_ids} total_confirmed={len(rep['confirmed'])}")

# 2. 混合记忆：只删除报告中已确认测试来源的精确 UUID，保留真实来源与记忆本体。
# 旧报告没有 source_ref 时直接停止，禁止退化为按关键词或整会话删除。
import re
for e in rep["mixed"]:
    test_sources = [s for s in e.get("sources", []) if s.get("test")]
    refs = [s.get("source_ref", "") for s in test_sources]
    if not refs or any(not re.fullmatch(r"[A-Za-z0-9-]+", x) for x in refs):
        raise RuntimeError("混合来源缺少精确 source_ref；请用新版 p981_pollution_scan.py 重新生成报告")
    mid = e["id"]
    if not re.fullmatch(r"[A-Za-z0-9-]+", mid):
        raise RuntimeError("非法 memory_id")
    quoted = ",".join(f"'{x}'" for x in refs)
    sql = f"DELETE FROM memory_sources WHERE memory_id='{mid}' AND source_ref IN ({quoted});"
    r = subprocess.run(
        [ADB, "-s", SERIAL, "shell", f'echo "{sql}" | run-as {PKG} sqlite3 databases/deskpet_chat.db'],
        capture_output=True,
    )
    if r.returncode != 0:
        raise RuntimeError(f"混合来源清理失败: {mid}")
    print("mixed source links fixed:", mid, "removed_test_refs=", len(refs))
