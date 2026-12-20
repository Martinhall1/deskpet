package com.deskpet.eyes

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import com.deskpet.eyes.voice.DEFAULT_MODEL
import com.deskpet.eyes.voice.DEFAULT_SYSTEM_PROMPT
import com.deskpet.eyes.voice.DEFAULT_VOICE
import com.deskpet.eyes.voice.SecureStore
import com.deskpet.eyes.voice.VoiceSettings
import com.deskpet.eyes.voice.VoiceStore

/**
 * 隐藏设置页：眼睛界面左下角长按进入。
 * API Key 用 Android Keystore 加密后存本地，不回显明文，也不写日志。
 */
class SettingsActivity : Activity() {

    private lateinit var store: VoiceStore
    private lateinit var keyField: EditText
    private lateinit var modelField: EditText
    private lateinit var workspaceField: EditText
    private lateinit var voiceField: EditText
    private lateinit var promptField: EditText
    private lateinit var idleField: EditText
    private lateinit var followUpField: EditText
    private lateinit var thresholdField: EditText
    private lateinit var scoreField: EditText
    private lateinit var regionSpinner: Spinner
    private lateinit var audioProfileSpinner: Spinner
    private lateinit var halfDuplexCheck: CheckBox
    private lateinit var debugCheck: CheckBox
    private lateinit var wakeCheck: CheckBox
    private lateinit var desktopCheck: CheckBox
    private lateinit var desktopVadField: EditText
    private lateinit var privacyCheck: CheckBox
    private lateinit var memoryCheck: CheckBox
    private lateinit var cameraCheck: CheckBox
    private lateinit var toolsCheck: CheckBox

    private val bg = Color.parseColor("#0B0F14")
    private val fg = Color.parseColor("#DDF1F6")
    private val accent = Color.parseColor("#63D3E8")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = VoiceStore(this)
        val s = store.load()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
            setBackgroundColor(bg)
        }
        root.addView(title("小七 · 语音设置"))
        root.addView(hint("API Key 只加密保存在本机，不会上传到任何服务器。"))

        keyField = field("API Key（留空表示不修改已保存的 Key）", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        if (s.apiKey.isNotBlank()) keyField.hint = "已保存 ${mask(s.apiKey)}，留空不修改"
        root.addView(keyField)

        modelField = field("模型名称", s.model, InputType.TYPE_CLASS_TEXT)
        root.addView(modelField)

        root.addView(hint("服务地域"))
        regionSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item, listOf("华北2（北京）", "新加坡"))
            setSelection(if (s.region == "singapore") 1 else 0)
        }
        root.addView(regionSpinner)

        root.addView(hint("音频实验配置（baseline 为已验证稳定配置；切换后重新开始会话生效）"))
        audioProfileSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item,
                com.deskpet.eyes.voice.AudioProfile.entries.map { "${it.label} · ${it.id}" },
            )
            val idx = com.deskpet.eyes.voice.AudioProfile.entries.indexOfFirst { it.id == s.audioProfile }
            setSelection(if (idx >= 0) idx else 0)
        }
        root.addView(audioProfileSpinner)

        workspaceField = field("业务空间 ID（新模型必填，如 ws-xxxx；留空走通用域名）", s.workspaceId, InputType.TYPE_CLASS_TEXT)
        root.addView(workspaceField)

        voiceField = field("音色（如 Tina / Cherry / Serena）", s.voice, InputType.TYPE_CLASS_TEXT)
        root.addView(voiceField)

        idleField = field("无交互自动断开秒数", s.idleTimeoutSec.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(idleField)

        followUpField = field("回答结束后连续交流窗口秒数（期间无需重新唤醒）", s.followUpSec.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(followUpField)

        root.addView(hint("P4.0 桌面模式：不用唤醒词、不用点击，直接说话就开始聊（本地轻量 VAD，待机音频不上传、不产生费用；开启后本地唤醒词暂停）"))
        desktopCheck = CheckBox(this).apply {
            text = "无唤醒词模式（DESKTOP：开口即对话，安静后自动恢复监听）"
            isChecked = s.desktopMode
            setTextColor(fg)
        }
        root.addView(desktopCheck)

        desktopVadField = field(
            "开口检测门限（0.02~0.6，默认 0.10；越小越灵敏、越大越抗噪）",
            s.desktopVadThreshold.toString(),
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL,
        )
        root.addView(desktopVadField)

        root.addView(hint("本地离线语音唤醒（sherpa-onnx，完全本地推理，待机不连云端）"))
        wakeCheck = CheckBox(this).apply {
            text = "开启离线语音唤醒（「小七小七」/「你好小七」）"
            isChecked = s.wakeEnabled
            setTextColor(fg)
        }
        root.addView(wakeCheck)

        privacyCheck = CheckBox(this).apply {
            text = "隐私模式：完全关闭麦克风（唤醒与语音聊天都不可用）"
            isChecked = s.privacyMode
            setTextColor(fg)
        }
        root.addView(privacyCheck)

        thresholdField = field("唤醒阈值（0.05~0.95，越低越灵敏；默认 0.25）", s.wakeThreshold.toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        root.addView(thresholdField)

        scoreField = field("唤醒关键词得分（0.5~5，默认 1.5）", s.wakeScore.toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        root.addView(scoreField)

        memoryCheck = CheckBox(this).apply {
            text = "允许提取与使用长期记忆（仅本地规则，不发送给额外模型）"
            isChecked = s.memoryEnabled
            setTextColor(fg)
        }
        root.addView(memoryCheck)

        cameraCheck = CheckBox(this).apply {
            text = "开启摄像头环境感知（仅本地人脸检测/眼神跟随，不保存、不上传画面）"
            isChecked = s.cameraEnabled
            setTextColor(fg)
        }
        root.addView(cameraCheck)

        toolsCheck = CheckBox(this).apply {
            text = "允许云端模型自主选择表情/动作（Function Calling，仅 set_emotion/play_action，会略增首包延迟）"
            isChecked = s.toolsEnabled
            setTextColor(fg)
        }
        root.addView(toolsCheck)

        halfDuplexCheck = CheckBox(this).apply {
            text = "半双工后备（机器人说话时暂停上传麦克风，可彻底避免自问自答，但无法打断）"
            isChecked = s.halfDuplex
            setTextColor(fg)
        }
        root.addView(halfDuplexCheck)

        debugCheck = CheckBox(this).apply {
            text = "音频调试日志（logcat 输出事件与音频统计）"
            isChecked = s.audioDebug
            setTextColor(fg)
        }
        root.addView(debugCheck)

        root.addView(hint("系统提示词"))
        promptField = field("系统提示词", s.systemPrompt, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        promptField.minLines = 6
        promptField.gravity = Gravity.TOP
        root.addView(promptField)

        root.addView(button("保存") { save() })
        root.addView(button("恢复默认提示词") { promptField.setText(DEFAULT_SYSTEM_PROMPT) })
        root.addView(button("清除已保存的 API Key") {
            SecureStore.clear(this)
            Toast.makeText(this, "已清除本机 API Key", Toast.LENGTH_SHORT).show()
            keyField.hint = "API Key"
        })
        root.addView(button("播放测试音") { playTestTone() })
        root.addView(button("使用统计") {
            startActivity(android.content.Intent(this, UsageActivity::class.java))
        })
        root.addView(button("记忆与历史管理（聊天/画像/长期记忆/导出）") {
            startActivity(android.content.Intent(this, MemoryActivity::class.java))
        })
        root.addView(button("开启全新对话（不再注入旧对话记录）") {
            com.deskpet.eyes.core.conversation.ConversationManager(this).newConversation()
            Toast.makeText(this, "已开启全新对话", Toast.LENGTH_SHORT).show()
        })
        root.addView(button("关闭") { finish() })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
    }

    /** 本地 600Hz 测试音：用来判断「听不到声音」到底是播放通路还是云端问题。 */
    private fun playTestTone() {
        val ok = com.deskpet.eyes.voice.TonePlayer.play()
        Toast.makeText(
            this,
            if (ok) "听到「嘀」说明播放正常；听不到请调大媒体音量" else "测试音播放失败",
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun save() {
        val current = store.load()
        val newKey = keyField.text.toString().trim()
        val settings = VoiceSettings(
            apiKey = if (newKey.isBlank()) current.apiKey else newKey,
            model = modelField.text.toString().ifBlank { DEFAULT_MODEL },
            region = if (regionSpinner.selectedItemPosition == 1) "singapore" else "beijing",
            workspaceId = workspaceField.text.toString().trim(),
            voice = voiceField.text.toString().ifBlank { DEFAULT_VOICE },
            systemPrompt = promptField.text.toString().ifBlank { DEFAULT_SYSTEM_PROMPT },
            idleTimeoutSec = idleField.text.toString().toIntOrNull() ?: 60,
            halfDuplex = halfDuplexCheck.isChecked,
            audioDebug = debugCheck.isChecked,
            followUpSec = followUpField.text.toString().toIntOrNull() ?: 30,
            wakeEnabled = wakeCheck.isChecked,
            privacyMode = privacyCheck.isChecked,
            wakeThreshold = thresholdField.text.toString().toFloatOrNull() ?: 0.25f,
            wakeScore = scoreField.text.toString().toFloatOrNull() ?: 1.5f,
            memoryEnabled = memoryCheck.isChecked,
            reconnectMax = current.reconnectMax,
            audioProfile = com.deskpet.eyes.voice.AudioProfile.entries.getOrNull(audioProfileSpinner.selectedItemPosition)?.id ?: "baseline",
            summaryEnabled = current.summaryEnabled,
            cameraEnabled = cameraCheck.isChecked,
            powerEnabled = current.powerEnabled,
            drowsySec = current.drowsySec,
            sleepSec = current.sleepSec,
            thermalLimitC = current.thermalLimitC,
            nearEnter = current.nearEnter,
            nearExit = current.nearExit,
            nearConfirmFrames = current.nearConfirmFrames,
            toolsEnabled = toolsCheck.isChecked,
            desktopMode = desktopCheck.isChecked,
            desktopVadThreshold = desktopVadField.text.toString().toFloatOrNull() ?: 0.10f,
            desktopPrerollMs = current.desktopPrerollMs,
        )
        store.save(settings)
        com.deskpet.eyes.EngineHolder.voice?.onSettingsChanged()
        com.deskpet.eyes.core.memory.MemoryManager(this).setMemoryAllowed(settings.memoryEnabled)
        if (settings.cameraEnabled && checkSelfPermission(android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.CAMERA), 2002)
        }
        val msg = if (settings.apiKey.isBlank()) "已保存（还没填 API Key）" else "已保存"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(accent)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
        setPadding(0, 0, 0, dp(10))
    }

    private fun hint(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(Color.parseColor("#7E96A0"))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setPadding(0, dp(12), 0, dp(4))
    }

    private fun field(hintText: String, value: String, inputType: Int) = EditText(this).apply {
        hint = hintText
        setText(value)
        this.inputType = inputType
        setTextColor(fg)
        setHintTextColor(Color.parseColor("#5B7280"))
        setBackgroundColor(Color.parseColor("#141C23"))
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setTextColor(fg)
        setBackgroundColor(Color.parseColor("#1B262F"))
        setOnClickListener { onClick() }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(10)
        layoutParams = lp
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun mask(key: String): String =
        if (key.length <= 8) "***" else key.take(4) + "***" + key.takeLast(4)
}
