package com.deskpet.bench

import android.app.Activity
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import org.json.JSONObject
import java.io.File

/** 调试界面入口（真机受后台弹出限制时优先用 BenchInstrumentation）。 */
class BenchActivity : Activity() {
    private var statusView: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val tv = TextView(this)
        tv.text = "bench"
        tv.textSize = 11f
        setContentView(tv)
        statusView = tv

        val task = intent?.getStringExtra("task") ?: "probe"
        val specName = intent?.getStringExtra("spec") ?: ""
        val dir = File(filesDir, "bench").apply { mkdirs() }
        val progressFile = File(dir, "progress_$task.json")
        var last = 0L
        val progress: (String) -> Unit = { msg ->
            try {
                val now = System.currentTimeMillis()
                if (now - last > 300) {
                    last = now
                    progressFile.writeText(JSONObject().put("task", task).put("msg", msg).put("ts", now).toString())
                    runOnUiThread { statusView?.text = msg }
                }
            } catch (_: Exception) {
            }
        }
        Thread({
            val wrap = BenchCore.execute(this, task, specName, dir, progress)
            val okFlag = wrap.optBoolean("ok")
            runOnUiThread {
                statusView?.text = "done $task ok=$okFlag"
                finish()
            }
        }, "bench-$task").start()
    }
}
