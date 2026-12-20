package com.deskpet.eyes.platform.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.View

/**
 * 摄像头 Debug 诊断叠层（默认隐藏，正常模式不绘制任何内容）。
 *
 * 显示：人脸框、检测频率、单帧检测耗时、画面尺寸、人物状态、眼睛注视目标坐标。
 * 只读取内存中的检测结果，不保存、不上传任何画面；不拦截触摸事件。
 */
class PresenceOverlayView(ctx: Context, private val provider: () -> PresenceController?) : View(ctx) {

    private val handler = Handler(Looper.getMainLooper())
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        color = Color.parseColor("#63D3E8")
    }
    private val gazePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFCC66")
        style = Paint.Style.FILL
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#334455")
        strokeWidth = 1f
        style = Paint.Style.STROKE
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#BEE9FF")
        textSize = 26f
        typeface = android.graphics.Typeface.MONOSPACE
    }
    private val bgPaint = Paint().apply { color = Color.parseColor("#99000000") }
    private val rect = RectF()

    private val tick = object : Runnable {
        override fun run() {
            if (provider()?.debugOverlay == true) invalidate()
            handler.postDelayed(this, 100L)
        }
    }

    init {
        isClickable = false
        isFocusable = false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        handler.removeCallbacks(tick)
        handler.postDelayed(tick, 100L)
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pc = provider() ?: return
        if (!pc.debugOverlay) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        canvas.drawLine(w / 2, 0f, w / 2, h, crossPaint)
        canvas.drawLine(0f, h / 2, w, h / 2, crossPaint)

        val b = pc.lastBox
        if (b != null) {
            rect.set(b.left * w, b.top * h, b.right * w, b.bottom * h)
            canvas.drawRect(rect, boxPaint)
            canvas.drawCircle(rect.centerX(), rect.centerY(), 6f, gazePaint)
        }
        val gazeX = pc.lastSnapshotX()
        val gazeY = pc.lastSnapshotY()
        if (pc.lastPresentNow()) {
            canvas.drawCircle((gazeX * 0.425f + 0.5f) * w, (gazeY * 0.325f + 0.5f) * h, 9f, gazePaint)
        }

        val lines = listOf(
            "CAM ${pc.status}${if (pc.isLowPower()) " LOW_PWR" else ""}",
            "faces=${pc.lastFaceCount} fps=${"%.1f".format(pc.detectFps)} det=${pc.lastDetectMs}ms ${pc.lastFrameSize}",
            "present=${pc.lastPresentNow()} near=${pc.lastNearNow()} x=${"%.2f".format(pc.lastSnapshotX())} y=${"%.2f".format(pc.lastSnapshotY())} size=${"%.2f".format(pc.lastSnapshotSize())}",
            "gaze=${pc.lastGazeTarget.ifBlank { "-" }}",
        )
        val lineH = textPaint.textSize + 10f
        canvas.drawRect(0f, 0f, w * 0.62f, lines.size * lineH + 16f, bgPaint)
        lines.forEachIndexed { i, s ->
            canvas.drawText(s, 16f, 30f + i * lineH, textPaint)
        }
    }
}
