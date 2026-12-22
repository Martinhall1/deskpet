package com.deskpet.eyes.core.tools

import org.json.JSONArray
import org.json.JSONObject

/**
 * P4.6.3 本地工具定义（Function Calling Schema）。
 * 所有工具直接在手机本地执行，不依赖服务器配对；描述保持精简以控制上下文 Token。
 */
object ToolRegistry {

    private fun fn(name: String, desc: String, props: JSONObject? = null, required: List<String>? = null): JSONObject {
        val params = JSONObject().put("type", "object")
            .put("properties", props ?: JSONObject())
        if (!required.isNullOrEmpty()) params.put("required", JSONArray(required))
        return JSONObject()
            .put("type", "function")
            .put("function", JSONObject().put("name", name).put("description", desc).put("parameters", params))
    }

    private fun p(type: String, desc: String): JSONObject = JSONObject().put("type", type).put("description", desc)

    private fun enum(type: String, values: List<String>, desc: String): JSONObject =
        JSONObject().put("type", type).put("description", desc).put("enum", JSONArray(values))

    fun tools(): JSONArray = JSONArray()
        .put(
            fn(
                "get_datetime",
                "获取手机当前准确日期、时间、星期、时区和时段。问现在几点/今天星期几/明天几号必须先调用。",
                JSONObject().put("timezone", p("string", "IANA 时区，默认手机时区")),
            )
        )
        .put(
            fn(
                "calculate_date",
                "确定性日期计算：resolve 解析日期；add 加天数；diff 两天相差；countdown 距今天数（支持春节/元旦/国庆/月末/下周一等）；until 距某个时刻还有多久（如晚上八点）。",
                JSONObject()
                    .put("operation", enum("string", listOf("resolve", "add", "diff", "countdown", "until"), "操作"))
                    .put("expression", p("string", "today/tomorrow/后天/下周一/月末/年底/春节/YYYY-MM-DD，或 until 的时刻如 晚上八点"))
                    .put("date", p("string", "基准日期，默认今天"))
                    .put("days", p("integer", "add 的天数"))
                    .put("target_date", p("string", "diff/countdown 的目标日期"))
                    .put("target_time", p("string", "until 的目标时刻")),
                listOf("operation"),
            )
        )
        .put(
            fn(
                "get_location",
                "获取手机当前所在城市和区县（只返回城市/区县，不返回经纬度）。用户问我们在哪、或需要按当前位置查天气时调用。",
                JSONObject()
                    .put("refresh", p("boolean", "是否忽略缓存重新定位"))
                    .put("city", p("string", "用户明确说出的城市，如 北京；优先于定位")),
            )
        )
        .put(
            fn(
                "get_weather",
                "查询真实天气（Open-Meteo）：当前/今天/明天/后天/未来几天/分时、降雨、带伞、穿衣。默认用用户所在城市；用户指定城市时传 city。连续追问要沿用上一轮的城市和日期。",
                JSONObject()
                    .put("city", p("string", "城市或区县，如 上海、北京朝阳区；未指定可省略"))
                    .put("when", enum("string", listOf("now", "today", "tomorrow", "day_after_tomorrow", "next_3_days", "week", "hourly"), "时间范围，默认 today"))
                    .put("need", enum("string", listOf("general", "rain", "umbrella", "clothing", "temperature"), "关注点"))
                    .put("refresh", p("boolean", "忽略缓存强制刷新")),
            )
        )
        .put(
            fn(
                "search_information",
                "联网查询公开信息（科技新闻、黄金价格、汇率、油价、股票、节假日、限行、政策、产品资讯等）。通常立即返回“正在查询”，结果稍后自动告知用户，不要重复调用；不要把个人隐私、记忆或私人聊天内容放进 query。",
                JSONObject()
                    .put("query", p("string", "公开信息检索问题"))
                    .put("freshness", enum("string", listOf("day", "week", "month", "year", "any"), "时效"))
                    .put("refresh", p("boolean", "忽略缓存强制刷新")),
                listOf("query"),
            )
        )
        .put(
            fn(
                "create_task",
                "在手机本地创建闹钟/倒计时/提醒/周期任务并完成系统调度。时间用 ISO8601 的 trigger_time，或 in_seconds/in_minutes；重复规则 daily/weekdays/weekends/weekly:mon,wed/monthly:15 或中文 每天/工作日/每周一至周五。只有返回 ok=true 才能告诉用户已设置好。",
                JSONObject()
                    .put("title", p("string", "任务标题，如 喝水、起床"))
                    .put("content", p("string", "提醒内容"))
                    .put("task_type", enum("string", listOf("ALARM", "TIMER", "REMINDER", "RECURRING"), "类型"))
                    .put("trigger_time", p("string", "ISO8601 时间或 明天早上七点"))
                    .put("in_seconds", p("integer", "多少秒后触发"))
                    .put("in_minutes", p("number", "多少分钟后触发"))
                    .put("repeat_rule", p("string", "重复规则")),
                listOf("title"),
            )
        )
        .put(
            fn(
                "list_tasks",
                "列出手机本地任务/闹钟/提醒。可用 date=today/tomorrow/YYYY-MM-DD 查某天安排。",
                JSONObject()
                    .put("date", p("string", "日期筛选"))
                    .put("status", enum("string", listOf("active", "all"), "默认 active"))
                    .put("task_type", p("string", "类型筛选"))
                    .put("limit", p("integer", "数量上限")),
            )
        )
        .put(
            fn(
                "update_task",
                "修改已有任务的时间、标题、内容或重复规则。",
                JSONObject()
                    .put("task_id", p("string", "任务 ID，可先 list_tasks"))
                    .put("title", p("string", "新标题"))
                    .put("content", p("string", "新内容"))
                    .put("trigger_time", p("string", "新触发时间"))
                    .put("in_minutes", p("number", "多少分钟后"))
                    .put("repeat_rule", p("string", "新的重复规则")),
                listOf("task_id"),
            )
        )
        .put(
            fn(
                "cancel_task",
                "取消指定任务；取消全部必须 task_id='all' 且 confirm=true，并先征得用户明确确认。",
                JSONObject()
                    .put("task_id", p("string", "任务 ID 或 all"))
                    .put("confirm", p("boolean", "批量取消已确认")),
            )
        )
        .put(
            fn(
                "snooze_task",
                "稍后提醒/贪睡（默认 5 分钟）。不传 task_id 时作用于当前正在响的提醒。",
                JSONObject()
                    .put("minutes", p("integer", "延后分钟数，默认 5"))
                    .put("task_id", p("string", "任务 ID")),
            )
        )
        .put(
            fn(
                "stop_alarm",
                "停止当前正在响的闹钟/提醒。",
                JSONObject().put("task_id", p("string", "任务 ID（可选）")),
            )
        )
        .put(
            fn(
                "save_memory",
                "保存用户明确要求记住的个人信息（喜好、习惯、计划等）。不要保存密码、验证码、证件、密钥。",
                JSONObject()
                    .put("content", p("string", "要记住的事实，如 用户喜欢喝拿铁"))
                    .put("type", p("string", "BASIC_INFO/PREFERENCE/PROJECT/EXPLICIT_MEMORY")),
                listOf("content"),
            )
        )
        .put(
            fn(
                "search_memory",
                "检索本地长期记忆（用户以前说过的事、喜好、称呼等）。涉及个人问题时必须用它，不要用 search_information。",
                JSONObject()
                    .put("query", p("string", "检索关键词；为空列出最近记忆"))
                    .put("limit", p("integer", "数量上限")),
            )
        )
        .put(
            fn(
                "update_memory",
                "修改一条已有的长期记忆（用户纠正信息时使用）。",
                JSONObject()
                    .put("id", p("string", "记忆 ID"))
                    .put("query", p("string", "按内容查找要修改的记忆"))
                    .put("content", p("string", "修改后的内容")),
                listOf("content"),
            )
        )
        .put(
            fn(
                "forget_memory",
                "删除/遗忘一条长期记忆（用户要求忘掉某事时使用）。",
                JSONObject()
                    .put("id", p("string", "记忆 ID"))
                    .put("query", p("string", "要遗忘的内容关键词")),
            )
        )
        .put(
            fn(
                "create_conditional_reminder",
                "创建「条件提醒」：用户说“下次我说出门时提醒我拿快递”这类条件触发。只有 trigger 是用户以后会说的词，message 是要提醒的内容。",
                JSONObject()
                    .put("trigger", p("string", "触发词，如 出门、上班、回家、睡觉、开会"))
                    .put("message", p("string", "触发时要提醒的事情，如 拿快递")),
                listOf("trigger", "message"),
            )
        )
}
