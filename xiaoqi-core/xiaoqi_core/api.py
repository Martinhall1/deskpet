from __future__ import annotations

import json
import logging
import pathlib
from typing import Any

from fastapi import APIRouter, Body, Query, Request
from fastapi.responses import JSONResponse

from . import __version__
from .db import new_id
from .errors import ApiError
from .security import constant_time_equals

log = logging.getLogger("xiaoqi.api")

router = APIRouter(prefix="/api/v1")


def _c(request: Request):
    return request.app.state.container


def _device(request: Request) -> dict:
    c = _c(request)
    auth = (request.headers.get("authorization") or "").strip()
    token = auth[7:].strip() if auth.lower().startswith("bearer ") else ""
    device_id = (request.headers.get("x-device-id") or "").strip()
    return c.devices.authenticate(device_id, token)


def _admin(request: Request) -> None:
    c = _c(request)
    token = (request.headers.get("x-admin-token") or "").strip()
    if not token:
        auth = (request.headers.get("authorization") or "").strip()
        if auth.lower().startswith("bearer "):
            token = auth[7:].strip()
    if not constant_time_equals(token, c.settings.admin_token):
        raise ApiError("admin_unauthorized", "管理认证失败", 401)


def _admin_device_for(c, household_id: str, source_device_id: str | None = None, owner_id: str = "local-user") -> dict:
    if source_device_id:
        d = c.devices.get_device(source_device_id)
        if d is not None:
            return d
    rows = c.db.query("SELECT * FROM devices WHERE household_id=? AND deleted_at IS NULL ORDER BY created_at LIMIT 1", (household_id,))
    if rows:
        from .db import row_to_dict
        return row_to_dict(rows[0])  # type: ignore[return-value]
    return {"id": "admin", "household_id": household_id, "user_id": owner_id, "name": "admin"}


# ---------------- 设备配对与注册 ----------------

@router.post("/devices/pair")
async def pair_device(request: Request, body: dict = Body(...)):
    return _c(request).devices.pair(body)


@router.get("/devices/me")
async def device_me(request: Request):
    device = _device(request)
    return {"ok": True, "device": _c(request).devices.public(device), "server_time": _c(request).clock.now_ms()}


@router.patch("/devices/me")
async def device_update_me(request: Request, body: dict = Body(...)):
    device = _device(request)
    c = _c(request)
    updated = c.devices.update_self(device["id"], body)
    return {"ok": True, "device": updated}


@router.post("/devices/me/heartbeat")
async def device_heartbeat(request: Request, body: dict = Body(default={})):
    device = _device(request)
    res = _c(request).devices.heartbeat(device["id"], body or {})
    res["online"] = _c(request).hub.is_online(device["id"])
    return res


@router.get("/devices")
async def list_devices(request: Request):
    device = _device(request)
    return {"ok": True, "devices": _c(request).devices.list_devices(device["household_id"])}


# ---------------- 工具 ----------------

@router.get("/tools")
async def tools_manifest(request: Request):
    _device(request)
    return {"ok": True, "version": "1", "tools": _c(request).tools.manifest()}


@router.post("/tools/execute")
async def tools_execute(request: Request, body: dict = Body(...)):
    device = _device(request)
    c = _c(request)
    name = str(body.get("name") or "").strip()
    args = body.get("arguments")
    if args is None:
        args = {}
    if not isinstance(args, dict):
        raise ApiError("invalid_arguments", "arguments 必须是 JSON 对象", 422)
    res = await c.tools.execute(name, args, device)
    return res


# ---------------- 任务 / 提醒 ----------------

@router.get("/tasks")
async def device_tasks(
    request: Request,
    status: str | None = Query(default="active"),
    date: str | None = Query(default=None),
    task_type: str | None = Query(default=None),
    limit: int = Query(default=50, ge=1, le=200),
):
    device = _device(request)
    c = _c(request)
    tasks = c.tasks.list_tasks(device, status=status, date_expr=date, task_type=task_type, limit=limit)
    return {"ok": True, "tasks": tasks, "count": len(tasks)}


@router.post("/tasks")
async def device_create_task(request: Request, body: dict = Body(...)):
    device = _device(request)
    c = _c(request)
    task = await c.tasks.create_task(device, body)
    task["ok"] = True
    return task


@router.patch("/tasks/{task_id}")
async def device_update_task(request: Request, task_id: str, body: dict = Body(...)):
    device = _device(request)
    c = _c(request)
    task = await c.tasks.update_task(device, task_id, body)
    task["ok"] = True
    return task


@router.post("/tasks/{task_id}/cancel")
async def device_cancel_task(request: Request, task_id: str):
    device = _device(request)
    c = _c(request)
    return await c.tasks.cancel_task(device, task_id)


@router.delete("/tasks/{task_id}")
async def device_delete_task(request: Request, task_id: str):
    device = _device(request)
    c = _c(request)
    return await c.tasks.cancel_task(device, task_id)


@router.post("/tasks/cancel-all")
async def device_cancel_all(request: Request, body: dict = Body(default={})):
    device = _device(request)
    c = _c(request)
    return await c.tasks.cancel_all(device, confirm=bool((body or {}).get("confirm")))


@router.post("/triggers/{trigger_id}/ack")
async def device_ack_trigger(request: Request, trigger_id: str, body: dict = Body(default={})):
    device = _device(request)
    c = _c(request)
    status = str((body or {}).get("status") or "acknowledged")
    if status == "snoozed":
        return await c.tasks.snooze_trigger(trigger_id, device, minutes=int((body or {}).get("minutes") or 5))
    return await c.tasks.ack_trigger(trigger_id, device, status=status)


@router.post("/triggers/{trigger_id}/snooze")
async def device_snooze_trigger(request: Request, trigger_id: str, body: dict = Body(default={})):
    device = _device(request)
    c = _c(request)
    return await c.tasks.snooze_trigger(trigger_id, device, minutes=int((body or {}).get("minutes") or 5))


@router.get("/sync/state")
async def device_sync_state(request: Request):
    device = _device(request)
    c = _c(request)
    return c.tasks.sync_snapshot(device, c.clock.now_ms())


# ---------------- 记忆 / 用量 ----------------

@router.post("/memories/sync")
async def memories_sync(request: Request, body: dict = Body(...)):
    device = _device(request)
    c = _c(request)
    memories = body.get("memories") or []
    profile = body.get("profile") if isinstance(body.get("profile"), dict) else None
    return c.memory.sync_records(device["user_id"], device["household_id"], memories, profile)


@router.get("/memories/search")
async def memories_search(request: Request, q: str = Query(default=""), limit: int = Query(default=12, ge=1, le=100)):
    device = _device(request)
    c = _c(request)
    hits = c.memory.search(device["user_id"], q, limit=limit) if q.strip() else c.memory.list_recent(device["user_id"], limit=limit)
    return {"ok": True, "hits": hits, "count": len(hits)}


@router.post("/usage")
async def report_usage(request: Request, body: dict = Body(...)):
    device = _device(request)
    c = _c(request)
    model = str(body.get("model") or "").strip()
    if model.lower().startswith("mock") or not model:
        return {"ok": True, "ignored": True, "reason": "mock_or_empty"}
    try:
        tin = int(body.get("input_tokens") or 0)
        tout = int(body.get("output_tokens") or 0)
        ttotal = int(body.get("total_tokens") or (tin + tout))
        cost = float(body.get("cost_est_cny") or 0)
    except Exception:
        raise ApiError("invalid_usage", "用量字段格式错误", 422)
    now = c.clock.now_ms()
    with c.db.tx() as conn:
        conn.execute(
            """INSERT INTO usage_records(id,source,device_id,model,input_tokens,output_tokens,total_tokens,
               estimated_cost_cny,search_count,cost_status,created_at,meta_json)
               VALUES(?, 'realtime', ?, ?, ?, ?, ?, ?, 0, ?, ?, ?)""",
            (
                new_id(), device["id"], model, tin, tout, ttotal, cost,
                str(body.get("cost_status") or "UNKNOWN"), now,
                json.dumps({k: body.get(k) for k in ("session_id", "turns", "in_audio", "in_text", "out_audio", "out_text") if k in body}, ensure_ascii=False),
            ),
        )
    return {"ok": True}


# ---------------- 管理接口 ----------------

@router.post("/admin/login")
async def admin_login(request: Request, body: dict = Body(...)):
    c = _c(request)
    token = str(body.get("token") or "")
    if not constant_time_equals(token, c.settings.admin_token):
        raise ApiError("admin_unauthorized", "管理令牌不正确", 401)
    return {"ok": True}


@router.get("/admin/pairing-codes")
async def admin_pairing_codes(request: Request):
    _admin(request)
    c = _c(request)
    rows = c.db.query("SELECT * FROM pairing_codes ORDER BY created_at DESC LIMIT 20")
    return {"ok": True, "codes": [{k: r[k] for k in r.keys()} for r in rows]}


@router.post("/admin/pairing-codes")
async def admin_create_pairing_code(request: Request, body: dict = Body(default={})):
    _admin(request)
    c = _c(request)
    ttl = int((body or {}).get("ttl_sec") or 600)
    note = str((body or {}).get("note") or "")
    res = c.devices.create_pairing_code(ttl_sec=ttl, note=note)
    return {"ok": True, **res}


@router.get("/admin/devices")
async def admin_devices(request: Request):
    _admin(request)
    c = _c(request)
    return {"ok": True, "devices": c.devices.list_devices("local-household")}


@router.get("/admin/tasks")
async def admin_tasks(request: Request, status: str | None = Query(default=None), limit: int = Query(default=100, ge=1, le=500)):
    _admin(request)
    c = _c(request)
    sql = "SELECT * FROM tasks WHERE deleted_at IS NULL"
    params: list[Any] = []
    if status and status != "all":
        sql += " AND status=?"
        params.append(status)
    sql += " ORDER BY updated_at DESC LIMIT ?"
    params.append(limit)
    rows = c.db.query(sql, params)
    from .db import row_to_dict
    tasks = [c.tasks._task_public(row_to_dict(r)) for r in rows]  # type: ignore[arg-type]
    return {"ok": True, "tasks": tasks, "count": len(tasks)}


@router.post("/admin/tasks")
async def admin_create_task(request: Request, body: dict = Body(...)):
    _admin(request)
    c = _c(request)
    body = dict(body or {})
    household_id = str(body.get("household_id") or "local-household")
    device = _admin_device_for(c, household_id, body.get("source_device_id"))
    task = await c.tasks.create_task(device, body, actor="admin")
    task["ok"] = True
    return task


@router.patch("/admin/tasks/{task_id}")
async def admin_update_task(request: Request, task_id: str, body: dict = Body(...)):
    _admin(request)
    c = _c(request)
    row = c.tasks.get_task_row(task_id)
    if row is None:
        raise ApiError("task_not_found", "任务不存在", 404)
    device = _admin_device_for(c, row["household_id"], row.get("source_device_id"), row["owner_id"])
    task = await c.tasks.update_task(device, task_id, body, actor="admin")
    task["ok"] = True
    return task


@router.delete("/admin/tasks/{task_id}")
async def admin_cancel_task(request: Request, task_id: str):
    _admin(request)
    c = _c(request)
    row = c.tasks.get_task_row(task_id)
    if row is None:
        raise ApiError("task_not_found", "任务不存在", 404)
    device = _admin_device_for(c, row["household_id"], row.get("source_device_id"), row["owner_id"])
    return await c.tasks.cancel_task(device, task_id, actor="admin")


@router.get("/admin/triggers")
async def admin_triggers(request: Request, limit: int = Query(default=100, ge=1, le=500)):
    _admin(request)
    c = _c(request)
    rows = c.db.query("SELECT * FROM trigger_instances ORDER BY COALESCE(fired_at, scheduled_for) DESC LIMIT ?", (limit,))
    return {"ok": True, "triggers": [{k: r[k] for k in r.keys()} for r in rows]}


@router.get("/admin/deliveries")
async def admin_deliveries(request: Request, limit: int = Query(default=200, ge=1, le=1000)):
    _admin(request)
    c = _c(request)
    rows = c.db.query(
        """SELECT d.*, t.scheduled_for, t.fired_at, k.title, k.task_type
           FROM notification_deliveries d
           LEFT JOIN trigger_instances t ON t.id=d.trigger_id
           LEFT JOIN tasks k ON k.id=d.task_id
           ORDER BY d.updated_at DESC LIMIT ?""",
        (limit,),
    )
    return {"ok": True, "deliveries": [{k: r[k] for k in r.keys()} for r in rows]}


@router.get("/admin/preplans")
async def admin_preplans(request: Request, limit: int = Query(default=200, ge=1, le=1000)):
    _admin(request)
    c = _c(request)
    rows = c.db.query("SELECT * FROM preplans ORDER BY updated_at DESC LIMIT ?", (limit,))
    return {"ok": True, "preplans": [{k: r[k] for k in r.keys()} for r in rows]}


@router.get("/admin/tool-calls")
async def admin_tool_calls(request: Request, limit: int = Query(default=200, ge=1, le=1000)):
    _admin(request)
    c = _c(request)
    rows = c.db.query("SELECT * FROM tool_calls ORDER BY request_at DESC LIMIT ?", (limit,))
    return {"ok": True, "tool_calls": [{k: r[k] for k in r.keys()} for r in rows]}


@router.get("/admin/usage")
async def admin_usage(request: Request):
    _admin(request)
    c = _c(request)
    return {"ok": True, "usage": _usage_summary(c)}


@router.get("/admin/metrics")
async def admin_metrics(request: Request):
    _admin(request)
    c = _c(request)
    return {"ok": True, "metrics": _metrics(c)}


@router.post("/admin/broadcast")
async def admin_broadcast(request: Request, body: dict = Body(...)):
    _admin(request)
    c = _c(request)
    message = str((body or {}).get("message") or "").strip()
    if not message:
        raise ApiError("missing_message", "广播内容不能为空", 422)
    targets = (body or {}).get("target_devices")
    res = await c.tasks.test_broadcast(message[:200], target_device_ids=targets if isinstance(targets, list) else None)
    c.tasks.audit("admin", "broadcast.test", "", {"message": message[:200], "sent": res.get("sent")})
    return res


@router.post("/admin/cache/clear")
async def admin_cache_clear(request: Request):
    _admin(request)
    c = _c(request)
    with c.db.tx() as conn:
        conn.execute("DELETE FROM cache_entries")
    return {"ok": True}


@router.get("/admin/overview")
async def admin_overview(request: Request):
    _admin(request)
    c = _c(request)
    now = c.clock.now_ms()
    counts = {
        "devices": c.db.query_one("SELECT COUNT(*) AS n FROM devices WHERE deleted_at IS NULL")["n"],
        "devices_online": len(c.hub.online_device_ids()),
        "tasks_active": c.db.query_one("SELECT COUNT(*) AS n FROM tasks WHERE status='active' AND deleted_at IS NULL")["n"],
        "tasks_total": c.db.query_one("SELECT COUNT(*) AS n FROM tasks WHERE deleted_at IS NULL")["n"],
        "triggers": c.db.query_one("SELECT COUNT(*) AS n FROM trigger_instances")["n"],
        "deliveries": c.db.query_one("SELECT COUNT(*) AS n FROM notification_deliveries")["n"],
        "tool_calls": c.db.query_one("SELECT COUNT(*) AS n FROM tool_calls")["n"],
        "memories": c.db.query_one("SELECT COUNT(*) AS n FROM memories WHERE status='ACTIVE' AND deleted_at IS NULL")["n"],
    }
    from .db import row_to_dict
    recent_tasks_rows = c.db.query("SELECT * FROM tasks WHERE deleted_at IS NULL ORDER BY updated_at DESC LIMIT 30")
    recent_triggers = c.db.query("SELECT * FROM trigger_instances ORDER BY COALESCE(fired_at, scheduled_for) DESC LIMIT 30")
    recent_deliveries = c.db.query(
        """SELECT d.*, t.scheduled_for, k.title, k.task_type FROM notification_deliveries d
           LEFT JOIN trigger_instances t ON t.id=d.trigger_id LEFT JOIN tasks k ON k.id=d.task_id
           ORDER BY d.updated_at DESC LIMIT 60"""
    )
    recent_tools = c.db.query("SELECT * FROM tool_calls ORDER BY request_at DESC LIMIT 60")
    recent_preplans = c.db.query("SELECT * FROM preplans ORDER BY updated_at DESC LIMIT 60")
    provider_name = type(c.provider).__name__
    return {
        "ok": True,
        "server": {
            "version": __version__,
            "time": now,
            "timezone": c.settings.timezone,
            "provider": provider_name,
            "provider_mode": c.settings.provider_mode,
            "qwen_configured": bool(c.settings.qwen_api_key),
            "qwen_search_model": c.settings.qwen_search_model,
            "scheduler": c.scheduler.status(),
        },
        "counts": counts,
        "devices": c.devices.list_devices("local-household"),
        "tasks": [c.tasks._task_public(row_to_dict(r)) for r in recent_tasks_rows],  # type: ignore[arg-type]
        "triggers": [{k: r[k] for k in r.keys()} for r in recent_triggers],
        "deliveries": [{k: r[k] for k in r.keys()} for r in recent_deliveries],
        "preplans": [{k: r[k] for k in r.keys()} for r in recent_preplans],
        "tool_calls": [{k: r[k] for k in r.keys()} for r in recent_tools],
        "usage": _usage_summary(c),
        "metrics": _metrics(c),
    }


# ---------------- 统计辅助 ----------------

def _pct(values: list[float]) -> dict:
    if not values:
        return {"n": 0, "avg": None, "p50": None, "p95": None, "max": None}
    s = sorted(values)
    n = len(s)

    def q(p: float):
        return s[min(n - 1, int((n - 1) * p))]

    return {"n": n, "avg": round(sum(s) / n, 2), "p50": q(0.5), "p95": q(0.95), "max": s[-1]}


def _usage_summary(c) -> dict:
    rows = c.db.query(
        """SELECT source, model, cost_status, COUNT(*) AS calls, SUM(input_tokens) AS input_tokens,
                  SUM(output_tokens) AS output_tokens, SUM(total_tokens) AS total_tokens,
                  SUM(estimated_cost_cny) AS estimated_cost_cny, SUM(search_count) AS search_count
           FROM usage_records GROUP BY source, model, cost_status ORDER BY calls DESC"""
    )
    items = []
    total_tokens = 0
    total_cost = 0.0
    total_calls = 0
    for r in rows:
        item = {k: r[k] for k in r.keys()}
        item["estimated_cost_cny"] = round(float(item.get("estimated_cost_cny") or 0), 6)
        items.append(item)
        total_tokens += int(item.get("total_tokens") or 0)
        total_cost += float(item.get("estimated_cost_cny") or 0)
        total_calls += int(item.get("calls") or 0)
    return {
        "items": items,
        "totals": {"calls": total_calls, "total_tokens": total_tokens, "estimated_cost_cny": round(total_cost, 6)},
        "note": "Mock 调用不计入真实用量；费用为估算值，未核实单价时标记 UNKNOWN",
    }


def _metrics(c) -> dict:
    tool_rows = c.db.query("SELECT tool_name, duration_ms, cached, ok FROM tool_calls ORDER BY request_at DESC LIMIT 5000")
    tool_all = [r["duration_ms"] for r in tool_rows]
    create_task = [r["duration_ms"] for r in tool_rows if r["tool_name"] == "create_task"]
    weather_cached = [r["duration_ms"] for r in tool_rows if r["tool_name"] == "get_weather" and r["cached"]]
    weather_uncached = [r["duration_ms"] for r in tool_rows if r["tool_name"] == "get_weather" and not r["cached"]]
    search_uncached = [r["duration_ms"] for r in tool_rows if r["tool_name"] == "search_information" and not r["cached"]]
    by_tool: dict[str, list[int]] = {}
    for r in tool_rows:
        by_tool.setdefault(r["tool_name"], []).append(r["duration_ms"])
    schedule_rows = c.db.query(
        "SELECT fired_at - scheduled_for AS lag FROM trigger_instances WHERE fired_at IS NOT NULL AND status IN ('dispatched','acknowledged','stopped','snoozed','played')"
    )
    delivery_rows = c.db.query(
        """SELECT d.sent_at - t.scheduled_for AS lag FROM notification_deliveries d
           JOIN trigger_instances t ON t.id=d.trigger_id WHERE d.sent_at IS NOT NULL"""
    )
    ack_rows = c.db.query(
        """SELECT d.acked_at - t.scheduled_for AS lag FROM notification_deliveries d
           JOIN trigger_instances t ON t.id=d.trigger_id WHERE d.acked_at IS NOT NULL"""
    )
    return {
        "tool_latency_ms": _pct(tool_all),
        "tool_latency_by_tool_ms": {k: _pct(v) for k, v in sorted(by_tool.items())},
        "create_task_ms": _pct(create_task),
        "weather_cached_ms": _pct(weather_cached),
        "weather_uncached_ms": _pct(weather_uncached),
        "search_uncached_ms": _pct(search_uncached),
        "schedule_lag_ms": _pct([r["lag"] for r in schedule_rows if r["lag"] is not None]),
        "delivery_latency_ms": _pct([r["lag"] for r in delivery_rows if r["lag"] is not None]),
        "ack_latency_ms": _pct([r["lag"] for r in ack_rows if r["lag"] is not None]),
    }
