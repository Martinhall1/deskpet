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
    private val helper = DeskPetDb.get(appCtx)
    private val db: SQLiteDatabase get() = helper.writableDatabase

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

    fun addMessage(sessionId: Long, role: String, text: String) {
        if (sessionId <= 0 || text.isBlank()) return
        try {
            val convId = ConversationManager(appCtx).currentId()
            val now = System.currentTimeMillis()
            db.insert("messages", null, ContentValues().apply {
                put("session_id", sessionId)
                put("ts", now)
                put("role", role)
                put("text", text.trim())
                put("uuid", Ids.newId())
                put("conversation_id", convId)
                put("updated_at", now)
                put("version", 1)
                put("schema_version", 2)
            })
            Log.i(TAG, "DB_MSG role=$role len=${text.length}")
        } catch (e: Exception) {
            Log.e(TAG, "DB_MSG_FAIL ${e.javaClass.simpleName}")
        }
    }

    fun endSession(
        sessionId: Long,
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
        db.rawQuery(
            "SELECT model, turns, uplink_ms, downlink_ms, tokens FROM sessions ORDER BY id DESC", null,
        ).use { c ->
            while (c.moveToNext()) {
                val model = c.getString(0) ?: ""
                if (model.contains("mock")) continue // Mock 会话不计入用量与费用
                sessions++
                turns += c.getInt(1)
                upMs += c.getLong(2)
                downMs += c.getLong(3)
                val t = c.getString(4)
                if (t.isNullOrBlank()) {
                    unknown++
                } else {
                    try {
                        val o = org.json.JSONObject(t)
                        tin += o.optInt("input")
                        tout += o.optInt("output")
                        ttotal += o.optInt("total")
                    } catch (e: Exception) {
                        unknown++
                    }
                }
            }
        }
        """{"sessions":$sessions,"turns":$turns,"uplink_ms":$upMs,"downlink_ms":$downMs,
           "tokens":{"input":$tin,"output":$tout,"total":$ttotal},"tokens_unknown":$unknown,
           "cost":"UNKNOWN"}"""
    } catch (e: Exception) {
        """{"error":"${e.javaClass.simpleName}"}"""
    }

    companion object {
        const val TAG = "DeskPetVoice"
    }
}
