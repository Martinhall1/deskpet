package com.deskpet.eyes.engine

import java.util.Random

/** 视线意图：有目的、有节奏的观察行为，而不是持续随机漂浮。 */
enum class GazeIntent(val id: String, val label: String) {
    NONE("none", "无"),
    OBSERVE_LEFT("observe_left", "观察左边"),
    OBSERVE_RIGHT("observe_right", "观察右边"),
    OBSERVE_AROUND("observe_around", "观察周围"),
    NOTICE("notice", "发现新东西"),
    THINK("think", "思考"),
    DAZE("daze", "发呆"),
}

/** 低频自主小动作（带冷却）。 */
enum class MicroAction(val id: String, val label: String, val durationMs: Long, val cooldownMs: Long) {
    NONE("none", "无", 0L, 0L),
    IDEA("idea", "突然想到什么", 900L, 18_000L),
    BORED_SQUINT("bored", "无聊眯眼", 1900L, 26_000L),
    GLANCE_SIDE("glance", "瞥向旁边", 1000L, 15_000L),
    CROSS_EYES("cross", "双眼靠拢", 1100L, 40_000L),
    ONE_EYE_BIG("one_big", "单眼变大", 1200L, 22_000L),
    STRUGGLE_OPEN("struggle", "困倦努力睁眼", 1300L, 30_000L),
    DOZE_WAKE("doze_wake", "打瞌睡后清醒", 1700L, 45_000L),
    FOCUS_USER("focus_user", "专注看向用户", 2200L, 28_000L),
    RELAX_BLINK("relax_blink", "放松慢眨眼", 0L, 12_000L);

    companion object {
        fun from(v: String?): MicroAction? {
            val s = v?.trim() ?: return null
            return entries.firstOrNull { it.id.equals(s, true) || it.name.equals(s, true) }
        }
    }
}

/**
 * 行为导演：负责「意图序列 + 小动作 + 冷却」，与表情、眨眼、视线弹簧解耦。
 *
 * 设计原则：
 * - 动作之间留足安静时间，大部分时间保持稳定注视；
 * - 每个小动作有独立冷却，另有全局最小间隔，不会连续刷动作；
 * - 输出只改写「目标视线 + 若干形态修饰量」，由引擎统一合成，避免互相覆盖跳变。
 */
class BehaviorDirector {
    private val rnd = Random()

    /** 行为频率倍率（config.behaviorRate），越大越活跃 */
    var rate = 1f

    // ---- 意图序列 ----
    private val stepX = FloatArray(6)
    private val stepY = FloatArray(6)
    private val stepHold = LongArray(6)
    private val stepBlink = BooleanArray(6)
    private val stepOpen = FloatArray(6)
    private val stepTilt = FloatArray(6)
    private var stepCount = 0
    private var stepIndex = 0
    private var stepAt = 0L
    private var stepBlinkDone = false

    var intent = GazeIntent.NONE
        private set
    private var nextIntentAt = 0L

    var targetX = 0f
        private set
    var targetY = 0f
        private set

    // ---- 形态修饰量（每帧输出）----
    var squint = 0f          // 上眼睑下压 0..0.35
        private set
    var openWide = 0f        // 睁大 0..0.22
        private set
    var tremble = 0f         // 轻微颤动（困倦努力睁眼）
        private set
    var oneEyeBig = 0f       // 单眼放大 0..0.18
        private set
    var oneEyeSide = -1
        private set
    var crossEyes = 0f       // 双眼向内靠拢 0..0.035
        private set
    var gazeScale = 1f       // 视线位移倍率（快速转移时短暂 >1）
        private set
    var poseTilt = 0f        // 好奇时的轻微倾斜（度）
        private set
    /** 小动作附加的视线偏移（与意图目标分开累加，避免逐帧叠加导致漂移） */
    var microGazeX = 0f
        private set
    var microGazeY = 0f
        private set
    private var glanceX = 0f

    // ---- 小动作 ----
    var micro = MicroAction.NONE
        private set
    private var microAt = 0L
    private var microDur = 0L
    private val cooldownUntil = LongArray(MicroAction.entries.size)
    private var nextActionAt = 0L

    private var blinkRequest: BlinkType? = null

    /** 是否正在执行意图或小动作（用于决定帧率档位）。 */
    val isActive: Boolean
        get() = intent != GazeIntent.NONE || micro != MicroAction.NONE

    fun reset(now: Long) {
        intent = GazeIntent.NONE
        stepCount = 0
        stepIndex = 0
        targetX = 0f
        targetY = 0f
        nextIntentAt = now + 4200L + rnd.nextInt(4200)
        micro = MicroAction.NONE
        nextActionAt = now + 6500L + rnd.nextInt(6000)
        for (i in cooldownUntil.indices) cooldownUntil[i] = 0L
        blinkRequest = null
        clearModifiers()
    }

    /** 取走一次眨眼请求（放松慢眨眼 / 意图中的眨眼）。 */
    fun consumeBlink(): BlinkType? {
        val v = blinkRequest
        blinkRequest = null
        return v
    }

    /** 调试：立刻播放某个小动作（不参与冷却排队）。 */
    fun playMicro(action: MicroAction, now: Long) {
        micro = action
        microAt = now
        microDur = action.durationMs
        if (action == MicroAction.RELAX_BLINK) blinkRequest = BlinkType.SLOW
        if (action == MicroAction.GLANCE_SIDE) {
            glanceX = if (rnd.nextBoolean()) -0.9f else 0.9f
        }
    }

    /** 调试：立刻播放某个意图序列。 */
    fun playIntent(it: GazeIntent, now: Long) {
        startIntent(it, now)
    }

    /**
     * @param allowed 是否允许自主行为（睡眠 / 语音专注 / 被触摸时不产生新意图）
     * @param engaged 是否处于交互保持期（此时只保留形态修饰，不新起意图）
     */
    fun update(now: Long, dt: Float, allowed: Boolean, engaged: Boolean) {
        rate = rate.coerceIn(0.2f, 3f)
        if (allowed && !engaged) {
            if (intent == GazeIntent.NONE) {
                if (now >= nextIntentAt) startIntent(pickIntent(), now)
            } else {
                advanceIntent(now)
            }
            if (now >= nextActionAt && micro == MicroAction.NONE) startMicro(now)
        } else {
            // 被打断（睡眠 / 语音专注 / 触摸保持）时立即收束，避免残留意图继续拉视线
            if (intent != GazeIntent.NONE) {
                intent = GazeIntent.NONE
                stepCount = 0
                stepIndex = 0
                // 结束后重新排一个安静期，避免松手瞬间立刻跳动作
                nextIntentAt = now + ((5000L + rnd.nextInt(6000)) / rate).toLong()
            }
            if (micro != MicroAction.NONE) micro = MicroAction.NONE
        }
        updateIntentGaze(now)
        updateMicro(now)
    }

    // ---------------- 内部 ----------------

    private fun clearModifiers() {
        squint = 0f
        openWide = 0f
        tremble = 0f
        oneEyeBig = 0f
        oneEyeSide = -1
        crossEyes = 0f
        gazeScale = 1f
        poseTilt = 0f
        microGazeX = 0f
        microGazeY = 0f
        glanceX = 0f
    }

    private fun pickIntent(): GazeIntent {
        val r = rnd.nextFloat()
        return when {
            r < 0.26f -> GazeIntent.OBSERVE_LEFT
            r < 0.50f -> GazeIntent.OBSERVE_RIGHT
            r < 0.66f -> GazeIntent.OBSERVE_AROUND
            r < 0.80f -> GazeIntent.NOTICE
            r < 0.91f -> GazeIntent.THINK
            else -> GazeIntent.DAZE
        }
    }

    private fun startIntent(it: GazeIntent, now: Long) {
        intent = it
        stepCount = 0
        stepIndex = 0
        stepAt = now
        stepBlinkDone = false
        fun add(x: Float, y: Float, holdMs: Long, blink: Boolean = false, open: Float = 0f, tilt: Float = 0f) {
            if (stepCount >= stepX.size) return
            stepX[stepCount] = x
            stepY[stepCount] = y
            stepHold[stepCount] = holdMs
            stepBlink[stepCount] = blink
            stepOpen[stepCount] = open
            stepTilt[stepCount] = tilt
            stepCount++
        }
        when (it) {
            // 观察左边：快速看左 → 停留 → 轻微调整 → 眨眼 → 回中心
            GazeIntent.OBSERVE_LEFT -> {
                add(-0.86f, 0.00f, 620L, open = 0.05f)
                add(-0.74f, -0.06f, 900L)
                add(-0.80f, 0.03f, 560L, blink = true)
                add(0f, 0f, 420L)
            }
            GazeIntent.OBSERVE_RIGHT -> {
                add(0.86f, 0.00f, 620L, open = 0.05f)
                add(0.72f, -0.05f, 880L)
                add(0.80f, 0.04f, 540L, blink = true)
                add(0f, 0f, 420L)
            }
            // 观察周围：左 → 中 → 右 → 回自然
            GazeIntent.OBSERVE_AROUND -> {
                add(-0.82f, 0.02f, 760L)
                add(0f, 0f, 420L, blink = true)
                add(0.82f, 0.02f, 760L)
                add(0.10f, -0.04f, 380L)
                add(0f, 0f, 300L)
            }
            // 发现新东西：快速转移 → 轻微睁大 → 停留 → 好奇结束
            GazeIntent.NOTICE -> {
                add(0.42f, -0.28f, 480L, open = 0.16f, tilt = 1.4f)
                add(0.48f, -0.24f, 820L, open = 0.12f, tilt = 1.0f)
                add(0.38f, -0.30f, 520L, blink = true, open = 0.06f)
                add(0f, 0f, 380L)
            }
            // 思考：视线微上 → 保持 → 轻微眯眼 → 回中心
            GazeIntent.THINK -> {
                add(0.24f, -0.52f, 900L)
                add(0.30f, -0.46f, 1100L)
                add(0.18f, -0.38f, 700L, blink = true)
                add(0f, 0f, 420L)
            }
            // 发呆：长时间注视 → 缓慢眨眼 → 微小视线变化
            GazeIntent.DAZE -> {
                add(0.06f, 0.14f, 2400L)
                add(0.02f, 0.10f, 1600L, blink = true)
                add(-0.04f, 0.16f, 1400L)
                add(0f, 0f, 400L)
            }
            GazeIntent.NONE -> Unit
        }
    }

    private fun advanceIntent(now: Long) {
        if (stepCount == 0) {
            intent = GazeIntent.NONE
            return
        }
        if (now - stepAt < stepHold[stepIndex]) return
        // 进入下一步；序列结束后进入安静期
        val next = stepIndex + 1
        if (next >= stepCount) {
            intent = GazeIntent.NONE
            stepCount = 0
            stepIndex = 0
            // 安静期：6~15 秒（受频率倍率影响），期间保持稳定注视
            val quiet = ((7000L + rnd.nextInt(8000)) / rate).toLong()
            nextIntentAt = now + quiet.coerceIn(3500L, 30000L)
            return
        }
        stepIndex = next
        stepAt = now
        stepBlinkDone = false
        if (stepBlink[next]) {
            blinkRequest = BlinkType.NORMAL
            stepBlinkDone = true
        }
    }

    private fun updateIntentGaze(now: Long) {
        if (intent == GazeIntent.NONE || stepCount == 0) {
            // 没有意图时缓慢回到自然正前方（不来回漂浮）
            targetX += (0f - targetX) * 0.06f
            targetY += (0f - targetY) * 0.06f
            return
        }
        val x = stepX[stepIndex]
        val y = stepY[stepIndex]
        // 目标值用指数逼近，视线弹簧负责真正的加减速与过冲
        targetX += (x - targetX) * 0.22f
        targetY += (y - targetY) * 0.22f
        // 步骤中段请求一次眨眼（自然收尾），每步只请求一次，避免逐帧刷眨眼
        if (stepBlink[stepIndex] && !stepBlinkDone && now - stepAt > stepHold[stepIndex] * 0.55) {
            blinkRequest = BlinkType.NORMAL
            stepBlinkDone = true
        }
    }

    private fun startMicro(now: Long) {
        // 过滤冷却中的动作
        val candidates = MicroAction.entries.filter { it != MicroAction.NONE && now >= cooldownUntil[it.ordinal] }
        if (candidates.isEmpty()) {
            nextActionAt = now + 6000L
            return
        }
        val action = candidates[rnd.nextInt(candidates.size)]
        playMicro(action, now)
        cooldownUntil[action.ordinal] = now + (action.cooldownMs / rate).toLong()
        // 全局最小间隔 5~13 秒，避免动作密集
        nextActionAt = now + ((5000L + rnd.nextInt(8000)) / rate).toLong()
    }

    private fun updateMicro(now: Long) {
        // 每帧先清掉上一帧的输出
        squint = 0f
        openWide = 0f
        tremble = 0f
        oneEyeBig = 0f
        oneEyeSide = -1
        crossEyes = 0f
        poseTilt = 0f
        microGazeX = 0f
        microGazeY = 0f

        if (intent != GazeIntent.NONE && stepCount > 0) {
            openWide = stepOpen[stepIndex]
            poseTilt = stepTilt[stepIndex]
        }
        if (micro == MicroAction.NONE) return

        val elapsed = now - microAt
        // RELAX_BLINK 本身没有形态包络，只需占位一小段时间后释放，避免一直挂在激活态
        val liveMs = if (micro == MicroAction.RELAX_BLINK) 900L else microDur
        if (elapsed >= liveMs) {
            micro = MicroAction.NONE
            return
        }
        // 包络：0→1 快速起势，保持，末尾平滑回落
        val e = when {
            micro == MicroAction.RELAX_BLINK -> 1f
            microDur <= 0L -> 1f
            else -> {
                val p = elapsed.toFloat() / microDur
                when {
                    p < 0.18f -> Easing.easeOutQuad(p / 0.18f)
                    p > 0.72f -> 1f - Easing.smoothStep((p - 0.72f) / 0.28f)
                    else -> 1f
                }
            }
        }
        when (micro) {
            MicroAction.NONE -> Unit
            MicroAction.IDEA -> {
                openWide = 0.15f * e
            }
            MicroAction.BORED_SQUINT -> {
                squint = 0.20f * e
                microGazeY = 0.10f * e
            }
            MicroAction.GLANCE_SIDE -> {
                microGazeX = glanceX * e
                openWide = 0.04f * e
            }
            MicroAction.CROSS_EYES -> {
                crossEyes = 0.030f * e
                squint = 0.05f * e
            }
            MicroAction.ONE_EYE_BIG -> {
                oneEyeBig = 0.16f * e
                oneEyeSide = if (rnd.nextFloat() < 0.5f) 0 else 1
            }
            MicroAction.STRUGGLE_OPEN -> {
                squint = 0.24f * e
                tremble = 0.55f * e
                openWide = -0.02f * e
            }
            MicroAction.DOZE_WAKE -> {
                // 先沉下去再突然清醒：用分段包络
                val p = elapsed.toFloat() / microDur.coerceAtLeast(1L)
                if (p < 0.45f) {
                    squint = 0.34f * Easing.smoothStep(p / 0.45f)
                } else {
                    val k = Easing.easeOutBack((p - 0.45f) / 0.35f).coerceIn(0f, 1.25f)
                    squint = 0.34f * (1f - k).coerceAtLeast(0f)
                    openWide = 0.14f * k
                }
            }
            MicroAction.FOCUS_USER -> {
                microGazeY = -0.04f * e
                squint = 0.06f * e
                openWide = 0.05f * e
            }
            MicroAction.RELAX_BLINK -> {
                // 只请求一次慢眨眼
            }
        }
    }

    /** 距离下一次需要推进的时刻（毫秒）；没有任何待处理事件时返回 5000。 */
    fun nextEventDelayMs(now: Long): Long {
        var best = Long.MAX_VALUE
        if (intent != GazeIntent.NONE && stepCount > 0) {
            best = stepAt + stepHold[stepIndex] - now
        } else if (nextIntentAt > now) {
            best = nextIntentAt - now
        }
        if (micro == MicroAction.NONE) {
            if (nextActionAt > now) best = minOf(best, nextActionAt - now)
        } else {
            val liveMs = if (micro == MicroAction.RELAX_BLINK) 900L else microDur
            best = minOf(best, microAt + liveMs - now)
        }
        return if (best == Long.MAX_VALUE) 5000L else best.coerceAtLeast(16L)
    }
}
