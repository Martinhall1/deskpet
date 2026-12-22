# -*- coding: utf-8 -*-
"""Phase 4.11：按 task_id 取消任务（清理回归测试遗留提醒）。"""
import json
import sys
import os

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import eyes  # noqa: E402

target = sys.argv[1] if len(sys.argv) > 1 else "vivo"
serial = "emulator-5558" if target == "wsa" else "10AD141NKB0011G"
eyes._TARGET["value"] = target
ids = sys.argv[2:]
if not ids:
    r = eyes.send("task list", serial=serial, wait=8)
    for t in (r.get("tasks") or []):
        title = t.get("title", "")
        if "取快递" in title or "测试提醒" in title or "拿快递" in title:
            ids.append(t["task_id"])
for tid in ids:
    print(tid, eyes.send(f'tool cancel_task {{"task_id":"{tid}"}}', serial=serial, wait=8))
print(json.dumps(eyes.send("task list", serial=serial, wait=8), ensure_ascii=False)[:500])
