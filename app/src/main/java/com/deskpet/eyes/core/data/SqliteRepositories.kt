package com.deskpet.eyes.core.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.deskpet.eyes.core.conversation.ConversationManager
import com.deskpet.eyes.core.domain.Conversation
import com.deskpet.eyes.core.domain.ConversationSummary
import com.deskpet.eyes.core.domain.DEFAULT_USER_ID
import com.deskpet.eyes.core.domain.DeviceInfo
import com.deskpet.eyes.core.domain.DeviceRole
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.core.domain.Memory
import com.deskpet.eyes.core.domain.MemoryScope
import com.deskpet.eyes.core.domain.MemoryStatus
import com.deskpet.eyes.core.domain.MemoryType
import com.deskpet.eyes.core.domain.Message
import com.deskpet.eyes.core.domain.PetEvent
import com.deskpet.eyes.core.domain.ProfileFact
import com.deskpet.eyes.core.domain.Reminder
import com.deskpet.eyes.core.domain.TaskItem
import com.deskpet.eyes.core.domain.ToolDefinition
import com.deskpet.eyes.core.domain.UsageRecord
import org.json.JSONObject

/** SQLite 版 Repository 集合：所有本地数据访问的统一入口。 */
class SqliteRepositories(private val ctx: Context) {
    private val appCtx = ctx.applicationContext
    private val db: SQLiteDatabase get() = DeskPetDb.get(appCtx).writableDatabase

    val memories: MemoryRepository = SqliteMemoryRepository(appCtx)
    val profiles: ProfileRepository = SqliteProfileRepository(appCtx)
    val conversations: ConversationRepository = SqliteConversationRepository(appCtx)
    val messages: MessageRepository = SqliteMessageRepository(appCtx)
    val devices: DeviceRepository = SqliteDeviceRepository(appCtx)
    val events: EventRepository = SqliteEventRepository(appCtx)
    val usage: UsageRepository = SqliteUsageRepository(appCtx)
    val tasks: TaskRepository = SqliteTaskRepository(appCtx)
    val reminders: ReminderRepository = SqliteReminderRepository(appCtx)
    val tools: ToolRepository = SqliteToolRepository(appCtx)

    companion object {
        @Volatile private var instance: SqliteRepositories? = null
        fun get(ctx: Context): SqliteRepositories =
            instance ?: synchronized(this) {
                instance ?: SqliteRepositories(ctx).also { instance = it }
            }

        /** 仅供隔离场景自动化测试：丢弃当前实例，使下一次 get(ctx) 绑定测试上下文。 */
        internal fun resetForTest() {
            synchronized(this) { instance = null }
        }
    }

    internal fun db(): SQLiteDatabase = db

    /** 同一事务内写业务数据 + sync_outbox，保证本地变更与同步记录一致。已在外层事务中时复用外层事务。 */
    internal fun inTx(block: (SQLiteDatabase) -> Unit) {
        val d = db
        if (d.inTransaction()) {
            block(d)
            return
        }
        d.beginTransaction()
        try {
            block(d)
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
    }

    internal fun outbox(d: SQLiteDatabase, entityType: String, entityId: String, op: String, version: Int, payload: String = "{}") {
        d.insert("sync_outbox", null, ContentValues().apply {
            put("entity_type", entityType)
            put("entity_id", entityId)
            put("op", op)
            put("payload", payload)
            put("version", version)
            put("created_at", System.currentTimeMillis())
        })
    }
}

private const val TAG = "DeskPetVoice"

private fun Cursor.str(i: Int): String = getString(i) ?: ""
private fun Cursor.nstr(i: Int): String? = if (isNull(i)) null else getString(i)

class SqliteMemoryRepository(private val ctx: Context) : MemoryRepository {
    private val repos: SqliteRepositories get() = SqliteRepositories.get(ctx)
    private val db: SQLiteDatabase get() = repos.db()

    private fun map(c: Cursor): Memory = Memory(
        id = c.str(0), userId = c.str(1), assistantId = c.str(2), sourceDeviceId = c.str(3),
        type = MemoryType.from(c.str(4)), content = c.str(5), keywords = c.str(6),
        importance = c.getFloat(7), confidence = c.getFloat(8), confirmed = c.getInt(9) != 0,
        createdAt = c.getLong(10), updatedAt = c.getLong(11), lastUsedAt = c.getLong(12),
        expiresAt = if (c.isNull(13)) null else c.getLong(13),
        status = runCatching { MemoryStatus.valueOf(c.str(14)) }.getOrDefault(MemoryStatus.ACTIVE),
        visibility = runCatching { MemoryScope.valueOf(c.str(15)) }.getOrDefault(MemoryScope.LOCAL_ONLY),
        version = c.getInt(16), deletedAt = if (c.isNull(17)) null else c.getLong(17),
        schemaVersion = c.getInt(18),
        subjectRef = c.str(19).ifBlank { "SELF" },
        predicate = c.str(20),
        objectRef = c.str(21),
        evidenceType = c.str(22).ifBlank { "USER_STATED" },
        validFrom = c.getLong(23),
        validUntil = c.getLong(24),
        supersedesId = c.str(25),
        supersededBy = c.str(26),
        ownerPending = c.getInt(27) != 0,
    )

    private val cols = "id,user_id,assistant_id,source_device_id,type,content,keywords,importance,confidence,confirmed," +
        "created_at,updated_at,last_used_at,expires_at,status,visibility,version,deleted_at,schema_version," +
        "subject_ref,predicate,object_ref,evidence_type,valid_from,valid_until,supersedes_id,superseded_by," +
        "CASE WHEN COALESCE(owner,'')='' AND COALESCE(owner_pending,0)=1 THEN 1 ELSE 0 END"

    private fun values(m: Memory, includeOwner: Boolean = true) = ContentValues().apply {
        put("id", m.id); put("user_id", m.userId); put("assistant_id", m.assistantId)
        put("source_device_id", m.sourceDeviceId); put("type", m.type.name); put("content", m.content)
        put("keywords", m.keywords); put("importance", m.importance); put("confidence", m.confidence)
        put("confirmed", if (m.confirmed) 1 else 0); put("created_at", m.createdAt)
        put("updated_at", m.updatedAt); put("last_used_at", m.lastUsedAt)
        if (m.expiresAt == null) putNull("expires_at") else put("expires_at", m.expiresAt)
        put("status", m.status.name); put("visibility", m.visibility.name)
        put("version", m.version); if (m.deletedAt == null) putNull("deleted_at") else put("deleted_at", m.deletedAt)
        put("schema_version", m.schemaVersion)
        put("subject_ref", m.subjectRef.ifBlank { "SELF" }); put("predicate", m.predicate)
        put("object_ref", m.objectRef); put("evidence_type", m.evidenceType)
        put("valid_from", m.validFrom); put("valid_until", m.validUntil)
        put("supersedes_id", m.supersedesId); put("superseded_by", m.supersededBy)
        // P5.2 记忆归属：更新时有则保留原 owner，仅新增时按当前身份写入
        if (includeOwner) {
            val shared = m.visibility == MemoryScope.HOUSEHOLD_SHARED
            put("owner", com.deskpet.eyes.core.household.MemoryScopeContext.writeOwner(shared))
            // P5.7.1 家庭友好：身份未确认时先暂存并标记待归属（不丢信息），确认后按来源归属
            put(
                "owner_pending",
                if (com.deskpet.eyes.core.household.MemoryScopeContext.isPendingWrite(shared)) 1 else 0,
            )
        }
    }

    /**
     * Phase 6.4（Review R6）：待归属(owner='' AND owner_pending=1) 与家庭共享(owner='' AND owner_pending=0) 分离。
     * - 身份未知：只可见 owner=''（自己的待归属 + 家庭共享），不读取任何成员私有数据；
     * - 身份已知：可见本人私有(owner=me, pending=0) + 家庭共享(owner='', pending=0)，不可见其他成员的待归属条目。
     */
    private fun ownerClause(): Pair<String, List<String>> {
        val scope = com.deskpet.eyes.core.household.MemoryScopeContext
        // Phase 9.8.1 P0-5：家庭共享与归属分离——visibility='HOUSEHOLD_SHARED' 的普通事实
        // （如已知成员说出的物品位置、家庭计划）全体家庭成员及 UNKNOWN 均可召回；
        // LOCAL_ONLY（私人留言/保密/个人私密）仍按 owner 隔离。
        return if (!scope.identityKnown) {
            "(owner='' OR visibility='HOUSEHOLD_SHARED')" to emptyList()
        } else {
            // Phase 8：已确认身份也必须能读取家庭共享/未归属待确认(owner='')的长期事实，
            // 否则身份未知时保存的“女朋友叫XX”等记忆在声纹确认后反而消失（上下文丢失根因之一）。
            "(owner IN ('', ?) OR visibility='HOUSEHOLD_SHARED')" to listOf(scope.currentOwner)
        }
    }

    override fun insert(m: Memory): Boolean = try {
        var ok = false
        repos.inTx { d ->
            val id = d.insert("memories", null, values(m))
            ok = id != -1L
            if (ok) repos.outbox(d, "memory", m.id, "create", m.version)
        }
        ok
    } catch (e: Exception) {
        Log.e(TAG, "MEM_INSERT_FAIL ${e.javaClass.simpleName}")
        false
    }

    override fun update(m: Memory): Boolean = try {
        var ok = false
        repos.inTx { d ->
            val n = d.update("memories", values(m, includeOwner = false), "id=?", arrayOf(m.id))
            ok = n > 0
            if (ok) repos.outbox(d, "memory", m.id, "update", m.version)
        }
        ok
    } catch (e: Exception) {
        Log.e(TAG, "MEM_UPDATE_FAIL ${e.javaClass.simpleName}")
        false
    }

    override fun get(id: String): Memory? = try {
        val (clause, owners) = ownerClause()
        db.rawQuery("SELECT $cols FROM memories WHERE id=? AND $clause", arrayOf(id) + owners)
            .use { c -> if (c.moveToFirst()) map(c) else null }
    } catch (e: Exception) {
        null
    }

    override fun getAny(id: String): Memory? = try {
        db.rawQuery("SELECT $cols FROM memories WHERE id=?", arrayOf(id))
            .use { c -> if (c.moveToFirst()) map(c) else null }
    } catch (e: Exception) {
        null
    }

    private fun ownerArgs(): Array<String> = ownerClause().second.toTypedArray()

    override fun listActive(userId: String, limit: Int): List<Memory> {        val now = System.currentTimeMillis()
        val out = ArrayList<Memory>()
        try {
            val (clause, owners) = ownerClause()
            db.rawQuery(
                "SELECT $cols FROM memories WHERE user_id=? AND status='ACTIVE' AND deleted_at IS NULL AND confirmed=1 " +
                    "AND (expires_at IS NULL OR expires_at > ?) AND $clause " +
                    "ORDER BY importance DESC, updated_at DESC LIMIT ?",
                (arrayOf(userId, now.toString()) + owners + limit.toString()),
            ).use { c -> while (c.moveToNext()) out.add(map(c)) }
        } catch (e: Exception) {
            Log.w(TAG, "MEM_LIST_FAIL ${e.javaClass.simpleName}")
        }
        return out
    }

    override fun listHistory(userId: String, limit: Int): List<Memory> {
        val out = ArrayList<Memory>()
        try {
            val (clause, owners) = ownerClause()
            db.rawQuery(
                "SELECT $cols FROM memories WHERE user_id=? AND status='SUPERSEDED' AND deleted_at IS NULL AND $clause " +
                    "ORDER BY valid_until DESC, updated_at DESC LIMIT ?",
                (arrayOf(userId) + owners + limit.toString()),
            ).use { c -> while (c.moveToNext()) out.add(map(c)) }
        } catch (_: Exception) {
        }
        return out
    }

    override fun search(query: String, userId: String, limit: Int): List<Memory> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        val tokens = HashSet<String>()
        tokens.add(q)
        q.split(Regex("[\\s,，。.!！?？、;；:：]+")).forEach { if (it.isNotBlank()) tokens.add(it) }
        // 中文按 2-gram 补充子串匹配（无需 FTS5 / 分词库）
        val cjk = q.filter { it.code in 0x4E00..0x9FFF }
        for (i in 0 until cjk.length - 1) tokens.add(cjk.substring(i, i + 2))
        val now = System.currentTimeMillis()
        val scored = ArrayList<Pair<Float, Memory>>()
        for (m in listActive(userId, 500)) {
            val hay = (m.content + " " + m.keywords).lowercase()
            var hits = 0
            for (t in tokens) if (t.length >= 1 && hay.contains(t)) hits++
            if (hits == 0) continue
            val ageDays = ((now - m.updatedAt) / 86_400_000L).coerceAtLeast(0)
            val recency = (1f / (1f + ageDays * 0.15f))
            val score = hits * 2f + m.importance * 1.5f + recency + (if (m.confirmed) 0.5f else 0f)
            scored.add(score to m)
        }
        return scored.sortedByDescending { it.first }.take(limit).map { it.second }
    }

    override fun findByContent(content: String, userId: String): Memory? = try {
        val (clause, owners) = ownerClause()
        db.rawQuery(
            "SELECT $cols FROM memories WHERE user_id=? AND content=? AND $clause ORDER BY created_at DESC LIMIT 1",
            (arrayOf(userId, content.trim()) + owners),
        ).use { c -> if (c.moveToFirst()) map(c) else null }
    } catch (e: Exception) {
        null
    }

    override fun softDelete(id: String): Boolean = try {
        var ok = false
        val now = System.currentTimeMillis()
        repos.inTx { d ->
            val n = d.update(
                "memories",
                ContentValues().apply {
                    put("status", "DELETED"); put("deleted_at", now); put("updated_at", now)
                },
                "id=?",
                arrayOf(id),
            )
            if (n > 0) {
                try {
                    d.execSQL("UPDATE memories SET version=version+1 WHERE id=?", arrayOf(id))
                } catch (_: Exception) {
                }
            }
            ok = n > 0
            if (ok) repos.outbox(d, "memory", id, "delete", 0, "{\"deleted_at\":$now}")
        }
        ok
    } catch (e: Exception) {
        Log.w(TAG, "MEM_DELETE_FAIL ${e.javaClass.simpleName}")
        false
    }

    override fun addSource(memoryId: String, sourceType: String, sourceRef: String, excerpt: String, evidenceType: String, speaker: String) {
        try {
            db.insert("memory_sources", null, ContentValues().apply {
                put("id", Ids.newId()); put("memory_id", memoryId); put("source_type", sourceType)
                put("source_ref", sourceRef); put("excerpt", excerpt.take(200))
                put("evidence_type", evidenceType); put("speaker", speaker)
                put("created_at", System.currentTimeMillis())
            })
        } catch (_: Exception) {
        }
    }

    override fun sources(memoryId: String): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            db.rawQuery("SELECT source_type, excerpt FROM memory_sources WHERE memory_id=?", arrayOf(memoryId)).use { c ->
                while (c.moveToNext()) out.add(c.str(0) to c.str(1))
            }
        } catch (_: Exception) {
        }
        return out
    }

    override fun touchUsed(ids: List<String>) {
        if (ids.isEmpty()) return
        try {
            val now = System.currentTimeMillis()
            for (id in ids) db.execSQL("UPDATE memories SET last_used_at=? WHERE id=?", arrayOf(now, id))
        } catch (_: Exception) {
        }
    }

    /** P5.7.1：来源消息声纹确认后，把该消息产生的待归属记忆归属给成员。忽略 owner 作用域限制（按来源精确定位）。 */
    override fun claimPendingBySource(sourceRef: String, owner: String): Int {
        if (sourceRef.isBlank() || owner.isBlank()) return 0
        return try {
            val now = System.currentTimeMillis()
            val n = db.update(
                "memories",
                ContentValues().apply {
                    put("owner", owner); put("owner_pending", 0); put("updated_at", now)
                },
                "owner_pending=1 AND owner='' AND id IN (SELECT memory_id FROM memory_sources WHERE source_ref=?)",
                arrayOf(sourceRef),
            )
            if (n > 0) Log.i(TAG, "MEM_CLAIM count=$n owner=$owner")
            n
        } catch (e: Exception) {
            Log.w(TAG, "MEM_CLAIM_FAIL ${e.javaClass.simpleName}")
            0
        }
    }

    override fun statsJson(): String = try {
        val byType = JSONObject()
        var active = 0
        var deleted = 0
        db.rawQuery("SELECT type, status, COUNT(*) FROM memories GROUP BY type, status", null).use { c ->
            while (c.moveToNext()) {
                val type = c.str(0); val st = c.str(1); val n = c.getInt(2)
                if (st == "ACTIVE") { active += n; byType.put(type, byType.optInt(type) + n) } else if (st == "DELETED") deleted += n
            }
        }
        JSONObject().put("active", active).put("deleted", deleted).put("by_type", byType).toString()
    } catch (e: Exception) {
        """{"error":"${e.javaClass.simpleName}"}"""
    }
}

class SqliteProfileRepository(private val ctx: Context) : ProfileRepository {
    private val repos: SqliteRepositories get() = SqliteRepositories.get(ctx)
    private val db: SQLiteDatabase get() = repos.db()

    private fun map(c: Cursor) = ProfileFact(
        id = c.str(0), userId = c.str(1), key = c.str(2), value = c.str(3),
        confidence = c.getFloat(4), confirmed = c.getInt(5) != 0, sourceMemoryId = c.nstr(6),
        updatedAt = c.getLong(7), version = c.getInt(8), deletedAt = if (c.isNull(9)) null else c.getLong(9),
        ownerPending = c.getInt(10) != 0,
    )

    private fun profileScopeClause(): Pair<String, List<String>> {
        val scope = com.deskpet.eyes.core.household.MemoryScopeContext
        return if (!scope.identityKnown) {
            "(owner='')" to emptyList()
        } else {
            // Phase 8：与 memory 一致，已确认身份可读取家庭共享/待归属(owner='')画像，避免身份确认后信息丢失
            "(owner IN ('', ?))" to listOf(scope.currentOwner)
        }
    }

    override fun all(userId: String): List<ProfileFact> {
        val out = ArrayList<ProfileFact>()
        try {
            val (clause, owners) = profileScopeClause()
            db.rawQuery(
                "SELECT id,user_id,key,value,confidence,confirmed,source_memory_id,updated_at,version,deleted_at," +
                        "CASE WHEN COALESCE(owner,'')='' AND COALESCE(owner_pending,0)=1 THEN 1 ELSE 0 END " +
                    "FROM user_profiles WHERE user_id=? AND deleted_at IS NULL AND $clause ORDER BY updated_at DESC",
                (arrayOf(userId) + owners),
            ).use { c -> while (c.moveToNext()) out.add(map(c)) }
        } catch (_: Exception) {
        }
        return out
    }

    override fun get(key: String, userId: String): ProfileFact? = all(userId).firstOrNull { it.key == key }

    override fun put(key: String, value: String, confidence: Float, sourceMemoryId: String?, userId: String): ProfileFact {
        val now = System.currentTimeMillis()
        val scope = com.deskpet.eyes.core.household.MemoryScopeContext
        val owner = scope.writeOwner(false)
        val pending = scope.isPendingWrite(false)
        // P5.7.1 / 6.4 R6：在当前身份可见范围内查找同名画像键（本人 + 家庭共享），
        // 已确认身份不会覆盖/带走其他成员的待归属画像；未知身份只更新自己的待归属画像。
        val existing = try {
            if (!scope.identityKnown) {
                // Phase 6.5.3：未知身份暂存画像按来源记忆隔离，不同未知说话人/不同来源的同名画像不互相覆盖，
                // 声纹迟到时各自按来源精确归属，避免混入另一成员的核心画像或丢失信息。
                if (!sourceMemoryId.isNullOrBlank()) {
                    db.rawQuery(
                        "SELECT id,user_id,key,value,confidence,confirmed,source_memory_id,updated_at,version,deleted_at," +
                        "CASE WHEN COALESCE(owner,'')='' AND COALESCE(owner_pending,0)=1 THEN 1 ELSE 0 END " +
                            "FROM user_profiles WHERE user_id=? AND key=? AND deleted_at IS NULL AND owner='' AND owner_pending=1 " +
                            "AND source_memory_id=? ORDER BY updated_at DESC LIMIT 1",
                        arrayOf(userId, key, sourceMemoryId),
                    ).use { c -> if (c.moveToFirst()) map(c) else null }
                } else {
                    db.rawQuery(
                        "SELECT id,user_id,key,value,confidence,confirmed,source_memory_id,updated_at,version,deleted_at," +
                        "CASE WHEN COALESCE(owner,'')='' AND COALESCE(owner_pending,0)=1 THEN 1 ELSE 0 END " +
                            "FROM user_profiles WHERE user_id=? AND key=? AND deleted_at IS NULL AND owner='' AND owner_pending=1 " +
                            "AND (source_memory_id IS NULL OR source_memory_id='') ORDER BY updated_at DESC LIMIT 1",
                        arrayOf(userId, key),
                    ).use { c -> if (c.moveToFirst()) map(c) else null }
                }
            } else {
                db.rawQuery(
                    "SELECT id,user_id,key,value,confidence,confirmed,source_memory_id,updated_at,version,deleted_at," +
                        "CASE WHEN COALESCE(owner,'')='' AND COALESCE(owner_pending,0)=1 THEN 1 ELSE 0 END " +
                        "FROM user_profiles WHERE user_id=? AND key=? AND deleted_at IS NULL AND (owner IN ('', ?) AND owner_pending=0) " +
                        "ORDER BY CASE WHEN owner=? THEN 0 ELSE 1 END, updated_at DESC LIMIT 1",
                    arrayOf(userId, key, scope.currentOwner, scope.currentOwner),
                ).use { c -> if (c.moveToFirst()) map(c) else null }
            }
        } catch (_: Exception) {
            null
        }
        return if (existing != null) {
            // 保留已有的来源记忆链接：后续决策/画像数组更新画像值时不得把 source_memory_id 清空
            // （否则遗忘对应记忆时无法同步清理画像，导致遗忘内容在画像中残留）
            val keepSource = sourceMemoryId ?: existing.sourceMemoryId
            val updated = existing.copy(
                value = value, confidence = confidence, confirmed = true, sourceMemoryId = keepSource,
                updatedAt = now, version = existing.version + 1, deletedAt = null,
            )
            db.update("user_profiles", ContentValues().apply {
                put("value", value); put("confidence", confidence); put("confirmed", 1)
                if (keepSource == null) putNull("source_memory_id") else put("source_memory_id", keepSource)
                put("updated_at", now); put("version", updated.version); putNull("deleted_at")
                put("owner", owner); put("owner_pending", if (pending) 1 else 0)
            }, "id=?", arrayOf(existing.id))
            updated
        } else {
            val fact = ProfileFact(id = Ids.newId(), userId = userId, key = key, value = value, confidence = confidence,
                confirmed = true, sourceMemoryId = sourceMemoryId, updatedAt = now)
            db.insert("user_profiles", null, ContentValues().apply {
                put("id", fact.id); put("user_id", userId); put("key", key); put("value", value)
                put("confidence", confidence); put("confirmed", 1)
                if (sourceMemoryId == null) putNull("source_memory_id") else put("source_memory_id", sourceMemoryId)
                put("updated_at", now); put("version", 1); put("schema_version", 2)
                put("owner", owner); put("owner_pending", if (pending) 1 else 0)
            })
            fact
        }
    }

    override fun remove(key: String, userId: String): Boolean = try {
        val scope = com.deskpet.eyes.core.household.MemoryScopeContext
        val owner = scope.writeOwner(false)
        val pending = if (scope.isPendingWrite(false)) 1 else 0
        db.execSQL(
            "UPDATE user_profiles SET deleted_at=?, updated_at=?, version=version+1 WHERE user_id=? AND key=? AND owner=? AND owner_pending=? AND deleted_at IS NULL",
            arrayOf(System.currentTimeMillis(), System.currentTimeMillis(), userId, key, owner, pending),
        )
        true
    } catch (_: Exception) {
        false
    }

    override fun claimPendingBySource(sourceRef: String, owner: String): Int {
        if (sourceRef.isBlank() || owner.isBlank()) return 0
        return try {
            val now = System.currentTimeMillis()
            // 先取出该来源的待归属画像键；若目标身份已存在同名画像，旧值软删除（新值生效），避免同一 key 两条并存
            val pendingKeys = ArrayList<Pair<String, String>>()
            db.rawQuery(
                "SELECT id, user_id, key FROM user_profiles WHERE owner_pending=1 AND owner='' " +
                    "AND source_memory_id IN (SELECT memory_id FROM memory_sources WHERE source_ref=?)",
                arrayOf(sourceRef),
            ).use { c -> while (c.moveToNext()) pendingKeys.add(c.getString(0) to c.getString(2)) }
            for ((pid, pkey) in pendingKeys) {
                // 旧画像对应的旧事实记忆归档，避免同名冲突（新归属值生效）
                try {
                    db.execSQL(
                        "UPDATE memories SET status='ARCHIVED', updated_at=?, version=version+1 " +
                            "WHERE id IN (SELECT source_memory_id FROM user_profiles WHERE user_id=(SELECT user_id FROM user_profiles WHERE id=?) " +
                            "AND key=? AND owner=? AND deleted_at IS NULL AND id<>? AND source_memory_id IS NOT NULL)",
                        arrayOf(now, pid, pkey, owner, pid),
                    )
                } catch (_: Exception) {
                }
                // 旧值软删除
                db.execSQL(
                    "UPDATE user_profiles SET deleted_at=?, updated_at=?, version=version+1 " +
                        "WHERE user_id=(SELECT user_id FROM user_profiles WHERE id=?) AND key=? AND owner=? AND deleted_at IS NULL AND id<>?",
                    arrayOf(now, now, pid, pkey, owner, pid),
                )
                db.execSQL(
                    "UPDATE user_profiles SET owner=?, owner_pending=0, updated_at=? WHERE id=?",
                    arrayOf(owner, now, pid),
                )
            }
            pendingKeys.size
        } catch (_: Exception) {
            0
        }
    }

    override fun removeAllOwners(key: String, userId: String): Int = try {
        val now = System.currentTimeMillis()
        db.update(
            "user_profiles",
            ContentValues().apply { put("deleted_at", now); put("updated_at", now) },
            "user_id=? AND key=? AND deleted_at IS NULL",
            arrayOf(userId, key),
        )
    } catch (_: Exception) {
        0
    }
}

class SqliteConversationRepository(private val ctx: Context) : ConversationRepository {
    private val appCtx = ctx.applicationContext
    private val manager = ConversationManager(appCtx)
    private val db: SQLiteDatabase get() = DeskPetDb.get(appCtx).writableDatabase

    override fun currentId(): String = manager.currentId()
    override fun newConversation(): Conversation = manager.newConversation()
    override fun touch(conversationId: String) = manager.touch(conversationId)
    override fun listRecent(limit: Int): List<Conversation> = manager.listRecent(limit)

    override fun saveSummary(conversationId: String, summary: String, keywords: String, coveredUntilMessageId: Long): ConversationSummary {
        val now = System.currentTimeMillis()
        val s = ConversationSummary(
            id = Ids.newId(), conversationId = conversationId, summary = summary, keywords = keywords,
            coveredUntilMessageId = coveredUntilMessageId, createdAt = now, updatedAt = now,
        )
        db.insert("conversation_summaries", null, ContentValues().apply {
            put("id", s.id); put("conversation_id", conversationId); put("summary", summary)
            put("keywords", keywords); put("covered_until_message_id", coveredUntilMessageId)
            put("created_at", now); put("updated_at", now); put("version", 1); put("schema_version", 2)
        })
        return s
    }

    override fun latestSummary(conversationId: String): ConversationSummary? = try {
        db.rawQuery(
            "SELECT id,conversation_id,summary,keywords,covered_until_message_id,created_at,updated_at,version " +
                "FROM conversation_summaries WHERE conversation_id=? AND deleted_at IS NULL ORDER BY updated_at DESC LIMIT 1",
            arrayOf(conversationId),
        ).use { c ->
            if (!c.moveToFirst()) null else ConversationSummary(
                id = c.str(0), conversationId = c.str(1), summary = c.str(2), keywords = c.str(3),
                coveredUntilMessageId = c.getLong(4), createdAt = c.getLong(5), updatedAt = c.getLong(6), version = c.getInt(7),
            )
        }
    } catch (_: Exception) {
        null
    }
}

class SqliteMessageRepository(private val ctx: Context) : MessageRepository {
    private val appCtx = ctx.applicationContext
    private val db: SQLiteDatabase get() = DeskPetDb.get(appCtx).readableDatabase

    private fun map(c: Cursor) = Message(
        id = c.str(0), conversationId = c.str(1), sessionId = c.getLong(2), role = c.str(3),
        text = c.str(4), createdAt = c.getLong(5), version = c.getInt(6),
    )

    private val cols = "COALESCE(uuid,''),COALESCE(conversation_id,''),session_id,role,text,ts,COALESCE(version,1)"

    override fun recent(limit: Int, conversationId: String?): List<Message> {
        val out = ArrayList<Message>()
        try {
            val sql = if (conversationId == null)
                "SELECT $cols FROM messages WHERE deleted_at IS NULL ORDER BY id DESC LIMIT ?"
            else
                "SELECT $cols FROM messages WHERE deleted_at IS NULL AND conversation_id=? ORDER BY id DESC LIMIT ?"
            val args = if (conversationId == null) arrayOf(limit.toString()) else arrayOf(conversationId, limit.toString())
            db.rawQuery(sql, args).use { c -> while (c.moveToNext()) out.add(map(c)) }
        } catch (_: Exception) {
        }
        return out.reversed()
    }

    override fun ofConversation(conversationId: String, limit: Int): List<Message> = recent(limit, conversationId)

    override fun count(): Int = try {
        db.rawQuery("SELECT COUNT(*) FROM messages WHERE deleted_at IS NULL", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    } catch (_: Exception) {
        0
    }

    private val colsM = "COALESCE(m.uuid,''),COALESCE(m.conversation_id,''),m.session_id,m.role,m.text,m.ts,COALESCE(m.version,1)"

    override fun pendingForConsolidation(afterRowId: Long, enabledSince: Long): List<Message> {
        val out = ArrayList<Message>()
        try {
            val sql = StringBuilder(
                "SELECT $colsM FROM messages m WHERE m.deleted_at IS NULL AND m.role='user' AND m.data_class='real' AND (" +
                    "(m.id>? AND NOT EXISTS(SELECT 1 FROM memory_turn_state x WHERE x.message_id=m.uuid AND x.state IN ('CONTROL','AMBIENT'))) " +
                    "OR EXISTS(SELECT 1 FROM memory_turn_state s WHERE s.message_id=m.uuid AND s.state='WAIT_CLOUD'))"
            )
            val args = ArrayList<String>(arrayListOf(afterRowId.toString()))
            if (enabledSince > 0L) {
                sql.append(" AND m.ts>=?")
                args.add(enabledSince.toString())
            }
            sql.append(" ORDER BY m.ts ASC, m.id ASC")
            db.rawQuery(sql.toString(), args.toTypedArray()).use { c -> while (c.moveToNext()) out.add(map(c)) }
        } catch (_: Exception) {
        }
        return out
    }

    /** Phase 9.8.1：有效交流资格条件（与 pendingForConsolidation 同口径）——测试/调试数据与
     *  CONTROL（控制指令）/AMBIENT（环境旁聊）终态消息不得进入模型上下文。 */
    private val eligibleCond =
        "m.data_class='real' AND NOT EXISTS(SELECT 1 FROM memory_turn_state x WHERE x.message_id=m.uuid AND x.state IN ('CONTROL','AMBIENT'))"

    override fun between(fromTs: Long, toTs: Long, limit: Int): List<Message> {
        val out = ArrayList<Message>()
        try {
            db.rawQuery(
                "SELECT $colsM FROM messages m WHERE m.deleted_at IS NULL AND $eligibleCond " +
                    "AND m.ts>=? AND m.ts<=? ORDER BY m.ts ASC, m.id ASC LIMIT ?",
                arrayOf(fromTs.toString(), toTs.toString(), maxOf(limit, 800).toString()),
            ).use { c -> while (c.moveToNext()) out.add(map(c)) }
        } catch (_: Exception) {
        }
        return out
    }

    override fun recentEligible(limit: Int, conversationId: String?): List<Message> {
        val out = ArrayList<Message>()
        try {
            val conv = if (conversationId.isNullOrBlank()) "" else " AND m.conversation_id=?"
            val args = ArrayList<String>()
            if (!conversationId.isNullOrBlank()) args.add(conversationId)
            args.add(limit.toString())
            db.rawQuery(
                "SELECT $colsM FROM messages m WHERE m.deleted_at IS NULL AND $eligibleCond$conv " +
                    "ORDER BY m.id DESC LIMIT ?",
                args.toTypedArray(),
            ).use { c -> while (c.moveToNext()) out.add(map(c)) }
            out.reverse()
        } catch (_: Exception) {
        }
        return out
    }

    override fun rowIdOf(uuid: String): Long = try {
        db.rawQuery("SELECT id FROM messages WHERE uuid=?", arrayOf(uuid)).use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
    } catch (_: Exception) {
        -1L
    }

    override fun rowIdAtOrBefore(ts: Long): Long = try {
        db.rawQuery("SELECT id FROM messages WHERE deleted_at IS NULL AND ts<=? ORDER BY ts DESC, id DESC LIMIT 1", arrayOf(ts.toString()))
            .use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
    } catch (_: Exception) {
        0L
    }

    override fun backfillCandidates(): List<Message> {
        val out = ArrayList<Message>()
        try {
            db.rawQuery(
                "SELECT $colsM FROM messages m WHERE m.deleted_at IS NULL AND m.role='user' AND m.data_class='real' AND (" +
                    "NOT EXISTS(SELECT 1 FROM memory_turn_state s WHERE s.message_id=m.uuid) OR " +
                    "EXISTS(SELECT 1 FROM memory_turn_state s2 WHERE s2.message_id=m.uuid AND s2.state='WAIT_CLOUD')) " +
                    "ORDER BY m.ts ASC, m.id ASC",
                null,
            ).use { c -> while (c.moveToNext()) out.add(map(c)) }
        } catch (_: Exception) {
        }
        return out
    }
}

class SqliteDeviceRepository(private val ctx: Context) : DeviceRepository {
    private val db: SQLiteDatabase get() = DeskPetDb.get(ctx).readableDatabase
    override fun list(): List<DeviceInfo> {
        val out = ArrayList<DeviceInfo>()
        try {
            db.rawQuery("SELECT id,role,name,capabilities,created_at,updated_at,version FROM devices WHERE deleted_at IS NULL", null).use { c ->
                while (c.moveToNext()) {
                    val role = DeviceRole.entries.firstOrNull { it.wire == c.str(1) } ?: DeviceRole.DESKTOP_PET
                    out.add(DeviceInfo(c.str(0), role, c.str(2), c.str(3), c.getLong(4), c.getLong(5), c.getInt(6)))
                }
            }
        } catch (_: Exception) {
        }
        return out
    }
}

class SqliteEventRepository(private val ctx: Context) : EventRepository {
    private val db: SQLiteDatabase get() = DeskPetDb.get(ctx).writableDatabase
    override fun append(event: PetEvent) {
        try {
            db.insert("events", null, ContentValues().apply {
                put("id", event.eventId); put("event_type", event.eventType)
                put("source_device_id", event.sourceDeviceId); put("target_device_id", event.targetDeviceId)
                put("user_id", event.userId); put("assistant_id", event.assistantId)
                put("timestamp", event.timestamp); put("payload", event.payload)
                put("schema_version", event.schemaVersion); put("correlation_id", event.correlationId)
                put("created_at", System.currentTimeMillis())
            })
        } catch (_: Exception) {
        }
    }

    override fun recent(limit: Int): List<PetEvent> {
        val out = ArrayList<PetEvent>()
        try {
            db.rawQuery(
                "SELECT id,event_type,source_device_id,target_device_id,user_id,assistant_id,timestamp,payload,schema_version,correlation_id " +
                    "FROM events ORDER BY timestamp DESC LIMIT ?", arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) out.add(
                    PetEvent(c.str(0), c.str(1), c.str(2), c.str(3), c.str(4), c.str(5), c.getLong(6), c.str(7), c.getInt(8), c.str(9))
                )
            }
        } catch (_: Exception) {
        }
        return out.reversed()
    }

    override fun count(): Int = try {
        db.rawQuery("SELECT COUNT(*) FROM events", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    } catch (_: Exception) {
        0
    }
}

class SqliteUsageRepository(private val ctx: Context) : UsageRepository {
    private val db: SQLiteDatabase get() = DeskPetDb.get(ctx).writableDatabase
    override fun record(r: UsageRecord) {
        try {
            db.insert("usage_records", null, ContentValues().apply {
                put("id", r.id); put("session_id", r.sessionId); put("conversation_id", r.conversationId)
                put("model", r.model); put("input_tokens", r.inputTokens); put("output_tokens", r.outputTokens)
                put("total_tokens", r.totalTokens); put("cost_status", r.costStatus); put("created_at", r.createdAt)
            })
        } catch (_: Exception) {
        }
    }

    override fun list(limit: Int): List<UsageRecord> {
        val out = ArrayList<UsageRecord>()
        try {
            db.rawQuery(
                "SELECT id,session_id,conversation_id,model,input_tokens,output_tokens,total_tokens,cost_status,created_at " +
                    "FROM usage_records ORDER BY created_at DESC LIMIT ?", arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) out.add(
                    UsageRecord(c.str(0), c.str(1), c.str(2), c.str(3), c.getInt(4), c.getInt(5), c.getInt(6), c.str(7), c.getLong(8))
                )
            }
        } catch (_: Exception) {
        }
        return out
    }
}

class SqliteTaskRepository(private val ctx: Context) : TaskRepository {
    private val db: SQLiteDatabase get() = DeskPetDb.get(ctx).writableDatabase
    override fun insert(t: TaskItem): Boolean = try {
        db.insert("tasks", null, ContentValues().apply {
            put("id", t.id); put("user_id", t.userId); put("title", t.title); put("detail", t.detail)
            put("status", t.status); if (t.dueAt == null) putNull("due_at") else put("due_at", t.dueAt)
            put("created_at", t.createdAt); put("updated_at", t.updatedAt); put("version", 1); put("schema_version", 2)
        }) != -1L
    } catch (_: Exception) { false }

    override fun listOpen(userId: String): List<TaskItem> {
        val out = ArrayList<TaskItem>()
        try {
            db.rawQuery("SELECT id,user_id,title,detail,status,due_at,created_at,updated_at FROM tasks WHERE user_id=? AND status='open' AND deleted_at IS NULL ORDER BY created_at DESC", arrayOf(userId)).use { c ->
                while (c.moveToNext()) out.add(TaskItem(c.str(0), c.str(1), c.str(2), c.str(3), c.str(4), if (c.isNull(5)) null else c.getLong(5), c.getLong(6), c.getLong(7)))
            }
        } catch (_: Exception) {}
        return out
    }

    override fun complete(id: String): Boolean = try {
        db.execSQL("UPDATE tasks SET status='done', updated_at=? WHERE id=?", arrayOf(System.currentTimeMillis(), id)); true
    } catch (_: Exception) { false }
}

class SqliteReminderRepository(private val ctx: Context) : ReminderRepository {
    private val db: SQLiteDatabase get() = DeskPetDb.get(ctx).writableDatabase
    override fun insert(r: Reminder): Boolean = try {
        db.insert("reminders", null, ContentValues().apply {
            put("id", r.id); if (r.taskId == null) putNull("task_id") else put("task_id", r.taskId)
            put("message", r.message); put("trigger_at", r.triggerAt); put("repeat_rule", r.repeatRule)
            put("status", r.status); put("created_at", r.createdAt); put("updated_at", r.updatedAt); put("version", 1); put("schema_version", 2)
        }) != -1L
    } catch (_: Exception) { false }

    override fun listPending(now: Long): List<Reminder> {
        val out = ArrayList<Reminder>()
        try {
            db.rawQuery("SELECT id,task_id,message,trigger_at,repeat_rule,status,created_at,updated_at FROM reminders WHERE status='pending' AND trigger_at<=? AND deleted_at IS NULL ORDER BY trigger_at", arrayOf(now.toString())).use { c ->
                while (c.moveToNext()) out.add(Reminder(c.str(0), c.nstr(1), c.str(2), c.getLong(3), c.str(4), c.str(5), c.getLong(6), c.getLong(7)))
            }
        } catch (_: Exception) {}
        return out
    }

    override fun markDone(id: String): Boolean = try {
        db.execSQL("UPDATE reminders SET status='done', updated_at=? WHERE id=?", arrayOf(System.currentTimeMillis(), id)); true
    } catch (_: Exception) { false }
}

class SqliteToolRepository(private val ctx: Context) : ToolRepository {
    private val db: SQLiteDatabase get() = DeskPetDb.get(ctx).writableDatabase
    override fun upsert(t: ToolDefinition) {
        try {
            val now = System.currentTimeMillis()
            val cv = ContentValues().apply {
                put("id", t.id); put("name", t.name); put("description", t.description); put("params_schema", t.paramsSchema)
                put("permission", t.permission); put("timeout_ms", t.timeoutMs); put("confirm_policy", t.confirmPolicy)
                put("enabled", if (t.enabled) 1 else 0); put("created_at", now); put("updated_at", now)
            }
            val n = db.update("tool_definitions", cv, "name=?", arrayOf(t.name))
            if (n == 0) db.insert("tool_definitions", null, cv)
        } catch (_: Exception) {}
    }

    override fun list(): List<ToolDefinition> {
        val out = ArrayList<ToolDefinition>()
        try {
            db.rawQuery("SELECT id,name,description,params_schema,permission,timeout_ms,confirm_policy,enabled FROM tool_definitions", null).use { c ->
                while (c.moveToNext()) out.add(ToolDefinition(c.str(0), c.str(1), c.str(2), c.str(3), c.str(4), c.getInt(5), c.str(6), c.getInt(7) != 0))
            }
        } catch (_: Exception) {}
        return out
    }
}
