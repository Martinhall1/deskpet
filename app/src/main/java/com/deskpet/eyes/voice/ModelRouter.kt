package com.deskpet.eyes.voice

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import org.json.JSONArray
import org.json.JSONObject

/**
 * P4.6.2 动态模型路由（费用策略：优先免费，付费兜底）：
 * - auto 模式：优先选择仍有免费额度（按本机 90 天用量估算）的模型并轮换；
 *   免费额度估算耗尽时切换到低成本付费模型；保留手动指定模型。
 * - 百炼官方没有公开可靠的「剩余免费额度查询接口」，这里仅基于本机 usage/session 记录估算，
 *   绝不冒充账户真实余额，也不做高频付费探测。
 */
object ModelRouter {

    private const val TAG = "DeskPetVoice"
    private const val QUOTA_WINDOW_MS = 90L * 86_400_000L

    /** 估算某模型在免费额度窗口内已消耗的 Token（来自本机 sessions 记录，Mock 不计）。 */
    fun usedTokens(ctx: Context, modelId: String): Long {
        var total = 0L
        try {
            val since = System.currentTimeMillis() - QUOTA_WINDOW_MS
            DeskPetDb.get(ctx).readableDatabase.rawQuery(
                "SELECT tokens FROM sessions WHERE model=? AND started_at>=?",
                arrayOf(modelId, since.toString()),
            ).use { c ->
                while (c.moveToNext()) {
                    val raw = c.getString(0) ?: continue
                    try {
                        total += JSONObject(raw).optLong("total", 0L)
                    } catch (_: Exception) {
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "MODEL_USAGE_QUERY_FAIL ${e.javaClass.simpleName}")
        }
        return total
    }

    fun remainingFreeEstimate(ctx: Context, info: RealtimeModelInfo): Long? {
        val quota = info.freeQuotaTokens ?: return null
        if (quota <= 0) return 0L
        return (quota - usedTokens(ctx, info.id)).coerceAtLeast(0L)
    }

    /** 为本次新会话选择模型：手动指定优先；auto 时免费额度优先、轮换、付费兜底。 */
    fun selectForSession(ctx: Context, configured: String): String {
        val cfg = configured.trim()
        if (cfg.isNotEmpty() && cfg != VoiceModels.AUTO) return cfg
        val prefs = ctx.getSharedPreferences("deskpet_voice", Context.MODE_PRIVATE)
        val idx = prefs.getInt("model_rotation_index", 0)
        val rotation = VoiceModels.rotationModels().ifEmpty { VoiceModels.PRESETS.map { it.id } }
        val freeAvailable = rotation.filter { id ->
            val info = VoiceModels.find(id)
            val quota = info?.freeQuotaTokens ?: 0L
            quota > 0 && usedTokens(ctx, id) < quota * 95 / 100
        }
        val pool = if (freeAvailable.isNotEmpty()) {
            freeAvailable
        } else {
            // 免费额度估算耗尽：按音频输入+输出单价从低到高选择低成本付费模型
            rotation.sortedBy { id ->
                val i = VoiceModels.find(id)
                (i?.inputAudioPrice ?: 6.0) + (i?.outputAudioPrice ?: 12.0)
            }
        }
        val picked = pool[Math.floorMod(idx, pool.size)]
        prefs.edit().putInt("model_rotation_index", Math.floorMod(idx + 1, pool.size)).apply()
        Log.i(TAG, "MODEL_ROUTER auto picked=$picked free_pool=${freeAvailable.size} pool=${pool.size}")
        return picked
    }

    /** 模型目录 + 本机用量估算（明确标注 estimate，非账户真实余额）。 */
    fun quotaEstimateJson(ctx: Context): JSONArray {
        val arr = JSONArray()
        for (m in VoiceModels.PRESETS) {
            val used = usedTokens(ctx, m.id)
            val quota = m.freeQuotaTokens
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("family", m.family.name)
                    .put("free_quota_tokens", quota ?: 0)
                    .put("used_tokens_est", used)
                    .put("remaining_free_est", if (quota != null) (quota - used).coerceAtLeast(0) else -1)
                    .put("rotation_eligible", m.rotationEligible)
                    .put("supports_tools", m.supportsTools)
                    .put("supports_native_search", m.supportsNativeSearch)
                    .put("input_audio_price", m.inputAudioPrice)
                    .put("output_audio_price", m.outputAudioPrice)
                    .put("note", m.note)
            )
        }
        return arr
    }
}
