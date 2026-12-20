package com.deskpet.eyes.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import kotlin.math.sqrt

/**
 * 原生音频层：AudioRecord 采集 + AudioTrack 流式播放。
 *
 * 关键设计：
 * - 采集用 VOICE_COMMUNICATION 音源（系统会启用针对语音通话的预处理）
 * - 优先启用系统 AcousticEchoCanceler / NoiseSuppressor，解决「自己声音被麦克风重采」
 * - [halfDuplex] 为后备模式：扬声器出声时完全不上传麦克风
 * - [interruptPlayback] 立即丢弃待播队列，避免打断后继续播放过期内容
 */
class AudioEngine(private val ctx: Context) {

    companion object {
        const val TAG = "DeskPetVoice"
        const val SAMPLE_RATE_IN = 16000
        const val SAMPLE_RATE_OUT = 24000
        const val FRAME_MS = 20
        private const val MAX_QUEUE_CHUNKS = 60 // 约 1.2s，超过则丢弃最旧的音频，控制延迟
    }

    /** 采集到一帧 16k PCM16（回调在采集线程，禁止阻塞）。 */
    var onInput: ((ByteArray, Int) -> Unit)? = null

    @Volatile var aecEnabled = false
        private set
    @Volatile var nsEnabled = false
        private set
    @Volatile var halfDuplex = false
    @Volatile var isPlaying = false
        private set
    /** 播放音量 0..1，供眼睛 SPEAKING 状态使用。 */
    @Volatile var level = 0f
        private set
    @Volatile private var uploading = false
    @Volatile private var running = false
    /** 当前音频实验配置（开始会话前设置，start 时生效）。 */
    @Volatile var profile: AudioProfile = AudioProfile.BASELINE
    @Volatile var lastGain: Float = 1f

    // ---- 音频诊断（用于 AudioSource/AEC/NS/AGC/路由/削波 对照） ----
    @Volatile var lastRawPeak: Int = 0
        private set
    @Volatile var captureGain: Float = 1f
        private set
    /** 峰值保持（用于声学回环：重置后读取窗口内最大原始峰值）。 */
    @Volatile var peakHold: Int = 0
        private set

    fun resetPeakHold() {
        peakHold = 0
    }
    @Volatile var aecAvailable: Boolean = false
        private set
    @Volatile var nsAvailable: Boolean = false
        private set
    @Volatile var agcAvailable: Boolean = false
        private set
    @Volatile var inputSessionId: Int = 0
        private set
    @Volatile private var captureSamples = 0L
    @Volatile private var clippedSamples = 0L
        private set

    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var captureThread: Thread? = null
    private var playThread: Thread? = null
    private var focusRequest: AudioFocusRequest? = null
    private val queue = ArrayDeque<ByteArray>()
    private val queueLock = Object()
    /** 上行软件增益（自适应，1.0 表示不放大）。 */
    @Volatile private var agcGain = 1f

    fun start(): Boolean {
        if (running) return true
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        // 不用 MODE_IN_COMMUNICATION：它会把输出强制路由到听筒，桌面场景根本听不清
        am.mode = AudioManager.MODE_NORMAL
        requestFocus(am)

        val frameBytes = SAMPLE_RATE_IN * 2 * FRAME_MS / 1000
        val minIn = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_IN, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val p = profile
        val rec = try {
            AudioRecord(
                // baseline 沿用 Phase 2.1 已验证配置：VOICE_COMMUNICATION + 关闭 AEC/NS + 软件增益。
                // 其它实验配置（系统 AEC/NS、MIC 音源）由 AudioProfile 独立控制，不覆盖基线。
                p.source,
                SAMPLE_RATE_IN,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minIn, frameBytes * 10),
            )
        } catch (e: Exception) {
            Log.e(TAG, "RECORD_CREATE_FAIL ${e.javaClass.simpleName}")
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "RECORD_INIT_FAIL state=${rec?.state}")
            rec?.release()
            abandonFocus(am)
            return false
        }
        record = rec
        inputSessionId = rec.audioSessionId
        captureSamples = 0
        clippedSamples = 0
        aecAvailable = try { AcousticEchoCanceler.isAvailable() } catch (_: Exception) { false }
        nsAvailable = try { NoiseSuppressor.isAvailable() } catch (_: Exception) { false }
        agcAvailable = try { AutomaticGainControl.isAvailable() } catch (_: Exception) { false }

        // 系统回声消除 / 降噪：按 AudioProfile 独立开关，默认 baseline 关闭。
        // vivo 实测开启后上行被压制到几乎无声（VAD 不触发），因此只作为实验配置，需真机对比验证。
        aec = null
        ns = null
        aecEnabled = false
        nsEnabled = false
        if (p.useAec) {
            try {
                if (AcousticEchoCanceler.isAvailable()) {
                    aec = AcousticEchoCanceler.create(rec.audioSessionId)?.also {
                        it.enabled = true
                        aecEnabled = it.enabled
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "AEC_ENABLE_FAIL ${e.javaClass.simpleName}")
            }
        }
        if (p.useNs) {
            try {
                if (NoiseSuppressor.isAvailable()) {
                    ns = NoiseSuppressor.create(rec.audioSessionId)?.also {
                        it.enabled = true
                        nsEnabled = it.enabled
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "NS_ENABLE_FAIL ${e.javaClass.simpleName}")
            }
        }
        Log.i(TAG, "AUDIO_IN session=${rec.audioSessionId} profile=${p.id} aec=$aecEnabled ns=$nsEnabled source=${p.source} agcMax=${p.agcMax}")

        val minOut = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_OUT, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE_OUT)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val trk = try {
            AudioTrack(attrs, format, maxOf(minOut, SAMPLE_RATE_OUT * 2), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        } catch (e: Exception) {
            Log.e(TAG, "TRACK_CREATE_FAIL ${e.javaClass.simpleName}")
            null
        }
        if (trk == null || trk.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "TRACK_INIT_FAIL")
            trk?.release()
            releaseRecord(am)
            return false
        }
        track = trk
        trk.play()

        running = true
        uploading = false
        startCapture(rec, frameBytes)
        startPlayer(trk)
        return true
    }

    fun stop() {
        if (!running) return
        running = false
        uploading = false
        synchronized(queueLock) {
            queue.clear()
            queueLock.notifyAll()
        }
        captureThread?.join(400)
        playThread?.join(400)
        captureThread = null
        playThread = null
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        releaseRecord(am)
        try {
            track?.pause()
            track?.flush()
            track?.stop()
        } catch (_: Exception) {
        }
        track?.release()
        track = null
        level = 0f
        isPlaying = false
        am?.mode = AudioManager.MODE_NORMAL
        Log.i(TAG, "AUDIO_RELEASED")
    }

    /** 是否允许上行音频（session.updated 之前不发，避免无效流量）。 */
    fun setUploading(on: Boolean) {
        uploading = on
    }

    fun play(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        synchronized(queueLock) {
            if (queue.size >= MAX_QUEUE_CHUNKS) queue.removeFirst()
            queue.addLast(pcm)
            queueLock.notifyAll()
        }
    }

    /** 用户打断：立刻停止出声并清空待播内容。 */
    /** 音频配置与实时状态诊断（不含音频内容），用于 4 套配置对照与 AEC 评估。 */
    fun diagnosticsJson(): String {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val route = try {
            val types = ArrayList<String>()
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.forEach { d -> types.add(d.type.toString()) }
            if (am?.isSpeakerphoneOn == true) types.add("speakerphone") else types.add("earpiece")
            types.joinToString(",")
        } catch (e: Exception) {
            "unavailable"
        }
        val clipPct = if (captureSamples > 0) clippedSamples * 100.0 / captureSamples else 0.0
        return """{"profile":"${profile.id}","source":${profile.source},"source_name":"${sourceName(profile.source)}","audio_mode":${am?.mode ?: -1},"in_rate":${SAMPLE_RATE_IN},"out_rate":${SAMPLE_RATE_OUT},"route":${org.json.JSONObject.quote(route)},"aec_available":$aecAvailable,"aec_enabled":$aecEnabled,"ns_available":$nsAvailable,"ns_enabled":$nsEnabled,"agc_available":$agcAvailable,"agc_enabled":false,"soft_gain":${"%.2f".format(captureGain)},"agc_max":${profile.agcMax},"agc_target":${profile.agcTarget},"vad":${profile.vadThreshold},"half_duplex":$halfDuplex,"clip_pct":${"%.3f".format(clipPct)},"raw_peak":$lastRawPeak,"session_id":$inputSessionId,"uploading":$uploading,"playing":$isPlaying,"aec_desc":${org.json.JSONObject.quote(profile.desc)}}"""
    }

    private fun sourceName(src: Int): String = when (src) {
        MediaRecorder.AudioSource.MIC -> "MIC"
        MediaRecorder.AudioSource.VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        MediaRecorder.AudioSource.VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        MediaRecorder.AudioSource.DEFAULT -> "DEFAULT"
        MediaRecorder.AudioSource.CAMCORDER -> "CAMCORDER"
        else -> "src_$src"
    }

    /** 平台 AEC/NS 能力清单（与具体配置无关）。 */
    fun platformFxJson(): String = try {
        val aec = AcousticEchoCanceler.isAvailable()
        val ns = NoiseSuppressor.isAvailable()
        val agc = AutomaticGainControl.isAvailable()
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val types = ArrayList<String>()
        am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.forEach { d -> types.add(d.type.toString()) }
        val inTypes = ArrayList<String>()
        am?.getDevices(AudioManager.GET_DEVICES_INPUTS)?.forEach { d -> inTypes.add(d.type.toString()) }
        """{"aec":$aec,"ns":$ns,"agc":$agc,"outputs":${org.json.JSONArray(types)},"inputs":${org.json.JSONArray(inTypes)},"sdk":${Build.VERSION.SDK_INT},"device":"${Build.MANUFACTURER} ${Build.MODEL}"}"""
    } catch (e: Exception) {
        """{"error":"${e.javaClass.simpleName}"}"""
    }

    fun interruptPlayback() {
        synchronized(queueLock) {
            queue.clear()
        }
        try {
            track?.pause()
            track?.flush()
            track?.play()
        } catch (_: Exception) {
        }
        isPlaying = false
        level = 0f
        Log.i(TAG, "PLAYBACK_INTERRUPTED")
    }

    private fun startCapture(rec: AudioRecord, frameBytes: Int) {
        captureThread = Thread({
            try {
                rec.startRecording()
            } catch (e: Exception) {
                Log.e(TAG, "RECORD_START_FAIL ${e.javaClass.simpleName}")
                return@Thread
            }
            val buf = ByteArray(frameBytes)
            var framesSinceLog = 0
            var peakSinceLog = 0
            var silentRuns = 0
            while (running) {
                val n = try {
                    rec.read(buf, 0, frameBytes)
                } catch (e: Exception) {
                    -1
                }
                if (n <= 0) continue
                // 每秒输出一次采集峰值：用于判断「麦克风是否真的有声音」，
                // 0 表示硬件/隐私开关层面就是静音，非 0 但服务端不响应则是格式或灵敏度问题。
                val rawPeak = updateInputLevel(buf, n)
                lastRawPeak = rawPeak
                if (rawPeak > peakHold) peakHold = rawPeak
                captureSamples += n
                // 软件增益：按当前 AudioProfile 的上限/目标电平把过小输入拉回云端 VAD 能感知的电平
                val agcMax = profile.agcMax
                val agcTarget = profile.agcTarget
                val want = if (rawPeak in 150..6000) (agcTarget / rawPeak).coerceIn(1f, agcMax) else 1f
                agcGain += (want - agcGain) * 0.25f
                captureGain = agcGain
                lastGain = agcGain
                if (agcGain > 1.05f) applyGain(buf, n, agcGain)
                for (i in 0 until n) {
                    val v = buf[i].toInt()
                    if (v >= 32700 || v <= -32700) clippedSamples++
                }
                peakSinceLog = maxOf(peakSinceLog, updateInputLevel(buf, n))
                framesSinceLog++
                if (framesSinceLog >= 1000 / FRAME_MS) {
                    Log.i(TAG, "MIC_PEAK raw=$rawPeak gain=${"%.1f".format(agcGain)} out=$peakSinceLog profile=${profile.id}")
                    if (peakSinceLog < 120) {
                        silentRuns++
                        if (silentRuns == 3) Log.w(TAG, "MIC_SILENT 连续 3 秒几乎无输入")
                    } else {
                        silentRuns = 0
                    }
                    framesSinceLog = 0
                    peakSinceLog = 0
                }
                // 半双工后备：机器人说话期间不把扬声器的声音送回去，避免自问自答
                if (uploading && !(halfDuplex && isPlaying)) {
                    onInput?.invoke(buf, n)
                }
            }
            try {
                rec.stop()
            } catch (_: Exception) {
            }
        }, "deskpet-capture").apply { isDaemon = true; start() }
    }

    private fun startPlayer(trk: AudioTrack) {
        playThread = Thread({
            while (running) {
                var chunk: ByteArray? = null
                synchronized(queueLock) {
                    if (queue.isEmpty()) {
                        try {
                            queueLock.wait(120)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                        if (!running) return@Thread
                    }
                    if (queue.isNotEmpty()) chunk = queue.removeFirst()
                }
                val data = chunk
                if (data == null) {
                    // 队列空了：进入静默，标记停止播放并让音量自然衰减（眼睛随之回落）
                    level *= 0.8f
                    if (level < 0.02f) {
                        level = 0f
                        isPlaying = false
                    }
                    continue
                }
                try {
                    trk.write(data, 0, data.size)
                    isPlaying = true
                    updateLevel(data)
                } catch (e: Exception) {
                    Log.w(TAG, "TRACK_WRITE_FAIL ${e.javaClass.simpleName}")
                }
            }
        }, "deskpet-player").apply { isDaemon = true; start() }
    }

    /** 原地软增益（int16，饱和裁剪）。 */
    private fun applyGain(buf: ByteArray, n: Int, gain: Float) {
        var i = 0
        while (i + 1 < n) {
            val s = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort().toInt()
            val v = (s * gain).toInt().coerceIn(-32768, 32767)
            buf[i] = (v and 0xFF).toByte()
            buf[i + 1] = ((v shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    /** 采集帧峰值（0..32767），仅用于诊断日志。 */
    private fun updateInputLevel(buf: ByteArray, n: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < n) {
            val s = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort().toInt()
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            i += 2
        }
        return peak
    }

    private fun updateLevel(chunk: ByteArray) {
        var sum = 0.0
        var i = 0
        while (i + 1 < chunk.size) {
            val s = (chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8)
            val v = s.toShort().toInt()
            sum += (v * v).toDouble()
            i += 2
        }
        val rms = sqrt(sum / (chunk.size / 2).coerceAtLeast(1))
        val v = (rms / 6000.0).coerceIn(0.0, 1.0).toFloat()
        level = maxOf(v, level * 0.82f) // 轻微平滑，避免眼睛抖动
        if (level < 0.02f) {
            isPlaying = false
        }
    }

    private fun releaseRecord(am: AudioManager?) {
        try {
            aec?.enabled = false
            aec?.release()
        } catch (_: Exception) {
        }
        aec = null
        aecEnabled = false
        try {
            ns?.enabled = false
            ns?.release()
        } catch (_: Exception) {
        }
        ns = null
        nsEnabled = false
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        record?.release()
        record = null
        abandonFocus(am)
    }

    private fun requestFocus(am: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }
            Log.i(TAG, "AUDIO_FOCUS_GAIN")
        } catch (e: Exception) {
            Log.w(TAG, "FOCUS_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun abandonFocus(am: AudioManager?) {
        am ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {
        }
        focusRequest = null
    }
}
