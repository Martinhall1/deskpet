package com.deskpet.eyes.engine.character

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeConfig
import kotlin.math.min

/**
 * 方案B：极简完整面部。
 *
 * 以主视觉眼睛为骨架，按情绪「必要时」补上小嘴巴、眉毛、耳朵与极少量的情绪辅助元素，
 * 五官不必始终全部出现 —— 大部分时间只有眼睛和小嘴，情绪强烈时才临时长耳朵。
 * 所有元素都是 Path 实时绘制，纯黑背景 + 单一主色。
 */
class FaceRenderer : CharacterRenderer {
    private val path = Path()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        isDither = true
    }

    /** 表情 → 五官参数（当前帧计算，避免分配对象）。 */
    private var smile = 0f
    private var mouthOpen = 0f
    private var brow = 0f
    private var browTilt = 0f
    private var earShow = 0f
    private var blush = 0f

    override fun draw(canvas: Canvas, cfg: EyeConfig, f: CharacterFrame, rig: PetRig, eyes: EyePainter) {
        val w = f.screenW
        val h = f.screenH
        if (w <= 0f || h <= 0f) return
        val o = rig.out
        val a = (f.alphaMul * cfg.brightness.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        if (a <= 0.004f) return
        val rgb = cfg.color and 0xFFFFFF
        val alpha255 = (a * 255f).toInt().coerceIn(0, 255)

        val eyeH = h * 0.30f * o.eyeScale
        val eyeW = eyeH * 0.80f
        val spacing = min(w * 0.265f, eyeW * 2.45f)
        val cx = w * 0.5f + o.headX * w + f.gazeX * h * 0.008f
        val cy = h * 0.455f + o.headY * h + o.headBury * h * 0.035f
        val tilt = o.headTilt + f.gazeX * 2.0f

        f.headCx = cx
        f.headCy = cy
        f.headR = maxOf(eyeH * 1.05f, spacing * 0.5f + eyeW * 0.55f)

        computeExpr(f.emotion, f.intensity)
        // 姿态也可以临时「长出」耳朵（聆听 / 竖起 / 好奇），与情绪取较大值
        earShow = maxOf(earShow, o.earLift.coerceIn(0f, 1f))
        mouthOpen = maxOf(mouthOpen, o.mouthOpen)
        smile = (smile + o.smile * 0.5f).coerceIn(-1f, 1f)
        brow = (brow - o.headBury * 0.5f).coerceIn(0f, 1f)

        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(tilt)

        // 耳朵（情绪强烈或聆听时出现，平时不画；耳根藏在眼睛后，看起来是从眼后长出来的）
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

        // 眼睛（复用现有引擎）
        eyes.draw(canvas, eyeW, eyeH, spacing, 0f, a)

        // 眉毛：只在需要时出现
        if (brow > 0.05f) {
            line.color = tintRgb(rgb, 0.82f)
            line.alpha = (alpha255 * brow.coerceIn(0f, 1f)).toInt().coerceIn(0, 255)
            line.strokeWidth = (h * 0.0075f).coerceAtLeast(2f)
            val bw = eyeW * 0.52f
            val by = -eyeH * 0.68f
            val t = browTilt * 0.5f
            path.reset()
            path.moveTo(-spacing * 0.5f - bw, by + t)
            path.quadTo(-spacing * 0.5f, by - brow * eyeH * 0.05f + t * 0.6f, -spacing * 0.5f + bw, by - t)
            canvas.drawPath(path, line)
            path.reset()
            path.moveTo(spacing * 0.5f - bw, by - t)
            path.quadTo(spacing * 0.5f, by - brow * eyeH * 0.05f + t * 0.6f, spacing * 0.5f + bw, by + t)
            canvas.drawPath(path, line)
        }

        // 小嘴巴：闭合时是一条柔和弧线，张开时是一个圆润小口
        val my = eyeH * 0.72f
        val mw = eyeW * 0.58f
        if (mouthOpen > 0.22f) {
            val mo = mouthOpen.coerceIn(0f, 1f)
            fill.color = tintRgb(rgb, 0.95f)
            fill.alpha = alpha255
            path.reset()
            path.addOval(
                -mw * 0.62f, my - eyeH * 0.05f,
                mw * 0.62f, my + eyeH * 0.05f + eyeH * 0.26f * mo, Path.Direction.CW,
            )
            canvas.drawPath(path, fill)
        } else {
            line.color = tintRgb(rgb, 1f)
            line.alpha = alpha255
            line.strokeWidth = (h * 0.011f).coerceAtLeast(2.4f)
            val k = smile * mw * 0.46f
            path.reset()
            path.moveTo(-mw, my - k)
            path.quadTo(0f, my + k * 0.95f, mw, my - k)
            canvas.drawPath(path, line)
        }

        // 情绪辅助元素：害羞 / 开心时脸颊两道极短弧线
        if (blush > 0.05f) {
            line.color = tintRgb(rgb, 0.72f)
            line.alpha = (alpha255 * blush.coerceIn(0f, 1f) * 0.85f).toInt().coerceIn(0, 255)
            line.strokeWidth = (h * 0.006f).coerceAtLeast(1.6f)
            val by = eyeH * 0.42f
            val bx = spacing * 0.5f + eyeW * 0.52f
            for (i in 0..1) {
                val sign = if (i == 0) -1f else 1f
                path.reset()
                path.moveTo(sign * bx, by - eyeW * 0.10f)
                path.quadTo(sign * (bx + eyeW * 0.10f), by, sign * bx, by + eyeW * 0.10f)
                canvas.drawPath(path, line)
            }
        }

        canvas.restore()
    }

    private fun computeExpr(e: Emotion, rawK: Float) {
        val k = rawK.coerceIn(0f, 1f)
        smile = 0.18f
        mouthOpen = 0f
        brow = 0f
        browTilt = 0f
        earShow = 0f
        blush = 0f
        when (e) {
            Emotion.NEUTRAL -> {
                smile = 0.18f
            }
            Emotion.HAPPY -> {
                smile = 0.85f * k
                mouthOpen = 0.20f * k
                earShow = 0.35f * k
                blush = 0.25f * k
            }
            Emotion.CURIOUS -> {
                smile = 0.30f * k
                mouthOpen = 0.14f * k
                brow = 0.55f * k
                browTilt = -5f * k
                earShow = 0.9f * k
            }
            Emotion.CONFUSED -> {
                smile = -0.28f * k
                mouthOpen = 0.10f * k
                brow = 0.55f * k
                browTilt = 7f * k
                earShow = 0.3f * k
            }
            Emotion.SURPRISED -> {
                smile = 0.05f
                mouthOpen = 0.85f * k
                brow = 0.9f * k
                earShow = 1f * k
            }
            Emotion.SAD -> {
                smile = -0.75f * k
                mouthOpen = 0.06f * k
                brow = 0.7f * k
                browTilt = 9f * k
            }
            Emotion.SLEEPY -> {
                smile = -0.12f * k
                mouthOpen = 0.38f * k
                brow = 0.3f * k
                browTilt = 4f * k
            }
            Emotion.SLEEPING -> {
                smile = 0.05f
                mouthOpen = 0.14f
            }
            Emotion.EXCITED -> {
                smile = 0.9f * k
                mouthOpen = 0.5f * k
                brow = 0.7f * k
                earShow = 0.8f * k
                blush = 0.3f * k
            }
            Emotion.SHY -> {
                smile = 0.35f * k
                mouthOpen = 0.06f * k
                brow = 0.35f * k
                browTilt = -4f * k
                earShow = 0.15f * k
                blush = 1f * k
            }
            Emotion.CONCERNED -> {
                smile = -0.35f * k
                mouthOpen = 0.06f * k
                brow = 0.6f * k
                browTilt = 8f * k
                earShow = 0.2f * k
            }
            Emotion.ANGRY -> {
                smile = -0.55f * k
                mouthOpen = 0.18f * k
                brow = 0.85f * k
                browTilt = -13f * k
                earShow = 0.1f * k
            }
            Emotion.PLAYFUL -> {
                smile = 0.75f * k
                mouthOpen = 0.32f * k
                brow = 0.32f * k
                browTilt = -6f * k
                earShow = 0.45f * k
                blush = 0.15f * k
            }
            Emotion.RELAXED -> {
                smile = 0.42f * k
                brow = 0.12f * k
            }
        }
    }

    /** 耳朵：从根部向上的圆润叶片形。 */
    private fun earPath(path: Path, w: Float, len: Float) {
        path.reset()
        path.moveTo(0f, 0f)
        path.cubicTo(-w * 0.62f, -len * 0.28f, -w * 0.36f, -len * 0.96f, 0f, -len)
        path.cubicTo(w * 0.36f, -len * 0.96f, w * 0.62f, -len * 0.28f, 0f, 0f)
        path.close()
    }
}
