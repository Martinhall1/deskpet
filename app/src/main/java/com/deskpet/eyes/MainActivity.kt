package com.deskpet.eyes

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

/**
 * DeskPet 眼睛界面：全屏横屏、纯黑背景，默认只显示两只眼睛。
 * 不显示标题 / 文字 / FPS / 按钮 / 状态栏 / 导航栏。
 */
class MainActivity : Activity() {

    private lateinit var eyeView: EyeView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        // 允许内容延伸到挖孔（横屏时屏幕左侧的摄像头区域），避免窗口被裁出 87px 安全区
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = when {
                Build.VERSION.SDK_INT >= 30 ->
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                Build.VERSION.SDK_INT >= 28 ->
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                else -> layoutInDisplayCutoutMode
            }
        }
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
        }

        eyeView = EyeView(this)
        setContentView(eyeView)
        // 必须在 setContentView 之后调用，否则 decorView 尚未创建会空指针
        hideSystemBars()
        // 首次布局完成后系统可能再次显示系统栏，延迟确认一次
        window.decorView.postDelayed({ hideSystemBars() }, 400L)

        EngineHolder.engine = eyeView.engine
        EngineHolder.view = eyeView
        Log.i(EyeView.TAG, "APP_START version=1.0 style=${eyeView.engine.config.style.id}")
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    override fun onResume() {
        super.onResume()
        eyeView.onResume()
        hideSystemBars()
    }

    override fun onPause() {
        super.onPause()
        eyeView.onPause()
    }

    override fun onDestroy() {
        EngineHolder.engine = null
        EngineHolder.view = null
        super.onDestroy()
    }
}
