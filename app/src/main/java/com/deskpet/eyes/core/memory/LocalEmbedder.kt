package com.deskpet.eyes.core.memory

import android.content.Context
import android.util.Log
import org.json.JSONObject
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * P5.4 本地向量（无原生依赖实现）。
 *
 * 背景：原计划复用 P4.12 的 BGE small zh int8（ONNX），但主工程里 sherpa-onnx 自带的
 * libonnxruntime.so 与 onnxruntime-android 的 Java JNI 存在符号冲突（OrtGetApiBase），
 * 共存时 sherpa 声纹/唤醒会直接崩溃。详见 docs/PHASE5_TODO.md 5.4.1 的实测记录。
 *
 * 现方案：纯 Kotlin 的字符 n-gram 哈希向量（512 维，L2 归一化，带轻度 IDF 抑制高频字），
 * - 零原生依赖、零加载耗时、不吃内存；
 * - 支持「换一种说法」的部分改写（共享字/双字片段即可召回），与关键词检索互补；
 * - 与 BGE 使用同一张 memory_vectors 表，未来 ORT 冲突解决后只需换 [MODEL_TAG] 并重建索引。
 */
object LocalEmbedder {

    const val MODEL_TAG = "hash-char-ngram-v1"
    const val DIM = 512

    private const val TAG = "DeskPetVoice"
    @Volatile private var embedCount = 0L
    @Volatile private var embedMsTotal = 0L

    fun isLoaded(): Boolean = true

    fun ensureLoaded(ctx: Context): Boolean = true

    /**
     * 生成 L2 归一化向量。
     * 特征：汉字单字 + 相邻双字 + 英文/数字词；哈希到 512 桶，词频取 1+ln(tf) 抑制高频片段。
     */
    fun embed(ctx: Context?, text: String): FloatArray {
        val t0 = System.currentTimeMillis()
        val s = text.lowercase().trim()
        val v = FloatArray(DIM)
        if (s.isEmpty()) return v
        val tf = HashMap<Int, Float>(64)
        fun add(feature: String, weight: Float) {
            if (feature.isBlank()) return
            val h = hash(feature)
            tf[h] = (tf[h] ?: 0f) + weight
        }
        val han = StringBuilder()
        val ascii = StringBuilder()
        for (ch in s) {
            val isHan = ch.code in 0x4E00..0x9FFF
            if (isHan) {
                if (ascii.isNotEmpty()) {
                    add(ascii.toString(), 1.4f); ascii.setLength(0)
                }
                han.append(ch)
                add(ch.toString(), 0.6f)
            } else if (ch.isLetterOrDigit()) {
                if (han.length > 1) {
                    for (i in 0 until han.length - 1) add("" + han[i] + han[i + 1], 1.0f)
                }
                han.setLength(0)
                ascii.append(ch)
            } else {
                if (han.length > 1) {
                    for (i in 0 until han.length - 1) add("" + han[i] + han[i + 1], 1.0f)
                }
                han.setLength(0)
                if (ascii.isNotEmpty()) {
                    add(ascii.toString(), 1.4f); ascii.setLength(0)
                }
            }
        }
        if (han.length > 1) {
            for (i in 0 until han.length - 1) add("" + han[i] + han[i + 1], 1.0f)
        }
        if (ascii.isNotEmpty()) add(ascii.toString(), 1.4f)

        var norm = 0.0
        for ((idx, f) in tf) {
            val w = (1f + ln(1f + f)).toFloat()
            v[idx] = w
            norm += w.toDouble() * w
        }
        val inv = (1.0 / (sqrt(norm) + 1e-9)).toFloat()
        for (i in v.indices) v[i] *= inv
        embedCount += 1
        embedMsTotal += System.currentTimeMillis() - t0
        return v
    }

    private fun hash(feature: String): Int {
        var h = 2166136261.toInt()
        for (c in feature) {
            h = h xor c.code
            h *= 16777619
        }
        return (h and 0x7FFFFFFF) % DIM
    }

    fun reset() {
    }

    fun statsJson(): JSONObject = JSONObject()
        .put("model", MODEL_TAG)
        .put("dim", DIM)
        .put("loaded", true)
        .put("external", false)
        .put("infer_count", embedCount)
        .put("infer_ms_avg", if (embedCount > 0) embedMsTotal / embedCount else 0)
        .put("note", "纯本地字符n-gram哈希向量；BGE(ONNX)因与sherpa的ORT符号冲突暂未启用（见PHASE5_TODO 5.4.1）")

    fun logOnce() {
        Log.i(TAG, "LOCAL_EMBEDDER tag=$MODEL_TAG dim=$DIM")
    }
}
