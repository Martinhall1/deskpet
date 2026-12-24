package com.deskpet.eyes.core.agent

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.core.assistant.InformationProvider
import com.deskpet.eyes.core.dev.DevClock
import com.deskpet.eyes.core.memory.MemoryConsolidator
import com.deskpet.eyes.voice.VoiceStore
import org.json.JSONObject
import java.util.Calendar

/**
 * P5.5 行动执行器：只执行模型给出的结构化决定，并做最后一道校验。
 *
 * 校验项：能不能说话（会话/闹钟/播报中）、免打扰时段、主动说话频次、目标是否重复、
 * 计划数量上限、单动作超时。任何一步失败都记录在 agent_actions，便于复盘，不会无限重试。
 */
class ActionExecutor(private val ctx: Context, private val store: AgentStore) {

    private val appCtx = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())

    fun execute(decision: JSONObject): JSONObject {
        val action = decision.optString("action")
        val t0 = System.currentTimeMillis()
        val result = when (action) {
            "KEEP_QUIET" -> JSONObject().put("ok", true).put("detail", "quiet")
            "SPEAK", "FOLLOW_UP" -> speak(decision, action)
            "PREPARE_TOPIC" -> prepareTopic(decision)
            "QUERY_INFO" -> queryInfo(decision)
            "CONSOLIDATE_MEMORY" -> consolidate()
            "CREATE_GOAL" -> createGoal(decision)
            "UPDATE_GOAL" -> updateGoal(decision)
            "ABANDON_GOAL" -> abandonGoal(decision)
            "DEFER" -> defer(decision)
            "REFLECT" -> reflect()
            else -> JSONObject().put("ok", false).put("error", "unknown_action")
        }
        result.put("action", action).put("ms", System.currentTimeMillis() - t0)
        store.putKv(
            "last_action",
            JSONObject().put("action", action).put("at", DevClock.now())
                .put("ok", result.optBoolean("ok")).put("detail", result.optString("detail")).toString(),
        )
        store.recordAction(
            kind = action,
            goalId = decision.optJSONObject("goal")?.optString("id") ?: "",
            payload = JSONObject().put("reason", decision.optString("reason").take(120)),
            result = result,
            status = if (result.optBoolean("ok")) "DONE" else "FAILED",
            dedupeKey = dedupeKeyOf(decision),
            costMs = result.optLong("ms"),
            tokens = decision.optInt("_tokens", 0),
        )
        Log.i(TAG, "AGENT_ACTION action=$action ok=${result.optBoolean("ok")} detail=${result.optString("detail").take(40)}")
        return result
    }

    private fun dedupeKeyOf(decision: JSONObject): String {
        val action = decision.optString("action")
        val text = decision.optString("speak_text").take(20)
        val goal = decision.optJSONObject("goal")?.optString("title", "")?.take(20) ?: ""
        return "$action|$text|$goal"
    }

    // ---------------- 说话 ----------------

    private fun speak(decision: JSONObject, action: String): JSONObject {
        val text = decision.optString("speak_text").trim().take(60)
        if (text.length < 2) return JSONObject().put("ok", false).put("error", "empty_text")
        if (!canSpeakNow()) {
            // 不能说话时降级为「准备话题」，避免丢失有价值内容
            store.putKv("next_topic", text)
            return JSONObject().put("ok", true).put("detail", "deferred_to_topic")
        }
        val dedupe = dedupeKeyOf(decision)
        val last = store.findActionDedupe(dedupe)
        if (last != null && DevClock.now() - last.optLong("at") < 6 * 3_600_000L) {
            return JSONObject().put("ok", false).put("error", "duplicate_speak")
        }
        val proactive = EngineHolder.proactive ?: return JSONObject().put("ok", false).put("error", "no_proactive")
        // P5.7 播报结果追踪：提交成功 ≠ 播放成功。真实结束（完成/被打断）由 ProactiveManager
        // 的 speechEndListener 回写 agent_actions，状态机为 SUBMITTED → PLAYED / INTERRUPTED / FAILED。
        val actionKind = action
        main.post {
            try {
                proactive.speakWithRetry(text, recordAsAssistant = true) { submitted ->
                    if (!submitted) {
                        store.recordAction(
                            kind = actionKind, payload = JSONObject().put("stage", "submit"),
                            result = JSONObject().put("ok", false), status = "FAILED",
                            dedupeKey = dedupe,
                        )
                    } else {
                        store.recordAction(
                            kind = actionKind, payload = JSONObject().put("stage", "submit"),
                            result = JSONObject().put("ok", true).put("text_chars", text.length),
                            status = "SUBMITTED", dedupeKey = dedupe,
                        )
                        proactive.addSpeechEndListener { interrupted ->
                            store.recordAction(
                                kind = actionKind, payload = JSONObject().put("stage", "playback"),
                                result = JSONObject().put("ok", !interrupted)
                                    .put("interrupted", interrupted),
                                status = if (interrupted) "INTERRUPTED" else "PLAYED",
                                dedupeKey = dedupe,
                            )
                            Log.i(TAG, "AGENT_SPEAK_END kind=$actionKind interrupted=$interrupted chars=${text.length}")
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        if (action == "FOLLOW_UP" || action == "SPEAK") {
            // 跟进的往往是某个目标：记一次检查，避免同一天反复追问
            val title = decision.optJSONObject("goal")?.optString("title", "") ?: ""
            val gid = decision.optJSONObject("goal")?.optString("id", "") ?: ""
            val g = when {
                title.isBlank() -> null
                else -> store.activeGoals(20).firstOrNull { it.title.contains(title.take(8)) }
            } ?: gid.takeIf { it.isNotBlank() }?.let { store.getGoal(it) }
            if (g != null) {
                store.updateGoal(
                    g,
                    progress = "已${if (action == "FOLLOW_UP") "跟进" else "主动建议"}：${text.take(40)}",
                    addCheck = true,
                    nextCheckAt = DevClock.now() + 20 * 3_600_000L,
                )
            }
        }
        return JSONObject().put("ok", true).put("detail", "submitted")
            .put("text_chars", text.length).put("track", "agent_actions")
    }

    private fun canSpeakNow(): Boolean {
        val proactive = EngineHolder.proactive ?: return false
        if (!proactive.canSpeakNow()) return false
        val settings = try {
            VoiceStore(appCtx).load()
        } catch (_: Exception) {
            return false
        }
        if (!settings.proactiveEnabled || !settings.proactiveVoice) return false
        if (inQuietHours(settings.proactiveQuietStart, settings.proactiveQuietEnd)) return false
        // Phase 7.8：用户说“今天别主动打扰我/半小时内别说话”期间不主动开口
        if (com.deskpet.eyes.core.prefs.UserPreferences.isProactivePaused(appCtx, DevClock.now())) return false
        // 自主说话频次上限：每小时最多 2 次（用户明确委托的留言走投递队列，不受此限）
        val hourAgo = DevClock.now() - 3_600_000L
        val recent = store.recentActions(30).count {
            (it.optString("kind") == "SPEAK" || it.optString("kind") == "FOLLOW_UP") &&
                it.optLong("at") >= hourAgo && it.optString("status") == "DONE"
        }
        return recent < 2
    }

    private fun inQuietHours(startRaw: String, endRaw: String): Boolean {
        val start = parseHm(startRaw) ?: return false
        val end = parseHm(endRaw) ?: return false
        val cal = Calendar.getInstance().apply { timeInMillis = DevClock.now() }
        val now = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (start <= end) now in start until end else now >= start || now < end
    }

    private fun parseHm(raw: String): Int? {
        val p = raw.trim().split(":")
        if (p.size != 2) return null
        val h = p[0].toIntOrNull() ?: return null
        val m = p[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    // ---------------- 其他动作 ----------------

    private fun prepareTopic(decision: JSONObject): JSONObject {
        val text = decision.optString("speak_text").ifBlank { decision.optString("reason") }.trim().take(60)
        if (text.length < 2) return JSONObject().put("ok", false).put("error", "empty_topic")
        store.putKv("next_topic", text)
        return JSONObject().put("ok", true).put("detail", "topic_saved")
    }

    private fun queryInfo(decision: JSONObject): JSONObject {
        val q = decision.optString("query").trim().take(80)
        if (q.length < 2) return JSONObject().put("ok", false).put("error", "empty_query")
        return try {
            val r = InformationProvider(appCtx).search(q)
            val summary = r.optString("summary", r.optString("answer", "")).take(120)
            if (summary.isNotBlank()) store.putKv("next_topic", "查到 $q：$summary")
            // Phase 7.6：查询结果写回关联计划进度并安排稍后复查（后续可据结果继续规划/主动建议）
            val goalRef = decision.optJSONObject("goal")?.optString("id", "")?.ifBlank { null }
                ?: decision.optString("goal_id", "").takeIf { it.isNotBlank() }
            var goalUpdated = false
            if (goalRef != null) {
                val g = store.getGoal(goalRef)
                    ?: store.activeGoals(20).firstOrNull { it.title.contains(goalRef.take(8)) }
                if (g != null && summary.isNotBlank()) {
                    store.updateGoal(
                        g,
                        progress = "查询「$q」：${summary.take(60)}",
                        nextCheckAt = DevClock.now() + 15 * 60_000L,
                        addCheck = true,
                    )
                    goalUpdated = true
                }
            }
            JSONObject().put("ok", r.optBoolean("ok", true))
                .put("detail", "queried").put("summary_chars", summary.length)
                .put("summary", summary.take(80)).put("goal_updated", goalUpdated)
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.javaClass.simpleName)
        }
    }

    private fun consolidate(): JSONObject {
        return try {
            val r = MemoryConsolidator(appCtx).consolidate(force = false)
            JSONObject().put("ok", r.optBoolean("ok", false))
                .put("detail", r.optString("reason", "consolidated"))
                .put("facts", r.optInt("facts", 0)).put("events", r.optInt("events", 0))
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.javaClass.simpleName)
        }
    }

    private fun createGoal(decision: JSONObject): JSONObject {
        val g = decision.optJSONObject("goal") ?: return JSONObject().put("ok", false).put("error", "missing_goal")
        val title = g.optString("title").trim()
        if (title.length < 2) return JSONObject().put("ok", false).put("error", "empty_title")
        val active = store.activeGoals(30)
        if (active.size >= 8) return JSONObject().put("ok", false).put("error", "too_many_goals")
        val steps = ArrayList<String>()
        val arr = g.optJSONArray("steps")
        if (arr != null) for (i in 0 until minOf(arr.length(), 6)) arr.optString(i).takeIf { it.isNotBlank() }?.let { steps.add(it) }
        val nextMin = g.optInt("next_check_min", 60).coerceIn(5, 7 * 24 * 60)
        val goal = store.addGoal(
            title = title,
            detail = g.optString("detail"),
            kind = if (g.optString("kind").equals("USER", true)) GoalKind.USER else GoalKind.SELF,
            priority = g.optInt("priority", 5),
            steps = steps,
            nextCheckAt = DevClock.now() + nextMin * 60_000L,
            dedupeKey = "goal|" + title.take(30),
        ) ?: return JSONObject().put("ok", false).put("error", "duplicate_or_failed")
        // Phase 7.6：新计划替代旧计划（用户改主意）时，按 goal.supersedes 自动中止旧计划，避免旧任务继续执行
        val superseded = org.json.JSONArray()
        val sup = g.optJSONArray("supersedes") ?: g.optJSONArray("cancel_ids")
        if (sup != null) {
            for (i in 0 until sup.length()) {
                val ref = sup.optString(i).trim()
                if (ref.isBlank() || ref == goal.id) continue
                val old = store.getGoal(ref)
                    ?: store.activeGoals(30).firstOrNull { it.id == ref || it.title.contains(ref.take(8)) }
                if (old != null && old.id != goal.id && old.status == GoalStatus.ACTIVE) {
                    store.finishGoal(old.id, GoalStatus.CANCELLED, "被新计划替代：${title.take(30)}")
                    superseded.put(old.id)
                }
            }
        }
        return JSONObject().put("ok", true).put("detail", "goal_created").put("goal_id", goal.id)
            .put("superseded", superseded)
    }

    private fun updateGoal(decision: JSONObject): JSONObject {
        val g = decision.optJSONObject("goal") ?: return JSONObject().put("ok", false).put("error", "missing_goal")
        val id = g.optString("id")
        val goal = (if (id.isNotBlank()) store.getGoal(id) else g.optString("title").let { t ->
            if (t.isBlank()) null else store.activeGoals(20).firstOrNull { it.title.contains(t.take(8)) }
        }) ?: return JSONObject().put("ok", false).put("error", "goal_not_found")
        val status = g.optString("status").uppercase()
        if (status == "DONE" || status == "CANCELLED") {
            store.finishGoal(goal.id, GoalStatus.from(status), g.optString("progress", "已完成"))
            return JSONObject().put("ok", true).put("detail", "goal_$status").put("goal_id", goal.id)
        }
        val nextMin = g.optInt("next_check_min", 0)
        val nextAt = if (nextMin > 0) DevClock.now() + nextMin.coerceIn(5, 7 * 24 * 60) * 60_000L else null
        store.updateGoal(goal, progress = g.optString("progress").takeIf { it.isNotBlank() }, nextCheckAt = nextAt, addCheck = true)
        return JSONObject().put("ok", true).put("detail", "goal_updated").put("goal_id", goal.id)
    }

    private fun abandonGoal(decision: JSONObject): JSONObject {
        val g = decision.optJSONObject("goal") ?: return JSONObject().put("ok", false).put("error", "missing_goal")
        val id = g.optString("id")
        val goal = (if (id.isNotBlank()) store.getGoal(id) else g.optString("title").let { t ->
            if (t.isBlank()) null else store.activeGoals(20).firstOrNull { it.title.contains(t.take(8)) }
        }) ?: return JSONObject().put("ok", false).put("error", "goal_not_found")
        store.finishGoal(goal.id, GoalStatus.CANCELLED, g.optString("progress", "放弃"))
        return JSONObject().put("ok", true).put("detail", "goal_abandoned")
    }

    private fun defer(decision: JSONObject): JSONObject {
        val min = decision.optInt("defer_min", 30).coerceIn(5, 24 * 60)
        store.putKv("defer_until", (DevClock.now() + min * 60_000L).toString())
        return JSONObject().put("ok", true).put("detail", "deferred").put("minutes", min)
    }

    private fun reflect(): JSONObject {
        return try {
            val r = ReflectionEngine(appCtx).run(force = true)
            JSONObject().put("ok", r.optBoolean("ok", false)).put("detail", r.optString("reason", "reflected"))
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", e.javaClass.simpleName)
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
