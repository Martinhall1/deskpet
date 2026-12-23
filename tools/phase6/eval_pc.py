import json, sys, os
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from mem_reader_client import extract_memories

cases = json.load(open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'cases30.json'), encoding='utf-8'))
base = sys.argv[1] if len(sys.argv) > 1 else 'http://127.0.0.1:18081'
ids = sys.argv[2:] if len(sys.argv) > 2 else [cases[0]['id'], cases[4]['id'], cases[13]['id']]
for c in cases:
    if c['id'] not in ids:
        continue
    r = extract_memories(base, c['messages'], max_tokens=512)
    print('===', c['id'], c['tag'], 'lat=%.2fs' % r['latency_s'], 'json_ok=', r['json_ok'], 'ptok=', r['prompt_tokens'], 'ctok=', r['completion_tokens'])
    print('RAW_HEAD:', r['text'][:180].replace('\n', ' '))
    print('PARSED:', json.dumps(r['parsed'], ensure_ascii=False)[:900])
