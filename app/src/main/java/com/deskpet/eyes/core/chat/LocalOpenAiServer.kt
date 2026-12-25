package com.deskpet.eyes.core.chat

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors

/**
 * 手机端局域网 OpenAI 兼容 HTTP 服务（默认端口 18790，可配置）。
 *
 * 仅监听家庭局域网：不进行公网映射、不依赖大型框架（纯 ServerSocket + 线程池）。
 * 接口：
 * - GET  /health
 * - GET  /v1/models
 * - POST /v1/chat/completions（普通 JSON 与 SSE 流式）
 *
 * 传输层只做协议适配与 Bearer Token → 终端识别；业务全部交给 [UnifiedChatService]，
 * 便于未来把核心迁移到 NAS 而保持外部契约不变。
 */
class LocalOpenAiServer private constructor(ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val registry = TerminalRegistry.get(appCtx)
    private val service = UnifiedChatService.get(appCtx)

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile private var boundPort = 0
    @Volatile private var startedAt = 0L
    @Volatile private var lastRequestAt = 0L
    private var acceptThread: Thread? = null
    private val workers = Executors.newCachedThreadPool { r ->
        Thread(r, "deskpet-lan-http").apply { isDaemon = true }
    }

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        val port = registry.port()
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port))
            serverSocket = ss
            boundPort = port
            running = true
            startedAt = System.currentTimeMillis()
            acceptThread = Thread({ acceptLoop(ss) }, "deskpet-lan-accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "LAN_HTTP_START port=$port")
            true
        } catch (e: Exception) {
            Log.w(TAG, "LAN_HTTP_START_FAIL port=$port ${e.javaClass.simpleName}")
            running = false
            false
        }
    }

    @Synchronized
    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        boundPort = 0
        Log.i(TAG, "LAN_HTTP_STOP")
    }

    /** 按当前配置启停（开关/端口变化后调用）。 */
    fun applyConfig() {
        if (!registry.enabled()) {
            stop()
            return
        }
        val want = registry.port()
        if (running && boundPort == want) return
        if (running) stop()
        start()
    }

    fun isRunning(): Boolean = running

    fun stateJson(): JSONObject {
        val port = if (running) boundPort else registry.port()
        val ip = registry.currentIp()
        val ts = registry.terminals()
        val recent = JSONArray()
        for (r in registry.recentTerminals()) recent.put(r)
        return JSONObject()
            .put("running", running)
            .put("enabled", registry.enabled())
            .put("port", port)
            .put("ip", ip)
            .put("base_url", if (ip.isBlank()) "" else "http://$ip:$port/v1")
            .put("health_url", if (ip.isBlank()) "" else "http://$ip:$port/health")
            .put("uptime_sec", if (running && startedAt > 0) (System.currentTimeMillis() - startedAt) / 1000 else 0)
            .put("last_request_at", lastRequestAt)
            .put("model", registry.model())
            .put("terminals", ts.size)
            .put("recent", recent)
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            try {
                val s = ss.accept()
                workers.execute {
                    try {
                        handle(s)
                    } catch (e: Exception) {
                        Log.w(TAG, "LAN_HTTP_HANDLE_FAIL ${e.javaClass.simpleName}")
                    } finally {
                        try { s.close() } catch (_: Exception) {}
                    }
                }
            } catch (e: Exception) {
                if (!running) break
                Log.w(TAG, "LAN_HTTP_ACCEPT_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    // ---------------- HTTP 解析 ----------------

    private data class HttpReq(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun readLine(input: InputStream, max: Int = 65536): String? {
        val sb = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) return if (sb.size() == 0) null else sb.toString("UTF-8")
            if (b == '\n'.code) {
                val bytes = sb.toByteArray()
                val len = if (bytes.isNotEmpty() && bytes.last() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, Charsets.UTF_8)
            }
            sb.write(b)
            if (sb.size() > max) return null
        }
    }

    private fun readReq(s: Socket): HttpReq? {
        val input = BufferedInputStream(s.getInputStream())
        val first = readLine(input) ?: return null
        val parts = first.split(' ')
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val path = parts[1].substringBefore('?')
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val cl = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 2 * 1024 * 1024) ?: 0
        val body = ByteArray(cl)
        var off = 0
        while (off < cl) {
            val n = input.read(body, off, cl - off)
            if (n <= 0) break
            off += n
        }
        return HttpReq(method, path, headers, if (off == cl) body else body.copyOf(off))
    }

    private fun writeJson(out: BufferedOutputStream, code: Int, obj: JSONObject, extraHeaders: String = "") {
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${reason(code)}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n" +
            extraHeaders +
            "Access-Control-Allow-Origin: *\r\n" +
            "\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.flush()
    }

    private fun writeSseChunk(out: BufferedOutputStream, payload: String) {
        val bytes = payload.toByteArray(Charsets.UTF_8)
        out.write((Integer.toHexString(bytes.size) + "\r\n").toByteArray(Charsets.UTF_8))
        out.write(bytes)
        out.write("\r\n".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    private fun reason(code: Int): String = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        502 -> "Bad Gateway"
        else -> "OK"
    }

    private fun errorBody(message: String, type: String = "invalid_request_error", code: String = "bad_request"): JSONObject =
        JSONObject().put("error", JSONObject().put("message", message).put("type", type).put("code", code))

    // ---------------- 路由 ----------------

    private fun handle(s: Socket) {
        s.soTimeout = 20_000
        val out = BufferedOutputStream(s.getOutputStream())
        val req = readReq(s)
        if (req == null) {
            writeJson(out, 400, errorBody("bad_request"))
            return
        }
        val remote = try { s.inetAddress?.hostAddress ?: "" } catch (_: Exception) { "" }
        try {
            when {
                req.method == "OPTIONS" -> {
                    val head = "HTTP/1.1 200 OK\r\nAllow: GET, POST, OPTIONS\r\n" +
                        "Access-Control-Allow-Origin: *\r\nAccess-Control-Allow-Headers: *\r\n" +
                        "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(head.toByteArray(Charsets.UTF_8))
                    out.flush()
                }
                req.method == "GET" && req.path == "/health" -> writeJson(out, 200, healthJson())
                req.method == "GET" && (req.path == "/v1/models" || req.path == "/models") -> writeJson(out, 200, modelsJson())
                req.method == "POST" && (req.path == "/v1/chat/completions" || req.path == "/chat/completions") ->
                    chatCompletions(req, out, remote)
                else -> writeJson(out, 404, errorBody("not_found", code = "not_found"))
            }
        } catch (e: Throwable) {
            Log.w(TAG, "LAN_HTTP_ERR ${e.javaClass.simpleName}")
            try {
                writeJson(out, 500, errorBody("internal error: ${e.javaClass.simpleName}", type = "server_error", code = "internal_error"))
            } catch (_: Exception) {
            }
        }
    }

    private fun healthJson(): JSONObject {
        val ip = registry.currentIp()
        return JSONObject()
            .put("ok", true)
            .put("status", "ok")
            .put("service", "duoduo-local-openai")
            .put("version", "1.0")
            .put("running", running)
            .put("port", if (running) boundPort else registry.port())
            .put("ip", ip)
            .put("base_url", if (ip.isBlank()) "" else "http://$ip:${if (running) boundPort else registry.port()}/v1")
            .put("model", registry.model())
            .put("uptime_sec", if (running && startedAt > 0) (System.currentTimeMillis() - startedAt) / 1000 else 0)
            .put("last_request_at", lastRequestAt)
            .put("terminals", registry.terminals().size)
            .put("time", System.currentTimeMillis())
    }

    private fun modelsJson(): JSONObject {
        val now = System.currentTimeMillis() / 1000
        val data = JSONArray()
        for (id in listOf("duoduo", "duoduo-text", registry.model())) {
            data.put(
                JSONObject().put("id", id).put("object", "model")
                    .put("created", now).put("owned_by", "deskpet")
            )
        }
        return JSONObject().put("object", "list").put("data", data)
    }

    private fun bearer(headers: Map<String, String>): String {
        val auth = headers["authorization"] ?: headers["x-api-key"] ?: ""
        return if (auth.startsWith("Bearer ", true)) auth.substring(7).trim() else auth.trim()
    }

    private fun extractUserText(messages: JSONArray): String {
        for (i in messages.length() - 1 downTo 0) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role") != "user") continue
            val c = m.opt("content")
            if (c is String) return c.trim()
            if (c is JSONArray) {
                val sb = StringBuilder()
                for (j in 0 until c.length()) {
                    val part = c.optJSONObject(j) ?: continue
                    val t = part.optString("text")
                    if (t.isNotBlank()) sb.append(t)
                }
                return sb.toString().trim()
            }
        }
        return ""
    }

    private fun chatCompletions(req: HttpReq, out: BufferedOutputStream, remote: String) {
        val token = bearer(req.headers)
        val terminal = registry.findByToken(token)
        if (terminal == null) {
            Log.w(TAG, "LAN_HTTP_AUTH_FAIL remote=$remote")
            writeJson(out, 401, errorBody("invalid bearer token", type = "authentication_error", code = "invalid_api_key"))
            return
        }
        val rawBody = String(req.body, Charsets.UTF_8)
        val body = try {
            JSONObject(rawBody)
        } catch (_: Exception) {
            writeJson(out, 400, errorBody("invalid json body"))
            return
        }
        val messages = body.optJSONArray("messages")
        if (messages == null || messages.length() == 0) {
            writeJson(out, 400, errorBody("messages is required"))
            return
        }
        val userText = extractUserText(messages)
        if (userText.isBlank()) {
            writeJson(out, 400, errorBody("no user message"))
            return
        }
        val stream = body.optBoolean("stream", false)
        val reqModel = body.optString("model").trim().ifBlank { "duoduo" }
        val requestId = req.headers["x-request-id"]
            ?: body.optString("request_id").trim()
            ?: ""
        val clientKey = TerminalRegistry.sha1Hex(rawBody)
        lastRequestAt = System.currentTimeMillis()
        val resp = service.handle(
            UnifiedChatRequest(
                text = userText,
                terminalId = terminal.id,
                terminalType = terminal.type,
                sessionId = req.headers["x-session-id"] ?: "",
                identity = "",
                timestamp = System.currentTimeMillis(),
                requestId = requestId,
                dataClass = req.headers["x-data-class"]?.trim()?.lowercase() ?: "real",
            ),
            clientKey = clientKey,
        )
        try {
            registry.updateRecent(terminal, remote, resp.ms)
        } catch (_: Exception) {
        }
        val cid = "chatcmpl-" + com.deskpet.eyes.core.domain.Ids.newId().take(24)
        val created = System.currentTimeMillis() / 1000
        if (!resp.ok) {
            Log.w(TAG, "LAN_HTTP_CHAT_FAIL terminal=${terminal.id} err=${resp.error}")
            writeJson(out, 502, errorBody("upstream error: ${resp.error}", type = "server_error", code = "upstream_error"))
            return
        }
        if (!stream) {
            val usage = JSONObject()
                .put("prompt_tokens", resp.tokensIn)
                .put("completion_tokens", resp.tokensOut)
                .put("total_tokens", resp.tokensIn + resp.tokensOut)
            val obj = JSONObject()
                .put("id", cid)
                .put("object", "chat.completion")
                .put("created", created)
                .put("model", reqModel)
                .put("choices", JSONArray().put(
                    JSONObject().put("index", 0)
                        .put("message", JSONObject().put("role", "assistant").put("content", resp.reply))
                        .put("finish_reason", "stop")
                ))
                .put("usage", usage)
            writeJson(out, 200, obj, "X-Duoduo-Terminal: ${terminal.id}\r\nX-Duoduo-Model: ${resp.model}\r\nX-Duoduo-Ms: ${resp.ms}\r\n")
            return
        }
        // SSE 流式
        val head = "HTTP/1.1 200 OK\r\n" +
            "Content-Type: text/event-stream; charset=utf-8\r\n" +
            "Cache-Control: no-cache\r\n" +
            "Transfer-Encoding: chunked\r\n" +
            "Connection: close\r\n" +
            "X-Duoduo-Terminal: ${terminal.id}\r\n" +
            "X-Duoduo-Model: ${resp.model}\r\n" +
            "X-Duoduo-Ms: ${resp.ms}\r\n" +
            "\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.flush()
        fun chunk(delta: JSONObject, finish: String?) {
            val o = JSONObject()
                .put("id", cid).put("object", "chat.completion.chunk")
                .put("created", created).put("model", reqModel)
                .put("choices", JSONArray().put(
                    JSONObject().put("index", 0).put("delta", delta)
                        .put("finish_reason", finish ?: JSONObject.NULL)
                ))
            writeSseChunk(out, "data: $o\n\n")
        }
        chunk(JSONObject().put("role", "assistant"), null)
        val reply = resp.reply
        val step = 18
        var i = 0
        while (i < reply.length) {
            val end = minOf(reply.length, i + step)
            chunk(JSONObject().put("content", reply.substring(i, end)), null)
            i = end
            if (i < reply.length) {
                try { Thread.sleep(8) } catch (_: InterruptedException) { break }
            }
        }
        chunk(JSONObject(), "stop")
        writeSseChunk(out, "data: [DONE]\n\n")
        out.write("0\r\n\r\n".toByteArray(Charsets.UTF_8))
        out.flush()
    }

    companion object {
        private const val TAG = "DeskPetVoice"

        @Volatile private var instance: LocalOpenAiServer? = null

        fun get(ctx: Context): LocalOpenAiServer =
            instance ?: synchronized(this) {
                instance ?: LocalOpenAiServer(ctx).also { instance = it }
            }
    }
}
