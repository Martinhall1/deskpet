package com.deskpet.eyes.core.memory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.domain.EvidenceTypes
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.core.domain.Memory
import com.deskpet.eyes.core.domain.MemoryEntity
import com.deskpet.eyes.core.domain.MemoryEntityAlias
import com.deskpet.eyes.core.domain.MemoryInference
import com.deskpet.eyes.core.domain.MemoryRelation
import com.deskpet.eyes.core.household.MemoryScopeContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Phase 6.4 通用实体/关系/推论存储。
 *
 * 只提供通用机制，不为任何具体生活场景写业务分支：
 * - Entity：人物、物品、地点、项目、组织等，entity_id 稳定；称呼/关系变化不换实体；
 * - Alias：姓名/昵称/称呼/关系称谓，带生效/失效时间；
 * - Relation：实体之间关系（含历史），排他关系组（伴侣类）新增时自动结束旧关系并保留历史；
 * - Inference：模型推论单独存放，未确认前绝不进入长期事实；
 * - Version：事实每次变化保存历史快照；
 * - Merge：实体合并可追溯、可恢复。
 */
class MemoryEntityStore(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private fun db(): SQLiteDatabase = DeskPetDb.get(appCtx).writableDatabase

    // ---------------- 作用域 ----------------

    private fun scopeClause(alias: String = ""): Pair<String, List<String>> {
        val p = if (alias.isBlank()) "" else "$alias."
        val c = MemoryScopeContext
        return if (!c.identityKnown) {
            "(${p}owner='')" to emptyList()
        } else {
            "(${p}owner IN ('', ?) AND ${p}owner_pending=0)" to listOf(c.currentOwner)
        }
    }

    // ---------------- 实体 ----------------

    private val entityCols = "id,owner,kind,name,canonical_name,attributes,status,merged_into,source_msg_id,created_at,updated_at,version"

    private fun mapEntity(c: Cursor): MemoryEntity = MemoryEntity(
        id = c.getString(0),
        owner = c.getString(1) ?: "",
        kind = c.getString(2) ?: "PERSON",
        name = c.getString(3) ?: "",
        canonicalName = c.getString(4) ?: "",
        attributes = c.getString(5) ?: "{}",
        status = c.getString(6) ?: "ACTIVE",
        mergedInto = c.getString(7) ?: "",
        sourceMsgId = c.getString(8) ?: "",
        createdAt = c.getLong(9),
        updatedAt = c.getLong(10),
        version = c.getInt(11),
    )

    fun visibleEntities(limit: Int = 300): List<MemoryEntity> {
        val out = ArrayList<MemoryEntity>()
        try {
            val (clause, args) = scopeClause()
            db().rawQuery(
                "SELECT $entityCols FROM memory_entities WHERE status='ACTIVE' AND $clause ORDER BY updated_at DESC LIMIT ?",
                (args + limit.toString()).toTypedArray(),
            ).use { c -> while (c.moveToNext()) out.add(mapEntity(c)) }
        } catch (e: Exception) {
            Log.w(TAG, "MENT_LIST_FAIL ${e.javaClass.simpleName}")
        }
        return out
    }

    fun entityById(id: String): MemoryEntity? = try {
        val (clause, args) = scopeClause()
        db().rawQuery(
            "SELECT $entityCols FROM memory_entities WHERE id=? AND $clause LIMIT 1",
            (listOf(id) + args).toTypedArray(),
        ).use { c -> if (c.moveToFirst()) mapEntity(c) else null }
    } catch (_: Exception) {
        null
    }

    /** 不受当前身份作用域限制的读取（仅程序内部校验真实 ID 用，不用于注入上下文）。 */
    fun entityByIdRaw(id: String): MemoryEntity? = try {
        db().rawQuery("SELECT $entityCols FROM memory_entities WHERE id=? LIMIT 1", arrayOf(id))
            .use { c -> if (c.moveToFirst()) mapEntity(c) else null }
    } catch (_: Exception) {
        null
    }

    fun aliases(entityId: String, includeEnded: Boolean = false): List<MemoryEntityAlias> {
        val out = ArrayList<MemoryEntityAlias>()
        try {
            val statusWhere = if (includeEnded) "" else " AND status='ACTIVE'"
            db().rawQuery(
                "SELECT id,entity_id,alias,alias_type,status,valid_from,valid_until,source_msg_id " +
                    "FROM memory_entity_aliases WHERE entity_id=?$statusWhere ORDER BY created_at ASC",
                arrayOf(entityId),
            ).use { c ->
                while (c.moveToNext()) out.add(
                    MemoryEntityAlias(
                        id = c.getString(0), entityId = c.getString(1), alias = c.getString(2) ?: "",
                        aliasType = c.getString(3) ?: "NAME", status = c.getString(4) ?: "ACTIVE",
                        validFrom = c.getLong(5), validUntil = c.getLong(6), sourceMsgId = c.getString(7) ?: "",
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** 可见范围内按名称/别名查找 ACTIVE 实体。 */
    fun entitiesByName(nameRaw: String): List<MemoryEntity> {
        val name = nameRaw.trim()
        if (name.isEmpty()) return emptyList()
        val out = LinkedHashMap<String, MemoryEntity>()
        try {
            val (clause, args) = scopeClause("e")
            db().rawQuery(
                "SELECT $entityCols FROM memory_entities e WHERE e.status='ACTIVE' AND $clause " +
                    "AND (e.name=? OR e.canonical_name=? OR EXISTS(" +
                    "SELECT 1 FROM memory_entity_aliases a WHERE a.entity_id=e.id AND a.status='ACTIVE' AND a.alias=?))",
                (args + listOf(name, name, name)).toTypedArray(),
            ).use { c -> while (c.moveToNext()) { val e = mapEntity(c); out[e.id] = e } }
        } catch (_: Exception) {
        }
        return out.values.toList()
    }

    fun selfEntity(owner: String, pending: Boolean): MemoryEntity {
        val id = "self:" + owner.ifBlank { "shared" }
        entityByIdRaw(id)?.let { return it }
        val now = System.currentTimeMillis()
        try {
            db().insertWithOnConflict(
                "memory_entities", null,
                ContentValues().apply {
                    put("id", id); put("owner", owner); put("owner_pending", if (pending) 1 else 0)
                    put("kind", "PERSON"); put("name", "用户"); put("canonical_name", "用户")
                    put("attributes", "{}"); put("status", "ACTIVE"); put("merged_into", "")
                    put("source_msg_id", ""); put("created_at", now); put("updated_at", now); put("version", 1)
                },
                SQLiteDatabase.CONFLICT_IGNORE,
            )
        } catch (_: Exception) {
        }
        return entityByIdRaw(id) ?: MemoryEntity(id = id, owner = owner, kind = "PERSON", name = "用户", canonicalName = "用户", createdAt = now, updatedAt = now)
    }

    fun createEntity(nameRaw: String, kind: String, owner: String, pending: Boolean, sourceMsgId: String): MemoryEntity {
        val name = nameRaw.trim().take(40)
        val now = System.currentTimeMillis()
        val e = MemoryEntity(
            id = Ids.newId(), owner = owner, kind = kind.ifBlank { "PERSON" }, name = name,
            canonicalName = name, attributes = "{}", status = "ACTIVE", mergedInto = "",
            sourceMsgId = sourceMsgId, createdAt = now, updatedAt = now, version = 1,
        )
        try {
            db().insert("memory_entities", null, ContentValues().apply {
                put("id", e.id); put("owner", e.owner); put("owner_pending", if (pending) 1 else 0)
                put("kind", e.kind); put("name", e.name); put("canonical_name", e.canonicalName)
                put("attributes", e.attributes); put("status", e.status); put("merged_into", "")
                put("source_msg_id", sourceMsgId); put("created_at", now); put("updated_at", now); put("version", 1)
            })
            addAlias(e.id, name, "NAME", owner, pending, sourceMsgId)
            Log.i(TAG, "MENT_CREATE kind=$kind name_len=${name.length}")
            return e
        } catch (ex: Exception) {
            Log.w(TAG, "MENT_CREATE_FAIL ${ex.javaClass.simpleName}")
            return e
        }
    }

    fun addAlias(entityId: String, aliasRaw: String, aliasType: String, owner: String, pending: Boolean, sourceMsgId: String, validFrom: Long = 0L): Boolean {
        val alias = aliasRaw.trim().take(40)
        if (alias.isEmpty()) return false
        return insertAlias(entityId, alias, aliasType, owner, pending, sourceMsgId, validFrom)
    }

    private fun insertAlias(entityId: String, alias: String, aliasType: String, owner: String, pending: Boolean, sourceMsgId: String, validFrom: Long): Boolean {
        return try {
            val exists = db().rawQuery(
                "SELECT 1 FROM memory_entity_aliases WHERE entity_id=? AND alias=? AND alias_type=? AND status='ACTIVE' LIMIT 1",
                arrayOf(entityId, alias, aliasType),
            ).use { it.moveToFirst() }
            if (exists) return false
            val now = System.currentTimeMillis()
            db().insert("memory_entity_aliases", null, ContentValues().apply {
                put("id", Ids.newId()); put("entity_id", entityId); put("owner", owner)
                put("alias", alias); put("alias_type", aliasType); put("status", "ACTIVE")
                put("valid_from", if (validFrom > 0) validFrom else now); put("valid_until", 0)
                put("source_msg_id", sourceMsgId); put("created_at", now); put("updated_at", now)
            })
            true
        } catch (_: Exception) {
            false
        }
    }

    data class Resolution(val entity: MemoryEntity?, val ambiguous: Boolean = false, val created: Boolean = false)

    /** 解析事实主体引用：SELF / 实体 id / 名称或别名（歧义时返回 ambiguous，不猜测）。 */
    fun resolveSubject(refRaw: String, kind: String, owner: String, pending: Boolean, sourceMsgId: String, allowCreate: Boolean = true): Resolution {
        val ref = refRaw.trim()
        if (ref.isEmpty() || isSelfAlias(ref, owner)) {
            return Resolution(selfEntity(owner, pending))
        }
        entityById(ref)?.let { return Resolution(it) }
        val named = entitiesByName(ref)
        if (named.size == 1) return Resolution(named[0])
        if (named.size > 1) return Resolution(null, ambiguous = true)
        if (!allowCreate) return Resolution(null)
        // 代词/泛指不自动创建实体（要求模型先做指代消解）
        if (ref in PRONOUNS) return Resolution(null, ambiguous = true)
        return Resolution(createEntity(ref, kind, owner, pending, sourceMsgId), created = true)
    }

    /**
     * 解析关系对象引用：优先显式实体 id；同名候选按“是否已有同一关系”区分，
     * 同名但角色不同 → 视为独立实体（同名不同人）；多个候选无法区分 → ambiguous。
     */
    fun resolveRelationTarget(
        fromEntity: String, relation: String, refRaw: String, owner: String, pending: Boolean, sourceMsgId: String,
    ): Resolution {
        val ref = refRaw.trim()
        if (ref.isEmpty()) return Resolution(null, ambiguous = true)
        entityById(ref)?.let { return Resolution(it) }
        val named = entitiesByName(ref)
        if (named.isEmpty()) {
            if (ref in PRONOUNS) return Resolution(null, ambiguous = true)
            return Resolution(createEntity(ref, "PERSON", owner, pending, sourceMsgId), created = true)
        }
        // 已有同一关系的候选 → 复用（同一人）
        val sameRel = named.filter { e -> findActiveRelation(fromEntity, relation, e.id) != null }
        if (sameRel.size == 1) return Resolution(sameRel[0])
        if (sameRel.size > 1) return Resolution(null, ambiguous = true)
        if (named.size == 1) {
            val e = named[0]
            val rels = relationsFrom(fromEntity).filter { it.toEntity == e.id }
            if (rels.isEmpty()) return Resolution(e)
            val gNew = exclusiveGroupOf(relation)
            // 同一排他组内变化（如女朋友→妻子）视为同一人；不同角色（如女朋友 vs 同事）同名 → 视为独立实体
            if (gNew != null && rels.any { exclusiveGroupOf(it.relation) == gNew }) return Resolution(e)
            if (ref in PRONOUNS) return Resolution(null, ambiguous = true)
            return Resolution(createEntity(ref, "PERSON", owner, pending, sourceMsgId), created = true)
        }
        // 多个同名且都不是当前关系：无法消歧
        return Resolution(null, ambiguous = true)
    }

    // ---------------- 关系 ----------------

    private val relationCols = "id,owner,from_entity,relation,to_entity,label,status,valid_from,valid_until,source_msg_id,evidence_type,confidence,memory_id"

    private fun mapRelation(c: Cursor): MemoryRelation = MemoryRelation(
        id = c.getString(0), owner = c.getString(1) ?: "", fromEntity = c.getString(2) ?: "",
        relation = c.getString(3) ?: "", toEntity = c.getString(4) ?: "", label = c.getString(5) ?: "",
        status = c.getString(6) ?: "ACTIVE", validFrom = c.getLong(7), validUntil = c.getLong(8),
        sourceMsgId = c.getString(9) ?: "", evidenceType = c.getString(10) ?: "USER_STATED",
        confidence = c.getFloat(11), memoryId = c.getString(12) ?: "",
    )

    fun visibleRelations(includeEnded: Boolean = false, limit: Int = 300): List<MemoryRelation> {
        val out = ArrayList<MemoryRelation>()
        try {
            val (clause, args) = scopeClause()
            val statusWhere = if (includeEnded) "" else " AND status='ACTIVE'"
            db().rawQuery(
                "SELECT $relationCols FROM memory_relations WHERE 1=1$statusWhere AND $clause ORDER BY updated_at DESC LIMIT ?",
                (args + limit.toString()).toTypedArray(),
            ).use { c -> while (c.moveToNext()) out.add(mapRelation(c)) }
        } catch (_: Exception) {
        }
        return out
    }

    fun relationsFrom(fromEntity: String, includeEnded: Boolean = false): List<MemoryRelation> =
        visibleRelations(includeEnded = includeEnded, limit = 400).filter { it.fromEntity == fromEntity }

    fun relationsTo(toEntity: String, includeEnded: Boolean = false): List<MemoryRelation> =
        visibleRelations(includeEnded = includeEnded, limit = 400).filter { it.toEntity == toEntity }

    fun activeRelationTo(fromEntity: String, relation: String): MemoryRelation? =
        relationsFrom(fromEntity).firstOrNull { it.relation.equals(relation, true) }

    fun findActiveRelation(fromEntity: String, relation: String, toEntity: String): MemoryRelation? =
        relationsFrom(fromEntity).firstOrNull { it.relation.equals(relation, true) && it.toEntity == toEntity }

    fun relationById(id: String): MemoryRelation? = try {
        val (clause, args) = scopeClause()
        db().rawQuery("SELECT $relationCols FROM memory_relations WHERE id=? AND $clause LIMIT 1", (listOf(id) + args).toTypedArray())
            .use { c -> if (c.moveToFirst()) mapRelation(c) else null }
    } catch (_: Exception) {
        null
    }

    fun addRelation(
        fromEntity: String, relation: String, toEntity: String, label: String,
        owner: String, pending: Boolean, sourceMsgId: String, evidenceType: String,
        confidence: Float, memoryId: String = "", validFrom: Long = 0L,
    ): MemoryRelation? {
        val rel = normalizeRelation(relation)
        if (rel.isEmpty() || fromEntity.isEmpty() || toEntity.isEmpty()) return null
        val now = System.currentTimeMillis()
        val from = if (validFrom > 0) validFrom else now
        // 幂等：同一关系对已存在 ACTIVE → 复用并更新 memoryId/label
        findActiveRelation(fromEntity, rel, toEntity)?.let { old ->
            if (memoryId.isNotBlank() && old.memoryId != memoryId) {
                try {
                    db().update("memory_relations", ContentValues().apply {
                        put("memory_id", memoryId); put("updated_at", now)
                    }, "id=?", arrayOf(old.id))
                } catch (_: Exception) {
                }
                return old.copy(memoryId = memoryId)
            }
            return old
        }
        val r = MemoryRelation(
            id = Ids.newId(), owner = owner, fromEntity = fromEntity, relation = rel, toEntity = toEntity,
            label = label.trim().take(20), status = "ACTIVE", validFrom = from, validUntil = 0,
            sourceMsgId = sourceMsgId, evidenceType = evidenceType, confidence = confidence,
            memoryId = memoryId,
        )
        return try {
            db().insert("memory_relations", null, ContentValues().apply {
                put("id", r.id); put("owner", owner); put("owner_pending", if (pending) 1 else 0)
                put("from_entity", fromEntity); put("relation", rel); put("to_entity", toEntity)
                put("label", r.label); put("status", "ACTIVE"); put("valid_from", from); put("valid_until", 0)
                put("source_msg_id", sourceMsgId); put("evidence_type", evidenceType)
                put("confidence", confidence.coerceIn(0f, 1f)); put("memory_id", memoryId)
                put("created_at", now); put("updated_at", now); put("version", 1)
            })
            Log.i(TAG, "MREL_ADD rel=$rel label_len=${label.length} evidence=$evidenceType")
            r
        } catch (_: Exception) {
            null
        }
    }

    fun endRelation(id: String, at: Long, status: String = "ENDED"): Boolean = try {
        val now = System.currentTimeMillis()
        val n = db().update("memory_relations", ContentValues().apply {
            put("status", status); put("valid_until", if (at > 0) at else now)
            put("updated_at", now); put("version", 1)
        }, "id=? AND status='ACTIVE'", arrayOf(id))
        // version 用 SQL 自增更准确
        if (n > 0) {
            try {
                db().execSQL("UPDATE memory_relations SET version=version+1 WHERE id=?", arrayOf(id))
            } catch (_: Exception) {
            }
        }
        n > 0
    } catch (_: Exception) {
        false
    }

    /** 排他关系组（伴侣类）新增时结束同一 from 实体下其他 ACTIVE 关系，保留历史。 */
    fun endExclusiveRelations(fromEntity: String, newRelation: String, keepRelationId: String?, at: Long): List<MemoryRelation> {
        val group = exclusiveGroupOf(newRelation) ?: return emptyList()
        val out = ArrayList<MemoryRelation>()
        for (r in relationsFrom(fromEntity)) {
            if (r.id == keepRelationId) continue
            if (exclusiveGroupOf(r.relation) == group) {
                if (endRelation(r.id, at)) out.add(r)
            }
        }
        return out
    }

    // ---------------- 实体合并与恢复 ----------------

    fun mergeEntities(fromId: String, toId: String, owner: String, pending: Boolean): JSONObject? {
        if (fromId == toId || fromId.isEmpty() || toId.isEmpty()) return null
        val from = entityByIdRaw(fromId) ?: return null
        val to = entityByIdRaw(toId) ?: return null
        if (from.status != "ACTIVE" || to.status != "ACTIVE") return null
        val now = System.currentTimeMillis()
        val movedMemories = ArrayList<String>()
        val movedAliases = ArrayList<String>()
        val movedRelations = ArrayList<String>()
        try {
            db().rawQuery("SELECT id FROM memories WHERE subject_ref=? OR object_ref=?", arrayOf(fromId, fromId)).use { c ->
                while (c.moveToNext()) movedMemories.add(c.getString(0))
            }
            db().rawQuery("SELECT id FROM memory_entity_aliases WHERE entity_id=?", arrayOf(fromId)).use { c ->
                while (c.moveToNext()) movedAliases.add(c.getString(0))
            }
            db().rawQuery("SELECT id FROM memory_relations WHERE from_entity=? OR to_entity=?", arrayOf(fromId, fromId)).use { c ->
                while (c.moveToNext()) movedRelations.add(c.getString(0))
            }
            val mergeId = Ids.newId()
            db().beginTransaction()
            try {
                db().execSQL("UPDATE memories SET subject_ref=? WHERE subject_ref=?", arrayOf(toId, fromId))
                db().execSQL("UPDATE memories SET object_ref=? WHERE object_ref=?", arrayOf(toId, fromId))
                db().execSQL("UPDATE memory_entity_aliases SET entity_id=? WHERE entity_id=?", arrayOf(toId, fromId))
                db().execSQL("UPDATE memory_relations SET from_entity=? WHERE from_entity=?", arrayOf(toId, fromId))
                db().execSQL("UPDATE memory_relations SET to_entity=? WHERE to_entity=?", arrayOf(toId, fromId))
                db().update("memory_entities", ContentValues().apply {
                    put("status", "MERGED"); put("merged_into", toId); put("updated_at", now); put("version", from.version + 1)
                }, "id=?", arrayOf(fromId))
                db().insert("memory_entity_merges", null, ContentValues().apply {
                    put("id", mergeId); put("owner", owner)
                    put("from_entity", fromId); put("to_entity", toId)
                    put("moved_memory_ids", movedMemories.joinToString(","))
                    put("moved_alias_ids", movedAliases.joinToString(","))
                    put("moved_relation_ids", movedRelations.joinToString(","))
                    put("created_at", now); put("reverted_at", 0)
                })
                db().setTransactionSuccessful()
            } finally {
                db().endTransaction()
            }
            addAlias(toId, from.name, "NAME", to.owner, false, "")
            Log.i(TAG, "MENT_MERGE memories=${movedMemories.size} aliases=${movedAliases.size} relations=${movedRelations.size}")
            return JSONObject().put("ok", true).put("merge_id", mergeId)
                .put("moved_memories", movedMemories.size).put("moved_aliases", movedAliases.size)
                .put("moved_relations", movedRelations.size)
        } catch (e: Exception) {
            Log.w(TAG, "MENT_MERGE_FAIL ${e.javaClass.simpleName}")
            return null
        }
    }

    fun restoreMerge(mergeId: String): Boolean {
        return try {
            restoreMergeInner(mergeId)
        } catch (e: Exception) {
            Log.w(TAG, "MENT_RESTORE_FAIL ${e.javaClass.simpleName}")
            false
        }
    }

    private fun restoreMergeInner(mergeId: String): Boolean {
        val row = arrayOfNulls<String>(5)
        db().rawQuery(
            "SELECT from_entity,to_entity,moved_memory_ids,moved_alias_ids,moved_relation_ids FROM memory_entity_merges WHERE id=? AND reverted_at=0",
            arrayOf(mergeId),
        ).use { c ->
            if (c.moveToNext()) for (i in 0 until 5) row[i] = c.getString(i)
        }
        val fromId = row[0]
        if (fromId.isNullOrBlank()) return false
        val memIds = row[2].orEmpty().split(",").filter { it.isNotBlank() }
        val aliasIds = row[3].orEmpty().split(",").filter { it.isNotBlank() }
        val relIds = row[4].orEmpty().split(",").filter { it.isNotBlank() }
        val now = System.currentTimeMillis()
        db().beginTransaction()
        try {
            for (id in memIds) {
                db().execSQL("UPDATE memories SET subject_ref=? WHERE id=? AND subject_ref=?", arrayOf(fromId, id, row[1] ?: ""))
            }
            for (id in memIds) {
                db().execSQL("UPDATE memories SET object_ref=? WHERE id=? AND object_ref=?", arrayOf(fromId, id, row[1] ?: ""))
            }
            for (id in aliasIds) db().execSQL("UPDATE memory_entity_aliases SET entity_id=? WHERE id=?", arrayOf(fromId, id))
            for (id in relIds) db().execSQL("UPDATE memory_relations SET from_entity=? WHERE id=? AND from_entity=?", arrayOf(fromId, id, row[1] ?: ""))
            for (id in relIds) db().execSQL("UPDATE memory_relations SET to_entity=? WHERE id=? AND to_entity=?", arrayOf(fromId, id, row[1] ?: ""))
            db().update("memory_entities", ContentValues().apply {
                put("status", "ACTIVE"); put("merged_into", ""); put("updated_at", now)
            }, "id=?", arrayOf(fromId))
            db().update("memory_entity_merges", ContentValues().apply { put("reverted_at", now) }, "id=?", arrayOf(mergeId))
            db().setTransactionSuccessful()
        } finally {
            db().endTransaction()
        }
        Log.i(TAG, "MENT_MERGE_RESTORE memories=${memIds.size}")
        return true
    }

    fun recentMerges(limit: Int = 10): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        try {
            db().rawQuery(
                "SELECT id,from_entity,to_entity,moved_memory_ids,created_at,reverted_at FROM memory_entity_merges ORDER BY created_at DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) out.add(
                    JSONObject().put("id", c.getString(0)).put("from_entity", c.getString(1))
                        .put("to_entity", c.getString(2)).put("moved_memories", c.getString(3).orEmpty().split(",").count { it.isNotBlank() })
                        .put("created_at", c.getLong(4)).put("reverted_at", c.getLong(5))
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    // ---------------- 历史版本 ----------------

    fun recordVersion(m: Memory, op: String, sourceMsgId: String = "", validUntilOverride: Long = 0L) {
        try {
            val now = System.currentTimeMillis()
            db().insert("memory_versions", null, ContentValues().apply {
                put("id", Ids.newId()); put("memory_id", m.id); put("version", m.version)
                put("op", op); put("content", m.content); put("subject_ref", m.subjectRef)
                put("predicate", m.predicate); put("object_ref", m.objectRef)
                put("valid_from", m.validFrom); put("valid_until", if (validUntilOverride > 0) validUntilOverride else m.validUntil)
                put("evidence_type", m.evidenceType); put("source_msg_id", sourceMsgId)
                put("created_at", now)
            })
        } catch (_: Exception) {
        }
    }

    fun versionsOf(memoryId: String, limit: Int = 30): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        try {
            db().rawQuery(
                "SELECT version,op,content,subject_ref,predicate,object_ref,valid_from,valid_until,evidence_type,source_msg_id,created_at " +
                    "FROM memory_versions WHERE memory_id=? ORDER BY created_at ASC LIMIT ?",
                arrayOf(memoryId, limit.toString()),
            ).use { c ->
                while (c.moveToNext()) out.add(
                    JSONObject().put("version", c.getInt(0)).put("op", c.getString(1)).put("content", c.getString(2))
                        .put("subject_ref", c.getString(3)).put("predicate", c.getString(4))
                        .put("object_ref", c.getString(5)).put("valid_from", c.getLong(6))
                        .put("valid_until", c.getLong(7)).put("evidence_type", c.getString(8))
                        .put("source_msg_id", c.getString(9)).put("created_at", c.getLong(10))
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    // ---------------- 推论（未确认，不作为事实） ----------------

    fun addInference(
        owner: String, pending: Boolean, subjectRef: String, predicate: String, objectRef: String,
        text: String, basisIds: String, confidence: Float, sourceMsgId: String,
    ): String? {
        val t = text.trim().take(200)
        if (t.length < 3) return null
        return try {
            val exists = db().rawQuery(
                "SELECT id FROM memory_inferences WHERE owner=? AND owner_pending=? AND inference=? AND status='UNCONFIRMED' LIMIT 1",
                arrayOf(owner, if (pending) "1" else "0", t),
            ).use { c -> if (c.moveToNext()) c.getString(0) else null }
            if (exists != null) return exists
            val id = Ids.newId()
            val now = System.currentTimeMillis()
            db().insert("memory_inferences", null, ContentValues().apply {
                put("id", id); put("owner", owner); put("owner_pending", if (pending) 1 else 0)
                put("subject_ref", subjectRef); put("predicate", predicate); put("object_ref", objectRef)
                put("inference", t); put("basis_ids", basisIds.take(400))
                put("confidence", confidence.coerceIn(0f, 1f)); put("status", "UNCONFIRMED")
                put("source_msg_id", sourceMsgId); put("created_at", now); put("updated_at", now)
            })
            Log.i(TAG, "MINF_ADD conf=${confidence}")
            id
        } catch (_: Exception) {
            null
        }
    }

    fun visibleInferences(limit: Int = 10): List<MemoryInference> {
        val out = ArrayList<MemoryInference>()
        try {
            val (clause, args) = scopeClause()
            db().rawQuery(
                "SELECT id,owner,subject_ref,predicate,object_ref,inference,basis_ids,confidence,status,source_msg_id,created_at " +
                    "FROM memory_inferences WHERE status='UNCONFIRMED' AND $clause ORDER BY confidence DESC, created_at DESC LIMIT ?",
                (args + limit.toString()).toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) out.add(
                    MemoryInference(
                        id = c.getString(0), owner = c.getString(1) ?: "", subjectRef = c.getString(2) ?: "",
                        predicate = c.getString(3) ?: "", objectRef = c.getString(4) ?: "", inference = c.getString(5) ?: "",
                        basisIds = c.getString(6) ?: "", confidence = c.getFloat(7), status = c.getString(8) ?: "UNCONFIRMED",
                        sourceMsgId = c.getString(9) ?: "", createdAt = c.getLong(10),
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** 用户明确陈述/确认后，把内容一致的未确认推论标记为 CONFIRMED（推论本身从不作为证据）。 */
    fun confirmInferences(owner: String, pending: Boolean, text: String, sourceMsgId: String): Int {
        val t = text.trim()
        if (t.length < 3) return 0
        return try {
            val now = System.currentTimeMillis()
            val n = db().update(
                "memory_inferences",
                ContentValues().apply { put("status", "CONFIRMED"); put("updated_at", now) },
                "owner=? AND owner_pending=? AND status='UNCONFIRMED' AND (inference=? OR ? LIKE '%' || SUBSTR(inference,1,8) || '%')",
                arrayOf(owner, if (pending) "1" else "0", t, t),
            )
            if (n > 0) Log.i(TAG, "MINF_CONFIRMED count=$n")
            n
        } catch (_: Exception) {
            0
        }
    }

    fun dismissInference(id: String): Boolean = try {
        db().update("memory_inferences", ContentValues().apply { put("status", "DISMISSED"); put("updated_at", System.currentTimeMillis()) }, "id=?", arrayOf(id)) > 0
    } catch (_: Exception) {
        false
    }

    // ---------------- 上下文/提示词片段 ----------------

    fun promptEntitiesBlock(limit: Int = 14): String {
        val entities = visibleEntities(limit = 100).filter { !it.id.startsWith("self:") }.take(limit)
        if (entities.isEmpty()) return ""
        val sb = StringBuilder("已知实体（只能用这些真实 id，不能编造 id）：\n")
        for (e in entities) {
            val aliases = aliases(e.id).map { it.alias }.filter { it != e.name }.distinct().take(4)
            sb.append("- id=").append(e.id).append(" | ").append(e.kind).append(" | ").append(e.name)
            if (aliases.isNotEmpty()) sb.append(" | 别名=").append(aliases.joinToString("/"))
            sb.append('\n')
        }
        return sb.toString()
    }

    fun promptRelationsBlock(limit: Int = 24): String {
        val rels = visibleRelations(includeEnded = false, limit = 100).take(limit)
        if (rels.isEmpty()) return ""
        val names = HashMap<String, String>()
        for (e in visibleEntities(limit = 200)) names[e.id] = e.name
        val sb = StringBuilder("当前关系（ACTIVE；历史关系会单独保留，不要重复建立）：\n")
        for (r in rels) {
            sb.append("- id=").append(r.id).append(" | ")
                .append(names[r.fromEntity] ?: r.fromEntity).append(" -[").append(r.relation)
                .append("/").append(r.label).append("]-> ").append(names[r.toEntity] ?: r.toEntity)
                .append(" | memory_id=").append(r.memoryId.ifBlank { "-" }).append('\n')
        }
        return sb.toString()
    }

    fun promptInferencesBlock(limit: Int = 6): String {
        val infs = visibleInferences(limit)
        if (infs.isEmpty()) return ""
        val sb = StringBuilder("已有未确认推论（仅供参考，未经用户确认不得当作事实，也不得作为证据反复强化）：\n")
        for (i in infs) sb.append("- id=").append(i.id).append(" | ").append(i.inference.take(80)).append('\n')
        return sb.toString()
    }

    /** 会话上下文注入：当前人物与关系 + 少量未确认推论（明确标注，避免被当作已确认事实）。 */
    fun contextBlock(maxChars: Int = 700): String {
        val sb = StringBuilder()
        val entities = visibleEntities(limit = 200).filter { !it.id.startsWith("self:") }
        val rels = visibleRelations(includeEnded = false, limit = 100)
        val nameOf = HashMap<String, String>()
        for (e in visibleEntities(limit = 300)) nameOf[e.id] = e.name
        if (entities.isNotEmpty() || rels.isNotEmpty()) {
            sb.append("【已知人物与关系（当前）】\n")
            val byEntity = rels.groupBy { it.fromEntity }
            for (e in entities.take(10)) {
                val aliases = aliases(e.id).map { it.alias }.filter { it != e.name }.distinct().take(3)
                sb.append("- ").append(e.name)
                if (aliases.isNotEmpty()) sb.append("（也叫：").append(aliases.joinToString("、")).append("）")
                val rs = byEntity[e.id].orEmpty()
                if (rs.isNotEmpty()) {
                    sb.append("：").append(rs.joinToString("；") {
                        val lbl = it.label.ifBlank { relationLabelZh(it.relation) }
                        "与${nameOf[it.fromEntity] ?: "用户"}是${lbl}关系"
                    })
                }
                sb.append('\n')
            }
            // 只展示与用户相关的其他关系（避免重复自环）
            val other = rels.filter { r -> entities.none { it.id == r.fromEntity } }.take(6)
            for (r in other) {
                sb.append("- ").append(nameOf[r.fromEntity] ?: r.fromEntity).append(" 的")
                    .append(r.label.ifBlank { relationLabelZh(r.relation) }).append("是 ")
                    .append(nameOf[r.toEntity] ?: r.toEntity).append('\n')
            }
        }
        val infs = visibleInferences(3)
        if (infs.isNotEmpty()) {
            sb.append("【朵朵的推测（未经用户确认，仅可作为关心/询问的线索，不能当成事实）】\n")
            for (i in infs) sb.append("- ").append(i.inference.take(70)).append('\n')
        }
        if (sb.isEmpty()) return ""
        return sb.toString().take(maxChars)
    }

    // ---------------- 查询解析（关系/历史/别名/两跳） ----------------

    data class QueryEntities(
        val currentTargets: List<MemoryEntity> = emptyList(),
        val historyTargets: List<MemoryEntity> = emptyList(),
        val mentioned: List<MemoryEntity> = emptyList(),
        val oneHop: List<MemoryEntity> = emptyList(),
        val historical: Boolean = false,
        val relationLabelMatched: String = "",
    )

    /**
     * 从自然语言查询解析目标实体：
     * - 当前关系：如“我老婆/我女朋友” → 对应 ACTIVE 关系的对象实体；
     * - 历史关系：如“以前的女朋友/前女友/之前的老婆” → 已结束关系对应的对象实体；
     * - 别名/名称：直接匹配实体；
     * - 一跳：目标实体的其他关系对象（用于“我老婆的妈妈”等关联查询）。
     */
    fun resolveQuery(queryRaw: String): QueryEntities {
        val q = queryRaw.trim()
        if (q.isEmpty()) return QueryEntities()
        val historical = HISTORY_MARKERS.any { q.contains(it) }
        val selfIds = LinkedHashSet<String>()
        for (e in visibleEntities(limit = 200)) if (e.id.startsWith("self:")) selfIds.add(e.id)
        val relsAll = visibleRelations(includeEnded = true, limit = 400)
        val current = LinkedHashMap<String, MemoryEntity>()
        val history = LinkedHashMap<String, MemoryEntity>()
        var labelMatched = ""

        // 1) 关系称谓匹配（含“前女友/前妻”等历史表达）
        for ((label, code) in RELATION_LABELS) {
            if (!q.contains(label)) continue
            val isHistoryTerm = label.startsWith("前")
            val wantHistory = historical || isHistoryTerm
            val codeNorm = normalizeRelation(code)
            for (r in relsAll) {
                if (r.relation != codeNorm) continue
                if (r.fromEntity !in selfIds && !q.contains(label)) continue
                val target = entityById(r.toEntity) ?: continue
                if (r.status == "ACTIVE" && !isHistoryTerm) {
                    current[target.id] = target
                    labelMatched = label
                } else if (wantHistory) {
                    history[target.id] = target
                    labelMatched = label
                }
            }
            if (current.isNotEmpty() || history.isNotEmpty()) break
        }
        // 2) 实体名称/别名提及
        val mentioned = LinkedHashMap<String, MemoryEntity>()
        for (e in visibleEntities(limit = 300)) {
            if (e.id.startsWith("self:")) continue
            if (e.name.length >= 2 && q.contains(e.name)) {
                mentioned[e.id] = e
                continue
            }
            if (aliases(e.id).any { it.status == "ACTIVE" && it.alias.length >= 2 && q.contains(it.alias) }) {
                mentioned[e.id] = e
            }
        }
        // 3) 一跳关联
        val oneHop = LinkedHashMap<String, MemoryEntity>()
        val seeds = (current.values + mentioned.values).map { it.id }.toSet()
        for (r in relsAll) {
            if (r.status != "ACTIVE") continue
            if (r.toEntity in seeds) {
                entityById(r.fromEntity)?.takeIf { !it.id.startsWith("self:") && it.id !in seeds }?.let { oneHop[it.id] = it }
            }
            if (r.fromEntity in seeds) {
                entityById(r.toEntity)?.takeIf { !it.id.startsWith("self:") && it.id !in seeds }?.let { oneHop[it.id] = it }
            }
        }
        return QueryEntities(
            currentTargets = current.values.toList(),
            historyTargets = history.values.toList(),
            mentioned = mentioned.values.toList(),
            oneHop = oneHop.values.toList(),
            historical = historical,
            relationLabelMatched = labelMatched,
        )
    }

    companion object {
        private const val TAG = "DeskPetVoice"

        private val PRONOUNS = setOf("她", "他", "它", "TA", "ta", "Ta", "对方", "那个人", "这人", "某人", "他们", "她们")

        /** 说话人本人 / 用户本人的指代（模型有时会用说话人标签而非 SELF）。 */
        private val SELF_ALIASES = setOf("SELF", "self", "用户", "我", "本人", "自己", "主人", "用户本人")

        private fun isSelfAlias(ref: String, owner: String): Boolean {
            if (ref in SELF_ALIASES || ref.equals("SELF", true)) return true
            // 说话人角色标签：只有与自己身份一致时才映射为本人，避免把对方角色误当自己
            if (ref == "男主人" || ref == "男主") return owner != "owner_female"
            if (ref == "女主人" || ref == "女主") return owner != "owner_male"
            return false
        }

        private val HISTORY_MARKERS = listOf("以前", "之前", "曾经", "过去", "原来", "当时", "那时候", "前任", "前女友", "前男友", "前妻", "前夫")

        /** 通用关系词汇 → 归一化关系码（仅词汇归一，不代表场景规则）。 */
        val RELATION_LABELS: LinkedHashMap<String, String> = linkedMapOf(
            "前女友" to "GIRLFRIEND", "前男友" to "BOYFRIEND", "前妻" to "SPOUSE", "前夫" to "SPOUSE",
            "女朋友" to "GIRLFRIEND", "女友" to "GIRLFRIEND", "男朋友" to "BOYFRIEND", "男友" to "BOYFRIEND",
            "老婆" to "SPOUSE", "妻子" to "SPOUSE", "爱人" to "SPOUSE", "媳妇" to "SPOUSE", "太太" to "SPOUSE",
            "老公" to "SPOUSE", "丈夫" to "SPOUSE",
            "同事" to "COLLEAGUE", "老板" to "BOSS", "领导" to "BOSS",
            "闺蜜" to "FRIEND", "朋友" to "FRIEND", "好友" to "FRIEND",
            "室友" to "ROOMMATE",
            "妈妈" to "MOTHER", "母亲" to "MOTHER", "妈" to "MOTHER",
            "爸爸" to "FATHER", "父亲" to "FATHER", "爸" to "FATHER",
            "儿子" to "SON", "女儿" to "DAUGHTER",
            "哥哥" to "BROTHER", "弟弟" to "BROTHER", "姐妹" to "SISTER", "姐姐" to "SISTER", "妹妹" to "SISTER",
            "爷爷" to "GRANDFATHER", "姥爷" to "GRANDFATHER", "奶奶" to "GRANDMOTHER", "姥姥" to "GRANDMOTHER",
            "宠物" to "PET", "猫" to "PET", "狗" to "PET",
        )

        private val KNOWN_CODES = setOf(
            "GIRLFRIEND", "BOYFRIEND", "SPOUSE", "COLLEAGUE", "BOSS", "FRIEND", "ROOMMATE",
            "MOTHER", "FATHER", "SON", "DAUGHTER", "BROTHER", "SISTER", "GRANDFATHER", "GRANDMOTHER",
            "PET", "EMPLOYER", "MEMBER", "OWNS", "LOCATED_AT",
        )

        private val EXCLUSIVE_GROUPS = mapOf(
            "GIRLFRIEND" to "PARTNER", "BOYFRIEND" to "PARTNER", "SPOUSE" to "PARTNER",
        )

        fun normalizeRelation(raw: String): String {
            val t = raw.trim()
            if (t.isEmpty()) return ""
            val up = t.uppercase().replace('-', '_').replace(' ', '_')
            if (up in KNOWN_CODES) return up
            for ((label, code) in RELATION_LABELS) {
                if (t == label || t.contains(label)) return normalizeRelation(code)
            }
            val ascii = up.filter { it in 'A'..'Z' || it == '_' }
            return ascii.take(30)
        }

        fun exclusiveGroupOf(code: String): String? = EXCLUSIVE_GROUPS[normalizeRelation(code)]

        /** 是否人物/宠物等实体间关系码（用于把模型误分类为 ADD 的关系事实路由到 LINK）。 */
        fun isEntityRelation(raw: String): Boolean = normalizeRelation(raw) in RELATION_CODES

        private val RELATION_CODES = setOf(
            "GIRLFRIEND", "BOYFRIEND", "SPOUSE", "COLLEAGUE", "BOSS", "FRIEND", "ROOMMATE",
            "MOTHER", "FATHER", "SON", "DAUGHTER", "BROTHER", "SISTER", "GRANDFATHER", "GRANDMOTHER", "PET",
        )

        fun relationLabelZh(code: String): String = when (normalizeRelation(code)) {
            "GIRLFRIEND" -> "女朋友"
            "BOYFRIEND" -> "男朋友"
            "SPOUSE" -> "伴侣"
            "COLLEAGUE" -> "同事"
            "BOSS" -> "老板"
            "FRIEND" -> "朋友"
            "ROOMMATE" -> "室友"
            "MOTHER" -> "妈妈"
            "FATHER" -> "爸爸"
            "SON" -> "儿子"
            "DAUGHTER" -> "女儿"
            "BROTHER" -> "兄弟"
            "SISTER" -> "姐妹"
            "GRANDFATHER" -> "爷爷"
            "GRANDMOTHER" -> "奶奶"
            "PET" -> "宠物"
            "EMPLOYER" -> "工作单位"
            else -> "相关"
        }

        fun evidenceLabel(type: String): String = when (type) {
            EvidenceTypes.USER_STATED -> "用户陈述"
            EvidenceTypes.USER_CONFIRMED -> "用户确认"
            EvidenceTypes.OBSERVED -> "系统观察"
            EvidenceTypes.INFERRED -> "模型推论"
            else -> "未确认"
        }

        fun formatDay(ms: Long): String = try {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(ms))
        } catch (_: Exception) {
            ""
        }
    }
}
