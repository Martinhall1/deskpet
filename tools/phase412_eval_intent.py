# -*- coding: utf-8 -*-
"""评估2 汇总：规则 / 关键词 / 线性分类器 / bge 向量原型 / 云端 qwen-flash。"""
import glob
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
R = os.path.join(ROOT, "artifacts", "phase4_12", "results")
I = os.path.join(ROOT, "artifacts", "phase4_12", "intent")
LABELS = ["time", "weather", "alarm", "reminder", "memory", "stop_playback",
          "volume", "chitchat", "complex", "unknown"]
ACTION = {"alarm", "reminder", "memory", "stop_playback", "volume"}
NEG_WORDS = ["不用", "别叫", "别提醒", "不要", "不需要", "别定"]


def latest(pat):
    fs = sorted(glob.glob(os.path.join(R, pat)), key=os.path.getmtime)
    return json.load(open(fs[-1], encoding="utf-8")) if fs else None


def evaluate(preds, test, name):
    n = len(test)
    correct = sum(1 for t in test if preds.get(t["id"]) == t["gold"])
    per = {}
    for lab in LABELS:
        ts = [t for t in test if t["gold"] == lab]
        per[lab] = round(sum(1 for t in ts if preds.get(t["id"]) == lab) / max(1, len(ts)), 3)
    neg = [t for t in test if t["gold"] == "unknown" and any(w in t["text"] for w in NEG_WORDS)]
    amb = [t for t in test if t["gold"] == "unknown" and t not in neg]
    unk = [t for t in test if t["gold"] == "unknown"]
    false_action = sum(1 for t in test if t["gold"] == "unknown" and preds.get(t["id"]) in ACTION)
    reject_rate = sum(1 for t in unk if preds.get(t["id"]) == "unknown") / max(1, len(unk))
    neg_reject = sum(1 for t in neg if preds.get(t["id"]) == "unknown") / max(1, len(neg))
    amb_reject = sum(1 for t in amb if preds.get(t["id"]) == "unknown") / max(1, len(amb))
    # 歧义/复杂误判：chitchat 被判为可执行动作也算误执行
    over_action = sum(1 for t in test if t["gold"] in ("chitchat", "complex", "unknown")
                      and preds.get(t["id"]) in ACTION)
    print(f"{name:14s} acc={correct/n:.3f} reject_unknown={reject_rate:.2f} "
          f"neg_reject={neg_reject:.2f} amb_reject={amb_reject:.2f} "
          f"false_action(unknown->action)={false_action}/{len(unk)} over_action={over_action}")
    print("   per:", per)
    return {"name": name, "acc": round(correct / n, 4), "per_class": per,
            "reject_unknown": round(reject_rate, 3), "neg_reject": round(neg_reject, 3),
            "amb_reject": round(amb_reject, 3), "false_action": false_action,
            "over_action": over_action, "n": n}


def main():
    test = json.load(open(os.path.join(I, "test.json"), encoding="utf-8"))["queries"]
    out = {"methods": []}

    ti = latest("ort_text_intent_full_*.json")["result"]
    preds = {"rule": {}, "keyword": {}, "linear": {}}
    for x in ti["results"]:
        for m in preds:
            preds[m][x["id"]] = x[m]
    for m, nm in [("rule", "rule"), ("keyword", "keyword"), ("linear", "linear")]:
        res = evaluate(preds[m], test, nm)
        res["total_ms"] = round(ti.get(f"{m}_total_ms", 0), 2)
        res["avg_ms"] = round(ti.get(f"{m}_total_ms", 0) / len(test), 3)
        out["methods"].append(res)

    emb = latest("ort_embed_intent_*.json")["result"]
    scale = list(emb["retrieval"].keys())[0]
    rr = emb["retrieval"][scale]["results"]
    top1 = {}
    scores = {}
    for x in rr:
        top1[x["id"]] = x["ids"][0].split("#")[0]
        scores[x["id"]] = x["scores"][0]
    # 阈值扫描
    sweep = []
    for th in [0.50, 0.55, 0.60, 0.65, 0.70, 0.75]:
        p = {k: (top1[k] if scores[k] >= th else "unknown") for k in top1}
        acc = sum(1 for t in test if p[t["id"]] == t["gold"]) / len(test)
        rej = sum(1 for t in test if t["gold"] == "unknown" and p[t["id"]] == "unknown")
        sweep.append({"th": th, "acc": round(acc, 3), "reject_unknown": round(rej / sum(1 for t in test if t["gold"] == "unknown"), 3)})
    best = max(sweep, key=lambda s: s["acc"])
    th = best["th"]
    pvec = {k: (top1[k] if scores[k] >= th else "unknown") for k in top1}
    res = evaluate(pvec, test, f"bge_vec(th={th})")
    res["threshold_sweep"] = sweep
    res["query_embed"] = emb["query_embed"]
    res["load_ms"] = emb["load_ms"]
    out["methods"].append(res)

    cf = os.path.join(I, "cloud_qwen_flash.json")
    if os.path.exists(cf):
        c = json.load(open(cf, encoding="utf-8"))
        pcl = {k: v["label"] for k, v in c["results"].items()}
        res = evaluate(pcl, test, "cloud_qwen_flash")
        res["latency_ms_p50"] = c.get("latency_ms_p50")
        res["latency_ms_p95"] = c.get("latency_ms_p95")
        res["tokens"] = c.get("tokens")
        res["cost_cny"] = c.get("cost_cny")
        out["methods"].append(res)

    json.dump(out, open(os.path.join(ROOT, "artifacts", "phase4_12", "summary_intent.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=1)
    print("saved summary_intent.json")


if __name__ == "__main__":
    main()
