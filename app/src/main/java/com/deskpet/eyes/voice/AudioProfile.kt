package com.deskpet.eyes.voice

import android.media.MediaRecorder

/**
 * P3.7 / P4.11 音频实验配置。
 *
 * - baseline：Phase 2.1 真机稳定配置（关闭系统 AEC/NS + 半双工 + 自适应增益），作为回退基线；
 * - natural：P4.11 默认「自然打断」配置，保留 baseline 的拾音链路（VOICE_COMMUNICATION、不开系统 AEC/NS、
 *   沿用高增益），但播放期间持续上行 + 本地回声门控打断，实现可打断；
 * - natural_aec：自然打断 + 系统 AEC/NS，用于真机对比（可能压制拾音，需实测）；
 * - exp_*：历史实验配置，保留可切换。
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
    /** 是否支持自然打断：播放期间持续上行 + 本地人声门控打断。 */
    val bargeInCapable: Boolean = false,
) {
    NATURAL(
        "natural", "自然打断（全双工+本地回声门控）",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        useAec = false, useNs = false, agcMax = 24f, agcTarget = 7000f, vadThreshold = 0.35f,
        forceHalfDuplex = false,
        desc = "Phase 7.13：VOICE_COMMUNICATION+关AEC/NS，噪声底以上才放大（上限24x、目标7000）提升远场/小声上传电平；全双工+本地双讲打断",
        fallbackHalfDuplex = false,
        bargeInCapable = true,
    ),
    FARFIELD(
        "farfield", "远场实验（VOICE_RECOGNITION+高增益）",
        MediaRecorder.AudioSource.VOICE_RECOGNITION,
        useAec = false, useNs = false, agcMax = 32f, agcTarget = 8000f, vadThreshold = 0.25f,
        forceHalfDuplex = false,
        desc = "Phase 7.13 远场实验配置：与本地 VAD 一致的 VOICE_RECOGNITION 音源 + 噪声底门控高增益(32x/8000) + 更低云端 VAD 阈值，用于真机 A/B 对比",
        fallbackHalfDuplex = false,
        bargeInCapable = true,
    ),
    NATURAL_AEC(
        "natural_aec", "自然打断+系统AEC/NS",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        useAec = true, useNs = true, agcMax = 8f, agcTarget = 6000f, vadThreshold = 0.35f,
        forceHalfDuplex = false,
        desc = "开启系统 AcousticEchoCanceler/NoiseSuppressor + 全双工 + 本地门控；用于真机对比（系统 AEC 可能压制拾音）",
        fallbackHalfDuplex = false,
        bargeInCapable = true,
    ),
    BASELINE(
        "baseline", "稳定基线（半双工）",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        useAec = false, useNs = false, agcMax = 8f, agcTarget = 6000f, vadThreshold = 0.35f,
        forceHalfDuplex = true,
        desc = "已验证稳定配置：VOICE_COMMUNICATION + 关闭AEC/NS + 自适应增益上限8x + 半双工 + VAD 0.35（不支持打断，作为回退方案）",
    ),
    EXP_AEC(
        "exp_aec", "实验：系统AEC+NS 全双工",
        MediaRecorder.AudioSource.VOICE_COMMUNICATION,
        useAec = true, useNs = true, agcMax = 4f, agcTarget = 6000f, vadThreshold = 0.35f,
        forceHalfDuplex = false,
        desc = "开启系统 AcousticEchoCanceler/NoiseSuppressor，尝试自然打断与全双工；增益上限降到4x避免削波",
        bargeInCapable = true,
    ),
    EXP_MIC(
        "exp_mic", "实验：MIC音源 + AEC",
        MediaRecorder.AudioSource.MIC,
        useAec = true, useNs = true, agcMax = 2f, agcTarget = 6000f, vadThreshold = 0.5f,
        forceHalfDuplex = false,
        desc = "裸 MIC 音源 + 系统 AEC/NS，增益上限2x，提高 VAD 阈值减少底噪误触发",
        bargeInCapable = true,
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
        bargeInCapable = true,
    ),
    NATURAL_MIC(
        "natural_mic", "自然对话（MIC 音源）",
        MediaRecorder.AudioSource.MIC,
        useAec = false, useNs = false, agcMax = 24f, agcTarget = 7000f, vadThreshold = 0.35f,
        forceHalfDuplex = false,
        desc = "Phase 9.3：与 natural 唯一差异是 AudioSource=MIC（绕过 VOICE_COMMUNICATION 系统数字静音门控，物理实验证明其切除有效人声）；AEC/NS/增益/VAD/全双工策略与 natural 完全一致。legacy(natural,VC) 保留可快速回退",
        fallbackHalfDuplex = false,
        bargeInCapable = true,
    ),
    UNPROCESSED(
        "unprocessed", "实验：UNPROCESSED 原始音源（无系统预处理）",
        MediaRecorder.AudioSource.UNPROCESSED,
        useAec = false, useNs = false, agcMax = 24f, agcTarget = 7000f, vadThreshold = 0.35f,
        forceHalfDuplex = false,
        desc = "Phase 9.1：UNPROCESSED 原始音源（API24+，绕过系统语音预处理/门控），用于对照实验区分「系统处理」与「应用增益」的影响；需真机支持实测",
        fallbackHalfDuplex = false,
        bargeInCapable = true,
    );

    companion object {
        fun from(id: String?): AudioProfile =
            entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: NATURAL
    }
}
