from __future__ import annotations

import json
import time

from fastapi.testclient import TestClient

from conftest import ADMIN_TOKEN, DeviceWS, make_settings, open_ws
from xiaoqi_core.main import Container, create_app


def _p95(values: list[float]) -> float:
    s = sorted(values)
    return s[min(len(s) - 1, int((len(s) - 1) * 0.95))]


def test_tool_manifest_is_compact(paired_env):
    env = paired_env
    r = env.get("/api/v1/tools", "deskpet_01")
    assert r.status_code == 200
    tools = r.json()["tools"]
    names = {t["function"]["name"] for t in tools}
    expected = {
        "get_datetime", "calculate_date", "create_task", "update_task", "cancel_task", "list_tasks",
        "snooze_task", "stop_alarm", "get_weather", "search_information", "search_memory", "save_memory",
    }
    assert names == expected
    raw = json.dumps(tools, ensure_ascii=False)
    assert len(raw) < 6000, f"tool schema too large: {len(raw)} chars"
    for t in tools:
        assert t["type"] == "function"
        assert t["function"]["description"]


def test_create_task_latency_p95(paired_env):
    env = paired_env
    wall: list[float] = []
    server: list[float] = []
    for i in range(30):
        t0 = time.perf_counter()
        r = env.tool("deskpet_01", "create_task", {"title": f"压测任务{i}", "in_minutes": 10 + i})
        wall.append((time.perf_counter() - t0) * 1000)
        assert r["ok"] is True
        server.append(float(r["duration_ms"]))
    metrics = env.admin_get("/api/v1/admin/metrics").json()["metrics"]
    ct = metrics["create_task_ms"]
    assert ct["n"] >= 30
    assert ct["p95"] < 100, ct
    assert _p95(server) < 100
    assert _p95(wall) < 500  # 含 TestClient/HTTP 开销的本机端到端
    print(f"\ncreate_task server p50={ct['p50']}ms p95={ct['p95']}ms max={ct['max']}ms n={ct['n']}; wall p95={_p95(wall):.2f}ms")


def test_cached_weather_latency_p95(paired_env):
    env = paired_env
    env.patch("/api/v1/devices/me", {"default_city": "上海"}, device="deskpet_01")
    assert env.tool("deskpet_01", "get_weather", {})["ok"] is True
    wall: list[float] = []
    server: list[float] = []
    for _ in range(20):
        t0 = time.perf_counter()
        r = env.tool("deskpet_01", "get_weather", {})
        wall.append((time.perf_counter() - t0) * 1000)
        assert r["ok"] is True and r["result"]["cached"] is True
        server.append(float(r["duration_ms"]))
    metrics = env.admin_get("/api/v1/admin/metrics").json()["metrics"]
    wc = metrics["weather_cached_ms"]
    assert wc["n"] >= 20
    assert wc["p95"] < 200, wc
    assert _p95(wall) < 200
    print(f"\nweather cached server p50={wc['p50']}ms p95={wc['p95']}ms max={wc['max']}ms n={wc['n']}; wall p95={_p95(wall):.2f}ms")


def test_real_clock_scheduler_and_delivery_latency(tmp_path):
    settings = make_settings(tmp_path, scheduler_tick_sec=0.05)
    container = Container(settings)  # 真实 Clock
    app = create_app(container)
    with TestClient(app) as client:
        r = client.post("/api/v1/admin/pairing-codes", json={}, headers={"X-Admin-Token": ADMIN_TOKEN})
        code = r.json()["code"]
        r = client.post("/api/v1/devices/pair", json={"pairing_code": code, "name": "桌宠", "role": "desktop_pet", "room": "书房"})
        dev = r.json()
        headers = {"Authorization": f"Bearer {dev['device_token']}", "X-Device-Id": dev["device_id"]}
        ctx = client.websocket_connect("/ws/device", headers=headers)
        ws = ctx.__enter__()
        dws = DeviceWS(ws, ctx)
        dws.expect("hello")
        dws.wait_state_sync()
        t0 = time.time()
        r = client.post("/api/v1/tools/execute", json={"name": "create_task", "arguments": {"title": "实时调度", "task_type": "ALARM", "in_seconds": 1}}, headers=headers)
        assert r.status_code == 200 and r.json()["ok"] is True, r.text
        result = r.json()["result"]
        scheduled_ms = result["next_trigger_at"]
        ntf = dws.expect("notification", timeout=4.0)
        received_ms = int(time.time() * 1000)
        lag = received_ms - scheduled_ms
        assert ntf["data"]["title"] == "实时调度"
        assert lag < 1000, f"scheduler/delivery lag {lag}ms"
        dws.send_json({"type": "ack", "data": {"trigger_id": ntf["data"]["trigger_id"], "status": "acknowledged"}})
        dws.expect("ack.result")
        metrics = client.get("/api/v1/admin/metrics", headers={"X-Admin-Token": ADMIN_TOKEN}).json()["metrics"]
        assert metrics["schedule_lag_ms"]["n"] >= 1
        assert metrics["schedule_lag_ms"]["p95"] < 1000, metrics["schedule_lag_ms"]
        assert metrics["delivery_latency_ms"]["n"] >= 1
        assert metrics["delivery_latency_ms"]["p95"] < 500, metrics["delivery_latency_ms"]
        print(f"\nreal clock: expected->received lag={lag}ms; metrics schedule={metrics['schedule_lag_ms']} delivery={metrics['delivery_latency_ms']}")
        dws.close()


def test_admin_list_endpoints_and_cache_clear(paired_env):
    env = paired_env
    env.create_task("deskpet_01", title="管理页任务", in_minutes=15)
    for path in (
        "/api/v1/admin/devices", "/api/v1/admin/tasks", "/api/v1/admin/triggers", "/api/v1/admin/deliveries",
        "/api/v1/admin/preplans", "/api/v1/admin/tool-calls", "/api/v1/admin/usage", "/api/v1/admin/metrics",
        "/api/v1/admin/overview",
    ):
        r = env.admin_get(path)
        assert r.status_code == 200, (path, r.text)
    r = env.post("/api/v1/admin/cache/clear", {}, headers=env.admin_headers)
    assert r.status_code == 200
    # 管理员新建/修改/取消任务
    r = env.post("/api/v1/admin/tasks", {"title": "管理员创建", "in_minutes": 30}, headers=env.admin_headers)
    assert r.status_code == 200, r.text
    tid = r.json()["id"]
    r = env.client.patch(f"/api/v1/admin/tasks/{tid}", json={"title": "管理员修改"}, headers=env.admin_headers)
    assert r.status_code == 200 and r.json()["title"] == "管理员修改"
    r = env.client.delete(f"/api/v1/admin/tasks/{tid}", headers=env.admin_headers)
    assert r.status_code == 200 and r.json()["status"] == "cancelled"
