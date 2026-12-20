package com.deskpet.eyes.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.engine.VoiceVisualState

/**
 * 一次语音对话会话的编排层：状态机 + 云连接 + 音频 + 眼睛联动 + 本地记录。
 *
 * 状态：IDLE / CONNECTING / LISTENING / THINKING / SPEAKING / ERROR
 * 全流程只在用户双击后建立连接，结束时释放麦克风、扬声器与网络。
 */
class VoiceSession(
    private val ctx: Context,
    private val engine: EyeEngine,
) {

    enum class State { IDLE, CONNECTING, LISTENING, THINKING, SPEAKING, ERROR }

    var state = State.IDLE
        private set

    var onStateChanged: ((State) -> Unit)? = null
    /** 需要提示用户的一行文本（Toast），例如未配置 Key、网络断开。 */
    var onNotice: ((String) -> Unit)? = null

    val isActive: Boolean
        get() = state != State.IDLE

    private val main = Handler(Looper.getMainLooper())
    private val audio = AudioEngine(ctx)
    private val store = ChatStore(ctx)

    @Volatile private var settings = VoiceSettings()
    @Volatile private var provider: RealtimeProvider? = null
    private var providerFactory: (() -> RealtimeProvider)? = null
    @Volatile private var generation = 0
    @Volatile private var closing = false

    private var sessionId = -1L
    private var connectStartedAt = 0L
    private var connectedAt = 0L
    private var uplinkBytes = 0L
    private var downlinkBytes = 0L
    private var turns = 0
    private var lastActivity = 0L
    private var usageJson: String? = null
    private var tokenIn = 0
    private var tokenOut = 0
    private var tokenTotal = 0
    private var tokenSeen = false
    private var retried = false
    private var assistantBuf = StringBuilder()

    // ---- Phase 2.1：每轮延迟统计（全部为 SystemClock 实测值） ----
    private var tSpeechStopped = 0L
    private var tFirstAudio = 0L
    private var tPlayStart = 0L
    private var latFirstAudio = ArrayList<Long>()   // 用户说完 → 首个音频包到达
    private var latPlay = ArrayList<Long>()         // 用户说完 → 实际开始播放
    private var latTurn = ArrayList<Long>()         // 用户说完 → 本轮结束
    private var latBarge = ArrayList<Long>()        // 打断 → 本地停止播放
    private var bargeRequestAt = 0L

    private val idleCheck = object : Runnable {
        override fun run() {
            if (state == State.IDLE) return
            val limit = settings.idleTimeoutSec.coerceIn(10, 600) * 1000L
            if (SystemClock.elapsedRealtime() - lastActivity > limit) {
                Log.i(TAG, "IDLE_TIMEOUT ${settings.idleTimeoutSec}s")
                stop("idle_timeout")
                onNotice?.invoke("安静了一会儿，先断开啦")
            } else {
                main.postDelayed(this, 1000)
            }
        }
    }

    private val levelTick = object : Runnable {
        override fun run() {
            if (state != State.SPEAKING) {
                engine.setVoiceLevel(0f)
                return
            }
            engine.setVoiceLevel(audio.level)
            main.postDelayed(this, 90)
        }
    }

    fun toggle(): Boolean =
        if (state == State.IDLE) start() else { stop("user"); true }

    fun start(): Boolean {
        if (state != State.IDLE) return false
        settings = VoiceStore(ctx).load()
        if (!settings.isConfigured()) {
            onNotice?.invoke("还没有填 API Key，长按左下角设置一下")
            return false
        }
        return startWith({ QwenOmniProvider() }, settings.model)
    }

    /** Debug 专用：本地 Mock 供应商跑完整链路，零付费回归（无 API Key 也可用）。 */
    fun startMock(): Boolean {
        if (state != State.IDLE) return false
        settings = VoiceStore(ctx).load()
        return startWith({ MockRealtimeProvider() }, "mock-provider")
    }

    private fun startWith(factory: () -> RealtimeProvider, modelLabel: String): Boolean {
        providerFactory = factory
        if (!audio.start()) {
            onNotice?.invoke("麦克风初始化失败")
            return false
        }
        // 回声策略：系统没有 AEC 时自动退化为半双工，避免机器人自问自答
        audio.halfDuplex = settings.halfDuplex || !audio.aecEnabled
        Log.i(TAG, "ECHO halfDuplex=${audio.halfDuplex} aec=${audio.aecEnabled}")
        audio.onInput = { buf, len ->
            val p = provider
            if (p != null) {
                uplinkBytes += len
                p.sendAudio(buf, len)
            }
        }

        sessionId = store.startSession(modelLabel)
        connectStartedAt = SystemClock.elapsedRealtime()
        connectedAt = 0L
        uplinkBytes = 0
        downlinkBytes = 0
        turns = 0
        usageJson = null
        tokenIn = 0
        tokenOut = 0
        tokenTotal = 0
        tokenSeen = false
        retried = false
        closing = false
        assistantBuf = StringBuilder()
        lastActivity = connectStartedAt

        setState(State.CONNECTING)
        connect()
        main.removeCallbacks(idleCheck)
        main.postDelayed(idleCheck, 1000)
        Log.i(TAG, "SESSION_START model=$modelLabel ws=${settings.webSocketUrl().substringBefore("?")}")
        return true
    }

    fun stop(reason: String = "user") {
        if (state == State.IDLE) return
        closing = true
        generation++
        main.removeCallbacks(idleCheck)
        main.removeCallbacks(levelTick)

        audio.setUploading(false)
        audio.interruptPlayback()
        try {
            provider?.close()
        } catch (_: Exception) {
        }
        provider = null
        audio.stop()

        val now = SystemClock.elapsedRealtime()
        val connectMs = if (connectedAt > 0L) now - connectedAt else 0L
        store.endSession(
            sessionId,
            connectMs,
            turns,
            uplinkBytes / 32,   // 16kHz * 16bit = 32000 B/s
            downlinkBytes / 48, // 24kHz * 16bit = 48000 B/s
            tokenSummary(),
            usageJson,
            "UNKNOWN",          // 官方未在本阶段文档给出音频单价，费用不可可靠计算
            reason,
        )
        Log.i(TAG, "SESSION_STOP reason=$reason connectMs=$connectMs turns=$turns up=${uplinkBytes / 32}ms down=${downlinkBytes / 48}ms")
        // 会话结束后把计数清零，避免调试查询读到上一次会话的残留数据
        sessionId = -1L
        connectedAt = 0L
        uplinkBytes = 0
        downlinkBytes = 0
        turns = 0
        setState(State.IDLE)
    }

    /** 调试 / 自动化读取当前会话指标。 */
    fun stateJson(): String =
        """{"state":"${state.name}","aec":${audio.aecEnabled},"ns":${audio.nsEnabled},"half_duplex":${audio.halfDuplex},"playing":${audio.isPlaying},"uplink_ms":${uplinkBytes / 32},"downlink_ms":${downlinkBytes / 48},"turns":$turns}"""

    /**
     * Debug 专用：把本地 WAV / PCM 文件当作麦克风输入注入当前会话，
     * 让自动化测试无需真人说话即可验证「采集→编码→上行→云端→播报」全链路。
     * 仅支持 16bit PCM，其它格式返回 false。
     */
    fun injectAudioFile(path: String): Boolean {
        val p = provider ?: return false
        val file = java.io.File(path).let {
            if (it.isAbsolute) it else java.io.File(ctx.filesDir, it.path)
        }
        if (!file.exists() || !file.canRead()) {
            Log.w(TAG, "INJECT_FILE_MISSING $path")
            return false
        }
        val pcm = PcmLoader.to16kMonoPcm16(file.readBytes()) ?: run {
            Log.w(TAG, "INJECT_FORMAT_UNSUPPORTED $path")
            return false
        }
        Log.i(TAG, "INJECT_START ${file.name} bytes=${pcm.size} ms=${pcm.size / 32}")
        Thread({
            // 注入期间暂停真实麦上传，避免两路 PCM 交织导致 VAD/识别被切断
            audio.setUploading(false)
            var off = 0
            while (off < pcm.size && !closing) {
                val n = minOf(640, pcm.size - off)
                p.sendAudio(pcm.copyOfRange(off, off + n), n)
                uplinkBytes += n
                off += n
                try {
                    Thread.sleep(20)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            Log.i(TAG, "INJECT_DONE bytes=$off")
            main.postDelayed({
                if (!closing && state == State.LISTENING) audio.setUploading(true)
            }, 400)
        }, "deskpet-inject").apply { isDaemon = true; start() }
        return true
    }

    // ---------------- 连接与事件 ----------------

    private fun connect() {
        val p = providerFactory?.invoke() ?: return
        provider = p
        val g = ++generation
        val listener = object : RealtimeProvider.Listener {
            private fun alive() = g == generation && !closing

            override fun onOpen() {
                if (!alive()) return
                Log.i(TAG, "CONNECT_OPEN")
            }

            override fun onReady() {
                if (!alive()) return
                main.post {
                    if (!alive()) return@post
                    connectedAt = SystemClock.elapsedRealtime()
                    lastActivity = connectedAt
                    retried = false
                    audio.setUploading(true)
                    setState(State.LISTENING)
                }
            }

            override fun onSpeechStarted() {
                if (!alive()) return
                main.post {
                    if (!alive()) return@post
                    lastActivity = SystemClock.elapsedRealtime()
                    // 用户打断：立刻停播并清空待播音频，同时取消服务端生成
                    if (state == State.SPEAKING || audio.isPlaying) {
                        bargeRequestAt = SystemClock.elapsedRealtime()
                        audio.interruptPlayback()
                        if (bargeRequestAt > 0) {
                            latBarge.add(SystemClock.elapsedRealtime() - bargeRequestAt)
                            Log.i(TAG, "TURN_BARGE stop_ms=${latBarge.last()}")
                        }
                        p.cancelResponse()
                    }
                    setState(State.LISTENING)
                }
            }

            override fun onSpeechStopped() {
                if (!alive()) return
                main.post {
                    if (!alive()) return@post
                    tSpeechStopped = SystemClock.elapsedRealtime()
                    tFirstAudio = 0L
                    tPlayStart = 0L
                    setState(State.THINKING)
                }
            }

            override fun onUserTranscript(text: String, final: Boolean) {
                if (!alive()) return
                main.post {
                    if (!alive()) return@post
                    lastActivity = SystemClock.elapsedRealtime()
                    if (final) store.addMessage(sessionId, "user", text)
                }
            }

            override fun onResponseStarted() {
                if (!alive()) return
                main.post {
                    if (!alive()) return@post
                    lastActivity = SystemClock.elapsedRealtime()
                    assistantBuf = StringBuilder()
                    setState(State.SPEAKING)
                }
            }

            override fun onAudio(pcm: ByteArray) {
                if (!alive()) return
                downlinkBytes += pcm.size
                val now = SystemClock.elapsedRealtime()
                if (tFirstAudio == 0L) {
                    tFirstAudio = now
                    if (tSpeechStopped > 0) {
                        latFirstAudio.add(now - tSpeechStopped)
                        Log.i(TAG, "TURN_LAT first_audio_ms=${latFirstAudio.last()}")
                    }
                }
                if (tPlayStart == 0L) {
                    tPlayStart = now
                    if (tSpeechStopped > 0) latPlay.add(now - tSpeechStopped)
                }
                audio.play(pcm)
            }

            override fun onAudioDone() {
                if (!alive()) return
                main.post {
                    if (!alive()) return@post
                    if (state == State.SPEAKING) setState(State.LISTENING)
                }
            }

            override fun onAssistantTranscript(text: String, final: Boolean) {
                if (!alive()) return
                main.post {
                    if (!alive()) return@post
                    if (final) {
                        store.addMessage(sessionId, "assistant", text)
                        assistantBuf = StringBuilder()
                    } else {
                        assistantBuf.append(text)
                    }
                }
            }

            override fun onResponseDone(usage: String?) {
                if (!alive()) return
                main.post {
                    if (!alive()) return@post
                    turns++
                    addUsage(usage)
                    lastActivity = SystemClock.elapsedRealtime()
                    if (tSpeechStopped > 0) {
                        latTurn.add(lastActivity - tSpeechStopped)
                        Log.i(TAG, "TURN_DONE turns=$turns turn_ms=${latTurn.last()}")
                    }
                    if (state == State.SPEAKING) setState(State.LISTENING)
                }
            }

            override fun onError(message: String) {
                if (!alive()) return
                Log.e(TAG, "SESSION_ERROR $message")
                main.post {
                    if (!alive()) return@post
                    onNotice?.invoke("出错了：$message")
                    if (state == State.CONNECTING) {
                        setState(State.ERROR)
                        main.postDelayed({ if (!closing) stop("connect_error") }, 1200)
                    }
                }
            }

            override fun onClosed(reason: String) {
                if (!alive()) return
                Log.w(TAG, "SESSION_CLOSED $reason")
                main.post {
                    if (!alive()) return@post
                    audio.setUploading(false)
                    audio.interruptPlayback()
                    if (!retried) {
                        // 网络抖动：自动重连一次
                        retried = true
                        setState(State.CONNECTING)
                        main.postDelayed({
                            if (!closing && state != State.IDLE) connect()
                        }, 900)
                    } else {
                        onNotice?.invoke("连接断开了")
                        setState(State.ERROR)
                        main.postDelayed({ if (!closing) stop("network_error") }, 1000)
                    }
                }
            }
        }
        p.connect(listener, settings)
    }

    // ---------------- 眼睛联动 ----------------

    private fun setState(s: State) {
        if (state == s) return
        state = s
        main.removeCallbacks(levelTick)
        // 视觉联动统一交给引擎的语音状态机（Phase 1.5），这里只切换状态
        when (s) {
            State.IDLE -> {
                engine.setAttention(false)
                engine.setVoiceLevel(0f)
                engine.setVoiceState(VoiceVisualState.NONE)
                Log.i(TAG, "STATE IDLE")
            }

            State.CONNECTING -> {
                engine.setAttention(true)
                engine.setVoiceState(VoiceVisualState.CONNECTING)
                Log.i(TAG, "STATE CONNECTING")
            }

            State.LISTENING -> {
                engine.setAttention(true)
                engine.setVoiceState(VoiceVisualState.LISTENING)
                Log.i(TAG, "STATE LISTENING")
            }

            State.THINKING -> {
                engine.setAttention(true)
                engine.setVoiceState(VoiceVisualState.THINKING)
                Log.i(TAG, "STATE THINKING")
            }

            State.SPEAKING -> {
                engine.setAttention(true)
                engine.setVoiceState(VoiceVisualState.SPEAKING)
                main.postDelayed(levelTick, 90)
                Log.i(TAG, "STATE SPEAKING")
            }

            State.ERROR -> {
                engine.setVoiceLevel(0f)
                engine.setVoiceState(VoiceVisualState.ERROR)
                Log.i(TAG, "STATE ERROR")
            }
        }
        onStateChanged?.invoke(s)
    }

    // ---------------- 用量统计 ----------------

    /** 累加每轮 usage（服务端在 response.done 中返回的 Token 用量）。 */
    private fun addUsage(usage: String?) {
        if (usage.isNullOrBlank()) return
        usageJson = usage
        try {
            val o = org.json.JSONObject(usage)
            tokenSeen = true
            tokenIn += o.optInt("input_tokens", 0)
            tokenOut += o.optInt("output_tokens", 0)
            tokenTotal += o.optInt("total_tokens", 0)
        } catch (e: Exception) {
            Log.w(TAG, "USAGE_PARSE_FAIL")
        }
    }

    /** 可读的 token 统计，取不到返回 UNKNOWN（不编造数字）。 */
    private fun tokenSummary(): String =
        if (!tokenSeen) "UNKNOWN" else """{"input":$tokenIn,"output":$tokenOut,"total":$tokenTotal}"""

    /** Phase 2.1：延迟与用量统计。全部为 SystemClock 实测值，样本为 0 时输出 UNKNOWN。 */
    fun statsJson(): String {
        val sb = StringBuilder(420)
        sb.append('{')
        sb.append("\"state\":\"").append(state.name).append('"')
        sb.append(",\"turns\":").append(turns)
        sb.append(",\"connect_ms\":")
            .append(if (connectedAt > 0 && connectStartedAt > 0) connectedAt - connectStartedAt else -1)
        sb.append(",\"uplink_ms\":").append(uplinkBytes / 32)
        sb.append(",\"downlink_ms\":").append(downlinkBytes / 48)
        sb.append(",\"first_audio\":").append(pct(latFirstAudio))
        sb.append(",\"play\":").append(pct(latPlay))
        sb.append(",\"turn\":").append(pct(latTurn))
        sb.append(",\"barge\":").append(pct(latBarge))
        sb.append(",\"tokens\":").append(tokenSummary())
        sb.append('}')
        return sb.toString()
    }

    private fun pct(v: List<Long>): String {
        if (v.isEmpty()) return "\"UNKNOWN\""
        val s = v.sorted()
        fun q(p: Double) = s[((s.size - 1) * p).toInt().coerceIn(0, s.size - 1)]
        return "{\"n\":${s.size},\"avg\":${s.average().toInt()},\"p50\":${q(0.5)},\"p95\":${q(0.95)},\"max\":${s.last()}}"
    }

    companion object {
        const val TAG = "DeskPetVoice"
    }
}
