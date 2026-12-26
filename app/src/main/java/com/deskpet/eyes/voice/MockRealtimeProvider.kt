package com.deskpet.eyes.voice

import android.util.Log
import kotlin.math.PI
import kotlin.math.sin

/**
 * Debug 专用 Mock 云端供应商：完全本地模拟一轮真实对话事件流
 * （speech_started / 转录 / 音频增量 / response.done 用量），
 * 用于零付费自动回归：状态机、音频播放、眼睛联动、SQLite 记录都可验证。
 *
 * 只能通过 Debug 广播 `voice mock` 触发，正式版没有入口。
 */
class MockRealtimeProvider : RealtimeProvider {

    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var cancelled = false
    private var listener: RealtimeProvider.Listener? = null

    override fun connect(l: RealtimeProvider.Listener, settings: VoiceSettings) {
        listener = l
        running = true
        cancelled = false
        thread = Thread({
            try {
                Thread.sleep(250)
                l.onOpen()
                if (readyDelayMs > 0) {
                    Log.i(TAG, "MOCK_READY_DELAY ms=$readyDelayMs")
                    Thread.sleep(readyDelayMs)
                } else {
                    Thread.sleep(150)
                }
                l.onReady()
                repeat(ROUNDS) { round ->
                    if (!running) return@Thread
                    if (round > 0) Thread.sleep(1500)
                    if (!running) return@Thread
                    cancelled = false
                    l.onSpeechStarted()
                    Thread.sleep(900)
                    if (!running) return@Thread
                    l.onUserTranscript("朵朵，测试第${round + 1}轮", false)
                    Thread.sleep(150)
                    l.onSpeechStopped()
                    l.onUserTranscript("朵朵，测试第${round + 1}轮", true)
                    Thread.sleep(320)
                    if (!running) return@Thread
                    l.onResponseStarted()
                    val reply = "我在呢，这是第${round + 1}轮本地测试语音。"
                    reply.forEach { ch ->
                        if (!running || cancelled) return@forEach
                        l.onAssistantTranscript(ch.toString(), false)
                        Thread.sleep(28)
                    }
                    // 24kHz 单声道 PCM16 正弦音，每片 120ms，模拟流式播放
                    // P4.11：取消后仍补发 2 片迟到音频（模拟服务端在收到 cancel 前的在途数据），
                    // 客户端应丢弃且不播放，用于验证「取消后不再出声」
                    var sent = 0
                    var late = 0
                    while (sent < AUDIO_CHUNKS && running) {
                        if (cancelled && late >= 2) break
                        if (playAudio) l.onAudio(tone(120))
                        sent++
                        if (cancelled) late++
                        Thread.sleep(60)
                    }
                    if (!running) return@Thread
                    if (!cancelled) {
                        l.onAssistantTranscript(reply, true)
                        l.onAudioDone()
                    }
                    l.onResponseDone("""{"input_tokens":${120 + round * 10},"output_tokens":${80 + round * 5},"total_tokens":${200 + round * 15}}""")
                    Log.i(TAG, "MOCK_ROUND ${round + 1} done cancelled=$cancelled chunks=$sent")
                }
                Log.i(TAG, "MOCK_SCRIPT_FINISHED")
            } catch (e: InterruptedException) {
                Log.i(TAG, "MOCK_THREAD_INTERRUPTED")
            } catch (e: Exception) {
                Log.e(TAG, "MOCK_FAIL ${e.javaClass.simpleName}")
                l.onError(e.message ?: "mock_error")
            }
        }, "deskpet-mock").apply { isDaemon = true; start() }
    }

    /** Phase 9.1：统计上行字节数，供帧序号/字节一致性验证。 */
    @Volatile var receivedBytes = 0L
        private set

    /** Phase 9.1：建连延迟（毫秒），由 VoiceSession 按 DevConfig mock_ready_delay_ms 注入，用于交接测试。 */
    @Volatile var readyDelayMs = 0L

    /** Phase 9.3：诊断静音模式——跳过回复音频播放（保留事件流），用于无回声干扰的正式链路采集验证。 */
    @Volatile var playAudio = true

    override fun sendAudio(pcm: ByteArray, len: Int): Boolean {
        // Mock 不校验上行内容，仅统计字节并保证不阻塞采集线程
        if (len > 0) receivedBytes += len
        return running
    }

    override fun cancelResponse() {
        cancelled = true
        Log.i(TAG, "MOCK_RESPONSE_CANCELLED")
    }

    override fun close() {
        running = false
        listener = null
        thread?.interrupt()
        thread = null
    }

    private fun tone(ms: Int): ByteArray {
        val samples = AudioEngine.SAMPLE_RATE_OUT * ms / 1000
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (sin(2.0 * PI * 440.0 * i / AudioEngine.SAMPLE_RATE_OUT) * 4200).toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val ROUNDS = 2
        /** 12 片 × 120ms = 1.44s 播放，留出足够的自然打断测试窗口 */
        private const val AUDIO_CHUNKS = 12
    }
}
