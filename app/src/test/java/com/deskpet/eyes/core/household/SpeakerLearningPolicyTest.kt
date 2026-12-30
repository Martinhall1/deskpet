package com.deskpet.eyes.core.household

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerLearningPolicyTest {
    private fun allowed(
        decision: String,
        similarity: Float,
        quality: Boolean = true,
        anchored: Boolean = false,
        candidate: String = "owner_male",
        anchorOwner: String = "",
        speechMs: Long = 3000,
    ) = SpeakerLearningPolicy.shouldLearn(
        decision = decision, candidate = candidate, anchorOwner = anchorOwner,
        anchorActive = anchored, similarity = similarity, runner = 0.12f,
        threshold = 0.56f, margin = 0.04f, qualityOk = quality, speechMs = speechMs,
    ).allowed

    @Test
    fun `高质量MATCH不再额外要求threshold加0点05`() {
        assertTrue(allowed("MATCH", 0.58f))
    }

    @Test
    fun `未锚定UNKNOWN即使达到辅助分也不学习`() {
        assertFalse(allowed("UNKNOWN_LOW", 0.55f))
    }

    @Test
    fun `可信锚定只允许对应成员辅助学习`() {
        assertTrue(allowed("UNKNOWN_LOW", 0.55f, anchored = true, anchorOwner = "owner_male"))
        assertFalse(allowed("UNKNOWN_LOW", 0.55f, anchored = true, anchorOwner = "owner_female"))
    }

    @Test
    fun `低质量与过短样本始终拒绝`() {
        assertFalse(allowed("MATCH", 0.65f, quality = false))
        assertFalse(allowed("MATCH", 0.65f, speechMs = 1200))
    }

    @Test
    fun `候选样本必须跨独立会话确认且相似度达标`() {
        val first = SpeakerLearningPolicy.candidateAction("", 0L, "s1", 1000L, 0f, 0.56f)
        org.junit.Assert.assertEquals("stage", first.action)
        org.junit.Assert.assertEquals("wait", SpeakerLearningPolicy.candidateAction(
            "s1", 1000L, "s1", 2000L, 0.8f, 0.56f).action)
        org.junit.Assert.assertEquals("replace", SpeakerLearningPolicy.candidateAction(
            "s1", 1000L, "s2", 3000L, 0.4f, 0.56f).action)
        org.junit.Assert.assertEquals("confirm", SpeakerLearningPolicy.candidateAction(
            "s1", 1000L, "s2", 3000L, 0.7f, 0.56f).action)
    }

    @Test
    fun `候选超过24小时重新开始且不能降低阈值确认`() {
        org.junit.Assert.assertEquals("stage", SpeakerLearningPolicy.candidateAction(
            "s1", 1000L, "s2", 24 * 60 * 60_000L + 1001L, 0.9f, 0.56f).action)
        org.junit.Assert.assertEquals("replace", SpeakerLearningPolicy.candidateAction(
            "s1", 1000L, "s2", 3000L, 0.55f, 0.56f).action)
    }
}
