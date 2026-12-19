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

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        val nowMs = frameTimeNanos / 1_000_000L
        if (lastTickMs == 0L) {
            lastTickMs = nowMs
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
