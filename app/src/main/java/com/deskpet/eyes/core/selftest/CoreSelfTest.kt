package com.deskpet.eyes.core.selftest

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.core.domain.Memory
import com.deskpet.eyes.core.domain.MemoryStatus
import com.deskpet.eyes.core.domain.MemoryType
import com.deskpet.eyes.core.domain.PetEvent
import com.deskpet.eyes.core.event.EventBus
import com.deskpet.eyes.core.sync.FakeRemoteRepository
import com.deskpet.eyes.core.sync.SyncRecord
import org.json.JSONArray
import org.json.JSONObject

/**
 * P3.0 架构自检：在设备上直接验证数据库迁移、Repository、墓碑删除、事件去重与同步契约。
 * 使用独立测试用户，结束后清理测试数据，不触碰真实用户数据。
 */
object CoreSelfTest {

    private const val TAG = "DeskPetVoice"

    fun run(ctx: Context): String {
        val appCtx = ctx.applicationContext
        val repos = SqliteRepositories.get(appCtx)
        val db = DeskPetDb.get(appCtx).readableDatabase
        val checks = JSONObject()
        val testUser = "selftest-" + Ids.newId().take(8)
        val createdMemories = ArrayList<String>()

        // 1) schema 版本与必需表
        val version = try {
            db.rawQuery("PRAGMA user_version", null).use { c -> if (c.moveToFirst()) c.getInt(0) else -1 }
        } catch (_: Exception) {
            -1
        }
        checks.put("db_version_2", version == DeskPetDb.DB_VERSION)
        val required = listOf(
            "sessions", "messages", "devices", "users", "households", "household_members",
            "assistant_profiles", "conversations", "memories", "memory_sources", "user_profiles",
            "conversation_summaries", "events", "tasks", "reminders", "tool_definitions",
            "usage_records", "sync_outbox", "schema_migrations",
        )
        val existing = HashSet<String>()
        try {
            db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                while (c.moveToNext()) existing.add(c.getString(0))
            }
        } catch (_: Exception) {
        }
        val missing = required.filter { it !in existing }
        checks.put("tables_present", missing.isEmpty())
        if (missing.isNotEmpty()) checks.put("missing_tables", JSONArray(missing))

        // 2) 旧数据仍在（只读统计）
        var legacySessions = 0
        var legacyMessages = 0
        try {
            db.rawQuery("SELECT COUNT(*) FROM sessions", null).use { c -> if (c.moveToFirst()) legacySessions = c.getInt(0) }
            db.rawQuery("SELECT COUNT(*) FROM messages", null).use { c -> if (c.moveToFirst()) legacyMessages = c.getInt(0) }
        } catch (_: Exception) {
        }
        checks.put("legacy_sessions", legacySessions)
        checks.put("legacy_messages", legacyMessages)

        // 3) 记忆生命周期
        val m1 = Memory(
            userId = testUser, content = "我喜欢喝拿铁", keywords = "喜欢,拿铁,咖啡",
            type = MemoryType.PREFERENCE, importance = 0.6f, sourceDeviceId = "selftest-device",
        )
        val inserted = repos.memories.insert(m1)
        createdMemories.add(m1.id)
        repos.memories.addSource(m1.id, "selftest", "selftest-ref", "我喜欢喝拿铁")
        checks.put("memory_insert", inserted)
        checks.put("memory_search_hit", repos.memories.search("拿铁", testUser, 5).any { it.id == m1.id })
        val found = repos.memories.findByContent("我喜欢喝拿铁", testUser)
        checks.put("memory_dedupe_lookup", found?.id == m1.id)
        checks.put("memory_sources", repos.memories.sources(m1.id).isNotEmpty())

        val updated = m1.copy(importance = 0.9f, updatedAt = System.currentTimeMillis(), version = m1.version + 1)
        checks.put("memory_update", repos.memories.update(updated) && repos.memories.get(m1.id)?.importance == 0.9f)

        checks.put("memory_soft_delete", repos.memories.softDelete(m1.id))
        checks.put("memory_deleted_hidden", repos.memories.search("拿铁", testUser, 5).none { it.id == m1.id })
        val tomb = repos.memories.findByContent("我喜欢喝拿铁", testUser)
        checks.put("memory_tombstone_kept", tomb != null && tomb.status == MemoryStatus.DELETED)

        // 4) 用户画像
        val fact = repos.profiles.put("称呼", "阿明", 1f, m1.id, testUser)
        checks.put("profile_put", repos.profiles.get("称呼", testUser)?.value == "阿明")
        repos.profiles.remove("称呼", testUser)
        checks.put("profile_remove", repos.profiles.get("称呼", testUser) == null)

        // 5) 事件去重
        val evId = "selftest-" + Ids.newId()
        val ev = PetEvent(eventId = evId, eventType = "selftest.event", payload = "{\"ok\":true}")
        val first = EventBus.emit(ev)
        val second = EventBus.emit(ev.copy())
        checks.put("event_dedupe", first && !second)

        // 6) 同步契约（FakeRemoteRepository）
        val remote = FakeRemoteRepository()
        val rec1 = SyncRecord("memory", m1.id, 1, false, 1000L, "{\"content\":\"a\"}")
        val p1 = remote.push(listOf(rec1))
        val p2 = remote.push(listOf(rec1))
        val p3 = remote.push(listOf(rec1.copy(version = 2, payload = "{\"content\":\"b\"}")))
        val p4 = remote.push(listOf(rec1.copy(version = 1, payload = "{\"content\":\"stale\"}")))
        val del = rec1.copy(version = 3, deleted = true, payload = "{}")
        val p5 = remote.push(listOf(del))
        val resurrect = remote.push(listOf(rec1.copy(version = 2, payload = "{\"content\":\"b\"}")))
        val pulled = remote.pull(0)
        checks.put("sync_idempotent", p1.accepted == 1 && p2.accepted == 0 && p2.rejected == 1)
        checks.put("sync_version_advance", p3.accepted == 1)
        checks.put("sync_stale_conflict", p4.conflicts == 1 || p4.rejected == 1)
        checks.put("sync_tombstone_blocks_resurrect", p5.accepted == 1 && resurrect.accepted == 0 && remote.get("memory", m1.id)?.deleted == true)
        checks.put("sync_pull_cursor", pulled.records.size == 1 && pulled.records[0].deleted && pulled.cursor == 3L)

        // 7) 清理测试数据（不留下垃圾行）
        try {
            val w = DeskPetDb.get(appCtx).writableDatabase
            for (id in createdMemories) {
                w.delete("memory_sources", "memory_id=?", arrayOf(id))
            }
            w.delete("memories", "user_id=?", arrayOf(testUser))
            w.delete("user_profiles", "user_id=?", arrayOf(testUser))
            w.delete("events", "id=?", arrayOf(evId))
        } catch (_: Exception) {
        }

        var ok = true
        val keys = checks.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = checks.get(k)
            if (v is Boolean && !v) ok = false
        }
        val out = JSONObject().put("ok", ok).put("checks", checks).toString()
        Log.i(TAG, "DB_SELFTEST $out")
        return out
    }
}
