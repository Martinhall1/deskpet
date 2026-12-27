# -*- coding: utf-8 -*-
"""Phase 9.4 云端调用预算账本（持久化，进程重启不清零）。

- 账本：tools/output/budget_94.json
- 每次调用前 reserve() 预留保守费用上限，成功后 commit() 记录实际 usage；
- 免费额度不可可靠读取时一律按官方原价保守估算；
- 预算耗尽后 reserve() 返回 False，调用方必须停止新增付费请求。
"""
import json
import os
import threading
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LEDGER = os.path.join(TOOLS, "output", "budget_94.json")
TOTAL_CNY = 3.0
ALLOC = {"asr": 0.5, "realtime": 2.0, "other": 0.5}

# 官方单价（保守取值，2026-12 文档/实测）：
# - qwen3-asr-flash：0.00022 元/秒音频（按素材时长计费，与 tokens 无关）
# - qwen-audio-3.1-realtime-flash：按音频时长计费，取保守 0.002 元/秒 + 文本 tokens；
#   另按 9.0 实测单轮 0.02~0.15 元做会话级上限校验。
PRICE = {
    "qwen3-asr-flash": {"unit": "sec", "cny": 0.00022},
    "qwen-flash": {"unit": "tok", "in": 0.00015, "out": 0.0015},
    "qwen-audio-3.1-realtime-flash": {"unit": "sec", "cny": 0.002, "note": "保守上限估值"},
}

_lock = threading.Lock()


def _load():
    if os.path.exists(LEDGER):
        try:
            with open(LEDGER, encoding="utf-8") as f:
                d = json.load(f)
                if d.get("version") == 1:
                    return d
        except Exception:
            pass
    return {"version": 1, "budget_total_cny": TOTAL_CNY, "alloc": ALLOC,
            "calls": [], "reserved_cny": 0.0}


def _save(d):
    os.makedirs(os.path.dirname(LEDGER), exist_ok=True)
    tmp = LEDGER + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False, indent=1)
    os.replace(tmp, LEDGER)


def spent_cny(d=None):
    d = d or _load()
    return round(sum(c.get("est_cny", 0.0) for c in d["calls"]) + d.get("reserved_cny", 0.0), 6)


def remaining_cny():
    with _lock:
        d = _load()
        return round(d["budget_total_cny"] - spent_cny(d), 6)


def alloc_remaining(kind):
    with _lock:
        d = _load()
        used = sum(c.get("est_cny", 0.0) for c in d["calls"] if c.get("alloc") == kind)
        return round(d["alloc"].get(kind, 0.0) - used, 6)


def estimate(kind, model, audio_sec=0.0, tin=0, tout=0):
    p = PRICE.get(model)
    if not p:
        return 0.01  # 未知模型按 1 分保守预留
    if p["unit"] == "sec":
        return round(audio_sec * p["cny"] * 1.2 + 0.001, 6)  # 20% 缓冲 + 最小计费单位
    return round((tin * p["in"] + tout * p["out"]) / 1000.0 + 0.001, 6)


def reserve(kind, est_cny, note=""):
    """调用前预留。返回 True 表示可调用；False 表示预算不足，禁止调用。"""
    with _lock:
        d = _load()
        if spent_cny(d) + est_cny > d["budget_total_cny"] + 1e-9:
            return False
        d["reserved_cny"] = round(d.get("reserved_cny", 0.0) + est_cny, 6)
        _save(d)
        return True


def commit(kind, model, note="", audio_sec=0.0, usage=None, actual_cny=None,
           ms=None, free_quota="unknown", reserved_cny=None):
    """调用完成后记账。reserved_cny 必须等于调用前 reserve() 的额度（默认取 actual），
    先把预留全额释放，再按实际/官方价记录花费，避免预留缓冲永久占用预算。"""
    with _lock:
        d = _load()
        d["reserved_cny"] = max(0.0, round(d.get("reserved_cny", 0.0) - (reserved_cny if reserved_cny is not None else (actual_cny or 0.0)), 6))
        if actual_cny is None:
            p = PRICE.get(model)
            if p and p["unit"] == "sec":
                actual_cny = round(audio_sec * p["cny"], 6)
            else:
                actual_cny = 0.0
        d["calls"].append({
            "ts": int(time.time()),
            "kind": kind,
            "model": model,
            "note": note[:120],
            "audio_sec": round(audio_sec, 2),
            "usage": usage or {},
            "est_cny": actual_cny,
            "free_quota": free_quota,
            "ms": ms,
            "remaining_cny": round(d["budget_total_cny"] - spent_cny(d), 6),
        })
        _save(d)
        return d["calls"][-1]


def abort_reserve(est_cny):
    with _lock:
        d = _load()
        d["reserved_cny"] = max(0.0, round(d.get("reserved_cny", 0.0) - est_cny, 6))
        _save(d)


def summary():
    d = _load()
    by = {}
    for c in d["calls"]:
        k = c["kind"] + ":" + c["model"]
        by[k] = round(by.get(k, 0.0) + c["est_cny"], 6)
    return {
        "total": d["budget_total_cny"],
        "spent": spent_cny(d),
        "remaining": round(d["budget_total_cny"] - spent_cny(d), 6),
        "n_calls": len(d["calls"]),
        "by_kind_model": by,
    }


if __name__ == "__main__":
    print(json.dumps(summary(), ensure_ascii=False, indent=1))
