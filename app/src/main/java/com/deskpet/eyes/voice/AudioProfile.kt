package com.deskpet.eyes.voice

import android.media.MediaRecorder

/**
 * P3.7 音频实验配置。
 *
 * baseline 为 Phase 2.1 已在真机跑通的稳定配置（关闭系统 AEC/NS + 半双工 + 最高 8 倍软件增益），
 * 其它配置为独立可切换的实验项，不覆盖基线；切换后需重新开始会话生效。
 * 真实全双工/打断/回声效果必须在 vivo 真机用真人语音对比验证（WSA 无 AEC）。
 */
enum class AudioProfile(
    val id: String,
    val label: String,
    val source: Int,
    val useAec: Boolean,
    val useNs: Boolean,
    val agcMax: Float,
    val agcTarget: Float,
    val vadThreshold: Float,
    val forceHalfDuplex: Boolean,
    val desc: String,
    /** 无软件 AEC 时是否仍然强制半双工；实验性全双工配置可设为 false 做真实对照。 */
    val fallbackHalfDuplex: Boolean = true,
) {
    BASELINE(
        "baseline", "稳定基线（半双工）",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        useAec = false, useNs = false, agcMax = 8f, agcTarget = 6000f, vadThreshold = 0.35f,
        forceHalfDuplex = true,
        desc = "已验证稳定配置：VOICE_COMMUNICATION + 关闭AEC/NS + 自适应增益上限8x + 半双工 + VAD 0.35",
    ),
    EXP_AEC(
        "exp_aec", "实验：系统AEC+NS 全双工",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        useAec = true, useNs = true, agcMax = 4f, agcTarget = 6000f, vadThreshold = 0.35f,
        forceHalfDuplex = false,
        desc = "开启系统 AcousticEchoCanceler/NoiseSuppressor，尝试自然打断与全双工；增益上限降到4x避免削波",
    ),
    EXP_MIC(
        "exp_mic", "实验：MIC音源 + AEC",
        MediaRecorder.AudioSource.MIC,
        useAec = true, useNs = true, agcMax = 2f, agcTarget = 6000f, vadThreshold = 0.5f,
        forceHalfDuplex = false,
        desc = "裸 MIC 音源 + 系统 AEC/NS，增益上限2x，提高 VAD 阈值减少底噪误触发",
    ),
    EXP_LOW_GAIN(
        "exp_low_gain", "实验：低增益半双工",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        useAec = false, useNs = false, agcMax = 4f, agcTarget = 5000f, vadThreshold = 0.4f,
        forceHalfDuplex = true,
        desc = "降低增益上限与目标电平，检查 8x 增益带来的削波/底噪放大/误触发问题",
    ),
    EXP_DUPLEX_VC(
        "exp_duplex_vc", "实验：通话音源全双工（不开软件AEC开关）",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        useAec = false, useNs = false, agcMax = 8f, agcTarget = 6000f, vadThreshold = 0.35f,
        forceHalfDuplex = false,
        desc = "VOICE_COMMUNICATION 自带回声抑制，不额外开启 AEC/NS，验证不依赖半双工的自然打断与全双工；回采电平需与 baseline 对照",
        fallbackHalfDuplex = false,
    );

    companion object {
        fun from(id: String?): AudioProfile =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: BASELINE
    }
}
