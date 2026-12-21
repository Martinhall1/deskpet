from __future__ import annotations

import pathlib
import sys
import time

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent.parent))

import pytest
from fastapi.testclient import TestClient

from xiaoqi_core.clock import FakeClock
from xiaoqi_core.config import Settings
from xiaoqi_core.main import Container, create_app
from xiaoqi_core.providers import MockSearchProvider
from xiaoqi_core.timeutil import parse_datetime_ms

ADMIN_TOKEN = "test-admin-token"
START_MS = parse_datetime_ms("2026-12-21T09:00:00+08:00")  # 2026-12-21 是星期一

DEVICE_SPECS = {
    "deskpet_01": {"name": "桌宠小七", "role": "desktop_pet", "room": "书房", "capabilities": {"microphone": True, "speaker": True, "display": True, "expression": True, "touch": True}},
    "phone_01": {"name": "主力手机", "role": "mobile_app", "room": "卧室", "capabilities": {"microphone": True, "speaker": True, "display": True}},
    "speaker_01": {"name": "客厅音箱", "role": "smart_speaker", "room": "客厅", "capabilities": {"speaker": True, "play_audio": True, "speak": True}},
}


def make_settings(tmp_path: pathlib.Path, **overrides) -> Settings:
    s = Settings(
        db_path=str(tmp_path / "xiaoqi.db"),
        data_dir=str(tmp_path),
        admin_token=ADMIN_TOKEN,
        timezone="Asia/Shanghai",
        scheduler_tick_sec=0.02,
        preplan_lead_sec=86400,
        alarm_grace_sec=600,
        reminder_grace_sec=3600,
        provider_mode="mock",
        qwen_api_key="",
        qwen_search_model="qwen-plus",
    )
    for k, v in overrides.items():
        setattr(s, k, v)
    return s


class Env:
    def __init__(self, container: Container, client: TestClient, clock: FakeClock, provider: MockSearchProvider):
        self.container = container
        self.client = client
        self.clock = clock
        self.provider = provider
        self.admin_headers = {"X-Admin-Token": ADMIN_TOKEN}
        self.devices: dict[str, dict] = {}

    # ---- 设备 ----
    def pair(self, key: str, spec: dict | None = None) -> dict:
        spec = spec or DEVICE_SPECS[key]
        r = self.client.post("/api/v1/admin/pairing-codes", json={"ttl_sec": 600}, headers=self.admin_headers)
        assert r.status_code == 200, r.text
        code = r.json()["code"]
        payload = {"pairing_code": code, "name": spec["name"], "role": spec["role"], "room": spec["room"], "capabilities": spec["capabilities"], "app_version": "test-1.0"}
        r = self.client.post("/api/v1/devices/pair", json=payload)
        assert r.status_code == 200, r.text
        data = r.json()
        data["key"] = key
        self.devices[key] = data
        return data

    def pair_all(self) -> dict[str, dict]:
        for key in ("deskpet_01", "phone_01", "speaker_01"):
            self.pair(key)
        return self.devices

    def headers(self, device: dict | str) -> dict:
        d = self.devices[device] if isinstance(device, str) else device
        return {"Authorization": f"Bearer {d['device_token']}", "X-Device-Id": d["device_id"]}

    def ws_headers(self, device: dict | str) -> dict:
        return self.headers(device)

    def connect_ws(self, device: dict | str):
        d = self.devices[device] if isinstance(device, str) else device
        return self.client.websocket_connect("/ws/device", headers=self.ws_headers(d))

    # ---- API 辅助 ----
    def tool(self, device: dict | str, name: str, arguments: dict | None = None) -> dict:
        r = self.client.post("/api/v1/tools/execute", json={"name": name, "arguments": arguments or {}}, headers=self.headers(device))
        assert r.status_code == 200, r.text
        return r.json()

    def create_task(self, device: dict | str, **args) -> dict:
        res = self.tool(device, "create_task", args)
        assert res.get("ok") is True, res
        return res["result"]

    def get(self, path: str, device: dict | str | None = None, **kwargs):
        headers = self.headers(device) if device is not None else {}
        headers.update(kwargs.pop("headers", {}))
        return self.client.get(path, headers=headers, **kwargs)

    def post(self, path: str, body=None, device: dict | str | None = None, **kwargs):
        headers = self.headers(device) if device is not None else {}
        headers.update(kwargs.pop("headers", {}))
        return self.client.post(path, json=body or {}, headers=headers, **kwargs)

    def patch(self, path: str, body=None, device: dict | str | None = None):
        headers = self.headers(device) if device is not None else {}
        return self.client.patch(path, json=body or {}, headers=headers)

    def admin_get(self, path: str):
        return self.client.get(path, headers=self.admin_headers)

    # ---- 时钟与调度 ----
    def advance_ms(self, ms: int, wait: float = 0.18) -> None:
        self.clock.advance_ms(ms)
        if wait > 0:
            time.sleep(wait)

    def tick_wait(self, wait: float = 0.18) -> None:
        time.sleep(wait)


def drain_ws(ws) -> tuple[dict, dict]:
    """读取连接建立后的 hello 与 state.sync（TestClient 同步阻塞）。"""
    first = ws.receive_json()
    assert first["type"] == "hello", first
    second = ws.receive_json()
    assert second["type"] == "state.sync", second
    return first, second


class DeviceWS:
    """后台线程读取 WS 消息，测试里可按类型带超时等待，避免阻塞挂死。"""

    def __init__(self, ws, ctx=None):
        import queue
        import threading

        self.ws = ws
        self._ctx = ctx
        self.q: "queue.Queue[dict]" = queue.Queue()
        self.seen: list[dict] = []
        self.buffer: list[dict] = []
        self._stop = False
        self._thread = threading.Thread(target=self._reader, daemon=True)
        self._thread.start()

    def _reader(self) -> None:
        try:
            while not self._stop:
                msg = self.ws.receive_json()
                self.seen.append(msg)
                self.q.put(msg)
        except Exception:
            return

    def _pull(self, timeout: float) -> dict:
        try:
            msg = self.q.get(timeout=max(0.001, timeout))
        except Exception:
            raise AssertionError(f"timeout; seen={[m.get('type') for m in self.seen]}")
        self.buffer.append(msg)
        return msg

    def expect(self, mtype: str, timeout: float = 3.0) -> dict:
        deadline = time.time() + timeout
        for i, m in enumerate(self.buffer):
            if m.get("type") == mtype:
                return self.buffer.pop(i)
        while True:
            remaining = deadline - time.time()
            if remaining <= 0:
                raise AssertionError(f"timeout waiting for {mtype}; seen={[m.get('type') for m in self.seen]}")
            m = self._pull(remaining)
            if m.get("type") == mtype:
                self.buffer.remove(m)
                return m

    def no_message(self, mtype: str, timeout: float = 0.35) -> None:
        for m in self.buffer:
            if m.get("type") == mtype:
                raise AssertionError(f"unexpected message {mtype}: {m}")
        deadline = time.time() + timeout
        while True:
            remaining = deadline - time.time()
            if remaining <= 0:
                return
            try:
                m = self.q.get(timeout=remaining)
            except Exception:
                return
            self.buffer.append(m)
            if m.get("type") == mtype:
                raise AssertionError(f"unexpected message {mtype}: {m}")

    def wait_state_sync(self, timeout: float = 3.0) -> dict:
        deadline = time.time() + timeout
        for i, m in enumerate(self.buffer):
            if m.get("type") == "state.sync":
                return self.buffer.pop(i)
        while True:
            remaining = deadline - time.time()
            if remaining <= 0:
                raise AssertionError(f"no state.sync; seen={[m.get('type') for m in self.seen]}")
            m = self._pull(remaining)
            if m.get("type") == "state.sync":
                self.buffer.remove(m)
                return m

    def send_json(self, payload: dict) -> None:
        self.ws.send_json(payload)

    def close(self) -> None:
        self._stop = True
        try:
            self.ws.close()
        except Exception:
            pass
        if self._ctx is not None:
            try:
                self._ctx.__exit__(None, None, None)
            except Exception:
                pass


def open_ws(env: "Env", device) -> DeviceWS:
    ctx = env.connect_ws(device)
    ws = ctx.__enter__()
    dws = DeviceWS(ws, ctx)
    dws.expect("hello")
    # 连接后可能先补发离线期间的通知，再发送 state.sync
    dws.wait_state_sync()
    return dws


@pytest.fixture
def env(tmp_path):
    settings = make_settings(tmp_path)
    clock = FakeClock(START_MS)
    provider = MockSearchProvider(clock, settings)
    container = Container(settings, clock=clock, provider=provider)
    app = create_app(container)
    with TestClient(app) as client:
        yield Env(container, client, clock, provider)


@pytest.fixture
def paired_env(env):
    env.pair_all()
    return env
