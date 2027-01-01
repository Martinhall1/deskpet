package com.deskpet.eyes.voice

/**
 * 百炼 Realtime 语音模型目录与协议差异（2026-12-21 核对官方文档）：
 * - Omni 家族：qwen3.8-omni-flash-realtime 等，session.update 使用嵌套 audio.format，默认音色 Tina
 * - Qwen-Audio-Realtime 家族：qwen-audio-3.1-realtime-flash 等，session.update 使用扁平
 *   input_audio_format/output_audio_format，默认音色 longanqian_v3.1，支持 smart_turn_v2 语义轮次
 * 价格单位：人民币元 / 百万 Token（华北2 北京原价，官方页面 2026-12-17）。
 * 免费额度：华北2（北京）地域，自开通百炼/模型发布/申请通过之日起 90 天内。
 */
enum class RealtimeFamily { OMNI, AUDIO_REALTIME, UNKNOWN }

data class RealtimeModelInfo(
    val id: String,
    val label: String,
    val family: RealtimeFamily,
    val defaultVoice: String,
    val inputTextPrice: Double,
    val inputAudioPrice: Double,
    val outputTextPrice: Double,
    val outputAudioPrice: Double,
    val freeQuotaTokens: Long?,
    val supportsSmartTurnV2: Boolean,
    val supportsLanguage31: Boolean,
    val rotationEligible: Boolean,
    val note: String,
    val supportsTools: Boolean = true,
    val supportsNativeSearch: Boolean = false,
)

object VoiceModels {
    /** auto：Phase 7.12 起按「质量优先、保持稳定」选固定默认模型（仍保留手动切换与其他模型回退） */
    const val AUTO = "auto"
    /** 默认实时模型：综合语义轮次(smart_turn_v2)、工具调用、中文自然度与价格的主选 */
    const val PREFERRED_AUTO_MODEL = "qwen-audio-3.1-realtime-flash"
    const val DEFAULT_MODEL = AUTO
    const val LEGACY_DEFAULT_MODEL = "qwen3.8-omni-flash-realtime"
    const val DEFAULT_VOICE = "longanqian_v3.1"

    val PRESETS: List<RealtimeModelInfo> = listOf(
        RealtimeModelInfo(
            id = "qwen-audio-3.1-realtime-flash",
            label = "qwen-audio-3.1-realtime-flash（推荐 · 100万免费Token）",
            family = RealtimeFamily.AUDIO_REALTIME,
            defaultVoice = "longanqian_v3.1",
            inputTextPrice = 1.5, inputAudioPrice = 6.0, outputTextPrice = 4.5, outputAudioPrice = 12.0,
            freeQuotaTokens = 1_000_000L,
            supportsSmartTurnV2 = true,
            supportsLanguage31 = true,
            rotationEligible = true,
            note = "Qwen-Audio-Realtime 3.1 Flash：北京 100 万免费 Token（90天）；smart_turn_v2 语义轮次；支持 Function Calling 与原生联网搜索；音色 longanqian_v3.1",
            supportsTools = true,
            supportsNativeSearch = true,
        ),
        RealtimeModelInfo(
            id = "qwen3.8-omni-flash-realtime",
            label = "qwen3.8-omni-flash-realtime（100万免费Token）",
            family = RealtimeFamily.OMNI,
            defaultVoice = "Tina",
            inputTextPrice = 1.5, inputAudioPrice = 6.0, outputTextPrice = 4.5, outputAudioPrice = 12.0,
            freeQuotaTokens = 1_000_000L,
            supportsSmartTurnV2 = false,
            supportsLanguage31 = false,
            rotationEligible = true,
            note = "Qwen3.8-Omni Flash Realtime：北京 100 万免费 Token（90天）；已验证可用；默认音色 Tina；部分 Omni 模型不支持联网与工具同时开启，本 App 优先保证 Function Calling，联网由本地 search_information 工具完成",
            supportsTools = true,
            supportsNativeSearch = false,
        ),
        RealtimeModelInfo(
            id = "qwen-audio-3.1-realtime-plus",
            label = "qwen-audio-3.1-realtime-plus（100万免费Token，用完后较贵）",
            family = RealtimeFamily.AUDIO_REALTIME,
            defaultVoice = "longanqian_v3.1",
            inputTextPrice = 5.0, inputAudioPrice = 40.0, outputTextPrice = 40.0, outputAudioPrice = 150.0,
            freeQuotaTokens = 1_000_000L,
            supportsSmartTurnV2 = true,
            supportsLanguage31 = true,
            rotationEligible = false,
            note = "效果更好但免费额度用完后单价高（音频入 40 / 出 150 元每百万 Token）",
            supportsTools = true,
            supportsNativeSearch = true,
        ),
        RealtimeModelInfo(
            id = "qwen-audio-3.0-realtime-flash",
            label = "qwen-audio-3.0-realtime-flash（旧版）",
            family = RealtimeFamily.AUDIO_REALTIME,
            defaultVoice = "longanqian",
            inputTextPrice = 1.5, inputAudioPrice = 6.0, outputTextPrice = 4.5, outputAudioPrice = 12.0,
            freeQuotaTokens = null,
            supportsSmartTurnV2 = true,
            supportsLanguage31 = false,
            rotationEligible = false,
            note = "Qwen-Audio-Realtime 3.0 Flash：文档未标注免费额度；默认音色 longanqian",
        ),
        RealtimeModelInfo(
            id = "qwen3.5-omni-flash-realtime",
            label = "qwen3.5-omni-flash-realtime（旧版 · 较贵）",
            family = RealtimeFamily.OMNI,
            defaultVoice = "Tina",
            inputTextPrice = 3.3, inputAudioPrice = 27.0, outputTextPrice = 20.0, outputAudioPrice = 107.0,
            freeQuotaTokens = null,
            supportsSmartTurnV2 = false,
            supportsLanguage31 = false,
            rotationEligible = false,
            note = "旧版全模态，单价较高（音频入 27 / 出 107 元每百万 Token）",
        ),
    )

    fun find(id: String): RealtimeModelInfo? = PRESETS.firstOrNull { it.id == id.trim() }

    fun familyOf(model: String): RealtimeFamily {
        val id = model.trim()
        find(id)?.let { return it.family }
        return when {
            id.startsWith("qwen-audio-") && id.contains("realtime") -> RealtimeFamily.AUDIO_REALTIME
            id.startsWith("qwen") && id.contains("omni") && id.contains("realtime") -> RealtimeFamily.OMNI
            else -> RealtimeFamily.UNKNOWN
        }
    }

    fun isAudioRealtime(model: String): Boolean = familyOf(model) == RealtimeFamily.AUDIO_REALTIME

    /** 自动轮换候选：仅纳入已确认有免费额度、且单价最低的一档模型 */
    fun rotationModels(): List<String> = PRESETS.filter { it.rotationEligible }.map { it.id }

    fun defaultVoiceFor(model: String): String = find(model)?.defaultVoice ?: when (familyOf(model)) {
        RealtimeFamily.AUDIO_REALTIME -> "longanqian_v3.1"
        else -> "Tina"
    }

    /** 切换模型时自动纠正不兼容的默认音色，避免服务端报 invalid voice。 */
    fun normalizeVoice(model: String, voice: String): String {
        val v = voice.trim()
        val info = find(model)
        val family = info?.family ?: familyOf(model)
        if (family == RealtimeFamily.AUDIO_REALTIME) {
            if (v.isBlank() || v == "Tina" || v == "Cherry" || v == "Serena") {
                return info?.defaultVoice ?: defaultVoiceFor(model)
            }
            // 3.1 与 3.0 系统音色不通用：跨版本时回落到该模型默认音色
            if (info != null && info.supportsLanguage31 && v == "longanqian") return info.defaultVoice
            if (info != null && !info.supportsLanguage31 && v.endsWith("_v3.1")) return info.defaultVoice
            return v
        }
        if (family == RealtimeFamily.OMNI) {
            if (v.isBlank() || v.startsWith("longan")) return "Tina"
            return v
        }
        return v.ifBlank { DEFAULT_VOICE }
    }

    fun supportsSmartTurnV2(model: String): Boolean = find(model)?.supportsSmartTurnV2 ?: false

    fun resolveTurnDetectionType(model: String, requested: String = "auto"): String {
        if (familyOf(model) == RealtimeFamily.OMNI || requested == "server_vad") return "server_vad"
        if (requested == "smart_turn_v2" && supportsSmartTurnV2(model)) return "smart_turn_v2"
        return if (supportsSmartTurnV2(model)) "smart_turn_v2" else "server_vad"
    }

    fun supportsLanguage31(model: String): Boolean = find(model)?.supportsLanguage31 ?: false

    /** 费用估算单价；未知模型回落到 Flash 档价格。 */
    fun priceFor(model: String): RealtimeModelInfo? = find(model)

    fun describeAll(): String = buildString {
        append("自动轮换（").append(rotationModels().joinToString(" / ")).append("）\n")
        for (m in PRESETS) {
            append(m.id).append(" | ").append(m.family.name)
            append(" | 音频入").append(m.inputAudioPrice).append("/出").append(m.outputAudioPrice).append(" 元每百万Token")
            append(" | 免费额度=").append(m.freeQuotaTokens?.let { "${it} Token" } ?: "未确认")
            append(" | 默认音色=").append(m.defaultVoice)
            if (m.rotationEligible) append(" | 参与自动轮换")
            append("\n")
        }
    }
}
