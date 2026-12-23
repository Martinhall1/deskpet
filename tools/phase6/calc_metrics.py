"""从评估结果 JSON 重新按场景标签计算指标（不依赖 eval 脚本里的固定 id 子集）。"""

import json
import os
import sys

ROOT = os.path.dirname(os.path.abspath(__file__))


def calc(path):
    d = json.load(open(path, encoding='utf-8'))
    res = [r for r in d['results'] if r.get('latency_s') is not None]
    def by_tags(tags):
        return [r for r in res if r['tag'] in tags]
    neg_tags = {'疑问句', '闲聊', '假设', '遗忘', '否定偏好', '否定物品', '身份否定', '否定工作'}
    upd_tags = {'偏好更新', '位置更新', '纠正', '纠正日期', '纠正关系', '否定计划', '事件完成', '事件进展', '身份否定'}
    neg = by_tags(neg_tags)
    upd = by_tags(upd_tags)
    # 否定/疑问误记率：这些场景若产生了期望之外的条目
    neg_wrong = [r for r in neg if r['n_items'] > 0 and not r.get('expect_hits')]
    out = dict(d.get('summary', {}))
    out['by_tag_negation_question_clean_rate'] = round(1 - len(neg_wrong) / max(1, len(neg)), 4)
    out['by_tag_update_delete_pass_rate'] = round(sum(1 for r in upd if r['case_pass']) / max(1, len(upd)), 4)
    out['by_tag_negation_subset_n'] = len(neg)
    out['by_tag_update_subset_n'] = len(upd)
    # 召回/精确率重算
    with_exp = [r for r in res if r.get('expect_hits')]
    total_exp = sum(len(r['expect_hits']) for r in with_exp)
    hit_exp = sum(sum(1 for x in r['expect_hits'] if x) for r in with_exp)
    out['recall_recalc'] = round(hit_exp / max(1, total_exp), 4)
    out['expect_total'] = total_exp
    total_items = sum(r['n_items'] for r in res)
    matched = sum(r['matched_items'] for r in res)
    out['fact_precision_recalc'] = round(matched / max(1, total_items), 4)
    out['items_total'] = total_items
    return out


if __name__ == '__main__':
    for p in sys.argv[1:]:
        path = p if os.path.isabs(p) else os.path.join(ROOT, 'results', p)
        print('===', os.path.basename(path))
        print(json.dumps(calc(path), ensure_ascii=False, indent=1))
