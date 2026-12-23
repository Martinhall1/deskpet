package com.deskpet.eyes.core.memory

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.BuildConfig
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.core.domain.MemoryType
import com.deskpet.eyes.voice.SecureStore
import com.deskpet.eyes.voice.VoiceStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * P4.7 / P4.11 会话结束后的「记忆整理」（借鉴 Mem0 的自动提取 + Letta 的后台整理思路，轻量本地版）。
 *
 * 策略（P4.11 调整）：
 * - 累计至少 4 条未整理的用户消息才触发一次整理；不足 4 条跨会话累积，应用重启后继续保留（按消息时间戳推进，不丢进度）；
 * - 已处理的消息不重复整理（consolidated_until_ts 只前进不后退）；
 * - 整理成功才推进进度；模型失败保持待整理状态，下次再试（不无限重试、不压测）；
 * - 用低成本文本模型（默认 qwen-flash）整理成结构化事实，经本地白名单/敏感词/墓碑词校验后写入统一去重逻辑；
 * - 整理过程在会话结束后异步执行，不阻塞对话；记录 token 与耗时，费用可核算。
 */
class MemoryConsolidator(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_memory", Context.MODE_PRIVATE)
    private val repos = SqliteRepositories.get(appCtx)
    private val memory = MemoryManager(appCtx)

    fun enabled(): Boolean = prefs.getBoolean("consolidate_enabled", true)

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean("consolidate_enabled", on).apply()
        Log.i(TAG, "MEM_CONSOLIDATE_ENABLED $on")
    }

    fun model(): String = prefs.getString("consolidate_model", DEFAULT_MODEL) ?: DEFAULT_MODEL

    fun setModel(id: String) {
        prefs.edit().putString("consolidate_model", id.trim().ifBlank { DEFAULT_MODEL }).apply()
    }

    fun consolidatedUntil(): Long = prefs.getLong("consolidated_until_ts", 0L)

    /** 未整理的用户消息（跨会话、跨重启累计，过滤调试/测试消息；P5.2：排除记忆关闭期间产生的消息）。 */
    fun pendingUserMessages(): List<com.deskpet.eyes.core.domain.Message> {
        val until = consolidatedUntil()
        val enabledSince = try {
            MemoryManager(appCtx).memoryEnabledSince()
        } catch (_: Exception) {
            0L
        }
        return try {
            repos.messages.recent(400, null).filter {
                it.role == "user" && it.createdAt > until && !isNoise(it.text) &&
                    (enabledSince <= 0L || it.createdAt >= enabledSince)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun speakerOf(messageId: String): String = try {
        DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT speaker FROM messages WHERE id=?", arrayOf(messageId),
        ).use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() && it != "unknown" } ?: "" else ""
        }
    } catch (_: Exception) {
        ""
    }

    private fun isNoise(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        if (t.contains("测试第") || t.startsWith("DEBUG")) return true
        if (t.contains("测试主动关怀语音")) return true
        return false
    }

    /**
     * 执行一次整理。
     * @param force true 时忽略「至少 4 条」限制（记忆页手动触发/调试）；仍按未整理消息为准。
     */
    fun consolidate(conversationId: String = "", sessionId: Long = -1L, force: Boolean = false): JSONObject {
        val result = JSONObject()
        if (!memory.isMemoryAllowed()) return result.put("ok", false).put("reason", "memory_disabled")
        if (!enabled() && !force) return result.put("ok", false).put("reason", "disabled")
        val pending = pendingUserMessages()
        if (!force && pending.size < MIN_USER_MSGS) {
            return result.put("ok", false).put("reason", "insufficient")
                .put("pending", pending.size).put("need", MIN_USER_MSGS)
        }
        if (pending.isEmpty()) {
            return result.put("ok", false).put("reason", "no_pending").put("pending", 0)
        }
        // P5.2 修复2：每批最多 12 条用户消息（此前 40 条 + takeLast(60)/3000 字符截断，
        // 会遗漏前半部分内容却推进整理进度，导致漏整理）。窗口内消息全量进入转录，
        // 超预算时只裁剪最早的朵朵回复，用户消息不丢。
        val batch = pending.take(MAX_BATCH_USERS)
        val fromTs = batch.first().createdAt
        val toTs = batch.last().createdAt
        // 上下文只取这一批消息窗口内的对话（不发送全部聊天历史）
        val window = try {
            repos.messages.recent(400, null).filter {
                it.createdAt in fromTs..toTs && (it.role == "user" || it.role == "assistant") && !isNoise(it.text)
            }
        } catch (_: Exception) {
            batch
        }
        val transcript = buildTranscript(window)
        if (transcript.length < 20) return result.put("ok", false).put("reason", "too_short")
        // Phase 6.2.3：带入本地 0.6B 候选（未验证提示）与历史 PENDING 候选，供云端统一决策核对
        val engine = try { MemoryDecisionEngine.get(appCtx) } catch (_: Exception) { null }
        val hints = ArrayList<JSONObject>()
        try {
            engine?.candidatesFor(batch.map { it.id })?.let { hints.addAll(it) }
            engine?.pendingCandidates(6)?.let { hints.addAll(it) }
        } catch (_: Exception) {
        }
        val hintBlock = if (hints.isEmpty()) "" else buildString {
            append(transcript)
            append("\n[本地候选（未验证，仅供参考；与对话不符请忽略/输出SKIP，严禁照抄）]\n")
            for (h in hints.take(10)) {
                append("- [").append(h.optString("source_msg_id")).append("] ")
                    .append(h.optString("category")).append(" | ")
                    .append(h.optString("key")).append(" | ")
                    .append(h.optString("value").take(80)).append('\n')
            }
        }

        val t0 = System.currentTimeMillis()
        val parsed = callModel(if (hintBlock.isBlank()) transcript else hintBlock)
        val ms = System.currentTimeMillis() - t0
        if (parsed == null) {
            // 失败不推进进度：消息保留待整理
            Log.i(TAG, "MEM_CONSOLIDATE_FAIL ms=$ms pending=${pending.size}")
            return result.put("ok", false).put("reason", "model_failed").put("ms", ms).put("pending", pending.size)
        }
        // 成功：推进进度到本批最后一条用户消息
        val prevUntil = consolidatedUntil()
        if (toTs > prevUntil) prefs.edit().putLong("consolidated_until_ts", toTs).apply()
        prefs.edit().putLong("consolidate_last_at", System.currentTimeMillis()).apply()

        // 6.0.4/6.2：后台整理按本批消息自身的声纹归属确定 owner；
        // 本批只有同一位已确认成员时才归属给他，混合/未知一律待归属，绝不沿用最后一位说话人。
        val batchSpeakers = batch.map { speakerOf(it.id) }.filter { it.isNotBlank() }.toSet()
        val batchOwner = if (batchSpeakers.size == 1) batchSpeakers.first() else ""
        val tombstones = memory.tombstoneTerms()
        val saved = JSONArray()
        var eventsSaved = 0
        var traitsSaved = 0
        // 统一决策结构：优先 decisions；兼容旧 facts 字段（映射为 ADD 决策，记录程序绑定主体）
        val decisionsArr = JSONArray()
        parsed.optJSONArray("decisions")?.let { da ->
            for (i in 0 until minOf(da.length(), 16)) {
                da.optJSONObject(i)?.let { decisionsArr.put(it) }
            }
        }
        if (decisionsArr.length() == 0) {
            val arr = parsed.optJSONArray("facts") ?: JSONArray()
            for (i in 0 until minOf(arr.length(), MAX_FACTS)) {
                val o = arr.optJSONObject(i) ?: continue
                val content = o.optString("content").trim().take(200)
                if (content.length < 4) continue
                val cat = MemoryDecision.mapLegacyCategory(o.optString("type"), "", content)
                decisionsArr.put(
                    JSONObject().put("action", "ADD").put("category", cat).put("subject", "SELF")
                        .put("key", "").put("value", content)
                        .put("importance", o.optDouble("importance", 0.6)).put("confidence", 0.8)
                        .put("source_msg_id", "")
                )
            }
        }
        val applyRes = memory.applyDecisions(decisionsArr, "consolidate:${fromTs}-$toTs", "cloud", batchOwner)
        val kept = applyRes.optInt("created") + applyRes.optInt("updated")
        val rejected = applyRes.optInt("failed")
        for (i in 0 until decisionsArr.length()) {
            val d = decisionsArr.optJSONObject(i) ?: continue
            if (d.optString("value").isNotBlank()) {
                saved.put(
                    JSONObject().put("op", d.optString("action", "ADD"))
                        .put("type", d.optString("category", "FACT"))
                        .put("len", d.optString("value").length)
                )
            }
        }
        // 候选与生命周期状态收尾：本批消息的本地候选已被云端决策校验
        try {
            val ids = batch.map { it.id }
            engine?.markCandidates(ids, if (applyRes.optInt("created") + applyRes.optInt("updated") > 0) "VALIDATED" else "REJECTED")
            engine?.resolvePendingCandidates("RESOLVED")
            for (m in batch) {
                var used = false
                for (di in 0 until decisionsArr.length()) {
                    val dd = decisionsArr.optJSONObject(di) ?: continue
                    if (dd.optString("source_msg_id") == m.id && dd.optString("action") != "SKIP") {
                        used = true
                        break
                    }
                }
                engine?.markTurnState(m.id, if (used && applyRes.optInt("created") + applyRes.optInt("updated") > 0) "WRITTEN" else "SKIPPED")
            }
        } catch (_: Exception) {
        }
        com.deskpet.eyes.core.household.MemoryScopeContext.withScopedOwner(batchOwner) {
        // ---------------- P5.4 同一次调用里的结构化输出 ----------------
        // 事件时间线：同一系列追加一行进展，保留历史；已解决的状态不会被当成"还没解决"
        val eventStore = MemoryEventStore(appCtx)
        val evArr = parsed.optJSONArray("events") ?: JSONArray()
        for (i in 0 until minOf(evArr.length(), 6)) {
            val o = evArr.optJSONObject(i) ?: continue
            val title = o.optString("title").trim().take(60)
            if (title.length < 2) continue
            if (SENSITIVE.containsMatchIn(title)) continue
            if (MemoryRules.isTombstoned(title, tombstones)) continue
            val summary = o.optString("summary").trim().take(120)
            val series = o.optString("series").trim().take(40)
            val id = eventStore.append(
                title = title,
                status = EventStatus.from(o.optString("status")),
                summary = summary,
                seriesKey = series,
                source = "USER_STATEMENT",
                confidence = 0.8f,
                importance = 0.55f,
            )
            if (id != null) {
                eventsSaved++
                if (summary.length >= 4) eventStore.linkByContent(id, summary)
            }
        }
        // 交流偏好：缓慢学习（需要多次证据才落到提示词，单次偶然反馈不会改变长期人格）
        val traitsArr = parsed.optJSONArray("traits") ?: JSONArray()
        val growth = com.deskpet.eyes.core.persona.PersonaGrowth.get(appCtx)
        for (i in 0 until minOf(traitsArr.length(), 5)) {
            val o = traitsArr.optJSONObject(i) ?: continue
            val key = o.optString("key").trim().lowercase().take(40)
            val value = o.optString("value").trim().take(80)
            if (key.length < 2 || value.length < 2) continue
            if (growth.learn(key, value, o.optDouble("confidence", 0.6).toFloat(), "consolidate")) traitsSaved++
        }
        // 关注点 / 情绪：只作为短期状态，丢失也无所谓（不写长期事实）
        val focusArr = parsed.optJSONArray("focus") ?: JSONArray()
        val emotion = parsed.optString("user_emotion", "").trim().take(20)
        try {
            val focus = JSONArray()
            for (i in 0 until minOf(focusArr.length(), 3)) {
                val s = focusArr.optString(i).trim().take(60)
                if (s.isNotEmpty()) focus.put(s)
            }
            val p = appCtx.getSharedPreferences("deskpet_mem2", Context.MODE_PRIVATE)
            p.edit()
                .putString("focus_items", focus.toString())
                .putString("last_emotion", emotion)
                .putLong("focus_at", System.currentTimeMillis())
                .apply()
        } catch (_: Exception) {
        }
        // 画像：身份未确认时先写为待归属画像，后续身份确认/迟到回填时归属
        val profileArr = parsed.optJSONArray("profile") ?: JSONArray()
        for (i in 0 until minOf(profileArr.length(), 5)) {
            val o = profileArr.optJSONObject(i) ?: continue
            val k = o.optString("key").trim().take(20)
            val v = o.optString("value").trim().take(60)
            if (k.length in 1..20 && v.length in 1..60 && !SENSITIVE.containsMatchIn(v)) {
                try {
                    repos.profiles.put(k, v, 0.8f, null)
                } catch (_: Exception) {
                }
            }
        }
        }
        try {
            com.deskpet.eyes.core.metrics.LatencyRegistry.record("mem_consolidate", ms)
        } catch (_: Exception) {
        }
        Log.i(
            TAG,
            "MEM_CONSOLIDATE ok=true users=${batch.size} decisions=${decisionsArr.length()} kept=$kept rejected=$rejected " +
                "events=$eventsSaved traits=$traitsSaved ms=$ms model=${model()} pending_left=${pendingUserMessages().size}",
        )
        return result.put("ok", true).put("users", batch.size).put("decisions", decisionsArr.length())
            .put("kept", kept).put("rejected", rejected).put("events", eventsSaved)
            .put("traits", traitsSaved).put("ms", ms).put("model", model())
            .put("apply", applyRes)
            .put("saved", saved).put("pending_left", pendingUserMessages().size)
            .put("until_ts", consolidatedUntil())
    }

    /**
     * P5.2 修复2：转录构建——全部用户消息保留（每条最多 160 字），超出字符预算时
     * 从最早的朵朵回复开始丢弃；仍超预算时再收紧更早的用户消息长度。
     */
    private fun buildTranscript(window: List<com.deskpet.eyes.core.domain.Message>): String {
        val budget = 3600
        val users = window.filter { it.role == "user" }
        val assistants = window.filter { it.role == "assistant" }
        fun line(m: com.deskpet.eyes.core.domain.Message, cap: Int): String {
            if (m.role != "user") return "朵朵：" + m.text.replace('\n', ' ').take(cap) + "\n"
            val spk = speakerOf(m.id)
            val who = when (spk) {
                "owner_male" -> "男主人"
                "owner_female" -> "女主人"
                else -> "未知"
            }
            return "用户[消息id=${m.id}][说话人=$who]：" + m.text.replace('\n', ' ').take(cap) + "\n"
        }
        var assistantBudget = (budget - users.sumOf { 36 + minOf(160, it.text.length) }).coerceAtLeast(0)
        val keptAssistants = HashSet<com.deskpet.eyes.core.domain.Message>()
        for (a in assistants.asReversed()) {
            val cost = 8 + a.text.length
            if (cost <= assistantBudget) {
                keptAssistants.add(a)
                assistantBudget -= cost
            }
        }
        return buildString {
            for (m in window) {
                if (m.role == "user") append(line(m, 160))
                else if (m in keptAssistants) append(line(m, 120))
            }
        }
    }

    private fun callModel(transcript: String): JSONObject? {
        val settings = VoiceStore(appCtx).load()
        val system = "你是家庭陪伴机器人朵朵的记忆决策助手。从对话中输出统一记忆决策与结构化信息，只输出 JSON，不要解释。\n" +
            "要求：\n" +
            "1. decisions：统一记忆决策，支持一条消息多条、以及空结果。\n" +
            "   action 只能是 ADD（新增）/UPDATE（纠正或更新旧事实）/MERGE（合并重复）/FORGET（用户要求遗忘）/SKIP（闲聊、提问、假设、客套、无价值）/RESOLVE（已解决事项）/PENDING（信息不完整待补充）。\n" +
            "   category 只能是 PROFILE（姓名/称呼/身份/住处/工作/生日/健康约束）、CORE（核心画像）、PREFERENCE（喜好/厌恶/习惯）、RELATION（家人朋友宠物及关系）、FACT（物品位置等事实）、PLAN（计划）、EPISODIC（已发生事件）、TEMPORARY（临时状态）、SELF（朵朵自身）。\n" +
            "   不记录寒暄、感谢、提问、假设、助手自己的话、一次性安排、密码/验证码/证件/银行卡/密钥等敏感信息；同一主题只保留一条最新事实；用第三人称「用户…」或姓名描述，保留否定含义（如不喜欢香菜、对花生过敏）。\n" +
            "   subject 写说话人或被谈论者姓名，谈自己写 SELF；多人对话必须按“消息id/说话人”区分，不得把甲的偏好写给乙。\n" +
            "   source_msg_id 必须引用对话中标注的真实消息id；有对应旧记忆时 UPDATE 填 target_memory_id（只能引用系统提供的相关记忆 id）。\n" +
            "   importance/confidence 为 0~1；expires_at 仅临时状态填写毫秒时间戳或 null。\n" +
            "2. events：值得持续跟踪的事情（正在做的事、计划、遇到的问题），同一件事必须复用同一个 series（稳定的英文短标签）。\n" +
            "   status 只能是 PLANNED/ACTIVE/DONE/POSTPONED/CANCELLED/UNKNOWN；用户说已解决/完成时 status 必须是 DONE，之后不得再当作未解决追问。\n" +
            "3. traits：用户对交流方式的偏好（回答长度、幽默、话题、关心时间、忌讳、知识背景），只在明确表达或明显反馈时输出，key 用英文短语。\n" +
            "4. user_emotion：用户当前情绪（一个词，没有留空）。5. focus：值得关注但不确定的事项（最多 3 条）。\n" +
            "6. profile：核心画像键值（如 姓名/称呼/城市/职业/生日/过敏，没有就空数组）。\n" +
            "全部字段可为空。没有值得记的内容时输出 {\"decisions\":[],\"events\":[],\"traits\":[],\"focus\":[],\"profile\":[]}。\n" +
            "输出格式：{\"decisions\":[{\"action\":\"ADD\",\"category\":\"PREFERENCE\",\"subject\":\"SELF\",\"key\":\"饮品偏好\",\"value\":\"用户喜欢喝拿铁\",\"target_memory_id\":null,\"importance\":0.7,\"confidence\":0.9,\"expires_at\":null,\"source_msg_id\":\"消息id\"}]," +
            "\"events\":[{\"series\":\"pcie_debug\",\"title\":\"调试PCIe\",\"status\":\"DONE\",\"summary\":\"地址映射问题已修复\"}]," +
            "\"traits\":[{\"key\":\"answer_length\",\"value\":\"用户希望回答尽量短\",\"confidence\":0.7}]," +
            "\"user_emotion\":\"平静\",\"focus\":[\"关注元旦出行计划\"],\"profile\":[{\"key\":\"姓名\",\"value\":\"小李\"}]}\n" +
            "只根据对话明确出现的内容输出；不要推测、不要编造；如果输入含“本地候选（未验证）”仅作参考，必须核对对话真实内容，不符则忽略或 SKIP。"
        val r = com.deskpet.eyes.core.ai.LlmGateway.get(appCtx).chat(
            task = com.deskpet.eyes.core.ai.LlmGateway.Tasks.CONSOLIDATE,
            messages = listOf(
                com.deskpet.eyes.core.ai.ChatMsg("system", system),
                com.deskpet.eyes.core.ai.ChatMsg("user", transcript),
            ),
            jsonMode = true,
            maxTokens = 900,
            temperature = 0.1,
            timeoutSec = settings.idleTimeoutSec.coerceIn(12, 30),
            budgeted = false,
            estimatedTokens = transcript.length / 2 + 900,
        )
        Log.i(TAG, "MEM_CONSOLIDATE_CALL ok=${r.ok} model=${r.model} tokens=${r.tokensIn}/${r.tokensOut} ms=${r.ms}")
        if (!r.ok) return null
        return parseFacts(r.text)
    }

    /** 从模型输出里抠出 JSON（容忍 ```json 包裹或前后多余文字）。 */
    private fun parseFacts(raw: String): JSONObject? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            try {
                val o = JSONObject(text.substring(start, end + 1))
                if (o.has("decisions") || o.has("facts") || o.has("events") || o.has("traits")) return o
            } catch (_: Exception) {
            }
        }
        val aStart = text.indexOf('[')
        val aEnd = text.lastIndexOf(']')
        if (aStart >= 0 && aEnd > aStart) {
            try {
                return JSONObject().put("facts", JSONArray(text.substring(aStart, aEnd + 1)))
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun recordUsage(tin: Int, tout: Int, ttotal: Int, outChars: Int) {
        try {
            DeskPetDb.get(appCtx).writableDatabase.insert("usage_records", null, ContentValues().apply {
                put("id", Ids.newId())
                put("session_id", "consolidate")
                put("conversation_id", "")
                put("model", "consolidate:${model()}")
                put("input_tokens", tin)
                put("output_tokens", tout)
                put("total_tokens", if (ttotal > 0) ttotal else tin + tout)
                put("cost_status", "ESTIMATE")
                put("created_at", System.currentTimeMillis())
            })
        } catch (_: Exception) {
        }
        Log.i(TAG, "MEM_CONSOLIDATE_USAGE tokens=$tin/$tout/$ttotal out_chars=$outChars")
    }

    fun statsJson(): String {
        val last = prefs.getLong("consolidate_last_at", 0L)
        val pending = pendingUserMessages().size
        return JSONObject()
            .put("enabled", enabled())
            .put("model", model())
            .put("pending_users", pending)
            .put("need", MIN_USER_MSGS)
            .put("consolidated_until_ts", consolidatedUntil())
            .put("last_age_min", if (last > 0) (System.currentTimeMillis() - last) / 60_000L else -1)
            .put("latency", com.deskpet.eyes.core.metrics.LatencyRegistry.stats("mem_consolidate"))
            .put("note", "会话结束后异步整理；累计≥4条未整理用户消息触发一次，跨会话/重启保留待整理状态；不阻塞对话")
            .toString()
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val DEFAULT_MODEL = "qwen-flash"
        private const val MIN_USER_MSGS = 4
        private const val MAX_BATCH_USERS = 12
        private const val MAX_FACTS = 8
        private val ALLOWED_TYPES = setOf(
            MemoryType.BASIC_INFO, MemoryType.PREFERENCE, MemoryType.RELATIONSHIP,
            MemoryType.ITEM_LOCATION, MemoryType.PROJECT, MemoryType.GOAL,
            MemoryType.HABIT, MemoryType.EVENT, MemoryType.INTEREST,
        )
        private val SENSITIVE = Regex("(密码|验证码|银行卡|信用卡|身份证|api\\s*key|apikey|密钥|口令|支付密码)", RegexOption.IGNORE_CASE)
        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
