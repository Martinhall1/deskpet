from __future__ import annotations

from xiaoqi_core.timeutil import (
    compute_next_occurrence,
    next_occurrence_from,
    parse_datetime_ms,
    resolve_date,
)

TZ = "Asia/Shanghai"


def _ms(s: str) -> int:
    v = parse_datetime_ms(s, TZ)
    assert v is not None
    return v


def test_get_datetime_deterministic(paired_env):
    res = paired_env.tool("deskpet_01", "get_datetime", {})
    assert res["ok"] is True
    r = res["result"]
    assert r["date"] == "2026-12-21"
    assert r["weekday"] == 1
    assert r["weekday_cn"] == "星期一"
    assert r["time"] == "09:00:00"
    assert r["timezone"] == "Asia/Shanghai"
    assert r["iso"] == "2026-12-21T09:00:00+08:00"
    assert r["unix_ms"] == parse_datetime_ms("2026-12-21T09:00:00+08:00", TZ)


def test_calculate_date_operations(paired_env):
    def calc(**args):
        res = paired_env.tool("deskpet_01", "calculate_date", args)
        return res

    cases = [
        ({"operation": "resolve", "expression": "today"}, "2026-12-21", 1),
        ({"operation": "resolve", "expression": "tomorrow"}, "2026-12-22", 2),
        ({"operation": "resolve", "expression": "day_after_tomorrow"}, "2026-12-23", 3),
        ({"operation": "resolve", "expression": "next_monday"}, "2026-12-28", 1),
        ({"operation": "resolve", "expression": "month_end"}, "2026-12-31", 4),
        ({"operation": "resolve", "expression": "明天"}, "2026-12-22", 2),
    ]
    for args, iso, wd in cases:
        res = calc(**args)
        assert res["ok"] is True, res
        assert res["result"]["date"] == iso, args
        assert res["result"]["weekday"] == wd

    res = calc(operation="add", date="2026-12-31", days=1)
    assert res["ok"] and res["result"]["date"] == "2027-01-01"
    res = calc(operation="diff", date="2026-12-21", target_date="2027-01-01")
    assert res["ok"] and res["result"]["days"] == 11
    res = calc(operation="countdown", target_date="2027-01-01")
    assert res["ok"] and res["result"]["days"] == 11
    res = calc(operation="resolve", expression="not-a-date")
    assert res["ok"] is False and res["error"] == "invalid_date"


def test_cross_day_month_year_recurrence():
    # 跨年 daily
    base = _ms("2026-12-31T23:30:00+08:00")
    nxt = compute_next_occurrence(base, {"type": "daily"}, TZ, base + 60_000)
    assert nxt == _ms("2027-01-01T23:30:00+08:00")

    # 跨月 monthly:31（2027 非闰年 2 月 28 天）
    base = _ms("2027-01-31T08:00:00+08:00")
    n1 = compute_next_occurrence(base, {"type": "monthly", "day": 31}, TZ, _ms("2027-01-31T09:00:00+08:00"))
    assert n1 == _ms("2027-02-28T08:00:00+08:00")
    n2 = compute_next_occurrence(base, {"type": "monthly", "day": 31}, TZ, n1)
    assert n2 == _ms("2027-03-31T08:00:00+08:00")

    # 跨年 monthly
    base = _ms("2026-12-31T07:00:00+08:00")
    assert compute_next_occurrence(base, "monthly:31", TZ, _ms("2026-12-31T08:00:00+08:00")) == _ms("2027-01-31T07:00:00+08:00")

    # 周一到周五 vs 周末：2026-12-25 周五
    fri = _ms("2026-12-25T07:00:00+08:00")
    sat = _ms("2026-12-26T08:00:00+08:00")
    assert compute_next_occurrence(fri, "weekdays", TZ, sat) == _ms("2026-12-28T07:00:00+08:00")  # 周一
    assert compute_next_occurrence(fri, "weekends", TZ, sat) == _ms("2026-12-27T07:00:00+08:00")  # 周日

    # weekly:mon,wed
    mon = _ms("2026-12-21T07:00:00+08:00")
    assert compute_next_occurrence(mon, "weekly:mon,wed", TZ, _ms("2026-12-21T08:00:00+08:00")) == _ms("2026-12-23T07:00:00+08:00")

    # interval
    assert compute_next_occurrence(mon, "interval:60", TZ, mon + 61_000) == mon + 120_000


def test_recurring_creation_with_past_base_rolls_to_next():
    now = _ms("2026-12-21T09:00:00+08:00")
    base = _ms("2026-12-21T07:00:00+08:00")
    assert next_occurrence_from(base, "daily", TZ, now) == _ms("2026-12-22T07:00:00+08:00")
    # 未来基准时间保持原样
    future = _ms("2026-12-22T07:00:00+08:00")
    assert next_occurrence_from(future, "daily", TZ, now) == future


def test_resolve_date_ambiguous_and_weekday():
    now = _ms("2026-12-21T09:00:00+08:00")
    r = resolve_date("下周一", TZ, now)
    assert r is not None and r.iso == "2026-12-28"
    r = resolve_date("下周三", TZ, now)
    assert r is not None and r.iso == "2026-12-30"
    assert resolve_date("bogus", TZ, now) is None
