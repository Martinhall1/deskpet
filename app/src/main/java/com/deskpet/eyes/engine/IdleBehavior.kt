package com.deskpet.eyes.engine

import java.util.Random
import kotlin.math.exp
import kotlin.math.sin

/**
 * 待机生命感：自然眨眼、自然观察（随机扫视 + 停留）、细微不对称微动作。
 *
 * 所有时间都基于真实经过时间（毫秒时间戳），不依赖固定帧数；
 * 随机量全部来自 Random，避免固定周期与机械重复。
 */
class IdleBehavior {
    private val rnd = Random()

    var blinkMinSec = 2.5f
    var blinkMaxSec = 7f

    private val blinkStart = LongArray(2) { -1L }
    private var blinkCloseMs = 80L
    private var blinkHoldMs = 26L
    private var blinkOpenMs = 140L
    private var nextBlinkAt = 0L
    private var doubleAt = -1L

    var blinkCount = 0
        private set

    private var nextSaccadeAt = 0L
    private var gazeHoldUntil = 0L
    var gazeTargetX = 0f
        private set
    var gazeTargetY = 0f
        private set

    private var nextMicroAt = 0L
    private val microAmp = FloatArray(2)
    private val microPhase = FloatArray(2)
    private val microType = IntArray(2) { -1 }

    /** 每帧输出，供引擎合成最终形态 */
    val blink = FloatArray(2)
    val microDx = FloatArray(2)
    val microLid = FloatArray(2)
    val microHMul = FloatArray(2) { 1f }
    val microBright = FloatArray(2) { 1f }

    private val twoPi = (Math.PI * 2).toFloat()

    fun reset(now: Long) {
        blinkStart[0] = -1L
        blinkStart[1] = -1L
        doubleAt = -1L
        blinkCount = 0
        nextBlinkAt = now + 1600L + rnd.nextInt(1400)
        nextSaccadeAt = now + 2400L + rnd.nextInt(2200)
        gazeHoldUntil = 0L
        gazeTargetX = 0f
        gazeTargetY = 0f
        nextMicroAt = now + 1800L + rnd.nextInt(1600)
        for (i in 0..1) {
            blink[i] = 0f
            microAmp[i] = 0f
            microPhase[i] = 0f
            microType[i] = -1
        }
        resetMicroOutputs()
    }

    /** 触发一次眨眼（10% 概率自动连眨）。 */
    fun triggerBlink(now: Long, allowDouble: Boolean) {
        blinkCloseMs = 60L + rnd.nextInt(41)     // 60~100ms
        blinkHoldMs = 18L + rnd.nextInt(21)      // 18~38ms
        blinkOpenMs = 100L + rnd.nextInt(81)     // 100~180ms
        blinkStart[0] = now
        blinkStart[1] = now + rnd.nextInt(26)    // 左右眼轻微时间差
        blinkCount++
        if (allowDouble && rnd.nextFloat() < 0.10f) {
            doubleAt = now + blinkCloseMs + blinkHoldMs + blinkOpenMs + 120L + rnd.nextInt(120)
        }
    }

    /** 单眼眨眼。 */
    fun triggerWink(now: Long, side: Int) {
        blinkCloseMs = 70L + rnd.nextInt(31)
        blinkHoldMs = 60L + rnd.nextInt(60)
        blinkOpenMs = 110L + rnd.nextInt(61)
        blinkStart[side.coerceIn(0, 1)] = now
        blinkCount++
    }

    val isBlinkActive: Boolean
        get() = blinkStart[0] >= 0L || blinkStart[1] >= 0L

    fun update(now: Long, dt: Float, suppressed: Boolean) {
        updateBlink(now)
        if (doubleAt > 0L && now >= doubleAt) {
            doubleAt = -1L
            triggerBlink(now, false)
        }
        if (!suppressed && now >= nextBlinkAt) {
            triggerBlink(now, true)
            nextBlinkAt = now + nextBlinkIntervalMs()
        }
        if (!suppressed && now >= nextSaccadeAt) {
            // 不是每次都要动：约 62% 概率换一个观察方向，其余保持原地，避免东张西望
            if (rnd.nextFloat() < 0.62f) pickGaze()
            gazeHoldUntil = now + 1000L + rnd.nextInt(4001)      // 停留 1~5s
            nextSaccadeAt = gazeHoldUntil + 1200L + rnd.nextInt(3600)
        }
        if (!suppressed && now >= nextMicroAt) {
            spawnMicro(now)
            nextMicroAt = now + 1300L + rnd.nextInt(2300)
        }
        updateMicro(dt)
    }

    private fun nextBlinkIntervalMs(): Long {
        val lo = blinkMinSec.coerceAtLeast(0.5f)
        val hi = blinkMaxSec.coerceAtLeast(lo + 0.2f)
        return ((lo + rnd.nextFloat() * (hi - lo)) * 1000f).toLong()
    }

    private fun updateBlink(now: Long) {
        val total = blinkCloseMs + blinkHoldMs + blinkOpenMs
        for (i in 0..1) {
            val s = blinkStart[i]
            if (s < 0L) {
                blink[i] = 0f
                continue
            }
            val t = now - s
            blink[i] = when {
                t <= 0L -> 0f
                t < blinkCloseMs -> Easing.easeInQuad(t.toFloat() / blinkCloseMs)
                t < blinkCloseMs + blinkHoldMs -> 1f
                t < total -> 1f - Easing.easeOutCubic(
                    (t - blinkCloseMs - blinkHoldMs).toFloat() / blinkOpenMs
                )
                else -> 0f
            }
            if (t >= total) blinkStart[i] = -1L
        }
    }

    private fun pickGaze() {
        val r = rnd.nextFloat()
        when {
            r < 0.34f -> { gazeTargetX = 0f; gazeTargetY = 0f }              // 回到正中
            r < 0.47f -> { gazeTargetX = -0.85f; gazeTargetY = 0.04f }        // 左
            r < 0.60f -> { gazeTargetX = 0.85f; gazeTargetY = 0.04f }         // 右
            r < 0.72f -> { gazeTargetX = 0.06f; gazeTargetY = -0.68f }        // 上
            r < 0.82f -> { gazeTargetX = -0.06f; gazeTargetY = 0.62f }        // 下
            r < 0.91f -> { gazeTargetX = 0.55f; gazeTargetY = -0.38f }        // 右上
            else -> { gazeTargetX = -0.55f; gazeTargetY = -0.34f }            // 左上
        }
    }

    private fun spawnMicro(now: Long) {
        val eye = if (rnd.nextFloat() < 0.6f) rnd.nextInt(2) else -1
        val type = rnd.nextInt(4)
        val amp = 0.45f + rnd.nextFloat() * 0.55f
        if (eye < 0) {
            for (i in 0..1) {
                microAmp[i] = amp * 0.62f
                microPhase[i] = rnd.nextFloat() * twoPi
                microType[i] = type
            }
        } else {
            microAmp[eye] = amp
            microPhase[eye] = rnd.nextFloat() * twoPi
            microType[eye] = type
        }
    }

    private fun updateMicro(dt: Float) {
        val decay = exp(-dt / 0.55f)
        for (i in 0..1) {
            if (microType[i] < 0) continue
            if (microAmp[i] > 0.002f) {
                microAmp[i] *= decay
                microPhase[i] += dt * twoPi * 1.15f
                val v = sin(microPhase[i]) * microAmp[i]
                when (microType[i]) {
                    0 -> microHMul[i] = 1f + 0.016f * v
                    1 -> microLid[i] = 0.026f * v.coerceAtLeast(0f)
                    2 -> microDx[i] = 0.020f * v
                    else -> microBright[i] = 1f + 0.05f * v
                }
            } else {
                microType[i] = -1
                microAmp[i] = 0f
                microDx[i] = 0f
                microLid[i] = 0f
                microHMul[i] = 1f
                microBright[i] = 1f
            }
        }
    }

    private fun resetMicroOutputs() {
        for (i in 0..1) {
            microDx[i] = 0f
            microLid[i] = 0f
            microHMul[i] = 1f
            microBright[i] = 1f
        }
    }

    /** 距离下一次必然需要绘制的时刻（毫秒），用于停帧后按时唤醒。 */
    fun nextEventDelayMs(now: Long): Long {
        val blinkRemain = if (isBlinkActive) {
            val total = blinkCloseMs + blinkHoldMs + blinkOpenMs
            var min = Long.MAX_VALUE
            for (i in 0..1) {
                val s = blinkStart[i]
                if (s >= 0L) min = minOf(min, (s + total) - now)
            }
            min
        } else {
            Long.MAX_VALUE
        }
        val candidates = longArrayOf(
            nextBlinkAt - now,
            nextSaccadeAt - now,
            nextMicroAt - now,
            blinkRemain,
        )
        var best = Long.MAX_VALUE
        for (c in candidates) if (c in 0 until best) best = c
        return if (best == Long.MAX_VALUE) 5000L else best
    }
}
