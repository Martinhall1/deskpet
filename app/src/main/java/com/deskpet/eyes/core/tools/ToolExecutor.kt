package com.deskpet.eyes.core.tools

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.event.EventBus
import com.deskpet.eyes.core.memory.MemoryManager
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.engine.character.PetPose
import org.json.JSONArray
import org.json.JSONObject

/**
 * P3.7 本地情绪/动作/记忆工具执行接口（Function Calling 的本地执行端）。
 *
 * - 所有参数严格校验：表情/动作必须命中白名单，强度/时长/坐标必须在范围内。
 * - 非法参数直接拒绝并返回结构化错误，不会让模型随意写入内部状态。
 * - 工具调用默认只在本机执行；是否允许云端实时模型调用工具由 settings.toolsEnabled 控制（默认关闭），
 *   关闭时表情仍由语音状态机与本地规则驱动，不影响已验证的实时语音链路。
 */
class ToolExecutor(private val ctx: Context, private val engine: EyeEngine) {

    private val appCtx = ctx.applicationContext
    private val repos = SqliteRepositories.get(appCtx)
    private val memory = MemoryManager(appCtx)

    fun execute(name: String, args: JSONObject): JSONObject {
        val res = try {
            if (name in SERVER_TOOLS) {
                // P4.2：统一业务工具由服务器执行（时间/任务/天气/搜索/记忆），手机只做转发与结果回填
                com.deskpet.eyes.server.ServerClient.get(appCtx).executeTool(name, args)
            } else when (name) {
                "set_emotion" -> setEmotion(args)
                "look_at" -> lookAt(args)
                "play_action" -> playAction(args)
                "remember", "memory.save" -> remember(args)
                "recall", "memory.search" -> recall(args)
                "memory.forget" -> forget(args)
                "device.list" -> deviceList()
                else -> error("unknown_tool")
            }
        } catch (e: Exception) {
            Log.w(TAG, "TOOL_FAIL $name ${e.javaClass.simpleName}")
            error("exception:${e.javaClass.simpleName}")
        }
        Log.i(TAG, "TOOL_CALL name=$name ok=${res.optBoolean("ok")} result=${res.toString().take(160)}")
        return res
    }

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

    private fun remember(a: JSONObject): JSONObject {
        val content = a.optString("content", "").trim()
        if (content.length !in 1..200) return error("invalid_content")
        val r = memory.processUserMessage("帮我记住 $content")
        if (r.has("rejected")) return error("sensitive_rejected")
        val actions = r.optJSONArray("actions") ?: JSONArray()
        return ok().put("actions", actions)
    }

    private fun recall(a: JSONObject): JSONObject {
        val q = a.optString("query", "").trim()
        if (q.isEmpty() || q.length > 100) return error("invalid_query")
        val hits = repos.memories.search(q, limit = 5)
        repos.memories.touchUsed(hits.map { it.id })
        val arr = JSONArray()
        for (m in hits) arr.put(JSONObject().put("id", m.id).put("content", m.content))
        return ok().put("hits", arr)
    }

    private fun forget(a: JSONObject): JSONObject {
        val q = a.optString("query", "").trim()
        if (q.isEmpty()) return error("invalid_query")
        val n = memory.forget(q)
        return ok().put("forgotten", n)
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
        private val SERVER_TOOLS = setOf(
            "get_datetime", "calculate_date", "create_task", "update_task", "cancel_task", "list_tasks",
            "snooze_task", "stop_alarm", "get_weather", "search_information", "search_memory", "save_memory",
        )
    }
}
