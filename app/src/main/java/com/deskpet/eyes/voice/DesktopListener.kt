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
import kotlin.math.sqrt

/**
 * P4.0 无唤醒词持续对话：轻量本地 VAD。
 *
 * 只判断「用户开口了」，不做 ASR、不连网络、不产生费用：
 * - 20ms 一帧计算峰值 / RMS，连续 [onsetFrames] 帧超过门限才算开口（抗键盘敲击、短促噪声）；
 * - 噪声底自适应（安静时更灵敏，嘈杂时自动抬高门限，减少误触发）；
 * - 保留开口前 [prerollMs] 的音频（环形缓冲），开场即回传，首句不丢字；
 * - 独占麦克风：与 KWS 唤醒引擎互斥，同一时刻只允许一个采集者。
 *
 * 时序目标：本地开口检测 < 150ms（默认 4 帧确认 ≈ 80ms）。
 */
class DesktopListener(private val ctx: Context) {

    /** 开口回调（在采集线程触发，禁止阻塞；参数为「含开头预录」的 16k PCM16）。 */
    fun interface OnSpeech {
        fun onSpeech(preroll: ByteArray, triggerPeak: Int, latencyMs: Int)
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        const val SAMPLE_RATE = 16000
        const val FRAME_MS = 20
        private const val FRAME_BYTES = SAMPLE_RATE * 2 * FRAME_MS / 1000 // 640
        private const val ONSET_FRAMES = 4 // 80ms 确认，兼顾灵敏与抗噪
        /** 确认窗口内允许的静音间隔：超过即判定为短促噪声并放弃上云。 */
        private const val ABORT_SILENCE_MS = 240
        private const val NOISE_RATIO = 3.0
        private const val WARMUP_MS = 300L
        /** 交接缓冲上限：覆盖云端握手（约 1~2s）期间用户继续说话的内容。 */
        private const val HANDOFF_MS = 3000
        /** 软件增益：真机 VOICE_RECOGNITION 输入被系统压得很低（远场说话峰值可低至 ~100~300），
         *  提高目标电平与最大增益，把远场/小声说话拉回可检测范围；安静时 raw<60 不放大噪声。 */
        private const val AGC_TARGET = 9000f
        private const val AGC_MAX = 40f
        private const val AGC_UP = 0.6f
        private const val AGC_DOWN = 0.15f
    }

    /** 触发门限（占满量程比例，0.02~0.6；越大越抗噪越不灵敏）。 */
    @Volatile var threshold: Float = 0.10f
    /** 开口前预录时长（毫秒）。 */
    @Volatile var prerollMs: Int = 800
    /** 本地二次确认时长（毫秒）：累计人声帧达到该值才上云，短促噪声不计费。0 表示不确认。 */
    @Volatile var confirmVoicedMs: Int = 400
    /** Phase 7.0：短促噪声被本地拦截时回调（用于运行统计，不上云、不计费）。 */
    @Volatile var onReject: (() -> Unit)? = null

    @Volatile private var running = false
    /** 交接模式：已判定开口、正在连接云端，继续采集但不重复判定，音频留给就绪后补发。 */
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
    /** 被本地二次确认拦下的短促噪声次数（不上云、不计费）。 */
    @Volatile private var rejects = 0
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

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val ring = ArrayDeque<ByteArray>()
    private val liveState = DetState()
    private var startedAt = 0L
    private var cooldownUntil = 0L
    private var agcGain = 1f
    // 二次确认状态：开口后要求人声再持续一段时间，避免关门/咳嗽/键盘把整轮会话送上云
    private var pendingVoicedMs = 0
    private var pendingSilentMs = 0
    private var pendingPeak = 0
    private var pendingSinceAt = 0L

    /** 判决状态（噪声底 + 连续超限帧数）：实时监听与离线检测各持一份，互不干扰。 */
    private class DetState {
        var noise = 0.0
        var speechRun = 0
    }

    fun isRunning(): Boolean = running

    /** 进入交接模式：停止判定，继续把音频写入缓冲，等会话就绪后由 [drainHandoff] 取走。 */
    fun holdForHandoff() {
        if (!running) return
        holdMode = true
        Log.i(TAG, "DESKTOP_HOLD_FOR_HANDOFF")
    }

    /** 取出连接期间缓冲的音频（交接结束）。 */
    fun drainHandoff(): ByteArray {
        holdMode = false
        return drainRing()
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
            try {
                rec?.release()
            } catch (_: Exception) {
            }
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
            Log.i(TAG, "DESKTOP_MIC_START threshold=${threshold} preroll_ms=${prerollMs}")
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
                val frame = buf.copyOf(n)
                // 真机 VOICE_RECOGNITION 输入被系统大幅压低（实测说话峰值仅 ~500），
                // 与 AudioEngine 一样做软件增益，把语音拉回门限可判定的电平；安静时增益保持 1 不放大噪声
                val rawPeak = peakOf(frame, n)
                rawPeakNow = rawPeak
                val want = if (rawPeak in 60..6000) (AGC_TARGET / rawPeak).coerceIn(1f, AGC_MAX) else 1f
                agcGain += (want - agcGain) * (if (want > agcGain) AGC_UP else AGC_DOWN)
                gainNow = agcGain
                if (agcGain > 1.05f) applyGain(frame, n, agcGain)
                if (holdMode) {
                    // 连接期间继续缓冲（最多 3s），就绪后一次性补发，避免用户在「连接中」说的话丢失
                    pushRing(frame, HANDOFF_MS)
                    continue
                }
                val now = SystemClock.elapsedRealtime()
                // 环形缓冲同时覆盖「开口前预录」与「二次确认窗口」，确认通过后首句仍然完整
                pushRing(frame, prerollMs + confirmVoicedMs.coerceIn(0, 2000) + 200)
                val peak = peakOf(frame, n)
                val rms = rmsOf(frame, n)
                lastPeak = peak
                if (peak > peakMax) peakMax = peak
                frames++
                framesSinceLog++
                if (peak > outPeakSinceLog) outPeakSinceLog = peak
                if (framesSinceLog >= 1000 / FRAME_MS) {
                    Log.i(
                        TAG,
                        "DESKTOP_MIC_PEAK raw=$rawPeak gain=${"%.1f".format(agcGain)} out=$outPeakSinceLog noise=${noiseFloor.toInt()}",
                    )
                    framesSinceLog = 0
                    outPeakSinceLog = 0
                }
                if (now < cooldownUntil) continue
                // 两段式本地判决：先确认「有人开口」，再确认「人声持续够久」；任一不通过都不上云、不计费
                val speech = isSpeechFrame(liveState, peak, rms)
                noiseFloor = liveState.noise
                if (speech) {
                    if (pendingVoicedMs == 0) {
                        pendingPeak = peak
                        pendingSinceAt = now
                    }
                    pendingVoicedMs += FRAME_MS
                    pendingSilentMs = 0
                } else {
                    liveState.speechRun = 0
                    if (pendingVoicedMs > 0) {
                        pendingSilentMs += FRAME_MS
                        if (pendingSilentMs >= ABORT_SILENCE_MS) {
                            // 关门、咳嗽、键盘等短促噪声：本地丢弃，不建立会话
                            rejects++
                            Log.i(TAG, "DESKTOP_SPEECH_REJECT voiced_ms=$pendingVoicedMs reason=silence")
                            try {
                                onReject?.invoke()
                            } catch (_: Exception) {
                            }
                            pendingVoicedMs = 0
                            pendingSilentMs = 0
                            ring.clear()
                            continue
                        }
                    }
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
                lastLatencyMs = latency
                lastTriggerAt = now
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
            try {
                rec.stop()
            } catch (_: Exception) {
            }
        }, "deskpet-desktop-vad").apply { isDaemon = true; start() }
        return true
    }

    fun stop() {
        if (!running) {
            releaseRecord()
            return
        }
        running = false
        try {
            thread?.join(400)
        } catch (_: InterruptedException) {
        }
        thread = null
        releaseRecord()
        ring.clear()
        holdMode = false
        Log.i(TAG, "DESKTOP_MIC_STOP triggers=$triggers frames=$frames")
    }

    private fun releaseRecord() {
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        try {
            record?.release()
        } catch (_: Exception) {
        }
        record = null
    }

    // ---------------- 检测逻辑 ----------------

    private fun pushRing(frame: ByteArray, maxMs: Int) {
        ring.addLast(frame)
        val maxFrames = (maxMs.coerceIn(200, 3000) / FRAME_MS).coerceAtLeast(1)
        while (ring.size > maxFrames) ring.removeFirst()
    }

    private fun drainRing(): ByteArray {
        var size = 0
        for (f in ring) size += f.size
        val out = ByteArray(size)
        var off = 0
        for (f in ring) {
            System.arraycopy(f, 0, out, off, f.size)
            off += f.size
        }
        ring.clear()
        return out
    }

    /** 单帧判决：返回 true 表示确认开口。 */
    private fun evaluate(peak: Int, rms: Double): Boolean {
        val hit = evaluateWith(liveState, peak, rms)
        noiseFloor = liveState.noise
        return hit
    }

    /** 单帧是否人声（只更新噪声底，不做连续帧计数）；实时链路用它做二次确认。 */
    private fun isSpeechFrame(st: DetState, peak: Int, rms: Double): Boolean {
        if (st.noise <= 0.0) st.noise = maxOf(peak.toDouble(), 60.0)
        val absPeakThr = (threshold.coerceIn(0.02f, 0.6f) * 32767f).toDouble()
        val peakThr = maxOf(absPeakThr, st.noise * NOISE_RATIO)
        val speech = peak > peakThr && rms > absPeakThr * 0.22
        if (!speech) {
            st.noise = if (peak > st.noise) st.noise * 0.98 + peak * 0.02
            else st.noise * 0.90 + peak * 0.10
            if (st.noise < 40.0) st.noise = 40.0
        }
        return speech
    }

    private fun evaluateWith(st: DetState, peak: Int, rms: Double): Boolean {
        if (st.noise <= 0.0) st.noise = maxOf(peak.toDouble(), 60.0)
        val absPeakThr = (threshold.coerceIn(0.02f, 0.6f) * 32767f).toDouble()
        val peakThr = maxOf(absPeakThr, st.noise * NOISE_RATIO)
        val speech = peak > peakThr && rms > absPeakThr * 0.22
        if (!speech) {
            // 噪声底：升高慢、回落快，避免把一段说话学成噪声
            st.noise = if (peak > st.noise) st.noise * 0.98 + peak * 0.02
            else st.noise * 0.90 + peak * 0.10
            if (st.noise < 40.0) st.noise = 40.0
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
        pendingVoicedMs = 0
        pendingSilentMs = 0
        peakMax = 0
        lastPeak = 0
        lastLatencyMs = -1
        lastTriggerAt = 0
        noiseFloor = 0.0
        rawPeakNow = 0
        gainNow = 1f
        agcGain = 1f
        liveState.noise = 0.0
        liveState.speechRun = 0
        ring.clear()
    }

    fun statsJson(): String {
        val o = JSONObject()
            .put("running", running)
            .put("threshold", threshold)
            .put("preroll_ms", prerollMs)
            .put("confirm_ms", confirmVoicedMs)
            .put("rejects", rejects)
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
            .put("last_trigger_ago_ms", if (lastTriggerAt > 0) SystemClock.elapsedRealtime() - lastTriggerAt else -1)
        if (lastError.isNotEmpty()) o.put("error", lastError)
        return o.toString()
    }

    /**
     * 离线检测：把已有 PCM 按 20ms 帧喂进同一套判决逻辑，用于无麦克风环境（WSA）验证 VAD。
     * 使用独立判决状态，不干扰正在运行的实时监听。
     */
    fun detectOffline(pcm: ByteArray): String {
        val st = DetState()
        var frameCount = 0L
        var peakMaxLocal = 0
        var lastPeakLocal = 0
        var hitCount = 0
        var firstTriggerFrame = -1L
        var agc = 1f
        var off = 0
        while (off < pcm.size) {
            val n = minOf(FRAME_BYTES, pcm.size - off)
            val frame = pcm.copyOfRange(off, off + n)
            // 与实时监听同一套软件增益，保证离线判定结果与真机行为一致
            val rawPeak = peakOf(frame, n)
            val want = if (rawPeak in 60..6000) (AGC_TARGET / rawPeak).coerceIn(1f, AGC_MAX) else 1f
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
        // 首句可补发的预录长度：环形缓冲最多存 prerollMs，且不超过开口位置
        val expectPreroll = if (firstMs < 0) 0L else minOf(firstMs, prerollMs.coerceIn(200, 3000).toLong())
        // 二次确认模拟：与实时链路同一套参数与状态机，验证短促噪声会在本地被拦下（不上云、不计费）
        val need = confirmVoicedMs.coerceIn(0, 2000)
        val st2 = DetState()
        var agc2 = 1f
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
            val want2 = if (rawPeak2 in 60..6000) (AGC_TARGET / rawPeak2).coerceIn(1f, AGC_MAX) else 1f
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
