package com.deskpet.eyes.engine

import kotlin.math.sin

/** 十六种表情（Phase 1.5：14 种；Phase 1.6 新增 感动 / 撒娇）。 */
enum class Emotion(val id: String, val label: String) {
    NEUTRAL("neutral", "自然"),
    HAPPY("happy", "开心"),
    CURIOUS("curious", "好奇"),
    CONFUSED("confused", "疑惑"),
    SURPRISED("surprised", "惊讶"),
    SAD("sad", "难过"),
    SLEEPY("sleepy", "困倦"),
    SLEEPING("sleeping", "睡眠"),
    EXCITED("excited", "兴奋"),
    SHY("shy", "害羞"),
    CONCERNED("concerned", "关心"),
    ANGRY("angry", "生气"),
    PLAYFUL("playful", "调皮"),
    RELAXED("relaxed", "放松"),
    TOUCHED("touched", "感动"),
    DOTING("doting", "撒娇");

    companion object {
        fun from(value: String): Emotion =
            entries.firstOrNull { it.id.equals(value.trim(), ignoreCase = true) } ?: NEUTRAL
    }
}

/** 表情自带的微动态类型。 */
private enum class DynKind { NONE, BOUNCE, TREMBLE, BREATHE, SIGH }

/**
 * 表情控制器：把表情翻译成一组眼睛形态目标值（轮廓 / 眼睑 / 大小 / 角度 / 亮度 / 非对称），
 * 用缓动在「进入 -> 保持 -> 退出」之间平滑过渡，并叠加极轻微的持续微动态（呼吸 / 轻弹）。
 * 表情与行为引擎解耦：行为只提供目标视线与修饰量，由引擎统一合成，避免互相覆盖跳变。
 */
class ExpressionController {
    var current = Emotion.NEUTRAL
        private set
    var intensity = 1f
        private set

    /** 表情自带的视线倾向（-1..1），由引擎叠加到待机视线之上 */
    var gazeBiasX = 0f
        private set
    var gazeBiasY = 0f
        private set

    /** 表情节奏倍率（困倦更慢） */
    var speedMul = 1f
        private set

    private val fromL = EyePose()
    private val fromR = EyePose()
    private val targetL = EyePose()
    private val targetR = EyePose()
    private val outL = EyePose()
    private val outR = EyePose()

    private var progress = 1f
    private var enterMs = 240f
    private var holdUntil = 0L
    private var animSpeed = 1f

    private var dynKind = DynKind.NONE
    private var dynTime = 0f
    private var dynAmp = 1f

    fun pose(side: Int): EyePose = if (side == 0) outL else outR

    val isTransitioning: Boolean
        get() = progress < 1f

    val isSettled: Boolean
        get() = progress >= 1f && current == Emotion.NEUTRAL && holdUntil == 0L

    /**
     * @param ki 强度 0..1
     * @param holdMs 保持时长（0 表示一直保持到下一次指令）
     */
    fun setEmotion(emotion: Emotion, ki: Float, holdMs: Long, now: Long, animSpeed: Float) {
        this.animSpeed = animSpeed.coerceAtLeast(0.2f)
        fromL.set(outL)
        fromR.set(outR)
        current = emotion
        intensity = ki.coerceIn(0f, 1f)
        buildTarget(emotion, intensity)
        progress = 0f
        // 进入速度按表情区分：兴奋/惊讶更快，害羞/难过更慢
        val base = when (emotion) {
            Emotion.SURPRISED, Emotion.EXCITED -> 170f
            Emotion.SHY, Emotion.SAD, Emotion.CONCERNED, Emotion.RELAXED -> 360f
            else -> 240f
        }
        enterMs = base / this.animSpeed
        holdUntil = if (holdMs > 0L) now + holdMs else 0L
        dynTime = 0f
    }

    fun update(now: Long, dtMs: Float) {
        if (progress < 1f) {
            progress = (progress + dtMs / enterMs).coerceAtMost(1f)
        }
        val p = Easing.easeInOutCubic(progress)
        outL.lerp(fromL, targetL, p)
        outR.lerp(fromR, targetR, p)
        dynTime += dtMs / 1000f
        applyDynamics()

        if (holdUntil > 0L && now >= holdUntil) {
            holdUntil = 0L
            if (current != Emotion.NEUTRAL) {
                fromL.set(outL)
                fromR.set(outR)
                current = Emotion.NEUTRAL
                intensity = 1f
                buildTarget(Emotion.NEUTRAL, 1f)
                progress = 0f
                enterMs = 300f / animSpeed
            }
        }
    }

    /** 极轻微持续动态：让表情「活着」，但不产生机械抖动。 */
    private fun applyDynamics() {
        if (dynKind == DynKind.NONE) return
        val t = dynTime
        when (dynKind) {
            DynKind.BOUNCE -> {
                val v = sin(t * 2f * Math.PI.toFloat() / 0.62f)
                outL.dy += v * 0.012f * dynAmp
                outR.dy += v * 0.012f * dynAmp
            }
            DynKind.TREMBLE -> {
                val v = sin(t * 2f * Math.PI.toFloat() / 0.11f)
                outL.lidTop += v * 0.006f * dynAmp
                outR.lidTop += v * 0.006f * dynAmp
            }
            DynKind.BREATHE -> {
                val v = sin(t * 2f * Math.PI.toFloat() / 3.4f)
                outL.hMul *= 1f + v * 0.008f * dynAmp
                outR.hMul *= 1f + v * 0.008f * dynAmp
            }
            DynKind.SIGH -> {
                val v = sin(t * 2f * Math.PI.toFloat() / 4.2f)
                outL.lidTop += (v * 0.5f + 0.5f) * 0.012f * dynAmp
                outR.lidTop += (v * 0.5f + 0.5f) * 0.012f * dynAmp
            }
            DynKind.NONE -> Unit
        }
    }

    fun snapToNeutral() {
        current = Emotion.NEUTRAL
        intensity = 1f
        fromL.reset()
        fromR.reset()
        targetL.reset()
        targetR.reset()
        outL.reset()
        outR.reset()
        gazeBiasX = 0f
        gazeBiasY = 0f
        speedMul = 1f
        progress = 1f
        holdUntil = 0L
        dynKind = DynKind.NONE
        dynTime = 0f
    }

    private fun buildTarget(e: Emotion, k: Float) {
        targetL.reset()
        targetR.reset()
        gazeBiasX = 0f
        gazeBiasY = 0f
        speedMul = 1f
        dynKind = DynKind.NONE
        dynAmp = k

        when (e) {
            Emotion.NEUTRAL -> {
                dynKind = DynKind.BREATHE
                dynAmp = 0.35f * k
            }

            // 上下眼睑同时收拢、上缘强拱起 => 弯弯的月牙笑眼（保留约 56% 高度，避免细成一条线）
            Emotion.HAPPY -> {
                targetL.lidTop = 0.26f * k
                targetL.lidBot = 0.18f * k
                targetL.hMul = 0.97f
                targetL.wMul = 1f + 0.03f * k
                targetL.domeAdd = 0.50f * k
                targetL.tilt = 2.6f * k
                targetL.bright = 1f + 0.09f * k
                targetL.lidSkew = 0.08f * k
                targetR.set(targetL)
                targetR.tilt = -2.6f * k
                targetR.lidSkew = -0.08f * k
                gazeBiasY = -0.12f * k
                dynKind = DynKind.BOUNCE
            }

            // 右眼略大 + 上扬视线 => 好奇
            Emotion.CURIOUS -> {
                targetL.lidTop = 0.02f * k
                targetL.hMul = 1f + 0.03f * k
                targetL.tilt = 1.5f * k
                targetL.domeAdd = 0.10f * k
                targetR.hMul = 1f + 0.12f * k
                targetR.wMul = 1f + 0.03f * k
                targetR.tilt = -1.5f * k
                targetR.domeAdd = 0.10f * k
                targetR.bright = 1f + 0.05f * k
                gazeBiasX = 0.35f * k
                gazeBiasY = -0.42f * k
            }

            // 一眼压低、一眼放松且同向倾斜 => 疑惑
            Emotion.CONFUSED -> {
                targetL.lidTop = 0.05f * k
                targetL.lidBot = 0.03f * k
                targetL.tilt = 5.0f * k
                targetL.domeAdd = 0.12f * k
                targetR.lidTop = 0.30f * k
                targetR.lidBot = 0.08f * k
                targetR.hMul = 1f - 0.02f * k
                targetR.tilt = 2.0f * k
                targetR.domeAdd = 0.12f * k
                gazeBiasX = 0.20f * k
                gazeBiasY = -0.30f * k
            }

            // 放大 + 更接近圆形 => 惊讶
            Emotion.SURPRISED -> {
                targetL.hMul = 1f + 0.20f * k
                targetL.wMul = 1f + 0.06f * k
                targetL.domeAdd = -0.10f * k
                targetL.bright = 1f + 0.14f * k
                targetR.set(targetL)
                gazeBiasY = -0.10f * k
            }

            // 上眼睑向内侧倾斜 + 视线向下 + 变暗变慢 => 难过
            Emotion.SAD -> {
                targetL.lidTop = 0.22f * k
                targetL.lidBot = 0.08f * k
                targetL.wMul = 1f - 0.03f * k
                targetL.lidSkew = 0.19f * k
                targetL.domeAdd = 0.10f * k
                targetL.bright = 1f - 0.08f * k
                targetR.set(targetL)
                targetR.lidSkew = -0.19f * k
                gazeBiasY = 0.36f * k
                speedMul = 0.85f
                dynKind = DynKind.SIGH
            }

            // 上眼睑沉重下垂 + 视线下沉 + 节奏变慢
            Emotion.SLEEPY -> {
                targetL.lidTop = 0.40f * k
                targetL.lidBot = 0.12f * k
                targetL.hMul = 0.99f
                targetL.bright = 1f - 0.15f * k
                targetR.set(targetL)
                gazeBiasX = 0.05f * k
                gazeBiasY = 0.30f * k
                speedMul = 0.75f
            }

            // 接近闭合的一线弧度 + 变暗
            Emotion.SLEEPING -> {
                targetL.lidTop = 0.80f * k
                targetL.lidBot = 0.70f * k
                targetL.hMul = 0.98f
                targetL.domeAdd = 0.15f * k
                targetL.bright = 1f - 0.45f * k
                targetL.alpha = 1f - 0.15f * k
                targetR.set(targetL)
                gazeBiasY = 0.12f * k
                speedMul = 0.6f
            }

            // 兴奋：睁大 + 更亮 + 明显向上轻弹
            Emotion.EXCITED -> {
                targetL.hMul = 1f + 0.10f * k
                targetL.wMul = 1f + 0.04f * k
                targetL.domeAdd = -0.04f * k
                targetL.bright = 1f + 0.16f * k
                targetL.lidTop = -0.03f * k
                targetR.set(targetL)
                gazeBiasY = -0.18f * k
                dynKind = DynKind.BOUNCE
                dynAmp = 1.8f * k
            }

            // 害羞：视线向下躲闪 + 眼睛明显收缩 + 内侧眼睑抬起
            Emotion.SHY -> {
                targetL.lidTop = 0.24f * k
                targetL.lidBot = 0.09f * k
                targetL.wMul = 1f - 0.07f * k
                targetL.hMul = 1f - 0.05f * k
                targetL.lidSkew = 0.13f * k
                targetL.bright = 1f - 0.05f * k
                targetR.set(targetL)
                targetR.lidSkew = -0.13f * k
                gazeBiasX = -0.34f * k
                gazeBiasY = 0.40f * k
                speedMul = 0.9f
            }

            // 关心：上眼睑内侧明显抬起、左右不对称、视线柔和向下、动作放慢
            Emotion.CONCERNED -> {
                targetL.lidTop = 0.09f * k
                targetL.lidBot = 0.03f * k
                targetL.lidSkew = 0.24f * k
                targetL.domeAdd = 0.12f * k
                targetR.lidTop = 0.17f * k
                targetR.lidBot = 0.04f * k
                targetR.lidSkew = -0.20f * k
                targetR.domeAdd = 0.12f * k
                targetR.hMul = 0.99f
                gazeBiasY = 0.14f * k
                speedMul = 0.9f
                dynKind = DynKind.SIGH
            }

            // 生气：上眼睑内侧强烈压低 + 轻微颤动 + 亮度略升
            Emotion.ANGRY -> {
                targetL.lidTop = 0.31f * k
                targetL.lidBot = 0.04f * k
                targetL.lidSkew = -0.26f * k
                targetL.domeAdd = 0.14f * k
                targetL.bright = 1f + 0.08f * k
                targetL.wMul = 1f - 0.04f * k
                targetR.set(targetL)
                targetR.lidSkew = 0.26f * k
                gazeBiasY = 0.04f * k
                dynKind = DynKind.TREMBLE
            }

            // 调皮：一眼眯起（眨眼式）+ 倾斜 + 视线偏向一侧
            Emotion.PLAYFUL -> {
                targetL.lidTop = 0.02f * k
                targetL.tilt = 2.2f * k
                targetL.domeAdd = 0.12f * k
                targetR.lidTop = 0.42f * k
                targetR.lidBot = 0.16f * k
                targetR.tilt = -3.0f * k
                targetR.domeAdd = 0.28f * k
                targetR.wMul = 0.97f
                gazeBiasX = 0.30f * k
                gazeBiasY = -0.16f * k
                dynKind = DynKind.BOUNCE
                dynAmp = 0.7f * k
            }

            // 放松：眼睑轻垂、整体柔和、呼吸更明显
            Emotion.RELAXED -> {
                targetL.lidTop = 0.13f * k
                targetL.lidBot = 0.05f * k
                targetL.bright = 1f - 0.05f * k
                targetL.domeAdd = 0.14f * k
                targetR.set(targetL)
                gazeBiasY = 0.10f * k
                speedMul = 0.95f
                dynKind = DynKind.BREATHE
                dynAmp = 0.9f * k
            }

            // 感动：柔和弯眼 + 下眼睑略抬（含泪感）+ 视线轻轻下垂
            Emotion.TOUCHED -> {
                targetL.lidTop = 0.20f * k
                targetL.lidBot = 0.16f * k
                targetL.domeAdd = 0.34f * k
                targetL.bright = 1f + 0.05f * k
                targetL.lidSkew = 0.06f * k
                targetR.set(targetL)
                targetR.lidSkew = -0.06f * k
                gazeBiasY = 0.16f * k
                speedMul = 0.8f
                dynKind = DynKind.SIGH
            }

            // 撒娇：眼睛略放大、上眼睑轻抬、视线偏上、轻微左右摇摆
            Emotion.DOTING -> {
                targetL.lidTop = -0.05f * k
                targetL.hMul = 1f + 0.04f * k
                targetL.tilt = 2.0f * k
                targetL.bright = 1f + 0.07f * k
                targetR.set(targetL)
                targetR.tilt = -2.0f * k
                gazeBiasX = 0.16f * k
                gazeBiasY = -0.18f * k
                dynKind = DynKind.BOUNCE
                dynAmp = 0.5f * k
            }
        }
    }

    fun applyAnimSpeed(animSpeed: Float) {
        this.animSpeed = animSpeed.coerceAtLeast(0.2f)
    }

    /** 距离下一次必须推进的时刻（保持时长到期）；无事件返回 Long.MAX_VALUE。 */
    fun nextEventDelayMs(now: Long): Long =
        if (holdUntil > now) holdUntil - now else Long.MAX_VALUE
}
