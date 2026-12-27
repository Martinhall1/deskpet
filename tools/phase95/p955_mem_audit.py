# -*- coding: utf-8 -*-
"""Phase 9.5.1 第四节：真实记忆数据库只读统计与遗忘案例分析。

数据源：%TEMP%\\p95mem\\chat.db（真机 deskpet_chat.db 只读副本，sandbox=false 确认为真实库）。
排除 Mock/debug/audio_test/注入数据；报告私人内容脱敏。
"""
import json
import os
import re
import sqlite3
import sys
import collections

DB = os.path.join(os.environ["TEMP"], "p95mem", "chat.db")
OUT = os.path.join("tools", "output", "p95", "mem_audit")


def main():
    os.makedirs(OUT, exist_ok=True)
    db = sqlite3.connect(f"file:{DB}?mode=ro", uri=True)
    db.row_factory = sqlite3.Row
    tables = [r[0] for r in db.execute("select name from sqlite_master where type='table' order by name")]
    print("tables:", len(tables))
    for t in tables:
        cols = [c[1] for c in db.execute(f"pragma table_info({t})")]
        n = db.execute(f"select count(*) from {t}").fetchone()[0]
        print(f"  {t} n={n} cols={','.join(cols[:14])}{'...' if len(cols) > 14 else ''}")


if __name__ == "__main__":
    main()
