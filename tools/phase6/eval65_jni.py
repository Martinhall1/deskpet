"""Phase 6.5：通过应用内 JNI 本地推理运行已有 cases 评测（不产生云端费用）。

与旧 eval30.py 的区别：
- 推理走 vivo 真机 APP 内 libllama_jni.so（默认前缀复用 + memory list 完成即停）；
- 对话按 APP 实际 buildTranscript 形式拼接（user: ... / assistant: ...）；
- 输出结构与旧结果文件一致，可直接用 rescore.py 计算召回/精确/schema/延迟分项。

用法：python tools/phase6/eval65_jni.py --cases cases30.json --out results/jni30.json
"""
import json
import os
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ROOT = os.path.dirname(TOOLS)
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, TOOLS)
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402


def main():
    cases_file = "cases30.json"
    out_file = "results/jni30.json"
    for a in sys.argv[1:]:
        if a.startswith("--cases="):
            cases_file = a.split("=", 1)[1]
        if a.startswith("--out="):
            out_file = a.split("=", 1)[1]
    cases = json.load(open(os.path.join(HERE, cases_file), encoding="utf-8"))
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    p5.debug_cmd(adb, serial, "mem local release", wait=20)
    p5.debug_cmd(adb, serial, "mem local threads 4", wait=10)
    p5.debug_cmd(adb, serial, "mem local opt 1 1 0", wait=10)
    ld = p5.debug_cmd(adb, serial, "mem local load", wait=40)
    print("LOAD", json.dumps(ld, ensure_ascii=False)[:300], flush=True)
    results = []
    t_start = time.time()
    for idx, c in enumerate(cases):
        msgs = c.get("messages") or []
        transcript = "\n".join(("user: " if m.get("role") == "user" else "assistant: ") + str(m.get("content", "")).replace("\n", " ") for m in msgs)
        t0 = time.time()
        r = p5.debug_cmd(adb, serial, "mem local infer " + transcript, wait=70)
        wall = time.time() - t0
        items = []
        if r.get("ok"):
            for d in (r.get("decisions") or []):
                items.append({
                    "key": d.get("key", ""),
                    "value": d.get("value", ""),
                    "memory_type": "UserMemory",
                    "tags": [],
                    "action": "ADD",
                    "category": d.get("category", ""),
                    "subject_ref": "SELF",
                    "evidence_type": d.get("evidence", "UNCONFIRMED"),
                })
        rec = {
            "id": c.get("id"),
            "tag": c.get("tag"),
            "json_ok": bool(r.get("ok")),
            "schema_ok": bool(r.get("schema_ok")),
            "latency_s": round((r.get("latency_ms") or int(wall * 1000)) / 1000.0, 3),
            "prompt_ms": r.get("prompt_ms"),
            "gen_ms": r.get("gen_ms"),
            "reused_tokens": r.get("reused_tokens"),
            "tokens_in": r.get("tokens_in"),
            "tokens_out": r.get("tokens_out"),
            "source": r.get("source", ""),
            "error": r.get("error", ""),
            "items": items,
        }
        results.append(rec)
        print(f"{idx+1}/{len(cases)} {rec['id']} ok={rec['json_ok']} items={len(items)} lat={rec['latency_s']} "
              f"prompt={rec['prompt_ms']} gen={rec['gen_ms']} out={rec['tokens_out']}", flush=True)
    out_path = os.path.join(HERE, out_file)
    json.dump({"meta": {"source": "app-jni", "cases": len(results), "wall_s": round(time.time() - t_start, 1)}, "results": results},
              open(out_path, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("saved", out_path, "wall_s", round(time.time() - t_start, 1), flush=True)


if __name__ == "__main__":
    main()
