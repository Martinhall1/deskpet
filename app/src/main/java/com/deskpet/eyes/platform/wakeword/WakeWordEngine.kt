package com.deskpet.eyes.platform.wakeword

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import com.deskpet.eyes.voice.PcmLoader
import com.deskpet.eyes.voice.WakeHandoffBuffer
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.sqrt

internal fun isOfficialWakeKeyword(keyword: String): Boolean = keyword == "你好朵朵" || keyword == "朵朵你好"

/**
 * P3.1 本地离线语音唤醒（sherpa-onnx KWS，中文 zipformer 3.3M int8 模型）。
 *
 * 关键约束：
 * - 完全本地推理，待机阶段不建立任何云端连接，PCM 不上传、不落盘。
 * - 唤醒前不保留音频；唤醒后进入 handoff 状态，仅缓存「唤醒之后」的音频，
 *   用于衔接云端会话建立期间的等待时间，避免首句被截断。
 * - 所有 PCM 采集由本引擎独占；云端会话就绪前会先 stop 本引擎再启动 AudioEngine，
 *   避免两个 AudioRecord 同时抢占麦克风。
 *
 * Phase 3.10 统计口径：
 * - 声学起点：连续静音 >= 800ms 后的第一个原始峰值 >= 900 的 100ms 帧；
 * - 模型命中：KeywordSpotter 返回非空关键词的时刻；
 * - 界面响应：命中回调投递到主线程完成所需时间（单列统计）；
 * - 延迟 = 模型命中 - 声学起点。超出 50~5000ms 的样本标记为未知，不参与分位数。
 * - sherpa-onnx KeywordSpotterResult 只暴露 keyword/tokens/timestamps，不暴露路径分数，
 *   因此「唤醒分数分布」标记为 UNKNOWN，不伪造数据。
 */
class WakeWordEngine(private val ctx: Context) {
    private val appCtx: Context = ctx.applicationContext

    interface Callback {
        fun onWake(keyword: String)
        fun onError(message: String)
        fun onDiagnostic(name: String, data: JSONObject) {}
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
    private val pending = WakeHandoffBuffer(MAX_PENDING_BYTES)

    /** Phase 9.6：串行化所有 sherpa-onnx 解码调用（sherpa 非线程安全）：实时采集线程 / feedShared / detectFile 共用。 */
    private val decodeLock = Any()
    private var lastWakeAt = 0L
    private var gain = 1f
    /** 停止后的统计快照：重启监听清空统计后仍能取到上一轮测试结果。 */
    @Volatile private var frozenStats: String? = null

    // ---- 唤醒诊断统计（原始麦克风/增益/削波/命中/延迟/推理耗时） ----
    private val statsLock = Any()
    private class Hit(
        val keyword: String,
        val atMs: Long,
        val latencyMs: Long,
        val rawPeak: Int,
        val gain: Float,
        val clipPct: Float,
        val kwDurMs: Long,
        val matched: Boolean,
        val hadMarkers: Boolean,
    ) {
        var uiMs: Long = -1
    }

    private val hits = ArrayList<Hit>()
    private val markers = ArrayList<Long>()
    private val markerHit = ArrayList<Boolean>()
    private var testExpected = 0
    private var testDistance = ""
    private var testEnv = ""
    private var frames = 0L
    private var samplesTotal = 0L
    private var clipSamples = 0L
    private var peakSum = 0.0
    private var peakMax = 0
    private var gainSum = 0.0
    private var startedAt = 0L
    private var speechOnsetAt = 0L
    private var lastLoudAt = 0L
    private var speechActive = false
    private val peakHistogram = IntArray(8)
    private val inferMs = ArrayDeque<Long>()
    private var inferSumMs = 0.0
    private var inferCount = 0L
    private var inferMaxMs = 0L
    private var testFeedSamples = 0L
    private var testFeedFrames = 0L
    private val liveTrace = ArrayList<JSONObject>()

    /** 默认唤醒词（拼音格式与模型 tokens 一致；显示文本在 @ 后面）。 */
    var keywordsPinyin: String = DEFAULT_KEYWORDS_PINYIN
    var threshold: Float = 0.25f
    var score: Float = 1.5f

    fun isLoaded(): Boolean = spotter != null

    fun start(
        cb: Callback,
        test: Boolean = false,
        expected: Int = 0,
        distance: String = "",
        env: String = "",
    ): Boolean {
        if (running) return true
        callback = cb
        testMode = test
        frozenStats = null
        pending.clear()
        synchronized(statsLock) {
            hits.clear()
            markers.clear()
            markerHit.clear()
            testExpected = if (expected > 0) expected else 0
            testDistance = distance
            testEnv = env
            frames = 0
            clipSamples = 0
            samplesTotal = 0
            peakSum = 0.0
            peakMax = 0
            gainSum = 0.0
            startedAt = 0L
            speechOnsetAt = 0L
            lastLoudAt = 0L
            speechActive = false
            peakHistogram.fill(0)
            inferMs.clear()
            inferSumMs = 0.0
            inferCount = 0
            inferMaxMs = 0
            testFeedSamples = 0
            testFeedFrames = 0
            liveTrace.clear()
        }
        handoff = false
        lastWakeAt = 0L
        running = true
        thread = Thread({ loop() }, "deskpet-wake").apply { isDaemon = true; start() }
        Log.i(TAG, "WAKE_START threshold=$threshold score=$score test=$test expected=$expected kw_count=${keywordsPinyin.split('/').size} words=${keywordsPinyin.take(60)}")
        return true
    }

    /** 唤醒已触发：继续采集但只缓存到 pending，等云端会话就绪后交给上行。 */
    fun beginHandoff() {
        handoff = true
    }

    /** 取出唤醒后缓存的 PCM（16k 单声道 PCM16）。 */
    fun drainPending(): ByteArray = pending.drain()
    fun drainPendingFrames(): List<com.deskpet.eyes.voice.WakeHandoffFrame> = pending.drainFrames()

    /** 当前 handoff 缓冲时长（毫秒），供安静唤醒恢复路径诊断。 */
    fun pendingSizeMs(): Long = pending.sizeBytes() / 32L
    fun pendingDroppedBytes(): Long = pending.droppedBytes

    /** 集中式批次测试：调用方标记一次「预计呼叫」，命中落在后续窗口内算命中，否则算漏唤醒。 */
    fun markExpected(label: String = "") {
        synchronized(statsLock) {
            markers.add(SystemClock.elapsedRealtime())
            markerHit.add(false)
            if (testExpected < markers.size) testExpected = markers.size
            Log.i(TAG, "WAKE_TEST_MARK #${markers.size} label=$label")
        }
    }

    private fun recordHit(keyword: String, now: Long, rawPeak: Int, g: Float, kwDurMs: Long) {
        synchronized(statsLock) {
            val clipPct = if (samplesTotal > 0) (clipSamples * 100.0 / samplesTotal).toFloat() else 0f
            // 延迟口径：声学起点（连续静音 >= 800ms 后第一帧高能量）→ 模型命中
            val rawLatency = if (speechOnsetAt > 0L) now - speechOnsetAt else -1L
            val latency = if (rawLatency in 50L..5000L) rawLatency else -1L
            var matched = false
            for (i in markers.indices.reversed()) {
                if (!markerHit[i] && now - markers[i] in 0L..MARK_WINDOW_MS) {
                    markerHit[i] = true
                    matched = true
                    break
                }
            }
            val h = Hit(keyword, now, latency, rawPeak, g, clipPct, kwDurMs, matched, markers.isNotEmpty())
            hits.add(h)
            Log.i(
                TAG,
                "WAKE_TEST_HIT keyword=$keyword idx=${hits.size} latency_ms=$latency raw_peak=$rawPeak " +
                    "gain=${"%.2f".format(g)} clip_pct=${"%.2f".format(clipPct)} kw_dur_ms=$kwDurMs matched=$matched",
            )
            try {
                callback?.onDiagnostic("T1_WAKEWORD_END", JSONObject().put("event_mono_ms", now - kwDurMs)
                    .put("estimated", true).put("estimate", "keyword_timestamps"))
                callback?.onDiagnostic("T2_KWS_HIT", JSONObject().put("event_mono_ms", now)
                    .put("keyword", keyword).put("acoustic_latency_ms", latency)
                    .put("keyword_duration_ms", kwDurMs).put("threshold", threshold).put("score", score)
                    .put("infer_ms", inferMs.lastOrNull() ?: -1L))
            } catch (_: Exception) {
            }
        }
    }

    /** 界面响应延迟：命中回调投递到主线程完成后再回填，与模型延迟分开统计。 */
    fun noteUiResponse(delayMs: Long) {
        synchronized(statsLock) {
            hits.lastOrNull()?.uiMs = delayMs.coerceAtLeast(0L)
        }
    }

    /** 集中式唤醒测试统计（不含任何音频，仅电平、耗时与命中数据）。 */
    fun statsJson(): String {
        if (!running) {
            frozenStats?.let { return it }
        }
        return buildStatsJson(running)
    }

    private fun buildStatsJson(runningFlag: Boolean): String {
        synchronized(statsLock) {
            val durationS = if (startedAt > 0) (SystemClock.elapsedRealtime() - startedAt) / 1000.0 else 0.0
            val byKeyword = LinkedHashMap<String, Int>()
            for (h in hits) byKeyword[h.keyword] = (byKeyword[h.keyword] ?: 0) + 1
            val latencies = hits.map { it.latencyMs }.filter { it > 0 }
            val unknownLatency = hits.count { it.latencyMs <= 0 }
            val rawPeaks = hits.map { it.rawPeak }
            val gains = hits.map { it.gain }
            val ui = hits.map { it.uiMs }.filter { it >= 0 }
            val kwDurs = hits.map { it.kwDurMs }.filter { it > 0 }
            val usedMarkers = markers.isNotEmpty()
            val expected = maxOf(if (usedMarkers) markers.size else 0, testExpected.coerceAtLeast(0))
            val matched = if (usedMarkers) markerHit.count { it } else minOf(hits.size, expected)
            val missed = if (usedMarkers) (expected - matched).coerceAtLeast(0) else (expected - hits.size).coerceAtLeast(0)
            val falseWakes = if (usedMarkers) hits.count { h -> h.hadMarkers && !h.matched } else (hits.size - expected).coerceAtLeast(0)
            val sb = StringBuilder()
            sb.append('{')
            sb.append("\"mode\":\"").append(if (testMode) "test" else "normal").append("\",")
            sb.append("\"running\":").append(runningFlag).append(',')
            sb.append("\"threshold\":").append(threshold).append(',')
            sb.append("\"score\":").append(score).append(',')
            sb.append("\"distance\":").append(org.json.JSONObject.quote(testDistance)).append(',')
            sb.append("\"environment\":").append(org.json.JSONObject.quote(testEnv)).append(',')
            sb.append("\"expected\":").append(expected).append(',')
            sb.append("\"matched\":").append(matched).append(',')
            sb.append("\"missed\":").append(missed).append(',')
            sb.append("\"false_wakes\":").append(falseWakes).append(',')
            sb.append("\"duration_s\":").append("%.1f".format(durationS)).append(',')
            sb.append("\"frames\":").append(frames).append(',')
            sb.append("\"raw_peak_avg\":").append(if (frames > 0) (peakSum / frames).toInt() else 0).append(',')
            sb.append("\"raw_peak_max\":").append(peakMax).append(',')
            sb.append("\"gain_avg\":").append("%.2f".format(if (frames > 0) gainSum / frames else 1.0)).append(',')
            sb.append("\"clip_pct\":").append("%.3f".format(if (samplesTotal > 0) clipSamples * 100.0 / samplesTotal else 0.0)).append(',')
            sb.append("\"raw_peak_hist\":[")
            for (i in peakHistogram.indices) {
                if (i > 0) sb.append(',')
                sb.append(peakHistogram[i])
            }
            sb.append("],")
            sb.append("\"kws_infer\":{")
            sb.append("\"frames\":").append(inferCount)
            sb.append(",\"avg_ms\":").append("%.2f".format(if (inferCount > 0) inferSumMs / inferCount else 0.0))
            sb.append(",\"max_ms\":").append(inferMaxMs)
            if (inferMs.isNotEmpty()) {
                val sorted = inferMs.sorted()
                sb.append(",\"p95_ms\":").append(sorted[((sorted.size - 1) * 0.95).toInt().coerceIn(0, sorted.size - 1)])
            }
            sb.append("},")
            sb.append("\"score_distribution\":\"UNKNOWN\",")
            sb.append("\"score_note\":\"sherpa-onnx KeywordSpotterResult 不暴露路径分数，无法统计分数分布\",")
            sb.append("\"latency_def\":\"acoustic_onset(800ms quiet gap + first frame peak>=900) -> kws_hit\",")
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
            sb.append(",\"unknown\":").append(unknownLatency)
            if (latencies.isNotEmpty()) {
                val sorted = latencies.sorted()
                sb.append(",\"avg\":").append(sorted.average().toInt())
                sb.append(",\"min\":").append(sorted.first())
                sb.append(",\"max\":").append(sorted.last())
                sb.append(",\"p50\":").append(sorted[sorted.size / 2])
                sb.append(",\"p95\":").append(sorted[((sorted.size - 1) * 0.95).toInt().coerceIn(0, sorted.size - 1)])
            }
            sb.append("},")
            sb.append("\"hit_ui_ms\":{")
            sb.append("\"n\":").append(ui.size)
            if (ui.isNotEmpty()) sb.append(",\"avg\":").append(ui.average().toInt()).append(",\"max\":").append(ui.max())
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
            sb.append("\"hit_keyword_duration_ms\":{")
            sb.append("\"n\":").append(kwDurs.size)
            if (kwDurs.isNotEmpty()) sb.append(",\"avg\":").append(kwDurs.average().toInt())
            sb.append("},")
            sb.append("\"timeline\":[")
            val base = if (startedAt > 0) startedAt else 0L
            hits.forEachIndexed { i, h ->
                if (i > 0) sb.append(',')
                sb.append("{\"t_s\":").append("%.1f".format((h.atMs - base) / 1000.0))
                    .append(",\"kw\":").append(org.json.JSONObject.quote(h.keyword))
                    .append(",\"latency_ms\":").append(h.latencyMs)
                    .append(",\"ui_ms\":").append(h.uiMs)
                    .append(",\"raw_peak\":").append(h.rawPeak)
                    .append(",\"gain\":").append("%.2f".format(h.gain))
                    .append(",\"matched\":").append(h.matched)
                    .append('}')
            }
            sb.append("],\"live_trace_path_score_available\":false,\"live_trace\":")
            sb.append(JSONArray(liveTrace).toString())
            sb.append("}")
            return sb.toString()
        }
    }

    fun resetStats() {
        synchronized(statsLock) {
            hits.clear()
            markers.clear()
            markerHit.clear()
            testExpected = 0
            frames = 0
            samplesTotal = 0
            clipSamples = 0
            peakSum = 0.0
            peakMax = 0
            gainSum = 0.0
            startedAt = SystemClock.elapsedRealtime()
            speechOnsetAt = 0L
            lastLoudAt = 0L
            speechActive = false
            peakHistogram.fill(0)
            inferMs.clear()
            inferSumMs = 0.0
            inferCount = 0
            inferMaxMs = 0
        }
        frozenStats = null
        Log.i(TAG, "WAKE_STATS_RESET")
    }

    fun stop() {
        com.deskpet.eyes.core.capture.CaptureStore.finishKwsInputOnce(appCtx, "engine_stop")
        if (!running && thread == null) return
        val stopStartedAt = SystemClock.elapsedRealtime()
        if (running) {
            // 先冻结统计快照，避免停止/重启监听后调用方读到空统计
            frozenStats = buildStatsJson(false)
        }
        running = false
        handoff = false
        // Phase 9.6：先停录音打断阻塞中的 read，再等待采集线程退出；
        // 线程未退出时绝不 reset spotter/stream —— 原生解码线程与 reset 并发会导致 SIGSEGV（deskpet-wake 段错误）
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        val t = thread
        thread = null
        val joinStartedAt = SystemClock.elapsedRealtime()
        try {
            t?.join(2000)
        } catch (_: InterruptedException) {
        }
        val stillAlive = t?.isAlive == true
        if (stillAlive) {
            Log.w(TAG, "WAKE_STOP_THREAD_STUCK alive=true skip_spotter_reset")
        }
        try {
            record?.release()
        } catch (_: Exception) {
        }
        record = null
        if (!stillAlive) {
            try {
                synchronized(decodeLock) {
                    stream?.let {
                        spotter?.reset(it)
                    }
                }
            } catch (_: Exception) {
            }
        }
        stream = null
        val now = SystemClock.elapsedRealtime()
        Log.i(TAG, "WAKE_STOP join_ms=${now - joinStartedAt} total_ms=${now - stopStartedAt} stuck=$stillAlive")
    }

    /** 释放模型（退出 APP 时调用）。 */
    fun release() {
        stop()
        releaseShared()
        try {
            synchronized(decodeLock) {
                spotter?.release()
            }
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
            // Phase 9.9 保留既有 64 条活跃路径，避免改变解码行为；当前仅 2 个正式词与少量完整负样本。
            // 避免解码时不同起始音节（d/n/h/w/x/z/q 等）与短词互相竞争被剪枝。
            maxActivePaths = 64,
            // 注意：sherpa-onnx 要求 keywordsFile 必须存在，且 createStream(keywordsPinyin) 会把
            // 传入词表追加到文件词表后面。因此 assets/kws/keywords.txt 只保留一条长词占位（避免
            // 与运行时 45 词表重复叠加），真正生效的词表统一由 WakeWordEngine.DEFAULT_KEYWORDS_PINYIN 提供。
            keywordsFile = "kws/keywords.txt",
            keywordsScore = score,
            keywordsThreshold = threshold,
            numTrailingBlanks = 1,
        )
        return try {
            val loadStartedAt = SystemClock.elapsedRealtime()
            KeywordSpotter(assetManager = appCtx.assets, config = config).also {
                spotter = it
                Log.i(TAG, "WAKE_MODEL_LOADED cost_ms=${SystemClock.elapsedRealtime() - loadStartedAt}")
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
            // 真机实测：VOICE_COMMUNICATION 在 vivo 上几乎全零（7 小时 26 万帧 raw_peak_avg=0），
            // 与 DesktopListener 保持一致改用 VOICE_RECOGNITION，否则 KWS 永远收不到声音。
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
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
            val frameAt = SystemClock.elapsedRealtime()
            var peak = 0
            for (i in 0 until n) {
                val a = abs(buf[i].toInt())
                if (a > peak) peak = a
            }
            // 与聊天采集一致的软件增益，避免远场音量过低导致模型无响应；起音快、回落慢
            val want = if (peak in 60..6000) (9000f / peak).coerceIn(1f, 40f) else 1f
            val alpha = if (want > gain) 0.6f else 0.2f
            gain += (want - gain) * alpha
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
                peakHistogram[histBucket(peak)]++
                // 声学起点：连续静音 >= 800ms 后第一帧高能量；短停顿不清零，避免句中被重算成极低延迟
                if (peak >= SPEECH_ONSET_PEAK) {
                    if (!speechActive) {
                        if (frameAt - lastLoudAt > ONSET_GAP_MS) speechOnsetAt = frameAt
                        speechActive = true
                    }
                    lastLoudAt = frameAt
                } else if (speechActive && frameAt - lastLoudAt > ONSET_GAP_MS) {
                    speechActive = false
                }
            }
            if (handoff) {
                appendPending(floats, buf, n, frameAt, g)
                continue
            }
            com.deskpet.eyes.core.capture.CaptureStore.kwsInputFrame(appCtx, floats, n)
            try {
                // Phase 9.6：解码调用与 feedShared/detectFile 串行化（sherpa-onnx 非线程安全）
                synchronized(decodeLock) {
                    val inferStartNs = System.nanoTime()
                    val traceSampleStart = testFeedSamples
                    val traceFrameIndex = testFeedFrames
                    testFeedSamples += n
                    testFeedFrames++
                    st.acceptWaveform(floats, sampleRate = SAMPLE_RATE)
                    var hitKeyword = ""
                    var hitKwDurMs = 0L
                    var traceKeyword = ""
                    var traceDecodes = 0
                    val traceTokens = JSONArray()
                    val traceTimestamps = JSONArray()
                    while (kws.isReady(st)) {
                        kws.decode(st)
                        traceDecodes++
                        val res = kws.getResult(st)
                        val keyword = res.keyword
                        if (keyword.isNotBlank()) {
                            traceKeyword = keyword
                            res.tokens?.forEach { traceTokens.put(it) }
                            res.timestamps?.forEach { traceTimestamps.put(it.toDouble()) }
                            kws.reset(st)
                            if (keyword.startsWith(REJECT_PREFIX)) {
                                // 负样本只丢弃本次结果，不占用正式唤醒冷却，避免紧接着的正确呼叫被屏蔽。
                                Log.i(TAG, "WAKE_GUARD_REJECT label=$keyword")
                            } else if (!isOfficialWakeKeyword(keyword)) {
                                Log.i(TAG, "WAKE_UNLISTED_REJECT label=$keyword")
                            } else {
                                val ts = res.timestamps
                                if (ts != null && ts.size >= 2) {
                                    hitKwDurMs = ((ts.last() - ts.first()) * 1000f).toLong().coerceAtLeast(0L)
                                }
                                hitKeyword = keyword
                            }
                            break
                        }
                    }
                    val inferCostMs = (System.nanoTime() - inferStartNs) / 1_000_000L
                    if (testMode) {
                        synchronized(statsLock) {
                            if (liveTrace.size < 1500) {
                                liveTrace.add(JSONObject()
                                    .put("frame_index", traceFrameIndex)
                                    .put("input_sample_start", traceSampleStart)
                                    .put("input_sample_end", traceSampleStart + n)
                                    .put("feed_start_ms", traceSampleStart / 16)
                                    .put("feed_end_ms", (traceSampleStart + n) / 16)
                                    .put("raw_peak", peak).put("gain", g.toDouble())
                                    .put("decode_count", traceDecodes)
                                    .put("configured_score", score.toDouble())
                                    .put("configured_threshold", threshold.toDouble())
                                    .put("path_score", JSONObject.NULL)
                                    .put("keyword", traceKeyword)
                                    .put("decision", if (traceKeyword.isBlank()) "none" else if (traceKeyword.startsWith(REJECT_PREFIX)) "guard_reject" else if (!isOfficialWakeKeyword(traceKeyword)) "unlisted_reject" else "official_candidate")
                                    .put("tokens", traceTokens).put("timestamps", traceTimestamps))
                            }
                        }
                    }
                    synchronized(statsLock) {
                        inferCount++
                        inferSumMs += inferCostMs
                        if (inferCostMs > inferMaxMs) inferMaxMs = inferCostMs
                        inferMs.addLast(inferCostMs)
                        while (inferMs.size > MAX_INFER_SAMPLES) inferMs.removeFirst()
                    }
                    if (hitKeyword.isNotBlank()) {
                        val now = SystemClock.elapsedRealtime()
                        val cooldown = if (testMode) TEST_COOLDOWN_MS else COOLDOWN_MS
                        if (now - lastWakeAt < cooldown) {
                            Log.i(TAG, "WAKE_COOLDOWN_SKIP keyword=$hitKeyword left_ms=${cooldown - (now - lastWakeAt)}")
                        } else {
                            lastWakeAt = now
                            com.deskpet.eyes.core.capture.CaptureStore.finishKwsInputOnce(appCtx, "accepted_hit")
                            recordHit(hitKeyword, now, peak, g, hitKwDurMs)
                            if (!testMode) {
                                handoff = true
                                // 命中帧本身也进入 FIFO，再通知主线程；首句紧跟关键词时不从下一帧才开始。
                                appendPending(floats, buf, n, frameAt, g)
                            }
                            Log.i(
                                TAG,
                                "WAKE_DETECTED keyword=$hitKeyword test=$testMode " +
                                    "latency_ms=${now - (if (speechOnsetAt > 0) speechOnsetAt else now)} " +
                                    "raw_peak=$peak gain=${"%.2f".format(g)}",
                            )
                            callback?.onWake(hitKeyword)
                        }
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

    private fun histBucket(peak: Int): Int = when {
        peak < 120 -> 0
        peak < 300 -> 1
        peak < 900 -> 2
        peak < 2000 -> 3
        peak < 6000 -> 4
        peak < 12000 -> 5
        peak < 20000 -> 6
        else -> 7
    }

    private fun appendPending(floats: FloatArray, raw: ShortArray, n: Int, frameAt: Long, gain: Float) {
        val bytes = ByteArray(n * 2)
        var rawPeak = 0
        var processedPeak = 0
        for (i in 0 until n) {
            val rawValue = raw[i].toInt()
            val rawMagnitude = if (rawValue < 0) -rawValue else rawValue
            rawPeak = maxOf(rawPeak, rawMagnitude)
            val v = (floats[i] * 32768f).toInt().coerceIn(-32768, 32767)
            processedPeak = maxOf(processedPeak, if (v < 0) -v else v)
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        pending.append(bytes, frameAt, rawPeak, processedPeak, gain)
    }

    // ---------------- Phase 7.11：与 DesktopListener 共享同一麦克风流的 KWS ----------------

    private var sharedSpotter: KeywordSpotter? = null
    private var sharedStream: com.k2fsa.sherpa.onnx.OnlineStream? = null
    private var sharedLastHitAt = 0L
    @Volatile private var sharedReady = false
    @Volatile private var sharedOfficialWakeOnly = false

    /**
     * 准备共享 KWS（不单独占用麦克风，由 DesktopListener 逐帧喂入已做软件增益的 16k PCM16）。
     * 返回是否可用。关键词/阈值/得分动态变更时会重新创建 spotter。
     */
    @Synchronized
    fun prepareShared(keywords: String, threshold: Float, score: Float): Boolean {
        try {
            val sameConfig = sharedSpotter != null && keywordsPinyin == keywords && this.threshold == threshold && this.score == score
            this.keywordsPinyin = keywords
            this.threshold = threshold
            this.score = score
            sharedOfficialWakeOnly = keywords == DEFAULT_KEYWORDS_PINYIN || keywords == OFFICIAL_WAKE_KEYWORDS_PINYIN
            if (!sameConfig) {
                // Phase 9.6：先安全停止独立采集线程（join 后再动 spotter），
                // 否则安静模式独立 KWS 正在解码时释放模型会导致 deskpet-wake 线程 SIGSEGV
                stop()
                synchronized(decodeLock) {
                    try {
                        sharedStream?.let { sharedSpotter?.reset(it) }
                    } catch (_: Exception) {
                    }
                    sharedStream = null
                    try {
                        sharedSpotter?.release()
                    } catch (_: Exception) {
                    }
                    sharedSpotter = null
                    try {
                        spotter?.release()
                    } catch (_: Exception) {
                    }
                    spotter = null
                }
            }
            val kws = sharedSpotter ?: ensureSpotter()?.also { sharedSpotter = it }
            if (kws == null) return false
            val st = kws.createStream(keywords)
            if (st.ptr == 0L) {
                Log.w(TAG, "WAKE_SHARED stream_failed words=${keywords.take(50)}")
                return false
            }
            sharedStream = st
            sharedLastHitAt = 0L
            sharedReady = true
            Log.i(TAG, "WAKE_SHARED_READY threshold=$threshold score=$score kw_count=${keywords.split('/').size}")
            return true
        } catch (e: Throwable) {
            Log.e(TAG, "WAKE_SHARED_PREPARE_FAIL ${e.javaClass.simpleName}: ${e.message}")
            sharedReady = false
            return false
        }
    }

    /** 喂入一帧 16k PCM16（任意长度，建议 100ms），命中返回关键词文本，否则 null。 */
    fun feedShared(pcm16: ByteArray, len: Int): String? {
        val kws = sharedSpotter ?: return null
        val st = sharedStream ?: return null
        if (!sharedReady || len < 2) return null
        com.deskpet.eyes.core.capture.CaptureStore.kwsInputFrame(appCtx, pcm16, len)
        val n = len / 2
        val floats = FloatArray(n) { i ->
            val lo = pcm16[i * 2].toInt() and 0xFF
            val hi = pcm16[i * 2 + 1].toInt()
            (((hi shl 8) or lo).toShort().toInt() / 32768f).coerceIn(-1f, 1f)
        }
        return try {
            // Phase 9.6：与实时采集线程串行化（同一 spotter 对象非线程安全）
            synchronized(decodeLock) {
                st.acceptWaveform(floats, sampleRate = SAMPLE_RATE)
                var hit = ""
                while (kws.isReady(st)) {
                    kws.decode(st)
                    val res = kws.getResult(st)
                    val kw = res.keyword
                    if (kw.isNotBlank()) {
                        kws.reset(st)
                        if (kw.startsWith(REJECT_PREFIX)) {
                            Log.i(TAG, "WAKE_SHARED_GUARD_REJECT label=$kw")
                        } else if (sharedOfficialWakeOnly && !isOfficialWakeKeyword(kw)) {
                            Log.i(TAG, "WAKE_SHARED_UNLISTED_REJECT label=$kw")
                        } else {
                            hit = kw
                        }
                        break
                    }
                }
                if (hit.isNotBlank()) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - sharedLastHitAt >= 700L) {
                        sharedLastHitAt = now
                        com.deskpet.eyes.core.capture.CaptureStore.finishKwsInputOnce(appCtx, "accepted_hit")
                        hit
                    } else null
                } else null
            }
        } catch (e: Throwable) {
            Log.e(TAG, "WAKE_SHARED_FEED_FAIL ${e.javaClass.simpleName}")
            null
        }
    }

    /** 新一段播放开始前清空上一段声学历史，避免旧口令跨回答误命中。 */
    fun resetShared() {
        val kws = sharedSpotter ?: return
        val st = sharedStream ?: return
        synchronized(decodeLock) {
            try {
                kws.reset(st)
                sharedLastHitAt = 0L
            } catch (_: Exception) {
            }
        }
    }

    @Synchronized
    fun releaseShared() {
        val shared = sharedSpotter
        sharedReady = false
        synchronized(decodeLock) {
            try {
                sharedStream?.let { shared?.reset(it) }
            } catch (_: Exception) {
            }
            sharedStream = null
            try {
                shared?.release()
            } catch (_: Exception) {
            }
            sharedSpotter = null
            // 共享与独立唤醒共用同一个 spotter 对象：仅当确实是同一对象时才清掉独立引用；
            // Phase 9.6：安静模式独立 KWS 正在解码时，绝不能在此释放 spotter（否则 deskpet-wake 线程 SIGSEGV）
            if (spotter != null && spotter === shared) {
                spotter = null
            }
        }
    }

    /**
     * 只读逐帧诊断：绑定仅暴露 keyword/tokens/timestamps，score/threshold 是模型配置，不是路径置信度。
     * 使用独立临时引擎；非空 guard/正式词均按实时路径 reset 后继续，不改变生产检测行为。
     */
    fun detectFileDetailed(path: String, frameBytes: Int = FRAME_BYTES): String {
        val kws = ensureSpotter() ?: return """{"ok":false,"error":"no_model"}"""
        val file = File(path).let { if (it.isAbsolute) it else File(appCtx.filesDir, path) }
        if (!file.exists() || !file.canRead()) return """{"ok":false,"error":"file_not_found"}"""
        val pcm = PcmLoader.to16kMonoPcm16(file.readBytes()) ?: return """{"ok":false,"error":"format_unsupported"}"""
        val chunkBytes = frameBytes.coerceIn(2, 6400) / 2 * 2
        val st = kws.createStream(keywordsPinyin)
        if (st.ptr == 0L) return """{"ok":false,"error":"stream_failed"}"""
        val framesOut = JSONArray()
        var off = 0
        var index = 0
        var officialHits = 0
        var guardHits = 0
        var unlistedHits = 0
        try {
            synchronized(decodeLock) {
                while (off + 2 <= pcm.size) {
                    val n = minOf(chunkBytes / 2, (pcm.size - off) / 2)
                    var peak = 0
                    var sumSquares = 0.0
                    val floats = FloatArray(n) { i ->
                        val lo = pcm[off + i * 2].toInt() and 0xFF
                        val hi = pcm[off + i * 2 + 1].toInt()
                        val value = ((hi shl 8) or lo).toShort().toInt()
                        peak = maxOf(peak, abs(value))
                        sumSquares += value.toDouble() * value.toDouble()
                        value / 32768f
                    }
                    st.acceptWaveform(floats, sampleRate = SAMPLE_RATE)
                    var decodes = 0
                    var keyword = ""
                    var tokens = JSONArray()
                    var timestamps = JSONArray()
                    while (kws.isReady(st)) {
                        kws.decode(st)
                        decodes++
                        val result = kws.getResult(st)
                        if (result.keyword.isNotBlank()) {
                            keyword = result.keyword
                            result.tokens?.forEach { tokens.put(it) }
                            result.timestamps?.forEach { timestamps.put(it.toDouble()) }
                            kws.reset(st)
                            when {
                                keyword.startsWith(REJECT_PREFIX) -> guardHits++
                                !isOfficialWakeKeyword(keyword) -> unlistedHits++
                                else -> officialHits++
                            }
                            break
                        }
                    }
                    framesOut.put(JSONObject()
                        .put("frame_index", index)
                        .put("input_byte_offset", off)
                        .put("input_sample_start", off / 2)
                        .put("input_sample_end", off / 2 + n)
                        .put("feed_start_ms", off / 32)
                        .put("feed_end_ms", (off + n * 2) / 32)
                        .put("raw_peak", peak)
                        .put("raw_rms", sqrt(sumSquares / n))
                        .put("decode_count", decodes)
                        .put("configured_score", score.toDouble())
                        .put("configured_threshold", threshold.toDouble())
                        .put("path_score", JSONObject.NULL)
                        .put("keyword", keyword)
                        .put("decision", if (keyword.isBlank()) "none" else if (keyword.startsWith(REJECT_PREFIX)) "guard_reject" else if (!isOfficialWakeKeyword(keyword)) "unlisted_reject" else "official_hit")
                        .put("tokens", tokens)
                        .put("timestamps", timestamps))
                    off += n * 2
                    index++
                }
            }
        } catch (e: Throwable) {
            return JSONObject().put("ok", false).put("error", e.javaClass.simpleName).toString()
        } finally {
            try { st.release() } catch (_: Exception) {}
        }
        return JSONObject().put("ok", true).put("file", file.name).put("bytes", pcm.size)
            .put("frame_bytes", chunkBytes).put("frames", framesOut.length())
            .put("keywords", keywordsPinyin).put("configured_score", score.toDouble())
            .put("configured_threshold", threshold.toDouble())
            .put("path_score_available", false)
            .put("official_hits", officialHits).put("guard_hits", guardHits).put("unlisted_hits", unlistedHits)
            .put("trace", framesOut).toString()
    }

    /**
     * Debug / 自动化：把本地 WAV/PCM 文件喂给同一个 KWS 模型，返回检测到的关键词。
     * 仅用于验证模型加载与关键词识别，不经过麦克风。
     * Phase 9.6：与实时采集线程共用 decodeLock，避免多线程并发调用同一 spotter（sherpa-onnx 非线程安全）。
     */
    fun detectFile(path: String): String {
        val kws = ensureSpotter() ?: run { Log.w(TAG, "KWS_FILE no_model"); return "" }
        val file = File(path).let { if (it.isAbsolute) it else File(appCtx.filesDir, path) }
        if (!file.exists()) { Log.w(TAG, "KWS_FILE missing path=$path"); return "" }
        val raw = file.readBytes()
        val pcm = PcmLoader.to16kMonoPcm16(raw) ?: run { Log.w(TAG, "KWS_FILE bad_format bytes=${raw.size}"); return "" }
        val t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "KWS_FILE_START ${file.name} kw_count=${keywordsPinyin.split('/').size}")
        val st = kws.createStream(keywordsPinyin)
        if (st.ptr == 0L) { Log.w(TAG, "KWS_FILE stream_failed words=${keywordsPinyin.take(50)}"); return "" }
        var hit = ""
        var rejected = false
        val officialOnly = keywordsPinyin == DEFAULT_KEYWORDS_PINYIN || keywordsPinyin == OFFICIAL_WAKE_KEYWORDS_PINYIN
        var off = 0
        try {
            synchronized(decodeLock) {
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
                            if (kw.startsWith(REJECT_PREFIX)) rejected = true
                            else if (officialOnly && !isOfficialWakeKeyword(kw)) {
                                rejected = true
                                Log.i(TAG, "KWS_UNLISTED_REJECT label=$kw")
                            } else if (hit.isEmpty()) hit = kw
                            kws.reset(st)
                        }
                    }
                    off += n * 2
                }
            }
        } catch (e: Throwable) {
            Log.e(TAG, "KWS_FILE_FAIL ${e.javaClass.simpleName}")
        }
        try {
            st.release()
        } catch (_: Exception) {
        }
        Log.i(TAG, "KWS_FILE ${file.name} bytes=${pcm.size} keyword=$hit rejected=$rejected elapsed_ms=${SystemClock.elapsedRealtime() - t0}")
        return if (rejected) "" else hit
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
        private const val ONSET_GAP_MS = 800L
        private const val MARK_WINDOW_MS = 3500L
        private const val MAX_INFER_SAMPLES = 3000

        /** Phase 9.9：仅两个完整唤醒词；KWS 本身允许自然语速、变调与词间停顿。 */
        const val OFFICIAL_WAKE_KEYWORDS_PINYIN =
            "n ǐ h ǎo d uǒ d uǒ @你好朵朵/" +
            "d uǒ d uǒ n ǐ h ǎo @朵朵你好"

        // 完整近音旧词的负样本路径，不包含单独“朵朵”，避免抢先屏蔽“朵朵你好”。
        private const val WAKE_GUARD_KEYWORDS_PINYIN =
            "h ā l óu d uǒ d uǒ @__REJECT_HALLOU #0.20/" +
            "h ā l uō d uǒ d uǒ @__REJECT_HALUO #0.20/" +
            "h ā l uó d uǒ d uǒ @__REJECT_HALUO2 #0.20/" +
            "h āi l óu d uǒ d uǒ @__REJECT_HAILOU #0.20/" +
            "n ǐ h ǎo y a d uǒ d uǒ @__REJECT_NIHAOYA #0.20"

        const val DEFAULT_KEYWORDS_PINYIN =
            OFFICIAL_WAKE_KEYWORDS_PINYIN + "/" + WAKE_GUARD_KEYWORDS_PINYIN
        const val REJECT_PREFIX = "__REJECT_"

        /** 旧调试入口也使用严格词表，避免测试路径绕过正式策略。 */
        const val DESKTOP_KEYWORDS_PINYIN = DEFAULT_KEYWORDS_PINYIN

        /** stable 播放期间复用同一 KWS 模型检测明确关闭口令，不上传这些 PCM。 */
        const val PLAYBACK_CLOSE_KEYWORDS_PINYIN =
            "b ì z uǐ @闭嘴/" +
            "b ié sh uō l e @别说了"
        const val PLAYBACK_CLOSE_THRESHOLD = 0.25f
        const val PLAYBACK_CLOSE_SCORE = 1.5f

        /** 可用于自动化验证的模型内置测试词（与 sherpa 模型 test_wavs 对应）。 */
        const val TEST_KEYWORDS_PINYIN =
            "n ǚ ér @女儿/f ǎ g uó @法国/j iàn m iàn h uì @见面会/x iǎo ài t óng x ué @小爱同学/n ǐ h ǎo j ūn g ē @你好军哥"
    }
}
