package com.deskpet.eyes.core.chat

import android.content.Context
import com.deskpet.eyes.core.metrics.RuntimeStats
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/** 通过 Bearer Token 识别的终端配置（小爱音箱 / 局域网文本终端）。 */
data class TerminalConfig(
    val id: String,
    val type: String,
    val name: String,
    val token: String,
    val shared: Boolean = true,
    val defaultIdentity: String = "",
    val createdAt: Long = 0L,
)

/**
 * 小爱接入：局域网文本终端注册表 + 服务配置 + 最近连接记录。
 *
 * 持久化在应用私有 SharedPreferences（deskpet_lan）。Token 只在设置页展示与鉴权比较时使用，
 * 不写日志、不进 git、不出现在 /health 返回值中。
 */
class TerminalRegistry private constructor(ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val recent = ConcurrentHashMap<String, JSONObject>()

    init {
        loadRecent()
    }

    // ---------------- 服务配置 ----------------

    fun enabled(): Boolean = prefs.getBoolean("enabled", true)

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean("enabled", on).apply()
    }

    fun port(): Int = prefs.getInt("port", DEFAULT_PORT).let {
        if (it in 1024..65535) it else DEFAULT_PORT
    }

    fun setPort(p: Int): Boolean {
        if (p !in 1024..65535) return false
        prefs.edit().putInt("port", p).apply()
        return true
    }

    /** 统一文本对话使用的模型（DashScope 模型 ID）。 */
    fun model(): String = (prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL).trim().ifBlank { DEFAULT_MODEL }

    fun setModel(m: String) {
        prefs.edit().putString("model", m.trim().ifBlank { DEFAULT_MODEL }).apply()
    }

    /** 小爱主动播报适配器地址（可选，独立于朵朵核心业务）。 */
    fun ttsBridgeUrl(): String = prefs.getString("tts_bridge_url", "")?.trim() ?: ""

    fun setTtsBridgeUrl(url: String) {
        prefs.edit().putString("tts_bridge_url", url.trim()).apply()
    }

    fun ttsBridgeToken(): String = prefs.getString("tts_bridge_token", "")?.trim() ?: ""

    fun setTtsBridgeToken(t: String) {
        prefs.edit().putString("tts_bridge_token", t.trim()).apply()
    }

    // ---------------- 终端与 Token ----------------

    fun terminals(): List<TerminalConfig> {
        ensureDefault()
        val out = ArrayList<TerminalConfig>()
        try {
            val arr = JSONArray(prefs.getString("terminals", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val token = o.optString("token")
                if (token.isBlank()) continue
                out.add(
                    TerminalConfig(
                        id = o.optString("id"),
                        type = o.optString("type", "text"),
                        name = o.optString("name", o.optString("id")),
                        token = token,
                        shared = o.optBoolean("shared", true),
                        defaultIdentity = o.optString("default_identity", ""),
                        createdAt = o.optLong("created_at", 0L),
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun saveTerminals(list: List<TerminalConfig>) {
        val arr = JSONArray()
        for (t in list) {
            arr.put(
                JSONObject()
                    .put("id", t.id).put("type", t.type).put("name", t.name)
                    .put("token", t.token).put("shared", t.shared)
                    .put("default_identity", t.defaultIdentity)
                    .put("created_at", if (t.createdAt > 0) t.createdAt else System.currentTimeMillis())
            )
        }
        prefs.edit().putString("terminals", arr.toString()).apply()
    }

    /** 首次启动生成默认小爱终端 Token（不打印）。 */
    fun ensureDefault(): TerminalConfig {
        val cur = terminalsRaw()
        cur.firstOrNull { it.id == DEFAULT_TERMINAL_ID }?.let { return it }
        val created = TerminalConfig(
            id = DEFAULT_TERMINAL_ID,
            type = "xiaomi",
            name = "小爱音箱 LX06",
            token = newToken(),
            shared = true,
            defaultIdentity = "",
            createdAt = System.currentTimeMillis(),
        )
        saveTerminals(cur + created)
        return created
    }

    private fun terminalsRaw(): List<TerminalConfig> {
        val out = ArrayList<TerminalConfig>()
        try {
            val arr = JSONArray(prefs.getString("terminals", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val token = o.optString("token")
                if (token.isBlank()) continue
                out.add(
                    TerminalConfig(
                        id = o.optString("id"), type = o.optString("type", "text"),
                        name = o.optString("name", o.optString("id")), token = token,
                        shared = o.optBoolean("shared", true),
                        defaultIdentity = o.optString("default_identity", ""),
                        createdAt = o.optLong("created_at", 0L),
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun findByToken(token: String): TerminalConfig? {
        val raw = token.trim()
        if (raw.isEmpty()) return null
        return terminals().firstOrNull { constantTimeEquals(it.token, raw) }
    }

    fun findById(id: String): TerminalConfig? = terminals().firstOrNull { it.id == id.trim() }

    fun upsert(id: String, type: String, name: String, shared: Boolean = true, identity: String = "", resetToken: Boolean = false): TerminalConfig {
        val cleanId = id.trim().lowercase().replace(Regex("[^a-z0-9_.-]"), "_").ifBlank { "terminal" }
        val cur = terminalsRaw().toMutableList()
        val idx = cur.indexOfFirst { it.id == cleanId }
        val existing = if (idx >= 0) cur[idx] else null
        val t = TerminalConfig(
            id = cleanId,
            type = type.trim().ifBlank { "text" },
            name = name.trim().ifBlank { cleanId },
            token = if (existing != null && !resetToken) existing.token else newToken(),
            shared = shared,
            defaultIdentity = identity.trim(),
            createdAt = existing?.createdAt ?: System.currentTimeMillis(),
        )
        if (idx >= 0) cur[idx] = t else cur.add(t)
        saveTerminals(cur)
        return t
    }

    fun resetToken(id: String): TerminalConfig? {
        val cur = terminalsRaw().toMutableList()
        val idx = cur.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val t = cur[idx].copy(token = newToken())
        cur[idx] = t
        saveTerminals(cur)
        return t
    }

    fun remove(id: String): Boolean {
        val cur = terminalsRaw()
        val next = cur.filter { it.id != id }
        if (next.size == cur.size) return false
        saveTerminals(next)
        return true
    }

    private fun newToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return "dp_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    // ---------------- 最近连接终端 ----------------

    fun updateRecent(terminal: TerminalConfig, remote: String, latencyMs: Long) {
        val now = System.currentTimeMillis()
        val o = recent[terminal.id] ?: JSONObject()
        val next = JSONObject()
            .put("id", terminal.id)
            .put("name", terminal.name)
            .put("type", terminal.type)
            .put("remote", remote)
            .put("last_seen_at", now)
            .put("requests", o.optInt("requests", 0) + 1)
            .put("last_latency_ms", latencyMs)
        recent[terminal.id] = next
        persistRecent()
    }

    fun recentTerminals(): List<JSONObject> =
        recent.values.sortedByDescending { it.optLong("last_seen_at", 0L) }

    private fun loadRecent() {
        try {
            val arr = JSONArray(prefs.getString("recent", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isNotBlank()) recent[id] = o
            }
        } catch (_: Exception) {
        }
    }

    private fun persistRecent() {
        try {
            val arr = JSONArray()
            for (o in recentTerminals().take(10)) arr.put(o)
            prefs.edit().putString("recent", arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    // ---------------- 网络信息 / 状态 ----------------

    fun currentIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return ""
            var fallback = ""
            for (ni in java.util.Collections.list(ifaces)) {
                if (!ni.isUp || ni.isLoopback) continue
                for (addr in java.util.Collections.list(ni.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ni.name.startsWith("wlan")) return ip
                        if (fallback.isEmpty()) fallback = ip
                    }
                }
            }
            return fallback
        } catch (_: Exception) {
            return ""
        }
    }

    /** 状态 JSON（Token 一律脱敏，只保留尾部 4 位用于辨识）。 */
    fun stateJson(): JSONObject {
        val ts = terminals()
        val arr = JSONArray()
        for (t in ts) {
            arr.put(
                JSONObject().put("id", t.id).put("type", t.type).put("name", t.name)
                    .put("shared", t.shared).put("default_identity", t.defaultIdentity)
                    .put("token_tail", t.token.takeLast(4))
            )
        }
        val rec = JSONArray()
        for (r in recentTerminals()) rec.put(r)
        return JSONObject()
            .put("enabled", enabled())
            .put("port", port())
            .put("ip", currentIp())
            .put("model", model())
            .put("terminals", arr)
            .put("recent", rec)
            .put("tts_bridge_configured", ttsBridgeUrl().isNotBlank())
    }

    companion object {
        private const val PREFS = "deskpet_lan"
        const val DEFAULT_PORT = 18790
        const val DEFAULT_MODEL = "qwen-plus"
        const val DEFAULT_TERMINAL_ID = "xiaomi-lx06"

        @Volatile private var instance: TerminalRegistry? = null

        fun get(ctx: Context): TerminalRegistry =
            instance ?: synchronized(this) {
                instance ?: TerminalRegistry(ctx).also { instance = it }
            }

        /** 请求体摘要（用于识别客户端重试造成的重复请求，不含原文）。 */
        fun sha1Hex(text: String): String {
            return try {
                val d = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
                d.joinToString("") { "%02x".format(it) }
            } catch (_: Exception) {
                text.hashCode().toString()
            }
        }
    }
}
