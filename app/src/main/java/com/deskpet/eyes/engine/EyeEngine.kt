package com.deskpet.eyes.engine

import android.graphics.Canvas
import android.graphics.Color
import android.os.SystemClock
import com.deskpet.eyes.engine.character.CharacterFrame
import com.deskpet.eyes.engine.character.CharacterKind
import com.deskpet.eyes.engine.character.EyePainter
import com.deskpet.eyes.engine.character.FaceLayer
import com.deskpet.eyes.engine.character.FaceRenderer
import com.deskpet.eyes.engine.character.PetPose
import com.deskpet.eyes.engine.character.PetRig
import com.deskpet.eyes.engine.character.PuppyRenderer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 眼睛引擎：合成表情、意图视线、待机生物节律、自主小动作与触摸反馈，输出最终画面。
 *
 * 合成顺序（Phase 1.5）：表情基础形态 → 眨眼眼睑形变 → 行为修饰（眯眼/睁大/单眼/靠拢）
 * → 视线位移与收窄 → 语音状态微调。所有输入都是「相对量」，可自然叠加而不互相覆盖。
 *
 * 对外接口：
 *   setEmotion / lookAt / blink / wink / setBehavior / sleep / wakeUp
 *   setAttention / setVoiceState / setVoiceLevel
 *   tapEye / dragTo / onSwipe / onLongPress / onTouchReleased
 */
class EyeEngine {
    val config = EyeConfig()
    val layout = EyeLayout()
    val expressions = ExpressionController()

    private val idle = IdleBehavior()
    private val director = BehaviorDirector()
    private val gaze = GazeController()
    private val renderer = EyeRenderer()
    private val poses = arrayOf(EyePose(), EyePose())

    // ---------------- 角色层（Phase 1.5 补充：三种视觉方向） ----------------
    private val faceRenderer = FaceRenderer()
    private val puppyRenderer = PuppyRenderer()
    private val charFrame = CharacterFrame()
    private val charLayout = EyeLayout()

    /** 角色骨架：姿态目标 + 弹簧阻尼，逐帧推进 */
    val rig = PetRig()

    /** 面部表情层：情绪 + 语音 → 15 通道五官参数（Phase 1.6） */
    val face = FaceLayer()

    /** 当前视觉方向：A 眼睛 / B 面部 / C 小狗 */
    var character = CharacterKind.EYES
        private set

    /** 角色层复用眼睛渲染器：角色只决定眼睛画在哪、多大 */
    private val charEyes = EyePainter { canvas, eyeW, eyeH, spacing, eyeY, alpha ->
        drawCharacterEyes(canvas, eyeW, eyeH, spacing, eyeY, alpha)
    }

    var behavior = BehaviorState.IDLE
        private set
    var screenW = 0
        private set
    var screenH = 0
        private set

    var nowMs = SystemClock.uptimeMillis()
        private set
    var fps = 0f

    /** 语音对话视觉状态（Phase 2 六态联动） */
    var voiceState = VoiceVisualState.NONE
        private set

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
    /** 拖动跟随：手指按下期间视线直接跟手，不触发自主行为。 */
    private var dragging = false
    private var dragX = 0f
    private var dragY = 0f

    /** 最近一次交互时间（用于久无互动时的无聊/困倦升级） */
    private var lastInteractionAt = 0L
    private var nextBoredAt = 0L
    private var lipDemoUntil = 0L
    private var lipPhase = 0f
    private var tapCount = 0
    private var lastTapAt = 0L
    private var lastTapSide = -1
    /** 触摸情绪回落的时刻（0 表示无待处理） */
    private var neutralAt = 0L

    var logger: ((String) -> Unit)? = null

    /** 额外视觉输出（如 BoopFace WebView）；只接收事件，不参与业务与原渲染。 */
    interface VisualListener {
        fun onEmotion(emotion: Emotion) {}
        fun onVoiceState(state: VoiceVisualState) {}
        fun onVoiceLevel(level: Float) {}
        fun onSleepChanged(sleeping: Boolean) {}
    }

    @Volatile
    var visualListener: VisualListener? = null

    /** 帧耗时分位统计提供者（由 View 注入，只在查询状态时调用）。 */
    var frameStatsProvider: (() -> String)? = null

    /** 清空帧耗时缓冲（由 View 注入）。 */
    var frameReset: (() -> Unit)? = null

    init {
        idle.reset(nowMs)
        director.reset(nowMs)
        lastInteractionAt = nowMs
        nextBoredAt = nowMs + 55_000L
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
        neutralAt = 0L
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
        visualListener?.onEmotion(emotion)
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

    fun setColorPreset(preset: ColorPreset) {
        config.applyColorPreset(preset)
        log("COLOR ${preset.id} #${String.format("%06X", preset.rgb)}")
    }

    // ---------------- 角色方向 / 姿态 ----------------

    fun setCharacter(kind: CharacterKind) {
        if (character == kind) return
        character = kind
        rig.reset(nowMs)
        log("CHARACTER ${kind.id} (${kind.label})")
    }

    /** 切换长期姿态（基础状态）。 */
    fun setPose(pose: PetPose) {
        rig.setPose(pose, nowMs)
        applyPoseEmotion(pose)
        log("POSE ${pose.id}")
    }

    /** 播放一次性动作，到期自动回到基础姿态。 */
    fun playPoseAction(pose: PetPose, durationMs: Long = 900L) {
        rig.playAction(pose, nowMs, durationMs)
        applyPoseEmotion(pose)
        log("ACTION ${pose.id} ${durationMs}ms")
    }

    /**
     * 姿态映射为眼部表情：方案A 用表情表达同样语义，方案B/C 由骨架负责形体，
     * 眼部只承担情绪基调，两者语义一致。
     */
    private fun applyPoseEmotion(pose: PetPose) {
        when (pose) {
            PetPose.IDLE, PetPose.SIT, PetPose.LISTEN -> setEmotion(Emotion.NEUTRAL, 1f, 0L)
            PetPose.HAPPY, PetPose.WAG, PetPose.HOP -> setEmotion(Emotion.HAPPY, 0.9f, 0L)
            PetPose.TILT, PetPose.PEEK, PetPose.PERK, PetPose.APPROACH, PetPose.LEAN ->
                setEmotion(Emotion.CURIOUS, 0.85f, 0L)
            PetPose.LIE, PetPose.STRETCH -> setEmotion(Emotion.RELAXED, 0.8f, 0L)
            PetPose.YAWN -> setEmotion(Emotion.SLEEPY, 0.9f, 0L)
            PetPose.CURL, PetPose.SLEEP -> setEmotion(Emotion.SLEEPING, 1f, 0L)
            PetPose.STARTLE -> setEmotion(Emotion.SURPRISED, 1f, 0L)
            PetPose.SHY -> setEmotion(Emotion.SHY, 0.95f, 0L)
            PetPose.PAW -> setEmotion(Emotion.PLAYFUL, 0.85f, 0L)
        }
    }

    /** 归一化坐标：x/y ∈ [-1, 1]，0 为屏幕中心。 */
    fun lookAt(x: Float, y: Float) {
        lookX = x.coerceIn(-1f, 1f)
        lookY = y.coerceIn(-1f, 1f)
        lookHoldUntil = nowMs + 2600L
        if (behavior == BehaviorState.SLEEPING) wakeUp()
        behavior = BehaviorState.ENGAGED
        lastInteractionAt = nowMs
    }

    fun lookAtScreen(px: Float, py: Float) {
        if (screenW <= 0 || screenH <= 0) return
        lookAt(
            ((px / screenW) - 0.5f) * 2f,
            ((py / screenH) - 0.5f) * 2f,
        )
    }

    fun blink() {
        idle.triggerBlink(nowMs, BlinkType.NORMAL)
    }

    fun blink(type: BlinkType) {
        idle.triggerBlink(nowMs, type)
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
        if (!on) voiceState = VoiceVisualState.NONE
    }

    /** 语音状态：CONNECTING / LISTENING / THINKING / SPEAKING / ERROR / NONE */
    fun setVoiceState(state: VoiceVisualState) {
        voiceState = state
        visualListener?.onVoiceState(state)
        attention = state != VoiceVisualState.NONE
        lastInteractionAt = nowMs
        when (state) {
            VoiceVisualState.NONE -> setEmotion(Emotion.NEUTRAL, 1f, 0L)
            VoiceVisualState.CONNECTING -> {
                setEmotion(Emotion.CURIOUS, 0.80f, 0L)
                lookX = 0f
                lookY = -0.10f
            }
            VoiceVisualState.LISTENING -> {
                setEmotion(Emotion.NEUTRAL, 1f, 0L)
                lookX = 0f
                lookY = -0.02f
            }
            VoiceVisualState.THINKING -> {
                setEmotion(Emotion.RELAXED, 0.45f, 0L)
                lookX = 0.30f
                lookY = -0.34f
            }
            VoiceVisualState.SPEAKING -> {
                setEmotion(Emotion.NEUTRAL, 1f, 0L)
                lookX = 0f
                lookY = 0.06f
            }
            VoiceVisualState.ERROR -> {
                setEmotion(Emotion.CONFUSED, 0.9f, 1600L)
                lookX = 0.08f
                lookY = -0.06f
            }
        }
        if (character != CharacterKind.EYES) {
            // 角色层：语音状态直接驱动姿态（聆听竖耳 / 思考歪头 / 说话摇尾）
            when (state) {
                VoiceVisualState.NONE -> rig.setPose(PetPose.IDLE, nowMs)
                VoiceVisualState.CONNECTING -> rig.playAction(PetPose.PERK, nowMs, 1000L)
                VoiceVisualState.LISTENING -> rig.setPose(PetPose.LISTEN, nowMs)
                VoiceVisualState.THINKING -> rig.setPose(PetPose.TILT, nowMs)
                VoiceVisualState.SPEAKING -> rig.setPose(PetPose.WAG, nowMs)
                VoiceVisualState.ERROR -> rig.playAction(PetPose.STARTLE, nowMs, 1000L)
            }
        }
        log("VOICE_STATE ${state.name}")
    }

    /** 语音播放音量 0..1，用于 SPEAKING 时的轻微自然变化。 */
    fun setVoiceLevel(v: Float) {
        voiceLevel = v.coerceIn(0f, 1f)
        visualListener?.onVoiceLevel(voiceLevel)
    }

    /** Debug：用合成能量包络模拟说话，验证口型联动（不依赖云端）。 */
    fun startLipDemo(durationMs: Long) {
        lipDemoUntil = nowMs + durationMs.coerceIn(500L, 120000L)
        lipPhase = 0f
        setVoiceState(VoiceVisualState.SPEAKING)
        log("LIPDEMO ${durationMs}ms")
    }

    fun sleep() {
        if (behavior == BehaviorState.SLEEPING) return
        behavior = BehaviorState.SLEEPING
        sleepStartedAt = nowMs
        blackoutTarget = 0f
        expressions.setEmotion(Emotion.SLEEPING, 1f, 0L, nowMs, config.animSpeed)
        rig.setPose(PetPose.SLEEP, nowMs)
        log("SLEEP")
        visualListener?.onSleepChanged(true)
    }

    fun wakeUp() {
        if (behavior != BehaviorState.SLEEPING) {
            behavior = BehaviorState.IDLE
            visualListener?.onSleepChanged(false)
            return
        }
        behavior = BehaviorState.IDLE
        blackoutTarget = 0f
        expressions.setEmotion(Emotion.NEUTRAL, 1f, 0L, nowMs, config.animSpeed)
        rig.setPose(PetPose.IDLE, nowMs)
        idle.reset(nowMs)
        director.reset(nowMs)
        lastInteractionAt = nowMs
        log("WAKE")
        visualListener?.onSleepChanged(false)
    }

    /** 恢复全部默认参数与状态（调试面板 reset）。 */
    fun resetAll() {
        config.reset()
        refreshLayout()
        expressions.snapToNeutral()
        behavior = BehaviorState.IDLE
        voiceState = VoiceVisualState.NONE
        attention = false
        blackoutTarget = 0f
        lookHoldUntil = 0L
        lookX = 0f
        lookY = 0f
        touchPulse = 0f
        touchSide = -1
        dragging = false
        tapCount = 0
        gaze.snap(0f, 0f)
        idle.reset(nowMs)
        director.reset(nowMs)
        rig.reset(nowMs)
        lastInteractionAt = nowMs
        nextBoredAt = nowMs + 55_000L
        compose()
        log("RESET")
        visualListener?.onSleepChanged(false)
        visualListener?.onVoiceState(VoiceVisualState.NONE)
    }

    // ---------------- 触摸交互 ----------------

    fun hitTest(x: Float, y: Float): Int {
        if (character != CharacterKind.EYES) {
            // B/C 的眼睛很小，整块头部作为触摸热区更符合「摸到宠物」的直觉
            val r = charFrame.headR.coerceAtLeast(1f)
            val dx = (x - charFrame.headCx) / r
            val dy = (y - charFrame.headCy) / r
            return if (dx * dx + dy * dy <= 1f) 0 else -1
        }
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

    /**
     * 轻点眼睛：该眼快速闭合再睁开；连续轻点升级为好奇 → 疑惑 / 调皮。
     * @return 当前连点次数
     */
    fun tapEye(side: Int): Int {
        lastInteractionAt = nowMs
        nextBoredAt = nowMs + 55_000L
        if (behavior == BehaviorState.SLEEPING) {
            wakeUp()
            return 0
        }
        if (nowMs - lastTapAt <= 900L && lastTapSide == side) tapCount++ else tapCount = 1
        lastTapAt = nowMs
        lastTapSide = side

        touchSide = side
        touchPulse = 1f
        behavior = BehaviorState.ENGAGED
        lookHoldUntil = nowMs + 900L

        when {
            tapCount == 1 -> idle.triggerWink(nowMs, side)
            tapCount == 2 -> setEmotion(Emotion.CURIOUS, 0.85f, 1500L)
            tapCount == 3 -> setEmotion(Emotion.CONFUSED, 0.9f, 1600L)
            else -> {
                if (tapCount % 2 == 0) setEmotion(Emotion.PLAYFUL, 0.9f, 1400L)
                else setEmotion(Emotion.CONFUSED, 0.8f, 1200L)
                tapCount = 0
            }
        }
        // 角色层：被摸到时给出形体反馈（跳一下 → 摇尾 → 害羞躲开）
        when (character) {
            CharacterKind.PUPPY -> when (tapCount) {
                1 -> rig.playAction(PetPose.HOP, nowMs, 620L)
                2 -> rig.playAction(PetPose.WAG, nowMs, 1700L)
                else -> rig.playAction(PetPose.SHY, nowMs, 1500L)
            }
            CharacterKind.FACE -> if (tapCount >= 2) rig.playAction(PetPose.PERK, nowMs, 900L)
            CharacterKind.EYES -> Unit
        }
        log("TOUCH_EYE $side count=$tapCount")
        return tapCount
    }

    /** 长按眼睛：先开心，继续按住会逐渐放松下来。 */
    fun onLongPress(side: Int) {
        lastInteractionAt = nowMs
        if (behavior == BehaviorState.SLEEPING) {
            wakeUp()
            return
        }
        touchSide = side
        touchPulse = 0.8f
        behavior = BehaviorState.ENGAGED
        setEmotion(Emotion.HAPPY, 0.85f, 0L)
        gaze.lookTo(0f, 0.20f)
        lookHoldUntil = nowMs + 1800L
        log("LONG_PRESS $side")
    }

    /** 长按继续（按住超过约 1.6s）：从开心过渡到放松。 */
    fun onLongPressHold() {
        if (behavior == BehaviorState.SLEEPING) return
        setEmotion(Emotion.RELAXED, 0.9f, 0L)
        log("LONG_PRESS_HOLD relaxed")
    }

    /** 手指按下：进入拖动跟随模式。 */
    fun onTouchDown(px: Float, py: Float) {
        lastInteractionAt = nowMs
        nextBoredAt = nowMs + 55_000L
        dragging = true
        behavior = BehaviorState.ENGAGED
        dragTo(px, py)
    }

    /** 拖动跟随：眼睛自然跟手。 */
    fun dragTo(px: Float, py: Float) {
        if (screenW <= 0 || screenH <= 0) return
        dragX = (((px / screenW) - 0.5f) * 2f).coerceIn(-1f, 1f)
        dragY = (((py / screenH) - 0.5f) * 2f).coerceIn(-1f, 1f)
        lookHoldUntil = nowMs + 500L
    }

    /** 快速划过：眼睛迅速注视运动方向。 */
    fun onSwipe(dirX: Float, dirY: Float) {
        lastInteractionAt = nowMs
        val m = abs(dirX) + abs(dirY)
        if (m < 0.001f) return
        lookX = (dirX / m * 0.95f).coerceIn(-1f, 1f)
        lookY = (dirY / m * 0.55f).coerceIn(-1f, 1f)
        lookHoldUntil = nowMs + 1200L
        behavior = BehaviorState.ENGAGED
        if (abs(dirX) > abs(dirY)) setEmotion(Emotion.CURIOUS, 0.6f, 700L)
        log("SWIPE ${fmt(lookX)},${fmt(lookY)}")
    }

    /** 手指离开：短暂停留后自然回到中心。 */
    fun onTouchReleased() {
        dragging = false
        lastInteractionAt = nowMs
        nextBoredAt = nowMs + 55_000L
        lookHoldUntil = nowMs + 420L
        behavior = BehaviorState.IDLE
        // 触摸带来的情绪（开心/放松/好奇/疑惑/调皮）在松手后自然回落，不要一直挂着
        val e = expressions.current
        if (e == Emotion.HAPPY || e == Emotion.RELAXED || e == Emotion.CURIOUS ||
            e == Emotion.CONFUSED || e == Emotion.PLAYFUL
        ) {
            neutralAt = nowMs + 800L
        }
    }

    /** 调试：立刻播放一个自主小动作。 */
    fun playMicroForDebug(action: MicroAction) {
        director.playMicro(action, nowMs)
        log("MICRO ${action.id}")
    }

    /** 调试：立刻播放一段视线意图序列。 */
    fun playIntentForDebug(intent: GazeIntent) {
        director.playIntent(intent, nowMs)
        log("INTENT ${intent.id}")
    }

    // ---------------- 每帧推进 ----------------

    /** @return 0=可停帧 1=低帧率待机 2=全速活跃 */
    fun tick(dt: Float): Int {
        // 关键修复（Phase 1.5）：引擎时钟必须用真实时间，而不是逐帧累加 dt。
        // 之前停帧后唤醒的 dt 被钳制在 60ms，导致 30 秒真实时间只推进了几十毫秒引擎时间，
        // 眨眼/微动作/意图全部「变慢」，30 秒只能看到约 3 次眨眼。
        val realNow = SystemClock.uptimeMillis()
        var realDtMs = realNow - nowMs
        if (realDtMs < 0L) realDtMs = 0L
        if (realDtMs > 1500L) realDtMs = 1500L
        nowMs = realNow
        val realDtSec = realDtMs / 1000f

        val sleeping = behavior == BehaviorState.SLEEPING
        val interactHold = nowMs < lookHoldUntil || touchPulse > 0.06f
        val engaged = interactHold || dragging

        // 眨眼：只有睡眠才停；其余时刻严格按真实时间调度（修复 Phase 1 漏眨）
        idle.blinkMinSec = config.blinkMinSec * expressions.speedMul
        idle.blinkMaxSec = config.blinkMaxSec * expressions.speedMul
        val activity = if (attention || engaged) 1f else 0.25f
        idle.update(nowMs, realDtSec.coerceAtMost(0.25f), allowIdle = !sleeping && config.idleEnabled, activity = activity)

        // 行为导演：自主意图与小动作（睡眠 / 语音专注 / 触摸保持时不新建）
        director.rate = config.behaviorRate
        director.update(
            nowMs, realDtSec,
            allowed = !sleeping && !attention && config.idleEnabled,
            engaged = engaged,
        )
        director.consumeBlink()?.let { idle.triggerBlink(nowMs, it) }

        if (idle.blinkCount != lastLoggedBlink) {
            lastLoggedBlink = idle.blinkCount
            log("BLINK #${idle.blinkCount} type=${idle.lastBlinkType}")
        }

        // 久无互动：逐渐出现无聊 / 困倦的小动作（带冷却，不是循环播放）
        if (!sleeping && !attention && !engaged && config.idleEnabled && nowMs >= nextBoredAt) {
            val idleFor = nowMs - lastInteractionAt
            if (idleFor >= 180_000L) director.playMicro(MicroAction.STRUGGLE_OPEN, nowMs)
            else if (idleFor >= 60_000L) director.playMicro(MicroAction.BORED_SQUINT, nowMs)
            nextBoredAt = nowMs + 38_000L
        }

        // 视线目标合成
        val gx: Float
        val gy: Float
        when {
            sleeping -> {
                gx = 0f
                gy = 0.2f
            }
            dragging -> {
                gx = dragX
                gy = dragY
            }
            interactHold -> {
                gx = lookX
                gy = lookY
            }
            attention -> {
                // 思考时视线缓慢游移，表现「在想事情」而不是死盯
                var ax = lookX
                var ay = lookY
                if (voiceState == VoiceVisualState.THINKING) {
                    val tt = nowMs / 1000f
                    ax = (lookX + sin(tt * 0.85f) * 0.10f).coerceIn(-1f, 1f)
                    ay = (lookY + cos(tt * 0.95f) * 0.06f).coerceIn(-1f, 1f)
                }
                gx = ax
                gy = ay
            }
            else -> {
                gx = (director.targetX + director.microGazeX + expressions.gazeBiasX).coerceIn(-1f, 1f)
                gy = (director.targetY + director.microGazeY + expressions.gazeBiasY).coerceIn(-1f, 1f)
            }
        }
        gaze.lookTo(gx, gy)

        // 物理与衰减按真实时间推进，但拆成 <=33ms 的子步保证弹簧稳定
        var remaining = realDtSec.coerceAtMost(0.8f)
        var guard = 0
        while (remaining > 0f && guard < 32) {
            val step = remaining.coerceAtMost(0.033f)
            gaze.update(step)
            touchPulse = (touchPulse - step * 1.8f).coerceAtLeast(0f)
            remaining -= step
            guard++
        }
        driftT += realDtSec

        expressions.update(nowMs, (realDtMs.coerceAtMost(200L)) * config.animSpeed)
        // 触摸情绪到点自动回落
        if (neutralAt > 0L && nowMs >= neutralAt) {
            neutralAt = 0L
            setEmotion(Emotion.NEUTRAL, 1f, 0L)
        }
        if (nowMs >= lookHoldUntil && behavior == BehaviorState.ENGAGED && touchPulse <= 0.06f) {
            behavior = BehaviorState.IDLE
        }

        // Debug：合成说话包络驱动口型（验证唇形联动，不依赖云端）
        if (lipDemoUntil != 0L) {
            if (nowMs >= lipDemoUntil) {
                lipDemoUntil = 0L
                voiceLevel = 0f
                setVoiceState(VoiceVisualState.NONE)
            } else {
                lipPhase += realDtSec
                val lv = (0.34f + 0.34f * sin(lipPhase * 6.1f) + 0.20f * sin(lipPhase * 11.7f + 1.3f))
                    .coerceIn(0f, 1f)
                // 自然停顿：说话不是连续的，留出换气间隙
                val gate = if (sin(lipPhase * 1.7f) > -0.5f) 1f else 0.1f
                voiceLevel = (lv * gate).coerceIn(0f, 1f)
            }
        }

        // 角色骨架：姿态 / 情绪 → 参数目标 → 弹簧阻尼（B/C 才需要，A 走纯眼睛表现）
        if (character != CharacterKind.EYES) {
            rig.update(
                nowMs, realDtSec,
                expressions.current, expressions.intensity, sleeping,
            )
        }
        // 面部五官层（方案B 主视觉）：情绪 + 语音口型
        if (character == CharacterKind.FACE) {
            face.update(
                nowMs, realDtSec,
                expressions.current, expressions.intensity,
                voiceState, voiceLevel,
                config.mouthOpenOverride,
            )
        }

        compose()

        // A 方案睡眠后整屏熄灭省电；B/C 保留角色轮廓（陪伴感），只降低亮度
        if (sleeping && nowMs - sleepStartedAt >= 2600L && character == CharacterKind.EYES) {
            blackoutTarget = 1f
        }
        blackout = moveToward(blackout, blackoutTarget, realDtSec / 1.1f)

        if (blackout >= 0.999f) return 0
        // 睡眠期间必须持续推进：闭眼静置 24FPS，渐黑阶段 60FPS，全黑后才停帧
        if (sleeping) return if (blackoutTarget > blackout) 2 else 1
        val busy = idle.isBlinkActive || expressions.isTransitioning ||
            touchPulse > 0.01f || abs(blackout - blackoutTarget) > 0.001f ||
            gaze.isFast || director.isActive
        if (busy) return 2
        // 角色层需要持续呼吸 / 尾巴摆动，静止时也保持约 24FPS 的低频推进
        if (character != CharacterKind.EYES) return 1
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
        delay = minOf(delay, director.nextEventDelayMs(nowMs))
        if (nowMs < lookHoldUntil) delay = minOf(delay, lookHoldUntil - nowMs)
        return delay.coerceIn(8L, 5000L)
    }

    fun draw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        if (blackout >= 0.999f) return
        var alphaMul = 1f - blackout
        var driftX = 0f
        var driftY = 0f
        if (config.oledDrift && screenW > 0) {
            // 极缓慢的小范围漂移，降低 OLED 烧屏风险
            driftX = sin(driftT * 0.021f) * screenW * 0.006f
            driftY = sin(driftT * 0.0147f + 1.7f) * screenH * 0.004f
        }
        if (character != CharacterKind.EYES) {
            // 睡眠时保留轮廓，只整体压暗
            if (behavior == BehaviorState.SLEEPING) alphaMul *= 0.72f
            charFrame.screenW = screenW.toFloat()
            charFrame.screenH = screenH.toFloat()
            charFrame.alphaMul = alphaMul
            charFrame.gazeX = gaze.x
            charFrame.gazeY = gaze.y
            charFrame.blink = maxOf(idle.blink[0], idle.blink[1])
            charFrame.emotion = expressions.current
            charFrame.intensity = expressions.intensity
            charFrame.pose = rig.pose
            charFrame.nowMs = nowMs
            canvas.save()
            canvas.translate(driftX, driftY)
            if (character == CharacterKind.FACE) {
                faceRenderer.draw(canvas, config, charFrame, rig, face, charEyes)
            } else {
                puppyRenderer.draw(canvas, config, charFrame, rig, face, charEyes)
            }
            canvas.restore()
            return
        }
        for (side in 0..1) {
            val p = poses[side]
            val baseX = if (side == 0) layout.cxLeft else layout.cxRight
            renderer.draw(
                canvas, layout, p, config,
                baseX + driftX + p.dx * layout.eyeW,
                layout.cy + driftY + p.dy * layout.eyeH,
                alphaMul,
            )
        }
    }

    /**
     * 角色层眼睛：画布已由角色渲染器平移到头部局部坐标，
     * 这里只需按角色给定的尺寸 / 间距 / 高度绘制双眼。
     */
    private fun drawCharacterEyes(
        canvas: Canvas,
        eyeW: Float,
        eyeH: Float,
        spacing: Float,
        eyeY: Float,
        alpha: Float,
    ) {
        charLayout.update(config, screenW, screenH)
        charLayout.eyeW = eyeW
        charLayout.eyeH = eyeH
        charLayout.spacing = spacing
        charLayout.cy = eyeY
        charLayout.cxLeft = -spacing * 0.5f
        charLayout.cxRight = spacing * 0.5f
        // 方案C 的眼睛用纯黑负空间：亮色身体上的黑眼睛对比最强，也最符合极简图形感
        val inkEyes = character == CharacterKind.PUPPY
        val savedColor = config.color
        val savedMode = config.renderMode
        val savedPupil = config.pupilMode
        if (inkEyes) {
            config.color = 0x000000
            config.renderMode = RenderMode.SOLID
            // 黑眼睛里的黑瞳孔不可见，直接关闭（B 方案才使用瞳孔系统）
            config.pupilMode = PupilMode.NONE
        }
        for (side in 0..1) {
            renderer.draw(
                canvas, charLayout, poses[side], config,
                if (side == 0) charLayout.cxLeft else charLayout.cxRight,
                eyeY, alpha,
            )
        }
        if (inkEyes) {
            config.color = savedColor
            config.renderMode = savedMode
            config.pupilMode = savedPupil
        }
    }

    /**
     * 合成单帧形态。顺序固定，保证表情 / 眨眼 / 行为 / 语音可以叠加而不互相覆盖。
     */
    private fun compose() {
        val gx = gaze.x
        val gy = gaze.y
        val gs = config.gazeScale
        val d = director
        // 语音状态带来的轻微睁大 / 眯眼
        var voiceOpen = 0f
        var voiceSquint = 0f
        when (voiceState) {
            VoiceVisualState.CONNECTING -> voiceOpen = 0.06f
            VoiceVisualState.LISTENING -> voiceOpen = 0.12f
            VoiceVisualState.THINKING -> voiceSquint = 0.15f
            VoiceVisualState.SPEAKING -> voiceOpen = 0.03f
            else -> Unit
        }
        // 说话/思考时极轻微的持续起伏（思考时视线缓慢游移，语速感由音量驱动）
        val t = nowMs / 1000f
        if (voiceState == VoiceVisualState.THINKING) {
            voiceSquint += sin(t * 1.1f) * 0.02f
        }
        // 说话音量只做极轻微变化，禁止随振幅大幅抽动
        val voiceBright = 1f + voiceLevel * 0.045f +
            if (voiceState == VoiceVisualState.SPEAKING) sin(t * 2.6f) * 0.012f else 0f
        val tremblePhase = sin(nowMs / 1000f * 2f * Math.PI.toFloat() * 7.5f)

        for (side in 0..1) {
            val p = poses[side]
            p.set(expressions.pose(side))

            // 眨眼：真实眼睑形变（上睑下压远多于下睑上抬，闭合并拢时拱度增加）
            val b = idle.blink[side]
            if (b > 0f) {
                p.lidTop += b * 0.86f
                p.lidBot += b * 0.14f
                p.domeAdd += b * 0.55f
                p.dy += b * 0.012f
            }

            // 行为修饰：眯眼 / 睁大 / 单眼变大 / 双眼靠拢 / 颤动
            p.lidTop += d.squint + voiceSquint
            p.lidTop -= (d.openWide + voiceOpen) * 0.55f
            p.hMul *= 1f + (d.openWide + voiceOpen) * 0.35f
            if (side == d.oneEyeSide) p.hMul *= 1f + d.oneEyeBig
            p.dx += if (side == 0) d.crossEyes else -d.crossEyes
            if (d.tremble > 0f) p.lidTop += tremblePhase * 0.004f * d.tremble
            p.tilt += d.poseTilt
            p.bright *= voiceBright

            // 角色层（B/C）：骨架的睁大 / 眯眼直接反哺眼部，保证形体与眼神一致
            if (character != CharacterKind.EYES) {
                p.lidTop -= rig.out.eyeOpen * 0.5f
                p.hMul *= 1f + rig.out.eyeOpen * 0.16f
            }

            // 方案B：五官层的睁大 / 眯眼 + 瞳孔大小（情绪驱动，如惊讶缩瞳、撒娇放大）
            if (character == CharacterKind.FACE) {
                p.lidTop -= face.out.eyeOpen * 0.45f
                p.hMul *= 1f + face.out.eyeOpen * 0.14f
                p.pupilScale *= face.out.pupil.coerceIn(0.5f, 1.6f)
            }
            // 瞳孔承担大部分视线：眼球本身只做小幅位移，避免「整体平移」的机械感
            p.pupilDx = gx * 0.20f * config.pupilGain
            p.pupilDy = gy * 0.22f * config.pupilGain
            p.pupilAlpha = config.pupilAlpha.coerceIn(0f, 1f)

            // 眼睑收拢会让形状整体下移，这里补偿回来，保持视觉中心稳定
            p.dy -= (p.lidTop - p.lidBot) * 0.5f

            // 视线：整体轻微位移 + 侧看时略微收窄 + 轻微倾斜
            p.dx += gx * 0.105f * gs
            p.dy += gy * 0.125f * gs
            p.wMul *= 1f - abs(gx).coerceAtMost(1f) * 0.10f * gs
            p.tilt += gx * 1.6f * gs
            // 触摸挤压
            if (touchPulse > 0f && side == touchSide) {
                p.hMul *= 1f + touchPulse * 0.06f
                p.wMul *= 1f - touchPulse * 0.03f
                p.bright *= 1f + touchPulse * 0.06f
            }
        }
    }

    private fun microActive(): Boolean {
        val busyPose = director.squint > 0.001f || director.openWide > 0.001f ||
            director.tremble > 0.001f || director.oneEyeBig > 0.001f || director.crossEyes > 0.001f
        for (side in 0..1) {
            if (abs(gaze.x - (director.targetX + director.microGazeX)) > 0.05f) return true
            if (abs(poses[side].lidTop) > 0.001f) return true
        }
        return busyPose || director.micro != MicroAction.NONE
    }

    private fun moveToward(cur: Float, target: Float, step: Float): Float =
        if (cur < target) (cur + step).coerceAtMost(target) else (cur - step).coerceAtLeast(target)

    // ---------------- 状态输出 ----------------

    fun stateJson(): String {
        val sb = StringBuilder(512)
        sb.append('{')
        sb.append("\"style\":\"").append(config.style.id).append('"')
        sb.append(",\"character\":\"").append(character.id).append('"')
        sb.append(",\"pose\":\"").append(rig.pose.id).append('"')
        sb.append(",\"action\":\"").append(rig.action.id).append('"')
        sb.append(",\"pupil\":\"").append(config.pupilMode.id).append('"')
        sb.append(",\"mouth\":\"")
            .append(if (config.mouthOverride.isEmpty()) face.out.mouth.name.lowercase() else config.mouthOverride.lowercase())
            .append('"')
        sb.append(",\"mouth_open\":").append(fmt(face.out.open))
        sb.append(",\"nose\":").append(fmt(face.out.nose))
        sb.append(",\"cheek\":").append(fmt(face.out.cheek))
        sb.append(",\"brow\":").append(fmt(face.out.brow))
        sb.append(",\"emotion\":\"").append(expressions.current.id).append('"')
        sb.append(",\"behavior\":\"").append(behavior.name).append('"')
        sb.append(",\"fps\":").append(String.format(java.util.Locale.US, "%.1f", fps))
        sb.append(",\"eye_w\":").append(layout.eyeW.toInt())
        sb.append(",\"eye_h\":").append(layout.eyeH.toInt())
        sb.append(",\"spacing\":").append(layout.spacing.toInt())
        sb.append(",\"lid_top\":").append(fmt(poses[0].lidTop))
        sb.append(",\"lid_bot\":").append(fmt(poses[0].lidBot))
        sb.append(",\"gaze_x\":").append(fmt(gaze.x))
        sb.append(",\"gaze_y\":").append(fmt(gaze.y))
        sb.append(",\"blink_count\":").append(idle.blinkCount)
        sb.append(",\"blink_last\":\"").append(idle.lastBlinkType).append('"')
        sb.append(",\"render_mode\":\"").append(config.renderMode.id).append('"')
        sb.append(",\"color\":\"#").append(String.format("%06X", config.color and 0xFFFFFF)).append('"')
        sb.append(",\"color_preset\":\"").append(config.colorPreset).append('"')
        sb.append(",\"intent\":\"").append(director.intent.id).append('"')
        sb.append(",\"micro\":\"").append(director.micro.id).append('"')
        sb.append(",\"voice\":\"").append(voiceState.name).append('"')
        sb.append(",\"screen\":\"").append(screenW).append('x').append(screenH).append('"')
        sb.append(",\"settled\":").append(gaze.isSettled)
        sb.append(",\"gaze_target\":\"").append(fmt(director.targetX + director.microGazeX))
            .append(',').append(fmt(director.targetY + director.microGazeY)).append('"')
        sb.append(",\"gaze_v\":\"").append(fmt(gaze.vx)).append(',').append(fmt(gaze.vy)).append('"')
        sb.append(",\"micro_active\":").append(microActive())
        sb.append(",\"frames\":").append(frameStatsProvider?.invoke() ?: "{\"n\":0}")
        sb.append('}')
        return sb.toString()
    }

    fun blinkLogJson(windowMs: Long = 60_000L, limit: Int = 20): String = idle.logJson(nowMs, windowMs, limit)

    fun configJson(): String = config.toJson().toString()

    private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.3f", v)

    private fun log(msg: String) {
        logger?.invoke(msg)
    }
}
