package com.deskpet.eyes.core.memory

import android.content.ContentValues
import android.content.Context
import android.os.Looper
import android.util.Log
import com.deskpet.eyes.core.ai.ChatMsg
import com.deskpet.eyes.core.ai.LlmGateway
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.domain.EvidenceTypes
import com.deskpet.eyes.core.domain.Ids
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 6.2 统一记忆决策体系。
 *
 * 分工：
 * - 本地 0.6B（MemOperator/MemReader，llama.cpp llama-server on 127.0.0.1）：
 *   异步候选提取（recall 较高），结果只写入 memory_candidates，不直接污染长期记忆；
 * - 云端 Flash（LlmGateway MEMORY_DECIDE）：
 *   会话结束/累计 4 条后的统一决策（ADD/UPDATE/MERGE/FORGET/SKIP/RESOLVE/PENDING），
 *   参考本地候选做校验与合并，经 MemoryManager.applyDecisions 统一入口落库；
 * - 程序负责：身份/归属绑定、来源幂等、墓碑/敏感词/格式校验、状态记录与重试。
 *
 * 原则：本地推理永远在独立低优先级线程异步执行，不阻塞语音线程；
 * 日志只输出计数/耗时/错误类型，不输出记忆正文；模型文件独立存放不打包 APK。
 */

data class MemoryInferInput(
    val messageId: String,
    val text: String,
    val transcript: String,
    val speakerLabel: String,
    val related: List<Pair<String, String>>,
    val now: Long = System.currentTimeMillis(),
)

data class MemoryInferenceResult(
    val ok: Boolean,
    val decisions: List<MemoryDecision> = emptyList(),
    val latencyMs: Long = 0,
    val tokensIn: Int = 0,
    val tokensOut: Int = 0,
    val model: String = "",
    val error: String = "",
    val schemaOk: Boolean = true,
    /** 实际推理来源：jni / http / cloud / mock。 */
    val source: String = "",
)

data class MemoryDecision(
    val action: String,
    val category: String = "FACT",
    val subject: String = "SELF",
    val key: String = "",
    val value: String = "",
    val targetMemoryId: String? = null,
    val importance: Float = 0.5f,
    val confidence: Float = 0.6f,
    val expiresAt: Long? = null,
    val sourceMessageId: String = "",
    // ---- Phase 6.4 决策 v2 ----
    val subjectRef: String = "",
    val predicate: String = "",
    val objectRef: String = "",
    val label: String = "",
    val relationStatus: String = "",
    val targetEntityId: String? = null,
    val sourceMessageIds: List<String> = emptyList(),
    val evidenceType: String = "USER_STATED",
    val validFrom: Long? = null,
    val validUntil: Long? = null,
    val subjectKind: String = "",
    /** Phase 9.8.1 P0-5：家庭共享标记——家庭公共事实（物品位置/家庭安排）全员可召回，个人内容保持私密。 */
    val shared: Boolean = false,
) {
    fun effectiveSubjectRef(): String = subjectRef.ifBlank { subject.ifBlank { "SELF" } }
    fun effectivePredicate(): String = predicate.ifBlank { key }
    fun effectiveSources(): List<String> {
        val out = LinkedHashSet<String>()
        for (s in sourceMessageIds) if (s.isNotBlank()) out.add(s)
        if (sourceMessageId.isNotBlank()) out.add(sourceMessageId)
        return out.toList()
    }

    fun toJson(): JSONObject = JSONObject()
        .put("action", action)
        .put("category", category)
        .put("subject", subject)
        .put("key", key)
        .put("value", value)
        .put("target_memory_id", targetMemoryId ?: JSONObject.NULL)
        .put("importance", importance.toDouble())
        .put("confidence", confidence.toDouble())
        .put("expires_at", expiresAt ?: JSONObject.NULL)
        .put("source_msg_id", sourceMessageId)
        .put("subject_ref", effectiveSubjectRef())
        .put("predicate", effectivePredicate())
        .put("object_ref", objectRef)
        .put("label", label)
        .put("relation_status", relationStatus)
        .put("target_entity_id", targetEntityId ?: JSONObject.NULL)
        .put("source_message_ids", JSONArray(sourceMessageIds))
        .put("evidence_type", evidenceType)
        .put("valid_from", validFrom ?: JSONObject.NULL)
        .put("valid_until", validUntil ?: JSONObject.NULL)

    companion object {
        val ACTIONS = setOf("ADD", "UPDATE", "MERGE", "LINK", "SUPERSEDE", "RESOLVE", "FORGET", "SKIP", "PENDING")
        val CATEGORIES = setOf("PROFILE", "PREFERENCE", "RELATION", "FACT", "PLAN", "EPISODIC", "TEMPORARY", "SELF")

        /** 模型常把空值输出为字符串 "null"/"NULL"，统一清理为空白。 */
        private fun clean(raw: String): String {
            val t = raw.trim()
            return if (t.equals("null", true) || t.equals("none", true)) "" else t
        }

        private val INFER_ACTIONS = setOf("INFER", "INFERENCE", "SUGGEST", "SUGGESTION", "PROPOSE", "GUESS", "NOTE")
        private val ADD_ALIAS_ACTIONS = setOf("PLAN", "EVENT", "FACT", "REMEMBER", "RECORD", "MEMORY", "INTENT", "NEED")

        private fun normalizeAction(raw: String): String {
            val t = raw.trim().uppercase()
            if (t in ACTIONS) return t
            if (t in INFER_ACTIONS || t in ADD_ALIAS_ACTIONS) return "ADD"
            if (t in setOf("RELATE", "LINK_RELATION", "RELATIONSHIP")) return "LINK"
            if (t in setOf("RESOLVE_ISSUE", "COMPLETE", "DONE", "FINISH")) return "RESOLVE"
            if (t in setOf("ASK", "CLARIFY", "QUESTION", "UNCERTAIN", "TO_CONFIRM")) return "PENDING"
            return when {
                t.contains("推论") || t.contains("推测") || t.contains("建议") || t.contains("猜测") -> "ADD"
                t.contains("新增") || t.contains("添加") || t.contains("记录") -> "ADD"
                t.contains("更新") || t.contains("纠正") || t.contains("修改") -> "UPDATE"
                t.contains("合并") -> "MERGE"
                t.contains("关联") || t.contains("关系") || t.contains("链接") -> "LINK"
                t.contains("取代") || t.contains("替换") || t.contains("变更") -> "SUPERSEDE"
                t.contains("遗忘") || t.contains("删除") || t.contains("忘掉") -> "FORGET"
                t.contains("跳过") || t.contains("忽略") -> "SKIP"
                t.contains("待确认") || t.contains("暂存") || t.contains("待补充") -> "PENDING"
                t.contains("解决") || t.contains("完成") -> "RESOLVE"
                else -> t
            }
        }

        private fun normalizeCategory(raw: String, memoryType: String, key: String, value: String): String {
            val c = raw.trim().uppercase()
            if (c in CATEGORIES) return c
            return when (c) {
                "CORE" -> "PROFILE"
                "RELATIONSHIP" -> "RELATION"
                "GOAL", "TASK", "INTENT" -> "PLAN"
                "EVENT", "EPISODE", "MILESTONE" -> "EPISODIC"
                "PREFERENCE" -> "PREFERENCE"
                else -> mapLegacyCategory(memoryType, key, value)
            }
        }

        /** 解析时间：毫秒数 / 秒数 / ISO 日期（yyyy-MM-dd[ HH:mm]） / 中文年月日。不可解析返回 null。 */
        fun parseTime(raw: Any?): Long? {
            if (raw == null || raw == JSONObject.NULL) return null
            if (raw is Number) {
                val v = raw.toLong()
                if (v <= 0) return null
                return if (v in 1..99_999_999_999L) v * 1000 else v
            }
            val s = raw.toString().trim()
            if (s.isEmpty() || s == "null") return null
            s.toLongOrNull()?.let { v -> if (v <= 0) return null else return if (v in 1..99_999_999_999L) v * 1000 else v }
            val patterns = listOf(
                Regex("(\\d{4})[-/.年](\\d{1,2})[-/.月](\\d{1,2})日?(?:\\s+(\\d{1,2}):(\\d{2}))?"),
                Regex("(\\d{1,2})月(\\d{1,2})日"),
            )
            patterns[0].find(s)?.let { m ->
                return try {
                    val cal = java.util.Calendar.getInstance()
                    cal.clear()
                    cal.set(m.groupValues[1].toInt(), m.groupValues[2].toInt() - 1, m.groupValues[3].toInt(),
                        m.groupValues[4].toIntOrNull() ?: 0, m.groupValues[5].toIntOrNull() ?: 0)
                    cal.timeInMillis
                } catch (_: Exception) {
                    null
                }
            }
            patterns[1].find(s)?.let { m ->
                return try {
                    val cal = java.util.Calendar.getInstance()
                    cal.clear()
                    val year = cal.get(java.util.Calendar.YEAR)
                    cal.set(year, m.groupValues[1].toInt() - 1, m.groupValues[2].toInt())
                    cal.timeInMillis
                } catch (_: Exception) {
                    null
                }
            }
            return null
        }

        fun fromJson(o: JSONObject, defaultSourceMsg: String = ""): MemoryDecision? {
            val rawAction = o.optString("action", "ADD").trim()
            val action = normalizeAction(rawAction)
            if (action !in ACTIONS) return null
            val rawEvidence = o.optString("evidence_type", o.optString("evidence", "")).trim()
            // 模型用 INFER/SUGGEST 之类动作表达推测时，强制归为未确认推论（不得当作已确认事实）
            val evidence = if (rawEvidence.isBlank() && rawAction.uppercase() in INFER_ACTIONS) EvidenceTypes.INFERRED
            else EvidenceTypes.normalize(rawEvidence.ifBlank { "USER_STATED" })
            val cat = normalizeCategory(
                o.optString("category", ""), o.optString("memory_type", ""),
                o.optString("key", o.optString("predicate", "")), o.optString("value", ""),
            )
            val ids = ArrayList<String>()
            o.optJSONArray("source_message_ids")?.let { a ->
                for (i in 0 until minOf(a.length(), 6)) {
                    val s = a.optString(i, "").trim()
                    if (s.isNotBlank()) ids.add(s)
                }
            }
            if (ids.isEmpty()) o.optString("source_message_ids", "").split(",").forEach { if (it.isNotBlank()) ids.add(it.trim()) }
            val single = o.optString("source_msg_id", "").trim()
            if (single.isNotBlank() && single != "null" && single !in ids) ids.add(single)
            if (ids.isEmpty() && defaultSourceMsg.isNotBlank()) ids.add(defaultSourceMsg)
            val subject = clean(o.optString("subject", "SELF")).take(40).ifBlank { "SELF" }
            val subjectRef = clean(o.optString("subject_ref", "")).take(64)
            return MemoryDecision(
                action = action,
                category = cat,
                subject = subject,
                key = clean(o.optString("key", "")).take(40),
                value = clean(o.optString("value", "")).take(200),
                targetMemoryId = clean(o.optString("target_memory_id", "")).takeIf { it.isNotBlank() },
                importance = o.optDouble("importance", 0.6).toFloat().coerceIn(0.05f, 1f),
                confidence = o.optDouble("confidence", 0.6).toFloat().coerceIn(0.0f, 1f),
                expiresAt = if (o.has("expires_at")) parseTime(o.opt("expires_at")) else null,
                sourceMessageId = ids.firstOrNull { it != defaultSourceMsg } ?: defaultSourceMsg,
                subjectRef = subjectRef.ifBlank { if (subject == "SELF") "" else subject },
                predicate = clean(o.optString("predicate", "")).take(60),
                objectRef = clean(o.optString("object_ref", "")).take(64),
                label = clean(o.optString("label", "")).take(24),
                relationStatus = clean(o.optString("relation_status", "")).uppercase().take(12),
                targetEntityId = clean(o.optString("target_entity_id", "")).takeIf { it.isNotBlank() },
                sourceMessageIds = ids,
                evidenceType = evidence,
                validFrom = if (o.has("valid_from")) parseTime(o.opt("valid_from")) else null,
                validUntil = if (o.has("valid_until")) parseTime(o.opt("valid_until")) else null,
                subjectKind = clean(o.optString("subject_kind", "")).uppercase().take(16),
                shared = o.optBoolean("shared", false),
            )
        }

        fun mapLegacyCategory(memoryType: String, key: String, value: String): String {
            val mt = memoryType.lowercase()
            val t = (key + " " + value)
            return when {
                t.contains("名字") || t.contains("姓名") || t.contains("称呼") || t.contains("生日") ||
                    t.contains("住在") || t.contains("职业") || t.contains("过敏") -> "PROFILE"
                mt.contains("user") && (t.contains("喜欢") || t.contains("不喜欢") || t.contains("爱吃") || t.contains("爱喝") || t.contains("讨厌")) -> "PREFERENCE"
                t.contains("喜欢") || t.contains("不喜欢") || t.contains("讨厌") || t.contains("爱吃") || t.contains("爱喝") -> "PREFERENCE"
                t.contains("老婆") || t.contains("老公") || t.contains("妈妈") || t.contains("爸爸") ||
                    t.contains("女儿") || t.contains("儿子") || t.contains("朋友") || t.contains("同事") ||
                    t.contains("猫") || t.contains("狗") || t.contains("女朋友") || t.contains("男朋友") -> "RELATION"
                t.contains("计划") || t.contains("准备") || t.contains("打算") || t.contains("下周") || t.contains("要去") -> "PLAN"
                t.contains("已经") || t.contains("昨天") || t.contains("上周") || t.contains("回来") -> "EPISODIC"
                t.contains("放在") || t.contains("位置") -> "FACT"
                else -> "FACT"
            }
        }
    }
}

interface MemoryInference {
    val id: String
    fun available(): Boolean
    fun infer(input: MemoryInferInput): MemoryInferenceResult
}

/** 本地 0.6B 模型（llama.cpp llama-server，OpenAI 兼容接口，仅本机回环）。 */
class LocalModelInference(private val ctx: Context) : MemoryInference {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(50, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    override val id: String = "local-0.6b"

    fun baseUrl(): String = prefs.getString("local_base_url", "http://127.0.0.1:8080") ?: "http://127.0.0.1:8080"

    /**
     * Phase 7.4：默认关闭本地 0.6B 重复候选推理（6.5 评测显示精确率/延迟/内存均无明确收益），
     * 权威整理统一交云端 Flash；保留 JNI 能力，可用 `mem model on` 手动打开。
     */
    fun enabled(): Boolean = prefs.getBoolean("local_enabled", false)

    /** 模型文件独立存放目录（应用外部私有目录，覆盖安装不丢；不打包 APK）。 */
    fun modelDir(): String = try {
        appCtx.getExternalFilesDir("models")?.absolutePath ?: ""
    } catch (_: Exception) {
        ""
    }

    /** Phase 6.5.4：优先应用内 JNI 推理（libllama_jni.so）；仅在库不可用或显式配置 http 时回退旧本地服务。 */
    fun prefersJni(): Boolean = LlamaEngine.available() && prefs.getString("local_backend", "jni") != "http"

    fun threads(): Int = prefs.getInt("local_threads", 4).coerceIn(1, 8)
    fun setThreads(t: Int) = prefs.edit().putInt("local_threads", t.coerceIn(1, 8)).apply()

    fun modelFile(): File? {
        return try {
            val f = File(LocalModelServerManager.get(appCtx).modelPath())
            if (f.exists() && f.length() > 10_000_000L) f else null
        } catch (_: Exception) {
            null
        }
    }

    @Volatile var lastRawPreview: String = ""

    @Volatile private var healthAt = 0L
    @Volatile private var healthOk = false
    @Volatile private var lastHealthDetail = ""
    private val healthRefreshing = AtomicBoolean(false)
    private val probeExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-mem-health").apply { isDaemon = true }
    }

    /** 真实网络探活；只能在非主线程调用。 */
    private fun refreshHealth(): Boolean {
        val now = System.currentTimeMillis()
        healthOk = try {
            val req = Request.Builder().url(baseUrl().trimEnd('/') + "/health").get().build()
            client.newCall(req).execute().use { r ->
                val body = r.body?.string() ?: ""
                lastHealthDetail = "http_${r.code}:${body.take(40)}"
                r.isSuccessful && body.contains("ok")
            }
        } catch (e: Exception) {
            lastHealthDetail = e.javaClass.simpleName + ":" + (e.message ?: "").take(60)
            false
        }
        healthAt = now
        return healthOk
    }

    override fun available(): Boolean {
        if (!enabled()) return false
        if (prefersJni()) {
            return LlamaEngine.isLoaded() || modelFile() != null
        }
        val now = System.currentTimeMillis()
        if (now - healthAt < 5000L) return healthOk
        // 主线程禁止网络：改为后台刷新并返回上次结果（引擎工作线程会同步刷新）
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (healthRefreshing.compareAndSet(false, true)) {
                probeExec.execute {
                    try { refreshHealth() } catch (_: Exception) {} finally { healthRefreshing.set(false) }
                }
            }
            return healthOk
        }
        return refreshHealth()
    }

    /** 预加载：JNI 模式在应用进程内加载模型；HTTP 模式沿用本地服务管理器（失败安全降级）。 */
    fun load(): JSONObject {
        if (prefersJni()) {
            val f = modelFile()
            if (f == null) {
                healthAt = 0L
                healthOk = false
                return JSONObject().put("ok", false).put("backend", "jni").put("error", "model_missing")
                    .put("model_dir", modelDir()).put("model_path", LocalModelServerManager.get(appCtx).modelPath())
                    .put("jni", LlamaEngine.status())
            }
            val r = LlamaEngine.load(f.absolutePath, 2048, threads())
            healthAt = 0L
            healthOk = r.optBoolean("ok", false)
            return JSONObject().put("ok", r.optBoolean("ok", false)).put("backend", "jni")
                .put("model_dir", modelDir()).put("model_path", f.absolutePath)
                .put("load", r).put("jni", LlamaEngine.status()).put("error", r.optString("error"))
        }
        val mgr = LocalModelServerManager.get(appCtx)
        val server = mgr.ensureRunning()
        healthAt = 0L
        val ok = refreshHealth()
        return JSONObject().put("ok", ok || server.optBoolean("ok", false))
            .put("backend", "http").put("base_url", baseUrl()).put("model_dir", modelDir())
            .put("health_detail", lastHealthDetail).put("server", server)
    }

    /** 释放：释放 JNI 模型/上下文并结束本地服务，清理连接与健康缓存。 */
    fun release(): JSONObject {
        val stopped = try { LocalModelServerManager.get(appCtx).stop() } catch (_: Exception) { JSONObject().put("ok", false) }
        val jni = if (LlamaEngine.available()) LlamaEngine.release() else JSONObject().put("ok", true).put("skipped", true)
        healthAt = 0L
        healthOk = false
        try {
            client.connectionPool.evictAll()
        } catch (_: Exception) {
        }
        return JSONObject().put("ok", true).put("released", true).put("server", stopped).put("jni", jni)
    }

    override fun infer(input: MemoryInferInput): MemoryInferenceResult {
        val t0 = System.currentTimeMillis()
        val prompt = buildPrompt(input)
        if (prefersJni()) {
            val f = modelFile() ?: return fail(t0, "model_missing", source = "jni")
            if (!LlamaEngine.isLoaded()) {
                val lr = LlamaEngine.load(f.absolutePath, 2048, threads())
                if (!lr.optBoolean("ok", false)) return fail(t0, "load_failed:" + lr.optString("error"), source = "jni")
            }
            val timeoutMs = prefs.getLong("local_timeout_ms", 35_000L).coerceIn(3000L, 60_000L)
            val opts = (if (prefs.getBoolean("local_opt_prefix", true)) 1 else 0) or
                (if (prefs.getBoolean("local_opt_early_stop", true)) 2 else 0) or
                (if (prefs.getBoolean("local_opt_grammar", false)) 4 else 0)
            val g = LlamaEngine.generate(
                prompt = buildChatPrompt(prompt),
                maxTokens = 384,
                temperature = 0f,
                topP = 1f,
                topK = 40,
                seed = 42,
                timeoutMs = timeoutMs,
                opts = opts,
            )
            if (!g.ok) return fail(t0, g.error.ifBlank { "jni_generate_failed" }, g.tokensIn, g.tokensOut, source = "jni")
            lastRawPreview = g.text.take(1200)
            return parseGenerated(g.text, input, t0, g.tokensIn, g.tokensOut, "jni")
        }
        val body = JSONObject()
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", prompt)))
            .put("temperature", 0.0)
            .put("max_tokens", 384)
            .put("stream", false)
            .put("cache_prompt", true)
            .put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
        var text = ""
        var tin = 0
        var tout = 0
        try {
            val req = Request.Builder().url(baseUrl().trimEnd('/') + "/v1/chat/completions")
                .post(body.toString().toRequestBody(JSON_TYPE)).build()
            client.newCall(req).execute().use { r ->
                val raw = r.body?.string() ?: ""
                if (!r.isSuccessful) {
                    return fail(t0, "http_${r.code}", source = "http")
                }
                val payload = JSONObject(raw)
                text = payload.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    ?.optString("content") ?: ""
                val usage = payload.optJSONObject("usage") ?: JSONObject()
                tin = usage.optInt("prompt_tokens", 0)
                tout = usage.optInt("completion_tokens", 0)
            }
        } catch (e: Exception) {
            return fail(t0, e.javaClass.simpleName, source = "http")
        }
        lastRawPreview = text.take(1200)
        return parseGenerated(text, input, t0, tin, tout, "http")
    }

    /** 统一解析本地模型输出：HTTP/JNI 共用同一套 JSON 与候选构造逻辑。 */
    private fun parseGenerated(text: String, input: MemoryInferInput, t0: Long, tin: Int, tout: Int, source: String): MemoryInferenceResult {
        val json = extractJson(text)
        val list = json?.optJSONArray("memory list") ?: json?.optJSONArray("memory_list") ?: extractMemoryListFallback(text)
        if (list == null) {
            return if (json != null) fail(t0, "schema_missing_list", tin, tout, source)
            else fail(t0, "invalid_json", tin, tout, source)
        }
        val out = ArrayList<MemoryDecision>()
        for (i in 0 until minOf(list.length(), 8)) {
            val it = list.optJSONObject(i) ?: continue
            val value = it.optString("value").trim().take(200)
            if (value.isEmpty()) continue
            val key = it.optString("key").trim().take(40)
            val cat = MemoryDecision.mapLegacyCategory(it.optString("memory_type"), key, value)
            val imp = when (cat) {
                "PROFILE" -> 0.85f
                "RELATION" -> 0.75f
                "PREFERENCE" -> 0.65f
                "PLAN" -> 0.6f
                else -> 0.55f
            }
            out.add(
                MemoryDecision(
                    action = "ADD",
                    category = cat,
                    subject = if (input.speakerLabel.isNotBlank()) input.speakerLabel else "SELF",
                    subjectRef = "SELF",
                    predicate = key,
                    key = key,
                    value = value,
                    importance = imp,
                    confidence = 0.55f,
                    sourceMessageId = input.messageId,
                    sourceMessageIds = listOf(input.messageId),
                    evidenceType = EvidenceTypes.UNCONFIRMED,
                )
            )
        }
        val ms = System.currentTimeMillis() - t0
        return MemoryInferenceResult(true, out, ms, tin, tout, id, "", true, source)
    }

    /** 容错解析：模型输出被截断/尾部重复时，若 "memory list" 数组本身完整，仍可提取候选（不因 summary 未闭合丢弃有效内容）。 */
    private fun extractMemoryListFallback(text: String): JSONArray? {
        val key = when {
            text.contains("\"memory list\"") -> "\"memory list\""
            text.contains("\"memory_list\"") -> "\"memory_list\""
            else -> return null
        }
        val k = text.indexOf(key)
        val start = text.indexOf('[', k)
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        for (i in start until text.length) {
            val c = text[i]
            if (inStr) {
                if (esc) esc = false
                else if (c == '\\') esc = true
                else if (c == '"') inStr = false
            } else {
                when (c) {
                    '"' -> inStr = true
                    '[' -> depth++
                    ']' -> {
                        depth--
                        if (depth == 0) {
                            return try { JSONArray(text.substring(start, i + 1)) } catch (_: Exception) { null }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun buildChatPrompt(prompt: String): String {
        // MemOperator-0.6B 使用 ChatML 模板；与原 llama-server --jinja + enable_thinking=false 保持一致
        return "<|im_start|>user\n$prompt<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("backend", if (prefersJni()) "jni" else "http")
        .put("enabled", enabled())
        .put("available", available())
        .put("model_dir", modelDir())
        .put("model_path", LocalModelServerManager.get(appCtx).modelPath())
        .put("model_exists", modelFile() != null)
        .put("threads", threads())
        .put("opt_prefix_cache", prefs.getBoolean("local_opt_prefix", true))
        .put("opt_early_stop", prefs.getBoolean("local_opt_early_stop", true))
        .put("opt_grammar", prefs.getBoolean("local_opt_grammar", false))
        .put("jni", LlamaEngine.status())
        .put("server", LocalModelServerManager.get(appCtx).status())
        .put("base_url", baseUrl())

    private fun fail(t0: Long, err: String, tin: Int = 0, tout: Int = 0, source: String = "http"): MemoryInferenceResult =
        MemoryInferenceResult(false, emptyList(), System.currentTimeMillis() - t0, tin, tout, id, err,
            schemaOk = err == "invalid_json" || err == "schema_missing_list", source = source)

    private fun buildPrompt(input: MemoryInferInput): String {
        val sb = StringBuilder()
        sb.append(PROMPT_ZH_A1)
        sb.append("对话：\n")
        sb.append(input.transcript.take(3000))
        val cur = if (input.transcript.contains(input.text.take(24))) "" else "user: ${input.text}\n"
        sb.append(cur)
        return sb.toString()
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val PREFS = "deskpet_mem6"
        private val JSON_TYPE = "application/json".toMediaType()

        /** 官方 MemReader/MemOperator-0.6B A.1 结构化抽取提示词（中文版，仅格式说明，无示例）。 */
        private const val PROMPT_ZH_A1 = """您是记忆提取专家。您的任务是根据用户与助手之间的对话，从用户的角度提取记忆。这意味着要识别出用户可能记住的信息，包括他们自身的经历、想法、计划，或其他人（如助手）做出的并对用户产生影响或被用户认可的相关陈述和行为。

请执行：
1. 识别反映用户经历、信念、关切、决策、计划或反应的信息——包括用户认可或回应的来自助手的有意义输入。如果消息来自用户，请提取与用户相关的记忆；如果来自助手，则仅提取用户认可或回应的事实性记忆。
2. 清晰解析所有时间、人物和事件的指代：
   - 如果可能，使用消息时间戳将相对时间表达（如“昨天”、“下周五”）转换为绝对日期。
   - 明确区分事件时间和消息时间。
   - 如果存在不确定性，需明确说明（例如，“约2025年6月”，“具体日期不详”）。
   - 若提及具体地点，请包含在内。
   - 将所有代词、别名和模糊指代解析为全名或明确身份。
   - 如有同名人物，需加以区分。
3. 始终以第三人称视角撰写，使用“用户”或提及的姓名来指代用户，而不是使用第一人称（“我”、“我们”、“我的”）。例如，写“用户感到疲惫……”而不是“我感到疲惫……”。
4. 不要遗漏用户可能记住的任何信息。
   - 包括所有关键经历、想法、情绪反应和计划——即使看似微小。
   - 优先考虑完整性和保真度，而非简洁性。
   - 不要泛化或跳过对用户具有个人意义的细节。
5. 请避免在提取的记忆中包含违反国家法律法规或涉及政治敏感的信息。

返回一个有效的 JSON 对象，结构如下：
{
  "memory list": [
    {
      "key": <字符串，唯一且简洁的记忆标题>,
      "memory_type": <字符串，"LongTermMemory" 或 "UserMemory">,
      "value": <详细、独立且无歧义的记忆陈述，与输入对话语言一致>,
      "tags": <相关主题关键词列表>
    }
  ],
  "summary": <从用户视角自然总结上述记忆的段落，与输入语言一致>
}
注意：若对话中没有值得长期记住的信息（如纯寒暄、提问且无新信息），请返回 {"memory list": [], "summary": ""}，不要编造或照抄提示中的任何示例内容。

"""

        fun extractJson(raw: String): JSONObject? {
            var t = raw.trim()
            t = t.replace(Regex("(?s)<think>.*?</think>"), "").trim()
            if (t.startsWith("```")) {
                t = t.removePrefix("```json").removePrefix("```").trim()
                if (t.endsWith("```")) t = t.removeSuffix("```").trim()
            }
            val s = t.indexOf('{')
            val e = t.lastIndexOf('}')
            if (s < 0 || e <= s) return null
            return try {
                JSONObject(t.substring(s, e + 1))
            } catch (_: Exception) {
                null
            }
        }
    }
}

/** 云端 Flash 统一记忆决策推理（复杂语义/冲突/批量整理/本地不确定结果补充）。 */
class CloudModelInference(private val ctx: Context) : MemoryInference {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_mem6", Context.MODE_PRIVATE)

    override val id: String = "cloud-flash"

    override fun available(): Boolean = cloudEnabled() && LlmGateway.get(appCtx).hasKey()

    fun cloudEnabled(): Boolean = prefs.getBoolean("cloud_enabled", true)

    override fun infer(input: MemoryInferInput): MemoryInferenceResult {
        val t0 = System.currentTimeMillis()
        val system = MemoryPrompts.cloudSystem(appCtx)
        val user = StringBuilder()
        user.append("当前时间：").append(formatTime(input.now)).append('\n')
        user.append("当前说话人：").append(input.speakerLabel.ifBlank { "未知" }).append('\n')
        try {
            val es = MemoryEntityStore(appCtx)
            val ents = es.promptEntitiesBlock(12)
            if (ents.isNotBlank()) user.append(ents)
            val rels = es.promptRelationsBlock(16)
            if (rels.isNotBlank()) user.append(rels)
            val infs = es.promptInferencesBlock(5)
            if (infs.isNotBlank()) user.append(infs)
        } catch (_: Exception) {
        }
        if (input.related.isNotEmpty()) {
            user.append("已有相关记忆（只能引用其中真实 id，不能编造 id）：\n")
            for ((id, content) in input.related.take(8)) {
                user.append("- id=").append(id).append(" | ").append(content.take(80)).append('\n')
            }
        }
        user.append("对话：\n").append(input.transcript.take(4000)).append('\n')
        user.append("请输出 JSON 决策：")
        // Phase 9.8：切换已验证可用的 OpenAI 兼容端点（旧原生端点已不稳定）
        val messages = org.json.JSONArray()
            .put(org.json.JSONObject().put("role", "system").put("content", system))
            .put(org.json.JSONObject().put("role", "user").put("content", user.toString()))
        val r = LlmGateway.get(appCtx).compatibleChat(
            task = LlmGateway.Tasks.MEMORY_DECIDE,
            model = id,
            messages = messages,
            maxTokens = 800,
            temperature = 0.1,
            timeoutSec = 25,
            budgeted = false,
        )
        val ms = System.currentTimeMillis() - t0
        if (!r.ok) {
            return MemoryInferenceResult(false, emptyList(), ms, r.tokensIn, r.tokensOut, r.model.ifBlank { id }, r.error)
        }
        val obj = LlmGateway.extractJsonObject(r.content)
            ?: return MemoryInferenceResult(false, emptyList(), ms, r.tokensIn, r.tokensOut, r.model, "invalid_json", schemaOk = false)
        val decisions = parseDecisions(obj, input.messageId)
        return MemoryInferenceResult(true, decisions, ms, r.tokensIn, r.tokensOut, r.model.ifBlank { id })
    }

    private fun formatTime(ms: Long): String = try {
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
        sdf.format(java.util.Date(ms))
    } catch (_: Exception) {
        ms.toString()
    }

    companion object {
        private const val TAG = "DeskPetVoice"

        /** 统一决策提示词固定由 MemoryPrompts 提供（18 条原则 + 数据契约）。 */

        fun parseDecisions(obj: JSONObject, defaultMsgId: String): List<MemoryDecision> {
            val out = ArrayList<MemoryDecision>()
            val arr = obj.optJSONArray("decisions")
            if (arr != null) {
                for (i in 0 until minOf(arr.length(), 24)) {
                    val d = arr.optJSONObject(i) ?: continue
                    MemoryDecision.fromJson(d, defaultMsgId)?.let { out.add(it) }
                }
                return out
            }
            // 兼容旧字段 facts
            val facts = obj.optJSONArray("facts")
            if (facts != null) {
                for (i in 0 until minOf(facts.length(), 8)) {
                    val f = facts.optJSONObject(i) ?: continue
                    val v = f.optString("value").trim().take(200)
                    if (v.isEmpty()) continue
                    val cat = MemoryDecision.mapLegacyCategory(f.optString("type"), "", v)
                    out.add(
                        MemoryDecision(
                            action = "ADD",
                            category = cat,
                            subject = "SELF",
                            key = "",
                            value = v,
                            importance = f.optDouble("importance", 0.7).toFloat().coerceIn(0.1f, 1f),
                            confidence = 0.8f,
                            sourceMessageId = defaultMsgId,
                        )
                    )
                }
            }
            return out
        }
    }
}

/** 推理路由与运行统计（本地优先、云端补充、超时/取消/异常计数）。 */
class MemoryInferenceRouter(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_mem6", Context.MODE_PRIVATE)
    val local = LocalModelInference(appCtx)
    val cloud = CloudModelInference(appCtx)

    companion object {
        val wakeExecutor = Executors.newSingleThreadExecutor { r ->
            Thread(r, "deskpet-mem-local").apply {
                isDaemon = true
                priority = Thread.MIN_PRIORITY
            }
        }
        val stats = RouterStats()
    }

    class RouterStats {
        val queueDepth = AtomicInteger(0)
        val localOk = AtomicInteger(0)
        val localFail = AtomicInteger(0)
        val cloudOk = AtomicInteger(0)
        val cloudFail = AtomicInteger(0)
        val downgrades = AtomicInteger(0)
        @Volatile var currentModel: String = "none"
        @Volatile var lastLatencyMs: Long = 0
        @Volatile var lastError: String = ""
        @Volatile var lastOp: String = ""
        val recentOps = ArrayDeque<String>()

        @Synchronized fun op(text: String) {
            lastOp = text
            recentOps.addLast(text)
            while (recentOps.size > 12) recentOps.removeFirst()
        }

        fun json(): JSONObject {
            val ops = JSONArray()
            synchronized(this) { for (x in recentOps) ops.put(x) }
            return JSONObject()
                .put("current_model", currentModel)
                .put("queue_depth", queueDepth.get())
                .put("local_ok", localOk.get())
                .put("local_fail", localFail.get())
                .put("cloud_ok", cloudOk.get())
                .put("cloud_fail", cloudFail.get())
                .put("cloud_downgrades", downgrades.get())
                .put("last_latency_ms", lastLatencyMs)
                .put("last_error", lastError)
                .put("recent_ops", ops)
        }
    }

    fun localEnabled(): Boolean {
        // 一次性迁移：旧安装未显式配置过时，默认关闭本地重复候选推理（2026-12 Phase 7.4）
        if (!prefs.getBoolean("local_default_off_v1", false)) {
            prefs.edit().putBoolean("local_enabled", false).putBoolean("local_default_off_v1", true).apply()
        }
        return local.enabled()
    }
    fun setLocalEnabled(on: Boolean) {
        prefs.edit().putBoolean("local_enabled", on).putBoolean("local_default_off_v1", true).apply()
    }
    fun setCloudEnabled(on: Boolean) = prefs.edit().putBoolean("cloud_enabled", on).apply()
    fun mode(): String = prefs.getString("mode", "auto") ?: "auto"
    fun setMode(m: String) = prefs.edit().putString("mode", m.trim().lowercase()).apply()
    fun timeoutMs(): Long = prefs.getLong("local_timeout_ms", 35000L).coerceIn(3000L, 60000L)
    fun setTimeoutMs(ms: Long) = prefs.edit().putLong("local_timeout_ms", ms.coerceIn(3000L, 60000L)).apply()
    fun setBaseUrl(url: String) = prefs.edit().putString("local_base_url", url.trim()).apply()

    /** 异步本地推理（带超时与取消），在独立低优先级线程执行。 */
    fun inferLocalAsync(input: MemoryInferInput): Future<MemoryInferenceResult> {
        val task = wakeExecutor.submit<MemoryInferenceResult> {
            stats.queueDepth.incrementAndGet()
            try {
                stats.currentModel = local.id
                val r = local.infer(input)
                stats.lastLatencyMs = r.latencyMs
                if (r.ok) {
                    stats.localOk.incrementAndGet()
                    stats.op("local:ok:${r.decisions.size}:${r.latencyMs}ms")
                } else {
                    stats.localFail.incrementAndGet()
                    stats.lastError = r.error
                    stats.op("local:fail:${r.error}")
                }
                r
            } catch (e: Exception) {
                stats.localFail.incrementAndGet()
                stats.lastError = e.javaClass.simpleName
                stats.op("local:err:${e.javaClass.simpleName}")
                MemoryInferenceResult(false, error = e.javaClass.simpleName, model = local.id)
            } finally {
                stats.queueDepth.decrementAndGet()
            }
        }
        return task
    }

    fun awaitLocal(input: MemoryInferInput, timeoutMs: Long = timeoutMs()): MemoryInferenceResult {
        val f = inferLocalAsync(input)
        return try {
            f.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            f.cancel(true)
            stats.localFail.incrementAndGet()
            stats.lastError = "timeout"
            stats.op("local:timeout")
            MemoryInferenceResult(false, error = "timeout", model = local.id)
        } catch (e: Exception) {
            stats.lastError = e.javaClass.simpleName
            MemoryInferenceResult(false, error = e.javaClass.simpleName, model = local.id)
        }
    }

    fun inferCloud(input: MemoryInferInput): MemoryInferenceResult {
        stats.currentModel = cloud.id
        val r = try {
            cloud.infer(input)
        } catch (e: Exception) {
            MemoryInferenceResult(false, error = e.javaClass.simpleName, model = cloud.id)
        }
        stats.lastLatencyMs = r.latencyMs
        if (r.ok) {
            stats.cloudOk.incrementAndGet()
            stats.op("cloud:ok:${r.decisions.size}:${r.latencyMs}ms")
        } else {
            stats.cloudFail.incrementAndGet()
            stats.lastError = r.error
            stats.op("cloud:fail:${r.error}")
        }
        return r
    }

    fun noteDowngrade() {
        stats.downgrades.incrementAndGet()
    }

    fun stateJson(): JSONObject = stats.json()
        .put("mode", mode())
        .put("local_enabled", localEnabled())
        .put("local_available", local.available())
        .put("local_backend", if (local.prefersJni()) "jni" else "http")
        .put("local_model_dir", local.modelDir())
        .put("local_base_url", local.baseUrl())
        .put("cloud_enabled", cloud.cloudEnabled())
        .put("cloud_available", cloud.available())
        .put("timeout_ms", timeoutMs())
}

/** 统一记忆决策引擎：单轮异步候选提取 + 生命周期状态 + 调试状态。 */
class MemoryDecisionEngine private constructor(ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_mem6", Context.MODE_PRIVATE)
    private val repos = SqliteRepositories.get(appCtx)
    private val memory = MemoryManager(appCtx)
    private val router = MemoryInferenceRouter(appCtx)
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-mem-engine").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    fun router(): MemoryInferenceRouter = router

    fun processTurnAsync(
        messageId: String,
        sessionId: Long,
        turnId: Int,
        text: String,
        owner: String,
    ) {
        if (messageId.isBlank() || text.isBlank()) return
        worker.execute {
            try {
                processTurn(messageId, sessionId, turnId, text, owner)
            } catch (e: Exception) {
                markState(messageId, "FAILED_RETRY", lastError = e.javaClass.simpleName)
                Log.w(TAG, "MEM_TURN_FAIL msg=$messageId err=${e.javaClass.simpleName}")
            }
        }
    }

    private fun processTurn(messageId: String, sessionId: Long, turnId: Int, text: String, owner: String) {
        if (!memory.isMemoryAllowed()) {
            upsertState(messageId, sessionId, turnId, owner, "SKIPPED", 0, 0, "memory_disabled", 0)
            return
        }
        // 同一事实已有可靠结果（如 Realtime 工具已即时保存并绑定该消息来源）时不再跑本地模型重复理解
        if (PendingRecall.hasActiveSource(appCtx, messageId)) {
            upsertState(messageId, sessionId, turnId, owner, "SKIPPED", 0, 0, "already_saved", 0)
            return
        }
        // Phase 7.4：默认不启用本地 0.6B 重复候选推理 → 直接标记等待云端整理，不加载模型、不计为降级
        if (!router.localEnabled()) {
            upsertState(messageId, sessionId, turnId, owner, "WAIT_CLOUD", 0, 0, "local_disabled", 0)
            return
        }
        ensureLocalServer()
        if (!router.local.available()) {
            // 手动启用了本地模型但不可用：交给后台云端整理（累计 4 条统一决策），不阻塞、不逐句调用云端
            upsertState(messageId, sessionId, turnId, owner, "WAIT_CLOUD", 0, 0, "", 0)
            router.noteDowngrade()
            return
        }
        upsertState(messageId, sessionId, turnId, owner, "RUNNING", 0, 0, "", 0)
        val transcript = buildTranscript(messageId)
        val related = try {
            com.deskpet.eyes.core.household.MemoryScopeContext.withScopedOwner(owner) {
                MemorySearch2(appCtx).search(text, limit = 5, allowCloudRerank = false)
                    .hits.map { it.memory.id to it.memory.content }
            }
        } catch (_: Exception) {
            emptyList()
        }
        val label = ownerLabel(owner)
        val input = MemoryInferInput(messageId, text, transcript, label, related)
        val r = router.awaitLocal(input)
        if (!r.ok) {
            val st = getState(messageId)
            val attempts = (st?.optInt("attempts") ?: 0) + 1
            upsertState(messageId, sessionId, turnId, owner, "FAILED_RETRY", 0, attempts, r.error, r.latencyMs)
            return
        }
        // 本地结果只写候选，不直接写长期记忆（防止提问/闲聊误记与幻觉污染）
        var n = 0
        for (d in r.decisions) {
            if (d.action == "SKIP") continue
            if (d.value.isBlank() || SENSITIVE.containsMatchIn(d.value)) continue
            if (d.value.length > 200) continue
            if (storeCandidate(messageId, owner, d)) n++
        }
        upsertState(messageId, sessionId, turnId, owner, if (n > 0) "CANDIDATES" else "NO_CANDIDATE", n, 0, "", r.latencyMs)
        audit(messageId, owner, "local", "CANDIDATE", r.decisions, r.latencyMs)
        Log.i(TAG, "MEM_TURN_LOCAL msg=$messageId candidates=$n ms=${r.latencyMs}")
    }

    /** 声纹迟到后回填该消息的候选/状态归属。 */
    fun onSpeakerClaimed(messageId: String, owner: String) {
        if (messageId.isBlank() || owner.isBlank()) return
        try {
            val db = DeskPetDb.get(appCtx).writableDatabase
            db.update("memory_candidates", ContentValues().apply { put("owner", owner); put("updated_at", System.currentTimeMillis()) },
                "message_id=? AND owner=''", arrayOf(messageId))
            db.update("memory_turn_state", ContentValues().apply { put("owner", owner); put("updated_at", System.currentTimeMillis()) },
                "message_id=? AND owner=''", arrayOf(messageId))
        } catch (_: Exception) {
        }
    }

    fun markTurnState(messageId: String, state: String, error: String = "") {
        markState(messageId, state, lastError = error)
    }

    /** Phase 9.8：无 turn_state 行（历史补处理的老消息）时先补建，保证每条消息可追踪最终结果。 */
    fun markTurnStateUpsert(messageId: String, sessionId: Long, state: String, error: String = "") {
        if (getState(messageId) == null) {
            upsertState(messageId, sessionId, -1, "", state, 0, 0, error, 0)
        } else {
            markState(messageId, state, lastError = error)
        }
    }

    fun markState(messageId: String, state: String, lastError: String = "") {
        if (messageId.isBlank()) return
        try {
            DeskPetDb.get(appCtx).writableDatabase.update(
                "memory_turn_state",
                ContentValues().apply { put("state", state); put("updated_at", System.currentTimeMillis()); if (lastError.isNotEmpty()) put("last_error", lastError) },
                "message_id=?", arrayOf(messageId),
            )
        } catch (_: Exception) {
        }
    }

    private fun upsertState(
        messageId: String, sessionId: Long, turnId: Int, owner: String, state: String,
        candidates: Int, attempts: Int, error: String, latencyMs: Long,
    ) {
        try {
            val db = DeskPetDb.get(appCtx).writableDatabase
            val now = System.currentTimeMillis()
            val cv = ContentValues().apply {
                put("message_id", messageId); put("session_id", sessionId); put("turn_id", turnId)
                put("owner", owner); put("state", state); put("candidate_count", candidates)
                put("attempts", attempts); put("last_error", error.take(80)); put("local_latency_ms", latencyMs)
                put("updated_at", now)
            }
            val cur = getState(messageId)
            if (cur == null) {
                cv.put("created_at", now)
                db.insertWithOnConflict("memory_turn_state", null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
            } else {
                db.update("memory_turn_state", cv, "message_id=?", arrayOf(messageId))
            }
        } catch (_: Exception) {
        }
    }

    private fun getState(messageId: String): JSONObject? = try {
        DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT state,attempts,owner FROM memory_turn_state WHERE message_id=?", arrayOf(messageId),
        ).use { c ->
            if (c.moveToFirst()) JSONObject().put("state", c.getString(0)).put("attempts", c.getInt(1)).put("owner", c.getString(2) ?: "") else null
        }
    } catch (_: Exception) {
        null
    }

    fun storeCandidate(messageId: String, owner: String, d: MemoryDecision, status: String = "CANDIDATE"): Boolean {
        return try {
            val db = DeskPetDb.get(appCtx).writableDatabase
            val now = System.currentTimeMillis()
            val exists = db.rawQuery(
                "SELECT 1 FROM memory_candidates WHERE message_id=? AND value=? AND status IN ('CANDIDATE','PENDING') LIMIT 1",
                arrayOf(messageId, d.value),
            ).use { it.moveToFirst() }
            if (exists) return false
            db.insert("memory_candidates", null, ContentValues().apply {
                put("id", Ids.newId()); put("message_id", messageId); put("owner", owner)
                put("action", d.action); put("category", d.category); put("subject", d.subject)
                put("subject_ref", d.effectiveSubjectRef()); put("evidence_type", d.evidenceType)
                put("key", d.key); put("value", d.value); put("importance", d.importance)
                put("confidence", d.confidence); put("status", status); put("origin", "local")
                put("created_at", now); put("updated_at", now)
            })
            true
        } catch (_: Exception) {
            false
        }
    }

    /** 待补充确认的 PENDING 候选（后续整理时再核对，不直接当事实使用）。 */
    fun pendingCandidates(limit: Int = 6): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        try {
            DeskPetDb.get(appCtx).readableDatabase.rawQuery(
                "SELECT id,message_id,category,subject,key,value FROM memory_candidates WHERE status='PENDING' ORDER BY created_at DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        JSONObject().put("id", c.getString(0)).put("source_msg_id", c.getString(1))
                            .put("category", c.getString(2)).put("subject", c.getString(3))
                            .put("key", c.getString(4)).put("value", c.getString(5))
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /**
     * Phase 6.4（Review R4）：只处理指定消息的 PENDING 候选，绝不一次性清空全表。
     * 未在本批出现的 PENDING 候选保持原状，等待包含其来源消息的批次再核对。
     */
    /** 按候选 id 精确结案（仅用于之前批次遗留、在本批被明确校验到的 PENDING 候选）。 */
    fun resolvePendingCandidateIds(ids: List<String>, status: String = "RESOLVED") {
        if (ids.isEmpty()) return
        try {
            val db = DeskPetDb.get(appCtx).writableDatabase
            val cv = ContentValues().apply { put("status", status); put("updated_at", System.currentTimeMillis()) }
            for (id in ids.distinct()) db.update("memory_candidates", cv, "id=? AND status='PENDING'", arrayOf(id))
        } catch (_: Exception) {
        }
    }

    fun resolvePendingCandidates(status: String = "RESOLVED", messageIds: List<String>? = null) {
        if (messageIds != null && messageIds.isEmpty()) return
        try {
            val db = DeskPetDb.get(appCtx).writableDatabase
            val cv = ContentValues().apply { put("status", status); put("updated_at", System.currentTimeMillis()) }
            if (messageIds == null) {
                db.update("memory_candidates", cv, "status='PENDING'", null)
            } else {
                for (mid in messageIds) {
                    db.update("memory_candidates", cv, "status='PENDING' AND message_id=?", arrayOf(mid))
                }
            }
        } catch (_: Exception) {
        }
    }

    /** 取某批消息的本地候选（供云端统一决策参考，标记为“未验证候选”）。 */
    fun candidatesFor(messageIds: List<String>): List<JSONObject> {
        if (messageIds.isEmpty()) return emptyList()
        val out = ArrayList<JSONObject>()
        try {
            val db = DeskPetDb.get(appCtx).readableDatabase
            for (mid in messageIds) {
                db.rawQuery(
                    "SELECT message_id,category,subject,key,value,importance,confidence FROM memory_candidates WHERE message_id=? AND status='CANDIDATE' LIMIT 6",
                    arrayOf(mid),
                ).use { c ->
                    while (c.moveToNext()) {
                        out.add(
                            JSONObject()
                                .put("source_msg_id", c.getString(0))
                                .put("category", c.getString(1))
                                .put("subject", c.getString(2))
                                .put("key", c.getString(3))
                                .put("value", c.getString(4))
                                .put("importance", c.getDouble(5))
                                .put("confidence", c.getDouble(6))
                        )
                    }
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun markCandidates(messageIds: List<String>, status: String) {
        if (messageIds.isEmpty()) return
        try {
            val db = DeskPetDb.get(appCtx).writableDatabase
            for (mid in messageIds) {
                db.update("memory_candidates", ContentValues().apply { put("status", status); put("updated_at", System.currentTimeMillis()) },
                    "message_id=? AND status='CANDIDATE'", arrayOf(mid))
            }
        } catch (_: Exception) {
        }
    }

    fun audit(messageId: String, owner: String, origin: String, status: String, decisions: List<MemoryDecision>, latencyMs: Long) {
        try {
            val db = DeskPetDb.get(appCtx).writableDatabase
            val now = System.currentTimeMillis()
            for (d in decisions) {
                db.insert("memory_decisions", null, ContentValues().apply {
                    put("id", Ids.newId()); put("message_id", messageId); put("owner", owner)
                    put("action", d.action); put("category", d.category); put("subject", d.subject)
                    put("key", d.key); put("value_hash", sha(d.value)); put("value_len", d.value.length)
                    put("origin", origin); put("status", status); put("latency_ms", latencyMs)
                    put("evidence_type", d.evidenceType); put("created_at", now)
                })
            }
        } catch (_: Exception) {
        }
    }

    /** 应用启动/周期检查：继续未完成的本地推理或触发待整理云端批次。 */
    fun resumePendingAsync() {
        worker.execute {
            try {
                resumePending()
            } catch (e: Exception) {
                Log.w(TAG, "MEM_RESUME_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    /** 本地服务不可用时按配置尝试自动拉起（异常恢复），失败不影响云端降级与语音主链路。
     *  Phase 6.5.4：JNI 模式不依赖任何外部服务器，模型在异步推理线程内按需加载，无需拉起进程。 */
    private fun ensureLocalServer() {
        try {
            if (!router.localEnabled()) return
            if (router.local.prefersJni()) return
            val mgr = LocalModelServerManager.get(appCtx)
            if (mgr.autoStart() && !mgr.health()) {
                val r = mgr.ensureRunning()
                if (!r.optBoolean("ok", false)) MemoryInferenceRouter.stats.lastError = "local_server:" + r.optString("error")
            }
        } catch (_: Exception) {
        }
    }

    private fun resumePending(): JSONObject {
        val out = JSONObject()
        if (!memory.isMemoryAllowed()) return out.put("ok", false, ).put("reason", "memory_disabled")
        ensureLocalServer()
        val db = DeskPetDb.get(appCtx).readableDatabase
        val stale = System.currentTimeMillis() - 15_000L
        val rows = ArrayList<Triple<String, String, Int>>()
        db.rawQuery(
            "SELECT message_id,state,attempts FROM memory_turn_state WHERE state IN ('QUEUED','RUNNING','FAILED_RETRY') AND updated_at<? ORDER BY updated_at ASC LIMIT 12",
            arrayOf(stale.toString()),
        ).use { c ->
            while (c.moveToNext()) rows.add(Triple(c.getString(0), c.getString(1), c.getInt(2)))
        }
        var retried = 0
        for ((mid, state, attempts) in rows) {
            if (attempts >= 2) {
                markState(mid, "WAIT_CLOUD")
                continue
            }
            val text = messageText(mid)
            if (text.isBlank()) {
                markState(mid, "SKIPPED", "message_missing")
                continue
            }
            if (!router.localEnabled() || !router.local.available()) {
                markState(mid, "WAIT_CLOUD")
                continue
            }
            val owner = memory.messageSpeaker(mid).ifBlank { getState(mid)?.optString("owner") ?: "" }
            upsertState(mid, -1, -1, owner, "RUNNING", 0, attempts + 1, "", 0)
            val r = router.awaitLocal(
                MemoryInferInput(mid, text, buildTranscript(mid), ownerLabel(owner), emptyList())
            )
            if (r.ok) {
                var n = 0
                for (d in r.decisions) {
                    if (d.action != "SKIP" && d.value.isNotBlank() && !SENSITIVE.containsMatchIn(d.value) && storeCandidate(mid, owner, d)) n++
                }
                upsertState(mid, -1, -1, owner, if (n > 0) "CANDIDATES" else "NO_CANDIDATE", n, attempts + 1, "", r.latencyMs)
                retried++
            } else {
                upsertState(mid, -1, -1, owner, if (attempts + 1 >= 2) "WAIT_CLOUD" else "FAILED_RETRY", 0, attempts + 1, r.error, r.latencyMs)
            }
        }
        out.put("ok", true).put("retried", retried).put("failed", rows.size - retried)
        // 云端整理由 MemoryConsolidator 按 4 条阈值自行触发（由会话结束/智能体检查调用）
        return out
    }

    /** Phase 6.4（Review R1）：messages 的自增 id 与 uuid 不可混用，按 uuid 精确查询。 */
    private fun messageText(messageId: String): String = try {
        DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT text FROM messages WHERE uuid=?", arrayOf(messageId),
        ).use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" }
    } catch (_: Exception) {
        ""
    }

    private fun buildTranscript(messageId: String): String {
        val sb = StringBuilder()
        try {
            val db = DeskPetDb.get(appCtx).readableDatabase
            val rows = ArrayList<Triple<String, String, String>>()
            // R1：先按 uuid 定位自增 id，再按自增 id 取同一会话时间顺序（不再拿 uuid 与整数 id 比较）
            val anchorId = db.rawQuery("SELECT id FROM messages WHERE uuid=?", arrayOf(messageId)).use { c ->
                if (c.moveToFirst()) c.getLong(0) else -1L
            }
            if (anchorId > 0) {
                db.rawQuery(
                    "SELECT m.role,m.text,COALESCE(m.speaker,'') FROM messages m " +
                        "WHERE m.deleted_at IS NULL AND m.id<=? ORDER BY m.id DESC LIMIT 6",
                    arrayOf(anchorId.toString()),
                ).use { c ->
                    while (c.moveToNext()) rows.add(Triple(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: ""))
                }
            } else {
                db.rawQuery(
                    "SELECT m.role,m.text,COALESCE(m.speaker,'') FROM messages m " +
                        "WHERE m.deleted_at IS NULL ORDER BY m.id DESC LIMIT 6", null,
                ).use { c ->
                    while (c.moveToNext()) rows.add(Triple(c.getString(0), c.getString(1) ?: "", c.getString(2) ?: ""))
                }
            }
            for ((role, text, spk) in rows.reversed()) {
                val who = if (spk.isNotBlank() && spk != "unknown") "$role(${ownerLabel(spk)})" else role
                sb.append(who).append(": ").append(text.take(300)).append('\n')
            }
        } catch (_: Exception) {
        }
        return sb.toString().trim()
    }

    private fun ownerLabel(owner: String): String = when (owner) {
        "owner_male" -> "男主人"
        "owner_female" -> "女主人"
        else -> ""
    }

    /** 调试：对一段文本同步跑一次本地模型，返回结构化候选（仅 Debug 调试命令使用）。 */
    fun debugDecide(text: String): JSONObject {
        val t0 = System.currentTimeMillis()
        val r = router.awaitLocal(MemoryInferInput("debug", text, "user: $text", "", emptyList()), 45000L)
        val arr = JSONArray()
        for (d in r.decisions) arr.put(d.toJson())
        return JSONObject()
            .put("ok", r.ok).put("error", r.error).put("model", r.model)
            .put("latency_ms", r.latencyMs).put("wall_ms", System.currentTimeMillis() - t0)
            .put("tokens_in", r.tokensIn).put("tokens_out", r.tokensOut)
            .put("decisions", arr)
    }

    /** 调试/验收：对一段文本同步走云端 Flash 决策（真实模型理解，不落库，由调用方决定是否应用）。 */
    fun debugCloudDecide(text: String, messageId: String = "debug", transcript: String = ""): JSONObject {
        val t0 = System.currentTimeMillis()
        val related = try {
            MemorySearch2(appCtx).search(text, limit = 6, allowCloudRerank = false)
                .hits.map { it.memory.id to it.memory.content }
        } catch (_: Exception) {
            emptyList()
        }
        val tr = transcript.ifBlank { "user: $text" }
        val r = router.inferCloud(MemoryInferInput(messageId, text, tr, "", related))
        val arr = JSONArray()
        for (d in r.decisions) arr.put(d.toJson())
        return JSONObject()
            .put("ok", r.ok).put("error", r.error).put("model", r.model)
            .put("latency_ms", r.latencyMs).put("wall_ms", System.currentTimeMillis() - t0)
            .put("tokens_in", r.tokensIn).put("tokens_out", r.tokensOut)
            .put("decisions", arr)
    }

    /** 调试：查看某条消息的生命周期状态与本地候选。 */
    fun debugMessage(messageId: String): JSONObject {
        val out = JSONObject().put("ok", true)
        try {
            val db = DeskPetDb.get(appCtx).readableDatabase
            db.rawQuery(
                "SELECT state,owner,candidate_count,attempts,last_error,local_latency_ms,updated_at FROM memory_turn_state WHERE message_id=?",
                arrayOf(messageId),
            ).use { c ->
                if (c.moveToFirst()) {
                    out.put("state", c.getString(0)).put("owner", c.getString(1))
                        .put("candidates", c.getInt(2)).put("attempts", c.getInt(3))
                        .put("last_error", c.getString(4)).put("local_latency_ms", c.getLong(5))
                        .put("updated_at", c.getLong(6))
                }
            }
            val cands = JSONArray()
            db.rawQuery(
                "SELECT action,category,subject,key,value,status,confidence FROM memory_candidates WHERE message_id=? ORDER BY created_at ASC",
                arrayOf(messageId),
            ).use { c ->
                while (c.moveToNext()) {
                    cands.put(
                        JSONObject().put("action", c.getString(0)).put("category", c.getString(1))
                            .put("subject", c.getString(2)).put("key", c.getString(3))
                            .put("value", c.getString(4)).put("status", c.getString(5))
                            .put("confidence", c.getDouble(6))
                    )
                }
            }
            out.put("candidate_list", cands)
            val decs = JSONArray()
            db.rawQuery(
                "SELECT action,category,subject,key,status,origin,latency_ms FROM memory_decisions WHERE message_id=? ORDER BY created_at ASC",
                arrayOf(messageId),
            ).use { c ->
                while (c.moveToNext()) {
                    decs.put(
                        JSONObject().put("action", c.getString(0)).put("category", c.getString(1))
                            .put("subject", c.getString(2)).put("key", c.getString(3))
                            .put("status", c.getString(4)).put("origin", c.getString(5))
                            .put("latency_ms", c.getInt(6))
                    )
                }
            }
            out.put("decision_log", decs)
        } catch (e: Exception) {
            out.put("ok", false).put("error", e.javaClass.simpleName)
        }
        return out
    }

    fun stateJson(): JSONObject {
        val db = DeskPetDb.get(appCtx).readableDatabase
        var pending = 0
        var candidates = 0
        var waitCloud = 0
        var failed = 0
        try {
            db.rawQuery(
                "SELECT state,COUNT(*) FROM memory_turn_state GROUP BY state", null,
            ).use { c ->
                while (c.moveToNext()) {
                    when (c.getString(0)) {
                        "QUEUED", "RUNNING", "FAILED_RETRY" -> pending += c.getInt(1)
                        "CANDIDATES" -> candidates += c.getInt(1)
                        "WAIT_CLOUD" -> waitCloud += c.getInt(1)
                        "FAILED" -> failed += c.getInt(1)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return router.stateJson()
            .put("turn_pending", pending)
            .put("turn_candidates", candidates)
            .put("turn_wait_cloud", waitCloud)
            .put("turn_failed", failed)
            .put("decision_engine", "unified_v1")
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private val SENSITIVE = Regex("(密码|验证码|银行卡|信用卡|身份证|api\\s*key|apikey|密钥|口令|支付密码)", RegexOption.IGNORE_CASE)

        @Volatile private var instance: MemoryDecisionEngine? = null

        fun get(ctx: Context): MemoryDecisionEngine =
            instance ?: synchronized(this) {
                instance ?: MemoryDecisionEngine(ctx).also { instance = it }
            }

        fun sha(s: String): String = try {
            MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(8).joinToString("") { "%02x".format(it) }
        } catch (_: Exception) {
            ""
        }
    }
}
