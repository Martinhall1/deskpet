from __future__ import annotations

import hashlib
import json
import logging
from typing import Any

from .clock import Clock
from .config import Settings
from .db import Database, new_id, row_to_dict
from .devices import DeviceService
from .errors import ApiError
from .notifications import NotificationHub, make_message
from .timeutil import (
    compute_next_occurrence,
    iso_local,
    iso_utc,
    ms_to_dt,
    next_occurrence_from,
    normalize_repeat_rule,
    parse_datetime_ms,
    resolve_date,
)

log = logging.getLogger("xiaoqi.tasks")

VALID_TASK_TYPES = {"ALARM", "TIMER", "REMINDER", "RECURRING", "CONDITION", "EVENT", "AUTOMATION"}
RESERVED_TASK_TYPES = {"CONDITION", "EVENT", "AUTOMATION"}
VALID_POLICIES = {"current_device", "primary_phone", "specific_device", "device_group", "all_devices", "escalation"}
_POLICY_ALIASES = {
    "current": "current_device", "current_device": "current_device",
    "primary": "primary_phone", "primary_phone": "primary_phone",
    "specific": "specific_device", "specific_device": "specific_device",
    "group": "device_group", "device_group": "device_group",
    "all": "all_devices", "all_devices": "all_devices",
    "escalation": "escalation",
}


class TaskService:
    def __init__(self, db: Database, clock: Clock, settings: Settings, devices: DeviceService, hub: NotificationHub):
        self.db = db
        self.clock = clock
        self.settings = settings
        self.devices = devices
        self.hub = hub

    # ---------------- 公共转换 ----------------

    def _task_public(self, row: dict, now: int | None = None) -> dict:
        try:
            rule = json.loads(row.get("repeat_rule_json") or "{}")
        except Exception:
            rule = {}
        try:
            targets = json.loads(row.get("target_devices_json") or "[]")
        except Exception:
            targets = []
        try:
            metadata = json.loads(row.get("metadata_json") or "{}")
        except Exception:
            metadata = {}
        tz = row.get("timezone") or self.settings.timezone
        return {
            "id": row["id"],
            "task_type": row["task_type"],
            "title": row["title"],
            "content": row.get("content") or "",
            "status": row["status"],
            "trigger_time": row["trigger_time"],
            "trigger_time_iso": iso_local(row["trigger_time"], tz),
            "next_trigger_at": row.get("next_trigger_at"),
            "next_trigger_at_iso": iso_local(row.get("next_trigger_at"), tz),
            "last_trigger_at": row.get("last_trigger_at"),
            "timezone": tz,
            "repeat_rule": rule,
            "delivery_policy": row.get("delivery_policy") or "current_device",
            "target_devices": targets,
            "source_device_id": row.get("source_device_id") or "",
            "parent_task_id": row.get("parent_task_id"),
            "metadata": metadata,
            "version": row.get("version", 1),
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }

    def get_task_row(self, task_id: str) -> dict | None:
        row = self.db.query_one("SELECT * FROM tasks WHERE id=? AND deleted_at IS NULL", (task_id,))
        return row_to_dict(row)

    def get_task(self, task_id: str) -> dict | None:
        row = self.get_task_row(task_id)
        return self._task_public(row) if row else None

    # ---------------- 目标设备解析 ----------------

    def _household_devices(self, household_id: str) -> list[dict]:
        rows = self.db.query("SELECT * FROM devices WHERE household_id=? AND deleted_at IS NULL ORDER BY created_at", (household_id,))
        return [row_to_dict(r) for r in rows]  # type: ignore[misc]

    def resolve_targets(
        self,
        *,
        household_id: str,
        source_device_id: str,
        policy: str | None,
        target_devices: list | None = None,
        device_group: str | None = None,
    ) -> tuple[str, list[str]]:
        raw_policy = (policy or "current_device").strip().lower()
        norm_policy = _POLICY_ALIASES.get(raw_policy, raw_policy)
        if norm_policy not in VALID_POLICIES:
            raise ApiError("invalid_delivery_policy", f"不支持的提醒策略：{policy}", 422)
        devices = self._household_devices(household_id)
        by_id = {d["id"]: d for d in devices}
        targets: list[str] = []
        if norm_policy == "current_device":
            if not source_device_id or source_device_id not in by_id:
                raise ApiError("invalid_source_device", "当前设备未注册到该家庭", 403)
            targets = [source_device_id]
        elif norm_policy == "specific_device":
            requested = target_devices or []
            if isinstance(requested, str):
                requested = [requested]
            if not requested:
                raise ApiError("missing_target_devices", "指定设备提醒需要 target_devices", 422)
            for tid in requested:
                if tid not in by_id:
                    raise ApiError("forbidden_target", f"设备 {tid} 不属于当前家庭", 403)
                if tid not in targets:
                    targets.append(tid)
        elif norm_policy == "device_group":
            group = (device_group or "").strip()
            if not group:
                raise ApiError("missing_device_group", "设备组提醒需要 device_group（房间名）", 422)
            targets = [d["id"] for d in devices if (d.get("room") or "").strip() == group]
            if not targets:
                raise ApiError("no_target_devices", f"没有找到设备组/房间：{group}", 404)
        elif norm_policy == "all_devices":
            targets = [d["id"] for d in devices]
            if not targets:
                raise ApiError("no_available_device", "当前家庭没有可用设备", 409)
        elif norm_policy == "primary_phone":
            targets = [d["id"] for d in devices if d.get("is_primary_phone") or d.get("role") == "mobile_app"]
            if not targets:
                targets = [d["id"] for d in devices]
            if not targets:
                raise ApiError("no_available_device", "当前家庭没有可用设备", 409)
        elif norm_policy == "escalation":
            if source_device_id and source_device_id in by_id:
                targets = [source_device_id]
            else:
                targets = [d["id"] for d in devices]
            if not targets:
                raise ApiError("no_available_device", "当前家庭没有可用设备", 409)
        return norm_policy, targets

    def _targets_online(self, targets: list[str]) -> list[str]:
        return [t for t in targets if self.hub.is_online(t)]

    # ---------------- 任务 CRUD ----------------

    def _derive_idempotency_key(self, device_id: str, action: str, args: dict) -> str:
        canonical = json.dumps(args, ensure_ascii=False, sort_keys=True, separators=(",", ":"))
        digest = hashlib.sha256(f"{device_id}|{action}|{canonical}".encode("utf-8")).hexdigest()[:32]
        return f"{action}:{digest}"

    def _validate_task_type(self, task_type: str | None, repeat_rule: Any) -> tuple[str, dict]:
        raw_rule = repeat_rule
        rule = normalize_repeat_rule(raw_rule)
        if raw_rule not in (None, "", {}, []) and not rule:
            raise ApiError("invalid_repeat_rule", "无法识别的周期规则（支持 daily/weekdays/weekends/weekly:mon,wed/monthly:15/interval:秒）", 422)
        ttype = (task_type or "").strip().upper()
        if not ttype:
            ttype = "RECURRING" if rule else "REMINDER"
        if ttype not in VALID_TASK_TYPES:
            raise ApiError("invalid_task_type", f"不支持的任务类型：{task_type}", 422)
        if ttype in RESERVED_TASK_TYPES:
            raise ApiError("unsupported_task_type", f"{ttype} 类型已预留，本阶段未启用", 422)
        if ttype == "RECURRING" and not rule:
            raise ApiError("missing_repeat_rule", "周期任务需要 repeat_rule", 422)
        if rule and ttype in ("TIMER",):
            raise ApiError("invalid_task_type", "倒计时不支持周期规则", 422)
        return ttype, rule

    async def create_task(self, device: dict, args: dict, *, now: int | None = None, idempotency_key: str | None = None, actor: str = "device") -> dict:
        now = now if now is not None else self.clock.now_ms()
        args = dict(args or {})
        title = str(args.get("title") or args.get("content") or "").strip()
        content = str(args.get("content") or "").strip()
        if not title:
            raise ApiError("missing_title", "任务标题不能为空", 422)
        if len(title) > 120:
            title = title[:120]
        ttype, rule = self._validate_task_type(args.get("task_type"), args.get("repeat_rule"))
        tz = str(args.get("timezone") or self.settings.timezone)
        in_seconds = args.get("in_seconds")
        in_minutes = args.get("in_minutes")
        trigger_raw = args.get("trigger_time") or args.get("trigger_at") or args.get("time")
        if in_seconds is not None or in_minutes is not None:
            try:
                secs = float(in_seconds) if in_seconds is not None else float(in_minutes) * 60.0
            except Exception:
                raise ApiError("invalid_time", "in_seconds/in_minutes 必须是数字", 422)
            if secs <= 0:
                raise ApiError("invalid_time", "倒计时/延迟必须大于 0", 422)
            trigger_ms = now + int(secs * 1000)
        else:
            trigger_ms = parse_datetime_ms(trigger_raw, tz)
            if trigger_ms is None:
                raise ApiError("invalid_time", "trigger_time 需要 ISO8601 时间（如 2026-12-22T07:00:00+08:00）或 in_minutes/in_seconds", 422)
        if rule:
            next_at = next_occurrence_from(trigger_ms, rule, tz, now)
            if next_at is None:
                raise ApiError("invalid_repeat_rule", "无法计算下一次触发时间", 422)
        else:
            if trigger_ms < now - 1000:
                raise ApiError("trigger_time_in_past", "触发时间已经过去，请重新确认时间", 422, {"now_iso": iso_local(now, tz)})
            next_at = trigger_ms
        policy, targets = self.resolve_targets(
            household_id=device["household_id"],
            source_device_id=device["id"],
            policy=args.get("delivery_policy") or args.get("target_policy"),
            target_devices=args.get("target_devices"),
            device_group=args.get("device_group") or args.get("room"),
        )
        key = idempotency_key or str(args.get("idempotency_key") or "").strip() or self._derive_idempotency_key(device["id"], "create_task", args)
        existing = self.db.query_one("SELECT * FROM tasks WHERE idempotency_key=?", (key,))
        if existing is not None:
            pub = self._task_public(row_to_dict(existing))  # type: ignore[arg-type]
            pub.update({"duplicate": True, "targets_online": self._targets_online(pub["target_devices"])})
            return pub
        task_id = new_id()
        metadata = args.get("metadata") if isinstance(args.get("metadata"), dict) else {}
        with self.db.tx() as c:
            try:
                c.execute(
                    """INSERT INTO tasks(id,owner_id,household_id,source_device_id,target_devices_json,delivery_policy,
                       task_type,title,content,trigger_time,timezone,repeat_rule_json,status,created_at,updated_at,
                       next_trigger_at,version,idempotency_key,parent_task_id,metadata_json)
                       VALUES(?,?,?,?,?,?,?,?,?,?,?,?, 'active', ?, ?, ?, 1, ?, ?, ?)""",
                    (
                        task_id, device["user_id"], device["household_id"], device["id"],
                        json.dumps(targets, ensure_ascii=False), policy, ttype, title, content,
                        trigger_ms, tz, json.dumps(rule, ensure_ascii=False), now, now, next_at, key,
                        args.get("parent_task_id"), json.dumps(metadata, ensure_ascii=False),
                    ),
                )
            except Exception as exc:
                # 并发下同一 idempotency_key 冲突：返回已存在任务
                if "UNIQUE" in str(exc).upper():
                    row = self.db.query_one("SELECT * FROM tasks WHERE idempotency_key=?", (key,))
                    if row is not None:
                        pub = self._task_public(row_to_dict(row))  # type: ignore[arg-type]
                        pub.update({"duplicate": True, "targets_online": self._targets_online(pub["target_devices"])})
                        return pub
                raise
        row = self.get_task_row(task_id)
        assert row is not None
        task = self._task_public(row)
        await self._prepare_preplan(task, now)
        online = self._targets_online(targets)
        result = dict(task)
        result["duplicate"] = False
        result["targets_online"] = online
        result["targets_total"] = len(targets)
        if not online:
            result["warning"] = "target_offline"
            result["message"] = "任务已保存并开始调度，但目标设备当前离线，上线后会补发提醒"
        if actor != "device":
            self.audit(actor, "task.create", task_id, {"title": title, "type": ttype})
        log.info("task_created id=%s type=%s next=%s targets=%s", task_id, ttype, next_at, targets)
        return result

    async def update_task(self, device: dict, task_id: str, fields: dict, *, now: int | None = None, actor: str = "device") -> dict:
        now = now if now is not None else self.clock.now_ms()
        row = self.get_task_row(task_id)
        if row is None:
            raise ApiError("task_not_found", "任务不存在", 404)
        if row["household_id"] != device["household_id"]:
            raise ApiError("forbidden", "无权操作其他家庭的任务", 403)
        if row["status"] not in ("active", "paused"):
            raise ApiError("task_not_active", f"任务当前状态为 {row['status']}，不能修改", 409)
        fields = dict(fields or {})
        title = str(fields.get("title", row["title"]) or "").strip()[:120]
        if not title:
            raise ApiError("missing_title", "任务标题不能为空", 422)
        content = str(fields.get("content", row.get("content") or ""))
        tz = str(fields.get("timezone") or row.get("timezone") or self.settings.timezone)
        # 触发时间
        trigger_ms = row["trigger_time"]
        if any(k in fields for k in ("in_seconds", "in_minutes")):
            try:
                secs = float(fields["in_seconds"]) if fields.get("in_seconds") is not None else float(fields["in_minutes"]) * 60.0
            except Exception:
                raise ApiError("invalid_time", "in_seconds/in_minutes 必须是数字", 422)
            if secs <= 0:
                raise ApiError("invalid_time", "时间必须大于 0", 422)
            trigger_ms = now + int(secs * 1000)
        elif any(k in fields for k in ("trigger_time", "trigger_at", "time")):
            raw = fields.get("trigger_time") or fields.get("trigger_at") or fields.get("time")
            parsed = parse_datetime_ms(raw, tz)
            if parsed is None:
                raise ApiError("invalid_time", "trigger_time 格式不正确", 422)
            trigger_ms = parsed
        # 重复规则
        if "repeat_rule" in fields:
            raw_rule = fields.get("repeat_rule")
            rule = normalize_repeat_rule(raw_rule)
            if raw_rule not in (None, "", {}, []) and not rule:
                raise ApiError("invalid_repeat_rule", "无法识别的周期规则", 422)
        else:
            try:
                rule = json.loads(row.get("repeat_rule_json") or "{}")
            except Exception:
                rule = {}
        # 类型可改
        if fields.get("task_type"):
            ttype, rule = self._validate_task_type(fields.get("task_type"), rule)
        else:
            ttype = row["task_type"]
        if rule:
            next_at = next_occurrence_from(trigger_ms, rule, tz, now)
            if next_at is None:
                raise ApiError("invalid_repeat_rule", "无法计算下一次触发时间", 422)
        else:
            if trigger_ms < now - 1000 and fields.get("allow_past") is not True:
                raise ApiError("trigger_time_in_past", "触发时间已经过去", 422)
            next_at = trigger_ms
        # 目标策略
        policy_raw = fields.get("delivery_policy", row.get("delivery_policy"))
        target_devices = fields.get("target_devices")
        if target_devices is None:
            try:
                target_devices = json.loads(row.get("target_devices_json") or "[]")
            except Exception:
                target_devices = []
        policy, targets = self.resolve_targets(
            household_id=row["household_id"],
            source_device_id=row.get("source_device_id") or "",
            policy=policy_raw,
            target_devices=target_devices,
            device_group=fields.get("device_group"),
        )
        # 旧备用计划与未触发实例失效
        invalidated = await self.invalidate_preplans(task_id, now, reason="task_updated", exclude_trigger_id=None)
        with self.db.tx() as c:
            c.execute(
                """UPDATE tasks SET title=?, content=?, trigger_time=?, timezone=?, repeat_rule_json=?, task_type=?,
                   delivery_policy=?, target_devices_json=?, next_trigger_at=?, status='active', updated_at=?,
                   version=version+1 WHERE id=?""",
                (
                    title, content, trigger_ms, tz, json.dumps(rule, ensure_ascii=False), ttype, policy,
                    json.dumps(targets, ensure_ascii=False), next_at, now, task_id,
                ),
            )
        row = self.get_task_row(task_id)
        assert row is not None
        task = self._task_public(row)
        await self._prepare_preplan(task, now)
        online = self._targets_online(targets)
        out = dict(task)
        out["duplicate"] = False
        out["targets_online"] = online
        out["targets_total"] = len(targets)
        out["invalidated_preplans"] = invalidated
        if not online:
            out["warning"] = "target_offline"
            out["message"] = "任务已修改并开始调度，但目标设备当前离线"
        if actor != "device":
            self.audit(actor, "task.update", task_id, {"fields": list(fields.keys())})
        return out

    async def cancel_task(self, device: dict, task_id: str, *, now: int | None = None, reason: str = "user_cancel", actor: str = "device") -> dict:
        now = now if now is not None else self.clock.now_ms()
        row = self.get_task_row(task_id)
        if row is None:
            raise ApiError("task_not_found", "任务不存在", 404)
        if row["household_id"] != device["household_id"]:
            raise ApiError("forbidden", "无权操作其他家庭的任务", 403)
        if row["status"] == "cancelled":
            return {"ok": True, "task_id": task_id, "status": "cancelled", "already": True}
        invalidated = await self.invalidate_preplans(task_id, now, reason="task_cancelled")
        stopped: list[str] = []
        # 已触发但未确认的实例：通知在线设备停止
        triggers = self.db.query(
            "SELECT * FROM trigger_instances WHERE task_id=? AND status IN ('scheduled','dispatched')",
            (task_id,),
        )
        for tr in triggers:
            if tr["status"] == "scheduled":
                with self.db.tx() as c:
                    c.execute("UPDATE trigger_instances SET status='cancelled', updated_at=? WHERE id=?", (now, tr["id"]))
                continue
            deliveries = self.db.query("SELECT * FROM notification_deliveries WHERE trigger_id=? AND status IN ('sent','offline','pending')", (tr["id"],))
            stop_msg = make_message("notification.stop", {"trigger_id": tr["id"], "task_id": task_id, "reason": "task_cancelled"}, ts=now)
            for d in deliveries:
                if self.hub.is_online(d["device_id"]):
                    if await self.hub.send_to_device(d["device_id"], stop_msg):
                        stopped.append(d["device_id"])
                with self.db.tx() as c:
                    c.execute("UPDATE notification_deliveries SET status='stopped', updated_at=? WHERE id=?", (now, d["id"]))
            with self.db.tx() as c:
                c.execute(
                    "UPDATE trigger_instances SET status='stopped', updated_at=?, acked_at=COALESCE(acked_at, ?) WHERE id=?",
                    (now, now, tr["id"]),
                )
        with self.db.tx() as c:
            c.execute(
                "UPDATE tasks SET status='cancelled', next_trigger_at=NULL, updated_at=?, version=version+1 WHERE id=?",
                (now, task_id),
            )
        if actor != "device":
            self.audit(actor, "task.cancel", task_id, {"reason": reason})
        log.info("task_cancelled id=%s invalidated=%s stopped=%s", task_id, invalidated, stopped)
        return {"ok": True, "task_id": task_id, "status": "cancelled", "invalidated_preplans": invalidated, "stopped_devices": stopped}

    async def cancel_all(self, device: dict, *, confirm: bool = False, now: int | None = None, actor: str = "device") -> dict:
        if confirm is not True:
            raise ApiError("confirmation_required", "取消全部闹钟/提醒属于高风险批量操作，需要用户明确确认（confirm=true）", 409)
        rows = self.db.query(
            "SELECT id FROM tasks WHERE household_id=? AND status IN ('active','paused') AND deleted_at IS NULL",
            (device["household_id"],),
        )
        cancelled: list[str] = []
        for r in rows:
            await self.cancel_task(device, r["id"], now=now, reason="cancel_all", actor=actor)
            cancelled.append(r["id"])
        return {"ok": True, "cancelled": len(cancelled), "task_ids": cancelled}

    def list_tasks(
        self,
        device: dict,
        *,
        status: str | None = None,
        date_expr: str | None = None,
        task_type: str | None = None,
        limit: int = 20,
        now: int | None = None,
    ) -> list[dict]:
        now = now if now is not None else self.clock.now_ms()
        sql = "SELECT * FROM tasks WHERE household_id=? AND deleted_at IS NULL"
        params: list[Any] = [device["household_id"]]
        if status is None:
            sql += " AND status IN ('active','paused')"
        elif status.lower() != "all":
            sql += " AND status=?"
            params.append(status.lower())
        if task_type:
            sql += " AND task_type=?"
            params.append(task_type.upper())
        if date_expr:
            tz = self.settings.timezone
            res = resolve_date(date_expr, tz, now)
            if res is None:
                raise ApiError("invalid_date", f"无法识别的日期：{date_expr}", 422)
            tzinfo = ms_to_dt(now, tz).tzinfo
            from datetime import datetime, time as dtime
            start = int(datetime(res.date.year, res.date.month, res.date.day, 0, 0, 0, tzinfo=tzinfo).timestamp() * 1000)
            end = start + 86_400_000
            sql += " AND COALESCE(next_trigger_at, trigger_time) >= ? AND COALESCE(next_trigger_at, trigger_time) < ?"
            params.extend([start, end])
        sql += " ORDER BY COALESCE(next_trigger_at, trigger_time) ASC LIMIT ?"
        params.append(max(1, min(200, int(limit))))
        rows = self.db.query(sql, params)
        return [self._task_public(row_to_dict(r)) for r in rows]  # type: ignore[arg-type]

    # ---------------- 备用计划（preplan）与触发实例 ----------------

    async def _ensure_trigger(self, task: dict, scheduled_for: int, now: int, *, status: str = "scheduled") -> dict:
        # 版本号纳入幂等键：任务修改后同一时间也能生成新的触发实例/备用计划，旧实例已作废
        key = f"{task['id']}:{scheduled_for}:v{int(task.get('version') or 1)}"
        row = self.db.query_one("SELECT * FROM trigger_instances WHERE idempotency_key=?", (key,))
        if row is not None:
            return row_to_dict(row)  # type: ignore[return-value]
        trigger_id = new_id()
        payload = {
            "task_id": task["id"], "task_type": task["task_type"], "title": task["title"],
            "content": task.get("content") or "", "scheduled_for": scheduled_for,
        }
        with self.db.tx() as c:
            c.execute(
                """INSERT OR IGNORE INTO trigger_instances(id,task_id,scheduled_for,status,idempotency_key,created_at,updated_at,payload_json)
                   VALUES(?,?,?,?,?,?,?,?)""",
                (trigger_id, task["id"], scheduled_for, status, key, now, now, json.dumps(payload, ensure_ascii=False)),
            )
        row = self.db.query_one("SELECT * FROM trigger_instances WHERE idempotency_key=?", (key,))
        return row_to_dict(row)  # type: ignore[return-value]

    async def _prepare_preplan(self, task: dict, now: int) -> dict | None:
        next_at = task.get("next_trigger_at")
        if not next_at or task.get("status") != "active":
            return None
        if next_at > now + self.settings.preplan_lead_sec * 1000:
            return None
        trigger = await self._ensure_trigger(task, next_at, now, status="scheduled")
        if trigger["status"] not in ("scheduled",):
            return trigger
        msg_base = {
            "trigger_id": trigger["id"], "task_id": task["id"], "task_type": task["task_type"],
            "title": task["title"], "content": task.get("content") or "",
            "trigger_at": next_at, "scheduled_for": next_at, "timezone": task.get("timezone"),
            "repeat_rule": task.get("repeat_rule") or {}, "delivery_policy": task.get("delivery_policy"),
        }
        for dev_id in task.get("target_devices") or []:
            if self.devices.get_device(dev_id) is None:
                continue
            existing = self.db.query_one("SELECT * FROM preplans WHERE trigger_id=? AND device_id=?", (trigger["id"], dev_id))
            if existing is None:
                with self.db.tx() as c:
                    c.execute(
                        """INSERT OR IGNORE INTO preplans(id,task_id,trigger_id,device_id,trigger_at,status,created_at,updated_at)
                           VALUES(?,?,?,?,?,'active',?,?)""",
                        (new_id(), task["id"], trigger["id"], dev_id, next_at, now, now),
                    )
            sent = False
            if self.hub.is_online(dev_id):
                sent = await self.hub.send_to_device(dev_id, make_message("alarm.preplan", msg_base, ts=now))
            if sent:
                with self.db.tx() as c:
                    c.execute(
                        "UPDATE preplans SET delivered_at=COALESCE(delivered_at, ?), updated_at=? WHERE trigger_id=? AND device_id=?",
                        (now, now, trigger["id"], dev_id),
                    )
        return trigger

    async def invalidate_preplans(self, task_id: str, now: int, *, reason: str = "task_updated", exclude_trigger_id: str | None = None) -> int:
        rows = self.db.query("SELECT * FROM preplans WHERE task_id=? AND status='active'", (task_id,))
        count = 0
        for p in rows:
            if exclude_trigger_id and p["trigger_id"] == exclude_trigger_id:
                continue
            sent = False
            if self.hub.is_online(p["device_id"]):
                sent = await self.hub.send_to_device(
                    p["device_id"],
                    make_message("alarm.preplan.cancel", {"trigger_id": p["trigger_id"], "task_id": task_id, "reason": reason}, ts=now),
                )
            new_status = "invalidated" if sent else "undelivered"
            with self.db.tx() as c:
                c.execute(
                    "UPDATE preplans SET status=?, invalidated_at=?, updated_at=? WHERE id=?",
                    (new_status, now, now, p["id"]),
                )
            count += 1
        # 未触发的旧触发实例作废
        with self.db.tx() as c:
            if exclude_trigger_id:
                c.execute(
                    "UPDATE trigger_instances SET status='cancelled', updated_at=? WHERE task_id=? AND status='scheduled' AND id<>?",
                    (now, task_id, exclude_trigger_id),
                )
            else:
                c.execute(
                    "UPDATE trigger_instances SET status='cancelled', updated_at=? WHERE task_id=? AND status='scheduled'",
                    (now, task_id),
                )
        return count

    # ---------------- 调度执行 ----------------

    def _grace_ms(self, task_type: str) -> int:
        if task_type in ("ALARM", "TIMER", "RECURRING"):
            return self.settings.alarm_grace_sec * 1000
        return self.settings.reminder_grace_sec * 1000

    def _notification_payload(self, task: dict, trigger: dict) -> dict:
        return {
            "trigger_id": trigger["id"],
            "task_id": task["id"],
            "task_type": task["task_type"],
            "title": task["title"],
            "content": task.get("content") or "",
            "scheduled_for": trigger["scheduled_for"],
            "trigger_at": trigger["scheduled_for"],
            "delivery_policy": task.get("delivery_policy"),
            "repeat_rule": task.get("repeat_rule") or {},
            "timezone": task.get("timezone"),
            "ack_required": True,
            "metadata": task.get("metadata") or {},
        }

    async def dispatch_due(self, now: int | None = None) -> int:
        now = now if now is not None else self.clock.now_ms()
        rows = self.db.query(
            "SELECT * FROM tasks WHERE status='active' AND deleted_at IS NULL AND next_trigger_at IS NOT NULL AND next_trigger_at <= ? ORDER BY next_trigger_at ASC LIMIT 50",
            (now,),
        )
        fired = 0
        for r in rows:
            task = row_to_dict(r)
            try:
                result = await self._fire_task(task, task["next_trigger_at"], now)
                if result in ("dispatched", "offline", "expired", "duplicate_skipped"):
                    fired += 1
            except Exception as exc:
                log.exception("fire_task_fail task=%s err=%s", task.get("id"), exc)
        return fired

    async def _fire_task(self, task: dict, scheduled: int, now: int) -> str:
        task_pub = self._task_public(task)
        grace_ms = self._grace_ms(task["task_type"])
        if now - scheduled > grace_ms:
            trigger = await self._ensure_trigger(task_pub, scheduled, now, status="expired")
            with self.db.tx() as c:
                c.execute("UPDATE trigger_instances SET status='expired', updated_at=? WHERE id=?", (now, trigger["id"]))
                # 过期实例的投递标记为未送达/过期
                c.execute(
                    "UPDATE notification_deliveries SET status='expired', updated_at=?, last_error='expired' WHERE trigger_id=? AND status IN ('pending','offline')",
                    (now, trigger["id"]),
                )
                c.execute("UPDATE preplans SET status='consumed', updated_at=? WHERE trigger_id=?", (now, trigger["id"]))
            self._advance_task_after_fire(task, scheduled, now)
            log.info("trigger_expired task=%s scheduled=%s late_ms=%s", task["id"], scheduled, now - scheduled)
            return "expired"
        trigger = await self._ensure_trigger(task_pub, scheduled, now, status="scheduled")
        if trigger["status"] in ("dispatched", "acknowledged", "stopped", "snoozed", "expired", "cancelled"):
            # 服务重启/重复调度保护：同一触发实例不重复投递
            if task.get("next_trigger_at") == scheduled:
                self._advance_task_after_fire(task, scheduled, now)
            return "duplicate_skipped"
        payload = self._notification_payload(task_pub, trigger)
        msg = make_message("notification", payload, ts=now, msg_id=f"ntf-{trigger['id']}")
        targets: list[str] = list(task_pub.get("target_devices") or [])
        if not targets:
            try:
                _, targets = self.resolve_targets(
                    household_id=task["household_id"], source_device_id=task.get("source_device_id") or "",
                    policy=task.get("delivery_policy"), target_devices=None, device_group=None,
                )
            except ApiError:
                targets = []
        sent_any = False
        fallback_targets: list[str] = []
        for dev_id in targets:
            dev = self.devices.get_device(dev_id)
            if dev is None:
                continue
            with self.db.tx() as c:
                c.execute(
                    """INSERT OR IGNORE INTO notification_deliveries(id,trigger_id,task_id,device_id,channel,status,attempts,expires_at,created_at,updated_at)
                       VALUES(?,?,?,?, 'ws','pending',0,?,?,?)""",
                    (new_id(), trigger["id"], task["id"], dev_id, scheduled + grace_ms, now, now),
                )
            if self.hub.is_online(dev_id) and await self.hub.send_to_device(dev_id, msg):
                sent_any = True
                with self.db.tx() as c:
                    c.execute(
                        "UPDATE notification_deliveries SET status='sent', sent_at=?, attempts=attempts+1, updated_at=? WHERE trigger_id=? AND device_id=?",
                        (now, now, trigger["id"], dev_id),
                    )
            else:
                with self.db.tx() as c:
                    c.execute(
                        "UPDATE notification_deliveries SET status='offline', expires_at=?, updated_at=? WHERE trigger_id=? AND device_id=?",
                        (scheduled + grace_ms, now, trigger["id"], dev_id),
                    )
        # CURRENT_DEVICE / ESCALATION：目标离线时回退到其他在线授权设备，避免漏提醒
        if not sent_any and task_pub.get("delivery_policy") in ("current_device", "escalation", "primary_phone"):
            others = [d["id"] for d in self._household_devices(task["household_id"]) if d["id"] not in targets and self.hub.is_online(d["id"])]
            if others:
                fallback_msg = dict(payload)
                fallback_msg["fallback"] = True
                for dev_id in others:
                    if await self.hub.send_to_device(dev_id, make_message("notification", fallback_msg, ts=now, msg_id=f"ntf-{trigger['id']}-{dev_id}")):
                        with self.db.tx() as c:
                            c.execute(
                                """INSERT INTO notification_deliveries(id,trigger_id,task_id,device_id,channel,status,attempts,sent_at,expires_at,created_at,updated_at)
                                   VALUES(?,?,?,?, 'ws','sent',1,?,?,?,?)
                                   ON CONFLICT(trigger_id,device_id) DO UPDATE SET status='sent', sent_at=excluded.sent_at, attempts=attempts+1, updated_at=excluded.updated_at""",
                                (new_id(), trigger["id"], task["id"], dev_id, now, scheduled + grace_ms, now, now),
                            )
                        fallback_targets.append(dev_id)
                        sent_any = True
        with self.db.tx() as c:
            c.execute(
                "UPDATE trigger_instances SET status='dispatched', fired_at=?, updated_at=?, payload_json=? WHERE id=?",
                (now, now, json.dumps(payload, ensure_ascii=False), trigger["id"]),
            )
            c.execute("UPDATE preplans SET status='consumed', updated_at=? WHERE trigger_id=?", (now, trigger["id"]))
        self._advance_task_after_fire(task, scheduled, now)
        # 为下一次触发提前下发备用计划
        new_row = self.get_task_row(task["id"])
        if new_row is not None and new_row["status"] == "active" and new_row.get("next_trigger_at"):
            await self._prepare_preplan(self._task_public(new_row), now)
        log.info("trigger_fired task=%s trigger=%s sent_any=%s fallback=%s", task["id"], trigger["id"], sent_any, fallback_targets)
        return "dispatched" if sent_any else "offline"

    def _advance_task_after_fire(self, task: dict, scheduled: int, now: int) -> None:
        try:
            rule = json.loads(task.get("repeat_rule_json") or "{}")
        except Exception:
            rule = {}
        next_at = None
        if rule:
            next_at = compute_next_occurrence(task["trigger_time"], rule, task.get("timezone") or self.settings.timezone, scheduled)
        status = "active" if next_at else "completed"
        with self.db.tx() as c:
            c.execute(
                "UPDATE tasks SET last_trigger_at=?, next_trigger_at=?, status=?, updated_at=? WHERE id=?",
                (scheduled, next_at, status, now, task["id"]),
            )

    # ---------------- 确认 / 停止 / 贪睡 ----------------

    async def ack_trigger(self, trigger_id: str, device: dict, *, status: str = "acknowledged", now: int | None = None) -> dict:
        now = now if now is not None else self.clock.now_ms()
        tr = self.db.query_one("SELECT * FROM trigger_instances WHERE id=?", (trigger_id,))
        if tr is None:
            raise ApiError("trigger_not_found", "触发记录不存在", 404)
        task = self.get_task_row(tr["task_id"])
        if task is None:
            raise ApiError("task_not_found", "任务不存在", 404)
        if task["household_id"] != device["household_id"]:
            raise ApiError("forbidden", "无权确认其他家庭的通知", 403)
        if tr["status"] in ("acknowledged", "stopped", "snoozed"):
            return {"ok": True, "trigger_id": trigger_id, "task_id": tr["task_id"], "status": tr["status"], "already": True, "stopped_devices": []}
        if tr["status"] == "expired":
            # 设备可能已按本地备用计划响铃并在服务器恢复后补发确认：接受迟到确认并记录，不重复响铃
            with self.db.tx() as c:
                c.execute(
                    """INSERT INTO notification_deliveries(id,trigger_id,task_id,device_id,channel,status,attempts,sent_at,acked_at,created_at,updated_at)
                       VALUES(?,?,?,?, 'ws','acked',1,?,?,?,?)
                       ON CONFLICT(trigger_id,device_id) DO UPDATE SET status='acked', acked_at=excluded.acked_at, updated_at=excluded.updated_at""",
                    (new_id(), trigger_id, tr["task_id"], device["id"], now, now, now, now),
                )
            return {"ok": True, "trigger_id": trigger_id, "task_id": tr["task_id"], "status": "expired", "late_ack": True, "already": False, "stopped_devices": []}
        if tr["status"] == "cancelled":
            raise ApiError("trigger_not_active", f"触发实例状态为 {tr['status']}", 409)
        new_status = "stopped" if status == "stopped" else "acknowledged"
        with self.db.tx() as c:
            c.execute(
                "UPDATE trigger_instances SET status=?, acked_at=?, acked_by_device_id=?, updated_at=? WHERE id=?",
                (new_status, now, device["id"], now, trigger_id),
            )
            c.execute(
                """INSERT INTO notification_deliveries(id,trigger_id,task_id,device_id,channel,status,attempts,sent_at,acked_at,created_at,updated_at)
                   VALUES(?,?,?,?, 'ws','acked',1,?,?,?,?)
                   ON CONFLICT(trigger_id,device_id) DO UPDATE SET status='acked', acked_at=excluded.acked_at, updated_at=excluded.updated_at""",
                (new_id(), trigger_id, tr["task_id"], device["id"], now, now, now, now),
            )
            c.execute(
                "UPDATE notification_deliveries SET status='stopped', updated_at=? WHERE trigger_id=? AND device_id<>? AND status IN ('sent','offline','pending')",
                (now, trigger_id, device["id"]),
            )
        deliveries = self.db.query("SELECT DISTINCT device_id FROM notification_deliveries WHERE trigger_id=?", (trigger_id,))
        other_ids = [d["device_id"] for d in deliveries if d["device_id"] != device["id"]]
        stop_msg = make_message("notification.stop", {"trigger_id": trigger_id, "task_id": tr["task_id"], "reason": "acked_by_other", "acked_by": device["id"]}, ts=now)
        stopped: list[str] = []
        for dev_id in other_ids:
            if self.hub.is_online(dev_id) and await self.hub.send_to_device(dev_id, stop_msg):
                stopped.append(dev_id)
        # 单次任务已结束；周期任务只确认本次实例，不影响后续
        return {"ok": True, "trigger_id": trigger_id, "task_id": tr["task_id"], "status": new_status, "already": False, "stopped_devices": stopped}

    async def snooze_trigger(self, trigger_id: str, device: dict, *, minutes: int = 5, now: int | None = None) -> dict:
        now = now if now is not None else self.clock.now_ms()
        minutes = max(1, min(120, int(minutes or 5)))
        tr = self.db.query_one("SELECT * FROM trigger_instances WHERE id=?", (trigger_id,))
        if tr is None:
            raise ApiError("trigger_not_found", "触发记录不存在", 404)
        task_row = self.get_task_row(tr["task_id"])
        if task_row is None:
            raise ApiError("task_not_found", "任务不存在", 404)
        if task_row["household_id"] != device["household_id"]:
            raise ApiError("forbidden", "无权操作其他家庭的任务", 403)
        if tr["status"] in ("expired", "cancelled"):
            raise ApiError("trigger_not_active", f"触发实例状态为 {tr['status']}", 409)
        snooze_key = f"snooze:{trigger_id}:{minutes}"
        existing_snooze = self.db.query_one("SELECT * FROM tasks WHERE idempotency_key=?", (snooze_key,))
        if existing_snooze is not None:
            pub = self._task_public(row_to_dict(existing_snooze))  # type: ignore[arg-type]
            return {"ok": True, "duplicate": True, "trigger_id": trigger_id, "snooze_task": pub, "minutes": minutes, "trigger_time": pub["next_trigger_at"], "trigger_time_iso": pub["next_trigger_at_iso"], "stopped_devices": []}
        # 先停止当前响铃
        with self.db.tx() as c:
            c.execute(
                "UPDATE trigger_instances SET status='snoozed', acked_at=?, acked_by_device_id=?, snoozed_count=snoozed_count+1, updated_at=? WHERE id=?",
                (now, device["id"], now, trigger_id),
            )
            c.execute(
                """INSERT INTO notification_deliveries(id,trigger_id,task_id,device_id,channel,status,attempts,sent_at,acked_at,created_at,updated_at)
                   VALUES(?,?,?,?, 'ws','acked',1,?,?,?,?)
                   ON CONFLICT(trigger_id,device_id) DO UPDATE SET status='acked', acked_at=excluded.acked_at, updated_at=excluded.updated_at""",
                (new_id(), trigger_id, tr["task_id"], device["id"], now, now, now, now),
            )
            c.execute(
                "UPDATE notification_deliveries SET status='stopped', updated_at=? WHERE trigger_id=? AND device_id<>? AND status IN ('sent','offline','pending')",
                (now, trigger_id, device["id"]),
            )
        deliveries = self.db.query("SELECT DISTINCT device_id FROM notification_deliveries WHERE trigger_id=?", (trigger_id,))
        stop_msg = make_message("notification.stop", {"trigger_id": trigger_id, "task_id": tr["task_id"], "reason": "snoozed_by_other", "acked_by": device["id"]}, ts=now)
        stopped: list[str] = []
        for d in deliveries:
            dev_id = d["device_id"]
            if dev_id != device["id"] and self.hub.is_online(dev_id) and await self.hub.send_to_device(dev_id, stop_msg):
                stopped.append(dev_id)
        snooze_type = "ALARM" if task_row["task_type"] in ("ALARM", "TIMER", "RECURRING") else "REMINDER"
        try:
            targets = json.loads(task_row.get("target_devices_json") or "[]")
        except Exception:
            targets = []
        trigger_time = now + minutes * 60 * 1000
        snooze_id = new_id()
        metadata = {"snooze_of": trigger_id, "parent_task_id": task_row["id"], "snooze_minutes": minutes}
        with self.db.tx() as c:
            c.execute(
                """INSERT INTO tasks(id,owner_id,household_id,source_device_id,target_devices_json,delivery_policy,
                   task_type,title,content,trigger_time,timezone,repeat_rule_json,status,created_at,updated_at,
                   next_trigger_at,version,idempotency_key,parent_task_id,metadata_json)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?, '{}', 'active', ?, ?, ?, 1, ?, ?, ?)""",
                (
                    snooze_id, task_row["owner_id"], task_row["household_id"], task_row["source_device_id"],
                    json.dumps(targets, ensure_ascii=False), task_row["delivery_policy"], snooze_type,
                    task_row["title"], task_row.get("content") or "", trigger_time, task_row.get("timezone") or self.settings.timezone,
                    now, now, trigger_time, snooze_key, task_row["id"], json.dumps(metadata, ensure_ascii=False),
                ),
            )
        row = self.get_task_row(snooze_id)
        assert row is not None
        pub = self._task_public(row)
        await self._prepare_preplan(pub, now)
        log.info("trigger_snoozed trigger=%s snooze_task=%s minutes=%s", trigger_id, snooze_id, minutes)
        return {
            "ok": True, "duplicate": False, "trigger_id": trigger_id, "snooze_task": pub, "minutes": minutes,
            "trigger_time": trigger_time, "trigger_time_iso": iso_local(trigger_time, pub["timezone"]),
            "stopped_devices": stopped,
        }

    async def stop_latest(self, device: dict, *, trigger_id: str | None = None, task_id: str | None = None, now: int | None = None) -> dict:
        now = now if now is not None else self.clock.now_ms()
        if trigger_id:
            return await self.ack_trigger(trigger_id, device, status="stopped", now=now)
        if task_id:
            tr = self.db.query_one(
                "SELECT * FROM trigger_instances WHERE task_id=? AND status='dispatched' ORDER BY fired_at DESC LIMIT 1",
                (task_id,),
            )
            if tr is None:
                raise ApiError("no_active_trigger", "该任务当前没有响铃中的提醒", 404)
            return await self.ack_trigger(tr["id"], device, status="stopped", now=now)
        # 当前设备最近收到且未确认的触发
        tr = self.db.query_one(
            """SELECT t.* FROM trigger_instances t
               JOIN notification_deliveries d ON d.trigger_id=t.id
               WHERE d.device_id=? AND t.status='dispatched'
               ORDER BY t.fired_at DESC LIMIT 1""",
            (device["id"],),
        )
        if tr is None:
            tr = self.db.query_one(
                """SELECT t.* FROM trigger_instances t JOIN tasks k ON k.id=t.task_id
                   WHERE k.household_id=? AND t.status='dispatched' ORDER BY t.fired_at DESC LIMIT 1""",
                (device["household_id"],),
            )
        if tr is None:
            raise ApiError("no_active_alarm", "当前没有正在响铃的提醒", 404)
        return await self.ack_trigger(tr["id"], device, status="stopped", now=now)

    # ---------------- 连接同步 / 离线补发 ----------------

    def pending_notifications_for(self, device_id: str, now: int) -> list[dict]:
        rows = self.db.query(
            """SELECT d.*, t.scheduled_for, t.fired_at, t.status AS trigger_status, k.task_type, k.title, k.content,
                      k.delivery_policy, k.repeat_rule_json, k.timezone, k.metadata_json, k.target_devices_json, k.source_device_id
               FROM notification_deliveries d
               JOIN trigger_instances t ON t.id=d.trigger_id
               JOIN tasks k ON k.id=d.task_id
               WHERE d.device_id=? AND d.status IN ('offline','pending') AND k.deleted_at IS NULL
                 AND k.status IN ('active','completed')
                 AND t.status IN ('scheduled','dispatched')
               ORDER BY t.scheduled_for ASC""",
            (device_id,),
        )
        out: list[dict] = []
        for r in rows:
            if r["expires_at"] and r["expires_at"] < now:
                with self.db.tx() as c:
                    c.execute("UPDATE notification_deliveries SET status='undelivered', updated_at=?, last_error='expired_on_reconnect' WHERE id=?", (now, r["id"]))
                continue
            try:
                repeat_rule = json.loads(r["repeat_rule_json"] or "{}")
            except Exception:
                repeat_rule = {}
            try:
                metadata = json.loads(r["metadata_json"] or "{}")
            except Exception:
                metadata = {}
            out.append({
                "trigger_id": r["trigger_id"], "task_id": r["task_id"], "task_type": r["task_type"],
                "title": r["title"], "content": r["content"] or "", "scheduled_for": r["scheduled_for"],
                "trigger_at": r["scheduled_for"], "delivery_policy": r["delivery_policy"],
                "repeat_rule": repeat_rule, "timezone": r["timezone"], "ack_required": True, "metadata": metadata,
            })
        return out

    def active_preplans_for(self, device_id: str, now: int) -> list[dict]:
        rows = self.db.query(
            """SELECT p.*, k.title, k.content, k.task_type, k.timezone, k.repeat_rule_json
               FROM preplans p JOIN tasks k ON k.id=p.task_id
               WHERE p.device_id=? AND p.status='active' AND p.trigger_at > ? AND k.status='active' AND k.deleted_at IS NULL
               ORDER BY p.trigger_at ASC""",
            (device_id, now),
        )
        out = []
        for r in rows:
            try:
                rule = json.loads(r["repeat_rule_json"] or "{}")
            except Exception:
                rule = {}
            out.append({
                "trigger_id": r["trigger_id"], "task_id": r["task_id"], "task_type": r["task_type"],
                "title": r["title"], "content": r["content"] or "", "trigger_at": r["trigger_at"],
                "timezone": r["timezone"], "repeat_rule": rule,
            })
        return out

    def sync_snapshot(self, device: dict, now: int | None = None) -> dict:
        now = now if now is not None else self.clock.now_ms()
        tasks = self.list_tasks(device, status="active", limit=200, now=now)
        return {
            "ok": True,
            "server_time": now,
            "timezone": self.settings.timezone,
            "tasks": tasks,
            "active_preplans": self.active_preplans_for(device["id"], now),
            "pending_notifications": self.pending_notifications_for(device["id"], now),
        }

    async def handle_device_connected(self, device: dict, now: int | None = None) -> None:
        now = now if now is not None else self.clock.now_ms()
        await self.hub.send_to_device(
            device["id"],
            make_message("hello", {
                "device_id": device["id"], "server_time": now, "timezone": self.settings.timezone,
                "online": True,
            }, ts=now),
        )
        for n in self.pending_notifications_for(device["id"], now):
            msg = make_message("notification", n, ts=now, msg_id=f"ntf-{n['trigger_id']}")
            if await self.hub.send_to_device(device["id"], msg):
                with self.db.tx() as c:
                    c.execute(
                        "UPDATE notification_deliveries SET status='sent', sent_at=?, attempts=attempts+1, updated_at=? WHERE trigger_id=? AND device_id=?",
                        (now, now, n["trigger_id"], device["id"]),
                    )
        snapshot = self.sync_snapshot(device, now)
        await self.hub.send_to_device(device["id"], make_message("state.sync", snapshot, ts=now))

    async def test_broadcast(self, message: str, *, target_device_ids: list[str] | None = None, now: int | None = None) -> dict:
        now = now if now is not None else self.clock.now_ms()
        devices = self._household_devices("local-household")
        all_ids = [d["id"] for d in devices]
        targets = target_device_ids if target_device_ids else all_ids
        msg = make_message("broadcast.test", {"message": message, "ts": now}, ts=now)
        sent: list[str] = []
        for dev_id in targets:
            if self.hub.is_online(dev_id) and await self.hub.send_to_device(dev_id, msg):
                sent.append(dev_id)
        return {"ok": True, "sent": sent, "targets": targets, "online": len(sent)}

    def audit(self, actor: str, action: str, target: str = "", detail: dict | None = None) -> None:
        try:
            with self.db.tx() as c:
                c.execute(
                    "INSERT INTO audit_log(id,ts,actor,action,target,detail_json) VALUES(?,?,?,?,?,?)",
                    (new_id(), self.clock.now_ms(), actor, action, target, json.dumps(detail or {}, ensure_ascii=False)),
                )
        except Exception:
            pass
