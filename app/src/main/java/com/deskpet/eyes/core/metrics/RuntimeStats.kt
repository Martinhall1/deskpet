package com.deskpet.eyes.core.metrics

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Phase 7.0 轻量运行统计（应用内持久化，无需 ADB 也能持续积累）。
 *
 * - 独立 SQLite 库 `deskpet_stats.db`（不影响主业务库，不改主库 schema/版本）；
 * - 只记录「事件名 + 时间戳 + 可选耗时 + 来源 + 少量非敏感元数据」，绝不保存原始录音/记忆正文；
 * - 来源区分：real（真实用户）/ mock（Mock 供应商）/ debug（调试注入、自动脚本）/ auto（自动测试/后台自检）；
 * - 支持最近 1 小时 / 24 小时 / 7 天聚合；原始事件保留 8 天后自动清理；
 * - 无法自动确定的指标一律记「疑似/未知」（例如 suspected_false_trigger），不把模型判断当准确率。
 */
object RuntimeStats {

    private const val TAG = "DeskPetVoice"
    const val DB_NAME = "deskpet_stats.db"
    private const val DB_VERSION = 1
    private const val RETENTION_MS = 8L * 24 * 3600 * 1000
    private const val MAX_EVENTS = 300_000

    const val SRC_REAL = "real"
    const val SRC_MOCK = "mock"
    const val SRC_DEBUG = "debug"
    const val SRC_AUTO = "auto"

    /** 当前会话/流程的默认来源（VoiceSession 在 Mock/调试会话期间临时覆盖）。 */
    @Volatile var activeSource: String = SRC_REAL

    /** 事件写入线程：调用方永远不阻塞在磁盘 IO 上。 */
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-stats").apply { isDaemon = true }
    }
    private val lock = Any()
    @Volatile private var helper: Helper? = null
    @Volatile private var appCtx: Context? = null
    @Volatile private var writeCount = 0

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, DB_NAME, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            try {
                db.enableWriteAheadLogging()
            } catch (_: Exception) {
            }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS events(" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, name TEXT NOT NULL, " +
                    "ms INTEGER NOT NULL DEFAULT -1, source TEXT NOT NULL DEFAULT 'real', meta TEXT DEFAULT '')"
            )
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_ts ON events(ts)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_name_ts ON events(name, ts)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            onCreate(db)
        }
    }

    fun init(ctx: Context) {
        if (helper != null) return
        synchronized(lock) {
            if (helper != null) return
            appCtx = ctx.applicationContext
            try {
                helper = Helper(ctx.applicationContext)
                helper?.writableDatabase
            } catch (e: Exception) {
                Log.w(TAG, "STATS_INIT_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    fun available(): Boolean = helper != null

    fun event(name: String, ms: Long = -1L, meta: JSONObject? = null, source: String = "") {
        val h = helper ?: return
        val src = normalizeSource(source.ifBlank { activeSource })
        val metaStr = try {
            meta?.toString()?.take(600) ?: ""
        } catch (_: Exception) {
            ""
        }
        val ts = System.currentTimeMillis()
        worker.execute {
            try {
                val db = h.writableDatabase
                db.execSQL(
                    "INSERT INTO events(ts,name,ms,source,meta) VALUES(?,?,?,?,?)",
                    arrayOf(ts, name, ms, src, metaStr),
                )
                writeCount++
                if (writeCount % 400 == 0) prune(db)
            } catch (e: Exception) {
                Log.w(TAG, "STATS_WRITE_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    private fun normalizeSource(s: String): String = when (s.lowercase()) {
        SRC_MOCK, "mock-provider" -> SRC_MOCK
        SRC_DEBUG -> SRC_DEBUG
        SRC_AUTO -> SRC_AUTO
        else -> SRC_REAL
    }

    private fun prune(db: SQLiteDatabase) {
        try {
            val cutoff = System.currentTimeMillis() - RETENTION_MS
            db.execSQL("DELETE FROM events WHERE ts < ?", arrayOf(cutoff))
            val count = db.rawQuery("SELECT COUNT(*) FROM events", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            if (count > MAX_EVENTS) {
                db.execSQL("DELETE FROM events WHERE id IN (SELECT id FROM events ORDER BY id ASC LIMIT ?)", arrayOf(count - MAX_EVENTS + 2000))
            }
        } catch (_: Exception) {
        }
    }

    fun windowMs(label: String): Long = when (label.trim().lowercase()) {
        "1h", "hour" -> 3_600_000L
        "24h", "day" -> 24 * 3_600_000L
        "7d", "week" -> 7 * 24 * 3_600_000L
        else -> 24 * 3_600_000L
    }

    /**
     * 聚合一个时间窗口：每个指标包含总次数、按来源分布；若存在耗时样本则给出 n/avg/p50/p95/max。
     * 返回错误 JSON（ok=false）而不是抛异常，供统计页/调试导出直接展示。
     */
    fun summary(label: String, now: Long = System.currentTimeMillis()): JSONObject {
        val h = helper ?: return JSONObject().put("ok", false).put("error", "stats_unavailable")
        val win = windowMs(label)
        val from = now - win
        return try {
            worker.submit<JSONObject> {
                val db = h.writableDatabase
                val sources = JSONObject()
                val counts = HashMap<String, Int>()
                val bySource = HashMap<String, JSONObject>()
                val lat = HashMap<String, ArrayList<Long>>()
                val metas = HashMap<String, ArrayList<String>>()
                var total = 0
                var costSum = 0.0
                var costN = 0
                db.rawQuery(
                    "SELECT name,source,ms,meta FROM events WHERE ts>=? AND ts<=? ORDER BY id ASC",
                    arrayOf(from.toString(), now.toString()),
                ).use { c ->
                    while (c.moveToNext()) {
                        val name = c.getString(0) ?: continue
                        val src = c.getString(1) ?: SRC_REAL
                        val ms = c.getLong(2)
                        val meta = c.getString(3) ?: ""
                        total++
                        sources.put(src, sources.optInt(src, 0) + 1)
                        counts[name] = (counts[name] ?: 0) + 1
                        val bs = bySource.getOrPut(name) { JSONObject() }
                        bs.put(src, bs.optInt(src, 0) + 1)
                        if (ms >= 0) lat.getOrPut(name) { ArrayList() }.add(ms)
                        if (meta.isNotEmpty() && name.startsWith("meta:")) metas.getOrPut(name) { ArrayList() }.add(meta)
                        if (name == "meta:cost" && meta.isNotEmpty()) {
                            try {
                                costSum += JSONObject(meta).optDouble("cny", 0.0)
                                costN++
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                val metrics = JSONObject()
                for ((name, n) in counts) {
                    val o = JSONObject().put("n", n).put("by_source", bySource[name] ?: JSONObject())
                    val samples = lat[name]
                    if (!samples.isNullOrEmpty()) summarize(samples.toLongArray())?.let { o.put("ms", it) }
                    metrics.put(name, o)
                }
                // 元数据类事件（如 resource 采样）：取最近 6 条便于观察趋势
                for ((name, list) in metas) {
                    val arr = org.json.JSONArray()
                    for (m in list.takeLast(6)) {
                        try {
                            arr.put(JSONObject(m))
                        } catch (_: Exception) {
                        }
                    }
                    metrics.put(name.removePrefix("meta:"), JSONObject().put("n", counts[name] ?: 0).put("samples", arr))
                }
                if (costN > 0) metrics.put("cost_cny_sum", JSONObject().put("n", costN).put("cny", costSum))
                JSONObject()
                    .put("ok", true)
                    .put("window", label)
                    .put("from", from)
                    .put("to", now)
                    .put("total", total)
                    .put("sources", sources)
                    .put("metrics", metrics)
                    .put("note", "事件计数为程序自动记录；疑似项(suspected_*)只是程序推断，不代表人工确认准确率；无样本指标标 UNKNOWN")
            }.get(4, TimeUnit.SECONDS) ?: JSONObject().put("ok", false).put("error", "stats_timeout")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.javaClass.simpleName)
        }
    }

    /** 一次导出 1h / 24h / 7d + 资源快照，供应用内统计页和调试导出共用。 */
    fun exportAll(): JSONObject {
        val out = JSONObject()
            .put("ok", true)
            .put("generated_at", System.currentTimeMillis())
            .put("retention_days", 8)
            .put("source_legend", JSONObject()
                .put("real", "真实麦克风/用户操作")
                .put("mock", "Mock 供应商")
                .put("debug", "调试/自动脚本注入")
                .put("auto", "后台自动任务(智能体/整理/主动关怀)"))
            .put("windows", JSONObject()
                .put("1h", summary("1h"))
                .put("24h", summary("24h"))
                .put("7d", summary("7d")))
        return out
    }

    fun reset(label: String = "all", source: String = "") {
        val h = helper ?: return
        val cutoff = when (label.trim().lowercase()) {
            "1h" -> System.currentTimeMillis() - 3_600_000L
            "24h" -> System.currentTimeMillis() - 24 * 3_600_000L
            "7d" -> System.currentTimeMillis() - 7 * 24 * 3_600_000L
            else -> 0L
        }
        worker.execute {
            try {
                val db = h.writableDatabase
                val src = source.trim().lowercase()
                when {
                    cutoff > 0L && src.isNotEmpty() -> db.execSQL("DELETE FROM events WHERE ts>=? AND source=?", arrayOf(cutoff, src))
                    cutoff > 0L -> db.execSQL("DELETE FROM events WHERE ts>=?", arrayOf(cutoff))
                    src.isNotEmpty() -> db.execSQL("DELETE FROM events WHERE source=?", arrayOf(src))
                    else -> db.delete("events", null, null)
                }
            } catch (_: Exception) {
            }
        }
    }

    /** 设备资源快照（PSS / 可用内存 / 运行时长），只记录数值，不含用户内容。 */
    fun sampleResource(): JSONObject {
        val ctx = appCtx
        val o = JSONObject()
        try {
            o.put("pss_kb", Debug.getPss())
        } catch (_: Exception) {
        }
        try {
            val am = ctx?.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            o.put("avail_mb", (mi.availMem / (1024 * 1024)).toInt())
            o.put("total_mb", (mi.totalMem / (1024 * 1024)).toInt())
            o.put("low_mem", mi.lowMemory)
        } catch (_: Exception) {
        }
        try {
            val rt = Runtime.getRuntime()
            o.put("java_heap_mb", ((rt.totalMemory() - rt.freeMemory()) / (1024 * 1024)).toInt())
        } catch (_: Exception) {
        }
        o.put("uptime_s", SystemClock.elapsedRealtime() / 1000)
        return o
    }

    private fun summarize(values: LongArray): JSONObject? {
        if (values.isEmpty()) return null
        val s = values.sortedArray()
        fun q(v: Double) = s[((s.size - 1) * v).toInt().coerceIn(0, s.size - 1)]
        var sum = 0.0
        for (v in s) sum += v
        return JSONObject()
            .put("n", s.size)
            .put("avg", (sum / s.size).toLong())
            .put("p50", q(0.5))
            .put("p95", q(0.95))
            .put("max", s.last())
    }
}
