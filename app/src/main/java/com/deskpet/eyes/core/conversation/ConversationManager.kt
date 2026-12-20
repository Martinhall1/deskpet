package com.deskpet.eyes.core.conversation

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.domain.Conversation
import com.deskpet.eyes.core.domain.DEFAULT_ASSISTANT_ID
import com.deskpet.eyes.core.domain.DEFAULT_HOUSEHOLD_ID
import com.deskpet.eyes.core.domain.DEFAULT_USER_ID
import com.deskpet.eyes.core.domain.Ids

/**
 * Conversation（话题）管理：跨多次模型连接（Session）持续存在。
 *
 * - 默认一直复用当前 conversation，直到用户手动「新建对话」。
 * - 模型重连 / APP 重启 / 静音超时都不会切换 conversation，因此上下文可以恢复。
 */
class ConversationManager(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_conversation", Context.MODE_PRIVATE)

    @Synchronized
    fun currentId(): String {
        val existing = prefs.getString("current_id", null)
        if (!existing.isNullOrBlank() && rowExists(existing)) return existing
        return createNew(activate = true).id
    }

    @Synchronized
    fun newConversation(): Conversation {
        Log.i(TAG, "CONVERSATION_NEW previous=${prefs.getString("current_id", null)}")
        return createNew(activate = true)
    }

    private fun createNew(activate: Boolean): Conversation {
        val now = System.currentTimeMillis()
        val conv = Conversation(
            id = Ids.newId(),
            userId = DEFAULT_USER_ID,
            assistantId = DEFAULT_ASSISTANT_ID,
            householdId = DEFAULT_HOUSEHOLD_ID,
            title = "",
            status = "active",
            createdAt = now,
            updatedAt = now,
        )
        try {
            DeskPetDb.get(appCtx).writableDatabase.insert("conversations", null, ContentValues().apply {
                put("id", conv.id)
                put("user_id", conv.userId)
                put("assistant_id", conv.assistantId)
                put("household_id", conv.householdId)
                put("title", conv.title)
                put("status", conv.status)
                put("created_at", now)
                put("updated_at", now)
                put("version", 1)
                put("schema_version", 2)
            })
        } catch (e: Exception) {
            Log.w(TAG, "CONVERSATION_CREATE_FAIL ${e.javaClass.simpleName}")
        }
        if (activate) prefs.edit().putString("current_id", conv.id).apply()
        Log.i(TAG, "CONVERSATION_CREATED id=${conv.id}")
        return conv
    }

    private fun rowExists(id: String): Boolean = try {
        DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT 1 FROM conversations WHERE id=? AND deleted_at IS NULL LIMIT 1", arrayOf(id),
        ).use { it.moveToFirst() }
    } catch (e: Exception) {
        false
    }

    fun touch(conversationId: String) {
        try {
            DeskPetDb.get(appCtx).writableDatabase.execSQL(
                "UPDATE conversations SET updated_at=? WHERE id=?", arrayOf(System.currentTimeMillis(), conversationId),
            )
        } catch (_: Exception) {
        }
    }

    fun listRecent(limit: Int = 30): List<Conversation> {
        val out = ArrayList<Conversation>()
        try {
            DeskPetDb.get(appCtx).readableDatabase.rawQuery(
                "SELECT id,user_id,assistant_id,household_id,title,status,created_at,updated_at,version FROM conversations WHERE deleted_at IS NULL ORDER BY updated_at DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        Conversation(
                            id = c.getString(0), userId = c.getString(1), assistantId = c.getString(2),
                            householdId = c.getString(3), title = c.getString(4) ?: "", status = c.getString(5) ?: "active",
                            createdAt = c.getLong(6), updatedAt = c.getLong(7), version = c.getInt(8),
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    companion object {
        const val TAG = "DeskPetVoice"
    }
}
