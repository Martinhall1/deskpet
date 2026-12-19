package com.deskpet.eyes.engine

import kotlin.math.abs

/**
 * 视线控制器：用欠阻尼弹簧把视线目标（归一化 -1..1）平滑成当前视线，
 * 产生自然的加减速与轻微过冲回弹。
 */
class GazeController {
    var x = 0f
        private set
    var y = 0f
        private set
    var vx = 0f
        private set
    var vy = 0f
        private set

    private var targetX = 0f
    private var targetY = 0f

    fun lookTo(nx: Float, ny: Float) {
        targetX = nx.coerceIn(-1f, 1f)
        targetY = ny.coerceIn(-1f, 1f)
    }

    fun update(dt: Float) {
        if (dt <= 0f) return
        val k = 150f
        val c = 17f
        vx += ((targetX - x) * k - vx * c) * dt
        vy += ((targetY - y) * k - vy * c) * dt
        x += vx * dt
        y += vy * dt
        // 限制极端过冲
        x = x.coerceIn(-1.35f, 1.35f)
        y = y.coerceIn(-1.35f, 1.35f)
    }

    fun snap(nx: Float, ny: Float) {
        targetX = nx
        targetY = ny
        x = nx
        y = ny
        vx = 0f
        vy = 0f
    }

    val isSettled: Boolean
        get() = abs(targetX - x) < 0.004f && abs(targetY - y) < 0.004f &&
            abs(vx) < 0.03f && abs(vy) < 0.03f

    val isFast: Boolean
        get() = abs(vx) > 0.5f || abs(vy) > 0.5f
}
