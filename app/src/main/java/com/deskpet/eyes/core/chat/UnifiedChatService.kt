package com.deskpet.eyes.core.chat

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.core.ai.ChatMsg
import com.deskpet.eyes.core.ai.LlmGateway
import com.deskpet.eyes.core.assistant.TimeProvider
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

    init {
        try {
            CaptureStore.init(appCtx)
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
        val history = loadHistory(convId, 10)
        val (systemPrompt, identityUnknown) = buildSystemPrompt(terminal, type, owner, text, sessionRow)

        val userUuid = com.deskpet.eyes.core.domain.Ids.newId()
        insertMessage(convId, sessionRow, userUuid, "user", text, owner)

        // 采集：实际生效输入快照（整段系统提示词哈希 + 终端事件）
        try {
            val sysHash = CaptureStore.snapshot(appCtx, "system_prompt", systemPrompt)
            CaptureStore.addEvent(
                appCtx, "terminal_chat_start",
                JSONObject()
                    .put("terminal_id", terminalId).put("terminal_type", type)
                    .put("owner", owner).put("identity_unknown", identityUnknown)
                    .put("sys_hash", sysHash).put("sys_chars", systemPrompt.length)
                    .put("history", history.size).put("request_id", req.requestId.take(40)),
                convId, req.requestId.ifBlank { userUuid },
            )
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
        val primary = registry.model()
        val maxRounds = 4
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
                toolNames.put(name)
                toolResults.put(
                    JSONObject().put("name", name).put("ok", result.optBoolean("ok"))
                        .put("status", result.optString("status").take(24))
                        .put("error", result.optString("error").take(40))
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
        }
        // 记忆链路：与语音一致 —— processUserMessage 标记 + MemoryDecisionEngine 异步候选/整理
        finalizeMemoryAsync(userUuid, sessionRow, text, owner)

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
        val mem = declared[terminal.id]
        if (mem != null && now - mem.second < 30 * 60_000L) {
            val o = mem.first
            if (o.isNotBlank()) return o
        }
        // 默认身份（设置项，显式配置才生效）
        if (terminal.defaultIdentity.isNotBlank()) return terminal.defaultIdentity
        val detected = detectIdentityDeclaration(text)
        if (detected.isNotBlank()) {
            declared[terminal.id] = detected to now
            Log.i(TAG, "TERMINAL_IDENTITY_DECLARED terminal=${terminal.id} owner=$detected")
            return detected
        }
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
                contextBuilder.buildForSession("terminal-core:${terminal.id}", sessionRow, 1600, text)
            }
        } catch (_: Exception) {
            ""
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
        val sys = base + timeSuffix + personaSuffix + ctxSuffix + terminalHint + VoiceSession.TOOL_PROMPT_SUFFIX
        return sys to identityUnknown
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
        return try {
            val engine = EngineHolder.engine
                ?: return JSONObject().put("ok", false).put("error", "engine_not_ready")
                    .put("message", "桌宠引擎尚未就绪，暂时无法执行本地工具")
            val ex = ToolExecutor(appCtx, engine)
            ex.sourceRefProvider = { userUuid }
            ex.speakerOverrideProvider = { SpeakerId.from(owner.ifBlank { "unknown" }) }
            MemoryScopeContext.withScopedOwner(owner) {
                ex.execute(name, args)
            }
        } catch (e: Exception) {
            Log.w(TAG, "TERMINAL_TOOL_FAIL name=$name ${e.javaClass.simpleName}")
            JSONObject().put("ok", false).put("error", "tool_fail:${e.javaClass.simpleName}")
        }
    }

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

    private fun finalizeMemoryAsync(userUuid: String, sessionRow: Long, text: String, owner: String) {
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
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"

        private val IDENTITY_TOOLS = setOf(
            "leave_message", "reply_message", "list_messages", "update_message",
            "cancel_message", "get_message_status", "acknowledge_message",
        )

        @Volatile private var instance: UnifiedChatService? = null

        fun get(ctx: Context): UnifiedChatService =
            instance ?: synchronized(this) {
                instance ?: UnifiedChatService(ctx).also { instance = it }
            }
    }
}
