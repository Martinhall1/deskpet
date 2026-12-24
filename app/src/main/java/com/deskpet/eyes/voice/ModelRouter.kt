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

    /**
     * Phase 7.12 模型选择原则（调整原先单纯免费额度优先）：
     * 1 满足回答质量 → 2 交互自然度与响应速度 → 3 质量相近时优先免费额度 → 4 成本更低。
     * auto 不再为了消耗免费额度在两个质量/表现有差异的模型间频繁轮换：稳定使用主选模型，
     * 手动指定仍完全保留；主选不可用时由现有错误处理/用户手动切换回退。
     */
    fun selectForSession(ctx: Context, configured: String): String {
        val cfg = configured.trim()
        if (cfg.isNotEmpty() && cfg != VoiceModels.AUTO) return cfg
        val picked = VoiceModels.PREFERRED_AUTO_MODEL
        val info = VoiceModels.find(picked)
        val freeLeft = info?.let { remainingFreeEstimate(ctx, it) } ?: -1L
        Log.i(TAG, "MODEL_ROUTER auto quality_first picked=$picked free_left_est=$freeLeft")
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
