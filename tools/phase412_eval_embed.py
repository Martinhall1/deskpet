# -*- coding: utf-8 -*-
"""评估1 汇总：bge 语义检索（无/有检索指令）vs 关键词基线 vs 云端 qwen-flash 重排。"""
import glob
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
D = os.path.join(ROOT, "artifacts", "phase4_12", "embed")
R = os.path.join(ROOT, "artifacts", "phase4_12", "results")


def latest(pat):
    fs = sorted(glob.glob(os.path.join(R, pat)), key=os.path.getmtime)
    return json.load(open(fs[-1], encoding="utf-8")) if fs else None


def metrics(queries, top_lists, scores=None):
    """top_lists: qid -> ranked ids; scores: qid -> ranked scores (optional)."""
    ans = [q for q in queries if q.get("gold_id")]
    r1 = r3 = mrr = 0.0
    for q in ans:
        ids = top_lists.get(q["id"], [])
        gold = q["gold_id"]
        if ids and ids[0] == gold:
            r1 += 1
        if gold in ids[:3]:
            r3 += 1
        rank = ids.index(gold) + 1 if gold in ids else 0
        mrr += (1.0 / rank) if rank else 0.0
    n = max(1, len(ans))
    out = {"n_answerable": len(ans), "recall@1": round(r1 / n, 4), "recall@3": round(r3 / n, 4),
           "mrr": round(mrr / n, 4)}
    # 分类别
    cats = {}
    for cat in sorted(set(q["category"] for q in ans)):
        qs = [q for q in ans if q["category"] == cat]
        c1 = sum(1 for q in qs if (top_lists.get(q["id"]) or [None])[0] == q["gold_id"])
        c3 = sum(1 for q in qs if q["gold_id"] in top_lists.get(q["id"], [])[:3])
        cm = sum((1.0 / (top_lists[q["id"]].index(q["gold_id"]) + 1)) if q["gold_id"] in top_lists.get(q["id"], []) else 0 for q in qs)
        cats[cat] = {"n": len(qs), "r1": round(c1 / len(qs), 3), "r3": round(c3 / len(qs), 3), "mrr": round(cm / len(qs), 3)}
    out["by_category"] = cats
    # 时间变化查询：旧记忆陷阱文档（t001..t012）排第一的比例
    temporal = [q for q in queries if q["category"] == "temporal"]
    trap_top1 = sum(1 for q in temporal if (top_lists.get(q["id"]) or [""])[0].startswith("t"))
    out["temporal_trap_top1_rate"] = round(trap_top1 / max(1, len(temporal)), 3)
    # 无答案查询（false_premise + unanswerable）
    unans = [q for q in queries if not q.get("gold_id")]
    if scores is not None:
        for th in [0.5, 0.55, 0.6, 0.65]:
            fr = sum(1 for q in unans if scores.get(q["id"], [0])[0] >= th) / max(1, len(unans))
            rej = sum(1 for q in ans if scores.get(q["id"], [0])[0] < th) / max(1, len(ans))
            out.setdefault("threshold_sweep", []).append({"th": th, "false_recall_unanswerable": round(fr, 3),
                                                          "miss_answerable": round(rej, 3)})
        out["unanswerable_top1_score_mean"] = round(sum(scores[q["id"]][0] for q in unans) / max(1, len(unans)), 3)
        out["unanswerable_top1_score_max"] = round(max(scores[q["id"]][0] for q in unans), 3)
    return out


def main():
    queries = json.load(open(os.path.join(D, "queries.json"), encoding="utf-8"))["queries"]
    out = {}

    # 1) 关键词基线
    kw = latest("sherpa_keyword_search_*.json")["result"]["scales"]
    out["keyword"] = {"scales": {}, "timing": {}}
    for sc in ("100", "1000", "10000"):
        if sc not in kw:
            continue
        top = {x["id"]: x["ids"] for x in kw[sc]["results"]}
        m = metrics(queries, top)
        m["total_ms"] = round(kw[sc]["total_ms"], 2)
        m["avg_ms"] = round(kw[sc]["total_ms"] / len(kw[sc]["results"]), 3)
        out["keyword"]["scales"][sc] = m
        out["keyword"]["timing"][sc] = {"total_ms": round(kw[sc]["total_ms"], 2),
                                        "avg_ms": round(kw[sc]["total_ms"] / len(kw[sc]["results"]), 3)}
        print("keyword", sc, {k: m[k] for k in ("recall@1", "recall@3", "mrr", "temporal_trap_top1_rate", "avg_ms")})

    # 2) bge（无指令 / 有指令）
    for key, pat in [("bge", "ort_embed_full_t4_20*.json"), ("bge_instruct", "ort_embed_full_t4_inst_*.json")]:
        f = latest(pat)
        if not f or not f.get("ok"):
            continue
        r = f["result"]
        ret = r["retrieval"]
        out[key] = {"scales": {}, "query_embed": r["query_embed"], "infer": r["infer"],
                    "load_ms": r["load_ms"], "precompute_ms": r["precompute_ms"],
                    "per_doc_ms_mean": r["per_doc_ms_mean"],
                    "pss_kb": f.get("mem_after", {}).get("pss_kb"),
                    "temp_before": f.get("_meta", {}).get("device_before", {}).get("temp_c"),
                    "temp_after": f.get("_meta", {}).get("device_after", {}).get("temp_c")}
        for sc in sorted(ret.keys(), key=int):
            rr = ret[sc]["results"]
            top = {x["id"]: x["ids"] for x in rr}
            scores = {x["id"]: x["scores"] for x in rr}
            m = metrics(queries, top, scores)
            m["dot"] = ret[sc].get("dot")
            out[key]["scales"][sc] = m
            print(key, sc, {k: m[k] for k in ("recall@1", "recall@3", "mrr", "temporal_trap_top1_rate")},
                  "unans_max", m.get("unanswerable_top1_score_max"))

    # 3) 云端重排
    cf = os.path.join(D, "cloud_rerank.json")
    if os.path.exists(cf):
        c = json.load(open(cf, encoding="utf-8"))
        res = c["results"]
        top = {qid: ([v["chosen"]] if v.get("chosen") else []) for qid, v in res.items()}
        m = metrics(queries, top)
        unans = [q for q in queries if not q.get("gold_id")]
        m["unanswerable_reject_rate"] = round(sum(1 for q in unans if res[q["id"]].get("chosen") is None) / max(1, len(unans)), 3)
        m["false_recall_unanswerable"] = round(1 - m["unanswerable_reject_rate"], 3)
        # 候选召回（关键词 top5 是否包含 gold）
        cand_hit = sum(1 for q in queries if q.get("gold_id") and q["gold_id"] in res[q["id"]].get("cands", []))
        m["candidate_recall@5"] = round(cand_hit / max(1, sum(1 for q in queries if q.get("gold_id"))), 3)
        m["meta"] = c["meta"]
        out["cloud_rerank"] = m
        print("cloud_rerank", {k: m[k] for k in ("recall@1", "recall@3", "mrr", "temporal_trap_top1_rate", "candidate_recall@5", "unanswerable_reject_rate")})

    json.dump(out, open(os.path.join(ROOT, "artifacts", "phase4_12", "summary_embed.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=1)
    print("saved summary_embed.json")


if __name__ == "__main__":
    main()
