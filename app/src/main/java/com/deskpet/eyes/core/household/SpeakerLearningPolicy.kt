package com.deskpet.eyes.core.household

/** 声纹学习门控：不改变识别阈值；非锚定场景只学习已经高置信 MATCH 的真实域样本。 */
internal object SpeakerLearningPolicy {
    data class Decision(val allowed: Boolean, val reason: String, val anchored: Boolean)

    data class CandidateDecision(val action: String, val reason: String)

    /** 候选暂存不进入识别库；只有不同会话的第二次独立高置信样本才允许确认。 */
    fun candidateAction(
        pendingSession: String,
        pendingAt: Long,
        currentSession: String,
        now: Long,
        similarityToPending: Float,
        threshold: Float,
    ): CandidateDecision {
        if (pendingSession.isBlank() || pendingAt <= 0L || now - pendingAt > 24 * 60 * 60_000L) {
            return CandidateDecision("stage", "first_or_expired")
        }
        if (pendingSession == currentSession) return CandidateDecision("wait", "same_session")
        if (similarityToPending < threshold) return CandidateDecision("replace", "independent_candidate_dissimilar")
        return CandidateDecision("confirm", "two_independent_sessions")
    }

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
