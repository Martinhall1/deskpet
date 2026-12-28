package com.deskpet.eyes.core.memory

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.ai.ChatMsg
import com.deskpet.eyes.core.ai.LlmGateway
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.core.domain.MemoryType
import com.deskpet.eyes.core.household.MemoryScopeContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Phase 6：会话结束/累计 4 条用户消息后的「模型驱动记忆整理」。
 *
 * 分工（Phase 6.4）：
 * - 本地 0.6B 只做异步候选提取（memory_candidates，不直接落库），作为不可信参考；
 * - 云端 Flash 使用固定 18 条记忆管理原则 + 数据契约，结合已知实体/关系/相关记忆/时间，
 *   输出统一决策 v2（ADD/UPDATE/MERGE/LINK/SUPERSEDE/RESOLVE/FORGET/SKIP/PENDING）；
 * - 程序（MemoryDecisionWriter）负责来源校验、身份归属、实体/关系/时间/版本/推论隔离与事务；
 * - Review 修复：进度只在全部写入完成后推进（R3）；只处理本批相关 PENDING（R4）；
 *   逐条决策映射到消息状态（R5）；事件/画像按说话人归属（R2）。
 */
class MemoryConsolidator(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_memory", Context.MODE_PRIVATE)
    private val repos = SqliteRepositories.get(appCtx)
    private val memory = MemoryManager(appCtx)

    fun enabled(): Boolean = prefs.getBoolean("consolidate_enabled", true)

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean("consolidate_enabled", on).apply()
        Log.i(TAG, "MEM_CONSOLIDATE_ENABLED $on")
    }

    fun model(): String = prefs.getString("consolidate_model", DEFAULT_MODEL) ?: DEFAULT_MODEL

    fun setModel(id: String) {
        prefs.edit().putString("consolidate_model", id.trim().ifBlank { DEFAULT_MODEL }).apply()
    }

    fun consolidatedUntil(): Long = prefs.getLong("consolidated_until_ts", 0L)

    /**
     * Phase 9.8 整理游标（messages 自增 id）。
     * 旧版只有 ts 游标：同时间戳多条消息会遗漏，且 recent(400) 窗口外的旧消息永远进不了整理队列。
     * 首次运行从旧 ts 游标迁移（取 ts<=until 的最后一条消息 id），保持既有进度不重复收费。
     */
    private fun cursorRowId(): Long {
        val cached = prefs.getLong("consolidated_until_rowid", -1L)
        // 一致性校验/修复：游标对应 ts 游标处的消息 rowid；若缓存值异常回退（小于该值，
        // 例如旧版 backfill 误推进），修复为 ts 推导值，防止已处理消息重新进入队列重复收费。
        val consistent = try { repos.messages.rowIdAtOrBefore(consolidatedUntil()) } catch (_: Exception) { 0L }
        if (cached >= consistent) return cached
        prefs.edit().putLong("consolidated_until_rowid", consistent).apply()
        Log.i(TAG, "MEM_CURSOR_REPAIRED rowid=$consistent prev=$cached until_ts=${consolidatedUntil()}")
        return consistent
    }

    /**
     * 未整理的用户消息（跨会话、跨重启累计）：
     * - 全表按 (ts,id) 升序扫描（不再受 recent(400) 窗口限制）；
     * - 仅 real 数据类（mock/debug/注入测试不进整理）；
     * - 包含游标之后的新消息 + 游标之前仍为 WAIT_CLOUD 的滞留消息（until 误推进的积压可重新进入队列）；
     * - 排除噪声文本、已遗忘来源、记忆关闭期间消息。
     */
    fun pendingUserMessages(): List<com.deskpet.eyes.core.domain.Message> {
        val enabledSince = try { memory.memoryEnabledSince() } catch (_: Exception) { 0L }
        return try {
            repos.messages.pendingForConsolidation(cursorRowId(), enabledSince).filter {
                !isNoise(it.text) && !PendingRecall.hasDeletedSource(appCtx, it.id)
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 历史补处理清单（Phase 9.8 §七，仅显式授权触发）：
     * 从未被云端整理过的真实用户消息（无 turn_state 或 WAIT_CLOUD）——即旧 ts 游标时代
     * 被跳过/滞留的全部消息；已 SKIPPED/WRITTEN/INFERRED 的不重复处理（不重复收费）。
     */
    fun backfillCandidates(): List<com.deskpet.eyes.core.domain.Message> = try {
        repos.messages.backfillCandidates().filter { !isNoise(it.text) && !PendingRecall.hasDeletedSource(appCtx, it.id) }
    } catch (_: Exception) {
        emptyList()
    }

    /** R1：messages 用 uuid 查询说话人，不用自增 id。 */
    private fun speakerOf(messageId: String): String = try {
        DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT speaker FROM messages WHERE uuid=?", arrayOf(messageId),
        ).use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() && it != "unknown" } ?: "" else ""
        }
    } catch (_: Exception) {
        ""
    }

    /** Phase 9.8：该消息是否已在之前的整理批次中成功写入过记忆（防批次窗口重叠重复提取）。 */
    private fun hasWrittenState(messageId: String): Boolean = try {
        DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT 1 FROM memory_turn_state WHERE message_id=? AND state IN ('WRITTEN','INFERRED') LIMIT 1",
            arrayOf(messageId),
        ).use { it.moveToFirst() }
    } catch (_: Exception) {
        false
    }

    private fun isNoise(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        if (t.contains("测试第") || t.startsWith("DEBUG")) return true
        if (t.contains("测试主动关怀语音")) return true
        return false
    }

    @Volatile private var running = false

    @Volatile private var lastModelError = ""

    /**
     * 执行一次整理。
     * @param force true 时忽略「至少 4 条」限制（记忆页手动触发/调试/验收）；仍按未整理消息为准。
     * 少量消息闲置超过 [STALE_PENDING_MS] 也会触发（避免少量真实对话长期滞留）。
     */
    fun consolidate(conversationId: String = "", sessionId: Long = -1L, force: Boolean = false): JSONObject {
        val result = JSONObject()
        if (!memory.isMemoryAllowed()) return result.put("ok", false).put("reason", "memory_disabled")
        if (!enabled() && !force) return result.put("ok", false).put("reason", "disabled")
        if (running) return result.put("ok", false).put("reason", "running")
        val pending = pendingUserMessages()
        // Phase 9.8.1：闲置判定走可注入时钟（DevClock，生产 offset=0 等价真实时间），
        // 便于在隔离验收中用 clock add 模拟 30 分钟闲置而不必真实等待。
        val staleOldest = pending.isNotEmpty() &&
            com.deskpet.eyes.core.dev.DevClock.now() - pending.first().createdAt > STALE_PENDING_MS
        if (!force && pending.size < MIN_USER_MSGS && !staleOldest) {
            return result.put("ok", false).put("reason", "insufficient").put("pending", pending.size).put("need", MIN_USER_MSGS)
        }
        if (pending.isEmpty()) return result.put("ok", false).put("reason", "no_pending").put("pending", 0)
        val batch = pending.take(MAX_BATCH_USERS)
        return runBatch(batch, pending.size, conversationId, sessionId)
    }

    /**
     * Phase 9.8 §七 历史补处理：对从未被云端整理过的真实用户消息小批量补整理。
     * 每批一次模型调用；一批失败即停止并保留剩余队列（不伪装完成）；只处理无终态
     * turn_state 的消息，已处理过的不重复收费。返回逐批结果与剩余数量。
     */
    fun backfill(maxBatches: Int = 6): JSONObject {
        val out = JSONObject().put("ok", true).put("batches", JSONArray())
        if (!memory.isMemoryAllowed()) return out.put("ok", false).put("reason", "memory_disabled")
        // 整个多批循环持有 running 锁（runBatch 不再单独管理），防止队列中的并发 backfill
        // 在批次间隙插入导致同一消息被两个任务同时处理（重复提取）。
        if (running) return out.put("ok", false).put("reason", "running")
        running = true
        try {
            val all = backfillCandidates()
            out.put("candidates", all.size)
            if (all.isEmpty()) return out.put("processed", 0).put("remaining", 0)
            var processed = 0
            var i = 0
            val batches = JSONArray()
            while (i < all.size && i / MAX_BATCH_USERS < maxBatches.coerceAtLeast(1)) {
                val batch = all.subList(i, minOf(i + MAX_BATCH_USERS, all.size))
                val r = runBatch(batch, all.size - i, "backfill", -1L, advanceCursor = false, manageFlag = false)
                batches.put(r)
                if (!r.optBoolean("ok", false)) {
                    out.put("stopped_reason", r.optString("reason", "batch_failed"))
                    break
                }
                processed += batch.size
                i += batch.size
            }
            out.put("batches", batches).put("processed", processed).put("remaining", all.size - processed)
            Log.i(TAG, "MEM_BACKFILL processed=$processed remaining=${all.size - processed} batches=${batches.length()}")
            return out
        } finally {
            running = false
        }
    }

    /**
     * 单批整理：构建转录 → 模型决策 → 校验写入 → 逐消息状态 → （可选）推进游标。
     * 仅全部写入完成后才推进；历史补处理 [advanceCursor]=false（消息靠终态 turn_state 退出队列，
     * 绝不动共享整理游标，避免把游标拉回旧消息导致已处理消息重新排队）。
     */
    private fun runBatch(
        batch: List<com.deskpet.eyes.core.domain.Message>, pendingCount: Int,
        conversationId: String, sessionId: Long, advanceCursor: Boolean = true,
        manageFlag: Boolean = true,
    ): JSONObject {
        val result = JSONObject()
        if (manageFlag) running = true
        try {
        val fromTs = batch.first().createdAt
        val toTs = batch.last().createdAt
        // 转录窗口按时间范围全量取（旧版 recent(400) 窗口装不下历史补处理的长跨度批次）
        // Phase 9.8.1 P0-4：整理转录只喂「用户」消息；助手回复不进入整理输入，
        // 从根上避免助手建议（如“晚上可以吃粥”“西湖/灵隐寺”）被模型写成用户计划/偏好。
        val window = try {
            repos.messages.between(fromTs, toTs, 500).filter {
                it.role == "user" && !isNoise(it.text)
            }
        } catch (_: Exception) {
            batch
        }
        val transcript = buildTranscript(window)
        if (transcript.length < 8) return result.put("ok", false).put("reason", "too_short")
        val batchSpeakers = batch.map { speakerOf(it.id) }.filter { it.isNotBlank() }.toSet()
        val batchOwner = if (batchSpeakers.size == 1) batchSpeakers.first() else ""
        val engine = try { MemoryDecisionEngine.get(appCtx) } catch (_: Exception) { null }
        val hints = ArrayList<JSONObject>()
        val prePendingHints = ArrayList<JSONObject>()
        try {
            engine?.candidatesFor(batch.map { it.id })?.let { hints.addAll(it) }
            val pendingHints = engine?.pendingCandidates(6).orEmpty()
            prePendingHints.addAll(pendingHints)
            hints.addAll(pendingHints)
        } catch (_: Exception) {
        }
        val input = buildModelInput(transcript, batch, hints, batchSpeakers)
        val t0 = System.currentTimeMillis()
        val parsed = callModel(input)
        val ms = System.currentTimeMillis() - t0
        if (parsed == null) {
            Log.i(TAG, "MEM_CONSOLIDATE_FAIL ms=$ms pending=$pendingCount")
            try {
                com.deskpet.eyes.core.metrics.RuntimeStats.event("mem_fail", ms = ms, meta = org.json.JSONObject().put("where", "consolidate").put("reason", "model_failed"))
            } catch (_: Exception) {
            }
            return result.put("ok", false).put("reason", "model_failed").put("ms", ms).put("pending", pendingCount)
                .put("error", lastModelError)
        }
        // 统一决策 v2：decisions；兼容旧 facts 字段
        val decisionsArr = JSONArray()
        parsed.optJSONArray("decisions")?.let { da ->
            for (i in 0 until minOf(da.length(), 24)) da.optJSONObject(i)?.let { decisionsArr.put(it) }
        }
        if (decisionsArr.length() == 0) {
            val arr = parsed.optJSONArray("facts") ?: JSONArray()
            for (i in 0 until minOf(arr.length(), MAX_FACTS)) {
                val o = arr.optJSONObject(i) ?: continue
                val content = o.optString("content").trim().take(200)
                if (content.length < 4) continue
                val cat = MemoryDecision.mapLegacyCategory(o.optString("type"), "", content)
                decisionsArr.put(
                    JSONObject().put("action", "ADD").put("category", cat).put("subject", "SELF")
                        .put("key", "").put("value", content)
                        .put("importance", o.optDouble("importance", 0.6)).put("confidence", 0.8)
                        .put("source_msg_id", "")
                )
            }
        }
        // Phase 9.8.1 P0-4 本地校验：用户事实必须引用至少一条「用户」消息——
        // 仅引用「助手」消息的决策视为把助手建议当作用户事实，直接拒绝（assistant_as_source），不写入。
        val userMsgIds = batch.map { it.id }.toSet()
        val checkedArr = JSONArray()
        var assistantSrcRejected = 0
        for (i in 0 until decisionsArr.length()) {
            val d = decisionsArr.optJSONObject(i) ?: continue
            val refs = ArrayList<String>()
            d.optString("source_msg_id", "").ifBlank { null }?.let { refs.add(it) }
            d.optJSONArray("source_message_ids")?.let { a -> for (j in 0 until a.length()) a.optString(j).takeIf { it.isNotBlank() }?.let { refs.add(it) } }
            val hasUserRef = refs.any { it in userMsgIds }
            if (!hasUserRef && refs.isNotEmpty()) {
                assistantSrcRejected++
                Log.i(TAG, "MEM_DECISION_REJECT assistant_as_source action=${d.optString("action")}")
                continue
            }
            checkedArr.put(d)
        }
        while (decisionsArr.length() > 0) decisionsArr.remove(0)
        for (i in 0 until checkedArr.length()) decisionsArr.put(checkedArr.optJSONObject(i))
        // 应用决策（逐条校验与写入）；失败/异常时不推进进度
        val applyRes = try {
            memory.applyDecisions(
                decisionsArr, "consolidate:$fromTs-$toTs", "cloud",
                batchOwner.ifBlank { null }, batch.map { it.id }.toSet(),
                autoEvents = (parsed.optJSONArray("events")?.length() ?: 0) == 0,
            )
        } catch (e: Exception) {
            Log.w(TAG, "MEM_CONSOLIDATE_APPLY_FAIL ${e.javaClass.simpleName}")
            return result.put("ok", false).put("reason", "apply_failed").put("ms", ms)
        }
        if (!applyRes.optBoolean("ok", true)) {
            return result.put("ok", false).put("reason", "apply_failed").put("ms", ms).put("apply", applyRes)
        }
        val kept = applyRes.optInt("created") + applyRes.optInt("updated")
        val rejected = applyRes.optInt("failed")
        // 逐条决策结果 → 每条消息的状态与成功标记（Review R5）
        val perMsgWritten = HashMap<String, Boolean>()
        val perMsgOk = HashMap<String, Boolean>()
        val perMsgInferred = HashMap<String, Boolean>()
        val perMsgError = HashMap<String, String>()
        val referencedOkSources = HashSet<String>()
        val decisionDetail = JSONArray()
        val results = applyRes.optJSONArray("results") ?: JSONArray()
        for (i in 0 until results.length()) {
            results.optJSONObject(i)?.let { rr ->
                val idx = rr.optInt("index", -1)
                val dj = if (idx >= 0) decisionsArr.optJSONObject(idx) else null
                decisionDetail.put(
                    JSONObject().put("i", idx).put("action", rr.optString("action"))
                        .put("raw_action", dj?.optString("action") ?: "")
                        .put("category", rr.optString("category")).put("status", rr.optString("status"))
                        .put("err", rr.optString("error"))
                        .put("since", dj?.optString("subject_ref") ?: "")
                        .put("pred", dj?.optString("predicate", dj?.optString("key")) ?: "")
                        .put("obj", dj?.optString("object_ref") ?: "")
                        .put("label", dj?.optString("label") ?: "")
                        .put("ev", dj?.optString("evidence_type") ?: "")
                )
            }
        }
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val st = r.optString("status")
            val ok = r.optBoolean("ok", false)
            val written = r.optBoolean("written", false)
            val isInferred = st == "inferred"
            val sids = r.optJSONArray("source_msg_ids")
            val ids = ArrayList<String>()
            if (sids != null) for (j in 0 until sids.length()) sids.optString(j).takeIf { it.isNotBlank() }?.let { ids.add(it) }
            val fallbackSrc = decisionsArr.optJSONObject(r.optInt("index", -1))?.let { d ->
                d.optString("source_msg_id", "").ifBlank {
                    d.optJSONArray("source_message_ids")?.let { a -> if (a.length() > 0) a.optString(0) else "" } ?: ""
                }
            } ?: ""
            if (ids.isEmpty() && fallbackSrc.isNotBlank()) ids.add(fallbackSrc)
            for (sid in ids) {
                perMsgWritten[sid] = (perMsgWritten[sid] ?: false) || written
                perMsgOk[sid] = (perMsgOk[sid] ?: false) || ok
                if (isInferred) perMsgInferred[sid] = true
                if (!ok && r.optString("error").isNotBlank()) perMsgError.putIfAbsent(sid, r.optString("error"))
                if (ok && ST_OK_FOR_VALIDATE.contains(st)) referencedOkSources.add(sid)
            }
        }
        val saved = JSONArray()
        for (i in 0 until decisionsArr.length()) {
            val d = decisionsArr.optJSONObject(i) ?: continue
            if (d.optString("value").isNotBlank()) {
                saved.put(
                    JSONObject().put("op", d.optString("action", "ADD"))
                        .put("type", d.optString("category", "FACT"))
                        .put("len", d.optString("value").length)
                )
            }
        }
        // 事件时间线（每件事保留历史；已解决不再追问）；事件归属按来源消息说话人
        var eventsSaved = 0
        try {
            val es0 = MemoryEventStore(appCtx)
            val preOpenIds = HashSet<String>()
            val preOwners: List<String> = when {
                batchSpeakers.isNotEmpty() -> batchSpeakers.toList()
                batchOwner.isNotBlank() -> listOf(batchOwner)
                else -> listOf("")
            }
            for (o in preOwners) {
                try {
                    MemoryScopeContext.withScopedOwner(o) { es0.openEvents(12) }.forEach { preOpenIds.add(it.id) }
                } catch (_: Exception) {
                }
            }
            eventsSaved = writeEvents(parsed.optJSONArray("events"), batch, batchSpeakers, batchOwner)
            // 模型用决策（如 UPDATE/SUPERSEDE predicate=completed）表达了“已解决”，但 events 未给出同系列 DONE 时，
            // 只把本批之前就已存在的进行中事件按标题/摘要重叠标记为 DONE（绝不关闭本批新建的事件）。
            syncCompletionDecisions(decisionsArr, batchSpeakers, batchOwner, preOpenIds)
            // 计划/事件类决策若在 events 中没有对应条目（模型偶发省略），由程序按决策补齐事件时间线
            eventsSaved += ensureDecisionEvents(decisionsArr, batchSpeakers, batchOwner, batch)
        } catch (_: Exception) {
        }
        // 交流偏好：缓慢学习（同一位已确认成员才学习）
        var traitsSaved = 0
        try {
            if (batchOwner.isNotBlank()) {
                MemoryScopeContext.withScopedOwner(batchOwner) {
                    val traitsArr = parsed.optJSONArray("traits") ?: JSONArray()
                    val growth = com.deskpet.eyes.core.persona.PersonaGrowth.get(appCtx)
                    for (i in 0 until minOf(traitsArr.length(), 5)) {
                        val o = traitsArr.optJSONObject(i) ?: continue
                        val key = o.optString("key").trim().lowercase().take(40)
                        val value = o.optString("value").trim().take(80)
                        if (key.length < 2 || value.length < 2) continue
                        if (growth.learn(key, value, o.optDouble("confidence", 0.6).toFloat(), "consolidate")) traitsSaved++
                    }
                }
            }
        } catch (_: Exception) {
        }
        // 关注点 / 情绪（短期状态，不写长期事实）
        try {
            val focusArr = parsed.optJSONArray("focus") ?: JSONArray()
            val emotion = parsed.optString("user_emotion", "").trim().take(20)
            val focus = JSONArray()
            for (i in 0 until minOf(focusArr.length(), 3)) {
                val s = focusArr.optString(i).trim().take(60)
                if (s.isNotEmpty()) focus.put(s)
            }
            val p = appCtx.getSharedPreferences("deskpet_mem2", Context.MODE_PRIVATE)
            p.edit().putString("focus_items", focus.toString()).putString("last_emotion", emotion)
                .putLong("focus_at", System.currentTimeMillis()).apply()
        } catch (_: Exception) {
        }
        // 画像：仅本批只有单一已确认说话人时同步（未知身份的画像由逐条决策按来源写入待归属，可被声纹迟到精确归属，
        // 避免无来源的画像数组在未知身份下无法归属或混入他人核心画像）
        try {
            if (batchSpeakers.size == 1 && batchOwner.isNotBlank()) {
                val profileArr = parsed.optJSONArray("profile") ?: JSONArray()
                val tmpTomb = try { memory.tombstoneTerms() } catch (_: Exception) { emptyList() }
                MemoryScopeContext.withScopedOwner(batchOwner) {
                    for (i in 0 until minOf(profileArr.length(), 5)) {
                        val o = profileArr.optJSONObject(i) ?: continue
                        val k = o.optString("key").trim().take(20)
                        val v = o.optString("value").trim().take(60)
                        if (k.isEmpty() || v.isEmpty() || SENSITIVE.containsMatchIn(v)) continue
                        // 已遗忘内容不得通过画像数组复活
                        if (MemoryRules.isTombstoned(k + v, tmpTomb) || memory.containsTombstone(v, tmpTomb)) continue
                        // 与决策入口共用同一画像短值校验，避免把说话人标签/长句写进画像；保留已有来源记忆链接
                        val (pk, pv) = memory.decisionProfile("PROFILE", k, v)
                        if (pk != null && pv != null) {
                            try { repos.profiles.put(pk, pv, 0.8f, null) } catch (_: Exception) {}
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        // 生命周期收尾（Review R4/R5）：逐消息状态；只处理本批引用到的 PENDING 候选
        try {
            for (m in batch) {
                val written = perMsgWritten[m.id] == true
                val ok = perMsgOk[m.id] == true
                val inferred = perMsgInferred[m.id] == true
                val state = when {
                    written -> "WRITTEN"
                    inferred -> "INFERRED"
                    ok -> "SKIPPED"
                    perMsgError.containsKey(m.id) -> "SKIPPED"
                    else -> "SKIPPED"
                }
                engine?.markTurnStateUpsert(m.id, m.sessionId, state, perMsgError[m.id] ?: "")
                engine?.markCandidates(listOf(m.id), if (written) "VALIDATED" else "REJECTED")
            }
            // 之前批次遗留的 PENDING 候选：只有在本批被明确引用并校验成功时才按候选 id 精确结案；
            // 本批新产生的 ambiguous/PENDING 候选保持待澄清，不因同批其他决策成功而被一并清除。
            val resolveIds = ArrayList<String>()
            val batchIds = batch.map { it.id }.toSet()
            for (h in prePendingHints) {
                val sid = h.optString("source_msg_id")
                val cid = h.optString("id")
                if (cid.isNotBlank() && sid.isNotBlank() && sid !in batchIds && referencedOkSources.contains(sid)) {
                    resolveIds.add(cid)
                }
            }
            if (resolveIds.isNotEmpty()) {
                engine?.resolvePendingCandidateIds(resolveIds.distinct(), "RESOLVED")
            }
        } catch (_: Exception) {
        }
        // R3：全部实际写入完成后才推进整理进度。
        // Phase 9.8：改用 (ts, rowid) 复合游标——只推进到本批实际处理的最旧消息边界，
        // 同时间戳的其他消息下一轮继续处理（不遗漏）；WAIT_CLOUD 滞留消息已由本批终态标记自然退出队列。
        if (advanceCursor) {
            val prevUntil = consolidatedUntil()
            val lastRowId = repos.messages.rowIdOf(batch.last().id)
            val prevRowId = cursorRowId()
            if (lastRowId >= 0L) {
                // rowid 推进到本批最末消息（单调不减）：同 ts 分组内其余消息靠 id>cursor 继续覆盖，
                // 不会因 toTs==prevUntil 而整批滞留重复收费；rowid 查询失败时保持原游标。
                prefs.edit()
                    .putLong("consolidated_until_ts", maxOf(prevUntil, toTs))
                    .putLong("consolidated_until_rowid", maxOf(prevRowId, lastRowId))
                    .apply()
            }
        }
        prefs.edit().putLong("consolidate_last_at", System.currentTimeMillis()).apply()
        try {
            com.deskpet.eyes.core.metrics.LatencyRegistry.record("mem_consolidate", ms)
        } catch (_: Exception) {
        }
        Log.i(
            TAG,
            "MEM_CONSOLIDATE ok=true users=${batch.size} decisions=${decisionsArr.length()} kept=$kept rejected=$rejected " +
                "events=$eventsSaved traits=$traitsSaved ms=$ms model=${model()} pending_left=${pendingUserMessages().size}",
        )
        try {
            com.deskpet.eyes.core.metrics.RuntimeStats.event(
                "mem_consolidate", ms = ms,
                meta = org.json.JSONObject().put("users", batch.size).put("decisions", decisionsArr.length())
                    .put("kept", kept).put("rejected", rejected).put("events", eventsSaved),
            )
            com.deskpet.eyes.core.metrics.RuntimeStats.event(
                "model_call", ms = ms, source = com.deskpet.eyes.core.metrics.RuntimeStats.SRC_AUTO,
                meta = org.json.JSONObject().put("kind", "memory_decide").put("task", "memory_decide").put("model", model()).put("ok", true),
            )
        } catch (_: Exception) {
        }
        return result.put("ok", true).put("users", batch.size).put("decisions", decisionsArr.length())
            .put("assistant_src_rejected", assistantSrcRejected)
            .put("kept", kept).put("rejected", rejected).put("events", eventsSaved)
            .put("traits", traitsSaved).put("ms", ms).put("model", model())
            .put("apply", applyRes).put("decisions_detail", decisionDetail)
            // Phase 9.8 调试：模型原始结构化输出（截断），用于定位决策被拒绝原因
            .put("model_raw", parsed.toString().take(1500))
            .put("saved", saved).put("pending_left", pendingUserMessages().size)
            .put("until_ts", consolidatedUntil())
        } finally {
            if (manageFlag) running = false
        }
    }

    // ---------------- 提示词输入 ----------------

    private fun buildModelInput(
        transcript: String, batch: List<com.deskpet.eyes.core.domain.Message>,
        hints: List<JSONObject>, batchSpeakers: Set<String>,
    ): String {
        val sb = StringBuilder()
        sb.append("当前时间：").append(formatNow()).append('\n')
        sb.append("对话（仅用户消息带真实消息 id；source_message_ids 必须引用这些 id）：\n")
        sb.append(transcript.take(3600)).append('\n')
        // 已知实体/关系/推论/相关记忆：按本批参与者可见范围汇总（混合说话人时取并集去重）
        val ownerScopes: List<String> = when {
            batchSpeakers.size > 1 -> batchSpeakers.toList()
            batchSpeakers.size == 1 -> listOf(batchSpeakers.first())
            else -> listOf("")
        }
        val es = MemoryEntityStore(appCtx)
        val entityLines = LinkedHashSet<String>()
        val relationLines = LinkedHashSet<String>()
        val historyRelLines = LinkedHashSet<String>()
        val inferenceLines = LinkedHashSet<String>()
        for (owner in ownerScopes) {
            MemoryScopeContext.withScopedOwner(owner) {
                es.promptEntitiesBlock(14).lines().drop(1).forEach { if (it.isNotBlank()) entityLines.add(it) }
                es.promptRelationsBlock(24).lines().drop(1).forEach { if (it.isNotBlank()) relationLines.add(it) }
                es.promptInferencesBlock(6).lines().drop(1).forEach { if (it.isNotBlank()) inferenceLines.add(it) }
            }
        }
        if (entityLines.isNotEmpty()) {
            sb.append("已知实体（只能用这些真实 id，不能编造 id）：\n")
            entityLines.take(20).forEach { sb.append(it).append('\n') }
        }
        if (relationLines.isNotEmpty()) {
            sb.append("当前关系（ACTIVE；关系变化请保留历史，不要重复建立同一关系）：\n")
            relationLines.take(28).forEach { sb.append(it).append('\n') }
        }
        if (inferenceLines.isNotEmpty()) {
            sb.append("已有未确认推论（仅供参考，不得当作事实或作为证据反复强化）：\n")
            inferenceLines.take(6).forEach { sb.append(it).append('\n') }
        }
        // 现有事件时间线（让模型复用同一 series、识别已解决状态与相似旧事件）
        val eventLines = LinkedHashSet<String>()
        for (owner in ownerScopes) {
            MemoryScopeContext.withScopedOwner(owner) {
                try {
                    val es2 = MemoryEventStore(appCtx)
                    for (e in es2.recent(12)) {
                        eventLines.add(
                            "- series=${e.seriesKey} | status=${e.status.wire} | title=${e.title.take(30)}" +
                                (if (e.summary.isNotBlank()) " | ${e.summary.take(50)}" else "")
                        )
                    }
                } catch (_: Exception) {
                }
            }
        }
        if (eventLines.isNotEmpty()) {
            sb.append("现有事件（同一件事请复用同一 series；已解决/完成的保持 DONE；新的类似问题用新 series 并填 related_series）：\n")
            eventLines.take(12).forEach { sb.append(it).append('\n') }
        }
        // 已有相关记忆（真实 id，供 UPDATE/SUPERSEDE/MERGE/RESOLVE/FORGET 引用）
        val mems = collectRelatedMemories(ownerScopes, transcript)
        if (mems.isNotEmpty()) {
            sb.append("已有相关记忆（只能引用其中真实 id；与当前对话无关的不要改动）：\n")
            for (m in mems) {
                sb.append("- id=").append(m.id).append(" | type=").append(m.type.name)
                if (!m.subjectRef.startsWith("self:")) sb.append(" | subject_ref=").append(m.subjectRef)
                if (m.predicate.isNotBlank()) sb.append(" | predicate=").append(m.predicate)
                if (m.objectRef.isNotBlank()) sb.append(" | object_ref=").append(m.objectRef)
                sb.append(" | ").append(m.content.take(90)).append('\n')
            }
        }
        if (hints.isNotEmpty()) {
            sb.append("[本地候选（未验证，仅供参考；与对话不符请忽略/输出SKIP，严禁照抄）]\n")
            for (h in hints.take(10)) {
                sb.append("- [").append(h.optString("source_msg_id")).append("] ")
                    .append(h.optString("category")).append(" | ")
                    .append(h.optString("key")).append(" | ")
                    .append(h.optString("value").take(80)).append('\n')
            }
        }
        return sb.toString()
    }

    private fun collectRelatedMemories(ownerScopes: List<String>, transcript: String): List<com.deskpet.eyes.core.domain.Memory> {
        val all = LinkedHashMap<String, com.deskpet.eyes.core.domain.Memory>()
        for (owner in ownerScopes) {
            MemoryScopeContext.withScopedOwner(owner) {
                try {
                    for (m in repos.memories.listActive(limit = 200)) all.putIfAbsent(m.id, m)
                } catch (_: Exception) {
                }
            }
        }
        if (all.isEmpty()) return emptyList()
        val tokens = MemoryRules.keywordsOf(transcript).split(",").filter { it.length >= 2 }
        val scored = all.values.map { m ->
            val hay = m.content + " " + m.keywords
            var s = m.importance
            for (t in tokens) if (hay.contains(t)) s += 1.5f
            m to s
        }.sortedByDescending { it.second }
        return scored.filter { it.second >= 1.2f }.take(16).map { it.first }
            .ifEmpty { scored.take(6).map { it.first } }
    }

    private fun formatNow(): String = try {
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm EEE", java.util.Locale.CHINA).format(java.util.Date())
    } catch (_: Exception) {
        System.currentTimeMillis().toString()
    }

    /**
     * 转录构建：只保留全部用户消息（每条最多 160 字），带真实消息 id/说话人/时间。
     * Phase 9.8.1 P0-4：不再注入助手回复，助手建议不得成为用户事实来源。
     */
    private fun buildTranscript(window: List<com.deskpet.eyes.core.domain.Message>): String {
        fun ts(ms: Long): String = try {
            java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(ms))
        } catch (_: Exception) {
            ""
        }
        fun line(m: com.deskpet.eyes.core.domain.Message, cap: Int): String {
            val spk = speakerOf(m.id)
            val who = when (spk) {
                "owner_male" -> "男主人"
                "owner_female" -> "女主人"
                else -> "未知说话人"
            }
            val savedTag = if (PendingRecall.hasActiveSource(appCtx, m.id) || hasWrittenState(m.id)) {
                " [此前已保存过相关记忆，请避免重复提取已有事实，只提取尚未保存的新信息]"
            } else ""
            return "用户[消息id=${m.id}][说话人=$who][时间=${ts(m.createdAt)}]：" + m.text.replace('\n', ' ').take(cap) + savedTag + "\n"
        }
        return buildString {
            for (m in window) {
                if (m.role == "user") append(line(m, 160))
            }
        }
    }

    private fun bindEventOwner(src: String, batchSpeakers: Set<String>, batchOwner: String): Pair<String, Boolean> {
        val real = src.isNotBlank() && try {
            DeskPetDb.get(appCtx).readableDatabase.rawQuery(
                "SELECT 1 FROM messages WHERE uuid=? AND deleted_at IS NULL LIMIT 1", arrayOf(src),
            ).use { it.moveToFirst() }
        } catch (_: Exception) {
            false
        }
        if (real) {
            val spk = speakerOf(src)
            return if (spk.isNotBlank()) spk to false else "" to true
        }
        return if (batchSpeakers.size > 1) "" to false
        else if (batchOwner.isNotBlank()) batchOwner to false
        else "" to true
    }

    private fun writeEvents(events: JSONArray?, batch: List<com.deskpet.eyes.core.domain.Message>, batchSpeakers: Set<String>, batchOwner: String): Int {
        if (events == null) return 0
        val tombstones = memory.tombstoneTerms()
        val eventStore = MemoryEventStore(appCtx)
        var saved = 0
        for (i in 0 until minOf(events.length(), 8)) {
            val o = events.optJSONObject(i) ?: continue
            val title = o.optString("title").trim().take(60)
            if (title.length < 2) continue
            if (SENSITIVE.containsMatchIn(title)) continue
            if (MemoryRules.isTombstoned(title, tombstones)) continue
            val summary = o.optString("summary").trim().take(120)
            if (summary.isNotBlank() && MemoryRules.isTombstoned(summary, tombstones)) continue
            val series = o.optString("series").trim().take(40)
            val srcRaw = o.optString("source_msg_id", "").trim()
            val src = if (srcRaw.isNotBlank() && batch.any { it.id == srcRaw }) srcRaw
            else if (srcRaw.isNotBlank() && isRealUserMessage(srcRaw)) srcRaw
            else if (batchSpeakers.size <= 1) batch.lastOrNull()?.id.orEmpty()
            else ""
            val (owner, pending) = bindEventOwner(src, batchSpeakers, batchOwner)
            var relatedEventId = ""
            val relSeries = o.optString("related_series", "").trim()
            if (relSeries.isNotBlank()) {
                try {
                    relatedEventId = MemoryScopeContext.withScopedOwner(owner) {
                        eventStore.lastOfSeries(relSeries)?.id ?: ""
                    }
                } catch (_: Exception) {
                }
            }
            val id = eventStore.append(
                title = title,
                status = EventStatus.from(o.optString("status")),
                summary = summary,
                seriesKey = series,
                source = "USER_STATEMENT",
                confidence = 0.8f,
                importance = 0.55f,
                ownerOverride = owner,
                ownerPending = pending,
                sourceMsgId = src,
                relatedEventId = relatedEventId,
            )
            if (id != null) {
                saved++
                if (summary.length >= 4) {
                    try {
                        MemoryScopeContext.withScopedOwner(owner) { eventStore.linkByContent(id, summary) }
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return saved
    }

    private fun eventTokens(text: String): Set<String> {
        val out = HashSet<String>()
        val lower = text.lowercase()
        Regex("[a-z0-9]{3,}").findAll(lower).forEach { out.add(it.value) }
        val cjk = lower.filter { it.code in 0x4E00..0x9FFF }
        for (i in 0 until cjk.length - 1) out.add(cjk.substring(i, i + 2))
        return out
    }

    private fun syncCompletionDecisions(decisions: JSONArray, batchSpeakers: Set<String>, batchOwner: String, preOpenIds: Set<String>) {
        if (preOpenIds.isEmpty()) return
        val completed = setOf("completed", "done", "resolved", "finished", "resolved_issue", "解决", "完成", "已完成", "已解决")
        val owners: List<String> = when {
            batchSpeakers.isNotEmpty() -> batchSpeakers.toList()
            batchOwner.isNotBlank() -> listOf(batchOwner)
            else -> listOf("")
        }
        val es = MemoryEventStore(appCtx)
        for (i in 0 until decisions.length()) {
            val d = MemoryDecision.fromJson(decisions.optJSONObject(i) ?: continue) ?: continue
            val pred = d.effectivePredicate().lowercase()
            val isDoneDecision = d.action == "RESOLVE" || pred in completed || d.label.lowercase() in completed
            if (!isDoneDecision && d.action != "RESOLVE") continue
            if (d.action == "RESOLVE" && pred in setOf("plan") && d.category == "PLAN" && d.value.isBlank()) continue
            val text = (d.label + " " + d.value).trim()
            if (text.length < 2) continue
            val tokens = eventTokens(text)
            if (tokens.isEmpty()) continue
            val src = d.effectiveSources().firstOrNull { s -> batchSpeakers.isNotEmpty() && isRealUserMessage(s) } ?: ""
            for (owner in owners) {
                try {
                    val open = MemoryScopeContext.withScopedOwner(owner) { es.openEvents(12) }.filter { it.id in preOpenIds }
                    for (e in open) {
                        val et = eventTokens(e.title + " " + e.summary)
                        val overlap = et.intersect(tokens)
                        if (overlap.size < 2 && overlap.none { it.length >= 4 }) continue
                        val (evOwner, evPending) = bindEventOwner(src, batchSpeakers, batchOwner)
                        es.append(
                            title = e.title, status = EventStatus.DONE,
                            summary = if (d.value.isNotBlank()) d.value.take(120) else "已解决",
                            seriesKey = e.seriesKey, source = "USER_STATEMENT",
                            confidence = d.confidence.coerceAtLeast(0.8f), importance = e.importance.coerceAtLeast(0.5f),
                            ownerOverride = evOwner.ifBlank { e.owner }, ownerPending = evPending && evOwner.isBlank(),
                            sourceMsgId = src, evidenceType = d.evidenceType,
                        )
                        Log.i(TAG, "MEM_EVENT_AUTO_DONE series=${e.seriesKey} overlap=${overlap.size}")
                        break
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun ensureDecisionEvents(decisions: JSONArray, batchSpeakers: Set<String>, batchOwner: String, batch: List<com.deskpet.eyes.core.domain.Message>): Int {
        val es = MemoryEventStore(appCtx)
        val completed = setOf("completed", "done", "resolved", "finished", "resolved_issue", "解决", "完成", "已完成", "已解决")
        val owners: List<String> = when {
            batchSpeakers.isNotEmpty() -> batchSpeakers.toList()
            batchOwner.isNotBlank() -> listOf(batchOwner)
            else -> listOf("")
        }
        var added = 0
        val eventish = setOf(
            "plan", "event", "issue", "problem", "problem_found", "bug", "task", "progress",
            "topic", "debug", "incident", "work_topic", "matter", "project", "plan_progress",
        )
        for (i in 0 until decisions.length()) {
            val d = MemoryDecision.fromJson(decisions.optJSONObject(i) ?: continue) ?: continue
            val pred = d.effectivePredicate().lowercase()
            val isEventishCat = d.category == "PLAN" || d.category == "EPISODIC" || pred in eventish || pred.startsWith("problem_")
            if (!isEventishCat) continue
            if (d.action == "RESOLVE" || d.action == "SKIP" || d.action == "FORGET") continue
            if (pred in completed) continue
            val text = (d.label + " " + d.key + " " + d.value).trim()
            if (text.length < 4) continue
            val tokens = eventTokens(text)
            if (tokens.isEmpty()) continue
            var covered = false
            var relatedId = ""
            for (owner in owners) {
                try {
                    val open = MemoryScopeContext.withScopedOwner(owner) { es.openEvents(20) }
                    if (open.any { e -> eventTokens(e.title + " " + e.summary + " " + e.seriesKey).let { et -> et.intersect(tokens).let { ov -> ov.size >= 2 || ov.any { t -> t.length >= 4 } } } }) {
                        covered = true
                        break
                    }
                } catch (_: Exception) {
                }
            }
            if (covered) continue
            // 关联到最近一个已解决/结束且内容相似的事件
            outer@ for (owner in owners) {
                try {
                    val recent = MemoryScopeContext.withScopedOwner(owner) { es.recent(30) }
                    for (e in recent) {
                        if (e.status != EventStatus.DONE && e.status != EventStatus.CANCELLED) continue
                        val ov = eventTokens(e.title + " " + e.summary).intersect(tokens)
                        if (ov.size >= 2 || ov.any { it.length >= 4 }) { relatedId = e.id; break@outer }
                    }
                } catch (_: Exception) {
                }
            }
            val src = d.effectiveSources().firstOrNull { s -> isRealUserMessage(s) }
                ?: (if (batchSpeakers.size <= 1) batch.lastOrNull()?.id.orEmpty() else "")
            val (owner, pending) = bindEventOwner(src, batchSpeakers, batchOwner)
            val genericPred = pred in setOf("plan", "event", "fact", "action", "issue", "problem", "task", "progress")
            val title = d.label.trim().ifBlank { d.key.trim() }.ifBlank { if (!genericPred && pred.isNotBlank()) d.effectivePredicate() else d.value.take(20) }.take(60)
            val series = d.label.trim().ifBlank { if (!genericPred) d.effectivePredicate() else "" }.ifBlank { title }
                .lowercase().replace(Regex("\\s+"), "_").take(40)
            val status = if (d.category == "PLAN") EventStatus.PLANNED else EventStatus.ACTIVE
            val id = es.append(
                title = title, status = status, summary = d.value.take(120), seriesKey = series,
                source = "USER_STATEMENT", confidence = d.confidence.coerceAtLeast(0.7f),
                importance = d.importance.coerceAtLeast(0.5f),
                ownerOverride = owner, ownerPending = pending, sourceMsgId = src,
                relatedEventId = relatedId, evidenceType = d.evidenceType,
            )
            if (id != null) {
                added++
                Log.i(TAG, "MEM_EVENT_FROM_DECISION status=${status.wire} related=${relatedId.isNotBlank()}")
            }
        }
        return added
    }

    private fun isRealUserMessage(uuid: String): Boolean = try {
        DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT role FROM messages WHERE uuid=? AND deleted_at IS NULL LIMIT 1", arrayOf(uuid),
        ).use { c -> c.moveToFirst() && (c.getString(0) ?: "") == "user" }
    } catch (_: Exception) {
        false
    }

    private fun callModel(modelInput: String): JSONObject? {
        val settings = com.deskpet.eyes.voice.VoiceStore(appCtx).load()
        // Phase 9.8：旧版 DashScope 原生 text-generation 端点已不稳定（真机实测全链路失败），
        // 切换到已验证可用的 OpenAI 兼容端点（与小爱/工具/评估同一通路）。
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", MemoryPrompts.cloudSystem(appCtx)))
            .put(JSONObject().put("role", "user").put("content", modelInput))
        var lastErr = ""
        // 瞬时网络抖动（DNS/连接复用失败）在真机上偶发 65ms 级快速失败：重试 2 次、退避 1.5s，避免整批积压
        for (attempt in 0..2) {
            val r = LlmGateway.get(appCtx).compatibleChat(
                task = LlmGateway.Tasks.CONSOLIDATE,
                model = model(),
                messages = messages,
                maxTokens = 1800,
                temperature = 0.0,
                timeoutSec = settings.idleTimeoutSec.coerceIn(12, 30),
                budgeted = false,
            )
            Log.i(TAG, "MEM_CONSOLIDATE_CALL ok=${r.ok} model=${r.model} tokens=${r.tokensIn}/${r.tokensOut} ms=${r.ms} err=${r.error} attempt=$attempt")
            if (r.ok) return parseFacts(r.content)
            lastErr = r.error
            if (attempt < 2) try { Thread.sleep(1500L) } catch (_: Exception) {}
        }
        lastModelError = lastErr
        return null
    }

    /** 从模型输出里抠出 JSON（容忍 ```json 包裹或前后多余文字）。 */
    private fun parseFacts(raw: String): JSONObject? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            try {
                val o = JSONObject(text.substring(start, end + 1))
                if (o.has("decisions") || o.has("facts") || o.has("events") || o.has("traits")) return o
            } catch (_: Exception) {
            }
        }
        val aStart = text.indexOf('[')
        val aEnd = text.lastIndexOf(']')
        if (aStart >= 0 && aEnd > aStart) {
            try {
                return JSONObject().put("facts", JSONArray(text.substring(aStart, aEnd + 1)))
            } catch (_: Exception) {
            }
        }
        return null
    }

    fun statsJson(): String {
        val last = prefs.getLong("consolidate_last_at", 0L)
        val pending = pendingUserMessages()
        return JSONObject()
            .put("enabled", enabled())
            .put("model", model())
            .put("pending_users", pending.size)
            .put("backfill_candidates", backfillCandidates().size)
            .put("need", MIN_USER_MSGS)
            .put("consolidated_until_ts", consolidatedUntil())
            .put("cursor_rowid", cursorRowId())
            .put("oldest_pending_age_min",
                if (pending.isNotEmpty()) (com.deskpet.eyes.core.dev.DevClock.now() - pending.first().createdAt) / 60_000L else -1)
            .put("last_age_min", if (last > 0) (com.deskpet.eyes.core.dev.DevClock.now() - last) / 60_000L else -1)
            .put("latency", com.deskpet.eyes.core.metrics.LatencyRegistry.stats("mem_consolidate"))
            .put("note", "会话结束后异步整理；>=4条或最老积压闲置30分钟触发；全表(ts,id)游标分页；WAIT_CLOUD滞留自动回队；进度仅在写入完成后推进")
            .toString()
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val DEFAULT_MODEL = "qwen-flash"
        private const val MIN_USER_MSGS = 4
        private const val MAX_BATCH_USERS = 12
        private const val MAX_FACTS = 8
        /** 最老未整理消息闲置超过该时长即触发整理（少量消息不滞留）。 */
        private const val STALE_PENDING_MS = 30 * 60_000L

        /**
         * Phase 9.8.1 P0-7：常驻轻量调度——每 10 分钟检查一次，存在未整理消息才调用 consolidate()，
         * 由 consolidate 内部的「>=4 条或最老积压闲置 30 分钟」判定真正执行。
         * 解决「30 分钟闲置判断只是函数内部逻辑、无任何定时调用者」的问题。
         */
        private val scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "deskpet-mem-scheduler").apply { isDaemon = true }
        }

        @Volatile private var schedulerStarted = false

        @Synchronized
        fun ensureScheduler(ctx: Context) {
            if (schedulerStarted) return
            schedulerStarted = true
            val appCtx = ctx.applicationContext
            scheduler.scheduleWithFixedDelay({
                try {
                    val c = MemoryConsolidator(appCtx)
                    val pending = c.pendingUserMessages()
                    Log.i(TAG, "MEM_SCHEDULER_TICK pending=${pending.size}")
                    if (pending.isNotEmpty()) {
                        c.consolidate()
                    }
                } catch (_: Exception) {
                }
            }, 5L, 10L, java.util.concurrent.TimeUnit.MINUTES)
            Log.i(TAG, "MEM_SCHEDULER_STARTED interval=10min")
        }
        private val ST_OK_FOR_VALIDATE = setOf("created", "updated", "linked", "merged", "duplicate", "resolved", "ended", "forgotten")
        private val SENSITIVE = Regex("(密码|验证码|银行卡|信用卡|身份证|api\\s*key|apikey|密钥|口令|支付密码)", RegexOption.IGNORE_CASE)
    }
}
