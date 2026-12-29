package com.deskpet.eyes

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toast
import com.deskpet.eyes.voice.VoiceSession

/**
 * DeskPet 眼睛界面：全屏横屏、纯黑背景，默认只显示两只眼睛。
 * 不显示标题 / FPS / 按钮 / 状态栏 / 导航栏，只在底部留一行浅色状态文字。
 *
 * 交互：
 * - 单击屏幕空白处 / 双击：开始 / 结束语音对话
 * - 长按左下角：打开隐藏设置页
 * - 单击 / 长按眼睛：Phase 1 的触摸反馈保持不变
 */
class MainActivity : Activity() {

    private lateinit var eyeView: EyeView
    private lateinit var statusText: android.widget.TextView
    private lateinit var root: android.widget.FrameLayout
    private var boopView: BoopFaceView? = null
    private var visualMode = "d"
    private var blackout = false
    private var powerStatusVisible = false
    private var voiceStatusVisible = false
    private var voice: VoiceSession? = null
    private var presence: com.deskpet.eyes.platform.camera.PresenceController? = null
    private var presenceOverlay: com.deskpet.eyes.platform.camera.PresenceOverlayView? = null
    private var power: com.deskpet.eyes.platform.power.PowerModeManager? = null
    private var pendingStart = false
    private var alarmController: com.deskpet.eyes.server.AlarmController? = null
    private var alarmOverlay: View? = null
    private var alarmTitle: android.widget.TextView? = null
    private var alarmContent: android.widget.TextView? = null
    private var serverClient: com.deskpet.eyes.server.ServerClient? = null
    private var persona: com.deskpet.eyes.core.persona.PersonaEngine? = null
    private var proactive: com.deskpet.eyes.core.proactive.ProactiveManager? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Phase 3：统一初始化设备身份 / 默认实体 / 工具注册 / 事件总线（幂等）
        com.deskpet.eyes.core.CoreBootstrap.init(this)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        // 允许内容延伸到挖孔（横屏时屏幕左侧的摄像头区域），避免窗口被裁出 87px 安全区
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = when {
                Build.VERSION.SDK_INT >= 30 ->
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                Build.VERSION.SDK_INT >= 28 ->
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                else -> layoutInDisplayCutoutMode
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }

        eyeView = EyeView(this)
        statusText = android.widget.TextView(this).apply {
            textSize = 15f
            setTextColor(0xFFBEE9FF.toInt())
            alpha = 0.9f
            text = "点一下屏幕，跟我说句话吧"
            visibility = View.GONE
        }
        root = android.widget.FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(eyeView, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
            addView(statusText, android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = (56 * resources.displayMetrics.density).toInt()
            })
        }
        // Phase 3.9 摄像头 Debug 诊断叠层（默认关闭，正常模式不绘制）
        val overlay = com.deskpet.eyes.platform.camera.PresenceOverlayView(this) { presence }
        root.addView(overlay, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        presenceOverlay = overlay
        // P4.5 闹钟/提醒叠层（默认隐藏，收到通知或本地备用计划触发时显示）
        val alarmView = buildAlarmOverlay()
        alarmOverlay = alarmView
        root.addView(alarmView, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        setContentView(root)
        // 必须在 setContentView 之后调用，否则 decorView 尚未创建会空指针
        hideSystemBars()
        // 首次布局完成后系统可能再次显示系统栏，延迟确认一次
        window.decorView.postDelayed({ hideSystemBars() }, 400L)

        EngineHolder.engine = eyeView.engine
        EngineHolder.view = eyeView
        EngineHolder.setVisualMode = { mode ->
            runOnUiThread { applyVisualMode(mode, true) }
        }
        applyVisualMode(getSharedPreferences("deskpet_visual", MODE_PRIVATE).getString("mode", "d") ?: "d", false)

        val session = VoiceSession(this, eyeView.engine)
        session.onNotice = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        voice = session
        EngineHolder.voice = session

        // P4.7/P4.8 人格成长 + 主动关怀（全部本地，低频，不轮询云端）
        val pe = com.deskpet.eyes.core.persona.PersonaEngine.get(this)
        persona = pe
        EngineHolder.persona = pe
        val pr = com.deskpet.eyes.core.proactive.ProactiveManager(this, eyeView.engine, pe)
        proactive = pr
        EngineHolder.proactive = pr

        // P5.5 自主智能体：独立于语音会话后台运行（本地检查 45s，无变化不调用模型）
        try {
            com.deskpet.eyes.core.agent.AgentRuntime.get(this).start()
        } catch (_: Exception) {
        }

        // P4.1/P4.5 服务器连接与闹钟控制
        val ac = com.deskpet.eyes.server.AlarmController(this, eyeView.engine, session)
        alarmController = ac
        EngineHolder.alarm = ac
        ac.onUiChanged = { a -> renderAlarm(a) }
        ac.onNotice = { msg -> Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        val sc = com.deskpet.eyes.server.ServerClient.get(this)
        serverClient = sc
        sc.listener = ac
        // P4.6：保留服务器协议与 Outbox，但启动时不主动连接服务器（本地功能独立运行）
        if (intent?.hasExtra("local_alarm") == true) {
            ac.firePendingLocalAlarm()
        }

        // Phase 3.5 摄像头环境感知（默认关闭；只做本地人脸检测，不保存/不上传画面）
        val pc = com.deskpet.eyes.platform.camera.PresenceController(this, eyeView.engine) { present ->
            power?.notePresence(present)
        }
        presence = pc
        EngineHolder.presence = pc

        // Phase 3.6 自动休眠与低功耗模式
        val pm = com.deskpet.eyes.platform.power.PowerModeManager(this, eyeView.engine, session, pc)
        pm.listener = object : com.deskpet.eyes.platform.power.PowerModeManager.Listener {
            override fun onModeChanged(mode: com.deskpet.eyes.platform.power.PowerModeManager.Mode, hint: String?) {
                statusText.text = hint ?: stateHint(session.state)
                powerStatusVisible = mode == com.deskpet.eyes.platform.power.PowerModeManager.Mode.PRIVACY ||
                    mode == com.deskpet.eyes.platform.power.PowerModeManager.Mode.THERMAL_LIMIT
                updateStatusVisibility()
            }

            override fun onBlackout(on: Boolean) {
                // 模拟黑屏：隐藏画面并停止当前视觉的动画帧（不强制关闭系统显示屏）
                blackout = on
                updateStatusVisibility()
                applyVisualMode(visualMode, false)
            }
        }
        power = pm
        EngineHolder.power = pm

        eyeView.onDoubleTap = { toggleVoice() }
        eyeView.onTapEmpty = { toggleVoice() }
        eyeView.onInteraction = { power?.noteInteraction("touch") }
        session.onStateChanged = { st ->
            statusText.text = stateHint(st)
            voiceStatusVisible = st == VoiceSession.State.ERROR
            updateStatusVisibility()
            pm.noteVoiceState(st)
        }
        eyeView.onCornerLongPress = {
            startActivity(Intent(this, SettingsActivity::class.java))
            Toast.makeText(this, "设置", Toast.LENGTH_SHORT).show()
        }

        Log.i(EyeView.TAG, "APP_START version=2.0 style=${eyeView.engine.config.style.id} visual=$visualMode")
        requestOptionalPermissionsOnce()
    }

    private fun updateStatusVisibility() {
        statusText.visibility = if (!blackout && (powerStatusVisible || voiceStatusVisible)) View.VISIBLE else View.GONE
    }

    private fun ensureBoopView(): BoopFaceView {
        boopView?.let { return it }
        val view = BoopFaceView(this)
        boopView = view
        root.addView(view, 1, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT))
        view.onTapEmpty = { toggleVoice() }
        view.onInteraction = {
            power?.noteInteraction("touch")
            if (eyeView.engine.isSleeping) eyeView.engine.wakeUp()
        }
        view.onCornerLongPress = {
            startActivity(Intent(this, SettingsActivity::class.java))
            Toast.makeText(this, "设置", Toast.LENGTH_SHORT).show()
        }
        view.bindEngine(eyeView.engine)
        EngineHolder.boop = view
        return view
    }

    private fun applyVisualMode(requested: String, persist: Boolean) {
        val mode = requested.trim().lowercase().let { if (it in listOf("a", "b", "c", "d")) it else "d" }
        visualMode = mode
        EngineHolder.visualMode = mode
        if (persist) getSharedPreferences("deskpet_visual", MODE_PRIVATE).edit().putString("mode", mode).apply()
        if (mode == "d") {
            val view = ensureBoopView()
            view.applyConfiguration()
            eyeView.onPause()
            eyeView.visibility = View.INVISIBLE
            view.visibility = if (blackout) View.INVISIBLE else View.VISIBLE
            if (blackout) view.onPause() else view.onResume()
        } else {
            boopView?.onPause()
            boopView?.visibility = View.GONE
            com.deskpet.eyes.engine.character.CharacterKind.from(mode)?.let(eyeView.engine::setCharacter)
            eyeView.visibility = if (blackout) View.INVISIBLE else View.VISIBLE
            if (blackout) eyeView.onPause() else eyeView.onResume()
        }
    }

    /** P4.6 一次性申请通知与大致位置权限（不申请后台定位；不阻塞启动与语音）。 */
    private fun requestOptionalPermissionsOnce() {
        val prefs = getSharedPreferences("deskpet_permissions", MODE_PRIVATE)
        if (prefs.getBoolean("p4_6_asked", false)) return
        prefs.edit().putBoolean("p4_6_asked", true).apply()
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) need.add(Manifest.permission.POST_NOTIFICATIONS)
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (need.isNotEmpty()) {
            try {
                requestPermissions(need.toTypedArray(), REQ_EXTRA)
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- P4.5 闹钟叠层 ----------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildAlarmOverlay(): View {
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setBackgroundColor(0xE6000000.toInt())
            isClickable = true
            setOnClickListener { }
            visibility = View.GONE
            setPadding(dp(32), dp(24), dp(32), dp(24))
        }
        val title = android.widget.TextView(this).apply {
            textSize = 28f
            setTextColor(Color.WHITE)
            gravity = android.view.Gravity.CENTER
            text = "提醒"
        }
        val content = android.widget.TextView(this).apply {
            textSize = 18f
            setTextColor(0xFFBEE9FF.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(12), 0, dp(20))
        }
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        fun button(label: String, primary: Boolean, onClick: () -> Unit): android.widget.Button =
            android.widget.Button(this).apply {
                text = label
                textSize = 16f
                isAllCaps = false
                setTextColor(if (primary) Color.BLACK else Color.WHITE)
                setBackgroundColor(if (primary) 0xFFBEE9FF.toInt() else 0xFF333333.toInt())
                setOnClickListener { onClick() }
                val lp = android.widget.LinearLayout.LayoutParams(dp(110), dp(46))
                lp.setMargins(dp(6), 0, dp(6), 0)
                layoutParams = lp
            }
        row.addView(button("停止", true) {
            alarmController?.stopRinging("user_touch")
        })
        row.addView(button("稍后 5 分钟", false) {
            alarmController?.snooze(5)
        })
        row.addView(button("语音控制", false) {
            val ac = alarmController ?: return@button
            if (ac.beginVoiceControl()) {
                if (voice?.start() != true) {
                    ac.resumeIfActive()
                    Toast.makeText(this, "语音暂不可用，请用按钮停止", Toast.LENGTH_SHORT).show()
                }
            }
        })
        box.addView(title)
        box.addView(content)
        box.addView(row)
        alarmTitle = title
        alarmContent = content
        return box
    }

    private fun renderAlarm(a: com.deskpet.eyes.server.AlarmController.ActiveAlarm?) {
        if (a == null) {
            alarmOverlay?.visibility = View.GONE
            return
        }
        alarmTitle?.text = a.title.ifBlank { "提醒" }
        alarmContent?.text = a.content
        alarmOverlay?.visibility = View.VISIBLE
        statusText.text = "闹钟响铃中：点按钮或触摸停止，说「停止响铃」也可以"
    }

    // ---------------- 语音会话控制 ----------------

    private fun toggleVoice() {
        val v = voice ?: return
        if (alarmController?.hasActive() == true) {
            Toast.makeText(this, "闹钟响铃中，请先停止或稍后提醒", Toast.LENGTH_SHORT).show()
            return
        }
        if (v.isActive) {
            v.stop("user")
            return
        }
        if (!hasMicPermission()) {
            pendingStart = true
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
            return
        }
        if (v.state == VoiceSession.State.PRIVACY) {
            Toast.makeText(this, "隐私模式已开启，请到设置里关闭", Toast.LENGTH_SHORT).show()
            return
        }
        if (!v.start()) {
            // 未配置 API Key 等前置条件不满足：直接进设置，让用户就地填
            startActivity(Intent(this, SettingsActivity::class.java))
        }
    }

    /** 底部一行状态提示：让用户知道「它现在到底在干什么」。 */
    private fun stateHint(st: VoiceSession.State): String {
        val desktop = voice?.desktopModeActive() == true
        val quiet = voice?.quietNow() == true
        return when (st) {
            VoiceSession.State.IDLE ->
                when {
                    quiet -> "安静模式：说「你好朵朵/朵朵你好」或点一下屏幕恢复"
                    desktop -> "说「你好朵朵/朵朵你好」开始"
                    else -> "点一下屏幕，或说「你好朵朵/朵朵你好」"
                }
            VoiceSession.State.LOCAL_LISTENING ->
                when {
                    quiet -> "安静模式（次日7点恢复）：说「你好朵朵/朵朵你好」就能聊"
                    desktop -> "说「你好朵朵/朵朵你好」开始"
                    else -> "说「你好朵朵/朵朵你好」就行，也可以直接带着问题说"
                }
            VoiceSession.State.WAKE_DETECTED -> "我在呢"
            VoiceSession.State.CONNECTING -> "正在连接…"
            VoiceSession.State.LISTENING -> "我在听，你说话就行"
            VoiceSession.State.THINKING -> "我想想…"
            VoiceSession.State.SPEAKING -> "朵朵在说话"
            VoiceSession.State.FOLLOW_UP -> "我还在听，继续说或者点一下结束"
            VoiceSession.State.DISCONNECTING -> "先这样啦"
            VoiceSession.State.PRIVACY -> "隐私模式：麦克风已关闭"
            VoiceSession.State.ERROR -> "连接出错了，点一下重试"
            VoiceSession.State.SLEEPING -> "朵朵睡着了"
        }
    }

    private fun hasMicPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_EXTRA) {
            Log.i(EyeView.TAG, "EXTRA_PERM_RESULT granted=${grantResults.count { it == PackageManager.PERMISSION_GRANTED }}/${grantResults.size}")
            return
        }
        if (requestCode != REQ_MIC) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted && pendingStart) {
            pendingStart = false
            if (voice?.start() != true) {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
        } else if (!granted) {
            pendingStart = false
            Toast.makeText(this, "没有麦克风权限就没法聊天啦", Toast.LENGTH_SHORT).show()
        }
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        applyVisualMode(getSharedPreferences("deskpet_visual", MODE_PRIVATE).getString("mode", "d") ?: "d", false)
        hideSystemBars()
        // Phase 3：回到前台后按设置恢复本地唤醒 / 隐私模式 / 摄像头感知 / 低功耗管理
        voice?.onForeground()
        proactive?.onForeground()
        alarmController?.onForeground()
        // P4.6：不自动连接服务器；需要时由用户在设置页或调试命令显式连接
        val s = com.deskpet.eyes.voice.VoiceStore(this).load()
        // 先应用开关（desired），再通知前前台：onForeground 会强制校验真实相机状态并重建绑定
        if (s.cameraEnabled && presence?.hasPermission() == true) {
            presence?.start()
        } else {
            presence?.stop()
        }
        presence?.onForeground()
        power?.start()
    }

    override fun onPause() {
        super.onPause()
        // 离开前台立即结束会话并释放麦克风/相机：释放资源，避免后台偷听/偷看/上传
        // 摄像头只解绑不关闭开关：锁屏/回后台后回到前台自动重建
        presence?.onBackground()
        power?.stop()
        proactive?.onBackground()
        voice?.onBackground()
        eyeView.onPause()
        boopView?.onPause()
        // 回到后台前重申所有待触发提醒，避免刚创建就切后台时闹钟调度丢失（vivo 真机实测）
        try {
            com.deskpet.eyes.core.tasks.LocalTaskManager(this).rescheduleAll()
        } catch (_: Exception) {
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent?.hasExtra("local_alarm") == true) {
            alarmController?.firePendingLocalAlarm()
        }
    }

    override fun onDestroy() {
        alarmController?.release()
        alarmController = null
        serverClient?.listener = null
        serverClient = null
        EngineHolder.alarm = null
        presence?.release()
        power?.stop()
        voice?.release()
        // P5.5 智能体随界面销毁停止调度（目标与状态已持久化，下次启动继续）
        try {
            com.deskpet.eyes.core.agent.AgentRuntime.get(this).stop()
        } catch (_: Exception) {
        }
        proactive?.release()
        proactive = null
        persona = null
        EngineHolder.proactive = null
        EngineHolder.persona = null
        presence = null
        power = null
        voice = null
        eyeView.engine.visualListener = null
        boopView?.release()
        boopView = null
        EngineHolder.boop = null
        EngineHolder.setVisualMode = null
        EngineHolder.presence = null
        EngineHolder.power = null
        EngineHolder.voice = null
        EngineHolder.engine = null
        EngineHolder.view = null
        super.onDestroy()
    }

    companion object {
        private const val REQ_MIC = 1001
        private const val REQ_EXTRA = 1002
    }
}
