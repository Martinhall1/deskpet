package com.deskpet.eyes.voice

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
    @Volatile private var responseActive = false
    @Volatile private var debug = false
    @Volatile private var firstDeltaLogged = false

    /** 用户侧转录：text 是已确认前缀，stash 是未确认尾巴。 */
    private val userBuf = StringBuilder()
    private val lock = Any()

    override fun connect(l: RealtimeProvider.Listener, settings: VoiceSettings) {
        listener = l
        debug = settings.audioDebug
        closedReported = false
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

    override fun sendAudio(pcm: ByteArray, len: Int) {
        val socket = ws ?: return
        if (len <= 0) return
        val b64 = Base64.encodeToString(pcm, 0, len, Base64.NO_WRAP)
        socket.send("""{"type":"input_audio_buffer.append","audio":"$b64"}""")
    }

    override fun cancelResponse() {
        cancelRequested = true
        ws?.send("""{"type":"response.cancel"}""")
    }

    override fun close() {
        try {
            ws?.close(1000, "bye")
        } catch (_: Exception) {
        }
        ws = null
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
            listener?.onOpen()
            val session = JSONObject().apply {
                put("modalities", org.json.JSONArray().put("text").put("audio"))
                put("voice", settings.voice)
                put("instructions", settings.systemPrompt)
                put("audio", JSONObject().apply {
                    put("input", JSONObject().put("format", JSONObject().apply {
                        put("type", "pcm"); put("sample_rate", AudioEngine.SAMPLE_RATE_IN)
                    }))
                    put("output", JSONObject().apply {
                        put("format", JSONObject().apply {
                            put("type", "pcm"); put("sample_rate", AudioEngine.SAMPLE_RATE_OUT)
                        })
                        put("voice", settings.voice)
                    })
                })
                put("input_audio_transcription", JSONObject().put("model", "qwen3-asr-flash-realtime"))
                put("turn_detection", JSONObject().apply {
                    put("type", "server_vad")
                    // 手机外放/手持场景输入电平偏低，baseline 阈值 0.35（不同 AudioProfile 可独立调整），尾部静音 600ms
                    put("threshold", com.deskpet.eyes.voice.AudioProfile.from(settings.audioProfile).vadThreshold)
                    put("silence_duration_ms", 600)
                })
            }
            val payload = JSONObject().put("type", "session.update").put("session", session)
            webSocket.send(payload.toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            try {
                handleEvent(JSONObject(text))
            } catch (e: Exception) {
                Log.w(TAG, "EVT_PARSE_FAIL ${e.javaClass.simpleName}: ${text.take(120)}")
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code ?: -1
            val msg = (t.message ?: t.javaClass.simpleName) + " (http=$code)"
            Log.e(TAG, "WS_FAIL $msg")
            listener?.onError(msg)
            ws = null
            reportClosed("network_error")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Log.i(TAG, "WS_CLOSED code=$code reason=$reason")
            ws = null
            reportClosed("closed:$code")
        }
    }

    private fun handleEvent(o: JSONObject) {
        val type = o.optString("type")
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
                responseActive = true
                firstDeltaLogged = false
                Log.i(TAG, "SRV_RESPONSE_CREATED")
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

            "response.audio_transcript.delta", "response.text.delta" -> {
                val d = o.optString("delta")
                if (d.isNotEmpty()) listener?.onAssistantTranscript(d, false)
            }

            "response.audio_transcript.done", "response.text.done" -> {
                val t = o.optString("transcript").ifEmpty { o.optString("text") }
                if (t.isNotBlank()) listener?.onAssistantTranscript(t, true)
            }

            "response.done" -> {
                responseActive = false
                cancelRequested = false
                val usage = o.optJSONObject("response")?.optJSONObject("usage")?.toString()
                listener?.onResponseDone(usage)
            }

            "error" -> {
                val err = o.optJSONObject("error")
                val msg = err?.optString("message") ?: "unknown_error"
                val code = err?.optString("code") ?: ""
                // 主动取消时服务端会回一条「无可取消回答」的错误，属于预期
                if (cancelRequested && (msg.contains("cancel", true) || code.contains("cancel", true))) {
                    Log.i(TAG, "CANCEL_ACK $code")
                    return
                }
                Log.e(TAG, "SERVER_ERROR $code $msg")
                listener?.onError(msg)
            }

            else -> if (debug) Log.d(TAG, "EVT_IGNORED $type")
        }
    }

    companion object {
        const val TAG = "DeskPetVoice"
        private var client: OkHttpClient? = null

        /** 复用同一个 OkHttpClient，避免每次会话新建线程池。 */
        private fun sharedClient(): OkHttpClient {
            client?.let { return it }
            val c = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
            client = c
            return c
        }
    }
}
