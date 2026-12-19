package com.deskpet.eyes.engine

/** 八种基础表情。 */
enum class Emotion(val id: String, val label: String) {
    NEUTRAL("neutral", "自然"),
    HAPPY("happy", "开心"),
    CURIOUS("curious", "好奇"),
    CONFUSED("confused", "疑惑"),
    SURPRISED("surprised", "惊讶"),
    SAD("sad", "难过"),
    SLEEPY("sleepy", "困倦"),
    SLEEPING("sleeping", "睡眠");

    companion object {
        fun from(value: String): Emotion =
            entries.firstOrNull { it.id.equals(value.trim(), ignoreCase = true) } ?: NEUTRAL
    }
}

/**
 * 表情控制器：把表情翻译成一组眼睛形态目标值（轮廓 / 眼睑 / 大小 / 角度 / 亮度），
 * 并用缓动在「进入 -> 保持 -> 退出」之间平滑过渡。表情与行为引擎解耦。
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
        enterMs = 240f / this.animSpeed
        holdUntil = if (holdMs > 0L) now + holdMs else 0L
    }

    fun update(now: Long, dtMs: Float) {
        if (progress < 1f) {
            progress = (progress + dtMs / enterMs).coerceAtMost(1f)
        }
        val p = Easing.easeInOutCubic(progress)
        outL.lerp(fromL, targetL, p)
        outR.lerp(fromR, targetR, p)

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
    }

    private fun buildTarget(e: Emotion, k: Float) {
        targetL.reset()
        targetR.reset()
        gazeBiasX = 0f
        gazeBiasY = 0f
        speedMul = 1f

        when (e) {
            Emotion.NEUTRAL -> Unit

            // 上下眼睑同时收拢、上缘拱起 => 弯弯的笑眼（保留约 45% 高度，避免细成一条线）
            Emotion.HAPPY -> {
                targetL.lidTop = 0.32f * k
                targetL.lidBot = 0.23f * k
                targetL.hMul = 1f - 0.03f * k
                targetL.wMul = 1f + 0.02f * k
                targetL.domeAdd = 0.30f * k
                targetL.tilt = 2.6f * k
                targetL.bright = 1f + 0.08f * k
                targetR.set(targetL)
                targetR.tilt = -2.6f * k
                gazeBiasY = -0.12f * k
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

            // 外侧下垂 + 视线向下 => 难过
            Emotion.SAD -> {
                targetL.lidTop = 0.20f * k
                targetL.lidBot = 0.10f * k
                targetL.hMul = 1f - 0.02f * k
                targetL.tilt = -3.2f * k
                targetL.domeAdd = 0.08f * k
                targetL.bright = 1f - 0.06f * k
                targetR.set(targetL)
                targetR.tilt = 3.2f * k
                gazeBiasY = 0.32f * k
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
        }
    }

    fun applyAnimSpeed(animSpeed: Float) {
        this.animSpeed = animSpeed.coerceAtLeast(0.2f)
    }

    /** 距离下一次必须推进的时刻（保持时长到期）；无事件返回 Long.MAX_VALUE。 */
    fun nextEventDelayMs(now: Long): Long =
        if (holdUntil > now) holdUntil - now else Long.MAX_VALUE
}
