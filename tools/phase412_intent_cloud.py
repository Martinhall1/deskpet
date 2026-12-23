# -*- coding: utf-8 -*-
"""评估2 云端对照：qwen-flash 对 100 条意图测试集做单标签分类（低温、控制费用）。"""
import concurrent.futures
import json
import os
import time
import urllib.request

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
I = os.path.join(ROOT, "artifacts", "phase4_12", "intent")
URL = "https://dashscope.aliyuncs.com/api/v1/services/aigc/text-generation/generation"
LABELS = ["time", "weather", "alarm", "reminder", "memory", "stop_playback",
          "volume", "chitchat", "complex", "unknown"]

SYS = """你是意图分类器。把用户的话分类为以下标签之一，只输出标签本身，不要解释：
time=问时间日期; weather=问天气; alarm=定闹钟/叫醒; reminder=定时提醒/待办; memory=记忆存取/回忆;
stop_playback=停止说话或播放; volume=调音量/静音; chitchat=闲聊问候; complex=包含两个及以上任务的复合指令;
unknown=无法理解/明确拒绝或否定操作/信息不足。"""


def api_key():
    for line in open(os.path.join(ROOT, "secrets.properties"), encoding="utf-8"):
        line = line.strip()
        if line.startswith("qwen.apiKey") and "=" in line:
            return line.split("=", 1)[1].strip()
    raise SystemExit("no dashscope key")


def call(key, text):
    body = json.dumps({
        "model": "qwen-flash",
        "input": {"messages": [{"role": "system", "content": SYS}, {"role": "user", "content": text}]},
        "parameters": {"temperature": 0.0, "max_tokens": 8, "result_format": "message"},
    }).encode("utf-8")
    req = urllib.request.Request(URL, data=body, headers={
        "Authorization": "Bearer " + key, "Content-Type": "application/json"})
    t0 = time.time()
    with urllib.request.urlopen(req, timeout=60) as r:
        d = json.loads(r.read())
    ms = (time.time() - t0) * 1000
    content = d["output"]["choices"][0]["message"]["content"].strip()
    usage = d.get("usage", {})
    lab = next((l for l in LABELS if l in content), "unknown")
    return lab, content, ms, usage.get("input_tokens", 0), usage.get("output_tokens", 0)


def main():
    test = json.load(open(os.path.join(I, "test.json"), encoding="utf-8"))["queries"]
    key = api_key()
    results = {}

    def work(t):
        try:
            return t["id"], call(key, t["text"])
        except Exception as e:  # noqa
            return t["id"], ("unknown", "ERR:" + str(e)[:80], 0, 0, 0)

    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as ex:
        for tid, (lab, raw, ms, itok, otok) in ex.map(work, test):
            results[tid] = {"label": lab, "raw": raw, "ms": round(ms, 1), "in": itok, "out": otok}
    lats = sorted(v["ms"] for v in results.values())
    tin = sum(v["in"] for v in results.values())
    tout = sum(v["out"] for v in results.values())
    # qwen-flash 价格（2025 公开价，元/百万 token，仅作估算）
    cost = (tin * 0.15 + tout * 1.5) / 1e6
    out = {
        "results": results,
        "latency_ms_p50": round(lats[len(lats) // 2], 1),
        "latency_ms_p95": round(lats[int(len(lats) * 0.95)], 1),
        "tokens": {"input": tin, "output": tout},
        "cost_cny": round(cost, 5),
    }
    json.dump(out, open(os.path.join(I, "cloud_qwen_flash.json"), "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("done", len(results), "in", tin, "out", tout, "cost", round(cost, 5), "p50", out["latency_ms_p50"], "p95", out["latency_ms_p95"])


if __name__ == "__main__":
    main()
