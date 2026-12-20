package com.deskpet.eyes.platform.camera

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.deskpet.eyes.core.event.EventBus
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.engine.character.PetPose
import com.deskpet.eyes.voice.VoiceStore
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * P3.5 本地摄像头环境感知：CameraX 前置摄像头 + ML Kit 本地人脸检测。
 *
 * Phase 3.10 重构要点：
 * - 真实相机状态机：以 CameraInfo.cameraState（OPEN/CLOSED + 错误码）判断是否真正在采集，
 *   不再依赖 running 布尔值；异常关闭、被占用、权限回收都会进入有限次数退避重试。
 * - 前台/后台、锁屏/解锁、屏幕开/关分别处理（广播 + Activity 生命周期），
 *   每次回到前台都重新校验真实相机状态，失效则重建绑定。
 * - 动态检测频率：快速移动 ~11fps / 正常聊天 ~7-8fps / 人物静止 ~3fps /
 *   无人待机 1fps / 长时间无人 0.4fps；仅降低 ML Kit 推理频率，硬件采集帧率单独统计。
 * - 集中式距离标定：记录每个处理帧的人脸 size 原始样本，输出均值/中位数/P5/P95/最大/最小/成功率。
 * - 隐私约束不变：画面只在内存逐帧分析，不保存、不上传任何图像/视频。
 */
class PresenceController(
    private val ctx: Context,
    private val engine: EyeEngine,
    private val onPresenceChanged: (Boolean) -> Unit = {},
) {
    private val appCtx = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val tracker = PresenceTracker()

    @Volatile private var desired = false
    @Volatile private var appForeground = false
    @Volatile private var screenOn = true
    @Volatile private var cameraOpen = false
    @Volatile private var binding = false
    @Volatile private var lowPower = false
    @Volatile var status: String = "stopped"
        private set
    @Volatile var cameraStateName: String = "UNKNOWN"
        private set
    @Volatile var lastError: String = ""
        private set
    @Volatile var retryAttempt: Int = 0
        private set
    @Volatile var rebindCount: Int = 0
        private set
    @Volatile var totalRetries: Int = 0
        private set

    private var provider: ProcessCameraProvider? = null
    private var owner: SimpleLifecycleOwner? = null
    private var camera: Camera? = null
    private var detector: com.google.mlkit.vision.face.FaceDetector? = null
    private var executor: ExecutorService? = null
    private var lastAnalyzedAt = 0L
    private var lastProcessedStartAt = 0L
    private var lastTiltAt = 0L
    private var lastPresent = false
    private var lastNear = false
    private var lastPresentAt = 0L
    private var lastMotionAt = 0L
    private var bindRequestedAt = 0L
    private var boundOnce = false
    private var retryScheduled = false
    private var watchdogScheduled = false
    private var receiverRegistered = false
    private var lastSnapshot = PresenceTracker.Snapshot(false, 0f, 0f, 0f, false, "none")
    private var virtualNow = 0L

    /** 当前语音会话是否激活（由 PowerModeManager 每秒同步）：聊天时保持 ~8fps。 */
    @Volatile var voiceChatActive = false

    // ---- Debug 诊断叠层数据（只在本机显示，不上传；不保存画面） ----
    @Volatile var debugOverlay = false
    @Volatile var lastDetectMs: Long = 0
        private set
    @Volatile var detectFps: Float = 0f
        private set
    @Volatile var targetFps: Float = 0f
        private set
    @Volatile var arriveFps: Float = 0f
        private set
    @Volatile var processFps: Float = 0f
        private set
    @Volatile var lastFaceCount: Int = 0
        private set
    @Volatile var lastBox: android.graphics.RectF? = null
        private set
    @Volatile var lastGazeTarget: String = ""
        private set
    @Volatile var lastFrameSize: String = ""
        private set
    private var lastDetectDoneAt = 0L
    private var lastArriveAt = 0L
    private var lastProcessStartAt = 0L
    @Volatile var framesArrived: Long = 0
        private set
    @Volatile var framesProcessed: Long = 0
        private set
    @Volatile var framesDropped: Long = 0
        private set
    @Volatile var inferCount: Long = 0
        private set

    // ---- 摄像头距离标定 ----
    @Volatile private var calibActive = false
    @Volatile private var calibLabel: String = ""
    private val calibLock = Any()
    private var calibFrames = 0L
    private var calibDetections = 0L
    private var calibSizes = ArrayList<Float>()
    private var calibXs = ArrayList<Float>()
    private var calibYs = ArrayList<Float>()
    private var calibStartedAt = 0L

    private val retryRunnable = Runnable {
        retryScheduled = false
        if (desired && appForeground && screenOn) bindNow("retry#$retryAttempt")
    }

    private val watchdog = object : Runnable {
        override fun run() {
            watchdogScheduled = false
            if (!desired || !appForeground || !screenOn) return
            val now = SystemClock.elapsedRealtime()
            if (!hasPermission()) {
                if (status != "no_permission") {
                    status = "no_permission"
                    Log.i(TAG, "CAMERA_PERMISSION_REVOKED")
                    teardown("perm_revoked")
                }
            } else if (status == "no_permission") {
                Log.i(TAG, "CAMERA_PERMISSION_REGRANTED")
                resetRetry()
                bindNow("perm_granted")
            } else if (!cameraOpen && !binding && !retryScheduled) {
                if (retryAttempt == 0 && now - bindRequestedAt > 2500L) {
                    scheduleRetry("watchdog_not_open")
                } else if (now - bindRequestedAt > 6000L) {
                    scheduleRetry("watchdog_timeout")
                }
            }
            ensureWatchdog()
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                    Log.i(TAG, "CAMERA_SCREEN_OFF")
                    teardown("screen_off")
                    if (desired) status = "paused_screen_off"
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    Log.i(TAG, "CAMERA_SCREEN_ON")
                    if (desired && appForeground) {
                        resetRetry()
                        bindNow("screen_on")
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    screenOn = true
                    Log.i(TAG, "CAMERA_USER_PRESENT")
                    if (desired && appForeground) {
                        resetRetry()
                        bindNow("user_present")
                    }
                }
            }
        }
    }

    init {
        val s = VoiceStore(appCtx).load()
        tracker.updateThresholds(s.nearEnter, s.nearExit, s.nearConfirmFrames)
        screenOn = (appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
    }

    fun diagnosticsJson(): String = JSONObject().apply {
        put("overlay", debugOverlay)
        put("face_count", lastFaceCount)
        put("detect_ms", lastDetectMs)
        put("detect_fps", detectFps.toDouble())
        put("target_fps", targetFps.toDouble())
        put("arrive_fps", arriveFps.toDouble())
        put("process_fps", processFps.toDouble())
        put("frame", lastFrameSize)
        put("gaze_target", lastGazeTarget)
        put("present", lastSnapshot.present)
        put("x", lastSnapshot.x.toDouble())
        put("y", lastSnapshot.y.toDouble())
        put("size", lastSnapshot.size.toDouble())
        put("raw_size", lastSnapshot.rawSize.toDouble())
        put("near", lastSnapshot.near)
        put("far", lastSnapshot.far)
        put("moving", lastSnapshot.moving)
        put("event", lastSnapshot.event)
        put("low_power", lowPower)
        put("status", status)
        put("camera_state", cameraStateName)
        put("camera_open", cameraOpen)
        put("last_error", lastError)
        put("retry_attempt", retryAttempt)
        put("total_retries", totalRetries)
        put("rebinds", rebindCount)
        put("arrived", framesArrived)
        put("processed", framesProcessed)
        put("dropped", framesDropped)
        put("inferred", inferCount)
        put("voice_active", voiceChatActive)
        put("calibrating", calibActive)
        put("thresholds", JSONObject(tracker.configJson()))
        put("size_def", "max(face_w, face_h)/frame_width")
        val b = lastBox
        if (b == null) put("box", JSONObject.NULL) else put(
            "box",
            JSONObject().put("l", b.left.toDouble()).put("t", b.top.toDouble())
                .put("r", b.right.toDouble()).put("b", b.bottom.toDouble()),
        )
    }.toString()

    fun hasPermission(): Boolean =
        appCtx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    fun hasCamera(): Boolean =
        appCtx.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY) ||
            appCtx.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)

    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun registerScreenReceiverIfNeeded() {
        if (receiverRegistered) return
        try {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(appCtx, screenReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "CAMERA_RECEIVER_FAIL ${e.javaClass.simpleName}")
        }
    }

    /** 用户开启摄像头感知。每次调用都会校验真实相机状态，失效时重新绑定。 */
    fun start(): Boolean = run {
        var ok = false
        onMain {
            desired = true
            registerScreenReceiverIfNeeded()
            if (!hasPermission()) {
                status = "no_permission"
                Log.i(TAG, "CAMERA_NO_PERMISSION")
                ok = false
            } else if (!hasCamera()) {
                status = "no_camera"
                Log.i(TAG, "CAMERA_UNAVAILABLE")
                ok = false
            } else {
                resetRetry()
                status = "starting"
                if (appForeground && screenOn) {
                    bindNow("start")
                } else {
                    status = "paused"
                }
                ensureWatchdog()
                ok = true
            }
        }
        ok
    }

    fun stop() {
        onMain {
            desired = false
            resetRetry()
            teardown("stop")
            status = "stopped"
            Log.i(TAG, "CAMERA_STOPPED")
        }
    }

    /** MainActivity onResume：回到前台，强制校验并重建相机（修复锁屏后 stale running）。 */
    fun onForeground() {
        onMain {
            appForeground = true
            screenOn = (appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true
            registerScreenReceiverIfNeeded()
            if (desired) {
                resetRetry()
                if (hasPermission()) {
                    Log.i(TAG, "CAMERA_FOREGROUND rebind=true")
                    bindNow("foreground")
                } else {
                    status = "no_permission"
                    teardown("foreground_no_perm")
                }
                ensureWatchdog()
            }
        }
    }

    /** MainActivity onPause：释放相机给其他应用，但保留 desired，回到前台恢复。 */
    fun onBackground() {
        onMain {
            appForeground = false
            main.removeCallbacks(retryRunnable)
            retryScheduled = false
            main.removeCallbacks(watchdog)
            watchdogScheduled = false
            teardown("background")
            if (desired) status = "paused_background"
            Log.i(TAG, "CAMERA_BACKGROUND")
        }
    }

    /** 退出时彻底释放（Activity onDestroy）。 */
    fun release() {
        onMain {
            desired = false
            resetRetry()
            teardown("release")
            if (receiverRegistered) {
                try {
                    appCtx.unregisterReceiver(screenReceiver)
                } catch (_: Exception) {
                }
                receiverRegistered = false
            }
            try {
                detector?.close()
            } catch (_: Exception) {
            }
            detector = null
            executor?.shutdownNow()
            executor = null
            status = "stopped"
        }
    }

    /** 低功耗模式（休眠/热限）：在动态频率基础上进一步压低到 0.4~1fps。 */
    fun setLowPower(on: Boolean) {
        lowPower = on
    }

    fun setVoiceActive(on: Boolean) {
        voiceChatActive = on
    }

    fun setThresholds(nearEnter: Float?, nearExit: Float?, confirmFrames: Int?, persist: Boolean = true): String {
        tracker.updateThresholds(nearEnter, nearExit, confirmFrames)
        if (persist) {
            val store = VoiceStore(appCtx)
            val s = store.load()
            if (nearEnter != null) s.nearEnter = tracker.nearEnter
            if (nearExit != null) s.nearExit = tracker.nearExit
            if (confirmFrames != null) s.nearConfirmFrames = tracker.nearConfirmFrames
            store.save(s)
        }
        Log.i(TAG, "PRESENCE_THRESHOLDS ${tracker.configJson()}")
        return tracker.configJson()
    }

    fun resetRetry() {
        retryAttempt = 0
        retryScheduled = false
        main.removeCallbacks(retryRunnable)
    }

    private fun ensureWatchdog() {
        if (watchdogScheduled) return
        watchdogScheduled = true
        main.postDelayed(watchdog, 2000L)
    }

    private fun scheduleRetry(reason: String) {
        if (!desired || !appForeground || !screenOn) return
        if (retryScheduled) return
        if (retryAttempt >= MAX_RETRIES) {
            status = "failed_give_up:$reason"
            Log.w(TAG, "CAMERA_RETRY_EXHAUSTED reason=$reason total=${totalRetries}")
            return
        }
        retryAttempt++
        totalRetries++
        retryScheduled = true
        val delay = minOf(500L shl (retryAttempt - 1), 8000L)
        status = "retrying:$reason#$retryAttempt"
        Log.w(TAG, "CAMERA_RETRY_SCHEDULE reason=$reason attempt=$retryAttempt delay_ms=$delay")
        main.removeCallbacks(retryRunnable)
        main.postDelayed(retryRunnable, delay)
    }

    /** 释放当前绑定/回调/检测线程资源（不改变 desired）。 */
    private fun teardown(reason: String) {
        cameraOpen = false
        binding = false
        try {
            val own = owner
            val cam = camera
            if (own != null && cam != null) {
                try {
                    cam.cameraInfo.cameraState.removeObservers(own)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        try {
            provider?.unbindAll()
        } catch (_: Exception) {
        }
        try {
            owner?.stop()
        } catch (_: Exception) {
        }
        owner = null
        camera = null
        cameraStateName = "CLOSED"
        // 重置跟踪状态，避免解绑期间残留 present=true 导致状态机卡死
        synchronized(tracker) { tracker.reset() }
        lastSnapshot = PresenceTracker.Snapshot(false, 0f, 0f, 0f, false, "none")
        lastFaceCount = 0
        lastBox = null
        lastNear = false
        if (lastPresent) {
            lastPresent = false
            onPresenceChanged(false)
        }
        if (reason != "rebind" && reason != "foreground") {
            Log.i(TAG, "CAMERA_TEARDOWN reason=$reason")
        }
    }

    /** 真实绑定相机并监听 CameraState（主线程调用）。 */
    private fun bindNow(reason: String) {
        if (!desired || !appForeground || !screenOn) return
        if (!hasPermission()) {
            status = "no_permission"
            Log.i(TAG, "CAMERA_NO_PERMISSION")
            return
        }
        if (!hasCamera()) {
            status = "no_camera"
            return
        }
        if (binding) return
        main.removeCallbacks(retryRunnable)
        retryScheduled = false
        teardown("rebind")
        status = "starting"
        binding = true
        bindRequestedAt = SystemClock.elapsedRealtime()
        try {
            val future = ProcessCameraProvider.getInstance(appCtx)
            future.addListener({
                try {
                    val p = future.get()
                    if (!desired || !appForeground || !screenOn) {
                        binding = false
                        status = if (!desired) "stopped" else "paused"
                        return@addListener
                    }
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setTargetResolution(Size(640, 480))
                        .build()
                    analysis.setAnalyzer(ensureExecutor()) { proxy -> analyze(proxy) }
                    val selector = CameraSelector.Builder().requireLensFacing(CameraSelector.LENS_FACING_FRONT).build()
                    val own = SimpleLifecycleOwner().also { it.start() }
                    p.unbindAll()
                    val cam = p.bindToLifecycle(own, selector, analysis)
                    provider = p
                    owner = own
                    camera = cam
                    binding = false
                    cameraStateName = "OBSERVING"
                    cam.cameraInfo.cameraState.observe(own) { state -> onCameraState(state) }
                    Log.i(TAG, "CAMERA_BIND reason=$reason attempt=$retryAttempt target=640x480")
                } catch (e: Exception) {
                    binding = false
                    lastError = e.javaClass.simpleName + ":" + (e.message ?: "").take(80)
                    status = "bind_failed:${e.javaClass.simpleName}"
                    Log.w(TAG, "CAMERA_BIND_FAIL ${e.javaClass.simpleName}: ${e.message}")
                    scheduleRetry("bind_fail")
                }
            }, ContextCompat.getMainExecutor(appCtx))
        } catch (e: Exception) {
            binding = false
            lastError = e.javaClass.simpleName
            status = "provider_failed:${e.javaClass.simpleName}"
            Log.w(TAG, "CAMERA_PROVIDER_FAIL ${e.javaClass.simpleName}")
            scheduleRetry("provider_fail")
        }
    }

    private fun onCameraState(state: CameraState) {
        val type = state.type
        cameraStateName = type.name
        when (type) {
            CameraState.Type.OPEN -> {
                val wasOpen = cameraOpen
                cameraOpen = true
                lastError = ""
                status = "running"
                retryAttempt = 0
                if (!wasOpen) {
                    if (boundOnce) rebindCount++
                    boundOnce = true
                    Log.i(TAG, "CAMERA_STARTED front state=OPEN rebind=$rebindCount worker=${Thread.currentThread().name}")
                }
                ensureWatchdog()
            }
            CameraState.Type.CLOSED -> {
                cameraOpen = false
                val err = state.error
                if (err != null) {
                    lastError = errorName(err.code)
                    status = "error:$lastError"
                    Log.w(TAG, "CAMERA_STATE_ERROR type=CLOSED code=$lastError")
                    scheduleRetry("state_$lastError")
                } else if (desired && appForeground && screenOn && boundOnce &&
                    SystemClock.elapsedRealtime() - bindRequestedAt > 1500L
                ) {
                    // 相机被系统/其他应用异常关闭：有限次数退避重建
                    Log.w(TAG, "CAMERA_CLOSED_UNEXPECTED")
                    scheduleRetry("closed")
                }
            }
            CameraState.Type.CLOSING -> {
                // 正常过渡，不立即重试
            }
            CameraState.Type.OPENING -> {
                if (!cameraOpen) status = "opening"
            }
            else -> {
                if (!cameraOpen) status = "state_${type.name.lowercase()}"
            }
        }
    }

    private fun errorName(code: Int): String = when (code) {
        1 -> "camera_in_use"
        2 -> "max_cameras_in_use"
        3 -> "camera_disabled"
        4 -> "camera_fatal"
        5 -> "dnd_mode"
        6 -> "stream_config"
        else -> "code_$code"
    }

    private fun ensureExecutor(): ExecutorService {
        executor?.let { if (!it.isShutdown) return it }
        return Executors.newSingleThreadExecutor { r -> Thread(r, "deskpet-camera").apply { isDaemon = true } }
            .also { executor = it }
    }

    private fun ensureDetector(): com.google.mlkit.vision.face.FaceDetector {
        detector?.let { return it }
        val d = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
                .setMinFaceSize(0.12f)
                .build()
        )
        detector = d
        return d
    }

    /** 根据人物状态动态决定 ML Kit 处理频率（只影响算法处理，不影响相机硬件采集）。 */
    private fun computeTargetFps(now: Long): Float {
        val snap = lastSnapshot
        val sincePresent = if (lastPresentAt > 0L) now - lastPresentAt else Long.MAX_VALUE
        val sinceMotion = if (lastMotionAt > 0L) now - lastMotionAt else Long.MAX_VALUE
        return CameraFpsPolicy.targetFps(
            present = snap.present,
            moving = snap.moving,
            voiceActive = voiceChatActive,
            msSinceMotion = sinceMotion,
            msSincePresent = sincePresent,
            lowPower = lowPower,
        )
    }

    private fun analyze(proxy: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        if (!desired || !appForeground || !screenOn || !cameraOpen) {
            framesDropped++
            proxy.close()
            return
        }
        framesArrived++
        if (lastArriveAt > 0L && now > lastArriveAt) {
            val inst = 1000f / (now - lastArriveAt)
            arriveFps = if (arriveFps <= 0f) inst else arriveFps * 0.85f + inst * 0.15f
        }
        lastArriveAt = now
        val target = computeTargetFps(now)
        targetFps = target
        val minInterval = (1000f / target).toLong().coerceAtLeast(16L)
        if (now - lastProcessedStartAt < minInterval) {
            framesDropped++
            proxy.close()
            return
        }
        lastProcessedStartAt = now
        if (lastProcessStartAt > 0L && now > lastProcessStartAt) {
            val inst = 1000f / (now - lastProcessStartAt)
            processFps = if (processFps <= 0f) inst else processFps * 0.8f + inst * 0.2f
        }
        lastProcessStartAt = now
        framesProcessed++
        val media = proxy.image
        if (media == null) {
            proxy.close()
            return
        }
        val input = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        val det = ensureDetector()
        val worker = ensureExecutor()
        det.process(input)
            .addOnSuccessListener(worker) { faces ->
                val done = SystemClock.elapsedRealtime()
                lastDetectMs = done - now
                inferCount++
                if (lastDetectDoneAt > 0 && done > lastDetectDoneAt) {
                    val inst = 1000f / (done - lastDetectDoneAt)
                    detectFps = if (detectFps <= 0f) inst else detectFps * 0.8f + inst * 0.2f
                }
                lastDetectDoneAt = done
                lastFrameSize = "${input.width}x${input.height}"
                handleFaces(faces, input.width, input.height, done)
            }
            .addOnFailureListener(worker) { e -> Log.w(TAG, "FACE_FAIL ${e.javaClass.simpleName}") }
            .addOnCompleteListener(worker) { proxy.close() }
    }

    private fun handleFaces(faces: List<Face>, w: Int, h: Int, atMs: Long) {
        if (w <= 0 || h <= 0) return
        // 主要人物选择：面积最大的人脸，多人场景保持稳定
        val primary = faces.maxByOrNull { faceArea(it.boundingBox) }
        // ---- 标定采样（每处理帧记录，检测成功率 = 有脸帧/处理帧） ----
        synchronized(calibLock) {
            if (calibActive) {
                calibFrames++
                if (primary != null) {
                    val bb = primary.boundingBox
                    val cx = bb.exactCenterX() / w
                    val cy = bb.exactCenterY() / h
                    val nx = (1f - cx) * 2f - 1f
                    val ny = cy * 2f - 1f
                    val sz = maxOf(bb.width(), bb.height()).toFloat() / w
                    calibDetections++
                    calibSizes.add(sz)
                    calibXs.add(nx)
                    calibYs.add(ny)
                }
            }
        }
        val now = SystemClock.elapsedRealtime()
        val snap = synchronized(tracker) {
            if (primary == null) {
                tracker.update(false, 0f, 0f, 0f, now)
            } else {
                val bb = primary.boundingBox
                val cx = bb.exactCenterX() / w
                val cy = bb.exactCenterY() / h
                // 前置摄像头画面镜像处理：x 轴翻转
                val nx = (1f - cx) * 2f - 1f
                val ny = cy * 2f - 1f
                // size 定义：人脸框长边 / 画面宽度（不是面积比例）
                val size = maxOf(bb.width(), bb.height()).toFloat() / w
                tracker.update(true, nx.coerceIn(-1f, 1f), ny.coerceIn(-1f, 1f), size.coerceIn(0f, 1.5f), now)
            }
        }
        main.post { applySnapshot(snap, now) }
    }

    private fun faceArea(r: Rect): Long = r.width().toLong() * r.height().toLong()

    private fun applySnapshot(snap: PresenceTracker.Snapshot, now: Long) {
        lastSnapshot = snap
        if (snap.present) {
            if (lastPresentAt == 0L) lastPresentAt = now
            if (snap.moving) lastMotionAt = now
        }
        if (snap.present != lastPresent) {
            lastPresent = snap.present
            if (snap.present) lastPresentAt = now
            onPresenceChanged(snap.present)
        }
        when (snap.event) {
            "entered" -> {
                Log.i(TAG, "PRESENCE_ENTERED x=${"%.2f".format(snap.x)} y=${"%.2f".format(snap.y)} size=${"%.3f".format(snap.size)} size_def=max(w,h)/frame_w")
                EventBus.emit(EventBus.Types.USER_ARRIVED, JSONObject().put("x", snap.x).put("y", snap.y).put("size", snap.size))
                main.postDelayed({
                    engine.wakeUp()
                    engine.setEmotion(Emotion.HAPPY, 0.7f, 1200)
                }, 220)
            }

            "left" -> {
                Log.i(TAG, "PRESENCE_LEFT")
                EventBus.emit(EventBus.Types.USER_LEFT)
                engine.setEmotion(Emotion.CONFUSED, 0.4f, 1200)
            }
        }
        // 近距反应：迟滞 + 连续帧确认后的状态跃迁（不再依赖单帧）
        if (snap.present && snap.near && !lastNear) {
            Log.i(TAG, "PRESENCE_NEAR size=${"%.3f".format(snap.size)} raw=${"%.3f".format(snap.rawSize)}")
            EventBus.emit(EventBus.Types.USER_ARRIVED, JSONObject().put("near", true).put("size", snap.size))
            engine.playPoseAction(PetPose.STARTLE, 600)
            engine.setEmotion(Emotion.CURIOUS, 0.9f, 1600)
        }
        lastNear = snap.near && snap.present
        if (snap.present) {
            // 远距离适当弱化注视幅度；近距离更聚焦
            val gazeScale = when {
                snap.near -> 0.92f
                snap.far -> 0.55f
                else -> 0.85f
            }
            val gx = snap.x * gazeScale
            val gy = snap.y * (if (snap.far) 0.45f else 0.65f)
            engine.lookAt(gx, gy)
            lastGazeTarget = "%.2f,%.2f".format(gx, gy)
            if ((!snap.far) && (kotlin.math.abs(snap.x) > 0.45f || snap.size > 0.35f) && now - lastTiltAt > 4000L) {
                lastTiltAt = now
                engine.playPoseAction(PetPose.TILT, 800)
            }
        } else if (lastGazeTarget.isNotEmpty()) {
            lastGazeTarget = ""
        }
    }

    /** Debug/自动化：不经相机直接喂入观测，验证滤波、迟滞、进出事件与反应逻辑。 */
    fun feedForTest(present: Boolean, x: Float, y: Float, size: Float, dtMs: Long): String {
        virtualNow += dtMs
        val snap = synchronized(tracker) { tracker.update(present, x, y, size, virtualNow) }
        applySnapshot(snap, virtualNow)
        return snapshotJson()
    }

    // ---------------- 集中式距离标定 ----------------

    fun calibStart(label: String) {
        onMain {
            synchronized(calibLock) {
                calibActive = true
                calibLabel = label
                calibFrames = 0
                calibDetections = 0
                calibSizes.clear()
                calibXs.clear()
                calibYs.clear()
                calibStartedAt = SystemClock.elapsedRealtime()
            }
            Log.i(TAG, "CAMERA_CALIB_START label=$label status=$status")
        }
    }

    /** 结束标定并返回统计 JSON（均值/中位数/P5/P95/最大/最小/检测成功率 + 原始样本）。 */
    fun calibStop(): String {
        val result = JSONObject()
        synchronized(calibLock) {
            calibActive = false
            val durationS = (SystemClock.elapsedRealtime() - calibStartedAt) / 1000.0
            val sizes = calibSizes.map { it }
            result.put("ok", true)
            result.put("label", calibLabel)
            result.put("duration_s", round3(durationS))
            result.put("frames", calibFrames)
            result.put("detections", calibDetections)
            result.put("success_rate", if (calibFrames > 0) round3(calibDetections.toDouble() / calibFrames) else 0.0)
            result.put("size_def", "max(face_w, face_h) / frame_width")
            if (sizes.isNotEmpty()) {
                val sorted = sizes.sorted()
                fun q(p: Double) = sorted[((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)]
                val mean = sizes.average()
                val variance = sizes.map { (it - mean) * (it - mean) }.average()
                result.put("n", sizes.size)
                result.put("mean", round3(mean))
                result.put("median", round3(sorted[sorted.size / 2].toDouble()))
                result.put("p5", round3(q(0.05).toDouble()))
                result.put("p95", round3(q(0.95).toDouble()))
                result.put("min", round3(sorted.first().toDouble()))
                result.put("max", round3(sorted.last().toDouble()))
                result.put("std", round3(kotlin.math.sqrt(variance)))
                result.put("x_mean", round3(calibXs.average()))
                result.put("y_mean", round3(calibYs.average()))
                val samples = JSONArray()
                for (v in sizes) samples.put(round4(v))
                result.put("samples", samples)
            } else {
                result.put("n", 0)
                result.put("error", "no_face_detected")
            }
            result.put("thresholds", JSONObject(tracker.configJson()))
            result.put("status", status)
            result.put("detect_fps", round3(detectFps.toDouble()))
            result.put("target_fps", round3(targetFps.toDouble()))
        }
        Log.i(TAG, "CAMERA_CALIB_STOP ${result.toString().take(300)}")
        return result.toString()
    }

    fun isCalibrating(): Boolean = calibActive
    private fun round3(v: Double): Double = (v * 1000.0).roundToInt() / 1000.0
    private fun round4(v: Float): Double = (v * 10000.0).roundToInt() / 10000.0

    fun lastPresentNow(): Boolean = lastSnapshot.present
    fun isLowPower(): Boolean = lowPower
    fun lastNearNow(): Boolean = lastSnapshot.near
    fun lastSnapshotX(): Float = lastSnapshot.x
    fun lastSnapshotY(): Float = lastSnapshot.y
    fun lastSnapshotSize(): Float = lastSnapshot.size
    fun thresholdsJson(): String = tracker.configJson()

    fun snapshotJson(): String = JSONObject().apply {
        put("running", cameraOpen)
        put("status", status)
        put("camera_state", cameraStateName)
        put("last_error", lastError)
        put("retry_attempt", retryAttempt)
        put("rebinds", rebindCount)
        put("low_power", lowPower)
        put("present", lastSnapshot.present)
        put("x", lastSnapshot.x.toDouble())
        put("y", lastSnapshot.y.toDouble())
        put("size", lastSnapshot.size.toDouble())
        put("raw_size", lastSnapshot.rawSize.toDouble())
        put("near", lastSnapshot.near)
        put("far", lastSnapshot.far)
        put("moving", lastSnapshot.moving)
        put("event", lastSnapshot.event)
        put("thresholds", JSONObject(tracker.configJson()))
    }.toString()

    private class SimpleLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this)
        override fun getLifecycle(): Lifecycle = registry
        fun start() {
            registry.currentState = Lifecycle.State.RESUMED
        }

        fun stop() {
            registry.currentState = Lifecycle.State.CREATED
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val MAX_RETRIES = 5
        private const val LONG_IDLE_MS = 60_000L
    }
}
