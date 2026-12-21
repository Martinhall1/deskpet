package com.deskpet.eyes.server

import android.content.Context
import com.deskpet.eyes.voice.SecureStore

/** 家庭助手服务器（xiaoqi-core）连接与提醒配置。设备令牌单独由 SecureStore 加密保存。 */
data class ServerSettings(
    var serverUrl: String = "",
    var deviceToken: String = "",
    var deviceId: String = "",
    var deviceName: String = "桌宠小七",
    var room: String = "书房",
    var defaultCity: String = "",
    /** current | all | primary */
    var defaultReminderDevice: String = "current",
    var reminderVolume: Int = 70,
    var webSearchEnabled: Boolean = true,
    var serverToolsEnabled: Boolean = true,
) {
    fun isPaired(): Boolean = serverUrl.isNotBlank() && deviceToken.isNotBlank() && deviceId.isNotBlank()
}

class ServerStore(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("deskpet_server", Context.MODE_PRIVATE)

    fun load(): ServerSettings = ServerSettings(
        serverUrl = prefs.getString("server_url", "") ?: "",
        deviceToken = SecureStore.get(ctx, TOKEN_ALIAS),
        deviceId = prefs.getString("device_id", "") ?: "",
        deviceName = prefs.getString("device_name", "桌宠小七") ?: "桌宠小七",
        room = prefs.getString("room", "书房") ?: "书房",
        defaultCity = prefs.getString("default_city", "") ?: "",
        defaultReminderDevice = prefs.getString("default_reminder_device", "current") ?: "current",
        reminderVolume = prefs.getInt("reminder_volume", 70),
        webSearchEnabled = prefs.getBoolean("web_search_enabled", true),
        serverToolsEnabled = prefs.getBoolean("server_tools_enabled", true),
    )

    fun save(s: ServerSettings) {
        prefs.edit()
            .putString("server_url", normalizeBaseUrl(s.serverUrl))
            .putString("device_id", s.deviceId.trim())
            .putString("device_name", s.deviceName.trim().ifBlank { "桌宠小七" })
            .putString("room", s.room.trim())
            .putString("default_city", s.defaultCity.trim())
            .putString("default_reminder_device", s.defaultReminderDevice)
            .putInt("reminder_volume", s.reminderVolume.coerceIn(0, 100))
            .putBoolean("web_search_enabled", s.webSearchEnabled)
            .putBoolean("server_tools_enabled", s.serverToolsEnabled)
            .apply()
        SecureStore.put(ctx, s.deviceToken.trim(), TOKEN_ALIAS)
    }

    fun clearPairing() {
        prefs.edit().remove("device_id").apply()
        SecureStore.clear(ctx, TOKEN_ALIAS)
    }

    companion object {
        const val TOKEN_ALIAS = "server_device_token"

        fun normalizeBaseUrl(input: String): String {
            val raw = input.trim().trimEnd('/')
            if (raw.isEmpty()) return ""
            return when {
                raw.startsWith("http://") || raw.startsWith("https://") || raw.startsWith("ws://") || raw.startsWith("wss://") -> raw
                else -> "http://$raw"
            }
        }
    }
}
