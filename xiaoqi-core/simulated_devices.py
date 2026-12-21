"""模拟设备客户端：同时模拟 deskpet_01 / phone_01 / speaker_01 接入 xiaoqi-core。

用法（先用管理令牌生成配对码，或直接传 --admin-token 自动生成）：
  python simulated_devices.py --server http://127.0.0.1:8787 --admin-token <token> --duration 30
  python simulated_devices.py --server http://127.0.0.1:8787 --code ABCD1234 --devices deskpet_01,phone_01,speaker_01

模拟设备通过 WebSocket 保持在线、回执 ack、打印收到的通知；用于验证多设备广播、确认后其他设备停止、
备用计划与断线重连。依赖 websockets 与 httpx。
"""
from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
from typing import Any

import httpx
import websockets

DEFAULT_DEVICES = [
    {"key": "deskpet_01", "name": "桌宠小七", "role": "desktop_pet", "room": "书房", "capabilities": {"microphone": True, "speaker": True, "display": True, "expression": True, "touch": True}},
    {"key": "phone_01", "name": "主力手机", "role": "mobile_app", "room": "卧室", "capabilities": {"microphone": True, "speaker": True, "display": True}},
    {"key": "speaker_01", "name": "客厅音箱", "role": "smart_speaker", "room": "客厅", "capabilities": {"speaker": True, "play_audio": True, "speak": True}},
]


async def pair_device(client: httpx.AsyncClient, code: str, spec: dict) -> dict:
    payload = {
        "pairing_code": code,
        "name": spec["name"],
        "role": spec["role"],
        "room": spec["room"],
        "capabilities": spec["capabilities"],
        "app_version": "sim-1.0",
    }
    r = await client.post("/api/v1/devices/pair", json=payload)
    r.raise_for_status()
    data = r.json()
    data["key"] = spec["key"]
    return data


async def device_loop(server: str, device: dict, *, auto_ack: str, duration: float, stop_event: asyncio.Event) -> None:
    ws_url = server.replace("http://", "ws://").replace("https://", "wss://").rstrip("/") + "/ws/device"
    headers = {"Authorization": f"Bearer {device['device_token']}", "X-Device-Id": device["device_id"]}
    end_at = time.time() + duration if duration > 0 else float("inf")
    while time.time() < end_at and not stop_event.is_set():
        try:
            async with websockets.connect(ws_url, additional_headers=headers, ping_interval=20, ping_timeout=20) as ws:
                print(f"[{device['key']}] connected", flush=True)
                while time.time() < end_at:
                    try:
                        raw = await asyncio.wait_for(ws.recv(), timeout=min(1.0, max(0.05, end_at - time.time())))
                    except asyncio.TimeoutError:
                        continue
                    msg = json.loads(raw)
                    mtype = msg.get("type")
                    data = msg.get("data") or {}
                    if mtype in ("notification", "alarm.preplan", "alarm.preplan.cancel", "broadcast.test", "notification.stop"):
                        print(f"[{device['key']}] {mtype}: {json.dumps(data, ensure_ascii=False)[:240]}", flush=True)
                    if mtype == "notification":
                        trigger_id = data.get("trigger_id")
                        await ws.send(json.dumps({"type": "delivery.receipt", "data": {"trigger_id": trigger_id, "status": "played"}}))
                        if auto_ack and auto_ack != "none":
                            await asyncio.sleep(0.2)
                            if auto_ack == "snooze":
                                await ws.send(json.dumps({"type": "ack", "data": {"trigger_id": trigger_id, "status": "snoozed", "minutes": 5}}))
                            else:
                                await ws.send(json.dumps({"type": "ack", "data": {"trigger_id": trigger_id, "status": "acknowledged"}}))
                    elif mtype == "ack.result":
                        print(f"[{device['key']}] ack.result: {json.dumps(data, ensure_ascii=False)[:160]}", flush=True)
                    elif mtype == "error":
                        print(f"[{device['key']}] error: {data}", flush=True)
        except Exception as exc:
            print(f"[{device['key']}] ws error: {type(exc).__name__}: {exc}", flush=True)
        if time.time() < end_at and not stop_event.is_set():
            await asyncio.sleep(1.0)


async def main_async(args) -> int:
    server = args.server.rstrip("/")
    specs = DEFAULT_DEVICES
    if args.devices:
        keys = [k.strip() for k in args.devices.split(",") if k.strip()]
        by_key = {d["key"]: d for d in DEFAULT_DEVICES}
        specs = [by_key.get(k, {"key": k, "name": k, "role": "desktop_pet", "room": "", "capabilities": {}}) for k in keys]
    async with httpx.AsyncClient(base_url=server, timeout=10) as client:
        if args.code and len(specs) > 1:
            print("配对码为一次性使用：多设备模拟请使用 --admin-token 自动为每台设备生成配对码", file=sys.stderr)
            return 2
        if not args.code and not args.admin_token:
            print("需要 --code 或 --admin-token", file=sys.stderr)
            return 2
        devices = []
        for spec in specs:
            code = args.code
            if not code:
                r = await client.post("/api/v1/admin/pairing-codes", json={"ttl_sec": 600}, headers={"X-Admin-Token": args.admin_token})
                r.raise_for_status()
                code = r.json()["code"]
            d = await pair_device(client, code, spec)
            devices.append(d)
            print(f"paired {spec['key']} -> device_id={d['device_id']}")
        stop_event = asyncio.Event()
        tasks = [asyncio.create_task(device_loop(server, d, auto_ack=args.ack, duration=args.duration, stop_event=stop_event)) for d in devices]
        try:
            await asyncio.gather(*tasks)
        except asyncio.CancelledError:
            pass
    return 0


def main() -> int:
    p = argparse.ArgumentParser(description="xiaoqi-core 模拟设备客户端")
    p.add_argument("--server", default="http://127.0.0.1:8787")
    p.add_argument("--admin-token", default="")
    p.add_argument("--code", default="")
    p.add_argument("--devices", default="deskpet_01,phone_01,speaker_01")
    p.add_argument("--ack", choices=["ack", "snooze", "none"], default="ack", help="收到通知后自动回执方式")
    p.add_argument("--duration", type=float, default=30, help="运行秒数，0=一直运行")
    args = p.parse_args()
    try:
        return asyncio.run(main_async(args))
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    raise SystemExit(main())
