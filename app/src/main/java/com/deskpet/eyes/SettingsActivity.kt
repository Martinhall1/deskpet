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
    private lateinit var visualSpinner: Spinner
    private lateinit var boopSkinField: EditText
    private lateinit var boopShapeSpinner: Spinner
    private lateinit var boopViewSpinner: Spinner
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
    // ---- P4.7 ~ P4.10 ----
    private lateinit var personaCheck: CheckBox
    private lateinit var proactiveCheck: CheckBox
    private lateinit var proactiveExprCheck: CheckBox
    private lateinit var proactiveVoiceCheck: CheckBox
    private lateinit var quietStartField: EditText
    private lateinit var quietEndField: EditText
    private lateinit var proactiveIntervalField: EditText
    private lateinit var proactiveDailyField: EditText
    private lateinit var asyncSearchCheck: CheckBox
    private lateinit var consolidateCheck: CheckBox
    private lateinit var searchModelField: EditText
    // ---- P4.11 ----
    private lateinit var interruptModeField: EditText
    private lateinit var vadSilenceField: EditText
    private lateinit var bargeThresholdField: EditText
    private lateinit var bargeConfirmField: EditText
    private lateinit var bargeEchoField: EditText
    private lateinit var semanticMemoryCheck: CheckBox
    private lateinit var semanticModelField: EditText
    // ---- 小爱接入 / 局域网 OpenAI 接口 ----
    private lateinit var lanCheck: CheckBox
    private lateinit var lanPortField: EditText
    private lateinit var lanStatusText: TextView
    private lateinit var lanTokenText: TextView
    private lateinit var lanBridgeField: EditText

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
        root.addView(title("朵朵 · 设置"))
        val visualPrefs = getSharedPreferences("deskpet_visual", MODE_PRIVATE)
        root.addView(hint("外观方案（D 为默认；A/B/C 保留原视觉，保存后返回立即生效）"))
        visualSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("D · BoopFace 官方 3D", "A · 极简眼睛", "B · 极简面部", "C · 极简小狗"))
            setSelection(when (visualPrefs.getString("mode", "d")) {
                "a" -> 1
                "b" -> 2
                "c" -> 3
                else -> 0
            })
        }
        root.addView(visualSpinner)
        root.addView(hint("D 方案皮肤编号：0=纯色；可试 201/301/701/908/1001/2301"))
        boopSkinField = field("皮肤编号", visualPrefs.getInt("boop_skin", 0).toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(boopSkinField)
        root.addView(hint("D 方案头部造型"))
        val shapes = listOf("original", "circle", "pillow", "cloud", "ghost", "bot", "cat", "alien", "helmet", "retro-bot", "flower")
        boopShapeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item, shapes)
            setSelection(shapes.indexOf(visualPrefs.getString("boop_shape", "original")).coerceAtLeast(0))
        }
        root.addView(boopShapeSpinner)
        boopViewSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@SettingsActivity, android.R.layout.simple_spinner_dropdown_item, listOf("3D（推荐）", "2D（轻量）"))
            setSelection(if (visualPrefs.getString("boop_view", "3d") == "2d") 1 else 0)
        }
        root.addView(boopViewSpinner)
        root.addView(hint("BoopFace v0.10.3 · Copyright (c) 2026 CX ART Lab · MIT License，完整声明随 APK 打包。"))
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

        root.addView(hint("Phase 9.9 严格唤醒：待机仅运行本地 KWS，普通聊天、电视与环境声音不会上传云端"))
        desktopCheck = CheckBox(this).apply {
            text = "无唤醒词自动交流（已停用）"
            isChecked = false
            isEnabled = false
            setTextColor(fg)
        }
        root.addView(desktopCheck)

        desktopNameCheck = CheckBox(this).apply {
            text = "仅接受「你好朵朵」「朵朵你好」两个完整唤醒词"
            isChecked = true
            isEnabled = false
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
            text = "严格离线唤醒（仅「你好朵朵」「朵朵你好」）"
            isChecked = true
            isEnabled = false
            setTextColor(fg)
        }
        root.addView(wakeCheck)
        root.addView(hint("唤醒词后可以直接携带问题；回答结束后 15 秒内可继续交流，超时恢复严格待机"))
        root.addView(hint("关闭聊天：「拜拜/好了谢谢/没事了」结束；「等一下/让我想想」暂停；「闭嘴/别说了/不要打扰我」进入持续安静，次日 7 点恢复"))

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

        // ---------------- P4.7 ~ P4.10 人格 / 主动关怀 / 异步查询 / 记忆整理 ----------------
        root.addView(hint("人格成长与情绪连续性：愉悦度/活跃度/好奇度/关切度会随交互变化并自然衰减，影响眼神表情与语气；核心性格不变。"))
        personaCheck = CheckBox(this).apply {
            text = "启用动态情绪与人格成长（重启后保持连续，可随时重置）"
            isChecked = s.personaEnabled
            setTextColor(fg)
        }
        root.addView(personaCheck)

        root.addView(hint("主动关怀：根据时间、天气、未完成事项和上次没聊完的话题主动开口。三级表达：保持安静 / 仅表情互动 / 主动语音。全部本地决策，不做云端轮询。"))
        proactiveCheck = CheckBox(this).apply {
            text = "启用主动关怀（默认开，可随时关闭）"
            isChecked = s.proactiveEnabled
            setTextColor(fg)
        }
        root.addView(proactiveCheck)
        proactiveExprCheck = CheckBox(this).apply {
            text = "允许仅表情互动（不说话，只动眼睛）"
            isChecked = s.proactiveExpression
            setTextColor(fg)
        }
        root.addView(proactiveExprCheck)
        proactiveVoiceCheck = CheckBox(this).apply {
            text = "允许主动语音开口"
            isChecked = s.proactiveVoice
            setTextColor(fg)
        }
        root.addView(proactiveVoiceCheck)
        quietStartField = field("免打扰开始时间（HH:mm，默认 22:30）", s.proactiveQuietStart, InputType.TYPE_CLASS_TEXT)
        root.addView(quietStartField)
        quietEndField = field("免打扰结束时间（HH:mm，默认 08:00）", s.proactiveQuietEnd, InputType.TYPE_CLASS_TEXT)
        root.addView(quietEndField)
        proactiveIntervalField = field("两次主动语音最小间隔（分钟，默认 45）", s.proactiveMinIntervalMin.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(proactiveIntervalField)
        proactiveDailyField = field("每天主动语音上限（默认 6，0=不主动说话）", s.proactiveDailyMax.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(proactiveDailyField)

        root.addView(hint("异步查询：联网查询通常 7~10 秒，开启后先立刻回应「正在查询」，查到后主动告诉你，期间可以继续聊别的。"))
        asyncSearchCheck = CheckBox(this).apply {
            text = "慢任务后台异步执行（推荐开启）"
            isChecked = s.asyncSearchEnabled
            setTextColor(fg)
        }
        root.addView(asyncSearchCheck)
        searchModelField = field("联网查询模型（qwen-flash 默认：更快更便宜 / qwen-plus 更稳）", s.searchModel, InputType.TYPE_CLASS_TEXT)
        root.addView(searchModelField)

        root.addView(hint("记忆整理：会话结束后异步用低成本文本模型整理有价值的事实（人物关系/偏好/物品位置/项目进展/计划），每会话最多一次，10 分钟内不重复。"))
        consolidateCheck = CheckBox(this).apply {
            text = "会话结束后异步整理长期记忆（低成本模型，产生少量费用）"
            isChecked = s.memoryConsolidateEnabled
            setTextColor(fg)
        }
        root.addView(consolidateCheck)

        // ---------------- P4.11 语音打断 / 语义检索 ----------------
        root.addView(hint("语音打断（P4.11）：natural=自然打断（播放期间持续上行 + 本地双讲门控，说「停一下/等一下/别说了」立即停播）；stable=稳定模式（半双工，不支持插话，作为回退）。修改后需重新开始会话生效。"))
        interruptModeField = field("打断模式：natural / stable（默认 natural）", s.interruptMode, InputType.TYPE_CLASS_TEXT)
        root.addView(interruptModeField)
        vadSilenceField = field("云端 VAD 尾部静音毫秒（默认 800，越大越不容易抢答）", s.vadSilenceMs.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(vadSilenceField)
        bargeThresholdField = field("本地打断门限（raw 峰值占满量程比例 0.005~0.5，默认 0.02）", s.bargeInThreshold.toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        root.addView(bargeThresholdField)
        bargeConfirmField = field("本地打断确认毫秒（默认 100，过滤键盘/瞬态噪声）", s.bargeInConfirmMs.toString(), InputType.TYPE_CLASS_NUMBER)
        root.addView(bargeConfirmField)
        bargeEchoField = field("本地打断回声门限系数（默认 1.7，越大越不易被自己声音触发）", s.bargeInEchoMargin.toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        root.addView(bargeEchoField)
        semanticMemoryCheck = CheckBox(this).apply {
            text = "记忆检索命中弱时允许低成本模型语义重排（仅在明确检索时调用，不逐句调用）"
            isChecked = s.semanticMemoryEnabled
            setTextColor(fg)
        }
        root.addView(semanticMemoryCheck)
        semanticModelField = field("语义检索模型（默认 qwen-flash）", s.semanticMemoryModel, InputType.TYPE_CLASS_TEXT)
        root.addView(semanticModelField)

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
        // Phase 7.5：vivo/OriginOS 锁屏会冻结后台进程导致提醒延迟，引导用户允许后台高耗电/电池优化白名单
        root.addView(button("后台运行与锁屏提醒保护（vivo 建议开启）") {
            try {
                val pm = getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
                if (android.os.Build.VERSION.SDK_INT >= 23 && !pm.isIgnoringBatteryOptimizations(packageName)) {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:$packageName"),
                        )
                    )
                } else {
                    startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            } catch (_: Exception) {
                try {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:$packageName"),
                        )
                    )
                } catch (_: Exception) {
                }
            }
            Toast.makeText(this, "请允许 DeskPet 后台高耗电/自启动，锁屏闹钟才不会被系统延迟", Toast.LENGTH_LONG).show()
        })
        // P5.0 家庭成员：姓名/昵称/声纹注册与测试识别
        root.addView(button("家庭成员（声纹注册与传话设置）") {
            startActivity(android.content.Intent(this, HouseholdActivity::class.java))
        })
        // P5.6 朵朵的日记（真实事件/共同经历/后续计划）
        root.addView(button("朵朵的日记") {
            startActivity(android.content.Intent(this, DiaryActivity::class.java))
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
        // Phase 7.0 运行统计（1小时/24小时/7天，轻量事件与耗时）
        root.addView(button("运行统计（1小时 / 24小时 / 7天）") {
            startActivity(android.content.Intent(this, StatsActivity::class.java))
        })
        // Phase 7.10 交互数据采集总开关（本地保存，手动关闭麦克风/隐私模式时自动停止采集）
        root.addView(button("交互数据采集：开/关（本地音频+对话记录，不自动上传）") {
            val cs = com.deskpet.eyes.core.capture.CaptureStore
            cs.init(this)
            val next = !cs.isEnabled(this)
            cs.setEnabled(this, next)
            Toast.makeText(this, if (next) "已开启交互数据采集（本地保存，默认30天）" else "已关闭交互数据采集", Toast.LENGTH_SHORT).show()
        })
        root.addView(button("记忆与历史管理（聊天/画像/长期记忆/导出）") {
            startActivity(android.content.Intent(this, MemoryActivity::class.java))
        })
        root.addView(button("开启全新对话（不再注入旧对话记录）") {
            com.deskpet.eyes.core.conversation.ConversationManager(this).newConversation()
            Toast.makeText(this, "已开启全新对话", Toast.LENGTH_SHORT).show()
        })
        // 小爱音箱接入：局域网 OpenAI 兼容服务（仅家庭局域网，不做公网映射）
        root.addView(hint("小爱音箱接入 · 局域网 OpenAI 兼容接口（仅家庭局域网，不做公网映射）"))
        lanCheck = CheckBox(this).apply {
            text = "开启局域网文本对话服务（默认端口 18790，仅本机局域网可访问）"
            isChecked = runCatching { com.deskpet.eyes.core.chat.TerminalRegistry.get(this@SettingsActivity).enabled() }.getOrDefault(true)
            setTextColor(fg)
        }
        root.addView(lanCheck)
        lanPortField = field(
            "端口（1024-65535，默认 18790）",
            runCatching { com.deskpet.eyes.core.chat.TerminalRegistry.get(this@SettingsActivity).port().toString() }.getOrDefault("18790"),
            InputType.TYPE_CLASS_NUMBER,
        )
        root.addView(lanPortField)
        lanBridgeField = field(
            "小爱主动播报适配器地址（可选，如 http://192.168.31.161:18791；留空=未启用主动播报）",
            runCatching { com.deskpet.eyes.core.chat.TerminalRegistry.get(this@SettingsActivity).ttsBridgeUrl() }.getOrDefault(""),
            InputType.TYPE_CLASS_TEXT,
        )
        root.addView(lanBridgeField)
        lanStatusText = TextView(this).apply {
            setTextColor(fg)
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(lanStatusText)
        lanTokenText = TextView(this).apply {
            setTextColor(Color.parseColor("#9FE8F5"))
            textSize = 12f
            setPadding(0, dp(8), 0, 0)
        }
        root.addView(lanTokenText)
        root.addView(button("刷新局域网服务状态") { refreshLan() })
        root.addView(button("生成/重置默认小爱终端访问密钥") {
            runCatching {
                val reg = com.deskpet.eyes.core.chat.TerminalRegistry.get(this)
                reg.ensureDefault()
                reg.resetToken(com.deskpet.eyes.core.chat.TerminalRegistry.DEFAULT_TERMINAL_ID)
            }
            refreshLan()
            Toast.makeText(this, "已重置访问密钥，请同步更新 XiaoGPT 的 api_key", Toast.LENGTH_LONG).show()
        })
        root.addView(button("复制默认小爱终端访问密钥") {
            runCatching {
                val reg = com.deskpet.eyes.core.chat.TerminalRegistry.get(this)
                val t = reg.ensureDefault()
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("duoduo_token", t.token))
            }
            Toast.makeText(this, "已复制访问密钥（不会写入日志）", Toast.LENGTH_SHORT).show()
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
        refreshLan()
    }

    /** 小爱接入：刷新局域网服务状态、最近连接终端与访问密钥列表（仅本机设置页可见）。 */
    private fun refreshLan() {
        if (!::lanStatusText.isInitialized) return
        try {
            val reg = com.deskpet.eyes.core.chat.TerminalRegistry.get(this)
            val j = com.deskpet.eyes.core.chat.LocalOpenAiServer.get(this).stateJson()
            val sb = StringBuilder()
            sb.append(if (j.optBoolean("running")) "运行中" else "未运行")
            sb.append(" · 地址：").append(j.optString("ip").ifBlank { "未获取到 IP" })
            sb.append(":").append(j.optInt("port"))
            sb.append(" · 已运行 ").append(j.optLong("uptime_sec")).append(" 秒")
            sb.append("\n接口：http://").append(j.optString("ip").ifBlank { "手机IP" }).append(":").append(j.optInt("port")).append("/v1")
            sb.append("　模型：").append(j.optString("model"))
            val recent = j.optJSONArray("recent")
            if (recent != null && recent.length() > 0) {
                sb.append("\n最近连接终端：")
                for (i in 0 until minOf(3, recent.length())) {
                    val r = recent.optJSONObject(i) ?: continue
                    sb.append("\n- ").append(r.optString("name")).append("（").append(r.optString("id")).append("）")
                        .append(" ").append(r.optString("remote")).append(" · 请求 ").append(r.optInt("requests"))
                        .append(" 次 · 最近耗时 ").append(r.optLong("last_latency_ms")).append("ms")
                }
            } else {
                sb.append("\n最近连接终端：暂无")
            }
            lanStatusText.text = sb.toString()
            val tb = StringBuilder()
            for (t in reg.terminals()) {
                tb.append("终端：").append(t.name).append("（").append(t.id).append(" / ").append(t.type).append("）")
                    .append(if (t.shared) " · 家庭共享" else "").append("\n")
                    .append("访问密钥：").append(t.token).append("\n")
            }
            lanTokenText.text = tb.toString().trimEnd()
        } catch (e: Exception) {
            lanStatusText.text = "状态读取失败：${e.javaClass.simpleName}"
        }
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
            followUpSec = followUpField.text.toString().toIntOrNull() ?: 15,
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
            personaEnabled = personaCheck.isChecked,
            proactiveEnabled = proactiveCheck.isChecked,
            proactiveExpression = proactiveExprCheck.isChecked,
            proactiveVoice = proactiveVoiceCheck.isChecked,
            proactiveQuietStart = quietStartField.text.toString().trim().ifBlank { "22:30" },
            proactiveQuietEnd = quietEndField.text.toString().trim().ifBlank { "08:00" },
            proactiveMinIntervalMin = proactiveIntervalField.text.toString().toIntOrNull() ?: 45,
            proactiveDailyMax = proactiveDailyField.text.toString().toIntOrNull() ?: 6,
            asyncSearchEnabled = asyncSearchCheck.isChecked,
            memoryConsolidateEnabled = consolidateCheck.isChecked,
            searchModel = searchModelField.text.toString().trim().ifBlank { "qwen-flash" },
            interruptMode = if (interruptModeField.text.toString().trim().equals("stable", true)) "stable" else "natural",
            vadSilenceMs = vadSilenceField.text.toString().toIntOrNull() ?: 800,
            bargeInThreshold = bargeThresholdField.text.toString().toFloatOrNull() ?: 0.02f,
            bargeInConfirmMs = bargeConfirmField.text.toString().toIntOrNull() ?: 100,
            bargeInEchoMargin = bargeEchoField.text.toString().toFloatOrNull() ?: 1.7f,
            semanticMemoryEnabled = semanticMemoryCheck.isChecked,
            semanticMemoryModel = semanticModelField.text.toString().trim().ifBlank { "qwen-flash" },
        )
        getSharedPreferences("deskpet_visual", MODE_PRIVATE).edit()
            .putString("mode", when (visualSpinner.selectedItemPosition) {
                1 -> "a"
                2 -> "b"
                3 -> "c"
                else -> "d"
            })
            .putInt("boop_skin", boopSkinField.text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 0)
            .putString("boop_shape", listOf("original", "circle", "pillow", "cloud", "ghost", "bot", "cat", "alien", "helmet", "retro-bot", "flower")
                .getOrElse(boopShapeSpinner.selectedItemPosition) { "original" })
            .putString("boop_view", if (boopViewSpinner.selectedItemPosition == 1) "2d" else "3d")
            .apply()
        store.save(settings)
        com.deskpet.eyes.core.persona.PersonaEngine.get(this).setEnabled(settings.personaEnabled)
        com.deskpet.eyes.core.memory.MemoryConsolidator(this).setEnabled(settings.memoryConsolidateEnabled)
        getSharedPreferences("deskpet_info", MODE_PRIVATE).edit()
            .putString("search_model", settings.searchModel.trim().ifBlank { "qwen-flash" }).apply()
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
        // 小爱接入：保存局域网服务配置并立即生效（开关/端口变化会重启监听）
        try {
            val reg = com.deskpet.eyes.core.chat.TerminalRegistry.get(this)
            reg.setEnabled(lanCheck.isChecked)
            lanPortField.text.toString().toIntOrNull()?.let { p ->
                if (!reg.setPort(p)) Toast.makeText(this, "端口需在 1024-65535 之间，已保留原端口", Toast.LENGTH_SHORT).show()
            }
            reg.setTtsBridgeUrl(lanBridgeField.text.toString())
            com.deskpet.eyes.core.chat.LocalOpenAiServer.get(this).applyConfig()
        } catch (_: Exception) {
        }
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
