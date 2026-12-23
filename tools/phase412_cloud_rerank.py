# -*- coding: utf-8 -*-
"""评估1 云端对照：用 qwen-flash 对关键词检索 top5 候选做语义重排（100 条查询，控制费用）。"""
import concurrent.futures
import glob
import json
import os
import time
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
R = os.path.join(ROOT, "artifacts", "phase4_12", "results")
D = os.path.join(ROOT, "artifacts", "phase4_12", "embed")
OUT = os.path.join(ROOT, "artifacts", "phase4_12", "embed", "cloud_rerank.json")
URL = "https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation"

SYS = ("你是记忆检索重排器。用户给出一条查询和若干条候选记忆（编号 1..k）。"
       "请选出与查询语义最相关、且真正回答了查询的那条记忆。若没有一条相关，输出 0。"
       "只输出一个数字编号，不要解释。")


def api_key():
    for line in open(os.path.join(ROOT, "secrets.properties"), encoding="utf-8"):
        if line.startswith("qwen.apiKey"):
            return line.split("=", 1)[1].strip()
    raise SystemExit("no key")


def main():
    docs = {d["id"]: d for d in json.load(open(os.path.join(D, "docs.json"), encoding="utf-8"))["docs"]}
    queries = json.load(open(os.path.join(D, "queries.json"), encoding="utf-8"))["queries"]
    kwf = sorted(glob.glob(os.path.join(R, "sherpa_keyword_search_*.json")), key=os.path.getmtime)[-1]
    kw = json.load(open(kwf, encoding="utf-8"))
    res = kw["result"]
    print("kw keys", list(res.keys())[:10])
    # 找 100 条规模的关键词 topK 候选
    scales = res.get("scales") or res
    cand = None
    for k in ("100", "100"):
        if isinstance(scales, dict) and k in scales:
            cand = scales[k]
            break
    if cand is None:
        raise SystemExit("cannot locate keyword scale 100: " + str(list(scales.keys())))
    cand_map = {x["id"]: x["ids"] for x in (cand["results"] if isinstance(cand, dict) else cand)}
    key = api_key()
    out = {}

    def work(q):
        ids = cand_map.get(q["id"], [])[:5]
        lines = [f"{i+1}. {docs[did]['content'][:80]}" for i, did in enumerate(ids)]
        user = "查询：" + q["text"] + "\n候选记忆：\n" + "\n".join(lines)
        body = json.dumps({"model": "qwen-flash", "input": {"messages": [
            {"role": "system", "content": SYS}, {"role": "user", "content": user}]},
            "parameters": {"temperature": 0.0, "max_tokens": 6, "result_format": "message"}}).encode()
        req = urllib.request.Request(URL, data=body, headers={
            "Authorization": "Bearer " + key, "Content-Type": "application/json"})
        t0 = time.time()
        try:
            with urllib.request.urlopen(req, timeout=60) as r:
                d = json.loads(r.read())
            ms = (time.time() - t0) * 1000
            c = d["output"]["choices"][0]["message"]["content"].strip()
            u = d.get("usage", {})
            num = "".join(ch for ch in c if ch.isdigit())
            pick = int(num) if num else 0
            chosen = ids[pick - 1] if 1 <= pick <= len(ids) else None
            return q["id"], {"pick": pick, "chosen": chosen, "raw": c[:20], "ms": round(ms, 1),
                             "in": u.get("input_tokens", 0), "out": u.get("output_tokens", 0), "cands": ids}
        except Exception as e:  # noqa
            return q["id"], {"pick": -1, "chosen": None, "raw": "ERR:" + str(e)[:60], "ms": 0, "in": 0, "out": 0, "cands": ids}

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        for qid, v in ex.map(work, queries):
            out[qid] = v
    lats = sorted(v["ms"] for v in out.values())
    tin = sum(v["in"] for v in out.values())
    tout = sum(v["out"] for v in out.values())
    meta = {"latency_ms_p50": round(lats[len(lats) // 2], 1), "latency_ms_p95": round(lats[int(len(lats) * 0.95)], 1),
            "tokens": {"input": tin, "output": tout}, "cost_cny": round((tin * 0.15 + tout * 1.5) / 1e6, 5),
            "n": len(out)}
    json.dump({"results": out, "meta": meta}, open(OUT, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("done", meta)


if __name__ == "__main__":
    main()
