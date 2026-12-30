package com.deskpet.eyes.voice

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.deskpet.eyes.core.conversation.ConversationManager
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.device.DeviceIdentity
import com.deskpet.eyes.core.domain.Ids

/**
 * 本地聊天记录（SQLite）。只保存文字转录与用量，不保存任何录音。
 *
 * Phase 3 起底层统一走 [DeskPetDb]（v2 无损迁移），本类保留原有对外方法，
 * 并在写入时补充 uuid / conversation_id / device_id 等同步字段。
 */
class ChatStore(ctx: Context) {

    private val appCtx = ctx.applicationContext
    // 每次动态取当前数据库：mem sandbox 切换后必须先 resetForTest 再由 get() 指向沙盒库，
    // 缓存旧 helper 会让沙盒验收把测试消息误写入真实家庭库（Phase 9.8.1 实锤）。
    private val db: SQLiteDatabase get() = DeskPetDb.get(appCtx).writableDatabase

    fun startSession(model: String): Long = try {
        val convId = ConversationManager(appCtx).currentId()
        val deviceId = DeviceIdentity.deviceId(appCtx)
        val now = System.currentTimeMillis()
        val id = db.insert("sessions", null, ContentValues().apply {
            put("started_at", now)
            put("model", model)
            put("uuid", Ids.newId())
            put("conversation_id", convId)
            put("device_id", deviceId)
            put("updated_at", now)
            put("version", 1)
            put("schema_version", 2)
        })
        Log.i(TAG, "DB_SESSION_START id=$id model=$model conv=$convId")
        id
    } catch (e: Exception) {
        Log.e(TAG, "DB_SESSION_FAIL ${e.javaClass.simpleName}")
        -1L
    }

    /** @param speaker P5.0 说话人归属（owner_male/owner_female/空=未知），由声纹识别异步回填。 */
    fun addMessage(sessionId: Long, role: String, text: String, speaker: String = ""): String {
        if (sessionId <= 0 || text.isBlank()) return ""
        return try {
            val convId = ConversationManager(appCtx).currentId()
            val now = System.currentTimeMillis()
            val uuid = Ids.newId()
            val rowId = db.insert("messages", null, ContentValues().apply {
                put("session_id", sessionId)
                put("ts", now)
                put("role", role)
                put("text", text.trim())
                put("uuid", uuid)
                put("conversation_id", convId)
                put("updated_at", now)
                put("version", 1)
                put("schema_version", 2)
                // Phase 9.6：按当前采集数据类标记消息来源（real/mock/debug/audio_inject），
                // 自主智能体/日记/反思据此过滤测试消息，防止测试内容污染人格与主动关怀
                put("data_class", captureClass())
                if (speaker.isNotBlank()) put("speaker", speaker)
            })
            if (rowId == -1L) {
                Log.w(TAG, "DB_MSG_INSERT_REJECTED role=$role")
                ""
            } else {
                Log.i(TAG, "DB_MSG role=$role len=${text.length} spk=${speaker.ifBlank { "?" }}")
                uuid
            }
        } catch (e: Exception) {
            Log.e(TAG, "DB_MSG_FAIL ${e.javaClass.simpleName}")
            ""
        }
    }

    /** Phase 9.6：当前消息的数据类（与 CaptureStore 会话分类一致）。
     * Phase 9.8.1 P0-8：memory_test 模式例外——消息一律按 real 进入真实记忆管线（隔离靠 PC 侧会话级回滚，
     * 采集库仍保留 audio_inject 会话分类作旁证）。否则注入会把 dataClass 刷成 audio_inject，
     * 整理资格（data_class='real'）将其整体排除，导致跨会话验收永远 no_pending。 */
    private fun captureClass(): String {
        val c = com.deskpet.eyes.core.capture.CaptureStore
        // Phase 9.8.1 Review：写入端再次校验——只有独立沙盒数据库启用时才允许 memory_test 按 real 处理；
        // 防止异常退出/异步任务在沙盒关闭后跨库写入真实家庭库。
        if (c.memoryTestMode && DeskPetDb.isSandbox(appCtx)) return c.CLS_REAL
        return if (c.injectMode) c.CLS_AUDIO_INJECT else c.dataClass
    }

    /** Phase 7.10：背景旁聊被语义门控静默时，从正式聊天记录中移除该条测试/旁聊转录（避免污染记忆与上下文）。 */
    fun deleteMessage(uuid: String): Boolean {
        if (uuid.isBlank()) return false
        return try {
            val n = db.delete("messages", "uuid=?", arrayOf(uuid))
            Log.i(TAG, "DB_MSG_DELETED uuid=$uuid n=$n")
            n > 0
        } catch (e: Exception) {
            Log.w(TAG, "DB_MSG_DELETE_FAIL ${e.javaClass.simpleName}")
            false
        }
    }

    /** P5.0 异步声纹识别完成后回填该条消息的说话人；只有实际更新才返回 true。 */
    fun setMessageSpeaker(uuid: String, speaker: String): Boolean {
        if (uuid.isBlank() || speaker.isBlank()) return false
        return try {
            db.update("messages", ContentValues().apply { put("speaker", speaker) },
                "uuid=?", arrayOf(uuid)) > 0
        } catch (e: Exception) {
            Log.w(TAG, "DB_MSG_SPEAKER_FAIL ${e.javaClass.simpleName}")
            false
        }
    }

    /**
     * P4.8 主动交流（问候/提醒/异步结果播报）也写入聊天记录，
     * 以 session_id=0 标记（不属于某一次云端会话），这样会正常进入上下文与记忆整理。
     */
    fun addProactiveMessage(text: String): String {
        if (text.isBlank()) return ""
        return try {
            val convId = ConversationManager(appCtx).currentId()
            val now = System.currentTimeMillis()
            val uuid = Ids.newId()
            db.insert("messages", null, ContentValues().apply {
                put("session_id", 0)
                put("ts", now)
                put("role", "assistant")
                put("text", text.trim())
                put("uuid", uuid)
                put("conversation_id", convId)
                put("updated_at", now)
                put("version", 1)
                put("schema_version", 2)
                put("data_class", "real")
            })
            Log.i(TAG, "DB_MSG_PROACTIVE len=${text.length}")
            uuid
        } catch (e: Exception) {
            Log.e(TAG, "DB_MSG_PROACTIVE_FAIL ${e.javaClass.simpleName}")
            ""
        }
    }

    fun endSession(        sessionId: Long,
        connectMs: Long,
        turns: Int,
        uplinkMs: Long,
        downlinkMs: Long,
        tokens: String,
        usageJson: String?,
        costStatus: String,
        endReason: String,
    ) {
        if (sessionId <= 0) return
        try {
            val now = System.currentTimeMillis()
            db.update("sessions", ContentValues().apply {
                put("ended_at", now)
                put("connect_ms", connectMs)
                put("turns", turns)
                put("uplink_ms", uplinkMs)
                put("downlink_ms", downlinkMs)
                put("tokens", tokens)
                put("usage_json", usageJson)
                put("cost_status", costStatus)
                put("end_reason", endReason)
                put("updated_at", now)
            }, "id=?", arrayOf(sessionId.toString()))
            Log.i(TAG, "DB_SESSION_END id=$sessionId turns=$turns up=${uplinkMs}ms down=${downlinkMs}ms tokens=$tokens cost=$costStatus reason=$endReason")
        } catch (e: Exception) {
            Log.e(TAG, "DB_END_FAIL ${e.javaClass.simpleName}")
        }
    }

    /** 最近一次会话摘要（调试 / 自动化验证用）。 */
    fun lastSessionJson(): String = try {
        db.rawQuery(
            "SELECT id, model, turns, uplink_ms, downlink_ms, tokens, cost_status, end_reason, " +
                "(SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) FROM sessions s ORDER BY id DESC LIMIT 1",
            null,
        ).use { c ->
            if (!c.moveToFirst()) "null" else
                """{"id":${c.getLong(0)},"model":"${c.getString(1)}","turns":${c.getInt(2)},"uplink_ms":${c.getLong(3)},"downlink_ms":${c.getLong(4)},"tokens":${c.getString(5) ?: "null"},"cost_status":"${c.getString(6)}","end_reason":"${c.getString(7)}","messages":${c.getInt(8)}}"""
        }
    } catch (e: Exception) {
        Log.e(TAG, "DB_READ_FAIL ${e.javaClass.simpleName}")
        "null"
    }

    /** 最近若干会话（含消息数）：自动化校验用，避免只看最后一条时被刚建立的空会话干扰。 */
    fun recentSessionsJson(limit: Int = 5): String = try {
        db.rawQuery(
            "SELECT id, model, turns, end_reason, " +
                "(SELECT COUNT(*) FROM messages m WHERE m.session_id = s.id) FROM sessions s ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            val sb = StringBuilder("[")
            while (c.moveToNext()) {
                if (sb.length > 1) sb.append(',')
                sb.append(
                    """{"id":${c.getLong(0)},"model":${org.json.JSONObject.quote(c.getString(1) ?: "")},"turns":${c.getInt(2)},"end_reason":${org.json.JSONObject.quote(c.getString(3) ?: "")},"messages":${c.getInt(4)}}"""
                )
            }
            sb.append(']').toString()
        }
    } catch (e: Exception) {
        Log.e(TAG, "DB_READ_FAIL ${e.javaClass.simpleName}")
        "[]"
    }

    /** 最近若干条消息（验收/调试用），每条 text 截断到 200 字。 */
    fun recentMessagesJson(limit: Int = 8): String = try {
        db.rawQuery(
            "SELECT role, substr(text,1,200) FROM messages WHERE deleted_at IS NULL ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            val sb = StringBuilder("[")
            while (c.moveToNext()) {
                if (sb.length > 1) sb.append(',')
                sb.append("""{"role":${org.json.JSONObject.quote(c.getString(0))},"text":${org.json.JSONObject.quote(c.getString(1) ?: "")}}""")
            }
            sb.append(']').toString()
        }
    } catch (e: Exception) {
        "[]"
    }

    /** 本地用量汇总（只统计真实会话，Mock 会话不计入 token）。 */
    fun usageSummaryJson(): String = try {
        var sessions = 0
        var turns = 0
        var upMs = 0L
        var downMs = 0L
        var tin = 0
        var tout = 0
        var ttotal = 0
        var unknown = 0
        var inAudio = 0
        var inText = 0
        var outAudio = 0
        var outText = 0
        var cost = 0.0
        var todayCost = 0.0
        var todaySessions = 0
        val todayStart = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }.timeInMillis
        db.rawQuery(
            "SELECT model, turns, uplink_ms, downlink_ms, tokens, started_at FROM sessions ORDER BY id DESC", null,
        ).use { c ->
            while (c.moveToNext()) {
                val model = c.getString(0) ?: ""
                if (model.contains("mock") || model.startsWith("text:terminal")) continue // Mock/文本终端会话不计入语音用量与费用
                sessions++
                turns += c.getInt(1)
                upMs += c.getLong(2)
                downMs += c.getLong(3)
                val isToday = c.getLong(5) >= todayStart
                if (isToday) todaySessions++
                val t = c.getString(4)
                if (t.isNullOrBlank()) {
                    unknown++
                } else {
                    try {
                        val o = org.json.JSONObject(t)
                        tin += o.optInt("input")
                        tout += o.optInt("output")
                        ttotal += o.optInt("total")
                        inAudio += o.optInt("in_audio")
                        inText += o.optInt("in_text")
                        outAudio += o.optInt("out_audio")
                        outText += o.optInt("out_text")
                        val sCost = o.optDouble("cost_est_cny", 0.0)
                        cost += sCost
                        if (isToday) todayCost += sCost
                    } catch (e: Exception) {
                        unknown++
                    }
                }
            }
        }
        // 历史总时长（分钟）用于「每分钟平均费用」
        val totalMinutes = (upMs + downMs) / 60000.0
        val perMinute = if (totalMinutes > 0.01) cost / totalMinutes else 0.0
        """{"sessions":$sessions,"turns":$turns,"uplink_ms":$upMs,"downlink_ms":$downMs,
           "tokens":{"input":$tin,"output":$tout,"total":$ttotal,"in_audio":$inAudio,"in_text":$inText,"out_audio":$outAudio,"out_text":$outText},
           "tokens_unknown":$unknown,
           "cost_est_cny":${"%.6f".format(cost)},"today_cost_est_cny":${"%.6f".format(todayCost)},
           "today_sessions":$todaySessions,"cost_per_minute_cny":${"%.6f".format(perMinute)},
           "price_source":"qwen3.8-omni-flash-realtime 华北2 原价 2026-12-17：音频入6/出12，文本入1.5/出4.5 元每百万Token",
           "cost_note":"估算值；免费额度与折扣以百炼控制台账单为准","cost":"UNKNOWN"}"""
    } catch (e: Exception) {
        """{"error":"${e.javaClass.simpleName}"}"""
    }

    companion object {
        const val TAG = "DeskPetVoice"
    }
}
