import json, os, sys

root = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'results')
for name in sys.argv[1:] or sorted(os.listdir(root)):
    if not name.endswith('.json'):
        continue
    d = json.load(open(os.path.join(root, name), encoding='utf-8'))
    if isinstance(d, dict) and 'summary' in d:
        print('===', name)
        print(json.dumps(d['summary'], ensure_ascii=False))
