package com.deskpet.eyes.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioTimingTest {
    @Test
    fun `播放头追平后不再阻塞上行`() {
        assertEquals(100, remainingPlaybackMs(writtenBytes = 4800, playbackHeadPosition = 0))
        assertEquals(50, remainingPlaybackMs(writtenBytes = 4800, playbackHeadPosition = 1200))
        assertEquals(0, remainingPlaybackMs(writtenBytes = 4800, playbackHeadPosition = 2400))
        assertEquals(0, remainingPlaybackMs(writtenBytes = 4800, playbackHeadPosition = 2600))
    }

    @Test
    fun `flush后新回答按新代次结束并恢复上行门控`() {
        val clock = PlaybackWriteClock()
        clock.onWritten(4800)
        assertEquals(100, remainingPlaybackMs(clock.currentGenerationBytes(), 0))
        clock.onFlush()
        assertEquals(0, remainingPlaybackMs(clock.currentGenerationBytes(), 0))
        clock.onWritten(4800)
        assertEquals(100, remainingPlaybackMs(clock.currentGenerationBytes(), 0))
        assertEquals(0, remainingPlaybackMs(clock.currentGenerationBytes(), 2400))
    }

    @Test
    fun `削波统计按小端十六位采样而不是有符号字节`() {
        val samples = intArrayOf(0, 32700, -32700, 1000, 32767)
        val bytes = ByteArray(samples.size * 2)
        samples.forEachIndexed { index, value ->
            bytes[index * 2] = (value and 0xFF).toByte()
            bytes[index * 2 + 1] = ((value shr 8) and 0xFF).toByte()
        }
        assertEquals(3, countClippedPcm16(bytes, bytes.size))
    }
}
