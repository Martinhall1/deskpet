package com.deskpet.eyes.core.tasks

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.assistant.InformationProvider
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * P4.9 异步任务中心（本地后台执行，不阻塞语音链路）。
 *
 * 背景：联网信息查询单次 7.5~10.2 秒，若在工具调用里同步等待，整轮语音就被拖住。
 * 做法：
 * - 慢任务（联网查询、会话后记忆整理）交给后台线程池，工具立即返回「正在处理」；
 * - 完成后通过结果投递回调告知用户（会话中注入一句话 / 空闲时语音播报）；
 * - 相同请求去重（同一时刻只跑一份）、支持取消、结果写回原有 TTL 缓存；
 * - 分别统计「首次反馈耗时」（工具立即 ack，毫秒级）与「真正拿到答案耗时」。
 */
data class AsyncJob(
    val id: String,
    val kind: String,
    val key: String,
    val query: String,
    val notify: Boolean = true,
    val submittedAt: Long = System.currentTimeMillis(),
    var state: String = "RUNNING",
    var finishedAt: Long = 0L,
    var summary: String = "",
    var error: String = "",
    var resultJson: String = "",
    var sources: Int = 0,
    /** Phase 8：任务来源；"voice"=手机桌宠语音，其他（如 "term:xiaomi-lx06"）=终端，结果必须回到对应终端。 */
    val origin: String = "voice",
)

object AsyncTaskCenter {

    private const val TAG = "DeskPetVoice"
    private const val QUEUE_KEY = "pending"
    private const val STATS_KEY = "stats"

    private val pool = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "deskpet-async").apply { isDaemon = true }
    }
    private val seq = AtomicInteger(0)
    private val inflight = ConcurrentHashMap<String, AsyncJob>()
    private val history = LinkedHashMap<String, AsyncJob>()
    private val lock = Any()

    @Volatile private var appCtx: Context? = null
    /** 结果投递回调：返回 true 表示已成功送达（会话内或语音播报），false 则留在待投递队列。 */
    @Volatile var onResult: ((AsyncJob) -> Boolean)? = null
    /** Phase 8：终端来源（小爱）异步结果投递回调；绝不会再落到手机语音播报。 */
    @Volatile var onTerminalResult: ((AsyncJob) -> Boolean)? = null
    /** Phase 8：终端结果无法立即送达时由终端侧暂存（下次请求带回），不进手机待播队列。 */
    @Volatile var onTerminalUndelivered: ((AsyncJob) -> Unit)? = null

    fun init(ctx: Context) {
        if (appCtx == null) appCtx = ctx.applicationContext
    }

    private fun prefs() = appCtx?.getSharedPreferences("deskpet_async", Context.MODE_PRIVATE)

    private fun newId(): String = "job-" + System.currentTimeMillis().toString(36) + "-" + seq.incrementAndGet()

    /**
     * 提交联网查询。返回给模型的 ack（毫秒级），结果通过 [onResult] 异步投递。
     */
    fun submitSearch(
        ctx: Context,
        query: String,
        freshness: String,
        refresh: Boolean,
        origin: String = "voice",
    ): JSONObject {
        init(ctx)
        val q = query.trim()
        val org = origin.trim().ifBlank { "voice" }
        val key = "search|" + org + "|" + q.lowercase() + "|" + freshness
        val existing = inflight[key]
        if (existing != null) {
            Log.i(TAG, "ASYNC_DEDUP key=${q.take(20)} origin=$org id=${existing.id}")
            return ack(existing, dedup = true)
        }
        val job = AsyncJob(id = newId(), kind = "SEARCH", key = key, query = q, origin = org)
        return start(job) {
            val r = InformationProvider(ctx.applicationContext).search(q, freshness, refresh)
            // 已被用户取消：丢弃迟到结果，不覆盖状态、不投递
            if (job.state == "CANCELLED") {
                Log.i(TAG, "ASYNC_DISCARD_CANCELLED id=${job.id}")
                return@start
            }
            if (r.optBoolean("ok", false)) {
                val summary = r.optString("summary")
                job.sources = r.optJSONArray("sources")?.length() ?: 0
                job.summary = summary
                job.resultJson = r.toString()
                job.state = "DONE"
            } else {
                job.error = r.optString("error", "search_failed")
                job.summary = r.optString("message")
                job.resultJson = r.toString()
                job.state = "FAILED"
            }
        }
    }

    /** 通用后台任务：block 返回是否成功。 */
    fun submitRaw(ctx: Context, kind: String, key: String, notify: Boolean, block: () -> Boolean): AsyncJob {
        init(ctx)
        val job = AsyncJob(id = newId(), kind = kind, key = key, query = key, notify = notify)
        start(job) { block() }
        return job
    }

    private fun start(job: AsyncJob, block: () -> Unit): JSONObject {
        synchronized(lock) {
            inflight[job.key] = job
            history[job.id] = job
            while (history.size > 20) history.remove(history.keys.first())
        }
        val t0 = job.submittedAt
        pool.execute {
            try {
                block()
            } catch (e: Exception) {
                job.error = e.javaClass.simpleName
                job.state = "FAILED"
                Log.w(TAG, "ASYNC_FAIL kind=${job.kind} ${e.javaClass.simpleName}")
            } finally {
                job.finishedAt = System.currentTimeMillis()
                inflight.remove(job.key)
                val ms = job.finishedAt - t0
                if (job.state == "CANCELLED") {
                    // 取消后的迟到结果：不播报、不入队、不计入成功统计
                    Log.i(TAG, "ASYNC_CANCELLED_DONE kind=${job.kind} id=${job.id} answer_ms=$ms")
                } else {
                    recordLatency(ms, job.state)
                    if (job.kind == "SEARCH") {
                        try {
                            com.deskpet.eyes.core.metrics.LatencyRegistry.record("search_answer", ms)
                        } catch (_: Exception) {
                        }
                    }
                    Log.i(
                        TAG,
                        "ASYNC_DONE kind=${job.kind} id=${job.id} state=${job.state} answer_ms=$ms " +
                            "sources=${job.sources} query=${job.query.take(20)}",
                    )
                    val extraNotifyFailed = job.origin.isNotBlank() && job.origin != "voice" && job.state == "FAILED"
                    if (job.notify && (job.state == "DONE" || extraNotifyFailed)) {
                        if (job.origin.isNotBlank() && job.origin != "voice") {
                            // 终端来源：只回到对应终端，绝不进入手机语音待播队列
                            val delivered = try {
                                onTerminalResult?.invoke(job) ?: false
                            } catch (_: Exception) {
                                false
                            }
                            if (!delivered) {
                                try { onTerminalUndelivered?.invoke(job) } catch (_: Exception) { }
                            }
                            Log.i(TAG, "ASYNC_DONE origin=${job.origin} delivered=$delivered")
                        } else {
                            val delivered = try {
                                onResult?.invoke(job) ?: false
                            } catch (_: Exception) {
                                false
                            }
                            if (!delivered) enqueue(job)
                        }
                    }
                }
            }
        }
        return ack(job, dedup = false)
    }

    private fun ack(job: AsyncJob, dedup: Boolean): JSONObject = JSONObject()
        .put("ok", true)
        .put("status", "pending")
        .put("async", true)
        .put("dedup", dedup)
        .put("task_id", job.id)
        .put("query", job.query)
        .put("message", "正在查询，查到马上告诉你")
        .put("first_feedback_ms", (System.currentTimeMillis() - job.submittedAt).coerceAtLeast(0))
        .put("note", "结果会在查完后主动告知，不用重复问；普通对话不受影响")

    fun cancel(id: String): Boolean {
        val job = synchronized(lock) { history[id] } ?: return false
        if (job.state != "RUNNING") return false
        job.state = "CANCELLED"
        job.finishedAt = System.currentTimeMillis()
        inflight.remove(job.key)
        removeFromQueue(id)
        Log.i(TAG, "ASYNC_CANCEL id=$id")
        return true
    }

    fun cancelAll(): Int {
        var n = 0
        synchronized(lock) {
            for (j in history.values) {
                if (j.state == "RUNNING") {
                    j.state = "CANCELLED"
                    n++
                }
            }
            inflight.clear()
        }
        clearQueue()
        return n
    }

    // ---------------- 待投递结果队列 ----------------

    private fun enqueue(job: AsyncJob) {
        val p = prefs() ?: return
        try {
            val arr = JSONArray(p.getString(QUEUE_KEY, "[]"))
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") == job.id) continue
                out.put(o)
            }
            out.put(
                JSONObject()
                    .put("id", job.id).put("kind", job.kind).put("query", job.query)
                    .put("summary", job.summary.take(300)).put("sources", job.sources)
                    .put("ts", job.finishedAt).put("result", job.resultJson.take(4000)),
            )
            val trimmed = JSONArray()
            val start = (out.length() - 8).coerceAtLeast(0)
            for (i in start until out.length()) trimmed.put(out.get(i))
            p.edit().putString(QUEUE_KEY, trimmed.toString()).apply()
            Log.i(TAG, "ASYNC_QUEUED id=${job.id} pending=${trimmed.length()}")
        } catch (_: Exception) {
        }
    }

    fun pendingJobs(): List<JSONObject> {
        val p = prefs() ?: return emptyList()
        return try {
            val arr = JSONArray(p.getString(QUEUE_KEY, "[]"))
            val out = ArrayList<JSONObject>()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun markDelivered(id: String) {
        val p = prefs() ?: return
        try {
            val arr = JSONArray(p.getString(QUEUE_KEY, "[]"))
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("id") == id) continue
                out.put(o)
            }
            p.edit().putString(QUEUE_KEY, out.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun clearQueue() {
        prefs()?.edit()?.remove(QUEUE_KEY)?.apply()
    }

    private fun removeFromQueue(id: String) = markDelivered(id)

    // ---------------- 统计 ----------------

    private fun recordLatency(ms: Long, state: String) {
        val p = prefs() ?: return
        try {
            val arr = JSONArray(p.getString(STATS_KEY, "[]"))
            arr.put(JSONObject().put("ms", ms).put("state", state).put("ts", System.currentTimeMillis()))
            val out = JSONArray()
            val start = (arr.length() - 30).coerceAtLeast(0)
            for (i in start until arr.length()) out.put(arr.get(i))
            p.edit().putString(STATS_KEY, out.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun statsJson(): String {
        val p = prefs() ?: return """{"count":0}"""
        return try {
            val arr = JSONArray(p.getString(STATS_KEY, "[]"))
            val list = ArrayList<Long>()
            var fails = 0
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                list.add(o.optLong("ms", 0))
                if (o.optString("state") != "DONE") fails++
            }
            val sorted = list.sorted()
            fun q(v: Double) = if (sorted.isEmpty()) 0L else sorted[((sorted.size - 1) * v).toInt().coerceIn(0, sorted.size - 1)]
            JSONObject()
                .put("count", sorted.size)
                .put("failed", fails)
                .put("avg_ms", if (sorted.isEmpty()) 0 else sorted.average().toLong())
                .put("p50_ms", q(0.5)).put("p95_ms", q(0.95)).put("max_ms", sorted.lastOrNull() ?: 0)
                .put("running", inflight.size)
                .put("pending_delivery", pendingJobs().size)
                .put("first_feedback_ms", 0)
                .put("note", "first_feedback_ms 指工具立即返回「正在查询」的耗时（毫秒级）；其余为真正拿到答案的耗时")
                .toString()
        } catch (_: Exception) {
            """{"count":0}"""
        }
    }

    fun listJson(): String {
        val arr = JSONArray()
        synchronized(lock) {
            for (j in history.values.toList().takeLast(10)) {
                arr.put(
                    JSONObject().put("id", j.id).put("kind", j.kind).put("state", j.state)
                        .put("origin", j.origin)
                        .put("query", j.query.take(80))
                        .put("submitted_at", j.submittedAt).put("finished_at", j.finishedAt)
                        .put("answer_ms", if (j.finishedAt > 0) j.finishedAt - j.submittedAt else 0)
                        .put("sources", j.sources)
                        .put("summary_len", j.summary.length)
                        .put("summary", j.summary.take(160))
                        .put("error", j.error),
                )
            }
        }
        return JSONObject().put("jobs", arr).put("stats", JSONObject(statsJson())).toString()
    }
}
