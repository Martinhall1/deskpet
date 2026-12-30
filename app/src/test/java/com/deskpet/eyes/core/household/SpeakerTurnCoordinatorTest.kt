package com.deskpet.eyes.core.household

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerTurnCoordinatorTest {
    private fun turn(id: Int, speaker: SpeakerId, decision: String) = SpeakerTurn(
        turnId = id,
        speakerId = speaker,
        similarity = if (speaker == SpeakerId.UNKNOWN) 0f else 0.8f,
        runnerUpSimilarity = 0f,
        margin = 0.8f,
        speechMs = if (decision == "EMPTY_PCM") 0L else 3000L,
        inferMs = 0L,
        startedAtWall = 100L,
        stoppedAtWall = 200L,
        decision = decision,
    )

    private fun binding(
        sessionId: Long,
        generation: Int,
        turnId: Int,
        captureKey: String,
        turnKey: String,
    ) = SpeakerTurnCoordinator.Binding(sessionId, generation, turnId, captureKey, turnKey, 1000L)

    @Test
    fun `空PCM新轮次不会继承上一轮身份`() {
        val state = SpeakerTurnCoordinator()
        state.resetSession()
        val first = state.allocateTurn()
        state.complete(turn(first, SpeakerId.OWNER_MALE, "MATCH"), 1L, 1, 1000L)

        val emptyId = state.allocateTurn()
        state.complete(turn(emptyId, SpeakerId.UNKNOWN, "EMPTY_PCM"), 1L, 1, 1001L)
        val attributed = state.attribute(
            binding(1L, 1, emptyId, "s1", "s1_t2"), "empty-message", 1001L,
        )

        assertTrue(emptyId > first)
        assertEquals(SpeakerId.UNKNOWN, attributed?.speakerId)
        assertEquals("EMPTY_PCM", state.result(emptyId)?.decision)
    }

    @Test
    fun `最终转录先到时后到的空PCM只回写本轮UNKNOWN`() {
        val state = SpeakerTurnCoordinator()
        state.resetSession()
        val nextId = state.transcriptTurnId(collecting = true)
        val bound = binding(4L, 2, nextId, "s4", "s4_t1")
        assertNull(state.attribute(bound, "early-message", 1000L))

        val allocated = state.allocateTurn()
        val completed = state.complete(turn(allocated, SpeakerId.UNKNOWN, "EMPTY_PCM"), 4L, 2, 1001L)

        assertEquals(nextId, allocated)
        assertEquals(bound, completed.binding)
        assertEquals("early-message", completed.pendingMessageUuid)
        assertEquals(SpeakerId.UNKNOWN, state.result(allocated)?.speakerId)
        assertEquals("EMPTY_PCM", state.result(allocated)?.decision)
    }

    @Test
    fun `空PCM跨会话且旧任务迟到只归档原坐标`() {
        val state = SpeakerTurnCoordinator()
        state.resetSession()
        val oldId = state.allocateTurn()
        val oldBinding = binding(1L, 1, oldId, "s1", "s1_t1")
        state.attribute(oldBinding, "old-message", 1000L)

        state.resetSession()
        assertEquals(0, state.currentTurnId)
        assertNull(state.result(oldId))
        val newEmptyId = state.allocateTurn()
        state.complete(turn(newEmptyId, SpeakerId.UNKNOWN, "EMPTY_PCM"), 2L, 2, 1002L)

        val late = state.complete(
            turn(oldId, SpeakerId.OWNER_FEMALE, "MATCH"), 1L, 1, 1003L, sessionIsCurrent = false,
        )
        assertEquals(oldBinding, late.binding)
        assertFalse(late.applyToSession)
        assertNull(late.pendingMessageUuid)
        assertEquals(SpeakerId.UNKNOWN, state.result(newEmptyId)?.speakerId)
        assertEquals("EMPTY_PCM", state.result(newEmptyId)?.decision)
    }

    @Test
    fun `重叠轮次乱序完成仍回写各自binding且旧身份不覆盖新身份`() {
        val state = SpeakerTurnCoordinator()
        state.resetSession()
        val first = state.allocateTurn()
        val second = state.allocateTurn()
        val firstBinding = binding(8L, 3, first, "s8", "s8_t1")
        val secondBinding = binding(8L, 3, second, "s8", "s8_t2")
        state.attribute(firstBinding, "m1", 1000L)
        state.attribute(secondBinding, "m2", 1000L)

        val newer = state.complete(turn(second, SpeakerId.OWNER_FEMALE, "MATCH"), 8L, 3, 1001L)
        val older = state.complete(turn(first, SpeakerId.OWNER_MALE, "MATCH"), 8L, 3, 1002L)

        assertEquals(secondBinding, newer.binding)
        assertEquals("m2", newer.pendingMessageUuid)
        assertTrue(newer.applyIdentity)
        assertEquals(firstBinding, older.binding)
        assertEquals("m1", older.pendingMessageUuid)
        assertFalse(older.applyIdentity)
        assertEquals(SpeakerId.OWNER_MALE, state.result(first)?.speakerId)
        assertEquals(SpeakerId.OWNER_FEMALE, state.result(second)?.speakerId)
    }

    @Test
    fun `SELF_INTRO后同tid普通迟到结果不能形成第二终态`() {
        val state = SpeakerTurnCoordinator()
        state.resetSession()
        val id = state.allocateTurn()
        val bound = binding(9L, 4, id, "s9", "s9_t1")
        state.attribute(bound, "intro-message", 1000L)

        val intro = state.finalizeSelfIntro(turn(id, SpeakerId.OWNER_MALE, "SELF_INTRO"), 9L, 4)
        assertEquals(bound, intro.binding)
        assertEquals("intro-message", intro.pendingMessageUuid)
        state.consumePendingAttribution(id, false)

        val late = state.complete(turn(id, SpeakerId.OWNER_FEMALE, "MATCH"), 9L, 4, 1001L)
        assertTrue(late.supersededBySelfIntro)
        assertNull(late.binding)
        assertNull(late.pendingMessageUuid)
        assertFalse(late.applyToSession)
        assertEquals("SELF_INTRO", state.result(id)?.decision)
        assertEquals(SpeakerId.OWNER_MALE, state.result(id)?.speakerId)
    }

    @Test
    fun `消息DB失败不消费pending且可用同结果重试`() {
        val state = SpeakerTurnCoordinator()
        state.resetSession()
        val id = state.allocateTurn()
        state.attribute(binding(3L, 1, id, "s3", "s3_t1"), "message-1", 1000L)
        val result = turn(id, SpeakerId.OWNER_MALE, "MATCH")

        assertEquals("message-1", state.complete(result, 3L, 1, 1001L).pendingMessageUuid)
        state.consumePendingAttribution(id, false)
        assertEquals("message-1", state.complete(result, 3L, 1, 1002L).pendingMessageUuid)
        state.consumePendingAttribution(id, true)
        assertNull(state.complete(result, 3L, 1, 1003L).pendingMessageUuid)
    }

    @Test
    fun `保护数据与旧会话任务均禁止学习和bootstrap`() {
        var currentSession = 11L
        var currentGeneration = 5
        val task = SpeakerTaskContext(false, 11L, 5) { sid, gen ->
            sid == currentSession && gen == currentGeneration
        }
        val bootstrap = PendingBootstrap(FloatArray(2), 1000L, task)
        assertTrue(task.canMutate())
        assertTrue(bootstrap.isValidAt(2000L))

        currentGeneration = 6
        assertFalse(task.canMutate())
        assertFalse(bootstrap.isValidAt(2000L))
        currentGeneration = 5
        currentSession = 12L
        assertFalse(task.canMutate())

        val protectedTask = SpeakerTaskContext(true, 12L, 5) { sid, gen ->
            sid == currentSession && gen == currentGeneration
        }
        assertFalse(protectedTask.canMutate())
        assertFalse(PendingBootstrap(FloatArray(2), 1000L, protectedTask).isValidAt(2000L))
    }
}
