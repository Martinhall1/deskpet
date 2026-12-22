package com.deskpet.eyes.core.metrics

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * P4.11 跨会话延迟样本登记（本地 SharedPreferences 持久化，不含任何用户内容）。
 *
 * 仅记录毫秒数样本，按 key 分开保存，最多每类 80 条，便于统计 n / avg / p50 / p95 / max。
 * 会话内样本在 VoiceSession.stop() 时批量写入；工具/搜索/记忆模块直接单条写入。
 */
object LatencyRegistry {
    private const val TAG = "DeskPetVoice"
    private const val PREFS = "deskpet_metrics"
    private const val MAX_SAMPLES = 80
    private val lock = Any()

    @Volatile private var appCtx: Context? = null

    fun init(ctx: Context) {
        if (appCtx == null) appCtx = ctx.applicationContext
    }

    fun record(key: String, ms: Long) {
        if (ms < 0) return
        recordAll(key, listOf(ms))
    }

    fun recordAll(key: String, values: List<Long>) {
        val ctx = appCtx ?: return
        if (values.isEmpty()) return
        synchronized(lock) {
            try {
                val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val arr = JSONArray(p.getString(key, "[]"))
                val all = ArrayList<Long>()
                for (i in 0 until arr.length()) all.add(arr.optLong(i, 0))
                for (v in values) if (v >= 0) all.add(v)
                val trimmed = if (all.size > MAX_SAMPLES) all.takeLast(MAX_SAMPLES) else all
                val out = JSONArray()
                for (v in trimmed) out.put(v)
                p.edit().putString(key, out.toString()).apply()
            } catch (e: Exception) {
                Log.w(TAG, "METRIC_RECORD_FAIL key=$key ${e.javaClass.simpleName}")
            }
        }
    }

    fun stats(key: String): JSONObject {
        val ctx = appCtx ?: return JSONObject()
        return try {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val arr = JSONArray(p.getString(key, "[]"))
            val list = ArrayList<Long>()
            for (i in 0 until arr.length()) list.add(arr.optLong(i, 0))
            summarize(list)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    fun summarize(list: List<Long>): JSONObject {
        if (list.isEmpty()) return JSONObject().put("n", 0)
        val s = list.sorted()
        fun q(v: Double) = s[((s.size - 1) * v).toInt().coerceIn(0, s.size - 1)]
        return JSONObject()
            .put("n", s.size)
            .put("avg", s.average().toLong())
            .put("p50", q(0.5))
            .put("p95", q(0.95))
            .put("max", s.last())
            .put("min", s.first())
    }

    fun allKeys(): List<String> = listOf(
        "turn_first_audio", "turn_play_start", "turn_done", "barge_stop",
        "time_query", "weather_cold", "weather_cache",
        "search_ack", "search_answer", "mem_local", "mem_semantic", "mem_consolidate",
    )

    fun json(): String {
        val out = JSONObject()
        for (k in allKeys()) out.put(k, stats(k))
        return out.toString()
    }

    fun reset() {
        val ctx = appCtx ?: return
        synchronized(lock) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        }
    }
}
