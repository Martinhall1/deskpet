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
    private lateinit var modelSpinner: Spinner
    private lateinit var modelCustomField: EditText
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
    private lateinit var desktopNameCheck: CheckBox
    private lateinit var desktopVadField: EditText
    private lateinit var desktopConfirmField: EditText
    private lateinit var maxTurnsField: EditText
    private lateinit var maxSessionField: EditText
    private lateinit var privacyCheck: CheckBox
    private lateinit var memoryCheck: CheckBox
    private lateinit var cameraCheck: CheckBox
    private lateinit var toolsCheck: CheckBox
    private lateinit var serverUrlField: EditText
    private lateinit var deviceNameField: EditText
    private lateinit var roomField: EditText
    private lateinit var defaultCityField: EditText
    private lateinit var reminderDeviceSpinner: Spinner
    private lateinit var reminderVolumeField: EditText
    private lateinit var webSearchCheck: CheckBox
    private lateinit var serverToolsCheck: CheckBox
    private lateinit var pairingCodeField: EditText
    private lateinit var serverStatusText: TextView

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
        root.addView(title("朵朵 · 语音设置"))
        root.addView(hint("API Key 只加密保存在本机，不会上传到任何服务器。"))

        keyField = field("API Key（留空表示不修改已保存的 Key）", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        if (s.apiKey.isNotBlank()) keyField.hint = "已保存 ${mask(s.apiKey)}，留空不修改"
        root.addView(keyField)

        root.addView(hint("模型：自动轮换会在两个有 100 万免费 Token 的 Flash 模型间每次会话轮换；也可固定某个模型（协议/音色自动适配）"))
        val modelOptions = ArrayList<String>().apply {
            add("自动轮换（qwen-audio-3.1-realtime-flash / qwen3.8-omni-flash-realtime）")
            com.deskpet.eyes.voice.VoiceModels.PRESETS.forEach { add(it.label) }
            add("自定义模型 ID")
        }
        val presetIdx = com.deskpet.eyes.voice.VoiceModels.PRESETS.indexOfFirst { it.id == s.model }
        modelSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item, modelOptions)
            setSelection(
                when {
                    s.model.isBlank() || s.model == com.deskpet.eyes.voice.VoiceModels.AUTO -> 0
                    presetIdx >= 0 -> 1 + presetIdx
                    else -> modelOptions.size - 1
                }
            )
        }
        root.addView(modelSpinner)
        modelCustomField = field(
            "自定义模型 ID（仅选“自定义模型 ID”时生效，需兼容 Realtime 协议）",
            if (presetIdx < 0 && s.model != com.deskpet.eyes.voice.VoiceModels.AUTO) s.model else "",
            InputType.TYPE_CLASS_TEXT,
        )
        modelCustomField.visibility = if (modelSpinner.selectedItemPosition == modelOptions.size - 1) android.view.View.VISIBLE else android.view.View.GONE
        root.addView(modelCustomField)
        modelSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
                modelCustomField.visibility = if (position == modelOptions.size - 1) android.view.View.VISIBLE else android.view.View.GONE
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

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

        voiceField = field("音色（留空自动匹配：Omni=Tina；Qwen-Audio 3.1=longanqian_v3.1）", s.voice, InputType.TYPE_CLASS_TEXT)
        root.addView(voiceField)

        idleField = field("无交互自动断开秒数", s.idleTimeoutSec.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(idleField)

        followUpField = field("回答结束后连续交流窗口秒数（期间无需重新唤醒）", s.followUpSec.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(followUpField)

        root.addView(hint("P4.0 桌面模式：本地先判断有没有人说话；默认再用本地称呼词确认（听到「朵朵/你好朵朵/哈喽朵朵」等称呼才上云），电视/视频声音不应答、不计费"))
        desktopCheck = CheckBox(this).apply {
            text = "桌面模式（免点击，安静后自动恢复本地监听）"
            isChecked = s.desktopMode
            setTextColor(fg)
        }
        root.addView(desktopCheck)

        desktopNameCheck = CheckBox(this).apply {
            text = "本地称呼词确认（推荐开启：叫「朵朵」「你好朵朵」「哈喽朵朵」等才应答；关闭则任意人声都触发云端会话）"
            isChecked = s.desktopRequireName
            setTextColor(fg)
        }
        root.addView(desktopNameCheck)

        desktopVadField = field(
            "任意人声模式开口门限（0.02~0.6，默认 0.08；仅关闭称呼词确认时生效，越小越灵敏）",
            s.desktopVadThreshold.toString(),
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL,
        )
        root.addView(desktopVadField)

        desktopConfirmField = field(
            "本地二次确认时长毫秒（默认 300；仅任意人声模式生效，短促噪声不产生费用）",
            s.desktopConfirmMs.toString(),
            InputType.TYPE_CLASS_NUMBER,
        )
        root.addView(desktopConfirmField)

        maxTurnsField = field(
            "单次会话最多对话轮数（默认 12；超过自动结束，防止电视/环境声无限续聊；0=不限）",
            s.maxTurnsPerSession.toString(),
            InputType.TYPE_CLASS_NUMBER,
        )
        root.addView(maxTurnsField)

        maxSessionField = field(
            "单次会话最长秒数（默认 120；超时自动结束回到本地监听；0=不限）",
            s.maxSessionSec.toString(),
            InputType.TYPE_CLASS_NUMBER,
        )
        root.addView(maxSessionField)

        root.addView(hint("本地离线语音唤醒（sherpa-onnx，完全本地推理，待机不连云端）"))
        wakeCheck = CheckBox(this).apply {
            text = "开启离线语音唤醒（「朵朵」/「你好朵朵」/「哈喽朵朵」等 41 种口语说法）"
            isChecked = s.wakeEnabled
            setTextColor(fg)
        }
        root.addView(wakeCheck)
        root.addView(hint("口语唤醒：朵朵、朵朵朵朵、小朵朵、小朵、你好朵朵、嗨朵朵、嘿朵朵、喂朵朵、哈喽/哈啰/哈罗/嗨喽朵朵（英文 hello 音译）、早上好/下午好/晚上好朵朵、朵朵在吗/在不在/在干嘛/在哪儿、朵朵听得到吗/帮我/醒醒/起床/过来/宝贝、亲爱的朵朵等"))
        root.addView(hint("结束聊天：拜拜、再见、晚安、不聊了、先这样、结束吧、退下吧、去休息吧、你可以休息了、别说了、闭嘴、安静一下、先忙吧、不打扰你了、明天见、回头见、bye bye、good night 等"))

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
            text = "启用本地工具（Function Calling：表情/动作、时间日期、位置天气、联网信息、闹钟任务、长期记忆；全部在手机本地执行）"
            isChecked = s.toolsEnabled
            setTextColor(fg)
        }
        root.addView(toolsCheck)

        // ---------------- P4.1/P4.5 家庭助手服务器 ----------------
        val ss = com.deskpet.eyes.server.ServerStore(this).load()
        root.addView(hint("家庭助手服务器（xiaoqi-core）：闹钟/提醒/天气/联网查询/记忆同步。设备使用独立配对凭证，不复用百炼 API Key。"))
        serverUrlField = field("服务器地址，如 http://192.168.1.10:8787", ss.serverUrl, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        root.addView(serverUrlField)
        deviceNameField = field("设备名称", ss.deviceName, InputType.TYPE_CLASS_TEXT)
        root.addView(deviceNameField)
        roomField = field("设备所属房间", ss.room, InputType.TYPE_CLASS_TEXT)
        root.addView(roomField)
        val localCity = com.deskpet.eyes.core.assistant.LocationProvider(this).defaultCity()
        defaultCityField = field("默认城市（位置不可用时的天气默认城市，如 上海）", localCity.ifBlank { ss.defaultCity }, InputType.TYPE_CLASS_TEXT)
        root.addView(defaultCityField)

        root.addView(hint("默认提醒设备"))
        reminderDeviceSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("当前设备（CURRENT_DEVICE）", "全部授权设备（ALL_DEVICES）", "主力手机（PRIMARY_PHONE）"),
            )
            setSelection(
                when (ss.defaultReminderDevice) {
                    "all" -> 1
                    "primary" -> 2
                    else -> 0
                }
            )
        }
        root.addView(reminderDeviceSpinner)

        reminderVolumeField = field("提醒音量（0~100）", ss.reminderVolume.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(reminderVolumeField)
        webSearchCheck = CheckBox(this).apply {
            text = "允许联网查询（天气/新闻等，由服务器调用百炼搜索模型；普通闲聊不联网）"
            isChecked = ss.webSearchEnabled
            setTextColor(fg)
        }
        root.addView(webSearchCheck)
        serverToolsCheck = CheckBox(this).apply {
            text = "启用服务器业务工具（时间/闹钟/提醒/天气/搜索/记忆，Function Calling）"
            isChecked = ss.serverToolsEnabled
            setTextColor(fg)
        }
        root.addView(serverToolsCheck)

        pairingCodeField = field("设备配对码（服务器管理页生成的一次性 8 位码）", "", InputType.TYPE_CLASS_TEXT)
        root.addView(pairingCodeField)
        serverStatusText = TextView(this).apply {
            setTextColor(Color.parseColor("#7E96A0"))
            textSize = 12f
            setPadding(0, dp(8), 0, dp(4))
        }
        root.addView(serverStatusText)
        refreshServerStatus()
        root.addView(button("配对并连接") { pairServer() })
        root.addView(button("断开服务器连接") {
            val sc = com.deskpet.eyes.server.ServerClient.get(this)
            sc.stop()
            refreshServerStatus()
            Toast.makeText(this, "已断开服务器连接", Toast.LENGTH_SHORT).show()
        })
        root.addView(button("任务管理（闹钟/提醒/周期任务）") {
            startActivity(android.content.Intent(this, TaskActivity::class.java))
        })
        root.addView(button("立即同步记忆到服务器") {
            val sc = com.deskpet.eyes.server.ServerClient.get(this)
            if (!sc.configured()) {
                Toast.makeText(this, "请先配对服务器", Toast.LENGTH_SHORT).show()
            } else {
                Thread({
                    val r = sc.syncMemoriesSync()
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            if (r.optBoolean("ok")) "已同步：新增 ${r.optInt("created")} 更新 ${r.optInt("updated")}" else "同步失败：${r.optString("error")}",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                }, "deskpet-memsync-manual").apply { isDaemon = true; start() }
            }
        })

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

    private fun pairServer() {
        val url = serverUrlField.text.toString().trim()
        val code = pairingCodeField.text.toString().trim()
        val name = deviceNameField.text.toString().trim().ifBlank { "桌宠朵朵" }
        val room = roomField.text.toString().trim()
        if (url.isBlank() || code.isBlank()) {
            Toast.makeText(this, "请填写服务器地址和配对码", Toast.LENGTH_SHORT).show()
            return
        }
        serverStatusText.text = "正在配对…"
        com.deskpet.eyes.server.ServerClient.get(this).pairAsync(url, code, name, room) { res ->
            if (res.optBoolean("ok")) {
                pairingCodeField.setText("")
                Toast.makeText(this, "配对成功：${res.optString("device_id")}", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "配对失败：${res.optString("error")} ${res.optString("message")}", Toast.LENGTH_SHORT).show()
            }
            refreshServerStatus()
        }
    }

    private fun refreshServerStatus() {
        val j = com.deskpet.eyes.server.ServerClient.get(this).statusJson()
        serverStatusText.text = buildString {
            append("状态：").append(j.optString("status"))
            append("　设备：").append(j.optString("device_id").ifBlank { "未配对" })
            append("\n工具数：").append(j.optJSONArray("tools")?.length() ?: 0)
            append("　待补发回执：").append(j.optInt("pending_acks"))
            val err = j.optString("last_error")
            if (err.isNotBlank()) append("\n最近错误：").append(err)
        }
    }

    override fun onResume() {
        super.onResume()
        refreshServerStatus()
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
            model = when (val pos = modelSpinner.selectedItemPosition) {
                0 -> com.deskpet.eyes.voice.VoiceModels.AUTO
                in 1..com.deskpet.eyes.voice.VoiceModels.PRESETS.size -> com.deskpet.eyes.voice.VoiceModels.PRESETS[pos - 1].id
                else -> modelCustomField.text.toString().trim().ifBlank { com.deskpet.eyes.voice.VoiceModels.AUTO }
            },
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
            desktopVadThreshold = desktopVadField.text.toString().toFloatOrNull() ?: 0.08f,
            desktopPrerollMs = current.desktopPrerollMs,
            desktopConfirmMs = desktopConfirmField.text.toString().toIntOrNull() ?: current.desktopConfirmMs,
            desktopRequireName = desktopNameCheck.isChecked,
            maxTurnsPerSession = maxTurnsField.text.toString().toIntOrNull() ?: 12,
            maxSessionSec = maxSessionField.text.toString().toIntOrNull() ?: 120,
        )
        store.save(settings)
        com.deskpet.eyes.EngineHolder.voice?.onSettingsChanged()
        // 服务器设置单独保存（令牌不在这里明文重写，除非本次输入了配对码）
        val oldServer = com.deskpet.eyes.server.ServerStore(this).load()
        val newServer = oldServer.copy(
            serverUrl = com.deskpet.eyes.server.ServerStore.normalizeBaseUrl(serverUrlField.text.toString()),
            deviceName = deviceNameField.text.toString().trim().ifBlank { "桌宠朵朵" },
            room = roomField.text.toString().trim(),
            defaultCity = defaultCityField.text.toString().trim(),
            defaultReminderDevice = when (reminderDeviceSpinner.selectedItemPosition) {
                1 -> "all"
                2 -> "primary"
                else -> "current"
            },
            reminderVolume = reminderVolumeField.text.toString().toIntOrNull()?.coerceIn(0, 100) ?: 70,
            webSearchEnabled = webSearchCheck.isChecked,
            serverToolsEnabled = serverToolsCheck.isChecked,
        )
        com.deskpet.eyes.server.ServerStore(this).save(newServer)
        com.deskpet.eyes.server.ServerClient.get(this).onSettingsChanged()
        com.deskpet.eyes.core.assistant.LocationProvider(this).setDefaultCity(newServer.defaultCity)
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
