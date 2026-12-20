package com.deskpet.eyes.engine.character

import com.deskpet.eyes.engine.Emotion
import java.util.Arrays
import kotlin.math.sin

/**
 * 角色骨架驱动：把「姿态 + 情绪」翻译成一组参数目标，再用弹簧阻尼逐通道平滑过渡。
 *
 * 设计要点：
 * - 姿态切换不是插值到某个终点就停，而是每个通道各自带刚度/阻尼，动作之间有自然的
 *   起步延迟、过冲与回弹（不同部位不同步，避免整体平移旋转的机械感）。
 * - 耳朵刚度刻意低于头部：头部歪动时耳朵天然滞后并轻微回弹，就是「惯性」。
 * - 呼吸与尾巴摆动是叠加在弹簧输出之上的连续量，静止时角色依然活着。
 * - 所有参数逐帧复用同一块内存，不产生对象分配。
 */
class PetRig {
    val target = PetParam()
    val out = PetParam()

    private val cur = FloatArray(PetParam.SIZE)
    private val vel = FloatArray(PetParam.SIZE)
    private val stiff = FloatArray(PetParam.SIZE)
    private val damp = FloatArray(PetParam.SIZE)

    /** 基础姿态（长期状态） */
    var pose = PetPose.IDLE
        private set

    /** 临时动作（到期后自动回到基础姿态） */
    var action = PetPose.IDLE
        private set

    private var actionUntil = 0L
    private var wagPhase = 0f
    private var breathPhase = 0f
    private var swayPhase = 1.7f

    init {
        for (i in 0 until PetParam.SIZE) {
            stiff[i] = 110f
            damp[i] = 17f
        }
        stiff[PetParam.HEAD_X] = 58f
        damp[PetParam.HEAD_X] = 12f
        stiff[PetParam.HEAD_Y] = 132f
        damp[PetParam.HEAD_Y] = 15f
        stiff[PetParam.HEAD_TILT] = 60f
        damp[PetParam.HEAD_TILT] = 9.5f
        stiff[PetParam.HEAD_SCALE] = 72f
        damp[PetParam.HEAD_SCALE] = 14f
        stiff[PetParam.BODY_SQUASH] = 150f
        damp[PetParam.BODY_SQUASH] = 16f
        // 耳朵欠阻尼：给头部动作带来滞后与轻微回弹（惯性感来源）
        stiff[PetParam.EAR_L] = 30f
        damp[PetParam.EAR_L] = 4.6f
        stiff[PetParam.EAR_R] = 30f
        damp[PetParam.EAR_R] = 4.6f
        stiff[PetParam.EAR_LIFT] = 26f
        damp[PetParam.EAR_LIFT] = 7f
        stiff[PetParam.TAIL_ANGLE] = 46f
        damp[PetParam.TAIL_ANGLE] = 8f
        // 摆幅本身缓慢变化，不要瞬间从 0 变成 1
        stiff[PetParam.TAIL_WAG] = 4.2f
        damp[PetParam.TAIL_WAG] = 5f
        stiff[PetParam.PAW_L] = 46f
        damp[PetParam.PAW_L] = 9f
        stiff[PetParam.PAW_R] = 46f
        damp[PetParam.PAW_R] = 9f
        stiff[PetParam.TUCK] = 38f
        damp[PetParam.TUCK] = 10f
        stiff[PetParam.HEAD_BURY] = 44f
        damp[PetParam.HEAD_BURY] = 11f
        stiff[PetParam.EYE_OPEN] = 150f
        damp[PetParam.EYE_OPEN] = 18f
        stiff[PetParam.MOUTH_OPEN] = 130f
        damp[PetParam.MOUTH_OPEN] = 16f
        stiff[PetParam.SMILE] = 92f
        damp[PetParam.SMILE] = 16f
        reset(0L)
    }

    fun reset(now: Long) {
        pose = PetPose.IDLE
        action = PetPose.IDLE
        actionUntil = 0L
        buildTarget(PetPose.IDLE, Emotion.NEUTRAL, 1f)
        cur.let { c -> System.arraycopy(target.v, 0, c, 0, PetParam.SIZE) }
        Arrays.fill(vel, 0f)
        out.copyFrom(target)
        wagPhase = 0f
        breathPhase = 0f
    }

    /** 切换基础姿态。 */
    fun setPose(p: PetPose, now: Long) {
        pose = p
        action = PetPose.IDLE
        actionUntil = 0L
    }

    /** 播放一次性动作，到期自动回到基础姿态。 */
    fun playAction(p: PetPose, now: Long, durMs: Long) {
        action = p
        actionUntil = now + durMs.coerceAtLeast(120L)
        // 跳跃/惊醒给一个向上的冲量，让弹簧产生真实的起跳与落地回弹
        when (p) {
            PetPose.HOP -> {
                vel[PetParam.HEAD_Y] -= 2.35f
                vel[PetParam.BODY_SQUASH] -= 1.5f
                vel[PetParam.EAR_L] += 26f
                vel[PetParam.EAR_R] += 26f
                vel[PetParam.TAIL_WAG] += 1.6f
            }
            PetPose.STARTLE -> {
                vel[PetParam.HEAD_Y] -= 1.2f
                vel[PetParam.EAR_L] += 40f
                vel[PetParam.EAR_R] += 40f
            }
            PetPose.WAG -> vel[PetParam.TAIL_WAG] += 2.2f
            PetPose.PERK -> {
                vel[PetParam.EAR_L] += 30f
                vel[PetParam.EAR_R] += 30f
            }
            else -> Unit
        }
    }

    /**
     * 逐帧推进。
     * @param dt 真实经过时间（秒），内部再钳制到 50ms 保证弹簧稳定
     */
    fun update(now: Long, dt: Float, emotion: Emotion, intensity: Float, sleeping: Boolean) {
        if (action != PetPose.IDLE && now >= actionUntil) action = PetPose.IDLE
        val base = if (action != PetPose.IDLE) action else pose
        buildTarget(base, emotion, intensity)
        integrate(dt)

        System.arraycopy(cur, 0, out.v, 0, PetParam.SIZE)

        // 呼吸：极缓慢的起伏，静止时也有生命感
        breathPhase += dt
        val breath = sin(breathPhase * 1.15f)
        out.headY += breath * 0.0045f
        out.bodySquash += breath * 0.013f

        // 待机时极轻的左右摆动（幅度很小，不构成「一直在动」的干扰）
        if (!sleeping && (base == PetPose.IDLE || base == PetPose.SIT)) {
            swayPhase += dt
            out.headX += sin(swayPhase * 0.36f) * 0.0055f
        }

        // 尾巴摆动：摆幅由姿态/情绪决定，频率随幅度略快（越开心摇得越欢）
        val amp = cur[PetParam.TAIL_WAG]
        if (amp > 0.012f) {
            wagPhase += dt * (6.2f + amp * 6.5f)
            out.tailAngle += sin(wagPhase) * amp * 19f
        }
    }

    // ---------------- 姿态与情绪表 ----------------

    private fun buildTarget(base: PetPose, emotion: Emotion, intensity: Float) {
        target.reset()
        applyPose(base, target)
        applyEmotion(emotion, intensity.coerceIn(0f, 1f), target)
        // 头部倾斜时耳朵反向滞后：叠加在弹簧的欠阻尼上，形成真正的惯性
        target.earL -= target.headTilt * 0.62f
        target.earR -= target.headTilt * 0.62f
    }

    private fun applyPose(p: PetPose, t: PetParam) {
        when (p) {
            PetPose.IDLE -> {
                t.earL = 2f
                t.earR = 2f
                t.tailAngle = -6f
                t.tailWag = 0.16f
                t.smile = 0.18f
            }
            PetPose.SIT -> {
                t.earL = 3f
                t.earR = 3f
                t.tailAngle = -4f
                t.tailWag = 0.12f
                t.tuck = 0.12f
                t.smile = 0.2f
            }
            PetPose.LISTEN -> {
                t.earL = 26f
                t.earR = 26f
                t.earLift = 1f
                t.headTilt = -7f
                t.headY = -0.010f
                t.eyeOpen = 0.22f
                t.tailAngle = -8f
                t.tailWag = 0.3f
            }
            PetPose.HAPPY -> {
                t.earL = 14f
                t.earR = 14f
                t.headY = -0.018f
                t.tailAngle = -16f
                t.tailWag = 0.85f
                t.smile = 0.85f
                t.mouthOpen = 0.22f
                t.eyeOpen = 0.12f
            }
            PetPose.TILT -> {
                t.headTilt = 15f
                t.headX = 0.012f
                t.earL = 22f
                t.earR = -2f
                t.earLift = 0.5f
                t.tailWag = 0.3f
                t.eyeOpen = 0.12f
            }
            PetPose.WAG -> {
                t.tailAngle = -12f
                t.tailWag = 1f
                t.earL = 8f
                t.earR = 8f
                t.smile = 0.6f
            }
            PetPose.PERK -> {
                t.earL = 34f
                t.earR = 34f
                t.earLift = 1f
                t.headY = -0.012f
                t.eyeOpen = 0.3f
                t.tailWag = 0.35f
            }
            PetPose.LIE -> {
                t.headY = 0.095f
                t.headScale = 1.02f
                t.tuck = 1f
                t.earL = -8f
                t.earR = -8f
                t.tailAngle = 10f
                t.tailWag = 0.08f
                t.eyeOpen = -0.18f
                t.smile = 0.1f
            }
            PetPose.PAW -> {
                t.pawL = 1f
                t.headTilt = -10f
                t.eyeOpen = 0.16f
                t.tailWag = 0.7f
                t.tailAngle = -12f
                t.smile = 0.4f
            }
            PetPose.HOP -> {
                t.headY = -0.055f
                t.bodySquash = 0.93f
                t.pawL = 0.3f
                t.pawR = 0.3f
                t.tailAngle = -20f
                t.tailWag = 0.95f
                t.mouthOpen = 0.35f
                t.smile = 0.9f
                t.earL = 16f
                t.earR = 16f
            }
            PetPose.PEEK -> {
                t.headX = 0.05f
                t.headTilt = 9f
                t.earL = 18f
                t.earR = 12f
                t.eyeOpen = 0.2f
                t.tailWag = 0.4f
            }
            PetPose.LEAN -> {
                t.headScale = 1.14f
                t.headY = -0.026f
                t.eyeOpen = 0.34f
                t.earL = 10f
                t.earR = 10f
                t.mouthOpen = 0.1f
                t.tailWag = 0.5f
            }
            PetPose.STRETCH -> {
                t.headY = 0.05f
                t.bodySquash = 0.94f
                t.legSpread = 0.65f
                t.tuck = 0.35f
                t.eyeOpen = -0.3f
                t.mouthOpen = 0.18f
                t.earL = -6f
                t.earR = -6f
            }
            PetPose.YAWN -> {
                t.mouthOpen = 1f
                t.eyeOpen = -0.55f
                t.headY = -0.015f
                t.headTilt = -6f
                t.earL = -4f
                t.earR = -4f
                t.bodySquash = 0.97f
            }
            PetPose.CURL -> {
                t.headY = 0.050f
                t.headTilt = 14f
                t.headScale = 0.95f
                t.tuck = 0.85f
                t.tailAngle = 24f
                t.earL = -8f
                t.earR = -8f
                t.eyeOpen = -0.6f
                t.bodySquash = 0.92f
            }
            PetPose.STARTLE -> {
                t.headY = -0.028f
                t.eyeOpen = 0.5f
                t.earL = 30f
                t.earR = 30f
                t.mouthOpen = 0.25f
                t.bodySquash = 1.05f
                t.tailWag = 0.5f
            }
            PetPose.SHY -> {
                t.headY = 0.045f
                t.headX = -0.03f
                t.headBury = 0.7f
                t.headTilt = -10f
                t.earL = -4f
                t.earR = -4f
                t.eyeOpen = -0.22f
                t.tailWag = 0.2f
                t.tailAngle = 4f
            }
            PetPose.APPROACH -> {
                t.headScale = 1.1f
                t.headY = -0.018f
                t.eyeOpen = 0.3f
                t.earL = 12f
                t.earR = 12f
                t.tailWag = 0.55f
            }
            PetPose.SLEEP -> {
                t.headY = 0.020f
                t.headTilt = -13f
                t.headScale = 0.96f
                t.tuck = 0.18f
                t.eyeOpen = -1f
                t.earL = -8f
                t.earR = -8f
                t.tailAngle = 34f
                t.tailWag = 0.05f
                t.bodySquash = 0.97f
                t.smile = 0.1f
            }
        }
    }

    private fun applyEmotion(e: Emotion, k: Float, t: PetParam) {
        if (k <= 0.01f) return
        when (e) {
            Emotion.HAPPY -> {
                t.tailWag = maxOf(t.tailWag, 0.8f * k)
                t.tailAngle -= 6f * k
                t.smile += 0.65f * k
                t.earLift += 0.3f * k
                t.headY -= 0.008f * k
            }
            Emotion.EXCITED -> {
                t.tailWag = 1f
                t.headY -= 0.02f * k
                t.earLift += 0.6f * k
                t.mouthOpen += 0.15f * k
                t.smile += 0.5f * k
            }
            Emotion.CURIOUS -> {
                t.headTilt += 8f * k
                t.earLift += 0.6f * k
                t.eyeOpen += 0.2f * k
                t.earL = 16f * k
                t.earR = 14f * k
            }
            Emotion.SHY -> {
                t.headBury += 0.6f * k
                t.headY += 0.03f * k
                t.headTilt -= 6f * k
                t.tailWag = maxOf(t.tailWag, 0.4f * k)
            }
            Emotion.SAD -> {
                t.eyeOpen -= 0.28f * k
                t.headY += 0.018f * k
                t.earLift -= 0.4f * k
                t.smile -= 0.5f * k
            }
            Emotion.SLEEPY -> {
                t.eyeOpen -= 0.5f * k
                t.headY += 0.022f * k
                t.earLift -= 0.5f * k
            }
            Emotion.SLEEPING -> {
                t.eyeOpen = -1f
                t.tuck = 1f
                t.headY += 0.1f * k
                t.tailWag = 0.05f
            }
            Emotion.ANGRY -> {
                t.earLift -= 0.2f * k
                t.headY -= 0.01f * k
                t.tailWag = maxOf(t.tailWag, 0.25f * k)
            }
            Emotion.PLAYFUL -> {
                t.tailWag = maxOf(t.tailWag, 0.9f * k)
                t.headTilt += 8f * k
                t.earLift += 0.5f * k
                t.smile += 0.4f * k
            }
            Emotion.SURPRISED -> {
                t.eyeOpen += 0.55f * k
                t.earLift += 0.8f * k
                t.headY -= 0.02f * k
                t.mouthOpen += 0.35f * k
            }
            Emotion.CONFUSED -> {
                t.headTilt += 12f * k
                t.eyeOpen -= 0.1f * k
            }
            Emotion.CONCERNED -> {
                t.headTilt -= 8f * k
                t.eyeOpen -= 0.1f * k
                t.headY += 0.01f * k
            }
            Emotion.RELAXED -> {
                t.eyeOpen -= 0.2f * k
                t.tailWag = maxOf(t.tailWag, 0.3f * k)
                t.earLift -= 0.2f * k
            }
            Emotion.TOUCHED -> {
                t.smile += 0.6f * k
                t.tailWag = maxOf(t.tailWag, 0.5f * k)
                t.headBury += 0.2f * k
                t.earLift += 0.2f * k
            }
            Emotion.DOTING -> {
                t.tailWag = maxOf(t.tailWag, 0.9f * k)
                t.headTilt += 10f * k
                t.smile += 0.5f * k
                t.earLift += 0.5f * k
                t.headScale += 0.03f * k
            }
            Emotion.NEUTRAL -> Unit
        }
    }

    private fun integrate(dt: Float) {
        val step = dt.coerceIn(0f, 0.05f)
        if (step <= 0f) return
        for (i in 0 until PetParam.SIZE) {
            val acc = (target.v[i] - cur[i]) * stiff[i] - vel[i] * damp[i]
            vel[i] += acc * step
            cur[i] += vel[i] * step
        }
    }
}
