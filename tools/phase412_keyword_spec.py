# -*- coding: utf-8 -*-
"""生成关键词检索基线设备 spec（MemoryRules.searchSmart 移植算法）。"""
import json
import os

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
D = os.path.join(ROOT, "artifacts", "phase4_12", "embed")


def main():
    docs = json.load(open(os.path.join(D, "docs.json"), encoding="utf-8"))["docs"]
    queries = json.load(open(os.path.join(D, "queries.json"), encoding="utf-8"))["queries"]
    spec = {
        "items": [{"id": d["id"], "content": d["content"], "keywords": d.get("keywords", ""),
                   "importance": d.get("importance", 0.6), "type": d.get("type", "FACT")} for d in docs],
        "queries": [{"id": q["id"], "text": q["text"]} for q in queries],
        "scales": [100, 1000, 10000],
        "top_k": 5,
    }
    p = os.path.join(D, "spec_keyword.json")
    json.dump(spec, open(p, "w", encoding="utf-8"), ensure_ascii=False)
    print(p, os.path.getsize(p) // 1024, "KB")


if __name__ == "__main__":
    main()
