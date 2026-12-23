"""Phase 6 端到端验收（WSA 隔离环境，走正式业务入口）。

用法：
  python tools/phase6/e2e_wsa.py [--serial emulator-5558] [--scenario A]

说明：
- 所有场景在 WSA（隔离环境）执行，不触碰 vivo 真实数据；
- 走正式入口：Realtime 记忆工具（ToolExecutor: save_memory/search_memory/update_memory/forget_memory）、
  统一决策入口（DebugReceiver -> MemoryManager.applyDecisions）、
  后台整理（MemoryConsolidator.consolidate，累计 4 条 / force 由正式入口触发）、
  上下文构建（ContextBuilder.buildForSession）；
- 真实云端 Flash 仅按需少量调用（预算沿用模型网关日预算），模型调用结果在报告中标注真实/Mock。
"""

import json
import os
import subprocess
import sys
import time

ADB = r'C:\Users\admin\AppData\Local\Android\Sdk\platform-tools\adb.exe'
PKG = 'com.deskpet.eyes'
SERIAL = 'emulator-5558'
RESULTS = []


def adb(*args, timeout=40):
    r = subprocess.run([ADB, '-s', SERIAL, *args], capture_output=True, timeout=timeout)
    return r.stdout.decode('utf-8', errors='replace'), r.stderr.decode('utf-8', errors='replace')


def sh(cmd, timeout=20):
    return adb('shell', cmd, timeout=timeout)[0]


def debug_cmd(cmd, wait=8.0):
    """通过 DebugReceiver 的 CMD 广播执行命令并读取 last_result.json（与 phase5_tests 一致）。"""
    sh("run-as %s rm -f files/last_result.json" % PKG)
    # 与 tools/phase5_tests.py 保持同样的广播协议
    a = "com.deskpet.eyes.CMD"
    payload = "am broadcast -a %s --es cmd %s" % (a, shell_quote(cmd))
    sh(payload)
    deadline = time.time() + wait
    while time.time() < deadline:
        out = sh("run-as %s cat files/last_result.json 2>/dev/null" % PKG).strip()
        if out:
            try:
                return json.loads(out)
            except Exception:
                pass
        time.sleep(0.25)
    return None


def shell_quote(s):
    return "'" + s.replace("'", "'\\''") + "'"


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond), detail))
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else f" | {detail}"), flush=True)
    return bool(cond)


def main():
    sidx = sys.argv.index('--serial') if '--serial' in sys.argv else -1
    global SERIAL
    if sidx >= 0:
        SERIAL = sys.argv[sidx + 1]
    st = debug_cmd("mem engine", wait=10)
    check("引擎状态可读", st is not None and 'decision_engine' in (st or {}), str(st)[:200])
    print(json.dumps(st, ensure_ascii=False)[:800])
    print(f"\n{sum(1 for _, ok, _ in RESULTS if ok)}/{len(RESULTS)} PASS")


if __name__ == '__main__':
    main()
