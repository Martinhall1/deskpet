package com.deskpet.eyes.engine.character

import android.graphics.Canvas
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeConfig

/**
 * 眼睛绘制回调。角色渲染器先把画布平移到「头部局部坐标」并旋转，
 * 再回调这里绘制双眼 —— 这样眼睛的形变 / 眨眼 / 视线逻辑完全复用现有引擎，
 * 角色只负责决定眼睛画在哪里、多大。
 *
 * @param eyeY 眼睛中心的局部 Y 坐标
 * @param alpha 整体透明度（0..1），用于睡眠渐黑
 */
fun interface EyePainter {
    fun draw(canvas: Canvas, eyeW: Float, eyeH: Float, spacing: Float, eyeY: Float, alpha: Float)
}

/** 一帧角色绘制所需的上下文（复用对象，逐帧覆盖写）。 */
class CharacterFrame {
    var screenW = 0f
    var screenH = 0f
    var alphaMul = 1f
    var gazeX = 0f
    var gazeY = 0f
    var blink = 0f
    var emotion = Emotion.NEUTRAL
    var intensity = 1f
    var pose = PetPose.IDLE
    var nowMs = 0L

    /** 输出：头部屏幕坐标与半径，供触摸命中判定使用 */
    var headCx = 0f
    var headCy = 0f
    var headR = 0f
}

/** 角色渲染器：所有形态均由代码实时生成，不使用任何预制图片 / 序列帧。 */
interface CharacterRenderer {
    fun draw(
        canvas: Canvas,
        cfg: EyeConfig,
        f: CharacterFrame,
        rig: PetRig,
        face: FaceLayer,
        eyes: EyePainter,
    )
}

/** 同色系明暗：按倍率调整颜色亮度，保持单一主色。 */
internal fun tintRgb(rgb: Int, mul: Float): Int {
    val m = mul.coerceIn(0f, 1.6f)
    val r = ((rgb shr 16 and 0xFF) * m).toInt().coerceIn(0, 255)
    val g = ((rgb shr 8 and 0xFF) * m).toInt().coerceIn(0, 255)
    val b = ((rgb and 0xFF) * m).toInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}
