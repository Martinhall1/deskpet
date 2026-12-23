"""Phase 6.3.5 历史恢复模拟（默认只读 dry-run，不修改任何数据库）。

用法：
  python tools/phase6/restore_sim.py <db_copy_path> [--min-evidence 2]

说明：
- 仅读取数据库副本（先备份/拷贝，不直接操作真机数据库）；
- 从用户历史消息中找“遗漏且可信”的事实候选（明确陈述、同一事实至少 N 次证据、
  不被墓碑覆盖、说话人归属明确）；
- 输出模拟恢复清单与 JSON 报告，供人工核对后再决定是否执行恢复；
- 本脚本不执行真实写入，不删除原有记录，保留回滚能力。
"""

import json
import os
import re
import sqlite3
import sys
import time

NAME_RE = re.compile(r'(?:我叫|我的名字(?:是|叫))\s*([\u4e00-\u9fa5A-Za-z]{2,4})')
LIKE_RE = re.compile(r'我(?:很|特别|最|比较)?喜欢\s*([\u4e00-\u9fa5]{2,8})')
QUESTION = re.compile(r'(什么|啥|谁|哪|吗|？|\?|多少|怎么)')


def main():
    if len(sys.argv) < 2:
        print('usage: restore_sim.py <db_copy_path> [--min-evidence 2]')
        sys.exit(2)
    db = sys.argv[1]
    min_ev = 2
    if '--min-evidence' in sys.argv:
        min_ev = int(sys.argv[sys.argv.index('--min-evidence') + 1])
    c = sqlite3.connect(db)
    c.row_factory = sqlite3.Row
    tables = {r[0] for r in c.execute("select name from sqlite_master where type='table'")}
    has_speaker = False
    if 'messages' in tables:
        cols = [r[1] for r in c.execute('pragma table_info(messages)')]
        has_speaker = 'speaker' in cols
    tombstones = []
    if 'memory_tombstones' in tables:
        try:
            tombstones = [r[0] for r in c.execute('select term from memory_tombstones')]
        except Exception:
            pass

    def tombstoned(text):
        return any(t and t in text for t in tombstones)

    counts = {}
    latest = {}
    if 'messages' in tables:
        q = "select id,text,ts," + ("speaker" if has_speaker else "'' as speaker") + " from messages where role='user' and deleted_at is null order by id asc"
        try:
            rows = c.execute(q).fetchall()
        except Exception:
            rows = c.execute("select id,text,ts from messages where role='user' order by id asc").fetchall()
        for r in rows:
            text = (r['text'] or '').strip()
            if not text or QUESTION.search(text):
                continue
            spk = (r['speaker'] or '').strip() if has_speaker else ''
            for m in NAME_RE.finditer(text):
                val = m.group(1)
                if QUESTION.search(val):
                    continue
                key = ('姓名', val)
                counts[key] = counts.get(key, 0) + 1
                latest[key] = {'source': 'message', 'message_id': r['id'], 'speaker': spk, 'ts': r['ts']}
            for m in LIKE_RE.finditer(text):
                val = m.group(1)
                key = ('偏好', val)
                counts[key] = counts.get(key, 0) + 1
                latest[key] = {'source': 'message', 'message_id': r['id'], 'speaker': spk, 'ts': r['ts']}

    active = []
    if 'memories' in tables:
        try:
            for r in c.execute("select id,content,type,owner from memories where status='ACTIVE' and deleted_at is null"):
                active.append(dict(r))
        except Exception:
            pass
    profiles = []
    if 'user_profiles' in tables:
        try:
            for r in c.execute("select key,value from user_profiles where deleted_at is null"):
                profiles.append(dict(r))
        except Exception:
            pass

    existing_text = ' | '.join([m['content'] for m in active] + [f"{p['key']}={p['value']}" for p in profiles])
    candidates = []
    skipped = []
    for (kind, val), n in sorted(counts.items(), key=lambda x: -x[1]):
        if n < min_ev:
            skipped.append({'kind': kind, 'len': len(val), 'evidence': n, 'reason': 'evidence_below_threshold'})
            continue
        if val in existing_text:
            skipped.append({'kind': kind, 'len': len(val), 'evidence': n, 'reason': 'already_present'})
            continue
        if tombstoned(val):
            skipped.append({'kind': kind, 'len': len(val), 'evidence': n, 'reason': 'tombstoned'})
            continue
        meta = latest[(kind, val)]
        if not meta['speaker'] or meta['speaker'] == 'unknown':
            skipped.append({'kind': kind, 'len': len(val), 'evidence': n, 'reason': 'speaker_unclear'})
            continue
        candidates.append({
            'kind': kind, 'value': val, 'evidence': n,
            'speaker': meta['speaker'], 'last_message_id': meta['message_id'],
            'action': 'WOULD_RESTORE',
        })

    report = {
        'dry_run': True,
        'db_copy': os.path.basename(db),
        'generated_at': int(time.time()),
        'min_evidence': min_ev,
        'tombstone_count': len(tombstones),
        'active_memories': len(active),
        'profiles': len(profiles),
        'would_restore_count': len(candidates),
        'candidates': candidates,
        'skipped_count': len(skipped),
        'skipped_reasons': skipped,
        'note': '仅模拟结果，未对任何数据库执行写入；实际恢复需人工确认后另行执行并保留回滚。',
    }
    outdir = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'results')
    os.makedirs(outdir, exist_ok=True)
    outpath = os.path.join(outdir, 'restore_sim_result.json')
    json.dump(report, open(outpath, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print(json.dumps({k: report[k] for k in ('dry_run', 'tombstone_count', 'active_memories', 'profiles',
                                             'would_restore_count', 'skipped_count')}, ensure_ascii=False))
    for cand in candidates:
        print('WOULD_RESTORE', cand['kind'], 'len=%d' % len(cand['value']), 'evidence=%d' % cand['evidence'],
              'speaker=%s' % cand['speaker'])
    print('SAVED', outpath)


if __name__ == '__main__':
    main()
