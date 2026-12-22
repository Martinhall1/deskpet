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
 * P4.7 会话结束后的「记忆整理」（借鉴 Mem0 的自动提取 + Letta 的后台整理思路，轻量本地版）。
 *
 * - 默认开启但强约束：每个会话最多一次、10 分钟内不重复、用户消息少于 4 条不跑；
 * - 用低成本文本模型（默认 qwen-flash）把整段对话整理成结构化事实（人物关系/偏好/物品位置/项目进展/计划等）；
 * - 输出必须通过本地校验：类型白名单、长度、敏感信息拒绝、墓碑词过滤；
 * - 写入走 MemoryManager 的统一去重/防复活逻辑，不产生重复记忆；
 * - 整个过程在会话结束后异步执行，不影响对话延迟；会记录 token 与耗时，便于费用核算。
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

    /** 会话结束后的整理入口（后台线程调用）。 */
    fun consolidate(conversationId: String, sessionId: Long, force: Boolean = false): JSONObject {
        val result = JSONObject()
        if (!memory.isMemoryAllowed()) return result.put("ok", false).put("reason", "memory_disabled")
        if (!enabled() && !force) return result.put("ok", false).put("reason", "disabled")
        val now = System.currentTimeMillis()
        val last = prefs.getLong("consolidate_last_at", 0L)
        if (!force && now - last < MIN_INTERVAL_MS) {
            return result.put("ok", false).put("reason", "rate_limited").put("since_min", (now - last) / 60_000L)
        }
        val all = try {
            repos.messages.recent(200, conversationId)
        } catch (_: Exception) {
            emptyList()
        }
        val msgs = if (sessionId > 0) all.filter { it.sessionId == sessionId } else all.takeLast(60)
        val users = msgs.filter { it.role == "user" }
            .filterNot { it.text.contains("测试第") || it.text.startsWith("DEBUG") }
        if (users.size < MIN_USER_MSGS && !force) {
            return result.put("ok", false).put("reason", "too_short").put("user_msgs", users.size)
        }
        val transcript = buildString {
            for (m in msgs) {
                if (m.role != "user" && m.role != "assistant") continue
                append(if (m.role == "user") "用户：" else "朵朵：")
                append(m.text.replace('\n', ' ').take(160)).append('\n')
            }
        }.take(3000)
        if (transcript.length < 40 && !force) return result.put("ok", false).put("reason", "too_short")

        prefs.edit().putLong("consolidate_last_at", now).apply()
        val t0 = System.currentTimeMillis()
        val parsed = callModel(transcript)
        val ms = System.currentTimeMillis() - t0
        if (parsed == null) {
            Log.i(TAG, "MEM_CONSOLIDATE_FAIL ms=$ms")
            return result.put("ok", false).put("reason", "model_failed").put("ms", ms)
        }
        val tombstones = memory.tombstoneTerms()
        var kept = 0
        var rejected = 0
        val saved = JSONArray()
        val arr = parsed.optJSONArray("facts") ?: JSONArray()
        for (i in 0 until minOf(arr.length(), MAX_FACTS)) {
            val o = arr.optJSONObject(i) ?: continue
            val type = runCatching { MemoryType.valueOf(o.optString("type").uppercase()) }.getOrNull()
                ?: MemoryType.EXPLICIT_MEMORY
            if (type !in ALLOWED_TYPES) {
                rejected++
                continue
            }
            val content = o.optString("content").trim().take(80)
            if (content.length < 4) {
                rejected++
                continue
            }
            if (SENSITIVE.containsMatchIn(content)) {
                rejected++
                continue
            }
            if (tombstones.any { it.length >= 2 && content.contains(it) }) {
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
            val r = memory.saveExtracted(fact, "")
            val op = r.optString("op")
            if (op == "created" || op == "revived" || op == "updated") {
                kept++
                saved.put(JSONObject().put("op", op).put("content", content).put("type", type.name))
            } else {
                rejected++
            }
        }
        Log.i(TAG, "MEM_CONSOLIDATE ok=true facts=${arr.length()} kept=$kept rejected=$rejected ms=$ms model=${model()}")
        return result.put("ok", true).put("facts", arr.length()).put("kept", kept).put("rejected", rejected)
            .put("ms", ms).put("model", model()).put("saved", saved)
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
        return JSONObject()
            .put("enabled", enabled())
            .put("model", model())
            .put("last_age_min", if (last > 0) (System.currentTimeMillis() - last) / 60_000L else -1)
            .put("min_interval_min", MIN_INTERVAL_MS / 60_000L)
            .put("min_user_msgs", MIN_USER_MSGS)
            .put("note", "会话结束后异步整理；不在对话中同步调用，不影响响应速度")
            .toString()
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val DEFAULT_MODEL = "qwen-flash"
        private const val MIN_INTERVAL_MS = 10 * 60_000L
        private const val MIN_USER_MSGS = 4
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
