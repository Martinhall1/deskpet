package com.deskpet.eyes.core.household

/** 识别提交时的副作用快照；识别结果本身仍可迟到归档，但学习与 bootstrap 必须重新验证坐标。 */
class SpeakerTaskContext(
    val protectedDataAtSubmit: Boolean,
    val sessionId: Long,
    val generation: Int,
    private val isCurrent: (sessionId: Long, generation: Int) -> Boolean,
) {
    fun canMutate(): Boolean = !protectedDataAtSubmit && isCurrent(sessionId, generation)
}

internal data class PendingBootstrap(
    val embedding: FloatArray,
    val createdAt: Long,
    val taskContext: SpeakerTaskContext,
) {
    fun isValidAt(now: Long): Boolean =
        now - createdAt <= 15_000L && taskContext.canMutate()
}
