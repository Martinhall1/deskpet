package com.deskpet.eyes.engine.character

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import com.deskpet.eyes.engine.EyeConfig
import com.deskpet.eyes.engine.RenderMode

/**
 * 方案C：极简全身小狗。
 *
 * 全部由 Path / Bezier 曲线实时生成，单一主色 + 同色系明暗区分层次：
 * 尾巴 → 身体 → 前腿脚掌 → 耳朵 → 头 → 眼睛（复用眼睛引擎，纯黑负空间）→ 鼻子与嘴。
 *
 * 分层变换：头 / 耳 / 尾 / 四肢各自独立变换，角度由 PetRig 的弹簧阻尼驱动，
 * 所以头歪动时耳朵会滞后回弹、跳跃时身体先压缩再舒展。
 */
class PuppyRenderer : CharacterRenderer {
    private val path = Path()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        isDither = true
    }
    private val inkFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFF000000.toInt()
    }
    private val inkLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = 0xFF000000.toInt()
    }

    private var shader: LinearGradient? = null
    private var shaderKey = ""
    private val shaderMatrix = Matrix()
    /** 当前帧是否使用渐变着色 */
    private var useShader = false
    /** 当前帧主色（纯色模式下直接算明暗） */
    private var lastRgb = 0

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
        val a = (f.alphaMul * cfg.brightness.coerceIn(0f, 1f)).coerceIn(0f, 1f)
        if (a <= 0.004f) return
        val rgb = cfg.color and 0xFFFFFF
        val alpha255 = (a * 255f).toInt().coerceIn(0, 255)
        useShader = ensureShader(rgb, cfg.renderMode, cfg.gradientStrength)

        val hh = h * 0.70f                        // 角色尺度基准
        val headR = hh * 0.240f * o.headScale     // 大脑袋半径
        val groundY = h * 0.5f + hh * 0.44f       // 脚下基准线
        val bodyRy = hh * 0.200f * o.bodySquash * (1f - o.tuck * 0.16f)
        val bodyRx = hh * 0.225f * (2f - o.bodySquash) * (1f + o.tuck * 0.10f)
        val bodyCy = groundY - bodyRy * 1.22f
        val bodyCx = w * 0.5f
        val headCx = bodyCx + o.headX * w + f.gazeX * h * 0.008f
        val headCy = bodyCy - bodyRy * 0.78f - headR * 0.80f + o.headY * h + o.headBury * h * 0.030f
        val tilt = o.headTilt + f.gazeX * 2.2f

        f.headCx = headCx
        f.headCy = headCy
        f.headR = headR * 1.15f

        // 尾巴：绕尾根旋转，摆幅由 rig 叠加
        canvas.save()
        canvas.translate(bodyCx + bodyRx * 0.72f, bodyCy - bodyRy * 0.16f + o.tuck * hh * 0.10f)
        canvas.rotate(o.tailAngle)
        tailPath(path, hh * 0.235f, hh * 0.078f)
        shapeMatrix(-hh * 0.10f, hh * 0.16f)
        shade(0.88f, alpha255)
        canvas.drawPath(path, paint)
        canvas.restore()

        // 身体：同色系极轻上下渐变，给出体积感
        path.reset()
        path.addOval(bodyCx - bodyRx, bodyCy - bodyRy, bodyCx + bodyRx, bodyCy + bodyRy, Path.Direction.CW)
        shapeMatrix(bodyCy, bodyRy)
        shade(0.90f, alpha255)
        canvas.drawPath(path, paint)

        drawLegs(canvas, alpha255, bodyCx, bodyCy, bodyRx, bodyRy, groundY, hh, o)

        // 头部整体变换（歪头 / 抬降 / 靠近）
        canvas.save()
        canvas.translate(headCx, headCy)
        canvas.rotate(tilt)

        // 耳朵：耳根在头侧上方，默认垂在头两侧；竖起时向上外方翻转成「立耳」
        val earLen = headR * (1.12f - o.earLift * 0.16f)
        val earW = headR * 0.54f
        val earAngleL = (30f + o.earL * 1.0f + o.earLift * 78f).coerceIn(6f, 158f)
        val earAngleR = (30f + o.earR * 1.0f + o.earLift * 78f).coerceIn(6f, 158f)
        shade(0.80f, alpha255)
        canvas.save()
        canvas.translate(-headR * 0.80f, -headR * 0.42f)
        canvas.rotate(earAngleL)
        earPath(path, earW, earLen)
        shapeMatrix(earLen * 0.5f, earLen * 0.5f)
        canvas.drawPath(path, paint)
        canvas.restore()
        canvas.save()
        canvas.translate(headR * 0.80f, -headR * 0.42f)
        canvas.scale(-1f, 1f)
        canvas.rotate(earAngleR)
        earPath(path, earW, earLen)
        shapeMatrix(earLen * 0.5f, earLen * 0.5f)
        canvas.drawPath(path, paint)
        canvas.restore()

        // 头：略宽于高，圆润饱满
        path.reset()
        path.addOval(-headR * 1.06f, -headR * 0.97f, headR * 1.06f, headR * 0.97f, Path.Direction.CW)
        shapeMatrix(0f, headR * 0.97f)
        shade(1f, alpha255)
        canvas.drawPath(path, paint)

        // 眼睛：复用 Phase 1.5 的形态 / 眨眼 / 视线引擎（黑色负空间）
        eyes.draw(
            canvas,
            headR * 0.44f * o.eyeScale,
            headR * 0.56f * o.eyeScale,
            headR * 0.92f,
            -headR * 0.14f,
            a,
        )

        drawNoseMouth(canvas, headR, o.mouthOpen)
        canvas.restore()
    }

    /** 同色系明暗：渐变模式下用 alpha 调制（纯黑底上等价于压暗），纯色模式下直接调亮度。 */
    private fun shade(shade: Float, alpha255: Int) {
        if (useShader) {
            paint.shader = shader
            paint.alpha = (alpha255 * shade).toInt().coerceIn(0, 255)
        } else {
            paint.shader = null
            paint.color = tintRgb(lastRgb, shade)
            paint.alpha = alpha255
        }
    }

    private fun shapeMatrix(cy: Float, halfH: Float) {
        if (!useShader) return
        shaderMatrix.setScale(1f, halfH.coerceAtLeast(1f))
        shaderMatrix.postTranslate(0f, cy)
        shader?.setLocalMatrix(shaderMatrix)
    }

    private fun ensureShader(rgb: Int, mode: RenderMode, g: Float): Boolean {
        lastRgb = rgb
        if (mode == RenderMode.SOLID) {
            shader = null
            return false
        }
        val strength = g.coerceIn(0f, 1.5f)
        val key = "$rgb|${mode.id}|${(strength * 100).toInt()}"
        if (key != shaderKey) {
            shaderKey = key
            val lift = 0.05f + 0.09f * strength
            val drop = 0.10f + 0.09f * strength
            shader = LinearGradient(
                0f, -1f, 0f, 1f,
                intArrayOf(
                    tintRgb(rgb, 1f + lift),
                    rgb or (0xFF shl 24),
                    tintRgb(rgb, 1f - drop),
                ),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        return true
    }

    private fun drawLegs(
        canvas: Canvas,
        alpha255: Int,
        bodyCx: Float,
        bodyCy: Float,
        bodyRx: Float,
        bodyRy: Float,
        groundY: Float,
        hh: Float,
        o: PetParam,
    ) {
        val legW = hh * 0.115f
        val spread = o.legSpread * bodyRx * 0.35f + o.tuck * bodyRx * 0.22f
        // 趴下 / 蜷缩时四脚收起来，只留一点点脚掌
        val retract = o.tuck * 0.72f
        for (i in 0..1) {
            val sign = if (i == 0) -1f else 1f
            val paw = if (i == 0) o.pawL else o.pawR
            val lx = bodyCx + sign * (bodyRx * 0.46f + spread)
            val top = bodyCy + bodyRy * 0.40f
            val bottom = groundY - paw * hh * 0.16f - (groundY - top) * retract
            if (bottom - top < legW * 0.8f) continue
            path.reset()
            path.addRoundRect(
                lx - legW * 0.5f, top, lx + legW * 0.5f, bottom,
                legW * 0.46f, legW * 0.46f, Path.Direction.CW,
            )
            shade(0.96f, alpha255)
            canvas.drawPath(path, paint)
            // 脚掌：略宽的圆润椭圆
            path.reset()
            path.addOval(
                lx - legW * 0.66f, bottom - legW * 0.58f,
                lx + legW * 0.66f, bottom + legW * 0.10f, Path.Direction.CW,
            )
            canvas.drawPath(path, paint)
        }
    }

    /** 鼻子与嘴：纯黑负空间，不加任何装饰。 */
    private fun drawNoseMouth(canvas: Canvas, headR: Float, mouthOpen: Float) {
        val ny = headR * 0.20f
        val nw = headR * 0.17f
        val nh = headR * 0.14f
        path.reset()
        path.moveTo(-nw, ny)
        path.quadTo(-nw * 0.55f, ny + nh * 1.30f, 0f, ny + nh)
        path.quadTo(nw * 0.55f, ny + nh * 1.30f, nw, ny)
        path.quadTo(0f, ny - nh * 0.60f, -nw, ny)
        path.close()
        canvas.drawPath(path, inkFill)

        val my = ny + nh * 1.00f
        if (mouthOpen > 0.3f) {
            path.reset()
            val mo = mouthOpen.coerceIn(0f, 1f)
            path.addOval(
                -headR * 0.12f, my - headR * 0.02f,
                headR * 0.12f, my + headR * 0.02f + headR * 0.28f * mo, Path.Direction.CW,
            )
            canvas.drawPath(path, inkFill)
        } else {
            inkLine.strokeWidth = (headR * 0.055f).coerceAtLeast(1.2f)
            path.reset()
            path.moveTo(-headR * 0.20f, my)
            path.quadTo(-headR * 0.10f, my + headR * 0.12f, 0f, my)
            path.quadTo(headR * 0.10f, my + headR * 0.12f, headR * 0.20f, my)
            canvas.drawPath(path, inkLine)
        }
    }

    /** 耳朵：从耳根向下垂的水滴形。 */
    private fun earPath(path: Path, w: Float, len: Float) {
        path.reset()
        path.moveTo(-w * 0.5f, 0f)
        path.cubicTo(-w * 0.68f, len * 0.52f, -w * 0.34f, len, 0f, len)
        path.cubicTo(w * 0.34f, len, w * 0.68f, len * 0.52f, w * 0.5f, 0f)
        path.close()
    }

    /** 尾巴：从尾根向右上翘起的锥形曲线。 */
    private fun tailPath(path: Path, len: Float, wid: Float) {
        path.reset()
        path.moveTo(0f, -wid)
        path.cubicTo(
            len * 0.34f, -wid - len * 0.20f,
            len * 0.72f, -len * 0.42f,
            len * 0.98f, -len * 0.80f,
        )
        path.cubicTo(
            len * 0.90f, -len * 0.62f,
            len * 0.68f, -len * 0.20f,
            0f, wid * 0.9f,
        )
        path.close()
    }
}
