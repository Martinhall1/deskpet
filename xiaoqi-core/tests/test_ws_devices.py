from __future__ import annotations

import time

from conftest import ADMIN_TOKEN, open_ws
from xiaoqi_core.security import hash_token
from xiaoqi_core.timeutil import parse_datetime_ms


def test_pairing_flow_and_invalid_codes(env):
    c = env.client
    r = c.post("/api/v1/devices/pair", json={"name": "x"})
    assert r.status_code == 422 and r.json()["error"] == "missing_pairing_code"
    r = c.post("/api/v1/devices/pair", json={"pairing_code": "WRONG123", "name": "x"})
    assert r.status_code == 401 and r.json()["error"] == "invalid_pairing_code"

    # 过期配对码
    r = c.post("/api/v1/admin/pairing-codes", json={"ttl_sec": 30}, headers=env.admin_headers)
    code = r.json()["code"]
    env.clock.advance_ms(31_000)
    r = c.post("/api/v1/devices/pair", json={"pairing_code": code, "name": "过期"})
    assert r.status_code == 401 and r.json()["error"] == "pairing_code_expired"

    # 正常配对 + 一次性使用
    r = c.post("/api/v1/admin/pairing-codes", json={"ttl_sec": 300}, headers=env.admin_headers)
    code = r.json()["code"]
    r = c.post("/api/v1/devices/pair", json={"pairing_code": code, "name": "桌宠", "role": "desktop_pet", "room": "书房", "capabilities": {"speaker": True}})
    assert r.status_code == 200, r.text
    data = r.json()
    assert data["device_id"] and data["device_token"]
    assert data["household_id"] == "local-household"
    row = env.container.db.query_one("SELECT token_hash FROM devices WHERE id=?", (data["device_id"],))
    assert row["token_hash"] == hash_token(data["device_token"])
    assert row["token_hash"] != data["device_token"]
    r = c.post("/api/v1/devices/pair", json={"pairing_code": code, "name": "重复使用"})
    assert r.status_code == 401 and r.json()["error"] == "pairing_code_used"

    # 指定已存在 device_id 冲突
    r = c.post("/api/v1/admin/pairing-codes", json={"ttl_sec": 300}, headers=env.admin_headers)
    code2 = r.json()["code"]
    r = c.post("/api/v1/devices/pair", json={"pairing_code": code2, "device_id": data["device_id"], "name": "冲突"})
    assert r.status_code == 409 and r.json()["error"] == "device_exists"


def test_auth_and_cross_household_denied(paired_env):
    env = paired_env
    c = env.client
    # 无凭证 / 错误凭证
    assert c.get("/api/v1/devices/me").status_code == 401
    bad = {"Authorization": "Bearer wrong", "X-Device-Id": env.devices["deskpet_01"]["device_id"]}
    assert c.get("/api/v1/devices/me", headers=bad).status_code == 401

    # 创建另一个家庭/用户与设备
    now = env.clock.now_ms()
    with env.container.db.tx() as conn:
        conn.execute("INSERT INTO users(id,name,created_at) VALUES('other-user','别人',?)", (now,))
        conn.execute("INSERT INTO households(id,name,created_at) VALUES('other-home','别人家',?)", (now,))
        conn.execute("INSERT INTO household_members(household_id,user_id,role,created_at) VALUES('other-home','other-user','owner',?)", (now,))
    pc = env.container.devices.create_pairing_code(ttl_sec=300, household_id="other-home", user_id="other-user")
    r = c.post("/api/v1/devices/pair", json={"pairing_code": pc["code"], "name": "别人手机", "role": "mobile_app", "room": "卧室"})
    assert r.status_code == 200
    other = r.json()
    env.devices["other_phone"] = {"key": "other_phone", **other}

    # 各自只能看到本家庭设备
    r = env.get("/api/v1/devices", "other_phone").json()
    assert [d["id"] for d in r["devices"]] == [other["device_id"]]
    r = env.get("/api/v1/devices", "deskpet_01").json()
    assert other["device_id"] not in [d["id"] for d in r["devices"]]

    # 跨家庭任务不可见、不可改、不可取消、不可确认
    task = env.create_task("deskpet_01", title="我的闹钟", task_type="ALARM", in_seconds=30)
    r = env.get("/api/v1/tasks", "other_phone").json()
    assert r["tasks"] == []
    r = env.patch(f"/api/v1/tasks/{task['id']}", {"title": "篡改"}, device="other_phone")
    assert r.status_code == 403 and r.json()["error"] == "forbidden"
    r = c.delete(f"/api/v1/tasks/{task['id']}", headers=env.headers("other_phone"))
    assert r.status_code == 403
    tr = env.container.db.query_one("SELECT id FROM trigger_instances WHERE task_id=?", (task["id"],))
    env.advance_ms(30_000, wait=0.25)
    r = env.post(f"/api/v1/triggers/{tr['id']}/ack", {"status": "acknowledged"}, device="other_phone")
    assert r.status_code == 403 and r.json()["error"] == "forbidden"

    # 不能把任务投递到别人家设备
    res = env.tool("deskpet_01", "create_task", {
        "title": "越权目标", "in_minutes": 5, "delivery_policy": "specific_device", "target_devices": [other["device_id"]],
    })
    assert res["ok"] is False and res["error"] == "forbidden_target"

    # 管理接口认证
    assert c.get("/api/v1/admin/overview").status_code == 401
    assert c.get("/api/v1/admin/overview", headers={"X-Admin-Token": "wrong"}).status_code == 401
    assert c.post("/api/v1/admin/login", json={"token": "wrong"}).status_code == 401
    assert c.post("/api/v1/admin/login", json={"token": ADMIN_TOKEN}).status_code == 200
    assert c.get("/api/v1/admin/overview", headers=env.admin_headers).status_code == 200


def test_ws_heartbeat_capabilities_and_reconnect(paired_env):
    env = paired_env
    ws = open_ws(env, "deskpet_01")
    ws.send_json({"type": "heartbeat", "data": {"default_city": "上海", "reminder_volume": 85, "capabilities": {"microphone": True, "speaker": True, "display": True, "touch": True}, "battery": 88}})
    ack = ws.expect("heartbeat.ack")
    assert ack["data"]["online"] is True
    me = env.get("/api/v1/devices/me", "deskpet_01").json()["device"]
    assert me["online"] is True
    assert me["default_city"] == "上海"
    assert me["reminder_volume"] == 85
    assert me["capabilities"]["touch"] is True

    r = env.patch("/api/v1/devices/me", {"room": "主卧", "default_city": "北京"}, device="deskpet_01")
    assert r.status_code == 200 and r.json()["device"]["room"] == "主卧"
    assert r.json()["device"]["default_city"] == "北京"
    # 回归：Android ServerClient.patchMeAsync 会上报 capabilities/app_version/reminder_volume
    r = env.patch(
        "/api/v1/devices/me",
        {"capabilities": {"speaker": True, "local_backup": True}, "app_version": "p4-1.0", "reminder_volume": 60},
        device="deskpet_01",
    )
    assert r.status_code == 200
    upd = r.json()["device"]
    assert upd["capabilities"]["local_backup"] is True and upd["capabilities"]["speaker"] is True
    assert upd["app_version"] == "p4-1.0" and upd["reminder_volume"] == 60

    ws.send_json({"type": "ping", "data": {}})
    pong = ws.expect("pong")
    assert pong["data"]["server_time"] == env.clock.now_ms()

    ws.close()
    time.sleep(0.15)
    me = env.get("/api/v1/devices/me", "deskpet_01").json()["device"]
    assert me["online"] is False

    # 重连 + state.request
    ws2 = open_ws(env, "deskpet_01")
    ws2.send_json({"type": "state.request", "data": {}})
    sync = ws2.expect("state.sync")
    assert sync["data"]["ok"] is True
    assert sync["data"]["timezone"] == "Asia/Shanghai"
    assert isinstance(sync["data"]["tasks"], list)
    ws2.close()


def test_admin_broadcast_and_delivery_receipt(paired_env):
    env = paired_env
    pet = open_ws(env, "deskpet_01")
    phone = open_ws(env, "phone_01")
    try:
        r = env.post("/api/v1/admin/broadcast", {"message": "测试广播"}, headers=env.admin_headers)
        assert r.status_code == 200 and r.json()["online"] == 2
        for ws in (pet, phone):
            msg = ws.expect("broadcast.test")
            assert msg["data"]["message"] == "测试广播"

        res = env.create_task("deskpet_01", title="回执测试", task_type="ALARM", in_seconds=10, delivery_policy="all_devices")
        tr = pet.expect("alarm.preplan")["data"]["trigger_id"]
        phone.expect("alarm.preplan")
        env.advance_ms(10_000, wait=0.25)
        pet.expect("notification")
        phone.expect("notification")
        phone.send_json({"type": "delivery.receipt", "data": {"trigger_id": tr, "status": "failed", "error": "speaker_busy"}})
        time.sleep(0.1)
        row = env.container.db.query_one(
            "SELECT status,last_error FROM notification_deliveries WHERE trigger_id=? AND device_id=?",
            (tr, env.devices["phone_01"]["device_id"]),
        )
        assert row["status"] == "failed" and row["last_error"] == "speaker_busy"
        phone.send_json({"type": "delivery.receipt", "data": {"trigger_id": tr, "status": "played"}})
        time.sleep(0.1)
        row = env.container.db.query_one(
            "SELECT status FROM notification_deliveries WHERE trigger_id=? AND device_id=?",
            (tr, env.devices["phone_01"]["device_id"]),
        )
        assert row["status"] == "played"
        phone.send_json({"type": "ack", "data": {"trigger_id": tr, "status": "acknowledged"}})
        phone.expect("ack.result")
        pet.expect("notification.stop")
        assert env.container.db.query_one(
            "SELECT status FROM notification_deliveries WHERE trigger_id=? AND device_id=?",
            (tr, env.devices["phone_01"]["device_id"]),
        )["status"] == "acked"
    finally:
        pet.close()
        phone.close()


def test_health_and_admin_page(env):
    r = env.client.get("/healthz")
    assert r.status_code == 200 and r.json()["status"] == "ok"
    assert r.json()["qwen_configured"] is False
    r = env.client.get("/admin")
    assert r.status_code == 200 and "小七核心服务" in r.text
    r = env.admin_get("/api/v1/admin/overview")
    assert r.status_code == 200
    data = r.json()
    assert data["server"]["timezone"] == "Asia/Shanghai"
    assert data["server"]["provider"] == "MockSearchProvider"
    assert "metrics" in data and "usage" in data
