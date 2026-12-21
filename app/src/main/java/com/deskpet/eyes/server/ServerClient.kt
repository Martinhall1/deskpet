package com.deskpet.eyes.server

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.deskpet.eyes.core.data.SqliteRepositories
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * xiaoqi-core 家庭助手服务器客户端：
 * - 设备配对（独立设备凭证，绝不复用百炼 API Key）
 * - WebSocket 长连接、自动重连、应用层心跳、断线后状态同步
 * - 工具转发（Function Calling 的服务器业务工具）、任务/记忆同步、用量上报
 * - 通知/备用计划/停止事件回调给 AlarmController
 */
class ServerClient private constructor(appCtx: Context) {

    interface Listener {
        fun onConnectionChanged(connected: Boolean, status: String) {}
        fun onNotification(data: JSONObject) {}
        fun onNotificationStop(triggerId: String) {}
        fun onPreplan(data: JSONObject) {}
        fun onPreplanCancel(triggerId: String) {}
        fun onStateSync(data: JSONObject) {}
        fun onBroadcast(data: JSONObject) {}
        fun onAlarmStoppedByTool() {}
    }

    private val ctx = appCtx.applicationContext
    private val store = ServerStore(ctx)
    private val prefs = ctx.getSharedPreferences("deskpet_server", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(8, TimeUnit.SECONDS)
        .build()

    @Volatile var settings: ServerSettings = store.load()
        private set
    @Volatile var listener: Listener? = null
    @Volatile var connected: Boolean = false
        private set
    @Volatile var status: String = "未连接"
        private set
    @Volatile var lastError: String = ""
        private set

    private var ws: WebSocket? = null
    @Volatile private var intentionallyClosed = true
    private var reconnectAttempt = 0
    private var reconnectRunnable: Runnable? = null
    private var pingRunnable: Runnable? = null
    private val memorySyncing = AtomicBoolean(false)

    fun reload() {
        settings = store.load()
    }

    fun configured(): Boolean = settings.isPaired()

    // ---------------- 连接生命周期 ----------------

    fun start() {
        reload()
        if (!configured()) {
            status = "未配置服务器"
            connected = false
            notifyConnection()
            return
        }
        intentionallyClosed = false
        if (connected || ws != null) return
        openSocket()
    }

    fun stop() {
        intentionallyClosed = true
        cancelReconnect()
        cancelPing()
        try {
            ws?.close(1000, "bye")
        } catch (_: Exception) {
        }
        ws = null
        connected = false
        status = "已断开"
        notifyConnection()
    }

    fun reconnect() {
        cancelReconnect()
        cancelPing()
        try {
            ws?.cancel()
        } catch (_: Exception) {
        }
        ws = null
        connected = false
        reload()
        if (!configured()) {
            status = "未配置服务器"
            notifyConnection()
            return
        }
        intentionallyClosed = false
        reconnectAttempt = 0
        openSocket()
    }

    fun onSettingsChanged() {
        reload()
        if (!configured()) {
            stop()
            return
        }
        reconnect()
        heartbeatAsync()
        patchMeAsync()
        syncMemoriesAsync()
    }

    private fun wsUrl(): String {
        val base = ServerStore.normalizeBaseUrl(settings.serverUrl)
        val httpBase = when {
            base.startsWith("wss://") -> base
            base.startsWith("ws://") -> base
            base.startsWith("https://") -> "wss://" + base.removePrefix("https://")
            else -> "ws://" + base.removePrefix("http://")
        }
        return httpBase.trimEnd('/') + "/ws/device"
    }

    private fun httpBase(): String {
        val base = ServerStore.normalizeBaseUrl(settings.serverUrl)
        return when {
            base.startsWith("ws://") -> "http://" + base.removePrefix("ws://")
            base.startsWith("wss://") -> "https://" + base.removePrefix("wss://")
            else -> base
        }.trimEnd('/')
    }

    private fun openSocket() {
        val s = settings
        if (!s.isPaired()) return
        status = if (reconnectAttempt > 0) "重连中($reconnectAttempt)" else "连接中…"
        notifyConnection()
        val req = try {
            Request.Builder()
                .url(wsUrl())
                .header("Authorization", "Bearer ${s.deviceToken}")
                .header("X-Device-Id", s.deviceId)
                .build()
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName
            status = "地址无效"
            notifyConnection()
            return
        }
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                connected = true
                status = "已连接"
                lastError = ""
                reconnectAttempt = 0
                Log.i(TAG, "SERVER_WS_OPEN device=${s.deviceId} url=${wsUrl()}")
                notifyConnection()
                schedulePing()
                fetchManifestAsync()
                flushPendingAcks()
                heartbeatAsync()
                main.post { listener?.onConnectionChanged(true, status) }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    handleMessage(JSONObject(text))
                } catch (e: Exception) {
                    Log.w(TAG, "SERVER_WS_PARSE_FAIL ${e.javaClass.simpleName}")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                try {
                    webSocket.close(1000, null)
                } catch (_: Exception) {
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                handleDisconnected("连接已断开($code)")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                lastError = (t.message ?: t.javaClass.simpleName) + " http=${response?.code ?: -1}"
                Log.w(TAG, "SERVER_WS_FAIL $lastError")
                handleDisconnected("连接失败")
            }
        })
    }

    private fun handleDisconnected(newStatus: String) {
        if (ws == null && !connected && status == newStatus) return
        connected = false
        ws = null
        cancelPing()
        status = newStatus
        Log.w(TAG, "SERVER_WS_CLOSED status=$newStatus err=$lastError")
        notifyConnection()
        if (!intentionallyClosed && configured()) scheduleReconnect()
    }

    private fun scheduleReconnect() {
        cancelReconnect()
        reconnectAttempt++
        val delay = minOf(1000L shl minOf(reconnectAttempt - 1, 4), 15000L)
        status = "重连中($reconnectAttempt)"
        notifyConnection()
        val r = Runnable {
            reconnectRunnable = null
            if (!intentionallyClosed && configured() && !connected) openSocket()
        }
        reconnectRunnable = r
        main.postDelayed(r, delay)
    }

    private fun cancelReconnect() {
        reconnectRunnable?.let { main.removeCallbacks(it) }
        reconnectRunnable = null
    }

    private fun schedulePing() {
        cancelPing()
        val r = object : Runnable {
            override fun run() {
                if (!connected) return
                wsSend(JSONObject().put("type", "ping").put("data", JSONObject()))
                wsSend(JSONObject().put("type", "heartbeat").put("data", heartbeatData()))
                main.postDelayed(this, 15000L)
            }
        }
        pingRunnable = r
        main.postDelayed(r, 15000L)
    }

    private fun cancelPing() {
        pingRunnable?.let { main.removeCallbacks(it) }
        pingRunnable = null
    }

    private fun heartbeatData(): JSONObject = JSONObject()
        .put("default_city", settings.defaultCity)
        .put("reminder_volume", settings.reminderVolume)
        .put("capabilities", deviceCapabilities())
        .put("app_version", APP_VERSION)

    private fun notifyConnection() {
        val c = connected
        val s = status
        main.post { listener?.onConnectionChanged(c, s) }
    }

    // ---------------- 消息处理 ----------------

    private fun handleMessage(msg: JSONObject) {
        val type = msg.optString("type")
        val data = msg.optJSONObject("data") ?: JSONObject()
        when (type) {
            "hello" -> {
                status = "已连接"
                Log.i(TAG, "SERVER_HELLO server_time=${data.optLong("server_time")} tz=${data.optString("timezone")}")
            }
            "state.sync" -> main.post { listener?.onStateSync(data) }
            "notification" -> main.post { listener?.onNotification(data) }
            "notification.stop" -> main.post { listener?.onNotificationStop(data.optString("trigger_id")) }
            "alarm.preplan" -> main.post { listener?.onPreplan(data) }
            "alarm.preplan.cancel" -> main.post { listener?.onPreplanCancel(data.optString("trigger_id")) }
            "broadcast.test" -> main.post { listener?.onBroadcast(data) }
            "ack.result" -> Log.i(TAG, "SERVER_ACK_RESULT ${data.toString().take(160)}")
            "error" -> {
                lastError = data.optString("error")
                Log.w(TAG, "SERVER_ERROR ${data.toString().take(160)}")
            }
            "pong", "heartbeat.ack" -> Unit
            else -> Log.d(TAG, "SERVER_MSG_UNKNOWN type=$type")
        }
    }

    private fun wsSend(obj: JSONObject): Boolean {
        if (!connected) return false
        return try {
            ws?.send(obj.toString()) ?: false
        } catch (_: Exception) {
            false
        }
    }

    // ---------------- REST 基础 ----------------

    private fun requestJson(
        method: String,
        path: String,
        body: JSONObject? = null,
        auth: Boolean = true,
        timeoutSec: Int = 12,
    ): JSONObject {
        val s = settings
        if (auth && !s.isPaired()) return JSONObject().put("ok", false).put("error", "not_paired")
        val url = httpBase() + path
        val builder = Request.Builder().url(url)
        if (auth) {
            builder.header("Authorization", "Bearer ${s.deviceToken}")
            builder.header("X-Device-Id", s.deviceId)
        }
        val media = "application/json; charset=utf-8".toMediaType()
        when (method.uppercase()) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "PATCH" -> builder.patch((body ?: JSONObject()).toString().toRequestBody(media))
            else -> builder.post((body ?: JSONObject()).toString().toRequestBody(media))
        }
        return try {
            val client = if (timeoutSec == 12) http else http.newBuilder().readTimeout(timeoutSec.toLong(), TimeUnit.SECONDS).build()
            client.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val parsed = try {
                    if (text.isBlank()) JSONObject() else JSONObject(text)
                } catch (_: Exception) {
                    JSONObject()
                }
                if (!resp.isSuccessful) {
                    if (!parsed.has("error")) parsed.put("error", "http_${resp.code}")
                    parsed.put("ok", false)
                } else if (!parsed.has("ok")) {
                    parsed.put("ok", true)
                }
                parsed
            }
        } catch (e: Exception) {
            JSONObject()
                .put("ok", false)
                .put("error", "server_unreachable")
                .put("message", e.javaClass.simpleName)
        }
    }

    // ---------------- 配对 ----------------

    fun deviceCapabilities(): JSONObject = JSONObject()
        .put("microphone", true)
        .put("speaker", true)
        .put("display", true)
        .put("expression", true)
        .put("touch", true)
        .put("play_audio", true)
        .put("speak", true)
        .put("ack", true)
        .put("stop", true)
        .put("local_backup", true)
        .put("volume", true)

    /** 主线程调用同步网络方法时转到工作线程等待，避免 NetworkOnMainThreadException（调试广播/测试入口）。 */
    private fun <T> offMain(timeoutMs: Long, block: () -> T): T {
        if (Looper.myLooper() != Looper.getMainLooper()) return block()
        val ref = java.util.concurrent.atomic.AtomicReference<Any?>()
        val latch = java.util.concurrent.CountDownLatch(1)
        Thread({
            try {
                ref.set(block())
            } catch (t: Throwable) {
                ref.set(t)
            } finally {
                latch.countDown()
            }
        }, "deskpet-io").apply { isDaemon = true; start() }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        val v = ref.get()
        if (v is Throwable) throw v
        @Suppress("UNCHECKED_CAST")
        return (v as T?) ?: throw IllegalStateException("io_timeout")
    }

    fun pairSync(baseUrl: String, code: String, name: String, room: String): JSONObject =
        offMain(15000) { pairSyncInternal(baseUrl, code, name, room) }

    private fun pairSyncInternal(baseUrl: String, code: String, name: String, room: String): JSONObject {
        val normalized = ServerStore.normalizeBaseUrl(baseUrl)
        if (normalized.isBlank()) return JSONObject().put("ok", false).put("error", "missing_server_url").put("message", "请填写服务器地址")
        if (code.isBlank()) return JSONObject().put("ok", false).put("error", "missing_pairing_code").put("message", "请填写配对码")
        val oldUrl = settings.serverUrl
        val payload = JSONObject()
            .put("pairing_code", code.trim().uppercase())
            .put("name", name.trim().ifBlank { "桌宠朵朵" })
            .put("role", "desktop_pet")
            .put("room", room.trim())
            .put("capabilities", deviceCapabilities())
            .put("app_version", APP_VERSION)
            .put("default_city", settings.defaultCity)
        val url = normalized.trimEnd('/') + "/api/v1/devices/pair"
        return try {
            val req = Request.Builder().url(url).post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaType())).build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val parsed = try {
                    if (text.isBlank()) JSONObject() else JSONObject(text)
                } catch (_: Exception) {
                    JSONObject()
                }
                if (!resp.isSuccessful || !parsed.optBoolean("ok")) {
                    val err = parsed.optString("error", "http_${resp.code}")
                    return JSONObject().put("ok", false).put("error", err).put("message", parsed.optString("message", err))
                }
                val token = parsed.optString("device_token")
                val deviceId = parsed.optString("device_id")
                if (token.isBlank() || deviceId.isBlank()) {
                    return JSONObject().put("ok", false).put("error", "invalid_pair_response")
                }
                val saved = settings.copy(
                    serverUrl = normalized,
                    deviceToken = token,
                    deviceId = deviceId,
                    deviceName = name.trim().ifBlank { "桌宠朵朵" },
                    room = room.trim(),
                )
                store.save(saved)
                settings = saved
                // 切换服务器时清理旧工具缓存
                if (oldUrl != normalized) prefs.edit().remove("server_tools_json").apply()
                fetchManifestSync()
                reconnect()
                Log.i(TAG, "SERVER_PAIRED device=$deviceId server=$normalized")
                JSONObject()
                    .put("ok", true)
                    .put("device_id", deviceId)
                    .put("household_id", parsed.optString("household_id"))
                    .put("server_time", parsed.optLong("server_time"))
            }
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "server_unreachable").put("message", e.javaClass.simpleName)
        }
    }

    fun pairAsync(baseUrl: String, code: String, name: String, room: String, callback: (JSONObject) -> Unit) {
        Thread({
            val res = pairSync(baseUrl, code, name, room)
            main.post { callback(res) }
        }, "deskpet-pair").apply { isDaemon = true; start() }
    }

    // ---------------- 工具清单与转发 ----------------

    fun fetchManifestSync(): JSONArray? = offMain(10000) {
        val res = requestJson("GET", "/api/v1/tools")
        if (!res.optBoolean("ok")) null else {
            val tools = res.optJSONArray("tools")
            if (tools != null) prefs.edit().putString("server_tools_json", tools.toString()).apply()
            tools
        }
    }

    private fun fetchManifestAsync() {
        Thread({
            val tools = fetchManifestSync()
            if (tools != null) Log.i(TAG, "SERVER_TOOLS count=${tools.length()}")
        }, "deskpet-manifest").apply { isDaemon = true; start() }
    }

    fun cachedTools(webSearchEnabled: Boolean): JSONArray {
        val arr = JSONArray()
        val raw = prefs.getString("server_tools_json", null) ?: return arr
        try {
            val all = JSONArray(raw)
            for (i in 0 until all.length()) {
                val item = all.optJSONObject(i) ?: continue
                val name = item.optJSONObject("function")?.optString("name") ?: ""
                if (!webSearchEnabled && (name == "get_weather" || name == "search_information")) continue
                arr.put(JSONObject(item.toString()))
            }
        } catch (_: Exception) {
        }
        return arr
    }

    fun toolNames(): List<String> {
        val out = ArrayList<String>()
        val raw = prefs.getString("server_tools_json", null) ?: return out
        try {
            val all = JSONArray(raw)
            for (i in 0 until all.length()) {
                all.optJSONObject(i)?.optJSONObject("function")?.optString("name")?.let { if (it.isNotBlank()) out.add(it) }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun executeTool(name: String, args: JSONObject): JSONObject = offMain(18000) { executeToolInternal(name, args) }

    private fun executeToolInternal(name: String, args: JSONObject): JSONObject {
        val t0 = SystemClock.elapsedRealtime()
        val body = JSONObject().put("name", name).put("arguments", args)
        val res = requestJson("POST", "/api/v1/tools/execute", body, timeoutSec = 15)
        val totalMs = SystemClock.elapsedRealtime() - t0
        val ok = res.optBoolean("ok", false)
        val serverMs = res.optLong("duration_ms", -1)
        val out = if (ok) {
            val r = res.optJSONObject("result") ?: JSONObject()
            r.put("ok", true)
        } else {
            JSONObject()
                .put("ok", false)
                .put("error", res.optString("error", "tool_failed"))
                .put("message", res.optString("message", "服务器暂时不可用"))
        }
        Log.i(TAG, "SERVER_TOOL name=$name ok=$ok total_ms=$totalMs server_ms=$serverMs")
        if (ok && (name == "stop_alarm" || name == "snooze_task")) {
            main.post { listener?.onAlarmStoppedByTool() }
        }
        return out
    }

    // ---------------- 心跳 / 设置同步 ----------------

    fun heartbeatAsync() {
        if (!configured()) return
        Thread({
            requestJson("POST", "/api/v1/devices/me/heartbeat", heartbeatData(), timeoutSec = 5)
        }, "deskpet-hb").apply { isDaemon = true; start() }
    }

    fun patchMeAsync() {
        if (!configured()) return
        val s = settings
        Thread({
            val body = JSONObject()
                .put("name", s.deviceName)
                .put("room", s.room)
                .put("default_city", s.defaultCity)
                .put("reminder_volume", s.reminderVolume)
                .put("capabilities", deviceCapabilities())
                .put("app_version", APP_VERSION)
            val res = requestJson("PATCH", "/api/v1/devices/me", body, timeoutSec = 5)
            Log.i(TAG, "SERVER_PATCH_ME ok=${res.optBoolean("ok")}")
        }, "deskpet-patch").apply { isDaemon = true; start() }
    }

    // ---------------- 记忆同步 ----------------

    fun syncMemoriesAsync() {
        if (!configured()) return
        if (!memorySyncing.compareAndSet(false, true)) return
        Thread({
            try {
                syncMemoriesSync()
            } finally {
                memorySyncing.set(false)
            }
        }, "deskpet-memsync").apply { isDaemon = true; start() }
    }

    fun syncMemoriesSync(): JSONObject = offMain(10000) { syncMemoriesInternal() }

    private fun syncMemoriesInternal(): JSONObject {
        if (!configured()) return JSONObject().put("ok", false).put("error", "not_paired")
        val repos = SqliteRepositories.get(ctx)
        val arr = JSONArray()
        try {
            for (m in repos.memories.listActive(limit = 200)) {
                arr.put(
                    JSONObject()
                        .put("id", m.id)
                        .put("content", m.content)
                        .put("type", m.type.name)
                        .put("keywords", m.keywords)
                        .put("importance", m.importance)
                        .put("confirmed", m.confirmed)
                        .put("status", "ACTIVE")
                        .put("created_at", m.createdAt)
                        .put("updated_at", m.updatedAt)
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "MEM_SYNC_BUILD_FAIL ${e.javaClass.simpleName}")
        }
        val profile = JSONObject()
        try {
            for (f in repos.profiles.all()) profile.put(f.key, f.value)
        } catch (_: Exception) {
        }
        val body = JSONObject().put("memories", arr).put("profile", profile)
        val res = requestJson("POST", "/api/v1/memories/sync", body, timeoutSec = 8)
        Log.i(TAG, "MEMORY_SYNC ok=${res.optBoolean("ok")} created=${res.optInt("created")} updated=${res.optInt("updated")} skipped=${res.optInt("skipped")} total=${arr.length()}")
        return res
    }

    // ---------------- 用量上报 ----------------

    fun reportUsage(model: String, inputTokens: Int, outputTokens: Int, totalTokens: Int, costCny: Double, extra: JSONObject = JSONObject()) {
        if (!configured()) return
        if (model.isBlank() || model.startsWith("mock", ignoreCase = true)) return
        if (totalTokens <= 0) return
        Thread({
            val body = JSONObject()
                .put("model", model)
                .put("input_tokens", inputTokens)
                .put("output_tokens", outputTokens)
                .put("total_tokens", totalTokens)
                .put("cost_est_cny", costCny)
                .put("cost_status", "ESTIMATED")
            val it = extra.keys()
            while (it.hasNext()) {
                val k = it.next()
                body.put(k, extra.get(k))
            }
            val res = requestJson("POST", "/api/v1/usage", body, timeoutSec = 5)
            Log.i(TAG, "USAGE_REPORT ok=${res.optBoolean("ok")}")
        }, "deskpet-usage").apply { isDaemon = true; start() }
    }

    // ---------------- 通知回执 / 确认 / 任务 ----------------

    fun sendReceipt(triggerId: String, receiptStatus: String) {
        if (triggerId.startsWith("debug-") || triggerId.startsWith("local-")) return
        wsSend(JSONObject().put("type", "delivery.receipt").put("data", JSONObject().put("trigger_id", triggerId).put("status", receiptStatus)))
    }

    fun ack(triggerId: String, ackStatus: String, minutes: Int = 5) {
        if (triggerId.startsWith("debug-") || triggerId.startsWith("local-")) return
        val data = JSONObject().put("trigger_id", triggerId).put("status", ackStatus)
        if (ackStatus == "snoozed") data.put("minutes", minutes)
        val sent = wsSend(JSONObject().put("type", "ack").put("data", data))
        if (!sent) {
            queueAck(data)
            if (!intentionallyClosed && configured()) start()
        }
        Log.i(TAG, "ACK_SEND trigger=$triggerId status=$ackStatus sent=$sent")
    }

    private fun queueAck(data: JSONObject) {
        try {
            val arr = JSONArray(prefs.getString("pending_acks", "[]"))
            arr.put(JSONObject().put("data", data).put("ts", System.currentTimeMillis()))
            while (arr.length() > 100) arr.remove(0)
            prefs.edit().putString("pending_acks", arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun flushPendingAcks() {
        try {
            val arr = JSONArray(prefs.getString("pending_acks", "[]"))
            if (arr.length() == 0) return
            val remain = JSONArray()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val data = item.optJSONObject("data") ?: continue
                val ok = wsSend(JSONObject().put("type", "ack").put("data", data))
                if (!ok) remain.put(item)
            }
            prefs.edit().putString("pending_acks", remain.toString()).apply()
            if (arr.length() != remain.length()) Log.i(TAG, "ACK_FLUSH sent=${arr.length() - remain.length()} remain=${remain.length()}")
        } catch (_: Exception) {
        }
    }

    fun pendingAckCount(): Int = try {
        JSONArray(prefs.getString("pending_acks", "[]")).length()
    } catch (_: Exception) {
        0
    }

    fun requestStateSync() {
        wsSend(JSONObject().put("type", "state.request").put("data", JSONObject()))
    }

    fun fetchTasksSync(status: String = "all"): JSONObject = offMain(8000) {
        requestJson("GET", "/api/v1/tasks?status=$status&limit=100", timeoutSec = 6)
    }

    fun cancelTaskSync(taskId: String): JSONObject = offMain(8000) {
        requestJson("DELETE", "/api/v1/tasks/${android.net.Uri.encode(taskId)}", timeoutSec = 6)
    }

    fun statusJson(): JSONObject {
        val s = settings
        return JSONObject()
            .put("ok", true)
            .put("configured", s.isPaired())
            .put("connected", connected)
            .put("status", status)
            .put("server_url", s.serverUrl)
            .put("device_id", s.deviceId)
            .put("device_name", s.deviceName)
            .put("room", s.room)
            .put("default_city", s.defaultCity)
            .put("default_reminder_device", s.defaultReminderDevice)
            .put("reminder_volume", s.reminderVolume)
            .put("web_search_enabled", s.webSearchEnabled)
            .put("server_tools_enabled", s.serverToolsEnabled)
            .put("tools", JSONArray(toolNames()))
            .put("last_error", lastError)
            .put("reconnect_attempt", reconnectAttempt)
            .put("pending_acks", pendingAckCount())
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        const val APP_VERSION = "p4-1.0"

        @Volatile
        private var instance: ServerClient? = null

        fun get(ctx: Context): ServerClient {
            val existing = instance
            if (existing != null) return existing
            synchronized(this) {
                val again = instance
                if (again != null) return again
                val created = ServerClient(ctx.applicationContext)
                instance = created
                return created
            }
        }
    }
}
