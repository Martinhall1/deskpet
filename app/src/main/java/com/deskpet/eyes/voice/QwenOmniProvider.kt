package com.deskpet.eyes.voice

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 阿里云百炼 Qwen-Omni-Realtime（WebSocket）实现。
 *
 * 协议要点见 docs/refs/realtime-ai/qwen-omni-realtime.md：
 * - 握手头 `Authorization: Bearer <API_KEY>`
 * - 连接后服务端先发 session.created，客户端发 session.update 配置，
 *   收到 session.updated 后才开始送音频
 * - 输入 PCM16 / 16k，输出 PCM16 / 24k，音频走 Base64
 * - 服务端 VAD 自动判停与打断，客户端只需在被打断时取消本地播放
 */
class QwenOmniProvider : RealtimeProvider {

    private var ws: WebSocket? = null
    @Volatile private var listener: RealtimeProvider.Listener? = null
    @Volatile private var closedReported = false
    @Volatile private var cancelRequested = false
    /** 主动取消后的宽限期：服务端可能先回 response.done 再回「no active response」错误 */
    @Volatile private var cancelGraceUntil = 0L
    private val responseLifecycle = ResponseLifecycle()
    @Volatile private var connectionGeneration = 0
    @Volatile private var cancelGeneration = 0
    @Volatile private var debug = false
    @Volatile private var firstDeltaLogged = false
    /** 单轮内最多执行的工具调用次数，防止模型循环调用导致重复回答/卡顿。 */
    @Volatile private var toolCallCount = 0
    @Volatile private var lastToolCallAt = 0L
    /** 同一次调用可能同时触发 arguments.done 与 output_item.done，按 call_id 去重避免重复执行/重复回答。 */
    private val handledCallIds = java.util.Collections.synchronizedSet(HashSet<String>())

    /** 用户侧转录：text 是已确认前缀，stash 是未确认尾巴。 */
    private val userBuf = StringBuilder()
    private val lock = Any()

    override fun connect(listener: RealtimeProvider.Listener, settings: VoiceSettings) {
        this.listener = listener
        debug = settings.audioDebug
        closedReported = false
        connectionGeneration++
        responseLifecycle.reset()
        val url = settings.webSocketUrl()
        Log.i(TAG, "WS_CONNECT url=${url.substringBefore("?")} model=${settings.model} region=${settings.region}")
        try {
            val req = Request.Builder()
                .url(url)
                .header("Authorization", "Bearer ${settings.cleanKey}")
                .header("user-agent", "DeskPet/2.0 (Android)")
                .build()
            ws = sharedClient().newWebSocket(req, Socket(this, settings))
        } catch (e: Exception) {
            // Key 含非法字符等异常：上报错误而不是让进程崩溃
            Log.e(TAG, "WS_CONNECT_FAIL ${e.javaClass.simpleName}: ${e.message}")
            listener?.onError(e.message ?: "connect_failed")
            closedReported = true
        }
    }

    override fun sendAudio(pcm: ByteArray, len: Int): Boolean {
        val socket = ws ?: return false
        if (len <= 0) return false
        val b64 = Base64.encodeToString(pcm, 0, len, Base64.NO_WRAP)
        // Phase 9.1：返回本地发送队列是否接受；云端是否实际接收无法从本地确认
        return socket.send("""{"type":"input_audio_buffer.append","audio":"$b64"}""")
    }

    override fun cancelResponse() = cancelResponse("unspecified")

    override fun cancelResponse(reason: String) {
        if (cancelRequested && SystemClock.elapsedRealtime() < cancelGraceUntil) {
            Log.i(TAG, "CANCEL_SKIP duplicate reason=$reason")
            diagnostic("RESPONSE_CANCEL_SKIP", JSONObject().put("reason", reason).put("duplicate", true))
            return
        }
        cancelGeneration++
        responseLifecycle.cancelPendingResponse()
        // 服务端已无进行中的回答时不发送 cancel（否则返回 invalid_value 错误）
        if (!responseLifecycle.isActive) {
            Log.i(TAG, "CANCEL_SKIP active=false reason=$reason")
            diagnostic("RESPONSE_CANCEL_SKIP", JSONObject().put("reason", reason))
            return
        }
        cancelRequested = true
        cancelGraceUntil = SystemClock.elapsedRealtime() + 3000L
        val ok = try {
            ws?.send("""{"type":"response.cancel"}""") ?: false
        } catch (_: Exception) {
            false
        }
        Log.i(TAG, "CANCEL_SENT ok=$ok active=${responseLifecycle.isActive} reason=$reason")
        diagnostic("RESPONSE_CANCEL", JSONObject().put("ok", ok).put("reason", reason))
    }

    override fun close() {
        try {
            ws?.close(1000, "bye")
        } catch (_: Exception) {
        }
        ws = null
        try {
            toolExec.shutdown()
        } catch (_: Exception) {
        }
        reportClosed("client_close")
    }

    private fun reportClosed(reason: String) {
        if (closedReported) return
        closedReported = true
        listener?.onClosed(reason)
    }

    // ---------------- 事件分发 ----------------

    private inner class Socket(
        private val provider: QwenOmniProvider,
        private val settings: VoiceSettings,
    ) : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            Log.i(TAG, "WS_OPEN")
            toolCallCount = 0
            lastToolCallAt = 0L
            handledCallIds.clear()
            listener?.onOpen()
            val family = VoiceModels.familyOf(settings.model)
            val voice = VoiceModels.normalizeVoice(settings.model, settings.voice)
            val profile = com.deskpet.eyes.voice.AudioProfile.from(settings.audioProfile)
            val session = JSONObject().apply {
                put("modalities", org.json.JSONArray().put("text").put("audio"))
                put("voice", voice)
                put("instructions", settings.systemPrompt)
                if (family == RealtimeFamily.AUDIO_REALTIME) {
                    // Qwen-Audio-Realtime 协议：扁平音频格式字段；3.1 支持语言与输出语种配置
                    put("input_audio_format", "pcm")
                    put("output_audio_format", "pcm")
                    if (VoiceModels.supportsLanguage31(settings.model)) {
                        put("input_audio_transcription", JSONObject().put("language", "zh"))
                        put("output_audio", JSONObject().put("language", "zh"))
                    }
                    put("turn_detection", JSONObject().apply {
                        if (VoiceModels.resolveTurnDetectionType(settings.model, settings.turnDetection) == "smart_turn_v2") {
                            // 语义轮次检测：过滤“嗯/啊”等无意义声音与旁人插话，减少误触发与费用
                            put("type", "smart_turn_v2")
                            put("threshold", profile.vadThreshold)
                        } else {
                            put("type", "server_vad")
                            put("threshold", profile.vadThreshold)
                            // P4.11 尾部静音可调（默认 800ms）：避免用户思考停顿时被抢答
                            put("silence_duration_ms", settings.vadSilenceMs)
                        }
                    })
                    // 文档示例未列出 tool_choice，Qwen-Audio 默认自动决定是否调用工具
                    if (settings.toolsEnabled) {
                        put("tools", toolsPayload())
                    }
                } else {
                    // Omni-Realtime 协议：嵌套 audio.format
                    put("audio", JSONObject().apply {
                        put("input", JSONObject().put("format", JSONObject().apply {
                            put("type", "pcm"); put("sample_rate", AudioEngine.SAMPLE_RATE_IN)
                        }))
                        put("output", JSONObject().apply {
                            put("format", JSONObject().apply {
                                put("type", "pcm"); put("sample_rate", AudioEngine.SAMPLE_RATE_OUT)
                            })
                            put("voice", voice)
                        })
                    })
                    put("input_audio_transcription", JSONObject().put("model", "qwen3-asr-flash-realtime"))
                    put("turn_detection", JSONObject().apply {
                        put("type", "server_vad")
                        // 手机外放/手持场景输入电平偏低，阈值按 profile（默认 0.35）；尾部静音可调（默认 800ms）
                        put("threshold", profile.vadThreshold)
                        put("silence_duration_ms", settings.vadSilenceMs)
                    })
                    // Function Calling：只开放最小表情/动作集合，默认关闭（避免未验证链路与额外延迟）
                    if (settings.toolsEnabled) {
                        put("tools", toolsPayload())
                        put("tool_choice", "auto")
                    }
                }
            }
            Log.i(
                TAG,
                "SESSION_UPDATE model=${settings.model} family=$family voice=$voice turn=${session.optJSONObject("turn_detection")?.optString("type")} " +
                    "vad_threshold=${session.optJSONObject("turn_detection")?.optDouble("threshold")} " +
                    "vad_silence_ms=${session.optJSONObject("turn_detection")?.optInt("silence_duration_ms")} tools=${settings.toolsEnabled}",
            )
            val payload = JSONObject().put("type", "session.update").put("session", session)
            webSocket.send(payload.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (webSocket !== ws) {
                Log.i(TAG, "EVT_STALE_SOCKET_IGNORED")
                return
            }
            try {
                handleEvent(JSONObject(text))
            } catch (e: Exception) {
                Log.w(TAG, "EVT_PARSE_FAIL ${e.javaClass.simpleName} len=${text.length}")
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code ?: -1
            val msg = (t.message ?: t.javaClass.simpleName) + " (http=$code)"
            Log.e(TAG, "WS_FAIL $msg")
            if (webSocket !== ws) {
                Log.i(TAG, "WS_STALE_FAILURE_IGNORED")
                return
            }
            listener?.onError(msg)
            ws = null
            reportClosed("network_error")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Log.i(TAG, "WS_CLOSED code=$code reason=$reason")
            if (webSocket !== ws) {
                Log.i(TAG, "WS_STALE_CLOSED_IGNORED")
                return
            }
            ws = null
            reportClosed("closed:$code")
        }
    }

    /** 工具执行回调（由 VoiceSession 注入本地 ToolExecutor）；为空时直接返回错误给模型。 */
    var toolHandler: ((String, org.json.JSONObject) -> org.json.JSONObject)? = null
    /** 服务器下发的统一业务工具（时间/任务/天气/搜索/记忆），由 VoiceSession 注入；为空时仅本地工具。 */
    @Volatile var extraTools: org.json.JSONArray? = null
    /** 每次工具执行耗时回调（用于延迟统计）。 */
    @Volatile var onToolExec: ((String, Long, Boolean) -> Unit)? = null
    /** Phase 7.1 语义门控：为 true 时向模型提供 stay_quiet 工具（不在和朵朵说话时保持安静）。 */
    @Volatile var semanticGate: Boolean = false

    /** 工具在后台单线程执行（天气/搜索可能联网数秒），避免阻塞 WebSocket 事件线程。 */
    private val toolExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-tool").apply { isDaemon = true }
    }

    /** 长时间会话按需刷新系统指令（只更新 instructions，不重连）。 */
    fun updateInstructions(text: String) {
        val socket = ws ?: return
        try {
            val payload = JSONObject()
                .put("type", "session.update")
                .put("session", JSONObject().put("instructions", text))
            socket.send(payload.toString())
        } catch (e: Exception) {
            Log.w(TAG, "INSTR_UPDATE_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun diagnostic(name: String, data: JSONObject) {
        try {
            listener?.onDiagnostic(name, data)
        } catch (_: Exception) {
        }
    }

    /** 所有 response.create 统一经过生命周期门控；排队请求在 response.done 后发送。 */
    private fun requestResponse(source: String): Boolean {
        if (!responseLifecycle.requestResponse(source)) {
            Log.i(TAG, "RESPONSE_CREATE_DEFER source=$source active=${responseLifecycle.isActive}")
            diagnostic("RESPONSE_CREATE_DEFER", JSONObject().put("source", source).put("active", responseLifecycle.isActive))
            return true
        }
        return sendResponseCreate(source)
    }

    private fun sendResponseCreate(source: String): Boolean {
        val ok = try {
            ws?.send(JSONObject().put("type", "response.create").toString()) ?: false
        } catch (_: Exception) {
            false
        }
        if (!ok) responseLifecycle.responseCreateFailed(source)
        Log.i(TAG, "RESPONSE_CREATE_SENT source=$source ok=$ok")
        diagnostic("RESPONSE_CREATE_SENT", JSONObject().put("source", source).put("ok", ok))
        return ok
    }

    /**
     * P4.9 把异步结果 / 主动提醒注入当前会话：作为一条文本消息送进去并请求模型回应。
     * 返回 false 表示当前没有可用连接（调用方改走语音播报或留待下次）。
     */
    fun injectNotice(text: String): Boolean {
        val socket = ws ?: return false
        if (text.isBlank()) return false
        return try {
            val payload = JSONObject()
                .put("type", "conversation.item.create")
                .put(
                    "item",
                    JSONObject().put("type", "message").put("role", "user").put(
                        "content",
                        org.json.JSONArray().put(
                            JSONObject().put("type", "input_text").put("text", text),
                        ),
                    ),
                )
            socket.send(payload.toString())
            val accepted = requestResponse("inject_notice")
            Log.i(TAG, "INJECT_NOTICE len=${text.length} accepted=$accepted")
            accepted
        } catch (e: Exception) {
            Log.w(TAG, "INJECT_NOTICE_FAIL ${e.javaClass.simpleName}")
            false
        }
    }

    private fun toolsPayload(): org.json.JSONArray {
        fun fn(name: String, desc: String, params: org.json.JSONObject) = org.json.JSONObject()
            .put("type", "function")
            .put("function", org.json.JSONObject().put("name", name).put("description", desc).put("parameters", params))

        val emotionParams = org.json.JSONObject()
            .put("type", "object")
            .put(
                "properties",
                org.json.JSONObject()
                    .put("emotion", org.json.JSONObject().put("type", "string").put("description", "情绪：neutral/happy/curious/confused/surprised/sad/sleepy/excited/shy/concerned/angry/playful/relaxed/touched"))
                    .put("intensity", org.json.JSONObject().put("type", "number").put("description", "强度 0~1，默认 0.7"))
                    .put("duration_ms", org.json.JSONObject().put("type", "integer").put("description", "持续毫秒 0~8000，0 表示保持")),
            )
            .put("required", org.json.JSONArray().apply { put("emotion") })
        val actionParams = org.json.JSONObject()
            .put("type", "object")
            .put(
                "properties",
                org.json.JSONObject()
                    .put("action", org.json.JSONObject().put("type", "string").put("description", "动作：tilt/happy/listen/hop/paw/sit，使用小写"))
                    .put("duration_ms", org.json.JSONObject().put("type", "integer").put("description", "持续毫秒 300~2000，默认 800")),
            )
            .put("required", org.json.JSONArray().apply { put("action") })
        val arr = org.json.JSONArray()
        if (semanticGate) {
            val quietParams = org.json.JSONObject()
                .put("type", "object")
                .put(
                    "properties",
                    org.json.JSONObject().put(
                        "reason",
                        org.json.JSONObject().put("type", "string")
                            .put("description", "简短原因：family_chat/tv_music/background/not_addressed/self_audio/other"),
                    ),
                )
            arr.put(
                fn(
                    "stay_quiet",
                    "当这句话不是在和朵朵说话时调用（两位家人彼此聊天、电视/视频/音乐/背景人声、只言片语、自言自语）。调用它以后不要输出任何文字或语音。",
                    quietParams,
                )
            )
        }
        arr.put(fn("set_emotion", "根据对话内容选择表情；想表达情绪时调用，一次对话最多调用一次", emotionParams))
            .put(fn("play_action", "播放一次轻微头部/面部动作，可选", actionParams))
        // 服务器统一业务工具：控制数量与 Schema 长度，避免额外上下文 Token 开销
        val extra = extraTools
        if (extra != null) {
            for (i in 0 until extra.length()) {
                val item = extra.optJSONObject(i) ?: continue
                val fnObj = item.optJSONObject("function") ?: continue
                val nm = fnObj.optString("name")
                if (nm.isBlank() || nm == "set_emotion" || nm == "play_action") continue
                arr.put(org.json.JSONObject(item.toString()))
            }
        }
        return arr
    }

    private fun handleFunctionCall(name: String, callId: String, argsText: String) {
        val nowCall = SystemClock.elapsedRealtime()
        if (callId.isNotBlank() && !handledCallIds.add(callId)) {
            Log.i(TAG, "TOOL_DEDUP name=$name call_id=$callId")
            return
        }
        // Phase 7.1：语义门控保持安静——不走通用工具链，立刻取消本轮回答并抑制音频
        if (name == "stay_quiet") {
            val reason = try {
                JSONObject(argsText.ifBlank { "{}" }).optString("reason", "other")
            } catch (_: Exception) {
                "other"
            }
            Log.i(TAG, "STAY_QUIET reason=$reason active=${responseLifecycle.isActive} call_id=$callId")
            // 回传工具结果保持会话记录完整（不再触发 response.create）
            try {
                ws?.send(
                    JSONObject().put("type", "conversation.item.create")
                        .put(
                            "item",
                            JSONObject().put("type", "function_call_output")
                                .put("call_id", callId).put("output", """{"ok":true}"""),
                        ).toString()
                )
            } catch (_: Exception) {
            }
            if (responseLifecycle.isActive) cancelResponse("stay_quiet")
            try {
                listener?.onStayQuiet(reason)
            } catch (_: Exception) {
            }
            return
        }
        // 新一轮用户说话或距离上次调用超过 15 秒，才重置单轮上限，避免模型连续自调用循环
        if (toolCallCount > 0 && nowCall - lastToolCallAt > 15_000L) toolCallCount = 0
        if (handledCallIds.size > 128) handledCallIds.clear()
        if (toolCallCount >= MAX_TOOL_CALLS_PER_TURN) {
            Log.w(TAG, "TOOL_SKIP name=$name reason=limit")
            return
        }
        toolCallCount++
        lastToolCallAt = nowCall
        responseLifecycle.onToolStarted(callId)
        val generation = connectionGeneration
        val toolCancelGeneration = cancelGeneration
        val callAt = SystemClock.elapsedRealtime()
        val args = try {
            if (argsText.isBlank()) org.json.JSONObject() else org.json.JSONObject(argsText)
        } catch (e: Exception) {
            org.json.JSONObject()
        }
        toolExec.execute {
            val result = try {
                toolHandler?.invoke(name, args) ?: org.json.JSONObject().put("ok", false).put("error", "tool_unavailable")
            } catch (e: Exception) {
                org.json.JSONObject().put("ok", false).put("error", e.javaClass.simpleName)
            }
            val execMs = SystemClock.elapsedRealtime() - callAt
            Log.i(TAG, "TOOL_CALL name=$name ok=${result.optBoolean("ok")} exec_ms=$execMs call_id=$callId -> ${result.toString().take(120)}")
            onToolExec?.invoke(name, execMs, result.optBoolean("ok"))
            val source = "tool:$callId"
            if (generation != connectionGeneration || toolCancelGeneration != cancelGeneration) {
                responseLifecycle.onToolFinished(callId, outputSent = false, source = source)
                Log.i(TAG, "TOOL_STALE_IGNORED call_id=$callId")
                return@execute
            }
            val socket = ws
            if (socket == null) {
                responseLifecycle.onToolFinished(callId, outputSent = false, source = source)
                Log.w(TAG, "TOOL_SEND_FAIL socket_unavailable call_id=$callId")
                return@execute
            }
            var sent = false
            try {
                // 回传工具结果；发送成功后才完成工具并合并请求一次续答。
                val payload = org.json.JSONObject()
                    .put("type", "conversation.item.create")
                    .put(
                        "item",
                        org.json.JSONObject().put("type", "function_call_output")
                            .put("call_id", callId).put("output", result.toString()),
                    )
                sent = socket.send(payload.toString())
            } catch (e: Exception) {
                Log.w(TAG, "TOOL_SEND_FAIL ${e.javaClass.simpleName} call_id=$callId")
            }
            val cancelled = toolCancelGeneration != cancelGeneration
            val stale = generation != connectionGeneration || socket !== ws
            val decision = responseLifecycle.onToolFinished(
                callId,
                outputSent = sent && !cancelled && !stale,
                source = source,
            )
            if (!sent) Log.w(TAG, "TOOL_SEND_FAIL queue_rejected call_id=$callId")
            decision.createSource?.let { sendResponseCreate(it) }
            val accepted = decision.accept && sent && !cancelled && !stale
            Log.i(TAG, "TOOL_OUTPUT call_id=$callId accepted=$accepted sent=$sent cancelled=$cancelled stale=$stale total_ms=${SystemClock.elapsedRealtime() - callAt}")
            diagnostic("TOOL_OUTPUT", JSONObject().put("call_id", callId).put("name", name)
                .put("accepted", accepted).put("sent", sent).put("cancelled", cancelled).put("stale", stale)
                .put("total_ms", SystemClock.elapsedRealtime() - callAt))
        }
    }

    private fun handleEvent(o: JSONObject) {        val type = o.optString("type")
        if (debug) Log.d(TAG, "EVT $type")
        when (type) {
            "session.created" -> {
                Log.i(TAG, "SESSION_CREATED")
                // 服务端默认配置已下发，session.update 已在 onOpen 发出
            }

            "session.updated" -> {
                Log.i(TAG, "SESSION_READY")
                listener?.onReady()
            }

            "input_audio_buffer.speech_started" -> {
                // 新的一轮用户说话：重置单轮工具调用配额与去重集合
                toolCallCount = 0
                handledCallIds.clear()
                Log.i(TAG, "SRV_SPEECH_START")
                listener?.onSpeechStarted()
            }

            "input_audio_buffer.speech_stopped" -> {
                Log.i(TAG, "SRV_SPEECH_STOP")
                listener?.onSpeechStopped()
            }

            "conversation.item.input_audio_transcription.delta" -> {
                val text = o.optString("text")
                val stash = o.optString("stash")
                synchronized(lock) {
                    userBuf.append(text)
                    val preview = userBuf.toString() + stash
                    listener?.onUserTranscript(preview, false)
                }
            }

            "conversation.item.input_audio_transcription.completed" -> {
                val text = o.optString("transcript")
                Log.i(TAG, "SRV_USER_ASR len=${text.length}")
                synchronized(lock) { userBuf.setLength(0) }
                if (text.isNotBlank()) listener?.onUserTranscript(text, true)
            }

            "response.created" -> {
                val responseId = o.optJSONObject("response")?.optString("id") ?: ""
                responseLifecycle.onResponseCreated(responseId)
                firstDeltaLogged = false
                Log.i(TAG, "SRV_RESPONSE_CREATED id=$responseId")
                diagnostic("T13_RESPONSE_CREATED", JSONObject().put("response_id", responseId))
                listener?.onResponseStarted()
            }

            "response.audio.delta" -> {
                val delta = o.optString("delta")
                if (delta.isNotEmpty()) {
                    if (!firstDeltaLogged) {
                        firstDeltaLogged = true
                        Log.i(TAG, "SRV_AUDIO_FIRST")
                    }
                    try {
                        listener?.onAudio(Base64.decode(delta, Base64.DEFAULT))
                    } catch (e: Exception) {
                        Log.w(TAG, "AUDIO_DECODE_FAIL")
                    }
                }
            }

            "response.audio.done" -> listener?.onAudioDone()

            // ---- Function Calling（默认关闭；只执行本地白名单工具，不额外调用模型） ----
            "response.function_call_arguments.done", "response.output_item.done" -> {
                val item = o.optJSONObject("item")
                val name = o.optString("name").ifEmpty { item?.optString("name") ?: "" }
                val callId = o.optString("call_id").ifEmpty { item?.optString("call_id") ?: "" }
                val argsText = o.optString("arguments").ifEmpty { item?.optString("arguments") ?: "" }
                val isFunction = item == null || item.optString("type") == "function_call"
                if (name.isNotBlank() && isFunction) handleFunctionCall(name, callId, argsText)
            }

            "response.audio_transcript.delta", "response.text.delta" -> {
                val d = o.optString("delta")
                if (d.isNotEmpty()) listener?.onAssistantTranscript(d, false)
            }

            "response.audio_transcript.done", "response.text.done" -> {
                val t = o.optString("transcript").ifEmpty { o.optString("text") }
                if (t.isNotBlank()) listener?.onAssistantTranscript(t, true)
            }

            "response.done" -> {
                val resp = o.optJSONObject("response")
                val responseId = resp?.optString("id") ?: ""
                val decision = responseLifecycle.onResponseDone(responseId)
                val usageObj = resp?.optJSONObject("usage")
                if (decision.metadataOnly) {
                    // 只补旧response的usage；不改变续答在途状态、计数、播放或新create。
                    listener?.onResponseDone(usageObj?.toString())
                    return
                }
                if (!decision.accept) {
                    Log.i(TAG, "SRV_RESPONSE_DONE_STALE id=$responseId")
                    diagnostic("SRV_RESPONSE_DONE_STALE", JSONObject().put("response_id", responseId))
                    return
                }
                cancelRequested = false
                val status = resp?.optString("status") ?: ""
                val statusDetails = resp?.optJSONObject("status_details")
                Log.i(TAG, "SRV_RESPONSE_DONE id=$responseId status=$status details=${statusDetails?.toString() ?: "{}"}")
                diagnostic("SRV_RESPONSE_DONE", JSONObject().put("response_id", responseId).put("status", status)
                    .put("status_details", statusDetails ?: JSONObject()))
                decision.createSource?.let { sendResponseCreate(it) }
                if (status.equals("failed", ignoreCase = true)) {
                    val detailError = statusDetails?.optJSONObject("error")
                    val detailMessage = detailError?.optString("message").orEmpty()
                        .ifBlank { statusDetails?.optString("reason").orEmpty() }
                        .ifBlank { "response_failed" }
                    listener?.onError(detailMessage)
                }
                // 若模型原生联网搜索生效，记录搜索来源数量与搜索次数（不把来源数当搜索次数）
                try {
                    val searchInfo = resp?.optJSONObject("search_info")
                    val searchResults = searchInfo?.optJSONArray("search_results")
                    val pluginsSearch = usageObj?.optJSONObject("plugins")?.optJSONObject("search")
                    if (searchResults != null || pluginsSearch != null) {
                        Log.i(
                            TAG,
                            "SRV_SEARCH sources=${searchResults?.length() ?: 0} count=${pluginsSearch?.optInt("count", 0) ?: 0} strategy=${pluginsSearch?.optString("strategy", "")}",
                        )
                    }
                } catch (_: Exception) {
                }
                listener?.onResponseDone(usageObj?.toString())
            }

            "error" -> {
                val err = o.optJSONObject("error")
                val msg = err?.optString("message") ?: "unknown_error"
                val code = err?.optString("code") ?: ""
                // 主动取消时服务端会回一条「无可取消回答」的错误，属于预期（可能在 response.done 之后到达）
                val cancelLike = msg.contains("cancel", true) || msg.contains("no active response", true)
                if (cancelLike && (cancelRequested || SystemClock.elapsedRealtime() < cancelGraceUntil)) {
                    Log.i(TAG, "CANCEL_ACK $code")
                    return
                }
                Log.e(TAG, "SERVER_ERROR $code $msg json=${err?.toString() ?: "{}"}")
                diagnostic("SERVER_ERROR", JSONObject().put("code", code).put("message", msg)
                    .put("error", err ?: JSONObject()))
                listener?.onError(msg)
            }

            else -> if (debug) Log.d(TAG, "EVT_IGNORED $type")
        }
    }

    companion object {
        const val TAG = "DeskPetVoice"
        private const val MAX_TOOL_CALLS_PER_TURN = 3
        private var client: OkHttpClient? = null

        /** 复用同一个 OkHttpClient，避免每次会话新建线程池。 */
        private fun sharedClient(): OkHttpClient {
            client?.let { return it }
            val c = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                .build()
            client = c
            return c
        }
    }
}
