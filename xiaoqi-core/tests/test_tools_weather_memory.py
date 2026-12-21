from __future__ import annotations

from xiaoqi_core.providers import SearchResult
from xiaoqi_core.timeutil import iso_utc


class FakeUsageProvider:
    def __init__(self, clock):
        self.clock = clock
        self.calls = 0
        self.fail = False
        self.last_query = ""
        self.verification = "verified"

    async def search(self, query, *, freshness=None, vertical=None, timeout=None):
        self.calls += 1
        self.last_query = query
        now = self.clock.now_ms()
        if self.fail:
            return SearchResult(ok=False, error="provider_timeout", message="timeout", provider="qwen-test", model="qwen-plus")
        return SearchResult(
            ok=True,
            summary=f"检索摘要：{query[:20]}",
            data={"summary": "ok"},
            sources=[{"title": "来源标题", "url": "https://example.com/a", "site_name": "示例来源"}],
            retrieved_at=iso_utc(now),
            data_time=iso_utc(now),
            verification_status=self.verification,
            model="qwen-plus",
            usage={"input_tokens": 100, "output_tokens": 50, "total_tokens": 150},
            search_count=2,
            provider="qwen-test",
        )


def test_weather_query_context_cache_and_refresh(paired_env):
    env = paired_env
    assert env.patch("/api/v1/devices/me", {"default_city": "上海"}, device="deskpet_01").status_code == 200
    r = env.tool("deskpet_01", "get_weather", {})
    assert r["ok"] is True, r
    w = r["result"]
    assert w["city"] == "上海" and w["when"] == "today"
    assert w["cached"] is False and w["verification_status"] == "verified"
    assert w["source"] and w["source_url"].startswith("https://")
    assert w["retrieved_at"] and w["data_time"] and w["expires_at"]
    assert w.get("mock") is True
    assert env.provider.calls == 1

    # 10 分钟内命中缓存
    r2 = env.tool("deskpet_01", "get_weather", {})
    assert r2["ok"] is True and r2["result"]["cached"] is True
    assert env.provider.calls == 1

    # 上下文追问：明天呢 / 北京呢 / 下午会下雨吗（由模型补全参数）
    r3 = env.tool("deskpet_01", "get_weather", {"when": "tomorrow"})
    assert r3["ok"] is True and r3["result"]["when"] == "tomorrow"
    assert r3["result"]["cached"] is False
    assert env.provider.calls == 2

    r4 = env.tool("deskpet_01", "get_weather", {"city": "北京", "when": "tomorrow", "need": "rain"})
    assert r4["ok"] is True and r4["result"]["city"] == "北京"
    assert "北京" in env.provider.last_query and "明天" in env.provider.last_query
    assert env.provider.calls == 3

    r5 = env.tool("deskpet_01", "get_weather", {"need": "umbrella"})
    assert r5["ok"] is True and r5["result"]["cached"] is False
    assert env.provider.calls == 4

    # 超过 10 分钟重新获取
    env.advance_ms(600_001, wait=0)
    r6 = env.tool("deskpet_01", "get_weather", {})
    assert r6["ok"] is True and r6["result"]["cached"] is False
    assert env.provider.calls == 5

    # 主动刷新
    r7 = env.tool("deskpet_01", "get_weather", {"refresh": True})
    assert r7["ok"] is True and r7["result"]["cached"] is False
    assert env.provider.calls == 6


def test_weather_need_city_and_stale_cache_degradation(paired_env):
    env = paired_env
    r = env.tool("deskpet_01", "get_weather", {})
    assert r["ok"] is False and r["error"] == "need_city"
    env.patch("/api/v1/devices/me", {"default_city": "上海"}, device="deskpet_01")

    env.provider.fail = True
    r = env.tool("deskpet_01", "get_weather", {})
    assert r["ok"] is False and r["error"] == "provider_unavailable"
    env.provider.fail = False
    r = env.tool("deskpet_01", "get_weather", {})
    assert r["ok"] is True and r["result"]["cached"] is False
    first_expires = r["result"]["expires_at"]

    env.advance_ms(600_001, wait=0)
    env.provider.fail = True
    r = env.tool("deskpet_01", "get_weather", {})
    assert r["ok"] is True, r
    assert r["result"]["cached"] is True
    assert r["result"]["verification_status"] == "stale_cache"
    assert r["result"]["expires_at"] == first_expires

    # 强制刷新且失败：仍返回过期缓存
    r = env.tool("deskpet_01", "get_weather", {"refresh": True})
    assert r["ok"] is True and r["result"]["verification_status"] == "stale_cache"


def test_search_information_cache_ttls_and_privacy(paired_env):
    env = paired_env
    r = env.tool("deskpet_01", "search_information", {"query": "今天有什么科技新闻"})
    assert r["ok"] is True, r
    s = r["result"]
    assert s["cached"] is False and s["verification_status"] == "verified"
    assert s["source"] and s["source_url"] and s["retrieved_at"] and s["expires_at"]
    assert env.provider.calls == 1
    # 新闻缓存 5 分钟
    assert env.tool("deskpet_01", "search_information", {"query": "今天有什么科技新闻"})["result"]["cached"] is True
    assert env.provider.calls == 1
    env.advance_ms(300_001, wait=0)
    assert env.tool("deskpet_01", "search_information", {"query": "今天有什么科技新闻"})["result"]["cached"] is False
    assert env.provider.calls == 2
    # 稳定资料缓存更长
    assert env.tool("deskpet_01", "search_information", {"query": "Python是什么"})["ok"] is True
    assert env.provider.calls == 3
    env.advance_ms(3_600_000, wait=0)
    r = env.tool("deskpet_01", "search_information", {"query": "Python是什么"})
    assert r["result"]["cached"] is True and env.provider.calls == 3
    # 动态行情短缓存
    assert env.tool("deskpet_01", "search_information", {"query": "美元兑人民币汇率"})["ok"] is True
    assert env.provider.calls == 4
    env.advance_ms(61_000, wait=0)
    assert env.tool("deskpet_01", "search_information", {"query": "美元兑人民币汇率"})["result"]["cached"] is False
    assert env.provider.calls == 5
    # 搜索请求只包含公开 query，不包含个人记忆内容
    env.tool("deskpet_01", "save_memory", {"content": "用户喜欢上海小笼包", "type": "PREFERENCE"})
    env.tool("deskpet_01", "search_information", {"query": "上海有哪些博物馆"})
    assert env.provider.last_query == "上海有哪些博物馆"
    assert "小笼包" not in env.provider.last_query


def test_no_source_data_rejected(paired_env):
    env = paired_env
    env.patch("/api/v1/devices/me", {"default_city": "上海"}, device="deskpet_01")
    fake = FakeUsageProvider(env.clock)
    fake.verification = "unverified"
    env.container.tools.provider = fake
    r = env.tool("deskpet_01", "get_weather", {})
    assert r["ok"] is False and r["error"] == "insufficient_data"
    r = env.tool("deskpet_01", "search_information", {"query": "某个无来源问题"})
    assert r["ok"] is False and r["error"] == "insufficient_data"


def test_memory_sync_search_save_sensitive_tombstone(paired_env):
    env = paired_env
    r = env.post("/api/v1/memories/sync", {
        "memories": [
            {"id": "m1", "content": "用户喜欢喝美式咖啡", "type": "PREFERENCE", "updated_at": env.clock.now_ms()},
            {"id": "m2", "content": "正在做 DeskPet 桌面宠物项目", "type": "PROJECT", "updated_at": env.clock.now_ms()},
            {"id": "m3", "content": "我的密码是 123456", "type": "EXPLICIT_MEMORY", "updated_at": env.clock.now_ms()},
        ],
        "profile": {"name": "小七用户", "city": "上海"},
    }, device="deskpet_01")
    assert r.status_code == 200, r.text
    assert r.json()["created"] == 2 and r.json()["skipped"] == 1

    r = env.tool("deskpet_01", "search_memory", {"query": "喜欢什么"})
    assert r["ok"] is True
    hits = r["result"]["hits"]
    assert any("美式咖啡" in h["content"] for h in hits)
    assert r["result"]["source"] == "personal_memory"

    r = env.tool("deskpet_01", "search_memory", {"query": "DeskPet 项目"})
    assert any("DeskPet" in h["content"] for h in r["result"]["hits"])

    r = env.tool("deskpet_01", "search_memory", {})
    assert r["result"]["count"] == 2
    assert r["result"]["profile"]["city"] == "上海"

    r = env.tool("deskpet_01", "save_memory", {"content": "用户喜欢蓝色", "type": "PREFERENCE"})
    assert r["ok"] is True and r["result"]["status"] == "created"
    r2 = env.tool("deskpet_01", "save_memory", {"content": "用户喜欢蓝色", "type": "PREFERENCE"})
    assert r2["ok"] is True and r2["result"]["status"] == "duplicate"
    r3 = env.tool("deskpet_01", "save_memory", {"content": "银行卡密码是 888888"})
    assert r3["ok"] is False and r3["error"] == "sensitive_rejected"

    # 墓碑同步后不可检索、不可复活
    r = env.post("/api/v1/memories/sync", {"memories": [{"id": "m1", "content": "用户喜欢喝美式咖啡", "status": "DELETED", "deleted_at": env.clock.now_ms()}]}, device="deskpet_01")
    assert r.status_code == 200
    r = env.tool("deskpet_01", "search_memory", {"query": "美式咖啡"})
    assert r["result"]["hits"] == []
    r = env.tool("deskpet_01", "save_memory", {"content": "用户喜欢喝美式咖啡"})
    assert r["ok"] is False and r["error"] == "blocked_tombstone"

    # 记忆查询未触发公网搜索
    assert env.provider.calls == 0
    # REST 检索接口
    r = env.get("/api/v1/memories/search?q=蓝色", "deskpet_01")
    assert r.status_code == 200 and r.json()["count"] >= 1


def test_invalid_tool_arguments_are_structured_errors(paired_env):
    env = paired_env
    cases = [
        ("create_task", {}, "missing_title"),
        ("create_task", {"title": "明天早上七点叫我"}, "invalid_time"),
        ("create_task", {"title": "自然语言时间", "trigger_time": "明天早上七点"}, "invalid_time"),
        ("get_weather", {}, "need_city"),
        ("search_information", {}, "missing_query"),
        ("search_information", {"query": "x", "freshness": "century"}, "invalid_freshness"),
        ("save_memory", {"content": "   "}, "invalid_content"),
        ("get_datetime", {"timezone": "Mars/Olympus"}, "invalid_timezone"),
        ("calculate_date", {"operation": "add"}, "missing_days"),
        ("calculate_date", {"operation": "diff"}, "missing_target_date"),
        ("cancel_task", {}, "missing_task_id"),
        ("update_task", {"task_id": "no-such-task", "title": "x"}, "task_not_found"),
        ("snooze_task", {}, "no_active_alarm"),
        ("stop_alarm", {}, "no_active_alarm"),
    ]
    for name, args, expected in cases:
        r = env.tool("deskpet_01", name, args)
        assert r["ok"] is False, (name, args, r)
        assert r["error"] == expected, (name, args, r)
        assert r["duration_ms"] >= 0

    r = env.post("/api/v1/tools/execute", {"name": "get_datetime", "arguments": ["not", "object"]}, device="deskpet_01")
    assert r.status_code == 422 and r.json()["error"] == "invalid_arguments"
    rows = env.container.db.query("SELECT ok, error FROM tool_calls WHERE ok=0")
    assert len(rows) >= len(cases)


def test_search_provider_usage_recorded_and_realtime_usage(paired_env):
    env = paired_env
    env.patch("/api/v1/devices/me", {"default_city": "上海"}, device="deskpet_01")
    fake = FakeUsageProvider(env.clock)
    env.container.tools.provider = fake
    r = env.tool("deskpet_01", "get_weather", {})
    assert r["ok"] is True
    # 缓存命中不重复计费
    r = env.tool("deskpet_01", "get_weather", {})
    assert r["result"]["cached"] is True
    usage = env.admin_get("/api/v1/admin/usage").json()["usage"]
    search_items = [i for i in usage["items"] if i["source"] == "search"]
    assert len(search_items) == 1
    assert search_items[0]["model"] == "qwen-plus"
    assert search_items[0]["total_tokens"] == 150
    assert search_items[0]["search_count"] == 2
    assert search_items[0]["cost_status"] == "UNKNOWN"

    # 设备上报实时模型用量
    r = env.post("/api/v1/usage", {
        "model": "qwen3.8-omni-flash-realtime", "input_tokens": 1200, "output_tokens": 300,
        "total_tokens": 1500, "cost_est_cny": 0.0123, "cost_status": "ESTIMATED", "session_id": "s1", "turns": 2,
    }, device="deskpet_01")
    assert r.status_code == 200 and r.json()["ok"] is True
    r = env.post("/api/v1/usage", {"model": "mock-voice", "total_tokens": 999}, device="deskpet_01")
    assert r.json().get("ignored") is True
    usage = env.admin_get("/api/v1/admin/usage").json()["usage"]
    rt = [i for i in usage["items"] if i["source"] == "realtime"]
    assert len(rt) == 1 and rt[0]["total_tokens"] == 1500
    assert abs(rt[0]["estimated_cost_cny"] - 0.0123) < 1e-9
    assert usage["totals"]["total_tokens"] == 1650


def test_mock_calls_not_counted_as_real_usage(paired_env):
    env = paired_env
    env.patch("/api/v1/devices/me", {"default_city": "上海"}, device="deskpet_01")
    r = env.tool("deskpet_01", "get_weather", {})
    assert r["ok"] is True
    usage = env.admin_get("/api/v1/admin/usage").json()["usage"]
    assert usage["items"] == []
    assert usage["totals"]["total_tokens"] == 0
