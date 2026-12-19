package com.deskpet.eyes.engine

import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import kotlin.math.abs
import kotlin.math.sin

/**
 * 眼睛引擎：合成表情、视线、待机生物节律与触摸反馈，输出最终画面。
 *
 * 对外接口（后续可由摄像头 / 云端模型调用）：
 *   setEmotion(emotion, intensity, duration)
 *   lookAt(x, y)
 *   blink() / wink(side)
 *   setBehavior(behavior)
 *   sleep() / wakeUp()
 */
class EyeEngine {
    val config = EyeConfig()
    val layout = EyeLayout()
    val expressions = ExpressionController()

    private val idle = IdleBehavior()
    private val gaze = GazeController()
    private val renderer = EyeRenderer()
    private val poses = arrayOf(EyePose(), EyePose())

    var behavior = BehaviorState.IDLE
        private set
    var screenW = 0
        private set
    var screenH = 0
        private set

    var nowMs = SystemClock.uptimeMillis()
        private set
    var fps = 0f

    private var blackoutTarget = 0f
    private var blackout = 0f
    private var driftT = 0f
    private var lookHoldUntil = 0L
    private var lookX = 0f
    private var lookY = 0f
    private var touchPulse = 0f
    private var touchSide = -1
    private var sleepStartedAt = 0L
    private var lastLoggedBlink = 0

    /** 语音对话期间的「专注」状态：抑制待机东张西望，保持轻微注视。 */
    private var attention = false
    /** 机器人说话时的实时播放音量 0..1，用于让眼睛产生自然亮度变化。 */
    private var voiceLevel = 0f

    var logger: ((String) -> Unit)? = null

    init {
        idle.reset(nowMs)
    }

    val isSleeping: Boolean
        get() = behavior == BehaviorState.SLEEPING

    fun setViewport(w: Int, h: Int) {
        if (w == screenW && h == screenH) return
        screenW = w
        screenH = h
        layout.update(config, w, h)
    }

    fun refreshLayout() {
        layout.update(config, screenW, screenH)
    }

    // ---------------- 对外控制接口 ----------------

    fun setEmotion(emotion: Emotion, intensity: Float = 1f, durationMs: Long = 0L) {
        expressions.setEmotion(emotion, intensity, durationMs, nowMs, config.animSpeed)
        if (behavior == BehaviorState.SLEEPING && emotion != Emotion.SLEEPING) {
            behavior = BehaviorState.IDLE
            blackoutTarget = 0f
        }
        if (emotion == Emotion.SLEEPING) {
            behavior = BehaviorState.SLEEPING
            sleepStartedAt = nowMs
        }
        log("EMOTION ${emotion.id} intensity=${fmt(intensity)} duration=${durationMs}ms")
    }

    fun setStyle(style: EyeStyle) {
        config.style = style
        config.widthPx = 0f
        config.heightPx = 0f
        config.spacingPx = 0f
        config.squareness = 0f
        refreshLayout()
        log("STYLE ${style.id} (${style.label}) eye=${layout.eyeW.toInt()}x${layout.eyeH.toInt()} spacing=${layout.spacing.toInt()}")
    }

    /** 归一化坐标：x/y ∈ [-1, 1]，0 为屏幕中心。 */
    fun lookAt(x: Float, y: Float) {
        lookX = x.coerceIn(-1f, 1f)
        lookY = y.coerceIn(-1f, 1f)
        lookHoldUntil = nowMs + 2600L
        if (behavior == BehaviorState.SLEEPING) wakeUp()
        behavior = BehaviorState.ENGAGED
    }

    fun lookAtScreen(px: Float, py: Float) {
        if (screenW <= 0 || screenH <= 0) return
        lookAt(
            ((px / screenW) - 0.5f) * 2f,
            ((py / screenH) - 0.5f) * 2f,
        )
    }

    fun blink() {
        idle.triggerBlink(nowMs, false)
    }

    fun wink(side: Int) {
        idle.triggerWink(nowMs, side)
    }

    fun setBehavior(state: BehaviorState) {
        behavior = state
        if (state != BehaviorState.SLEEPING) blackoutTarget = 0f
    }

    /** 语音对话联动：专注时不再随机东张西望，视线停在当前注视点。 */
    fun setAttention(on: Boolean) {
        attention = on
    }

    /** 语音播放音量 0..1，用于 SPEAKING 时的轻微自然变化。 */
    fun setVoiceLevel(v: Float) {
        voiceLevel = v.coerceIn(0f, 1f)
    }

    fun sleep() {
        if (behavior == BehaviorState.SLEEPING) return
        behavior = BehaviorState.SLEEPING
        sleepStartedAt = nowMs
        blackoutTarget = 0f
        expressions.setEmotion(Emotion.SLEEPING, 1f, 0L, nowMs, config.animSpeed)
        log("SLEEP")
    }

    fun wakeUp() {
        if (behavior != BehaviorState.SLEEPING) {
            behavior = BehaviorState.IDLE
            return
        }
        behavior = BehaviorState.IDLE
        blackoutTarget = 0f
        expressions.setEmotion(Emotion.NEUTRAL, 1f, 0L, nowMs, config.animSpeed)
        idle.reset(nowMs)
        log("WAKE")
    }

    /** 恢复全部默认参数与状态（调试面板 reset）。 */
    fun resetAll() {
        config.reset()
        refreshLayout()
        expressions.snapToNeutral()
        behavior = BehaviorState.IDLE
        blackoutTarget = 0f
        lookHoldUntil = 0L
        lookX = 0f
        lookY = 0f
        touchPulse = 0f
        touchSide = -1
        gaze.snap(0f, 0f)
        idle.reset(nowMs)
        compose()
        log("RESET")
    }

    // ---------------- 触摸交互 ----------------

    fun hitTest(x: Float, y: Float): Int {
        for (side in 0..1) {
            val cx = if (side == 0) layout.cxLeft else layout.cxRight
            val rx = layout.eyeW * 0.62f
            val ry = layout.eyeH * 0.72f
            val dx = (x - cx) / rx
            val dy = (y - layout.cy) / ry
            if (dx * dx + dy * dy <= 1f) return side
        }
        return -1
    }

    /** 单眼被点击：该眼独立挤压反馈。 */
    fun tapEye(side: Int) {
        if (behavior == BehaviorState.SLEEPING) {
            wakeUp()
            return
        }
        touchSide = side
        touchPulse = 1f
        behavior = BehaviorState.ENGAGED
        lookHoldUntil = 0L
        log("TOUCH_EYE $side")
    }

    fun onLongPress(side: Int) {
        if (behavior == BehaviorState.SLEEPING) {
            wakeUp()
            return
        }
        touchSide = side
        touchPulse = 0.8f
        setEmotion(Emotion.HAPPY, 0.9f, 1800L)
        gaze.lookTo(0f, 0.25f)
        log("LONG_PRESS $side")
    }

    fun onTouchReleased() {
        behavior = BehaviorState.IDLE
    }

    // ---------------- 每帧推进 ----------------

    /** @return 0=可停帧 1=低帧率待机 2=全速活跃 */
    fun tick(dt: Float): Int {
        val dtMs = (dt * 1000f).coerceIn(0f, 60f)
        nowMs += dtMs.toLong()

        val sleeping = behavior == BehaviorState.SLEEPING
        val suppressed = sleeping || attention || nowMs < lookHoldUntil || touchPulse > 0.06f
        idle.blinkMinSec = config.blinkMinSec * expressions.speedMul
        idle.blinkMaxSec = config.blinkMaxSec * expressions.speedMul
        idle.update(nowMs, dt, suppressed || !config.idleEnabled)

        if (idle.blinkCount != lastLoggedBlink) {
            lastLoggedBlink = idle.blinkCount
            log("BLINK #${idle.blinkCount}")
        }

        val gx: Float
        val gy: Float
        when {
            nowMs < lookHoldUntil -> {
                gx = lookX
                gy = lookY
            }
            attention -> {
                gx = lookX
                gy = lookY
            }
            sleeping -> {
                gx = 0f
                gy = 0.2f
            }
            else -> {
                gx = idle.gazeTargetX + expressions.gazeBiasX
                gy = idle.gazeTargetY + expressions.gazeBiasY
            }
        }
        gaze.lookTo(gx, gy)
        gaze.update(dt)

        expressions.update(nowMs, dtMs * config.animSpeed)
        if (nowMs >= lookHoldUntil && behavior == BehaviorState.ENGAGED && touchPulse <= 0.06f) {
            behavior = BehaviorState.IDLE
        }

        touchPulse = (touchPulse - dt * 1.8f).coerceAtLeast(0f)
        compose()

        if (sleeping && nowMs - sleepStartedAt >= 2600L) blackoutTarget = 1f
        blackout = moveToward(blackout, blackoutTarget, dt / 1.1f)
        driftT += dt

        if (blackout >= 0.999f) return 0
        // 睡眠期间必须持续推进：闭眼静置 24FPS，渐黑阶段 60FPS，全黑后才停帧
        if (sleeping) return if (blackoutTarget > blackout) 2 else 1
        val busy = idle.isBlinkActive || expressions.isTransitioning ||
            touchPulse > 0.01f || abs(blackout - blackoutTarget) > 0.001f || gaze.isFast
        if (busy) return 2
        if (attention || !gaze.isSettled || microActive()) return 1
        return 0
    }

    fun nextWakeDelayMs(): Long {
        if (blackout >= 0.999f) return 4000L
        // 睡眠：闭眼保持 2.6s 后开始渐黑，必须准时唤醒推进渐黑动画
        if (behavior == BehaviorState.SLEEPING && blackoutTarget < 1f) {
            val remain = sleepStartedAt + 2600L - nowMs
            if (remain > 0L) return remain.coerceIn(8L, 5000L)
        }
        var delay = idle.nextEventDelayMs(nowMs)
        delay = minOf(delay, expressions.nextEventDelayMs(nowMs))
        if (nowMs < lookHoldUntil) delay = minOf(delay, lookHoldUntil - nowMs)
        return delay.coerceIn(8L, 5000L)
    }

    fun draw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        if (blackout >= 0.999f) return
        val alphaMul = 1f - blackout
        var driftX = 0f
        var driftY = 0f
        if (config.oledDrift && screenW > 0) {
            // 极缓慢的小范围漂移，降低 OLED 烧屏风险
            driftX = sin(driftT * 0.021f) * screenW * 0.006f
            driftY = sin(driftT * 0.0147f + 1.7f) * screenH * 0.004f
        }
        for (side in 0..1) {
            val p = poses[side]
            val baseX = if (side == 0) layout.cxLeft else layout.cxRight
            renderer.draw(
                canvas, layout, p,
                baseX + driftX + p.dx * layout.eyeW,
                layout.cy + driftY + p.dy * layout.eyeH,
                alphaMul,
                config.color,
            )
        }
    }

    private fun compose() {
        val gx = gaze.x
        val gy = gaze.y
        val gs = config.gazeScale
        for (side in 0..1) {
            val p = poses[side]
            p.set(expressions.pose(side))

            // 眼睑收拢会让形状整体下移，这里补偿回来，保持视觉中心稳定
            p.dy -= (p.lidTop - p.lidBot) * 0.5f

            // 视线：整体轻微位移 + 侧看时略微收窄 + 轻微倾斜
            p.dx += gx * 0.105f * gs
            p.dy += gy * 0.125f * gs
            p.wMul *= 1f - abs(gx).coerceAtMost(1f) * 0.10f * gs
            p.tilt += gx * 1.2f * gs

            // 微动作
            p.dx += idle.microDx[side]
            p.lidTop = (p.lidTop + idle.microLid[side]).coerceAtLeast(0f)
            p.hMul *= idle.microHMul[side]
            p.bright *= idle.microBright[side]

            // 眨眼
            val b = idle.blink[side]
            p.lidTop = (p.lidTop + b).coerceIn(0f, 1f)
            p.lidBot = (p.lidBot + b * 0.92f).coerceIn(0f, 1f)

            // 触摸反馈（仅被点的那只眼）
            if (touchPulse > 0.001f && side == touchSide) {
                p.hMul *= 1f - 0.16f * touchPulse
                p.wMul *= 1f + 0.05f * touchPulse
                p.lidTop = (p.lidTop + 0.08f * touchPulse).coerceIn(0f, 1f)
            }

            // 语音播放音量联动（SPEAKING）：只做轻微明暗与高度变化，保持自然
            if (voiceLevel > 0.001f) {
                p.bright *= 1f + 0.07f * voiceLevel
                p.hMul *= 1f + 0.025f * voiceLevel
            }

            p.bright *= config.brightness
        }
    }

    private fun microActive(): Boolean {
        for (i in 0..1) {
            if (idle.microHMul[i] != 1f || idle.microDx[i] != 0f ||
                idle.microLid[i] != 0f || idle.microBright[i] != 1f
            ) return true
        }
        return false
    }

    private fun moveToward(value: Float, target: Float, step: Float): Float =
        if (value < target) (value + step).coerceAtMost(target)
        else (value - step).coerceAtLeast(target)

    private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)

    private fun log(msg: String) {
        logger?.invoke(msg)
    }

    /** 供调试通道读取的实时状态。 */
    fun stateJson(): String {
        val p = poses[0]
        return String.format(
            java.util.Locale.US,
            "{\"style\":\"%s\",\"emotion\":\"%s\",\"intensity\":%.2f,\"behavior\":\"%s\"," +
                "\"fps\":%.1f,\"eye_w\":%.0f,\"eye_h\":%.0f,\"spacing\":%.0f," +
                "\"lid_top\":%.2f,\"lid_bot\":%.2f,\"gaze_x\":%.2f,\"gaze_y\":%.2f," +
                "\"blink_count\":%d,\"screen\":\"%dx%d\"}",
            config.style.id, expressions.current.id, expressions.intensity,
            behavior.name, fps, layout.eyeW, layout.eyeH, layout.spacing,
            p.lidTop, p.lidBot, gaze.x, gaze.y, idle.blinkCount, screenW, screenH,
        )
    }
}
