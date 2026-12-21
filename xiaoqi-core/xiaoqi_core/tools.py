from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import re
import time
from typing import Any

from .clock import Clock
from .config import Settings
from .db import Database, new_id
from .devices import DeviceService
from .errors import ApiError
from .memory import SqliteMemoryProvider
from .notifications import NotificationHub
from .providers import MockSearchProvider, QwenSearchProvider, SearchProvider, SearchResult
from .tasks import TaskService
from .timeutil import (
    date_to_local_ms,
    dt_to_ms,
    iso_local,
    iso_utc,
    ms_to_dt,
    parse_datetime_ms,
    resolve_date,
    weekday_cn,
    WEEKDAY_CN,
)

log = logging.getLogger("xiaoqi.tools")


def _fn(name: str, description: str, properties: dict | None = None, required: list[str] | None = None) -> dict:
    params: dict[str, Any] = {"type": "object", "properties": properties or {}}
    if required:
        params["required"] = required
    return {"type": "function", "function": {"name": name, "description": description, "parameters": params}}


TOOL_DEFINITIONS: list[dict] = [
    _fn(
        "get_datetime",
        "获取当前日期、时间、星期和时区。涉及今天/明天/现在几点时必须先调用，不要自己猜时间。",
        {"timezone": {"type": "string", "description": "IANA 时区，默认 Asia/Shanghai"}},
    ),
    _fn(
        "calculate_date",
        "确定性地计算日期：解析明天/后天/下周一/月末/YYYY-MM-DD，或做日期加减、日期差、倒计时。",
        {
            "operation": {"type": "string", "enum": ["resolve", "add", "diff", "countdown"], "description": "resolve 解析；add 加天数；diff 两天相差；countdown 距今天数"},
            "expression": {"type": "string", "description": "today/tomorrow/day_after_tomorrow/next_monday/month_end 或 YYYY-MM-DD"},
            "date": {"type": "string", "description": "基准日期，默认今天"},
            "days": {"type": "integer", "description": "add 操作的天数"},
            "target_date": {"type": "string", "description": "diff/countdown 的目标日期"},
        },
        ["operation"],
    ),
    _fn(
        "create_task",
        "创建闹钟/倒计时/提醒/周期任务（服务器持久化并调度）。时间用 ISO8601 或 in_seconds/in_minutes；重复规则 daily/weekdays/weekly:mon,wed/monthly:15。",
        {
            "title": {"type": "string", "description": "任务标题，如 起床、开会"},
            "content": {"type": "string", "description": "提醒内容（可选）"},
            "task_type": {"type": "string", "enum": ["ALARM", "TIMER", "REMINDER", "RECURRING"], "description": "默认按是否周期判断"},
            "trigger_time": {"type": "string", "description": "ISO8601 触发时间，如 2026-12-22T07:00:00+08:00"},
            "in_seconds": {"type": "integer", "description": "多少秒后触发（倒计时）"},
            "in_minutes": {"type": "number", "description": "多少分钟后触发"},
            "repeat_rule": {"type": "string", "description": "daily / weekdays(周一到周五) / weekends / weekly:mon,wed / monthly:15"},
            "delivery_policy": {"type": "string", "enum": ["current_device", "all_devices", "specific_device", "device_group", "primary_phone"], "description": "默认 current_device"},
            "target_devices": {"type": "array", "items": {"type": "string"}, "description": "指定设备 ID 列表"},
            "device_group": {"type": "string", "description": "设备组/房间名"},
            "idempotency_key": {"type": "string", "description": "幂等键（可选）"},
        },
        ["title"],
    ),
    _fn(
        "update_task",
        "修改已有任务的时间、标题、重复规则或提醒设备。改时间用 trigger_time 或 in_minutes。",
        {
            "task_id": {"type": "string"},
            "title": {"type": "string"},
            "content": {"type": "string"},
            "trigger_time": {"type": "string"},
            "in_minutes": {"type": "number"},
            "repeat_rule": {"type": "string"},
            "delivery_policy": {"type": "string"},
            "target_devices": {"type": "array", "items": {"type": "string"}},
            "device_group": {"type": "string"},
        },
        ["task_id"],
    ),
    _fn(
        "cancel_task",
        "取消指定任务；取消全部任务必须 task_id='all' 且 confirm=true，并先征得用户明确确认。",
        {
            "task_id": {"type": "string", "description": "任务 ID；取消全部用 all"},
            "confirm": {"type": "boolean", "description": "批量取消时用户已明确确认"},
        },
        [],
    ),
    _fn(
        "list_tasks",
        "列出任务/提醒。可用 date=today/tomorrow/YYYY-MM-DD 查某天安排；status 默认 active。",
        {
            "date": {"type": "string"},
            "status": {"type": "string", "enum": ["active", "all", "completed", "cancelled"]},
            "task_type": {"type": "string"},
            "limit": {"type": "integer"},
        },
    ),
    _fn(
        "snooze_task",
        "稍后提醒/贪睡（默认 5 分钟）。不指定 trigger_id/task_id 时作用于当前正在响的提醒。",
        {
            "minutes": {"type": "integer", "description": "延后分钟数，默认 5"},
            "trigger_id": {"type": "string"},
            "task_id": {"type": "string"},
        },
    ),
    _fn(
        "stop_alarm",
        "停止当前正在响的闹钟/提醒（用户说停止响铃、我知道了、关掉闹钟时调用）。",
        {"trigger_id": {"type": "string"}, "task_id": {"type": "string"}},
    ),
    _fn(
        "get_weather",
        "联网查询天气（当前/今天/明天/后天/未来几天/分时、降雨、带伞、穿衣、温度）。默认使用用户配置城市。",
        {
            "city": {"type": "string", "description": "城市或区县，如 上海、北京朝阳区；未指定用默认城市"},
            "when": {"type": "string", "enum": ["now", "today", "tomorrow", "day_after_tomorrow", "next_3_days", "hourly"]},
            "need": {"type": "string", "enum": ["general", "rain", "umbrella", "clothing", "temperature"]},
            "refresh": {"type": "boolean", "description": "忽略缓存强制刷新"},
        },
    ),
    _fn(
        "search_information",
        "联网查询公开信息（新闻、汇率、油价、金价、股票、节假日、限行、产品资料、政策等）。不要把个人隐私放进 query。",
        {
            "query": {"type": "string", "description": "公开信息检索问题"},
            "freshness": {"type": "string", "enum": ["day", "week", "month", "year", "any"]},
            "refresh": {"type": "boolean", "description": "忽略缓存强制刷新"},
        },
        ["query"],
    ),
    _fn(
        "search_memory",
        "检索用户授权范围内的个人记忆（用户以前说过的事、喜好、项目、安排等）。个人问题必须用它，不要用 search_information。query 为空时列出最近记忆。",
        {"query": {"type": "string"}, "limit": {"type": "integer"}},
    ),
    _fn(
        "save_memory",
        "保存用户明确要求记住的个人信息。不要保存密码、验证码、证件、密钥等敏感信息。",
        {"content": {"type": "string"}, "type": {"type": "string", "description": "BASIC_INFO/PREFERENCE/PROJECT/EXPLICIT_MEMORY 等"}},
        ["content"],
    ),
]

TOOL_NAMES = {t["function"]["name"] for t in TOOL_DEFINITIONS}


class CacheStore:
    def __init__(self, db: Database, clock: Clock):
        self.db = db
        self.clock = clock

    def get(self, key: str) -> dict | None:
        row = self.db.query_one("SELECT * FROM cache_entries WHERE key=?", (key,))
        if row is None:
            return None
        try:
            value = json.loads(row["value_json"])
        except Exception:
            return None
        return {
            "value": value,
            "created_at": row["created_at"],
            "expires_at": row["expires_at"],
            "source": row["source"],
            "data_time": row["data_time"],
        }

    def put(self, key: str, value: dict, ttl_ms: int, source: str = "", data_time: str = "") -> None:
        now = self.clock.now_ms()
        with self.db.tx() as c:
            c.execute(
                """INSERT INTO cache_entries(key,value_json,created_at,expires_at,source,data_time) VALUES(?,?,?,?,?,?)
                   ON CONFLICT(key) DO UPDATE SET value_json=excluded.value_json, created_at=excluded.created_at,
                   expires_at=excluded.expires_at, source=excluded.source, data_time=excluded.data_time""",
                (key, json.dumps(value, ensure_ascii=False), now, now + ttl_ms, source, data_time),
            )


class ToolExecutor:
    def __init__(
        self,
        db: Database,
        clock: Clock,
        settings: Settings,
        devices: DeviceService,
        tasks: TaskService,
        memory: SqliteMemoryProvider,
        provider: SearchProvider,
        hub: NotificationHub,
    ):
        self.db = db
        self.clock = clock
        self.settings = settings
        self.devices = devices
        self.tasks = tasks
        self.memory = memory
        self.provider = provider
        self.hub = hub
        self.cache = CacheStore(db, clock)
        self._locks: dict[str, asyncio.Lock] = {}

    def manifest(self) -> list[dict]:
        return TOOL_DEFINITIONS

    async def execute(self, name: str, arguments: dict | None, device: dict) -> dict:
        """执行工具并记录耗时；任何参数错误都转为结构化错误返回给模型。"""
        started = self.clock.now_ms()
        started_perf = time.perf_counter()
        args = arguments if isinstance(arguments, dict) else {}
        tool_name = str(name or "").strip()
        error_code = ""
        error_message = ""
        result: dict[str, Any] = {}
        cached_flag = 0
        try:
            if tool_name not in TOOL_NAMES:
                raise ApiError("unknown_tool", f"未知工具：{tool_name}", 404)
            handler = getattr(self, f"_tool_{tool_name}")
            result = await handler(device, args)
            if not isinstance(result, dict):
                result = {"ok": True, "result": result}
            if result.get("ok") is False:
                error_code = str(result.get("error") or "tool_failed")
                error_message = str(result.get("message") or error_code)
            if result.get("cached"):
                cached_flag = 1
        except ApiError as exc:
            error_code = exc.code
            error_message = exc.message
            result = {"ok": False, "error": exc.code, "message": exc.message}
        except Exception as exc:
            log.exception("tool_internal_error tool=%s", tool_name)
            error_code = "tool_internal_error"
            error_message = "工具执行异常"
            result = {"ok": False, "error": error_code, "message": error_message}
        completed = self.clock.now_ms()
        duration_ms = int((time.perf_counter() - started_perf) * 1000)
        if duration_ms <= 0 and completed >= started:
            duration_ms = completed - started
        ok = error_code == ""
        try:
            with self.db.tx() as c:
                c.execute(
                    """INSERT INTO tool_calls(id,device_id,tool_name,request_at,completed_at,duration_ms,ok,error,cached,source,args_json)
                       VALUES(?,?,?,?,?,?,?,?,?, 'server', ?)""",
                    (
                        new_id(), device.get("id", ""), tool_name, started, completed, duration_ms,
                        1 if ok else 0, error_code, cached_flag,
                        json.dumps(args, ensure_ascii=False)[:800],
                    ),
                )
        except Exception:
            log.warning("tool_call_record_fail")
        if ok:
            out = {"ok": True, "result": result}
        else:
            out = {"ok": False, "error": error_code, "message": error_message}
        out["tool"] = tool_name
        out["duration_ms"] = duration_ms
        out["server_time"] = completed
        return out

    # ---------------- 时间工具 ----------------

    async def _tool_get_datetime(self, device: dict, args: dict) -> dict:
        tz = str(args.get("timezone") or self.settings.timezone)
        try:
            from zoneinfo import ZoneInfo
            ZoneInfo(tz)
        except Exception:
            raise ApiError("invalid_timezone", f"无效时区：{tz}", 422)
        now = self.clock.now_ms()
        dt = ms_to_dt(now, tz)
        return {
            "ok": True,
            "unix_ms": now,
            "iso": dt.isoformat(timespec="seconds"),
            "utc_iso": iso_utc(now),
            "date": dt.date().isoformat(),
            "time": dt.strftime("%H:%M:%S"),
            "weekday": dt.isoweekday(),
            "weekday_cn": WEEKDAY_CN[dt.isoweekday() - 1],
            "timezone": tz,
        }

    async def _tool_calculate_date(self, device: dict, args: dict) -> dict:
        tz = str(args.get("timezone") or self.settings.timezone)
        now = self.clock.now_ms()
        op = str(args.get("operation") or "resolve").strip().lower()
        base_expr = args.get("date") or args.get("expression") or "today"
        base = resolve_date(str(base_expr), tz, now)
        if base is None:
            raise ApiError("invalid_date", f"无法识别日期：{base_expr}", 422)
        today = ms_to_dt(now, tz).date()

        def pack(d, extra: dict | None = None) -> dict:
            out = {
                "ok": True,
                "date": d.isoformat(),
                "weekday": d.isoweekday(),
                "weekday_cn": WEEKDAY_CN[d.isoweekday() - 1],
                "unix_ms": date_to_local_ms(d, tz),
                "timezone": tz,
                "days_from_today": (d - today).days,
            }
            if extra:
                out.update(extra)
            return out

        if op == "resolve":
            return pack(base.date)
        if op == "add":
            if "days" not in args:
                raise ApiError("missing_days", "add 操作需要 days", 422)
            try:
                days = int(args.get("days"))
            except Exception:
                raise ApiError("invalid_days", "days 必须是整数", 422)
            from datetime import timedelta
            return pack(base.date + timedelta(days=days), {"added_days": days})
        if op in ("diff", "countdown"):
            target_raw = args.get("target_date") or args.get("expression")
            if not target_raw:
                raise ApiError("missing_target_date", "diff/countdown 需要 target_date", 422)
            target = resolve_date(str(target_raw), tz, now)
            if target is None:
                raise ApiError("invalid_date", f"无法识别目标日期：{target_raw}", 422)
            if op == "countdown":
                days = (target.date - today).days
            else:
                days = (target.date - base.date).days
            return pack(target.date, {"days": days, "from_date": base.date.isoformat() if op == "diff" else today.isoformat()})
        raise ApiError("invalid_operation", "operation 支持 resolve/add/diff/countdown", 422)

    # ---------------- 任务工具 ----------------

    async def _tool_create_task(self, device: dict, args: dict) -> dict:
        args = dict(args)
        args.pop("ok", None)
        # 模型有时把时间放在 trigger_time 里但不是 ISO（如 "明天早上7点"）：给出明确错误让它先用时间工具
        if args.get("trigger_time") and parse_datetime_ms(args.get("trigger_time"), self.settings.timezone) is None:
            if not (args.get("in_seconds") or args.get("in_minutes")):
                raise ApiError("invalid_time", "trigger_time 需要 ISO8601 时间；请先调用 get_datetime/calculate_date 计算准确时间", 422)
        task = await self.tasks.create_task(device, args, now=self.clock.now_ms())
        out = dict(task)
        out["ok"] = True
        out["message"] = task.get("message") or ("任务已创建并保存" if not task.get("duplicate") else "相同请求已存在，未重复创建")
        return out

    async def _tool_update_task(self, device: dict, args: dict) -> dict:
        task_id = str(args.get("task_id") or "").strip()
        if not task_id:
            raise ApiError("missing_task_id", "需要 task_id；可先调用 list_tasks 查询", 422)
        fields = {k: v for k, v in args.items() if k not in ("task_id", "ok")}
        if fields.get("trigger_time") and parse_datetime_ms(fields.get("trigger_time"), self.settings.timezone) is None:
            if not (fields.get("in_seconds") or fields.get("in_minutes")):
                raise ApiError("invalid_time", "trigger_time 需要 ISO8601 时间", 422)
        task = await self.tasks.update_task(device, task_id, fields, now=self.clock.now_ms())
        out = dict(task)
        out["ok"] = True
        return out

    async def _tool_cancel_task(self, device: dict, args: dict) -> dict:
        task_id = str(args.get("task_id") or "").strip()
        if task_id in ("all", "*") or args.get("cancel_all"):
            res = await self.tasks.cancel_all(device, confirm=bool(args.get("confirm")), now=self.clock.now_ms())
            res["ok"] = True
            return res
        if not task_id:
            raise ApiError("missing_task_id", "需要 task_id；可先调用 list_tasks 查询，取消全部请用 task_id=all 且 confirm=true", 422)
        res = await self.tasks.cancel_task(device, task_id, now=self.clock.now_ms())
        res["ok"] = True
        return res

    async def _tool_list_tasks(self, device: dict, args: dict) -> dict:
        now = self.clock.now_ms()
        tasks = self.tasks.list_tasks(
            device,
            status=args.get("status") or "active",
            date_expr=args.get("date"),
            task_type=args.get("task_type"),
            limit=int(args.get("limit") or 20),
            now=now,
        )
        return {"ok": True, "tasks": tasks, "count": len(tasks), "timezone": self.settings.timezone}

    async def _tool_snooze_task(self, device: dict, args: dict) -> dict:
        minutes = int(args.get("minutes") or 5)
        trigger_id = str(args.get("trigger_id") or "").strip()
        task_id = str(args.get("task_id") or "").strip()
        if not trigger_id:
            if task_id:
                tr = self.db.query_one(
                    "SELECT * FROM trigger_instances WHERE task_id=? AND status='dispatched' ORDER BY fired_at DESC LIMIT 1",
                    (task_id,),
                )
            else:
                tr = self.db.query_one(
                    """SELECT t.* FROM trigger_instances t JOIN notification_deliveries d ON d.trigger_id=t.id
                       WHERE d.device_id=? AND t.status='dispatched' ORDER BY t.fired_at DESC LIMIT 1""",
                    (device["id"],),
                )
                if tr is None:
                    tr = self.db.query_one(
                        """SELECT t.* FROM trigger_instances t JOIN tasks k ON k.id=t.task_id
                           WHERE k.household_id=? AND t.status='dispatched' ORDER BY t.fired_at DESC LIMIT 1""",
                        (device["household_id"],),
                    )
            if tr is None:
                raise ApiError("no_active_alarm", "当前没有正在响的提醒可以推迟", 404)
            trigger_id = tr["id"]
        res = await self.tasks.snooze_trigger(trigger_id, device, minutes=minutes, now=self.clock.now_ms())
        res["ok"] = True
        return res

    async def _tool_stop_alarm(self, device: dict, args: dict) -> dict:
        trigger_id = str(args.get("trigger_id") or "").strip() or None
        task_id = str(args.get("task_id") or "").strip() or None
        res = await self.tasks.stop_latest(device, trigger_id=trigger_id, task_id=task_id, now=self.clock.now_ms())
        res["ok"] = True
        return res

    # ---------------- 联网信息工具 ----------------

    def _lock_for(self, key: str) -> asyncio.Lock:
        lock = self._locks.get(key)
        if lock is None:
            lock = asyncio.Lock()
            self._locks[key] = lock
        return lock

    def _record_search_usage(self, result: SearchResult, device_id: str, tool_name: str) -> None:
        if result.provider == "mock":
            # Mock 调用不计入真实模型用量与费用
            return
        try:
            usage = result.usage or {}
            tin = int(usage.get("input_tokens") or 0)
            tout = int(usage.get("output_tokens") or 0)
            ttotal = int(usage.get("total_tokens") or tin + tout)
            with self.db.tx() as c:
                c.execute(
                    """INSERT INTO usage_records(id,source,device_id,model,input_tokens,output_tokens,total_tokens,
                       estimated_cost_cny,search_count,cost_status,created_at,meta_json)
                       VALUES(?, 'search', ?, ?, ?, ?, ?, 0, ?, 'UNKNOWN', ?, ?)""",
                    (
                        new_id(), device_id, result.model or self.settings.qwen_search_model, tin, tout, ttotal,
                        result.search_count, self.clock.now_ms(),
                        json.dumps({"tool": tool_name, "provider": result.provider}, ensure_ascii=False),
                    ),
                )
        except Exception:
            pass

    async def _cached_search(
        self,
        *,
        key: str,
        ttl_sec: int,
        query: str,
        vertical: str | None,
        freshness: str | None,
        device: dict,
        tool_name: str,
        force_refresh: bool = False,
    ) -> tuple[SearchResult, int]:
        """返回 (结果, 缓存命中标志)。新鲜缓存直接返回；过期缓存仅在真实查询失败时降级使用。"""
        now = self.clock.now_ms()
        ttl_ms = ttl_sec * 1000
        cached = self.cache.get(key)
        if not force_refresh and cached is not None and cached["expires_at"] > now:
            value = dict(cached["value"])
            value["cached"] = True
            value["expires_at"] = iso_utc(cached["expires_at"])
            return self._result_from_cache(value), 1
        lock = self._lock_for(key)
        async with lock:
            now = self.clock.now_ms()
            cached = self.cache.get(key)
            if not force_refresh and cached is not None and cached["expires_at"] > now:
                value = dict(cached["value"])
                value["cached"] = True
                value["expires_at"] = iso_utc(cached["expires_at"])
                return self._result_from_cache(value), 1
            try:
                result = await self.provider.search(query, freshness=freshness, vertical=vertical)
            except Exception as exc:
                log.warning("search_provider_exc err=%s", type(exc).__name__)
                result = SearchResult(ok=False, error="provider_error", message="联网查询异常", provider="unknown")
            self._record_search_usage(result, device.get("id", ""), tool_name)
            if result.ok and result.verification_status == "verified":
                expires_at = now + ttl_ms
                stored = {
                    "ok": True,
                    "summary": result.summary,
                    "data": result.data,
                    "sources": result.sources,
                    "retrieved_at": result.retrieved_at,
                    "data_time": result.data_time,
                    "expires_at": iso_utc(expires_at),
                    "verification_status": result.verification_status,
                    "model": result.model,
                    "provider": result.provider,
                    "cached": False,
                }
                self.cache.put(key, stored, ttl_ms, source=result.provider, data_time=result.data_time or "")
                return self._result_from_cache(dict(stored)), 0
            if result.ok and result.verification_status != "verified":
                # 没有真实来源：不返回可被当作事实的内容
                return SearchResult(
                    ok=False, error="insufficient_data", message="没有检索到带可靠来源的有效数据，无法确认",
                    retrieved_at=result.retrieved_at, provider=result.provider, model=result.model,
                ), 0
            # 失败降级：使用过期缓存（明确标记 stale）
            if cached is not None:
                value = dict(cached["value"])
                value["cached"] = True
                value["stale"] = True
                value["verification_status"] = "stale_cache"
                value["expires_at"] = iso_utc(cached["expires_at"])
                return self._result_from_cache(value), 1
            return result, 0

    @staticmethod
    def _result_from_cache(value: dict) -> SearchResult:
        return SearchResult(
            ok=bool(value.get("ok", True)),
            data=value.get("data"),
            summary=str(value.get("summary") or ""),
            sources=value.get("sources") or [],
            retrieved_at=str(value.get("retrieved_at") or ""),
            data_time=value.get("data_time"),
            expires_at=value.get("expires_at"),
            verification_status=str(value.get("verification_status") or "verified"),
            cached=bool(value.get("cached")),
            model=str(value.get("model") or ""),
            provider=str(value.get("provider") or ""),
        )

    async def _tool_get_weather(self, device: dict, args: dict) -> dict:
        city = str(args.get("city") or device.get("default_city") or "").strip()
        if not city:
            raise ApiError("need_city", "请先告诉我你要查询哪个城市（可在设置里配置默认城市）", 422)
        city = city[:40]
        when_raw = str(args.get("when") or "today").strip().lower()
        when_map = {
            "now": ("now", "当前实时天气"), "当前": ("now", "当前实时天气"), "实时": ("now", "当前实时天气"),
            "today": ("today", "今天天气"), "今天": ("today", "今天天气"),
            "tomorrow": ("tomorrow", "明天天气"), "明天": ("tomorrow", "明天天气"),
            "day_after_tomorrow": ("day_after_tomorrow", "后天天气"), "后天": ("day_after_tomorrow", "后天天气"),
            "next_3_days": ("next_3_days", "未来三天天气"), "未来三天": ("next_3_days", "未来三天天气"),
            "hourly": ("hourly", "分时天气"), "分时": ("hourly", "分时天气"),
        }
        when, when_cn = when_map.get(when_raw, ("today", "今天天气"))
        need_raw = str(args.get("need") or "general").strip().lower()
        need_map = {
            "general": "天气、温度范围和降水情况", "rain": "降雨情况与降水概率", "umbrella": "是否需要带伞",
            "clothing": "穿衣建议", "temperature": "温度范围", "带伞": "是否需要带伞", "穿衣": "穿衣建议",
        }
        need_desc = need_map.get(need_raw, "天气、温度范围和降水情况")
        query = f"{city}{when_cn}，需要{need_desc}。请给出温度范围、天气现象、降水概率、是否需要带伞、穿衣建议。"
        key = f"weather:{city}:{when}:{need_raw}"
        result, cached_flag = await self._cached_search(
            key=key, ttl_sec=self.settings.weather_cache_ttl_sec, query=query, vertical="weather",
            freshness=None, device=device, tool_name="get_weather", force_refresh=bool(args.get("refresh")),
        )
        if not result.ok:
            raise ApiError(result.error or "weather_unavailable", result.message or "天气查询暂时不可用，稍后再试", 503 if result.error.startswith("provider") else 404)
        out = {
            "ok": True,
            "city": city,
            "when": when,
            "need": need_raw,
            "summary": result.summary,
            "data": result.data,
            "source": (result.sources[0].get("site_name") or "") if result.sources else "",
            "source_url": (result.sources[0].get("url") or "") if result.sources else "",
            "sources": result.sources[:3],
            "retrieved_at": result.retrieved_at,
            "data_time": result.data_time,
            "expires_at": result.expires_at,
            "verification_status": result.verification_status,
            "cached": result.cached,
            "provider": result.provider,
            "model": result.model,
        }
        if getattr(result, "provider", "") == "mock":
            out["mock"] = True
        return out

    async def _tool_search_information(self, device: dict, args: dict) -> dict:
        query = str(args.get("query") or "").strip()
        if not query:
            raise ApiError("missing_query", "需要 query", 422)
        if len(query) > 300:
            query = query[:300]
        freshness = str(args.get("freshness") or "").strip().lower()
        if freshness in ("", "any", "none"):
            freshness = None
        if freshness not in (None, "day", "week", "month", "year"):
            raise ApiError("invalid_freshness", "freshness 支持 day/week/month/year/any", 422)
        ql = query.lower()
        if any(k in query for k in ("新闻", "最新", "热点", "资讯", "报道")) or freshness in ("day", "week"):
            ttl = self.settings.news_cache_ttl_sec
        elif any(k in query for k in ("汇率", "油价", "金价", "黄金", "股票", "股价", "行情", "限行")) or any(k in ql for k in ("rate", "oil", "stock", "gold")):
            ttl = self.settings.market_cache_ttl_sec
        elif any(k in query for k in ("百科", "是什么", "定义", "资料", "怎么读", "介绍")):
            ttl = self.settings.stable_cache_ttl_sec
        else:
            ttl = self.settings.default_cache_ttl_sec
        key = "search:" + hashlib.sha256(f"{query}|{freshness or ''}".encode("utf-8")).hexdigest()[:32]
        result, _ = await self._cached_search(
            key=key, ttl_sec=ttl, query=query, vertical=None, freshness=freshness,
            device=device, tool_name="search_information", force_refresh=bool(args.get("refresh")),
        )
        if not result.ok:
            raise ApiError(result.error or "search_unavailable", result.message or "联网查询暂时不可用", 503 if result.error.startswith("provider") else 404)
        out = {
            "ok": True,
            "query": query,
            "summary": result.summary,
            "data": result.data,
            "source": (result.sources[0].get("site_name") or "") if result.sources else "",
            "source_url": (result.sources[0].get("url") or "") if result.sources else "",
            "sources": result.sources[:3],
            "retrieved_at": result.retrieved_at,
            "data_time": result.data_time,
            "expires_at": result.expires_at,
            "verification_status": result.verification_status,
            "cached": result.cached,
            "provider": result.provider,
            "model": result.model,
        }
        if result.provider == "mock":
            out["mock"] = True
        return out

    # ---------------- 记忆工具 ----------------

    async def _tool_search_memory(self, device: dict, args: dict) -> dict:
        query = str(args.get("query") or "").strip()
        try:
            limit = max(1, min(30, int(args.get("limit") or 8)))
        except Exception:
            limit = 8
        if query:
            hits = self.memory.search(device["user_id"], query, limit=limit)
        else:
            hits = self.memory.list_recent(device["user_id"], limit=limit)
        profile = self.memory.profile(device["user_id"])
        return {
            "ok": True,
            "query": query,
            "hits": hits,
            "count": len(hits),
            "profile": profile,
            "source": "personal_memory",
            "note": "仅查询用户授权范围内的个人记忆，未发送到公网搜索",
        }

    async def _tool_save_memory(self, device: dict, args: dict) -> dict:
        content = str(args.get("content") or "").strip()
        mtype = str(args.get("type") or "EXPLICIT_MEMORY").strip().upper()
        res = self.memory.save(
            device["user_id"], content, memory_type=mtype,
            source_device_id=device["id"], household_id=device["household_id"],
        )
        if not res.get("ok"):
            raise ApiError(str(res.get("error") or "save_failed"), str(res.get("message") or "保存失败"), 422)
        res["ok"] = True
        res["message"] = "已保存到个人记忆" if res.get("status") != "duplicate" else "这条记忆已经存在"
        return res
