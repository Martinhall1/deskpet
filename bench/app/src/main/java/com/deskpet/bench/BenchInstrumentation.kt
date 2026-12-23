package com.deskpet.bench

import android.app.Instrumentation
import android.os.Bundle
import org.json.JSONObject
import java.io.File

/** 无界面自动化入口：adb shell am instrument -w <pkg>/com.deskpet.bench.BenchInstrumentation -e task X -e spec Y */
class BenchInstrumentation : Instrumentation() {
    private var instArgs: Bundle? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        instArgs = arguments
        start()
    }

    override fun onStart() {
        val task = instArgs?.getString("task") ?: "probe"
        val specName = instArgs?.getString("spec") ?: ""
        val dir = File(context.filesDir, "bench").apply { mkdirs() }
        try {
            val si = android.content.Intent(context, BenchService::class.java)
            context.startForegroundService(si)
        } catch (_: Throwable) {
        }
        try {
            val ext = context.getExternalFilesDir(null)
            val extBench = ext?.let { File(it, "bench") }
            val specInt = File(dir, specName).exists()
            val specExt = extBench?.let { File(it, specName).exists() }
            File(dir, "args_dump.txt").writeText(
                "keys=${instArgs?.keySet()} task=$task spec=$specName ext=$ext extBench=${extBench?.absolutePath} " +
                    "extBenchExists=${extBench?.exists()} specInt=$specInt specExt=$specExt"
            )
        } catch (_: Exception) {
        }
        val progressFile = File(dir, "progress_$task.json")
        var last = 0L
        val progress: (String) -> Unit = { msg ->
            try {
                val now = System.currentTimeMillis()
                if (now - last > 300) {
                    last = now
                    progressFile.writeText(JSONObject().put("task", task).put("msg", msg).put("ts", now).toString())
                }
            } catch (_: Exception) {
            }
        }
        Thread({
            val wrap = BenchCore.execute(context, task, specName, dir, progress)
            val b = Bundle()
            b.putBoolean("ok", wrap.optBoolean("ok"))
            b.putString("elapsed_ms", wrap.optLong("elapsed_ms").toString())
            try {
                context.stopService(android.content.Intent(context, BenchService::class.java))
            } catch (_: Throwable) {
            }
            try {
                finish(0, b)
            } catch (_: Throwable) {
            }
        }, "bench-$task").start()
    }
}
