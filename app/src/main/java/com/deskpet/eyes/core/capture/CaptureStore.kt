package com.deskpet.eyes.core.capture

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.SystemClock
import android.util.Log
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.voice.AudioFrameMetadata
import com.deskpet.eyes.voice.UplinkFrame
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 7.10 真实交互数据采集（本地持久化，异步写入，不阻塞语音/动画）。
 *
 * - 元数据：独立 SQLite `deskpet_capture.db`（会话/轮次/事件/提示词快照/标记）；
 * - 音频：独立 WAV 文件，保存在应用外部私有目录 `Android/data/com.deskpet.eyes/files/captures/audio/YYYY-MM-DD/`；
 * - 索引：按天追加 JSONL 到 `captures/index/YYYY-MM-DD.jsonl`，PC 导出脚本增量拉取并去重/断点续传；
 * - 数据分类：real / auto_test / mock / audio_inject / debug / eval_real；背景旁聊与测试数据与真实长期记忆隔离；
 * - 不保存 API Key/凭证；默认保留 30 天、上限 20GB，超限优先清理已导出且最旧数据。
 */
object CaptureStore {

    private const val TAG = "DeskPetVoice"
    const val DB_NAME = "deskpet_capture.db"
    private const val DB_VERSION = 1
    private const val PREFS = "deskpet_capture"

    const val CLS_REAL = "real"
    const val CLS_AUTO_TEST = "auto_test"
    const val CLS_MOCK = "mock"
    const val CLS_AUDIO_INJECT = "audio_inject"
    const val CLS_DEBUG = "debug"
    const val CLS_EVAL = "eval_real"

    @Volatile private var appCtx: Context? = null
    @Volatile private var helper: Helper? = null
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-capture").apply { isDaemon = true }
    }
    private val lock = Any()
    private val queued = AtomicInteger(0)
    @Volatile private var writeErrors = 0
    @Volatile private var writeMsTotal = 0L
    @Volatile private var writeFrames = 0
    @Volatile private var lastPruneAt = 0L

    /** 当前会话 key（s<sessionId> 或 wake_<ts>）；空表示不在会话中。 */
    @Volatile var currentSessionKey: String = ""
    @Volatile var currentTurnKey: String = ""
    @Volatile var lastTurnKey: String = ""
    @Volatile var dataClass: String = CLS_REAL
    @Volatile var injectMode: Boolean = false

    /**
     * Phase 9.5：会话级测试标志。audio_test 会话开始时置位、结束时清除，
     * 独立于 dataClass，不可被 injectAudioFile 等普通分类切换覆盖，
     * 保证测试会话全程（含注入音频后）记忆/声纹/画像等真实数据管线保持隔离。
     */
    @Volatile var testSession: Boolean = false

    /**
     * Phase 9.8.1 P0-8：memory_test 模式——数字音频注入的隔离记忆验收。
     * 与 audio_test 相反：真实记忆管线（转录→句级处理→云端整理→检索→上下文注入）全链路真实运行，
     * 由 PC 侧按会话 id 精确回滚。除记忆入口放行外，其余保护（画像/人格/工具）仍按测试数据处理。
     *
     * Review 收尾：仅当独立沙盒数据库处于启用状态时才可生效；读取时再次校验沙盒状态，
     * 防止异常退出/异步任务在沙盒关闭后仍把测试消息按 real 写入真实家庭库。
     */
    @Volatile private var memoryTestModeFlag: Boolean = false
    val memoryTestMode: Boolean
        get() {
            if (!memoryTestModeFlag) return false
            val ctx = appCtx ?: return false
            return try {
                com.deskpet.eyes.core.data.DeskPetDb.isSandbox(ctx)
            } catch (_: Exception) {
                false
            }
        }

    /** 开关 memory_test；启用时强制要求沙盒已开启，否则拒绝并保持关闭。 */
    fun setMemoryTestMode(ctx: Context, enabled: Boolean): Boolean {
        val app = ctx.applicationContext
        appCtx = app
        if (enabled) {
            val sandbox = try {
                com.deskpet.eyes.core.data.DeskPetDb.isSandbox(app)
            } catch (_: Exception) {
                false
            }
            memoryTestModeFlag = sandbox
        } else {
            memoryTestModeFlag = false
        }
        return memoryTestMode
    }

    /** 沙盒退出时强制关闭（供 DebugReceiver 调用）。 */
    fun clearMemoryTestMode() {
        memoryTestModeFlag = false
    }

    /** 真实家庭数据保护判定：测试会话标志 或 非真实数据类一律视为测试数据。 */
    fun isProtectedData(): Boolean = testSession || dataClass != CLS_REAL

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, DB_NAME, null, DB_VERSION) {
        override fun onConfigure(db: SQLiteDatabase) {
            try { db.enableWriteAheadLogging() } catch (_: Exception) {}
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS sessions(id TEXT PRIMARY KEY, started_at INTEGER, ended_at INTEGER, data_class TEXT, meta TEXT, exported INTEGER DEFAULT 0)")
            db.execSQL("CREATE TABLE IF NOT EXISTS turns(id TEXT PRIMARY KEY, session_id TEXT, idx INTEGER, started_at INTEGER, ended_at INTEGER, data_class TEXT, status TEXT, payload TEXT)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_turns_session ON turns(session_id)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_turns_started ON turns(started_at)")
            db.execSQL("CREATE TABLE IF NOT EXISTS snapshots(hash TEXT PRIMARY KEY, kind TEXT, content TEXT, created_at INTEGER, chars INTEGER)")
            db.execSQL("CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER, session_id TEXT, turn_id TEXT, name TEXT, data TEXT)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_events_ts ON events(ts)")
            db.execSQL("CREATE TABLE IF NOT EXISTS marks(id TEXT PRIMARY KEY, ts INTEGER, target_type TEXT, target_id TEXT, label TEXT, note TEXT)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) { onCreate(db) }
    }

    // ---------------- 初始化与开关 ----------------

    fun init(ctx: Context) {
        if (helper != null) return
        synchronized(lock) {
            if (helper != null) return
            val app = ctx.applicationContext
            appCtx = app
            try {
                helper = Helper(app)
                helper?.writableDatabase
                // 启动时做一次过期清理（已导出优先）
                if (System.currentTimeMillis() - lastPruneAt > 6 * 3_600_000L) {
                    lastPruneAt = System.currentTimeMillis()
                    worker.execute { try { pruneInternal(app, false) } catch (_: Exception) {} }
                } else {
                }
            } catch (e: Exception) {
                Log.w(TAG, "CAPTURE_INIT_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = try {
        com.deskpet.eyes.BuildConfig.DEBUG && prefs(ctx).getBoolean("enabled", false)
    } catch (_: Exception) { false }

    fun setEnabled(ctx: Context, on: Boolean) {
        val effective = com.deskpet.eyes.BuildConfig.DEBUG && on
        prefs(ctx).edit().putBoolean("enabled", effective).apply()
        Log.i(TAG, "CAPTURE_ENABLED $effective")
    }

    /** 额外播放PCM诊断：必须同时满足Debug、采集开启和显式full_diagnostics开关。 */
    fun fullDiagnosticsEnabled(ctx: Context): Boolean = try {
        isEnabled(ctx) && prefs(ctx).getBoolean("full_diagnostics", false)
    } catch (_: Exception) { false }

    fun setFullDiagnostics(ctx: Context, on: Boolean) {
        val effective = com.deskpet.eyes.BuildConfig.DEBUG && on
        prefs(ctx).edit().putBoolean("full_diagnostics", effective).apply()
        Log.i(TAG, "CAPTURE_FULL_DIAGNOSTICS $effective")
    }

    // Phase 10.8：仅 Debug 且显式开启的一次性 KWS 实际输入采集；默认关闭，最长 12 秒。
    private const val KWS_ONCE_MAX_BYTES = 16_000 * 2 * 12
    private val kwsOnceLock = Any()
    private var kwsOnceBuffer = ByteArrayOutputStream(KWS_ONCE_MAX_BYTES)
    @Volatile private var kwsOnceActive = false
    @Volatile private var kwsOnceStartedAt = 0L
    @Volatile private var kwsOnceBytes = 0
    @Volatile private var kwsOncePath = ""
    @Volatile private var kwsOnceSaved = false
    @Volatile private var kwsOnceReason = ""
    @Volatile private var kwsOnceError = ""

    fun setKwsInputOnce(ctx: Context, on: Boolean): JSONObject {
        val c = ctx.applicationContext
        if (on && (!com.deskpet.eyes.BuildConfig.DEBUG || !isEnabled(c))) {
            return JSONObject().put("ok", false).put("error", "requires_debug_capture_on")
        }
        synchronized(kwsOnceLock) {
            kwsOnceActive = on
            if (on) {
                kwsOnceBuffer = ByteArrayOutputStream(KWS_ONCE_MAX_BYTES)
                kwsOnceStartedAt = System.currentTimeMillis()
                kwsOnceBytes = 0
                kwsOncePath = ""
                kwsOnceSaved = false
                kwsOnceReason = ""
                kwsOnceError = ""
            }
        }
        Log.i(TAG, "CAPTURE_KWS_INPUT_ONCE $on")
        return kwsInputOnceStatus().put("ok", true)
    }

    fun kwsInputOnceStatus(): JSONObject = JSONObject()
        .put("active", kwsOnceActive).put("started_at", kwsOnceStartedAt)
        .put("bytes", kwsOnceBytes).put("duration_ms", kwsOnceBytes / 32)
        .put("max_duration_ms", KWS_ONCE_MAX_BYTES / 32)
        .put("path", kwsOncePath).put("saved", kwsOnceSaved)
        .put("reason", kwsOnceReason).put("error", kwsOnceError)

    fun kwsInputFrame(ctx: Context, bytes: ByteArray, len: Int) {
        if (!kwsOnceActive || len <= 0 || bytes.isEmpty()) return
        val safeLen = minOf(len, bytes.size)
        var limitReached = false
        synchronized(kwsOnceLock) {
            if (!kwsOnceActive) return
            val count = minOf(safeLen, KWS_ONCE_MAX_BYTES - kwsOnceBuffer.size())
            if (count > 0) kwsOnceBuffer.write(bytes, 0, count)
            kwsOnceBytes = kwsOnceBuffer.size()
            limitReached = kwsOnceBuffer.size() >= KWS_ONCE_MAX_BYTES
        }
        if (limitReached) finishKwsInputOnce(ctx, "limit_12s")
    }

    fun kwsInputFrame(ctx: Context, samples: FloatArray, n: Int) {
        if (!kwsOnceActive) return
        val count = minOf(n, samples.size)
        val bytes = ByteArray(count * 2)
        for (i in 0 until count) {
            val value = (samples[i] * 32768f).toInt().coerceIn(-32768, 32767)
            bytes[i * 2] = (value and 0xFF).toByte()
            bytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        kwsInputFrame(ctx, bytes, bytes.size)
    }

    fun finishKwsInputOnce(ctx: Context, reason: String) {
        val c = ctx.applicationContext
        val snapshot: ByteArray
        val file: File
        synchronized(kwsOnceLock) {
            if (!kwsOnceActive) return
            kwsOnceActive = false
            snapshot = kwsOnceBuffer.toByteArray()
            file = File(audioDir(c, dayKey()), "kws_input_${System.currentTimeMillis()}.wav")
            kwsOncePath = file.absolutePath
            kwsOnceReason = reason
        }
        queued.incrementAndGet()
        worker.execute {
            try {
                writeWholeWav(file, snapshot, 16000)
                kwsOnceSaved = file.isFile && file.length() == snapshot.size + 44L
                Log.i(TAG, "CAPTURE_KWS_INPUT_SAVED reason=$reason ms=${snapshot.size / 32}")
            } catch (e: Exception) {
                kwsOnceError = e.javaClass.simpleName
                writeErrors++
            } finally {
                queued.decrementAndGet()
            }
        }
    }

    fun retentionDays(ctx: Context): Int = prefs(ctx).getInt("retention_days", 30).coerceIn(1, 365)

    fun setRetentionDays(ctx: Context, days: Int) {
        prefs(ctx).edit().putInt("retention_days", days.coerceIn(1, 365)).apply()
    }

    fun maxBytes(ctx: Context): Long = prefs(ctx).getLong("max_gb", 20L).coerceIn(1, 500) * 1024L * 1024 * 1024

    fun setMaxGb(ctx: Context, gb: Int) {
        prefs(ctx).edit().putLong("max_gb", gb.coerceIn(1, 500).toLong()).apply()
    }

    /** 根目录：外部私有目录优先（PC 可直接 adb pull），不可用时回退内部目录。 */
    fun rootDir(ctx: Context): File {
        val app = ctx.applicationContext
        val ext = try { app.getExternalFilesDir(null) } catch (_: Exception) { null }
        val base = if (ext != null) File(ext, "captures") else File(app.filesDir, "captures")
        if (!base.exists()) base.mkdirs()
        return base
    }

    private fun dayKey(ts: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ts))

    private fun audioDir(ctx: Context, day: String): File =
        File(rootDir(ctx), "audio/$day").apply { if (!exists()) mkdirs() }

    private fun indexDir(ctx: Context): File = File(rootDir(ctx), "index").apply { if (!exists()) mkdirs() }

    private fun audioRel(ctx: Context, file: File): String =
        try { file.absolutePath.substring(rootDir(ctx).absolutePath.length + 1) } catch (_: Exception) { file.name }

    // ---------------- 提示词/工具快照 ----------------

    fun hashOf(text: String): String {
        return try {
            val md = MessageDigest.getInstance("SHA-256")
            val d = md.digest(text.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder("sha256:")
            for (i in 0 until 6) sb.append("%02x".format(d[i]))
            sb.toString()
        } catch (_: Exception) {
            "sha256:err"
        }
    }

    /** 保存重复内容快照（提示词/工具 Schema/上下文/人格），返回哈希引用。 */
    fun snapshot(ctx: Context, kind: String, content: String): String {
        val h = hashOf(content)
        val c = appCtx ?: ctx.applicationContext.also { appCtx = it }
        if (helper == null || !isEnabled(c)) return h
        worker.execute {
            try {
                val db = helper?.writableDatabase ?: return@execute
                val exists = db.rawQuery("SELECT 1 FROM snapshots WHERE hash=? LIMIT 1", arrayOf(h)).use { it.moveToFirst() }
                if (exists) return@execute
                db.insertWithOnConflict("snapshots", null, ContentValues().apply {
                    put("hash", h); put("kind", kind); put("content", content); put("created_at", System.currentTimeMillis()); put("chars", content.length)
                }, SQLiteDatabase.CONFLICT_IGNORE)
                appendIndex(ctx, JSONObject().put("type", "snapshot").put("hash", h).put("kind", kind).put("chars", content.length))
            } catch (e: Exception) {
                writeErrors++
                Log.w(TAG, "CAPTURE_SNAPSHOT_FAIL ${e.javaClass.simpleName}")
            }
        }
        return h
    }

    // ---------------- 会话/轮次 ----------------

    fun startSession(ctx: Context, sessionId: Long, meta: JSONObject): String {
        val c = appCtx ?: ctx.applicationContext
        val key = if (sessionId > 0) "s$sessionId" else "w${System.currentTimeMillis()}"
        currentSessionKey = key
        if (!isEnabled(c) || helper == null) return key
        val now = System.currentTimeMillis()
        val cls = if (injectMode) CLS_AUDIO_INJECT else dataClass
        worker.execute {
            try {
                val db = helper?.writableDatabase ?: return@execute
                db.insertWithOnConflict("sessions", null, ContentValues().apply {
                    put("id", key); put("started_at", now); put("data_class", cls)
                    put("meta", meta.toString().take(8000))
                }, SQLiteDatabase.CONFLICT_REPLACE)
                val day = dayKey(now)
                appendIndexLine(ctx, day, JSONObject().put("type", "session").put("id", key).put("started_at", now)
                    .put("data_class", cls).put("meta", meta).toString())
            } catch (e: Exception) {
                writeErrors++
                Log.w(TAG, "CAPTURE_SESSION_FAIL ${e.javaClass.simpleName}")
            }
        }
        return key
    }

    /** 音频注入/调试会话开始后动态更新数据分类（供 PC 端区分测试样本）。 */
    fun updateSessionClass(key: String, cls: String) {
        val db = helper?.writableDatabase ?: return
        try {
            db.update("sessions", ContentValues().apply { put("data_class", cls) }, "id=?", arrayOf(key))
        } catch (_: Exception) {
        }
    }

    /** 会话结束前更新快照/元数据（如提示词哈希）到 sessions.meta。 */
    fun updateSessionMeta(key: String, meta: JSONObject) = updateSessionClass(key, meta.optString("data_class", dataClass))

    fun endSession(ctx: Context, key: String, meta: JSONObject = JSONObject()) {
        val c = appCtx ?: ctx.applicationContext
        if (key.isBlank()) return
        if (currentSessionKey == key) {
            currentSessionKey = ""
            currentTurnKey = ""
        }
        // 关闭音频文件（排队在写入之后执行，保证顺序）
        worker.execute {
            try {
                closeWriters(key)
            } catch (_: Exception) {
            }
        }
        if (!isEnabled(c) || helper == null) return
        val now = System.currentTimeMillis()
        worker.execute {
            try {
                val db = helper?.writableDatabase ?: return@execute
                db.update("sessions", ContentValues().apply { put("ended_at", now) }, "id=?", arrayOf(key))
            } catch (_: Exception) {
            }
            try {
                val started = helper?.writableDatabase?.rawQuery("SELECT started_at FROM sessions WHERE id=?", arrayOf(key))?.use { cur ->
                    if (cur.moveToFirst()) cur.getLong(0) else now
                } ?: now
                val metaOut = JSONObject(meta.toString())
                metaOut.put(
                    "audio",
                    JSONObject().put("raw", audioPathFor(ctx, key, "raw", started))
                        .put("proc", audioPathFor(ctx, key, "proc", started))
                        .put("assistant", audioPathFor(ctx, key, "assistant", started))
                        .put("played", audioPathFor(ctx, key, "played", started))
                        .put("uplink", audioPathFor(ctx, key, "uplink", started)),
                )
                appendIndexLine(ctx, dayKey(now), JSONObject().put("type", "session_end").put("id", key)
                    .put("ended_at", now).put("meta", metaOut).toString())
            } catch (_: Exception) {
            }
        }
    }

    fun beginTurn(turnIndex: Int, startedAt: Long = System.currentTimeMillis()): String {
        val key = "${currentSessionKey}_t$turnIndex"
        currentTurnKey = key
        lastTurnKey = key
        return key
    }

    /** 写入/更新一轮完整数据（payload JSON），并追加当日导出索引。 */
    fun saveTurn(ctx: Context, turnKey: String, turnIndex: Int, startedAt: Long, status: String, payload: JSONObject) {
        val c = appCtx ?: ctx.applicationContext
        if (turnKey.isBlank()) return
        if (!isEnabled(c) || helper == null) return
        val now = System.currentTimeMillis()
        val cls = if (injectMode) CLS_AUDIO_INJECT else dataClass
        val sessionKey = payload.optString("session").ifBlank {
            currentSessionKey.ifBlank { turnKey.substringBefore("_t") }
        }
        worker.execute {
            try {
                val db = helper?.writableDatabase ?: return@execute
                val inserted = pendingSpeakerBackfill.commit(turnKey) { speaker ->
                    if (speaker != null) {
                        payload.put("speaker", speaker)
                        payload.put("identity_result", speaker.optString("speaker", "unknown"))
                    }
                    db.insertWithOnConflict("turns", null, ContentValues().apply {
                        put("id", turnKey); put("session_id", sessionKey); put("idx", turnIndex)
                        put("started_at", startedAt); put("ended_at", now); put("data_class", cls)
                        put("status", status); put("payload", payload.toString())
                    }, SQLiteDatabase.CONFLICT_REPLACE) != -1L
                }
                if (!inserted) throw IllegalStateException("turn_insert_failed")
                val line = JSONObject().put("type", "turn").put("id", turnKey).put("session_id", sessionKey)
                    .put("idx", turnIndex).put("started_at", startedAt).put("ended_at", now)
                    .put("data_class", cls).put("status", status).put("payload", payload)
                appendIndexLine(ctx, dayKey(startedAt), line.toString())
            } catch (e: Exception) {
                writeErrors++
                Log.w(TAG, "CAPTURE_TURN_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    /** 声纹迟到时只回写原 session_id + turn，不改 status/正文/时序，不借用当前轮身份。 */
    fun backfillTurnSpeaker(ctx: Context, sessionKey: String, turnKey: String, speaker: JSONObject) {
        val c = appCtx ?: ctx.applicationContext
        if (turnKey.isBlank() || !isEnabled(c) || helper == null) return
        val now = System.currentTimeMillis()
        val copy = JSONObject(speaker.toString())
        worker.execute {
            try {
                pendingSpeakerBackfill.put(turnKey, now, copy)
                val db = helper?.writableDatabase ?: return@execute
                var turnDataClass = ""
                db.rawQuery(
                    "SELECT payload,data_class FROM turns WHERE id=? AND session_id=?",
                    arrayOf(turnKey, sessionKey),
                ).use { cur ->
                    if (cur.moveToFirst()) {
                        val payload = JSONObject(cur.getString(0) ?: "{}")
                        turnDataClass = cur.getString(1) ?: ""
                        val updated = pendingSpeakerBackfill.commit(turnKey) { pending ->
                            val result = pending ?: copy
                            payload.put("speaker", result)
                            payload.put("identity_result", result.optString("speaker", "unknown"))
                            db.update(
                                "turns", ContentValues().apply { put("payload", payload.toString()) },
                                "id=? AND session_id=?", arrayOf(turnKey, sessionKey),
                            ) > 0
                        }
                        if (!updated) throw IllegalStateException("turn_speaker_update_failed")
                    }
                }
                val event = JSONObject().put("session", sessionKey).put("turn", turnKey).put("speaker", copy)
                db.insert("events", null, ContentValues().apply {
                    put("ts", now); put("session_id", sessionKey); put("turn_id", turnKey)
                    put("name", "speaker_result"); put("data", event.toString())
                })
                appendIndexLine(c, dayKey(now), JSONObject().put("type", "turn_speaker")
                    .put("ts", now).put("session_id", sessionKey).put("turn_id", turnKey)
                    .put("data_class", turnDataClass.ifBlank { if (injectMode) CLS_AUDIO_INJECT else dataClass })
                    .put("speaker", copy).toString())
            } catch (e: Exception) {
                writeErrors++
                Log.w(TAG, "CAPTURE_SPEAKER_BACKFILL_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    /**
     * Phase 9.8.1 P0-6：旁聊丢弃时同步清除该轮的采集内容——
     * 抹除 turn payload 正文、删除该轮关联的 segment 事件及其音频文件，
     * 不能只删 messages 正文却保留被判定为环境旁聊的音频与文本。
     * （会话级 raw/proc WAV 与有效轮次混存，不做整文件删除，避免误删真实交流证据。）
     */
    fun purgeAmbientTurn(ctx: Context, sessionKey: String, turnKey: String) {
        val c = appCtx ?: ctx.applicationContext
        if (!isEnabled(c) || helper == null || turnKey.isBlank()) return
        worker.execute {
            try {
                val db = helper?.writableDatabase ?: return@execute
                // 1. 收集该轮 segment 事件的音频路径并删文件
                val paths = ArrayList<String>()
                db.rawQuery(
                    "SELECT data FROM events WHERE session_id=? AND turn_id=? AND name='segment'",
                    arrayOf(sessionKey, turnKey),
                ).use { cur ->
                    while (cur.moveToNext()) {
                        val d = cur.getString(0) ?: continue
                        Regex("\"(raw|proc)_path\":\"([^\"]+)\"").findAll(d).forEach { paths.add(it.groupValues[2]) }
                    }
                }
                for (p in paths) {
                    if (p.isNotBlank()) try { File(rootDir(c), p).delete() } catch (_: Exception) {}
                }
                // 2. 删除该轮 segment 事件
                db.delete("events", "session_id=? AND turn_id=? AND name='segment'", arrayOf(sessionKey, turnKey))
                // 3. 抹除该轮 payload 正文（保留轮次骨架用于统计）
                val cv = ContentValues().apply { put("payload", "{\"ambient_discarded\":true}") }
                db.update("turns", cv, "id=?", arrayOf(turnKey))
            } catch (e: Exception) {
                Log.w(TAG, "CAPTURE_PURGE_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    fun addEvent(ctx: Context, name: String, data: JSONObject, sessionKey: String = currentSessionKey, turnKey: String = currentTurnKey) {
        val c = appCtx ?: ctx.applicationContext
        if (!isEnabled(c) || helper == null) return
        val ts = System.currentTimeMillis()
        val mono = SystemClock.elapsedRealtime()
        data.put("wall_ms", ts).put("recorded_mono_ms", mono)
        if (!data.has("event_mono_ms")) data.put("event_mono_ms", mono)
        val cls = if (injectMode) CLS_AUDIO_INJECT else dataClass
        worker.execute {
            try {
                val db = helper?.writableDatabase ?: return@execute
                db.insert("events", null, ContentValues().apply {
                    put("ts", ts); put("session_id", sessionKey); put("turn_id", turnKey); put("name", name); put("data", data.toString())
                })
                appendIndexLine(ctx, dayKey(ts), JSONObject().put("type", "event").put("ts", ts).put("session_id", sessionKey)
                    .put("turn_id", turnKey).put("data_class", cls).put("name", name).put("data", data).toString())
            } catch (e: Exception) {
                writeErrors++
            }
        }
    }

    // ---------------- 音频写入 ----------------

    private class WavWriter(val file: File, val sampleRate: Int) {
        private val raf = RandomAccessFile(file, "rw")
        private var dataBytes = 0L
        private var lastHeaderUpdate = 0L
        private var closed = false
        init {
            raf.setLength(0)
            writeHeader(0)
        }
        private fun writeHeader(dataLen: Long) {
            val hdr = ByteArray(44)
            fun putStr(off: Int, s: String) { for (i in s.indices) hdr[off + i] = s[i].code.toByte() }
            fun putIntLE(off: Int, v: Int) {
                hdr[off] = (v and 0xFF).toByte(); hdr[off + 1] = ((v shr 8) and 0xFF).toByte()
                hdr[off + 2] = ((v shr 16) and 0xFF).toByte(); hdr[off + 3] = ((v shr 24) and 0xFF).toByte()
            }
            putStr(0, "RIFF"); putIntLE(4, (36 + dataLen).toInt()); putStr(8, "WAVE")
            putStr(12, "fmt "); putIntLE(16, 16); hdr[20] = 1; hdr[21] = 0
            hdr[22] = 1; hdr[23] = 0 // mono
            putIntLE(24, sampleRate); putIntLE(28, sampleRate * 2)
            hdr[32] = 2; hdr[33] = 0; hdr[34] = 16; hdr[35] = 0
            putStr(36, "data"); putIntLE(40, dataLen.toInt())
            raf.seek(0)
            raf.write(hdr)
            raf.seek(44 + dataLen)
        }
        fun append(bytes: ByteArray, len: Int) {
            if (closed || len <= 0) return
            raf.seek(44 + dataBytes)
            raf.write(bytes, 0, len)
            dataBytes += len
            if (dataBytes - lastHeaderUpdate > 65536) {
                lastHeaderUpdate = dataBytes
                val pos = 44 + dataBytes
                writeHeader(dataBytes)
                raf.seek(pos)
            }
        }
        fun close() {
            if (closed) return
            try {
                writeHeader(dataBytes)
            } catch (_: Exception) {
            }
            try { raf.close() } catch (_: Exception) {}
            closed = true
            Log.i(TAG, "CAPTURE_AUDIO_CLOSED file=${file.name} ms=${dataBytes / 32}")
        }
    }

    private val writers = HashMap<String, WavWriter>() // key: sessionKey|kind
    private val timelineFiles = HashMap<String, File>()
    /** 声纹先于 turn 落盘时暂存；只有 insert/update 确认成功才消费。 */
    private val pendingSpeakerBackfill = PendingSpeakerBackfill<JSONObject>()

    private fun writer(ctx: Context, sessionKey: String, kind: String, sampleRate: Int): WavWriter? {
        val key = "$sessionKey|$kind"
        writers[key]?.let { return it }
        return try {
            val dir = audioDir(ctx, dayKey())
            val safe = sessionKey.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
            val f = File(dir, "${safe}_$kind.wav")
            WavWriter(f, sampleRate).also {
                writers[key] = it
                persistAudioPaths(ctx, sessionKey)
            }
        } catch (e: Exception) {
            writeErrors++
            null
        }
    }

    private fun persistAudioPaths(ctx: Context, sessionKey: String) {
        try {
            val safe = sessionKey.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
            val paths = JSONObject()
            var indexDir: File? = null
            for ((composite, wav) in writers) {
                if (!composite.startsWith("$sessionKey|")) continue
                val kind = composite.substringAfterLast('|')
                paths.put(kind, wav.file.relativeTo(rootDir(ctx)).path.replace(File.separatorChar, '/'))
                indexDir = wav.file.parentFile
            }
            timelineFiles[sessionKey]?.let {
                paths.put("timeline", it.relativeTo(rootDir(ctx)).path.replace(File.separatorChar, '/'))
                indexDir = it.parentFile
            }
            indexDir?.let { File(it, "${safe}_paths.json").writeText(paths.toString()) }
        } catch (_: Exception) {
        }
    }

    private fun audioPathFor(ctx: Context, sessionKey: String, kind: String, startedAt: Long): String {
        val safe = sessionKey.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        writers["$sessionKey|$kind"]?.file?.let {
            return it.relativeTo(rootDir(ctx)).path.replace(File.separatorChar, '/')
        }
        val indexes = File(rootDir(ctx), "audio").listFiles()?.mapNotNull { day ->
            File(day, "${safe}_paths.json").takeIf { it.isFile }
        }.orEmpty().sortedByDescending { it.lastModified() }
        for (index in indexes) {
            try {
                val path = JSONObject(index.readText()).optString(kind)
                if (path.isNotBlank()) return path
            } catch (_: Exception) {
            }
        }
        return "audio/${dayKey(startedAt)}/${safe}_$kind.wav"
    }

    private fun closeWriters(sessionKey: String) {
        val keys = writers.keys.filter { it.startsWith("$sessionKey|") }
        for (k in keys) {
            writers.remove(k)?.close()
        }
    }

    fun audioRaw(ctx: Context, sessionKey: String, bytes: ByteArray, len: Int) {
        if (!isEnabled(ctx) || sessionKey.isBlank()) return
        val copy = bytes.copyOf(len)
        queued.incrementAndGet()
        worker.execute {
            val t0 = System.currentTimeMillis()
            try {
                writer(ctx, sessionKey, "raw", 16000)?.append(copy, copy.size)
            } catch (e: Exception) {
                writeErrors++
            } finally {
                queued.decrementAndGet()
                writeMsTotal += System.currentTimeMillis() - t0
                writeFrames++
            }
        }
    }

    fun audioProcessed(ctx: Context, sessionKey: String, bytes: ByteArray, len: Int) {
        if (!isEnabled(ctx) || sessionKey.isBlank()) return
        val copy = bytes.copyOf(len)
        queued.incrementAndGet()
        worker.execute {
            val t0 = System.currentTimeMillis()
            try {
                writer(ctx, sessionKey, "proc", 16000)?.append(copy, copy.size)
            } catch (e: Exception) {
                writeErrors++
            } finally {
                queued.decrementAndGet()
                writeMsTotal += System.currentTimeMillis() - t0
                writeFrames++
            }
        }
    }

    /** 仅显式完整诊断开启时记录逐帧元数据；JSON 在调用线程快照，worker 只负责 IO。 */
    fun audioFrame(ctx: Context, sessionKey: String, meta: AudioFrameMetadata) {
        if (!fullDiagnosticsEnabled(ctx) || sessionKey.isBlank()) return
        val data = JSONObject()
            .put("stage", "processed").put("session_id", meta.sessionId).put("turn_id", meta.turnId)
            .put("capture_generation", meta.captureGeneration).put("frame_sequence", meta.frameSequence)
            .put("event_mono_ms", meta.capturedAtMonoMs).put("pcm_start_sample", meta.pcmStartSample)
            .put("sample_count", meta.sampleCount).put("source", meta.source).put("gain", meta.gain.toDouble())
            .put("raw_peak", meta.rawPeak).put("processed_peak", meta.processedPeak).put("playing", meta.playing)
            .put("buffered", meta.buffered).put("gated", meta.gated).put("queued", meta.queued)
            .put("websocket_accepted", meta.webSocketAccepted).put("drop_reason", meta.dropReason)
            .put("process_ns", meta.processNanos)
        appendAudioFrame(ctx, sessionKey, data)
    }

    /** pre/handoff/inject 入队事件；实时麦克帧由 processed 事件记录 queued 字段。 */
    fun audioUplinkQueued(ctx: Context, sessionKey: String, frame: UplinkFrame) {
        if (!fullDiagnosticsEnabled(ctx) || sessionKey.isBlank()) return
        val data = JSONObject().put("stage", "uplink_queued").put("session_id", frame.sessionId)
            .put("turn_id", frame.turnId).put("capture_generation", frame.captureGeneration)
            .put("frame_sequence", frame.frameSequence).put("event_mono_ms", SystemClock.elapsedRealtime())
            .put("captured_mono_ms", frame.capturedAtMonoMs).put("pcm_start_sample", frame.pcmStartSample)
            .put("sample_count", frame.sampleCount).put("source", frame.source).put("gain", frame.gain.toDouble())
            .put("raw_peak", frame.rawPeak).put("processed_peak", frame.processedPeak).put("playing", frame.playing)
            .put("buffered", frame.wasBuffered).put("queued", true).put("websocket_accepted", false)
        appendAudioFrame(ctx, sessionKey, data)
    }

    /** 仅记录 WebSocket 本地队列实际接受的 PCM；与处理后的 proc.wav 明确分离。 */
    fun audioUplink(ctx: Context, sessionKey: String, bytes: ByteArray, len: Int, frame: UplinkFrame) {
        if (!isEnabled(ctx) || sessionKey.isBlank()) return
        val copy = bytes.copyOf(len)
        val timeline = if (fullDiagnosticsEnabled(ctx)) JSONObject()
            .put("stage", "websocket_accepted").put("session_id", frame.sessionId).put("turn_id", frame.turnId)
            .put("capture_generation", frame.captureGeneration).put("frame_sequence", frame.frameSequence)
            .put("event_mono_ms", SystemClock.elapsedRealtime()).put("captured_mono_ms", frame.capturedAtMonoMs)
            .put("pcm_start_sample", frame.pcmStartSample).put("sample_count", frame.sampleCount)
            .put("source", frame.source).put("gain", frame.gain.toDouble()).put("raw_peak", frame.rawPeak)
            .put("processed_peak", frame.processedPeak).put("playing", frame.playing)
            .put("buffered", frame.wasBuffered).put("websocket_accepted", true)
            .put("measurement", "local_websocket_queue_not_cloud_ack") else null
        queued.incrementAndGet()
        worker.execute {
            val t0 = System.currentTimeMillis()
            try {
                writer(ctx, sessionKey, "uplink", 16000)?.append(copy, copy.size)
                if (timeline != null) appendAudioFrameSync(ctx, sessionKey, timeline)
            } catch (e: Exception) {
                writeErrors++
            } finally {
                queued.decrementAndGet()
                writeMsTotal += System.currentTimeMillis() - t0
                writeFrames++
            }
        }
    }

    private fun appendAudioFrame(ctx: Context, sessionKey: String, data: JSONObject) {
        queued.incrementAndGet()
        worker.execute {
            try {
                appendAudioFrameSync(ctx, sessionKey, data)
            } catch (_: Exception) {
                writeErrors++
            } finally {
                queued.decrementAndGet()
            }
        }
    }

    private fun appendAudioFrameSync(ctx: Context, sessionKey: String, data: JSONObject) {
        val safe = sessionKey.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        val file = timelineFiles[sessionKey] ?: File(audioDir(ctx, dayKey()), "${safe}_frames.jsonl").also {
            timelineFiles[sessionKey] = it
        }
        file.appendText(data.toString() + "\n")
    }

    private fun timelinePathFor(ctx: Context, sessionKey: String, startedAt: Long): String {
        timelineFiles[sessionKey]?.let { return it.relativeTo(rootDir(ctx)).path.replace(File.separatorChar, '/') }
        val safe = sessionKey.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        return "audio/${dayKey(startedAt)}/${safe}_frames.jsonl"
    }

    fun audioAssistant(ctx: Context, sessionKey: String, bytes: ByteArray) {
        if (!isEnabled(ctx) || sessionKey.isBlank()) return
        val copy = bytes.copyOf(bytes.size)
        queued.incrementAndGet()
        worker.execute {
            val t0 = System.currentTimeMillis()
            try {
                writer(ctx, sessionKey, "assistant", 24000)?.append(copy, copy.size)
            } catch (e: Exception) {
                writeErrors++
            } finally {
                queued.decrementAndGet()
                writeMsTotal += System.currentTimeMillis() - t0
                writeFrames++
            }
        }
    }

    /** 实际写入AudioTrack的PCM，仅显式完整诊断开启时保存；不是云端接收的assistant.wav副本。 */
    fun audioPlayed(ctx: Context, sessionKey: String, bytes: ByteArray, len: Int) {
        if (!fullDiagnosticsEnabled(ctx) || sessionKey.isBlank() || len <= 0) return
        val copy = bytes.copyOf(len)
        queued.incrementAndGet()
        worker.execute {
            val t0 = System.currentTimeMillis()
            try {
                writer(ctx, sessionKey, "played", 24000)?.append(copy, copy.size)
            } catch (e: Exception) {
                writeErrors++
            } finally {
                queued.decrementAndGet()
                writeMsTotal += System.currentTimeMillis() - t0
                writeFrames++
            }
        }
    }

    /** 保存一段独立语音片段（唤醒前/弱人声/旁聊/噪声），返回相对路径。 */
    fun saveSegment(ctx: Context, sessionKey: String?, name: String, raw: ByteArray?, proc: ByteArray?, meta: JSONObject) {
        val c = appCtx ?: ctx.applicationContext
        if (!isEnabled(c) || helper == null) return
        val ts = System.currentTimeMillis()
        val cls = if (injectMode) CLS_AUDIO_INJECT else dataClass
        val rCopy = raw?.copyOf()
        val pCopy = proc?.copyOf()
        worker.execute {
            try {
                val day = dayKey(ts)
                val dir = audioDir(c, day)
                var rawPath = ""
                var procPath = ""
                val safeName = name.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
                if (rCopy != null && rCopy.size > 44) {
                    val f = File(dir, "${safeName}_raw.wav")
                    writeWholeWav(f, rCopy, 16000)
                    rawPath = audioRel(c, f)
                }
                if (pCopy != null && pCopy.size > 44) {
                    val f = File(dir, "${safeName}_proc.wav")
                    writeWholeWav(f, pCopy, 16000)
                    procPath = audioRel(c, f)
                }
                meta.put("raw_path", rawPath).put("proc_path", procPath)
                meta.put("raw_ms", (rCopy?.size ?: 0) / 32).put("proc_ms", (pCopy?.size ?: 0) / 32)
                val db = helper?.writableDatabase
                db?.insert("events", null, ContentValues().apply {
                    put("ts", ts); put("session_id", sessionKey ?: ""); put("turn_id", ""); put("name", "segment"); put("data", meta.toString())
                })
                appendIndexLine(c, day, JSONObject().put("type", "segment").put("ts", ts).put("session_id", sessionKey ?: "")
                    .put("data_class", cls).put("data", meta).toString())
            } catch (e: Exception) {
                writeErrors++
                Log.w(TAG, "CAPTURE_SEGMENT_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    private fun writeWholeWav(file: File, pcm: ByteArray, sampleRate: Int) {
        val raf = RandomAccessFile(file, "rw")
        try {
            raf.setLength(0)
            val hdr = ByteArray(44)
            fun putStr(off: Int, s: String) { for (i in s.indices) hdr[off + i] = s[i].code.toByte() }
            fun putIntLE(off: Int, v: Int) {
                hdr[off] = (v and 0xFF).toByte(); hdr[off + 1] = ((v shr 8) and 0xFF).toByte()
                hdr[off + 2] = ((v shr 16) and 0xFF).toByte(); hdr[off + 3] = ((v shr 24) and 0xFF).toByte()
            }
            putStr(0, "RIFF"); putIntLE(4, 36 + pcm.size); putStr(8, "WAVE")
            putStr(12, "fmt "); putIntLE(16, 16); hdr[20] = 1; hdr[22] = 1
            putIntLE(24, sampleRate); putIntLE(28, sampleRate * 2)
            hdr[34] = 16
            putStr(36, "data"); putIntLE(40, pcm.size)
            raf.write(hdr)
            raf.write(pcm)
        } finally {
            try { raf.close() } catch (_: Exception) {}
        }
    }

    // ---------------- 标记 / 索引 / 导出 ----------------

    fun mark(targetType: String, targetId: String, label: String, note: String = ""): String {
        val ctx = appCtx ?: return ""
        val id = Ids.newId()
        val ts = System.currentTimeMillis()
        val db = helper?.writableDatabase ?: return ""
        try {
            db.insert("marks", null, ContentValues().apply {
                put("id", id); put("ts", ts); put("target_type", targetType); put("target_id", targetId)
                put("label", label); put("note", note.take(200))
            })
            worker.execute {
                try {
                    appendIndexLine(ctx, dayKey(ts), JSONObject().put("type", "mark").put("id", id).put("ts", ts)
                        .put("target_type", targetType).put("target_id", targetId).put("label", label).put("note", note.take(200)).toString())
                } catch (_: Exception) {}
            }
            Log.i(TAG, "CAPTURE_MARK type=$targetType label=$label")
            return id
        } catch (e: Exception) {
            Log.w(TAG, "CAPTURE_MARK_FAIL ${e.javaClass.simpleName}")
            return ""
        }
    }

    /** 快速标记最近一次回答：供自然语言反馈“刚才回答得不好”关联到对应回答。 */
    fun markLastTurn(label: String, note: String = ""): JSONObject {
        val key = lastTurnKey
        if (key.isBlank()) return JSONObject().put("ok", false).put("error", "no_turn")
        val id = mark("turn", key, label, note)
        return JSONObject().put("ok", id.isNotBlank()).put("turn", key).put("label", label).put("mark_id", id)
    }

    private fun appendIndex(ctx: Context, line: JSONObject) {
        appendIndexLine(ctx, dayKey(), line.toString())
    }

    private fun appendIndexLine(ctx: Context, day: String, line: String) {
        try {
            val f = File(indexDir(ctx), "$day.jsonl")
            f.appendText(line + "\n", Charsets.UTF_8)
        } catch (e: Exception) {
            writeErrors++
        }
    }

    /** 强制刷新写入队列（测试/导出前）。 */
    fun flush(): Boolean {
        return try {
            worker.submit { }.get(3, TimeUnit.SECONDS)
            queued.get() == 0
        } catch (_: Exception) {
            false
        }
    }

    fun markExported(ids: List<String>) {
        val db = helper?.writableDatabase ?: return
        try {
            for (id in ids) db.update("sessions", ContentValues().apply { put("exported", 1) }, "id=?", arrayOf(id))
        } catch (_: Exception) {
        }
    }

    /** 一键导出最近一次交流：完整轮次、事件时间轴与各阶段PCM清单元数据写入私有JSON，避免Binder大包。 */
    fun exportLatestDiagnostic(ctx: Context): JSONObject {
        if (!flush()) return JSONObject().put("ok", false).put("error", "flush_timeout")
        val db = helper?.readableDatabase ?: return JSONObject().put("ok", false).put("error", "unavailable")
        return try {
            val session = db.rawQuery(
                "SELECT id,started_at,ended_at,data_class,meta FROM sessions WHERE ended_at>0 ORDER BY started_at DESC LIMIT 1", null,
            ).use { c ->
                if (!c.moveToFirst()) return JSONObject().put("ok", false).put("error", "no_session")
                JSONObject().put("id", c.getString(0)).put("started_at", c.getLong(1)).put("ended_at", c.getLong(2))
                    .put("data_class", c.getString(3) ?: "").put("meta", c.getString(4) ?: "")
            }
            val key = session.getString("id")
            val turns = JSONArray()
            db.rawQuery(
                "SELECT id,idx,started_at,ended_at,data_class,status,payload FROM turns WHERE session_id=? ORDER BY idx",
                arrayOf(key),
            ).use { c ->
                while (c.moveToNext()) {
                    val payload = try { JSONObject(c.getString(6) ?: "{}") } catch (_: Exception) { JSONObject() }
                    turns.put(JSONObject().put("id", c.getString(0)).put("idx", c.getInt(1))
                        .put("started_at", c.getLong(2)).put("ended_at", c.getLong(3))
                        .put("data_class", c.getString(4) ?: "").put("status", c.getString(5) ?: "").put("payload", payload))
                }
            }
            val audio = JSONObject()
            for (kind in listOf("raw", "proc", "assistant", "played", "uplink")) {
                val relative = audioPathFor(ctx, key, kind, session.getLong("started_at"))
                val file = File(rootDir(ctx), relative)
                audio.put(kind, JSONObject().put("relative_path", relative).put("exists", file.exists())
                    .put("bytes", if (file.exists()) file.length() else 0L)
                    .put("sample_rate", if (kind == "assistant" || kind == "played") 24000 else 16000))
            }
            val timelineRelative = timelinePathFor(ctx, key, session.getLong("started_at"))
            val timelineFile = File(rootDir(ctx), timelineRelative)
            val timeline = JSONObject().put("relative_path", timelineRelative).put("exists", timelineFile.isFile)
                .put("bytes", if (timelineFile.isFile) timelineFile.length() else 0L)
            val payload = JSONObject().put("ok", true).put("schema", "deskpet.diagnostic.v2")
                .put("session", session).put("turns", turns).put("events_desc", exportEvents(key, 5000))
                .put("audio", audio).put("timeline", timeline).put("exported_at", System.currentTimeMillis())
            val dir = File(rootDir(ctx), "diagnostics").apply { mkdirs() }
            // 诊断正文只保留最新一份，且随所属会话一起进入保留期/容量回收。
            dir.listFiles()?.filter { it.name.startsWith("latest_") && it.name.endsWith(".json") }?.forEach { it.delete() }
            val file = File(dir, "latest.json")
            file.writeText(payload.toString())
            File(dir, "latest_session").writeText(key)
            JSONObject().put("ok", true).put("path", file.absolutePath).put("session_id", key)
                .put("root", rootDir(ctx).absolutePath)
                .put("turn_count", turns.length()).put("event_count", payload.getJSONArray("events_desc").length())
                .put("audio", audio).put("timeline", timeline)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.javaClass.simpleName)
        }
    }

    /** 调试导出：最近数据汇总（不含大数据量时可用 limit 限制 turns）。 */
    fun exportJson(limitTurns: Int = 30): JSONObject {
        val out = JSONObject()
        val db = helper?.readableDatabase
        db ?: return JSONObject().put("ok", false).put("error", "unavailable")
        return try {
            val sessions = JSONArray()
            db.rawQuery("SELECT id,started_at,ended_at,data_class,meta,exported FROM sessions ORDER BY started_at DESC LIMIT 20", null).use { c ->
                while (c.moveToNext()) sessions.put(JSONObject().put("id", c.getString(0)).put("started_at", c.getLong(1))
                    .put("ended_at", c.getLong(2)).put("data_class", c.getString(3) ?: "")
                    .put("meta", c.getString(4) ?: "").put("exported", c.getInt(5)))
            }
            val turns = JSONArray()
            db.rawQuery("SELECT id,session_id,idx,started_at,ended_at,data_class,status,payload FROM turns ORDER BY started_at DESC LIMIT ?", arrayOf(limitTurns.toString())).use { c ->
                while (c.moveToNext()) {
                    val p = try { JSONObject(c.getString(7) ?: "{}") } catch (_: Exception) { JSONObject() }
                    turns.put(JSONObject().put("id", c.getString(0)).put("session_id", c.getString(1)).put("idx", c.getInt(2))
                        .put("started_at", c.getLong(3)).put("ended_at", c.getLong(4)).put("data_class", c.getString(5) ?: "")
                        .put("status", c.getString(6) ?: "").put("payload", p))
                }
            }
            val marks = JSONArray()
            db.rawQuery("SELECT id,ts,target_type,target_id,label,note FROM marks ORDER BY ts DESC LIMIT 50", null).use { c ->
                while (c.moveToNext()) marks.put(JSONObject().put("id", c.getString(0)).put("ts", c.getLong(1))
                    .put("target_type", c.getString(2)).put("target_id", c.getString(3)).put("label", c.getString(4)).put("note", c.getString(5) ?: ""))
            }
            val snapshotCount = db.rawQuery("SELECT COUNT(*) FROM snapshots", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            out.put("ok", true).put("sessions", sessions).put("turns", turns).put("marks", marks).put("snapshot_count", snapshotCount)
                .put("root", rootDir(appCtx!!).absolutePath)
        } catch (e: Exception) {
            out.put("ok", false).put("error", e.javaClass.simpleName)
        }
    }

    fun snapshotContent(hash: String): String {
        return try {
            val db = helper?.readableDatabase ?: return ""
            db.rawQuery("SELECT content FROM snapshots WHERE hash=?", arrayOf(hash)).use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" }
        } catch (_: Exception) {
            ""
        }
    }

    /** Phase 9.5 调试导出事件流（可按会话过滤，默认最近 limit 条，按时间倒序）。 */
    fun exportEvents(sessionKey: String = "", limit: Int = 100): JSONArray {
        val db = helper?.readableDatabase ?: return JSONArray()
        return try {
            val out = JSONArray()
            val where: String
            val args: Array<String>
            if (sessionKey.isBlank()) {
                where = ""
                args = emptyArray()
            } else {
                where = "WHERE session_id=?"
                args = arrayOf(sessionKey)
            }
            db.rawQuery(
                "SELECT ts,session_id,turn_id,name,data FROM events $where ORDER BY id DESC LIMIT ?",
                args + limit.toString(),
            ).use { c ->
                while (c.moveToNext()) {
                    out.put(
                        JSONObject().put("ts", c.getLong(0)).put("session_id", c.getString(1) ?: "")
                            .put("turn_id", c.getString(2) ?: "").put("name", c.getString(3) ?: "")
                            .put("data", c.getString(4) ?: ""),
                    )
                }
            }
            out
        } catch (e: Exception) {
            JSONArray()
        }
    }

    // ---------------- 状态与清理 ----------------

    fun statusJson(ctx: Context): JSONObject {
        val c = appCtx ?: ctx.applicationContext
        val out = JSONObject()
            .put("ok", true)
            .put("enabled", isEnabled(c))
            .put("full_diagnostics", fullDiagnosticsEnabled(c))
            .put("debug_only", true)
            .put("retention_days", retentionDays(c))
            .put("max_gb", maxBytes(c) / (1024L * 1024 * 1024))
            .put("data_class", dataClass)
            .put("session", currentSessionKey)
            .put("queued", queued.get())
            .put("write_errors", writeErrors)
            .put("avg_write_ms", if (writeFrames > 0) (writeMsTotal.toDouble() / writeFrames) else 0.0)
            .put("root", rootDir(c).absolutePath)
            .put("kws_input_once", kwsInputOnceStatus())
        try {
            val db = helper?.readableDatabase
            if (db != null) {
                out.put("sessions", db.rawQuery("SELECT COUNT(*) FROM sessions", null).use { if (it.moveToFirst()) it.getInt(0) else 0 })
                out.put("turns", db.rawQuery("SELECT COUNT(*) FROM turns", null).use { if (it.moveToFirst()) it.getInt(0) else 0 })
                out.put("events", db.rawQuery("SELECT COUNT(*) FROM events", null).use { if (it.moveToFirst()) it.getInt(0) else 0 })
                out.put("marks", db.rawQuery("SELECT COUNT(*) FROM marks", null).use { if (it.moveToFirst()) it.getInt(0) else 0 })
                out.put("snapshots", db.rawQuery("SELECT COUNT(*) FROM snapshots", null).use { if (it.moveToFirst()) it.getInt(0) else 0 })
                out.put("exported_sessions", db.rawQuery("SELECT COUNT(*) FROM sessions WHERE exported=1", null).use { if (it.moveToFirst()) it.getInt(0) else 0 })
            }
            val used = dirSize(rootDir(c))
            out.put("used_mb", used / (1024 * 1024))
            val max = maxBytes(c)
            out.put("near_limit", used > max * 85 / 100)
            out.put("over_limit", used > max)
            out.put("last_prune_at", lastPruneAt)
        } catch (_: Exception) {
        }
        return out
    }

    private fun dirSize(f: File): Long {
        if (!f.exists()) return 0
        if (f.isFile) return f.length()
        var s = 0L
        f.listFiles()?.forEach { s += dirSize(it) }
        return s
    }

    /** 清理：先删过期（已导出优先），再按容量删除最旧的已导出会话，最后删除最旧未导出会话。 */
    fun prune(ctx: Context, force: Boolean = false): JSONObject {
        val r = try { pruneInternal(ctx.applicationContext, force) } catch (e: Exception) { JSONObject().put("ok", false).put("error", e.javaClass.simpleName) }
        return r
    }

    private fun pruneInternal(ctx: Context, force: Boolean): JSONObject {
        val db = helper?.writableDatabase
        val out = JSONObject().put("ok", true).put("deleted_sessions", 0).put("freed_files", 0)
        if (db == null) return out
        val now = System.currentTimeMillis()
        val cutoff = now - retentionDays(ctx) * 86_400_000L
        val limit = maxBytes(ctx)
        // 收集会话列表
        data class S(val id: String, val started: Long, val exported: Boolean, val cls: String)
        val list = ArrayList<S>()
        db.rawQuery("SELECT id,started_at,exported,data_class FROM sessions ORDER BY started_at ASC", null).use { c ->
            while (c.moveToNext()) list.add(S(c.getString(0), c.getLong(1), c.getInt(2) != 0, c.getString(3) ?: ""))
        }
        val deleteIds = LinkedHashSet<String>()
        // 1) 超过保留期：已导出优先，其余过期也删除
        for (s in list) if (s.started < cutoff) deleteIds.add(s.id)
        // 2) 超容量：先已导出最旧，再未导出最旧（只在大幅超限时）
        var total = dirSize(rootDir(ctx))
        if (total > limit || force) {
            for (s in list.filter { it.exported && it.id !in deleteIds }) {
                if (total <= limit * 95 / 100) break
                total -= estimateSessionBytes(ctx, s.id)
                deleteIds.add(s.id)
            }
            for (s in list.filter { !it.exported && it.id !in deleteIds }) {
                if (total <= limit * 95 / 100) break
                total -= estimateSessionBytes(ctx, s.id)
                deleteIds.add(s.id)
            }
        }
        var deleted = 0
        for (id in deleteIds) {
            try {
                val files = findSessionFiles(ctx, id)
                for (f in files) { try { if (f.delete()) out.put("freed_files", out.optInt("freed_files") + 1) } catch (_: Exception) {} }
                db.delete("turns", "session_id=?", arrayOf(id))
                db.delete("events", "session_id=?", arrayOf(id))
                db.delete("sessions", "id=?", arrayOf(id))
                deleted++
            } catch (_: Exception) {}
        }
        out.put("deleted_sessions", deleted)
        lastPruneAt = now
        Log.i(TAG, "CAPTURE_PRUNE deleted=$deleted used_mb=${dirSize(rootDir(ctx)) / (1024 * 1024)}")
        return out
    }

    private fun estimateSessionBytes(ctx: Context, id: String): Long {
        var s = 0L
        try {
            findSessionFiles(ctx, id).forEach { s += it.length() }
        } catch (_: Exception) {}
        return s
    }

    private fun findSessionFiles(ctx: Context, id: String): List<File> {
        val safe = id.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
        val out = ArrayList<File>()
        File(rootDir(ctx), "audio").listFiles()?.forEach { day ->
            day.listFiles()?.forEach { f ->
                if (f.name.startsWith("${safe}_")) out.add(f)
            }
        }
        val diagnostics = File(rootDir(ctx), "diagnostics")
        diagnostics.listFiles()?.forEach { file ->
            if (file.name.startsWith("latest_${safe}_") && file.name.endsWith(".json")) out.add(file)
        }
        try {
            if (File(diagnostics, "latest_session").takeIf { it.isFile }?.readText() == id) {
                out.add(File(diagnostics, "latest.json"))
                out.add(File(diagnostics, "latest_session"))
            }
        } catch (_: Exception) {
        }
        return out
    }
}
