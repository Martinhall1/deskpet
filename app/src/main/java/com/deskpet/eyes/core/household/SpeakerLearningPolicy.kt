package com.deskpet.eyes.core.household

/** 声纹学习门控：不改变识别阈值；非锚定场景只学习已经高置信 MATCH 的真实域样本。 */
internal object SpeakerLearningPolicy {
    data class Decision(val allowed: Boolean, val reason: String, val anchored: Boolean)

    fun shouldLearn(
        decision: String,
        candidate: String,
        anchorOwner: String,
        anchorActive: Boolean,
        similarity: Float,
        runner: Float,
        threshold: Float,
        margin: Float,
        qualityOk: Boolean,
        speechMs: Long,
    ): Decision {
        val anchored = anchorActive && anchorOwner.isNotBlank() && candidate == anchorOwner
        if (!qualityOk) return Decision(false, "quality", anchored)
        if (anchored) {
            if (speechMs < 2500L) return Decision(false, "short_anchor", true)
            if (similarity < 0.55f || similarity - runner < 0.08f) {
                return Decision(false, "anchor_confidence", true)
            }
            return Decision(true, "anchor", true)
        }
        if (decision != "MATCH") return Decision(false, "not_match", false)
        if (speechMs < 2000L) return Decision(false, "short", false)
        if (similarity < threshold || similarity - runner < margin + 0.02f) {
            return Decision(false, "match_confidence", false)
        }
        return Decision(true, "match", false)
    }
}
