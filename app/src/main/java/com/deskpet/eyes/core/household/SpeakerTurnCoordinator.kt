package com.deskpet.eyes.core.household

/** 声纹轮次、转录与采集坐标的纯内存协调器；由 VoiceSession 主线程串行调用。 */
internal class SpeakerTurnCoordinator {
    data class Binding(
        val sessionId: Long,
        val generation: Int,
        val turnId: Int,
        val captureSessionKey: String,
        val turnKey: String,
        val createdAt: Long,
    ) {
        val key: String get() = "$sessionId:$generation:$turnId"
    }

    data class Completion(
        val binding: Binding? = null,
        val applyToSession: Boolean = false,
        val pendingMessageUuid: String? = null,
        val applyIdentity: Boolean = false,
        val supersededBySelfIntro: Boolean = false,
    )

    data class SelfIntroCompletion(
        val binding: Binding?,
        val pendingMessageUuid: String?,
    )

    private data class PendingMessage(val uuid: String, val createdAt: Long)

    private var turnSeq = 0
    var currentTurnId = 0
        private set
    private val turnLog = ArrayDeque<SpeakerTurn>()
    private val pendingAttribution = HashMap<Int, PendingMessage>()
    private val bindings = HashMap<String, Binding>()
    private var lastAppliedSpeakerTurnId = 0

    /** turnSeq 保持进程内单调递增；旧 binding 保留给迟到结果归档，会话状态必须清零。 */
    fun resetSession() {
        currentTurnId = 0
        turnLog.clear()
        pendingAttribution.clear()
        lastAppliedSpeakerTurnId = 0
    }

    fun clearPendingAttribution() = pendingAttribution.clear()

    fun transcriptTurnId(collecting: Boolean): Int = if (collecting) turnSeq + 1 else turnSeq

    fun allocateTurn(): Int {
        turnSeq++
        currentTurnId = turnSeq
        return turnSeq
    }

    fun result(turnId: Int): SpeakerTurn? = turnLog.firstOrNull { it.turnId == turnId }

    fun snapshot(): List<SpeakerTurn> = turnLog.toList()

    /** 最终转录必须先取得真实 capture turnKey，再在这里登记同一不可变坐标。 */
    fun attribute(binding: Binding, messageUuid: String, now: Long): SpeakerTurn? {
        if (binding.turnId <= 0) return null
        prune(now)
        if (binding.captureSessionKey.isNotBlank() && binding.turnKey.isNotBlank()) {
            bindings[binding.key] = binding
        }
        result(binding.turnId)?.let { return it }
        pendingAttribution[binding.turnId] = PendingMessage(messageUuid, now)
        return null
    }

    fun complete(
        turn: SpeakerTurn,
        submittedSessionId: Long,
        submittedGeneration: Int,
        now: Long,
        sessionIsCurrent: Boolean = true,
    ): Completion {
        val binding = bindings.remove("$submittedSessionId:$submittedGeneration:${turn.turnId}")
        pruneBindings(now)
        val existing = result(turn.turnId)
        if (existing?.decision == "SELF_INTRO") {
            return Completion(supersededBySelfIntro = true)
        }
        if (!sessionIsCurrent) {
            return Completion(binding = binding)
        }

        // 同轮普通重试只保留一个结果；pending 消息仍在时允许重试 DB 回写。
        turnLog.removeAll { it.turnId == turn.turnId }
        turnLog.add(turn)
        while (turnLog.size > 10) turnLog.removeFirst()
        prunePending(now)
        val pendingUuid = pendingAttribution[turn.turnId]?.uuid
        val applyIdentity = existing == null && turn.turnId > lastAppliedSpeakerTurnId
        if (applyIdentity) lastAppliedSpeakerTurnId = turn.turnId
        return Completion(
            binding = binding,
            applyToSession = true,
            pendingMessageUuid = pendingUuid,
            applyIdentity = applyIdentity,
        )
    }

    /** SELF_INTRO 是该 turn 的身份终态；同 tid 的普通迟到结果不得再覆盖。 */
    fun finalizeSelfIntro(turn: SpeakerTurn, sessionId: Long, generation: Int): SelfIntroCompletion {
        val binding = bindings.remove("$sessionId:$generation:${turn.turnId}")
        turnLog.removeAll { it.turnId == turn.turnId }
        turnLog.add(turn)
        while (turnLog.size > 10) turnLog.removeFirst()
        lastAppliedSpeakerTurnId = maxOf(lastAppliedSpeakerTurnId, turn.turnId)
        return SelfIntroCompletion(binding, pendingAttribution[turn.turnId]?.uuid)
    }

    /** 只有消息 DB 已确认更新，或结果无需归属（UNKNOWN）时才消费 pending。 */
    fun consumePendingAttribution(turnId: Int, writeSucceeded: Boolean) {
        if (writeSucceeded) pendingAttribution.remove(turnId)
    }

    private fun prune(now: Long) {
        pruneBindings(now)
        prunePending(now)
    }

    private fun pruneBindings(now: Long) {
        bindings.entries.removeAll { now - it.value.createdAt > 60_000L }
    }

    private fun prunePending(now: Long) {
        pendingAttribution.entries.removeAll { now - it.value.createdAt > 60_000L }
    }

}
