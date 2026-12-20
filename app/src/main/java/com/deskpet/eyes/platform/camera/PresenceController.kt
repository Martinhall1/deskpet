package com.deskpet.eyes.platform.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.CameraSelector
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
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * P3.5 本地摄像头环境感知：CameraX 前置摄像头 + ML Kit 本地人脸检测。
 *
 * 隐私约束：
 * - 画面只在内存中逐帧分析，默认不保存、不上传任何图像/视频。
 * - 未在设置里开启时不会绑定相机；提供运行时开关与权限检查。
 * - 检测到人只触发本地交互，不会因为检测到人就自动上传音频或建立云端连接。
 */
class PresenceController(
    private val ctx: Context,
    private val engine: EyeEngine,
    private val onPresenceChanged: (Boolean) -> Unit = {},
) {
    private val appCtx = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val tracker = PresenceTracker()

    @Volatile private var running = false
    @Volatile private var lowPower = false
    @Volatile var status: String = "stopped"
        private set
    private var provider: ProcessCameraProvider? = null
    private var owner: SimpleLifecycleOwner? = null
    private var detector: com.google.mlkit.vision.face.FaceDetector? = null
    private var executor: java.util.concurrent.ExecutorService? = null
    private var lastAnalyzedAt = 0L
    private var lastTiltAt = 0L
    private var lastPresent = false
    private var lastSnapshot = PresenceTracker.Snapshot(false, 0f, 0f, 0f, false, "none")
    private var virtualNow = 0L

    // ---- Debug 诊断叠层数据（只在本机显示，不上传；不保存画面） ----
    /** 是否显示诊断叠层（默认关闭，命令/设置可开）。 */
    @Volatile var debugOverlay = false
    @Volatile var lastDetectMs: Long = 0
        private set
    @Volatile var detectFps: Float = 0f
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

    fun diagnosticsJson(): String = JSONObject().apply {
        put("overlay", debugOverlay)
        put("face_count", lastFaceCount)
        put("detect_ms", lastDetectMs)
        put("detect_fps", detectFps.toDouble())
        put("frame", lastFrameSize)
        put("gaze_target", lastGazeTarget)
        put("present", lastSnapshot.present)
        put("x", lastSnapshot.x.toDouble())
        put("y", lastSnapshot.y.toDouble())
        put("size", lastSnapshot.size.toDouble())
        put("near", lastSnapshot.near)
        put("event", lastSnapshot.event)
        put("low_power", lowPower)
        put("status", status)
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

    fun start(): Boolean {
        if (running) return true
        if (!hasPermission()) {
            status = "no_permission"
            Log.i(TAG, "CAMERA_NO_PERMISSION")
            return false
        }
        if (!hasCamera()) {
            status = "no_camera"
            Log.i(TAG, "CAMERA_UNAVAILABLE")
            return false
        }
        status = "starting"
        tracker.reset()
        lastPresent = false
        executor = Executors.newSingleThreadExecutor()
        try {
            val future = ProcessCameraProvider.getInstance(appCtx)
            future.addListener({
                try {
                    val p = future.get()
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(executor!!) { proxy -> analyze(proxy) }
                    val selector = CameraSelector.Builder().requireLensFacing(CameraSelector.LENS_FACING_FRONT).build()
                    val own = SimpleLifecycleOwner().also { it.start() }
                    p.unbindAll()
                    p.bindToLifecycle(own, selector, analysis)
                    provider = p
                    owner = own
                    running = true
                    status = "running"
                    Log.i(TAG, "CAMERA_STARTED front")
                } catch (e: Exception) {
                    status = "start_failed:${e.javaClass.simpleName}"
                    Log.w(TAG, "CAMERA_START_FAIL ${e.javaClass.simpleName}: ${e.message}")
                }
            }, ContextCompat.getMainExecutor(appCtx))
        } catch (e: Exception) {
            status = "start_failed:${e.javaClass.simpleName}"
            Log.w(TAG, "CAMERA_PROVIDER_FAIL ${e.javaClass.simpleName}")
            return false
        }
        return true
    }

    fun stop() {
        if (!running && status != "starting") return
        running = false
        status = "stopped"
        try {
            provider?.unbindAll()
        } catch (_: Exception) {
        }
        provider = null
        try {
            owner?.stop()
        } catch (_: Exception) {
        }
        owner = null
        try {
            detector?.close()
        } catch (_: Exception) {
        }
        detector = null
        executor?.shutdownNow()
        executor = null
        if (lastPresent) {
            lastPresent = false
            onPresenceChanged(false)
        }
        tracker.reset()
        Log.i(TAG, "CAMERA_STOPPED")
    }

    /** 低功耗模式：降低人脸检测频率（约 1.2fps），减少 CPU 唤醒。 */
    fun setLowPower(on: Boolean) {
        lowPower = on
    }

    private fun analyze(proxy: ImageProxy) {
        if (!running) {
            proxy.close()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (lowPower && now - lastAnalyzedAt < 800L) {
            proxy.close()
            return
        }
        lastAnalyzedAt = now
        val media = proxy.image
        if (media == null) {
            proxy.close()
            return
        }
        val input = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        val det = detector ?: FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
                .setContourMode(FaceDetectorOptions.CONTOUR_MODE_NONE)
                .setMinFaceSize(0.12f)
                .build()
        ).also { detector = it }
        det.process(input)
            .addOnSuccessListener { faces ->
                val done = SystemClock.elapsedRealtime()
                lastDetectMs = done - now
                if (lastDetectDoneAt > 0 && done > lastDetectDoneAt) {
                    val inst = 1000f / (done - lastDetectDoneAt)
                    detectFps = if (detectFps <= 0f) inst else detectFps * 0.8f + inst * 0.2f
                }
                lastDetectDoneAt = done
                lastFrameSize = "${input.width}x${input.height}"
                handleFaces(faces, input.width, input.height)
            }
            .addOnFailureListener { e -> Log.w(TAG, "FACE_FAIL ${e.javaClass.simpleName}") }
            .addOnCompleteListener { proxy.close() }
    }

    private fun handleFaces(faces: List<Face>, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        // 主要人物选择：面积最大的人脸，多人场景保持稳定
        val primary = faces.maxByOrNull { faceArea(it.boundingBox) }
        lastFaceCount = faces.size
        lastBox = primary?.let { f ->
            val bb = f.boundingBox
            // 前置镜像：换算成屏幕归一化坐标，直接用于叠层绘制
            android.graphics.RectF(
                (1f - bb.right.toFloat() / w).coerceIn(0f, 1f),
                (bb.top.toFloat() / h).coerceIn(0f, 1f),
                (1f - bb.left.toFloat() / w).coerceIn(0f, 1f),
                (bb.bottom.toFloat() / h).coerceIn(0f, 1f),
            )
        }
        val now = SystemClock.elapsedRealtime()
        val snap = if (primary == null) {
            tracker.update(false, 0f, 0f, 0f, now)
        } else {
            val bb = primary.boundingBox
            val cx = bb.exactCenterX() / w
            val cy = bb.exactCenterY() / h
            // 前置摄像头画面镜像处理：x 轴翻转
            val nx = (1f - cx) * 2f - 1f
            val ny = cy * 2f - 1f
            val size = maxOf(bb.width(), bb.height()).toFloat() / w
            tracker.update(true, nx.coerceIn(-1f, 1f), ny.coerceIn(-1f, 1f), size.coerceIn(0f, 1.5f), now)
        }
        applySnapshot(snap, now)
    }

    private fun faceArea(r: Rect): Long = r.width().toLong() * r.height().toLong()

    private fun applySnapshot(snap: PresenceTracker.Snapshot, now: Long) {
        lastSnapshot = snap
        if (snap.present != lastPresent) {
            lastPresent = snap.present
            onPresenceChanged(snap.present)
        }
        when (snap.event) {
            "entered" -> {
                Log.i(TAG, "PRESENCE_ENTERED x=${"%.2f".format(snap.x)} y=${"%.2f".format(snap.y)} size=${"%.2f".format(snap.size)}")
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

            "near" -> {
                Log.i(TAG, "PRESENCE_NEAR size=${"%.2f".format(snap.size)}")
                engine.setEmotion(Emotion.SURPRISED, 0.8f, 1400)
                engine.playPoseAction(PetPose.TILT, 900)
            }
        }
        if (snap.present) {
            // 小幅移动：瞳孔优先（lookAt 内部先动瞳孔）；中/大幅：带动眼睛与面部轻微倾斜
            engine.lookAt(snap.x * 0.85f, snap.y * 0.65f)
            lastGazeTarget = "%.2f,%.2f".format(snap.x * 0.85f, snap.y * 0.65f)
            if ((kotlin.math.abs(snap.x) > 0.45f || snap.size > 0.35f) && now - lastTiltAt > 4000L) {
                lastTiltAt = now
                engine.playPoseAction(PetPose.TILT, 800)
            }
        }
    }

    /** Debug/自动化：不经相机直接喂入观测，验证滤波、迟滞、进出事件与反应逻辑。 */
    fun feedForTest(present: Boolean, x: Float, y: Float, size: Float, dtMs: Long): String {
        virtualNow += dtMs
        val snap = tracker.update(present, x, y, size, virtualNow)
        applySnapshot(snap, virtualNow)
        return snapshotJson()
    }

    fun lastPresentNow(): Boolean = lastSnapshot.present
    fun isLowPower(): Boolean = lowPower    fun lastNearNow(): Boolean = lastSnapshot.near
    fun lastSnapshotX(): Float = lastSnapshot.x
    fun lastSnapshotY(): Float = lastSnapshot.y
    fun lastSnapshotSize(): Float = lastSnapshot.size

    fun snapshotJson(): String = JSONObject().apply {        put("running", running)
        put("status", status)
        put("low_power", lowPower)
        put("present", lastSnapshot.present)
        put("x", lastSnapshot.x.toDouble())
        put("y", lastSnapshot.y.toDouble())
        put("size", lastSnapshot.size.toDouble())
        put("near", lastSnapshot.near)
        put("event", lastSnapshot.event)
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
    }
}
