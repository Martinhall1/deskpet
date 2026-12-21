from __future__ import annotations

import json
import logging
from typing import Any

from .clock import Clock
from .config import Settings
from .db import Database, new_id, row_to_dict
from .errors import ApiError
from .notifications import NotificationHub
from .security import hash_token, new_device_token, new_pairing_code, verify_token

log = logging.getLogger("xiaoqi.devices")

DEFAULT_USER_ID = "local-user"
DEFAULT_HOUSEHOLD_ID = "local-household"
VALID_ROLES = {"desktop_pet", "mobile_app", "smart_speaker", "desktop_computer", "web_client", "robot", "iot_device"}


class DeviceService:
    def __init__(self, db: Database, clock: Clock, settings: Settings, hub: NotificationHub):
        self.db = db
        self.clock = clock
        self.settings = settings
        self.hub = hub

    def seed_defaults(self) -> None:
        now = self.clock.now_ms()
        with self.db.tx() as c:
            c.execute("INSERT OR IGNORE INTO users(id,name,created_at) VALUES(?,?,?)", (DEFAULT_USER_ID, "我", now))
            c.execute("INSERT OR IGNORE INTO households(id,name,created_at) VALUES(?,?,?)", (DEFAULT_HOUSEHOLD_ID, "我的家", now))
            c.execute(
                "INSERT OR IGNORE INTO household_members(household_id,user_id,role,created_at) VALUES(?,?,?,?)",
                (DEFAULT_HOUSEHOLD_ID, DEFAULT_USER_ID, "owner", now),
            )

    def create_pairing_code(self, *, ttl_sec: int = 600, note: str = "", household_id: str = DEFAULT_HOUSEHOLD_ID, user_id: str = DEFAULT_USER_ID, created_by: str = "admin") -> dict:
        now = self.clock.now_ms()
        code = new_pairing_code()
        expires_at = now + max(30, ttl_sec) * 1000
        with self.db.tx() as c:
            c.execute(
                "INSERT INTO pairing_codes(code,household_id,user_id,expires_at,created_by,note,created_at) VALUES(?,?,?,?,?,?,?)",
                (code, household_id, user_id, expires_at, created_by, note, now),
            )
        return {"code": code, "expires_at": expires_at, "ttl_sec": ttl_sec}

    def pair(self, payload: dict) -> dict:
        code = str(payload.get("pairing_code") or payload.get("code") or "").strip().upper()
        if not code:
            raise ApiError("missing_pairing_code", "需要配对码", 422)
        now = self.clock.now_ms()
        row = self.db.query_one("SELECT * FROM pairing_codes WHERE code=?", (code,))
        if row is None:
            raise ApiError("invalid_pairing_code", "配对码不存在", 401)
        if row["used_at"] is not None:
            raise ApiError("pairing_code_used", "配对码已使用", 401)
        if row["expires_at"] < now:
            raise ApiError("pairing_code_expired", "配对码已过期", 401)
        requested_id = str(payload.get("device_id") or "").strip()
        device_id = requested_id or new_id()
        existing = self.db.query_one("SELECT id FROM devices WHERE id=?", (device_id,))
        if existing is not None:
            raise ApiError("device_exists", "设备已存在，请更换设备 ID 或重新安装", 409)
        role = str(payload.get("role") or "desktop_pet").strip().lower()
        if role not in VALID_ROLES:
            role = "desktop_pet"
        name = str(payload.get("name") or "").strip()[:64] or f"设备-{device_id[:6]}"
        room = str(payload.get("room") or "").strip()[:64]
        capabilities = payload.get("capabilities") or {}
        if not isinstance(capabilities, dict):
            capabilities = {}
        app_version = str(payload.get("app_version") or "")[:64]
        default_city = str(payload.get("default_city") or "").strip()[:64]
        token = new_device_token()
        token_hash = hash_token(token)
        with self.db.tx() as c:
            cur = c.execute("UPDATE pairing_codes SET used_at=? WHERE code=? AND used_at IS NULL", (now, code))
            if cur.rowcount != 1:
                raise ApiError("pairing_code_used", "配对码已使用", 401)
            c.execute(
                """INSERT INTO devices(id,household_id,user_id,name,role,room,capabilities_json,app_version,default_city,
                   token_hash,last_seen_at,online,is_primary_phone,created_at,updated_at)
                   VALUES(?,?,?,?,?,?,?,?,?,?,?,0,?,?,?)""",
                (
                    device_id, row["household_id"], row["user_id"], name, role, room,
                    json.dumps(capabilities, ensure_ascii=False), app_version, default_city,
                    token_hash, now, 1 if role == "mobile_app" else 0, now, now,
                ),
            )
        log.info("device_paired id=%s role=%s room=%s", device_id, role, room)
        return {
            "ok": True,
            "device_id": device_id,
            "device_token": token,
            "household_id": row["household_id"],
            "user_id": row["user_id"],
            "server_time": now,
            "timezone": self.settings.timezone,
        }

    def authenticate(self, device_id: str, token: str) -> dict:
        if not device_id or not token:
            raise ApiError("unauthorized", "缺少设备凭证", 401)
        row = self.db.query_one("SELECT * FROM devices WHERE id=? AND deleted_at IS NULL", (device_id,))
        if row is None or not verify_token(token, row["token_hash"]):
            raise ApiError("unauthorized", "设备凭证无效", 401)
        return row_to_dict(row)  # type: ignore[return-value]

    def get_device(self, device_id: str) -> dict | None:
        row = self.db.query_one("SELECT * FROM devices WHERE id=? AND deleted_at IS NULL", (device_id,))
        return row_to_dict(row)

    def list_devices(self, household_id: str) -> list[dict]:
        rows = self.db.query("SELECT * FROM devices WHERE household_id=? AND deleted_at IS NULL ORDER BY created_at", (household_id,))
        return [self.public(dict(r)) for r in rows]

    def public(self, row: dict) -> dict:
        caps = {}
        try:
            caps = json.loads(row.get("capabilities_json") or "{}")
        except Exception:
            pass
        online = self.hub.is_online(row["id"])
        return {
            "id": row["id"],
            "household_id": row["household_id"],
            "user_id": row["user_id"],
            "name": row["name"],
            "role": row["role"],
            "room": row.get("room") or "",
            "capabilities": caps,
            "app_version": row.get("app_version") or "",
            "default_city": row.get("default_city") or "",
            "reminder_volume": row.get("reminder_volume", 70),
            "online": online,
            "last_seen_at": row.get("last_seen_at", 0),
            "is_primary_phone": bool(row.get("is_primary_phone", 0)),
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }

    def update_self(self, device_id: str, fields: dict) -> dict:
        allowed = {"name", "room", "default_city", "reminder_volume", "capabilities", "app_version"}
        sets: list[str] = []
        params: list[Any] = []
        for k, v in fields.items():
            if k not in allowed or v is None:
                continue
            if k == "capabilities":
                if not isinstance(v, dict):
                    continue
                v = json.dumps(v, ensure_ascii=False)
                col = "capabilities_json"
            elif k == "reminder_volume":
                try:
                    v = max(0, min(100, int(v)))
                except Exception:
                    continue
                col = k
            else:
                v = str(v)[:128]
                col = k
            sets.append(f"{col}=?")
            params.append(v)
        if sets:
            sets.append("updated_at=?")
            params.append(self.clock.now_ms())
            params.append(device_id)
            with self.db.tx() as c:
                c.execute(f"UPDATE devices SET {', '.join(sets)} WHERE id=? AND deleted_at IS NULL", tuple(params))
        row = self.get_device(device_id)
        if row is None:
            raise ApiError("device_not_found", "设备不存在", 404)
        return self.public(row)

    def heartbeat(self, device_id: str, payload: dict) -> dict:
        now = self.clock.now_ms()
        fields: dict[str, Any] = {"last_seen_at": now, "online": 1}
        sets = ["last_seen_at=?", "online=1", "updated_at=?"]
        params: list[Any] = [now, now]
        if "default_city" in payload and payload["default_city"]:
            sets.append("default_city=?")
            params.append(str(payload["default_city"])[:64])
        if "name" in payload and payload["name"]:
            sets.append("name=?")
            params.append(str(payload["name"])[:64])
        if "room" in payload and payload["room"] is not None:
            sets.append("room=?")
            params.append(str(payload["room"])[:64])
        if "reminder_volume" in payload and payload["reminder_volume"] is not None:
            try:
                vol = max(0, min(100, int(payload["reminder_volume"])))
                sets.append("reminder_volume=?")
                params.append(vol)
            except Exception:
                pass
        if "capabilities" in payload and isinstance(payload["capabilities"], dict):
            sets.append("capabilities_json=?")
            params.append(json.dumps(payload["capabilities"], ensure_ascii=False))
        if "app_version" in payload and payload["app_version"]:
            sets.append("app_version=?")
            params.append(str(payload["app_version"])[:64])
        params.append(device_id)
        with self.db.tx() as c:
            c.execute(f"UPDATE devices SET {', '.join(sets)} WHERE id=? AND deleted_at IS NULL", tuple(params))
        self.hub.touch(device_id)
        return {"ok": True, "server_time": now}

    def set_online(self, device_id: str, online: bool) -> None:
        now = self.clock.now_ms()
        with self.db.tx() as c:
            c.execute(
                "UPDATE devices SET online=?, last_seen_at=?, updated_at=? WHERE id=?",
                (1 if online else 0, now, now, device_id),
            )

    def mark_all_offline(self) -> None:
        with self.db.tx() as c:
            c.execute("UPDATE devices SET online=0")

    def check_household(self, device: dict, target_device_id: str) -> bool:
        row = self.get_device(target_device_id)
        return row is not None and row["household_id"] == device["household_id"]
