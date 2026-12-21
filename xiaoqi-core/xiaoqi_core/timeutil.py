from __future__ import annotations

import calendar
import re
from dataclasses import dataclass
from datetime import date, datetime, timedelta, timezone
from zoneinfo import ZoneInfo

WEEKDAY_CN = ["星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日"]
WEEKDAY_EN = ["monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday"]
_WEEKDAY_ALIASES = {
    "mon": 1, "monday": 1, "周一": 1, "星期一": 1,
    "tue": 2, "tues": 2, "tuesday": 2, "周二": 2, "星期二": 2,
    "wed": 3, "wednesday": 3, "周三": 3, "星期三": 3,
    "thu": 4, "thur": 4, "thurs": 4, "thursday": 4, "周四": 4, "星期四": 4,
    "fri": 5, "friday": 5, "周五": 5, "星期五": 5,
    "sat": 6, "saturday": 6, "周六": 6, "星期六": 6,
    "sun": 7, "sunday": 7, "周日": 7, "星期日": 7, "星期天": 7, "周天": 7,
}


def get_tz(name: str = "Asia/Shanghai") -> ZoneInfo:
    try:
        return ZoneInfo(name)
    except Exception:
        return ZoneInfo("Asia/Shanghai")


def ms_to_dt(ms: int, tz_name: str = "Asia/Shanghai") -> datetime:
    return datetime.fromtimestamp(ms / 1000.0, tz=timezone.utc).astimezone(get_tz(tz_name))


def dt_to_ms(dt: datetime) -> int:
    return int(round(dt.timestamp() * 1000))


def iso_local(ms: int | None, tz_name: str = "Asia/Shanghai") -> str | None:
    if ms is None:
        return None
    return ms_to_dt(ms, tz_name).isoformat(timespec="seconds")


def iso_utc(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000.0, tz=timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def weekday_cn(ms: int, tz_name: str = "Asia/Shanghai") -> str:
    return WEEKDAY_CN[ms_to_dt(ms, tz_name).isoweekday() - 1]


def parse_datetime_ms(value, tz_name: str = "Asia/Shanghai") -> int | None:
    """解析触发时间：支持 UTC 毫秒、ISO8601（带或不带时区）、YYYY-MM-DD HH:MM。"""
    if value is None or value == "":
        return None
    tz = get_tz(tz_name)
    if isinstance(value, bool):
        return None
    if isinstance(value, (int, float)):
        # 10 位按秒、13 位按毫秒
        v = int(value)
        if abs(v) < 10_000_000_000:
            return v * 1000
        return v
    text = str(value).strip()
    if not text:
        return None
    if re.fullmatch(r"-?\d{10,16}", text):
        v = int(text)
        return v * 1000 if abs(v) < 10_000_000_000 else v
    normalized = text.replace("Z", "+00:00").replace("z", "+00:00")
    normalized = normalized.replace("年", "-").replace("月", "-").replace("日", " ").replace("/", "-").strip()
    normalized = re.sub(r"\s+", " ", normalized)
    try:
        dt = datetime.fromisoformat(normalized)
    except ValueError:
        for fmt in ("%Y-%m-%d %H:%M:%S", "%Y-%m-%d %H:%M", "%Y-%m-%d"):
            try:
                dt = datetime.strptime(normalized, fmt)
                break
            except ValueError:
                dt = None  # type: ignore[assignment]
        if dt is None:
            return None
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=tz)
    return dt_to_ms(dt)


def normalize_repeat_rule(raw) -> dict:
    """归一化周期规则。支持字符串或 dict：
    daily / weekdays（周一到周五，不是法定工作日） / weekends / weekly:mon,wed / monthly:15 / interval:秒
    """
    if raw is None or raw == "":
        return {}
    if isinstance(raw, dict):
        t = str(raw.get("type") or raw.get("kind") or "").strip().lower()
        if not t or t in ("none", "once", "single"):
            return {}
        rule = dict(raw)
        rule["type"] = t
        if "days" in rule:
            rule["days"] = sorted({_parse_weekday(d) for d in rule["days"] if _parse_weekday(d)})
        return rule
    text = str(raw).strip().lower()
    if not text or text in ("none", "once", "single", "不重复"):
        return {}
    if text in ("daily", "每天", "每日"):
        return {"type": "daily"}
    if text in ("weekdays", "工作日", "周一到周五", "weekday"):
        # 明确是周一到周五，不混用法定工作日
        return {"type": "weekdays"}
    if text in ("weekends", "周末"):
        return {"type": "weekends"}
    if text.startswith("weekly"):
        rest = text.split(":", 1)[1] if ":" in text else ""
        days = sorted({_parse_weekday(x) for x in re.split(r"[,\s]+", rest) if _parse_weekday(x)})
        return {"type": "weekly", "days": days or [1]}
    if text.startswith("monthly"):
        rest = text.split(":", 1)[1] if ":" in text else "1"
        try:
            day = int(re.sub(r"[^0-9]", "", rest) or "1")
        except ValueError:
            day = 1
        return {"type": "monthly", "day": max(1, min(31, day))}
    if text.startswith("interval"):
        rest = text.split(":", 1)[1] if ":" in text else "0"
        try:
            seconds = int(re.sub(r"[^0-9]", "", rest) or "0")
        except ValueError:
            seconds = 0
        return {"type": "interval", "seconds": seconds} if seconds > 0 else {}
    return {}


def _parse_weekday(value) -> int | None:
    if isinstance(value, int):
        return value if 1 <= value <= 7 else None
    text = str(value).strip().lower()
    if text.isdigit():
        n = int(text)
        return n if 1 <= n <= 7 else None
    return _WEEKDAY_ALIASES.get(text)


def _at_local_time(base_dt: datetime, d: date, tz: ZoneInfo) -> datetime:
    return datetime(d.year, d.month, d.day, base_dt.hour, base_dt.minute, base_dt.second, base_dt.microsecond, tzinfo=tz)


def compute_next_occurrence(
    base_ms: int,
    rule: dict | str | None,
    tz_name: str,
    after_ms: int,
) -> int | None:
    """计算严格晚于 after_ms 的下一次触发时间（毫秒）。无规则返回 None。"""
    norm = normalize_repeat_rule(rule)
    if not norm:
        return None
    tz = get_tz(tz_name)
    base_dt = ms_to_dt(base_ms, tz_name)
    base_utc = base_dt.astimezone(timezone.utc)
    kind = norm.get("type")
    if kind == "interval":
        seconds = int(norm.get("seconds") or 0)
        if seconds <= 0:
            return None
        if base_ms > after_ms:
            return base_ms
        k = (after_ms - base_ms) // (seconds * 1000) + 1
        return base_ms + k * seconds * 1000
    if base_ms > after_ms:
        # 首次触发仍在未来
        return base_ms
    after_local = ms_to_dt(after_ms, tz_name)
    if kind == "daily":
        candidate_date = after_local.date()
        for _ in range(400):
            cand = _at_local_time(base_dt, candidate_date, tz)
            if dt_to_ms(cand) > after_ms:
                return dt_to_ms(cand)
            candidate_date += timedelta(days=1)
        return None
    if kind in ("weekdays", "weekends", "weekly"):
        if kind == "weekdays":
            days = {1, 2, 3, 4, 5}
        elif kind == "weekends":
            days = {6, 7}
        else:
            days = set(norm.get("days") or [base_dt.isoweekday()])
        if not days:
            return None
        candidate_date = after_local.date()
        for _ in range(800):
            if candidate_date.isoweekday() in days:
                cand = _at_local_time(base_dt, candidate_date, tz)
                if dt_to_ms(cand) > after_ms:
                    return dt_to_ms(cand)
            candidate_date += timedelta(days=1)
        return None
    if kind == "monthly":
        target_day = int(norm.get("day") or base_dt.day)
        year, month = after_local.year, after_local.month
        for _ in range(240):
            last = calendar.monthrange(year, month)[1]
            day = min(max(1, target_day), last)
            cand = _at_local_time(base_dt, date(year, month, day), tz)
            if dt_to_ms(cand) > after_ms:
                return dt_to_ms(cand)
            month += 1
            if month > 12:
                month = 1
                year += 1
        return None
    return None


def next_occurrence_from(base_ms: int, rule, tz_name: str, after_ms: int) -> int | None:
    """任务创建/更新时计算首次触发：
    - 无重复规则：返回 base_ms（由调用方校验不能是过去时间）
    - 有重复规则：取 >= after 的下一次；若 base_ms 在未来则就是 base_ms
    """
    norm = normalize_repeat_rule(rule)
    if not norm:
        return base_ms
    if base_ms > after_ms:
        return base_ms
    # 允许正好等于 after_ms 时也算下一次（例如每分钟 interval）
    if norm.get("type") == "interval":
        return compute_next_occurrence(base_ms, norm, tz_name, after_ms - 1)
    # daily/weekly/monthly 取严格晚于 after_ms
    return compute_next_occurrence(base_ms, norm, tz_name, after_ms)


@dataclass
class DateResolution:
    date: date
    expression: str = ""

    @property
    def iso(self) -> str:
        return self.date.isoformat()

    @property
    def weekday(self) -> int:
        return self.date.isoweekday()

    @property
    def weekday_cn(self) -> str:
        return WEEKDAY_CN[self.weekday - 1]


def _resolve_expression(expr: str, today: date) -> date | None:
    text = (expr or "").strip().lower()
    if not text or text in ("today", "今天", "now", "现在"):
        return today
    if text in ("tomorrow", "明天"):
        return today + timedelta(days=1)
    if text in ("day_after_tomorrow", "后天"):
        return today + timedelta(days=2)
    if text in ("yesterday", "昨天"):
        return today - timedelta(days=1)
    if text in ("month_end", "月末", "月底", "end_of_month"):
        last = calendar.monthrange(today.year, today.month)[1]
        return date(today.year, today.month, last)
    if text in ("month_start", "月初"):
        return date(today.year, today.month, 1)
    m = re.fullmatch(r"next[_\s-]?(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|wed|thu|fri|sat|sun|周[一二三四五六日天])", text)
    if m:
        wd = _parse_weekday(m.group(1))
        if wd:
            delta = (wd - today.isoweekday()) % 7
            if delta == 0:
                delta = 7
            return today + timedelta(days=delta)
    m = re.fullmatch(r"(下+周|下周|next_week)([一二三四五六日天])", text)
    if m:
        wd = _parse_weekday("周" + m.group(2))
        if wd:
            # 下周一：以本周一为基准 +7 天
            monday_this = today - timedelta(days=today.isoweekday() - 1)
            return monday_this + timedelta(days=7 + wd - 1)
    m = re.fullmatch(r"(\d{4})[-/年](\d{1,2})[-/月](\d{1,2})日?", text)
    if m:
        try:
            return date(int(m.group(1)), int(m.group(2)), int(m.group(3)))
        except ValueError:
            return None
    if text in _WEEKDAY_ALIASES:
        wd = _WEEKDAY_ALIASES[text]
        delta = (wd - today.isoweekday()) % 7
        return today + timedelta(days=delta)
    return None


def resolve_date(expression: str | None, tz_name: str, now_ms: int) -> DateResolution | None:
    today = ms_to_dt(now_ms, tz_name).date()
    expr = (expression or "today").strip()
    d = _resolve_expression(expr, today)
    if d is None:
        return None
    return DateResolution(date=d, expression=expr)


def date_to_local_ms(d: date, tz_name: str, hour: int = 0, minute: int = 0, second: int = 0) -> int:
    tz = get_tz(tz_name)
    return dt_to_ms(datetime(d.year, d.month, d.day, hour, minute, second, tzinfo=tz))
