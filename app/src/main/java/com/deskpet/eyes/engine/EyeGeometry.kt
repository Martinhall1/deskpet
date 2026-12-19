package com.deskpet.eyes.engine

import android.graphics.Path
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * 眼睛轮廓几何：解析采样生成 Path（每帧复用 Path 与数组，不产生新对象）。
 *
 * 两种形态：
 * - **oval（超椭圆）**：squareness 控制方圆度（2≈椭圆，越大越接近圆角矩形），
 *   domeTop/domeBot 控制上下眼睑中段拱起，taper 控制上下宽窄差。
 * - **almond（杏仁形）**：左右两端收尖的拟人眼形，弧度 y = ±h·(1-u²)^q，
 *   q 越大眼角越尖、上缘弧线越明显。
 *
 * 采样点数固定 96，矢量轮廓平滑无锯齿。
 */
object EyeGeometry {
    private const val SAMPLES = 96
    private const val TWO_PI = (Math.PI * 2).toFloat()
    private val xs = FloatArray(SAMPLES)
    private val ys = FloatArray(SAMPLES)

    fun build(
        path: Path,
        halfW: Float,
        topY: Float,
        botY: Float,
        squareness: Float,
        domeTop: Float,
        domeBot: Float,
        taper: Float,
        almond: Boolean,
        tipSharpness: Float,
        midBias: Float,
    ) {
        if (almond) buildAlmond(path, halfW, topY, botY, tipSharpness, midBias)
        else buildOval(path, halfW, topY, botY, squareness, domeTop, domeBot, taper)
    }

    private fun buildOval(
        path: Path,
        halfW: Float,
        topY: Float,
        botY: Float,
        squareness: Float,
        domeTop: Float,
        domeBot: Float,
        taper: Float,
    ) {
        val exp = 2f / squareness.coerceIn(1.6f, 6f)
        val mid = (topY + botY) * 0.5f
        val ampTop = (mid - topY).coerceAtLeast(0.5f)
        val ampBot = (botY - mid).coerceAtLeast(0.5f)
        // 归一化：拱起后整体高度仍等于设定高度
        val normTop = 1f / (1f + domeTop)
        val normBot = 1f / (1f + domeBot)

        for (i in 0 until SAMPLES) {
            val t = TWO_PI * i / SAMPLES
            val c = cos(t)
            val s = sin(t)
            val ax = signedPow(c, exp)
            val ay = signedPow(s, exp)
            val lobe = 1f - ax * ax
            val y = if (ay < 0f) {
                mid + ay * ampTop * (1f + domeTop * lobe) * normTop
            } else {
                mid + ay * ampBot * (1f + domeBot * lobe) * normBot
            }
            xs[i] = halfW * (1f + taper * ay) * ax
            ys[i] = y
        }
        emit(path)
    }

    private fun buildAlmond(
        path: Path,
        halfW: Float,
        topY: Float,
        botY: Float,
        tipSharpness: Float,
        midBias: Float,
    ) {
        val q = tipSharpness.coerceIn(0.5f, 1.1f)
        // 两端眼角的纵向位置（略高于正中更接近人眼）
        val mid = topY + (botY - topY) * midBias.coerceIn(0.3f, 0.7f)
        val ampTop = (mid - topY).coerceAtLeast(0.5f)
        val ampBot = (botY - mid).coerceAtLeast(0.5f)

        for (i in 0 until SAMPLES) {
            val t = TWO_PI * i / SAMPLES
            val u = cos(t)
            val s = sin(t)
            val base = (1f - u * u).coerceAtLeast(0f)
            val prof = base.pow(q)
            xs[i] = halfW * u
            ys[i] = if (s < 0f) mid - ampTop * prof else mid + ampBot * prof
        }
        emit(path)
    }

    private fun emit(path: Path) {
        path.reset()
        path.moveTo(xs[0], ys[0])
        for (i in 1 until SAMPLES) {
            path.lineTo(xs[i], ys[i])
        }
        path.close()
    }

    private fun signedPow(v: Float, e: Float): Float =
        if (v < 0f) -((-v).pow(e)) else v.pow(e)
}
