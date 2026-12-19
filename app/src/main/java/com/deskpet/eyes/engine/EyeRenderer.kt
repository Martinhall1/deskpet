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
 * 眼睛渲染：把形态参数画成柔和青蓝色的发光体。
 *
 * 说明：
 * - 所有 Paint / Path / Matrix / Shader 复用，逐帧不创建新对象。
 * - 亮度通过 alpha 混合实现（纯黑背景下等效于调暗），避免每帧重建 Shader。
 * - 主色渐变 + 上缘微弱高光，保持柔和体积感，不做廉价霓虹。
 */
class EyeRenderer {
    private val path = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
    }
    private val gloss = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        shader = RadialGradient(
            0f, 0f, 1f,
            intArrayOf(0xA0FFFFFF.toInt(), 0x30FFFFFF, 0x00FFFFFF),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP,
        )
    }
    private val fillMatrix = Matrix()
    private val glossMatrix = Matrix()
    private var shaderColor = 0

    fun draw(
        canvas: Canvas,
        layout: EyeLayout,
        pose: EyePose,
        cx: Float,
        cy: Float,
        alphaMul: Float,
        baseColor: Int,
    ) {
        val fullH = layout.eyeH * pose.hMul
        val halfW = layout.eyeW * 0.5f * pose.wMul
        val halfH = fullH * 0.5f
        val minH = (fullH * 0.06f).coerceAtLeast(6f)

        var top = -halfH + pose.lidTop * fullH
        var bot = halfH - pose.lidBot * fullH
        if (bot - top < minH) {
            val mid = (top + bot) * 0.5f
            top = mid - minH * 0.5f
            bot = mid + minH * 0.5f
        }
        val shapeH = bot - top

        val a = (pose.alpha * alphaMul * pose.bright).coerceIn(0f, 1f)
        if (a <= 0.004f) return

        EyeGeometry.build(
            path, halfW, top, bot, layout.squareness,
            layout.domeTop * (1f + pose.domeAdd),
            layout.domeBot * (1f + pose.domeAdd),
            layout.taper,
            layout.almond,
            layout.tipSharpness,
            layout.midBias,
        )

        ensureShader(baseColor, halfH)
        fill.alpha = (a * 255f).toInt().coerceIn(0, 255)

        canvas.save()
        canvas.translate(cx, cy)
        if (pose.tilt != 0f) canvas.rotate(pose.tilt)
        canvas.drawPath(path, fill)

        // 上缘柔和高光：只在眼睛张开到一定程度时绘制
        if (shapeH > fullH * 0.16f) {
            val rx = halfW * 0.92f
            val ry = shapeH * 0.46f
            glossMatrix.setScale(rx, ry)
            glossMatrix.postTranslate(0f, top + shapeH * 0.26f)
            gloss.shader?.setLocalMatrix(glossMatrix)
            gloss.alpha = (a * 64f).toInt().coerceIn(0, 255)
            canvas.drawPath(path, gloss)
        }
        canvas.restore()
    }

    private fun ensureShader(baseColor: Int, halfH: Float) {
        val rgb = baseColor and 0xFFFFFF
        if (rgb != shaderColor) {
            shaderColor = rgb
            val topColor = blend(rgb, 0xFFFFFF, 0.34f)
            val bottomColor = blend(rgb, 0x000000, 0.42f)
            fill.shader = LinearGradient(
                0f, -1f, 0f, 1f,
                intArrayOf(topColor, rgb or 0xFF000000.toInt(), bottomColor),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        // 把渐变映射到当前眼睛高度
        fillMatrix.setScale(1f, halfH.coerceAtLeast(1f))
        fill.shader?.setLocalMatrix(fillMatrix)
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
