#!/usr/bin/env python3
"""在 gate 注入的真实子进程环境中运行既有门禁自测。"""
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
result = subprocess.run([sys.executable, "tools/test_task_gate.py"], cwd=ROOT)
raise SystemExit(result.returncode)
