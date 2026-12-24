# -*- coding: utf-8 -*-
"""Phase 7.12 对话智力评测运行器（真机 LlmGateway 调用，脱敏测试集）。

用法：
  python tools/phase7/eval7_run.py probe [models...]
  python tools/phase7/eval7_run.py run [A,B,D,E] [--limit 20] [--model-plus qwen-plus]
  python tools/phase7/eval7_run.py report [cases c01,c05,c10]   # 打印典型问题并排回答
"""
import json
import os
import sys

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
from common import require_target
import phase5_tests as p5

HERE = os.path.dirname(os.path.abspath(__file__))
RESULTS = os.path.join(HERE, 'results')
os.makedirs(RESULTS, exist_ok=True)
CASES = os.path.join(HERE, 'eval7_cases.json')


def main():
    adb, serial = require_target('vivo', None)
    p5.ensure_app(adb, serial)
    cmd = sys.argv[1] if len(sys.argv) > 1 else 'run'
    if cmd == 'probe':
        models = sys.argv[2:] or ['qwen-flash', 'qwen-plus', 'qwen-max', 'qwen-turbo']
        for m in models:
            r = p5.debug_cmd(adb, serial, 'llm probe ' + m, wait=30)
            print(m, json.dumps(r, ensure_ascii=False)[:220])
        return 0
    if cmd == 'run':
        variants = ['A', 'B', 'D', 'E']
        limit = '20'
        plus_model = 'qwen-plus'
        args = sys.argv[2:]
        i = 0
        while i < len(args):
            a = args[i]
            if a == '--limit':
                limit = args[i + 1]; i += 2
            elif a == '--model-plus':
                plus_model = args[i + 1]; i += 2
            elif a == '--model-flash':
                i += 2
            else:
                variants = [x.strip().upper() for x in a.split(',') if x.strip()]
                i += 1
        # push cases to device external files dir
        remote = '/sdcard/Android/data/com.deskpet.eyes/files/eval7_cases.json'
        p5.run([adb, '-s', serial, 'push', CASES, remote], timeout=30)
        for v in variants:
            model = 'qwen-flash' if v in ('A', 'B') else plus_model
            c = 'eval7 run %s %s %s' % (v, model, limit)
            print('RUN', c)
            r = p5.debug_cmd(adb, serial, c, wait=240)
            print(' ->', json.dumps(r, ensure_ascii=False)[:400])
            f = r.get('file') if isinstance(r, dict) else None
            if f:
                local = os.path.join(RESULTS, os.path.basename(f))
                p5.run([adb, '-s', serial, 'pull', f, local], timeout=60)
                print(' saved', local)
        return 0
    if cmd == 'report':
        ids = sys.argv[2].split(',') if len(sys.argv) > 2 else ['c02', 'c05', 'c10', 'c13', 'c17']
        files = {}
        for fn in os.listdir(RESULTS):
            if fn.startswith('eval7_') and fn.endswith('.json'):
                try:
                    o = json.load(open(os.path.join(RESULTS, fn), encoding='utf-8'))
                    files[(o.get('variant'), o.get('model'))] = o
                except Exception:
                    pass
        if not files:
            print('no eval results in', RESULTS)
            return 1
        for cid in ids:
            print('\n===== %s =====' % cid)
            for (v, m), o in sorted(files.items()):
                for r in o.get('results', []):
                    if r.get('id') == cid:
                        print('[%s/%s] user: %s' % (v, m, r.get('user')))
                        print('   ', (r.get('answer') or r.get('error') or '').replace('\n', ' ')[:500])
                        print('    ms=%s tok=%s/%s' % (r.get('ms'), r.get('tokens_in'), r.get('tokens_out')))
                        break
        # summary
        print('\n===== SUMMARY =====')
        for (v, m), o in sorted(files.items()):
            n = max(1, o.get('count', 1))
            print('%s %-10s n=%d ok=%d avg_ms=%d tok_in=%d tok_out=%d est=%.4f' % (
                v, m, o.get('count', 0), o.get('ok_count', 0), o.get('total_ms', 0) // n,
                o.get('total_in', 0), o.get('total_out', 0), o.get('est_cost_cny', 0)))
        return 0
    print('unknown cmd', cmd)
    return 1


if __name__ == '__main__':
    sys.exit(main())
