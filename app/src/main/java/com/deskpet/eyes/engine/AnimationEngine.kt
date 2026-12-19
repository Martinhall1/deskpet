package com.deskpet.eyes.engine

import android.view.Choreographer
import android.view.View

/**
 * 帧调度器（低功耗设计）：
 * - 活跃动画（眨眼 / 表情过渡 / 触摸 / 视线快速移动）目标 60FPS。
 * - 待机（缓慢漂移 / 微动作）降到约 24FPS。
 * - 完全静止时停止帧回调，按下一个事件时刻定时唤醒，避免无意义重绘。
 * 进度计算全部基于真实经过时间，不依赖固定帧数。
 */
class AnimationEngine(
    private val view: View,
    private val tick: (Float) -> Int,
    private val wakeDelayMs: () -> Long,
) : Choreographer.FrameCallback {

    private val choreographer = Choreographer.getInstance()
    private var running = false
    private var mode = 2
    private var lastTickMs = 0L
    private var frames = 0
    private var fpsWindowStart = 0L

    var fps = 0f
        private set
    var frameCostMs = 0f
        private set

    // 帧耗时环形缓冲（用于 P50/P95/P99 分析，逐帧只写一个 float，无分配）
    private val costs = FloatArray(600)
    private var costIdx = 0
    private var costCount = 0

    private val wakeRunnable = Runnable { start() }

    fun start() {
        if (running) return
        running = true
        lastTickMs = 0L
        frames = 0
        fpsWindowStart = 0L
        choreographer.postFrameCallback(this)
    }

    fun stop() {
        running = false
        choreographer.removeFrameCallback(this)
        view.removeCallbacks(wakeRunnable)
    }

    val isRunning: Boolean
        get() = running

    /** 清空帧耗时缓冲（性能测试分场景统计用）。 */
    fun clearStats() {
        costIdx = 0
        costCount = 0
    }

    /** 帧耗时分位统计（仅在调试查询时计算，逐帧零开销）。 */
    fun statsJson(): String {
        if (costCount == 0) return "{\"n\":0}"
        val arr = FloatArray(costCount)
        System.arraycopy(costs, 0, arr, 0, costCount)
        arr.sort()
        fun pct(p: Float): Float = arr[((arr.size - 1) * p).toInt().coerceIn(0, arr.size - 1)]
        var sum = 0.0
        for (v in arr) sum += v
        return String.format(
            java.util.Locale.US,
            "{\"n\":%d,\"avg_ms\":%.2f,\"p50_ms\":%.2f,\"p95_ms\":%.2f,\"p99_ms\":%.2f,\"max_ms\":%.2f,\"fps\":%.1f}",
            arr.size, sum / arr.size, pct(0.50f), pct(0.95f), pct(0.99f), arr[arr.size - 1], fps,
        )
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val nowMs = frameTimeNanos / 1_000_000L
        if (lastTickMs == 0L) {
            // 从停帧唤醒：直接认为已经过了一个调度周期，立刻推进一帧，
            // 避免每次唤醒都要空转 2~3 帧才真正 tick（待机功耗的关键优化）
            lastTickMs = nowMs - 45L
            fpsWindowStart = nowMs
        }
        val dtMs = nowMs - lastTickMs
        val minInterval = if (mode == 2) 16L else 41L
        if (dtMs < minInterval) {
            choreographer.postFrameCallback(this)
            return
        }

        val t0 = System.nanoTime()
        lastTickMs = nowMs
        mode = tick((dtMs / 1000f).coerceIn(0.001f, 0.06f))
        view.invalidate()
        frameCostMs = (System.nanoTime() - t0) / 1_000_000f
        costs[costIdx] = frameCostMs
        costIdx = (costIdx + 1) % costs.size
        if (costCount < costs.size) costCount++

        frames++
        if (nowMs - fpsWindowStart >= 1000L) {
            fps = frames * 1000f / (nowMs - fpsWindowStart)
            frames = 0
            fpsWindowStart = nowMs
        }

        if (mode == 0) {
            running = false
            val delay = wakeDelayMs().coerceIn(16L, 5000L)
            view.postDelayed(wakeRunnable, delay)
            return
        }
        choreographer.postFrameCallback(this)
    }
}
