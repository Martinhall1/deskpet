package com.deskpet.eyes.core.chat

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.core.ai.ChatMsg
import com.deskpet.eyes.core.ai.LlmGateway
import com.deskpet.eyes.core.assistant.TimeProvider
import com.deskpet.eyes.core.capture.CaptureFeedback
import com.deskpet.eyes.core.capture.CaptureStore
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.household.MemoryScopeContext
import com.deskpet.eyes.core.household.SpeakerId
import com.deskpet.eyes.core.household.SpeakerProfileStore
import com.deskpet.eyes.core.memory.ContextBuilder
import com.deskpet.eyes.core.memory.MemoryDecisionEngine
import com.deskpet.eyes.core.memory.MemoryManager
import com.deskpet.eyes.core.metrics.RuntimeStats
import com.deskpet.eyes.core.tools.ToolExecutor
import com.deskpet.eyes.core.tools.ToolRegistry
import com.deskpet.eyes.voice.DEFAULT_SYSTEM_PROMPT
import com.deskpet.eyes.voice.VoiceSession
import com.deskpet.eyes.voice.VoiceStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors

/** 统一文本对话输入（独立于 Realtime 语音会话）。 */
data class UnifiedChatRequest(
    val text: String,
    val terminalId: String,
    val terminalType: String = "text",
    val sessionId: String = "",
    val identity: String = "",
    val timestamp: Long = 0L,
    val requestId: String = "",
    val dataClass: String = "",
)

/** 统一文本对话输出。 */
data class UnifiedChatResponse(
    val ok: Boolean,
    val reply: String = "",
    val model: String = "",
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val ms: Long = 0,
    val error: String = "",
    val terminalId: String = "",
    val owner: String = "",
    val toolCalls: Int = 0,
    val dedup: Boolean = false,
)

/**
 * 小爱接入：统一文本对话核心（与 HTTP 传输层解耦，未来可原样迁到 NAS）。
 *
 * 复用现有全部能力，不新建第二套系统：
 * - 人格/提示词：VoiceStore.systemPrompt + TimeProvider + PersonaEngine + 家庭成员花名册；
 * - 记忆：ContextBuilder（画像/共享记忆/长期偏好/临时回忆）、save_memory 等工具、MemoryDecisionEngine 异步决策；
 * - 工具：ToolRegistry + ToolExecutor（时间/天气/信息/任务/提醒/留言/偏好/自主计划）；
 * - 模型网关：LlmGateway.compatibleChat（DashScope OpenAI 兼容，用量/预算/统计统一记账）；
 * - 统计与采集：RuntimeStats + CaptureStore（系统提示词快照/终端事件）。
 *
 * 多终端上下文：短期会话按 conversation_id="term:<terminalId>" 独立存储在主 DB messages 表，
 * 长期记忆/人格/任务共享；不读取 XiaoGPT 自带的 system prompt 与历史，避免重复注入。
 * 身份：小爱默认家庭共享终端；无原始音频声纹证据，绝不继承桌宠最近一次识别的说话人。
 */
class UnifiedChatService private constructor(ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val db: DeskPetDb get() = DeskPetDb.get(appCtx)
    private val registry = TerminalRegistry.get(appCtx)
    private val gateway = LlmGateway.get(appCtx)
    private val memory = MemoryManager(appCtx)
    private val contextBuilder = ContextBuilder(appCtx)

    private val memExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-terminal-mem").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }
    }

    /** 声明身份的内存缓存：terminalId -> (owner, ts)，30 分钟有效；不使用声纹/桌宠身份。 */
    private val declared = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()

    /** 最近 12 次终端请求的诊断轨迹（不含完整原文；仅内存，调试命令查看，不落盘/不入库）。 */
    private val trace = java.util.Collections.synchronizedList(ArrayList<JSONObject>())

    /** 幂等去重缓存：key -> (expireAt, response)。 */
    private val dedup = object : LinkedHashMap<String, Pair<Long, UnifiedChatResponse>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, UnifiedChatResponse>>?): Boolean =
            size > 64
    }

    /** Phase 8：工具级幂等（重复 tool_call 在短窗口内直接复用结果，避免重复创建提醒/留言/播报）。 */
    private val toolIdem = object : LinkedHashMap<String, Pair<Long, JSONObject>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, JSONObject>>?): Boolean =
            size > 64
    }

    /** 当前请求的数据类别（real/auto_test/debug/mock），用于保护真实记忆不被调试/自动化数据改写。 */
    private val currentDataClass = ThreadLocal<String>()

    private val memoryMutatingTools = setOf(
        "save_memory", "remember", "memory.save", "update_memory", "forget_memory", "memory.forget",
    )

    private val mutatingTools = setOf(
        "create_task", "leave_message", "reply_message", "schedule_chat", "xiaomi_speak",
        "create_conditional_reminder", "save_memory",
    )

    init {
        try {
            CaptureStore.init(appCtx)
        } catch (_: Exception) {
        }
        try {
            com.deskpet.eyes.core.tasks.AsyncTaskCenter.init(appCtx)
            com.deskpet.eyes.core.tasks.AsyncTaskCenter.onTerminalResult = { job -> deliverTerminalAsync(job) }
            com.deskpet.eyes.core.tasks.AsyncTaskCenter.onTerminalUndelivered = { job -> storeTerminalPending(job) }
        } catch (_: Exception) {
        }
    }

    // ---------------- Phase 8：终端异步结果（小爱搜索由小爱自己回答，不进手机语音） ----------------

    private fun terminalIdOfOrigin(origin: String): String =
        origin.removePrefix("term:").trim().ifBlank { TerminalRegistry.DEFAULT_TERMINAL_ID }

    private fun deliverTerminalAsync(job: com.deskpet.eyes.core.tasks.AsyncJob): Boolean {
        val tid = terminalIdOfOrigin(job.origin)
        val text = if (job.summary.isNotBlank()) {
            "查到啦：" + job.summary.take(180)
        } else {
            "刚才查的「${job.query.take(16)}」暂时没查到。"
        }
        val say = com.deskpet.eyes.core.tts.XiaomiSpeaker.say(
            appCtx, JSONObject().put("text", text).put("dedupe_key", "job:" + job.id),
        )
        val convId = "term:$tid"
        val sessionRow = ensureTerminalSession(convId)
        insertMessage(convId, sessionRow, com.deskpet.eyes.core.domain.Ids.newId(), "assistant", text, "")
        try {
            CaptureStore.addEvent(
                appCtx, "terminal_async_result",
                JSONObject().put("terminal", tid).put("job", job.id).put("chars", text.length)
                    .put("speak_ok", say.optBoolean("ok")).put("speak_status", say.optString("status"))
                    .put("summary_len", job.summary.length),
                convId, job.id,
            )
        } catch (_: Exception) {
        }
        if (!say.optBoolean("ok")) storeTerminalPending(job)
        return true
    }

    private fun storeTerminalPending(job: com.deskpet.eyes.core.tasks.AsyncJob) {
        val tid = terminalIdOfOrigin(job.origin)
        val text = if (job.summary.isNotBlank()) "查到啦：" + job.summary.take(180)
        else "刚才查的「${job.query.take(16)}」暂时没查到。"
        try {
            val p = appCtx.getSharedPreferences("deskpet_lan", Context.MODE_PRIVATE)
            val key = "pending_async_$tid"
            val arr = try { JSONArray(p.getString(key, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
            arr.put(text)
            while (arr.length() > 3) arr.remove(0)
            p.edit().putString(key, arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun loadTerminalPending(tid: String): List<String> {
        return try {
            val p = appCtx.getSharedPreferences("deskpet_lan", Context.MODE_PRIVATE)
            val arr = JSONArray(p.getString("pending_async_$tid", "[]") ?: "[]")
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val t = arr.optString(i).trim()
                if (t.isNotEmpty()) out.add(t)
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun clearTerminalPending(tid: String) {
        try {
            appCtx.getSharedPreferences("deskpet_lan", Context.MODE_PRIVATE).edit().remove("pending_async_$tid").apply()
        } catch (_: Exception) {
        }
    }

    fun handle(req: UnifiedChatRequest, clientKey: String = ""): UnifiedChatResponse {
        val t0 = System.currentTimeMillis()
        val text = req.text.trim()
        val terminalId = req.terminalId.trim().ifBlank { "unknown" }
        if (text.isEmpty()) {
            return UnifiedChatResponse(false, error = "empty_text", terminalId = terminalId)
        }
        val terminal = registry.findById(terminalId)
            ?: TerminalConfig(terminalId, req.terminalType.ifBlank { "text" }, terminalId, "", shared = true)
        val type = req.terminalType.ifBlank { terminal.type }.ifBlank { "text" }

        // 幂等：相同 request_id 或相同客户端请求体摘要（重试）直接返回上次结果，不重复调工具/写记忆
        val dedupKey = when {
            req.requestId.isNotBlank() -> "rid:${terminalId}:${req.requestId}"
            clientKey.isNotBlank() -> "body:${terminalId}:${clientKey}"
            else -> ""
        }
        if (dedupKey.isNotEmpty()) {
            synchronized(dedup) {
                val hit = dedup[dedupKey]
                if (hit != null && hit.first > t0) return hit.second.copy(dedup = true, ms = 0)
                if (hit != null) dedup.remove(dedupKey)
            }
        }

        val owner = resolveOwner(terminal, text)
        val convId = "term:$terminalId"
        val sessionRow = ensureTerminalSession(convId)
        val history = loadHistory(convId, 14)
        val prevUserText = history.lastOrNull { it.first == "user" }?.second ?: ""
        val repeatQuestion = prevUserText.trim().isNotEmpty() && prevUserText.trim() == text
        val feedbackSignal = CaptureFeedback.classify(text, repeatQuestion).first
        val dataClass = req.dataClass.trim().ifBlank { "real" }
        currentDataClass.set(dataClass)
        val pendingAsync = loadTerminalPending(terminalId)
        val (systemPrompt, identityUnknown) = buildSystemPrompt(terminal, type, owner, text, sessionRow, pendingAsync)
        val recalledIds = try { contextBuilder.takeLastRecallIds() } catch (_: Exception) { emptyList() }
        // contextBuilder 在 buildSystemPrompt 内部运行；recallIds 在同一线程取回

        val userUuid = com.deskpet.eyes.core.domain.Ids.newId()
        insertMessage(convId, sessionRow, userUuid, "user", text, owner)

        // 采集：实际生效输入快照（整段系统提示词哈希 + 终端事件 + 召回记忆 ID + 身份/反馈信号）
        var sysHash = ""
        try {
            sysHash = CaptureStore.snapshot(appCtx, "system_prompt", systemPrompt)
            CaptureStore.addEvent(
                appCtx, "terminal_chat_start",
                JSONObject()
                    .put("terminal_id", terminalId).put("terminal_type", type)
                    .put("owner", owner).put("identity_unknown", identityUnknown)
                    .put("data_class", dataClass)
                    .put("sys_hash", sysHash).put("sys_chars", systemPrompt.length)
                    .put("history", history.size).put("request_id", req.requestId.take(40))
                    .put("recalled_ids", strArray(recalledIds.take(12)))
                    .put("recalled_count", recalledIds.size)
                    .put("pending_async", pendingAsync.size)
                    .put("repeat_question", repeatQuestion)
                    .put("feedback_signal", feedbackSignal),
                convId, req.requestId.ifBlank { userUuid },
            )
            if (feedbackSignal.isNotBlank()) {
                CaptureStore.addEvent(
                    appCtx, "user_feedback_signal",
                    JSONObject().put("kind", feedbackSignal).put("repeat", repeatQuestion).put("chars", text.length),
                    convId, req.requestId.ifBlank { userUuid },
                )
            }
        } catch (_: Exception) {
        }

        val tools = ToolRegistry.tools()
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", systemPrompt))
        for ((role, content) in history) {
            messages.put(JSONObject().put("role", role).put("content", content))
        }
        messages.put(JSONObject().put("role", "user").put("content", text))

        var reply = ""
        var modelUsed = ""
        var tokensIn = 0
        var tokensOut = 0
        var toolCount = 0
        var lastError = ""
        var ok = false
        var attemptedSave = false
        var attemptedTaskTool = false
        var attemptedSearchTool = false
        var forcedTaskRetry = false
        var forcedSearchRetry = false
        val primary = registry.model()
        val maxRounds = 6
        val roundTrace = JSONArray()
        for (round in 0 until maxRounds) {
            var r = gateway.compatibleChat(
                task = "terminal_chat", model = primary, messages = messages, tools = tools,
                maxTokens = 600, temperature = 0.5, timeoutSec = 45, budgeted = false,
            )
            // 主模型失败时（首轮）用低成本 qwen-flash 兜底一次
            if (!r.ok && round == 0 && primary != "qwen-flash") {
                val r2 = gateway.compatibleChat(
                    task = "terminal_chat", model = "qwen-flash", messages = messages, tools = tools,
                    maxTokens = 600, temperature = 0.5, timeoutSec = 45, budgeted = false,
                )
                if (r2.ok) r = r2
            }
            val rt = JSONObject()
                .put("round", round).put("ok", r.ok).put("model", r.model).put("ms", r.ms)
                .put("content_chars", r.content.length)
                .put("tool_calls", r.toolCalls?.length() ?: 0)
                .put("tokens", r.tokensIn + r.tokensOut)
                .put("error", r.error.take(80))
            roundTrace.put(rt)
            if (!r.ok) {
                lastError = r.error
                break
            }
            tokensIn += r.tokensIn
            tokensOut += r.tokensOut
            modelUsed = r.model
            val calls = r.toolCalls
            if (calls == null || calls.length() == 0) {
                reply = r.content.trim()
                ok = reply.isNotEmpty()
                if (!ok) lastError = "empty_output"
                // Phase 8：模型偶尔只口头答应“已设好提醒”却漏调工具；对明确提醒请求做一次纠正重试（仍由模型调用工具完成）
                if (ok && !forcedTaskRetry && !attemptedTaskTool && needsReminderTool(text)) {
                    forcedTaskRetry = true
                    roundTrace.put(JSONObject().put("forced_task_retry", true))
                    messages.put(
                        JSONObject().put("role", "user").put("content",
                            "【系统纠正】用户这句话明确要求设置或修改提醒/闹钟，你刚才没有调用 create_task/update_task，只是口头答应，这是不允许的。" +
                                "请现在调用 create_task（或 update_task）完成实际设置；需要核对时间可先调用 get_datetime/calculate_date。")
                    )
                    continue
                }
                if (ok && !forcedSearchRetry && !attemptedSearchTool && needsSearchTool(text)) {
                    forcedSearchRetry = true
                    roundTrace.put(JSONObject().put("forced_search_retry", true))
                    messages.put(
                        JSONObject().put("role", "user").put("content",
                            "【系统纠正】用户这句话需要查询公开/实时信息或天气，你刚才没有调用 search_information 或 get_weather，只是口头说正在查，这是不允许的。" +
                                "请现在调用 search_information（或 get_weather）获取真实结果，再根据返回内容回答；不要编造价格/天气/新闻。")
                    )
                    continue
                }
                break
            }
            // 记录 assistant 的工具调用请求
            val asst = JSONObject().put("role", "assistant")
                .put("content", r.content.ifBlank { JSONObject.NULL })
                .put("tool_calls", calls)
            messages.put(asst)
            val toolNames = JSONArray()
            val toolResults = JSONArray()
            for (i in 0 until calls.length()) {
                val tc = calls.optJSONObject(i) ?: continue
                val callId = tc.optString("id")
                val fn = tc.optJSONObject("function") ?: JSONObject()
                val name = fn.optString("name")
                val args = try {
                    JSONObject(fn.optString("arguments").ifBlank { "{}" })
                } catch (_: Exception) {
                    JSONObject()
                }
                val result = runTool(name, args, owner, identityUnknown, terminal, userUuid)
                toolCount++
                if (name == "save_memory") attemptedSave = true
                if (name in TASK_TOOLS) attemptedTaskTool = true
                if (name in SEARCH_TOOLS) attemptedSearchTool = true
                toolNames.put(name)
                toolResults.put(
                    JSONObject().put("name", name).put("ok", result.optBoolean("ok"))
                        .put("status", result.optString("status").take(24))
                        .put("error", result.optString("error").take(40))
                        .put("id", result.optString("id").take(64))
                )
                messages.put(
                    JSONObject().put("role", "tool").put("tool_call_id", callId)
                        .put("name", name).put("content", result.toString().take(4000))
                )
            }
            rt.put("tool_names", toolNames).put("tool_results", toolResults)
            try {
                CaptureStore.addEvent(
                    appCtx, "terminal_tool_turn",
                    JSONObject().put("terminal_id", terminalId).put("tools", calls.length())
                        .put("names", toolNames).put("results", toolResults).put("round", round),
                    convId, req.requestId.ifBlank { userUuid },
                )
            } catch (_: Exception) {
            }
        }

        // 显式“记住…”的确定性兜底：模型偶尔只口头答应却漏调 save_memory，这里补调同一记忆写入入口（不另建记忆系统）
        var autoSaved = false
        if (ok && !attemptedSave) {
            val fact = explicitRememberContent(text)
            if (fact.isNotEmpty()) {
                val args = JSONObject().put("content", fact).put("type", "EXPLICIT_MEMORY")
                    .put("shared", identityUnknown && terminal.shared)
                val r = runTool("save_memory", args, owner, identityUnknown, terminal, userUuid)
                autoSaved = r.optBoolean("ok")
                if (autoSaved) toolCount++
                Log.i(TAG, "TERMINAL_AUTO_SAVE ok=$autoSaved status=${r.optString("status")} len=${fact.length}")
            }
        }
        val ms = System.currentTimeMillis() - t0
        if (ok) {
            insertMessage(convId, sessionRow, com.deskpet.eyes.core.domain.Ids.newId(), "assistant", reply, owner)
            if (pendingAsync.isNotEmpty()) clearTerminalPending(terminalId)
        }
        // 记忆链路：与语音一致 —— processUserMessage 标记 + MemoryDecisionEngine 异步候选 + 累计4条自动整理
        // 自动化测试/Mock/调试数据不触发真实云端整理，避免污染真实长期记忆
        finalizeMemoryAsync(userUuid, sessionRow, text, owner, convId, dataClass)
        try {
            CaptureStore.addEvent(
                appCtx, "terminal_turn",
                JSONObject()
                    .put("terminal_id", terminalId).put("terminal_type", type)
                    .put("user_text", text.take(400)).put("assistant_text", reply.take(1200))
                    .put("status", if (ok) "ok" else "error").put("error", lastError.take(80))
                    .put("model", modelUsed).put("ms", ms)
                    .put("tokens_in", tokensIn).put("tokens_out", tokensOut)
                    .put("tools", toolCount).put("owner", owner).put("identity_unknown", identityUnknown)
                    .put("data_class", dataClass)
                    .put("recalled_ids", strArray(recalledIds.take(12)))
                    .put("recalled_count", recalledIds.size)
                    .put("context_hash", sysHash)
                    .put("repeat_question", repeatQuestion)
                    .put("feedback_signal", feedbackSignal)
                    .put("request_id", req.requestId.take(64)),
                convId, req.requestId.ifBlank { userUuid },
            )
        } catch (_: Exception) {
        }

        val resp = UnifiedChatResponse(
            ok = ok, reply = reply, model = modelUsed, tokensIn = tokensIn, tokensOut = tokensOut,
            ms = ms, error = lastError, terminalId = terminalId, owner = owner, toolCalls = toolCount,
        )
        if (ok && dedupKey.isNotEmpty()) {
            synchronized(dedup) {
                val ttl = if (dedupKey.startsWith("rid:")) 300_000L else 60_000L
                dedup[dedupKey] = (System.currentTimeMillis() + ttl) to resp
            }
        }
        trace.add(
            JSONObject()
                .put("ts", t0).put("terminal", terminalId).put("type", type)
                .put("owner", owner).put("ok", ok).put("ms", ms).put("tools", toolCount)
                .put("text_chars", text.length).put("reply_chars", reply.length)
                .put("auto_saved", autoSaved)
                .put("error", lastError.take(80)).put("rounds", roundTrace)
        )
        synchronized(trace) {
            while (trace.size > 12) trace.removeAt(0)
        }
        try {
            RuntimeStats.event(
                "terminal_chat", ms = ms, source = RuntimeStats.SRC_REAL,
                meta = JSONObject()
                    .put("terminal_id", terminalId).put("terminal_type", type)
                    .put("ok", ok).put("model", modelUsed)
                    .put("tokens", tokensIn + tokensOut).put("tools", toolCount)
                    .put("identity_known", owner.isNotBlank()).put("dedup", false),
            )
        } catch (_: Exception) {
        }
        try {
            CaptureStore.addEvent(
                appCtx, "terminal_chat_done",
                JSONObject().put("ok", ok).put("ms", ms).put("tools", toolCount)
                    .put("model", modelUsed).put("tokens", tokensIn + tokensOut)
                    .put("reply_chars", reply.length).put("error", lastError.take(80)),
                convId, req.requestId.ifBlank { userUuid },
            )
        } catch (_: Exception) {
        }
        Log.i(
            TAG,
            "TERMINAL_CHAT terminal=$terminalId type=$type owner=${owner.ifBlank { "shared" }} ok=$ok " +
                "ms=$ms tools=$toolCount tokens=$tokensIn/$tokensOut model=$modelUsed chars=${reply.length}",
        )
        return resp
    }

    // ---------------- 身份 ----------------

    private fun resolveOwner(terminal: TerminalConfig, text: String): String {
        val now = System.currentTimeMillis()
        // Phase 8 Review：当前消息里的明确身份声明/更正永远优先于 30 分钟历史缓存与默认身份；
        // 小爱等家庭共享终端未声明时保持 owner=""（不继承桌宠声纹/其他成员）。
        val detected = detectIdentityDeclaration(text)
        if (detected.isNotBlank()) {
            declared[terminal.id] = detected to now
            Log.i(TAG, "TERMINAL_IDENTITY_DECLARED terminal=${terminal.id} owner=$detected priority=current")
            return detected
        }
        val mem = declared[terminal.id]
        if (mem != null && now - mem.second < 30 * 60_000L) {
            val o = mem.first
            if (o.isNotBlank()) return o
        }
        // 默认身份（设置项，显式配置才生效）
        if (terminal.defaultIdentity.isNotBlank()) return terminal.defaultIdentity
        return ""
    }

    /** 自然身份声明：仅匹配家庭成员花名册里的姓名/昵称/称呼，不做声纹推断。 */
    private fun detectIdentityDeclaration(text: String): String {
        val m = Regex("(?:我是|我叫|叫我|喊我)([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})").find(text) ?: return ""
        val cand = m.groupValues[1].trim()
        if (cand.isEmpty()) return ""
        val members = try {
            SpeakerProfileStore.get(appCtx).members()
        } catch (_: Exception) {
            emptyList()
        }
        for (mbr in members) {
            val names = listOf(mbr.name, mbr.nickname, mbr.callName).filter { it.isNotBlank() }
            if (names.any { it == cand || it.contains(cand) || cand.contains(it) }) {
                return mbr.speakerId.id
            }
        }
        return ""
    }

    // ---------------- 提示词 ----------------

    private fun buildSystemPrompt(
        terminal: TerminalConfig,
        type: String,
        owner: String,
        text: String,
        sessionRow: Long,
        pendingAsync: List<String> = emptyList(),
    ): Pair<String, Boolean> {
        val base = try {
            VoiceStore(appCtx).load().systemPrompt.ifBlank { DEFAULT_SYSTEM_PROMPT }
        } catch (_: Exception) {
            DEFAULT_SYSTEM_PROMPT
        }
        val timeSuffix = try { TimeProvider.promptContext() } catch (_: Exception) { "" }
        val identityUnknown = owner.isBlank()
        val personaSuffix = try {
            MemoryScopeContext.withScopedOwner(owner) {
                EngineHolder.persona?.promptSuffix() ?: ""
            }
        } catch (_: Exception) {
            ""
        }
        // 上下文：用独立 conversationId，避免把手机语音历史或本终端短期历史重复注入；
        // 长期记忆/共享画像/偏好仍走同一 ContextBuilder（身份由 ThreadLocal 作用域决定）。
        val ctxSuffix = try {
            MemoryScopeContext.withScopedOwner(owner) {
                contextBuilder.buildForSession("terminal-core:${terminal.id}", sessionRow, 2000, text)
            }
        } catch (_: Exception) {
            ""
        }
        // Phase 8：近期其他终端/手机语音聊过的话题线索（有限时间窗+长度），用于按明确语义接续，不注入完整历史
        val otherTopics = try {
            buildOtherTerminalTopics(terminal.id, text)
        } catch (_: Exception) {
            ""
        }
        val pendingBlock = if (pendingAsync.isEmpty()) "" else buildString {
            append("\n\n【上次异步查询结果（尚未告知用户）】\n")
            for (p in pendingAsync.take(3)) append("- ").append(p).append('\n')
            append("如果与本轮相关或用户问起，请自然告知；未问起可简短提一句。\n")
        }
        val roster = try {
            SpeakerProfileStore.get(appCtx).rosterText(SpeakerId.from(owner.ifBlank { "unknown" }))
        } catch (_: Exception) {
            ""
        }
        val terminalHint = buildString {
            append("\n\n【当前终端】\n")
            append("你正在通过「${terminal.name}」（终端类型：$type，终端ID：${terminal.id}）和家人交流。\n")
            if (type.contains("xiaomi", true) || type.contains("speaker", true)) {
                append("你的文字回答会被小爱音箱语音播报：继续使用自然口语短句，不要 Markdown、列表、星号、井号或 emoji。\n")
            } else {
                append("这是文字终端，回答可简洁自然。\n")
            }
            append("该终端与手机桌宠的语音会话相互独立：短期对话不共享，但长期记忆、人格、家庭任务与提醒是同一个朵朵。\n")
            append("用户说“提醒我…/设个闹钟/定个时/叫我…”时，必须先调用 create_task（修改/取消则 update_task/cancel_task）并确认返回 ok=true 后才能说已经设置好，不能只口头答应。\n")
            append("当前对话中用户刚刚明确说出的事实或纠正（如新的名字、改了主意、条件变化）优先于历史记忆里的旧值，先按用户当前说法理解与回答，不要用旧记忆反驳用户；历史记忆只在用户没有新说明时作为参考。\n")
            append("用户明确说“记住/记一下/别忘了”并给出事实时，必须先调用 save_memory 工具保存，再回答；只有工具返回 ok=true 才能说已经记住。历史参考数据里的“待整理消息”不是已确认记忆，不能当作已经保存。\n")
            if (identityUnknown) {
                append("当前说话人身份未确认（小爱音箱默认是家庭共享终端）：不要假设说话人是哪位家人，更不要沿用手机桌宠最近一次识别的说话人。\n")
                append("如果用户明确说“我是某某/叫我某某”，本轮起视为该成员声明身份；需要身份才能做的操作（如给某位家人留言）若身份不明，先自然询问对方是谁。\n")
                append("写入家庭共享记忆时调用 save_memory 且 shared=true（本终端身份未确认时系统会自动按家庭共享保存）。\n")
            } else {
                append("当前说话人身份：$owner（来自本终端声明或默认设置，不是声纹识别结果）。和该成员有关的称呼、偏好和记忆按该身份处理。\n")
            }
            append("如果身份或对象确实不清楚且影响回答，简短问一句即可，不要反复追问。\n")
            if (roster.isNotBlank()) append("家庭成员：\n$roster\n")
        }
        val sys = base + timeSuffix + personaSuffix + ctxSuffix + otherTopics + pendingBlock +
            terminalHint + VoiceSession.TOOL_PROMPT_SUFFIX
        return sys to identityUnknown
    }

    /**
     * Phase 8：其他终端/手机语音近期用户话题线索。
     * 仅在用户本轮明确指向跨终端话题（如“我们家…安排/之前说/小爱/手机”等）且与候选消息有共同关键词时才注入；
     * 普通独立追问不会看到其他终端的原始对话，避免串话（如随口提到的数字/私事）。
     */
    private fun buildOtherTerminalTopics(selfTerminalId: String, text: String): String {
        val marker = Regex("(小爱|手机|音箱|其他终端|另一个终端|刚才在|之前说|上次说|之前聊|我们家.{0,10}(安排|计划|事)|家庭安排)")
        if (!marker.containsMatchIn(text)) return ""
        val qBigrams = bigrams(text)
        val since = System.currentTimeMillis() - 2 * 60 * 60_000L
        val selfConv = "term:$selfTerminalId"
        val out = ArrayList<String>()
        try {
            db.readableDatabase.rawQuery(
                "SELECT conversation_id,text FROM messages WHERE deleted_at IS NULL AND role='user' " +
                    "AND ts > ? AND COALESCE(conversation_id,'') != ? AND COALESCE(conversation_id,'') != '' " +
                    "AND (conversation_id LIKE 'term:%' OR conversation_id = ?) " +
                    "AND length(text) BETWEEN 4 AND 100 ORDER BY id DESC LIMIT 12",
                arrayOf(since.toString(), selfConv, com.deskpet.eyes.core.conversation.ConversationManager(appCtx).currentId()),
            ).use { c ->
                while (c.moveToNext() && out.size < 2) {
                    val conv = c.getString(0) ?: ""
                    val t = (c.getString(1) ?: "").replace('\n', ' ').trim()
                    if (t.isEmpty() || t.contains("测试") || t.startsWith("DEBUG")) continue
                    val cBigrams = bigrams(t)
                    var overlap = 0
                    for (b in cBigrams) if (qBigrams.contains(b)) overlap++
                    if (overlap < 2) continue
                    val label = if (conv.startsWith("term:")) "其他终端" else "手机桌宠"
                    out.add("- [$label] " + t.take(70))
                }
            }
        } catch (_: Exception) {
        }
        if (out.isEmpty()) return ""
        val sb = StringBuilder("\n\n【近期其他终端话题线索】\n用户本轮明确提到跨终端话题，以下是家庭共享终端里相关的最近记录（仅作背景线索，不相关的内容不要提及）：\n")
        for (l in out) sb.append(l).append('\n')
        return sb.toString()
    }

    private fun bigrams(s: String): Set<String> {
        val t = s.replace(Regex("[\\s，。,.!?！？：:；;、]"), "")
        val out = HashSet<String>()
        if (t.length < 2) return out
        for (i in 0 until t.length - 1) out.add(t.substring(i, i + 2))
        return out
    }

    // ---------------- 工具 ----------------

    private fun runTool(
        name: String,
        args: JSONObject,
        owner: String,
        identityUnknown: Boolean,
        terminal: TerminalConfig,
        userUuid: String,
    ): JSONObject {
        if (name.isBlank()) return JSONObject().put("ok", false).put("error", "unknown_tool")
        // 小爱默认家庭共享：身份未确认时 save_memory 统一写入家庭共享（避免 owner_pending 导致桌宠看不到）
        if (name == "save_memory" && identityUnknown && terminal.shared) {
            args.put("shared", true)
        }
        // 家庭留言工具依赖明确的家庭成员身份：终端身份未确认时明确拒绝，不沿用手机声纹说话人
        if (identityUnknown && name in IDENTITY_TOOLS) {
            return JSONObject().put("ok", false).put("error", "identity_unknown")
                .put("message", "当前终端还没有确认说话人身份，不能使用家庭留言/传话工具；请先告诉朵朵你是谁")
        }
        // 调试/Mock 数据不写入真实长期记忆（避免测试覆盖真实人物关系/偏好）
        val dc = currentDataClass.get() ?: "real"
        if ((dc == "debug" || dc == "mock") && name in memoryMutatingTools) {
            return JSONObject().put("ok", false).put("error", "debug_memory_readonly")
                .put("message", "当前是调试/测试会话，不写入真实长期记忆；请直接依据当前对话内容回答")
        }
        // Phase 8：重复 tool_call 幂等（短窗口内复用上次结果，防止重复创建提醒/留言/播报）
        val idemKey = if (name in mutatingTools) {
            "${terminal.id}|$name|" + TerminalRegistry.sha1Hex(args.toString())
        } else ""
        if (idemKey.isNotEmpty()) {
            synchronized(toolIdem) {
                val hit = toolIdem[idemKey]
                if (hit != null && hit.first > System.currentTimeMillis()) {
                    Log.i(TAG, "TERMINAL_TOOL_IDEM name=$name terminal=${terminal.id}")
                    return JSONObject(hit.second.toString()).put("dedup", true)
                }
            }
        }
        val result = try {
            val engine = EngineHolder.engine
                ?: return JSONObject().put("ok", false).put("error", "engine_not_ready")
                    .put("message", "桌宠引擎尚未就绪，暂时无法执行本地工具")
            val ex = ToolExecutor(appCtx, engine)
            ex.sourceRefProvider = { userUuid }
            ex.speakerOverrideProvider = { SpeakerId.from(owner.ifBlank { "unknown" }) }
            ex.originTerminal = terminal.id
            MemoryScopeContext.withScopedOwner(owner) {
                ex.execute(name, args)
            }
        } catch (e: Exception) {
            Log.w(TAG, "TERMINAL_TOOL_FAIL name=$name ${e.javaClass.simpleName}")
            JSONObject().put("ok", false).put("error", "tool_fail:${e.javaClass.simpleName}")
        }
        if (idemKey.isNotEmpty() && result.optBoolean("ok")) {
            synchronized(toolIdem) {
                toolIdem[idemKey] = (System.currentTimeMillis() + 20_000L) to result
            }
        }
        return result
    }

    /** 识别明确提醒/闹钟请求（仅用于防止模型“口头答应却不调工具”的纠正重试）。 */
    private fun needsReminderTool(text: String): Boolean =
        Regex("(提醒我|设.{0,4}(提醒|闹钟)|定.{0,3}(时|闹钟)|叫我.{0,4}(起床|起来)|别让我忘|取消.{0,4}(提醒|闹钟))")
            .containsMatchIn(text)

    /** 识别需要真实联网/天气查询的请求（仅用于防止模型“假装在查”的纠正重试）。 */
    private fun needsSearchTool(text: String): Boolean =
        Regex("(查一下|查查|帮我查|搜一下|搜索|联网|最新.{0,6}(新闻|价格|金价|汇率|油价|股价|行情|资讯)|" +
            "今天.{0,5}(天气|气温|金价|汇率|油价|股价)|天气(怎么样|如何|预报)|现在.{0,4}(金价|汇率|油价|股价))")
            .containsMatchIn(text)

    /** 识别“记住/记一下…”这类明确记忆请求，返回要保存的事实正文（抽不到返回空）。 */
    private fun explicitRememberContent(text: String): String {
        val t = text.trim()
        val m = Regex("^(?:请|帮我|你)?(?:记住|记一下|记下|帮我记住|别忘了|保存一下)[，,：:\\s]*(.+)$").find(t) ?: return ""
        val c = m.groupValues[1].trim().trimEnd('。', '！', '!', '.', '；', ';')
        if (c.length !in 4..160) return ""
        if (c.endsWith("吗") || c.endsWith("?") || c.endsWith("？")) return ""
        if (c.startsWith("如果") || c.startsWith("要")) return ""
        return c
    }

    // ---------------- 存储 ----------------

    private fun ensureTerminalSession(convId: String): Long {
        return try {
            val w = db.writableDatabase
            w.rawQuery("SELECT id FROM sessions WHERE conversation_id=? ORDER BY id DESC LIMIT 1", arrayOf(convId))
                .use { c -> if (c.moveToFirst()) return c.getLong(0) }
            val now = System.currentTimeMillis()
            w.insert("sessions", null, ContentValues().apply {
                put("started_at", now)
                put("model", "text:terminal")
                put("uuid", com.deskpet.eyes.core.domain.Ids.newId())
                put("conversation_id", convId)
                put("updated_at", now)
                put("version", 1)
                put("schema_version", 2)
            })
        } catch (e: Exception) {
            Log.w(TAG, "TERMINAL_SESSION_FAIL ${e.javaClass.simpleName}")
            -1L
        }
    }

    private fun insertMessage(convId: String, sessionRow: Long, uuid: String, role: String, text: String, speaker: String) {
        try {
            val now = System.currentTimeMillis()
            db.writableDatabase.insert("messages", null, ContentValues().apply {
                put("session_id", sessionRow)
                put("ts", now)
                put("role", role)
                put("text", text.trim())
                put("uuid", uuid)
                put("conversation_id", convId)
                put("updated_at", now)
                put("version", 1)
                put("schema_version", 2)
                if (speaker.isNotBlank()) put("speaker", speaker)
            })
        } catch (e: Exception) {
            Log.w(TAG, "TERMINAL_MSG_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun loadHistory(convId: String, limit: Int): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            db.readableDatabase.rawQuery(
                "SELECT role,text FROM messages WHERE deleted_at IS NULL AND conversation_id=? ORDER BY id DESC LIMIT ?",
                arrayOf(convId, limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val role = c.getString(0) ?: continue
                    if (role != "user" && role != "assistant") continue
                    val t = (c.getString(1) ?: "").trim()
                    if (t.isEmpty()) continue
                    out.add(role to t.take(400))
                }
            }
        } catch (_: Exception) {
        }
        return out.reversed()
    }

    /** 最近终端请求诊断轨迹（仅内存，调试用；不含完整对话原文）。 */
    fun traceJson(): JSONArray {
        synchronized(trace) {
            val arr = JSONArray()
            for (o in trace) arr.put(o)
            return arr
        }
    }

    /** 终端短期会话摘要（调试/验收）。 */
    fun terminalHistoryJson(terminalId: String, limit: Int = 20): JSONArray {
        val arr = JSONArray()
        try {
            db.readableDatabase.rawQuery(
                "SELECT role,substr(text,1,120),COALESCE(speaker,''),ts FROM messages " +
                    "WHERE deleted_at IS NULL AND conversation_id=? ORDER BY id DESC LIMIT ?",
                arrayOf("term:$terminalId", limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    arr.put(
                        JSONObject().put("role", c.getString(0)).put("text", c.getString(1))
                            .put("speaker", c.getString(2)).put("ts", c.getLong(3))
                    )
                }
            }
        } catch (_: Exception) {
        }
        return arr
    }

    private fun finalizeMemoryAsync(userUuid: String, sessionRow: Long, text: String, owner: String, convId: String, dataClass: String) {
        try {
            memExec.execute {
                try {
                    MemoryScopeContext.withScopedOwner(owner) {
                        memory.processUserMessage(text, userUuid)
                    }
                } catch (_: Exception) {
                }
                try {
                    MemoryDecisionEngine.get(appCtx).processTurnAsync(userUuid, sessionRow, 1, text, owner)
                } catch (_: Exception) {
                }
                // 小爱文本对话也走与语音相同的累计 4 条异步整理（仅真人数据；测试/Mock/调试不写真实记忆）
                if (dataClass == "real") {
                    try {
                        synchronized(CONSOLIDATE_LOCK) {
                            val r = com.deskpet.eyes.core.memory.MemoryConsolidator(appCtx)
                                .consolidate(convId, sessionRow, force = false)
                            Log.i(TAG, "TERMINAL_CONSOLIDATE ok=${r.optBoolean("ok")} reason=${r.optString("reason")} pending=${r.optInt("pending")}")
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"

        private val CONSOLIDATE_LOCK = Any()

        private val TASK_TOOLS = setOf("create_task", "update_task", "cancel_task")
        private val SEARCH_TOOLS = setOf("search_information", "get_weather", "get_location")

        private val IDENTITY_TOOLS = setOf(
            "leave_message", "reply_message", "list_messages", "update_message",
            "cancel_message", "get_message_status", "acknowledge_message",
        )

        private fun strArray(list: List<String>): JSONArray {
            val a = JSONArray()
            for (s in list) a.put(s)
            return a
        }

        @Volatile private var instance: UnifiedChatService? = null

        fun get(ctx: Context): UnifiedChatService =
            instance ?: synchronized(this) {
                instance ?: UnifiedChatService(ctx).also { instance = it }
            }
    }
}
