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
                Thread.sleep(150)
                l.onReady()
                repeat(ROUNDS) { round ->
                    if (!running) return@Thread
                    if (round > 0) Thread.sleep(1500)
                    if (!running) return@Thread
                    cancelled = false
                    l.onSpeechStarted()
                    Thread.sleep(900)
                    if (!running) return@Thread
                    l.onUserTranscript("小七，测试第${round + 1}轮", false)
                    Thread.sleep(150)
                    l.onSpeechStopped()
                    l.onUserTranscript("小七，测试第${round + 1}轮", true)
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
                    var sent = 0
                    while (sent < AUDIO_CHUNKS && running && !cancelled) {
                        l.onAudio(tone(120))
                        sent++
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

    override fun sendAudio(pcm: ByteArray, len: Int) {
        // Mock 不校验上行内容，仅保证不阻塞采集线程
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
        private const val AUDIO_CHUNKS = 4
    }
}
