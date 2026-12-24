package com.deskpet.eyes.core.memory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.core.household.MemoryScopeContext
import org.json.JSONArray
import org.json.JSONObject

/** 事件状态（同一件事随时间变化）。 */
enum class EventStatus(val wire: String, val zh: String) {
    PLANNED("PLANNED", "计划中"),
    ACTIVE("ACTIVE", "进行中"),
    DONE("DONE", "已完成"),
    POSTPONED("POSTPONED", "延期"),
    CANCELLED("CANCELLED", "取消"),
    UNKNOWN("UNKNOWN", "未知");

    companion object {
        fun from(raw: String?): EventStatus {
            val t = (raw ?: "").trim()
            if (t.isEmpty()) return UNKNOWN
            entries.firstOrNull { it.wire.equals(t, ignoreCase = true) }?.let { return it }
            return when {
                t.contains("完成") || t.contains("解决") || t.contains("搞定") || t.contains("好了") || t.contains("已结束") -> DONE
                t.contains("取消") || t.contains("放弃") || t.contains("不去了") || t.contains("不做了") -> CANCELLED
                t.contains("延期") || t.contains("推迟") || t.contains("往后") -> POSTPONED
                t.contains("进行") || t.contains("在做") || t.contains("调试") || t.contains("处理") -> ACTIVE
                t.contains("计划") || t.contains("打算") || t.contains("准备") || t.contains("要") -> PLANNED
                else -> UNKNOWN
            }
        }

        /** 是否属于「还需要关注」的状态。 */
        fun open(s: EventStatus): Boolean = s == PLANNED || s == ACTIVE || s == POSTPONED
    }
}

data class MemoryEventRow(
    val id: String,
    val owner: String,
    val seriesKey: String,
    val title: String,
    val status: EventStatus,
    val summary: String,
    val source: String,
    val confidence: Float,
    val importance: Float,
    val occurredAt: Long,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("owner", owner)
        .put("series_key", seriesKey)
        .put("title", title)
        .put("status", status.wire)
        .put("status_zh", status.zh)
        .put("summary", summary)
        .put("source", source)
        .put("confidence", confidence.toDouble())
        .put("importance", importance.toDouble())
        .put("occurred_at", occurredAt)
        .put("updated_at", updatedAt)
}

/**
 * P5.4 事件时间线。
 *
 * 解决的问题：同一件事跨天反复提起（第一天"在调 PCIe"、第二天"找到是地址映射"、第三天"已经解决了"），
 * 如果只按事实条目存储，模型会永远以为"问题还没解决"。这里：
 * - 每条进展单独一行，用 seriesKey 归为同一系列，保留完整历史；
 * - 「当前状态」= 该系列最新一行，已解决/已取消的事件不再进入待跟进列表；
 * - 事实来源与可信度独立保存（用户陈述 / 助手推断 / 未确认），只有用户陈述才作为当前事实注入；
 * - 读写遵守当前身份作用域，家人之间不会互相看到私人事件。
 */
class MemoryEventStore(private val ctx: Context) {

    private val appCtx = ctx.applicationContext

    private fun db() = DeskPetDb.get(appCtx).writableDatabase

    // ---------------- 写入 ----------------

    /**
     * 追加一条事件进展。
     * @param seriesKey 为空时按标题归一化生成（同一系列的事件会合并成一条时间线）
     */
    fun append(
        title: String,
        status: EventStatus,
        summary: String = "",
        seriesKey: String = "",
        source: String = "USER_STATEMENT",
        confidence: Float = 0.8f,
        importance: Float = 0.5f,
        occurredAt: Long = 0L,
        ownerOverride: String? = null,
        ownerPending: Boolean = false,
        sourceMsgId: String = "",
        relatedEventId: String = "",
        evidenceType: String = "USER_STATED",
    ): String? {
        val t = title.trim().take(60)
        if (t.length < 2) return null
        val now = System.currentTimeMillis()
        val owner = ownerOverride ?: MemoryScopeContext.writeOwner(false)
        val pending = ownerPending && owner.isBlank()
        val key = seriesKey.trim().ifBlank { seriesKeyOf(t) }.take(60)
        val s = summary.trim().take(200)
        return try {
            // 去重：同一 owner+系列的最新状态相同（且 2 分钟内或标题/摘要一致）时不重复追加，
            // 避免统一决策与 events 数组双写产生重复进展行。
            try {
                db().rawQuery(
                    "SELECT id,status,title,summary,updated_at FROM memory_events WHERE owner=? AND owner_pending=? AND series_key=? AND valid=1 " +
                        "ORDER BY updated_at DESC, rowid DESC LIMIT 1",
                    arrayOf(owner, if (pending) "1" else "0", key),
                ).use { c ->
                    if (c.moveToNext()) {
                        val latest = c.getString(0)
                        val sameStatus = c.getString(1) == status.wire
                        val sameText = c.getString(2) == t && c.getString(3) == s
                        val recent = now - c.getLong(4) < 120_000L
                        if (sameStatus && (sameText || recent)) {
                            Log.i(TAG, "MEVENT_DEDUP series=$key status=${status.wire}")
                            return latest
                        }
                    }
                }
            } catch (_: Exception) {
            }
            val id = Ids.newId()
            db().insert("memory_events", null, ContentValues().apply {
                put("id", id)
                put("owner", owner)
                put("owner_pending", if (pending) 1 else 0)
                put("series_key", key)
                put("title", t)
                put("status", status.wire)
                put("summary", s)
                put("source", source)
                put("confidence", confidence.coerceIn(0f, 1f))
                put("importance", importance.coerceIn(0f, 1f))
                put("occurred_at", if (occurredAt > 0) occurredAt else now)
                put("created_at", now)
                put("updated_at", now)
                put("valid", 1)
                put("source_msg_id", sourceMsgId)
                put("related_event_id", relatedEventId)
                put("evidence_type", evidenceType)
            })
            Log.i(TAG, "MEVENT_APPEND status=${status.wire} source=$source series=$key len=${t.length}")
            id
        } catch (e: Exception) {
            Log.w(TAG, "MEVENT_APPEND_FAIL ${e.javaClass.simpleName}")
            null
        }
    }

    private fun scopeClause(alias: String = ""): Pair<String, List<String>> {
        val p = if (alias.isBlank()) "" else "$alias."
        val c = MemoryScopeContext
        return if (!c.identityKnown) "(${p}owner='')" to emptyList()
        else "(${p}owner IN ('', ?) AND ${p}owner_pending=0)" to listOf(c.currentOwner)
    }

    /** 声纹迟到后按来源消息把待归属事件回填给成员。 */
    fun claimPendingBySource(sourceRef: String, owner: String): Int {
        if (sourceRef.isBlank() || owner.isBlank()) return 0
        return try {
            db().update("memory_events",
                ContentValues().apply { put("owner", owner); put("owner_pending", 0); put("updated_at", System.currentTimeMillis()) },
                "owner_pending=1 AND owner='' AND source_msg_id=?", arrayOf(sourceRef))
        } catch (_: Exception) {
            0
        }
    }

    /** 标题归一化：去掉时间词/口头词/标点，作为同一系列的键。 */
    fun seriesKeyOf(title: String): String {
        var t = title.trim()
        t = t.replace(Regex("^(用户|朵朵)"), "")
        t = t.replace(Regex("(今天|昨天|前天|刚刚|刚才|现在|目前|最近|这几天|上周|这周|周末|明天)"), "")
        t = t.replace(Regex("[，。！？、,.!?：:；;\\s]+"), "")
        return t.take(24).ifBlank { title.take(24) }
    }

    fun linkMemory(eventId: String, memoryId: String, kind: String = "EVIDENCE") {
        if (eventId.isEmpty() || memoryId.isEmpty()) return
        try {
            db().insertWithOnConflict(
                "memory_event_links", null,
                ContentValues().apply {
                    put("event_id", eventId)
                    put("memory_id", memoryId)
                    put("kind", kind)
                    put("created_at", System.currentTimeMillis())
                },
                android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE,
            )
        } catch (_: Exception) {
        }
    }

    fun linkByContent(eventId: String, content: String) {
        try {
            val m = com.deskpet.eyes.core.data.SqliteRepositories.get(appCtx).memories.findByContent(content)
            if (m != null) linkMemory(eventId, m.id)
        } catch (_: Exception) {
        }
    }

    // ---------------- 读取 ----------------

    /** 某个系列的全部历史（旧 → 新）。 */
    fun history(seriesKey: String, limit: Int = 30): List<MemoryEventRow> {
        val (clause, owners) = scopeClause()
        val out = ArrayList<MemoryEventRow>()
        try {
            db().rawQuery(
                "SELECT id,owner,series_key,title,status,summary,source,confidence,importance,occurred_at,created_at,updated_at " +
                    "FROM memory_events WHERE series_key=? AND valid=1 AND $clause ORDER BY updated_at ASC LIMIT ?",
                (listOf(seriesKey) + owners + limit.toString()).toTypedArray(),
            ).use { c -> while (c.moveToNext()) out.add(read(c)) }
        } catch (_: Exception) {
        }
        return out
    }

    /** 每个系列的最新一行（= 当前状态），按更新时间倒序。按成员+待归属+系列聚合，避免跨成员串状态。 */
    fun latestPerSeries(limit: Int = 40): List<MemoryEventRow> {
        val (clause, owners) = scopeClause("e")
        val out = ArrayList<MemoryEventRow>()
        try {
            db().rawQuery(
                "SELECT e.id,e.owner,e.series_key,e.title,e.status,e.summary,e.source,e.confidence,e.importance," +
                    "e.occurred_at,e.created_at,e.updated_at FROM memory_events e " +
                    "JOIN (SELECT owner, owner_pending, series_key, MAX(updated_at) AS mx, MAX(rowid) AS mr FROM memory_events WHERE valid=1 " +
                    "      GROUP BY owner, owner_pending, series_key) x " +
                    "ON e.series_key=x.series_key AND e.owner=x.owner AND e.owner_pending=x.owner_pending AND e.rowid=x.mr " +
                    "WHERE e.valid=1 AND $clause ORDER BY e.updated_at DESC LIMIT ?",
                (owners + limit.toString()).toTypedArray(),
            ).use { c -> while (c.moveToNext()) out.add(read(c)) }
        } catch (_: Exception) {
        }
        return out
    }

    /** 还需要跟进的事件（计划中/进行中/延期）。 */
    fun openEvents(limit: Int = 8): List<MemoryEventRow> =
        latestPerSeries(limit = 80).filter { EventStatus.open(it.status) }.take(limit)

    /** 最近已解决/已取消的事件（用于避免「已经解决了还当成没解决」）。 */
    fun resolvedRecent(days: Int = 7, limit: Int = 6): List<MemoryEventRow> {
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        return latestPerSeries(limit = 80).filter {
            (it.status == EventStatus.DONE || it.status == EventStatus.CANCELLED) && it.updatedAt >= cutoff
        }.take(limit)
    }

    fun recent(limit: Int = 20): List<MemoryEventRow> = latestPerSeries(limit)

    // ---------------- 注入提示词 ----------------

    /**
     * 事件时间线提示词。已解决的事情明确标注「不要再追问」，未解决的给出来源与可信度。
     * 没有事件时返回空串（不占 Token）。
     */
    fun promptSuffix(): String {
        val open = openEvents(6)
        val done = resolvedRecent(7, 5)
        if (open.isEmpty() && done.isEmpty()) return ""
        val sb = StringBuilder()
        if (open.isNotEmpty()) {
            sb.append("\n\n【还在进行的事】")
            for (e in open) {
                sb.append("\n- ").append(e.title.take(40))
                if (e.summary.isNotBlank()) sb.append("（").append(e.summary.take(40)).append("）")
                sb.append(" 状态：").append(e.status.zh)
                if (e.status == EventStatus.PLANNED) sb.append("；还没开始")
            }
        }
        if (done.isNotEmpty()) {
            sb.append("\n\n【最近已经解决或取消的事】")
            for (e in done) {
                sb.append("\n- ").append(e.title.take(40)).append("：").append(e.status.zh)
                if (e.summary.isNotBlank()) sb.append("（").append(e.summary.take(40)).append("）")
            }
            sb.append("\n这些已经结束，不要再当成还没解决的问题去追问。")
        }
        return sb.toString()
    }

    /** 供记忆整理去重：同一系列最近是否已经有同样状态。 */
    fun lastOfSeries(seriesKey: String): MemoryEventRow? = history(seriesKey, 5).lastOrNull()

    fun json(limit: Int = 20): JSONObject {
        val arr = JSONArray()
        for (e in recent(limit)) arr.put(e.toJson())
        return JSONObject()
            .put("count", arr.length())
            .put("open", openEvents(10).size)
            .put("events", arr)
    }

    fun clearAll(): Int = try {
        // 只清理当前身份可见的事件，不跨身份删数据
        val (clause, owners) = scopeClause()
        db().delete("memory_events", clause, owners.toTypedArray())
    } catch (_: Exception) {
        0
    }

    private fun read(c: Cursor): MemoryEventRow = MemoryEventRow(
        id = c.getString(0),
        owner = c.getString(1) ?: "",
        seriesKey = c.getString(2) ?: "",
        title = c.getString(3) ?: "",
        status = EventStatus.from(c.getString(4)),
        summary = c.getString(5) ?: "",
        source = c.getString(6) ?: "USER_STATEMENT",
        confidence = c.getFloat(7),
        importance = c.getFloat(8),
        occurredAt = c.getLong(9),
        createdAt = c.getLong(10),
        updatedAt = c.getLong(11),
    )

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
