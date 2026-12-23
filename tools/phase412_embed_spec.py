# -*- coding: utf-8 -*-
"""生成 bge 向量评测的设备 spec（docs/queries 内联）。用法：python tools/phase412_embed_spec.py [threads] [out_bin] [--timing-only]"""
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
D = os.path.join(ROOT, "artifacts", "phase4_12", "embed")


def main():
    threads = int(sys.argv[1]) if len(sys.argv) > 1 and sys.argv[1].isdigit() else 4
    out_bin = sys.argv[2] if len(sys.argv) > 2 else f"emb_docs_t{threads}.bin"
    timing_only = "--timing-only" in sys.argv
    docs = json.load(open(os.path.join(D, "docs.json"), encoding="utf-8"))["docs"]
    queries = json.load(open(os.path.join(D, "queries.json"), encoding="utf-8"))["queries"]
    spec = {
        "model": "models/bge-small-zh-v1.5/model_quantized.onnx",
        "vocab": "models/bge-small-zh-v1.5/vocab.txt",
        "threads": threads,
        "max_len": 96,
        "batch_size": 8,
        "warmup": 10,
        "iters": 100,
        "timing_text": "我今天早上吃了两个包子，然后去公司上班。",
        "top_k": 5,
        "out_bin": out_bin,
    }
    if timing_only:
        name = f"spec_embed_timing_t{threads}.json"
        if len(sys.argv) > 2 and sys.argv[2] == "--nnapi":
            spec["nnapi"] = True
    else:
        instruct = "--instruct" in sys.argv
        prefix = "为这个句子生成表示以用于检索相关文章：" if instruct else ""
        spec["docs"] = [{"id": d["id"], "text": d["content"]} for d in docs]
        spec["queries"] = [{"id": q["id"], "text": prefix + q["text"]} for q in queries]
        spec["scales"] = [100, 1000, 10000]
        if "--nnapi" in sys.argv:
            spec["nnapi"] = True
        name = f"spec_embed_t{threads}{'_instruct' if instruct else ''}.json"
    path = os.path.join(D, name)
    json.dump(spec, open(path, "w", encoding="utf-8"), ensure_ascii=False)
    print(path, os.path.getsize(path) // 1024, "KB")


if __name__ == "__main__":
    main()
