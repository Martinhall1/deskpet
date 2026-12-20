package com.deskpet.eyes.platform.camera

/**
 * Phase 3.10 动态人脸检测频率策略（纯函数，便于 Debug 接口自动化验证各档位）。
 *
 * 频率档位（仅控制 ImageAnalysis 送入 ML Kit 的频率，不改变相机硬件采集帧率）：
 * - 快速移动：11fps
 * - 正在语音聊天：8fps（正常聊天 6~8fps）
 * - 人物在场、近期有动作：7fps
 * - 人物静止：3fps（2~4fps）
 * - 无人待机（<60s）：1fps
 * - 长时间无人（>=60s）：0.4fps（0.2~0.5fps）
 * - 低功耗/休眠/热限：人物在场最多 1fps，无人 0.4fps（语音聊天除外）
 */
object CameraFpsPolicy {
    const val FPS_MOVING = 11f
    const val FPS_CHAT = 8f
    const val FPS_NORMAL = 7f
    const val FPS_STATIC = 3f
    const val FPS_IDLE = 1f
    const val FPS_LONG_IDLE = 0.4f
    const val LONG_IDLE_MS = 60_000L

    fun targetFps(
        present: Boolean,
        moving: Boolean,
        voiceActive: Boolean,
        msSinceMotion: Long,
        msSincePresent: Long,
        lowPower: Boolean,
    ): Float {
        val base = if (!present) {
            if (msSincePresent >= LONG_IDLE_MS) FPS_LONG_IDLE else FPS_IDLE
        } else when {
            moving -> FPS_MOVING
            voiceActive -> FPS_CHAT
            msSinceMotion < 2000L -> FPS_NORMAL
            else -> FPS_STATIC
        }
        return if (lowPower && !voiceActive) minOf(base, if (present) 1f else 0.4f) else base
    }

    /** Debug 自检：返回各档位映射表。 */
    fun policyTableJson(): String =
        """{"moving":$FPS_MOVING,"chat_voice":$FPS_CHAT,"present_recent_motion":$FPS_NORMAL,"static":$FPS_STATIC,"idle_lt60s":$FPS_IDLE,"long_idle":$FPS_LONG_IDLE,"low_power_present":1.0,"low_power_absent":0.4,"long_idle_ms":$LONG_IDLE_MS,"note":"仅 ML Kit 推理频率；硬件采集帧率由 CameraX 决定并单独统计"}"""
}
