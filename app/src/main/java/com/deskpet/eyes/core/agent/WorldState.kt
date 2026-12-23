package com.deskpet.eyes.core.agent

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.dev.DevClock
import com.deskpet.eyes.core.household.MemoryScopeContext
import com.deskpet.eyes.core.memory.MemoryConsolidator
import com.deskpet.eyes.core.memory.MemoryEventStore
import com.deskpet.eyes.core.persona.PersonaEngine
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * P5.5 世界状态：智能体做任何决定前看到的「当前情况」。
 *
 * 只放模型真的需要的信息（时间、身份、心情、事件、目标、记忆变化、交互间隔、预算），
 * 并计算一个变化指纹 [Snapshot.hash]：指纹没变就不调用模型（验收 I：无人交流时不会持续产生无意义请求）。
 */
class WorldState(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val store = AgentStore(appCtx)
    private val events = MemoryEventStore(appCtx)
    private val repos = SqliteRepositories.get(appCtx)

    data class Snapshot(
        val json: JSONObject,
        val hash: String,
        val triggers: List<String>,
        val openEventCount: Int,
        val dueGoalCount: Int,
        val newMemoryCount: Int,
    )

    fun build(): Snapshot {
        val now = DevClock.now()
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val weekday = when (cal.get(Calendar.DAY_OF_WEEK)) {
            Calendar.MONDAY -> "周一"
            Calendar.TUESDAY -> "周二"
            Calendar.WEDNESDAY -> "周三"
            Calendar.THURSDAY -> "周四"
            Calendar.FRIDAY -> "周五"
            Calendar.SATURDAY -> "周六"
            else -> "周日"
        }
        val owner = MemoryScopeContext.owner
        val prefs = appCtx.getSharedPreferences("deskpet_mem2", Context.MODE_PRIVATE)
        val focusItems = try {
            val arr = JSONArray(prefs.getString("focus_items", "[]"))
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
            out
        } catch (_: Exception) {
            emptyList()
        }
        val personaJson = try {
            JSONObject(PersonaEngine.get(appCtx).json())
        } catch (_: Exception) {
            JSONObject()
        }
        val openEvents = try {
            events.openEvents(6)
        } catch (_: Exception) {
            emptyList()
        }
        val resolved = try {
            events.resolvedRecent(3, 4)
        } catch (_: Exception) {
            emptyList()
        }
        val goals = try {
            store.activeGoals(8)
        } catch (_: Exception) {
            emptyList()
        }
        val dueGoals = goals.filter { it.nextCheckAt in 1..now }
        val activeMemories = try {
            repos.memories.listActive(limit = 1000).size
        } catch (_: Exception) {
            0
        }
        val newMemories = try {
            repos.memories.listActive(limit = 1000).count { now - it.updatedAt <= 6 * 3_600_000L }
        } catch (_: Exception) {
            0
        }
        val pendingConsolidate = try {
            MemoryConsolidator(appCtx).pendingUserMessages().size
        } catch (_: Exception) {
            0
        }
        val proactive = com.deskpet.eyes.EngineHolder.proactive
        val canSpeak = proactive?.canSpeakNow() == true
        val voiceActive = com.deskpet.eyes.EngineHolder.voice?.isActive == true
        val lastUserAgeMin = try {
            val raw = proactive?.stateJson() ?: "{}"
            JSONObject(raw).optInt("last_user_age_min", -1)
        } catch (_: Exception) {
            -1
        }
        val llm = com.deskpet.eyes.core.ai.LlmGateway.get(appCtx)

        val eventArr = JSONArray()
        for (e in openEvents) {
            eventArr.put(
                JSONObject().put("title", e.title.take(40)).put("status", e.status.wire)
                    .put("summary", e.summary.take(40)).put("series", e.seriesKey),
            )
        }
        val resolvedArr = JSONArray()
        for (e in resolved) {
            resolvedArr.put(JSONObject().put("title", e.title.take(40)).put("status", e.status.wire))
        }
        val goalArr = JSONArray()
        for (g in goals) {
            goalArr.put(
                JSONObject().put("id", g.id).put("title", g.title.take(40)).put("kind", g.kind.wire)
                    .put("progress", g.progress.take(60)).put("next_check_at", g.nextCheckAt)
                    .put("check_count", g.checkCount).put("steps", JSONArray(g.steps)),
            )
        }
        val recentActions = JSONArray()
        for (a in store.recentActions(5)) {
            recentActions.put(
                JSONObject().put("kind", a.optString("kind")).put("status", a.optString("status"))
                    .put("at", a.optLong("at")),
            )
        }

        val json = JSONObject()
            .put("now", now)
            .put("day", DevClock.dayKey(now))
            .put("hour", hour)
            .put("weekday", weekday)
            .put("identity_known", MemoryScopeContext.identityKnown)
            .put("owner", owner)
            .put("persona", personaJson)
            .put("memories_active", activeMemories)
            .put("memories_recent_6h", newMemories)
            .put("pending_consolidate", pendingConsolidate)
            .put("focus", JSONArray(focusItems))
            .put("last_emotion", prefs.getString("last_emotion", "") ?: "")
            .put("open_events", eventArr)
            .put("recent_resolved_events", resolvedArr)
            .put("goals", goalArr)
            .put("due_goals", dueGoals.size)
            .put("recent_actions", recentActions)
            .put("last_action", store.kv("last_action", "{}"))
            .put("next_topic", store.kv("next_topic", ""))
            .put("tomorrow_focus", store.kv("tomorrow_focus", ""))
            .put("voice_active", voiceActive)
            .put("can_speak", canSpeak)
            .put("last_user_age_min", lastUserAgeMin)
            .put("budget", llm.budgetJson())

        val triggers = ArrayList<String>()
        if (openEvents.isNotEmpty()) triggers.add("open_events")
        if (dueGoals.isNotEmpty()) triggers.add("goal_due")
        if (newMemories > 0) triggers.add("new_memory")
        if (pendingConsolidate >= 4) triggers.add("pending_consolidate")
        if (focusItems.isNotEmpty()) triggers.add("focus")
        if (lastUserAgeMin in 0..30) triggers.add("recent_chat")

        // 指纹：只包含会影响决策的部分；小时级时间变化也计入（不同时段适合不同行为）
        val hash = buildString {
            append(owner).append('|').append(DevClock.dayKey(now)).append('|').append(hour / 2)
            append('|').append(openEvents.joinToString(",") { it.seriesKey + it.status.wire + it.updatedAt })
            append('|').append(goals.joinToString(",") { it.id + it.updatedAt })
            append('|').append(newMemories).append('|').append(pendingConsolidate)
            append('|').append(focusItems.joinToString(","))
            append('|').append(store.kv("last_action", "").hashCode())
            append('|').append(canSpeak).append('|').append(voiceActive)
            append('|').append(dueGoals.size)
        }.hashCode().toString()

        Log.i(
            TAG,
            "AGENT_WORLD hour=$hour owner=${if (owner.isBlank()) "unknown" else owner} events=${openEvents.size} " +
                "goals=${goals.size} due=${dueGoals.size} new_mem=$newMemories pending=$pendingConsolidate speak=$canSpeak",
        )
        return Snapshot(json, hash, triggers, openEvents.size, dueGoals.size, newMemories)
    }

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
