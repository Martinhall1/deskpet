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

            // Phase 3 架构自检：迁移 / Repository / 墓碑 / 事件去重 / 同步契约
            cmd == "selftest" -> com.deskpet.eyes.core.CoreBootstrap.selfTest(context)

            cmd == "events" -> """{"ok":true,"events":${com.deskpet.eyes.core.event.EventBus.recentJson(20)}}"""

            cmd == "device" -> {
                val info = com.deskpet.eyes.core.device.DeviceIdentity.ensureRegistered(context)
                """{"ok":true,"device":{"id":"${info.id}","role":"${info.role.wire}","name":${org.json.JSONObject.quote(info.name)},"capabilities":${info.capabilitiesJson}}}"""
            }

            cmd == "conv new" -> {
                val c = com.deskpet.eyes.core.conversation.ConversationManager(context).newConversation()
                """{"ok":true,"conversation":"${c.id}"}"""
            }

            cmd == "conv" -> {
                val cm = com.deskpet.eyes.core.conversation.ConversationManager(context)
                """{"ok":true,"current":"${cm.currentId()}","count":${cm.listRecent(50).size}}"""
            }

            // ---- Phase 3 记忆 / 画像 / 导出调试入口 ----
            cmd.startsWith("mem ") || cmd == "mem" -> memoryResult(context, cmd)

            cmd.startsWith("wake ") -> wakeResult(context, cmd, voice)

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
            cmd == "voice wake mock" -> """{"ok":${voice.debugWakeMock()},"session":${voice.stateJson()}}"""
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

    private fun memoryResult(context: Context, cmd: String): String {
        val mm = com.deskpet.eyes.core.memory.MemoryManager(context)
        val repos = com.deskpet.eyes.core.data.SqliteRepositories.get(context)
        return when {
            cmd == "mem" || cmd == "mem list" -> {
                val arr = org.json.JSONArray()
                for (m in repos.memories.listActive(limit = 50)) {
                    arr.put(org.json.JSONObject().put("id", m.id).put("type", m.type.name).put("content", m.content).put("importance", m.importance))
                }
                """{"ok":true,"memories":$arr}"""
            }

            cmd == "mem profile" -> {
                val arr = org.json.JSONArray()
                for (f in repos.profiles.all()) arr.put(org.json.JSONObject().put("key", f.key).put("value", f.value))
                """{"ok":true,"profile":$arr}"""
            }

            cmd.startsWith("mem search ") -> {
                val q = cmd.removePrefix("mem search ").trim()
                val arr = org.json.JSONArray()
                for (m in repos.memories.search(q, limit = 10)) {
                    arr.put(org.json.JSONObject().put("id", m.id).put("content", m.content).put("importance", m.importance))
                }
                """{"ok":true,"query":${org.json.JSONObject.quote(q)},"hits":$arr}"""
            }

            cmd.startsWith("mem delete ") -> {
                val id = cmd.removePrefix("mem delete ").trim()
                """{"ok":${repos.memories.softDelete(id)},"id":"$id"}"""
            }

            cmd.startsWith("mem forget ") -> {
                val q = cmd.removePrefix("mem forget ").trim()
                val n = mm.forget(q)
                """{"ok":true,"forgotten":$n}"""
            }

            cmd.startsWith("mem extract ") -> {
                val text = cmd.removePrefix("mem extract ").trim()
                """{"ok":true,"result":${mm.processUserMessage(text)}}"""
            }

            cmd == "mem export" -> {
                val json = mm.exportJson()
                val dir = java.io.File(context.getExternalFilesDir(null) ?: context.filesDir, "export").apply { mkdirs() }
                val file = java.io.File(dir, "xiaoqi_export_${System.currentTimeMillis()}.json")
                file.writeText(json.toString())
                """{"ok":true,"path":"${file.absolutePath}","memories":${json.getJSONArray("memories").length()},"conversations":${json.getJSONArray("conversations").length()},"has_key":${json.toString().contains("sk-", true)}}"""
            }

            cmd == "mem summary" -> {
                val conv = com.deskpet.eyes.core.conversation.ConversationManager(context).currentId()
                val s = mm.generateSummary(conv)
                """{"ok":true,"summary":${org.json.JSONObject.quote(s)}}"""
            }

            cmd.startsWith("mem mode ") -> {
                val on = cmd.removePrefix("mem mode ").trim() != "off"
                mm.setMemoryAllowed(on)
                """{"ok":true,"memory_enabled":${mm.isMemoryAllowed()}}"""
            }

            cmd.startsWith("mem retention ") -> {
                val days = cmd.removePrefix("mem retention ").trim().toIntOrNull() ?: 0
                mm.setRetentionDays(days)
                """{"ok":true,"retention_days":${mm.retentionDays()}}"""
            }

            else -> """{"ok":false,"error":"unknown_mem_cmd"}"""
        }
    }

    private fun wakeResult(
        context: Context,
        cmd: String,
        voice: com.deskpet.eyes.voice.VoiceSession?,
    ): String {
        return when {
            cmd == "wake state" -> """{"ok":true,"session":${voice?.stateJson() ?: "null"}}"""
            cmd == "wake on" || cmd == "wake off" || cmd == "wake privacy on" || cmd == "wake privacy off" -> {
                val store = com.deskpet.eyes.voice.VoiceStore(context)
                val s = store.load()
                when (cmd) {
                    "wake on" -> { s.wakeEnabled = true; s.privacyMode = false }
                    "wake off" -> s.wakeEnabled = false
                    "wake privacy on" -> s.privacyMode = true
                    "wake privacy off" -> s.privacyMode = false
                }
                store.save(s)
                voice?.onSettingsChanged()
                """{"ok":true,"wake_enabled":${s.wakeEnabled},"privacy":${s.privacyMode},"session":${voice?.stateJson() ?: "null"}}"""
            }

            cmd.startsWith("wake kws ") -> {
                val parts = cmd.removePrefix("wake kws ").trim().split(Regex("\\s+"))
                val path = parts.getOrNull(0) ?: ""
                val testWords = parts.getOrNull(1) == "test"
                val keywords = if (testWords) com.deskpet.eyes.platform.wakeword.WakeWordEngine.TEST_KEYWORDS_PINYIN
                else com.deskpet.eyes.platform.wakeword.WakeWordEngine.DEFAULT_KEYWORDS_PINYIN
                val kw = voice?.kwsDetectFile(path, keywords) ?: ""
                """{"ok":true,"keyword":${org.json.JSONObject.quote(kw)},"path":${org.json.JSONObject.quote(path)},"test_words":$testWords}"""
            }

            else -> """{"ok":false,"error":"unknown_wake_cmd"}"""
        }
    }

    companion object {
        const val TAG = "DeskPetDebug"
    }
}
