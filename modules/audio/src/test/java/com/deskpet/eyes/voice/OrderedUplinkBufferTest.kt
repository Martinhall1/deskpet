package com.deskpet.eyes.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrderedUplinkBufferTest {
    @Test
    fun `正常发送按序接受且没有重复缺失`() {
        val queue = OrderedUplinkBuffer(sessionId = 1, captureGeneration = 1, maxBytes = 6400, maxWaitMs = 3000)
        val sent = ArrayList<Long>()
        for (seq in 1L..10L) {
            assertTrue(queue.offer(frame(1, 1, seq), nowMs = seq * 20))
            assertEquals(OrderedUplinkBuffer.FlushResult.COMPLETE, queue.flush({ sent += it.frameSequence; true }, nowMs = 1000))
        }
        assertEquals((1L..10L).toList(), sent)
        assertEquals(0, queue.stats().droppedFrames)
        assertEquals(10L, queue.stats().lastAcceptedFrameSequence)
        assertEquals(1, queue.stats().lastAcceptedCaptureGeneration)
    }

    @Test
    fun `底层接受后的诊断异常不导致重发且后续帧有序`() {
        val queue = OrderedUplinkBuffer(1, 1, 6400, 3000)
        for (seq in 1L..3L) queue.offer(frame(1, 1, seq), seq)
        val accepted = ArrayList<Long>()
        var throwAfterAccept = true
        fun runFlush() = queue.flush(sender = { frame ->
            accepted += frame.frameSequence
            true
        }, nowMs = 100, afterAccept = { frame ->
            if (throwAfterAccept && frame.frameSequence == 1L) {
                throwAfterAccept = false
                throw IllegalStateException("after_accept_diagnostic")
            }
        })

        val first = runFlush()
        val second = runFlush()
        assertEquals(listOf(1L, 2L, 3L), accepted)
        assertEquals(OrderedUplinkBuffer.FlushResult.COMPLETE, first)
        assertEquals(OrderedUplinkBuffer.FlushResult.EMPTY, second)
        assertEquals(emptyList<Long>(), queue.pendingSequences())
        assertEquals(0, queue.stats().rejectedAttempts)
    }

    @Test
    fun `flush诊断记录锁内耗时帧数及恢复期间入队丢弃`() {
        var nowNanos = 0L
        val queue = OrderedUplinkBuffer(
            1, 1, maxBytes = 1920, maxWaitMs = 3000, nanoTime = { nowNanos },
        )
        for (seq in 1L..2L) {
            assertTrue(queue.offer(frame(1, 1, seq).copy(wasBuffered = true), seq))
        }
        val accepted = ArrayList<Long>()
        val result = queue.flush(sender = { frame ->
            accepted += frame.frameSequence
            nowNanos += 100
            true
        }, nowMs = 100, afterAccept = { frame ->
            nowNanos += 20
            when (frame.frameSequence) {
                1L -> {
                    assertTrue(queue.offer(frame(1, 1, 3), 100))
                    assertTrue(queue.offer(frame(1, 1, 4), 100))
                }
                2L -> {
                    assertTrue(queue.offer(frame(1, 1, 5), 100))
                    assertTrue(queue.offer(frame(1, 1, 6), 100))
                }
            }
        })

        assertEquals(OrderedUplinkBuffer.FlushResult.COMPLETE, result)
        assertEquals(listOf(1L, 2L, 4L, 5L, 6L), accepted)
        var stats = queue.stats()
        assertEquals(600L, stats.lastFlushDurationNanos)
        assertEquals(600L, stats.maxFlushDurationNanos)
        assertEquals(5, stats.lastFlushAcceptedFrames)
        assertEquals(5, stats.maxRecoveryAcceptedFrames)
        assertEquals(3200L, stats.maxRecoveryAcceptedBytes)
        assertEquals(4L, stats.recoveryEnqueuedFramesTotal)
        assertEquals(1L, stats.recoveryDroppedFramesTotal)
        assertEquals(1L, stats.droppedFrames)
        assertEquals(0, stats.pendingFrames)

        assertTrue(queue.offer(frame(1, 1, 7), 120))
        assertEquals(OrderedUplinkBuffer.FlushResult.COMPLETE, queue.flush({
            nowNanos += 5
            true
        }, 120))
        stats = queue.stats()
        assertEquals(5L, stats.lastFlushDurationNanos)
        assertEquals(600L, stats.maxFlushDurationNanos)
        assertEquals(1, stats.lastFlushAcceptedFrames)
        assertEquals(5, stats.maxRecoveryAcceptedFrames)
        assertEquals(4L, stats.recoveryEnqueuedFramesTotal)
        assertEquals(1L, stats.recoveryDroppedFramesTotal)
    }

    @Test
    fun `首帧拒收后保留队首后续帧不能越过`() {
        val queue = OrderedUplinkBuffer(1, 1, 6400, 3000)
        val attempts = ArrayList<Long>()
        queue.offer(frame(1, 1, 1), 20)
        queue.offer(frame(1, 1, 2), 40)
        assertEquals(OrderedUplinkBuffer.FlushResult.BACKPRESSURED, queue.flush({ attempts += it.frameSequence; false }, 60))
        queue.offer(frame(1, 1, 3), 60)
        assertEquals(OrderedUplinkBuffer.FlushResult.BACKPRESSURED, queue.flush({ attempts += it.frameSequence; it.frameSequence != 1L }, 80))
        assertEquals(listOf(1L, 1L), attempts)
        assertEquals(3, queue.stats().pendingFrames)
        assertEquals(OrderedUplinkBuffer.FlushResult.COMPLETE, queue.flush({ attempts += it.frameSequence; true }, 100))
        assertEquals(listOf(1L, 1L, 1L, 2L, 3L), attempts)
        assertEquals(listOf(1L, 2L, 3L), attempts.distinct())
    }

    @Test
    fun `连续拒收ready延迟和短暂中断恢复后顺序不变`() {
        val queue = OrderedUplinkBuffer(7, 3, 6400, 3000)
        for (seq in 1L..8L) queue.offer(frame(7, 3, seq), seq * 20)
        repeat(3) {
            assertEquals(OrderedUplinkBuffer.FlushResult.BACKPRESSURED, queue.flush({ false }, 200))
        }
        val accepted = ArrayList<Long>()
        queue.setBuffering(false)
        assertEquals(OrderedUplinkBuffer.FlushResult.COMPLETE, queue.flush({ accepted += it.frameSequence; true }, 300))
        assertEquals((1L..8L).toList(), accepted)
    }

    @Test
    fun `容量和等待时间溢出只丢弃明确最旧帧`() {
        val queue = OrderedUplinkBuffer(1, 1, maxBytes = 1280, maxWaitMs = 170)
        queue.offer(frame(1, 1, 1), 0)
        queue.offer(frame(1, 1, 2), 20)
        queue.offer(frame(1, 1, 3), 40)
        assertEquals(listOf("capacity"), queue.takeDropEvents().map { it.reason })
        assertEquals(listOf(2L, 3L), queue.pendingSequences())
        queue.offer(frame(1, 1, 4), 200)
        assertEquals(listOf("expired"), queue.takeDropEvents().map { it.reason })
        assertEquals(listOf(3L, 4L), queue.pendingSequences())
        assertEquals(2, queue.stats().droppedFrames)
    }

    @Test
    fun `跨会话与旧代次帧在入队前隔离`() {
        val queue = OrderedUplinkBuffer(10, 2, 6400, 3000)
        assertFalse(queue.offer(frame(9, 2, 99), 0))
        assertFalse(queue.offer(frame(10, 1, 100), 0))
        assertTrue(queue.offer(frame(10, 2, 1), 0))
        assertEquals(listOf("cross_session", "stale_generation"), queue.takeDropEvents().map { it.reason })
        val sent = ArrayList<Long>()
        queue.flush({ sent += it.frameSequence; true }, 10)
        assertEquals(listOf(1L), sent)
    }

    @Test
    fun `取消立即清空并阻止迟到的旧帧补发`() {
        val queue = OrderedUplinkBuffer(10, 2, 6400, 3000)
        queue.offer(frame(10, 2, 1), 0)
        queue.cancel("privacy")
        assertEquals(0, queue.stats().pendingFrames)
        assertEquals(listOf("privacy"), queue.takeDropEvents().map { it.reason })
        assertFalse(queue.offer(frame(10, 2, 2), 20, sessionValid = false))
        assertEquals(listOf("cancelled"), queue.takeDropEvents().map { it.reason })
        assertEquals(OrderedUplinkBuffer.FlushResult.CANCELLED, queue.flush({ true }, 20))
    }

    @Test
    fun `flush与新实时入队串行时无乱序`() {
        val queue = OrderedUplinkBuffer(1, 1, 64000, 3000)
        for (seq in 1L..20L) queue.offer(frame(1, 1, seq), seq)
        val sent = ArrayList<Long>()
        val worker = Thread {
            queue.flush({ frame ->
                if (frame.frameSequence == 10L) {
                    for (seq in 21L..30L) queue.offer(frame(1, 1, seq), 100 + seq)
                }
                sent += frame.frameSequence
                true
            }, 200)
        }
        worker.start()
        worker.join(2000)
        assertFalse(worker.isAlive)
        assertEquals((1L..30L).toList(), sent)
    }

    @Test
    fun `flush期间隐私或安静取消立即终止后续发送且不算网络拒收`() {
        val queue = OrderedUplinkBuffer(10, 2, 6400, 3000)
        for (seq in 1L..5L) queue.offer(frame(10, 2, seq), seq)
        var privacy = false
        val sent = ArrayList<Long>()
        val result = queue.flush(sender = {
            sent += it.frameSequence
            privacy = true
            true
        }, nowMs = 100, cancelCheck = { if (privacy) "privacy_mode" else "" })
        assertEquals(OrderedUplinkBuffer.FlushResult.CANCELLED, result)
        assertEquals(listOf(1L), sent)
        assertEquals(0, queue.stats().pendingFrames)
        assertEquals(0, queue.stats().rejectedAttempts)
        assertEquals(listOf("privacy_mode"), queue.takeDropEvents().map { it.reason }.distinct())
        assertFalse(queue.offer(frame(10, 2, 6), 120))
    }

    @Test
    fun `重建连接沿用同会话队列但新会话必须清空旧PCM`() {
        val queue = OrderedUplinkBuffer(1, 1, 6400, 3000)
        queue.offer(frame(1, 1, 1), 0)
        queue.setBuffering(true)
        queue.offer(frame(1, 1, 2), 20)
        queue.setBuffering(false)
        val sent = ArrayList<Long>()
        queue.flush({ sent += it.frameSequence; true }, 40)
        assertEquals(listOf(1L, 2L), sent)
        queue.beginSession(2, 3, "new_session")
        assertFalse(queue.offer(frame(1, 1, 3), 60))
        assertTrue(queue.offer(frame(2, 3, 1), 60))
        queue.flush({ sent += it.frameSequence; true }, 80)
        assertEquals(listOf(1L, 2L, 1L), sent)
    }

    private fun frame(session: Long, generation: Int, sequence: Long, sessionValid: Boolean = true) = UplinkFrame(
        sessionId = session,
        turnId = "t1",
        captureGeneration = generation,
        frameSequence = sequence,
        capturedAtMonoMs = sequence * 20,
        pcmStartSample = (sequence - 1) * 320,
        source = "realtime",
        pcm = ByteArray(640) { (sequence and 0xff).toByte() },
        rawPeak = 100,
        processedPeak = 200,
        gain = 2f,
        playing = false,
        sessionValid = sessionValid,
    )
}
