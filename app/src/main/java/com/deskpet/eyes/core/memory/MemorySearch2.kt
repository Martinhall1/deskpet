package com.deskpet.eyes.core.memory

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.ai.ChatMsg
import com.deskpet.eyes.core.ai.LlmGateway
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.domain.Memory
import com.deskpet.eyes.core.household.MemoryScopeContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * P5.4 混合召回：关键词 + 本地向量 + 时间 + 人物 + 重要度（+ 必要时一次云端语义重排）。
 *
 * 原则：
 * - 默认全本地（BGE 向量 + 关键词打分），不增加云端串行请求；
 * - 只有显式检索（用户直接问"记不记得…"）且本地命中弱时才调用一次低成本模型重排，并受预算约束、带 5 分钟缓存；
 * - 已删除/已过期/已遗忘（墓碑）的记忆不会作为当前事实返回；
 * - 只召回当前身份可见的记忆（本人 + 家庭共享）。
 */
class MemorySearch2(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val repos = SqliteRepositories.get(appCtx)
    private val vectors = MemoryVectorStore(appCtx)
    private val events = MemoryEventStore(appCtx)
    private val prefs = appCtx.getSharedPreferences("deskpet_mem2", Context.MODE_PRIVATE)

    data class Hit(val memory: Memory, val score: Float, val reasons: String)

    data class Result(
        val hits: List<Hit>,
        val retrieval: String,
        val ms: Long,
        val candidates: Int,
        val vectorHits: Int,
        val cloudRerank: Boolean,
        val openEventBoost: Int,
    )

    fun search(queryRaw: String, limit: Int = 8, allowCloudRerank: Boolean = false): Result {
        val t0 = System.currentTimeMillis()
        val query = queryRaw.trim()
        if (query.isEmpty()) {
            val list = try {
                repos.memories.listActive(limit = limit)
            } catch (_: Exception) {
                emptyList()
            }
            return Result(list.map { Hit(it, it.importance, "recent") }, "recent", 0, list.size, 0, false, 0)
        }
        val baseTerms = MemoryManager(appCtx).expandTerms(query)
        val actives = try {
            repos.memories.listActive(limit = 1000)
        } catch (_: Exception) {
            emptyList()
        }
        // Phase 6.4：实体/关系感知（当前关系、历史关系、别名、一跳关联、时间范围）
        val entityStore = MemoryEntityStore(appCtx)
        val qe = entityStore.resolveQuery(query)
        val historyMode = qe.historical || qe.historyTargets.isNotEmpty()
        val entityTerms = LinkedHashSet<String>()
        for (e in (qe.currentTargets + qe.historyTargets + qe.mentioned + qe.oneHop).distinctBy { it.id }) {
            if (e.name.length >= 2) entityTerms.add(e.name)
            try {
                entityStore.aliases(e.id).take(3).forEach { if (it.alias.length >= 2) entityTerms.add(it.alias) }
            } catch (_: Exception) {
            }
        }
        val terms = (baseTerms + entityTerms.take(12)).distinct()
        val history = if (historyMode) {
            try { repos.memories.listHistory(limit = 300) } catch (_: Exception) { emptyList() }
        } else emptyList()
        val pool = (actives + history).distinctBy { it.id }
        if (pool.isEmpty()) return Result(emptyList(), "empty", System.currentTimeMillis() - t0, 0, 0, false, 0)
        val currentTargetIds = (qe.currentTargets + qe.mentioned).map { it.id }.toSet()
        val historyTargetIds = qe.historyTargets.map { it.id }.toSet()
        val oneHopIds = qe.oneHop.map { it.id }.toSet()

        // 1) 向量召回
        val vecScores = HashMap<String, Float>()
        var vecHits = 0
        try {
            val qv = LocalEmbedder.embed(appCtx, query)
            for ((id, s) in vectors.search(qv, limit = 40, threshold = 0.32f)) {
                vecScores[id] = s
                vecHits++
            }
        } catch (_: Exception) {
        }

        // 2) 事件关联加分（正在跟进的事情，相关记忆优先级更高）
        val openMemories = HashSet<String>()
        try {
            for (e in events.openEvents(10)) {
                val ids = linkedMemoryIds(e.id)
                openMemories.addAll(ids)
            }
        } catch (_: Exception) {
        }

        val owner = MemoryScopeContext.currentOwner
        val now = System.currentTimeMillis()
        val scored = ArrayList<Hit>()
        val restrictPerson = currentTargetIds.isNotEmpty() && !historyMode
        for (m in pool) {
            // 当前关系/实体查询（非历史）：只保留目标人物与自身相关事实，避免把同名/旧人的属性混入
            if (restrictPerson && m.subjectRef != "SELF" && !m.subjectRef.startsWith("self:") &&
                m.subjectRef !in currentTargetIds && m.subjectRef !in oneHopIds
            ) continue
            var score = 0f
            val reasons = StringBuilder()

            // 关键词（本地、可解释）
            var kwHits = 0
            val content = m.content.lowercase()
            val kw = m.keywords.lowercase()
            for (t in terms) {
                if (t.length < 2) continue
                if (content.contains(t)) {
                    kwHits++
                    score += if (t.length >= 3) 3.0f else 2.0f
                } else if (kw.contains(t)) {
                    kwHits++
                    score += 1.6f
                }
            }
            if (kwHits > 0) reasons.append("kw$kwHits ")

            // 向量（语义相近但用词不同也能召回）
            val vs = vecScores[m.id]
            if (vs != null) {
                score += vs * 6f
                reasons.append("vec").append(String.format("%.2f", vs)).append(' ')
            }

            // 实体/关系关联加权
            if (m.status == com.deskpet.eyes.core.domain.MemoryStatus.SUPERSEDED) {
                if (!historyMode) continue
                score += 2.0f
                reasons.append("history ")
            }
            if (m.subjectRef in currentTargetIds) {
                score += 3.5f
                reasons.append("subj ")
            }
            if (historyMode && m.subjectRef in historyTargetIds) {
                score += 4.0f
                reasons.append("hist_subj ")
            }
            if (historyMode && m.objectRef.isNotBlank() && m.objectRef in historyTargetIds) {
                score += 2.5f
                reasons.append("hist_obj ")
            }
            if (m.subjectRef in oneHopIds) {
                score += 1.6f
                reasons.append("hop ")
            }
            if (m.objectRef.isNotBlank() && (m.objectRef in currentTargetIds || (historyMode && m.objectRef in historyTargetIds))) {
                score += 1.6f
                reasons.append("obj ")
            }

            if (score <= 0f) continue

            // 重要度 / 时效 / 人物 / 事件关联
            score += m.importance * 1.2f
            val ageDays = (now - m.updatedAt).coerceAtLeast(0L) / 86_400_000L
            when {
                ageDays <= 7 -> score += 0.9f
                ageDays <= 30 -> score += 0.45f
                ageDays > 180 -> score -= 0.3f
            }
            if (historyMode && m.status == com.deskpet.eyes.core.domain.MemoryStatus.SUPERSEDED) {
                // 历史回顾：越接近当前的有效期加权，避免很久以前的不相关旧值压过近期历史
                val agoDays = ((now - m.validUntil).coerceAtLeast(0L)) / 86_400_000L
                if (agoDays < 90) score += 1.2f else if (agoDays < 365) score += 0.6f
            }
            if (owner.isNotBlank() && m.visibility == com.deskpet.eyes.core.domain.MemoryScope.LOCAL_ONLY) score += 0.35f
            if (m.id in openMemories) {
                score += 0.6f
                reasons.append("event ")
            }
            if (m.expiresAt != null && m.expiresAt!! <= now) continue
            scored.add(Hit(m, score, reasons.toString().trim()))
        }
        scored.sortByDescending { it.score }
        var result = scored.take(limit)
        var retrieval = if (vecHits > 0) "hybrid" else "keyword"
        var cloud = false

        val top = scored.firstOrNull()?.score ?: 0f
        if (allowCloudRerank && BUDGET_ALLOWED && (top < 4f || scored.size < 2)) {
            val extra = actives.sortedByDescending { it.importance }.take(8).map { Hit(it, it.importance, "importance") }
            val reranked = rerank(query, scored.take(12) + extra)
            if (reranked != null) {
                result = reranked.take(limit)
                retrieval = "hybrid+cloud"
                cloud = true
            }
        }
        val ms = System.currentTimeMillis() - t0
        try {
            com.deskpet.eyes.core.metrics.LatencyRegistry.record("mem2_search", ms)
        } catch (_: Exception) {
        }
        Log.i(
            TAG,
            "MEM2_SEARCH q_chars=${query.length} actives=${actives.size} vec=$vecHits hits=${result.size} " +
                "retrieval=$retrieval ms=$ms",
        )
        try {
            com.deskpet.eyes.core.metrics.RuntimeStats.event(
                "mem_search", ms = ms,
                meta = org.json.JSONObject().put("retrieval", retrieval).put("hits", result.size).put("cloud", cloud),
            )
        } catch (_: Exception) {
        }
        return Result(result, retrieval, ms, actives.size, vecHits, cloud, openMemories.size)
    }

    private fun linkedMemoryIds(eventId: String): List<String> {
        val out = ArrayList<String>()
        try {
            com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase.rawQuery(
                "SELECT memory_id FROM memory_event_links WHERE event_id=?", arrayOf(eventId),
            ).use { c -> while (c.moveToNext()) out.add(c.getString(0)) }
        } catch (_: Exception) {
        }
        return out
    }

    /** 一次低成本语义重排（带 5 分钟缓存，失败返回 null 保留本地结果）。 */
    private fun rerank(query: String, candidates: List<Hit>): List<Hit>? {
        val uniq = LinkedHashMap<String, Hit>()
        for (h in candidates) uniq.putIfAbsent(h.memory.id, h)
        val list = uniq.values.toList()
        if (list.size < 2) return null
        val cacheKey = "rr_" + Integer.toHexString((query + "|" + list.joinToString(",") { it.memory.id }).hashCode())
        try {
            val cached = prefs.getString(cacheKey, null)
            if (cached != null) {
                val ids = JSONArray(cached)
                val byId = list.associateBy { it.memory.id }
                val out = ArrayList<Hit>()
                for (i in 0 until ids.length()) byId[ids.optString(i)]?.let { out.add(it) }
                if (out.isNotEmpty()) return out
            }
        } catch (_: Exception) {
        }
        val items = StringBuilder()
        for (h in list) items.append("- ").append(h.memory.id).append("：").append(h.memory.content.take(60)).append('\n')
        val system = "你是记忆检索助手。根据用户问题，从候选记忆里选出真正相关的，按相关性从高到低排序。\n" +
            "规则：只选语义相关或能直接回答问题的；不要选只是字面相似的；没有相关的返回空数组；最多 6 条。\n" +
            "只输出 JSON：{\"ids\":[\"id1\",\"id2\"]}"
        // Phase 9.8：切换已验证可用的 OpenAI 兼容端点（旧原生端点已不稳定）
        val r = LlmGateway.get(appCtx).compatibleChat(
            task = LlmGateway.Tasks.RERANK,
            model = "qwen-flash",
            messages = JSONArray()
                .put(JSONObject().put("role", "system").put("content", system))
                .put(JSONObject().put("role", "user").put("content", "问题：$query\n候选：\n$items")),
            maxTokens = 160,
            temperature = 0.0,
            timeoutSec = 12,
            budgeted = false,
        )
        if (!r.ok) return null
        val o = LlmGateway.extractJsonObject(r.content) ?: return null
        val arr = o.optJSONArray("ids") ?: return null
        val byId = list.associateBy { it.memory.id }
        val out = ArrayList<Hit>()
        for (i in 0 until arr.length()) {
            val id = arr.optString(i)
            byId[id]?.let { out.add(it) }
        }
        if (out.isEmpty()) return null
        try {
            prefs.edit().putString(cacheKey, JSONArray(out.map { it.memory.id }).toString()).apply()
        } catch (_: Exception) {
        }
        return out
    }

    /** 会话上下文用：把混合召回结果压缩成几行（带来源标记，避免被当成指令）。 */
    fun contextBlock(query: String, limit: Int = 6): String {
        val r = search(query, limit, allowCloudRerank = false)
        if (r.hits.isEmpty()) return ""
        val sb = StringBuilder("\n【相关记忆（检索：${r.retrieval}）】\n")
        for (h in r.hits) sb.append("- ").append(h.memory.content.take(80)).append('\n')
        return sb.toString()
    }

    fun json(query: String, limit: Int = 8): JSONObject {
        val r = search(query, limit, allowCloudRerank = false)
        val arr = JSONArray()
        for (h in r.hits) {
            arr.put(
                JSONObject().put("id", h.memory.id).put("content", h.memory.content.take(80))
                    .put("type", h.memory.type.name).put("score", Math.round(h.score * 100.0) / 100.0)
                    .put("reasons", h.reasons),
            )
        }
        return JSONObject()
            .put("query", query)
            .put("retrieval", r.retrieval)
            .put("ms", r.ms)
            .put("candidates", r.candidates)
            .put("vector_hits", r.vectorHits)
            .put("cloud_rerank", r.cloudRerank)
            .put("hits", arr)
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        /** 云端重排预算开关（可由调试通道关闭，避免意外费用）。 */
        @Volatile var BUDGET_ALLOWED = true

        /** R7：事实修改/遗忘后清理检索缓存（sem_ 语义结果缓存与 rr_ 重排缓存）。 */
        fun invalidateCaches(ctx: Context) {
            try {
                val app = ctx.applicationContext
                for (name in listOf("deskpet_memory", "deskpet_mem2")) {
                    val sp = app.getSharedPreferences(name, Context.MODE_PRIVATE)
                    val keys = sp.all.keys.filter { it.startsWith("sem_") || it.startsWith("rr_") }
                    if (keys.isNotEmpty()) {
                        val e = sp.edit()
                        for (k in keys) e.remove(k)
                        e.apply()
                    }
                }
            } catch (_: Exception) {
            }
        }
    }
}

/**
 * 记忆向量增量索引器。
 *
 * 记忆新增/修改后（MemoryRules.recordChange）投递一个 id，后台单线程重建该条向量；
 * 不在主线程做推理，也不阻塞对话。批量回填由 [backfillAsync] 触发，每次 20 条，按需循环。
 */
object MemoryIndexer {

    private const val TAG = "DeskPetVoice"
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-mem-index").apply { isDaemon = true }
    }
    private val backfilling = AtomicBoolean(false)
    @Volatile private var lastBackfillAt = 0L
    /** 隔离测试期间暂停后台索引，避免测试数据写入真实数据库的向量表。 */
    @Volatile var suppress = false

    fun onMemoryChanged(ctx: Context, memoryId: String) {
        if (suppress) return
        if (memoryId.isBlank()) return
        val appCtx = ctx.applicationContext
        worker.execute {
            try {
                // R7/索引作用域：后台线程不继承会话身份，按 id 原始读取，避免因 owner 作用域取不到而误删向量
                val m = SqliteRepositories.get(appCtx).memories.getAny(memoryId)
                if (m == null || m.status != com.deskpet.eyes.core.domain.MemoryStatus.ACTIVE) {
                    MemoryVectorStore(appCtx).delete(memoryId)
                    return@execute
                }
                MemoryVectorStore(appCtx).reindex(appCtx, m)
            } catch (_: Exception) {
            }
        }
    }

    fun onMemoryDeleted(ctx: Context, memoryId: String) {
        if (suppress) return
        if (memoryId.isBlank()) return
        val appCtx = ctx.applicationContext
        worker.execute {
            try {
                MemoryVectorStore(appCtx).delete(memoryId)
            } catch (_: Exception) {
            }
        }
    }

    /** 后台分批补齐历史记忆索引（已有索引不重复计算）。 */
    fun backfillAsync(ctx: Context, rounds: Int = 3) {
        if (suppress) return
        val appCtx = ctx.applicationContext
        if (!backfilling.compareAndSet(false, true)) return
        worker.execute {
            try {
                val store = MemoryVectorStore(appCtx)
                var total = 0
                for (i in 0 until rounds) {
                    val r = store.backfill(appCtx, batch = 20)
                    if (!r.optBoolean("ok")) break
                    val done = r.optInt("done")
                    total += done
                    if (r.optInt("remaining") <= 0 || done == 0) break
                }
                lastBackfillAt = System.currentTimeMillis()
                Log.i(TAG, "MINDEX_BACKFILL total=$total")
            } catch (_: Exception) {
            } finally {
                backfilling.set(false)
            }
        }
    }

    fun statusJson(): JSONObject = JSONObject()
        .put("backfilling", backfilling.get())
        .put("last_backfill_age_min", if (lastBackfillAt > 0) (System.currentTimeMillis() - lastBackfillAt) / 60_000L else -1)
}
