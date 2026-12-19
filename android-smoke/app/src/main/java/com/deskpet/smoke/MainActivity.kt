package com.deskpet.smoke

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var smokeView: SmokeView
    private lateinit var toggleButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)

        smokeView = SmokeView(this)

        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)
        root.addView(smokeView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        toggleButton = Button(this).apply {
            text = label(0, true)
            setOnClickListener { onToggleClicked() }
        }
        root.addView(toggleButton, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; bottomMargin = 48 })

        setContentView(root)
        Log.i(TAG, "APP_START version=1.1 build=2")
    }

    private fun label(clicks: Int, running: Boolean) = "TOGGLE clicks=$clicks ${if (running) "RUNNING" else "PAUSED"}"

    private fun onToggleClicked() {
        smokeView.toggle()
        toggleButton.text = label(smokeView.clicks, smokeView.running)
        Log.i(TAG, String.format(Locale.US, "CLICK clicks=%d running=%b fps=%.1f",
            smokeView.clicks, smokeView.running, smokeView.fps))
    }

    override fun onPause() {
        super.onPause()
        Log.i(TAG, "APP_PAUSE")
    }

    override fun onResume() {
        super.onResume()
        Log.i(TAG, "APP_RESUME")
    }

    companion object {
        const val TAG = "DeskPetSmoke"
    }
}

/** 纯黑背景 + 匀速移动的圆 + FPS/状态文字，全部用 Choreographer 逐帧渲染。 */
class SmokeView(context: android.content.Context) : View(context) {

    var running = true
        private set
    var clicks = 0
        private set
    var fps = 0.0
        private set

    private var x = 200f
    private var y = 300f
    private var vx = 720f   // px/s
    private var vy = 480f
    private var lastNanos = 0L
    private var frames = 0
    private var fpsWindowStart = 0L
    private var lastLogSecond = 0L
    private var resumed = false

    private val circlePaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.MAGENTA
        style = android.graphics.Paint.Style.FILL
    }
    private val textPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 42f
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!resumed) return
            if (lastNanos == 0L) {
                lastNanos = frameTimeNanos
                fpsWindowStart = frameTimeNanos
            }
            val dt = (frameTimeNanos - lastNanos) / 1_000_000_000f
            lastNanos = frameTimeNanos
            if (running) {
                x += vx * dt
                y += vy * dt
                val r = RADIUS
                if (x < r) { x = r; vx = kotlin.math.abs(vx) }
                if (x > width - r) { x = width - r; vx = -kotlin.math.abs(vx) }
                if (y < r) { y = r; vy = kotlin.math.abs(vy) }
                if (y > height - r) { y = height - r; vy = -kotlin.math.abs(vy) }
            }
            frames++
            val window = frameTimeNanos - fpsWindowStart
            if (window >= 1_000_000_000L) {
                fps = frames * 1_000_000_000.0 / window
                frames = 0
                fpsWindowStart = frameTimeNanos
                if (frameTimeNanos - lastLogSecond >= 1_000_000_000L) {
                    lastLogSecond = frameTimeNanos
                    android.util.Log.i(MainActivity.TAG, String.format(Locale.US,
                        "STATUS running=%b fps=%.1f clicks=%d x=%d y=%d", running, fps, clicks, x.toInt(), y.toInt()))
                }
            }
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun toggle() {
        clicks++
        running = !running
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resumed = true
        lastNanos = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    override fun onDetachedFromWindow() {
        resumed = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        canvas.drawCircle(x, y, RADIUS, circlePaint)
        val lines = arrayOf(
            "DeskPet Smoke Test",
            if (running) "STATE: RUNNING" else "STATE: PAUSED",
            String.format(Locale.US, "FPS: %.1f", fps),
            "CLICKS: $clicks",
            String.format(Locale.US, "CIRCLE: %d,%d", x.toInt(), y.toInt()),
            "BUILD: 2"
        )
        var ty = 80f
        for (l in lines) {
            canvas.drawText(l, 48f, ty, textPaint)
            ty += 60f
        }
    }

    companion object {
        const val RADIUS = 90f
    }
}
