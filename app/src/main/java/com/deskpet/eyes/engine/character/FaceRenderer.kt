package com.deskpet.eyes.engine.character

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeConfig
import kotlin.math.min
import kotlin.math.sin

/**
 * 方案B：极简完整面部（Phase 1.6 主视觉）。
 *
 * 平时只有眼睛和一条柔和的小嘴；情绪需要时鼻子、眉毛、脸颊与辅助元素才自然淡入淡出，
 * 并且全部由 FaceLayer 的 15 通道参数驱动（各部位刚度不同 → 动作存在时间差）。
 *
 * 绘制顺序：耳朵 → 眼睛（含瞳孔）→ 鼻子 → 嘴巴 → 眉毛 → 脸颊 → 辅助元素。
 * 所有图形都是参数化 Path，纯黑背景 + 单一主色的同色系明暗，零预渲染资源。
 */
class FaceRenderer : CharacterRenderer {
    private val path = Path()
    private val inner = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
    }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF000000.toInt()
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        isDither = true
    }

    override fun draw(
        canvas: Canvas,
        cfg: EyeConfig,
        f: CharacterFrame,
        rig: PetRig,
        face: FaceLayer,
        eyes: EyePainter,
    ) {
        val w = f.screenW
        val h = f.screenH
        if (w <= 0f || h <= 0f) return
        val o = rig.out
        val e = face.out
        val a = (f.alphaMul * cfg.brightness.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        if (a <= 0.004f) return
        val rgb = cfg.color and 0xFFFFFF
        val alpha255 = (a * 255f).toInt().coerceIn(0, 255)

        val eyeH = h * 0.30f * o.eyeScale * cfg.faceScale
        val eyeW = eyeH * 0.80f
        val spacing = min(w * 0.265f, eyeW * 2.45f) * cfg.eyeGap
        val cx = w * 0.5f + o.headX * w + f.gazeX * h * 0.008f * cfg.motionScale
        val cy = h * 0.455f + o.headY * h + o.headBury * h * 0.035f
        val tilt = o.headTilt + f.gazeX * 2.0f * cfg.motionScale

        f.headCx = cx
        f.headCy = cy
        f.headR = maxOf(eyeH * 1.05f, spacing * 0.5f + eyeW * 0.55f)

        val earShow = maxOf(earShowFor(f.emotion, f.intensity), o.earLift.coerceIn(0f, 1f))

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(tilt)

        // 耳朵：耳根藏在眼睛后，看起来是从眼后长出来的
        val earAlpha = ((earShow - 0.45f) / 0.25f).coerceIn(0f, 1f)
        if (earAlpha > 0.02f) {
            val earW = eyeW * 0.62f
            val earLen = eyeH * 0.66f * (0.72f + earShow * 0.45f)
            fill.color = tintRgb(rgb, 0.95f)
            fill.alpha = (alpha255 * earAlpha).toInt().coerceIn(0, 255)
            val earX = spacing * 0.5f + eyeW * 0.26f
            val earY = -eyeH * 0.26f
            canvas.save()
            canvas.translate(-earX, earY)
            canvas.rotate(-26f - o.earL * 0.45f)
            earPath(path, earW, earLen)
            canvas.drawPath(path, fill)
            canvas.restore()
            canvas.save()
            canvas.translate(earX, earY)
            canvas.rotate(26f + o.earR * 0.45f)
            earPath(path, earW, earLen)
            canvas.drawPath(path, fill)
            canvas.restore()
        }

        // 眼睛（复用眼睛引擎：形态 / 眨眼 / 瞳孔裁剪都在里面完成）
        eyes.draw(canvas, eyeW, eyeH, spacing, 0f, a)

        // 鼻子：可选元素，好奇 / 撒娇 / 开心时出现
        if (e.nose > 0.03f && cfg.noseShow > 0.03f) {
            drawNose(canvas, cfg, rgb, eyeW, eyeH, e.nose * cfg.noseShow, alpha255)
        }

        // 嘴巴
        if (e.mouth != MouthShape.NONE && e.mouthAlpha > 0.03f) {
            drawMouth(canvas, cfg, rgb, eyeW, eyeH, e, a)
        }

        // 眉毛：平时隐藏，情绪强化时出现
        if (e.brow > 0.05f && cfg.browShow > 0.03f) {
            drawBrows(canvas, cfg, rgb, eyeW, eyeH, spacing, e, alpha255)
        }

        // 脸颊：害羞 / 开心 / 被夸奖 / 撒娇
        if (e.cheek > 0.05f && cfg.cheekShow > 0.03f) {
            drawCheeks(canvas, cfg, rgb, eyeW, eyeH, spacing, e.cheek * cfg.cheekShow, alpha255)
        }

        // 辅助元素：同一时刻最多一个；调试可强制指定
        val override = AuxElement.from(cfg.auxOverride.takeIf { it.isNotEmpty() })
        val aux = if (override != AuxElement.NONE) override else e.aux
        val auxA = if (override != AuxElement.NONE) 1f else e.auxA
        if (aux != AuxElement.NONE && auxA > 0.04f && cfg.auxShow > 0.03f) {
            drawAux(canvas, rgb, eyeW, eyeH, spacing, aux, auxA, f.nowMs, alpha255)
        }

        canvas.restore()
    }

    // ---------------- 五官 ----------------

    private fun drawNose(
        canvas: Canvas,
        cfg: EyeConfig,
        rgb: Int,
        eyeW: Float,
        eyeH: Float,
        vis: Float,
        alpha255: Int,
    ) {
        val ny = eyeH * (0.30f + 0.16f * cfg.noseGap)
        val nw = eyeW * 0.16f
        val nh = eyeW * 0.12f
        val a = (alpha255 * vis.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        when (cfg.noseShape.lowercase()) {
            "oval" -> {
                fill.color = tintRgb(rgb, 1f)
                fill.alpha = a
                path.reset()
                path.addOval(-nw, ny - nh * 0.5f, nw, ny + nh * 0.55f, Path.Direction.CW)
                canvas.drawPath(path, fill)
            }
            "curve" -> {
                line.color = tintRgb(rgb, 1f)
                line.alpha = a
                line.strokeWidth = (eyeW * 0.065f).coerceAtLeast(2.2f)
                path.reset()
                path.moveTo(-nw * 0.9f, ny + nh * 0.2f)
                path.quadTo(0f, ny + nh * 0.8f, nw * 0.9f, ny + nh * 0.2f)
                canvas.drawPath(path, line)
            }
            else -> {
                // 圆角倒三角
                fill.color = tintRgb(rgb, 1f)
                fill.alpha = a
                path.reset()
                path.moveTo(-nw, ny - nh * 0.25f)
                path.quadTo(-nw * 0.55f, ny + nh * 0.95f, 0f, ny + nh)
                path.quadTo(nw * 0.55f, ny + nh * 0.95f, nw, ny - nh * 0.25f)
                path.quadTo(0f, ny - nh * 0.75f, -nw, ny - nh * 0.25f)
                path.close()
                canvas.drawPath(path, fill)
            }
        }
    }

    private fun drawMouth(
        canvas: Canvas,
        cfg: EyeConfig,
        rgb: Int,
        eyeW: Float,
        eyeH: Float,
        e: FaceExpression,
        a: Float,
    ) {
        val shape = MouthShape.from(cfg.mouthOverride) ?: e.mouth
        val alpha255 = (a * 255f * e.mouthAlpha.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
        if (alpha255 <= 2) return
        val my = eyeH * (0.70f * cfg.mouthGap) + e.mouthY * eyeH
        val mw = eyeW * 0.55f * e.width.coerceIn(0.3f, 2f) * cfg.mouthScale
        val lower = (e.corner.coerceIn(-1f, 1f)) * mw * 0.6f
        val liftL = lower * (1f + e.asym.coerceIn(-1f, 1f) * 0.55f)
        val liftR = lower * (1f - e.asym.coerceIn(-1f, 1f) * 0.55f)
        val curve = (0.55f + 0.45f * e.curve.coerceIn(0f, 1.5f))
        val open = e.open.coerceIn(0f, 1f)
        val sw = (h(eyeH) * 0.015f).coerceAtLeast(2.6f)

        when (shape) {
            MouthShape.NONE -> Unit
            MouthShape.SOFT, MouthShape.SMILE, MouthShape.FROWN -> {
                line.color = tintRgb(rgb, 1f)
                line.alpha = alpha255
                line.strokeWidth = sw
                path.reset()
                path.moveTo(-mw, my - liftL)
                path.cubicTo(
                    -mw * 0.45f, my + (liftL + liftR) * 0.5f * curve,
                    mw * 0.45f, my + (liftL + liftR) * 0.5f * curve,
                    mw, my - liftR,
                )
                canvas.drawPath(path, line)
            }
            MouthShape.PRESS -> {
                line.color = tintRgb(rgb, 0.95f)
                line.alpha = alpha255
                line.strokeWidth = (sw * 0.9f)
                path.reset()
                path.moveTo(-mw * 0.85f, my)
                path.cubicTo(-mw * 0.3f, my + eyeH * 0.006f, mw * 0.3f, my + eyeH * 0.006f, mw * 0.85f, my)
                canvas.drawPath(path, line)
            }
            MouthShape.POUT -> {
                line.color = tintRgb(rgb, 0.98f)
                line.alpha = alpha255
                line.strokeWidth = sw
                path.reset()
                path.moveTo(-mw, my - liftL * 0.4f)
                path.cubicTo(-mw * 0.6f, my + mw * 0.26f, -mw * 0.22f, my + mw * 0.10f, 0f, my)
                path.cubicTo(mw * 0.22f, my + mw * 0.10f, mw * 0.6f, my + mw * 0.26f, mw, my - liftR * 0.4f)
                canvas.drawPath(path, line)
            }
            MouthShape.W -> {
                line.color = tintRgb(rgb, 1f)
                line.alpha = alpha255
                line.strokeWidth = sw
                path.reset()
                path.moveTo(-mw, my - liftL * 0.3f)
                path.cubicTo(-mw * 0.68f, my + mw * 0.42f, -mw * 0.32f, my + mw * 0.42f, 0f, my)
                path.cubicTo(mw * 0.32f, my + mw * 0.42f, mw * 0.68f, my + mw * 0.42f, mw, my - liftR * 0.3f)
                canvas.drawPath(path, line)
            }
            MouthShape.O, MouthShape.TALK, MouthShape.GRIN, MouthShape.YAWN -> {
                drawOpenMouth(canvas, rgb, my, mw, eyeH, shape, open, liftL, liftR, alpha255, sw)
            }
        }
    }

    /** 张嘴：外层亮色轮廓 + 内层纯黑，形成「张开的嘴」；外内同时闭合到一条线。 */
    private fun drawOpenMouth(
        canvas: Canvas,
        rgb: Int,
        my: Float,
        mw: Float,
        eyeH: Float,
        shape: MouthShape,
        open: Float,
        liftL: Float,
        liftR: Float,
        alpha255: Int,
        ring: Float,
    ) {
        val ow = when (shape) {
            MouthShape.O -> mw * (0.50f + 0.10f * open)
            MouthShape.TALK -> mw * (0.46f + 0.12f * open)
            MouthShape.YAWN -> mw * 0.72f
            else -> mw * (0.80f + 0.12f * open)
        }
        val oh = (eyeH * when (shape) {
            MouthShape.O -> 0.42f
            MouthShape.TALK -> 0.44f
            MouthShape.YAWN -> 0.58f
            else -> 0.46f
        } * open).coerceAtLeast(ring * 1.2f)
        val top = my - oh * 0.22f
        val bot = my + oh * 0.78f

        path.reset()
        when (shape) {
            MouthShape.O, MouthShape.TALK, MouthShape.YAWN ->
                path.addOval(-ow, top, ow, bot, Path.Direction.CW)
            else -> {
                // 笑口：上缘浅、下缘深
                path.moveTo(-ow, my - liftL * 0.25f)
                path.cubicTo(-ow * 0.45f, top, ow * 0.45f, top, ow, my - liftR * 0.25f)
                path.cubicTo(ow * 0.55f, bot, -ow * 0.55f, bot, -ow, my - liftL * 0.25f)
                path.close()
            }
        }
        fill.color = tintRgb(rgb, 0.98f)
        fill.alpha = alpha255
        canvas.drawPath(path, fill)

        // 内部负空间：按环宽内缩
        inner.set(path)
        val inset = ring
        val sx = ((ow * 2f - inset * 2f) / (ow * 2f)).coerceIn(0.2f, 0.95f)
        val sy = ((bot - top - inset * 2f) / (bot - top)).coerceIn(0.2f, 0.95f)
        canvas.save()
        canvas.translate(0f, (top + bot) * 0.5f)
        canvas.scale(sx, sy)
        canvas.translate(0f, -(top + bot) * 0.5f)
        ink.alpha = alpha255
        canvas.drawPath(inner, ink)
        canvas.restore()
    }

    private fun drawBrows(
        canvas: Canvas,
        cfg: EyeConfig,
        rgb: Int,
        eyeW: Float,
        eyeH: Float,
        spacing: Float,
        e: FaceExpression,
        alpha255: Int,
    ) {
        val browA = (e.brow.coerceIn(0f, 1f) * cfg.browShow).coerceIn(0f, 1f)
        if (browA <= 0.04f) return
        line.color = tintRgb(rgb, 0.86f)
        line.alpha = (alpha255 * browA).toInt().coerceIn(0, 255)
        line.strokeWidth = (eyeW * 0.075f).coerceAtLeast(2.4f)
        val bw = eyeW * 0.50f
        val baseY = -eyeH * (0.66f * cfg.browGap) - e.browY * eyeH * 0.6f
        val innerOff = e.browInner.coerceIn(-1f, 1f) * eyeH * 0.13f
        val asym = e.browAsym.coerceIn(-1f, 1f) * eyeH * 0.14f
        // 左眉：外端 → 内端
        val lOuterY = baseY
        val lInnerY = baseY + innerOff
        path.reset()
        path.moveTo(-spacing * 0.5f - bw, lOuterY)
        path.quadTo(-spacing * 0.5f, min(lOuterY, lInnerY) - eyeH * 0.07f, -spacing * 0.5f + bw, lInnerY)
        canvas.drawPath(path, line)
        // 右眉：内端 → 外端（疑惑时单侧上扬）
        val rOuterY = baseY - asym
        val rInnerY = baseY + innerOff - asym * 0.35f
        path.reset()
        path.moveTo(spacing * 0.5f - bw, rInnerY)
        path.quadTo(spacing * 0.5f, min(rOuterY, rInnerY) - eyeH * 0.07f, spacing * 0.5f + bw, rOuterY)
        canvas.drawPath(path, line)
    }

    private fun drawCheeks(
        canvas: Canvas,
        cfg: EyeConfig,
        rgb: Int,
        eyeW: Float,
        eyeH: Float,
        spacing: Float,
        intensity: Float,
        alpha255: Int,
    ) {
        val k = intensity.coerceIn(0f, 1f) * cfg.cheekShow
        line.color = tintRgb(rgb, 0.76f)
        line.alpha = (alpha255 * k * 0.8f).toInt().coerceIn(0, 255)
        line.strokeWidth = (eyeW * 0.055f).coerceAtLeast(1.8f)
        val by = eyeH * 0.34f
        val bx = spacing * 0.5f + eyeW * 0.58f
        val len = eyeW * 0.16f * (0.8f + k * 0.4f)
        for (side in 0..1) {
            val sign = if (side == 0) -1f else 1f
            for (i in -1..1) {
                val t = i * eyeW * 0.085f
                path.reset()
                path.moveTo(sign * (bx + t), by - len)
                path.lineTo(sign * (bx + t + len * 0.45f), by + len)
                canvas.drawPath(path, line)
            }
        }
    }

    /** 辅助元素：眼泪 / 汗滴 / 爱心 / 星星 / 睡眠泡泡，均为极简几何形。 */
    private fun drawAux(
        canvas: Canvas,
        rgb: Int,
        eyeW: Float,
        eyeH: Float,
        spacing: Float,
        aux: AuxElement,
        auxA: Float,
        now: Long,
        alpha255: Int,
    ) {
        val t = (now % 100000L) / 1000f
        val k = auxA.coerceIn(0f, 1f)
        fill.color = tintRgb(rgb, 0.95f)
        fill.alpha = (alpha255 * k).toInt().coerceIn(0, 255)
        line.color = tintRgb(rgb, 0.9f)
        line.alpha = fill.alpha
        line.strokeWidth = (eyeW * 0.05f).coerceAtLeast(1.6f)
        when (aux) {
            AuxElement.NONE -> Unit
            AuxElement.TEAR -> {
                // 右眼角外下方一滴泪，缓慢下滑（画在眼睛外侧，避免与眼睛同色看不见）
                val slide = (sin(t * 0.9f) * 0.5f + 0.5f) * eyeH * 0.10f
                val tx = spacing * 0.5f + eyeW * 0.58f
                val ty = eyeH * 0.24f + slide
                val r = eyeW * 0.06f
                path.reset()
                path.addOval(tx - r, ty - r * 0.8f, tx + r, ty + r * 1.2f, Path.Direction.CW)
                canvas.drawPath(path, fill)
            }
            AuxElement.SWEAT -> {
                // 右上方一颗汗滴，轻微上下浮动
                val bob = sin(t * 1.6f) * eyeH * 0.01f
                val sx = spacing * 0.5f + eyeW * 0.62f
                val sy = -eyeH * 0.46f + bob
                val r = eyeW * 0.06f
                path.reset()
                path.moveTo(sx, sy - r * 1.5f)
                path.cubicTo(sx + r * 0.95f, sy - r * 0.2f, sx + r * 0.9f, sy + r, sx, sy + r)
                path.cubicTo(sx - r * 0.9f, sy + r, sx - r * 0.95f, sy - r * 0.2f, sx, sy - r * 1.5f)
                path.close()
                canvas.drawPath(path, fill)
            }
            AuxElement.HEART -> {
                // 脸颊旁一颗小爱心，缓慢上浮并轻微呼吸
                val bob = sin(t * 1.2f) * eyeH * 0.03f
                val hx = spacing * 0.5f + eyeW * 0.82f
                val hy = eyeH * 0.02f + bob
                val r = eyeW * 0.085f
                path.reset()
                path.moveTo(hx, hy + r * 0.95f)
                path.cubicTo(hx - r * 1.6f, hy - r * 0.25f, hx - r * 0.55f, hy - r * 1.25f, hx, hy - r * 0.35f)
                path.cubicTo(hx + r * 0.55f, hy - r * 1.25f, hx + r * 1.6f, hy - r * 0.25f, hx, hy + r * 0.95f)
                path.close()
                canvas.drawPath(path, fill)
            }
            AuxElement.STAR -> {
                // 双眼前上方的小四角星，交替闪
                for (i in 0..1) {
                    val phase = sin(t * 1.8f + i * 1.7f) * 0.5f + 0.5f
                    val sxp = (if (i == 0) -1f else 1f) * (spacing * 0.5f + eyeW * 0.34f)
                    val syp = -eyeH * (0.42f + 0.16f * phase)
                    val r = eyeW * (0.07f + 0.03f * phase)
                    fill.alpha = (alpha255 * k * (0.45f + 0.55f * phase)).toInt().coerceIn(0, 255)
                    starPath(path, sxp, syp, r)
                    canvas.drawPath(path, fill)
                }
                fill.alpha = (alpha255 * k).toInt().coerceIn(0, 255)
            }
            AuxElement.BUBBLE -> {
                // 睡眠呼吸泡泡：两个小圆缓慢上升
                for (i in 0..1) {
                    val ph = ((t * 0.35f + i * 0.5f) % 1f)
                    val r = eyeW * (0.045f + 0.020f * i)
                    val bxp = spacing * 0.5f + eyeW * (0.55f + 0.14f * ph)
                    val byp = -eyeH * (0.35f + 0.45f * ph)
                    fill.alpha = (alpha255 * k * (1f - ph) * 0.9f).toInt().coerceIn(0, 255)
                    path.reset()
                    path.addOval(bxp - r, byp - r, bxp + r, byp + r, Path.Direction.CW)
                    canvas.drawPath(path, fill)
                }
                fill.alpha = (alpha255 * k).toInt().coerceIn(0, 255)
            }
        }
    }

    private fun starPath(path: Path, cx: Float, cy: Float, r: Float) {
        path.reset()
        val r2 = r * 0.34f
        path.moveTo(cx, cy - r)
        path.quadTo(cx + r2 * 0.6f, cy - r2 * 0.6f, cx + r, cy)
        path.quadTo(cx + r2 * 0.6f, cy + r2 * 0.6f, cx, cy + r)
        path.quadTo(cx - r2 * 0.6f, cy + r2 * 0.6f, cx - r, cy)
        path.quadTo(cx - r2 * 0.6f, cy - r2 * 0.6f, cx, cy - r)
        path.close()
    }

    /** 情绪带来的耳朵出现程度（耳朵属于「必要时出现」的元素）。 */
    private fun earShowFor(emotion: Emotion, k: Float): Float = when (emotion) {
        Emotion.CURIOUS, Emotion.SURPRISED, Emotion.EXCITED -> 1f * k
        Emotion.PLAYFUL, Emotion.HAPPY -> 0.55f * k
        Emotion.DOTING -> 0.4f * k
        else -> 0f
    }

    private fun h(eyeH: Float): Float = eyeH / 0.30f

    /** 耳朵：从根部向上的圆润叶片形。 */
    private fun earPath(path: Path, w: Float, len: Float) {
        path.reset()
        path.moveTo(0f, 0f)
        path.cubicTo(-w * 0.62f, -len * 0.28f, -w * 0.36f, -len * 0.96f, 0f, -len)
        path.cubicTo(w * 0.36f, -len * 0.96f, w * 0.62f, -len * 0.28f, 0f, 0f)
        path.close()
    }
}
