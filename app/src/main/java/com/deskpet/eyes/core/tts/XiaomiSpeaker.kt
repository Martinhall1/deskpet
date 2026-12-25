package com.deskpet.eyes.core.tts

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.chat.TerminalRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 小爱音箱主动播报适配（独立于朵朵核心业务）。
 *
 * 通过 fnOS 上的轻量 TTS bridge 复用 XiaoGPT 的小米认证 / MiNAService.text_to_speech。
 * 回执分级，绝不伪造：
 * - accepted：bridge 已把播报请求交给小爱服务（HTTP 成功且返回 accepted）；
 * - playing / done：MiNA 接口无法确认实际播放进度，固定为 unknown；
 * - 去重：同一 dedupe_key（如 task/留言 ID）在 TTL 内只播报一次，避免多终端重复播报。
 */
object XiaomiSpeaker {

    private const val TAG = "DeskPetVoice"
    private const val PREFS = "deskpet_lan"
    private const val LEDGER_KEY = "tts_ledger"
    private const val DEDUPE_TTL_MS = 30 * 60_000L

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    fun say(ctx: Context, args: JSONObject): JSONObject {
        val appCtx = ctx.applicationContext
        val text = args.optString("text").trim()
        if (text.isEmpty()) return JSONObject().put("ok", false).put("error", "empty_text")
        if (text.length > 300) return JSONObject().put("ok", false).put("error", "text_too_long")
        val reg = TerminalRegistry.get(appCtx)
        val url = reg.ttsBridgeUrl()
        if (url.isBlank()) {
            return JSONObject().put("ok", false).put("error", "bridge_not_configured")
                .put("message", "小爱主动播报服务尚未配置")
        }
        val key = args.optString("dedupe_key").trim().ifBlank {
            "h:" + TerminalRegistry.sha1Hex(text.take(120))
        }
        val ledger = loadLedger(appCtx)
        val now = System.currentTimeMillis()
        val prev = ledger.optJSONObject(key)
        if (prev != null && now - prev.optLong("ts", 0L) < DEDUPE_TTL_MS && prev.optBoolean("ok", false)) {
            Log.i(TAG, "XIAOMI_SAY_DEDUP key=$key")
            return JSONObject().put("ok", true).put("status", "skipped_duplicate")
                .put("receipt", "already_accepted")
                .put("playing", "unknown").put("done", "unknown")
                .put("message", "同一条内容刚刚已经让小爱播报过，本次不重复播报")
        }
        val body = JSONObject().put("text", text).put("dedupe_key", key)
        val reqB = Request.Builder().url(url.trimEnd('/') + "/say")
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
        val bt = reg.ttsBridgeToken()
        if (bt.isNotBlank()) reqB.header("X-Bridge-Token", bt)
        val t0 = System.currentTimeMillis()
        return try {
            client.newCall(reqB.build()).execute().use { resp ->
                val raw = resp.body?.string() ?: ""
                val ms = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    Log.w(TAG, "XIAOMI_SAY_HTTP ${resp.code} ms=$ms")
                    return JSONObject().put("ok", false).put("error", "bridge_http_${resp.code}")
                        .put("receipt", "NOT_ACCEPTED").put("playing", "unknown").put("done", "unknown")
                }
                val o = try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
                val accepted = o.optBoolean("ok", false) && o.optString("status", "accepted") == "accepted"
                if (accepted) {
                    record(appCtx, ledger, key, true)
                    Log.i(TAG, "XIAOMI_SAY_ACCEPTED ms=$ms chars=${text.length}")
                    JSONObject().put("ok", true)
                        .put("status", "accepted")
                        .put("receipt", "ACCEPTED")
                        .put("playing", o.optString("playing", "unknown"))
                        .put("done", o.optString("done", "unknown"))
                        .put("latency_ms", ms)
                        .put("message", "小爱音箱服务已接受播报请求；实际是否开始播放及播放完成无法从接口确认。")
                } else {
                    record(appCtx, ledger, key, false)
                    Log.w(TAG, "XIAOMI_SAY_REJECTED status=${o.optString("status")} ms=$ms")
                    JSONObject().put("ok", false).put("error", o.optString("error", "bridge_rejected"))
                        .put("receipt", "NOT_ACCEPTED").put("playing", "unknown").put("done", "unknown")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "XIAOMI_SAY_FAIL ${e.javaClass.simpleName}")
            JSONObject().put("ok", false).put("error", "bridge_fail:${e.javaClass.simpleName}")
                .put("receipt", "UNKNOWN").put("playing", "unknown").put("done", "unknown")
        }
    }

    private fun loadLedger(ctx: Context): JSONObject {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return try {
            JSONObject(prefs.getString(LEDGER_KEY, "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun record(ctx: Context, ledger: JSONObject, key: String, ok: Boolean) {
        try {
            val now = System.currentTimeMillis()
            ledger.put(key, JSONObject().put("ts", now).put("ok", ok))
            // 只保留最近 50 条
            if (ledger.length() > 50) {
                val keys = ledger.keys().asSequence().sortedBy { ledger.optJSONObject(it)?.optLong("ts", 0L) ?: 0L }
                val drop = keys.take(ledger.length() - 50)
                for (k in drop) ledger.remove(k)
            }
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(LEDGER_KEY, ledger.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun stateJson(ctx: Context): JSONObject {
        val reg = TerminalRegistry.get(ctx.applicationContext)
        val ledger = loadLedger(ctx.applicationContext)
        val arr = JSONArray()
        for (k in ledger.keys()) {
            val o = ledger.optJSONObject(k) ?: continue
            arr.put(JSONObject().put("key_tail", k.takeLast(8)).put("ts", o.optLong("ts")).put("ok", o.optBoolean("ok")))
        }
        return JSONObject()
            .put("configured", reg.ttsBridgeUrl().isNotBlank())
            .put("bridge_url", reg.ttsBridgeUrl().ifBlank { "" })
            .put("ledger", arr)
    }
}
