package com.deskpet.eyes.core.assistant

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 本地时间/日期能力（纯 Kotlin，不联网、不调用模型）：
 * - 当前时间、星期、时区、时段（上午/下午/晚上等）
 * - 日期解析（今天/明天/后天/本周/下周/周末/月末/年底/春节/YYYY-MM-DD）
 * - 日期加减、日期差、倒计时、到某个时刻的倒计时
 * - 中文相对时间解析（"十分钟后"、"明天早上七点"、"晚上八点"、"下周一上午九点"）
 */
object TimeProvider {

    private val WEEKDAY_CN = arrayOf("星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六")
    private val WEEKDAY_ISO = arrayOf("", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日")
    private val WEEKDAY_ALIASES = mapOf(
        "mon" to 1, "monday" to 1, "周一" to 1, "星期一" to 1,
        "tue" to 2, "tues" to 2, "tuesday" to 2, "周二" to 2, "星期二" to 2,
        "wed" to 3, "wednesday" to 3, "周三" to 3, "星期三" to 3,
        "thu" to 4, "thur" to 4, "thurs" to 4, "thursday" to 4, "周四" to 4, "星期四" to 4,
        "fri" to 5, "friday" to 5, "周五" to 5, "星期五" to 5,
        "sat" to 6, "saturday" to 6, "周六" to 6, "星期六" to 6,
        "sun" to 7, "sunday" to 7, "周日" to 7, "星期日" to 7, "星期天" to 7, "周天" to 7,
    )

    /** 春节（农历正月初一）公历日期表，覆盖 2020–2040。 */
    private val SPRING_FESTIVAL = mapOf(
        2020 to "2020-01-25", 2021 to "2021-02-12", 2022 to "2022-02-01", 2023 to "2023-01-22",
        2024 to "2024-02-10", 2025 to "2025-01-29", 2026 to "2026-02-17", 2027 to "2027-02-06",
        2028 to "2028-01-26", 2029 to "2029-02-13", 2030 to "2030-02-03", 2031 to "2031-01-23",
        2032 to "2032-02-11", 2033 to "2033-01-31", 2034 to "2034-02-19", 2035 to "2035-02-08",
        2036 to "2036-01-28", 2037 to "2037-02-15", 2038 to "2038-02-04", 2039 to "2039-01-24",
        2040 to "2040-02-12",
    )

    private val RE_ISO = Regex("^(\\d{4})[-/](\\d{1,2})[-/](\\d{1,2})(?:[T ](\\d{1,2}):(\\d{1,2})(?::(\\d{1,2}))?)?")
    private val RE_DURATION = Regex("^(半|\\d+(?:\\.\\d+)?|[一二两三四五六七八九十]+)\\s*(?:个)?\\s*(小时|钟头|分钟|分|秒钟|秒|天)\\s*(?:以)?后")
    private val RE_DAY_PART = Regex("(凌晨|早上|早晨|上午|中午|下午|傍晚|晚上|夜里|今晚|明晚)")
    private val RE_CLOCK = Regex("(\\d{1,2}|[一二两三四五六七八九十]+)\\s*[点時时](?:\\s*(半|\\d{1,2}|[一二三四五六七八九十]+)\\s*分?)?")

    fun nowMs(): Long = System.currentTimeMillis()

    fun tz(): TimeZone = TimeZone.getDefault()

    fun tzName(): String = TimeZone.getDefault().id

    fun calendar(ms: Long = nowMs(), tz: TimeZone = tz()): Calendar =
        Calendar.getInstance(tz).apply { timeInMillis = ms }

    fun periodOf(hour: Int): String = when (hour) {
        in 0..4 -> "凌晨"
        in 5..8 -> "早上"
        in 9..11 -> "上午"
        in 12..13 -> "中午"
        in 14..17 -> "下午"
        in 18..19 -> "傍晚"
        in 20..22 -> "晚上"
        else -> "深夜"
    }

    /** Calendar.DAY_OF_WEEK：1=周日 ... 7=周六。 */
    fun weekdayCn(dayOfWeek: Int): String = WEEKDAY_CN[(dayOfWeek - 1).coerceIn(0, 6)]

    fun weekdayIso(dayOfWeek: Int): Int = if (dayOfWeek == Calendar.SUNDAY) 7 else dayOfWeek - 1

    fun pad2(n: Int): String = if (n < 10) "0$n" else "$n"

    fun formatDate(ms: Long, tz: TimeZone = tz()): String {
        val c = calendar(ms, tz)
        return "${c.get(Calendar.YEAR)}-${pad2(c.get(Calendar.MONTH) + 1)}-${pad2(c.get(Calendar.DAY_OF_MONTH))}"
    }

    fun formatTime(ms: Long, tz: TimeZone = tz()): String {
        val c = calendar(ms, tz)
        return "${pad2(c.get(Calendar.HOUR_OF_DAY))}:${pad2(c.get(Calendar.MINUTE))}:${pad2(c.get(Calendar.SECOND))}"
    }

    fun formatIso(ms: Long, tz: TimeZone = tz()): String {
        val c = calendar(ms, tz)
        val offMin = tz.getOffset(ms) / 60000
        val sign = if (offMin >= 0) "+" else "-"
        val abs = kotlin.math.abs(offMin)
        return "${formatDate(ms, tz)}T${formatTime(ms, tz)}$sign${pad2(abs / 60)}:${pad2(abs % 60)}"
    }

    /** 会话建立时注入系统提示词的时间上下文（短、确定、不依赖模型猜测）。 */
    fun promptContext(ms: Long = nowMs()): String {
        val c = calendar(ms)
        val hour = c.get(Calendar.HOUR_OF_DAY)
        val date = formatDate(ms)
        val time = formatTime(ms).substring(0, 5)
        val wd = weekdayCn(c.get(Calendar.DAY_OF_WEEK))
        val tzn = tzName()
        return "\n\n【当前时间】现在是 $date $wd ${periodOf(hour)} $time（时区 $tzn）。" +
            "涉及现在几点、今天/明天/后天/星期几、日期计算、节假日、倒计时，必须先调用 get_datetime 或 calculate_date 获取准确结果，不要凭记忆猜。"
    }

    fun getDatetime(args: JSONObject = JSONObject()): JSONObject {
        val tzArg = args.optString("timezone").trim()
        val zone = if (tzArg.isNotEmpty()) TimeZone.getTimeZone(tzArg) else tz()
        if (tzArg.isNotEmpty() && zone.id != tzArg && !zone.id.equals(tzArg, true)) {
            // TimeZone 对非法 ID 会静默回退 GMT，这里给明确错误
            if (!tzArg.equals("UTC", true) && !tzArg.equals("GMT", true)) {
                return JSONObject().put("ok", false).put("error", "invalid_timezone").put("message", "无效时区：$tzArg")
            }
        }
        val now = nowMs()
        val c = calendar(now, zone)
        val hour = c.get(Calendar.HOUR_OF_DAY)
        return JSONObject()
            .put("ok", true)
            .put("unix_ms", now)
            .put("iso", formatIso(now, zone))
            .put("date", formatDate(now, zone))
            .put("time", formatTime(now, zone))
            .put("hour", hour)
            .put("minute", c.get(Calendar.MINUTE))
            .put("weekday", weekdayIso(c.get(Calendar.DAY_OF_WEEK)))
            .put("weekday_cn", weekdayCn(c.get(Calendar.DAY_OF_WEEK)))
            .put("period", periodOf(hour))
            .put("timezone", zone.id)
            .put("today", formatDate(now, zone))
            .put("tomorrow", formatDate(now + 86_400_000L, zone))
            .put("day_after_tomorrow", formatDate(now + 2 * 86_400_000L, zone))
    }

    /** 解析日期表达式为当日 00:00 的 Calendar；无法识别返回 null。 */
    fun resolveDateExpr(raw: String, nowMs: Long = nowMs(), tz: TimeZone = tz()): Calendar? {
        val text = raw.trim().lowercase().replace(" ", "")
        if (text.isEmpty() || text == "today" || text == "今天" || text == "now" || text == "现在") {
            return calendar(nowMs, tz).apply {
                set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
        }
        val today = calendar(nowMs, tz).apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        fun addDays(n: Int): Calendar = (today.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, n) }
        when (text) {
            "tomorrow", "明天" -> return addDays(1)
            "day_after_tomorrow", "后天" -> return addDays(2)
            "yesterday", "昨天" -> return addDays(-1)
            "month_end", "月末", "月底", "end_of_month" -> return (today.clone() as Calendar).apply {
                set(Calendar.DAY_OF_MONTH, getActualMaximum(Calendar.DAY_OF_MONTH))
            }
            "month_start", "月初" -> return (today.clone() as Calendar).apply { set(Calendar.DAY_OF_MONTH, 1) }
            "year_end", "年底", "年末" -> return (today.clone() as Calendar).apply {
                set(Calendar.MONTH, Calendar.DECEMBER); set(Calendar.DAY_OF_MONTH, 31)
            }
            "周末", "weekend", "this_weekend" -> {
                val dow = today.get(Calendar.DAY_OF_WEEK)
                val delta = (Calendar.SATURDAY - dow + 7) % 7
                return addDays(delta)
            }
            "春节", "spring_festival", "chinese_new_year" -> return springFestival(today.get(Calendar.YEAR), today)?.let {
                if (it.timeInMillis < today.timeInMillis) springFestival(today.get(Calendar.YEAR) + 1, today) else it
            }
            "元旦", "new_year" -> {
                val c = (today.clone() as Calendar).apply {
                    set(Calendar.MONTH, Calendar.JANUARY); set(Calendar.DAY_OF_MONTH, 1)
                }
                if (c.timeInMillis < today.timeInMillis) c.add(Calendar.YEAR, 1)
                return c
            }
            "国庆节", "国庆", "national_day" -> {
                val c = (today.clone() as Calendar).apply {
                    set(Calendar.MONTH, Calendar.OCTOBER); set(Calendar.DAY_OF_MONTH, 1)
                }
                if (c.timeInMillis < today.timeInMillis) c.add(Calendar.YEAR, 1)
                return c
            }
            "劳动节", "五一", "labor_day" -> {
                val c = (today.clone() as Calendar).apply {
                    set(Calendar.MONTH, Calendar.MAY); set(Calendar.DAY_OF_MONTH, 1)
                }
                if (c.timeInMillis < today.timeInMillis) c.add(Calendar.YEAR, 1)
                return c
            }
        }
        // 本周X / 下周X / 周X / 星期X / next_monday
        Regex("^(本|这|下下|下)?(?:周|星期|礼拜)([一二三四五六日天])$").find(text)?.let { m ->
            val wd = WEEKDAY_ALIASES["周${m.groupValues[2]}"] ?: return null
            val monday = (today.clone() as Calendar).apply {
                val dow = weekdayIso(get(Calendar.DAY_OF_WEEK))
                add(Calendar.DAY_OF_YEAR, -(dow - 1))
            }
            val weekOffset = when (m.groupValues[1]) {
                "下" -> 1
                "下下" -> 2
                else -> 0
            }
            val cand = (monday.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, weekOffset * 7 + wd - 1) }
            // 单独说“周一”且已过：取下一次（下周）
            if (m.groupValues[1].isEmpty() && cand.timeInMillis < today.timeInMillis) cand.add(Calendar.DAY_OF_YEAR, 7)
            return cand
        }
        Regex("^next[_-]?(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|wed|thu|fri|sat|sun)$").find(text)?.let { m ->
            val wd = WEEKDAY_ALIASES[m.groupValues[1]] ?: return null
            val monday = (today.clone() as Calendar).apply {
                val dow = weekdayIso(get(Calendar.DAY_OF_WEEK))
                add(Calendar.DAY_OF_YEAR, -(dow - 1))
            }
            return (monday.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 7 + wd - 1) }
        }
        RE_ISO.find(text)?.let { m ->
            return try {
                (today.clone() as Calendar).apply {
                    set(Calendar.YEAR, m.groupValues[1].toInt())
                    set(Calendar.MONTH, m.groupValues[2].toInt() - 1)
                    set(Calendar.DAY_OF_MONTH, m.groupValues[3].toInt())
                }
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    private fun springFestival(year: Int, today: Calendar): Calendar? {
        val date = SPRING_FESTIVAL[year] ?: return null
        val parts = date.split("-")
        return (today.clone() as Calendar).apply {
            set(Calendar.YEAR, parts[0].toInt())
            set(Calendar.MONTH, parts[1].toInt() - 1)
            set(Calendar.DAY_OF_MONTH, parts[2].toInt())
        }
    }

    fun calculateDate(args: JSONObject): JSONObject {
        val op = args.optString("operation", "resolve").trim().lowercase()
        val now = nowMs()
        val zone = tz()
        val today = calendar(now, zone).apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        // until 操作直接解析目标时刻，不需要先解析基准日期
        if (op == "until") {
            val expr = args.optString("expression").ifBlank { args.optString("target_time") }.ifBlank { args.optString("target_date") }
            if (expr.isBlank()) return error("missing_target", "until 需要 target_time 或 expression")
            val target = parseDateTime(expr, now, zone) ?: return error("invalid_time", "无法识别时间：$expr")
            val deltaMs = target - now
            return JSONObject()
                .put("ok", true)
                .put("target", expr)
                .put("target_iso", formatIso(target, zone))
                .put("target_unix_ms", target)
                .put("delta_ms", deltaMs)
                .put("delta_seconds", deltaMs / 1000)
                .put("delta_minutes", (deltaMs / 60_000.0))
                .put("delta_hours", (deltaMs / 3_600_000.0))
                .put("timezone", zone.id)
        }
        val baseExpr = args.optString("date").ifBlank { args.optString("expression") }.ifBlank { "today" }
        val base = resolveDateExpr(baseExpr, now, zone)
            ?: return error("invalid_date", "无法识别日期：$baseExpr")

        fun pack(d: Calendar, extra: JSONObject.() -> Unit = {}): JSONObject {
            val diffDays = ((d.timeInMillis - today.timeInMillis) / 86_400_000L).toInt()
            return JSONObject()
                .put("ok", true)
                .put("date", formatDate(d.timeInMillis, zone))
                .put("weekday", weekdayIso(d.get(Calendar.DAY_OF_WEEK)))
                .put("weekday_cn", weekdayCn(d.get(Calendar.DAY_OF_WEEK)))
                .put("unix_ms", d.timeInMillis)
                .put("timezone", zone.id)
                .put("days_from_today", diffDays)
                .apply(extra)
        }

        when (op) {
            "resolve" -> return pack(base)
            "add" -> {
                if (!args.has("days")) return error("missing_days", "add 操作需要 days")
                val days = args.optInt("days", Int.MIN_VALUE)
                if (days == Int.MIN_VALUE) return error("invalid_days", "days 必须是整数")
                return pack((base.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, days) })
                    .put("added_days", days)
            }
            "diff", "countdown" -> {
                val targetRaw = args.optString("target_date").ifBlank { args.optString("expression") }
                if (targetRaw.isBlank()) return error("missing_target_date", "diff/countdown 需要 target_date")
                val target = resolveDateExpr(targetRaw, now, zone)
                    ?: return error("invalid_date", "无法识别目标日期：$targetRaw")
                val days = if (op == "countdown") {
                    ((target.timeInMillis - today.timeInMillis) / 86_400_000L).toInt()
                } else {
                    ((target.timeInMillis - base.timeInMillis) / 86_400_000L).toInt()
                }
                return pack(target).put("days", days).put("target", targetRaw)
                    .put("from_date", if (op == "diff") formatDate(base.timeInMillis, zone) else formatDate(today.timeInMillis, zone))
            }
            "until" -> return error("invalid_operation", "until 应在前置分支处理")
            else -> return error("invalid_operation", "operation 支持 resolve/add/diff/countdown/until")
        }
    }

    /** 解析触发时间：ISO8601、YYYY-MM-DD HH:mm、中文相对/绝对表达。失败返回 null。 */
    fun parseDateTime(raw: String, nowMs: Long = nowMs(), tz: TimeZone = tz()): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        // 纯数字（10 位秒 / 13 位毫秒）
        if (Regex("^-?\\d{10,16}$").matches(text)) {
            val v = text.toLong()
            return if (kotlin.math.abs(v) < 10_000_000_000L) v * 1000 else v
        }
        // ISO / 日期时间
        RE_ISO.find(text)?.let { m ->
            return try {
                val c = calendar(nowMs, tz).apply {
                    set(Calendar.YEAR, m.groupValues[1].toInt())
                    set(Calendar.MONTH, m.groupValues[2].toInt() - 1)
                    set(Calendar.DAY_OF_MONTH, m.groupValues[3].toInt())
                    set(Calendar.HOUR_OF_DAY, if (m.groupValues[4].isEmpty()) 0 else m.groupValues[4].toInt())
                    set(Calendar.MINUTE, if (m.groupValues[5].isEmpty()) 0 else m.groupValues[5].toInt())
                    set(Calendar.SECOND, if (m.groupValues[6].isEmpty()) 0 else m.groupValues[6].toInt())
                    set(Calendar.MILLISECOND, 0)
                }
                applyExplicitOffset(text, c, tz)
            } catch (_: Exception) {
                null
            }
        }
        // 相对时长：十分钟后 / 两个小时后 / 半小时后
        RE_DURATION.find(text)?.let { m ->
            val num = parseNumber(m.groupValues[1]) ?: return null
            val unitMs = when (m.groupValues[2]) {
                "小时", "钟头" -> 3_600_000L
                "分钟", "分" -> 60_000L
                "秒钟", "秒" -> 1_000L
                "天" -> 86_400_000L
                else -> 60_000L
            }
            return nowMs + (num * unitMs).toLong()
        }
        // 中文日期/时段表达：明天早上七点、今晚八点、下周一上午九点半、晚上八点
        var base = calendar(nowMs, tz)
        var hasDate = false
        val dayWord = listOf("大后天", "后天", "明天", "明晚", "今天", "今晚", "昨天", "今晚", "下周一", "下周二", "下周三", "下周四", "下周五", "下周六", "下周日", "下星期天")
        for (w in listOf("大后天", "后天", "明天", "今天", "昨天")) {
            if (text.contains(w)) {
                hasDate = true
                val d = when (w) {
                    "大后天" -> 3; "后天" -> 2; "明天" -> 1; "昨天" -> -1; else -> 0
                }
                base.add(Calendar.DAY_OF_YEAR, d)
                break
            }
        }
        if (!hasDate && (text.contains("下周一") || text.contains("下星期二") || text.contains("下周三") || text.contains("下周四") || text.contains("下周五") || text.contains("下周六") || text.contains("下周日"))) {
            val wdChar = text.firstOrNull { "一二三四五六日".contains(it) }
            val wd = wdChar?.let { WEEKDAY_ALIASES["周$it"] }
            if (wd != null) {
                hasDate = true
                val todayIso = weekdayIso(base.get(Calendar.DAY_OF_WEEK))
                val monday = (base.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, -(todayIso - 1)) }
                base = (monday.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 7 + wd - 1) }
            }
        }
        var hour: Int? = null
        var minute = 0
        val dayPartMatch = RE_DAY_PART.find(text)
        val dayPart = dayPartMatch?.groupValues?.get(1)
        if (dayPart == "今晚" || dayPart == "明晚") {
            hasDate = true
            base.add(Calendar.DAY_OF_YEAR, if (dayPart == "明晚") 1 else 0)
        }
        val clockMatch = RE_CLOCK.find(text)
        if (clockMatch != null) {
            val h = parseNumber(clockMatch.groupValues[1])?.toInt()
            if (h != null) {
                hour = h
                val minRaw = clockMatch.groupValues[2]
                minute = when {
                    minRaw == "半" -> 30
                    minRaw.isNotBlank() -> parseNumber(minRaw)?.toInt() ?: 0
                    else -> 0
                }
            }
        }
        if (hour == null) return null
        var h = hour
        if (dayPart in listOf("下午", "傍晚", "晚上", "夜里", "今晚", "明晚") && h in 1..11) h += 12
        if (dayPart == "中午" && h in 1..5) h += 12
        if (dayPart == "凌晨" && h == 12) h = 0
        if (dayPart in listOf("早上", "早晨", "上午") && h == 12) h = 0
        base.set(Calendar.HOUR_OF_DAY, h.coerceIn(0, 23))
        base.set(Calendar.MINUTE, minute.coerceIn(0, 59))
        base.set(Calendar.SECOND, 0)
        base.set(Calendar.MILLISECOND, 0)
        // 未指定日期且时间已过（或无时段词）→ 取下一次（明天）
        if (!hasDate && base.timeInMillis <= nowMs) {
            base.add(Calendar.DAY_OF_YEAR, 1)
        }
        return base.timeInMillis
    }

    private fun applyExplicitOffset(text: String, c: Calendar, fallbackTz: TimeZone): Long {
        val m = Regex("([+-])(\\d{2}):?(\\d{2})$").find(text.replace("Z", "+00:00"))
        if (m != null) {
            val sign = if (m.groupValues[1] == "-") -1 else 1
            val offsetMin = sign * (m.groupValues[2].toInt() * 60 + m.groupValues[3].toInt())
            val utc = (c.clone() as Calendar).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return utc.timeInMillis - offsetMin * 60_000L
        }
        return c.timeInMillis
    }

    private fun parseNumber(raw: String): Double? {
        val s = raw.trim()
        if (s.isEmpty()) return null
        s.toDoubleOrNull()?.let { return it }
        if (s == "半") return 0.5
        val digits = mapOf('零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        if (s == "十") return 10.0
        if (s.contains('十')) {
            val parts = s.split('十')
            val tens = if (parts[0].isEmpty()) 1 else digits[parts[0][0]] ?: return null
            val ones = if (parts.size > 1 && parts[1].isNotEmpty()) digits[parts[1][0]] ?: 0 else 0
            return (tens * 10 + ones).toDouble()
        }
        return digits[s[0]]?.toDouble()
    }

    private fun error(code: String, message: String): JSONObject =
        JSONObject().put("ok", false).put("error", code).put("message", message)
}
