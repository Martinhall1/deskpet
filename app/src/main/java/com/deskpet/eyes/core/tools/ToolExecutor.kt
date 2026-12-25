package com.deskpet.eyes.core.tools

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.core.assistant.InformationProvider
import com.deskpet.eyes.core.assistant.LocationProvider
import com.deskpet.eyes.core.assistant.TimeProvider
import com.deskpet.eyes.core.assistant.WeatherProvider
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.event.EventBus
import com.deskpet.eyes.core.memory.MemoryManager
import com.deskpet.eyes.core.tasks.LocalTaskManager
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.engine.character.PetPose
import org.json.JSONArray
import org.json.JSONObject

/**
 * P4.6.3 本地工具执行端（Function Calling）：
 * - 所有业务工具直接在手机本地执行，不依赖服务器配对/连接（serverConfigured/serverConnected 均不参与）。
 * - 参数严格校验；非法参数返回结构化错误。
 * - 执行耗时记录日志，用于延迟统计。
 */
class ToolExecutor(private val ctx: Context, private val engine: EyeEngine) {

    private val appCtx = ctx.applicationContext
    private val repos = SqliteRepositories.get(appCtx)
    private val memory = MemoryManager(appCtx)
    private val location = LocationProvider(appCtx)
    private val weather = WeatherProvider(appCtx)
    private val information = InformationProvider(appCtx)
    private val tasks = LocalTaskManager(appCtx)

    /** P5.7.1：当前轮次用户消息 uuid，用于把工具保存的记忆绑定到来源（身份迟到后可精确归属）。 */
    @Volatile var sourceRefProvider: (() -> String)? = null

    /**
     * 小爱接入：统一文本终端显式指定说话人（来自终端声明/默认身份，绝不是声纹结果）。
     * 为 null 时沿用原语音声纹逻辑；设置后所有依赖当前说话人的工具都只认该值。
     */
    @Volatile var speakerOverrideProvider: (() -> com.deskpet.eyes.core.household.SpeakerId)? = null

    /** Phase 8：工具调用来源终端（空=手机桌宠语音；如 "xiaomi-lx06"）。用于异步结果路由与 latest 作用域。 */
    @Volatile var originTerminal: String = ""

    fun execute(name: String, args: JSONObject): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        try {
            tasks.scopeKey = if (originTerminal.isNotBlank()) "term:$originTerminal" else "voice"
        } catch (_: Exception) {
        }
        val res = try {
            when (name) {
                "set_emotion" -> setEmotion(args)
                "look_at" -> lookAt(args)
                "play_action" -> playAction(args)
                "get_datetime" -> {
                    val t = SystemClock.elapsedRealtime()
                    TimeProvider.getDatetime(args).also { recordLat("time_query", SystemClock.elapsedRealtime() - t) }
                }
                "calculate_date" -> TimeProvider.calculateDate(args)
                "get_location" -> getLocation(args)
                "get_weather" -> getWeather(args)
                "search_information" -> searchInformation(args)
                "deep_think" -> deepThink(args)
                "create_task" -> tasks.create(args)
                "list_tasks" -> tasks.list(args)
                "update_task" -> tasks.update(args)
                "cancel_task" -> tasks.cancel(args)
                "snooze_task" -> snoozeTask(args)
                "stop_alarm" -> stopAlarm(args)
                "save_memory", "remember", "memory.save" -> saveMemory(args)
                "search_memory", "recall", "memory.search" -> searchMemory(args)
                "update_memory" -> updateMemory(args)
                "forget_memory", "memory.forget" -> forgetMemory(args)
                "create_conditional_reminder" -> createConditionalReminder(args)
                // Phase 7.8 自然语言管理
                "manage_preferences" -> managePreferences(args)
                "schedule_chat" -> scheduleChat(args)
                "explain_reminder" -> explainReminder(args)
                "get_pending_items" -> getPendingItems(args)
                "mark_feedback" -> markFeedback(args)
                // P5.1 家庭留言
                "leave_message" -> leaveMessage(args)
                "reply_message" -> replyMessage(args)
                "list_messages" -> listMessages(args)
                "update_message" -> updateMessage(args)
                "cancel_message" -> cancelMessage(args)
                "get_message_status" -> getMessageStatus(args)
                "acknowledge_message" -> acknowledgeMessage()
                "xiaomi_speak" -> com.deskpet.eyes.core.tts.XiaomiSpeaker.say(appCtx, args)
                "device.list" -> deviceList()
                else -> error("unknown_tool")
            }
        } catch (e: Exception) {
            Log.w(TAG, "TOOL_FAIL $name ${e.javaClass.simpleName}: ${e.message}")
            error("exception:${e.javaClass.simpleName}")
        }
        val ms = SystemClock.elapsedRealtime() - t0
        // P5.2 修复5：结果只记长度与 ok，不落工具参数/返回正文（留言内容、记忆内容属私人数据）
        Log.i(TAG, "TOOL_CALL name=$name ok=${res.optBoolean("ok")} exec_ms=$ms result_len=${res.toString().length} error=${res.optString("error")}")
        // Phase 7.10：本地采集工具调用请求/参数/结果（脱敏、截断；仅本地文件，不上传）
        try {
            com.deskpet.eyes.core.capture.CaptureStore.addEvent(
                appCtx, "tool_call",
                JSONObject()
                    .put("name", name)
                    .put("args", sanitizeCaptureArgs(args))
                    .put("result", res.toString().take(600))
                    .put("ok", res.optBoolean("ok"))
                    .put("exec_ms", ms),
            )
        } catch (_: Exception) {
        }
        // P4.11 工具执行结果即时驱动情绪/表情（本地规则，无额外模型调用）
        try {
            val persona = com.deskpet.eyes.EngineHolder.persona
            if (!res.optBoolean("ok", true)) {
                persona?.onEvent(com.deskpet.eyes.core.persona.PersonaEvent.TOOL_FAIL)
                engine.setEmotion(Emotion.CONFUSED, 0.28f, 1500L)
            } else if (name in TASK_TOOLS) {
                persona?.onEvent(com.deskpet.eyes.core.persona.PersonaEvent.TASK_DONE)
                engine.setEmotion(Emotion.HAPPY, 0.3f, 1400L)
            }
        } catch (_: Exception) {
        }
        return res
    }

    // ---------------- 表情/动作 ----------------

    private fun setEmotion(a: JSONObject): JSONObject {
        val raw = a.optString("emotion", "").trim().lowercase()
        val emo = Emotion.entries.firstOrNull { it.id == raw } ?: return error("invalid_emotion")
        val intensity = a.optDouble("intensity", 0.7).toFloat()
        if (intensity.isNaN() || intensity < 0f || intensity > 1f) return error("intensity_out_of_range")
        val duration = a.optInt("duration_ms", 0)
        if (duration < 0 || duration > 10000) return error("duration_out_of_range")
        engine.setEmotion(emo, intensity, duration.toLong())
        EventBus.emit(EventBus.Types.EMOTION_CHANGED, JSONObject().put("emotion", emo.id).put("intensity", intensity))
        return ok().put("emotion", emo.id).put("intensity", intensity).put("duration_ms", duration)
    }

    private fun lookAt(a: JSONObject): JSONObject {
        if (!a.has("x") || !a.has("y")) return error("missing_xy")
        val x = a.optDouble("x", Double.NaN).toFloat()
        val y = a.optDouble("y", Double.NaN).toFloat()
        if (x.isNaN() || y.isNaN() || x !in -1f..1f || y !in -1f..1f) return error("coordinate_out_of_range")
        engine.lookAt(x, y)
        return ok().put("x", x).put("y", y)
    }

    private fun playAction(a: JSONObject): JSONObject {
        val raw = a.optString("action", "").trim().uppercase()
        val pose = PetPose.entries.firstOrNull { it.name == raw } ?: return error("invalid_action")
        val duration = a.optInt("duration_ms", 800)
        if (duration < 100 || duration > 3000) return error("duration_out_of_range")
        engine.playPoseAction(pose, duration.toLong())
        return ok().put("action", pose.name).put("duration_ms", duration)
    }

    // ---------------- 位置 / 天气 / 信息 ----------------

    private fun getLocation(a: JSONObject): JSONObject {
        val explicit = a.optString("city").trim()
        if (explicit.isNotEmpty()) {
            return JSONObject().put("ok", true).put("city", explicit).put("district", "")
                .put("source", "user_specified").put("stale", false)
        }
        return location.getLocation(refresh = a.optBoolean("refresh", false))
    }

    private fun getWeather(a: JSONObject): JSONObject {
        var city = a.optString("city").trim()
        if (city.isEmpty()) {
            city = location.cachedCity(30 * 60_000L)
            if (city.isEmpty()) city = location.defaultCity()
            if (city.isEmpty()) {
                val loc = location.getLocation(false, 2500L)
                if (loc.optBoolean("ok")) city = loc.optString("city")
            }
        }
        if (city.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "need_city")
                .put("message", "请告诉我你要查询哪个城市，或在设置里填写默认城市")
        }
        val t0 = SystemClock.elapsedRealtime()
        val r = weather.getWeather(
            city = city,
            whenRaw = a.optString("when", "today"),
            needRaw = a.optString("need", "general"),
            refresh = a.optBoolean("refresh", false),
        )
        val cached = r.optBoolean("cached", false)
        recordLat(if (cached) "weather_cache" else "weather_cold", SystemClock.elapsedRealtime() - t0)
        return r
    }

    private fun recordLat(key: String, ms: Long) {
        try {
            com.deskpet.eyes.core.metrics.LatencyRegistry.record(key, ms)
        } catch (_: Exception) {
        }
    }

    /**
     * Phase 8：复杂分析/规划/比较/长上下文时，让更强文本模型辅助思考；简单问答不调用。
     * 复用现有 LlmGateway（统一用量/费用/统计），结果由当前 Realtime/文本模型负责自然表达。
     */
    private fun deepThink(a: JSONObject): JSONObject {
        val q = a.optString("question").trim().take(600)
        if (q.isEmpty()) return error("missing_question")
        val bg = a.optString("context").trim().take(600)
        val user = if (bg.isBlank()) q else "背景：$bg\n问题：$q"
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content",
                "你是朵朵的深度思考助手。请针对用户问题给出准确、可执行的分析，控制在 350 字以内：先给结论，再给2-4条核心理由/方案对比/步骤；" +
                    "不要用 Markdown 标题、表格、星号或 emoji（结果会被口语化转述）；不确定或需要实时数据时明确指出，不要编造。"))
            .put(JSONObject().put("role", "user").put("content", user))
        val r = com.deskpet.eyes.core.ai.LlmGateway.get(appCtx).compatibleChat(
            task = "deep_think", model = "qwen-plus", messages = messages, tools = null,
            maxTokens = 480, temperature = 0.4, timeoutSec = 30, budgeted = false,
        )
        if (!r.ok || r.content.isBlank()) {
            return error(r.error.ifBlank { "deep_think_failed" })
                .put("message", "深入思考暂时不可用，可以用自己的判断先回答，并说明不确定")
        }
        return ok().put("answer", r.content.trim().take(1800))
            .put("model", r.model).put("ms", r.ms)
            .put("tokens_in", r.tokensIn).put("tokens_out", r.tokensOut)
    }

    private fun searchInformation(a: JSONObject): JSONObject {
        val q = a.optString("query").trim()
        if (q.isEmpty()) return error("missing_query")
        val fresh = a.optString("freshness", "")
        val refresh = a.optBoolean("refresh", false)
        // 同步缓存命中：直接给答案，不排队不收费
        if (!refresh) information.peekCache(q, fresh)?.let { return it }
        val settings = com.deskpet.eyes.voice.VoiceStore(appCtx).load()
        if (settings.asyncSearchEnabled) {
            // P4.9 慢任务后台执行：工具毫秒级返回「正在查询」，结果稍后主动告知
            val t0 = SystemClock.elapsedRealtime()
            val origin = if (originTerminal.isNotBlank()) "term:$originTerminal" else "voice"
            val ack = com.deskpet.eyes.core.tasks.AsyncTaskCenter.submitSearch(appCtx, q, fresh, refresh, origin)
            recordLat("search_ack", SystemClock.elapsedRealtime() - t0)
            return ack
        }
        val t0 = SystemClock.elapsedRealtime()
        val r = information.search(q, fresh, refresh)
        recordLat("search_ack", SystemClock.elapsedRealtime() - t0)
        return r
    }

    private fun createConditionalReminder(a: JSONObject): JSONObject {
        val trigger = a.optString("trigger").trim()
        val msg = a.optString("message").trim()
        if (trigger.isEmpty() || msg.isEmpty()) return error("missing_trigger_or_message")
        val p = com.deskpet.eyes.EngineHolder.proactive
            ?: return JSONObject().put("ok", false).put("error", "proactive_unavailable")
                .put("message", "条件提醒暂不可用")
        return p.addCondition(trigger, msg)
    }

    // ---------------- P5.1 家庭留言 ----------------

    private val household get() = com.deskpet.eyes.core.household.HouseholdManager.get(appCtx)

    /** 当前说话人（声纹识别结果，带时效校验）；UNKNOWN 时留言工具会明确报错，不猜测身份。 */
    private fun currentSpeaker(): com.deskpet.eyes.core.household.SpeakerId {
        speakerOverrideProvider?.invoke()?.let { return it }
        val v = com.deskpet.eyes.EngineHolder.voice
        val spk = v?.householdManager()?.identityFresh()
            ?: com.deskpet.eyes.core.household.SpeakerId.UNKNOWN
        return spk
    }

    /** latest 解析：说话人最近发出（sent）/ 最近收到（received）的一条。 */
    private fun resolveMessageId(rawId: String, direction: String): String {
        if (rawId.isNotBlank() && !rawId.equals("latest", true)) return rawId
        val spk = currentSpeaker()
        val arr = household.listMessages(
            scope = if (direction == "sent") "sent" else "received", limit = 1,
        )
        return arr.optJSONObject(0)?.optString("id").orEmpty()
    }

    private fun parseTimeFlexible(raw: String): Long {
        val t = raw.trim()
        if (t.isEmpty()) return 0L
        t.toLongOrNull()?.let { return it }
        val fmts = listOf(
            "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm",
            "MM-dd HH:mm", "HH:mm",
        )
        for (f in fmts) {
            try {
                val p = java.text.SimpleDateFormat(f, java.util.Locale.CHINA)
                p.isLenient = false
                val d = p.parse(t) ?: continue
                val cal = java.util.Calendar.getInstance()
                if (f == "HH:mm") {
                    cal.set(java.util.Calendar.HOUR_OF_DAY, d.hours)
                    cal.set(java.util.Calendar.MINUTE, d.minutes)
                    cal.set(java.util.Calendar.SECOND, 0)
                    // HH:mm 已过去 → 算明天
                    if (cal.timeInMillis <= System.currentTimeMillis()) cal.add(java.util.Calendar.DAY_OF_YEAR, 1)
                    return cal.timeInMillis
                }
                cal.time = d
                if (f == "MM-dd HH:mm") cal.set(java.util.Calendar.YEAR, java.util.Calendar.getInstance().get(java.util.Calendar.YEAR))
                return cal.timeInMillis
            } catch (_: Exception) {
            }
        }
        return -1L
    }

    private fun leaveMessage(a: JSONObject): JSONObject {
        val to = com.deskpet.eyes.core.household.SpeakerId.resolve(
            a.optString("to"), householdMembers(), currentSpeaker(),
        )
        if (to == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) {
            return error("unknown_recipient")
                .put("message", "无法确定接收人，请先 list_messages 或告诉我收件人是哪位家人")
        }
        if (to == currentSpeaker() && currentSpeaker() != com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) {
            return error("self_message").put("message", "接收人和留言人是同一个人")
        }
        val after = parseTimeFlexible(a.optString("deliver_after"))
        if (after < 0) return error("invalid_deliver_after").put("message", "时间格式无法解析，请先用 calculate_date 换算")
        val ws = parseTimeFlexible(a.optString("window_start"))
        if (ws < 0) return error("invalid_window_start")
        val we = parseTimeFlexible(a.optString("window_end"))
        if (we < 0) return error("invalid_window_end")
        val exp = parseTimeFlexible(a.optString("expires_at"))
        if (exp < 0) return error("invalid_expires_at")
        return household.createMessage(
            sender = currentSpeaker(),
            recipient = to,
            content = a.optString("content"),
            privacy = a.optString("privacy", "NORMAL"),
            priority = if (a.optString("priority").equals("HIGH", true)) 1 else 0,
            deliverAfter = after, windowStart = ws, windowEnd = we, expiresAt = exp,
            repeatMs = a.optInt("repeat_minutes", 0).coerceIn(0, 60 * 24 * 30) * 60_000L,
        )
    }

    private fun replyMessage(a: JSONObject): JSONObject {
        val id = resolveMessageId(a.optString("message_id"), "received")
        if (id.isEmpty()) return error("message_not_found")
        return household.replyMessage(id, currentSpeaker(), a.optString("content"))
    }

    private fun listMessages(a: JSONObject): JSONObject {
        val spk = currentSpeaker()
        if (spk == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) {
            return error("unknown_speaker").put("message", "无法确认你的身份，暂时不能查询家庭留言")
        }
        return JSONObject().put("ok", true)
            .put("messages", household.listMessages(
                a.optString("scope", "all"), a.optString("status"),
                a.optInt("limit", 10), spk,
            ))
    }

    private fun updateMessage(a: JSONObject): JSONObject {
        val id = resolveMessageId(a.optString("message_id"), "sent")
        if (id.isEmpty()) return error("message_not_found")
        return household.updateMessage(id, a.optString("content"), currentSpeaker())
    }

    private fun cancelMessage(a: JSONObject): JSONObject {
        val id = resolveMessageId(a.optString("message_id"), "sent")
        if (id.isEmpty()) return error("message_not_found")
        return household.cancelMessage(id, currentSpeaker())
    }

    private fun getMessageStatus(a: JSONObject): JSONObject {
        val id = resolveMessageId(a.optString("message_id"), a.optString("scope", "sent"))
        if (id.isEmpty()) return error("message_not_found")
        return household.getStatus(id, currentSpeaker())
    }

    private fun acknowledgeMessage(): JSONObject = household.acknowledge(currentSpeaker())

    private fun householdMembers(): List<com.deskpet.eyes.core.household.MemberInfo> {
        val v = com.deskpet.eyes.EngineHolder.voice ?: return emptyList()
        return try {
            com.deskpet.eyes.core.household.SpeakerProfileStore.get(appCtx).members()
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ---------------- 任务 / 闹钟 ----------------

    private fun snoozeTask(a: JSONObject): JSONObject {
        val minutes = a.optInt("minutes", 5).coerceIn(1, 240)
        val taskId = a.optString("task_id").trim()
        val alarm = EngineHolder.alarm
        if (taskId.isEmpty() && alarm?.hasActive() == true) {
            alarm.snooze(minutes)
            return ok().put("minutes", minutes).put("message", "已推迟 ${minutes} 分钟提醒")
        }
        if (taskId.isNotEmpty()) {
            return tasks.update(JSONObject().put("task_id", taskId).put("in_minutes", minutes))
        }
        return JSONObject().put("ok", false).put("error", "no_active_alarm").put("message", "当前没有正在响的提醒可以推迟")
    }

    private fun stopAlarm(a: JSONObject): JSONObject {
        val alarm = EngineHolder.alarm
        if (alarm?.hasActive() == true) {
            alarm.stopRinging("voice_tool")
            return ok().put("stopped", true).put("message", "已停止响铃")
        }
        val taskId = a.optString("task_id").trim()
        if (taskId.isNotEmpty()) {
            val r = tasks.cancel(JSONObject().put("task_id", taskId))
            if (r.optBoolean("ok")) return r.put("stopped", true)
            return r
        }
        return ok().put("stopped", false).put("message", "当前没有正在响的闹钟")
    }

    // ---------------- 记忆 ----------------

    private fun saveMemory(a: JSONObject): JSONObject {
        val content = a.optString("content").trim()
        if (content.length !in 1..200) {
            return JSONObject().put("ok", false).put("error", "invalid_content")
                .put("message", "保存失败：内容为空或无效，请如实告诉用户没有记住")
        }
        val ref = try {
            sourceRefProvider?.invoke() ?: ""
        } catch (_: Exception) {
            ""
        }
        val r = memory.saveExplicit(
            content, a.optString("type", "EXPLICIT_MEMORY"), shared = a.optBoolean("shared", false),
            sourceRef = ref,
        )
        if (r.optBoolean("ok")) return r
        val err = r.optString("error", "save_failed")
        // 工具未保存成功：明确要求模型如实告知，不能谎称已记住
        return JSONObject()
            .put("ok", false)
            .put("error", err)
            .put("message", "保存失败（$err），请如实告诉用户这次没有记住，不要声称已经记住")
    }

    private fun searchMemory(a: JSONObject): JSONObject {
        val q = a.optString("query").trim()
        val limit = a.optInt("limit", 8).coerceIn(1, 30)
        val hits = ArrayList<com.deskpet.eyes.core.domain.Memory>()
        var retrieval = "local"
        var elapsed = 0L
        if (q.isEmpty()) {
            hits.addAll(repos.memories.listActive(limit = limit))
        } else {
            // P5.7 显式回忆统一走 MemorySearch2 混合检索；命中弱时允许一次低成本模型语义重排
            // （带 5 分钟缓存与预算约束），查询扩展复用内置同义词/二元组逻辑。
            var usedFallback = false
            try {
                val r2 = com.deskpet.eyes.core.memory.MemorySearch2(appCtx)
                    .search(q, limit, allowCloudRerank = true)
                hits.addAll(r2.hits.map { it.memory })
                retrieval = r2.retrieval
                elapsed = r2.ms
            } catch (_: Exception) {
                usedFallback = true
            }
            // 回退：旧智能检索（本地关键词+语义重排）
            if (usedFallback || hits.isEmpty()) {
                val smart = memory.searchSmart(q, limit, allowSemantic = true)
                val seen = hits.map { it.id }.toHashSet()
                for (m in smart.memories) if (m.id !in seen) hits.add(m)
                if (usedFallback) {
                    retrieval = smart.retrieval
                    elapsed = smart.elapsedMs
                }
            }
            // 语义补充：问"喜欢/偏好什么"时，把同领域（或全部）偏好记忆一并纳入，避免关键词未命中
            val wantsPref = listOf("喜欢", "偏好", "口味", "爱好", "兴趣", "爱喝", "爱吃", "习惯").any { q.contains(it) }
            if (wantsPref) {
                val domain = com.deskpet.eyes.core.memory.MemoryRules.domainOf(q)
                val prefs = repos.memories.listActive(limit = 100).filter { m ->
                    m.type == com.deskpet.eyes.core.domain.MemoryType.PREFERENCE &&
                        (domain == null || com.deskpet.eyes.core.memory.MemoryRules.domainOf(m.content) == domain)
                }
                for (m in prefs) {
                    if (hits.none { it.id == m.id }) hits.add(m)
                }
            }
        }
        if (q.isNotEmpty()) repos.memories.touchUsed(hits.map { it.id })
        val arr = JSONArray()
        for (m in hits.take(limit)) arr.put(JSONObject().put("id", m.id).put("content", m.content).put("type", m.type.name))
        val profile = JSONObject()
        for (f in repos.profiles.all()) profile.put(f.key, f.value)
        return ok().put("query", q).put("hits", arr).put("count", arr.length()).put("profile", profile)
            .put("source", if (retrieval.startsWith("semantic")) "local+semantic" else "local_memory")
            .put("retrieval", retrieval).put("retrieval_ms", elapsed)
    }

    private fun updateMemory(a: JSONObject): JSONObject {
        val content = a.optString("content").trim()
        if (content.isEmpty()) return error("missing_content")
        var id = a.optString("id").trim()
        if (id.isEmpty()) {
            val q = a.optString("query").trim()
            if (q.isEmpty()) return error("missing_id_or_query")
            val hit = repos.memories.search(q, limit = 1).firstOrNull() ?: return error("memory_not_found")
            id = hit.id
        }
        val updated = memory.updateMemory(id, content)
        return if (updated) ok().put("id", id).put("content", content).put("message", "记忆已更新")
        else error("memory_not_found")
    }

    private fun forgetMemory(a: JSONObject): JSONObject {
        val id = a.optString("id").trim()
        val q = a.optString("query").trim()
        val n = when {
            id.isNotEmpty() -> memory.forgetById(id)
            q.isNotEmpty() -> memory.forget(q)
            else -> return error("missing_id_or_query")
        }
        return ok().put("forgotten", n).put("message", if (n > 0) "已遗忘 $n 条记忆" else "没有找到对应的记忆")
    }

    private fun sanitizeCaptureArgs(args: JSONObject): String {
        return try {
            val copy = JSONObject(args.toString())
            for (k in listOf("password", "token", "api_key", "apikey", "key", "secret")) {
                if (copy.has(k)) copy.put(k, "[REDACTED]")
            }
            copy.toString().take(600)
        } catch (_: Exception) {
            "{}"
        }
    }

    private fun markFeedback(a: JSONObject): JSONObject {
        val label = a.optString("label", "poor_quality").trim().ifBlank { "poor_quality" }
        val note = a.optString("note", "").take(200)
        val r = try { com.deskpet.eyes.core.capture.CaptureStore.markLastTurn(label, note) } catch (_: Exception) { JSONObject() }
        return ok().put("marked", r.optBoolean("ok")).put("label", label).put("turn", r.optString("turn"))
    }

    // ---------------- Phase 7.8 自然语言管理 ----------------

    private fun managePreferences(a: JSONObject): JSONObject {
        val prefs = com.deskpet.eyes.core.prefs.UserPreferences
        val action = a.optString("action", "set").trim().lowercase().ifBlank { "set" }
        val owner = try {
            // Phase 8：优先使用当前线程/终端作用域身份，避免读到手机全局最近说话人
            com.deskpet.eyes.core.household.MemoryScopeContext.currentOwner.ifBlank {
                currentSpeaker().id.takeIf { it != "unknown" } ?: ""
            }
        } catch (_: Exception) {
            ""
        }
        if (action == "list") {
            val r = prefs.list(appCtx, owner)
            return r.put("speaker", owner.ifBlank { "unknown" })
                .put("available_keys", JSONArray(prefs.KEYS.keys.toList()))
        }
        val key = a.optString("key", "address_name").trim().lowercase()
        if (!prefs.KEYS.containsKey(key)) {
            return error("unknown_key").put("message", "不支持的设置项：$key")
        }
        val scopeIn = a.optString("scope", "auto").trim().lowercase()
        // 身份未知（尚未声纹确认）时，auto/personal 自动归为家庭共同设置，避免偏好丢失；可后续再分人
        val (scope, scopeOwner) = prefs.resolveScope(key, scopeIn, owner)
            ?: if (scopeIn == "household") prefs.SCOPE_HOUSEHOLD to ""
            else prefs.SCOPE_HOUSEHOLD to ""
        if (action == "get") {
            val v = prefs.get(appCtx, key, scope, scopeOwner)
            return JSONObject().put("ok", true).put("key", key).put("scope", scope)
                .put("value", v?.optString("value") ?: JSONObject.NULL)
        }
        if (action == "reset") {
            return prefs.reset(appCtx, key, scope, scopeOwner)
        }
        val value = a.optString("value").trim()
        if (value.isEmpty()) return error("missing_value").put("message", "需要提供新的设置值")
        val r = prefs.set(appCtx, key, value, scope, scopeOwner, by = owner.ifBlank { "unknown" })
        if (!r.optBoolean("ok")) return r
        // 立即生效/同步副作用
        when (key) {
            "volume" -> {
                val v = r.optString("value").toFloatOrNull() ?: 1f
                try {
                    com.deskpet.eyes.EngineHolder.voice?.setOutputGainNow(v)
                } catch (_: Exception) {
                }
                r.put("effect", "volume_applied=$v（家庭音量，立即生效于语音播报）")
            }
            "proactive_paused_until" -> {
                r.put("effect", "已暂停主动打扰至 ${com.deskpet.eyes.core.assistant.TimeProvider.formatIso(r.optString("value").toLongOrNull() ?: 0L)}")
            }
            "address_name" -> {
                try {
                    memory.saveExplicit("用户希望被称呼为$value", "BASIC_INFO", shared = false, sourceRef = sourceRefProvider?.invoke() ?: "")
                } catch (_: Exception) {
                }
                r.put("effect", "之后会称呼用户为「$value」")
            }
            "answer_length", "humor", "followup_freq" -> r.put("effect", "之后的回答风格会按此调整")
        }
        try {
            com.deskpet.eyes.core.metrics.RuntimeStats.event("pref_set", meta = JSONObject().put("key", key).put("scope", scope))
        } catch (_: Exception) {
        }
        return r.put("ok", true)
    }

    private fun scheduleChat(a: JSONObject): JSONObject {
        val min = a.optDouble("after_minutes", Double.NaN)
        if (min.isNaN() || min < 1 || min > 24 * 60) {
            return error("invalid_after_minutes").put("message", "需要 1~1440 分钟之后")
        }
        val pr = com.deskpet.eyes.EngineHolder.proactive
            ?: return error("proactive_unavailable").put("message", "主动提醒暂不可用")
        return pr.scheduleChat(min.toInt(), a.optString("message", ""))
    }

    private fun explainReminder(a: JSONObject): JSONObject {
        val limit = a.optInt("limit", 3).coerceIn(1, 10)
        val pr = com.deskpet.eyes.EngineHolder.proactive
        val log = pr?.recentDecisionLog() ?: JSONArray()
        val recent = JSONArray()
        val start = (log.length() - limit).coerceAtLeast(0)
        for (i in log.length() - 1 downTo start) {
            log.optJSONObject(i)?.let { recent.put(it) }
        }
        return ok().put("recent_proactive", recent)
            .put("paused_until", com.deskpet.eyes.core.prefs.UserPreferences.proactivePausedUntil(appCtx))
            .put("proactive_state", pr?.let { JSONObject(it.stateJson()) } ?: JSONObject())
            .put("note", "这是本地记录的真实决策来源；按这些信息诚实解释，不要编造")
    }

    private fun getPendingItems(a: JSONObject): JSONObject {
        val limit = a.optInt("limit", 10).coerceIn(1, 30)
        val tasksRes = try {
            tasks.list(JSONObject().put("status", "active").put("limit", limit)).optJSONArray("tasks") ?: JSONArray()
        } catch (_: Exception) {
            JSONArray()
        }
        val goals = JSONArray()
        try {
            for (g in com.deskpet.eyes.core.agent.AgentStore(appCtx).activeGoals(limit)) goals.put(g.toJson())
        } catch (_: Exception) {
        }
        val messages = try {
            val spk = currentSpeaker()
            if (spk == com.deskpet.eyes.core.household.SpeakerId.UNKNOWN) JSONArray()
            else household.listMessages("all", "", limit, spk)
        } catch (_: Exception) {
            JSONArray()
        }
        val conditions = try {
            JSONArray(com.deskpet.eyes.EngineHolder.proactive?.conditionsJson() ?: "[]")
        } catch (_: Exception) {
            JSONArray()
        }
        val chats = try {
            com.deskpet.eyes.EngineHolder.proactive?.scheduledChatsJson() ?: JSONArray()
        } catch (_: Exception) {
            JSONArray()
        }
        return ok().put("tasks", tasksRes).put("goals", goals).put("messages", messages)
            .put("conditions", conditions).put("scheduled_chats", chats)
            .put("counts", JSONObject().put("tasks", tasksRes.length()).put("goals", goals.length())
                .put("messages", messages.length()).put("conditions", conditions.length()).put("scheduled_chats", chats.length()))
    }

    private fun deviceList(): JSONObject {
        val arr = JSONArray()
        for (d in repos.devices.list()) {
            arr.put(JSONObject().put("id", d.id).put("role", d.role.wire).put("name", d.name).put("capabilities", JSONObject(d.capabilitiesJson)))
        }
        return ok().put("devices", arr)
    }

    private fun ok() = JSONObject().put("ok", true)
    private fun error(code: String) = JSONObject().put("ok", false).put("error", code)

    companion object {
        private const val TAG = "DeskPetVoice"
        private val TASK_TOOLS = setOf(
            "create_task", "update_task", "cancel_task", "snooze_task", "stop_alarm", "create_conditional_reminder",
        )
    }
}
