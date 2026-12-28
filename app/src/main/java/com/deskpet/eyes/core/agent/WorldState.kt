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
        // Phase 7.6：空闲时 MemoryScopeContext 通常为「身份未知」，按成员过滤的事件/计划会看不到。
        // 智能体是家庭级的，这里跨成员读取未完成事件与近期已解决事件（不含待归属私有内容）。
        val openRows = ArrayList<JSONObject>()
        val resolvedRows = ArrayList<JSONObject>()
        try {
            val db = com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase
            db.rawQuery(
                "SELECT e.title,e.status,e.summary,e.series_key,e.owner FROM memory_events e " +
                    "JOIN (SELECT series_key, MAX(updated_at) AS mx, MAX(rowid) AS mr FROM memory_events WHERE valid=1 GROUP BY series_key) x " +
                    "ON e.series_key=x.series_key AND e.rowid=x.mr WHERE e.valid=1 ORDER BY e.updated_at DESC LIMIT 30",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val st = (c.getString(1) ?: "").uppercase()
                    val row = JSONObject().put("title", (c.getString(0) ?: "").take(40))
                        .put("status", st).put("summary", (c.getString(2) ?: "").take(60))
                        .put("series", c.getString(3) ?: "").put("owner", c.getString(4) ?: "")
                    if (st !in setOf("DONE", "CANCELLED")) {
                        if (openRows.size < 6) openRows.add(row)
                    } else if (resolvedRows.size < 4) {
                        resolvedRows.add(row)
                    }
                }
            }
        } catch (_: Exception) {
        }
        val openEvents = openRows
        val resolved = resolvedRows
        val goals = try {
            store.activeGoals(8)
        } catch (_: Exception) {
            emptyList()
        }
        val dueGoals = goals.filter { it.nextCheckAt in 1..now }
        val activeMemories = try {
            com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM memories WHERE status='ACTIVE' AND deleted_at IS NULL", null,
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
        } catch (_: Exception) {
            0
        }
        val newMemories = try {
            com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase.rawQuery(
                "SELECT COUNT(*) FROM memories WHERE status='ACTIVE' AND deleted_at IS NULL AND updated_at>=?",
                arrayOf((now - 6 * 3_600_000L).toString()),
            ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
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
        for (e in openEvents) eventArr.put(JSONObject(e.toString()))
        val resolvedArr = JSONArray()
        for (e in resolved) resolvedArr.put(JSONObject(e.toString()))
        // Phase 7.6：计划与已取消/已完成事件的冲突检查（程序只做文本重叠与状态提示，最终动作仍由模型决定）
        val resolvedTexts = resolved.map {
            (it.optString("title") + " " + it.optString("summary") + " " + it.optString("status"))
        }
        fun grams(s: String): Set<String> {
            val t = s.replace(Regex("[\\s，。、；：,.;:!！?？\"“”（）()\\[\\]-]"), "")
            val out = HashSet<String>()
            var i = 0
            while (i + 1 < t.length) {
                out.add(t.substring(i, i + 2))
                i++
            }
            return out
        }
        val goalsNeedReview = ArrayList<String>()
        val goalArr = JSONArray()
        for (g in goals) {
            val gGrams = grams(g.title + g.detail)
            var matched = ""
            for (rt in resolvedTexts) {
                val shared = gGrams.intersect(grams(rt))
                // 命中 2 个以上二元组（如“元旦/旅游/旅行/香港”），认为该计划可能已被这起已结束事件取代
                if (shared.size >= 2) {
                    matched = rt.take(60)
                    break
                }
            }
            if (matched.isNotEmpty()) goalsNeedReview.add(g.id)
            goalArr.put(
                JSONObject().put("id", g.id).put("title", g.title.take(40)).put("kind", g.kind.wire)
                    .put("progress", g.progress.take(60)).put("next_check_at", g.nextCheckAt)
                    .put("check_count", g.checkCount).put("steps", JSONArray(g.steps))
                    .put("needs_review", matched.isNotEmpty())
                    .put("possible_resolved_event", matched),
            )
        }
        val recentActions = JSONArray()
        for (a in store.recentActions(5)) {
            recentActions.put(
                JSONObject().put("kind", a.optString("kind")).put("status", a.optString("status"))
                    .put("at", a.optLong("at")),
            )
        }
        // Phase 7.6：上次思考之后用户自然聊天里出现的新消息（让智能体从聊天发现值得关注的信息，
        // 以及感知用户改主意/取消计划）。只给短文本，不落日志。
        // Phase 9.6：只读真实数据类（real）的用户消息——audio_test/mock/debug 消息不入智能体视野，
        // 修复 9.5.1 查明的「测试聊天进入每日反思/主动关怀」污染（按持久化数据类别过滤，不靠会话标志）
        val lastThinkAt = store.kvLong("last_think_at", 0L)
        val recentChat = ArrayList<Pair<String, String>>()
        var newChatMaxId = 0L
        try {
            val sql = "SELECT m.id,m.speaker,m.text FROM messages m WHERE m.role='user' AND m.deleted_at IS NULL " +
                "AND COALESCE(m.data_class,'real')='real' " +
                "AND m.ts > ? AND m.text NOT LIKE '%测试第%' AND m.text NOT LIKE 'DEBUG%' ORDER BY m.id DESC LIMIT 6"
            repos.let { r ->
                val db = com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase
                db.rawQuery(sql, arrayOf(lastThinkAt.toString())).use { c ->
                    while (c.moveToNext()) {
                        val id = c.getLong(0)
                        if (id > newChatMaxId) newChatMaxId = id
                        val sp = c.getString(1) ?: ""
                        val who = when (sp) {
                            "owner_male" -> "男主人"
                            "owner_female" -> "女主人"
                            else -> "身份未确认"
                        }
                        recentChat.add(who to (c.getString(2) ?: "").trim().take(100))
                    }
                }
            }
        } catch (_: Exception) {
        }
        val chatArr = JSONArray()
        for ((who, text) in recentChat.asReversed()) {
            chatArr.put(JSONObject().put("who", who).put("text", text))
        }
        // 进行中的计划类记忆（跨成员读取：用户最近说过的计划/项目/目标，供智能体判断是否值得跟进）
        val planArr = JSONArray()
        try {
            val db = com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase
            db.rawQuery(
                "SELECT type,content,updated_at,owner FROM memories WHERE status='ACTIVE' AND deleted_at IS NULL " +
                    "AND type IN ('GOAL','PROJECT','EPISODIC') ORDER BY updated_at DESC LIMIT 8",
                null,
            ).use { c ->
                while (c.moveToNext()) {
                    val owner = c.getString(3) ?: ""
                    planArr.put(
                        JSONObject().put("type", c.getString(0) ?: "").put("content", (c.getString(1) ?: "").take(80))
                            .put("age_h", ((now - c.getLong(2)) / 3_600_000L).coerceAtLeast(0))
                            .put("who", if (owner.isBlank()) "shared" else owner),
                    )
                }
            }
        } catch (_: Exception) {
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
            .put("goals_need_review", JSONArray(goalsNeedReview))
            .put("due_goals", dueGoals.size)
            .put("recent_user_chat", chatArr)
            .put("plans", planArr)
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
        // Phase 7.6：上次思考后用户又聊了新内容 = 真实信息变化（可能包含新的关注点或改主意）
        if (recentChat.isNotEmpty()) triggers.add("new_chat")
        // 已有内部计划与已取消/已完成事件冲突：必须优先处理，避免旧任务继续执行
        if (goalsNeedReview.isNotEmpty()) triggers.add("goal_stale")
        // 注意：focus/recent_chat/last_action/canSpeak 不作为触发源——
        // 它们要么是内部状态（思考本身会改 last_action，纳入会自触发循环），
        // 要么不能单独证明「有新信息」。无新信息时只做本地检查，不调用模型。

        // 指纹：只包含真实信息变化（事件进展、目标变化、新记忆、待整理量、到期目标）。
        // 不含时间——仅时间流逝不构成新的信息；不含 last_action/canSpeak 等内部状态。
        val hash = buildString {
            append(owner)
            append('|').append(openEvents.joinToString(",") { it.optString("series") + it.optString("status") + it.optString("summary") })
            append('|').append(goals.joinToString(",") { it.id + it.updatedAt + it.progress })
            append('|').append(goalsNeedReview.joinToString(","))
            append('|').append(newMemories).append('|').append(pendingConsolidate)
            append('|').append(dueGoals.size)
            append('|').append(newChatMaxId)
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
