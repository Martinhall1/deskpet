package com.deskpet.eyes.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class WakeHandoffBufferTest {
    @Test
    fun `命中帧先缓存再通知且drain后到达的帧不会丢失或乱序`() {
        val buffer = WakeHandoffBuffer(maxBytes = 12800)
        buffer.append(byteArrayOf(1, 1), 0)
        val beforeDrain = buffer.drain()
        buffer.append(byteArrayOf(2, 2), 20)
        buffer.append(byteArrayOf(3, 3), 40)
        assertArrayEquals(byteArrayOf(1, 1), beforeDrain)
        assertArrayEquals(byteArrayOf(2, 2, 3, 3), buffer.drain())
        assertEquals(0, buffer.droppedBytes)
    }

    @Test
    fun `交接帧保留原始时间帧号采样位置与增益`() {
        val buffer = WakeHandoffBuffer(maxBytes = 12800)
        buffer.append(byteArrayOf(1, 1), 100, rawPeak = 10, processedPeak = 20, gain = 2f)
        buffer.append(byteArrayOf(2, 2, 3, 3), 120, rawPeak = 11, processedPeak = 22, gain = 2f)
        val frames = buffer.drainFrames()
        assertEquals(2, frames.size)
        assertEquals(1L, frames[0].frameSequence)
        assertEquals(2L, frames[1].frameSequence)
        assertEquals(0L, frames[0].pcmStartSample)
        assertEquals(1L, frames[1].pcmStartSample)
        assertEquals(120, frames[1].capturedAtMonoMs)
        assertEquals(11, frames[1].rawPeak)
        assertEquals(22, frames[1].processedPeak)
        assertEquals(2f, frames[1].gain, 0f)
    }

    @Test
    fun `交接缓存有界且溢出原因可观测`() {
        val buffer = WakeHandoffBuffer(maxBytes = 4)
        buffer.append(byteArrayOf(1, 1), 0)
        buffer.append(byteArrayOf(2, 2), 20)
        buffer.append(byteArrayOf(3, 3), 40)
        assertArrayEquals(byteArrayOf(2, 2, 3, 3), buffer.drain())
        assertEquals(2, buffer.droppedBytes)
    }
}
