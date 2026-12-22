package com.deskpet.eyes.core.tools

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.core.assistant.InformationProvider
import com.deskpet.eyes.core.assistant.LocationProvider
import com.deskpet.eyes.core.assistant.TimeProvider
import com.deskpet.eyes.core.assistant.WeatherProvider
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.event.EventBus
import com.deskpet.eyes.core.memory.MemoryManager
import com.deskpet.eyes.core.tasks.LocalTaskManager
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.engine.character.PetPose
import org.json.JSONArray
import org.json.JSONObject

/**
 * P4.6.3 本地工具执行端（Function Calling）：
 * - 所有业务工具直接在手机本地执行，不依赖服务器配对/连接（serverConfigured/serverConnected 均不参与）。
 * - 参数严格校验；非法参数返回结构化错误。
 * - 执行耗时记录日志，用于延迟统计。
 */
class ToolExecutor(private val ctx: Context, private val engine: EyeEngine) {

    private val appCtx = ctx.applicationContext
    private val repos = SqliteRepositories.get(appCtx)
    private val memory = MemoryManager(appCtx)
    private val location = LocationProvider(appCtx)
    private val weather = WeatherProvider(appCtx)
    private val information = InformationProvider(appCtx)
    private val tasks = LocalTaskManager(appCtx)

    fun execute(name: String, args: JSONObject): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val res = try {
            when (name) {
                "set_emotion" -> setEmotion(args)
                "look_at" -> lookAt(args)
                "play_action" -> playAction(args)
                "get_datetime" -> TimeProvider.getDatetime(args)
                "calculate_date" -> TimeProvider.calculateDate(args)
                "get_location" -> getLocation(args)
                "get_weather" -> getWeather(args)
                "search_information" -> searchInformation(args)
                "create_task" -> tasks.create(args)
                "list_tasks" -> tasks.list(args)
                "update_task" -> tasks.update(args)
                "cancel_task" -> tasks.cancel(args)
                "snooze_task" -> snoozeTask(args)
                "stop_alarm" -> stopAlarm(args)
                "save_memory", "remember", "memory.save" -> saveMemory(args)
                "search_memory", "recall", "memory.search" -> searchMemory(args)
                "update_memory" -> updateMemory(args)
                "forget_memory", "memory.forget" -> forgetMemory(args)
                "create_conditional_reminder" -> createConditionalReminder(args)
                "device.list" -> deviceList()
                else -> error("unknown_tool")
            }
        } catch (e: Exception) {
            Log.w(TAG, "TOOL_FAIL $name ${e.javaClass.simpleName}: ${e.message}")
            error("exception:${e.javaClass.simpleName}")
        }
        val ms = SystemClock.elapsedRealtime() - t0
        Log.i(TAG, "TOOL_CALL name=$name ok=${res.optBoolean("ok")} exec_ms=$ms result=${res.toString().take(180)}")
        return res
    }

    // ---------------- 表情/动作 ----------------

    private fun setEmotion(a: JSONObject): JSONObject {
        val raw = a.optString("emotion", "").trim().lowercase()
        val emo = Emotion.entries.firstOrNull { it.id == raw } ?: return error("invalid_emotion")
        val intensity = a.optDouble("intensity", 0.7).toFloat()
        if (intensity.isNaN() || intensity < 0f || intensity > 1f) return error("intensity_out_of_range")
        val duration = a.optInt("duration_ms", 0)
        if (duration < 0 || duration > 10000) return error("duration_out_of_range")
        engine.setEmotion(emo, intensity, duration.toLong())
        EventBus.emit(EventBus.Types.EMOTION_CHANGED, JSONObject().put("emotion", emo.id).put("intensity", intensity))
        return ok().put("emotion", emo.id).put("intensity", intensity).put("duration_ms", duration)
    }

    private fun lookAt(a: JSONObject): JSONObject {
        if (!a.has("x") || !a.has("y")) return error("missing_xy")
        val x = a.optDouble("x", Double.NaN).toFloat()
        val y = a.optDouble("y", Double.NaN).toFloat()
        if (x.isNaN() || y.isNaN() || x !in -1f..1f || y !in -1f..1f) return error("coordinate_out_of_range")
        engine.lookAt(x, y)
        return ok().put("x", x).put("y", y)
    }

    private fun playAction(a: JSONObject): JSONObject {
        val raw = a.optString("action", "").trim().uppercase()
        val pose = PetPose.entries.firstOrNull { it.name == raw } ?: return error("invalid_action")
        val duration = a.optInt("duration_ms", 800)
        if (duration < 100 || duration > 3000) return error("duration_out_of_range")
        engine.playPoseAction(pose, duration.toLong())
        return ok().put("action", pose.name).put("duration_ms", duration)
    }

    // ---------------- 位置 / 天气 / 信息 ----------------

    private fun getLocation(a: JSONObject): JSONObject {
        val explicit = a.optString("city").trim()
        if (explicit.isNotEmpty()) {
            return JSONObject().put("ok", true).put("city", explicit).put("district", "")
                .put("source", "user_specified").put("stale", false)
        }
        return location.getLocation(refresh = a.optBoolean("refresh", false))
    }

    private fun getWeather(a: JSONObject): JSONObject {
        var city = a.optString("city").trim()
        if (city.isEmpty()) {
            city = location.cachedCity(30 * 60_000L)
            if (city.isEmpty()) city = location.defaultCity()
            if (city.isEmpty()) {
                val loc = location.getLocation(false, 2500L)
                if (loc.optBoolean("ok")) city = loc.optString("city")
            }
        }
        if (city.isEmpty()) {
            return JSONObject().put("ok", false).put("error", "need_city")
                .put("message", "请告诉我你要查询哪个城市，或在设置里填写默认城市")
        }
        return weather.getWeather(
            city = city,
            whenRaw = a.optString("when", "today"),
            needRaw = a.optString("need", "general"),
            refresh = a.optBoolean("refresh", false),
        )
    }

    private fun searchInformation(a: JSONObject): JSONObject {
        val q = a.optString("query").trim()
        if (q.isEmpty()) return error("missing_query")
        val fresh = a.optString("freshness", "")
        val refresh = a.optBoolean("refresh", false)
        // 同步缓存命中：直接给答案，不排队不收费
        if (!refresh) information.peekCache(q, fresh)?.let { return it }
        val settings = com.deskpet.eyes.voice.VoiceStore(appCtx).load()
        if (settings.asyncSearchEnabled) {
            // P4.9 慢任务后台执行：工具毫秒级返回「正在查询」，结果稍后主动告知
            return com.deskpet.eyes.core.tasks.AsyncTaskCenter.submitSearch(appCtx, q, fresh, refresh)
        }
        return information.search(q, fresh, refresh)
    }

    private fun createConditionalReminder(a: JSONObject): JSONObject {
        val trigger = a.optString("trigger").trim()
        val msg = a.optString("message").trim()
        if (trigger.isEmpty() || msg.isEmpty()) return error("missing_trigger_or_message")
        val p = com.deskpet.eyes.EngineHolder.proactive
            ?: return JSONObject().put("ok", false).put("error", "proactive_unavailable")
                .put("message", "条件提醒暂不可用")
        return p.addCondition(trigger, msg)
    }

    // ---------------- 任务 / 闹钟 ----------------

    private fun snoozeTask(a: JSONObject): JSONObject {
        val minutes = a.optInt("minutes", 5).coerceIn(1, 240)
        val taskId = a.optString("task_id").trim()
        val alarm = EngineHolder.alarm
        if (taskId.isEmpty() && alarm?.hasActive() == true) {
            alarm.snooze(minutes)
            return ok().put("minutes", minutes).put("message", "已推迟 ${minutes} 分钟提醒")
        }
        if (taskId.isNotEmpty()) {
            return tasks.update(JSONObject().put("task_id", taskId).put("in_minutes", minutes))
        }
        return JSONObject().put("ok", false).put("error", "no_active_alarm").put("message", "当前没有正在响的提醒可以推迟")
    }

    private fun stopAlarm(a: JSONObject): JSONObject {
        val alarm = EngineHolder.alarm
        if (alarm?.hasActive() == true) {
            alarm.stopRinging("voice_tool")
            return ok().put("stopped", true).put("message", "已停止响铃")
        }
        val taskId = a.optString("task_id").trim()
        if (taskId.isNotEmpty()) {
            val r = tasks.cancel(JSONObject().put("task_id", taskId))
            if (r.optBoolean("ok")) return r.put("stopped", true)
            return r
        }
        return ok().put("stopped", false).put("message", "当前没有正在响的闹钟")
    }

    // ---------------- 记忆 ----------------

    private fun saveMemory(a: JSONObject): JSONObject {
        val content = a.optString("content").trim()
        if (content.length !in 1..200) return error("invalid_content")
        val r = memory.saveExplicit(content, a.optString("type", "EXPLICIT_MEMORY"))
        return if (r.optBoolean("ok")) r else error(r.optString("error", "save_failed"))
    }

    private fun searchMemory(a: JSONObject): JSONObject {
        val q = a.optString("query").trim()
        val limit = a.optInt("limit", 8).coerceIn(1, 30)
        val hits = ArrayList<com.deskpet.eyes.core.domain.Memory>()
        if (q.isEmpty()) {
            hits.addAll(repos.memories.listActive(limit = limit))
        } else {
            // 直接命中 + 共享关键词的一跳关联（不引入向量库）
            hits.addAll(memory.relatedMemories(q, limit))
            // 语义补充：问"喜欢/偏好什么"时，把同领域（或全部）偏好记忆一并纳入，避免关键词未命中
            val wantsPref = listOf("喜欢", "偏好", "口味", "爱好", "兴趣", "爱喝", "爱吃", "习惯").any { q.contains(it) }
            if (wantsPref) {
                val domain = com.deskpet.eyes.core.memory.MemoryRules.domainOf(q)
                val prefs = repos.memories.listActive(limit = 100).filter { m ->
                    m.type == com.deskpet.eyes.core.domain.MemoryType.PREFERENCE &&
                        (domain == null || com.deskpet.eyes.core.memory.MemoryRules.domainOf(m.content) == domain)
                }
                for (m in prefs) {
                    if (hits.none { it.id == m.id }) hits.add(m)
                }
            }
        }
        if (q.isNotEmpty()) repos.memories.touchUsed(hits.map { it.id })
        val arr = JSONArray()
        for (m in hits.take(limit)) arr.put(JSONObject().put("id", m.id).put("content", m.content).put("type", m.type.name))
        val profile = JSONObject()
        for (f in repos.profiles.all()) profile.put(f.key, f.value)
        return ok().put("query", q).put("hits", arr).put("count", arr.length()).put("profile", profile)
            .put("source", "local_memory")
    }

    private fun updateMemory(a: JSONObject): JSONObject {
        val content = a.optString("content").trim()
        if (content.isEmpty()) return error("missing_content")
        var id = a.optString("id").trim()
        if (id.isEmpty()) {
            val q = a.optString("query").trim()
            if (q.isEmpty()) return error("missing_id_or_query")
            val hit = repos.memories.search(q, limit = 1).firstOrNull() ?: return error("memory_not_found")
            id = hit.id
        }
        val updated = memory.updateMemory(id, content)
        return if (updated) ok().put("id", id).put("content", content).put("message", "记忆已更新")
        else error("memory_not_found")
    }

    private fun forgetMemory(a: JSONObject): JSONObject {
        val id = a.optString("id").trim()
        val q = a.optString("query").trim()
        val n = when {
            id.isNotEmpty() -> memory.forgetById(id)
            q.isNotEmpty() -> memory.forget(q)
            else -> return error("missing_id_or_query")
        }
        return ok().put("forgotten", n).put("message", if (n > 0) "已遗忘 $n 条记忆" else "没有找到对应的记忆")
    }

    private fun deviceList(): JSONObject {
        val arr = JSONArray()
        for (d in repos.devices.list()) {
            arr.put(JSONObject().put("id", d.id).put("role", d.role.wire).put("name", d.name).put("capabilities", JSONObject(d.capabilitiesJson)))
        }
        return ok().put("devices", arr)
    }

    private fun ok() = JSONObject().put("ok", true)
    private fun error(code: String) = JSONObject().put("ok", false).put("error", code)

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
