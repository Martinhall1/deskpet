package com.deskpet.eyes.core.memory

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.domain.EvidenceTypes
import com.deskpet.eyes.core.domain.Memory
import com.deskpet.eyes.core.domain.MemoryScope
import com.deskpet.eyes.core.domain.MemoryStatus
import com.deskpet.eyes.core.domain.MemoryType
import com.deskpet.eyes.core.event.EventBus
import com.deskpet.eyes.core.household.MemoryScopeContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Phase 6.4 统一记忆决策写入器（决策 v2）。
 *
 * 分工：模型只负责理解与建议；本类负责
 * - 来源消息校验（只接受真实用户消息 id，拒绝模型编造 id）；
 * - 身份与归属绑定（按来源消息声纹逐条绑定；多人共同信息 → 家庭共享；未知说话人 → 待归属）；
 * - 实体解析/创建/关系演變、时间有效性、历史版本、推论隔离；
 * - 画像/向量索引/检索缓存同步；
 * - 每条决策返回独立结果（供整理器按消息映射处理状态，避免 R5 批次成功=每条成功）。
 */
class MemoryDecisionWriter(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val repos = SqliteRepositories.get(appCtx)
    private val memory = MemoryManager(appCtx)
    private val store = MemoryEntityStore(appCtx)
    private val db get() = DeskPetDb.get(appCtx).writableDatabase

    private data class OwnerBinding(val owner: String, val pending: Boolean, val shared: Boolean = false)

    private data class OwnerInfo(val owner: String, val pending: Boolean, val status: String)

    private val sensitive = Regex("(密码|验证码|银行卡|信用卡|身份证|api\\s?key|apikey|密钥|口令|支付密码)", RegexOption.IGNORE_CASE)

    /** 事务提交后才执行的副作用（向量索引/检索缓存/最近变更），避免后台线程读到未提交状态。 */
    private val deferredEffects = ThreadLocal<MutableList<() -> Unit>?>()

    private fun afterCommit(block: () -> Unit) {
        val list = deferredEffects.get()
        if (list != null) list.add(block) else block()
    }

    private fun changeAfterCommit(op: String, content: String, id: String) {
        afterCommit { memory.recordChange(op, content, id) }
    }

    fun apply(
        decisions: JSONArray,
        defaultSourceRef: String = "",
        origin: String = "cloud",
        defaultOwner: String? = null,
        allowedMessageIds: Set<String>? = null,
        autoEvents: Boolean = true,
    ): JSONObject {
        if (!memory.isMemoryAllowed()) return JSONObject().put("ok", false).put("error", "memory_disabled")
        val counts = JSONObject()
            .put("ok", true).put("created", 0).put("updated", 0).put("forgotten", 0)
            .put("skipped", 0).put("pending", 0).put("failed", 0).put("inferred", 0)
            .put("merged", 0).put("linked", 0)
        val results = JSONArray()
        val tombstones = try { memory.tombstoneTerms() } catch (_: Exception) { emptyList() }
        val engine = try { MemoryDecisionEngine.get(appCtx) } catch (_: Exception) { null }
        val auditList = ArrayList<MemoryDecision>()
        for (i in 0 until decisions.length()) {
            val obj = decisions.optJSONObject(i) ?: continue
            val d = MemoryDecision.fromJson(obj, defaultSourceRef)
            if (d == null) {
                results.put(JSONObject().put("index", i).put("status", "rejected").put("ok", false).put("error", "invalid_decision"))
                counts.put("failed", counts.optInt("failed") + 1)
                continue
            }
            auditList.add(d)
            val res = try {
                applyOne(i, d, defaultSourceRef, origin, defaultOwner, allowedMessageIds, tombstones, engine, autoEvents)
            } catch (e: Exception) {
                Log.w(TAG, "MEM_APPLY_FAIL action=${d.action} err=${e.javaClass.simpleName}")
                JSONObject().put("index", i).put("action", d.action).put("status", "failed").put("ok", false)
                    .put("error", e.javaClass.simpleName)
            }
            results.put(res)
            when (res.optString("status")) {
                "created", "revived" -> counts.put("created", counts.optInt("created") + 1)
                "updated", "superseded", "ended", "resolved" -> counts.put("updated", counts.optInt("updated") + 1)
                "merged" -> { counts.put("merged", counts.optInt("merged") + 1); counts.put("updated", counts.optInt("updated") + 1) }
                "linked" -> { counts.put("linked", counts.optInt("linked") + 1); counts.put("created", counts.optInt("created") + 1) }
                "forgotten" -> counts.put("forgotten", counts.optInt("forgotten") + res.optInt("forgotten_count", 1))
                "inferred" -> counts.put("inferred", counts.optInt("inferred") + 1)
                "pending", "ambiguous" -> counts.put("pending", counts.optInt("pending") + 1)
                "skipped", "duplicate" -> counts.put("skipped", counts.optInt("skipped") + 1)
                else -> counts.put("failed", counts.optInt("failed") + 1)
            }
        }
        counts.put("results", results)
        try {
            if (engine != null && auditList.isNotEmpty()) engine.audit(defaultSourceRef, defaultOwner ?: "", origin, "APPLIED", auditList, 0)
        } catch (_: Exception) {
        }
        Log.i(
            TAG,
            "MEM_DECISIONS origin=$origin n=${decisions.length()} created=${counts.optInt("created")} " +
                "updated=${counts.optInt("updated")} forgotten=${counts.optInt("forgotten")} " +
                "skipped=${counts.optInt("skipped")} pending=${counts.optInt("pending")} failed=${counts.optInt("failed")} " +
                "inferred=${counts.optInt("inferred")} linked=${counts.optInt("linked")} merged=${counts.optInt("merged")}",
        )
        if (counts.optInt("created") + counts.optInt("updated") + counts.optInt("merged") + counts.optInt("linked") > 0) {
            try {
                com.deskpet.eyes.core.agent.AgentRuntime.get(appCtx).notify("memory_changed")
            } catch (_: Exception) {
            }
        }
        return counts
    }

    // ---------------- 单条决策 ----------------

    private fun applyOne(
        idx: Int, d: MemoryDecision, defaultSourceRef: String, origin: String, defaultOwner: String?,
        allowedMessageIds: Set<String>?, tombstones: List<String>, engine: MemoryDecisionEngine?, autoEvents: Boolean = true,
    ): JSONObject {
        val base = JSONObject().put("index", idx).put("action", d.action).put("category", d.category)
        if (d.action == "SKIP") return base.put("status", "skipped").put("ok", true).put("written", false)
        val srcs = validateSources(d, defaultSourceRef, origin, allowedMessageIds)
        val b = bindOwner(srcs, defaultOwner, sharedPreferred = d.shared)
        base.put("owner", b.owner).put("owner_pending", b.pending).put("shared", b.shared)
            .put("source_msg_ids", JSONArray(srcs))
        val src = srcs.firstOrNull() ?: defaultSourceRef
        val rawText = d.value.trim().take(200)
        if (rawText.isNotEmpty() && sensitive.containsMatchIn(rawText)) {
            return base.put("status", "rejected").put("ok", false).put("error", "sensitive")
        }
        if (d.action == "PENDING") {
            if (rawText.isNotBlank() && engine != null) {
                engine.storeCandidate(src.ifBlank { "pending-${System.nanoTime()}" }, b.owner, d.copy(action = "PENDING"), status = "PENDING")
            }
            return base.put("status", "pending").put("ok", true).put("written", false)
        }
        if (d.action in MUTATING && srcs.isEmpty() && origin == "cloud") {
            return base.put("status", "rejected").put("ok", false).put("error", "invalid_source")
        }
        if (rawText.isNotEmpty() && memory.containsTombstone(rawText, tombstones)) {
            return base.put("status", "skipped").put("ok", true).put("written", false).put("error", "tombstone")
        }
        return MemoryScopeContext.withScopedOwner(b.owner) {
            val run = {
                when (d.action) {
                    "ADD" -> handleAdd(base, d, b, src, tombstones, engine, autoEvents)
                    "UPDATE" -> handleUpdate(base, d, b, src, tombstones, engine, supersedeMode = false, autoEvents = autoEvents)
                    "SUPERSEDE" -> handleUpdate(base, d, b, src, tombstones, engine, supersedeMode = true, autoEvents = autoEvents)
                    "LINK" -> handleLink(base, d, b, src, tombstones, engine)
                    "MERGE" -> handleMerge(base, d, b, src)
                    "RESOLVE" -> handleResolve(base, d, b, src, autoEvents)
                    "FORGET" -> handleForget(base, d, b, src)
                    else -> base.put("status", "skipped").put("ok", true).put("written", false)
                }
            }
            if (d.action !in MUTATING) {
                run()
            } else {
                // Phase 6.5.1：每条写决策在单个 SQLite 事务内完成事实/画像/关系/别名/版本/来源更新，
                // 任一步异常整体回滚，避免进程退出或异常造成部分成功；副作用在提交后执行。
                val ddb = db
                val ownTx = !ddb.inTransaction()
                val effects = ArrayList<() -> Unit>()
                deferredEffects.set(effects)
                val res: JSONObject
                try {
                    if (ownTx) ddb.beginTransaction()
                    res = run()
                    if (ownTx) ddb.setTransactionSuccessful()
                } finally {
                    if (ownTx) try { ddb.endTransaction() } catch (_: Exception) {}
                    deferredEffects.set(null)
                }
                for (e in effects) try { e() } catch (_: Exception) {}
                res
            }
        }
    }

    // ---------------- 来源与归属 ----------------

    /** 只接受真实存在且角色为 user 的消息 id；云端决策必须引用真实消息 id，严禁编造。 */
    private fun validateSources(d: MemoryDecision, defaultSourceRef: String, origin: String, allowed: Set<String>?): List<String> {
        val out = LinkedHashSet<String>()
        for (s in d.effectiveSources()) {
            if (s.isBlank()) continue
            if (isRealUserMessage(s)) { out.add(s); continue }
            if (origin == "cloud") continue
            if (allowed?.contains(s) == true || s == defaultSourceRef || origin == "test" || origin == "user" || origin == "direct" || origin == "local") {
                out.add(s)
            }
        }
        if (out.isEmpty() && origin != "cloud" && defaultSourceRef.isNotBlank()) out.add(defaultSourceRef)
        return out.toList()
    }

    private fun isRealUserMessage(uuid: String): Boolean = try {
        db.rawQuery("SELECT role FROM messages WHERE uuid=? AND deleted_at IS NULL LIMIT 1", arrayOf(uuid)).use { c ->
            c.moveToFirst() && (c.getString(0) ?: "") == "user"
        }
    } catch (_: Exception) {
        false
    }

    private fun isRealMessage(uuid: String): Boolean = try {
        db.rawQuery("SELECT 1 FROM messages WHERE uuid=? AND deleted_at IS NULL LIMIT 1", arrayOf(uuid)).use { it.moveToFirst() }
    } catch (_: Exception) {
        false
    }

    private fun speakerOfMessage(uuid: String): String = try {
        db.rawQuery("SELECT speaker FROM messages WHERE uuid=? LIMIT 1", arrayOf(uuid)).use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() && it != "unknown" } ?: "" else ""
        }
    } catch (_: Exception) {
        ""
    }

    /**
     * 身份绑定（Review R2/R5/R6）：
     * - 决策引用的真实消息说话人唯一且都已知 → 该成员个人；
     * - 引用了未知说话人的真实消息（即使批次里其他人已知）→ 待归属，绝不沿用他人身份；
     * - 多名成员共同的消息 → 家庭共享；
     * - 合成/调试来源 → 使用调用方显式传入的身份（空白则待归属）。
     */
    private fun bindOwner(srcs: List<String>, defaultOwner: String?, sharedPreferred: Boolean = false): OwnerBinding {
        val real = srcs.filter { isRealMessage(it) }
        if (real.isNotEmpty()) {
            val speakers = real.map { speakerOfMessage(it) }
            val known = speakers.filter { it.isNotBlank() }.distinct()
            if (known.size > 1) return OwnerBinding("", false, true)
            if (known.size == 1) {
                val hasUnknown = speakers.any { it.isBlank() }
                // Phase 9.8.1 P0-5：家庭公共事实即使能确认是某位成员所说，也保留其主体归属(owner)
                // 同时标记共享（visibility=HOUSEHOLD_SHARED），家庭成员与 UNKNOWN 均可召回
                return if (sharedPreferred) OwnerBinding(known[0], false, true)
                else if (hasUnknown) OwnerBinding("", true, false) else OwnerBinding(known[0], false, false)
            }
            return if (sharedPreferred) OwnerBinding("", false, true) else OwnerBinding("", true, false)
        }
        val o = defaultOwner?.trim().orEmpty()
        return when {
            sharedPreferred && o.isNotBlank() -> OwnerBinding(o, false, true)
            sharedPreferred -> OwnerBinding("", false, true)
            o.isNotBlank() -> OwnerBinding(o, false, false)
            else -> OwnerBinding("", true, false)
        }
    }

    private fun ownerInfo(memoryId: String): OwnerInfo? = try {
        db.rawQuery("SELECT owner,owner_pending,status FROM memories WHERE id=?", arrayOf(memoryId)).use { c ->
            if (c.moveToFirst()) OwnerInfo(c.getString(0) ?: "", c.getInt(1) != 0, c.getString(2) ?: "ACTIVE") else null
        }
    } catch (_: Exception) {
        null
    }

    private fun ownerAllowed(info: OwnerInfo, b: OwnerBinding): Boolean {
        return when {
            b.pending -> info.owner == "" && info.pending
            // Phase 9.8.1：共享记忆（含已知主体归属+SHARED 可见性的家庭公共事实）允许任何非待归属身份更新
            b.shared -> !info.pending
            else -> (info.owner == b.owner && !info.pending) || (info.owner == "" && !info.pending)
        }
    }

    private fun pendingWrite(b: OwnerBinding): Boolean = b.pending || (b.owner.isBlank() && !b.shared)

    /** 待归属身份作用域：只能操作与自己来源消息绑定的记忆。 */
    private fun memoryHasSource(memoryId: String, src: String): Boolean = try {
        if (memoryId.isBlank() || src.isBlank()) false else db.rawQuery(
            "SELECT 1 FROM memory_sources WHERE memory_id=? AND source_ref=? LIMIT 1",
            arrayOf(memoryId, src),
        ).use { it.moveToFirst() }
    } catch (_: Exception) {
        false
    }

    /** 已确认事实/明确纠正写入后：确认一致的推论，并把同一主体+谓词的旧未确认推论标记为失效（明确纠正优先于旧推论）。 */
    private fun confirmAndDismissInferences(content: String, subjectRef: String, predicate: String, b: OwnerBinding, src: String) {
        store.confirmInferences(b.owner, pendingWrite(b), content, src)
        if (predicate.isBlank()) return
        try {
            db.execSQL(
                "UPDATE memory_inferences SET status='DISMISSED', updated_at=? " +
                    "WHERE owner=? AND owner_pending=? AND status='UNCONFIRMED' AND subject_ref=? AND predicate=?",
                arrayOf(System.currentTimeMillis(), b.owner, if (pendingWrite(b)) 1 else 0, subjectRef, predicate),
            )
        } catch (_: Exception) {
        }
    }

    // ---------------- 各动作 ----------------

    private fun handleAdd(
        base: JSONObject, d: MemoryDecision, b: OwnerBinding, src: String, tombstones: List<String>,
        engine: MemoryDecisionEngine?, autoEvents: Boolean = true,
    ): JSONObject {
        // 关系事实统一走 LINK（支持实体/历史关系/排他关系）：
        // 分类为 RELATION，或谓词/称谓本身就是关系码（模型偶尔误用 ADD/PROFILE）
        val effPred = d.effectivePredicate()
        val relationLike = d.category == "RELATION" ||
            MemoryEntityStore.isEntityRelation(effPred) || MemoryEntityStore.isEntityRelation(d.label)
        if (relationLike && (d.objectRef.isNotBlank() || d.label.isNotBlank() || d.effectiveSubjectRef() != "SELF")) {
            return handleLink(base, d.copy(action = "LINK"), b, src, tombstones, engine)
        }
        val content = d.value.trim().take(200)
        if (content.isEmpty()) return base.put("status", "rejected").put("ok", false).put("error", "empty_value")
        val srcTexts = messageTexts(d.effectiveSources())
        // Phase 9.8.1 P0-4：长期偏好必须有用户明确的一般性/长期证据；
        // 单次经历（“今天牛肉面有点咸”）、单次出行方式（“打算坐高铁过去”）或助手建议不得落为 PREFERENCE。
        if (d.category.equals("PREFERENCE", ignoreCase = true)) {
            if (srcTexts.isNotBlank() && !PREFERENCE_EVIDENCE.containsMatchIn(srcTexts)) {
                return base.put("status", "rejected").put("ok", false).put("written", false)
                    .put("error", "preference_not_supported_by_source")
            }
        }
        // Phase 9.8.1 P0-4：地点/交通等具体细节必须能在用户原话中找到依据，
        // 防止助手建议（“西湖/灵隐寺/杭州东站/地铁”）或模型常识补全写成用户计划。
        if (srcTexts.isNotBlank()) {
            for (pm in PLACE_EVIDENCE.findAll(content)) {
                val tok = pm.groupValues[1]
                if (tok in PLACE_GENERIC) continue
                if (!srcTexts.contains(tok)) {
                    return base.put("status", "rejected").put("ok", false).put("written", false)
                        .put("error", "detail_not_supported_by_source")
                }
            }
        }
        val pred = normalizePredicate(d.effectivePredicate(), d.category, d.key, content)
        // 未确认/推论：单独保存为推论，绝不写入已确认事实
        if (!EvidenceTypes.isConfirmed(d.evidenceType)) {
            val id = store.addInference(
                b.owner, pendingWrite(b), d.effectiveSubjectRef(), pred, d.objectRef, content,
                src, d.confidence, src,
            )
            return base.put("status", if (id != null) "inferred" else "failed").put("ok", id != null)
                .put("written", false).put("inference_id", id ?: "")
        }
        val kind = entityKind(d, pred)
        val subj = store.resolveSubject(d.effectiveSubjectRef(), kind, b.owner, pendingWrite(b), src)
        if (subj.entity == null) {
            if (content.isNotBlank() && engine != null) engine.storeCandidate(src, b.owner, d.copy(action = "PENDING"), status = "PENDING")
            return base.put("status", "ambiguous").put("ok", false).put("written", false).put("error", "ambiguous_subject")
        }
        val subject = subj.entity
        // 同名不同人保护（通用）：消息中的名字对应多个实体且没有唯一称谓消歧时，不猜测归属，转待澄清
        if (!subject.id.startsWith("self:") && isAmbiguousReference(d.effectiveSources(), subject)) {
            if (content.isNotBlank() && engine != null) engine.storeCandidate(src, b.owner, d.copy(action = "PENDING"), status = "PENDING")
            return base.put("status", "ambiguous").put("ok", false).put("written", false).put("error", "ambiguous_name_reference")
        }
        val isSelf = subject.id.startsWith("self:")
        val (pk, pv) = if (isSelf) memory.decisionProfile(d.category, d.key.ifBlank { d.predicate }, content) else (null to null)
        // 画像类单值事实必须具有合法的短值形态；描述他人的句子（如“小雨是男主人的女朋友”）不得写成本人画像/事实。
        // 注：employer 等整句事实型单值属性不强制短值校验（仍走单值取代与历史保留）。
        if (isSelf && (d.category == "PROFILE" || d.category == "CORE") && pred in PROFILE_SYNced_PREDICATES && pk == null) {
            return base.put("status", "skipped").put("ok", true).put("written", false).put("error", "invalid_profile_value")
        }
        var predicate = pred
        if (predicate.isBlank() && pk != null) predicate = predicateForProfileKey(pk)

        // 幂等：同一内容已存在
        val existing = repos.memories.findByContent(content)
        if (existing != null) {
            when (existing.status) {
                MemoryStatus.ACTIVE -> {
                    if (src.isNotBlank()) repos.memories.addSource(existing.id, "message", src, content, d.evidenceType, b.owner)
                    store.confirmInferences(b.owner, pendingWrite(b), content, src)
                    return base.put("status", "duplicate").put("ok", true).put("written", true).put("memory_id", existing.id)
                }
                MemoryStatus.DELETED -> {
                    return base.put("status", "skipped").put("ok", true).put("written", false).put("error", "tombstoned_record")
                }
                else -> { /* 已取代/归档的旧内容再次被明确陈述：按新事实写入，旧记录保留历史 */ }
            }
        }
        // 单值属性（姓名/称呼/生日/城市/职业/雇主/位置）：同一主体同一谓词的新值取代旧值，但保留旧记录（valid_until）。
        // 身份待归属(owner='')时不同未知说话人共用暂存主体，不能互相取代/覆盖，各自按来源保留，声纹迟到后再精确归属。
        var supersededId = ""
        if (predicate.isNotEmpty() && predicate in FUNCTIONAL_PREDICATES && !b.pending) {
            val olds = repos.memories.listActive(limit = 1000).filter {
                it.id != (existing?.id ?: "") && it.subjectRef == subject.id && it.predicate == predicate
            }
            for (old in olds) {
                if (old.content == content) continue
                closeMemory(old, d.validFrom ?: System.currentTimeMillis(), "", src, "supersede")
                supersededId = old.id
            }
        }
        val validFrom = d.validFrom ?: System.currentTimeMillis()
        val expiresAt = if (d.category == "TEMPORARY" && d.expiresAt != null) d.expiresAt else null
        val type = memory.decisionType(d.category, if (d.key.isNotBlank()) d.key else predicate, content)
        val m = insertMemory(
            b, content, type, subject.id, predicate, d.objectRef, d.importance, d.confidence, d.evidenceType,
            validFrom, d.validUntil ?: 0L, expiresAt, supersededId,
            subjectKw = if (!isSelf) subject.name else "", label = d.label,
        ) ?: return base.put("status", "failed").put("ok", false).put("error", "insert_failed")
        if (supersededId.isNotBlank()) {
            try {
                db.execSQL("UPDATE memories SET superseded_by=? WHERE id=?", arrayOf(m.id, supersededId))
            } catch (_: Exception) {
            }
        }
        finishNewMemory(m, b, d, src, pk, pv, autoEvents)
        // 推断确认：与用户新陈述一致的未确认推论升级为已确认；同谓词的其他旧推论失效（推论本身从不作为证据）
        confirmAndDismissInferences(content, subject.id, predicate, b, src)
        return base.put("status", if (supersededId.isNotBlank()) "updated" else "created").put("ok", true).put("written", true)
            .put("memory_id", m.id).put("entity_id", subject.id).put("superseded_id", supersededId)
    }

    private fun handleUpdate(
        base: JSONObject, d: MemoryDecision, b: OwnerBinding, src: String, tombstones: List<String>,
        engine: MemoryDecisionEngine?, supersedeMode: Boolean, autoEvents: Boolean = true,
    ): JSONObject {
        val content = d.value.trim().take(200)
        if (!EvidenceTypes.isConfirmed(d.evidenceType)) {
            if (content.isEmpty()) return base.put("status", "skipped").put("ok", true).put("written", false)
            val pred = normalizePredicate(d.effectivePredicate(), d.category, d.key, content)
            val id = store.addInference(b.owner, pendingWrite(b), d.effectiveSubjectRef(), pred, d.objectRef, content, src, d.confidence, src)
            return base.put("status", if (id != null) "inferred" else "failed").put("ok", id != null).put("written", false).put("inference_id", id ?: "")
        }
        val tid = d.targetMemoryId
        var old: Memory? = null
        if (!tid.isNullOrBlank()) {
            val info = ownerInfo(tid) ?: return base.put("status", "rejected").put("ok", false).put("error", "invalid_target")
            if (!ownerAllowed(info, b)) return base.put("status", "rejected").put("ok", false).put("error", "target_not_owned")
            if (b.pending && !memoryHasSource(tid, src)) {
                return base.put("status", "rejected").put("ok", false).put("error", "target_not_owned")
            }
            if (info.status != "ACTIVE") return base.put("status", "rejected").put("ok", false).put("error", "target_not_active")
            old = repos.memories.get(tid) ?: return base.put("status", "rejected").put("ok", false).put("error", "invalid_target")
        } else {
            // 待归属身份不能按主体+谓词改写其他未知说话人的暂存事实（共用暂存主体会串人），只按新增保留各自来源
            if (b.pending) {
                return handleAdd(base, d.copy(action = "ADD"), b, src, tombstones, engine, autoEvents)
            }
            // 无 target：按 主体+谓词(+对象) 找当前有效旧事实
            val pred = normalizePredicate(d.effectivePredicate(), d.category, d.key, content.ifBlank { d.key })
            if (pred.isNotBlank()) {
                val subj = store.resolveSubject(d.effectiveSubjectRef(), entityKind(d, pred), b.owner, pendingWrite(b), src)
                if (subj.ambiguous) {
                    if (engine != null && content.isNotBlank()) engine.storeCandidate(src, b.owner, d.copy(action = "PENDING"), status = "PENDING")
                    return base.put("status", "ambiguous").put("ok", false).put("written", false).put("error", "ambiguous_subject")
                }
                val sid = subj.entity?.id ?: d.effectiveSubjectRef()
                old = repos.memories.listActive(limit = 1000)
                    .filter { m ->
                        (m.subjectRef == sid || (sid == "SELF" && m.subjectRef.startsWith("self:"))) &&
                            m.predicate == pred &&
                            (d.objectRef.isBlank() || m.objectRef == d.objectRef)
                    }
                    .maxByOrNull { it.updatedAt }
            }
        }
        if (old == null) {
            // 没有可更新的旧事实：在明确 target 无效时已拒绝；否则按新增处理（不丢弃新信息）
            return handleAdd(base, d.copy(action = "ADD"), b, src, tombstones, engine, autoEvents)
        }
        if (content.isNotEmpty() && content == old.content) {
            if (src.isNotBlank()) repos.memories.addSource(old.id, "message", src, content, d.evidenceType, b.owner)
            store.confirmInferences(b.owner, pendingWrite(b), content, src)
            return base.put("status", "duplicate").put("ok", true).put("written", true).put("memory_id", old.id)
        }
        // Phase 8：跨类别结构保护 —— 计划/单次决定/事实类更新不得覆盖长期偏好；
        // 遇到“决定去香港”等新计划时按新增保存，旧偏好与其他未被否定条件继续有效。
        if (old.type == MemoryType.PREFERENCE && d.category != "PREFERENCE" && d.category != "RELATION") {
            val added = handleAdd(base, d.copy(action = "ADD", targetMemoryId = null), b, src, tombstones, engine, autoEvents)
            return added.put("preference_preserved", old.id)
        }
        // 关系记忆/关系变化更新：走 LINK（保留历史并结束旧关系）；若旧只是关系描述文本，成功建立关系后关闭旧描述
        val rel = relationOfMemory(old.id)
        val decisionRelLike = d.category == "RELATION" ||
            MemoryEntityStore.isEntityRelation(d.effectivePredicate()) || MemoryEntityStore.isEntityRelation(d.label)
        if (rel != null || decisionRelLike) {
            val at = d.validFrom ?: System.currentTimeMillis()
            if (rel != null) {
                store.endRelation(rel.id, at, "ENDED")
                endRelationAlias(rel.toEntity, rel.label, at)
                closeMemory(old, at, "", src, "relation_superseded")
                if (content.isEmpty() && d.objectRef.isBlank() && d.label.isBlank() && d.effectivePredicate().isBlank()) {
                    return base.put("status", "ended").put("ok", true).put("written", true).put("ended_relation", rel.id)
                }
            }
            val predForLink = when {
                MemoryEntityStore.isEntityRelation(d.effectivePredicate()) -> d.effectivePredicate()
                MemoryEntityStore.isEntityRelation(d.label) -> d.label
                rel != null && rel.relation.isNotBlank() -> rel.relation
                else -> d.label
            }
            val nd = d.copy(
                action = "LINK",
                category = "RELATION",
                subjectRef = d.effectiveSubjectRef(),
                predicate = predForLink,
                objectRef = d.objectRef.ifBlank { rel?.toEntity ?: "" },
                label = d.label.ifBlank { rel?.label ?: "" },
                targetMemoryId = null,
            )
            val lr = handleLink(base, nd, b, src, tombstones, engine)
            if (old.status == MemoryStatus.ACTIVE && rel == null && lr.optBoolean("written", false)) {
                val newMid = lr.optString("memory_id")
                if (newMid.isNotBlank() && newMid != old.id) {
                    closeMemory(old, at, newMid, src, "relation_superseded")
                    lr.put("superseded_id", old.id)
                }
            }
            return lr
        }
        if (content.isEmpty()) {
            // 仅结束旧事实（如计划完成/取消）
            closeMemory(old, d.validUntil ?: d.validFrom ?: System.currentTimeMillis(), "", src, "supersede")
            return base.put("status", "superseded").put("ok", true).put("written", true).put("superseded_id", old.id)
        }
        // 确定新事实主体/谓词：优先沿用旧事实结构，避免丢失实体与无关属性
        val predicate = if (d.effectivePredicate().isNotBlank()) normalizePredicate(d.effectivePredicate(), d.category, d.key, content) else old.predicate
        val subjectRef = if (d.effectiveSubjectRef().isNotBlank() && d.effectiveSubjectRef() != "SELF") {
            store.resolveSubject(d.effectiveSubjectRef(), old.type.name, b.owner, pendingWrite(b), src).entity?.id ?: old.subjectRef
        } else if (d.effectiveSubjectRef() == "SELF" && !old.subjectRef.startsWith("self:") && d.value.isNotBlank()) {
            old.subjectRef
        } else old.subjectRef
        val objectRef = d.objectRef.ifBlank { old.objectRef }
        val isSelf = subjectRef.startsWith("self:")
        val (pk, pv) = if (isSelf) memory.decisionProfile(d.category.ifBlank { typeCategory(old.type) }, d.key.ifBlank { predicate }, content) else (null to null)
        val validFrom = d.validFrom ?: System.currentTimeMillis()
        val newId = com.deskpet.eyes.core.domain.Ids.newId()
        val expiresAt = if (d.category == "TEMPORARY" && d.expiresAt != null) d.expiresAt else old.expiresAt
        val type = if (old.type == MemoryType.EXPLICIT_MEMORY || old.type == MemoryType.BASIC_INFO) memory.decisionType(d.category, d.key.ifBlank { predicate }, content) else old.type
        // 先写入新事实，成功后再结束旧事实，避免写入失败导致旧事实已被关闭
        val m = insertMemory(
            b, content, type, subjectRef, predicate, objectRef, maxOf(old.importance, d.importance), d.confidence,
            d.evidenceType, validFrom, d.validUntil ?: 0L, expiresAt, old.id, "", d.label, forcedId = newId,
        ) ?: return base.put("status", "failed").put("ok", false).put("error", "insert_failed")
        closeMemory(old, validFrom, m.id, src, if (supersedeMode) "supersede" else "update")
        finishNewMemory(m, b, d, src, pk, pv, autoEvents)
        confirmAndDismissInferences(content, subjectRef, predicate, b, src)
        // 把旧事实的 superseded_by 指向新事实
        try {
            db.execSQL("UPDATE memories SET superseded_by=? WHERE id=?", arrayOf(m.id, old.id))
        } catch (_: Exception) {
        }
        if (autoEvents && (d.category == "PLAN" || d.category == "EPISODIC" || old.type == MemoryType.GOAL || old.type == MemoryType.PROJECT)) {
            appendEvent(d, b, content, src)
        }
        return base.put("status", "updated").put("ok", true).put("written", true)
            .put("memory_id", m.id).put("superseded_id", old.id).put("entity_id", subjectRef)
    }

    private fun handleLink(
        base: JSONObject, d: MemoryDecision, b: OwnerBinding, src: String, tombstones: List<String>, engine: MemoryDecisionEngine?,
    ): JSONObject {
        val content0 = d.value.trim().take(200)
        // 关系陈述规范化（通用）：模型可能把关系对象放在 subject_ref（如 subject_ref=小雨, label=女朋友, object_ref 空），
        // 此时语义是“用户的<称谓>是<subject_ref>”，统一转成 subject=SELF / object=小雨。
        var subjRefRaw = d.effectiveSubjectRef().trim()
        var objRefRaw = d.objectRef.trim()
        val relLike = d.category == "RELATION" || MemoryEntityStore.isEntityRelation(d.label) || MemoryEntityStore.isEntityRelation(d.effectivePredicate())
        if (relLike && objRefRaw.isBlank() && subjRefRaw.isNotBlank() && subjRefRaw != "SELF" && subjRefRaw != "用户" && !subjRefRaw.startsWith("self:")) {
            objRefRaw = subjRefRaw
            subjRefRaw = "SELF"
        }
        if (!EvidenceTypes.isConfirmed(d.evidenceType)) {
            val text = content0.ifBlank { "${d.label} ${objRefRaw}".trim() }
            if (text.isBlank()) return base.put("status", "skipped").put("ok", true).put("written", false)
            val id = store.addInference(b.owner, pendingWrite(b), subjRefRaw, d.effectivePredicate(), objRefRaw, text, src, d.confidence, src)
            return base.put("status", if (id != null) "inferred" else "failed").put("ok", id != null).put("written", false).put("inference_id", id ?: "")
        }
        val subjRes = store.resolveSubject(subjRefRaw, "PERSON", b.owner, pendingWrite(b), src)
        val subject = subjRes.entity
        if (subject == null) {
            if (content0.isNotBlank() && engine != null) engine.storeCandidate(src, b.owner, d.copy(action = "PENDING"), status = "PENDING")
            return base.put("status", "ambiguous").put("ok", false).put("written", false).put("error", "ambiguous_subject")
        }
        val relRaw = d.predicate.ifBlank { d.label }.ifBlank { d.key }
        var rel = MemoryEntityStore.normalizeRelation(relRaw)
        // 模型有时把谓词写成泛化的 RELATION/关系，此时用更具体的 label（如 女朋友/同事）归一
        if (rel.isEmpty() || rel in GENERIC_RELATIONS) {
            rel = MemoryEntityStore.normalizeRelation(d.label.ifBlank { d.value })
        }
        if (rel.isEmpty() || !MemoryEntityStore.isEntityRelation(rel)) {
            return base.put("status", "rejected").put("ok", false).put("error", "invalid_relation")
        }
        val now = System.currentTimeMillis()
        val status = if (d.relationStatus == "ENDED") "ENDED" else "ACTIVE"
        // 中文称谓与英文谓词冲突时，选择来源消息真正支持的那个关系码（如“领证”支持 SPOUSE 而不是 GIRLFRIEND）
        val labelCode = MemoryEntityStore.normalizeRelation(d.label)
        val candidates = LinkedHashSet<String>()
        candidates.add(rel)
        if (labelCode.isNotEmpty() && MemoryEntityStore.isEntityRelation(labelCode)) candidates.add(labelCode)
        val srcTexts = messageTexts(d.effectiveSources())
        val supported = candidates.firstOrNull { relationEvidenceOk(it, d.label, srcTexts, status == "ENDED") }
        if (srcTexts.isNotBlank() && supported == null) {
            return base.put("status", "rejected").put("ok", false).put("written", false).put("error", "relation_not_supported_by_source")
        }
        rel = supported ?: candidates.first()
        if (status == "ENDED") {
            val at = d.validUntil ?: d.validFrom ?: now
            val objRef = objRefRaw
            var targetId = ""
            if (objRef.isNotBlank()) {
                targetId = store.entityById(objRef)?.id ?: store.entitiesByName(objRef).singleOrNull()?.id ?: ""
            }
            val rels = store.relationsFrom(subject.id, includeEnded = false).filter { r ->
                r.relation == rel && (targetId.isBlank() || r.toEntity == targetId)
            }
            if (rels.isEmpty()) return base.put("status", "skipped").put("ok", true).put("written", false).put("error", "relation_not_found")
            var ended = 0
            for (r in rels) {
                if (store.endRelation(r.id, at, "ENDED")) {
                    ended++
                    endRelationAlias(r.toEntity, r.label, at)
                    if (r.memoryId.isNotBlank()) {
                        val oldM = repos.memories.get(r.memoryId)
                        if (oldM != null && oldM.status == MemoryStatus.ACTIVE) closeMemory(oldM, at, "", src, "relation_end")
                    }
                }
            }
            return base.put("status", "ended").put("ok", true).put("written", ended > 0).put("ended_count", ended)
        }
        val objRaw = objRefRaw
        if (objRaw.isEmpty()) {
            if (content0.isNotBlank() && engine != null) engine.storeCandidate(src, b.owner, d.copy(action = "PENDING"), status = "PENDING")
            return base.put("status", "pending").put("ok", false).put("written", false).put("error", "missing_object")
        }
        val toRes = store.resolveRelationTarget(subject.id, rel, objRaw, b.owner, pendingWrite(b), src)
        val to = toRes.entity
        if (to == null) {
            if (content0.isNotBlank() && engine != null) engine.storeCandidate(src, b.owner, d.copy(action = "PENDING"), status = "PENDING")
            return base.put("status", "ambiguous").put("ok", false).put("written", false).put("error", "ambiguous_object")
        }
        // 幂等：同一对关系已存在
        store.findActiveRelation(subject.id, rel, to.id)?.let { existingRel ->
            existingRel.memoryId.takeIf { it.isNotBlank() }?.let { mid ->
                if (src.isNotBlank()) {
                    val oldM = repos.memories.get(mid)
                    if (oldM != null) repos.memories.addSource(mid, "message", src, oldM.content, d.evidenceType, b.owner)
                }
            }
            return base.put("status", "duplicate").put("ok", true).put("written", true)
                .put("relation_id", existingRel.id).put("memory_id", existingRel.memoryId).put("entity_id", to.id)
        }
        // 排他关系组（伴侣类）：结束同一主体的旧关系，保留历史
        val at = d.validFrom ?: now
        val endedOld = store.endExclusiveRelations(subject.id, rel, null, at)
        for (r in endedOld) {
            endRelationAlias(r.toEntity, r.label, at)
            if (r.memoryId.isNotBlank()) {
                val oldM = repos.memories.get(r.memoryId)
                if (oldM != null && oldM.status == MemoryStatus.ACTIVE) closeMemory(oldM, at, "", src, "relation_superseded")
            }
        }
        val fromName = if (subject.id.startsWith("self:")) "用户" else subject.name
        val label = d.label.trim().take(20)
        val relZh = label.ifBlank { MemoryEntityStore.relationLabelZh(rel) }
        val content = content0.ifBlank { "${fromName}的${relZh}是${to.name}" }
        if (memory.containsTombstone(content, tombstones)) {
            return base.put("status", "skipped").put("ok", true).put("written", false).put("error", "tombstone")
        }
        val m = insertMemory(
            b, content, MemoryType.RELATIONSHIP, subject.id, rel, to.id,
            maxOf(d.importance, 0.7f), d.confidence, d.evidenceType, at, d.validUntil ?: 0L, null, "",
            subjectKw = to.name, label = relZh,
        ) ?: return base.put("status", "failed").put("ok", false).put("error", "insert_failed")
        finishNewMemory(m, b, d, src, null, null)
        val relRow = store.addRelation(
            subject.id, rel, to.id, label, b.owner, pendingWrite(b), src, d.evidenceType,
            d.confidence, m.id, at,
        )
        if (label.isNotBlank()) {
            store.addAlias(to.id, label, "RELATION", b.owner, pendingWrite(b), src, at)
        }
        confirmAndDismissInferences(content, subject.id, rel, b, src)
        return base.put("status", if (endedOld.isNotEmpty()) "updated" else "linked")
            .put("ok", true).put("written", true)
            .put("memory_id", m.id).put("relation_id", relRow?.id ?: "").put("entity_id", to.id)
            .put("ended_relations", endedOld.size)
    }

    private fun handleMerge(base: JSONObject, d: MemoryDecision, b: OwnerBinding, src: String): JSONObject {
        // 实体合并（可恢复）
        val targetEntity = d.targetEntityId
        if (!targetEntity.isNullOrBlank()) {
            val to = store.entityById(targetEntity)
                ?: return base.put("status", "rejected").put("ok", false).put("error", "invalid_target_entity")
            val fromRef = d.objectRef.ifBlank { d.effectiveSubjectRef() }
            val fromRes = store.resolveSubject(fromRef, "PERSON", b.owner, pendingWrite(b), src, allowCreate = false)
            val from = fromRes.entity
                ?: return base.put("status", "rejected").put("ok", false).put("error", "source_entity_not_found")
            if (from.id == to.id) return base.put("status", "skipped").put("ok", true).put("written", false)
            val r = store.mergeEntities(from.id, to.id, b.owner, pendingWrite(b))
                ?: return base.put("status", "failed").put("ok", false).put("error", "merge_failed")
            return base.put("status", "merged").put("ok", true).put("written", true)
                .put("merge_id", r.optString("merge_id")).put("entity_id", to.id)
        }
        val tid = d.targetMemoryId
            ?: return base.put("status", "rejected").put("ok", false).put("error", "missing_target")
        val info = ownerInfo(tid) ?: return base.put("status", "rejected").put("ok", false).put("error", "invalid_target")
        if (!ownerAllowed(info, b)) return base.put("status", "rejected").put("ok", false).put("error", "target_not_owned")
        val old = repos.memories.get(tid) ?: return base.put("status", "rejected").put("ok", false).put("error", "invalid_target")
        val content = d.value.trim().take(200)
        val now = System.currentTimeMillis()
        if (content.isNotEmpty() && content != old.content) {
            val merged = old.copy(
                content = content, keywords = unionKeywords(old.keywords, MemoryRules.keywordsOf(content), d),
                importance = maxOf(old.importance, d.importance), updatedAt = now, version = old.version + 1,
                evidenceType = if (EvidenceTypes.isConfirmed(d.evidenceType)) d.evidenceType else old.evidenceType,
            )
            if (!repos.memories.update(merged)) return base.put("status", "failed").put("ok", false).put("error", "update_failed")
            store.recordVersion(old, "merge_old", src)
            store.recordVersion(merged, "merge", src)
            changeAfterCommit("updated", content, old.id)
            syncProfileForMemory(merged)
        }
        if (src.isNotBlank()) repos.memories.addSource(old.id, "message", src, content.ifBlank { old.content }, d.evidenceType, b.owner)
        confirmAndDismissInferences(content.ifBlank { old.content }, old.subjectRef, old.predicate, b, src)
        return base.put("status", "merged").put("ok", true).put("written", true).put("memory_id", old.id)
    }

    private fun handleResolve(base: JSONObject, d: MemoryDecision, b: OwnerBinding, src: String, autoEvents: Boolean = true): JSONObject {
        val now = System.currentTimeMillis()
        val at = d.validFrom ?: now
        val content = d.value.trim().take(200)
        var old: Memory? = null
        val tid = d.targetMemoryId
        if (!tid.isNullOrBlank()) {
            val info = ownerInfo(tid) ?: return base.put("status", "rejected").put("ok", false).put("error", "invalid_target")
            if (!ownerAllowed(info, b)) return base.put("status", "rejected").put("ok", false).put("error", "target_not_owned")
            old = repos.memories.get(tid)
        } else {
            val pred = normalizePredicate(d.effectivePredicate(), d.category, d.key, content)
            val subj = store.resolveSubject(d.effectiveSubjectRef(), entityKind(d, pred), b.owner, pendingWrite(b), src)
            val sid = subj.entity?.id ?: d.effectiveSubjectRef()
            old = repos.memories.listActive(limit = 1000).filter { m ->
                (m.type == MemoryType.GOAL || m.type == MemoryType.PROJECT || m.type == MemoryType.EPISODIC || m.predicate == pred) &&
                    (m.subjectRef == sid || (sid == "SELF" && m.subjectRef.startsWith("self:"))) &&
                    (pred.isBlank() || m.predicate == pred || m.predicate.isBlank()) &&
                    (content.isBlank() || m.content.contains(content.take(6)) || content.contains(m.content.take(6)))
            }.maxByOrNull { it.updatedAt }
        }
        val event = buildEventFromDecision(d, b, content, src, EventStatus.DONE)
        if (old != null && old.status == MemoryStatus.ACTIVE) {
            val rel = relationOfMemory(old.id)
            if (rel != null) {
                store.endRelation(rel.id, at, "ENDED")
                endRelationAlias(rel.toEntity, rel.label, at)
            }
            closeMemory(old, at, "", src, "resolve")
            if (autoEvents) appendEventRaw(event, old, d, b, src)
            return base.put("status", "resolved").put("ok", true).put("written", true)
                .put("memory_id", old.id).put("superseded_id", old.id)
        }
        // 没有旧事实可解决：按已完成事件写入（明确陈述已发生）
        if (content.isNotEmpty() && EvidenceTypes.isConfirmed(d.evidenceType)) {
            val pred = normalizePredicate(d.effectivePredicate(), d.category, d.key, content).ifBlank { "completed" }
            val subj = store.resolveSubject(d.effectiveSubjectRef(), entityKind(d, pred), b.owner, pendingWrite(b), src)
            val sid = subj.entity?.id ?: store.selfEntity(b.owner, pendingWrite(b)).id
            val m = insertMemory(b, content, MemoryType.EPISODIC, sid, pred, d.objectRef, maxOf(d.importance, 0.6f), d.confidence, d.evidenceType, at, d.validUntil ?: 0L, null, "", label = d.label)
            if (m != null) {
                finishNewMemory(m, b, d, src, null, null, autoEvents)
                if (autoEvents) appendEventRaw(event, m, d, b, src)
                return base.put("status", "resolved").put("ok", true).put("written", true).put("memory_id", m.id)
            }
        }
        if (autoEvents) appendEventRaw(event, null, d, b, src)
        return base.put("status", if (content.isNotBlank()) "resolved" else "skipped").put("ok", true).put("written", content.isNotBlank())
    }

    private fun handleForget(base: JSONObject, d: MemoryDecision, b: OwnerBinding, src: String): JSONObject {
        var forgotten = 0
        val tid = d.targetMemoryId
        if (!tid.isNullOrBlank()) {
            val info = ownerInfo(tid) ?: return base.put("status", "rejected").put("ok", false).put("error", "invalid_target")
            if (!ownerAllowed(info, b)) return base.put("status", "rejected").put("ok", false).put("error", "target_not_owned")
            if (b.pending && !memoryHasSource(tid, src)) {
                return base.put("status", "rejected").put("ok", false).put("error", "target_not_owned")
            }
            val m = repos.memories.get(tid)
            val focus = d.objectRef.ifBlank { d.label }.ifBlank { d.value }
            if (m != null && m.status == MemoryStatus.ACTIVE && forgetMemoryRow(m, b, src, focus)) forgotten++
        } else {
            val q = when {
                d.value.isNotBlank() -> d.value.take(60)
                d.label.isNotBlank() -> d.label
                d.effectivePredicate().isNotBlank() -> d.effectivePredicate()
                d.effectiveSubjectRef().isNotBlank() && d.effectiveSubjectRef() != "SELF" -> d.effectiveSubjectRef()
                else -> ""
            }
            if (q.isBlank()) return base.put("status", "rejected").put("ok", false).put("error", "missing_target")
            var hits = try { repos.memories.search(q, limit = 12) } catch (_: Exception) { emptyList() }
            if (hits.isEmpty() && d.label.isNotBlank()) {
                hits = try { repos.memories.search(d.label, limit = 12) } catch (_: Exception) { emptyList() }
            }
            for (m in hits) {
                val info = ownerInfo(m.id) ?: continue
                if (!ownerAllowed(info, b)) continue
                val focus = d.objectRef.ifBlank { d.label }.ifBlank { q }
                if (m.status == MemoryStatus.ACTIVE && forgetMemoryRow(m, b, src, focus)) forgotten++
            }
        }
        return base.put("status", if (forgotten > 0) "forgotten" else "skipped").put("ok", true)
            .put("written", forgotten > 0).put("forgotten_count", forgotten)
    }

    /**
     * 同名不同人歧义检测：来源消息只提到一个在可见范围内对应多个实体的名字，
     * 且没有出现能唯一区分所选实体的称谓/别名（如“同事”“女朋友”）时返回 true。
     */
    private fun messageTexts(sources: List<String>): String {
        if (sources.isEmpty()) return ""
        return try {
            val sb = StringBuilder()
            for (s in sources) {
                // Phase 9.8.1 P0-4：证据校验只取用户消息原文，助手回复不得作为用户事实来源。
                db.rawQuery("SELECT text FROM messages WHERE uuid=? AND role='user' AND deleted_at IS NULL LIMIT 1", arrayOf(s)).use { c ->
                    if (c.moveToFirst()) sb.append(c.getString(0) ?: "").append(' ')
                }
            }
            sb.toString().trim()
        } catch (_: Exception) {
            ""
        }
    }

    /** 关系证据校验（通用）：关系称谓或该关系在原文中的典型表达必须出现在来源消息中。 */
    private fun relationEvidenceOk(rel: String, label: String, sourceText: String, ended: Boolean): Boolean {
        if (ended) {
            val endTerms = listOf("分手", "离婚", "分开", "不再", "结束", "离开", "离职", "辞职", "去世", "取消", "前女友", "前男友", "前妻", "前夫")
            return endTerms.any { sourceText.contains(it) } || (label.isNotBlank() && sourceText.contains(label))
        }
        if (label.isNotBlank() && sourceText.contains(label)) return true
        val terms = RELATION_EVIDENCE_TERMS[MemoryEntityStore.normalizeRelation(rel)] ?: return true
        return terms.any { sourceText.contains(it) }
    }

    private fun isAmbiguousReference(sources: List<String>, chosen: com.deskpet.eyes.core.domain.MemoryEntity): Boolean {
        val texts = messageTexts(sources)
        if (texts.isBlank()) return false
        val entities = try { store.visibleEntities(limit = 300) } catch (_: Exception) { emptyList() }
        if (entities.isEmpty()) return false
        val chosenName = chosen.name.trim()
        if (chosenName.length < 2) return false
        val sameName = entities.filter { it.name.trim() == chosenName }
        if (sameName.size <= 1) return false
        if (!texts.contains(chosenName)) return false
        val others = sameName.filter { it.id != chosen.id }
        val otherAliases = HashSet<String>()
        for (o in others) {
            try { store.aliases(o.id).forEach { otherAliases.add(it.alias) } } catch (_: Exception) {}
        }
        val distinguishing = try {
            store.aliases(chosen.id).map { it.alias }
                .filter { it.length >= 2 && it != chosenName && it !in otherAliases && texts.contains(it) }
        } catch (_: Exception) {
            emptyList()
        }
        return distinguishing.isEmpty()
    }

    // ---------------- 写入辅助 ----------------

    private fun insertMemory(
        b: OwnerBinding, content: String, type: MemoryType, subjectRef: String, predicate: String, objectRef: String,
        importance: Float, confidence: Float, evidence: String, validFrom: Long, validUntil: Long, expiresAt: Long?,
        supersedesId: String, subjectKw: String = "", label: String = "", forcedId: String = "",
    ): Memory? {
        val now = System.currentTimeMillis()
        val kw = LinkedHashSet<String>()
        if (subjectKw.isNotBlank()) kw.add(subjectKw)
        if (label.isNotBlank()) kw.add(label)
        if (predicate.isNotBlank()) kw.add(predicate)
        MemoryRules.keywordsOf(content).split(",").filter { it.isNotBlank() }.forEach { kw.add(it) }
        val m = Memory(
            id = forcedId.ifBlank { com.deskpet.eyes.core.domain.Ids.newId() },
            type = type, content = content, keywords = kw.take(12).joinToString(","),
            importance = importance.coerceIn(0.1f, 1f), confidence = confidence.coerceIn(0.05f, 1f),
            confirmed = true, createdAt = now, updatedAt = now, expiresAt = expiresAt,
            visibility = if (b.shared) MemoryScope.HOUSEHOLD_SHARED else MemoryScope.LOCAL_ONLY,
            subjectRef = subjectRef.ifBlank { "SELF" }, predicate = predicate, objectRef = objectRef,
            evidenceType = evidence, validFrom = validFrom, validUntil = validUntil, supersedesId = supersedesId,
        )
        return if (repos.memories.insert(m)) m else null
    }

    private fun finishNewMemory(m: Memory, b: OwnerBinding, d: MemoryDecision, src: String, pk: String?, pv: String?, autoEvents: Boolean = true) {
        if (src.isNotBlank()) {
            repos.memories.addSource(m.id, "message", src, m.content.take(200), m.evidenceType, b.owner)
        }
        store.recordVersion(m, "create", src)
        changeAfterCommit("created", m.content, m.id)
        if (pk != null && pv != null && !b.shared) {
            try {
                repos.profiles.put(pk, pv, m.confidence.coerceAtLeast(0.8f), m.id)
            } catch (_: Exception) {
            }
            // Phase 6.5.3：身份待归属时的自然姓名介绍 → 建立临时成员档案（来源消息绑定，后续声纹可归属）
            if (pk == "姓名" && b.pending && src.isNotBlank()) {
                try {
                    com.deskpet.eyes.core.household.SpeakerProfileStore.get(appCtx).ensureTempMember(pv, src)
                } catch (_: Exception) {
                }
            }
        }
        if (autoEvents && (d.category == "PLAN" || d.category == "EPISODIC")) {
            appendEvent(d, b, m.content, src)
        }
    }

    private fun closeMemory(old: Memory, at: Long, supersededBy: String, src: String, op: String) {
        if (old.status != MemoryStatus.ACTIVE) return
        val now = System.currentTimeMillis()
        val validUntil = if (at > 0) at else now
        try {
            db.execSQL(
                "UPDATE memories SET status='SUPERSEDED', valid_until=?, superseded_by=?, updated_at=?, version=version+1 WHERE id=? AND status='ACTIVE'",
                arrayOf(validUntil.toString(), supersededBy, now.toString(), old.id),
            )
        } catch (_: Exception) {
        }
        store.recordVersion(old.copy(validUntil = validUntil, supersededBy = supersededBy, version = old.version + 1), op, src, validUntil)
        // 该记忆是某条关系的载体：同步结束关系
        try {
            db.execSQL(
                "UPDATE memory_relations SET status='ENDED', valid_until=?, updated_at=? WHERE memory_id=? AND status='ACTIVE'",
                arrayOf(validUntil.toString(), now.toString(), old.id),
            )
        } catch (_: Exception) {
        }
        changeAfterCommit("superseded", old.content, old.id)
    }

    private fun forgetMemoryRow(m: Memory, b: OwnerBinding, src: String, focus: String = ""): Boolean {
        return memory.forgetCascade(m, "forget", src, focus) { run -> afterCommit(run) }
    }

    private fun relationOfMemory(memoryId: String): com.deskpet.eyes.core.domain.MemoryRelation? {
        return try {
            db.rawQuery(
                "SELECT id,owner,from_entity,relation,to_entity,label,status,valid_from,valid_until,source_msg_id,evidence_type,confidence,memory_id " +
                    "FROM memory_relations WHERE memory_id=? AND status='ACTIVE' LIMIT 1",
                arrayOf(memoryId),
            ).use { c ->
                if (!c.moveToFirst()) null else com.deskpet.eyes.core.domain.MemoryRelation(
                    id = c.getString(0), owner = c.getString(1) ?: "", fromEntity = c.getString(2) ?: "",
                    relation = c.getString(3) ?: "", toEntity = c.getString(4) ?: "", label = c.getString(5) ?: "",
                    status = c.getString(6) ?: "ACTIVE", validFrom = c.getLong(7), validUntil = c.getLong(8),
                    sourceMsgId = c.getString(9) ?: "", evidenceType = c.getString(10) ?: "USER_STATED",
                    confidence = c.getFloat(11), memoryId = c.getString(12) ?: "",
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun endRelationAlias(entityId: String, label: String, at: Long) {
        if (label.isBlank()) return
        try {
            db.execSQL(
                "UPDATE memory_entity_aliases SET status='ENDED', valid_until=?, updated_at=? WHERE entity_id=? AND alias=? AND alias_type='RELATION' AND status='ACTIVE'",
                arrayOf((if (at > 0) at else System.currentTimeMillis()).toString(), System.currentTimeMillis().toString(), entityId, label),
            )
        } catch (_: Exception) {
        }
    }

    private fun syncProfileForMemory(m: Memory) {
        val isSelf = m.subjectRef.startsWith("self:")
        if (!isSelf) return
        val dp = memory.decisionProfile(categoryOfMemory(m), m.predicate, m.content)
        var pk: String? = dp.first
        var pv: String? = dp.second
        if (pk == null) {
            val k = when (m.predicate) {
                "name" -> "姓名"; "nickname" -> "称呼"; "birthday" -> "生日"
                "city" -> "城市"; "job" -> "职业"; "allergy" -> "过敏"
                else -> null
            }
            if (k != null) {
                var v = m.content
                for (p in listOf("用户的名字是", "用户叫", "用户希望被称呼为", "用户住在", "用户的职业是", "用户的生日是", "用户对")) {
                    if (v.startsWith(p)) { v = v.removePrefix(p); break }
                }
                v = v.trim().trim('。', '，', ',', '.', '！', '!').removeSuffix("过敏").take(40)
                if (v.length in 1..20) { pk = k; pv = v }
            }
        }
        if (pk != null && pv != null) {
            try {
                repos.profiles.put(pk, pv, m.confidence.coerceAtLeast(0.8f), m.id)
            } catch (_: Exception) {
            }
        }
    }

    private fun unionKeywords(old: String, add: String, d: MemoryDecision): String {
        val set = LinkedHashSet<String>()
        old.split(",").filter { it.isNotBlank() }.forEach { set.add(it) }
        add.split(",").filter { it.isNotBlank() }.forEach { set.add(it) }
        if (d.effectivePredicate().isNotBlank()) set.add(d.effectivePredicate())
        if (d.label.isNotBlank()) set.add(d.label)
        return set.take(12).joinToString(",")
    }

    private fun categoryOfMemory(m: Memory): String = when (m.type) {
        MemoryType.PREFERENCE -> "PREFERENCE"
        MemoryType.RELATIONSHIP -> "RELATION"
        MemoryType.GOAL -> "PLAN"
        MemoryType.EPISODIC -> "EPISODIC"
        MemoryType.TEMPORARY -> "TEMPORARY"
        MemoryType.SELF_MEMORY -> "SELF"
        MemoryType.BASIC_INFO -> "PROFILE"
        else -> "FACT"
    }

    private fun typeCategory(type: MemoryType): String = when (type) {
        MemoryType.PREFERENCE -> "PREFERENCE"
        MemoryType.RELATIONSHIP -> "RELATION"
        MemoryType.GOAL -> "PLAN"
        MemoryType.EPISODIC -> "EPISODIC"
        MemoryType.TEMPORARY -> "TEMPORARY"
        MemoryType.SELF_MEMORY -> "SELF"
        MemoryType.BASIC_INFO -> "PROFILE"
        else -> "FACT"
    }

    private fun entityKind(d: MemoryDecision, pred: String): String {
        if (d.subjectKind.isNotBlank()) return d.subjectKind
        return when (d.category) {
            "RELATION", "PROFILE", "PREFERENCE", "CORE" -> "PERSON"
            "PLAN" -> "PROJECT"
            "FACT" -> if (pred == "location" || d.key.contains("位置") || d.value.contains("放在")) "ITEM" else "ITEM"
            else -> "OTHER"
        }
    }

    private fun predicateForProfileKey(k: String): String = when (k) {
        "姓名" -> "name"
        "称呼" -> "nickname"
        "生日" -> "birthday"
        "城市" -> "city"
        "职业" -> "job"
        "过敏" -> "allergy"
        else -> ""
    }

    /** 谓词归一（通用词汇映射，不是场景规则）。 */
    private fun normalizePredicate(raw: String, category: String, key: String, value: String): String {
        if (category == "RELATION") return MemoryEntityStore.normalizeRelation(raw.ifBlank { key }.ifBlank { value })
        val t = raw.trim().lowercase().replace(' ', '_')
        if (t.isNotEmpty()) {
            PREDICATE_ALIASES[t]?.let { return it }
            for ((zh, code) in PREDICATE_ALIASES) {
                if (zh.length >= 2 && isAscii(zh) && zh.length >= 3 && t.contains(zh)) return code
                if (!isAscii(zh) && t.contains(zh)) return code
            }
            if (t.matches(Regex("[a-z][a-z0-9_]{0,30}"))) return t
        }
        val k = key.trim().lowercase()
        if (k.isNotEmpty()) {
            PREDICATE_ALIASES[k]?.let { return it }
            for ((zh, code) in PREDICATE_ALIASES) if (k.contains(zh)) return code
        }
        return if (raw.isNotBlank()) raw.trim().take(32) else ""
    }

    private fun isAscii(s: String): Boolean = s.all { it.code < 128 }

    // ---------------- 事件同步 ----------------

    private data class EventSpec(
        val title: String, val status: EventStatus, val summary: String,
        val series: String, val relatedEventId: String, val sourceMsgId: String,
    )

    private fun buildEventFromDecision(d: MemoryDecision, b: OwnerBinding, content: String, src: String, forcedStatus: EventStatus? = null): EventSpec {
        val pred = d.effectivePredicate().trim()
        val genericPred = pred.lowercase() in GENERIC_EVENT_PREDICATES
        val label = d.label.trim().ifBlank { d.key.trim() }
        val title = (label.ifBlank { if (!genericPred && pred.isNotBlank()) pred else content.take(18) }).take(60)
        val series = (label.ifBlank { if (!genericPred) pred else "" }.ifBlank { title }).lowercase().replace(Regex("\\s+"), "_").take(40)
        val status = forcedStatus ?: when {
            d.action == "RESOLVE" -> EventStatus.DONE
            pred.lowercase() in COMPLETED_PREDICATES -> EventStatus.DONE
            d.category == "PLAN" -> EventStatus.PLANNED
            else -> EventStatus.ACTIVE
        }
        return EventSpec(title, status, content.take(120), series, "", src)
    }

    private fun appendEvent(d: MemoryDecision, b: OwnerBinding, content: String, src: String) {
        val spec = buildEventFromDecision(d, b, content, src)
        try {
            MemoryEventStore(appCtx).append(
                title = spec.title, status = spec.status, summary = spec.summary, seriesKey = spec.series,
                source = "USER_STATEMENT", confidence = d.confidence.coerceAtLeast(0.7f),
                importance = d.importance.coerceAtLeast(0.5f),
                ownerOverride = b.owner, ownerPending = pendingWrite(b),
                sourceMsgId = spec.sourceMsgId, evidenceType = d.evidenceType,
            )
        } catch (_: Exception) {
        }
    }

    private fun appendEventRaw(spec: EventSpec, memory: Memory?, d: MemoryDecision, b: OwnerBinding, src: String) {
        try {
            MemoryEventStore(appCtx).append(
                title = spec.title, status = spec.status, summary = spec.summary, seriesKey = spec.series,
                source = "USER_STATEMENT", confidence = d.confidence.coerceAtLeast(0.7f),
                importance = d.importance.coerceAtLeast(0.5f),
                ownerOverride = b.owner, ownerPending = pendingWrite(b),
                sourceMsgId = spec.sourceMsgId, evidenceType = d.evidenceType,
            )
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private val MUTATING = setOf("ADD", "UPDATE", "MERGE", "LINK", "SUPERSEDE", "RESOLVE", "FORGET")

        /** 单值属性（同一主体同一谓词只能有一个当前值；变化时保留历史窗口）。 */
        private val FUNCTIONAL_PREDICATES = setOf("name", "nickname", "birthday", "city", "job", "employer", "location")

        /** 会同步到 user_profiles 的画像谓词：必须通过短值形态校验（防止整句/他人描述写入画像）。 */
        private val PROFILE_SYNced_PREDICATES = setOf("name", "nickname", "birthday", "city", "job", "allergy")

        /** 泛化关系谓词：需要由具体称谓/内容归一。 */
        private val GENERIC_RELATIONS = setOf("RELATION", "RELATIONSHIP", "关系")

        /** Phase 9.8.1 P0-4：用户原文中的长期/一般性偏好证据（单次经历/单次计划不含这些词时拒绝写 PREFERENCE）。 */
        private val PREFERENCE_EVIDENCE = Regex("(平时|一直|通常|向来|总是|一般|习惯|喜欢|偏爱|偏好|爱[吃喝玩看听]|讨厌|不喜|受不了|最[爱喜]|口味|比较喜欢|更喜欢)")

        /** 用户原文必须支持的地名/交通等方式表达（防止助手建议/常识补全进入用户计划记忆）。 */
        private val PLACE_EVIDENCE = Regex("(?:前往|去|(?<![感看受想得将])到(?!来|了|底|期|达|处)|游览|逛|参观|拜访|预约|入住|住在|飞往|抵达)([\\u4e00-\\u9fa5A-Za-z0-9]{2,6}?)(?=[，。、；;\\s]|$|和|与|并|一起|出行|过去|玩|逛|吃|看|了|出差|旅游|旅行|上班|工作|办事|走走|走走|散步)")
        private val PLACE_GENERIC = setOf("哪里", "哪儿", "那边", "这边", "那里", "这里", "地方", "目的地", "一下")

        /** 各关系码在自然语言中的典型表达（仅用于来源证据校验，避免模型无依据推断关系）。 */
        private val RELATION_EVIDENCE_TERMS: Map<String, List<String>> = mapOf(
            "GIRLFRIEND" to listOf("女朋友", "女友", "对象", "恋爱", "在一起"),
            "BOYFRIEND" to listOf("男朋友", "男友", "对象", "恋爱", "在一起"),
            "SPOUSE" to listOf("老婆", "妻子", "爱人", "媳妇", "太太", "老公", "丈夫", "结婚", "领证", "登记", "已婚"),
            "COLLEAGUE" to listOf("同事", "同部门", "一起工作"),
            "BOSS" to listOf("老板", "领导", "上司"),
            "FRIEND" to listOf("朋友", "好友", "闺蜜"),
            "ROOMMATE" to listOf("室友", "合租"),
            "MOTHER" to listOf("妈妈", "母亲", "妈"),
            "FATHER" to listOf("爸爸", "父亲", "爸"),
            "SON" to listOf("儿子"),
            "DAUGHTER" to listOf("女儿"),
            "BROTHER" to listOf("哥哥", "弟弟", "兄弟"),
            "SISTER" to listOf("姐姐", "妹妹", "姐妹"),
            "GRANDFATHER" to listOf("爷爷", "姥爷", "外公"),
            "GRANDMOTHER" to listOf("奶奶", "姥姥", "外婆"),
            "PET" to listOf("宠物", "猫", "狗", "养", "仓鼠", "兔子", "鹦鹉"),
        )

        private val GENERIC_EVENT_PREDICATES = setOf("plan", "event", "completed", "done", "action", "fact")
        private val COMPLETED_PREDICATES = setOf("completed", "done", "resolved", "finished", "resolved_issue", "解决", "完成", "已完成")

        private val PREDICATE_ALIASES: LinkedHashMap<String, String> = linkedMapOf(
            "姓名" to "name", "名字" to "name", "name" to "name",
            "称呼" to "nickname", "昵称" to "nickname", "nickname" to "nickname", "叫我" to "nickname",
            "生日" to "birthday", "出生日期" to "birthday", "birthday" to "birthday",
            "城市" to "city", "住在" to "city", "居住地" to "city", "住址" to "city", "city" to "city",
            "职业" to "job", "工作" to "job", "干什么工作" to "job", "job" to "job",
            "过敏" to "allergy", "过敏原" to "allergy", "allergy" to "allergy",
            "位置" to "location", "放在" to "location", "location" to "location", "在哪" to "location",
            "雇主" to "employer", "公司" to "employer", "单位" to "employer", "employer" to "employer", "works_at" to "employer",
            "喜欢" to "likes", "爱好" to "likes", "偏好" to "likes", "口味" to "likes", "likes" to "likes", "like" to "likes",
            "不喜欢" to "dislikes", "讨厌" to "dislikes", "dislikes" to "dislikes",
            "计划" to "plan", "打算" to "plan", "plan" to "plan",
            "事件" to "event", "经历" to "event", "event" to "event",
            "饮食偏好" to "likes", "饮品偏好" to "likes",
        )
    }
}
