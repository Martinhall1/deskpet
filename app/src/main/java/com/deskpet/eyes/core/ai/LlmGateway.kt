package com.deskpet.eyes.core.ai

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.BuildConfig
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.dev.DevClock
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.voice.SecureStore
import com.deskpet.eyes.voice.VoiceStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 一条文本对话消息（只用于文本侧任务，不参与实时语音 WebSocket）。 */
data class ChatMsg(val role: String, val content: String)

/** OpenAI 兼容 Chat Completions 调用结果（支持 tools / tool_calls），供统一文本对话使用。 */
data class CompatResult(
    val ok: Boolean,
    val content: String = "",
    val toolCalls: JSONArray? = null,
    val message: JSONObject? = null,
    val model: String = "",
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val ms: Long = 0,
    val error: String = "",
)

data class LlmResult(
    val ok: Boolean,
    val text: String = "",
    val model: String = "",
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val ms: Long = 0,
    val error: String = "",
    val budgetBlocked: Boolean = false,
    val fallback: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ok", ok)
        .put("model", model)
        .put("tokens_in", tokensIn)
        .put("tokens_out", tokensOut)
        .put("ms", ms)
        .put("chars", text.length)
        .put("budget_blocked", budgetBlocked)
        .put("fallback", fallback)
        .put("error", error)
}

/**
 * P5.3 最小统一大模型网关（够用版）。
 *
 * 设计目标：把「文本侧」的模型调用收敛到一个入口，避免后续每个功能各自拼 HTTP：
 * - 任务 → 模型目录（可在运行时覆盖，不需要重新编译）；
 * - 统一超时/重试/降级（主模型失败换兜底模型，仍失败返回失败，不无限重试）；
 * - 统一用量写 usage_records（含 token 与估算费用）；
 * - 可配置的日预算（自主行为单独记账，超预算直接拒绝，不发请求）。
 *
 * 不改变实时语音会话（WebSocket + qwen-omni）的模型选择逻辑。
 */
class LlmGateway private constructor(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_llm", Context.MODE_PRIVATE)
    private val budget = BudgetManager(appCtx, prefs)
    /** 最近一次失败的可诊断信息（仅 HTTP 状态码/错误类型，不含用户对话内容）。 */
    @Volatile private var lastDetail: String = ""

    fun lastDetail(): String = lastDetail

    /** 仅调试/验收使用：模拟云端不可用（验证失败不推进进度、不丢待整理消息）。 */
    fun setForceFail(on: Boolean) = prefs.edit().putBoolean("force_fail", on).apply()

    // ---------------- 任务模型目录 ----------------

    fun taskModel(task: String): String {
        val override = prefs.getString("model_$task", "") ?: ""
        if (override.isNotBlank()) return override
        return DEFAULT_TASK_MODEL[task] ?: DEFAULT_TASK_MODEL.getValue(Tasks.AGENT)
    }

    fun setTaskModel(task: String, model: String) {
        if (model.isBlank()) prefs.edit().remove("model_$task").apply()
        else prefs.edit().putString("model_$task", model.trim()).apply()
    }

    fun taskCatalog(): JSONObject {
        val o = JSONObject()
        for ((task, model) in DEFAULT_TASK_MODEL) {
            o.put(task, JSONObject().put("default", model).put("effective", taskModel(task)))
        }
        return o
    }

    // ---------------- 主入口 ----------------

    /**
     * @param budgeted true=计入自主行为日预算（智能体/反思）；记忆整理等核心能力不计入，
     *                 但仍记录用量与估算费用。
     */
    fun chat(
        task: String,
        messages: List<ChatMsg>,
        jsonMode: Boolean = true,
        maxTokens: Int = 600,
        temperature: Double = 0.2,
        timeoutSec: Int = 20,
        budgeted: Boolean = false,
        estimatedTokens: Int = 900,
    ): LlmResult {
        if (messages.isEmpty()) return LlmResult(false, error = "empty_messages")
        val key = try {
            SecureStore.get(appCtx).ifBlank { BuildConfig.QWEN_API_KEY }.trim()
        } catch (_: Exception) {
            ""
        }
        if (key.isEmpty()) return LlmResult(false, error = "no_api_key")
        if (prefs.getBoolean("force_fail", false)) return LlmResult(false, error = "forced_fail")
        lastDetail = ""
        if (budgeted && !budget.canSpend(task, estimatedTokens)) {
            Log.i(TAG, "LLM_BUDGET_BLOCK task=$task spent=${budget.spentToday()}")
            return LlmResult(false, error = "budget_exceeded", budgetBlocked = true)
        }
        val settings = try {
            VoiceStore(appCtx).load()
        } catch (_: Exception) {
            null
        }
        val host = if (settings?.region == "singapore") "dashscope-intl.aliyuncs.com" else "dashscope.aliyuncs.com"
        val url = "https://$host/api/v1/services/aigc/text-generation/generation"
        val primary = taskModel(task)
        val chain = ArrayList<String>()
        chain.add(primary)
        for (m in FALLBACK) if (m != primary) chain.add(m)

        var lastError = ""
        for ((idx, model) in chain.withIndex()) {
            val t0 = System.currentTimeMillis()
            val r = callOnce(url, key, model, messages, jsonMode, maxTokens, temperature, timeoutSec)
            val ms = System.currentTimeMillis() - t0
            if (r == null) {
                lastError = if (lastDetail.isNotBlank()) "http_fail(${lastDetail})" else "http_fail"
                continue
            }
            val (text, tin, tout) = r
            if (text.isBlank()) {
                lastError = "empty_output"
                continue
            }
            val total = tin + tout
            recordUsage(task, model, tin, tout, total, ms)
            val cost = budget.charge(task, model, tin, tout, budgeted)
            Log.i(
                TAG,
                "LLM_OK task=$task model=$model tokens=$tin/$tout ms=$ms cost=$cost " +
                    "fallback=${idx > 0} out_chars=${text.length}",
            )
            try {
                val rs = com.deskpet.eyes.core.metrics.RuntimeStats
                rs.event("model_call", ms = ms, source = rs.SRC_AUTO, meta = JSONObject().put("kind", "text").put("task", task).put("model", model).put("tokens", total).put("ok", true))
                rs.event("meta:cost", source = rs.SRC_AUTO, meta = JSONObject().put("cny", cost).put("model", model).put("task", task))
            } catch (_: Exception) {
            }
            return LlmResult(true, text, model, tin, tout, ms, fallback = idx > 0)
        }
        Log.w(TAG, "LLM_FAIL task=$task err=$lastError")
        try {
            val rs = com.deskpet.eyes.core.metrics.RuntimeStats
            rs.event("model_call", source = rs.SRC_AUTO, meta = JSONObject().put("kind", "text").put("task", task).put("ok", false).put("err", lastError.take(40)))
        } catch (_: Exception) {
        }
        return LlmResult(false, error = lastError.ifBlank { "unknown" })
    }

    /**
     * Phase 7.12：指定模型直连调用（用于评测/模型可用性探测/后台专家委派）。
     * 不做 fallback 链，失败直接返回原因（含 HTTP 状态摘要），计费与用量照常记录。
     */
    fun complete(
        model: String,
        messages: List<ChatMsg>,
        maxTokens: Int = 400,
        temperature: Double = 0.4,
        timeoutSec: Int = 30,
        budgeted: Boolean = true,
        estimatedTokens: Int = 1400,
    ): LlmResult {
        if (messages.isEmpty()) return LlmResult(false, error = "empty_messages")
        val key = try {
            SecureStore.get(appCtx).ifBlank { BuildConfig.QWEN_API_KEY }.trim()
        } catch (_: Exception) {
            ""
        }
        if (key.isEmpty()) return LlmResult(false, error = "no_api_key")
        if (prefs.getBoolean("force_fail", false)) return LlmResult(false, error = "forced_fail")
        val m = model.trim()
        if (m.isEmpty()) return LlmResult(false, error = "empty_model")
        if (budgeted && !budget.canSpendModel(m, estimatedTokens)) {
            return LlmResult(false, error = "budget_exceeded", budgetBlocked = true)
        }
        lastDetail = ""
        val settings = try { VoiceStore(appCtx).load() } catch (_: Exception) { null }
        val host = if (settings?.region == "singapore") "dashscope-intl.aliyuncs.com" else "dashscope.aliyuncs.com"
        val url = "https://$host/api/v1/services/aigc/text-generation/generation"
        val t0 = System.currentTimeMillis()
        val r = callOnce(url, key, m, messages, false, maxTokens, temperature, timeoutSec)
        val ms = System.currentTimeMillis() - t0
        if (r == null) {
            val err = if (lastDetail.isNotBlank()) "http_fail(${lastDetail.take(90)})" else "http_fail"
            Log.w(TAG, "LLM_COMPLETE_FAIL model=$m err=$err")
            return LlmResult(false, error = err)
        }
        val (text, tin, tout) = r
        if (text.isBlank()) return LlmResult(false, error = "empty_output")
        val total = tin + tout
        recordUsage("eval", m, tin, tout, total, ms)
        val cost = budget.charge("eval", m, tin, tout, budgeted)
        try {
            val rs = com.deskpet.eyes.core.metrics.RuntimeStats
            rs.event("model_call", ms = ms, source = rs.SRC_AUTO, meta = JSONObject().put("kind", "text").put("task", "eval").put("model", m).put("tokens", total).put("ok", true))
            rs.event("meta:cost", source = rs.SRC_AUTO, meta = JSONObject().put("cny", cost).put("model", m).put("task", "eval"))
        } catch (_: Exception) {
        }
        Log.i(TAG, "LLM_COMPLETE_OK model=$m tokens=$tin/$tout ms=$ms cost=$cost chars=${text.length}")
        return LlmResult(true, text.trim(), m, tin, tout, ms, fallback = false)
    }

    /**
     * 小爱接入：OpenAI 兼容 Chat Completions（/compatible-mode/v1/chat/completions）。
     * 与 [complete] 共用同一把 API Key、同一套用量/预算/统计，仅协议不同；供统一文本对话做工具循环。
     */
    fun compatibleChat(
        task: String,
        model: String,
        messages: JSONArray,
        tools: JSONArray? = null,
        maxTokens: Int = 600,
        temperature: Double = 0.5,
        timeoutSec: Int = 45,
        budgeted: Boolean = false,
    ): CompatResult {
        if (messages.length() == 0) return CompatResult(false, error = "empty_messages")
        val key = try {
            SecureStore.get(appCtx).ifBlank { BuildConfig.QWEN_API_KEY }.trim()
        } catch (_: Exception) {
            ""
        }
        if (key.isEmpty()) return CompatResult(false, error = "no_api_key")
        if (prefs.getBoolean("force_fail", false)) return CompatResult(false, error = "forced_fail")
        val m = model.trim().ifEmpty { "qwen-flash" }
        if (budgeted && !budget.canSpendModel(m, 1600)) {
            return CompatResult(false, error = "budget_exceeded", model = m)
        }
        val settings = try { VoiceStore(appCtx).load() } catch (_: Exception) { null }
        val host = if (settings?.region == "singapore") "dashscope-intl.aliyuncs.com" else "dashscope.aliyuncs.com"
        val url = "https://$host/compatible-mode/v1/chat/completions"
        val body = JSONObject()
            .put("model", m)
            .put("messages", messages)
            .put("max_tokens", maxTokens.coerceIn(64, 2000))
            .put("temperature", temperature.coerceIn(0.0, 1.0))
        if (tools != null && tools.length() > 0) {
            body.put("tools", tools)
            body.put("tool_choice", "auto")
        }
        val t0 = System.currentTimeMillis()
        var httpErr = ""
        try {
            val client = OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(timeoutSec.coerceIn(5, 90).toLong(), TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $key")
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                val ms = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    httpErr = "http_${resp.code}:${text.replace('\n', ' ').take(140)}"
                    lastDetail = httpErr
                    Log.w(TAG, "LLM_COMPAT_HTTP ${resp.code} model=$m")
                    return CompatResult(false, error = "http_fail(${httpErr.take(90)})", model = m, ms = ms)
                }
                val payload = JSONObject(text)
                val msg = payload.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    ?: JSONObject()
                val content = msg.optString("content").trim()
                val toolCalls = msg.optJSONArray("tool_calls")?.takeIf { it.length() > 0 }
                if (content.isBlank() && toolCalls == null) {
                    return CompatResult(false, error = "empty_output", model = m, ms = ms)
                }
                val usage = payload.optJSONObject("usage") ?: JSONObject()
                val tin = usage.optInt("prompt_tokens", 0)
                val tout = usage.optInt("completion_tokens", 0)
                val total = tin + tout
                recordUsage(task, m, tin, tout, total, ms)
                val cost = budget.charge(task, m, tin, tout, budgeted)
                try {
                    val rs = com.deskpet.eyes.core.metrics.RuntimeStats
                    rs.event(
                        "model_call", ms = ms, source = rs.SRC_REAL,
                        meta = JSONObject().put("kind", "text_compat").put("task", task)
                            .put("model", m).put("tokens", total).put("ok", true),
                    )
                    rs.event(
                        "meta:cost", source = rs.SRC_REAL,
                        meta = JSONObject().put("cny", cost).put("model", m).put("task", task),
                    )
                } catch (_: Exception) {
                }
                Log.i(
                    TAG,
                    "LLM_COMPAT_OK task=$task model=$m tokens=$tin/$tout ms=$ms cost=$cost " +
                        "tools=${toolCalls?.length() ?: 0} chars=${content.length}",
                )
                return CompatResult(true, content, toolCalls, msg, m, tin, tout, ms)
            }
        } catch (e: Exception) {
            val ms = System.currentTimeMillis() - t0
            httpErr = e.javaClass.simpleName + ":" + (e.message ?: "").take(140)
            lastDetail = httpErr
            Log.w(TAG, "LLM_COMPAT_ERR model=$m ${e.javaClass.simpleName}")
            return CompatResult(false, error = "http_fail(${httpErr.take(90)})", model = m, ms = ms)
        }
    }

    private fun callOnce(
        url: String,
        key: String,
        model: String,
        messages: List<ChatMsg>,
        jsonMode: Boolean,
        maxTokens: Int,
        temperature: Double,
        timeoutSec: Int,
    ): Triple<String, Int, Int>? {
        val arr = JSONArray()
        for (m in messages) arr.put(JSONObject().put("role", m.role).put("content", m.content))
        val params = JSONObject()
            .put("result_format", "message")
            .put("max_tokens", maxTokens.coerceIn(64, 3000))
            .put("temperature", temperature.coerceIn(0.0, 1.0))
        // 注：DashScope 文本生成接口对部分模型不支持 response_format=json_object（会直接 HTTP 4xx）。
        // JSON 约束由提示词 + 调用方容错解析（extractJsonObject）保证，这里不再下发该参数。
        val body = JSONObject()
            .put("model", model)
            .put("input", JSONObject().put("messages", arr))
            .put("parameters", params)
        return try {
            val client = OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(timeoutSec.coerceIn(5, 60).toLong(), TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
            val req = Request.Builder().url(url)
                .header("Authorization", "Bearer $key")
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    lastDetail = "http_${resp.code}:" + text.replace('\n', ' ').take(140)
                    Log.w(TAG, "LLM_HTTP ${resp.code} model=$model")
                    return null
                }
                val payload = JSONObject(text)
                val output = payload.optJSONObject("output") ?: JSONObject()
                val content = output.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content") ?: ""
                val usage = payload.optJSONObject("usage") ?: JSONObject()
                Triple(
                    content.trim(),
                    usage.optInt("input_tokens", 0),
                    usage.optInt("output_tokens", 0),
                )
            }
        } catch (e: Exception) {
            lastDetail = e.javaClass.simpleName + ":" + (e.message ?: "").take(140)
            Log.w(TAG, "LLM_ERR model=$model ${e.javaClass.simpleName}")
            null
        }
    }

    private fun recordUsage(task: String, model: String, tin: Int, tout: Int, total: Int, ms: Long) {
        try {
            DeskPetDb.get(appCtx).writableDatabase.insert("usage_records", null, ContentValues().apply {
                put("id", Ids.newId())
                put("session_id", "llm:$task")
                put("conversation_id", "")
                put("model", model)
                put("input_tokens", tin)
                put("output_tokens", tout)
                put("total_tokens", if (total > 0) total else tin + tout)
                put("cost_status", "ESTIMATE")
                put("created_at", DevClock.now())
            })
        } catch (_: Exception) {
        }
    }

    fun budgetJson(): JSONObject = budget.json()

    fun setDailyBudget(yuan: Double) = budget.setDailyLimit(yuan)

    fun setBudgetEnabled(on: Boolean) = budget.setEnabled(on)

    fun usageToday(): JSONObject = budget.usage()

    fun stateJson(): JSONObject = JSONObject()
        .put("tasks", taskCatalog())
        .put("budget", budgetJson())
        .put("has_key", hasKey())
        .put("catalog", ModelCatalog.json())
        .put("note", "文本侧统一网关；实时语音模型不在此处切换")

    fun hasKey(): Boolean = try {
        SecureStore.get(appCtx).ifBlank { BuildConfig.QWEN_API_KEY }.trim().isNotEmpty()
    } catch (_: Exception) {
        false
    }

    /** 文本侧任务标识（供调用方按任务路由/记账）。 */
    object Tasks {
        const val CONSOLIDATE = "consolidate"
        const val AGENT = "agent"
        const val REFLECT = "reflect"
        const val RERANK = "rerank"
        const val DIARY = "diary"
        /** Phase 6.2：统一记忆决策（复杂语义/冲突/本地模型不确定时的云端补充）。 */
        const val MEMORY_DECIDE = "memory_decide"
    }

    /**
     * P5.7 模型目录：供应商 + 可用文本模型 + 单价（估算）。支持运行时配置更新，
     * 预留 SiliconFlow（无 Key 时不参与路由）。价格仅用于预算估算，不作账单依据。
     */
    object ModelCatalog {
        data class Entry(val id: String, val provider: String, val inPrice: Double, val outPrice: Double)

        val DASHSCOPE_TEXT = listOf(
            Entry("qwen-flash", "dashscope", 0.00015, 0.0015),
            Entry("qwen-turbo", "dashscope", 0.0003, 0.0006),
            Entry("qwen-plus", "dashscope", 0.0008, 0.002),
            Entry("qwen-max", "dashscope", 0.0024, 0.0096),
        )

        /** 预留：SiliconFlow 开通后在这里追加条目即可参与路由。 */
        val SILICONFLOW_TEXT = listOf<Entry>()

        fun all(): List<Entry> = DASHSCOPE_TEXT + SILICONFLOW_TEXT

        fun find(id: String): Entry? = all().firstOrNull { it.id == id }

        fun estimate(model: String, tin: Int, tout: Int): Double {
            val e = find(model) ?: return (tin / 1000.0) * 0.0008 + (tout / 1000.0) * 0.002
            return (tin / 1000.0) * e.inPrice + (tout / 1000.0) * e.outPrice
        }

        fun json(): org.json.JSONArray {
            val arr = org.json.JSONArray()
            for (e in all()) {
                arr.put(
                    org.json.JSONObject().put("id", e.id).put("provider", e.provider)
                        .put("in_yuan_per_k", e.inPrice).put("out_yuan_per_k", e.outPrice),
                )
            }
            return arr
        }
    }

    /** 只要 JSON 对象（容忍 ```json 包裹与前后说明文字）。 */
    companion object {
        private const val TAG = "DeskPetVoice"

        /** 任务 → 默认模型（均可运行时覆盖）。统一用低成本模型，复杂反思可用 qwen-plus。 */
        private val DEFAULT_TASK_MODEL = mapOf(
            Tasks.CONSOLIDATE to "qwen-flash",
            Tasks.AGENT to "qwen-flash",
            Tasks.REFLECT to "qwen-plus",
            Tasks.RERANK to "qwen-flash",
            Tasks.DIARY to "qwen-flash",
            Tasks.MEMORY_DECIDE to "qwen-flash",
        )

        // P5.7 实测：qwen-turbo 在当前账号返回 404（已从兜底链移除）；
        // 兜底链 flash → plus（plus 仅在 flash 故障时使用，费用可控且已实测可用）。
        private val FALLBACK = listOf("qwen-flash", "qwen-plus")

        @Volatile private var instance: LlmGateway? = null

        fun get(ctx: Context): LlmGateway =
            instance ?: synchronized(this) {
                instance ?: LlmGateway(ctx).also { instance = it }
            }

        fun extractJsonObject(raw: String): JSONObject? {
            val text = raw.trim()
            if (text.isEmpty()) return null
            val start = text.indexOf('{')
            val end = text.lastIndexOf('}')
            if (start < 0 || end <= start) return null
            return try {
                JSONObject(text.substring(start, end + 1))
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * 自主行为预算（默认每天 0.5 元，可在调试通道调整）。
 * 只统计 budgeted 任务（智能体思考、每日反思）；记忆整理等不计入但同样记录用量。
 */
class BudgetManager(
    private val ctx: Context,
    private val prefs: android.content.SharedPreferences,
) {

    fun enabled(): Boolean = prefs.getBoolean("budget_enabled", true)

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean("budget_enabled", on).apply()
    }

    fun dailyLimit(): Double = prefs.getFloat("budget_daily_yuan", 0.5f).toDouble()

    fun setDailyLimit(yuan: Double) {
        prefs.edit().putFloat("budget_daily_yuan", yuan.toFloat().coerceIn(0f, 50f)).apply()
    }

    private fun dayKey(): String = DevClock.dayKey()

    fun spentToday(): Double {
        val day = prefs.getString("budget_day", "") ?: ""
        if (day != dayKey()) return 0.0
        return prefs.getFloat("budget_spent", 0f).toDouble()
    }

    private fun callsToday(): Int {
        val day = prefs.getString("budget_day", "") ?: ""
        if (day != dayKey()) return 0
        return prefs.getInt("budget_calls", 0)
    }

    /** 预估一次调用是否还付得起（按输入+输出 token 粗估）。 */
    fun canSpend(task: String, estimatedTokens: Int): Boolean {
        if (!enabled()) return true
        val est = estimate(taskModelOf(task), estimatedTokens / 2, estimatedTokens / 2)
        val left = dailyLimit() - spentToday()
        if (left <= 0.00001) return false
        return est <= left + 0.00001
    }

    private fun taskModelOf(task: String): String = when (task) {
        LlmGateway.Tasks.AGENT, LlmGateway.Tasks.CONSOLIDATE, LlmGateway.Tasks.RERANK -> "qwen-flash"
        LlmGateway.Tasks.REFLECT -> "qwen-plus"
        else -> "qwen-flash"
    }

    fun canSpendModel(model: String, estimatedTokens: Int): Boolean {
        if (!enabled()) return true
        val est = estimate(model, estimatedTokens / 2, estimatedTokens / 2)
        val left = dailyLimit() - spentToday()
        if (left <= 0.00001) return false
        return est <= left + 0.00001
    }

    /** 记录花费，返回本次估算费用（元）。跨天自动清零。 */
    fun charge(task: String, model: String, tin: Int, tout: Int, budgeted: Boolean): Double {
        val cost = estimate(model, tin, tout)
        val day = dayKey()
        val sameDay = (prefs.getString("budget_day", "") ?: "") == day
        val spent = (if (sameDay) prefs.getFloat("budget_spent", 0f).toDouble() else 0.0) + cost
        val calls = (if (sameDay) prefs.getInt("budget_calls", 0) else 0) + 1
        val agentSpent = (if (sameDay) prefs.getFloat("agent_spent", 0f).toDouble() else 0.0) + if (budgeted) cost else 0.0
        prefs.edit()
            .putString("budget_day", day)
            .putFloat("budget_spent", spent.toFloat())
            .putInt("budget_calls", calls)
            .putFloat("agent_spent", agentSpent.toFloat())
            .putLong("last_call_at", DevClock.now())
            .apply()
        return Math.round(cost * 10000.0) / 10000.0
    }

    fun json(): JSONObject = JSONObject()
        .put("enabled", enabled())
        .put("daily_limit_yuan", dailyLimit())
        .put("spent_today_yuan", Math.round(spentToday() * 10000.0) / 10000.0)
        .put("agent_spent_today_yuan", Math.round(
            (if ((prefs.getString("budget_day", "") ?: "") == dayKey()) prefs.getFloat("agent_spent", 0f).toDouble() else 0.0) * 10000.0
        ) / 10000.0)
        .put("calls_today", callsToday())
        .put("day", dayKey())

    fun usage(): JSONObject = JSONObject()
        .put("day", dayKey())
        .put("calls_today", callsToday())
        .put("spent_today_yuan", Math.round(spentToday() * 10000.0) / 10000.0)

    /** 单价（元/千 token，估算；仅用于预算控制，不作账单依据）。 */
    private fun estimate(model: String, tin: Int, tout: Int): Double = LlmGateway.ModelCatalog.estimate(model, tin, tout)
}
