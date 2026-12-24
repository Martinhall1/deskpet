package com.deskpet.eyes.core.memory

import android.util.Log
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * Phase 6.5.4：llama.cpp 精简 JNI 绑定（arm64-v8a，静态链接 llama/ggml，单个 libllama_jni.so）。
 * 模型文件不入 APK，由应用在后台线程按需加载/释放；所有调用串行化，支持取消与超时回退。
 */
object LlamaJni {
    val libLoaded: Boolean by lazy {
        try {
            System.loadLibrary("llama_jni")
            true
        } catch (t: Throwable) {
            Log.w("DeskPetLlama", "LLAMA_JNI_LIB_FAIL ${t.javaClass.simpleName}")
            false
        }
    }

    external fun nativeVersion(): String
    external fun nativeInit(modelPath: String, nCtx: Int, nThreads: Int): Long
    external fun nativeGenerate(handle: Long, prompt: String, maxTokens: Int, temperature: Float, topP: Float, topK: Int, seed: Int, opts: Int): String
    external fun nativeCancel(handle: Long)
    external fun nativeStats(handle: Long): IntArray
    external fun nativeRelease(handle: Long)
}

data class LlamaGenResult(
    val ok: Boolean,
    val text: String,
    val tokensIn: Int,
    val tokensOut: Int,
    val ms: Long,
    val error: String = "",
    val cancelled: Boolean = false,
    val promptMs: Int = 0,
    val genMs: Int = 0,
    val reusedTokens: Int = 0,
)

object LlamaEngine {
    private const val TAG = "DeskPetLlama"
    private val opLock = Any()
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-llama-jni").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY
        }
    }

    @Volatile private var handle = 0L
    @Volatile private var loadedPath = ""
    @Volatile private var nCtx = 2048
    @Volatile private var threads = 4
    @Volatile var loadCount = 0; private set
    @Volatile var releaseCount = 0; private set
    @Volatile var loadMs = 0L; private set
    @Volatile var lastError = ""; private set
    @Volatile var inferCount = 0; private set
    @Volatile var cancelCount = 0; private set
    @Volatile var lastIn = 0; private set
    @Volatile var lastOut = 0; private set
    @Volatile var lastMs = 0L; private set
    @Volatile var lastPromptMs = 0; private set
    @Volatile var lastGenMs = 0; private set
    @Volatile var lastReused = 0; private set
    @Volatile var lastOpts = 3; private set

    fun available(): Boolean = LlamaJni.libLoaded
    fun isLoaded(): Boolean = handle != 0L
    fun loadedPath(): String = loadedPath

    fun version(): String = if (LlamaJni.libLoaded) {
        try { LlamaJni.nativeVersion() } catch (_: Throwable) { "" }
    } else ""

    fun load(modelPath: String, nCtx: Int = 2048, nThreads: Int = 4): JSONObject {
        synchronized(opLock) {
            if (handle != 0L && loadedPath == modelPath && this.nCtx == nCtx && threads == nThreads) {
                return JSONObject().put("ok", true).put("reused", true).put("loaded", true).put("backend", "jni")
            }
            releaseLocked()
            val t0 = System.currentTimeMillis()
            var h = 0L
            var err = ""
            if (!LlamaJni.libLoaded) {
                err = "jni_unavailable"
            } else {
                try {
                    h = LlamaJni.nativeInit(modelPath, nCtx, nThreads)
                } catch (t: Throwable) {
                    err = t.javaClass.simpleName
                }
            }
            loadMs = System.currentTimeMillis() - t0
            if (h == 0L) {
                lastError = err.ifBlank { "load_failed" }
                Log.i(TAG, "LLAMA_JNI_LOAD ok=false err=$lastError ms=$loadMs")
                return JSONObject().put("ok", false).put("loaded", false).put("error", lastError)
                    .put("backend", "jni").put("load_ms", loadMs)
            }
            handle = h
            loadedPath = modelPath
            this.nCtx = nCtx
            threads = nThreads
            loadCount++
            lastError = ""
            Log.i(TAG, "LLAMA_JNI_LOAD ok=true ms=$loadMs n_ctx=$nCtx threads=$nThreads")
            return JSONObject().put("ok", true).put("reused", false).put("loaded", true)
                .put("backend", "jni").put("load_ms", loadMs)
        }
    }

    private fun releaseLocked() {
        val h = handle
        handle = 0L
        loadedPath = ""
        if (h != 0L) {
            try { LlamaJni.nativeRelease(h) } catch (_: Throwable) {}
            releaseCount++
        }
    }

    fun release(): JSONObject = synchronized(opLock) {
        releaseLocked()
        JSONObject().put("ok", true).put("released", true).put("loaded", false).put("backend", "jni")
    }

    /**
     * 同步生成（内部串行）。超时/取消通过 native abort 回调尽快结束，
     * 等待后台线程退出后再返回，避免释放后仍有原生访问。
     */
    fun generate(
        prompt: String,
        maxTokens: Int = 384,
        temperature: Float = 0f,
        topP: Float = 0.9f,
        topK: Int = 40,
        seed: Int = 42,
        timeoutMs: Long = 45_000L,
        opts: Int = 3,
    ): LlamaGenResult {
        if (!LlamaJni.libLoaded) return LlamaGenResult(false, "", 0, 0, 0, "jni_unavailable")
        synchronized(opLock) {
            val h = handle
            if (h == 0L) return LlamaGenResult(false, "", 0, 0, 0, "not_loaded")
            val t0 = System.currentTimeMillis()
            lastOpts = opts
            val future = executor.submit<String> {
                LlamaJni.nativeGenerate(h, prompt, maxTokens, temperature, topP, topK, seed, opts)
            }
            var text: String? = null
            var err = ""
            var cancelled = false
            try {
                text = future.get(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (e: TimeoutException) {
                cancelled = true
                try { LlamaJni.nativeCancel(h) } catch (_: Throwable) {}
                try {
                    text = future.get(3000, TimeUnit.MILLISECONDS)
                } catch (_: Exception) {
                    future.cancel(true)
                }
                err = "timeout"
            } catch (e: Exception) {
                err = e.javaClass.simpleName
            }
            val elapsed = System.currentTimeMillis() - t0
            val stats = try { LlamaJni.nativeStats(h) } catch (_: Throwable) { intArrayOf(0, 0, 0, -1, 0, 0, 0) }
            val nativeErr = if (stats.size >= 4) stats[3] else -1
            lastIn = stats.getOrElse(0) { 0 }
            lastOut = stats.getOrElse(1) { 0 }
            lastMs = elapsed
            lastPromptMs = stats.getOrElse(4) { 0 }
            lastGenMs = stats.getOrElse(5) { 0 }
            lastReused = stats.getOrElse(6) { 0 }
            if (err.isEmpty() && nativeErr != 0) {
                err = when (nativeErr) {
                    1 -> { cancelled = true; "cancelled" }
                    2 -> "prompt_too_long"
                    3 -> "decode_failed"
                    4 -> "batch_failed"
                    5 -> "tokenize_failed"
                    else -> "native_error_$nativeErr"
                }
            }
            val outText = text ?: ""
            val ok = err.isEmpty() && !cancelled
            if (ok) inferCount++ else lastError = err
            if (cancelled) cancelCount++
            Log.i(TAG, "LLAMA_JNI_GEN ok=$ok in=$lastIn out=$lastOut ms=$elapsed prompt_ms=$lastPromptMs gen_ms=$lastGenMs reused=$lastReused err=$err")
            return LlamaGenResult(ok, outText, lastIn, lastOut, elapsed, err, cancelled, lastPromptMs, lastGenMs, lastReused)
        }
    }

    fun cancel() {
        val h = handle
        if (h != 0L) {
            try { LlamaJni.nativeCancel(h) } catch (_: Throwable) {}
            cancelCount++
        }
    }

    fun status(): JSONObject = JSONObject()
        .put("backend", "jni")
        .put("lib_loaded", LlamaJni.libLoaded)
        .put("version", version())
        .put("loaded", handle != 0L)
        .put("model_path", loadedPath)
        .put("n_ctx", nCtx)
        .put("threads", threads)
        .put("last_opts", lastOpts)
        .put("load_count", loadCount)
        .put("release_count", releaseCount)
        .put("infer_count", inferCount)
        .put("cancel_count", cancelCount)
        .put("load_ms", loadMs)
        .put("last_in", lastIn)
        .put("last_out", lastOut)
        .put("last_ms", lastMs)
        .put("last_prompt_ms", lastPromptMs)
        .put("last_gen_ms", lastGenMs)
        .put("last_reused_tokens", lastReused)
        .put("last_error", lastError)
}
