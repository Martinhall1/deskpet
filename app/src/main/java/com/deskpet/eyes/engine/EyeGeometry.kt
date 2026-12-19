package com.deskpet.eyes.engine

import android.graphics.Path
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * 眼睛轮廓几何：参数化生成 Path（每帧复用 Path 与数组，不产生新对象）。
 *
 * 三种形态：
 * - **oval（超椭圆）**：A/B 使用。squareness 控制方圆度（2≈椭圆，越大越接近圆角矩形）。
 * - **almond（杏仁形）**：C 使用。左右两端收尖，弧度 y = ±h·(1-u²)^q。
 * - **bezier（贝塞尔样条）**：D 主视觉使用。沿参数化轮廓取 20 个锚点，
 *   以 Catmull-Rom→三次贝塞尔转成闭合样条，曲线 C1 连续、无尖角；
 *   支持上下眼睑独立的拱起强度与左右非对称倾斜（lidSkew）。
 *
 * 所有形态共享同一入口，逐帧零分配。
 */
object EyeGeometry {
    private const val SAMPLES = 96          // oval / almond 轮廓采样点数
    private const val B_SAMPLES = 20        // bezier 样条锚点数
    private const val TWO_PI = (Math.PI * 2).toFloat()
    private val xs = FloatArray(SAMPLES)
    private val ys = FloatArray(SAMPLES)
    private val bx = FloatArray(B_SAMPLES)
    private val by = FloatArray(B_SAMPLES)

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
        bezier: Boolean = false,
        lidCurve: Float = 1f,
        lidSkew: Float = 0f,
    ) {
        when {
            bezier -> buildBezier(path, halfW, topY, botY, squareness, domeTop, domeBot, taper, lidCurve, lidSkew)
            almond -> buildAlmond(path, halfW, topY, botY, tipSharpness, midBias)
            else -> buildOval(path, halfW, topY, botY, squareness, domeTop, domeBot, taper)
        }
    }

    /**
     * 贝塞尔轮廓：上下眼睑各是一条连续曲线，中段按 dome 拱起，
     * lidSkew 让上眼睑左右两侧不等高（非对称眼睑曲线），轮廓始终平滑。
     */
    private fun buildBezier(
        path: Path,
        halfW: Float,
        topY: Float,
        botY: Float,
        squareness: Float,
        domeTop: Float,
        domeBot: Float,
        taper: Float,
        lidCurve: Float,
        lidSkew: Float,
    ) {
        val exp = 2f / squareness.coerceIn(1.6f, 6f)
        val mid = (topY + botY) * 0.5f
        val ampTop = (mid - topY).coerceAtLeast(0.5f)
        val ampBot = (botY - mid).coerceAtLeast(0.5f)
        val bulgeT = (domeTop * lidCurve).coerceIn(-0.6f, 1.2f)
        val bulgeB = (domeBot * lidCurve).coerceIn(-0.6f, 1.2f)
        val nTop = 1f / (1f + bulgeT)
        val nBot = 1f / (1f + bulgeB)

        for (i in 0 until B_SAMPLES) {
            val t = TWO_PI * i / B_SAMPLES
            val u = cos(t)
            val v = sin(t)
            val ax = signedPow(u, exp)
            val ay = signedPow(v, exp)
            val lobe = (1f - ax * ax).coerceIn(0f, 1f)
            val y = if (ay < 0f) {
                // 上眼睑：中段拱起 + 左右非对称倾斜
                mid + ay * ampTop * (1f + bulgeT * lobe) * nTop + lidSkew * ampTop * ax
            } else {
                mid + ay * ampBot * (1f + bulgeB * lobe) * nBot
            }
            bx[i] = halfW * (1f + taper * ay) * ax
            by[i] = y
        }
        emitSpline(path, bx, by, B_SAMPLES)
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

    /** 闭合 Catmull-Rom 样条 → 三次贝塞尔，保证轮廓平滑无尖角。 */
    private fun emitSpline(path: Path, px: FloatArray, py: FloatArray, n: Int) {
        path.reset()
        path.moveTo(px[0], py[0])
        for (i in 0 until n) {
            val i0 = (i - 1 + n) % n
            val i1 = i
            val i2 = (i + 1) % n
            val i3 = (i + 2) % n
            val c1x = px[i1] + (px[i2] - px[i0]) / 6f
            val c1y = py[i1] + (py[i2] - py[i0]) / 6f
            val c2x = px[i2] - (px[i3] - px[i1]) / 6f
            val c2y = py[i2] - (py[i3] - py[i1]) / 6f
            path.cubicTo(c1x, c1y, c2x, c2y, px[i2], py[i2])
        }
        path.close()
    }

    private fun signedPow(v: Float, e: Float): Float =
        if (v < 0f) -((-v).pow(e)) else v.pow(e)
}
