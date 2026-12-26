package com.deskpet.eyes.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/**
 * 无唤醒词持续对话的本地音频前端（Phase 4.0 创建，Phase 7.1/7.10/7.11/7.13 扩展）：
 * - 20ms 一帧计算峰值/RMS，两段式本地判决（开口 + 人声持续确认）；
 * - 噪声底自适应 + 软件增益（远场/小声增强，安静不放大底噪）；
 * - 保留开口前预录（环形缓冲），首句不丢字；
 * - Phase 7.11：可在同一麦克风流上复用 sherpa KWS（单次“朵朵”等自然呼叫），命中级优先；
 * - Phase 7.10/7.13：捕获原始（增益前）/处理后音频片段（触发、短噪拒绝、弱人声漏唤醒候选），
 *   供真实交互数据采集与远场参数离线回放；采集写入由 CaptureStore 异步执行，不阻塞采集线程。
 */
class DesktopListener(private val ctx: Context) {

    /** 开口回调（采集线程触发，禁止阻塞；参数为「含开头预录」的 16k PCM16 处理后音频）。 */
    fun interface OnSpeech {
        fun onSpeech(preroll: ByteArray, triggerPeak: Int, latencyMs: Int)
    }

    /** Phase 7.11：复用同一麦克风流的本地 KWS 检测器（输入 16k PCM16，返回命中关键词或 null）。 */
    @Volatile var kwsDetector: ((ByteArray, Int) -> String?)? = null
    /** Phase 7.11：KWS 命中回调（采集线程触发；调用方尽快切主线程）。 */
    @Volatile var onWakeKeyword: ((keyword: String, rawPeak: Int, gain: Float) -> Unit)? = null
    /** Phase 7.10：音频片段捕获回调（非空时才开启原始/处理双路缓冲，默认关闭零开销）。 */
    @Volatile var segmentSink: SegmentSink? = null

    interface SegmentSink {
        /** 一段语音片段结束：raw=增幅前 16k PCM16，proc=处理后 16k PCM16，meta 含 outcome/kind/电平信息。 */
        fun saveSegment(outcome: String, raw: ByteArray, proc: ByteArray, meta: JSONObject)
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        const val SAMPLE_RATE = 16000
        const val FRAME_MS = 20
        private const val FRAME_BYTES = SAMPLE_RATE * 2 * FRAME_MS / 1000 // 640
        private const val ONSET_FRAMES = 4
        private const val ABORT_SILENCE_MS = 240
        private const val NOISE_RATIO = 3.0
        private const val WARMUP_MS = 300L
        private const val HANDOFF_MS = 5000
        private const val AGC_TARGET = 9000f
        private const val AGC_MAX = 40f
        private const val AGC_UP = 0.6f
        private const val AGC_DOWN = 0.15f
        /** 远场/小声：很低电平的人声也适度放大（安静底噪 raw<45 不放大）。 */
        private const val AGC_RAW_MIN = 45
    }

    @Volatile var threshold: Float = 0.10f
    @Volatile var prerollMs: Int = 800
    @Volatile var confirmVoicedMs: Int = 400
    /** RMS 相对门限比例（Phase 7.13：0.22 对远场弱人声过严，降为 0.12，离线回放可调）。 */
    @Volatile var rmsRatio: Float = 0.12f
    @Volatile var onReject: (() -> Unit)? = null

    @Volatile private var running = false
    @Volatile private var holdMode = false
    @Volatile private var lastPeak = 0
        private set
    @Volatile private var noiseFloor = 0.0
        private set
    @Volatile private var peakMax = 0
        private set
    @Volatile private var frames = 0L
        private set
    @Volatile private var triggers = 0
        private set
    @Volatile private var rejects = 0
        private set
    @Volatile private var weakSegments = 0
        private set
    @Volatile private var kwsHits = 0
        private set
    @Volatile private var lastLatencyMs = -1
        private set
    @Volatile private var lastTriggerAt = 0L
        private set
    @Volatile private var lastError = ""
        private set
    @Volatile private var rawPeakNow = 0
        private set
    @Volatile private var gainNow = 1f
        private set
    /** Phase 9.1：最后一帧待机录音的 elapsedRealtime 与环形缓冲溢出丢弃统计（交接缺口分析）。 */
    @Volatile var lastFrameElapsed: Long = 0L
        private set
    @Volatile var ringDroppedFrames: Long = 0L
        private set
    @Volatile var ringDroppedMs: Long = 0L
        private set

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    /** 带采集时间戳的环形缓冲（Pair<elapsedRealtime, 20ms帧>）：交接时按时间戳截断，避免与会话麦重叠重复上传。 */
    private val ring = ArrayDeque<Pair<Long, ByteArray>>()
    /** 与 ring 同步的原始音频（仅采集开启时维护）。 */
    private val rawRing = ArrayDeque<Pair<Long, ByteArray>>()
    private val liveState = DetState()
    private var startedAt = 0L
    private var cooldownUntil = 0L
    private var agcGain = 1f
    /** 原始帧噪声底（增益前）：仅显著高于底噪的帧才放大，避免有背景噪声时把底噪一起放大 */
    private var rawFloor = 0.0
    private var pendingVoicedMs = 0
    private var pendingSilentMs = 0
    private var pendingPeak = 0
    private var pendingRawPeak = 0
    private var pendingSinceAt = 0L
    // ---- Phase 7.10 片段捕获状态 ----
    private var segActive = false
    private var segKind = "main" // main / weak
    private var segRaw: ByteArrayOutputStream? = null
    private var segProc: ByteArrayOutputStream? = null
    private var segMeta: JSONObject? = null
    private var lastWeakEndAt = 0L
    private var segStartedThisFrame = false
    private var weakVoicedMs = 0
    private var weakSilentMs = 0
    private var lastRawFrame: ByteArray? = null
    // ---- Phase 7.11 KWS 复用同一音频流 ----
    private val kwsAcc = ByteArrayOutputStream()
    private var lastKwsHitAt = 0L

    private class DetState {
        var noise = 0.0
        var speechRun = 0
    }

    fun isRunning(): Boolean = running

    fun holdForHandoff() {
        if (!running) return
        holdMode = true
        Log.i(TAG, "DESKTOP_HOLD_FOR_HANDOFF")
    }

    /**
     * 取出交接音频。cutoffElapsed 之前的帧返回并清空（会话麦首帧时间），
     * 之后由会话采集链路覆盖，避免双麦重叠期间重复上传。
     */
    fun drainHandoff(cutoffElapsed: Long = Long.MAX_VALUE): ByteArray {
        holdMode = false
        return drainRing(cutoffElapsed)
    }

    // ---------------- 采集 ----------------

    fun start(onSpeech: OnSpeech): Boolean {
        if (running) return true
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            lastError = "no_permission"
            return false
        }
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = try {
            // VOICE_RECOGNITION：真机实测 VOICE_COMMUNICATION 会被系统大幅压低电平，VAD 检测不到人声
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, FRAME_BYTES * 10),
            )
        } catch (e: Exception) {
            lastError = "create_" + e.javaClass.simpleName
            Log.w(TAG, "DESKTOP_MIC_CREATE_FAIL ${e.javaClass.simpleName}")
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            lastError = "init_state"
            try { rec?.release() } catch (_: Exception) {}
            Log.w(TAG, "DESKTOP_MIC_INIT_FAIL")
            return false
        }
        record = rec
        resetStats()
        running = true
        startedAt = SystemClock.elapsedRealtime()
        cooldownUntil = startedAt + WARMUP_MS
        thread = Thread({
            try {
                rec.startRecording()
            } catch (e: Exception) {
                lastError = "start_" + e.javaClass.simpleName
                Log.e(TAG, "DESKTOP_MIC_START_FAIL ${e.javaClass.simpleName}")
                running = false
                return@Thread
            }
            Log.i(TAG, "DESKTOP_MIC_START threshold=${threshold} preroll_ms=${prerollMs} rms_ratio=$rmsRatio")
            val buf = ByteArray(FRAME_BYTES)
            var framesSinceLog = 0
            var outPeakSinceLog = 0
            while (running) {
                val n = try {
                    rec.read(buf, 0, FRAME_BYTES)
                } catch (e: Exception) {
                    -1
                }
                if (n <= 0) continue
                lastFrameElapsed = SystemClock.elapsedRealtime()
                val frame = buf.copyOf(n)
                val sink = segmentSink
                val rawFrame = if (sink != null) frame.copyOf(n) else null
                lastRawFrame = rawFrame
                val rawPeak = peakOf(frame, n)
                rawPeakNow = rawPeak
                // Phase 7.13 远场软件增益：只放大「显著高于原始底噪」的帧（安静底噪/持续环境噪声不放大），
                // 避免远端小声时把背景噪声一起放大导致噪声底抬高、VAD 反而失效。
                if (rawFloor <= 0.0) rawFloor = maxOf(rawPeak.toDouble(), 8.0)
                val speechLike = rawPeak > maxOf(AGC_RAW_MIN.toDouble(), rawFloor * 2.2) && rawPeak <= 6000
                val want = if (speechLike) (AGC_TARGET / rawPeak).coerceIn(1f, AGC_MAX) else 1f
                if (!speechLike) {
                    rawFloor = if (rawPeak < rawFloor) rawFloor * 0.9 + rawPeak * 0.1 else rawFloor * 0.995 + rawPeak * 0.005
                    if (rawFloor < 8.0) rawFloor = 8.0
                }
                agcGain += (want - agcGain) * (if (want > agcGain) AGC_UP else AGC_DOWN)
                gainNow = agcGain
                if (agcGain > 1.05f) applyGain(frame, n, agcGain)
                if (holdMode) {
                    pushRing(frame, HANDOFF_MS, rawFrame)
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                val ringMax = prerollMs + confirmVoicedMs.coerceIn(0, 2000) + 200
                pushRing(frame, ringMax, rawFrame)
                val peak = peakOf(frame, n)
                val rms = rmsOf(frame, n)
                lastPeak = peak
                if (peak > peakMax) peakMax = peak
                frames++
                framesSinceLog++
                if (peak > outPeakSinceLog) outPeakSinceLog = peak
                if (framesSinceLog >= 1000 / FRAME_MS) {
                    Log.i(TAG, "DESKTOP_MIC_PEAK raw=$rawPeak gain=${"%.1f".format(agcGain)} out=$outPeakSinceLog noise=${noiseFloor.toInt()}")
                    framesSinceLog = 0
                    outPeakSinceLog = 0
                }
                if (now < cooldownUntil) continue

                // ---- Phase 7.11：KWS（单次“朵朵”等）在同一音频流上推理，命中即优先唤醒 ----
                val kws = kwsDetector
                if (kws != null) {
                    kwsAcc.write(frame)
                    if (kwsAcc.size() >= 3200) { // 100ms 一帧送入 KWS
                        val chunk = kwsAcc.toByteArray()
                        kwsAcc.reset()
                        val kw = try { kws(chunk, chunk.size) } catch (_: Exception) { null }
                        if (!kw.isNullOrBlank() && now - lastKwsHitAt > 700L) {
                            lastKwsHitAt = now
                            kwsHits++
                            holdMode = true
                            // 把唤醒词前后环形缓冲保存为唤醒片段（raw/proc），供 7.11 唤醒质量分析
                            if (!segActive) beginSegmentFromRing("wake", rawFrame, frame)
                            finishSegment("kws_wake", JSONObject().put("keyword", kw).put("kws_score", "UNKNOWN"))
                            Log.i(TAG, "DESKTOP_KWS_HIT keyword=$kw raw_peak=$rawPeak gain=${"%.1f".format(agcGain)}")
                            try {
                                onWakeKeyword?.invoke(kw, rawPeak, agcGain)
                            } catch (e: Exception) {
                                Log.w(TAG, "DESKTOP_KWS_CALLBACK_FAIL ${e.javaClass.simpleName}")
                            }
                            continue
                        }
                    }
                }

                val speech = isSpeechFrame(liveState, peak, rms)
                noiseFloor = liveState.noise
                if (speech) {
                    if (pendingVoicedMs == 0) {
                        pendingPeak = peak
                        pendingRawPeak = rawPeak
                        pendingSinceAt = now
                        startSegmentIfNeeded("main", rawFrame, frame)
                    }
                    pendingVoicedMs += FRAME_MS
                    pendingSilentMs = 0
                } else {
                    liveState.speechRun = 0
                    if (pendingVoicedMs > 0) {
                        pendingSilentMs += FRAME_MS
                        if (pendingSilentMs >= ABORT_SILENCE_MS) {
                            rejects++
                            Log.i(TAG, "DESKTOP_SPEECH_REJECT voiced_ms=$pendingVoicedMs reason=silence")
                            try { onReject?.invoke() } catch (_: Exception) {}
                            if (segActive && segKind == "main") {
                                finishSegment("rejected_short", JSONObject())
                            }
                            pendingVoicedMs = 0
                            pendingSilentMs = 0
                            ring.clear()
                            rawRing.clear()
                            continue
                        }
                    }
                }
                if (segActive && !segStartedThisFrame && (pendingVoicedMs > 0 || weakVoicedMs > 0) && rawFrame != null) {
                    segRaw?.write(rawFrame)
                    segProc?.write(frame)
                }
                segStartedThisFrame = false
                // ---- 弱人声候选（未达到 VAD 门限/确认，用于漏唤醒分析） ----
                if (sink != null && pendingVoicedMs == 0) {
                    val absThr = (threshold.coerceIn(0.02f, 0.6f) * 32767f).toDouble()
                    val weakThr = maxOf(absThr * 0.45, liveState.noise * 1.8, 32.0)
                    val weak = peak > weakThr && rms > weakThr * rmsRatio
                    if (weak) {
                        weakVoicedMs += FRAME_MS
                        weakSilentMs = 0
                        if (weakVoicedMs == FRAME_MS) {
                            startSegmentIfNeeded("weak", rawFrame, frame)
                            segStartedThisFrame = false
                        }
                    } else if (weakVoicedMs > 0) {
                        weakSilentMs += FRAME_MS
                        if (weakSilentMs >= 700) {
                            if (weakVoicedMs >= 300 && segActive && segKind == "weak") {
                                weakSegments++
                                finishSegment("weak_voice", JSONObject().put("weak_ms", weakVoicedMs))
                            } else if (segActive && segKind == "weak") {
                                finishSegment("noise_only", JSONObject().put("weak_ms", weakVoicedMs))
                            }
                            weakVoicedMs = 0
                            weakSilentMs = 0
                            lastWeakEndAt = now
                        }
                    }
                } else if (pendingVoicedMs > 0) {
                    weakVoicedMs = 0
                    weakSilentMs = 0
                }
                if (pendingVoicedMs <= 0) continue
                val need = confirmVoicedMs.coerceIn(0, 2000)
                if (pendingVoicedMs < need) continue
                cooldownUntil = now + 600
                triggers++
                val latency = (now - pendingSinceAt).toInt().coerceAtLeast(FRAME_MS)
                val pre = drainRing()
                val trigPeak = pendingPeak
                pendingVoicedMs = 0
                pendingSilentMs = 0
                weakVoicedMs = 0
                weakSilentMs = 0
                lastLatencyMs = latency
                lastTriggerAt = now
                finishSegment("triggered", JSONObject().put("latency_ms", latency))
                Log.i(
                    TAG,
                    "DESKTOP_SPEECH_ON peak=$trigPeak raw=${rawPeakNow} gain=${"%.1f".format(agcGain)} noise=${noiseFloor.toInt()} preroll_ms=${pre.size / 32} latency_ms=$latency confirm_ms=$need",
                )
                try {
                    onSpeech.onSpeech(pre, trigPeak, latency)
                } catch (e: Exception) {
                    Log.w(TAG, "DESKTOP_CALLBACK_FAIL ${e.javaClass.simpleName}")
                }
            }
            try { rec.stop() } catch (_: Exception) {}
        }, "deskpet-desktop-vad").apply { isDaemon = true; start() }
        return true
    }

    fun stop() {
        if (!running) {
            releaseRecord()
            return
        }
        running = false
        try { thread?.join(400) } catch (_: InterruptedException) {}
        thread = null
        releaseRecord()
        ring.clear()
        rawRing.clear()
        kwsAcc.reset()
        holdMode = false
        if (segActive) finishSegment("stopped", JSONObject())
        Log.i(TAG, "DESKTOP_MIC_STOP triggers=$triggers frames=$frames weak=$weakSegments kws_hits=$kwsHits")
    }

    private fun releaseRecord() {
        try { record?.stop() } catch (_: Exception) {}
        try { record?.release() } catch (_: Exception) {}
        record = null
    }

    // ---------------- 片段捕获 ----------------

    private fun startSegmentIfNeeded(kind: String, rawFrame: ByteArray?, procFrame: ByteArray) {
        if (segmentSink == null) return
        if (segActive) {
            if (kind == "main" && segKind == "weak") {
                segKind = "main"
                segMeta?.put("upgraded_from_weak", true)
            }
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (kind == "weak" && now - lastWeakEndAt < 3000L) return
        beginSegmentFromRing(kind, rawFrame, procFrame)
    }

    /** 用预录环 + 当前帧初始化一段片段缓冲（含开口前音频）。 */
    private fun beginSegmentFromRing(kind: String, rawFrame: ByteArray?, procFrame: ByteArray) {
        if (segmentSink == null) return
        segActive = true
        segKind = kind
        val rb = ByteArrayOutputStream()
        val pb = ByteArrayOutputStream()
        // 环形缓冲已包含当前帧（pushRing 先于检测），直接复制即可，避免重复
        val rr = synchronized(rawRing) { rawRing.toList() }
        val pr = synchronized(ring) { ring.toList() }
        for ((_, b) in rr) rb.write(b)
        for ((_, b) in pr) pb.write(b)
        segStartedThisFrame = true
        segRaw = rb
        segProc = pb
        segMeta = JSONObject()
            .put("kind", kind)
            .put("ts", System.currentTimeMillis())
            .put("raw_peak", rawPeakNow)
            .put("peak", lastPeak)
            .put("gain", gainNow.toDouble())
            .put("noise", noiseFloor.toInt())
            .put("threshold", threshold.toDouble())
    }

    private fun finishSegment(outcome: String, extra: JSONObject) {
        if (!segActive) return
        val sink = segmentSink
        val raw = segRaw?.toByteArray() ?: ByteArray(0)
        val proc = segProc?.toByteArray() ?: ByteArray(0)
        val meta = segMeta ?: JSONObject()
        meta.put("outcome", outcome)
        meta.put("kind", segKind)
        for (k in extra.keys()) meta.put(k, extra.opt(k))
        segActive = false
        segRaw = null
        segProc = null
        segMeta = null
        if (segKind == "weak") lastWeakEndAt = SystemClock.elapsedRealtime()
        if (sink != null && outcome != "stopped") {
            try {
                sink.saveSegment(outcome, raw, proc, meta)
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- 检测逻辑 ----------------

    private fun pushRing(frame: ByteArray, maxMs: Int, rawFrame: ByteArray?) {
        val ts = SystemClock.elapsedRealtime()
        synchronized(ring) {
            ring.addLast(ts to frame)
            val maxFrames = (maxMs.coerceIn(200, 8000) / FRAME_MS).coerceAtLeast(1)
            while (ring.size > maxFrames) {
                ring.removeFirst()
                ringDroppedFrames++
                ringDroppedMs += FRAME_MS
            }
        }
        if (rawFrame != null) {
            synchronized(rawRing) {
                rawRing.addLast(ts to rawFrame)
                val maxFrames = (maxMs.coerceIn(200, 8000) / FRAME_MS).coerceAtLeast(1)
                while (rawRing.size > maxFrames) rawRing.removeFirst()
            }
        }
    }

    /** 拼接 cutoffElapsed 之前的帧；环形缓冲整体清空（含 cutoff 之后的帧，由会话链路覆盖）。 */
    private fun drainRing(cutoffElapsed: Long = Long.MAX_VALUE): ByteArray {
        synchronized(ring) {
            var size = 0
            for ((ts, f) in ring) if (ts < cutoffElapsed) size += f.size
            val out = ByteArray(size)
            var off = 0
            for ((ts, f) in ring) {
                if (ts >= cutoffElapsed) continue
                System.arraycopy(f, 0, out, off, f.size)
                off += f.size
            }
            ring.clear()
            synchronized(rawRing) { rawRing.clear() }
            return out
        }
    }

    private fun isSpeechFrame(st: DetState, peak: Int, rms: Double): Boolean {
        if (st.noise <= 0.0) st.noise = maxOf(peak.toDouble(), 60.0)
        val absPeakThr = (threshold.coerceIn(0.02f, 0.6f) * 32767f).toDouble()
        val peakThr = maxOf(absPeakThr, st.noise * NOISE_RATIO)
        val speech = peak > peakThr && rms > absPeakThr * rmsRatio
        if (!speech) {
            st.noise = if (peak > st.noise) st.noise * 0.98 + peak * 0.02
            else st.noise * 0.90 + peak * 0.10
            if (st.noise < 30.0) st.noise = 30.0
        }
        return speech
    }

    private fun evaluateWith(st: DetState, peak: Int, rms: Double): Boolean {
        if (st.noise <= 0.0) st.noise = maxOf(peak.toDouble(), 60.0)
        val absPeakThr = (threshold.coerceIn(0.02f, 0.6f) * 32767f).toDouble()
        val peakThr = maxOf(absPeakThr, st.noise * NOISE_RATIO)
        val speech = peak > peakThr && rms > absPeakThr * rmsRatio
        if (!speech) {
            st.noise = if (peak > st.noise) st.noise * 0.98 + peak * 0.02
            else st.noise * 0.90 + peak * 0.10
            if (st.noise < 30.0) st.noise = 30.0
            st.speechRun = 0
            return false
        }
        st.speechRun++
        if (st.speechRun >= ONSET_FRAMES) {
            st.speechRun = 0
            return true
        }
        return false
    }

    fun resetStats() {
        frames = 0
        triggers = 0
        rejects = 0
        weakSegments = 0
        kwsHits = 0
        pendingVoicedMs = 0
        pendingSilentMs = 0
        weakVoicedMs = 0
        weakSilentMs = 0
        segActive = false
        segRaw = null
        segProc = null
        segMeta = null
        peakMax = 0
        lastPeak = 0
        lastLatencyMs = -1
        lastTriggerAt = 0
        noiseFloor = 0.0
        rawPeakNow = 0
        gainNow = 1f
        agcGain = 1f
        rawFloor = 0.0
        liveState.noise = 0.0
        liveState.speechRun = 0
        ringDroppedFrames = 0L
        ringDroppedMs = 0L
        lastFrameElapsed = 0L
        kwsAcc.reset()
        synchronized(ring) { ring.clear() }
        synchronized(rawRing) { rawRing.clear() }
    }

    fun statsJson(): String {
        val o = JSONObject()
            .put("running", running)
            .put("threshold", threshold)
            .put("rms_ratio", rmsRatio.toDouble())
            .put("preroll_ms", prerollMs)
            .put("confirm_ms", confirmVoicedMs)
            .put("rejects", rejects)
            .put("weak_segments", weakSegments)
            .put("kws_hits", kwsHits)
            .put("frames", frames)
            .put("frames_ms", frames * FRAME_MS)
            .put("triggers", triggers)
            .put("peak_now", lastPeak)
            .put("peak_max", peakMax)
            .put("raw_peak", rawPeakNow)
            .put("gain", gainNow)
            .put("noise", noiseFloor.toInt())
            .put("threshold_now", maxOf(threshold * 32767f, (noiseFloor * NOISE_RATIO).toFloat()).toInt())
            .put("last_latency_ms", lastLatencyMs)
            .put("last_frame_elapsed", lastFrameElapsed)
            .put("ring_dropped_ms", ringDroppedMs)
            .put("last_trigger_ago_ms", if (lastTriggerAt > 0) SystemClock.elapsedRealtime() - lastTriggerAt else -1)
        if (lastError.isNotEmpty()) o.put("error", lastError)
        return o.toString()
    }

    /** 离线检测：与实时链路同一套判决/二次确认逻辑，用于参数对比与衰减回放筛选。 */
    fun detectOffline(pcm: ByteArray): String {
        val st = DetState()
        var frameCount = 0L
        var peakMaxLocal = 0
        var lastPeakLocal = 0
        var hitCount = 0
        var firstTriggerFrame = -1L
        var agc = 1f
        var rawFloor2 = 0.0
        var off = 0
        while (off < pcm.size) {
            val n = minOf(FRAME_BYTES, pcm.size - off)
            val frame = pcm.copyOfRange(off, off + n)
            val rawPeak = peakOf(frame, n)
            if (rawFloor2 <= 0.0) rawFloor2 = maxOf(rawPeak.toDouble(), 8.0)
            val speechLike = rawPeak > maxOf(AGC_RAW_MIN.toDouble(), rawFloor2 * 2.2) && rawPeak <= 6000
            val want = if (speechLike) (AGC_TARGET / rawPeak).coerceIn(1f, AGC_MAX) else 1f
            if (!speechLike) {
                rawFloor2 = if (rawPeak < rawFloor2) rawFloor2 * 0.9 + rawPeak * 0.1 else rawFloor2 * 0.995 + rawPeak * 0.005
                if (rawFloor2 < 8.0) rawFloor2 = 8.0
            }
            agc += (want - agc) * (if (want > agc) AGC_UP else AGC_DOWN)
            if (agc > 1.05f) applyGain(frame, n, agc)
            val peak = peakOf(frame, n)
            val rms = rmsOf(frame, n)
            lastPeakLocal = peak
            if (peak > peakMaxLocal) peakMaxLocal = peak
            frameCount++
            if (evaluateWith(st, peak, rms)) {
                hitCount++
                if (firstTriggerFrame < 0) firstTriggerFrame = (off / 32).toLong()
            }
            off += n
        }
        val firstMs = firstTriggerFrame
        val onsetMs = if (firstMs < 0) -1L else (firstMs - ONSET_FRAMES * FRAME_MS).coerceAtLeast(0)
        val expectPreroll = if (firstMs < 0) 0L else minOf(firstMs, prerollMs.coerceIn(200, 3000).toLong())
        val need = confirmVoicedMs.coerceIn(0, 2000)
        val st2 = DetState()
        var agc2 = 1f
        var rawFloor3 = 0.0
        var pendingVoiced = 0
        var pendingSilent = 0
        var confirmed = 0
        var rejected = 0
        var firstConfirmMs = -1L
        var cooldownAt = 0L
        var off2 = 0
        while (off2 < pcm.size) {
            val n = minOf(FRAME_BYTES, pcm.size - off2)
            val frame = pcm.copyOfRange(off2, off2 + n)
            val rawPeak2 = peakOf(frame, n)
            if (rawFloor3 <= 0.0) rawFloor3 = maxOf(rawPeak2.toDouble(), 8.0)
            val speechLike2 = rawPeak2 > maxOf(AGC_RAW_MIN.toDouble(), rawFloor3 * 2.2) && rawPeak2 <= 6000
            val want2 = if (speechLike2) (AGC_TARGET / rawPeak2).coerceIn(1f, AGC_MAX) else 1f
            if (!speechLike2) {
                rawFloor3 = if (rawPeak2 < rawFloor3) rawFloor3 * 0.9 + rawPeak2 * 0.1 else rawFloor3 * 0.995 + rawPeak2 * 0.005
                if (rawFloor3 < 8.0) rawFloor3 = 8.0
            }
            agc2 += (want2 - agc2) * (if (want2 > agc2) AGC_UP else AGC_DOWN)
            if (agc2 > 1.05f) applyGain(frame, n, agc2)
            val peak2 = peakOf(frame, n)
            val rms2 = rmsOf(frame, n)
            val tMs = off2 / 32L
            if (tMs >= cooldownAt) {
                if (isSpeechFrame(st2, peak2, rms2)) {
                    pendingVoiced += FRAME_MS
                    pendingSilent = 0
                } else if (pendingVoiced > 0) {
                    pendingSilent += FRAME_MS
                    if (pendingSilent >= ABORT_SILENCE_MS) {
                        rejected++
                        pendingVoiced = 0
                        pendingSilent = 0
                    }
                }
                if (pendingVoiced > 0 && pendingVoiced >= need) {
                    confirmed++
                    if (firstConfirmMs < 0) firstConfirmMs = tMs - pendingVoiced
                    pendingVoiced = 0
                    pendingSilent = 0
                    cooldownAt = tMs + 600
                }
            }
            off2 += n
        }
        return JSONObject()
            .put("ok", true)
            .put("input_ms", pcm.size / 32)
            .put("frames", frameCount)
            .put("triggers", hitCount)
            .put("first_trigger_ms", firstMs)
            .put("est_onset_ms", onsetMs)
            .put("preroll_ms", expectPreroll)
            .put("peak", peakMaxLocal)
            .put("noise", st.noise.toInt())
            .put("threshold", threshold)
            .put("rms_ratio", rmsRatio.toDouble())
            .put("confirm_ms", need)
            .put("confirmed", confirmed)
            .put("rejected", rejected)
            .put("confirm_first_ms", firstConfirmMs)
            .toString()
    }

    private fun applyGain(b: ByteArray, len: Int, gain: Float) {
        var i = 0
        while (i + 1 < len) {
            val s = ((b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)).toShort().toInt()
            val v = (s * gain).toInt().coerceIn(-32768, 32767)
            b[i] = (v and 0xFF).toByte()
            b[i + 1] = ((v shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun peakOf(b: ByteArray, len: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < len) {
            val s = ((b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)).toShort().toInt()
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            i += 2
        }
        return peak
    }

    private fun rmsOf(b: ByteArray, len: Int): Double {
        var sum = 0.0
        var i = 0
        var count = 0
        while (i + 1 < len) {
            val s = ((b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)).toShort().toInt()
            sum += s.toDouble() * s
            count++
            i += 2
        }
        if (count == 0) return 0.0
        return sqrt(sum / count)
    }
}
