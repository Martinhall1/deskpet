import json, os, sys, time
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from mem_reader_client import build_prompt, llm_chat, extract_json

ROOT = os.path.dirname(os.path.abspath(__file__))
cases = json.load(open(os.path.join(ROOT, 'cases30.json'), encoding='utf-8'))
by_id = {c['id']: c for c in cases}

base = sys.argv[1]
prompt_file = sys.argv[2]
ids = sys.argv[3:]
for cid in ids:
    c = by_id[cid]
    prompt = build_prompt(c['messages'], os.path.join(ROOT, 'prompts', prompt_file))
    r = llm_chat(base, prompt, max_tokens=384, timeout=180)
    parsed = extract_json(r['text'])
    ok = isinstance(parsed, dict) and isinstance(parsed.get('memory list', parsed.get('decisions')), list)
    print(f"=== {cid} {c['tag']} lat={r['latency_s']:.2f}s json={ok} pt={r['prompt_tokens']} ct={r['completion_tokens']}")
    if ok:
        items = parsed.get('memory list') or parsed.get('decisions') or []
        for it in items[:6]:
            print('  -', it.get('memory_type', it.get('action')), '|', it.get('category', ''), '|', it.get('subject', ''), '|',
                  str(it.get('key'))[:30], '|', str(it.get('value'))[:120], '| conf=', it.get('confidence'))
        if not items:
            print('  (empty)')
    else:
        print('  RAW:', r['text'][:240].replace('\n', ' '))
