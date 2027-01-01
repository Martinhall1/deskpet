package com.deskpet.eyes.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.deskpet.eyes.core.dev.DevConfig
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

    /** 采集到一帧 16k PCM16；返回值表示已进入上行 FIFO 或 WebSocket 本地队列。 */
    var onInput: ((ByteArray, Int, AudioFrameMetadata) -> Boolean)? = null
    /** 原始麦克风帧；元数据对象仅回调期间有效。 */
    @Volatile var onRawFrame: ((ByteArray, Int, AudioFrameMetadata) -> Unit)? = null
    /** 每帧软件处理后 PCM，不论是否被播放/隐私门控，供同源 raw/proc 逐帧关联。 */
    @Volatile var onProcessedFrame: ((ByteArray, Int, AudioFrameMetadata) -> Unit)? = null
    /** Phase 9.9：处理后麦克帧，供 stable 播放期本地 KWS 使用；不代表允许上传。 */
    @Volatile var onMicFrame: ((ByteArray, Int) -> Unit)? = null

    /** P4.11 播放期间本地双讲检测到用户开口（回调在采集线程，调用方自行切主线程）。 */
    @Volatile var onLocalBargeIn: ((Int, Int) -> Unit)? = null
    /** 真正开始向 AudioTrack 写入第一帧的时刻（elapsedRealtime），用于统计「实际开始播放」延迟。 */
    @Volatile var onPlayStart: ((Long) -> Unit)? = null
    /** 首次观察到 AudioTrack playbackHeadPosition 推进；回调时机略晚于硬件实际出声。 */
    @Volatile var onPlaybackHead: ((Long) -> Unit)? = null
    /** 实际被AudioTrack接受的PCM（播放线程，调用方仅允许快速拷贝/入队）。 */
    @Volatile var onPlayedFrame: ((ByteArray, Int) -> Unit)? = null
    /** 实际播放结束回调：软件队列播空且AudioTrack播放头追平已写入帧。 */
    @Volatile var onPlayEnd: ((Long) -> Unit)? = null
    /** 本次会话写入 AudioTrack 的总字节数（PCM16/24k：48 字节 = 1ms）。 */
    @Volatile var writtenBytes: Long = 0L
        private set
    private val playbackWriteClock = PlaybackWriteClock()

    @Volatile var aecEnabled = false
        private set
    @Volatile var nsEnabled = false
        private set
    @Volatile var halfDuplex = false
    @Volatile var isPlaying = false
        private set
    /** 实际AudioTrack呈现诊断：只记录元数据，不影响播放/门控。 */
    @Volatile var playbackWrittenFrames = 0L
        private set
    @Volatile var playbackHeadPosition = 0L
        private set
    @Volatile var playbackTimestampFrame = -1L
        private set
    @Volatile var playbackTimestampNanoTime = -1L
        private set
    @Volatile var playbackLastWriteAtMs = 0L
        private set
    @Volatile var playbackLastWriteBytes = 0
        private set
    @Volatile var playbackFirstWriteAtMs = 0L
        private set
    @Volatile var playbackAccumulatedWriteBytes = 0L
        private set
    @Volatile var playbackGateTransitions = 0
        private set
    @Volatile var playbackLastGateCloseAtMs = 0L
        private set
    @Volatile var playbackLastGateCloseReason = ""
        private set
    @Volatile var playbackLastGateOpenAtMs = 0L
        private set
    @Volatile var playbackLastGateOpenReason = ""
        private set
    @Volatile var playbackNaturalEndAtMs = 0L
        private set
    @Volatile var playbackGateOpenReason = "stopped"
        private set
    /** 播放期间是否允许本地人声检测触发快速停播（自然打断模式）。 */
    @Volatile var localBargeIn = false
    /** 本地打断门限：占满量程比例（0..1）。 */
    @Volatile var bargeInThreshold = 0.12f
    /** 本地打断确认时长（毫秒）：连续超过门限才判定为人声，过滤键盘/瞬态噪声。 */
    @Volatile var bargeInConfirmMs = 100
    /** 回声门限系数：采集峰值需高于「回声基线 × 该系数」才算双讲，避免被自己的扬声器触发。 */
    @Volatile var bargeInEchoMargin = 1.7f
    /** 打断冷却（毫秒）：避免连续误触发。 */
    @Volatile var bargeInCooldownMs = 900L
    /** 播放软件增益（Phase 5.DEV 运行时参数，1.0=原始；下一帧立即生效）。 */
    @Volatile var outputGain = 1f

    /** 输出是否被抑制（打断后丢弃迟到的音频帧，直到下一次 response.created）。 */
    @Volatile var outputMuted = false
        private set
    @Volatile var staleDropped = 0
        private set
    @Volatile var localBargeCount = 0
        private set
    @Volatile var lastBargePeak = 0
        private set
    @Volatile var lastBargeEcho = 0
        private set
    @Volatile var lastBargeConfirmMs = 0
        private set
    @Volatile var lastStopMs = 0
        private set
    @Volatile var echoBaseline = 0
        private set
    // ---- Phase 9.4 播放参考回声估计：实际写入 AudioTrack 的 PCM 能量包络预测麦克风回声 ----
    private val playLock = Any()
    private val playMsRing = LongArray(600)   // 20ms 播放帧时间戳（elapsedRealtime）
    private val playPeakRing = IntArray(600)  // 对应帧峰值（post outputGain）
    private var playRingN = 0L
    private var playedAcc = 0                 // 已累积播放样本数（24kHz）
    private var playedPeak = 0                // 当前播放帧峰值
    // 波形级参考（24k→16k 抽取），供归一化互相关区分「回声（与播放相关）」vs「人声（不相关）」
    private val PLAY_FRM = 480                // 9.6s × 50帧/s
    private val playFrmMs = LongArray(PLAY_FRM)
    private val playFrmPcm = ShortArray(PLAY_FRM * (SAMPLE_RATE_IN / 50))
    private var playFrmN = 0L
    private var decimIdx = 0L                 // 已处理 24k 采样序号（%3 决定保留）
    private var decimBufPos = 0               // 当前 16k 帧内已填采样数
    private val micMsRing = LongArray(240)    // 麦克风帧时间戳（播放期间）
    private val micPeakRing = IntArray(240)
    private var micRingN = 0L
    /** 播放→麦克风回声延迟估计（ms），开播后包络互相关校准。 */
    @Volatile var echoDelayMs = 140
        private set
    /** 播放峰值→回声峰值传递系数，播放期间在线学习（只学低于人声门限的回声帧）。 */
    @Volatile var echoTransfer = 0.2f
        private set
    private var echoCalibrated = false
    private var lastEchoCalAt = 0L
    /** 播放音量 0..1，供眼睛 SPEAKING 状态使用。 */
    @Volatile var level = 0f
        private set
    @Volatile private var uploading = false
    @Volatile private var running = false
    @Volatile private var playbackHeadPending = true
    /** Phase 9.1：会话建连期间为 true——帧照常回调给 VoiceSession 做有界缓存，避免连接期丢帧。 */
    @Volatile var buffered = false
    /** Phase 9.1：上行软件增益总开关（Debug 参数 input_soft_agc，默认开，行为不变）。 */
    @Volatile var softAgcEnabled = true
        private set
    /** 采集首帧/末帧的 elapsedRealtime，用于交接缺口分析。 */
    @Volatile var firstFrameAtElapsed: Long = 0L
        private set
    @Volatile var lastFrameAtElapsed: Long = 0L
        private set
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
    /** 输出代次：打断时递增，播放线程据此丢弃过期帧、不刷新音量。 */
    @Volatile private var outputEpoch = 0
    @Volatile private var responseStartedAt = 0L
    @Volatile private var lastBargeAt = 0L
    private val softwareAgc = SoftwareAgc(AgcConfig(), AgcMode.LEGACY_SAFE)
    @Volatile var agcMode: AgcMode = AgcMode.LEGACY_SAFE
        private set
    @Volatile var captureGeneration: Int = 0
        private set
    @Volatile var lastCapturedFrameSequence: Long = 0L
        private set
    private var agcProtectedSamples = 0L
    private var agcSoftLimitedSamples = 0L
    private var agcProcessNanosTotal = 0L
    private var agcProcessNanosMax = 0L

    fun start(bufferInitially: Boolean = false): Boolean {
        if (running) return true
        // 每次开会话读取一次运行时播放增益（Debug 调参后无需重装）
        outputGain = DevConfig.float(ctx, "output_gain", 1f).coerceIn(0.5f, 3f)
        softAgcEnabled = DevConfig.bool(ctx, "input_soft_agc", true)
        agcMode = if (softAgcEnabled) AgcMode.from(
            DevConfig.string(ctx, "input_agc_mode", AgcMode.LEGACY_SAFE.id)
        ) else AgcMode.BYPASS
        // LEGACY 仅允许离线复现；生产配置即使误写也自动落到安全策略。
        if (agcMode == AgcMode.LEGACY) agcMode = AgcMode.LEGACY_SAFE
        softwareAgc.config = AgcConfig(maxGain = profile.agcMax, targetPeak = profile.agcTarget)
        softwareAgc.mode = agcMode
        softwareAgc.reset()
        captureGeneration++
        lastCapturedFrameSequence = 0L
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
        // vivo 实测 1s 请求缓冲会让 playbackHead 首帧写入后约 1s 才推进；流式播放 200ms 足够抗抖动。
        val trackBufferBytes = maxOf(minOut, SAMPLE_RATE_OUT * 2 / 5)
        val trk = try {
            AudioTrack(attrs, format, trackBufferBytes, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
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
        Log.i(TAG, "AUDIO_TRACK buffer_ms=${trackBufferBytes / 48} min_ms=${minOut / 48}")
        track = trk
        trk.play()

        running = true
        uploading = false
        buffered = bufferInitially
        firstFrameAtElapsed = 0L
        lastFrameAtElapsed = 0L
        outputMuted = false
        outputEpoch = 0
        responseStartedAt = 0L
        lastBargeAt = 0L
        echoBaseline = 0
        lastBargePeak = 0
        lastBargeEcho = 0
        lastBargeConfirmMs = 0
        lastStopMs = 0
        staleDropped = 0
        localBargeCount = 0
        writtenBytes = 0L
        playbackWriteClock.onFlush()
        playbackHeadPending = true
        softwareAgc.reset()
        agcProtectedSamples = 0L
        agcSoftLimitedSamples = 0L
        agcProcessNanosTotal = 0L
        agcProcessNanosMax = 0L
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
        outputMuted = false
        am?.mode = AudioManager.MODE_NORMAL
        Log.i(TAG, "AUDIO_RELEASED")
    }

    /** 是否允许上行音频（session.updated 之前不发，避免无效流量）。 */
    fun setUploading(on: Boolean) {
        uploading = on
    }

    fun play(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        // P4.11 打断后迟到的音频帧直接丢弃，避免「取消了还在说」
        if (outputMuted) {
            staleDropped++
            return
        }
        synchronized(queueLock) {
            if (outputMuted) {
                staleDropped++
                return
            }
            if (queue.size >= MAX_QUEUE_CHUNKS) queue.removeFirst()
            queue.addLast(pcm)
            queueLock.notifyAll()
        }
    }

    /** 新一轮回答开始：解除输出抑制，允许后续音频入队。 */
    fun allowOutput() {
        outputMuted = false
        playbackHeadPending = true
        responseStartedAt = SystemClock.elapsedRealtime()
    }

    /**
     * P4.11 立即停播并清空队列，同时抑制后续迟到帧（直到 [allowOutput]）。
     * 返回实际停播耗时（毫秒）。
     */
    fun suppressOutput(): Long {
        val t0 = SystemClock.elapsedRealtime()
        outputMuted = true
        outputEpoch++
        synchronized(queueLock) {
            queue.clear()
        }
        val trk = track
        synchronized(playbackWriteClock) {
            try {
                trk?.pause()
                trk?.flush()
                trk?.play()
                playbackWriteClock.onFlush()
            } catch (_: Exception) {
            }
        }
        isPlaying = false
        level = 0f
        val ms = SystemClock.elapsedRealtime() - t0
        lastStopMs = ms.toInt()
        Log.i(TAG, "PLAYBACK_INTERRUPTED stop_ms=$ms epoch=$outputEpoch")
        return ms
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
        return """{"profile":"${profile.id}","source":${profile.source},"source_name":"${sourceName(profile.source)}","audio_mode":${am?.mode ?: -1},"in_rate":${SAMPLE_RATE_IN},"out_rate":${SAMPLE_RATE_OUT},"route":${org.json.JSONObject.quote(route)},"aec_available":$aecAvailable,"aec_enabled":$aecEnabled,"ns_available":$nsAvailable,"ns_enabled":$nsEnabled,"agc_available":$agcAvailable,"agc_enabled":false,"soft_gain":${"%.2f".format(captureGain)},"agc_mode":"${agcMode.id}","agc_protected_samples":$agcProtectedSamples,"agc_soft_limited_samples":$agcSoftLimitedSamples,"agc_process_avg_us":${if (captureSamples > 0) agcProcessNanosTotal / 1000 * (SAMPLE_RATE_IN * FRAME_MS / 1000) / captureSamples else 0},"agc_process_max_us":${agcProcessNanosMax / 1000},"capture_generation":$captureGeneration,"agc_max":${profile.agcMax},"agc_target":${profile.agcTarget},"vad":${profile.vadThreshold},"half_duplex":$halfDuplex,"clip_pct":${"%.3f".format(clipPct)},"raw_peak":$lastRawPeak,"session_id":$inputSessionId,"uploading":$uploading,"playing":$isPlaying,"playback_written_frames":$playbackWrittenFrames,"playback_head_position":$playbackHeadPosition,"playback_timestamp_frame":$playbackTimestampFrame,"playback_timestamp_nano_time":$playbackTimestampNanoTime,"playback_first_write_at_ms":$playbackFirstWriteAtMs,"playback_last_write_at_ms":$playbackLastWriteAtMs,"playback_last_write_bytes":$playbackLastWriteBytes,"playback_accumulated_write_bytes":$playbackAccumulatedWriteBytes,"playback_natural_end_at_ms":$playbackNaturalEndAtMs,"playback_gate_open_reason":${org.json.JSONObject.quote(playbackGateOpenReason)},"playback_gate_transitions":$playbackGateTransitions,"playback_last_gate_close_at_ms":$playbackLastGateCloseAtMs,"playback_last_gate_close_reason":${org.json.JSONObject.quote(playbackLastGateCloseReason)},"playback_last_gate_open_at_ms":$playbackLastGateOpenAtMs,"playback_last_gate_open_reason":${org.json.JSONObject.quote(playbackLastGateOpenReason)},"local_barge_in":$localBargeIn,"output_muted":$outputMuted,"stale_dropped":$staleDropped,"echo_baseline":$echoBaseline,"barge_count":$localBargeCount,"last_barge_peak":$lastBargePeak,"last_barge_echo":$lastBargeEcho,"last_barge_confirm_ms":$lastBargeConfirmMs,"last_stop_ms":$lastStopMs,"aec_desc":${org.json.JSONObject.quote(profile.desc)}}"""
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
        suppressOutput()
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
            val frameMeta = AudioFrameMetadata()
            var frameSequence = 0L
            var nextPcmSample = 0L
            var framesSinceLog = 0
            var peakSinceLog = 0
            var rawMaxSinceLog = 0
            var silentRuns = 0
            // P4.11 本地双讲检测状态
            var bargeRunMs = 0
            var bargeRunPeak = 0
            var echoSeeded = false
            val frameMs = FRAME_MS
            while (running) {
                val n = try {
                    rec.read(buf, 0, frameBytes)
                } catch (e: Exception) {
                    -1
                }
                if (n <= 0) continue
                val frameAt = SystemClock.elapsedRealtime()
                if (firstFrameAtElapsed == 0L) firstFrameAtElapsed = frameAt
                lastFrameAtElapsed = frameAt
                // 每秒输出一次采集峰值：用于判断「麦克风是否真的有声音」，
                // 0 表示硬件/隐私开关层面就是静音，非 0 但服务端不响应则是格式或灵敏度问题。
                val rawPeak = updateInputLevel(buf, n)
                lastRawPeak = rawPeak
                frameSequence++
                lastCapturedFrameSequence = frameSequence
                frameMeta.captureGeneration = captureGeneration
                frameMeta.frameSequence = frameSequence
                frameMeta.capturedAtMonoMs = frameAt
                frameMeta.pcmStartSample = nextPcmSample
                frameMeta.sampleCount = n / 2
                frameMeta.source = "realtime"
                frameMeta.rawPeak = rawPeak
                frameMeta.playing = isPlaying && !outputMuted
                frameMeta.buffered = buffered
                frameMeta.gated = false
                frameMeta.queued = false
                frameMeta.webSocketAccepted = false
                frameMeta.dropReason = ""
                nextPcmSample += n / 2
                // 先记录增益前原始帧；拷贝避免后续原地 AGC 修改。
                try {
                    onRawFrame?.invoke(buf.copyOf(n), n, frameMeta)
                } catch (_: Exception) {
                }
                if (rawPeak > peakHold) peakHold = rawPeak
                // P5.2 修复7：n 是字节数，16 位采样计数应为 n/2（此前削波率被低估一半）
                captureSamples += n / 2L

                // ---- 播放期间本地双讲（用户插话）检测：播放参考回声估计 + 自适应基线 + 冷却 ----
                val playingNow = isPlaying && !outputMuted
                val nowElapsed = SystemClock.elapsedRealtime()
                if (playingNow && localBargeIn) {
                    if (!echoSeeded) {
                        // 真机实测：vivo 麦克风 raw 峰值约 300~1600，回声底噪约 100~400，
                        // 因此阈值必须基于 raw 电平而不是 0.12 满量程（≈3932 会永远触发不了）
                        echoBaseline = maxOf(rawPeak, 60)
                        echoSeeded = true
                    }
                    val thresholdPeak = (bargeInThreshold * 32767f).toInt().coerceAtLeast(350)
                    // 麦克风帧历史（供延迟校准）
                    val mslot = (micRingN % micMsRing.size).toInt()
                    micMsRing[mslot] = nowElapsed
                    micPeakRing[mslot] = rawPeak
                    micRingN++
                    // 延迟校准：播放开始后每 500ms 包络互相关一次，成功即锁定到本次播放结束
                    if (!echoCalibrated && nowElapsed - lastEchoCalAt > 500 && micRingN > 60) {
                        lastEchoCalAt = nowElapsed
                        echoCalibrated = calibrateEchoDelay()
                    }
                    // Phase 9.4 播放参考回声估计：实际已播放 PCM 包络 × 传递系数
                    // 参考包络取延迟 ±2 帧滑动最大（回声拖尾/播放缓存抖动平滑）
                    var refPk = 0
                    for (d in echoDelayMs - 40..echoDelayMs + 40 step 20) {
                        val v = playedPeakAt(nowElapsed - d)
                        if (v > refPk) refPk = v
                    }
                    val refPeak = refPk
                    val echoEstPeak = (refPeak * echoTransfer).toInt()
                    lastEchoEst = echoEstPeak
                    lastEchoRef = refPeak
                    // 传递系数学习在下方 NCC 回声帧分支内进行（只学波形确认的回声帧）
                    // 只在播放开始 250ms 后、且不处于冷却期时判定
                    val settled = responseStartedAt > 0 && nowElapsed - responseStartedAt > 250L
                    val cooled = nowElapsed - lastBargeAt > bargeInCooldownMs
                    if (settled && cooled) {
                        // 波形级判别（Phase 9.4 方案C）：与延迟对齐的播放参考做归一化互相关。
                        // 回声与播放波形高相关（>0.4），人声/瞬态不相关——这是区分
                        // 「扬声器自己的大声回声」与「用户插话」的根本依据，
                        // 包络/电平门限在回声尖峰（3~25×估计）面前会失效。
                        val ncc = if (echoCalibrated) nccWithPlayed(buf, n, nowElapsed - echoDelayMs) else 0f
                        lastEchoNcc = ncc
                        if (ncc > 0.4f) {
                            // 回声帧：绝不计为插话；用于基线与传递系数学习
                            bargeRunMs = 0
                            bargeRunPeak = 0
                            echoBaseline = ((echoBaseline * 0.85f) + (rawPeak * 0.15f)).toInt()
                            if (echoBaseline < 8) echoBaseline = 8
                            if (refPeak > 300 && rawPeak > 40) {
                                val instEcho = rawPeak.toFloat() / refPeak
                                if (instEcho in 0.03f..1.5f) echoTransfer += (instEcho - echoTransfer) * 0.02f
                            }
                        } else {
                            val echoGate = maxOf(
                                (echoBaseline * bargeInEchoMargin).toInt(),
                                echoBaseline + 300,
                                echoEstPeak + echoEstPeak * 4 / 5,
                                thresholdPeak,
                                // 延迟校准完成前提高门限：开播瞬间的扬声器启动瞬态/咔哒声
                                // 与回声包络不相关，est 无法覆盖，先按 2× 人声门限放行
                                if (echoCalibrated) 0 else thresholdPeak,
                            )
                            if (rawPeak > echoGate) {
                                bargeRunMs += frameMs
                                if (rawPeak > bargeRunPeak) bargeRunPeak = rawPeak
                            } else {
                                bargeRunMs = 0
                                bargeRunPeak = 0
                                // 基线分级更新：正常回声快跟踪、偏高帧极慢上推、疑似人声不学
                                updateEchoBaseline(rawPeak, echoEstPeak, thresholdPeak)
                            }
                            if (bargeRunMs >= bargeInConfirmMs) {
                                lastBargeAt = nowElapsed
                                localBargeCount++
                                lastBargePeak = bargeRunPeak
                                lastBargeEcho = echoBaseline
                                lastBargeConfirmMs = bargeRunMs.toInt()
                                bargeRunMs = 0
                                bargeRunPeak = 0
                                Log.i(
                                    TAG,
                                    "BARGE_LOCAL peak=$lastBargePeak echo=$lastBargeEcho confirm_ms=$lastBargeConfirmMs est=$echoEstPeak ref=$refPeak ncc=$ncc",
                                )
                                try {
                                    onLocalBargeIn?.invoke(lastBargePeak, lastBargeEcho)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    } else {
                        // 刚开播/冷却中：用采集峰值平滑更新回声基线
                        echoBaseline = ((echoBaseline * 0.8f) + (rawPeak * 0.2f)).toInt()
                        bargeRunMs = 0
                        bargeRunPeak = 0
                    }
                } else {
                    bargeRunMs = 0
                    bargeRunPeak = 0
                    lastEchoEst = 0
                    lastEchoRef = 0
                    if (!playingNow) {
                        // Phase 9.4：播放结束的瞬间把 AGC 增益重置——冻结期高达 24x 的增益
                        // 若继续作用，会把回声尾部/环境噪声放大 24 倍上传，诱发云端 VAD 误触发
                        if (echoSeeded) {
                            softwareAgc.reset()
                        }
                        echoSeeded = false
                        echoCalibrated = false
                        micRingN = 0L
                    }
                }
                // 同一 JVM/Android 实现：播放期旁路；安全策略逐采样限峰，禁止依赖最终硬截断。
                val agcStats = softwareAgc.process(buf, n, playbackActive = playingNow)
                captureGain = agcStats.gain
                lastGain = agcStats.gain
                clippedSamples += agcStats.hardClippedSamples
                agcProtectedSamples += agcStats.peakProtectedSamples
                agcSoftLimitedSamples += agcStats.softLimitedSamples
                agcProcessNanosTotal += agcStats.processNanos
                agcProcessNanosMax = maxOf(agcProcessNanosMax, agcStats.processNanos)
                frameMeta.gain = agcStats.gain
                frameMeta.processedPeak = agcStats.outputPeak
                frameMeta.processNanos = agcStats.processNanos
                rawMaxSinceLog = maxOf(rawMaxSinceLog, rawPeak)
                peakSinceLog = maxOf(peakSinceLog, agcStats.outputPeak)
                framesSinceLog++
                if (framesSinceLog >= 1000 / FRAME_MS) {
                    Log.i(TAG, "MIC_PEAK raw=$rawPeak rawmax=$rawMaxSinceLog gain=${"%.1f".format(agcStats.gain)} out=$peakSinceLog echo=$echoBaseline eest=$lastEchoEst ref=$lastEchoRef edelay=$echoDelayMs ncc=${"%.2f".format(lastEchoNcc)} playing=$playingNow barge=$localBargeCount profile=${profile.id} agc=${agcMode.id} protected=$agcProtectedSamples max_us=${agcProcessNanosMax / 1000}")
                    if (peakSinceLog < 120) {
                        silentRuns++
                        if (silentRuns == 3) Log.w(TAG, "MIC_SILENT 连续 3 秒几乎无输入")
                    } else {
                        silentRuns = 0
                    }
                    framesSinceLog = 0
                    peakSinceLog = 0
                    rawMaxSinceLog = 0
                }
                // 本地关闭口令检测与云端上行门控完全独立：stable 播放期只喂 KWS，不上传。
                onMicFrame?.invoke(buf, n)
                val playbackBlocked = shouldBlockPlaybackUplink(halfDuplex, isPlaying)
                recordPlaybackGate(SystemClock.elapsedRealtime())
                val allowed = (uploading || buffered) && !playbackBlocked
                frameMeta.gated = !allowed
                if (allowed) {
                    frameMeta.queued = onInput?.invoke(buf, n, frameMeta) == true
                } else {
                    frameMeta.dropReason = if (playbackBlocked) "playback_gate" else "upload_gate"
                }
                // proc 始终对应同序号 raw；queued/ws_accepted 只描述后续阶段，不改变 proc 语义。
                try {
                    onProcessedFrame?.invoke(buf, n, frameMeta)
                } catch (_: Exception) {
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
                var openingNewPlay = false
                synchronized(queueLock) {
                    if (queue.isEmpty()) {
                        try {
                            queueLock.wait(120)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                        if (!running) return@Thread
                    }
                    if (queue.isNotEmpty()) {
                        chunk = queue.removeFirst()
                        openingNewPlay = !isPlaying
                    }
                }
                if (openingNewPlay) {
                    playbackGateOpenReason = "stream_first_chunk_queued"
                    playbackGateTransitions++
                    playbackLastGateCloseReason = ""
                    playbackLastGateCloseAtMs = 0L
                    playbackLastGateOpenAtMs = 0L
                    playbackLastGateOpenReason = ""
                }
                val data = chunk
                if (data == null) {
                    // 视觉音量可以缓慢回落，但半双工上行只能由实际播放头位置门控。
                    // 旧逻辑用 level 衰减兼作播放状态，最坏会在可听播放结束后再阻塞上行约两秒。
                    level *= 0.8f
                    if (level < 0.02f) level = 0f
                    val remainingMs = playbackWriteClock.remainingMs(trk.playbackHeadPosition, SystemClock.elapsedRealtime())
                    if (remainingMs <= 0L) {
                        val wasPlaying = isPlaying
                        isPlaying = false
                        if (wasPlaying) {
                            try {
                                onPlayEnd?.invoke(SystemClock.elapsedRealtime())
                            } catch (_: Exception) {
                            }
                        }
                    }
                    continue
                }
                if (outputMuted) {
                    staleDropped++
                    continue
                }
                val epoch = outputEpoch
                val wasPlaying = isPlaying
                val requestBytes = data.size
                try {
                    if (outputGain != 1f) applyGain(data, data.size, outputGain)
                    // 记录整片写入及实际播放头；partial-write由独立切片测试覆盖，不把它当作旧缺陷证据。
                    val wrote = synchronized(playbackWriteClock) {
                        val nowMs = SystemClock.elapsedRealtime()
                        playbackWriteClock.onWriteStarted(nowMs, trk.playbackHeadPosition)
                        val count = trk.write(data, 0, requestBytes)
                        if (count > 0) {
                            writtenBytes += count
                            playbackWriteClock.onWritten(count)
                            playbackWrittenFrames = writtenBytes / 2
                            playbackHeadPosition = trk.playbackHeadPosition.toLong()
                            playbackAccumulatedWriteBytes += count
                            if (playbackLastWriteAtMs == 0L) playbackFirstWriteAtMs = nowMs
                            playbackLastWriteAtMs = nowMs
                            playbackLastWriteBytes = count
                            playbackNaturalEndAtMs = nowMs + remainingPlaybackMs(
                                playbackWriteClock.currentGenerationBytes(), trk.playbackHeadPosition).toInt()
                            val timestamp = AudioTimestamp()
                            if (trk.getTimestamp(timestamp)) {
                                playbackTimestampFrame = timestamp.framePosition
                                playbackTimestampNanoTime = timestamp.nanoTime
                            }
                        }
                        count
                    }
                    if (wrote > 0) {
                        try {
                            onPlayedFrame?.invoke(data, wrote)
                        } catch (_: Exception) {
                        }
                    }
                    if (epoch != outputEpoch || outputMuted) {
                        // 写入期间被打断：这一帧可能仍被播放，但不再计入播放状态
                        staleDropped++
                        continue
                    }
                    if (wasPlaying) {
                        val playAt = SystemClock.elapsedRealtime()
                        playbackLastGateCloseAtMs = playAt
                        playbackLastGateCloseReason = playbackGateOpenReason
                        playbackGateOpenReason = "stopped"
                        playbackNaturalEndAtMs = playAt
                        playbackHeadPosition = trk.playbackHeadPosition.toLong()
                        val timestamp = AudioTimestamp()
                        if (trk.getTimestamp(timestamp)) {
                            playbackTimestampFrame = timestamp.framePosition
                            playbackTimestampNanoTime = timestamp.nanoTime
                        }
                    }
                    if (!wasPlaying) {
                        val now = SystemClock.elapsedRealtime()
                        try {
                            onPlayStart?.invoke(now)
                        } catch (_: Exception) {
                        }
                    }
                    if (playbackHeadPending && trk.playbackHeadPosition > 0) {
                        playbackHeadPending = false
                        try {
                            onPlaybackHead?.invoke(SystemClock.elapsedRealtime())
                        } catch (_: Exception) {
                        }
                    }
                    isPlaying = true
                    updateLevel(data)
                    // Phase 9.4：播放参考包络（20ms 帧峰值，post outputGain，供回声估计/延迟校准）
                    run {
                        var off = 0
                        val frameSamples = SAMPLE_RATE_OUT / (1000 / FRAME_MS)
                        while (off + 1 < data.size) {
                            val seg = minOf(frameSamples * 2, data.size - off)
                            var p = 0
                            var i = off
                            while (i + 1 < off + seg) {
                                val s = ((data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8)).toShort().toInt()
                                val a = if (s < 0) -s else s
                                if (a > p) p = a
                                i += 2
                            }
                            playedAcc += seg / 2
                            if (p > playedPeak) playedPeak = p
                            if (playedAcc >= frameSamples) {
                                pushPlayFrame(SystemClock.elapsedRealtime(), playedPeak)
                                playedAcc -= frameSamples
                                playedPeak = 0
                            }
                            off += seg
                        }
                        // 波形参考：24k→16k（每 3 采样保留前 2），320 采样成帧入环（供 NCC 判别）
                        var i = 0
                        while (i + 1 < data.size) {
                            val s = ((data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8)).toShort()
                            decimIdx++
                            if (decimIdx % 3 != 0L) {
                                val slot = ((playFrmN % PLAY_FRM) * 320).toInt() + decimBufPos
                                playFrmPcm[slot] = s
                                decimBufPos++
                                if (decimBufPos >= 320) {
                                    // 帧定稿必须加锁：读者在 playLock 内读 playFrmN/playFrmMs，
                                    // 无锁时可能先看到 playFrmN++ 而时间戳尚未写入（读到 t=0 直接放弃 NCC）
                                    synchronized(playLock) {
                                        playFrmMs[(playFrmN % PLAY_FRM).toInt()] = SystemClock.elapsedRealtime()
                                        playFrmN++
                                    }
                                    decimBufPos = 0
                                }
                            }
                            i += 2
                        }
                    }
                    playbackGateOpenReason = if (wrote > 0) "pcm_written_and_head_or_natural_tail"
                    else "chunk_waiting_audio_track"
                } catch (e: Exception) {
                    Log.w(TAG, "TRACK_WRITE_FAIL ${e.javaClass.simpleName}", e)
                }
            }
        }, "deskpet-player").apply { isDaemon = true; start() }
    }

    private fun recordPlaybackGate(capturedMonoMs: Long) {
        val trk = track
        if (trk != null) {
            playbackHeadPosition = trk.playbackHeadPosition.toLong()
            val timestamp = AudioTimestamp()
            if (trk.getTimestamp(timestamp)) {
                playbackTimestampFrame = timestamp.framePosition
                playbackTimestampNanoTime = timestamp.nanoTime
            }
        }
        if (!isPlaying) {
            if (playbackGateOpenReason != "stopped") {
                playbackLastGateOpenAtMs = capturedMonoMs
                playbackLastGateOpenReason = playbackGateOpenReason
            }
            playbackGateOpenReason = "stopped"
            return
        }
        if (playbackLastGateOpenReason.isEmpty()) {
            playbackLastGateOpenReason = "observed_playing_while_capture"
            playbackLastGateOpenAtMs = capturedMonoMs
        }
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

    // ---- Phase 9.4 播放参考回声估计辅助 ----

    /** 最近一次回声估计值（诊断日志用）：est=refPeak×echoTransfer，ref=播放包络峰值。 */
    @Volatile var lastEchoEst: Int = 0
        private set
    @Volatile var lastEchoRef: Int = 0
        private set
    /** 最近一次麦克帧 vs 播放参考的归一化互相关（回声≈>0.4，人声≈<0.2）。 */
    @Volatile var lastEchoNcc: Float = 0f
        private set

    /**
     * 当前麦克帧与 atMs 时刻播放帧的归一化互相关（±2 帧搜索取最大）。
     * 回声与播放波形高相关；用户人声/环境瞬态不相关。返回 0 表示无参考。
     */
    fun hasPlaybackReference(): Boolean = playFrmN >= 30

    /** stable 关闭口令只在候选时做多延迟波形比对，不改变半双工或插话策略。 */
    fun playbackEchoNcc(buf: ByteArray, nBytes: Int): Float {
        if (outputMuted || playFrmN < 30) return -1f
        val nowElapsed = SystemClock.elapsedRealtime()
        var best = 0f
        // vivo 外放→麦克风的声学路径通常在百毫秒级；逐 20ms 搜索避免依赖包络校准是否成功。
        for (lagMs in 0L..240L step 20L) {
            val ncc = nccWithPlayed(buf, nBytes, nowElapsed - lagMs)
            if (ncc > best) best = ncc
        }
        return best
    }

    private fun nccWithPlayed(buf: ByteArray, nBytes: Int, atMs: Long): Float {
        val mLen = minOf(nBytes / 2, 320)
        if (mLen < 160) return 0f
        val mic = ShortArray(mLen)
        var mi = 0.0
        var i = 0
        while (i + 1 < mLen * 2) {
            val s = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort()
            mic[i / 2] = s
            mi += s
            i += 2
        }
        mi /= mLen
        synchronized(playLock) {
            var idx = playFrmN - 1
            val floor = maxOf(0L, playFrmN - PLAY_FRM)
            var base = -1L
            while (idx >= floor) {
                val slot = (idx % PLAY_FRM).toInt()
                val t = playFrmMs[slot]
                if (t <= 0L) return 0f
                if (t <= atMs) {
                    base = idx
                    break
                }
                idx--
            }
            if (base < 0) return 0f
            var best = 0f
            var k = 0
            while (k < 3 && base - k >= floor) {
                val slot = ((base - k) % PLAY_FRM).toInt()
                var ri = 0.0
                var j = 0
                while (j < mLen) {
                    ri += playFrmPcm[slot * 320 + j]
                    j++
                }
                ri /= mLen
                var cov = 0.0; var vx = 0.0; var vy = 0.0
                j = 0
                while (j < mLen) {
                    val a = mic[j] - mi
                    val b = playFrmPcm[slot * 320 + j] - ri
                    cov += a * b; vx += a * a; vy += b * b
                    j++
                }
                if (vx > 0 && vy > 0) {
                    val c = (cov / sqrt(vx * vy)).toFloat()
                    if (c > best) best = c
                }
                k++
            }
            return best
        }
    }

    private fun pushPlayFrame(ms: Long, peak: Int) {
        synchronized(playLock) {
            val slot = (playRingN % playMsRing.size).toInt()
            playMsRing[slot] = ms
            playPeakRing[slot] = peak
            playRingN++
        }
    }

    /** 取不晚于 atMs 的最接近播放帧峰值（0=无参考）。 */
    private fun playedPeakAt(atMs: Long): Int {
        synchronized(playLock) {
            var i = playRingN - 1
            val floor = maxOf(0L, playRingN - playMsRing.size)
            while (i >= floor) {
                val slot = (i % playMsRing.size).toInt()
                val t = playMsRing[slot]
                if (t <= 0L) return 0
                if (t <= atMs) return playPeakRing[slot]
                i--
            }
        }
        return 0
    }

    /** 回声基线分级更新：正常回声快跟踪（0.85/0.15）、偏高帧极慢上推（0.98/0.02）、疑似人声不学。 */
    private fun updateEchoBaseline(rawPeak: Int, echoEstPeak: Int, thresholdPeak: Int) {
        echoBaseline = when {
            rawPeak <= maxOf(echoEstPeak * 2, thresholdPeak / 2) ->
                ((echoBaseline * 0.85f) + (rawPeak * 0.15f)).toInt()
            rawPeak <= thresholdPeak * 2 ->
                ((echoBaseline * 0.98f) + (rawPeak * 0.02f)).toInt()
            else -> echoBaseline
        }
        if (echoBaseline < 8) echoBaseline = 8
    }

    /**
     * 播放→麦克风回声延迟校准：最近 ≤120 个麦克风帧的包络与播放包络做互相关。
     * 搜索限 40..240ms（物理合理：AudioTrack 缓存 + 扬声器→麦克风路径；
     * 包络自相关在语音上有周期性歧义，曾误选 400ms 导致 est/NCC 同时失效），
     * 多个延迟相关接近时取最早者。corr>0.35 才算成功。
     */
    private fun calibrateEchoDelay(): Boolean {
        val win = minOf(120, micRingN.toInt())
        if (win < 60) return false
        var bestDelay = echoDelayMs
        var bestCorr = 0.0
        var delay = 40
        while (delay <= 240) {
            var n = 0
            var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
            var k = 0
            while (k < win) {
                val idx = micRingN - 1 - k
                val slot = (idx % micMsRing.size).toInt()
                val t = micMsRing[slot]
                val mx = micPeakRing[slot]
                k++
                if (t <= 0L) continue
                val py = playedPeakAt(t - delay)
                if (py <= 0) continue
                val x = mx.toDouble(); val y = py.toDouble()
                sx += x; sy += y; sxx += x * x; syy += y * y; sxy += x * y
                n++
            }
            if (n >= 40) {
                val cov = sxy - sx * sy / n
                val vx = sxx - sx * sx / n
                val vy = syy - sy * sy / n
                if (vx > 0 && vy > 0) {
                    val corr = cov / sqrt(vx * vy)
                    // 相关接近最优（差<0.06）时取更早的延迟，消除包络周期歧义
                    if (corr > bestCorr + 0.06 || (corr > 0.35 && corr > bestCorr - 0.06 && delay < bestDelay)) {
                        bestCorr = corr; bestDelay = delay
                    }
                }
            }
            delay += 10
        }
        if (bestCorr > 0.35) {
            echoDelayMs = bestDelay
            Log.i(TAG, "ECHO_CAL delay_ms=$echoDelayMs corr=${"%.2f".format(bestCorr)} transfer=${"%.2f".format(echoTransfer)}")
            return true
        }
        return false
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
        val trk = track
        val remainingMs = if (trk == null) 0L else {
            playbackWriteClock.remainingMs(trk.playbackHeadPosition, SystemClock.elapsedRealtime())
        }
        isPlaying = playbackActiveAfterVisualLevel(isPlaying, remainingMs, level)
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
