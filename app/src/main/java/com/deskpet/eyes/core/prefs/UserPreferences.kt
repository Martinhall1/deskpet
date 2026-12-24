package com.deskpet.eyes.core.prefs

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.household.MemoryScopeContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Phase 7.8 自然语言管理的用户偏好（个人 / 家庭作用域）。
 *
 * - 数据保存在 SharedPreferences `deskpet_user_prefs` 的 JSON 中，不污染主业务库；
 * - 区分个人设置（称呼、回答长短、幽默、追问频率）与家庭共同设置（音量、免打扰截止时间）；
 * - 每条记录保留最近 3 个历史值，支持查询、修改、撤销（reset 到上一值或默认值）；
 * - 偏好只是「交流风格」约束，不改变朵朵的身份与安全规则。
 */
object UserPreferences {
    private const val TAG = "DeskPetVoice"
    private const val PREFS = "deskpet_user_prefs"

    const val SCOPE_HOUSEHOLD = "household"
    const val SCOPE_PERSONAL = "personal"

    /** 白名单：key → 作用域归属（household 表示默认家庭共同设置）。 */
    val KEYS: Map<String, String> = linkedMapOf(
        "address_name" to SCOPE_PERSONAL,
        "answer_length" to SCOPE_PERSONAL,
        "humor" to SCOPE_PERSONAL,
        "followup_freq" to SCOPE_PERSONAL,
        "volume" to SCOPE_HOUSEHOLD,
        "proactive_paused_until" to SCOPE_HOUSEHOLD,
    )

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun read(ctx: Context): JSONObject = try {
        JSONObject(prefs(ctx).getString("data", "{}"))
    } catch (_: Exception) {
        JSONObject()
    }

    private fun write(ctx: Context, data: JSONObject) {
        try {
            prefs(ctx).edit().putString("data", data.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun scopeObject(data: JSONObject, scope: String, owner: String): JSONObject {
        if (scope == SCOPE_HOUSEHOLD) {
            return data.optJSONObject("household") ?: JSONObject().also { data.put("household", it) }
        }
        val members = data.optJSONObject("members") ?: JSONObject().also { data.put("members", it) }
        return members.optJSONObject(owner) ?: JSONObject().also { members.put(owner, it) }
    }

    /** 解析实际作用域：auto 时按白名单默认 + 个人设置需要已确认身份。 */
    fun resolveScope(key: String, requested: String, owner: String): Pair<String, String>? {
        val k = key.trim().lowercase()
        val defaultScope = KEYS[k] ?: return null
        val req = requested.trim().lowercase()
        val scope = when (req) {
            SCOPE_HOUSEHOLD, SCOPE_PERSONAL -> req
            else -> defaultScope
        }
        if (scope == SCOPE_PERSONAL) {
            if (owner.isBlank() || owner == "unknown") return null
            return SCOPE_PERSONAL to owner
        }
        return SCOPE_HOUSEHOLD to ""
    }

    /** 读取值（含历史栈）。 */
    fun get(ctx: Context, key: String, scope: String, owner: String): JSONObject? {
        val k = key.trim().lowercase()
        val data = read(ctx)
        val sc = if (scope == SCOPE_HOUSEHOLD) data.optJSONObject("household") else data.optJSONObject("members")?.optJSONObject(owner)
        return sc?.optJSONObject(k)
    }

    fun stringValue(ctx: Context, key: String, scope: String, owner: String, default: String = ""): String =
        get(ctx, key, scope, owner)?.optString("value", default)?.ifBlank { default } ?: default

    fun longValue(ctx: Context, key: String, scope: String, owner: String, default: Long = 0L): Long =
        get(ctx, key, scope, owner)?.optLong("value", default) ?: default

    /** 设置偏好（带历史栈，最多保留 3 条便于撤销）。 */
    fun set(ctx: Context, key: String, value: String, scope: String, owner: String, by: String = ""): JSONObject {
        val k = key.trim().lowercase()
        val normalized = normalizeValue(k, value)
            ?: return JSONObject().put("ok", false).put("error", "invalid_value")
                .put("message", "值不合法；$k 可用值：${allowedValues(k)}")
        val data = read(ctx)
        val sc = scopeObject(data, scope, owner)
        val old = sc.optJSONObject(k)
        val history = JSONArray()
        old?.optJSONArray("history")?.let { h ->
            val start = (h.length() - 2).coerceAtLeast(0)
            for (i in start until h.length()) history.put(h.get(i))
        }
        if (old != null) {
            history.put(JSONObject().put("value", old.optString("value")).put("at", old.optLong("updated_at")))
        }
        val now = System.currentTimeMillis()
        sc.put(
            k,
            JSONObject().put("value", normalized).put("updated_at", now).put("by", by.take(24))
                .put("history", history),
        )
        write(ctx, data)
        Log.i(TAG, "USER_PREF_SET key=$k scope=$scope value=$normalized")
        return JSONObject().put("ok", true).put("key", k).put("value", normalized).put("scope", scope)
            .put("message", "已保存设置：$k=$normalized")
    }

    /** 撤销：恢复到上一个历史值；没有历史则删除该设置（回到默认）。 */
    fun reset(ctx: Context, key: String, scope: String, owner: String): JSONObject {
        val k = key.trim().lowercase()
        if (!KEYS.containsKey(k)) return JSONObject().put("ok", false).put("error", "unknown_key")
        val data = read(ctx)
        val sc = if (scope == SCOPE_HOUSEHOLD) data.optJSONObject("household") else data.optJSONObject("members")?.optJSONObject(owner)
            ?: return JSONObject().put("ok", false).put("error", "not_set")
        val old = sc.optJSONObject(k) ?: return JSONObject().put("ok", false).put("error", "not_set")
        val h = old.optJSONArray("history")
        if (h != null && h.length() > 0) {
            val prev = h.optJSONObject(h.length() - 1)
            val rest = JSONArray()
            for (i in 0 until h.length() - 1) rest.put(h.get(i))
            sc.put(
                k,
                JSONObject().put("value", prev?.optString("value") ?: "").put("updated_at", System.currentTimeMillis())
                    .put("by", "undo").put("history", rest),
            )
            write(ctx, data)
            return JSONObject().put("ok", true).put("key", k).put("value", prev?.optString("value") ?: "").put("undone", true)
                .put("message", "已撤销，恢复为：${prev?.optString("value") ?: ""}")
        }
        sc.remove(k)
        write(ctx, data)
        return JSONObject().put("ok", true).put("key", k).put("removed", true).put("message", "已撤销，恢复默认设置")
    }

    /** 列出当前成员可见的全部偏好（个人信息 + 家庭共同设置）。 */
    fun list(ctx: Context, owner: String): JSONObject {
        val data = read(ctx)
        val household = data.optJSONObject("household") ?: JSONObject()
        val personal = if (owner.isNotBlank()) data.optJSONObject("members")?.optJSONObject(owner) ?: JSONObject() else JSONObject()
        fun flatten(o: JSONObject): JSONObject {
            val out = JSONObject()
            for (k in o.keys()) {
                val v = o.optJSONObject(k) ?: continue
                out.put(k, v.optString("value"))
            }
            return out
        }
        return JSONObject()
            .put("ok", true)
            .put("personal", flatten(personal))
            .put("household", flatten(household))
    }

    private fun allowedValues(k: String): String = when (k) {
        "answer_length" -> "short|normal|long"
        "humor" -> "low|normal|high"
        "followup_freq" -> "low|normal|high"
        "volume" -> "0.3~1.5"
        "proactive_paused_until" -> "毫秒时间戳 或 ISO 时间"
        "address_name" -> "任意 1~12 字称呼"
        else -> ""
    }

    private fun normalizeValue(k: String, raw: String): String? {
        val v = raw.trim()
        if (v.isEmpty()) return null
        return when (k) {
            "answer_length" -> when (v.lowercase()) {
                "short", "简短", "短", "短一点", "更短" -> "short"
                "normal", "正常", "一般", "默认" -> "normal"
                "long", "详细", "长一点", "展开" -> "long"
                else -> null
            }
            "humor" -> when (v.lowercase()) {
                "low", "少", "低", "严肃", "别开玩笑" -> "low"
                "normal", "正常", "一般" -> "normal"
                "high", "多", "高", "幽默" -> "high"
                else -> null
            }
            "followup_freq" -> when (v.lowercase()) {
                "low", "少", "别追问", "少追问" -> "low"
                "normal", "正常", "一般" -> "normal"
                "high", "多", "多问" -> "high"
                else -> null
            }
            "volume" -> {
                val f = v.toFloatOrNull() ?: return null
                if (f < 0.3f || f > 1.5f) null else "%.2f".format(f)
            }
            "proactive_paused_until" -> {
                val ms = v.toLongOrNull() ?: run {
                    // 支持 "today"（今天结束）或 ISO8601
                    if (v.equals("today", true)) {
                        val c = java.util.Calendar.getInstance()
                        c.set(java.util.Calendar.HOUR_OF_DAY, 23)
                        c.set(java.util.Calendar.MINUTE, 59)
                        c.set(java.util.Calendar.SECOND, 59)
                        c.timeInMillis
                    } else {
                        com.deskpet.eyes.core.assistant.TimeProvider.parseDateTime(v, System.currentTimeMillis())
                    }
                } ?: return null
                ms.toString()
            }
            "address_name" -> if (v.length > 12) v.take(12) else v
            else -> null
        }
    }

    // ---------------- 便捷读取 ----------------

    fun currentOwner(): String = try {
        MemoryScopeContext.owner
    } catch (_: Exception) {
        ""
    }

    fun addressName(ctx: Context, owner: String = currentOwner()): String =
        if (owner.isBlank()) "" else stringValue(ctx, "address_name", SCOPE_PERSONAL, owner, "")

    fun answerLength(ctx: Context, owner: String = currentOwner()): String =
        if (owner.isBlank()) "normal" else stringValue(ctx, "answer_length", SCOPE_PERSONAL, owner, "normal")

    fun humor(ctx: Context, owner: String = currentOwner()): String =
        if (owner.isBlank()) "normal" else stringValue(ctx, "humor", SCOPE_PERSONAL, owner, "normal")

    fun followupFreq(ctx: Context, owner: String = currentOwner()): String =
        if (owner.isBlank()) "normal" else stringValue(ctx, "followup_freq", SCOPE_PERSONAL, owner, "normal")

    /** 家庭音量系数（0.3~1.5），默认 1.0。 */
    fun volume(ctx: Context): Float =
        stringValue(ctx, "volume", SCOPE_HOUSEHOLD, "", "1.0").toFloatOrNull()?.coerceIn(0.3f, 1.5f) ?: 1f

    /** 用户通过自然语言要求“今天别主动打扰我”的截止时间（毫秒），0 表示未设置。 */
    fun proactivePausedUntil(ctx: Context): Long =
        longValue(ctx, "proactive_paused_until", SCOPE_HOUSEHOLD, "", 0L)

    fun isProactivePaused(ctx: Context, now: Long = System.currentTimeMillis()): Boolean {
        val until = proactivePausedUntil(ctx)
        return until > now
    }

    /** 供 PersonaEngine 追加到人格提示词后的偏好约束（个人化）。 */
    fun promptSuffix(ctx: Context, owner: String = currentOwner()): String {
        if (owner.isBlank()) return ""
        val sb = StringBuilder()
        val addr = addressName(ctx, owner)
        if (addr.isNotBlank()) sb.append("称呼用户为「$addr」。")
        when (answerLength(ctx, owner)) {
            "short" -> sb.append("回答尽量一句话，别啰嗦。")
            "long" -> sb.append("可以稍微多说两句、讲清楚。")
        }
        when (humor(ctx, owner)) {
            "low" -> sb.append("少开玩笑。")
            "high" -> sb.append("可以适当幽默一点。")
        }
        when (followupFreq(ctx, owner)) {
            "low" -> sb.append("少反问少追问。")
            "high" -> sb.append("可以自然地多关心一句。")
        }
        return if (sb.isEmpty()) "" else "\n【用户明确设置的习惯】$sb"
    }
}
