"""对已保存的 200 条评测结果做离线重评分（不重新运行模型，不产生额外费用/耗时）。

修正内容：原 eval30.py 只接受英文枚举 UserMemory/LongTermMemory，把 MemOperator 在中文提示词下
输出的「用户记忆/长期记忆」判为非法类型，导致结构化成功率/用例通过率被低估。
本脚本复用修正后的枚举归一与匹配规则，从已保存的 items 重新计算全部指标，
并补充主体判断、关系/更新、候选误提取、推理速度等分项。
"""
import json
import os
import statistics
import sys

ROOT = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, ROOT)
from eval30 import normalize_type, match_expect  # noqa: E402


def pct(vals, p):
    if not vals:
        return None
    vals = sorted(vals)
    k = max(0, min(len(vals) - 1, int(round((p / 100) * (len(vals) - 1)))))
    return round(vals[k], 3)


def main():
    src = os.path.join(ROOT, 'results', 'oper_zh_a1_200.json')
    cases_file = os.path.join(ROOT, 'cases200.json')
    out_file = os.path.join(ROOT, 'results', 'oper_zh_a1_200_rescored.json')
    if len(sys.argv) > 1:
        src = sys.argv[1]
    if len(sys.argv) > 2:
        out_file = sys.argv[2]
    res = json.load(open(src, encoding='utf-8'))['results']
    cases = {c['id']: c for c in json.load(open(cases_file, encoding='utf-8'))}

    struct_ok = 0
    evaluated = 0
    total_expects = hit_expects = 0
    subject_expects = subject_ok = 0
    total_items = matched_items = 0
    empty_cases = empty_wrong = 0
    case_pass = 0
    forbid_total = forbid_hit = 0
    lats = []
    for r in res:
        c = cases.get(r['id'], {})
        expects = c.get('expect') or []
        forbids = c.get('forbid') or []
        items = [it for it in (r.get('items') or []) if isinstance(it, dict)]
        evaluated += 1
        type_ok = True
        for it in items:
            if 'memory_type' in it:
                if normalize_type(it.get('memory_type')) not in ('UserMemory', 'LongTermMemory'):
                    type_ok = False
            if 'action' in it:
                if str(it.get('action', '')).upper() not in ('ADD', 'UPDATE', 'MERGE', 'LINK', 'SUPERSEDE', 'RESOLVE', 'FORGET', 'SKIP', 'PENDING'):
                    type_ok = False
        schema_ok = bool(r.get('json_ok')) and type_ok
        if schema_ok:
            struct_ok += 1
        lats.append(r['latency_s'])
        matched_idx = set()
        exp_hits = []
        for e in expects:
            hit = None
            for idx, it in enumerate(items):
                if match_expect(it, e):
                    hit = idx
                    break
            exp_hits.append(hit is not None)
            total_expects += 1
            if hit is not None:
                hit_expects += 1
                matched_idx.add(hit)
                subj = e.get('subject', 'SELF')
                if subj != 'SELF':
                    subject_expects += 1
                    text = str(items[hit].get('key', '')) + str(items[hit].get('value', '')) + ' ' + ' '.join(items[hit].get('tags') or []) + ' ' + str(items[hit].get('subject_ref', ''))
                    if str(subj) in text:
                        subject_ok += 1
        forbid_found = []
        for f in forbids:
            forbid_total += 1
            for it in items:
                text = str(it.get('key', '')) + str(it.get('value', '')) + ' '.join(it.get('tags') or [])
                if str(f) in text:
                    forbid_found.append(f)
                    forbid_hit += 1
                    break
        total_items += len(items)
        matched_items += len(matched_idx)
        if expects:
            if all(exp_hits) and not forbid_found and schema_ok:
                case_pass += 1
        else:
            empty_cases += 1
            if len(items) > 0:
                empty_wrong += 1
            elif schema_ok:
                case_pass += 1
    all_lats = [x for x in lats if x is not None]
    warm = all_lats[1:] if len(all_lats) > 1 else all_lats
    summary = {
        'source': os.path.basename(src),
        'cases': evaluated,
        'enum_note': '接受中文枚举 用户记忆/长期记忆 等价于 UserMemory/LongTermMemory',
        'struct_success_rate': round(struct_ok / max(1, evaluated), 4),
        'recall': round(hit_expects / max(1, total_expects), 4),
        'fact_precision': round(matched_items / max(1, total_items), 4),
        'subject_judgement_accuracy': round(subject_ok / max(1, subject_expects), 4),
        'subject_expect_count': subject_expects,
        'wrong_write_rate_empty_cases': round(empty_wrong / max(1, empty_cases), 4),
        'empty_cases': empty_cases,
        'forbid_violation_rate': round(forbid_hit / max(1, forbid_total), 4),
        'case_pass_rate': round(case_pass / max(1, evaluated), 4),
        'latency_warm_p50_s': pct(warm, 50),
        'latency_warm_p95_s': pct(warm, 95),
        'latency_warm_mean_s': round(statistics.mean(warm), 3) if warm else None,
        'total_wall_s': round(sum(all_lats), 1),
    }
    json.dump(summary, open(out_file, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print(json.dumps(summary, ensure_ascii=False, indent=1))


if __name__ == '__main__':
    main()
