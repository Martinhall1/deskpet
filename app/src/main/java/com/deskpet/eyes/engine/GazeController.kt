package com.deskpet.eyes.engine

import kotlin.math.abs
import kotlin.math.exp

/**
 * 视线控制器：用欠阻尼弹簧把视线目标（归一化 -1..1）平滑成当前视线，
 * 产生自然的加减速与轻微过冲回弹。
 *
 * Phase 3.10：对目标再做一层时间常数 ~90ms 的指数平滑，使低检测频率（1~3fps）下
 * 离散跳变的相机坐标也能在动画帧之间连续插值，避免阶梯式视线跳动。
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
    private var smoothTargetX = 0f
    private var smoothTargetY = 0f

    fun lookTo(nx: Float, ny: Float) {
        targetX = nx.coerceIn(-1f, 1f)
        targetY = ny.coerceIn(-1f, 1f)
    }

    fun update(dt: Float) {
        if (dt <= 0f) return
        val a = (1f - exp(-dt / 0.09f)).coerceIn(0f, 1f)
        smoothTargetX += (targetX - smoothTargetX) * a
        smoothTargetY += (targetY - smoothTargetY) * a
        val k = 150f
        val c = 17f
        vx += ((smoothTargetX - x) * k - vx * c) * dt
        vy += ((smoothTargetY - y) * k - vy * c) * dt
        x += vx * dt
        y += vy * dt
        // 限制极端过冲
        x = x.coerceIn(-1.35f, 1.35f)
        y = y.coerceIn(-1.35f, 1.35f)
    }

    fun snap(nx: Float, ny: Float) {
        targetX = nx
        targetY = ny
        smoothTargetX = nx
        smoothTargetY = ny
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
