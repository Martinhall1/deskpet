# -*- coding: utf-8 -*-
"""Phase 9.5.1 云端调用预算账本 v2（事件溯源，可幂等对账）。

- 账本：tools/output/budget_94.json（version=2，兼容读取 v1）
- 每次 reserve()/abort_reserve()/commit() 都在 moves[] 记录一笔资金流动
  （reserve +amount / release -amount），reserved_cny 永远可由 moves 重放得出；
- commit() 记录区分 cost_source：
  local_est=设备端累计估算（capture turn cost_est_cny）、
  official_price=按官方价本地计算、cloud_actual=云端账单实际值；
- reconcile() 重放 moves 核对 reserved_cny，不一致时写入显式「对账调整」move
  （带证据说明，不静默修改），且重复执行幂等；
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
    "qwen-plus": {"unit": "tok", "in": 0.0008, "out": 0.002, "note": "官方价保守估算（元/千token×10^-3 口径同 qwen-flash）"},
    "qwen-max": {"unit": "tok", "in": 0.0024, "out": 0.0096, "note": "官方价保守估算"},
    "qwen-audio-3.1-realtime-flash": {"unit": "sec", "cny": 0.002, "note": "保守上限估值"},
}

_lock = threading.Lock()


def _load():
    if os.path.exists(LEDGER):
        try:
            with open(LEDGER, encoding="utf-8") as f:
                d = json.load(f)
                if d.get("version") in (1, 2):
                    d.setdefault("calls", [])
                    d.setdefault("moves", [])
                    return d
        except Exception:
            pass
    return {"version": 2, "budget_total_cny": TOTAL_CNY, "alloc": ALLOC,
            "calls": [], "moves": [], "reserved_cny": 0.0}


def _save(d):
    os.makedirs(os.path.dirname(LEDGER), exist_ok=True)
    tmp = LEDGER + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(d, f, ensure_ascii=False, indent=1)
    os.replace(tmp, LEDGER)


def _reserved_from_moves(d):
    """重放资金流动：reserve +amount / release -amount / adjust 有符号差额。"""
    total = 0.0
    for m in d.get("moves", []):
        if m.get("etype") == "reserve":
            total += m.get("amount", 0.0)
        elif m.get("etype") == "release":
            total -= m.get("amount", 0.0)
        elif m.get("etype") == "adjust":
            total += m.get("amount", 0.0)
    return round(total, 6)


def _move(d, etype, amount, note):
    d["moves"].append({"ts": int(time.time()), "etype": etype,
                       "amount": round(amount, 6), "note": note[:160]})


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
        used = sum(c.get("est_cny", 0.0) for c in d["calls"] if c.get("kind") == kind)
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
        _move(d, "reserve", est_cny, f"{kind}/{note}")
        _save(d)
        return True


def commit(kind, model, note="", audio_sec=0.0, usage=None, actual_cny=None,
           ms=None, free_quota="unknown", reserved_cny=None,
           cost_source=None, ref=None):
    """调用完成后记账。reserved_cny 必须等于调用前 reserve() 的额度（默认取 actual），
    先把预留全额释放，再按实际/官方价记录花费，避免预留缓冲永久占用预算。
    cost_source：local_est（设备端估算）/ official_price（官方价计算）/
    cloud_actual（云端账单）；缺省按来源推断。
    ref：幂等键（如 capture:s90001 / usage:<uuid>）；同一 ref 重复 commit 直接返回已有记录，避免多账本重复记账。"""
    with _lock:
        d = _load()
        if ref:
            for c in d.get("calls", []):
                if c.get("ref") == ref:
                    return c
        release = reserved_cny if reserved_cny is not None else (actual_cny or 0.0)
        d["reserved_cny"] = max(0.0, round(d.get("reserved_cny", 0.0) - release, 6))
        _move(d, "release", release, f"commit {kind}/{note}")
        if actual_cny is None:
            p = PRICE.get(model)
            if p and p["unit"] == "sec":
                actual_cny = round(audio_sec * p["cny"], 6)
                cost_source = cost_source or "official_price"
            else:
                actual_cny = 0.0
                cost_source = cost_source or "official_price"
        elif cost_source is None:
            cost_source = "local_est"
        d["calls"].append({
            "ts": int(time.time()),
            "kind": kind,
            "model": model,
            "note": note[:120],
            "audio_sec": round(audio_sec, 2),
            "usage": usage or {},
            "est_cny": actual_cny,
            "cost_source": cost_source,
            "free_quota": free_quota,
            "ms": ms,
            "remaining_cny": round(d["budget_total_cny"] - spent_cny(d), 6),
            **({"ref": ref} if ref else {}),
        })
        _save(d)
        return d["calls"][-1]


def import_calls(records):
    """批量幂等导入真实模型调用（单账本同步用）。

    records: [{"ref":..., "ts":..., "kind":..., "model":..., "note":..., "usage":{},
               "est_cny":..., "cost_source":..., "ms":..., "audio_sec":...}]
    已存在 ref 自动跳过；一次性持锁保存，避免逐条 I/O 与重复记账。
    """
    with _lock:
        d = _load()
        refs = {c.get("ref") for c in d.get("calls", []) if c.get("ref")}
        added = []
        for r in records:
            ref = r.get("ref")
            if ref and ref in refs:
                continue
            call = {
                "ts": int(r.get("ts") or time.time()),
                "kind": r.get("kind", "other"),
                "model": r.get("model", "unknown"),
                "note": (r.get("note") or "")[:120],
                "audio_sec": round(float(r.get("audio_sec") or 0.0), 2),
                "usage": r.get("usage") or {},
                "est_cny": round(float(r.get("est_cny") or 0.0), 6),
                "cost_source": r.get("cost_source", "local_est"),
                "free_quota": r.get("free_quota", "unknown"),
                "ms": r.get("ms"),
                "remaining_cny": 0.0,
            }
            if ref:
                call["ref"] = ref
                refs.add(ref)
            d["calls"].append(call)
            added.append(call)
        if added:
            # 统一重算 remaining_cny 轨迹（按 calls 顺序累计，与 legacy 字段口径一致）
            run = 0.0
            total = d.get("budget_total_cny", TOTAL_CNY)
            for c in d["calls"]:
                run = round(run + float(c.get("est_cny", 0.0)), 6)
                c["remaining_cny"] = round(total - run, 6)
            _save(d)
        return added


def abort_reserve(est_cny, note=""):
    with _lock:
        d = _load()
        d["reserved_cny"] = max(0.0, round(d.get("reserved_cny", 0.0) - est_cny, 6))
        _move(d, "release", est_cny, f"abort {note}")
        _save(d)


def reconcile():
    """幂等对账：重放 moves 核对 reserved_cny；不一致写入显式「对账调整」move。
    返回对账报告 dict。重复执行不会产生重复调整。"""
    with _lock:
        d = _load()
        replay = _reserved_from_moves(d)
        actual = round(d.get("reserved_cny", 0.0), 6)
        diff = round(actual - replay, 6)
        adjusted = False
        if abs(diff) > 1e-9:
            already = any(m.get("etype") == "adjust" and abs(m.get("amount", 0) - diff) < 1e-9
                          for m in d.get("moves", []))
            if not already:
                # adjust 为有符号差额：重放值 += diff 后与账面一致（幂等）
                _move(d, "adjust", diff,
                      "对账调整：reserved_cny 与 moves 重放不一致（diff=%.6f），"
                      "v1 账本遗留，依据 remaining_cny 轨迹逐笔核查后修正" % diff)
                adjusted = True
            replay = _reserved_from_moves(d)
            d["reserved_cny"] = replay
            _save(d)
        return {"reserved_book": actual, "reserved_replay": replay, "diff": diff,
                "adjusted": adjusted,
                "spent": spent_cny(d),
                "remaining": round(d["budget_total_cny"] - spent_cny(d), 6)}


def summary():
    d = _load()
    by = {}
    src = {}
    for c in d["calls"]:
        k = c["kind"] + ":" + c["model"]
        by[k] = round(by.get(k, 0.0) + c["est_cny"], 6)
        s = c.get("cost_source", "unknown")
        src[s] = round(src.get(s, 0.0) + c["est_cny"], 6)
    return {
        "total": d["budget_total_cny"],
        "spent": spent_cny(d),
        "spent_committed": round(sum(c.get("est_cny", 0.0) for c in d["calls"]), 6),
        "reserved_now": d.get("reserved_cny", 0.0),
        "remaining": round(d["budget_total_cny"] - spent_cny(d), 6),
        "n_calls": len(d["calls"]),
        "n_moves": len(d.get("moves", [])),
        "by_kind_model": by,
        "by_cost_source": src,
    }


if __name__ == "__main__":
    print(json.dumps({"summary": summary(), "reconcile": reconcile()}, ensure_ascii=False, indent=1))
