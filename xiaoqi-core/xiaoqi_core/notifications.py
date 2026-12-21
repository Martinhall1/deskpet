from __future__ import annotations

import asyncio
import json
import logging
import uuid
from dataclasses import dataclass, field
from typing import Any

from .clock import Clock

log = logging.getLogger("xiaoqi.ws")


@dataclass
class Connection:
    device_id: str
    ws: Any
    clock: Clock
    connected_at: int
    last_seen_at: int
    send_lock: asyncio.Lock = field(default_factory=asyncio.Lock)


class NotificationHub:
    """设备 WebSocket 连接管理：单设备单连接，发送失败不抛出到业务层。"""

    def __init__(self, clock: Clock):
        self.clock = clock
        self._conns: dict[str, Connection] = {}

    def register(self, device_id: str, ws) -> Connection:
        old = self._conns.get(device_id)
        conn = Connection(device_id=device_id, ws=ws, clock=self.clock, connected_at=self.clock.now_ms(), last_seen_at=self.clock.now_ms())
        self._conns[device_id] = conn
        if old is not None and old.ws is not ws:
            # 新连接替换旧连接：旧连接异步关闭，避免误发到死连接
            try:
                asyncio.create_task(self._close_quietly(old.ws))
            except Exception:
                pass
        return conn

    async def _close_quietly(self, ws) -> None:
        try:
            await ws.close(code=4001, reason="replaced")
        except Exception:
            pass

    def unregister(self, device_id: str, ws) -> None:
        conn = self._conns.get(device_id)
        if conn is not None and conn.ws is ws:
            self._conns.pop(device_id, None)

    def is_online(self, device_id: str) -> bool:
        return device_id in self._conns

    def online_device_ids(self) -> list[str]:
        return list(self._conns.keys())

    def touch(self, device_id: str) -> None:
        conn = self._conns.get(device_id)
        if conn is not None:
            conn.last_seen_at = self.clock.now_ms()

    def connection(self, device_id: str) -> Connection | None:
        return self._conns.get(device_id)

    async def send_to_device(self, device_id: str, message: dict, *, timeout: float = 2.0) -> bool:
        conn = self._conns.get(device_id)
        if conn is None:
            return False
        ok = await self._send_conn(conn, message, timeout=timeout)
        if not ok:
            # 发送失败即视为离线
            if self._conns.get(device_id) is conn:
                self._conns.pop(device_id, None)
        return ok

    async def _send_conn(self, conn: Connection, message: dict, *, timeout: float = 2.0) -> bool:
        try:
            async with conn.send_lock:
                await asyncio.wait_for(conn.ws.send_text(json.dumps(message, ensure_ascii=False)), timeout=timeout)
            conn.last_seen_at = self.clock.now_ms()
            return True
        except Exception as exc:
            log.warning("ws_send_fail device=%s err=%s", conn.device_id, type(exc).__name__)
            return False

    async def broadcast(self, device_ids: list[str], message: dict, *, exclude: set[str] | None = None) -> list[str]:
        sent: list[str] = []
        exclude = exclude or set()
        for dev in device_ids:
            if dev in exclude:
                continue
            if await self.send_to_device(dev, message):
                sent.append(dev)
        return sent


def make_message(msg_type: str, data: dict | None = None, *, msg_id: str | None = None, ts: int | None = None) -> dict:
    return {
        "type": msg_type,
        "id": msg_id or str(uuid.uuid4()),
        "ts": ts if ts is not None else 0,
        "data": data or {},
    }
