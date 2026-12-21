from __future__ import annotations

import time

from fastapi.testclient import TestClient

from conftest import make_settings, open_ws
from xiaoqi_core.clock import FakeClock
from xiaoqi_core.main import Container, create_app
from xiaoqi_core.providers import MockSearchProvider
from xiaoqi_core.timeutil import iso_local, parse_datetime_ms


def _ms(s: str) -> int:
    v = parse_datetime_ms(s, "Asia/Shanghai")
    assert v is not None
    return v


def _trigger(env, trigger_id: str) -> dict:
    return dict(env.container.db.query_one("SELECT * FROM trigger_instances WHERE id=?", (trigger_id,)))


def _deliveries(env, trigger_id: str) -> list[dict]:
    rows = env.container.db.query("SELECT * FROM notification_deliveries WHERE trigger_id=?", (trigger_id,))
    return [dict(r) for r in rows]


def test_one_time_alarm_create_fire_ack(paired_env):
    env = paired_env
    ws = open_ws(env, "deskpet_01")
    try:
        res = env.create_task(
            "deskpet_01", title="起床", content="该起床啦", task_type="ALARM",
            trigger_time="2026-12-21T09:01:00+08:00",
        )
        assert res["status"] == "active"
        assert res["next_trigger_at"] == _ms("2026-12-21T09:01:00+08:00")
        assert res["target_devices"] == [env.devices["deskpet_01"]["device_id"]]
        assert res["targets_online"] == [env.devices["deskpet_01"]["device_id"]]
        assert res["duplicate"] is False
        task_id = res["id"]
        preplan = ws.expect("alarm.preplan")
        trigger_id = preplan["data"]["trigger_id"]
        assert preplan["data"]["trigger_at"] == _ms("2026-12-21T09:01:00+08:00")
        assert preplan["data"]["task_id"] == task_id

        env.advance_ms(60_000, wait=0.25)
        ntf = ws.expect("notification")
        assert ntf["data"]["trigger_id"] == trigger_id
        assert ntf["data"]["title"] == "起床"
        assert ntf["data"]["content"] == "该起床啦"
        tr = _trigger(env, trigger_id)
        assert tr["status"] == "dispatched"
        assert tr["fired_at"] == _ms("2026-12-21T09:01:00+08:00")
        ds = _deliveries(env, trigger_id)
        assert len(ds) == 1 and ds[0]["status"] == "sent"

        ws.send_json({"type": "delivery.receipt", "data": {"trigger_id": trigger_id, "status": "played"}})
        ws.send_json({"type": "ack", "data": {"trigger_id": trigger_id, "status": "acknowledged"}})
        ack = ws.expect("ack.result")
        assert ack["data"]["ok"] is True and ack["data"]["status"] == "acknowledged"
        assert _trigger(env, trigger_id)["status"] == "acknowledged"
        task = env.get("/api/v1/tasks?status=all", "deskpet_01").json()["tasks"][0]
        assert task["id"] == task_id and task["status"] == "completed"
        # 重复确认幂等
        ws.send_json({"type": "ack", "data": {"trigger_id": trigger_id, "status": "acknowledged"}})
        ack2 = ws.expect("ack.result")
        assert ack2["data"]["already"] is True
    finally:
        ws.close()


def test_timer_broadcast_and_ack_stops_other_devices(paired_env):
    env = paired_env
    sockets = {k: open_ws(env, k) for k in ("deskpet_01", "phone_01", "speaker_01")}
    try:
        res = env.create_task(
            "deskpet_01", title="关火", task_type="TIMER", in_seconds=30,
            delivery_policy="all_devices",
        )
        assert res["trigger_time"] == env.clock.now_ms() + 30_000
        for k, ws in sockets.items():
            pp = ws.expect("alarm.preplan")
            trigger_id = pp["data"]["trigger_id"]
        env.advance_ms(30_000, wait=0.25)
        for k, ws in sockets.items():
            ntf = ws.expect("notification")
            assert ntf["data"]["trigger_id"] == trigger_id
            assert ntf["data"]["task_type"] == "TIMER"

        sockets["phone_01"].send_json({"type": "ack", "data": {"trigger_id": trigger_id, "status": "acknowledged"}})
        ack = sockets["phone_01"].expect("ack.result")
        assert ack["data"]["ok"] is True
        assert set(ack["data"]["stopped_devices"]) == {
            env.devices["deskpet_01"]["device_id"], env.devices["speaker_01"]["device_id"]
        }
        for k in ("deskpet_01", "speaker_01"):
            stop = sockets[k].expect("notification.stop")
            assert stop["data"]["trigger_id"] == trigger_id
            assert stop["data"]["reason"] == "acked_by_other"
        sockets["phone_01"].no_message("notification.stop", timeout=0.25)
        ds = {d["device_id"]: d for d in _deliveries(env, trigger_id)}
        assert ds[env.devices["phone_01"]["device_id"]]["status"] == "acked"
        assert ds[env.devices["deskpet_01"]["device_id"]]["status"] == "stopped"
        assert ds[env.devices["speaker_01"]["device_id"]]["status"] == "stopped"
        assert _trigger(env, trigger_id)["status"] == "acknowledged"
    finally:
        for ws in sockets.values():
            ws.close()


def test_recurring_ack_does_not_cancel_future(paired_env):
    env = paired_env
    ws = open_ws(env, "deskpet_01")
    try:
        res = env.create_task(
            "deskpet_01", title="每天吃药", task_type="RECURRING", repeat_rule="daily",
            trigger_time="2026-12-21T09:00:10+08:00",
        )
        task_id = res["id"]
        pp = ws.expect("alarm.preplan")
        tr1 = pp["data"]["trigger_id"]
        env.advance_ms(10_000, wait=0.25)
        ntf = ws.expect("notification")
        assert ntf["data"]["trigger_id"] == tr1
        ws.send_json({"type": "ack", "data": {"trigger_id": tr1, "status": "acknowledged"}})
        ws.expect("ack.result")
        # 确认本次实例后任务仍 active，下一次为明天同一时间
        r = env.get("/api/v1/tasks", "deskpet_01").json()
        task = [t for t in r["tasks"] if t["id"] == task_id][0]
        assert task["status"] == "active"
        assert task["next_trigger_at"] == _ms("2026-12-22T09:00:10+08:00")
        assert task["last_trigger_at"] == _ms("2026-12-21T09:00:10+08:00")
        # 第二天继续触发（新的 trigger_id）
        ws.expect("alarm.preplan")
        env.advance_ms(86_400_000, wait=0.3)
        ntf2 = ws.expect("notification")
        assert ntf2["data"]["trigger_id"] != tr1
        assert ntf2["data"]["title"] == "每天吃药"
        ws.send_json({"type": "ack", "data": {"trigger_id": ntf2["data"]["trigger_id"], "status": "acknowledged"}})
        ws.expect("ack.result")
        rows = env.container.db.query("SELECT * FROM trigger_instances WHERE task_id=?", (task_id,))
        assert len(rows) >= 2
        assert sum(1 for r in rows if r["status"] == "acknowledged") == 2
    finally:
        ws.close()


def test_update_task_invalidates_old_preplan(paired_env):
    env = paired_env
    ws = open_ws(env, "deskpet_01")
    try:
        res = env.create_task(
            "deskpet_01", title="开会", task_type="REMINDER",
            trigger_time="2026-12-21T09:10:00+08:00",
        )
        task_id = res["id"]
        old_trigger = ws.expect("alarm.preplan")["data"]["trigger_id"]
        upd = env.tool("deskpet_01", "update_task", {
            "task_id": task_id, "title": "开会（改）", "trigger_time": "2026-12-21T09:20:00+08:00",
        })
        assert upd["ok"] is True, upd
        assert upd["result"]["title"] == "开会（改）"
        assert upd["result"]["version"] == 2
        cancel = ws.expect("alarm.preplan.cancel")
        assert cancel["data"]["trigger_id"] == old_trigger
        new_preplan = ws.expect("alarm.preplan")
        new_trigger = new_preplan["data"]["trigger_id"]
        assert new_trigger != old_trigger
        assert new_preplan["data"]["trigger_at"] == _ms("2026-12-21T09:20:00+08:00")
        old_pp = env.container.db.query_one("SELECT * FROM preplans WHERE trigger_id=?", (old_trigger,))
        assert old_pp["status"] == "invalidated"
        assert _trigger(env, old_trigger)["status"] == "cancelled"
        # 旧时间不再触发
        env.advance_ms(10 * 60_000, wait=0.25)
        ws.no_message("notification", timeout=0.25)
        # 新时间触发
        env.advance_ms(10 * 60_000, wait=0.3)
        ntf = ws.expect("notification")
        assert ntf["data"]["trigger_id"] == new_trigger
        assert ntf["data"]["title"] == "开会（改）"
    finally:
        ws.close()


def test_update_offline_device_preplan_records_undelivered(paired_env):
    env = paired_env
    ws = open_ws(env, "deskpet_01")
    try:
        res = env.create_task("deskpet_01", title="吃药", trigger_time="2026-12-21T09:10:00+08:00")
        task_id = res["id"]
        old_trigger = ws.expect("alarm.preplan")["data"]["trigger_id"]
        ws.close()
        time.sleep(0.15)
        upd = env.tool("deskpet_01", "update_task", {"task_id": task_id, "in_minutes": 30})
        assert upd["ok"] is True
        pp = env.container.db.query_one("SELECT * FROM preplans WHERE trigger_id=?", (old_trigger,))
        assert pp["status"] == "undelivered"
        assert pp["invalidated_at"] is not None
    finally:
        pass


def test_cancel_task_and_bulk_confirm(paired_env):
    env = paired_env
    ws = open_ws(env, "deskpet_01")
    try:
        res = env.create_task("deskpet_01", title="任务A", trigger_time="2026-12-21T09:05:00+08:00")
        task_a = res["id"]
        tr_a = ws.expect("alarm.preplan")["data"]["trigger_id"]
        cancel = env.tool("deskpet_01", "cancel_task", {"task_id": task_a})
        assert cancel["ok"] is True and cancel["result"]["status"] == "cancelled"
        cancel_msg = ws.expect("alarm.preplan.cancel")
        assert cancel_msg["data"]["trigger_id"] == tr_a
        assert env.container.db.query_one("SELECT status FROM preplans WHERE trigger_id=?", (tr_a,))["status"] == "invalidated"
        assert _trigger(env, tr_a)["status"] == "cancelled"

        b = env.create_task("deskpet_01", title="任务B", trigger_time="2026-12-21T09:06:00+08:00")
        c = env.create_task("deskpet_01", title="任务C", trigger_time="2026-12-21T09:07:00+08:00")
        ws.expect("alarm.preplan")
        ws.expect("alarm.preplan")
        no_confirm = env.tool("deskpet_01", "cancel_task", {"task_id": "all"})
        assert no_confirm["ok"] is False and no_confirm["error"] == "confirmation_required"
        ok = env.tool("deskpet_01", "cancel_task", {"task_id": "all", "confirm": True})
        assert ok["ok"] is True and ok["result"]["cancelled"] == 2
        for tid in (b["id"], c["id"]):
            row = env.container.db.query_one("SELECT status FROM tasks WHERE id=?", (tid,))
            assert row["status"] == "cancelled"

        # 响铃中取消任务 → 通知设备停止
        d = env.create_task("deskpet_01", title="响铃中取消", trigger_time="2026-12-21T09:00:10+08:00")
        tr_d = ws.expect("alarm.preplan")["data"]["trigger_id"]
        env.advance_ms(10_000, wait=0.25)
        ws.expect("notification")
        env.tool("deskpet_01", "cancel_task", {"task_id": d["id"]})
        stop = ws.expect("notification.stop")
        assert stop["data"]["trigger_id"] == tr_d
        assert stop["data"]["reason"] == "task_cancelled"
        assert _trigger(env, tr_d)["status"] == "stopped"
    finally:
        ws.close()


def test_snooze_stops_others_and_reschedules(paired_env):
    env = paired_env
    ws_pet = open_ws(env, "deskpet_01")
    ws_phone = open_ws(env, "phone_01")
    try:
        res = env.create_task(
            "deskpet_01", title="起床", task_type="ALARM", in_seconds=30, delivery_policy="all_devices",
        )
        tr = ws_pet.expect("alarm.preplan")["data"]["trigger_id"]
        ws_phone.expect("alarm.preplan")
        env.advance_ms(30_000, wait=0.25)
        ws_pet.expect("notification")
        ws_phone.expect("notification")
        ws_phone.send_json({"type": "ack", "data": {"trigger_id": tr, "status": "snoozed", "minutes": 5}})
        ack = ws_phone.expect("ack.result")
        assert ack["data"]["ok"] is True
        assert ack["data"]["minutes"] == 5
        assert ack["data"]["snooze_task"]["task_type"] == "ALARM"
        snooze_trigger_time = ack["data"]["trigger_time"]
        assert snooze_trigger_time == env.clock.now_ms() + 5 * 60_000
        stop = ws_pet.expect("notification.stop")
        assert stop["data"]["reason"] == "snoozed_by_other"
        assert _trigger(env, tr)["status"] == "snoozed"
        # 新贪睡任务下发备用计划
        pp = ws_phone.expect("alarm.preplan")
        snooze_trigger_id = pp["data"]["trigger_id"]
        assert snooze_trigger_id != tr
        # 5 分钟后再次响铃，两个设备都收到
        env.advance_ms(5 * 60_000, wait=0.3)
        ntf_pet = ws_pet.expect("notification")
        ntf_phone = ws_phone.expect("notification")
        assert ntf_pet["data"]["trigger_id"] == snooze_trigger_id
        assert ntf_phone["data"]["trigger_id"] == snooze_trigger_id
        ws_pet.send_json({"type": "ack", "data": {"trigger_id": snooze_trigger_id, "status": "acknowledged"}})
        ws_pet.expect("ack.result")
        ws_phone.expect("notification.stop")
        # 重复贪睡请求幂等
        ws_phone.send_json({"type": "ack", "data": {"trigger_id": tr, "status": "snoozed", "minutes": 5}})
        again = ws_phone.expect("ack.result")
        assert again["data"]["duplicate"] is True
    finally:
        ws_pet.close()
        ws_phone.close()


def test_offline_device_gets_pending_on_reconnect_and_expired(paired_env):
    env = paired_env
    pet = open_ws(env, "deskpet_01")
    try:
        # 目标设备 phone_01 离线
        res = env.create_task(
            "deskpet_01", title="带伞提醒", task_type="REMINDER", in_seconds=30,
            delivery_policy="specific_device", target_devices=[env.devices["phone_01"]["device_id"]],
        )
        assert res["targets_online"] == []
        assert res["warning"] == "target_offline"
        tr = env.container.db.query_one(
            "SELECT * FROM trigger_instances WHERE task_id=? ORDER BY scheduled_for DESC LIMIT 1", (res["id"],)
        )
        env.advance_ms(30_000, wait=0.25)
        pet.no_message("notification", timeout=0.2)  # specific_device 不回退到其他设备
        d = _deliveries(env, tr["id"])
        assert len(d) == 1 and d[0]["status"] == "offline"
        assert _trigger(env, tr["id"])["status"] == "dispatched"

        # 手机重连后补发一次
        phone = open_ws(env, "phone_01")
        pending = [m for m in phone.seen if m["type"] == "notification"]
        assert len(pending) == 1
        assert pending[0]["data"]["trigger_id"] == tr["id"]
        assert pending[0]["data"]["title"] == "带伞提醒"
        phone.send_json({"type": "ack", "data": {"trigger_id": tr["id"], "status": "acknowledged"}})
        phone.expect("ack.result")
        assert _trigger(env, tr["id"])["status"] == "acknowledged"
        phone.close()

        # 过期补发：离线超过有效期后不再补发
        res2 = env.create_task(
            "deskpet_01", title="过期提醒", task_type="REMINDER", in_seconds=30,
            delivery_policy="specific_device", target_devices=[env.devices["phone_01"]["device_id"]],
        )
        tr2 = env.container.db.query_one(
            "SELECT * FROM trigger_instances WHERE task_id=? ORDER BY scheduled_for DESC LIMIT 1", (res2["id"],)
        )
        env.advance_ms(30_000, wait=0.25)
        env.advance_ms(3600_000 + 1000, wait=0.05)
        phone2 = open_ws(env, "phone_01")
        assert [m for m in phone2.seen if m["type"] == "notification"] == []
        row = env.container.db.query_one("SELECT status FROM notification_deliveries WHERE trigger_id=?", (tr2["id"],))
        assert row["status"] == "undelivered"
        phone2.close()
    finally:
        pet.close()


def test_creator_offline_still_schedules_with_fallback(paired_env):
    env = paired_env
    phone = open_ws(env, "phone_01")
    try:
        # 创建端 deskpet_01 的 WS 不在线，但通过 REST 调用工具创建任务
        res = env.create_task("deskpet_01", title="起床", task_type="ALARM", in_seconds=30)
        assert res["warning"] == "target_offline"
        assert res["target_devices"] == [env.devices["deskpet_01"]["device_id"]]
        tr = env.container.db.query_one(
            "SELECT * FROM trigger_instances WHERE task_id=? ORDER BY scheduled_for DESC LIMIT 1", (res["id"],)
        )
        env.advance_ms(30_000, wait=0.3)
        # 目标离线 → 回退到其他在线授权设备 phone_01
        ntf = phone.expect("notification")
        assert ntf["data"]["trigger_id"] == tr["id"]
        assert ntf["data"].get("fallback") is True
        phone.send_json({"type": "ack", "data": {"trigger_id": tr["id"], "status": "acknowledged"}})
        ack = phone.expect("ack.result")
        assert ack["data"]["ok"] is True
        assert _trigger(env, tr["id"])["status"] == "acknowledged"
    finally:
        phone.close()


def test_expired_trigger_not_delivered(paired_env):
    env = paired_env
    ws = open_ws(env, "deskpet_01")
    try:
        res = env.create_task("deskpet_01", title="过期闹钟", task_type="ALARM", in_seconds=30)
        tr = ws.expect("alarm.preplan")["data"]["trigger_id"]
        # 一次性跳过 30 秒 + 20 分钟（超过 10 分钟有效期）
        env.advance_ms(30_000 + 20 * 60_000, wait=0.3)
        ws.no_message("notification", timeout=0.3)
        assert _trigger(env, tr)["status"] == "expired"
        row = env.container.db.query_one("SELECT status FROM tasks WHERE id=?", (res["id"],))
        assert row["status"] == "completed"
        assert _deliveries(env, tr) == []
        # 设备按本地备用计划响铃后补发确认：接受并记录，不报错
        ws.send_json({"type": "ack", "data": {"trigger_id": tr, "status": "acknowledged"}})
        ack = ws.expect("ack.result")
        assert ack["data"]["ok"] is True and ack["data"].get("late_ack") is True
        d = _deliveries(env, tr)
        assert len(d) == 1 and d[0]["status"] == "acked"
    finally:
        ws.close()


def test_idempotent_create_and_duplicate_dispatch_protection(paired_env):
    env = paired_env
    ws = open_ws(env, "deskpet_01")
    try:
        args = {"title": "重复请求", "task_type": "REMINDER", "trigger_time": "2026-12-21T09:30:00+08:00"}
        r1 = env.create_task("deskpet_01", **args)
        r2 = env.create_task("deskpet_01", **args)
        assert r1["id"] == r2["id"]
        assert r2["duplicate"] is True
        count = env.container.db.query_one("SELECT COUNT(*) AS n FROM tasks WHERE title='重复请求'")["n"]
        assert count == 1
        tr = ws.expect("alarm.preplan")["data"]["trigger_id"]
        # 不同参数创建新任务
        r3 = env.create_task("deskpet_01", title="重复请求", task_type="REMINDER", trigger_time="2026-12-21T09:31:00+08:00")
        assert r3["id"] != r1["id"]
        ws.expect("alarm.preplan")

        env.advance_ms(30 * 60_000, wait=0.3)
        ntf = ws.expect("notification")
        assert ntf["data"]["trigger_id"] == tr
        fired_at = _trigger(env, tr)["fired_at"]
        # 模拟调度器在推进任务状态前崩溃：把任务重置回到期状态，再次调度不能重复投递
        with env.container.db.tx() as c:
            c.execute("UPDATE tasks SET status='active', next_trigger_at=? WHERE id=?", (_ms("2026-12-21T09:30:00+08:00"), r1["id"]))
        env.tick_wait(0.2)
        ws.no_message("notification", timeout=0.25)
        assert _trigger(env, tr)["fired_at"] == fired_at
        d = _deliveries(env, tr)
        assert len(d) == 1 and d[0]["attempts"] == 1
        row = env.container.db.query_one("SELECT status, next_trigger_at FROM tasks WHERE id=?", (r1["id"],))
        assert row["status"] == "completed" and row["next_trigger_at"] is None
    finally:
        ws.close()


def test_service_restart_persists_and_continues(tmp_path):
    from conftest import ADMIN_TOKEN, DeviceWS
    settings = make_settings(tmp_path)
    clock = FakeClock(_ms("2026-12-21T09:00:00+08:00"))
    provider1 = MockSearchProvider(clock, settings)
    container1 = Container(settings, clock=clock, provider=provider1)
    app1 = create_app(container1)
    headers: dict = {}
    with TestClient(app1) as c1:
        r = c1.post("/api/v1/admin/pairing-codes", json={}, headers={"X-Admin-Token": ADMIN_TOKEN})
        assert r.status_code == 200, r.text
        code = r.json()["code"]
        r = c1.post("/api/v1/devices/pair", json={"pairing_code": code, "name": "桌宠", "role": "desktop_pet", "room": "书房"})
        assert r.status_code == 200, r.text
        dev = r.json()
        headers = {"Authorization": f"Bearer {dev['device_token']}", "X-Device-Id": dev["device_id"]}
        r = c1.post(
            "/api/v1/tools/execute",
            json={"name": "create_task", "arguments": {"title": "重启后继续", "task_type": "ALARM", "in_seconds": 60}},
            headers=headers,
        )
        assert r.status_code == 200 and r.json()["ok"] is True, r.text
        task_id = r.json()["result"]["id"]
        tr_row = container1.db.query_one("SELECT id FROM trigger_instances WHERE task_id=?", (task_id,))
        assert tr_row is not None
        tr = tr_row["id"]
    # 第一个服务已关闭（scheduler 停止、DB 关闭）；启动第二个独立实例
    provider2 = MockSearchProvider(clock, settings)
    container2 = Container(settings, clock=clock, provider=provider2)
    app2 = create_app(container2)
    with TestClient(app2) as c2:
        r = c2.get("/api/v1/tasks?status=active", headers=headers)
        assert r.status_code == 200
        assert any(t["id"] == task_id for t in r.json()["tasks"])
        ctx = c2.websocket_connect("/ws/device", headers=headers)
        ws2 = ctx.__enter__()
        dws = DeviceWS(ws2, ctx)
        dws.expect("hello")
        sync = dws.wait_state_sync()
        assert any(p["trigger_id"] == tr for p in sync["data"]["active_preplans"])
        clock.advance_ms(60_000)
        time.sleep(0.3)
        ntf = dws.expect("notification")
        assert ntf["data"]["trigger_id"] == tr
        assert ntf["data"]["title"] == "重启后继续"
        dws.send_json({"type": "ack", "data": {"trigger_id": tr, "status": "acknowledged"}})
        ack = dws.expect("ack.result")
        assert ack["data"]["ok"] is True
        dws.close()


def test_unsupported_types_and_invalid_args(paired_env):
    env = paired_env
    r = env.tool("deskpet_01", "create_task", {"title": "条件任务", "task_type": "CONDITION", "in_minutes": 5})
    assert r["ok"] is False and r["error"] == "unsupported_task_type"
    r = env.tool("deskpet_01", "create_task", {"title": "x", "in_minutes": 5, "repeat_rule": "yearly"})
    assert r["ok"] is False and r["error"] == "invalid_repeat_rule"
    r = env.tool("deskpet_01", "create_task", {"title": "x", "trigger_time": "2020-01-01T00:00:00+08:00"})
    assert r["ok"] is False and r["error"] == "trigger_time_in_past"
    r = env.tool("deskpet_01", "create_task", {"title": "x", "in_minutes": 5, "delivery_policy": "specific_device", "target_devices": ["not-exist"]})
    assert r["ok"] is False and r["error"] == "forbidden_target"
    r = env.tool("deskpet_01", "create_task", {"title": "x", "in_minutes": 5, "delivery_policy": "device_group", "device_group": "不存在房间"})
    assert r["ok"] is False and r["error"] == "no_target_devices"
    r = env.tool("deskpet_01", "update_task", {})
    assert r["ok"] is False and r["error"] == "missing_task_id"
    r = env.tool("deskpet_01", "list_tasks", {"date": "bogus-date"})
    assert r["ok"] is False and r["error"] == "invalid_date"
    r = env.tool("deskpet_01", "nope", {})
    assert r["ok"] is False and r["error"] == "unknown_tool"
