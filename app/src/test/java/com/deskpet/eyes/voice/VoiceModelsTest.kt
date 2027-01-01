package com.deskpet.eyes.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceModelsTest {
    @Test
    fun `受控VAD矩阵使用协议明确支持的组合`() {
        assertEquals("smart_turn_v2", VoiceModels.resolveTurnDetectionType(AUDIO, "smart_turn_v2"))
        assertEquals("server_vad", VoiceModels.resolveTurnDetectionType(AUDIO, "server_vad"))
        assertEquals("server_vad", VoiceModels.resolveTurnDetectionType(OMNI, "server_vad"))
    }

    @Test
    fun `默认auto保持原模型策略且Omni不支持smart_turn_v2`() {
        assertEquals("smart_turn_v2", VoiceModels.resolveTurnDetectionType(AUDIO, "auto"))
        assertEquals("server_vad", VoiceModels.resolveTurnDetectionType(OMNI, "auto"))
        assertEquals("server_vad", VoiceModels.resolveTurnDetectionType(OMNI, "smart_turn_v2"))
    }

    private companion object {
        const val AUDIO = "qwen-audio-3.1-realtime-flash"
        const val OMNI = "qwen3.8-omni-flash-realtime"
    }
}
