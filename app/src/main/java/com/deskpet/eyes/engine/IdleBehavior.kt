package com.deskpet.eyes.engine

import java.util.Random
import kotlin.math.exp
import kotlin.math.sin

/** 眨眼类型（Phase 1.5：五种自然眨眼）。 */
enum class BlinkType(val id: String) {
    NORMAL("normal"),
    SLOW("slow"),
    DOUBLE("double"),
    HALF("half"),
    WINK("wink"),
}

/** 一次眨眼的记录，用于 60s 统计与可视化核对。 */
class BlinkRecord(
    val atMs: Long,
    val type: String,
    val durationMs: Long,
    val peak: Float,
    val side: Int,
)

/**
 * 待机生命感：自然眨眼、细微不对称微动作、基础视线漂移。
 *
 * 关键修复（Phase 1.5）：眨眼调度**不再受表情 / 注视 / 触摸抑制**。
 * 之前 `update(now, dt, suppressed)` 会在注视保持、语音专注期间完全停掉眨眼，
 * 30 秒只能看到约 3 次眨眼；现在只有睡眠才停眨，其余时刻按真实时间准时触发。
 */
class IdleBehavior {
    private val rnd = Random()

    var blinkMinSec = 2.6f
    var blinkMaxSec = 6.4f

    // ---- 眨眼状态 ----
    private val blinkStart = LongArray(2) { -1L }
    private var closeMs = 80L
    private var holdMs = 24L
    private var openMs = 150L
    private var peak = 1f
    private var type = BlinkType.NORMAL
    private var scheduledSide = -1
    private var nextBlinkAt = 0L
    private var pendingDoubleAt = -1L

    var blinkCount = 0
        private set
    var lastBlinkType = "-"
        private set

    /** 最近眨眼记录（环形上限 240 条，足够 60s 统计） */
    private val records = ArrayDeque<BlinkRecord>()
    val blinkLog: List<BlinkRecord> get() = records

    // ---- 微动作 ----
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
        pendingDoubleAt = -1L
        blinkCount = 0
        lastBlinkType = "-"
        records.clear()
        nextBlinkAt = now + 1200L + rnd.nextInt(900)
        nextMicroAt = now + 1800L + rnd.nextInt(1600)
        for (i in 0..1) {
            blink[i] = 0f
            microAmp[i] = 0f
            microPhase[i] = 0f
            microType[i] = -1
        }
        resetMicroOutputs()
    }

    /** 触发一次眨眼（按类型配置时长与峰值）。 */
    fun triggerBlink(now: Long, t: BlinkType = BlinkType.NORMAL) {
        type = t
        scheduledSide = -1
        when (t) {
            BlinkType.NORMAL -> {
                closeMs = 76L + rnd.nextInt(23)      // 76~98ms
                holdMs = 20L + rnd.nextInt(13)       // 20~32ms
                openMs = 132L + rnd.nextInt(49)      // 132~180ms（睁开略慢于闭合）
                peak = 1f
            }
            BlinkType.SLOW -> {
                closeMs = 190L + rnd.nextInt(61)
                holdMs = 80L + rnd.nextInt(51)
                openMs = 300L + rnd.nextInt(101)
                peak = 1f
            }
            BlinkType.HALF -> {
                closeMs = 84L + rnd.nextInt(26)
                holdMs = 56L + rnd.nextInt(61)
                openMs = 132L + rnd.nextInt(41)
                peak = 0.44f + rnd.nextFloat() * 0.12f
            }
            BlinkType.DOUBLE -> {
                closeMs = 74L + rnd.nextInt(19)
                holdMs = 18L + rnd.nextInt(11)
                openMs = 118L + rnd.nextInt(31)
                peak = 1f
            }
            BlinkType.WINK -> {
                closeMs = 84L + rnd.nextInt(21)
                holdMs = 70L + rnd.nextInt(61)
                openMs = 148L + rnd.nextInt(51)
                peak = 1f
            }
        }
        blinkStart[0] = now
        blinkStart[1] = now + rnd.nextInt(19)        // 左右眼轻微时间差，避免机械同步
        blinkCount++
        lastBlinkType = t.id
        val dur = closeMs + holdMs + openMs
        records.addLast(BlinkRecord(now, t.id, dur, peak, -1))
        while (records.size > 240) records.removeFirst()
        if (t == BlinkType.DOUBLE) {
            pendingDoubleAt = now + dur + 110L + rnd.nextInt(80)
        }
    }

    /** 单眼眨眼（触摸互动专用）。 */
    fun triggerWink(now: Long, side: Int) {
        type = BlinkType.WINK
        closeMs = 80L + rnd.nextInt(21)
        holdMs = 60L + rnd.nextInt(61)
        openMs = 140L + rnd.nextInt(51)
        peak = 1f
        scheduledSide = side.coerceIn(0, 1)
        blinkStart[scheduledSide] = now
        blinkCount++
        lastBlinkType = BlinkType.WINK.id
        val dur = closeMs + holdMs + openMs
        records.addLast(BlinkRecord(now, BlinkType.WINK.id, dur, peak, scheduledSide))
        while (records.size > 240) records.removeFirst()
    }

    val isBlinkActive: Boolean
        get() = blinkStart[0] >= 0L || blinkStart[1] >= 0L

    /**
     * @param activity 0..1 活跃度（有触摸 / 语音时略高，眨眼间隔均值会缩短）
     * @param allowIdle true 时才自动排下一次眨眼（睡眠时传 false）
     */
    fun update(now: Long, dt: Float, allowIdle: Boolean, activity: Float = 0f) {
        updateBlink(now)
        if (pendingDoubleAt > 0L && now >= pendingDoubleAt) {
            pendingDoubleAt = -1L
            blinkStart[0] = now
            blinkStart[1] = now + rnd.nextInt(16)
            closeMs = 72L + rnd.nextInt(17)
            holdMs = 18L + rnd.nextInt(11)
            openMs = 116L + rnd.nextInt(31)
            peak = 1f
            blinkCount++
            records.addLast(BlinkRecord(now, BlinkType.DOUBLE.id, closeMs + holdMs + openMs, peak, -1))
            while (records.size > 240) records.removeFirst()
        }
        // 眨眼：只要允许（非睡眠）就按真实时间触发，不受表情/注视/触摸抑制
        if (allowIdle && now >= nextBlinkAt) {
            triggerBlink(now, pickBlinkType())
            nextBlinkAt = now + nextBlinkIntervalMs(activity)
        }
        if (allowIdle && now >= nextMicroAt) {
            spawnMicro(now)
            nextMicroAt = now + 1500L + rnd.nextInt(2600)
        }
        updateMicro(dt)
    }

    /** 眨眼类型概率：正常为主，慢眨/双眨/半眨偶尔出现。 */
    private fun pickBlinkType(): BlinkType {
        val r = rnd.nextFloat()
        return when {
            r < 0.72f -> BlinkType.NORMAL
            r < 0.84f -> BlinkType.SLOW
            r < 0.95f -> BlinkType.DOUBLE
            else -> BlinkType.HALF
        }
    }

    private fun nextBlinkIntervalMs(activity: Float): Long {
        val lo = blinkMinSec.coerceAtLeast(0.6f)
        val hi = blinkMaxSec.coerceAtLeast(lo + 0.2f)
        // 活跃时眨眼略频繁（最多缩短 22%）
        val k = 1f - 0.22f * activity.coerceIn(0f, 1f)
        return ((lo + rnd.nextFloat() * (hi - lo)) * 1000f * k).toLong()
    }

    private fun updateBlink(now: Long) {
        val total = closeMs + holdMs + openMs
        for (i in 0..1) {
            val s = blinkStart[i]
            if (s < 0L) {
                blink[i] = 0f
                continue
            }
            if (scheduledSide >= 0 && i != scheduledSide) {
                blink[i] = 0f
                continue
            }
            val t = now - s
            blink[i] = peak * when {
                t <= 0L -> 0f
                t < closeMs -> Easing.easeInQuad(t.toFloat() / closeMs)
                t < closeMs + holdMs -> 1f
                t < total -> 1f - Easing.easeOutCubic(
                    (t - closeMs - holdMs).toFloat() / openMs
                )
                else -> 0f
            }
            if (t >= total) blinkStart[i] = -1L
        }
        if (blinkStart[0] < 0L && blinkStart[1] < 0L) scheduledSide = -1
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
                    0 -> microHMul[i] = 1f + 0.014f * v
                    1 -> microLid[i] = 0.024f * v.coerceAtLeast(0f)
                    2 -> microDx[i] = 0.018f * v
                    else -> microBright[i] = 1f + 0.04f * v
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
            val total = closeMs + holdMs + openMs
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
            nextMicroAt - now,
            blinkRemain,
            if (pendingDoubleAt > 0L) pendingDoubleAt - now else Long.MAX_VALUE,
        )
        var best = Long.MAX_VALUE
        for (c in candidates) if (c in 0 until best) best = c
        return if (best == Long.MAX_VALUE) 5000L else best
    }

    /** 眨眼日志 JSON（60s 统计用）。事件只保留最近 limit 条，避免单条 logcat 超长被截断。 */
    fun logJson(now: Long, windowMs: Long = 60_000L, limit: Int = 20): String {
        val since = now - windowMs
        val list = records.filter { it.atMs >= since }
        val byType = list.groupingBy { it.type }.eachCount()
        val avgDur = if (list.isEmpty()) 0.0 else list.sumOf { it.durationMs }.toDouble() / list.size
        val shown = list.takeLast(limit.coerceIn(1, 60))
        val sb = StringBuilder(1024)
        sb.append("{\"count\":").append(list.size)
        sb.append(",\"window_ms\":").append(windowMs)
        sb.append(",\"avg_duration_ms\":").append(String.format(java.util.Locale.US, "%.1f", avgDur))
        sb.append(",\"types\":{")
        var first = true
        for ((k, v) in byType) {
            if (!first) sb.append(',')
            sb.append('"').append(k).append("\":").append(v)
            first = false
        }
        sb.append("},\"events\":[")
        shown.forEachIndexed { idx, r ->
            if (idx > 0) sb.append(',')
            sb.append("{\"t_ms\":").append(r.atMs)
                .append(",\"type\":\"").append(r.type).append('"')
                .append(",\"dur_ms\":").append(r.durationMs)
                .append(",\"peak\":").append(String.format(java.util.Locale.US, "%.2f", r.peak))
                .append('}')
        }
        sb.append("]}")
        return sb.toString()
    }
}
