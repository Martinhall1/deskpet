package com.deskpet.eyes.engine

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader

/**
 * 眼睛渲染：把形态参数画成柔和发光体。
 *
 * 三种渲染模式（Phase 1.5 新增）：
 * - SOLID：纯色填充，最干净、最省。
 * - GRADIENT：极轻上下渐变（受 gradientStrength 控制），保留一点体积感。
 * - GLOW：极轻渐变 + 边缘柔光（三层低透明度外扩轮廓模拟柔光，
 *   不使用 BlurMaskFilter，避免每帧高开销模糊计算）。
 *
 * 性能约定：
 * - Paint / Path / Matrix / Shader 全部复用，逐帧零分配。
 * - Shader 只在颜色 / 模式 / 参数变化时重建，亮度用 alpha 混合实现。
 * - 上层高光极弱，避免塑料按钮感。
 */
class EyeRenderer {
    private val path = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
    }
    private val haloTint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
    }
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
        shader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(0x66FFFFFF, 0x22FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val fillMatrix = Matrix()
    private val glossMatrix = Matrix()

    /** 瞳孔：亮色眼睛内部的纯黑负空间 */
    private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF000000.toInt()
    }

    /** B3 高光点 */
    private val sparkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
    }

    private var shaderKey = ""

    // 柔光外扩：5 层低透明度轮廓，透明度快速衰减形成接近连续渐隐的柔光边缘
    // （不用 BlurMaskFilter，避免每帧高开销模糊；层数固定、无分配）
    private val haloScale = floatArrayOf(1.018f, 1.042f, 1.068f, 1.096f, 1.128f)
    private val haloAlpha = floatArrayOf(0.150f, 0.098f, 0.062f, 0.036f, 0.018f)

    fun draw(
        canvas: Canvas,
        layout: EyeLayout,
        pose: EyePose,
        cfg: EyeConfig,
        cx: Float,
        cy: Float,
        alphaMul: Float,
    ) {
        val fullH = layout.eyeH * pose.hMul
        val halfW = layout.eyeW * 0.5f * pose.wMul
        val halfH = fullH * 0.5f
        val minH = (fullH * 0.055f).coerceAtLeast(4f)

        var top = -halfH + pose.lidTop * fullH
        var bot = halfH - pose.lidBot * fullH
        if (bot - top < minH) {
            val mid = (top + bot) * 0.5f
            top = mid - minH * 0.5f
            bot = mid + minH * 0.5f
        }
        val shapeH = bot - top

        val a = (pose.alpha * alphaMul * pose.bright * cfg.brightness).coerceIn(0f, 1f)
        if (a <= 0.004f) return

        val skew = pose.lidSkew * layout.lidAsym
        EyeGeometry.build(
            path, halfW, top, bot, layout.squareness,
            layout.domeTop * (1f + pose.domeAdd),
            layout.domeBot * (1f + pose.domeAdd),
            layout.taper,
            layout.almond,
            layout.tipSharpness,
            layout.midBias,
            layout.bezier,
            layout.lidCurve,
            skew,
        )

        val mode = cfg.renderMode
        ensureShader(cfg, halfH, layout)
        val alpha255 = (a * 255f).toInt().coerceIn(0, 255)

        canvas.save()
        canvas.translate(cx, cy)
        if (pose.tilt != 0f) canvas.rotate(pose.tilt)

        if (mode == RenderMode.GLOW && cfg.glowStrength > 0.01f && shapeH > fullH * 0.22f) {
            // 眨眼接近闭合时跳过柔光层（此时柔光几乎不可见，却能省下 5 次绘制/眼）
            haloTint.color = cfg.color or 0xFF000000.toInt()
            for (i in haloScale.indices) {
                canvas.save()
                canvas.scale(haloScale[i], 1f + (haloScale[i] - 1f) * 0.8f)
                haloTint.alpha = (a * cfg.glowStrength * haloAlpha[i] * 255f).toInt().coerceIn(0, 255)
                canvas.drawPath(path, haloTint)
                canvas.restore()
            }
        }

        fill.alpha = alpha255
        canvas.drawPath(path, fill)

        // 极弱上缘高光：只在眼睛张开到一定程度时绘制，避免细线时出现脏点
        if (mode != RenderMode.SOLID && shapeH > fullH * 0.20f) {
            val rx = halfW * 0.95f
            val ry = shapeH * 0.52f
            glossMatrix.setScale(rx, ry)
            glossMatrix.postTranslate(0f, top + shapeH * 0.24f)
            gloss.shader?.setLocalMatrix(glossMatrix)
            gloss.alpha = (a * 26f).toInt().coerceIn(0, 255)
            canvas.drawPath(path, gloss)
        }

        // 瞳孔：以眼睛轮廓裁剪，眨眼/闭眼时自动被裁掉，永远不会穿出眼形
        if (cfg.pupilMode != PupilMode.NONE && pose.pupilAlpha > 0.01f) {
            val pr = (halfW * cfg.pupilSize * pose.pupilScale)
                .coerceIn(halfW * 0.06f, halfW * 0.94f)
            val mid = (top + bot) * 0.5f
            val limX = (halfW - pr * 1.04f).coerceAtLeast(0f)
            val limY = (shapeH * 0.5f - pr * 1.04f).coerceAtLeast(0f)
            val px = (pose.pupilDx * layout.eyeW).coerceIn(-limX, limX)
            val py = (mid + pose.pupilDy * fullH).coerceIn(mid - limY, mid + limY)
            canvas.save()
            canvas.clipPath(path)
            pupilPaint.alpha = (pose.pupilAlpha * a * 255f).toInt().coerceIn(0, 255)
            canvas.drawCircle(px, py, pr, pupilPaint)
            if (cfg.pupilMode == PupilMode.LIVELY) {
                val hr = (pr * cfg.highlightSize).coerceAtLeast(1f)
                sparkPaint.alpha = (pose.pupilAlpha * a * 235f).toInt().coerceIn(0, 255)
                canvas.drawCircle(px - pr * 0.30f, py - pr * 0.34f, hr, sparkPaint)
            }
            canvas.restore()
        }
        canvas.restore()
    }

    private fun ensureShader(cfg: EyeConfig, halfH: Float, layout: EyeLayout) {
        val rgb = cfg.color and 0xFFFFFF
        val mode = cfg.renderMode
        val g = cfg.gradientStrength.coerceIn(0f, 1.5f)
        val key = "$rgb|${mode.id}|${(g * 100).toInt()}"
        if (key != shaderKey) {
            shaderKey = key
            if (mode == RenderMode.SOLID) {
                fill.shader = null
                fill.color = 0xFF000000.toInt() or rgb
            } else {
                // 极轻渐变：上缘 +4%~+13% 提亮，下缘 -5%~-13% 压暗，保持颜色清澈不发灰
                val topLift = 0.04f + 0.09f * g
                val botDrop = 0.05f + 0.08f * g
                val topColor = blend(rgb, 0xFFFFFF, topLift)
                val bottomColor = blend(rgb, 0x000000, botDrop)
                fill.shader = LinearGradient(
                    0f, -1f, 0f, 1f,
                    intArrayOf(topColor, rgb or 0xFF000000.toInt(), bottomColor),
                    floatArrayOf(0f, 0.55f, 1f),
                    Shader.TileMode.CLAMP,
                )
            }
        }
        if (fill.shader != null) {
            // 把渐变映射到当前眼睛高度
            fillMatrix.setScale(1f, halfH.coerceAtLeast(1f))
            fill.shader?.setLocalMatrix(fillMatrix)
        }
    }

    private fun blend(rgb: Int, target: Int, amount: Float): Int {
        val r = (rgb shr 16 and 0xFF)
        val g = (rgb shr 8 and 0xFF)
        val b = (rgb and 0xFF)
        val tr = (target shr 16 and 0xFF)
        val tg = (target shr 8 and 0xFF)
        val tb = (target and 0xFF)
        val nr = (r + (tr - r) * amount).toInt().coerceIn(0, 255)
        val ng = (g + (tg - g) * amount).toInt().coerceIn(0, 255)
        val nb = (b + (tb - b) * amount).toInt().coerceIn(0, 255)
        return Color.rgb(nr, ng, nb)
    }
}
