# -*- coding: utf-8 -*-
"""Phase 7 调试命令发送助手：支持 @sleep=秒，输出完整结果（不截断），可选 --max N 截断。"""
import json
import os
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
from common import require_target
import phase5_tests as p5

adb, serial = require_target('vivo', None)
p5.ensure_app(adb, serial)
args = sys.argv[1:]
max_len = 6000
if args and args[0].startswith('--max='):
    max_len = int(args[0].split('=', 1)[1])
    args = args[1:]
wait = float(os.environ.get('WAIT', '15'))
for cmd in args:
    if cmd.startswith('@sleep='):
        time.sleep(float(cmd.split('=')[1]))
        continue
    t0 = time.time()
    r = p5.debug_cmd(adb, serial, cmd, wait=wait)
    print('CMD', cmd, '(%.1fs)' % (time.time() - t0))
    s = json.dumps(r, ensure_ascii=False)
    print(s if len(s) <= max_len else s[:max_len] + '...<truncated %d>' % len(s))
    print()
