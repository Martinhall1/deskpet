package com.deskpet.eyes.core.memory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Phase 6.5.7 历史记忆一致性检查与可回滚修复。
 *
 * 原则：
 * - 默认只读审计（不修改任何记忆）；
 * - 仅对具有明确证据的错误自动修复（疑问污染画像/重复画像/已过期仍有效/失效事实仍挂画像/失效向量），
 *   不对同名实体、疑似合并等需要语义判断的数据做批量修改；
 * - 应用修复前先使用 SQLite VACUUM INTO 生成完整备份；
 * - 每次修复记录撤销日志，可按 ID 精确回滚。
 */
class MemoryAudit(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private fun db() = DeskPetDb.get(appCtx).writableDatabase
    private val prefs get() = appCtx.getSharedPreferences("deskpet_mem6", Context.MODE_PRIVATE)

    private fun preview(v: String?, n: Int = 12): String = (v ?: "").replace("\n", " ").take(n)
    private fun isQuestionPolluted(v: String): Boolean {
        val t = v.trim()
        if (t.isEmpty()) return false
        if (t.lowercase() in MemoryRules.PLACEHOLDER_PROFILE_VALUES) return true
        if (t.length > 12) return true
        val markers = listOf("什么", "吗", "谁", "哪", "？", "?", "怎么", "未知", "未提供", "未说明")
        return markers.any { t.contains(it) }
    }

    // ---------------- 只读审计 ----------------

    fun audit(): JSONObject {
        val now = System.currentTimeMillis()
        val polluted = JSONArray()
        try {
            db().rawQuery(
                "SELECT id,owner,owner_pending,key,value,updated_at,version FROM user_profiles " +
                    "WHERE deleted_at IS NULL AND key IN ('姓名','称呼','家人') ORDER BY updated_at DESC LIMIT 200",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val value = c.getString(4) ?: ""
                    if (isQuestionPolluted(value)) {
                        polluted.put(JSONObject().put("table", "user_profiles").put("id", c.getString(0))
                            .put("owner", c.getString(1) ?: "").put("pending", c.getInt(2) != 0)
                            .put("key", c.getString(3) ?: "").put("reason", "question_or_invalid_profile")
                            .put("preview", preview(value)))
                    }
                }
            }
        } catch (_: Exception) {
        }

        val dupGroups = JSONArray()
        val dupExtras = JSONArray()
        try {
            // 已确认画像同 owner+key 只能有一条；待归属画像按来源消息隔离，不视为重复
            val rows = ArrayList<JSONObject>()
            db().rawQuery(
                "SELECT id,owner,owner_pending,key,value,updated_at,version,source_memory_id FROM user_profiles " +
                    "WHERE deleted_at IS NULL ORDER BY updated_at DESC",
                null,
            ).use { c ->
                while (c.moveToNext()) rows.add(
                    JSONObject().put("id", c.getString(0)).put("owner", c.getString(1) ?: "")
                        .put("pending", c.getInt(2) != 0).put("key", c.getString(3) ?: "")
                        .put("value", c.getString(4) ?: "").put("updated_at", c.getLong(5))
                        .put("version", c.getInt(6)).put("source_memory_id", c.getString(7) ?: "")
                )
            }
            val pollutedIds = HashSet<String>()
            for (i in 0 until polluted.length()) polluted.optJSONObject(i)?.optString("id")?.let { pollutedIds.add(it) }
            val groups = LinkedHashMap<String, MutableList<JSONObject>>()
            for (r in rows) {
                if (r.optBoolean("pending")) continue
                val gk = r.optString("owner") + "|" + r.optString("key")
                groups.getOrPut(gk) { ArrayList() }.add(r)
            }
            for ((gk, list) in groups) {
                if (list.size <= 1) continue
                dupGroups.put(JSONObject().put("group", gk).put("count", list.size))
                val keeper = list.firstOrNull { it.optString("id") !in pollutedIds } ?: list.first()
                val keeperId = keeper.optString("id")
                for (r in list) {
                    if (r.optString("id") == keeperId) continue
                    dupExtras.put(JSONObject().put("table", "user_profiles").put("id", r.optString("id"))
                        .put("key", r.optString("key")).put("owner", r.optString("owner"))
                        .put("reason", "duplicate_confirmed_profile").put("preview", preview(r.optString("value"))))
                }
            }
        } catch (_: Exception) {
        }

        val expiredMem = JSONArray()
        try {
            db().rawQuery(
                "SELECT id,owner,subject_ref,predicate,content,valid_until FROM memories " +
                    "WHERE status='ACTIVE' AND deleted_at IS NULL AND valid_until>0 AND valid_until<? ORDER BY valid_until ASC LIMIT 200",
                arrayOf(now.toString()),
            ).use { c ->
                while (c.moveToNext()) expiredMem.put(JSONObject().put("table", "memories").put("id", c.getString(0))
                    .put("owner", c.getString(1) ?: "").put("subject_ref", c.getString(2) ?: "")
                    .put("predicate", c.getString(3) ?: "").put("reason", "expired_still_active")
                    .put("valid_until", c.getLong(5)).put("preview", preview(c.getString(4))))
            }
        } catch (_: Exception) {
        }

        val expiredRel = JSONArray()
        try {
            db().rawQuery(
                "SELECT id,owner,from_entity,relation,to_entity,valid_until FROM memory_relations " +
                    "WHERE status='ACTIVE' AND valid_until>0 AND valid_until<? ORDER BY valid_until ASC LIMIT 200",
                arrayOf(now.toString()),
            ).use { c ->
                while (c.moveToNext()) expiredRel.put(JSONObject().put("table", "memory_relations").put("id", c.getString(0))
                    .put("owner", c.getString(1) ?: "").put("relation", c.getString(3) ?: "")
                    .put("reason", "expired_relation_still_active").put("valid_until", c.getLong(5)))
            }
        } catch (_: Exception) {
        }

        val deadProfiles = JSONArray()
        try {
            db().rawQuery(
                "SELECT p.id,p.owner,p.key,p.value,p.source_memory_id,m.status FROM user_profiles p " +
                    "JOIN memories m ON p.source_memory_id=m.id WHERE p.deleted_at IS NULL " +
                    "AND (m.status!='ACTIVE' OR m.deleted_at IS NOT NULL) ORDER BY p.updated_at DESC LIMIT 200",
                null,
            ).use { c ->
                while (c.moveToNext()) deadProfiles.put(JSONObject().put("table", "user_profiles").put("id", c.getString(0))
                    .put("owner", c.getString(1) ?: "").put("key", c.getString(2) ?: "")
                    .put("source_memory_id", c.getString(4) ?: "").put("memory_status", c.getString(5) ?: "")
                    .put("reason", "profile_of_inactive_memory").put("preview", preview(c.getString(3))))
            }
        } catch (_: Exception) {
        }

        val staleVectors = JSONArray()
        try {
            db().rawQuery(
                "SELECT v.memory_id FROM memory_vectors v WHERE NOT EXISTS(" +
                    "SELECT 1 FROM memories m WHERE m.id=v.memory_id AND m.status='ACTIVE' AND m.deleted_at IS NULL) LIMIT 200",
                null,
            ).use { c ->
                while (c.moveToNext()) staleVectors.put(JSONObject().put("table", "memory_vectors")
                    .put("id", c.getString(0)).put("reason", "stale_vector_of_inactive_memory"))
            }
        } catch (_: Exception) {
        }

        val pendingBad = JSONObject()
        try {
            for (t in listOf("memories", "user_profiles", "memory_entities", "memory_relations", "memory_inferences", "memory_events")) {
                var n = 0
                db().rawQuery("SELECT COUNT(*) FROM $t WHERE owner_pending=1 AND owner<>''", null).use { c ->
                    if (c.moveToFirst()) n = c.getInt(0)
                }
                if (n > 0) pendingBad.put(t, n)
            }
        } catch (_: Exception) {
        }

        val sameName = JSONArray()
        try {
            db().rawQuery(
                "SELECT owner,kind,name,COUNT(*) c FROM memory_entities WHERE status='ACTIVE' " +
                    "GROUP BY owner,kind,name HAVING c>1 LIMIT 50",
                null,
            ).use { c ->
                while (c.moveToNext()) sameName.put(JSONObject().put("owner", c.getString(0) ?: "")
                    .put("kind", c.getString(1) ?: "").put("name", preview(c.getString(2), 10)).put("count", c.getInt(3))
                    .put("reason", "same_name_entities_info_only"))
            }
        } catch (_: Exception) {
        }

        val consistency = try { MemoryEntityStore(appCtx).consistencyReport() } catch (_: Exception) { JSONObject() }
        val total = polluted.length() + dupExtras.length() + expiredMem.length() + expiredRel.length() +
            deadProfiles.length() + staleVectors.length()
        return JSONObject().put("ok", true).put("readonly", true)
            .put("polluted_profiles", polluted)
            .put("duplicate_profile_groups", dupGroups)
            .put("duplicate_profiles", dupExtras)
            .put("expired_active_memories", expiredMem)
            .put("expired_active_relations", expiredRel)
            .put("profiles_of_inactive_memory", deadProfiles)
            .put("stale_vectors", staleVectors)
            .put("pending_owner_inconsistent", pendingBad)
            .put("same_name_entities", sameName)
            .put("consistency", consistency)
            .put("repairable_count", total)
    }

    // ---------------- 备份 ----------------

    fun backup(label: String = "repair"): String? {
        return try {
            val dir = File(appCtx.filesDir, "backups").apply { mkdirs() }
            val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
            val f = File(dir, "deskpet_before_${label}_${ts}.db")
            if (f.exists()) f.delete()
            val path = f.absolutePath.replace("'", "''")
            db().execSQL("VACUUM INTO '$path'")
            Log.i(TAG, "AUDIT_BACKUP ok size=${f.length()}")
            f.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "AUDIT_BACKUP_FAIL ${e.javaClass.simpleName}")
            null
        }
    }

    fun lastBackup(): String {
        return try {
            val dir = File(appCtx.filesDir, "backups")
            val files = dir.listFiles { f -> f.name.startsWith("deskpet_before_") }?.sortedByDescending { it.lastModified() }
            files?.firstOrNull()?.absolutePath ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    // ---------------- 模拟修复 / 应用 / 回滚 ----------------

    /**
     * 计算可安全自动修复的计划。
     * [apply]=false 时为只读模拟（不修改任何数据）；[apply]=true 时先备份再事务内应用，并保存撤销日志。
     */
    fun repair(apply: Boolean): JSONObject {
        val a = audit()
        val now = System.currentTimeMillis()
        val profileDel = LinkedHashMap<String, JSONObject>()
        val memorySup = LinkedHashMap<String, JSONObject>()
        val relationEnd = LinkedHashMap<String, JSONObject>()
        val vectorDel = LinkedHashMap<String, JSONObject>()

        fun addAll(key: String, target: MutableMap<String, JSONObject>) {
            val arr = a.optJSONArray(key) ?: return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNotBlank()) target[id] = o
            }
        }
        addAll("polluted_profiles", profileDel)
        addAll("profiles_of_inactive_memory", profileDel)
        // 重复画像：跳过已因污染/失效被删除的行，保留最新一条未污染记录
        val dupArr = a.optJSONArray("duplicate_profiles") ?: JSONArray()
        for (i in 0 until dupArr.length()) {
            val o = dupArr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isNotBlank() && id !in profileDel) profileDel[id] = o
        }
        addAll("expired_active_memories", memorySup)
        addAll("expired_active_relations", relationEnd)
        val vecArr = a.optJSONArray("stale_vectors") ?: JSONArray()
        for (i in 0 until vecArr.length()) {
            val o = vecArr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isNotBlank()) vectorDel[id] = o
        }
        // 过期事实附带的画像也需一并失效（避免画像继续引用非 ACTIVE 事实）
        val memIds = memorySup.keys
        if (memIds.isNotEmpty()) {
            try {
                val ids = memIds.joinToString(",") { "'" + it.replace("'", "''") + "'" }
                db().rawQuery(
                    "SELECT id,key,value,owner FROM user_profiles WHERE deleted_at IS NULL AND source_memory_id IN ($ids) LIMIT 200",
                    null,
                ).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getString(0)
                        if (id !in profileDel) profileDel[id] = JSONObject().put("id", id).put("reason", "profile_of_expired_memory")
                    }
                }
            } catch (_: Exception) {
            }
        }

        val actions = JSONArray()
        for ((id, o) in profileDel) actions.put(JSONObject().put("type", "profile_delete").put("id", id).put("reason", o.optString("reason")))
        for ((id, o) in memorySup) actions.put(JSONObject().put("type", "memory_supersede").put("id", id).put("reason", o.optString("reason")))
        for ((id, o) in relationEnd) actions.put(JSONObject().put("type", "relation_end").put("id", id).put("reason", o.optString("reason")))
        for ((id, o) in vectorDel) actions.put(JSONObject().put("type", "vector_delete").put("id", id).put("reason", o.optString("reason")))

        val out = JSONObject().put("ok", true).put("apply", apply).put("planned", actions.length())
            .put("profiles_delete", profileDel.size).put("memories_supersede", memorySup.size)
            .put("relations_end", relationEnd.size).put("vectors_delete", vectorDel.size)
            .put("actions", actions)
        if (!apply) {
            out.put("dry_run", true).put("note", "只读模拟，未修改任何数据；应用前会先备份")
            return out
        }
        if (actions.length() == 0) {
            out.put("applied", 0).put("dry_run", false)
            return out
        }
        // 必须先备份成功才允许修改
        val backupPath = backup("repair")
        if (backupPath.isNullOrBlank()) {
            return JSONObject().put("ok", false).put("error", "backup_failed").put("applied", 0)
        }
        val undo = JSONArray()
        val d = db()
        d.beginTransaction()
        try {
            for ((id, _) in profileDel) {
                val old = oneRow("SELECT deleted_at,updated_at,version FROM user_profiles WHERE id=?", id)
                    ?: continue
                val n = d.update("user_profiles", ContentValues().apply {
                    put("deleted_at", now); put("updated_at", now); put("version", old.optInt("version", 1) + 1)
                }, "id=? AND deleted_at IS NULL", arrayOf(id))
                if (n > 0) undo.put(JSONObject().put("type", "profile_restore").put("id", id)
                    .put("deleted_at", old.optLong("deleted_at", 0L) as Any)
                    .put("updated_at", old.optLong("updated_at", 0L)).put("version", old.optInt("version", 1)))
            }
            for ((id, _) in memorySup) {
                val old = oneRow("SELECT status,updated_at,version FROM memories WHERE id=?", id) ?: continue
                val n = d.update("memories", ContentValues().apply {
                    put("status", "SUPERSEDED"); put("updated_at", now); put("version", old.optInt("version", 1) + 1)
                }, "id=? AND status='ACTIVE'", arrayOf(id))
                if (n > 0) undo.put(JSONObject().put("type", "memory_restore").put("id", id)
                    .put("status", old.optString("status", "ACTIVE"))
                    .put("updated_at", old.optLong("updated_at", 0L)).put("version", old.optInt("version", 1)))
            }
            for ((id, _) in relationEnd) {
                val old = oneRow("SELECT status,updated_at,version FROM memory_relations WHERE id=?", id) ?: continue
                val n = d.update("memory_relations", ContentValues().apply {
                    put("status", "ENDED"); put("updated_at", now); put("version", old.optInt("version", 1) + 1)
                }, "id=? AND status='ACTIVE'", arrayOf(id))
                if (n > 0) undo.put(JSONObject().put("type", "relation_restore").put("id", id)
                    .put("status", old.optString("status", "ACTIVE"))
                    .put("updated_at", old.optLong("updated_at", 0L)).put("version", old.optInt("version", 1)))
            }
            for ((mid, _) in vectorDel) {
                val n = d.delete("memory_vectors", "memory_id=?", arrayOf(mid))
                if (n > 0) undo.put(JSONObject().put("type", "vector_restore").put("id", mid))
            }
            d.setTransactionSuccessful()
        } catch (e: Exception) {
            Log.w(TAG, "AUDIT_REPAIR_FAIL ${e.javaClass.simpleName}")
            return JSONObject().put("ok", false).put("error", e.javaClass.simpleName).put("backup", backupPath)
        } finally {
            d.endTransaction()
        }
        try {
            prefs.edit().putString("audit_last_undo", undo.toString())
                .putLong("audit_last_repair_at", now).putString("audit_last_backup", backupPath).apply()
            MemorySearch2.invalidateCaches(appCtx)
        } catch (_: Exception) {
        }
        // 失效记忆相关向量同步清理
        try {
            for (mid in memorySup.keys) MemoryIndexer.onMemoryDeleted(appCtx, mid)
        } catch (_: Exception) {
        }
        Log.i(TAG, "AUDIT_REPAIR applied=${undo.length()} backup=${if (backupPath.isNotBlank()) 1 else 0}")
        return out.put("dry_run", false).put("applied", undo.length()).put("backup", backupPath)
            .put("undo_available", undo.length() > 0)
    }

    fun rollbackLast(): JSONObject {
        val raw = prefs.getString("audit_last_undo", null)
        if (raw.isNullOrBlank()) return JSONObject().put("ok", false).put("error", "no_undo")
        val undo = try { JSONArray(raw) } catch (_: Exception) { return JSONObject().put("ok", false).put("error", "bad_undo") }
        if (undo.length() == 0) return JSONObject().put("ok", false).put("error", "no_undo")
        val now = System.currentTimeMillis()
        var restored = 0
        val d = db()
        d.beginTransaction()
        try {
            for (i in undo.length() - 1 downTo 0) {
                val o = undo.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                when (o.optString("type")) {
                    "profile_restore" -> {
                        val v = o.optLong("deleted_at", 0L)
                        val cv = ContentValues().apply {
                            put("updated_at", o.optLong("updated_at", now)); put("version", o.optInt("version", 1))
                            if (v > 0) put("deleted_at", v) else putNull("deleted_at")
                        }
                        restored += d.update("user_profiles", cv, "id=?", arrayOf(id))
                    }
                    "memory_restore" -> {
                        val cv = ContentValues().apply {
                            put("status", o.optString("status", "ACTIVE")); put("updated_at", o.optLong("updated_at", now))
                            put("version", o.optInt("version", 1))
                        }
                        restored += d.update("memories", cv, "id=?", arrayOf(id))
                    }
                    "relation_restore" -> {
                        val cv = ContentValues().apply {
                            put("status", o.optString("status", "ACTIVE")); put("updated_at", o.optLong("updated_at", now))
                            put("version", o.optInt("version", 1))
                        }
                        restored += d.update("memory_relations", cv, "id=?", arrayOf(id))
                    }
                    "vector_restore" -> {
                        // 向量可由索引器重建，回滚时尽力恢复（仅对 ACTIVE 记忆）
                        try { MemoryIndexer.onMemoryChanged(appCtx, id) } catch (_: Exception) {}
                    }
                }
            }
            d.setTransactionSuccessful()
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", e.javaClass.simpleName)
        } finally {
            d.endTransaction()
        }
        prefs.edit().remove("audit_last_undo").apply()
        try { MemorySearch2.invalidateCaches(appCtx) } catch (_: Exception) {}
        Log.i(TAG, "AUDIT_ROLLBACK restored=$restored")
        return JSONObject().put("ok", true).put("restored", restored).put("undo_actions", undo.length())
    }

    private fun oneRow(sql: String, id: String): JSONObject? {
        return try {
            db().rawQuery(sql, arrayOf(id)).use { c ->
                if (!c.moveToFirst()) return null
                val o = JSONObject()
                for (i in 0 until c.columnCount) {
                    val name = c.getColumnName(i)
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_INTEGER -> o.put(name, c.getLong(i))
                        Cursor.FIELD_TYPE_FLOAT -> o.put(name, c.getDouble(i))
                        Cursor.FIELD_TYPE_NULL -> o.put(name, JSONObject.NULL)
                        else -> o.put(name, c.getString(i) ?: "")
                    }
                }
                o
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
