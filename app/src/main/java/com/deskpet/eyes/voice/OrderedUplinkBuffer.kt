package com.deskpet.eyes.voice

/** 一帧音频从采集到本地 WebSocket 队列的统一标识；接受不代表云端已接收。 */
data class UplinkFrame(
    val sessionId: Long,
    val turnId: String,
    val captureGeneration: Int,
    val frameSequence: Long,
    val capturedAtMonoMs: Long,
    val pcmStartSample: Long,
    val source: String,
    val pcm: ByteArray,
    val rawPeak: Int,
    val processedPeak: Int,
    val gain: Float,
    val playing: Boolean,
    val wasBuffered: Boolean = false,
    val sessionValid: Boolean = true,
) {
    val sampleCount: Int get() = pcm.size / 2
}

data class UplinkDropEvent(
    val sessionId: Long,
    val captureGeneration: Int,
    val frameSequence: Long,
    val source: String,
    val bytes: Int,
    val reason: String,
)

data class UplinkBufferStats(
    val pendingFrames: Int,
    val pendingBytes: Int,
    val droppedFrames: Long,
    val droppedBytes: Long,
    val acceptedFrames: Long,
    val rejectedAttempts: Long,
    val lastAcceptedFrameSequence: Long = 0L,
    val lastAcceptedCaptureGeneration: Int = 0,
    val lastAcceptedSource: String = "",
    val cancelled: Boolean,
    val buffering: Boolean,
    val lastFlushDurationNanos: Long = 0L,
    val maxFlushDurationNanos: Long = 0L,
    val lastFlushAcceptedFrames: Int = 0,
    val maxRecoveryAcceptedFrames: Int = 0,
    val maxRecoveryAcceptedBytes: Long = 0L,
    val recoveryEnqueuedFramesTotal: Long = 0L,
    val recoveryDroppedFramesTotal: Long = 0L,
)

/**
 * 有界有序 FIFO：发送器接受后才移除队首；拒收帧保留，后续帧不得越过。
 * 所有公共方法串行化，发送器必须是本地非阻塞入队操作。
 */
class OrderedUplinkBuffer(
    var sessionId: Long,
    var captureGeneration: Int,
    private val maxBytes: Int,
    private val maxWaitMs: Long,
    private val nanoTime: () -> Long = { System.nanoTime() },
) {
    enum class FlushResult { COMPLETE, BACKPRESSURED, BUFFERING, CANCELLED, EMPTY }

    private data class Node(val frame: UplinkFrame, val enqueuedAtMs: Long)
    private val queue = ArrayDeque<Node>()
    private val drops = ArrayList<UplinkDropEvent>()
    private var pendingBytes = 0
    private var droppedFrames = 0L
    private var droppedBytes = 0L
    private var acceptedFrames = 0L
    private var rejectedAttempts = 0L
    private var lastAcceptedFrameSequence = 0L
    private var lastAcceptedCaptureGeneration = 0
    private var lastAcceptedSource = ""
    private var cancelled = false
    private var buffering = false
    private var enqueuedFrames = 0L
    private var lastFlushDurationNanos = 0L
    private var maxFlushDurationNanos = 0L
    private var lastFlushAcceptedFrames = 0
    private var maxRecoveryAcceptedFrames = 0
    private var maxRecoveryAcceptedBytes = 0L
    private var recoveryEnqueuedFramesTotal = 0L
    private var recoveryDroppedFramesTotal = 0L

    @Synchronized
    fun beginSession(newSessionId: Long, newCaptureGeneration: Int, reason: String = "new_session") {
        clearPending(reason)
        sessionId = newSessionId
        captureGeneration = newCaptureGeneration
        droppedFrames = 0
        droppedBytes = 0
        acceptedFrames = 0
        rejectedAttempts = 0
        lastAcceptedFrameSequence = 0
        lastAcceptedCaptureGeneration = 0
        lastAcceptedSource = ""
        cancelled = false
        buffering = false
        enqueuedFrames = 0
        lastFlushDurationNanos = 0
        maxFlushDurationNanos = 0
        lastFlushAcceptedFrames = 0
        maxRecoveryAcceptedFrames = 0
        maxRecoveryAcceptedBytes = 0
        recoveryEnqueuedFramesTotal = 0
        recoveryDroppedFramesTotal = 0
    }

    @Synchronized
    fun setBuffering(value: Boolean) {
        buffering = value
    }

    @Synchronized
    fun offer(frame: UplinkFrame, nowMs: Long, sessionValid: Boolean = frame.sessionValid): Boolean {
        val invalidReason = when {
            cancelled -> "cancelled"
            !sessionValid -> "cancelled"
            frame.sessionId != sessionId -> "cross_session"
            frame.captureGeneration != captureGeneration -> "stale_generation"
            frame.pcm.isEmpty() -> "empty"
            else -> ""
        }
        if (invalidReason.isNotEmpty()) {
            recordDrop(frame, invalidReason)
            return false
        }
        expire(nowMs)
        if (frame.pcm.size > maxBytes) {
            recordDrop(frame, "frame_too_large")
            return false
        }
        while (pendingBytes + frame.pcm.size > maxBytes && queue.isNotEmpty()) {
            removeFirst("capacity")
        }
        queue.addLast(Node(frame, nowMs))
        pendingBytes += frame.pcm.size
        enqueuedFrames++
        return true
    }

    /**
     * sender 仅报告本地发送是否接受；接受后先出队/统计，再隔离执行 afterAccept。
     * 耗时覆盖整个 @Synchronized 方法体，等价于本次锁持有时间，不包含等待取锁时间。
     */
    @Synchronized
    fun flush(
        sender: (UplinkFrame) -> Boolean,
        nowMs: Long,
        cancelCheck: () -> String = { "" },
        afterAccept: (UplinkFrame) -> Unit = {},
    ): FlushResult {
        val startedAtNanos = nanoTime()
        val enqueuedAtStart = enqueuedFrames
        val droppedAtStart = droppedFrames
        var acceptedThisFlush = 0
        var acceptedBytesThisFlush = 0L
        var recovery = false
        try {
            if (cancelled) return FlushResult.CANCELLED
            if (buffering) return if (queue.isEmpty()) FlushResult.EMPTY else FlushResult.BUFFERING
            expire(nowMs)
            if (queue.isEmpty()) return FlushResult.EMPTY
            recovery = queue.size > 1 || queue.first().frame.wasBuffered
            while (queue.isNotEmpty()) {
                // 主线程可能正在等待本锁；Volatile策略状态仍须在每次本地发送前检查。
                val cancelReason = cancelCheck()
                if (cancelReason.isNotEmpty()) {
                    cancel(cancelReason)
                    return FlushResult.CANCELLED
                }
                val node = queue.first()
                val accepted = try { sender(node.frame) } catch (_: Exception) { false }
                if (!accepted) {
                    rejectedAttempts++
                    return FlushResult.BACKPRESSURED
                }
                queue.removeFirst()
                pendingBytes -= node.frame.pcm.size
                acceptedFrames++
                acceptedThisFlush++
                acceptedBytesThisFlush += node.frame.pcm.size
                lastAcceptedFrameSequence = node.frame.frameSequence
                lastAcceptedCaptureGeneration = node.frame.captureGeneration
                lastAcceptedSource = node.frame.source
                try { afterAccept(node.frame) } catch (_: Exception) {
                }
            }
            return FlushResult.COMPLETE
        } finally {
            lastFlushDurationNanos = (nanoTime() - startedAtNanos).coerceAtLeast(0L)
            maxFlushDurationNanos = maxOf(maxFlushDurationNanos, lastFlushDurationNanos)
            lastFlushAcceptedFrames = acceptedThisFlush
            if (recovery) {
                maxRecoveryAcceptedFrames = maxOf(maxRecoveryAcceptedFrames, acceptedThisFlush)
                maxRecoveryAcceptedBytes = maxOf(maxRecoveryAcceptedBytes, acceptedBytesThisFlush)
                recoveryEnqueuedFramesTotal += (enqueuedFrames - enqueuedAtStart).coerceAtLeast(0L)
                recoveryDroppedFramesTotal += (droppedFrames - droppedAtStart).coerceAtLeast(0L)
            }
        }
    }

    @Synchronized
    fun cancel(reason: String) {
        clearPending(reason)
        cancelled = true
    }

    private fun clearPending(reason: String) {
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            pendingBytes -= node.frame.pcm.size
            recordDrop(node.frame, reason)
        }
    }

    private fun expire(nowMs: Long) {
        while (queue.isNotEmpty() && nowMs - queue.first().enqueuedAtMs > maxWaitMs) {
            removeFirst("expired")
        }
    }

    private fun removeFirst(reason: String) {
        val node = queue.removeFirst()
        pendingBytes -= node.frame.pcm.size
        recordDrop(node.frame, reason)
    }

    private fun recordDrop(frame: UplinkFrame, reason: String) {
        droppedFrames++
        droppedBytes += frame.pcm.size
        drops.add(UplinkDropEvent(frame.sessionId, frame.captureGeneration, frame.frameSequence, frame.source, frame.pcm.size, reason))
    }

    @Synchronized
    fun takeDropEvents(): List<UplinkDropEvent> {
        val out = drops.toList()
        drops.clear()
        return out
    }

    @Synchronized
    fun pendingSequences(): List<Long> = queue.map { it.frame.frameSequence }

    @Synchronized
    fun stats(): UplinkBufferStats = UplinkBufferStats(
        pendingFrames = queue.size,
        pendingBytes = pendingBytes,
        droppedFrames = droppedFrames,
        droppedBytes = droppedBytes,
        acceptedFrames = acceptedFrames,
        rejectedAttempts = rejectedAttempts,
        lastAcceptedFrameSequence = lastAcceptedFrameSequence,
        lastAcceptedCaptureGeneration = lastAcceptedCaptureGeneration,
        lastAcceptedSource = lastAcceptedSource,
        cancelled = cancelled,
        buffering = buffering,
        lastFlushDurationNanos = lastFlushDurationNanos,
        maxFlushDurationNanos = maxFlushDurationNanos,
        lastFlushAcceptedFrames = lastFlushAcceptedFrames,
        maxRecoveryAcceptedFrames = maxRecoveryAcceptedFrames,
        maxRecoveryAcceptedBytes = maxRecoveryAcceptedBytes,
        recoveryEnqueuedFramesTotal = recoveryEnqueuedFramesTotal,
        recoveryDroppedFramesTotal = recoveryDroppedFramesTotal,
    )
}
