package com.deskpet.eyes.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.SettingsActivity
import com.deskpet.eyes.UsageActivity
import com.deskpet.eyes.voice.ChatStore

/**
 * Debug 专用控制入口：adb 广播一条命令，实时改变眼睛形态 / 表情 / 行为 / 语音会话，
 * 无需重新编译安装。
 *
 * 用法（电脑端由 tools/eyes.py 封装）：
 *   adb shell am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd "emotion happy 0.8 3000"
 *   adb shell am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd "voice mock"
 * 结果写入 logcat（tag: DeskPetDebug，前缀 DBG）。
 */
class DebugReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")?.trim()
        if (cmd.isNullOrBlank()) return
        val engine = EngineHolder.engine
        val voice = EngineHolder.voice
        val result = when {
            cmd == "settings" -> {
                context.startActivity(
                    Intent(context, SettingsActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                """{"ok":true,"opened":"settings"}"""
            }

            cmd == "db" -> """{"ok":true,"last":${ChatStore(context).lastSessionJson()}}"""

            // 本地测试音：声学回环自测拾音电平时用（放一声，看 MIC_PEAK 是否跳动）
            cmd == "tone" -> """{"ok":${com.deskpet.eyes.voice.TonePlayer.play()}}"""

            cmd == "usage" -> {
                context.startActivity(
                    Intent(context, UsageActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                """{"ok":true,"opened":"usage"}"""
            }

            cmd.startsWith("voice ") || cmd == "voice" -> voiceResult(context, cmd, voice)

            engine == null -> """{"ok":false,"error":"engine_not_ready"}"""

            else -> DebugCommands.handle(engine, cmd)
        }
        // 命令可能把动画从停帧状态唤醒
        EngineHolder.view?.ensureRunning()
        Log.i(TAG, "DBG $result")
    }

    private fun voiceResult(
        context: Context,
        cmd: String,
        voice: com.deskpet.eyes.voice.VoiceSession?,
    ): String {
        if (voice == null) return """{"ok":false,"error":"voice_not_ready"}"""
        return when {
            cmd == "voice" || cmd == "voice state" -> """{"ok":true,"session":${voice.stateJson()}}"""
            cmd == "voice start" -> """{"ok":true,"started":${voice.start()},"session":${voice.stateJson()}}"""
            cmd == "voice stats" -> """{"ok":true,"stats":${voice.statsJson()}}"""
            cmd == "voice chat" -> """{"ok":true,"messages":${ChatStore(context).recentMessagesJson(6)}}"""
            cmd == "voice mock" -> """{"ok":true,"started":${voice.startMock()},"session":${voice.stateJson()}}"""
            cmd == "voice stop" -> {
                voice.stop("debug")
                """{"ok":true,"session":${voice.stateJson()}}"""
            }

            cmd == "voice toggle" -> """{"ok":true,"started":${voice.toggle()},"session":${voice.stateJson()}}"""
            cmd.startsWith("voice inject ") -> {
                val path = cmd.removePrefix("voice inject ").trim()
                """{"ok":${voice.injectAudioFile(path)},"injected":"$path","session":${voice.stateJson()}}"""
            }

            // 从设备文件读取 API Key 并加密保存（避免在命令行/日志里出现 Key）
            cmd.startsWith("voice keyfile ") -> {
                val path = cmd.removePrefix("voice keyfile ").trim()
                val file = java.io.File(path).let {
                    if (it.isAbsolute) it else java.io.File(context.filesDir, it.path)
                }
                val text = try {
                    file.readText().trim()
                } catch (e: Exception) {
                    ""
                }
                if (text.isBlank()) """{"ok":false,"error":"empty_or_unreadable"}"""
                else {
                    com.deskpet.eyes.voice.SecureStore.put(context, text)
                    """{"ok":true,"saved":true,"len":${text.length}}"""
                }
            }

            cmd == "voice clearkey" -> {
                com.deskpet.eyes.voice.SecureStore.clear(context)
                """{"ok":true,"cleared":true}"""
            }

            else -> """{"ok":false,"error":"unknown_voice_cmd"}"""
        }
    }

    companion object {
        const val TAG = "DeskPetDebug"
    }
}
