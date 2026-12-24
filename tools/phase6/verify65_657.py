"""Phase 6.5.7 历史记忆一致性检查（隔离沙盒注入历史错误数据，验证只读审计-备份-模拟修复-应用-回滚）。

用法：python tools/phase6/verify65_657.py
"""
import json
import os
import subprocess
import sys

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append({"name": name, "pass": bool(cond), "detail": str(detail)[:500]})
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else " | " + str(detail)[:400]), flush=True)
    return bool(cond)


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    sb = lambda c, w=15: p5.debug_cmd(adb, serial, c, wait=w)
    try:
        sb("mem local opt 1 1 0", 10)
        sb("mem sandbox on", 15)
        sb("mem sandbox clear", 15)
        sb("mem sandbox speaker owner_male", 10)
        seed = sb("mem sandbox seedbad", 20)
        check("A1 seed historical bad data in sandbox", seed.get("ok") is True, seed)
        a1 = sb("mem audit", 20)
        def cnt(o, k):
            return len(o.get(k) or []) if isinstance(o, dict) else -1
        check("A2 read-only audit detects all injected issues",
              cnt(a1, "polluted_profiles") >= 1 and cnt(a1, "duplicate_profiles") >= 1
              and cnt(a1, "expired_active_memories") >= 1 and cnt(a1, "expired_active_relations") >= 1
              and cnt(a1, "profiles_of_inactive_memory") >= 1 and cnt(a1, "stale_vectors") >= 1
              and (a1.get("repairable_count") or 0) >= 6, a1)
        a1b = sb("mem audit", 20)
        check("A3 audit is truly read-only", a1b.get("repairable_count") == a1.get("repairable_count"), {"a": a1.get("repairable_count"), "b": a1b.get("repairable_count")})
        bk = sb("mem audit backup", 30)
        path = bk.get("backup") or ""
        lb = sb("mem audit lastbackup", 15)
        check("A4 backup created before repair", bk.get("ok") is True and bool(path)
              and lb.get("exists") is True and (lb.get("size") or 0) > 0 and lb.get("backup") == path, {"bk": bk, "lb": lb})
        dry = sb("mem audit repair", 30)
        a2 = sb("mem audit", 20)
        check("A5 dry-run plans repairs without mutation", dry.get("dry_run") is True and (dry.get("planned") or 0) >= 6
              and dry.get("applied") is None and a2.get("repairable_count") == a1.get("repairable_count"), {"dry": dry, "after": a2.get("repairable_count")})
        ap = sb("mem audit repair apply", 40)
        a3 = sb("mem audit", 20)
        cons = sb("mem sandbox consistency", 15)
        check("A6 apply repairs with backup + undo log", ap.get("ok") is True and (ap.get("applied") or 0) >= 6
              and bool(ap.get("backup")) and ap.get("undo_available") is True, ap)
        check("A7 issues cleared after apply", (a3.get("repairable_count") or 0) == 0 and (cons.get("total") or 0) == 0,
              {"audit": {k: cnt(a3, k) for k in ["polluted_profiles", "duplicate_profiles", "expired_active_memories", "expired_active_relations", "profiles_of_inactive_memory", "stale_vectors"]}, "cons": cons})
        rb = sb("mem audit rollback", 30)
        a4 = sb("mem audit", 20)
        check("A8 rollback restores original data by undo log", rb.get("ok") is True and (rb.get("restored") or 0) >= 5
              and cnt(a4, "polluted_profiles") >= 1 and cnt(a4, "duplicate_profiles") >= 1
              and cnt(a4, "expired_active_memories") >= 1 and cnt(a4, "expired_active_relations") >= 1
              and cnt(a4, "profiles_of_inactive_memory") >= 1, {"rb": rb, "audit": {k: cnt(a4, k) for k in ["polluted_profiles", "duplicate_profiles", "expired_active_memories", "expired_active_relations", "profiles_of_inactive_memory", "stale_vectors"]}})
        check("A9 rollback token consumed", sb("mem audit rollback", 15).get("ok") is False)
    finally:
        try:
            sb("mem sandbox off", 15)
        except Exception:
            pass
    passed = sum(1 for r in RESULTS if r["pass"])
    print(f"\n=== verify65_657: {passed}/{len(RESULTS)} PASS ===", flush=True)
    fails = [r for r in RESULTS if not r["pass"]]
    if fails:
        print("FAILED:", json.dumps(fails, ensure_ascii=False)[:2000], flush=True)
    sys.exit(0 if not fails else 1)


if __name__ == "__main__":
    main()
