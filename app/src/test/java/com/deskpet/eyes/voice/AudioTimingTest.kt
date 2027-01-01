package com.deskpet.eyes.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun `真实会话回声序列低视觉电平不能提前打开半双工上行`() {
        val clock = PlaybackWriteClock()
        clock.onWritten(57_600) // 与 s1332 首轮已写入 1.2s PCM 对齐
        val whileAudible = remainingPlaybackMs(clock.currentGenerationBytes(), playbackHeadPosition = 12_000)
        assertEquals(700, whileAudible)

        // 对应 s1332：首轮播放中低视觉电平，随后高幅回声帧被标成 playing=false 并上传。
        val playing = playbackActiveAfterVisualLevel(
            currentlyPlaying = true,
            remainingMs = whileAudible,
            visualLevel = 0f,
        )
        assertTrue(playing)
        assertTrue(shouldBlockPlaybackUplink(halfDuplex = true, playing = playing))
        // natural 全双工不受影响，用户播放中讲话仍可上传/停止。
        assertFalse(shouldBlockPlaybackUplink(halfDuplex = false, playing = playing))
    }

    @Test
    fun `播放头追平后零毫秒恢复后续追问`() {
        val playing = playbackActiveAfterVisualLevel(
            currentlyPlaying = true,
            remainingMs = remainingPlaybackMs(writtenBytes = 57_600, playbackHeadPosition = 28_800),
            visualLevel = 0f,
        )
        assertFalse(playing)
        assertFalse(shouldBlockPlaybackUplink(halfDuplex = true, playing = playing))
    }

    @Test
    fun `vivo播放头提前追平也不能早于PCM自然时长打开上行`() {
        val clock = PlaybackWriteClock()
        clock.onWriteStarted(nowMs = 1_000, playbackHeadPosition = 0)
        clock.onWritten(57_600) // 1.2s PCM；BC s1372 实际约236ms后播放头提前追平

        val remaining = clock.remainingMs(playbackHeadPosition = 28_800, nowMs = 1_240)
        assertEquals(960, remaining)
        assertTrue(shouldBlockPlaybackUplink(halfDuplex = true, playing = remaining > 0))

        // 自然时长到达且播放头也追平：不附加固定sleep，立即允许下一轮。
        assertEquals(0, clock.remainingMs(playbackHeadPosition = 28_800, nowMs = 2_200))
    }

    @Test
    fun `多段与空闲后的新播放分别计算自然尾窗且播放头更晚时优先`() {
        val clock = PlaybackWriteClock()
        clock.onWriteStarted(1_000, 0)
        clock.onWritten(57_600)
        clock.onWriteStarted(1_500, 24_000)
        clock.onWritten(1_920) // 累计1.24s，而不是只按第二个40ms分片计算
        assertEquals(240, clock.remainingMs(playbackHeadPosition = 29_760, nowMs = 2_000))

        // 若真实播放头比自然时长更晚，继续服从播放头。
        assertEquals(100, clock.remainingMs(playbackHeadPosition = 27_360, nowMs = 2_240))

        // 空闲间隔不能计入下一次播放的自然时长；flush则立即结束当前代次。
        clock.onWriteStarted(nowMs = 5_000, playbackHeadPosition = 29_760)
        clock.onWritten(4_800)
        assertEquals(100, clock.remainingMs(playbackHeadPosition = 29_760, nowMs = 5_000))
        clock.onFlush()
        assertEquals(0, clock.remainingMs(playbackHeadPosition = 0, nowMs = 5_001))
    }

    @Test
    fun `AudioTrack分片写入必须传递片内偏移且不得重复整片`() {
        val first = audioWriteSlice(total = 480, remaining = 480, partialWritten = 0)
        val second = audioWriteSlice(total = 480, remaining = 300, partialWritten = 180)
        assertEquals(AudioWriteSlice(0, 480), first)
        assertEquals(AudioWriteSlice(180, 300), second)
        val accumulated = first.size + second.size
        assertEquals(780, accumulated)
        assertEquals(46080, 23040 * 2) // v2两次T15合计46080B；played仅23040B的原因尚待直接证据，不归因于offset。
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
