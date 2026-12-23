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

        val t0 = System.currentTimeMillis()
        val parsed = callModel(transcript)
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

        val tombstones = memory.tombstoneTerms()
        var kept = 0
        var rejected = 0
        val saved = JSONArray()
        val arr = parsed.optJSONArray("facts") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), MAX_FACTS)) {
            val o = arr.optJSONObject(i) ?: continue
            val content = o.optString("content").trim().take(80)
            val type = runCatching { MemoryType.valueOf(o.optString("type").uppercase()) }.getOrNull()
                ?: MemoryType.EXPLICIT_MEMORY
            if (type !in ALLOWED_TYPES) {
                Log.i(TAG, "MEM_FACT_REJECT reason=type type=${o.optString("type")} len=${content.length}")
                rejected++
                continue
            }
            if (content.length < 4) {
                Log.i(TAG, "MEM_FACT_REJECT reason=short len=${content.length}")
                rejected++
                continue
            }
            if (SENSITIVE.containsMatchIn(content)) {
                Log.i(TAG, "MEM_FACT_REJECT reason=sensitive len=${content.length}")
                rejected++
                continue
            }
            if (MemoryRules.isTombstoned(content, tombstones)) {
                Log.i(TAG, "MEM_FACT_REJECT reason=tombstone len=${content.length}")
                rejected++
                continue
            }
            val importance = o.optDouble("importance", 0.6).toFloat().coerceIn(0.4f, 0.95f)
            val fact = ExtractedFact(
                type = type,
                content = content,
                keywords = MemoryRules.keywordsOf(content),
                importance = importance,
            )
            val r = memory.saveExtracted(fact, "consolidate:${fromTs}-$toTs")
            val op = r.optString("op")
            if (op == "created" || op == "revived" || op == "updated") {
                kept++
                saved.put(JSONObject().put("op", op).put("content", content).put("type", type.name))
            } else {
                Log.i(TAG, "MEM_FACT_REJECT reason=save op=$op len=${content.length}")
                rejected++
            }
        }
        try {
            com.deskpet.eyes.core.metrics.LatencyRegistry.record("mem_consolidate", ms)
        } catch (_: Exception) {
        }
        Log.i(
            TAG,
            "MEM_CONSOLIDATE ok=true users=${batch.size} facts=${arr.length()} kept=$kept rejected=$rejected " +
                "ms=$ms model=${model()} pending_left=${pendingUserMessages().size}",
        )
        return result.put("ok", true).put("users", batch.size).put("facts", arr.length())
            .put("kept", kept).put("rejected", rejected).put("ms", ms).put("model", model())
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
        fun line(m: com.deskpet.eyes.core.domain.Message, cap: Int): String =
            (if (m.role == "user") "用户：" else "朵朵：") + m.text.replace('\n', ' ').take(cap) + "\n"
        var assistantBudget = (budget - users.sumOf { 8 + minOf(160, it.text.length) }).coerceAtLeast(0)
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
        val key = SecureStore.get(appCtx).ifBlank { BuildConfig.QWEN_API_KEY }.trim()
        if (key.isEmpty()) return null
        val settings = VoiceStore(appCtx).load()
        val host = if (settings.region == "singapore") "dashscope-intl.aliyuncs.com" else "dashscope.aliyuncs.com"
        val url = "https://$host/api/v1/services/aigc/text-generation/generation"
        val system = "你是记忆整理助手。从对话中提取值得长期记住的、用户本人的稳定事实，只输出 JSON，不要解释。\n" +
            "要求：\n" +
            "1. 只提取：称呼/姓名、稳定偏好、人物关系、物品位置、项目进展、经历、长期习惯、明确计划。\n" +
            "2. 不提取：寒暄、临时情绪、助手说的话、一次性的时间安排、密码/验证码/证件/银行卡/密钥等敏感信息。\n" +
            "3. 同一主题只输出一条；用第三人称「用户…」描述，每条 6~40 字。\n" +
            "4. 没有值得记住的内容就输出 {\"facts\":[]}。\n" +
            "输出格式：{\"facts\":[{\"type\":\"PREFERENCE\",\"content\":\"用户喜欢喝拿铁\",\"importance\":0.7}]}\n" +
            "type 可选：BASIC_INFO, PREFERENCE, RELATIONSHIP, ITEM_LOCATION, PROJECT, GOAL, HABIT, EVENT, INTEREST。"
        val body = JSONObject()
            .put("model", model())
            .put(
                "input",
                JSONObject().put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", system))
                        .put(JSONObject().put("role", "user").put("content", transcript)),
                ),
            )
            .put(
                "parameters",
                JSONObject().put("result_format", "message").put("max_tokens", 600).put("temperature", 0.1),
            )
        return try {
            val req = Request.Builder().url(url).header("Authorization", "Bearer $key")
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    Log.w(TAG, "MEM_CONSOLIDATE_HTTP ${resp.code}")
                    return null
                }
                val payload = JSONObject(text)
                val output = payload.optJSONObject("output") ?: JSONObject()
                val content = output.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content") ?: ""
                val usage = payload.optJSONObject("usage") ?: JSONObject()
                recordUsage(
                    usage.optInt("input_tokens", 0),
                    usage.optInt("output_tokens", 0),
                    usage.optInt("total_tokens", 0),
                    content.length,
                )
                parseFacts(content)
            }
        } catch (e: Exception) {
            Log.w(TAG, "MEM_CONSOLIDATE_ERR ${e.javaClass.simpleName}")
            null
        }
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
                if (o.has("facts")) return o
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
