package com.deskpet.eyes.debug

import android.content.Context
import android.util.Base64
import android.util.Log
import com.deskpet.eyes.BuildConfig
import com.deskpet.eyes.voice.SecureStore
import com.deskpet.eyes.voice.VoiceStore
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Phase 9.4：Debug 专用离线 ASR 评测（qwen3-asr-flash，OpenAI 兼容接口，base64 内嵌音频）。
 *
 * 安全与预算约束：
 * - 仅接受 App 外部 files 目录（getExternalFilesDir）下的相对路径，如 captures/eval/x.wav；
 * - API Key 经 SecureStore 在本机内存取用，不出设备、不写日志；
 * - 调用计入 RuntimeStats meta:cost（音频时长 × 官方单价估算），由 PC 侧预算账本累计。
 */
object AsrDebug {
    private const val TAG = "DeskPetDebug"

    /** qwen3-asr-flash 官方单价（元/秒音频，华北2，2026-12 文档）。 */
    private const val PRICE_PER_SEC = 0.00022

    fun transcribe(context: Context, relPath: String, model: String): String {
        val base = context.getExternalFilesDir(null)
            ?: return """{"ok":false,"error":"no_external_files"}"""
        if (relPath.isBlank() || relPath.contains(".."))
            return """{"ok":false,"error":"bad_path"}"""
        val f = File(base, relPath)
        if (!f.isFile) return """{"ok":false,"error":"not_found","path":${JSONObject.quote(relPath)}}"""
        if (f.length() <= 44L || f.length() > 30L * 1024 * 1024)
            return """{"ok":false,"error":"bad_size","bytes":${f.length()}}"""
        val key = try {
            SecureStore.get(context).ifBlank { BuildConfig.QWEN_API_KEY }.trim()
        } catch (_: Exception) {
            ""
        }
        if (key.isEmpty()) return """{"ok":false,"error":"no_api_key"}"""
        val settings = try {
            VoiceStore(context).load()
        } catch (_: Exception) {
            null
        }
        val host = if (settings?.region == "singapore") "dashscope-intl.aliyuncs.com" else "dashscope.aliyuncs.com"
        val m = model.trim().ifBlank { "qwen3-asr-flash" }
        val dataUri = "data:audio/wav;base64," + Base64.encodeToString(f.readBytes(), Base64.NO_WRAP)
        val body = JSONObject()
            .put("model", m)
            .put("messages", org.json.JSONArray().put(
                JSONObject().put("role", "user").put("content", org.json.JSONArray().put(
                    JSONObject().put("type", "input_audio")
                        .put("input_audio", JSONObject().put("data", dataUri)),
                )),
            ))
        val t0 = System.currentTimeMillis()
        return try {
            val conn = URL("https://$host/compatible-mode/v1/chat/completions").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            conn.readTimeout = 60000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val respText = (if (code in 200..299) conn.inputStream else conn.errorStream)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            } ?: ""
            val ms = System.currentTimeMillis() - t0
            if (code !in 200..299) {
                Log.w(TAG, "ASR_HTTP_$code")
                return """{"ok":false,"error":"http_$code","ms":$ms,"detail":${JSONObject.quote(respText.take(200))}}"""
            }
            val resp = JSONObject(respText)
            val content = resp.optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optString("content") ?: ""
            val usage = resp.optJSONObject("usage") ?: JSONObject()
            // 评测素材统一 16kHz/mono/PCM16，按字节数估音频时长
            val audioSec = (f.length() - 44) / 32000.0
            val cost = audioSec * PRICE_PER_SEC
            try {
                val rs = com.deskpet.eyes.core.metrics.RuntimeStats
                rs.event("model_call", ms = ms, source = rs.SRC_AUTO,
                    meta = JSONObject().put("kind", "asr").put("model", m).put("ok", content.isNotBlank()))
                rs.event("meta:cost", source = rs.SRC_AUTO,
                    meta = JSONObject().put("cny", cost).put("model", m).put("task", "asr_eval"))
            } catch (_: Exception) {
            }
            JSONObject()
                .put("ok", content.isNotBlank())
                .put("text", content)
                .put("model", m)
                .put("ms", ms)
                .put("audio_sec", Math.round(audioSec * 100.0) / 100.0)
                .put("est_cny", cost)
                .put("usage", usage)
                .toString()
        } catch (e: Exception) {
            """{"ok":false,"error":${JSONObject.quote(e.javaClass.simpleName)},"ms":${System.currentTimeMillis() - t0}}"""
        }
    }
}
