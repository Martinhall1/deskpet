from __future__ import annotations

import json
import logging
from typing import Any

from fastapi import APIRouter, WebSocket, WebSocketDisconnect

from .errors import ApiError
from .notifications import make_message

log = logging.getLogger("xiaoqi.ws")
router = APIRouter()


def _extract_auth(ws: WebSocket) -> tuple[str, str]:
    device_id = (ws.headers.get("x-device-id") or "").strip()
    auth = (ws.headers.get("authorization") or "").strip()
    token = ""
    if auth.lower().startswith("bearer "):
        token = auth[7:].strip()
    return device_id, token


@router.websocket("/ws/device")
async def device_ws(ws: WebSocket) -> None:
    container = ws.app.state.container
    device_id, token = _extract_auth(ws)
    try:
        device = container.devices.authenticate(device_id, token)
    except ApiError as exc:
        await ws.close(code=4401, reason=exc.code)
        return
    await ws.accept()
    conn = container.hub.register(device_id, ws)
    container.devices.set_online(device_id, True)
    log.info("ws_connected device=%s", device_id)
    try:
        await container.tasks.handle_device_connected(device, container.clock.now_ms())
        while True:
            raw = await ws.receive_text()
            container.hub.touch(device_id)
            try:
                msg = json.loads(raw)
            except Exception:
                await ws.send_text(json.dumps(make_message("error", {"ok": False, "error": "invalid_json"}, ts=container.clock.now_ms())))
                continue
            if not isinstance(msg, dict):
                continue
            await _handle_message(container, device, ws, msg)
    except WebSocketDisconnect:
        pass
    except Exception as exc:
        log.warning("ws_error device=%s err=%s", device_id, type(exc).__name__)
    finally:
        container.hub.unregister(device_id, ws)
        if not container.hub.is_online(device_id):
            container.devices.set_online(device_id, False)
        log.info("ws_disconnected device=%s", device_id)


async def _handle_message(container, device: dict, ws: WebSocket, msg: dict) -> None:
    mtype = str(msg.get("type") or "")
    data = msg.get("data") if isinstance(msg.get("data"), dict) else {}
    now = container.clock.now_ms()
    device_id = device["id"]
    try:
        if mtype == "ping":
            await ws.send_text(json.dumps(make_message("pong", {"server_time": now}, ts=now)))
            return
        if mtype == "heartbeat":
            container.devices.heartbeat(device_id, data)
            await ws.send_text(json.dumps(make_message("heartbeat.ack", {"server_time": now, "online": True}, ts=now)))
            return
        if mtype == "ack":
            trigger_id = str(data.get("trigger_id") or "")
            if not trigger_id:
                raise ApiError("missing_trigger_id", "缺少 trigger_id", 422)
            status = str(data.get("status") or "acknowledged").lower()
            if status == "snoozed":
                res = await container.tasks.snooze_trigger(trigger_id, device, minutes=int(data.get("minutes") or 5), now=now)
            else:
                res = await container.tasks.ack_trigger(trigger_id, device, status=status, now=now)
            await ws.send_text(json.dumps(make_message("ack.result", res, ts=now)))
            return
        if mtype == "delivery.receipt":
            trigger_id = str(data.get("trigger_id") or "")
            receipt = str(data.get("status") or "").lower()
            if trigger_id and receipt in ("played", "failed", "received"):
                new_status = {"played": "played", "failed": "failed", "received": "received"}.get(receipt)
                with container.db.tx() as c:
                    if receipt == "failed":
                        c.execute(
                            "UPDATE notification_deliveries SET status=?, last_error=?, updated_at=? WHERE trigger_id=? AND device_id=?",
                            ("failed", str(data.get("error") or "device_failed")[:200], now, trigger_id, device_id),
                        )
                    elif receipt == "played":
                        c.execute(
                            "UPDATE notification_deliveries SET status=CASE WHEN status IN ('acked','stopped') THEN status ELSE 'played' END, updated_at=? WHERE trigger_id=? AND device_id=?",
                            (now, trigger_id, device_id),
                        )
                    else:
                        c.execute(
                            "UPDATE notification_deliveries SET status=CASE WHEN status IN ('acked','stopped','played') THEN status ELSE 'received' END, updated_at=? WHERE trigger_id=? AND device_id=?",
                            (now, trigger_id, device_id),
                        )
            return
        if mtype == "state.request":
            snapshot = container.tasks.sync_snapshot(device, now)
            await ws.send_text(json.dumps(make_message("state.sync", snapshot, ts=now)))
            return
        if mtype == "pong":
            return
        await ws.send_text(json.dumps(make_message("error", {"ok": False, "error": "unknown_message_type", "message": mtype}, ts=now)))
    except ApiError as exc:
        await ws.send_text(json.dumps(make_message("error", exc.to_dict(), ts=now)))
    except Exception as exc:
        log.exception("ws_handle_error type=%s", mtype)
        await ws.send_text(json.dumps(make_message("error", {"ok": False, "error": "internal_error", "message": type(exc).__name__}, ts=now)))
