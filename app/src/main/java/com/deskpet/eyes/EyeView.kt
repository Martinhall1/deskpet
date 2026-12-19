package com.deskpet.eyes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import com.deskpet.eyes.engine.AnimationEngine
import com.deskpet.eyes.engine.EyeEngine
import kotlin.math.hypot

/**
 * 全屏眼睛画布。只负责：帧调度、触摸手势、绘制。
 * 视觉与行为逻辑全部在 engine 包内，便于后续接入摄像头 / 云端模型。
 */
class EyeView(context: Context) : View(context) {

    val engine = EyeEngine()

    /** 双击屏幕：开始 / 结束语音对话（由 MainActivity 注入）。 */
    var onDoubleTap: (() -> Unit)? = null

    /** 长按屏幕左下角：打开隐藏设置页（由 MainActivity 注入）。 */
    var onCornerLongPress: (() -> Unit)? = null

    private val anim = AnimationEngine(
        this,
        { dt -> engine.tick(dt) },
        { engine.nextWakeDelayMs() },
    )

    private val handler = Handler(Looper.getMainLooper())
    private val longPressMs = 620L
    private val cornerPressMs = 900L
    private val doubleTapMs = 280L
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val cornerSize = 150f * resources.displayMetrics.density

    private var downX = 0f
    private var downY = 0f
    private var downSide = -1
    private var longPressed = false
    private var cornerPressed = false
    private var lastTapAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    private val longPressRunnable = Runnable {
        longPressed = true
        engine.onLongPress(downSide)
    }

    private val cornerRunnable = Runnable {
        cornerPressed = true
        longPressed = true
        Log.i(TAG, "CORNER_LONG_PRESS open_settings")
        onCornerLongPress?.invoke()
    }

    init {
        setBackgroundColor(Color.BLACK)
        engine.logger = { msg -> Log.i(TAG, msg) }
        isClickable = true
    }

    fun ensureRunning() {
        anim.start()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        engine.setViewport(w, h)
        Log.i(TAG, "VIEWPORT ${w}x$h eye=${engine.layout.eyeW.toInt()}x${engine.layout.eyeH.toInt()} spacing=${engine.layout.spacing.toInt()}")
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        engine.fps = anim.fps
        engine.draw(canvas)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        anim.start()
    }

    override fun onDetachedFromWindow() {
        anim.stop()
        super.onDetachedFromWindow()
    }

    fun onResume() {
        anim.start()
    }

    fun onPause() {
        anim.stop()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        anim.start()
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                longPressed = false
                cornerPressed = false
                downSide = engine.hitTest(event.x, event.y)
                if (engine.isSleeping) {
                    engine.wakeUp()
                    return true
                }
                if (inCorner(event.x, event.y)) {
                    handler.postDelayed(cornerRunnable, cornerPressMs)
                    return true
                }
                handler.postDelayed(longPressRunnable, longPressMs)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!longPressed && hypot(event.x - downX, event.y - downY) > touchSlop) {
                    handler.removeCallbacks(longPressRunnable)
                    handler.removeCallbacks(cornerRunnable)
                    if (downSide < 0) engine.lookAtScreen(event.x, event.y)
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                handler.removeCallbacks(cornerRunnable)
                if (cornerPressed) {
                    cornerPressed = false
                    return true
                }
                if (engine.isSleeping) {
                    engine.wakeUp()
                    return true
                }
                val now = SystemClock.uptimeMillis()
                val isDoubleTap = !longPressed && downSide < 0 &&
                    now - lastTapAt <= doubleTapMs &&
                    hypot(event.x - lastTapX, event.y - lastTapY) <= touchSlop * 3
                if (isDoubleTap) {
                    lastTapAt = 0L
                    engine.onTouchReleased()
                    Log.i(TAG, "DOUBLE_TAP")
                    onDoubleTap?.invoke()
                    return true
                }
                if (!longPressed && downSide < 0) {
                    lastTapAt = now
                    lastTapX = event.x
                    lastTapY = event.y
                } else {
                    lastTapAt = 0L
                }
                when {
                    longPressed -> engine.onTouchReleased()
                    downSide >= 0 -> engine.tapEye(downSide)
                    else -> engine.lookAtScreen(event.x, event.y)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                handler.removeCallbacks(cornerRunnable)
                cornerPressed = false
                engine.onTouchReleased()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    /** 左下角隐藏热区：长按打开设置。 */
    private fun inCorner(x: Float, y: Float): Boolean =
        x <= cornerSize && y >= height - cornerSize

    companion object {
        const val TAG = "DeskPetEyes"
    }
}
