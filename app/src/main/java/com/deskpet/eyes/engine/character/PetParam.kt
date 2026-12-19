package com.deskpet.eyes.engine.character

import java.util.Arrays

/**
 * 角色姿态参数。全部是「屏幕比例 / 角度 / 系数」，与分辨率无关，逐帧复用不产生垃圾。
 *
 * 用 FloatArray 存储是为了让弹簧阻尼积分可以按通道统一推进（逐帧零分配）。
 * 角度单位为度，位移单位为屏幕比例（headX 以屏宽为基准，headY 以屏高为基准）。
 */
class PetParam {
    val v = FloatArray(SIZE)

    /** 头部水平位移（屏宽比例） */
    var headX: Float get() = v[HEAD_X]; set(value) { v[HEAD_X] = value }

    /** 头部垂直位移（屏高比例，正值向下） */
    var headY: Float get() = v[HEAD_Y]; set(value) { v[HEAD_Y] = value }

    /** 头部倾斜角（正=顺时针） */
    var headTilt: Float get() = v[HEAD_TILT]; set(value) { v[HEAD_TILT] = value }

    var headScale: Float get() = v[HEAD_SCALE]; set(value) { v[HEAD_SCALE] = value }

    /** 身体纵向压缩系数（1=正常，<1 压扁；跳跃落地时收缩） */
    var bodySquash: Float get() = v[BODY_SQUASH]; set(value) { v[BODY_SQUASH] = value }

    var bodyLean: Float get() = v[BODY_LEAN]; set(value) { v[BODY_LEAN] = value }

    /** 左耳角度（正=向外/向上抬起） */
    var earL: Float get() = v[EAR_L]; set(value) { v[EAR_L] = value }

    var earR: Float get() = v[EAR_R]; set(value) { v[EAR_R] = value }

    /** 耳朵整体竖起程度 0..1 */
    var earLift: Float get() = v[EAR_LIFT]; set(value) { v[EAR_LIFT] = value }

    /** 尾巴基础角度（正=向上翘） */
    var tailAngle: Float get() = v[TAIL_ANGLE]; set(value) { v[TAIL_ANGLE] = value }

    /** 摇尾幅度 0..1 */
    var tailWag: Float get() = v[TAIL_WAG]; set(value) { v[TAIL_WAG] = value }

    /** 左前爪抬起 0..1 */
    var pawL: Float get() = v[PAW_L]; set(value) { v[PAW_L] = value }

    var pawR: Float get() = v[PAW_R]; set(value) { v[PAW_R] = value }

    /** 四肢张开 0..1 */
    var legSpread: Float get() = v[LEG_SPREAD]; set(value) { v[LEG_SPREAD] = value }

    /** 趴下 / 蜷缩 0..1 */
    var tuck: Float get() = v[TUCK]; set(value) { v[TUCK] = value }

    /** 眼睛额外睁开量：正=睁大，负=眯眼/闭眼 */
    var eyeOpen: Float get() = v[EYE_OPEN]; set(value) { v[EYE_OPEN] = value }

    var eyeScale: Float get() = v[EYE_SCALE]; set(value) { v[EYE_SCALE] = value }

    /** 嘴张开 0..1 */
    var mouthOpen: Float get() = v[MOUTH_OPEN]; set(value) { v[MOUTH_OPEN] = value }

    /** 嘴角幅度：正=微笑，负=下撇 */
    var smile: Float get() = v[SMILE]; set(value) { v[SMILE] = value }

    /** 害羞时把头埋低 0..1 */
    var headBury: Float get() = v[HEAD_BURY]; set(value) { v[HEAD_BURY] = value }

    fun reset() {
        Arrays.fill(v, 0f)
        v[HEAD_SCALE] = 1f
        v[EYE_SCALE] = 1f
        v[BODY_SQUASH] = 1f
    }

    fun copyFrom(other: PetParam) {
        System.arraycopy(other.v, 0, v, 0, SIZE)
    }

    companion object {
        const val HEAD_X = 0
        const val HEAD_Y = 1
        const val HEAD_TILT = 2
        const val HEAD_SCALE = 3
        const val BODY_SQUASH = 4
        const val BODY_LEAN = 5
        const val EAR_L = 6
        const val EAR_R = 7
        const val EAR_LIFT = 8
        const val TAIL_ANGLE = 9
        const val TAIL_WAG = 10
        const val PAW_L = 11
        const val PAW_R = 12
        const val LEG_SPREAD = 13
        const val TUCK = 14
        const val EYE_OPEN = 15
        const val EYE_SCALE = 16
        const val MOUTH_OPEN = 17
        const val SMILE = 18
        const val HEAD_BURY = 19
        const val SIZE = 20
    }
}
