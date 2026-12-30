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
                    val reply = scriptedReplyText ?: "我在呢，这是第${round + 1}轮本地测试语音。"
                    reply.forEach { ch ->
                        if (!running || cancelled) return@forEach
                        l.onAssistantTranscript(ch.toString(), false)
                        Thread.sleep(28)
                    }
                    // Phase 9.4：真实回复 PCM（24kHz mono PCM16）优先；缺省退回 440Hz 正弦，
                    // 每片 120ms 流式播放，取消后仍补发 2 片迟到音频（验证客户端丢弃）
                    var sent = 0
                    var late = 0
                    val pcm = playPcm
                    if (pcm != null) {
                        val chunkBytes = AudioEngine.SAMPLE_RATE_OUT * 120 / 1000 * 2
                        var off = 0
                        while (off < pcm.size && running) {
                            if (cancelled && late >= 2) break
                            val end = minOf(pcm.size, off + chunkBytes)
                            l.onAudio(pcm.copyOfRange(off, end))
                            sent++
                            if (cancelled) late++
                            off = end
                            Thread.sleep(60)
                        }
                    } else {
                        while (sent < AUDIO_CHUNKS && running) {
                            if (cancelled && late >= 2) break
                            if (playAudio) l.onAudio(tone(120))
                            sent++
                            if (cancelled) late++
                            Thread.sleep(60)
                        }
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

    /** Phase 9.4：真实回复 PCM（24kHz mono PCM16），设置后代替 440Hz 正弦（回声测试必须自然语音）。 */
    @Volatile var playPcm: ByteArray? = null

    /** 可选：让 diag 的转录与注入回复一致，验证自身复述关闭词的抑制。 */
    @Volatile var scriptedReplyText: String? = null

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
        val callback = listener
        listener = null
        thread?.interrupt()
        thread = null
        // 与真实供应商一致：连接关闭必须通知状态机，调试拒收才能验证重连恢复。
        callback?.onClosed("client_close")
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

        /**
         * Phase 9.4：解析 WAV 并转成 24kHz/mono/PCM16 裸 PCM（支持 16k/24k 单声道 16bit）。
         * 供回声测试播放「真实朵朵回复」（自然语音频谱，而非 440Hz 正弦）。
         */
        fun loadWav24k(path: String): ByteArray? {
            return try {
                val b = java.io.File(path).readBytes()
                if (b.size < 44 || b[0] != 'R'.code.toByte() || b[8] != 'W'.code.toByte()) return null
                var off = 12
                var dataOff = -1; var dataLen = 0
                var sr = 0; var ch = 0; var bits = 0
                fun u16(o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
                fun u32(o: Int) = u16(o) or (u16(o + 2) shl 16)
                while (off + 8 <= b.size) {
                    val id = String(b, off, 4, Charsets.US_ASCII)
                    val sz = u32(off + 4)
                    when (id) {
                        "fmt " -> { ch = u16(off + 10); sr = u32(off + 12); bits = u16(off + 22) }
                        "data" -> { dataOff = off + 8; dataLen = sz }
                    }
                    off += 8 + sz + (sz and 1)
                }
                if (dataOff < 0 || sr <= 0 || ch != 1 || bits != 16) return null
                val pcm = b.copyOfRange(dataOff, minOf(b.size, dataOff + dataLen))
                when (sr) {
                    24000 -> pcm
                    16000 -> upsample16to24(pcm)
                    else -> null
                }
            } catch (_: Exception) {
                null
            }
        }

        /** 16kHz→24kHz 线性插值上采样。 */
        private fun upsample16to24(pcm: ByteArray): ByteArray {
            val nIn = pcm.size / 2
            val nOut = nIn * 3 / 2
            val out = ByteArray(nOut * 2)
            fun s(i: Int): Int = ((pcm[i * 2].toInt() and 0xFF) or (pcm[i * 2 + 1].toInt() shl 8)).toShort().toInt()
            for (i in 0 until nOut) {
                val pos = i * 2.0 / 3.0
                val i0 = pos.toInt().coerceIn(0, nIn - 1)
                val i1 = minOf(i0 + 1, nIn - 1)
                val frac = pos - i0
                val v = (s(i0) * (1.0 - frac) + s(i1) * frac).toInt()
                out[i * 2] = (v and 0xFF).toByte()
                out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            return out
        }
    }
}
