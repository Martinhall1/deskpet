package com.deskpet.eyes.core.memory

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Phase 6.4：本地 0.6B 模型（llama.cpp llama-server）独立运行管理。
 *
 * 目标：模型文件与推理进程独立于 APK 和 ADB 会话——应用自己负责启动、健康检查、
 * 异常恢复与释放；模型文件放在应用外部私有目录（覆盖安装不丢，不打包进 APK）。
 *
 * 说明：当前 llama.cpp 官方 Android 预编译二进制体积过大（libllama-common/libllama-server-impl 等
 * 合计 >250MB，且本机无 NDK 做精简构建），因此不把二进制打进 APK，而是由应用管理
 * 已部署在 [binDir] 的可执行文件；若系统策略禁止应用执行该目录，错误会记录在 last_error 并安全降级
 * （记忆整理走云端统一决策，不阻塞聊天）。
 */
class LocalModelServerManager(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_mem6", Context.MODE_PRIVATE)
    private val client = OkHttpClient.Builder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile private var proc: Process? = null
    @Volatile private var lastError: String = ""
    @Volatile private var lastStartAt: Long = 0L
    @Volatile private var startCount: Int = 0

    fun autoStart(): Boolean = prefs.getBoolean("local_autostart", false)
    fun setAutoStart(on: Boolean) = prefs.edit().putBoolean("local_autostart", on).apply()

    fun binDir(): String = prefs.getString("local_bin_dir", "/data/local/tmp/llama") ?: "/data/local/tmp/llama"
    fun setBinDir(dir: String) = prefs.edit().putString("local_bin_dir", dir.trim()).apply()

    fun modelPath(): String {
        val saved = prefs.getString("local_model_path", "") ?: ""
        if (saved.isNotBlank()) return saved
        return try {
            File(appCtx.getExternalFilesDir("models"), "model.gguf").absolutePath
        } catch (_: Exception) {
            ""
        }
    }

    fun setModelPath(path: String) = prefs.edit().putString("local_model_path", path.trim()).apply()

    fun port(): Int = prefs.getInt("local_port", 8080).coerceIn(1024, 65535)
    fun setPort(p: Int) = prefs.edit().putInt("local_port", p.coerceIn(1024, 65535)).apply()

    fun baseUrl(): String = "http://127.0.0.1:${port()}"

    fun health(): Boolean = try {
        val req = Request.Builder().url(baseUrl() + "/health").get().build()
        client.newCall(req).execute().use { r ->
            r.isSuccessful && (r.body?.string() ?: "").contains("ok")
        }
    } catch (_: Exception) {
        false
    }

    private fun pidOf(p: Process?): Long {
        if (p == null) return -1L
        return try {
            val m = Process::class.java.getMethod("pid")
            (m.invoke(p) as? Number)?.toLong() ?: -1L
        } catch (_: Exception) {
            -1L
        }
    }

    private fun logFile(): File {
        val dir = File(appCtx.filesDir, "logs").apply { mkdirs() }
        return File(dir, "llama_server.log")
    }

    /**
     * 确保本地推理服务可用：已健康则复用；否则按配置尝试启动并等待 /health 就绪。
     * 失败不会抛出异常（返回 ok=false + last_error），调用方自动降级云端。
     */
    @Synchronized
    fun ensureRunning(maxWaitMs: Long = 15_000L): JSONObject {
        if (health()) {
            return JSONObject().put("ok", true).put("running", true).put("reused", true)
                .put("pid", pidOf(proc)).put("base_url", baseUrl())
        }
        if (!autoStart()) {
            return JSONObject().put("ok", false).put("running", false).put("reason", "autostart_off").put("base_url", baseUrl())
        }
        // 失败冷却 5 秒，避免每条消息都反复尝试启动
        if (lastError.isNotBlank() && System.currentTimeMillis() - lastStartAt < 5_000L) {
            return JSONObject().put("ok", false).put("running", false).put("reason", "cooldown").put("error", lastError)
        }
        val dir = File(binDir())
        val bin = File(dir, "llama-server")
        val model = File(modelPath())
        if (!bin.exists()) return fail("bin_missing", JSONObject().put("bin_dir", dir.absolutePath))
        if (!model.exists() || model.length() < 10_000_000L) return fail("model_missing", JSONObject().put("model", model.absolutePath))
        val t0 = System.currentTimeMillis()
        lastStartAt = t0
        return try {
            val pb = ProcessBuilder(
                bin.absolutePath, "-m", model.absolutePath,
                "-t", "4", "-c", "2048", "-np", "1",
                "--host", "127.0.0.1", "--port", port().toString(),
            )
            pb.directory(dir)
            pb.environment()["LD_LIBRARY_PATH"] = dir.absolutePath
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile()))
            val p = pb.start()
            proc = p
            startCount++
            var ok = false
            var waited = 0L
            while (waited < maxWaitMs) {
                Thread.sleep(300)
                waited += 300
                if (health()) { ok = true; break }
                if (!p.isAlive) break
            }
            if (ok) {
                lastError = ""
                Log.i(TAG, "LOCAL_SERVER_START ok=true wait_ms=$waited pid=${pidOf(p)}")
                JSONObject().put("ok", true).put("running", true).put("reused", false)
                    .put("wait_ms", waited).put("pid", pidOf(p)).put("base_url", baseUrl())
            } else {
                val alive = p.isAlive
                try { p.destroy() } catch (_: Exception) {}
                if (!alive) {
                    val code = try { p.exitValue() } catch (_: Exception) { -1 }
                    lastError = "exit_code=$code"
                } else {
                    lastError = "health_timeout"
                }
                Log.i(TAG, "LOCAL_SERVER_START ok=false err=$lastError")
                JSONObject().put("ok", false).put("running", false).put("error", lastError)
            }
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName + ":" + (e.message ?: "").take(120)
            Log.i(TAG, "LOCAL_SERVER_START ok=false err=${e.javaClass.simpleName}")
            JSONObject().put("ok", false).put("running", false).put("error", lastError)
        }
    }

    private fun fail(reason: String, extra: JSONObject): JSONObject {
        lastError = reason
        lastStartAt = System.currentTimeMillis()
        return JSONObject().put("ok", false).put("running", false).put("reason", reason).put("error", reason).apply {
            extra.keys().forEach { k -> put(k, extra.opt(k)) }
        }
    }

    @Synchronized
    fun stop(): JSONObject {
        val p = proc
        var stopped = false
        if (p != null) {
            try {
                p.destroy()
                if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
                stopped = true
            } catch (_: Exception) {
            }
            proc = null
        }
        lastError = ""
        Log.i(TAG, "LOCAL_SERVER_STOP stopped=$stopped")
        return JSONObject().put("ok", true).put("stopped", stopped).put("running", health())
    }

    fun status(): JSONObject = JSONObject()
        .put("auto_start", autoStart())
        .put("bin_dir", binDir())
        .put("model_path", modelPath())
        .put("base_url", baseUrl())
        .put("healthy", health())
        .put("pid", pidOf(proc))
        .put("start_count", startCount)
        .put("last_error", lastError)
        .put("log", logFile().absolutePath)
        .put("note", "模型独立目录不打包APK；应用负责启动/健康检查/异常恢复/释放；执行受限时自动降级云端")

    companion object {
        private const val TAG = "DeskPetVoice"
        @Volatile private var instance: LocalModelServerManager? = null
        fun get(ctx: Context): LocalModelServerManager =
            instance ?: synchronized(this) {
                instance ?: LocalModelServerManager(ctx).also { instance = it }
            }
    }
}
