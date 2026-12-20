package com.deskpet.eyes.platform.power

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.deskpet.eyes.core.event.EventBus
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.engine.character.PetPose
import com.deskpet.eyes.platform.camera.PresenceController
import com.deskpet.eyes.voice.VoiceSession
import com.deskpet.eyes.voice.VoiceStore
import org.json.JSONObject

/**
 * P3.6 自动休眠与低功耗运行模式。
 *
 * 模式：ACTIVE / COMPANION / IDLE / SLEEP / PRIVACY / THERMAL_LIMIT
 * - ACTIVE：正在聊天，正常显示与实时音频
 * - COMPANION：检测到人但无交流，低频感知（摄像头降频）、本地唤醒待命
 * - IDLE：无人无交流；30s 后困倦（打哈欠/困倦表情），60s 后进入 SLEEP
 * - SLEEP：模拟黑屏（隐藏画面并停止动画帧），断开云端，摄像头降频，仅保留本地唤醒
 * - PRIVACY：隐私模式，麦克风关闭
 * - THERMAL_LIMIT：电池温度过高时降频并关闭摄像头
 *
 * 重新检测到人 / 唤醒词 / 触摸 / 开始会话都会自然唤醒恢复显示。
 */
class PowerModeManager(
    private val ctx: Context,
    private val engine: EyeEngine,
    private val voice: VoiceSession,
    private val presence: PresenceController?,
) {
    enum class Mode { ACTIVE, COMPANION, IDLE, SLEEP, PRIVACY, THERMAL_LIMIT }

    interface Listener {
        fun onModeChanged(mode: Mode, hint: String?)
        /** 模拟黑屏：true=隐藏画面并停止动画帧，false=恢复显示。 */
        fun onBlackout(on: Boolean)
    }

    var listener: Listener? = null
    var mode: Mode = Mode.IDLE
        private set

    private val appCtx = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val store = VoiceStore(appCtx)
    private var running = false
    private var sleeping = false
    private var drowsy = false
    private var present = false
    private var blackout = false
    private var startedAt = 0L
    private var lastInteractionAt = 0L
    private var lastPresenceAt = 0L
    private var batteryTemp = -1f
    private var thermal = false
    private var tickCount = 0
    private var lastTickAt = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            tick()
            main.postDelayed(this, 1000L)
        }
    }

    fun start() {
        if (running) return
        running = true
        startedAt = SystemClock.elapsedRealtime()
        lastInteractionAt = startedAt
        lastPresenceAt = 0L
        present = false
        sleeping = false
        drowsy = false
        thermal = false
        tickCount = 0
        lastTickAt = startedAt
        main.removeCallbacks(ticker)
        main.postDelayed(ticker, 500L)
        Log.i(TAG, "POWER_START")
    }

    fun stop() {
        if (!running) return
        running = false
        main.removeCallbacks(ticker)
        if (sleeping) wakeFromSleep("power_stop")
        Log.i(TAG, "POWER_STOP")
    }

    /** 任何触摸/唤醒/会话活动都会重置无人计时并唤醒屏幕。 */
    fun noteInteraction(reason: String = "interaction") {
        lastInteractionAt = SystemClock.elapsedRealtime()
        if (drowsy) clearDrowsy()
        if (sleeping) wakeFromSleep(reason)
    }

    fun noteVoiceState(st: VoiceSession.State) {
        when (st) {
            VoiceSession.State.WAKE_DETECTED, VoiceSession.State.CONNECTING, VoiceSession.State.LISTENING,
            VoiceSession.State.THINKING, VoiceSession.State.SPEAKING, VoiceSession.State.FOLLOW_UP -> noteInteraction("voice_$st")
            else -> {}
        }
    }

    fun notePresence(nowPresent: Boolean) {
        present = nowPresent
        val now = SystemClock.elapsedRealtime()
        if (nowPresent) {
            lastPresenceAt = now
            noteInteraction("presence")
        }
        Log.i(TAG, "POWER_PRESENCE present=$nowPresent")
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        lastTickAt = now
        tickCount++
        if (tickCount % 5 == 1) readBatteryTemp()
        val s = store.load()
        if (s.privacyMode) {
            setMode(Mode.PRIVACY, "隐私模式：麦克风已关闭")
            return
        }
        if (s.thermalLimitC > 0f) {
            if (!thermal && batteryTemp >= s.thermalLimitC) {
                thermal = true
                Log.w(TAG, "THERMAL_LIMIT enter temp=$batteryTemp")
            } else if (thermal && batteryTemp in 0f..(s.thermalLimitC - 3f)) {
                thermal = false
                Log.i(TAG, "THERMAL_LIMIT exit temp=$batteryTemp")
            }
        }
        if (thermal) {
            presence?.setVoiceActive(voice.isActive)
            presence?.setLowPower(true)
            if (voice.isActive) noteInteraction("thermal_voice")
            setMode(Mode.THERMAL_LIMIT, "有点热，先休息一下")
            return
        }
        // 动态检测频率由 PresenceController 根据「是否有人/是否移动/是否聊天」决定；
        // 这里只同步语音活跃状态（聊天保持 ~8fps）和休眠降频。
        presence?.setVoiceActive(voice.isActive)
        presence?.setLowPower(sleeping)

        if (voice.isActive) {
            lastInteractionAt = now
            if (sleeping) wakeFromSleep("voice_active")
            if (drowsy) clearDrowsy()
            setMode(Mode.ACTIVE, null)
            return
        }
        if (present) {
            if (sleeping) wakeFromSleep("presence")
            if (drowsy) clearDrowsy()
            setMode(Mode.COMPANION, "小七在看着你")
            return
        }
        if (!s.powerEnabled) {
            if (sleeping) wakeFromSleep("power_disabled")
            setMode(Mode.IDLE, null)
            return
        }
        val ref = maxOf(lastInteractionAt, lastPresenceAt, startedAt)
        val idleMs = now - ref
        if (idleMs >= s.sleepSec.coerceIn(10, 3600) * 1000L) {
            enterSleep()
            return
        }
        if (idleMs >= s.drowsySec.coerceIn(5, 600) * 1000L) {
            if (!drowsy && !sleeping) {
                drowsy = true
                engine.setEmotion(Emotion.SLEEPY, 0.65f, 0)
                engine.playPoseAction(PetPose.YAWN, 1400)
                Log.i(TAG, "POWER_DROWSY after_ms=$idleMs")
            }
            setMode(Mode.IDLE, "小七有点困了…")
            return
        }
        if (sleeping) wakeFromSleep("idle_reset")
        if (drowsy) clearDrowsy()
        setMode(Mode.IDLE, null)
    }

    private fun clearDrowsy() {
        drowsy = false
        engine.setEmotion(Emotion.NEUTRAL, 0f, 0)
    }

    private fun enterSleep() {
        if (sleeping) return
        sleeping = true
        drowsy = false
        Log.i(TAG, "POWER_SLEEP enter")
        setMode(Mode.SLEEP, "小七睡着了，叫我或碰一下就能醒来")
        if (voice.isActive) voice.stop("auto_sleep")
        engine.sleep()
        if (!blackout) {
            blackout = true
            listener?.onBlackout(true)
        }
        presence?.setLowPower(true)
        EventBus.emit(EventBus.Types.MODE_CHANGED, JSONObject().put("mode", Mode.SLEEP.name))
    }

    private fun wakeFromSleep(reason: String) {
        if (!sleeping) return
        sleeping = false
        Log.i(TAG, "POWER_WAKE reason=$reason")
        if (blackout) {
            blackout = false
            listener?.onBlackout(false)
        }
        engine.wakeUp()
        presence?.setLowPower(false)
        if (mode == Mode.SLEEP) setMode(if (present) Mode.COMPANION else Mode.IDLE, null)
        EventBus.emit(EventBus.Types.MODE_CHANGED, JSONObject().put("mode", mode.name).put("reason", reason))
    }

    private fun setMode(m: Mode, hint: String?) {
        if (mode != m) {
            Log.i(TAG, "POWER_MODE ${mode.name}->${m.name}")
            mode = m
            EventBus.emit(EventBus.Types.MODE_CHANGED, JSONObject().put("mode", m.name))
        }
        listener?.onModeChanged(m, hint)
    }

    private fun readBatteryTemp() {
        try {
            val intent: Intent? = appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val t = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
            batteryTemp = if (t > 0) t / 10f else -1f
        } catch (_: Exception) {
        }
    }

    /** Debug/自动化：模拟已经空闲 idleMs 毫秒后立即 tick，验证困倦/睡眠/黑屏/唤醒。 */
    fun debugSimulateIdle(idleMs: Long): String {
        val now = SystemClock.elapsedRealtime()
        lastInteractionAt = now - idleMs
        lastPresenceAt = 0L
        startedAt = now - idleMs
        tick()
        return stateJson()
    }

    fun stateJson(): String = JSONObject().apply {
        put("mode", mode.name)
        put("running", running)
        put("sleeping", sleeping)
        put("drowsy", drowsy)
        put("present", present)
        put("blackout", blackout)
        put("battery_temp", batteryTemp.toDouble())
        put("thermal", thermal)
        put("idle_ms", if (startedAt > 0) SystemClock.elapsedRealtime() - maxOf(lastInteractionAt, lastPresenceAt, startedAt) else 0)
        put("drowsy_sec", store.load().drowsySec)
        put("sleep_sec", store.load().sleepSec)
    }.toString()

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
