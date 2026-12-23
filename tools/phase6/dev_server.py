"""在 vivo 真机上启动/停止 llama-server（用于 6.1/6.2 本地模型调试）。

用法: python tools/phase6/dev_server.py start <model:mm|qwen> <threads> | stop | status
"""

import json
import subprocess
import sys
import time
import urllib.request

ADB = r'C:\Users\admin\AppData\Local\Android\Sdk\platform-tools\adb.exe'
SERIAL = '10AD141NKB0011G'
DIR = '/data/local/tmp/llama'


def adb(*args, timeout=20, check=True):
    r = subprocess.run([ADB, '-s', SERIAL, *args], capture_output=True, timeout=timeout)
    return r.returncode, r.stdout.decode('utf-8', 'replace')


def health():
    try:
        _, out = adb('forward', 'tcp:18082', 'tcp:8080', timeout=10)
        with urllib.request.urlopen('http://127.0.0.1:18082/health', timeout=3) as r:
            return r.read().decode()
    except Exception as e:
        return f'ERR {e}'


def stop():
    try:
        adb('shell', 'pkill -x llama-server', timeout=10)
    except Exception:
        pass
    time.sleep(1)


def start(model, threads):
    stop()
    if model in ('mm', 'oper', 'memoperator'):
        m = '/sdcard/Android/data/com.deskpet.eyes/files/models/model.gguf'
    else:
        m = f'{DIR}/qwen3.gguf'
    log = f'{DIR}/server_{model}_t{threads}.log'
    cmd = (f'cd {DIR} && nohup env LD_LIBRARY_PATH=. ./llama-server -m {m} '
           f'--host 127.0.0.1 --port 8080 -c 2048 -np 1 -t {threads} --jinja --no-warmup '
           f'> {log} 2>&1 < /dev/null &')
    # 设备端后台进程不随 shell 退出；本地 adb 客户端可能等待，所以独立超时后忽略
    try:
        subprocess.run([ADB, '-s', SERIAL, 'shell', cmd], capture_output=True, timeout=6)
    except subprocess.TimeoutExpired:
        pass
    for _ in range(20):
        time.sleep(0.5)
        h = health()
        if '"ok"' in h:
            print('started', model, 'threads', threads, h)
            return
    print('start failed', health())


if __name__ == '__main__':
    op = sys.argv[1] if len(sys.argv) > 1 else 'status'
    if op == 'start':
        start(sys.argv[2] if len(sys.argv) > 2 else 'mm', sys.argv[3] if len(sys.argv) > 3 else '4')
    elif op == 'stop':
        stop()
        print('stopped')
    else:
        print(health())
