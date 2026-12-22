# -*- coding: utf-8 -*-
"""Phase 4.11：采集真机延迟统计、用量/费用记录、资源占用与 APK 信息。"""
import json
import os
import sqlite3
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import eyes  # noqa: E402

ROOT = Path(__file__).resolve().parent.parent
target = sys.argv[1] if len(sys.argv) > 1 else "vivo"
serial = "emulator-5558" if target == "wsa" else "10AD141NKB0011G"
eyes._TARGET["value"] = target


def sh(*a, timeout=30):
    return subprocess.run(["adb", "-s", serial] + list(a), capture_output=True, text=True,
                          timeout=timeout, errors="replace")


out = {"target": target, "ts": time.strftime("%Y-%m-%d %H:%M:%S")}
sh("shell", "am", "start", "-n", "com.deskpet.eyes/.MainActivity")
time.sleep(4)
out["latency"] = eyes.send("latency", serial=serial, wait=10)
out["interrupt_stats"] = eyes.send("interrupt stats", serial=serial, wait=10)
out["voice_state"] = eyes.send("voice state", serial=serial, wait=10)
out["task_pending"] = eyes.send("task pending", serial=serial, wait=10)

# 资源占用
mem = sh("shell", "dumpsys", "meminfo", "com.deskpet.eyes").stdout
for line in mem.splitlines():
    if "TOTAL PSS" in line or "TOTAL RSS" in line or "Native Heap" in line:
        out.setdefault("meminfo", []).append(line.strip())
pid = sh("shell", "pidof", "com.deskpet.eyes").stdout.strip()
out["pid"] = pid
if pid:
    out["threads"] = sh("shell", "ls", f"/proc/{pid}/task").stdout.strip().count("\n") + 1
    out["fds"] = sh("shell", "ls", f"/proc/{pid}/fd").stdout.strip().count("\n") + 1
    stat = sh("shell", "cat", f"/proc/{pid}/status").stdout
    for line in stat.splitlines():
        if line.startswith(("VmRSS", "Threads")):
            out.setdefault("proc_status", []).append(line.strip())

# 数据库导出（只读，保护数据）
db_path = ROOT / "tools" / "output" / "raw" / f"{target}_deskpet_snapshot.db"
r = subprocess.run(["adb", "-s", serial, "exec-out", "run-as", "com.deskpet.eyes",
                    "cat", "databases/deskpet_chat.db"], capture_output=True, timeout=60)
if r.returncode == 0 and len(r.stdout) > 1000:
    db_path.write_bytes(r.stdout)
    try:
        con = sqlite3.connect(str(db_path))
        cur = con.cursor()
        tables = [t[0] for t in cur.execute("SELECT name FROM sqlite_master WHERE type='table'")]
        out["db_tables"] = tables
        if "usage_records" in tables:
            rows = cur.execute(
                "SELECT model, COUNT(*), SUM(input_tokens), SUM(output_tokens), SUM(total_tokens), "
                "MIN(created_at), MAX(created_at) FROM usage_records GROUP BY model").fetchall()
            out["usage_by_model"] = [
                {"model": x[0], "n": x[1], "in": x[2], "out": x[3], "total": x[4]} for x in rows]
        if "memories" in tables:
            out["memories"] = cur.execute(
                "SELECT COUNT(*) FROM memories WHERE deleted_at IS NULL").fetchone()[0]
        if "messages" in tables:
            out["messages"] = cur.execute(
                "SELECT COUNT(*) FROM messages WHERE deleted_at IS NULL").fetchone()[0]
        if "tasks" in tables:
            out["tasks"] = cur.execute(
                "SELECT status, COUNT(*) FROM tasks WHERE deleted_at IS NULL GROUP BY status").fetchall()
        con.close()
    except Exception as e:  # noqa: BLE001
        out["db_error"] = str(e)
else:
    out["db_error"] = "export_failed"

for apk in (ROOT / "app" / "build" / "outputs" / "apk" / "debug").glob("app-*-debug.apk"):
    out.setdefault("apks", {})[apk.name] = round(apk.stat().st_size / 1024, 1)

out_dir = ROOT / "artifacts" / "phase4_11"
out_dir.mkdir(parents=True, exist_ok=True)
path = out_dir / f"stats_{target}.json"
path.write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
print(json.dumps({k: out.get(k) for k in (
    "latency", "interrupt_stats", "task_pending", "meminfo", "threads", "fds",
    "proc_status", "usage_by_model", "memories", "messages", "tasks", "apks")},
    ensure_ascii=False, indent=2)[:4000])
print("结果：", path)
