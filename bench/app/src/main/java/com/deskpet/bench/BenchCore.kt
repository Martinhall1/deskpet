package com.deskpet.bench

import android.content.Context
import android.util.Log
import org.json.JSONObject
import java.io.File

/** 任务执行核心：Activity 与 Instrumentation 共用，结果/进度写入应用外部目录 bench/。 */
object BenchCore {
    const val TAG = "DeskPetBench"
    /** 只读输入目录（外部存储，adb push 模型/音频/规格）；输出写入内部目录 dir。 */
    @Volatile var extDir: File? = null

    fun inFile(dir: File, rel: String): File {
        if (rel.startsWith("/")) return File(rel)
        val f = File(dir, rel)
        if (f.exists()) return f
        val e = extDir
        if (e != null) {
            val g = File(e, rel)
            if (g.exists()) return g
        }
        return f
    }

    fun execute(ctx: Context, task: String, specName: String, dir: File, progress: (String) -> Unit): JSONObject {
        val t0 = System.currentTimeMillis()
        val wrap = JSONObject()
        extDir = ctx.getExternalFilesDir(null)?.let { File(it, "bench") }
        try {
            val specFile = if (specName.isEmpty()) null else inFile(dir, specName)
            val spec = if (specFile != null) JSONObject(specFile.readText()) else JSONObject()
            val before = Mem.snapshot(ctx)
            val result = BenchMain.run(ctx, task, spec, dir, progress)
            val after = Mem.snapshot(ctx)
            wrap.put("ok", result.optBoolean("ok", true))
            wrap.put("task", task)
            wrap.put("elapsed_ms", System.currentTimeMillis() - t0)
            wrap.put("result", result)
            wrap.put("mem_before", before)
            wrap.put("mem_after", after)
        } catch (e: Throwable) {
            Log.e(TAG, "FAIL $task", e)
            wrap.put("ok", false)
            wrap.put("task", task)
            wrap.put("elapsed_ms", System.currentTimeMillis() - t0)
            wrap.put("error", e.javaClass.simpleName + ": " + (e.message ?: ""))
            wrap.put("stack", e.stackTraceToString().take(4000))
        }
        try {
            val outFile = File(dir, "result_$task.json")
            outFile.writeText(wrap.toString(2))
            Log.i(TAG, "DONE $task ok=${wrap.optBoolean("ok")} elapsed=${wrap.optLong("elapsed_ms")} -> ${outFile.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "WRITE_FAIL $task", e)
        }
        return wrap
    }
}
