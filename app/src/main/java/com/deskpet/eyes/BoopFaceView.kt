package com.deskpet.eyes

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.engine.VoiceVisualState
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.hypot

/** 官方 BoopFace 的本地 WebView 容器；只消费视觉事件，不接触音频与业务状态机。 */
@SuppressLint("SetJavaScriptEnabled")
class BoopFaceView(context: Context) : WebView(context), EyeEngine.VisualListener {

    var onTapEmpty: (() -> Unit)? = null
    var onCornerLongPress: (() -> Unit)? = null
    var onInteraction: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val pending = ArrayDeque<String>()
    private val levelScheduled = AtomicBoolean(false)
    @Volatile private var voiceLevel = 0f
    @Volatile private var pageReady = false
    @Volatile private var released = false
    private var active = false
    private var voiceState = VoiceVisualState.NONE
    private var lastEmotion = Emotion.NEUTRAL
    private var sleeping = false
    private var skin = 201
    private var headShape = "bot"
    private var viewMode = "3d"
    private var idleGaze = true
    private var sizeScale = 1.25f
    private var pupilSize = 55
    private var pupilHighlight = true
    private var pupilGaze = "auto"

    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var moved = false
    private var cornerHandled = false
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    // vivo 首次点击会同步启动本地会话，第二次 input tap 实测间隔约 785ms。
    private val doubleTapMs = 900L
    private val cornerSize = 150f * resources.displayMetrics.density
    private val cornerRunnable = Runnable {
        cornerHandled = true
        onCornerLongPress?.invoke()
    }

    init {
        setBackgroundColor(Color.BLACK)
        overScrollMode = OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        settings.javaScriptEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.domStorageEnabled = false
        settings.mediaPlaybackRequiresUserGesture = true
        webViewClient = LocalClient()
        webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                val text = message.message()
                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR ||
                    message.messageLevel() == ConsoleMessage.MessageLevel.WARNING || text.startsWith("BOOP_")
                ) Log.i(TAG, "WEB $text @${message.lineNumber()}")
                return true
            }
        }
        observeTouches()
        loadUrl(BASE_URL)
    }

    fun bindEngine(engine: EyeEngine) {
        engine.visualListener = this
        post {
            voiceState = engine.voiceState
            sleeping = engine.isSleeping
            syncState()
        }
    }

    fun applyConfiguration() {
        val prefs = context.getSharedPreferences("deskpet_visual", Context.MODE_PRIVATE)
        skin = prefs.getInt("boop_skin", 201).coerceAtLeast(0)
        headShape = prefs.getString("boop_shape", "bot") ?: "bot"
        viewMode = if (prefs.getString("boop_view", "3d") == "2d") "2d" else "3d"
        sizeScale = prefs.getFloat("boop_scale", 1.25f).coerceIn(1f, 1.35f)
        execute("window.DeskPetBoop.skin($skin)")
        execute("window.DeskPetBoop.shape(${JSONObject.quote(headShape)})")
        execute("window.DeskPetBoop.view('$viewMode')")
        execute("window.DeskPetBoop.scale($sizeScale)")
    }

    fun setSkin(value: Int) {
        skin = value.coerceAtLeast(0)
        context.getSharedPreferences("deskpet_visual", Context.MODE_PRIVATE).edit().putInt("boop_skin", skin).apply()
        execute("window.DeskPetBoop.skin($skin)")
    }

    fun setHeadShape(value: String): Boolean {
        val shape = value.trim().lowercase(Locale.US)
        if (shape !in SHAPES) return false
        headShape = shape
        context.getSharedPreferences("deskpet_visual", Context.MODE_PRIVATE).edit().putString("boop_shape", shape).apply()
        execute("window.DeskPetBoop.shape(${JSONObject.quote(shape)})")
        return true
    }

    fun setViewMode(value: String): Boolean {
        val mode = value.trim().lowercase(Locale.US)
        if (mode != "2d" && mode != "3d") return false
        viewMode = mode
        context.getSharedPreferences("deskpet_visual", Context.MODE_PRIVATE).edit().putString("boop_view", mode).apply()
        execute("window.DeskPetBoop.view('$mode')")
        return true
    }

    fun setIdleGaze(enabled: Boolean) {
        idleGaze = enabled
        execute("window.DeskPetBoop.gaze($enabled)")
    }

    fun setSizeScale(value: Float): Boolean {
        if (!value.isFinite() || value < 1f || value > 1.35f) return false
        sizeScale = value
        context.getSharedPreferences("deskpet_visual", Context.MODE_PRIVATE).edit().putFloat("boop_scale", sizeScale).apply()
        execute("window.DeskPetBoop.scale($sizeScale)")
        return true
    }

    fun setPupilSize(value: Int): Boolean {
        if (value !in intArrayOf(40, 55, 70)) return false
        pupilSize = value
        execute("window.DeskPetBoop.pupilSize($value)")
        return true
    }

    fun setPupilHighlight(enabled: Boolean) {
        pupilHighlight = enabled
        execute("window.DeskPetBoop.pupilHighlight($enabled)")
    }

    fun setPupilGaze(value: String): Boolean {
        val mode = value.trim().lowercase(Locale.US)
        if (mode !in setOf("auto", "center", "left", "right", "up")) return false
        pupilGaze = mode
        execute("window.DeskPetBoop.pupilGaze(${JSONObject.quote(mode)})")
        return true
    }

    fun statusJson(): String = JSONObject()
        .put("ok", true).put("component", "BoopFace").put("version", "0.10.3")
        .put("ready", pageReady).put("active", active).put("skin", skin)
        .put("shape", headShape).put("view", viewMode).put("idleGaze", idleGaze).put("sizeScale", sizeScale)
        .put("pupilSize", pupilSize).put("pupilHighlight", pupilHighlight).put("pupilGaze", pupilGaze)
        .put("voiceState", voiceState.name).put("sleeping", sleeping).toString()

    override fun onEmotion(emotion: Emotion) {
        post {
            if (released) return@post
            lastEmotion = emotion
            if (emotion == Emotion.SLEEPING) {
                sleeping = true
                if (active) execute("window.DeskPetBoop.sleep()")
                return@post
            }
            if (sleeping) {
                sleeping = false
                if (active) execute("window.DeskPetBoop.wake()")
            }
            renderEmotion()
        }
    }

    override fun onVoiceState(state: VoiceVisualState) {
        post {
            if (released) return@post
            voiceState = state
            sleeping = false
            renderVoiceState()
        }
    }

    override fun onVoiceLevel(level: Float) {
        voiceLevel = level
        if (!active || released || !levelScheduled.compareAndSet(false, true)) return
        postDelayed({
            levelScheduled.set(false)
            if (active && !released && pageReady) {
                execute("window.DeskPetBoop.level(${voiceLevel.coerceIn(0f, 1f)})")
            }
        }, 33L)
    }

    override fun onSleepChanged(sleeping: Boolean) {
        post {
            if (released) return@post
            this.sleeping = sleeping
            if (!active) return@post
            if (sleeping) execute("window.DeskPetBoop.sleep()")
            else {
                execute("window.DeskPetBoop.wake()")
                syncState()
            }
        }
    }

    private fun renderVoiceState() {
        if (!active || sleeping) return
        execute("window.DeskPetBoop.voice('${voiceState.name}')")
    }

    private fun renderEmotion() {
        if (!active || sleeping || voiceState != VoiceVisualState.NONE) return
        val action = when (lastEmotion) {
            Emotion.NEUTRAL -> null
            Emotion.HAPPY -> "bounce"
            Emotion.CURIOUS -> "observe"
            Emotion.CONFUSED -> "inspect"
            Emotion.SURPRISED -> "surprise"
            Emotion.SAD -> "puppy-eyes"
            Emotion.SLEEPY, Emotion.RELAXED -> "doze"
            Emotion.SLEEPING -> "sleep"
            Emotion.EXCITED -> "smug-bounce"
            Emotion.SHY, Emotion.TOUCHED, Emotion.DOTING -> "love"
            Emotion.CONCERNED -> "wary"
            Emotion.ANGRY -> "angry"
            Emotion.PLAYFUL -> "random"
        }
        if (action == null) execute("window.DeskPetBoop.reset()")
        else execute("window.DeskPetBoop.play(${JSONObject.quote(action)})")
    }

    private fun syncState() {
        if (!active) return
        when {
            sleeping -> execute("window.DeskPetBoop.sleep()")
            voiceState != VoiceVisualState.NONE -> renderVoiceState()
            else -> renderEmotion()
        }
    }

    private fun execute(script: String) {
        if (released) return
        if (!pageReady) {
            pending.addLast(script)
            return
        }
        evaluateJavascript(script, null)
    }

    override fun onResume() {
        super.onResume()
        resumeTimers()
        active = true
        syncState()
    }

    override fun onPause() {
        active = false
        pauseTimers()
        super.onPause()
    }

    fun release() {
        released = true
        active = false
        handler.removeCallbacksAndMessages(null)
        stopLoading()
        destroy()
    }

    private fun observeTouches() {
        setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    downAt = SystemClock.uptimeMillis()
                    moved = false
                    cornerHandled = false
                    onInteraction?.invoke()
                    if (inCorner(event.x, event.y)) handler.postDelayed(cornerRunnable, 900L)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (hypot(event.x - downX, event.y - downY) > touchSlop) {
                        moved = true
                        handler.removeCallbacks(cornerRunnable)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(cornerRunnable)
                    val elapsed = SystemClock.uptimeMillis() - downAt
                    if (!cornerHandled && !moved && elapsed < 600L && !onFace(event.x, event.y)) {
                        val now = SystemClock.uptimeMillis()
                        val doubleTap = now - lastTapAt <= doubleTapMs &&
                            hypot(event.x - lastTapX, event.y - lastTapY) <= touchSlop * 3
                        if (doubleTap) {
                            lastTapAt = 0L
                            Log.i(EyeView.TAG, "DOUBLE_TAP")
                        } else {
                            lastTapAt = now
                            lastTapX = event.x
                            lastTapY = event.y
                            Log.i(EyeView.TAG, "TAP_EMPTY")
                        }
                        onTapEmpty?.invoke()
                    }
                    cornerHandled = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(cornerRunnable)
                    cornerHandled = false
                }
            }
            false
        }
    }

    private fun inCorner(x: Float, y: Float): Boolean = x <= cornerSize && y >= height - cornerSize

    private fun onFace(x: Float, y: Float): Boolean {
        val half = minOf(width, height) * 0.47f
        return abs(x - width / 2f) <= half && abs(y - height / 2f) <= half
    }

    private inner class LocalClient : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
            val uri = request.url
            if (uri.host != HOST) return forbidden()
            val path = uri.path.orEmpty().removePrefix("/")
            if (path.isBlank() || path.contains("..") || path.contains('\\')) return forbidden()
            return try {
                val stream = context.assets.open("boopface/$path")
                val mime = when (path.substringAfterLast('.', "").lowercase(Locale.US)) {
                    "html" -> "text/html"
                    "js" -> "text/javascript"
                    "json" -> "application/json"
                    "svg" -> "image/svg+xml"
                    "png" -> "image/png"
                    "jpg", "jpeg" -> "image/jpeg"
                    "css" -> "text/css"
                    else -> "application/octet-stream"
                }
                WebResourceResponse(mime, "UTF-8", 200, "OK", mapOf("Access-Control-Allow-Origin" to "*"), stream)
            } catch (_: Exception) {
                Log.e(TAG, "ASSET_NOT_FOUND $path")
                WebResourceResponse("text/plain", "UTF-8", 404, "Not Found", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
        }

        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            request.url.host != HOST

        override fun onPageFinished(view: WebView, url: String) {
            if (url != BASE_URL || released) return
            pageReady = true
            while (pending.isNotEmpty()) evaluateJavascript(pending.removeFirst(), null)
            Log.i(TAG, "PAGE_READY offline=true")
        }
    }

    companion object {
        const val TAG = "BoopFace"
        private const val HOST = "boopface.local"
        private const val BASE_URL = "https://$HOST/index.html"
        private val SHAPES = setOf(
            "original", "circle", "hexagon", "flower", "pillow", "triangle", "bot", "diamond",
            "cloud", "water", "cat", "alien", "fire", "helmet", "ghost", "retro-bot",
        )

        private fun forbidden() = WebResourceResponse(
            "text/plain", "UTF-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)),
        )
    }
}
