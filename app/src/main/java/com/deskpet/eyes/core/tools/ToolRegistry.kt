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
                "修改已有任务的时间、标题、内容或重复规则。连续修改刚创建/刚修改的任务时用 task_id='latest'（只作用于当前终端/会话最近处理的任务；跨终端修改请先 list_tasks 再传具体 task_id），不要新建任务；只改时间的顺延/提前用 shift_minutes。",
                JSONObject()
                    .put("task_id", p("string", "任务 ID；可先 list_tasks；连续修改刚创建/刚改的任务可传 latest"))
                    .put("title", p("string", "新标题"))
                    .put("content", p("string", "新内容"))
                    .put("trigger_time", p("string", "新触发时间"))
                    .put("in_minutes", p("number", "多少分钟后"))
                    .put("shift_minutes", p("integer", "在原触发时间上顺延(正)或提前(负)的分钟数，如再晚十分钟=10"))
                    .put("repeat_rule", p("string", "新的重复规则")),
            )
        )
        .put(
            fn(
                "cancel_task",
                "取消指定任务；用户说“算了/不用了/取消了”指刚创建或刚修改的任务时可传 task_id='latest'（仅当前终端/会话最近任务；跨终端请先 list_tasks 传具体 id）；取消全部必须 task_id='all' 且 confirm=true，并先征得用户明确确认。",
                JSONObject()
                    .put("task_id", p("string", "任务 ID、latest 或 all"))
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
                "保存用户明确要求记住或重要自我介绍的个人信息（姓名、称呼、家人/伴侣、喜好、习惯、物品位置、近期计划等）。疑问、质疑、猜测、助手建议不要保存；不要保存密码、验证码、证件、密钥。shared=true 表示家庭共享记忆（两位成员都能用），否则只属于当前说话人。",
                JSONObject()
                    .put("content", p("string", "要记住的事实，如 用户喜欢喝拿铁"))
                    .put("type", p("string", "BASIC_INFO/PREFERENCE/PROJECT/EXPLICIT_MEMORY"))
                    .put("shared", p("boolean", "是否家庭共享记忆（默认 false=仅当前说话人）")),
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
                "修改一条已有的长期记忆（用户明确纠正某条具体事实时使用；先用 search_memory 找到目标，不确定指哪条时不要修改）。",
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
                "删除/遗忘一条长期记忆（用户明确要求忘掉某具体事实时使用）。用户只是询问或质疑回答时绝不调用；不确定对应哪条记忆时先 search_memory 或自然澄清，禁止删除最近一条。",
                JSONObject()
                    .put("id", p("string", "记忆 ID"))
                    .put("query", p("string", "要遗忘的内容关键词")),
            )
        )
        // ---- Phase 7.8 自然语言管理 ----
        .put(
            fn(
                "manage_preferences",
                "管理用户偏好设置（区分个人与家庭）。用户说“以后回答短一点/详细点/少开玩笑/别老追问/以后叫我安德/声音小一点/今天别主动打扰我/还是恢复原来吧”时使用。key：address_name(称呼) / answer_length(short|normal|long) / humor(low|normal|high) / followup_freq(low|normal|high) / volume(0.3~1.5 家庭音量) / proactive_paused_until(免打扰截止时间，value 可传 today 或 ISO 时间)。action：set/get/list/reset(撤销上一次设置)。scope：auto(默认按 key 自动归属)/personal/household。",
                JSONObject()
                    .put("action", enum("string", listOf("set", "get", "list", "reset"), "默认 set"))
                    .put("key", enum("string", listOf("address_name", "answer_length", "humor", "followup_freq", "volume", "proactive_paused_until"), "偏好项"))
                    .put("value", p("string", "新值；reset 时不需要"))
                    .put("scope", enum("string", listOf("auto", "personal", "household"), "作用域，默认 auto")),
            )
        )
        .put(
            fn(
                "schedule_chat",
                "预约稍后主动来找用户聊天（用户说“半小时之后再和我聊/待会再来找我”）。",
                JSONObject()
                    .put("after_minutes", p("number", "多少分钟后，如 30"))
                    .put("message", p("string", "可选：到时要主动说的话")),
                listOf("after_minutes"),
            )
        )
        .put(
            fn(
                "explain_reminder",
                "解释刚才为什么提醒/主动说话（用户问“你刚才为什么提醒我/刚才怎么突然说话”）。返回最近几次主动提醒的级别、来源类型、原因与短文本。",
                JSONObject().put("limit", p("integer", "返回最近几条，默认 3")),
            )
        )
        .put(
            fn(
                "get_pending_items",
                "汇总当前还没完成的事项：未到期的闹钟/提醒任务、待转达的家庭留言、进行中的自主计划、预约聊天、条件提醒。用户问“你今天还有什么事情没完成/还有什么安排”时使用。",
                JSONObject().put("limit", p("integer", "每类数量上限，默认 10")),
            )
        )
        .put(
            fn(
                "mark_feedback",
                "当用户反馈刚才的回答有问题时调用（如“刚才回答得不好/你听错了/答非所问/那不是我的意思/你记错了/认错人了”），把反馈标记到最近一次回答上供后续分析。label：poor_quality/misheard/off_topic/wrong_memory/identity_error/wrong_wakeup/missed_wakeup/interrupt_abnormal/normal。",
                JSONObject()
                    .put("label", enum("string", listOf("poor_quality", "misheard", "off_topic", "wrong_memory", "identity_error", "wrong_wakeup", "missed_wakeup", "interrupt_abnormal", "normal"), "反馈标签"))
                    .put("note", p("string", "可选补充说明")),
                listOf("label"),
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
        // ---- P5.1 家庭留言（发送人=当前说话人，由声纹确定） ----
        .put(
            fn(
                "leave_message",
                "替当前说话人给另一位家庭成员留言，等对方开口时自动转告。to 用家庭成员 ID（owner_male/owner_female），按花名册解析姓名/昵称/称呼/代词；“我”=当前说话人，不能给自己留言。deliver_after/window 传 ISO 时间（如 2026-12-24T19:00:00），拿不准先调 calculate_date。",
                JSONObject()
                    .put("to", p("string", "接收人：owner_male/owner_female"))
                    .put("content", p("string", "留言正文，原话转述，保留重点、数字、时间、否定词"))
                    .put("privacy", enum("string", listOf("NORMAL", "PRIVATE"), "私密留言需对方确认后转达"))
                    .put("priority", enum("string", listOf("NORMAL", "HIGH"), "优先级"))
                    .put("deliver_after", p("string", "该时刻之后遇到接收人再转达，ISO8601；不填=随时"))
                    .put("window_start", p("string", "只在时间段内转达：开始时刻 ISO8601"))
                    .put("window_end", p("string", "只在时间段内转达：结束时刻 ISO8601"))
                    .put("expires_at", p("string", "过期时间 ISO8601，过期不转达"))
                    .put("repeat_minutes", p("integer", "周期提醒间隔（分钟），0=一次性；如每天早上提醒填 1440")),
                listOf("to", "content"),
            )
        )
        .put(
            fn(
                "reply_message",
                "回复一条留言（自动建立反向留言并关联原留言，转告给原发送人）。",
                JSONObject()
                    .put("message_id", p("string", "要回复的留言 ID；未知可传 latest 表示最近收到的留言"))
                    .put("content", p("string", "回复内容")),
                listOf("content"),
            )
        )
        .put(
            fn(
                "list_messages",
                "查询家庭留言。scope=sent 发出的 / received 收到的 / all 全部；status 可按状态筛选。",
                JSONObject()
                    .put("scope", enum("string", listOf("all", "sent", "received"), "默认 all"))
                    .put("status", p("string", "状态筛选，如 READY/DELIVERED/ACKNOWLEDGED"))
                    .put("limit", p("integer", "数量上限，默认 10")),
            )
        )
        .put(
            fn(
                "update_message",
                "修改一条还未转达的留言内容。",
                JSONObject()
                    .put("message_id", p("string", "留言 ID；未知可传 latest 表示我最近发出的留言"))
                    .put("content", p("string", "修改后的内容")),
                listOf("content"),
            )
        )
        .put(
            fn(
                "cancel_message",
                "撤回/取消一条还没转达的留言（“刚才那条不用告诉她了”）。只能取消自己发出的留言。",
                JSONObject().put("message_id", p("string", "留言 ID；未知可传 latest")),
            )
        )
        .put(
            fn(
                "get_message_status",
                "查询留言是否已转达/对方是否已确认（“我让她说的事情说了吗”）。",
                JSONObject()
                    .put("message_id", p("string", "留言 ID；未知可传 latest"))
                    .put("scope", enum("string", listOf("sent", "received"), "latest 时按发出/收到解析，默认 sent")),
            )
        )
        .put(
            fn(
                "acknowledge_message",
                "当前说话人确认已收到刚才转达的留言（“知道了/收到了”）。",
                JSONObject(),
            )
        )
        .put(
            fn(
                "deep_think",
                "复杂问题辅助思考：需要多步规划、方案比较、利弊分析、解释复杂概念、长上下文推理或连续追问时调用更强的文本模型协助；简单闲聊、时间/天气、查信息、设提醒不要调用。返回的结论由你用自己的自然口语表达，不要照搬长篇文字。",
                JSONObject()
                    .put("question", p("string", "需要深入分析/规划/比较的问题"))
                    .put("context", p("string", "可选：相关背景、已确认条件、用户偏好")),
                listOf("question"),
            )
        )
        .put(
            fn(
                "xiaomi_speak",
                "让小爱音箱主动播报一段文字（用于提醒、家庭留言、主动关怀、任务完成通知）。同一内容/同一 dedupe_key 短时间内不会重复播报。只有返回 ok=true 才表示小爱服务已接受；无法确认实际开始播放或播放完成，不要声称已经播放完毕。",
                JSONObject()
                    .put("text", p("string", "要播报的自然口语文本"))
                    .put("dedupe_key", p("string", "去重键，如 task:<id> 或留言 ID；不填按文本内容去重")),
                listOf("text"),
            )
        )
}
