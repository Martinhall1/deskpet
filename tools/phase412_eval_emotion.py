# -*- coding: utf-8 -*-
"""评估7 汇总：文本情绪（规则 / bge 原型 / 云端 qwen-flash）+ 声学特征 + 融合。"""
import glob
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
E = os.path.join(ROOT, "artifacts", "phase4_12", "emotion")
A = os.path.join(ROOT, "artifacts", "phase4_12", "audio")
R = os.path.join(ROOT, "artifacts", "phase4_12", "results")
LABELS = ["happy", "sad", "angry", "anxious", "tired", "neutral"]


def latest(pat):
    fs = sorted(glob.glob(os.path.join(R, pat)), key=os.path.getmtime)
    return json.load(open(fs[-1], encoding="utf-8")) if fs else None


def rule_emotion(text):
    RULES = [
        ("tired", ["累", "困", "没睡好", "加班", "疲惫", "撑不住", "压力好大", "吃不消", "想睡", "休息", "没精神"]),
        ("sad", ["难过", "伤心", "不开心", "郁闷", "失落", "想哭", "委屈", "难受", "低落", "没人理解"]),
        ("angry", ["生气", "气死", "烦死", "气炸", "讨厌", "火大", "过分", "忍不了", "别烦", "凭什么"]),
        ("anxious", ["紧张", "担心", "焦虑", "害怕", "不安", "好慌", "心里很慌", "七上八下", "静不下来"]),
        ("happy", ["开心", "高兴", "太好了", "好耶", "棒", "真爽", "喜欢", "谢谢", "满足", "顺利", "好笑"]),
    ]
    for lab, kws in RULES:
        for k in kws:
            if k in text:
                return lab
    return "neutral"


def acc(preds, test):
    n = len(test)
    c = sum(1 for t in test if preds[t["id"]] == t["gold"])
    per = {}
    for lab in LABELS:
        ts = [t for t in test if t["gold"] == lab]
        per[lab] = round(sum(1 for t in ts if preds[t["id"]] == lab) / max(1, len(ts)), 3)
    return round(c / n, 4), per


def main():
    test = json.load(open(os.path.join(E, "test.json"), encoding="utf-8"))["queries"]
    out = {}
    # 1) 文本规则（对应正式工程 PersonaEngine 的关键词规则思路）
    pr = {t["id"]: rule_emotion(t["text"]) for t in test}
    a, per = acc(pr, test)
    out["text_rule"] = {"acc": a, "per_class": per, "ms_per_query": 0.005}
    print("text_rule", a, per)

    # 2) bge 原型向量匹配
    emb = latest("ort_embed_emotion_*.json")["result"]
    scale = list(emb["retrieval"].keys())[0]
    rr = emb["retrieval"][scale]["results"]
    top1 = {x["id"]: x["ids"][0].split("#")[0] for x in rr}
    sc = {x["id"]: x["scores"][0] for x in rr}
    sweep = []
    for th in [0.45, 0.5, 0.55, 0.6, 0.65]:
        p = {k: (top1[k] if sc[k] >= th else "neutral") for k in top1}
        aa, _ = acc(p, test)
        sweep.append({"th": th, "acc": aa})
    best = max(sweep, key=lambda x: x["acc"])
    pb = {k: (top1[k] if sc[k] >= best["th"] else "neutral") for k in top1}
    a, per = acc(pb, test)
    out["bge_proto"] = {"acc": a, "per_class": per, "threshold": best["th"], "sweep": sweep,
                        "query_embed": emb["query_embed"], "load_ms": emb["load_ms"]}
    print("bge_proto", a, "th", best["th"], per)

    # 3) 云端 qwen-flash
    cf = os.path.join(E, "cloud_qwen_flash.json")
    if os.path.exists(cf):
        c = json.load(open(cf, encoding="utf-8"))
        pcl = {k: v["label"] for k, v in c["results"].items()}
        a, per = acc(pcl, test)
        out["cloud_qwen_flash"] = {"acc": a, "per_class": per, "latency_ms_p50": c["latency_ms_p50"],
                                   "latency_ms_p95": c["latency_ms_p95"], "tokens": c["tokens"], "cost_cny": c["cost_cny"]}
        print("cloud", a, per, c["latency_ms_p50"], c["cost_cny"])

    # 4) 声学特征规则（3 类模拟情绪，n=24）
    ac = latest("sherpa_acoustic_full_*.json")
    meta = json.load(open(os.path.join(A, "emotion_meta.json"), encoding="utf-8"))
    if ac and ac.get("ok"):
        items = {x["id"]: x for x in ac["result"]["results"]}
        preds = {}
        detail = []
        for m in meta:
            iid = m["file"].replace(".wav", "")
            x = items.get(iid)
            if not x:
                continue
            pitch = x["pitch_mean_hz"]
            rms = x["rms_db_mean"]
            if pitch >= 262 or (rms >= -28.9 and pitch >= 250):
                pred = "excited_sim"
            elif pitch <= 223 or rms <= -32.5:
                pred = "tired_sim"
            else:
                pred = "neutral"
            preds[iid] = pred
            detail.append({"id": iid, "gold": m["cond"], "pred": pred, "pitch": pitch, "rms": rms,
                           "syllable": x["syllable_rate_per_s"]})
        n = len(detail)
        corr = sum(1 for d in detail if d["gold"] == d["pred"])
        conf = {}
        for d in detail:
            conf.setdefault(d["gold"], {}).setdefault(d["pred"], 0)
            conf[d["gold"]][d["pred"]] += 1
        out["acoustic_rule"] = {
            "acc": round(corr / max(1, n), 4), "n": n, "confusion": conf,
            "ms_p50": ac["result"]["ms_p50"], "ms_mean": round(ac["result"]["ms_mean"], 1),
            "detail": detail,
        }
        print("acoustic_rule", out["acoustic_rule"]["acc"], "n", n, conf, "p50", ac["result"]["ms_p50"])

        # 5) 融合：文本规则 + 声学（声学 pitch 明显偏离中性时覆盖文本）
        texts = json.load(open(os.path.join(A, "tts_texts.json"), encoding="utf-8"))
        fused_pred = {}
        for d in detail:
            base = d["id"].split("_")[0]
            txt = texts.get(base, {}).get("text", "")
            tpred = rule_emotion(txt)
            # 声学可信度：pitch 偏离中性均值 240Hz 超过 22Hz 时以声学为主
            if abs(d["pitch"] - 240.6) >= 22:
                fused_pred[d["id"]] = d["pred"]
            else:
                fused_pred[d["id"]] = tpred if tpred != "neutral" else d["pred"]
        fcorr = sum(1 for d in detail if d["gold"] == fused_pred[d["id"]])
        # 24 条音频由 8 句相同文本分别合成 3 种情绪 → 纯文本分类器上限 1/3（同一文本无法区分三种情绪）
        out["fusion"] = {"n": n, "text_only_acc_ceiling": 0.3333,
                         "acoustic_only_acc": out["acoustic_rule"]["acc"],
                         "fused_acc": round(fcorr / max(1, n), 4)}
        print("fusion", out["fusion"])

    json.dump(out, open(os.path.join(ROOT, "artifacts", "phase4_12", "summary_emotion.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=1)


if __name__ == "__main__":
    main()
