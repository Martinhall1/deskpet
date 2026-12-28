package com.deskpet.eyes.core.agent

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.ai.ChatMsg
import com.deskpet.eyes.core.ai.LlmGateway
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.dev.DevClock
import com.deskpet.eyes.core.memory.MemoryEventStore
import com.deskpet.eyes.core.persona.DiaryStore
import com.deskpet.eyes.core.persona.PersonaGrowth
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * P5.6 每日自主反思。
 *
 * 用一次低成本模型调用总结：今天发生了什么、两位成员各自在关注什么、哪些事还没做完、
 * 有哪些承诺、哪些交流方式需要改进、明天值得关注什么。
 *
 * 约束：
 * - 没有新内容就跳过（不产生费用）；
 * - 只写「可解释的摘要」到日记，不写模型内部推理，不把推测写成事实；
 * - 行为改进只更新偏好（PersonaGrowth），不直接改核心人格；
 * - 默认每天一次，必要时（内容很多）才做一次更深的周总结。
 */
class ReflectionEngine(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val store = AgentStore(appCtx)
    private val diary = DiaryStore(appCtx)
    private val events = MemoryEventStore(appCtx)
    private val growth = PersonaGrowth.get(appCtx)

    fun lastReflectAt(): Long = store.kvLong("last_reflect_at", 0L)

    /** 今天是否已经反思过。 */
    fun reflectedToday(): Boolean = DevClock.dayKey(lastReflectAt()) == DevClock.dayKey()

    /**
     * 是否值得反思：今天还没反思过，并且窗口内有真实新内容（对话/事件/目标变化）。
     */
    fun shouldRun(): Boolean {
        if (reflectedToday()) return false
        val since = lastReflectAt().takeIf { it > 0 } ?: (DevClock.now() - 24 * 3_600_000L)
        val msgs = userMessagesSince(since, 200).size
        val ev = try {
            events.recent(20).count { it.updatedAt > since }
        } catch (_: Exception) {
            0
        }
        val goals = try {
            store.activeGoals(20).count { it.updatedAt > since }
        } catch (_: Exception) {
            0
        }
        val worth = msgs >= 4 || ev > 0 || goals > 1
        Log.i(TAG, "REFLECT_CHECK msgs=$msgs events=$ev goals=$goals worth=$worth")
        return worth
    }

    fun run(force: Boolean = false): JSONObject {
        if (!force && !shouldRun()) return JSONObject().put("ok", false).put("reason", "skip")
        if (reflectedToday() && !force) return JSONObject().put("ok", false).put("reason", "already_today")
        val now = DevClock.now()
        val since = lastReflectAt().takeIf { it > 0 && !force } ?: (now - 24 * 3_600_000L)
        val messages = userMessagesSince(since, 300)
        val openEvents = try {
            events.openEvents(8)
        } catch (_: Exception) {
            emptyList()
        }
        val resolved = try {
            events.resolvedRecent(2, 6)
        } catch (_: Exception) {
            emptyList()
        }
        val goals = try {
            store.activeGoals(10)
        } catch (_: Exception) {
            emptyList()
        }
        val actions = try {
            store.recentActions(12)
        } catch (_: Exception) {
            emptyList()
        }
        if (messages.isEmpty() && openEvents.isEmpty() && goals.isEmpty()) {
            return JSONObject().put("ok", false).put("reason", "no_content")
        }

        val transcript = StringBuilder()
        for (m in messages.takeLast(120)) {
            val who = when (m.first) {
                "owner_female" -> "女主"
                "owner_male" -> "男主"
                else -> "家人"
            }
            transcript.append(who).append("：").append(m.second.take(120)).append('\n')
        }
        if (transcript.length > 3200) transcript.setLength(3200)

        val sys = "你是朵朵的自我复盘助手。根据今天的真实记录写一份简短复盘，只输出 JSON。\n" +
            "要求：\n" +
            "1. 只依据给出的记录，不要编造没发生过的事；没提到的字段留空数组或空字符串。\n" +
            "2. 严格区分：已经发生的事实、可能存在的需求（推测）、准备执行的行动；推测只能写在 suggestions/questions 里，不得写成已发生事实或用户已确认事实。\n" +
            "3. diary 只记录真实经历、实际行动及简短决策摘要，不要把推测/计划写成已经发生。\n" +
            "4. 已解决的事情不要再列入未完事项；关注成员各自偏好与共同经历。\n" +
            "输出格式：{\"summary\":\"今天一两句话总结\",\"important\":[\"重要的事\"]," +
            "\"per_member\":{\"male\":[\"男主关注的事\"],\"female\":[\"女主关注的事\"]}," +
            "\"unfinished\":[\"还没做完的事\"],\"promises\":[\"答应过用户的事\"]," +
            "\"behavior\":[{\"key\":\"answer_length|humor|topics|care_time|annoyance|background\",\"value\":\"需要改进的交流方式\"}]," +
            "\"questions\":[\"证据不足、值得下次自然澄清的问题\"]," +
            "\"suggestions\":[\"可能的需求/值得准备的话题（未确认推测，不要当成事实）\"]," +
            "\"tomorrow\":[\"明天值得关注的事\"],\"diary\":[\"用第一人称写的今天做过的事，2~5 条\"]}"
        val user = buildString {
            append("今天：").append(DevClock.dayKey(now)).append('\n')
            append("对话记录：\n").append(if (transcript.isBlank()) "（今天没有对话）" else transcript).append('\n')
            append("还在进行的事：").append(openEvents.joinToString("；") { it.title + "/" + it.status.zh }).append('\n')
            append("最近结束的事：").append(resolved.joinToString("；") { it.title + "/" + it.status.zh }).append('\n')
            append("进行中的计划：").append(goals.joinToString("；") { it.title + ":" + it.progress }).append('\n')
            append("今天做过的动作：").append(actions.joinToString("；") { it.optString("kind") })
        }
        // Phase 9.8：切换已验证可用的 OpenAI 兼容端点（旧原生端点已不稳定）
        val r = LlmGateway.get(appCtx).compatibleChat(
            task = LlmGateway.Tasks.REFLECT,
            model = "qwen-flash",
            messages = org.json.JSONArray()
                .put(org.json.JSONObject().put("role", "system").put("content", sys))
                .put(org.json.JSONObject().put("role", "user").put("content", user)),
            maxTokens = 700,
            temperature = 0.3,
            timeoutSec = 30,
            budgeted = true,
        )
        if (!r.ok) {
            Log.i(TAG, "REFLECT_FAIL error=${r.error}")
            return JSONObject().put("ok", false).put("reason", r.error)
        }
        val o = LlmGateway.extractJsonObject(r.content) ?: return JSONObject().put("ok", false).put("reason", "parse_fail")

        // 写日记（家庭共享一篇 + 每位成员一段）
        val day = DevClock.dayKey(now)
        val diaryLines = ArrayList<String>()
        o.optJSONArray("diary")?.let { arr ->
            for (i in 0 until minOf(arr.length(), 6)) arr.optString(i).takeIf { it.isNotBlank() }?.let { diaryLines.add(it) }
        }
        if (diaryLines.isEmpty()) {
            o.optJSONArray("important")?.let { arr ->
                for (i in 0 until minOf(arr.length(), 5)) arr.optString(i).takeIf { it.isNotBlank() }?.let { diaryLines.add(it) }
            }
        }
        val summary = o.optString("summary").take(200)
        val body = buildString {
            if (summary.isNotBlank()) append(summary).append("\n\n")
            if (diaryLines.isNotEmpty()) {
                append("今天做的事：\n")
                for (l in diaryLines) append("- ").append(l.take(80)).append('\n')
            }
            val unfinished = o.optJSONArray("unfinished")
            if (unfinished != null && unfinished.length() > 0) {
                append("\n还没做完：\n")
                for (i in 0 until minOf(unfinished.length(), 5)) append("- ").append(unfinished.optString(i).take(60)).append('\n')
            }
            val promises = o.optJSONArray("promises")
            if (promises != null && promises.length() > 0) {
                append("\n答应过的事：\n")
                for (i in 0 until minOf(promises.length(), 5)) append("- ").append(promises.optString(i).take(60)).append('\n')
            }
            val tomorrow = o.optJSONArray("tomorrow")
            if (tomorrow != null && tomorrow.length() > 0) {
                append("\n明天关注：\n")
                for (i in 0 until minOf(tomorrow.length(), 5)) append("- ").append(tomorrow.optString(i).take(60)).append('\n')
            }
        }
        val stats = JSONObject()
            .put("messages", messages.size)
            .put("open_events", openEvents.size)
            .put("goals", goals.size)
            .put("model", r.model)
            .put("tokens", r.tokensIn + r.tokensOut)
        if (body.isNotBlank()) diary.save(day = day, owner = "", content = body, stats = stats)

        // 分成员日记（只写属于该成员的内容）
        val per = o.optJSONObject("per_member")
        if (per != null) {
            for ((owner, key) in listOf("owner_male" to "male", "owner_female" to "female")) {
                val arr = per.optJSONArray(key) ?: continue
                val lines = ArrayList<String>()
                for (i in 0 until minOf(arr.length(), 5)) arr.optString(i).takeIf { it.isNotBlank() }?.let { lines.add(it) }
                if (lines.isNotEmpty()) {
                    diary.save(
                        day = day, owner = owner,
                        content = "今天关注：\n" + lines.joinToString("\n") { "- " + it.take(70) },
                        stats = stats,
                    )
                }
            }
        }

        // 行为改进 → 缓慢学习（需要重复证据才进入提示词）
        val behavior = o.optJSONArray("behavior")
        if (behavior != null) {
            for (i in 0 until minOf(behavior.length(), 4)) {
                val b = behavior.optJSONObject(i) ?: continue
                growth.learn(b.optString("key"), b.optString("value"), 0.55f, "reflect")
            }
        }
        val tomorrow = o.optJSONArray("tomorrow")
        val focus = StringBuilder()
        if (tomorrow != null) {
            for (i in 0 until minOf(tomorrow.length(), 4)) {
                val s = tomorrow.optString(i).trim()
                if (s.isNotEmpty()) {
                    if (focus.isNotEmpty()) focus.append("；")
                    focus.append(s.take(50))
                }
            }
        }
        if (focus.isNotEmpty()) store.putKv("tomorrow_focus", focus.toString())
        // Phase 6.4：待澄清问题与推测性建议单独保存，不写入长期事实
        val qArr = o.optJSONArray("questions")
        if (qArr != null) {
            val arr = org.json.JSONArray()
            for (i in 0 until minOf(qArr.length(), 5)) qArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { arr.put(it.take(60)) }
            store.putKv("open_questions", arr.toString())
        }
        val sArr = o.optJSONArray("suggestions")
        if (sArr != null) {
            val arr = org.json.JSONArray()
            for (i in 0 until minOf(sArr.length(), 5)) sArr.optString(i).trim().takeIf { it.isNotEmpty() }?.let { arr.put(it.take(60)) }
            store.putKv("suggestions", arr.toString())
            val first = arr.optString(0)
            if (first.isNotBlank()) store.putKv("next_topic", first)
        }
        store.putKv("last_reflect_at", now.toString())
        store.putKv("last_reflect_summary", summary)
        Log.i(TAG, "REFLECT_OK msgs=${messages.size} chars=${body.length} day=$day model=${r.model}")
        return JSONObject().put("ok", true)
            .put("reason", "reflected")
            .put("messages", messages.size)
            .put("diary_chars", body.length)
            .put("model", r.model)
            .put("tokens", r.tokensIn + r.tokensOut)
    }

    /** 近窗口内的用户消息（带说话人），用于复盘。Phase 9.6：只统计真实数据类，测试消息不入反思/日记。 */
    private fun userMessagesSince(since: Long, limit: Int): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        try {
            DeskPetDb.get(appCtx).readableDatabase.rawQuery(
                "SELECT speaker,text FROM messages WHERE role='user' AND deleted_at IS NULL AND ts>=? " +
                    "AND COALESCE(data_class,'real')='real' ORDER BY id DESC LIMIT ?",
                arrayOf(since.toString(), limit.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val text = (c.getString(1) ?: "").trim()
                    if (text.isEmpty() || text.contains("测试第") || text.startsWith("DEBUG")) continue
                    out.add((c.getString(0) ?: "") to text)
                }
            }
        } catch (_: Exception) {
        }
        return out.reversed()
    }

    fun json(): JSONObject {
        val cal = Calendar.getInstance().apply { timeInMillis = DevClock.now() }
        return JSONObject()
            .put("last_reflect_at", lastReflectAt())
            .put("reflected_today", reflectedToday())
            .put("should_run", shouldRun())
            .put("day", DevClock.dayKey())
            .put("hour", cal.get(Calendar.HOUR_OF_DAY))
            .put("last_summary", store.kv("last_reflect_summary"))
            .put("tomorrow_focus", store.kv("tomorrow_focus"))
    }

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
