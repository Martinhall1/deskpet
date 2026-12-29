package com.deskpet.eyes.voice

import org.json.JSONObject

/**
 * 实时语音供应商抽象：本阶段只实现阿里云百炼 Qwen-Omni-Realtime，
 * 后续接 Gemini Live / OpenAI Realtime 时只需再加一个实现。
 *
 * 约定：除 [connect] 外均可在任意线程调用；回调在供应商自己的线程发出，
 * 使用方负责切回主线程。
 */
interface RealtimeProvider {

    interface Listener {
        /** WebSocket 已握手成功（此时还没收到 session.created）。 */
        fun onOpen()

        /** 会话配置已生效，可以从这里开始送音频。 */
        fun onReady()

        /** 服务端 VAD 判定用户开口。 */
        fun onSpeechStarted()

        /** 服务端 VAD 判定用户说完。 */
        fun onSpeechStopped()

        /** 用户侧文字转录，final=false 为实时预览。 */
        fun onUserTranscript(text: String, final: Boolean)

        /** 模型开始生成回答（首个 response 事件）。 */
        fun onResponseStarted()

        /** Base64 解码后的 PCM 音频片段。 */
        fun onAudio(pcm: ByteArray)

        /** 本轮音频生成结束（被打断时同样会收到）。 */
        fun onAudioDone()

        /** 模型侧文字转录，final=false 为增量。 */
        fun onAssistantTranscript(text: String, final: Boolean)

        /** 本轮结束，usage 为服务端返回的原始用量 JSON（可能为 null）。 */
        fun onResponseDone(usage: String?)

        fun onError(message: String)

        /** 连接结束（正常 close 或异常都会回调一次）。 */
        fun onClosed(reason: String)

        /** Phase 7.1 语义门控：模型判断当前话语不是在和朵朵说，调用 stay_quiet 保持安静。 */
        fun onStayQuiet(reason: String) {}
        /** response/工具等结构化诊断；实现方异步落盘，不得阻塞供应商回调线程。 */
        fun onDiagnostic(name: String, data: JSONObject) {}
    }

    fun connect(listener: Listener, settings: VoiceSettings)

    /** 发送一帧 PCM16 单声道 16k 音频；返回 true 表示本地发送队列已接受（不代表云端已接收）。 */
    fun sendAudio(pcm: ByteArray, len: Int): Boolean

    /** 取消正在生成的回答（用户打断）。 */
    fun cancelResponse()
    fun cancelResponse(reason: String) { cancelResponse() }

    fun close()
}
