package com.deskpet.eyes.platform.wakeword

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.deskpet.eyes.voice.PcmLoader
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import kotlin.math.abs

/**
 * P3.1 本地离线语音唤醒（sherpa-onnx KWS，中文 zipformer 3.3M int8 模型）。
 *
 * 关键约束：
 * - 完全本地推理，待机阶段不建立任何云端连接，PCM 不上传、不落盘。
 * - 唤醒前不保留音频；唤醒后进入 handoff 状态，仅缓存「唤醒之后」的音频，
 *   用于衔接云端会话建立期间的等待时间，避免首句被截断。
 * - 所有 PCM 采集由本引擎独占；云端会话就绪前会先 stop 本引擎再启动 AudioEngine，
 *   避免两个 AudioRecord 同时抢占麦克风。
 */
class WakeWordEngine(private val ctx: Context) {
    private val appCtx: Context = ctx.applicationContext

    interface Callback {
        fun onWake(keyword: String)
        fun onError(message: String)
    }

    @Volatile var running = false
        private set
    @Volatile private var handoff = false
    /** 集中式唤醒测试模式：命中后不进入会话，只累计统计，方便连续说多次。 */
    @Volatile var testMode = false
        private set
    @Volatile private var stream: com.k2fsa.sherpa.onnx.OnlineStream? = null
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private var spotter: KeywordSpotter? = null
    @Volatile private var callback: Callback? = null
    private val pending = ArrayDeque<ByteArray>()
    private val pendingLock = Object()
    private var lastWakeAt = 0L
    private var gain = 1f

    // ---- 唤醒诊断统计（原始麦克风/增益/削波/命中/延迟） ----
    private val statsLock = Any()
    private data class Hit(
        val keyword: String,
        val atMs: Long,
        val latencyMs: Long,
        val rawPeak: Int,
        val gain: Float,
        val clipPct: Float,
    )

    private val hits = ArrayList<Hit>()
    private var frames = 0L
    private var samplesTotal = 0L
    private var clipSamples = 0L
    private var peakSum = 0.0
    private var peakMax = 0
    private var gainSum = 0.0
    private var startedAt = 0L
    private var speechOnsetAt = 0L

    /** 默认唤醒词（拼音格式与模型 tokens 一致；显示文本在 @ 后面）。 */
    var keywordsPinyin: String = DEFAULT_KEYWORDS_PINYIN
    var threshold: Float = 0.25f
    var score: Float = 1.5f

    fun isLoaded(): Boolean = spotter != null

    fun start(cb: Callback, test: Boolean = false): Boolean {
        if (running) return true
        callback = cb
        testMode = test
        synchronized(pendingLock) { pending.clear() }
        synchronized(statsLock) {
            hits.clear()
            frames = 0
            clipSamples = 0
            samplesTotal = 0
            peakSum = 0.0
            peakMax = 0
            gainSum = 0.0
            startedAt = 0L
            speechOnsetAt = 0L
        }
        handoff = false
        lastWakeAt = 0L
        running = true
        thread = Thread({ loop() }, "deskpet-wake").apply { isDaemon = true; start() }
        Log.i(TAG, "WAKE_START threshold=$threshold score=$score test=$test words=${keywordsPinyin.take(60)}")
        return true
    }

    /** 唤醒已触发：继续采集但只缓存到 pending，等云端会话就绪后交给上行。 */
    fun beginHandoff() {
        handoff = true
    }

    /** 取出唤醒后缓存的 PCM（16k 单声道 PCM16）。 */
    fun drainPending(): ByteArray {
        synchronized(pendingLock) {
            if (pending.isEmpty()) return ByteArray(0)
            val total = pending.sumOf { it.size }
            val out = ByteArray(total)
            var off = 0
            for (chunk in pending) {
                System.arraycopy(chunk, 0, out, off, chunk.size)
                off += chunk.size
            }
            pending.clear()
            return out
        }
    }

    private fun recordHit(keyword: String, now: Long, rawPeak: Int, g: Float) {
        synchronized(statsLock) {
            val clipPct = if (samplesTotal > 0) (clipSamples * 100.0 / samplesTotal).toFloat() else 0f
            val latency = if (speechOnsetAt > 0) now - speechOnsetAt else 0L
            hits.add(Hit(keyword, now, latency, rawPeak, g, clipPct))
            Log.i(TAG, "WAKE_TEST_HIT keyword=$keyword idx=${hits.size} latency_ms=$latency raw_peak=$rawPeak gain=${"%.2f".format(g)} clip_pct=${"%.2f".format(clipPct)}")
        }
    }

    /** 集中式唤醒测试统计（不含任何音频，仅电平与命中数据）。 */
    fun statsJson(): String {
        synchronized(statsLock) {
            val durationS = if (startedAt > 0) (SystemClock.elapsedRealtime() - startedAt) / 1000.0 else 0.0
            val byKeyword = LinkedHashMap<String, Int>()
            for (h in hits) byKeyword[h.keyword] = (byKeyword[h.keyword] ?: 0) + 1
            val latencies = hits.map { it.latencyMs }.filter { it > 0 }
            val rawPeaks = hits.map { it.rawPeak }
            val gains = hits.map { it.gain }
            val sb = StringBuilder()
            sb.append('{')
            sb.append("\"mode\":\"").append(if (testMode) "test" else "normal").append("\",")
            sb.append("\"running\":").append(running).append(',')
            sb.append("\"threshold\":").append(threshold).append(',')
            sb.append("\"score\":").append(score).append(',')
            sb.append("\"duration_s\":").append("%.1f".format(durationS)).append(',')
            sb.append("\"frames\":").append(frames).append(',')
            sb.append("\"raw_peak_avg\":").append(if (frames > 0) (peakSum / frames).toInt() else 0).append(',')
            sb.append("\"raw_peak_max\":").append(peakMax).append(',')
            sb.append("\"gain_avg\":").append("%.2f".format(if (frames > 0) gainSum / frames else 1.0)).append(',')
            sb.append("\"clip_pct\":").append("%.3f".format(if (samplesTotal > 0) clipSamples * 100.0 / samplesTotal else 0.0)).append(',')
            sb.append("\"hits\":").append(hits.size).append(',')
            sb.append("\"hits_by_keyword\":{")
            var first = true
            for ((k, v) in byKeyword) {
                if (!first) sb.append(',')
                first = false
                sb.append(org.json.JSONObject.quote(k)).append(':').append(v)
            }
            sb.append("},")
            sb.append("\"hit_latency_ms\":{")
            sb.append("\"n\":").append(latencies.size)
            if (latencies.isNotEmpty()) {
                val sorted = latencies.sorted()
                sb.append(",\"avg\":").append(sorted.average().toInt())
                sb.append(",\"min\":").append(sorted.first())
                sb.append(",\"max\":").append(sorted.last())
                sb.append(",\"p50\":").append(sorted[sorted.size / 2])
            }
            sb.append("},")
            sb.append("\"hit_raw_peak\":{")
            sb.append("\"n\":").append(rawPeaks.size)
            if (rawPeaks.isNotEmpty()) {
                sb.append(",\"min\":").append(rawPeaks.min()).append(",\"avg\":").append(rawPeaks.average().toInt()).append(",\"max\":").append(rawPeaks.max())
            }
            sb.append("},")
            sb.append("\"hit_gain\":{")
            sb.append("\"n\":").append(gains.size)
            if (gains.isNotEmpty()) sb.append(",\"avg\":").append("%.2f".format(gains.average()))
            sb.append("},")
            sb.append("\"timeline\":[")
            val base = if (startedAt > 0) startedAt else 0L
            hits.forEachIndexed { i, h ->
                if (i > 0) sb.append(',')
                sb.append("{\"t_s\":").append("%.1f".format((h.atMs - base) / 1000.0))
                    .append(",\"kw\":").append(org.json.JSONObject.quote(h.keyword))
                    .append(",\"latency_ms\":").append(h.latencyMs)
                    .append(",\"raw_peak\":").append(h.rawPeak)
                    .append(",\"gain\":").append("%.2f".format(h.gain))
                    .append('}')
            }
            sb.append("]}")
            return sb.toString()
        }
    }

    fun resetStats() {
        synchronized(statsLock) {
            hits.clear()
            frames = 0
            samplesTotal = 0
            clipSamples = 0
            peakSum = 0.0
            peakMax = 0
            gainSum = 0.0
            startedAt = SystemClock.elapsedRealtime()
            speechOnsetAt = 0L
        }
        Log.i(TAG, "WAKE_STATS_RESET")
    }

    fun stop() {
        if (!running && thread == null) return
        running = false
        handoff = false
        val t = thread
        thread = null
        try {
            t?.join(500)
        } catch (_: InterruptedException) {
        }
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        try {
            record?.release()
        } catch (_: Exception) {
        }
        record = null
        stream?.let {
            try {
                spotter?.reset(it)
            } catch (_: Exception) {
            }
        }
        stream = null
        Log.i(TAG, "WAKE_STOP")
    }

    /** 释放模型（退出 APP 时调用）。 */
    fun release() {
        stop()
        try {
            spotter?.release()
        } catch (_: Exception) {
        }
        spotter = null
    }

    private fun ensureSpotter(): KeywordSpotter? {
        spotter?.let { return it }
        val config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "kws/encoder-epoch-99-avg-1-chunk-16-left-64.int8.onnx",
                    decoder = "kws/decoder-epoch-99-avg-1-chunk-16-left-64.int8.onnx",
                    joiner = "kws/joiner-epoch-99-avg-1-chunk-16-left-64.int8.onnx",
                ),
                tokens = "kws/tokens.txt",
                numThreads = 1,
                provider = "cpu",
                modelType = "zipformer2",
            ),
            maxActivePaths = 4,
            keywordsFile = "kws/keywords.txt",
            keywordsScore = score,
            keywordsThreshold = threshold,
            numTrailingBlanks = 1,
        )
        return try {
            KeywordSpotter(assetManager = appCtx.assets, config = config).also {
                spotter = it
                Log.i(TAG, "WAKE_MODEL_LOADED")
            }
        } catch (e: Throwable) {
            Log.e(TAG, "WAKE_MODEL_LOAD_FAIL ${e.javaClass.simpleName}: ${e.message}")
            callback?.onError("wake_model_load_failed")
            null
        }
    }

    private fun loop() {
        val kws = ensureSpotter()
        if (kws == null) {
            running = false
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, FRAME_BYTES * 8),
            )
        } catch (e: Throwable) {
            Log.e(TAG, "WAKE_RECORD_CREATE_FAIL ${e.javaClass.simpleName}")
            callback?.onError("wake_mic_unavailable")
            running = false
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "WAKE_RECORD_INIT_FAIL state=${rec.state}")
            rec.release()
            callback?.onError("wake_mic_init_failed")
            running = false
            return
        }
        record = rec
        try {
            rec.startRecording()
        } catch (e: Throwable) {
            Log.e(TAG, "WAKE_RECORD_START_FAIL ${e.javaClass.simpleName}")
            callback?.onError("wake_mic_start_failed")
            rec.release()
            record = null
            running = false
            return
        }
        val st = try {
            kws.createStream(keywordsPinyin)
        } catch (e: Throwable) {
            Log.e(TAG, "WAKE_STREAM_FAIL ${e.javaClass.simpleName}")
            null
        }
        if (st == null || st.ptr == 0L) {
            callback?.onError("wake_stream_failed")
            rec.stop(); rec.release(); record = null; running = false
            return
        }
        stream = st
        Log.i(TAG, "WAKE_READY")
        val buf = ShortArray(FRAME_SAMPLES)
        gain = 1f
        startedAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "WAKE_STATS_START test=$testMode")
        while (running) {
            val n = try {
                rec.read(buf, 0, buf.size)
            } catch (_: Exception) {
                -1
            }
            if (n <= 0) continue
            var peak = 0
            for (i in 0 until n) {
                val a = abs(buf[i].toInt())
                if (a > peak) peak = a
            }
            // 与聊天采集一致的软件增益，避免远场音量过低导致模型无响应
            val want = if (peak in 120..6000) (6000f / peak).coerceIn(1f, 8f) else 1f
            gain += (want - gain) * 0.15f
            val g = if (gain > 1.05f) gain else 1f
            var clipped = 0
            val floats = FloatArray(n) { i ->
                val v = buf[i] * g
                if (v >= 32700f || v <= -32700f) clipped++
                v.coerceIn(-32768f, 32767f) / 32768f
            }
            synchronized(statsLock) {
                frames++
                samplesTotal += n
                clipSamples += clipped
                peakSum += peak
                gainSum += g
                if (peak > peakMax) peakMax = peak
                // 语音起点：原始峰值超过阈值即视为开始说话，用于计算命中延迟
                if (peak >= SPEECH_ONSET_PEAK) speechOnsetAt = SystemClock.elapsedRealtime()
            }
            if (handoff) {
                appendPending(floats, n, g)
                continue
            }
            try {
                st.acceptWaveform(floats, sampleRate = SAMPLE_RATE)
                while (kws.isReady(st)) {
                    kws.decode(st)
                    val keyword = kws.getResult(st).keyword
                    if (keyword.isNotBlank()) {
                        kws.reset(st)
                        val now = SystemClock.elapsedRealtime()
                        val cooldown = if (testMode) TEST_COOLDOWN_MS else COOLDOWN_MS
                        if (now - lastWakeAt < cooldown) continue
                        lastWakeAt = now
                        recordHit(keyword, now, peak, g)
                        if (!testMode) handoff = true
                        Log.i(
                            TAG,
                            "WAKE_DETECTED keyword=$keyword test=$testMode latency_ms=${now - (if (speechOnsetAt > 0) speechOnsetAt else now)} raw_peak=$peak gain=${"%.2f".format(g)}",
                        )
                        callback?.onWake(keyword)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "WAKE_LOOP_FAIL ${e.javaClass.simpleName}: ${e.message}")
                callback?.onError("wake_engine_error")
                break
            }
        }
        try {
            rec.stop()
        } catch (_: Exception) {
        }
        Log.i(TAG, "WAKE_LOOP_EXIT")
    }

    private fun appendPending(floats: FloatArray, n: Int, g: Float) {
        val bytes = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (floats[i] * 32768f).toInt().coerceIn(-32768, 32767)
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        synchronized(pendingLock) {
            pending.addLast(bytes)
            var total = pending.sumOf { it.size }
            while (total > MAX_PENDING_BYTES && pending.isNotEmpty()) {
                total -= pending.removeFirst().size
            }
        }
    }

    /**
     * Debug / 自动化：把本地 WAV/PCM 文件喂给同一个 KWS 模型，返回检测到的关键词。
     * 仅用于验证模型加载与关键词识别，不经过麦克风。
     */
    fun detectFile(path: String): String {
        val kws = ensureSpotter() ?: run { Log.w(TAG, "KWS_FILE no_model"); return "" }
        val file = File(path).let { if (it.isAbsolute) it else File(appCtx.filesDir, path) }
        if (!file.exists()) { Log.w(TAG, "KWS_FILE missing path=$path"); return "" }
        val raw = file.readBytes()
        val pcm = PcmLoader.to16kMonoPcm16(raw) ?: run { Log.w(TAG, "KWS_FILE bad_format bytes=${raw.size}"); return "" }
        val st = kws.createStream(keywordsPinyin)
        if (st.ptr == 0L) { Log.w(TAG, "KWS_FILE stream_failed words=${keywordsPinyin.take(50)}"); return "" }
        var hit = ""
        var off = 0
        try {
            while (off + 2 <= pcm.size) {
                val n = minOf(FRAME_SAMPLES, (pcm.size - off) / 2)
                val floats = FloatArray(n) { i ->
                    val lo = pcm[off + i * 2].toInt() and 0xFF
                    val hi = pcm[off + i * 2 + 1].toInt()
                    (((hi shl 8) or lo).toShort().toInt() / 32768f)
                }
                st.acceptWaveform(floats, sampleRate = SAMPLE_RATE)
                while (kws.isReady(st)) {
                    kws.decode(st)
                    val kw = kws.getResult(st).keyword
                    if (kw.isNotBlank()) {
                        if (hit.isEmpty()) hit = kw
                        kws.reset(st)
                    }
                }
                off += n * 2
            }
        } catch (e: Throwable) {
            Log.e(TAG, "KWS_FILE_FAIL ${e.javaClass.simpleName}")
        }
        try {
            st.release()
        } catch (_: Exception) {
        }
        Log.i(TAG, "KWS_FILE ${file.name} bytes=${pcm.size} keyword=$hit")
        return hit
    }

    private val assetManager get() = appCtx.assets

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 100ms
        private const val FRAME_BYTES = FRAME_SAMPLES * 2
        private const val MAX_PENDING_BYTES = SAMPLE_RATE * 2 * 3 // 唤醒后最多缓存 3 秒
        private const val COOLDOWN_MS = 1500L
        private const val TEST_COOLDOWN_MS = 900L
        private const val SPEECH_ONSET_PEAK = 900

        const val DEFAULT_KEYWORDS_PINYIN =
            "x iǎo q ī x iǎo q ī @小七小七/n ǐ h ǎo x iǎo q ī @你好小七"

        /** 可用于自动化验证的模型内置测试词（与 sherpa 模型 test_wavs 对应）。 */
        const val TEST_KEYWORDS_PINYIN =
            "n ǚ ér @女儿/f ǎ g uó @法国/j iàn m iàn h uì @见面会/x iǎo ài t óng x ué @小爱同学/n ǐ h ǎo j ūn g ē @你好军哥"
    }
}
