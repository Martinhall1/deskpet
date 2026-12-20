package com.deskpet.eyes.engine.character

import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.VoiceVisualState

/** 嘴型：全部由 Bezier 参数化生成，切换时通过张开度/宽度/可见度连续过渡。 */
enum class MouthShape {
    NONE, SOFT, SMILE, GRIN, W, O, FROWN, POUT, PRESS, YAWN, TALK;

    companion object {
        fun from(value: String?): MouthShape? {
            val v = value?.trim()?.uppercase() ?: return null
            return entries.firstOrNull { it.name == v }
        }
    }
}

/** 情绪辅助元素：只在特定情绪下短暂出现，不同时堆叠。 */
enum class AuxElement(val id: String) {
    NONE("none"),
    TEAR("tear"),
    SWEAT("sweat"),
    HEART("heart"),
    STAR("star"),
    BUBBLE("bubble");

    companion object {
        fun from(value: String?): AuxElement {
            val v = value?.trim()?.lowercase() ?: return NONE
            return entries.firstOrNull { it.id == v || it.name.equals(v, true) } ?: NONE
        }
    }
}

/**
 * 面部表情参数（15 个通道）。
 *
 * 用 FloatArray 存储是为了让 FaceLayer 的弹簧积分可以按通道统一推进，逐帧零分配。
 * 除嘴型枚举外，所有量都是连续值，因此任何两种情绪之间都能自然过渡。
 */
class FaceExpression {
    val v = FloatArray(SIZE)

    var mouth: MouthShape = MouthShape.SOFT
    /** 张开度 0..1 */
    var open: Float get() = v[OPEN]; set(value) { v[OPEN] = value }
    /** 宽度倍率 */
    var width: Float get() = v[WIDTH]; set(value) { v[WIDTH] = value }
    /** 嘴角：正=上扬，负=下垂 */
    var corner: Float get() = v[CORNER]; set(value) { v[CORNER] = value }
    /** 左右不对称：正=左高右低 */
    var asym: Float get() = v[ASYM]; set(value) { v[ASYM] = value }
    /** 曲率：越大越拱 */
    var curve: Float get() = v[CURVE]; set(value) { v[CURVE] = value }
    /** 嘴可见度 0..1（情绪允许「暂时没有嘴」） */
    var mouthAlpha: Float get() = v[MOUTH_ALPHA]; set(value) { v[MOUTH_ALPHA] = value }
    /** 嘴相对基准位置偏移（眼睛高度比例） */
    var mouthY: Float get() = v[MOUTH_Y]; set(value) { v[MOUTH_Y] = value }
    /** 鼻子可见度 */
    var nose: Float get() = v[NOSE]; set(value) { v[NOSE] = value }
    /** 脸颊强度 */
    var cheek: Float get() = v[CHEEK]; set(value) { v[CHEEK] = value }
    /** 眉毛强度 */
    var brow: Float get() = v[BROW]; set(value) { v[BROW] = value }
    /** 眉毛内端：负=向内下压（生气），正=内端上扬（委屈/疑惑） */
    var browInner: Float get() = v[BROW_INNER]; set(value) { v[BROW_INNER] = value }
    /** 单侧眉毛上扬（疑惑） */
    var browAsym: Float get() = v[BROW_ASYM]; set(value) { v[BROW_ASYM] = value }
    /** 眉毛整体抬高 */
    var browY: Float get() = v[BROW_Y]; set(value) { v[BROW_Y] = value }
    /** 瞳孔大小倍率 */
    var pupil: Float get() = v[PUPIL]; set(value) { v[PUPIL] = value }
    /** 额外睁大 / 眯眼（负值眯眼） */
    var eyeOpen: Float get() = v[EYE_OPEN]; set(value) { v[EYE_OPEN] = value }

    var aux: AuxElement = AuxElement.NONE
    /** 辅助元素强度 */
    var auxA: Float get() = v[AUX]; set(value) { v[AUX] = value }

    fun reset() {
        java.util.Arrays.fill(v, 0f)
        v[WIDTH] = 1f
        v[MOUTH_ALPHA] = 1f
        v[CURVE] = 0.5f
        v[PUPIL] = 1f
    }

    fun copyFromArray(src: FloatArray) {
        System.arraycopy(src, 0, v, 0, SIZE)
    }

    companion object {
        const val OPEN = 0
        const val WIDTH = 1
        const val CORNER = 2
        const val ASYM = 3
        const val CURVE = 4
        const val MOUTH_ALPHA = 5
        const val MOUTH_Y = 6
        const val NOSE = 7
        const val CHEEK = 8
        const val BROW = 9
        const val BROW_INNER = 10
        const val BROW_ASYM = 11
        const val BROW_Y = 12
        const val PUPIL = 13
        const val EYE_OPEN = 14
        const val AUX = 15
        const val SIZE = 16
    }
}

/** 情绪 → 五官组合的静态表。强度 k 直接乘在组合量上，因此任何强度都成立。 */
object FaceProfiles {
    fun apply(e: Emotion, k: Float, t: FaceExpression) {
        val i = k.coerceIn(0f, 1f)
        t.reset()
        t.aux = AuxElement.NONE
        when (e) {
            Emotion.NEUTRAL -> {
                t.mouth = MouthShape.SOFT
                t.corner = 0.3f
                t.curve = 0.6f
                t.mouthAlpha = 0.92f
            }
            Emotion.HAPPY -> {
                t.mouth = MouthShape.SMILE
                t.corner = 0.85f * i
                t.width = 1f + 0.06f * i
                t.nose = 0.25f * i
                t.cheek = 0.28f * i
                t.brow = 0.12f * i
                t.pupil = 1f + 0.06f * i
            }
            Emotion.EXCITED -> {
                t.mouth = MouthShape.GRIN
                t.open = 0.52f * i
                t.width = 1f + 0.14f * i
                t.corner = 0.9f * i
                t.nose = 0.35f * i
                t.cheek = 0.35f * i
                t.brow = 0.45f * i
                t.browY = 0.12f * i
                t.pupil = 1f + 0.15f * i
            }
            Emotion.CURIOUS -> {
                t.mouth = MouthShape.SOFT
                t.corner = 0.3f
                t.width = 0.94f
                t.nose = 0.9f * i
                t.brow = 0.5f * i
                t.browAsym = 0.7f * i
                t.pupil = 1f + 0.08f * i
            }
            Emotion.CONFUSED -> {
                t.mouth = MouthShape.PRESS
                t.corner = -0.12f * i
                t.width = 0.88f
                t.brow = 0.6f * i
                t.browAsym = 1f * i
                t.aux = AuxElement.SWEAT
                t.auxA = 0.8f * i
            }
            Emotion.SURPRISED -> {
                t.mouth = MouthShape.O
                t.open = 0.8f * i
                t.width = 0.72f
                t.brow = 0.85f * i
                t.browY = 0.2f * i
                t.nose = 0.35f * i
                t.pupil = 1f - 0.3f * i
            }
            Emotion.SAD -> {
                t.mouth = MouthShape.FROWN
                t.corner = -0.8f * i
                t.width = 0.92f
                t.brow = 0.65f * i
                t.browInner = 0.55f * i
                t.nose = 0.15f * i
                t.aux = AuxElement.TEAR
                t.auxA = 0.9f * i
            }
            Emotion.SLEEPY -> {
                t.mouth = MouthShape.SOFT
                t.open = 0.3f * i
                t.corner = -0.1f
                t.width = 0.86f
                t.brow = 0.22f * i
                t.eyeOpen = -0.35f * i
                t.pupil = 1f - 0.1f * i
            }
            Emotion.SLEEPING -> {
                t.mouth = MouthShape.SOFT
                t.open = 0.1f
                t.mouthAlpha = 0.6f
                t.pupil = 0.9f
                t.aux = AuxElement.BUBBLE
                t.auxA = 0.8f * i
            }
            Emotion.SHY -> {
                t.mouth = MouthShape.POUT
                t.width = 0.76f
                t.corner = -0.05f
                t.cheek = 1f * i
                t.brow = 0.3f * i
                t.browInner = 0.3f * i
                t.pupil = 1f + 0.12f * i
            }
            Emotion.CONCERNED -> {
                t.mouth = MouthShape.SOFT
                t.corner = -0.2f * i
                t.width = 0.94f
                t.brow = 0.5f * i
                t.browInner = 0.35f * i
                t.nose = 0.2f * i
            }
            Emotion.ANGRY -> {
                t.mouth = MouthShape.POUT
                t.corner = -0.5f * i
                t.width = 0.86f
                t.open = 0.08f * i
                t.brow = 0.85f * i
                t.browInner = -1f * i
                t.pupil = 1f - 0.15f * i
            }
            Emotion.PLAYFUL -> {
                t.mouth = MouthShape.W
                t.corner = 0.45f * i
                t.width = 1.02f
                t.brow = 0.28f * i
                t.browAsym = 0.55f * i
                t.cheek = 0.15f * i
                t.pupil = 1f + 0.2f * i
            }
            Emotion.RELAXED -> {
                t.mouth = MouthShape.SOFT
                t.corner = 0.35f * i
                t.mouthAlpha = 0.85f
                t.brow = 0.08f * i
                t.eyeOpen = -0.12f * i
            }
            Emotion.TOUCHED -> {
                t.mouth = MouthShape.SMILE
                t.corner = 0.55f * i
                t.width = 0.98f
                t.cheek = 0.4f * i
                t.brow = 0.32f * i
                t.pupil = 1f + 0.1f * i
                t.aux = AuxElement.TEAR
                t.auxA = 0.7f * i
            }
            Emotion.DOTING -> {
                t.mouth = MouthShape.W
                t.corner = 0.5f * i
                t.width = 0.94f
                t.cheek = 0.7f * i
                t.brow = 0.18f * i
                t.pupil = 1f + 0.3f * i
                t.aux = AuxElement.HEART
                t.auxA = 0.9f * i
            }
        }
    }
}

/**
 * 面部表情层：把「情绪 + 语音」翻译成 15 通道连续参数，用每通道不同刚度的弹簧平滑过渡。
 *
 * - 不同部位刚度不同 → 瞳孔最快、嘴巴次之、眉毛最慢，动作天然存在时间差。
 * - 说话时嘴巴由音频能量包络驱动：快速张开、缓慢闭合，避免高频抽动；
 *   打断/停止立即回落，不做拖尾。
 * - 与 PetRig（整体姿态）解耦：这里只管五官，姿态由骨架负责。
 */
class FaceLayer {
    val out = FaceExpression()
    private val target = FaceExpression()
    private val cur = FloatArray(FaceExpression.SIZE)
    private val vel = FloatArray(FaceExpression.SIZE)
    private val stiff = FloatArray(FaceExpression.SIZE)
    private val damp = FloatArray(FaceExpression.SIZE)

    /** 语音能量包络（快起慢落） */
    private var lip = 0f
    private var wasSpeaking = false

    init {
        for (i in 0 until FaceExpression.SIZE) {
            stiff[i] = 90f
            damp[i] = 15f
        }
        stiff[FaceExpression.OPEN] = 190f
        damp[FaceExpression.OPEN] = 22f
        stiff[FaceExpression.WIDTH] = 120f
        damp[FaceExpression.WIDTH] = 18f
        stiff[FaceExpression.CORNER] = 80f
        damp[FaceExpression.CORNER] = 15f
        stiff[FaceExpression.CURVE] = 70f
        damp[FaceExpression.CURVE] = 14f
        stiff[FaceExpression.MOUTH_ALPHA] = 55f
        damp[FaceExpression.MOUTH_ALPHA] = 12f
        stiff[FaceExpression.NOSE] = 32f
        damp[FaceExpression.NOSE] = 9f
        stiff[FaceExpression.CHEEK] = 26f
        damp[FaceExpression.CHEEK] = 8f
        stiff[FaceExpression.BROW] = 24f
        damp[FaceExpression.BROW] = 7.5f
        stiff[FaceExpression.BROW_ASYM] = 18f
        damp[FaceExpression.BROW_ASYM] = 6f
        stiff[FaceExpression.PUPIL] = 120f
        damp[FaceExpression.PUPIL] = 18f
        stiff[FaceExpression.AUX] = 18f
        damp[FaceExpression.AUX] = 7f
        reset()
    }

    fun reset() {
        FaceProfiles.apply(Emotion.NEUTRAL, 1f, target)
        System.arraycopy(target.v, 0, cur, 0, FaceExpression.SIZE)
        java.util.Arrays.fill(vel, 0f)
        out.copyFromArray(cur)
        out.mouth = target.mouth
        out.aux = target.aux
        lip = 0f
        wasSpeaking = false
    }

    fun update(
        now: Long,
        dt: Float,
        emotion: Emotion,
        intensity: Float,
        voice: VoiceVisualState,
        level: Float,
        openOverride: Float = -1f,
        cfgPupilOverride: Float = 0f,
    ) {
        FaceProfiles.apply(emotion, intensity, target)

        // 语音：说话时嘴巴跟随音量包络；打断或停止立即回落
        val speaking = voice == VoiceVisualState.SPEAKING
        if (speaking) {
            val lv = level.coerceIn(0f, 1f)
            // 快起慢落：张开用 22/s，闭合用 6/s
            val rate = if (lv > lip) 22f else 6f
            lip += (lv - lip) * (dt * rate).coerceIn(0f, 1f)
            val open = (0.22f + lip * 0.90f).coerceIn(0f, 1f)
            if (open > target.open) {
                target.open = open
                target.mouth = if (open > 0.22f) MouthShape.TALK else MouthShape.SOFT
            }
            target.corner = target.corner * 0.7f
        } else if (wasSpeaking) {
            // 说话结束/被打断：立即停止口型，回到当前情绪对应的嘴
            lip = 0f
        }
        wasSpeaking = speaking

        if (cfgPupilOverride > 0f) target.pupil = cfgPupilOverride
        if (openOverride >= 0f) target.open = openOverride.coerceIn(0f, 1f)

        integrate(dt)
        out.copyFromArray(cur)
        out.mouth = target.mouth
        out.aux = target.aux
    }

    private fun integrate(dt: Float) {
        val step = dt.coerceIn(0f, 0.05f)
        if (step <= 0f) return
        for (i in 0 until FaceExpression.SIZE) {
            val acc = (target.v[i] - cur[i]) * stiff[i] - vel[i] * damp[i]
            vel[i] += acc * step
            cur[i] += vel[i] * step
        }
    }
}
