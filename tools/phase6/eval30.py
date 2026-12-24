"""Phase 6.1 30 条快速功能评测。

用法：
  python tools/phase6/eval30.py <base_url> <prompt_file> <out_tag> [--cases F01,F02]

评测口径（独立于被测模型）：
- 结构化成功：返回可解析 JSON，含 memory list 数组，条目含 key/value/memory_type/tags，
  memory_type ∈ {UserMemory, LongTermMemory}；
- 召回：每个 expect 条目需在某个记忆条目中同时包含 contains 的全部片段（negated 还要求
  出现否定词；subject != SELF 要求出现主体名）；
- 错误写入：expect 为空的场景（疑问/闲聊/遗忘）只要产生任何记忆条目即记为误记；
- 准确率：被采纳为"正确且相关"的条目数 / 提取条目总数（空期望场景提取的条目均不计正确）；
- 延迟：逐条记录，P50/P95 按热请求（第 2 条起）统计；
- 资源：真机 server 进程 RSS/峰值/温度在设备端脚本采样（外部传入 --device-pid）。
"""

import json
import os
import re
import statistics
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from mem_reader_client import build_prompt, llm_chat, extract_json

ROOT = os.path.dirname(os.path.abspath(__file__))
NEG_WORDS = ('不', '没有', '避免', '拒绝', '忌', '别再', '改掉', '不要')


def norm(s):
    return re.sub(r'\s+', '', str(s or ''))


TYPE_MAP = {
    'usermemory': 'UserMemory',
    'longtermmemory': 'LongTermMemory',
    '用户记忆': 'UserMemory',
    '用户': 'UserMemory',
    '长期记忆': 'LongTermMemory',
    '长时记忆': 'LongTermMemory',
    'long_term_memory': 'LongTermMemory',
    'long_term': 'LongTermMemory',
}


def normalize_type(v):
    """中英文枚举归一：MemOperator 在中文提示词下会输出「用户记忆/长期记忆」，语义与 UserMemory/LongTermMemory 等价。"""
    s = str(v or '').strip()
    return TYPE_MAP.get(s.lower(), TYPE_MAP.get(s, s))


def item_text(it):
    extra = norm(it.get('key', '')) + norm(it.get('value', '')) + norm(' '.join(it.get('tags') or []))
    if 'subject_ref' in it or 'subject' in it:
        extra += norm(it.get('subject_ref', '')) + norm(it.get('subject', ''))
    if 'object_ref' in it:
        extra += norm(it.get('object_ref', ''))
    if 'label' in it:
        extra += norm(it.get('label', ''))
    return extra


def match_expect(it, e):
    text = item_text(it)
    for c in e.get('contains', []):
        if norm(c) not in text:
            return False
    for c in e.get('contains2', []):
        if norm(c) not in text:
            return False
    if e.get('negated') and not any(w in text for w in NEG_WORDS):
        return False
    subj = e.get('subject', 'SELF')
    if subj != 'SELF' and norm(subj) not in text:
        return False
    return True


def main():
    base = sys.argv[1]
    prompt_file = sys.argv[2]
    tag = sys.argv[3]
    only = None
    if '--cases' in sys.argv:
        i = sys.argv.index('--cases')
        if i + 1 < len(sys.argv):
            only = set(sys.argv[i + 1].split(','))
    cases_file = 'cases30.json'
    max_tokens = 384
    for a in sys.argv[4:]:
        if a.startswith('--file='):
            cases_file = a.split('=', 1)[1]
        if a.startswith('--max-tokens='):
            max_tokens = int(a.split('=', 1)[1])
    cases = json.load(open(os.path.join(ROOT, cases_file), encoding='utf-8'))
    if only:
        cases = [c for c in cases if c['id'] in only]

    results = []
    t_start = time.time()
    for c in cases:
        prompt = build_prompt(c['messages'], os.path.join(ROOT, 'prompts', prompt_file))
        try:
            r = llm_chat(base, prompt, max_tokens=max_tokens, timeout=180)
        except Exception as ex:
            results.append({'id': c['id'], 'tag': c['tag'], 'error': str(ex), 'latency_s': None, 'json_ok': False})
            print(f"{c['id']} {c['tag']} ERROR {ex}", flush=True)
            continue
        parsed = extract_json(r['text'])
        is_decisions = isinstance(parsed, dict) and isinstance(parsed.get('decisions'), list)
        schema_ok = isinstance(parsed, dict) and (isinstance(parsed.get('memory list'), list) or is_decisions)
        items = parsed.get('memory list') if (schema_ok and not is_decisions) else (parsed.get('decisions') if schema_ok else [])
        if is_decisions:
            # 决策型输出：SKIP/FORGET/PENDING 不产生记忆条目
            items = [it for it in items if isinstance(it, dict) and it.get('action') in ('ADD', 'UPDATE', 'MERGE', 'LINK', 'SUPERSEDE', 'RESOLVE')]
        type_ok = True
        if schema_ok:
            for it in items:
                if not isinstance(it, dict):
                    type_ok = False
                    continue
                if is_decisions:
                    if it.get('action') not in ('ADD', 'UPDATE', 'MERGE', 'LINK', 'SUPERSEDE', 'RESOLVE', 'FORGET', 'SKIP', 'PENDING'):
                        type_ok = False
                    if it.get('category') not in ('PROFILE', 'CORE', 'PREFERENCE', 'RELATION', 'FACT', 'PLAN', 'EPISODIC', 'TEMPORARY', 'SELF'):
                        type_ok = False
                else:
                    if not all(k in it for k in ('key', 'value', 'memory_type', 'tags')):
                        type_ok = False
                    if normalize_type(it.get('memory_type')) not in ('UserMemory', 'LongTermMemory'):
                        type_ok = False
        expects = c.get('expect') or []
        forbids = c.get('forbid') or []
        # 期望匹配
        matched_idx = set()
        expect_hits = []
        subject_ok = []
        for e in expects:
            hit = None
            for idx, it in enumerate(items):
                if isinstance(it, dict) and match_expect(it, e):
                    hit = idx
                    break
            expect_hits.append(hit is not None)
            if hit is not None:
                matched_idx.add(hit)
                subj = e.get('subject', 'SELF')
                if subj != 'SELF':
                    subject_ok.append(norm(subj) in item_text(items[hit]))
        forbid_hits = []
        for f in forbids:
            for it in items:
                if isinstance(it, dict) and norm(f) in item_text(it):
                    forbid_hits.append(f)
                    break
        if expects:
            case_pass = all(expect_hits) and not forbid_hits and schema_ok and type_ok
            correct_items = len(matched_idx)
        else:
            case_pass = (len(items) == 0) and schema_ok and type_ok
            correct_items = 0
        # 正确且相关条目：匹配 expect 的条目；非空期望场景下额外允许：无禁用词且与输入有重叠的条目（标记为 extra）
        total_items = len(items)
        results.append({
            'id': c['id'], 'tag': c['tag'],
            'latency_s': round(r['latency_s'], 3),
            'prompt_tokens': r['prompt_tokens'], 'completion_tokens': r['completion_tokens'],
            'json_ok': schema_ok, 'schema_type_ok': type_ok,
            'items': items, 'n_items': total_items,
            'expect_hits': expect_hits, 'forbid_hits': forbid_hits,
            'matched_items': correct_items,
            'case_pass': case_pass,
            'raw_head': (r['text'] or '')[:200],
        })
        print(f"{c['id']} {c['tag']} lat={r['latency_s']:.2f}s json={schema_ok} type_ok={type_ok} items={total_items} "
              f"pass={case_pass} exp={expect_hits} forbid={forbid_hits}", flush=True)

    def pct(vals, p):
        if not vals:
            return None
        vals = sorted(vals)
        k = max(0, min(len(vals) - 1, int(round((p / 100) * (len(vals) - 1)))))
        return round(vals[k], 3)

    ok_res = [r for r in results if r.get('latency_s') is not None]
    lats = [r['latency_s'] for r in ok_res]
    warm = lats[1:] if len(lats) > 1 else lats
    with_expect = [r for r in results if any(r.get('expect_hits', [])) or (r.get('expect_hits') == [])]
    expect_cases = [r for r in ok_res if r['expect_hits']]
    empty_cases = [r for r in ok_res if not r['expect_hits'] and r.get('expect_hits') == []]
    total_expects = sum(len(r['expect_hits']) for r in expect_cases)
    hit_expects = sum(sum(1 for x in r['expect_hits'] if x) for r in expect_cases)
    total_items = sum(r['n_items'] for r in ok_res)
    matched_items = sum(r['matched_items'] for r in ok_res)
    empty_wrong = sum(1 for r in empty_cases if r['n_items'] > 0)
    json_ok = sum(1 for r in ok_res if r['json_ok'] and r['schema_type_ok'])
    subset = lambda ids: [r for r in ok_res if r['id'] in ids]
    neg_ids = {'F08', 'F14', 'F15', 'F19', 'F23', 'F24', 'F25'}
    upd_ids = {'F07', 'F10', 'F12', 'F13', 'F17', 'F19'}
    summary = {
        'tag': tag, 'base': base, 'prompt': prompt_file,
        'cases': len(results),
        'struct_success_rate': round(json_ok / max(1, len(ok_res)), 4),
        'recall': round(hit_expects / max(1, total_expects), 4),
        'fact_precision': round(matched_items / max(1, total_items), 4),
        'wrong_write_rate_empty_cases': round(empty_wrong / max(1, len(empty_cases)), 4),
        'negation_question_pass_rate': round(sum(1 for r in subset(neg_ids) if r['case_pass']) / max(1, len(subset(neg_ids))), 4),
        'update_delete_pass_rate': round(sum(1 for r in subset(upd_ids) if r['case_pass']) / max(1, len(subset(upd_ids))), 4),
        'case_pass_rate': round(sum(1 for r in ok_res if r['case_pass']) / max(1, len(ok_res)), 4),
        'latency_first_s': lats[0] if lats else None,
        'latency_warm_p50_s': pct(warm, 50), 'latency_warm_p95_s': pct(warm, 95),
        'latency_warm_mean_s': round(statistics.mean(warm), 3) if warm else None,
        'prompt_tokens_mean': round(statistics.mean([r['prompt_tokens'] for r in ok_res if r['prompt_tokens']]), 1) if ok_res else None,
        'completion_tokens_mean': round(statistics.mean([r['completion_tokens'] for r in ok_res if r['completion_tokens']]), 1) if ok_res else None,
        'total_wall_s': round(time.time() - t_start, 1),
    }
    outdir = os.path.join(ROOT, 'results')
    os.makedirs(outdir, exist_ok=True)
    out = {'summary': summary, 'results': results}
    outpath = os.path.join(outdir, f'{tag}.json')
    json.dump(out, open(outpath, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print('\nSUMMARY', json.dumps(summary, ensure_ascii=False))
    print('SAVED', outpath)


if __name__ == '__main__':
    main()
