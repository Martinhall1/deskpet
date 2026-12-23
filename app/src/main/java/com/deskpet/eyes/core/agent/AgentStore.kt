package com.deskpet.eyes.core.agent

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.dev.DevClock
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.core.household.MemoryScopeContext
import org.json.JSONArray
import org.json.JSONObject

/** 目标来源：用户明确委托 / 朵朵自主生成。 */
enum class GoalKind(val wire: String) { USER("USER"), SELF("SELF") }

enum class GoalStatus(val wire: String) {
    ACTIVE("ACTIVE"), DONE("DONE"), CANCELLED("CANCELLED"), PAUSED("PAUSED");

    companion object {
        fun from(raw: String?): GoalStatus =
            entries.firstOrNull { it.wire.equals(raw ?: "", ignoreCase = true) } ?: ACTIVE
    }
}

data class AgentGoal(
    val id: String,
    val owner: String,
    val title: String,
    val detail: String,
    val kind: GoalKind,
    val status: GoalStatus,
    val priority: Int,
    val steps: List<String>,
    val progress: String,
    val nextCheckAt: Long,
    val checkCount: Int,
    val lastActionAt: Long,
    val sourceMemoryId: String,
    val dedupeKey: String,
    val createdAt: Long,
    val updatedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("title", title)
        .put("detail", detail)
        .put("kind", kind.wire)
        .put("status", status.wire)
        .put("priority", priority)
        .put("steps", JSONArray(steps))
        .put("progress", progress)
        .put("next_check_at", nextCheckAt)
        .put("check_count", checkCount)
        .put("owner", owner)
        .put("created_at", createdAt)
        .put("updated_at", updatedAt)
}

/**
 * P5.5 自主智能体存储：目标、行动审计、运行时状态。
 * 全部落 SQLite，保证「关掉 APP 再打开」目标、计划、上次行动结果仍在（验收 G）。
 */
class AgentStore(private val ctx: Context) {

    private val appCtx = ctx.applicationContext

    private fun db() = DeskPetDb.get(appCtx).writableDatabase

    // ---------------- kv ----------------

    fun kv(key: String, default: String = ""): String {
        return try {
            db().rawQuery("SELECT v FROM agent_state WHERE k=?", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) ?: default else default
            }
        } catch (_: Exception) {
            default
        }
    }

    fun kvLong(key: String, default: Long = 0L): Long = kv(key, "").toLongOrNull() ?: default

    fun putKv(key: String, value: String) {
        try {
            db().insertWithOnConflict(
                "agent_state", null,
                ContentValues().apply {
                    put("k", key)
                    put("v", value)
                    put("updated_at", DevClock.now())
                },
                android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
            )
        } catch (_: Exception) {
        }
    }

    // ---------------- 目标 ----------------

    fun addGoal(
        title: String,
        detail: String = "",
        kind: GoalKind = GoalKind.SELF,
        priority: Int = 5,
        steps: List<String> = emptyList(),
        nextCheckAt: Long = 0L,
        sourceMemoryId: String = "",
        dedupeKey: String = "",
        ownerOverride: String? = null,
    ): AgentGoal? {
        val t = title.trim().take(80)
        if (t.length < 2) return null
        if (dedupeKey.isNotBlank() && findByDedupe(dedupeKey) != null) return null
        val now = DevClock.now()
        val goal = AgentGoal(
            id = Ids.newId(),
            owner = ownerOverride ?: MemoryScopeContext.writeOwner(false),
            title = t,
            detail = detail.trim().take(300),
            kind = kind,
            status = GoalStatus.ACTIVE,
            priority = priority.coerceIn(1, 9),
            steps = steps.map { it.take(60) }.take(8),
            progress = "",
            nextCheckAt = nextCheckAt,
            checkCount = 0,
            lastActionAt = 0L,
            sourceMemoryId = sourceMemoryId,
            dedupeKey = dedupeKey,
            createdAt = now,
            updatedAt = now,
        )
        return try {
            db().insert("agent_goals", null, ContentValues().apply {
                put("id", goal.id)
                put("owner", goal.owner)
                put("title", goal.title)
                put("detail", goal.detail)
                put("kind", goal.kind.wire)
                put("status", goal.status.wire)
                put("priority", goal.priority)
                put("steps", JSONArray(goal.steps).toString())
                put("progress", goal.progress)
                put("next_check_at", goal.nextCheckAt)
                put("check_count", goal.checkCount)
                put("last_action_at", goal.lastActionAt)
                put("source_memory_id", goal.sourceMemoryId)
                put("dedupe_key", goal.dedupeKey)
                put("created_at", goal.createdAt)
                put("updated_at", goal.updatedAt)
            })
            Log.i(TAG, "AGENT_GOAL_ADD kind=${goal.kind.wire} prio=${goal.priority} len=${t.length}")
            goal
        } catch (e: Exception) {
            Log.w(TAG, "AGENT_GOAL_ADD_FAIL ${e.javaClass.simpleName}")
            null
        }
    }

    fun updateGoal(goal: AgentGoal, progress: String? = null, nextCheckAt: Long? = null, addCheck: Boolean = false): Boolean {
        val nextProgress = (progress ?: goal.progress).take(300)
        val nextAt = nextCheckAt ?: goal.nextCheckAt
        return try {
            db().execSQL(
                "UPDATE agent_goals SET progress=?, next_check_at=?, check_count=?, last_action_at=?, updated_at=? WHERE id=?",
                arrayOf(
                    nextProgress, nextAt, goal.checkCount + if (addCheck) 1 else 0, DevClock.now(), DevClock.now(), goal.id,
                ),
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    fun finishGoal(id: String, status: GoalStatus, progress: String = ""): Boolean = try {
        db().execSQL(
            "UPDATE agent_goals SET status=?, progress=?, updated_at=? WHERE id=?",
            arrayOf(status.wire, progress.take(300), DevClock.now(), id),
        )
        Log.i(TAG, "AGENT_GOAL_FINISH status=${status.wire} id=${id.take(8)}")
        true
    } catch (_: Exception) {
        false
    }

    fun getGoal(id: String): AgentGoal? {
        if (id.isBlank()) return null
        return queryGoals("SELECT * FROM agent_goals WHERE id=?", arrayOf(id)).firstOrNull()
    }

    fun activeGoals(limit: Int = 20): List<AgentGoal> {
        val owners = MemoryScopeContext.allowedOwners()
        val ph = owners.joinToString(",") { "?" }
        return queryGoals(
            "SELECT * FROM agent_goals WHERE status='ACTIVE' AND owner IN ($ph) ORDER BY priority DESC, updated_at DESC LIMIT ?",
            (owners + limit.toString()).toTypedArray(),
        )
    }

    fun dueGoals(now: Long = DevClock.now(), limit: Int = 5): List<AgentGoal> =
        activeGoals(40).filter { it.nextCheckAt in 1..now }.take(limit)

    fun findByDedupe(key: String): AgentGoal? {
        if (key.isBlank()) return null
        return queryGoals("SELECT * FROM agent_goals WHERE dedupe_key=? AND status='ACTIVE' LIMIT 1", arrayOf(key)).firstOrNull()
    }

    private fun queryGoals(sql: String, args: Array<String>): List<AgentGoal> {
        val out = ArrayList<AgentGoal>()
        try {
            db().rawQuery(sql, args).use { c -> while (c.moveToNext()) out.add(readGoal(c)) }
        } catch (e: Exception) {
            Log.w(TAG, "AGENT_GOAL_QUERY_FAIL ${e.javaClass.simpleName}")
        }
        return out
    }

    private fun readGoal(c: Cursor): AgentGoal {
        val steps = ArrayList<String>()
        try {
            val arr = JSONArray(c.getString(7) ?: "[]")
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { steps.add(it) }
        } catch (_: Exception) {
        }
        return AgentGoal(
            id = c.getString(0),
            owner = c.getString(1) ?: "",
            title = c.getString(2) ?: "",
            detail = c.getString(3) ?: "",
            kind = if (c.getString(4) == GoalKind.USER.wire) GoalKind.USER else GoalKind.SELF,
            status = GoalStatus.from(c.getString(5)),
            priority = c.getInt(6),
            steps = steps,
            progress = c.getString(8) ?: "",
            nextCheckAt = c.getLong(9),
            checkCount = c.getInt(10),
            lastActionAt = c.getLong(11),
            sourceMemoryId = c.getString(12) ?: "",
            dedupeKey = c.getString(13) ?: "",
            createdAt = c.getLong(14),
            updatedAt = c.getLong(15),
        )
    }

    // ---------------- 行动 ----------------

    fun recordAction(
        kind: String,
        goalId: String = "",
        payload: JSONObject = JSONObject(),
        result: JSONObject = JSONObject(),
        status: String = "DONE",
        dedupeKey: String = "",
        costMs: Long = 0L,
        tokens: Int = 0,
    ) {
        try {
            db().insert("agent_actions", null, ContentValues().apply {
                put("id", Ids.newId())
                put("goal_id", goalId)
                put("kind", kind)
                put("payload", payload.toString().take(1000))
                put("result", result.toString().take(1500))
                put("status", status)
                put("cost_ms", costMs)
                put("tokens", tokens)
                put("dedupe_key", dedupeKey)
                put("created_at", DevClock.now())
            })
        } catch (_: Exception) {
        }
    }

    fun recentActions(limit: Int = 10): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        try {
            db().rawQuery(
                "SELECT kind,payload,result,status,dedupe_key,created_at FROM agent_actions ORDER BY created_at DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(
                        JSONObject().put("kind", c.getString(0)).put("status", c.getString(3))
                            .put("dedupe_key", c.getString(4)).put("at", c.getLong(5))
                            .put("payload_chars", (c.getString(1) ?: "").length)
                            .put("result", c.getString(2) ?: "{}"),
                    )
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    /** 同一件事最近是否已经执行过（避免重复思考/重复动作）。 */
    fun actionCountSince(kind: String, sinceMs: Long): Int = try {
        db().rawQuery(
            "SELECT COUNT(*) FROM agent_actions WHERE kind=? AND created_at>=?",
            arrayOf(kind, sinceMs.toString()),
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    } catch (_: Exception) {
        0
    }

    fun findActionDedupe(key: String): JSONObject? {
        if (key.isBlank()) return null
        return try {
            db().rawQuery(
                "SELECT kind,created_at FROM agent_actions WHERE dedupe_key=? ORDER BY created_at DESC LIMIT 1",
                arrayOf(key),
            ).use { c -> if (c.moveToFirst()) JSONObject().put("kind", c.getString(0)).put("at", c.getLong(1)) else null }
        } catch (_: Exception) {
            null
        }
    }

    fun thoughtsToday(): Int {
        val cal = java.util.Calendar.getInstance().apply {
            timeInMillis = DevClock.now()
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        return actionCountSince("THINK", cal.timeInMillis)
    }

    fun cleanup(days: Int = 14): Int = try {
        db().delete("agent_actions", "created_at<?", arrayOf((DevClock.now() - days * 86_400_000L).toString()))
    } catch (_: Exception) {
        0
    }

    fun stateJson(): JSONObject {
        val goals = activeGoals(10)
        val arr = JSONArray()
        for (g in goals) arr.put(g.toJson())
        val actions = JSONArray()
        for (a in recentActions(8)) actions.put(a)
        return JSONObject()
            .put("goals", arr)
            .put("actions", actions)
            .put("last_think_at", kvLong("last_think_at"))
            .put("last_action", kv("last_action", "{}"))
            .put("next_topic", kv("next_topic"))
            .put("tomorrow_focus", kv("tomorrow_focus"))
    }

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
