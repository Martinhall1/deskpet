"""Phase 6.5.5 应用内本地推理性能对比（同源样本，vivo 真机，JNI）。

对比配置（同一模型、4 线程、贪心采样、相同 12 条代表性中文输入）：
- A 基线：关闭固定前缀 KV 复用 + 关闭 memory list 完整即停
- B 仅输出缩短：关闭前缀复用 + 开启 early-stop
- C 仅前缀复用：开启前缀复用 + 关闭 early-stop
- D 最终：前缀复用 + early-stop（默认配置）

另记录：模型加载耗时、缓存命中 token、应用进程 RSS/VmHWM、温度、真实业务队列（sandbox localturn 到候选可见）。

用法：python tools/phase6/perf65.py [--target vivo]
"""
import json
import os
import statistics
import subprocess
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ROOT = os.path.dirname(TOOLS)
sys.path.insert(0, TOOLS)
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

SAMPLES = [
    "我叫张三",
    "我老婆叫李娜",
    "我女朋友叫小雨，她喜欢吃火锅",
    "我的钥匙放在客厅抽屉里",
    "我下周三要去北京出差",
    "我喜欢喝茶，不喜欢咖啡",
    "我妈妈叫王芳，她住在杭州",
    "我之前在A公司工作，现在跳槽到B公司了",
    "我今天有点累",
    "你记得我叫什么吗",
    "请忘掉我喜欢喝咖啡这件事",
    "我养了一只猫叫团子",
]

CONFIGS = [
    ("A_baseline", 0, 0),
    ("B_early_stop", 0, 1),
    ("C_prefix_cache", 1, 0),
    ("D_final", 1, 1),
]


def pct(vals, p):
    if not vals:
        return None
    vals = sorted(vals)
    k = max(0, min(len(vals) - 1, int(round((p / 100.0) * (len(vals) - 1)))))
    return round(vals[k], 3)


def resource(adb, serial):
    out = {}
    try:
        pid = subprocess.run([adb, "-s", serial, "shell", "pidof", "com.deskpet.eyes"], capture_output=True, timeout=8).stdout.decode().strip()
        if pid:
            st = subprocess.run([adb, "-s", serial, "shell", "cat", f"/proc/{pid}/status"], capture_output=True, timeout=8).stdout.decode("utf-8", "replace")
            for line in st.splitlines():
                if line.startswith("VmRSS:"):
                    out["vm_rss_kb"] = int(line.split()[1])
                if line.startswith("VmHWM:"):
                    out["vm_hwm_kb"] = int(line.split()[1])
    except Exception:
        pass
    try:
        t = subprocess.run([adb, "-s", serial, "shell", "cat /sys/class/thermal/thermal_zone*/temp"], capture_output=True, timeout=8).stdout.decode().strip()
        vals = [int(x) for x in t.split() if x.strip().isdigit() and int(x) > 1000]
        if vals:
            out["temp_max_c"] = round(max(vals) / 1000.0, 1)
            out["temp_avg_c"] = round(sum(vals) / len(vals) / 1000.0, 1)
    except Exception:
        pass
    return out


def main():
    target = "vivo"
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    adb, serial = require_target(target, None)
    p5.ensure_app(adb, serial)
    p5.run([adb, "-s", serial, "shell", "am force-stop", "com.deskpet.eyes"], timeout=30)
    time.sleep(1.5)
    p5.ensure_app(adb, serial)
    time.sleep(2.5)
    res = {"samples": len(SAMPLES), "threads": 4, "configs": {}, "resource_after": {}}
    load_measure = None
    for name, prefix, early in CONFIGS:
        p5.debug_cmd(adb, serial, "mem local release", wait=20)
        p5.debug_cmd(adb, serial, "mem local threads 4", wait=10)
        p5.debug_cmd(adb, serial, f"mem local opt {prefix} {early}", wait=10)
        ld = p5.debug_cmd(adb, serial, "mem local load", wait=40)
        load_ms = ((ld or {}).get("jni") or {}).get("load_ms")
        if load_measure is None and load_ms is not None:
            load_measure = load_ms
        rows = []
        for i, text in enumerate(SAMPLES):
            t0 = time.time()
            r = p5.debug_cmd(adb, serial, "mem local infer " + text, wait=60)
            rows.append({
                "i": i,
                "ok": bool(r.get("ok")),
                "schema_ok": bool(r.get("schema_ok")),
                "latency_ms": r.get("latency_ms"),
                "prompt_ms": r.get("prompt_ms"),
                "gen_ms": r.get("gen_ms"),
                "reused": r.get("reused_tokens"),
                "tokens_in": r.get("tokens_in"),
                "tokens_out": r.get("tokens_out"),
                "count": r.get("count"),
                "error": r.get("error", ""),
                "wall_ms": int((time.time() - t0) * 1000),
            })
        warm = rows[1:]
        lats = [x["latency_ms"] / 1000.0 for x in warm if x["latency_ms"] is not None]
        prompts = [x["prompt_ms"] for x in warm if x["prompt_ms"] is not None]
        gens = [x["gen_ms"] for x in warm if x["gen_ms"] is not None]
        outs = [x["tokens_out"] for x in warm if x["tokens_out"] is not None]
        summary = {
            "prefix_cache": bool(prefix),
            "early_stop": bool(early),
            "cold_first_latency_s": round((rows[0]["latency_ms"] or 0) / 1000.0, 3),
            "cold_prompt_ms": rows[0]["prompt_ms"],
            "warm_p50_s": pct(lats, 50),
            "warm_p95_s": pct(lats, 95),
            "warm_mean_s": round(statistics.mean(lats), 3) if lats else None,
            "warm_prompt_p50_ms": pct(prompts, 50),
            "warm_prompt_p95_ms": pct(prompts, 95),
            "warm_gen_p50_ms": pct(gens, 50),
            "warm_gen_p95_ms": pct(gens, 95),
            "avg_reused_tokens": round(statistics.mean([x["reused"] or 0 for x in warm]), 1) if warm else None,
            "avg_tokens_out": round(statistics.mean(outs), 1) if outs else None,
            "ok_count": sum(1 for x in rows if x["ok"]),
            "schema_ok_count": sum(1 for x in rows if x["schema_ok"]),
            "counts": [x["count"] for x in rows],
            "errors": [x["error"] for x in rows if x["error"]],
            "rows": rows,
        }
        res["configs"][name] = summary
        print(name, json.dumps({k: v for k, v in summary.items() if k not in ("rows", "counts", "errors")}, ensure_ascii=False), flush=True)
    res["load_ms"] = load_measure
    res["resource_after"] = resource(adb, serial)
    # 业务入口（引擎异步队列 + 解析 + 写候选）端到端
    try:
        p5.debug_cmd(adb, serial, "mem sandbox on", wait=15)
        p5.debug_cmd(adb, serial, "mem sandbox clear", wait=15)
        p5.debug_cmd(adb, serial, "mem sandbox speaker owner_male", wait=10)
        t0 = time.time()
        st = p5.debug_cmd(adb, serial, "mem sandbox localturn 我叫安德，是一名程序员", wait=15)
        mid = (st or {}).get("message_id", "")
        visible_ms = None
        while time.time() - t0 < 20:
            time.sleep(0.1)
            ent = p5.debug_cmd(adb, serial, "mem sandbox entities", wait=8)
            cands = ent.get("candidates") or []
            if any(c.get("message_id") == mid for c in cands):
                visible_ms = int((time.time() - t0) * 1000)
                break
        res["business_turn_ms"] = visible_ms
        res["business_turn_candidates"] = [
            {"action": c.get("action"), "category": c.get("category"), "value_len": len(c.get("value") or "")}
            for c in (p5.debug_cmd(adb, serial, "mem sandbox entities", wait=8).get("candidates") or [])
            if c.get("message_id") == mid
        ]
        p5.debug_cmd(adb, serial, "mem sandbox off", wait=15)
        print("BUSINESS_TURN", json.dumps({"ms": visible_ms, "candidates": res["business_turn_candidates"]}, ensure_ascii=False), flush=True)
    except Exception as e:
        res["business_turn_error"] = str(e)
    try:
        st = p5.debug_cmd(adb, serial, "mem local status", wait=15)
        res["final_jni_status"] = st.get("jni")
    except Exception:
        pass
    out_file = os.path.join(TOOLS, "phase6", "results", "perf65_jni.json")
    json.dump(res, open(out_file, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("RESOURCE", json.dumps(res, ensure_ascii=False)[:1] and json.dumps(
        {"load_ms": load_measure, "resource_after": res["resource_after"], "business_turn_ms": res.get("business_turn_ms")},
        ensure_ascii=False), flush=True)
    print("saved", out_file, flush=True)


if __name__ == "__main__":
    main()
