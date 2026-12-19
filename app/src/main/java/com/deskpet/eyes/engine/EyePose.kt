package com.deskpet.eyes.engine

/** 单只眼睛的瞬时形态（复用对象，逐帧写入，不产生垃圾）。 */
class EyePose {
    var lidTop = 0f
    var lidBot = 0f
    var wMul = 1f
    var hMul = 1f
    var domeAdd = 0f
    var tilt = 0f
    var dx = 0f
    var dy = 0f
    var bright = 1f
    var alpha = 1f

    /** 上眼睑左右非对称倾斜：正值右高左低（用于难过 / 生气 / 疑惑的内侧压眉感） */
    var lidSkew = 0f

    fun set(other: EyePose) {
        lidTop = other.lidTop
        lidBot = other.lidBot
        wMul = other.wMul
        hMul = other.hMul
        domeAdd = other.domeAdd
        tilt = other.tilt
        dx = other.dx
        dy = other.dy
        bright = other.bright
        alpha = other.alpha
        lidSkew = other.lidSkew
    }

    fun reset() {
        lidTop = 0f
        lidBot = 0f
        wMul = 1f
        hMul = 1f
        domeAdd = 0f
        tilt = 0f
        dx = 0f
        dy = 0f
        bright = 1f
        alpha = 1f
        lidSkew = 0f
    }

    fun lerp(a: EyePose, b: EyePose, t: Float) {
        lidTop = a.lidTop + (b.lidTop - a.lidTop) * t
        lidBot = a.lidBot + (b.lidBot - a.lidBot) * t
        wMul = a.wMul + (b.wMul - a.wMul) * t
        hMul = a.hMul + (b.hMul - a.hMul) * t
        domeAdd = a.domeAdd + (b.domeAdd - a.domeAdd) * t
        tilt = a.tilt + (b.tilt - a.tilt) * t
        dx = a.dx + (b.dx - a.dx) * t
        dy = a.dy + (b.dy - a.dy) * t
        bright = a.bright + (b.bright - a.bright) * t
        alpha = a.alpha + (b.alpha - a.alpha) * t
        lidSkew = a.lidSkew + (b.lidSkew - a.lidSkew) * t
    }
}

/** 缓动函数集合。 */
object Easing {
    fun easeInQuad(t: Float): Float = t * t

    fun easeOutQuad(t: Float): Float = 1f - (1f - t) * (1f - t)

    fun easeOutCubic(t: Float): Float {
        val p = 1f - t
        return 1f - p * p * p
    }

    fun easeInOutCubic(t: Float): Float =
        if (t < 0.5f) 4f * t * t * t else 1f - (-2f * t + 2f).let { it * it * it } / 2f

    fun easeOutBack(t: Float): Float {
        val c1 = 1.70158f
        val c3 = c1 + 1f
        val p = t - 1f
        return 1f + c3 * p * p * p + c1 * p * p
    }

    fun smoothStep(t: Float): Float {
        val x = t.coerceIn(0f, 1f)
        return x * x * (3f - 2f * x)
    }
}

/** 行为状态：区分待机、交互、睡眠三种运行模式。 */
enum class BehaviorState { IDLE, ENGAGED, SLEEPING }

/** 语音对话的视觉状态（Phase 2 六态，用于眼部联动）。 */
enum class VoiceVisualState {
    NONE, CONNECTING, LISTENING, THINKING, SPEAKING, ERROR;

    companion object {
        fun from(value: String?): VoiceVisualState {
            val v = value?.trim() ?: return NONE
            return entries.firstOrNull { it.name.equals(v, true) } ?: NONE
        }
    }
}
