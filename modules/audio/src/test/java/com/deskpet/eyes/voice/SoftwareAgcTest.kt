package com.deskpet.eyes.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sin

class SoftwareAgcTest {
    private val config = AgcConfig(maxGain = 24f, targetPeak = 7000f)

    @Test
    fun `旧算法二十四倍增益后突然大声会新增硬削波`() {
        val agc = SoftwareAgc(config, AgcMode.LEGACY)
        repeat(2) { agc.process(frame(320, 8), 640) }
        repeat(30) { agc.process(frame(320, 250), 640) }
        assertTrue(agc.gain > 20f)
        val stats = agc.process(frame(320, 5000), 640)
        assertTrue(stats.gain > 6f)
        assertTrue(stats.hardClippedSamples > 0)
    }

    @Test
    fun `峰值保护在突强帧当帧生效且不硬削波`() {
        for (mode in listOf(AgcMode.LEGACY_SAFE, AgcMode.ASYMMETRIC, AgcMode.ASYMMETRIC_SOFT)) {
            val agc = SoftwareAgc(config, mode)
            repeat(2) { agc.process(frame(320, 8), 640) }
            repeat(30) { agc.process(frame(320, 250), 640) }
            val stats = agc.process(frame(320, 5000), 640)
            assertTrue(mode.name, stats.outputPeak <= config.safePeak)
            assertEquals(mode.name, 0, stats.hardClippedSamples)
            assertTrue(mode.name, stats.peakProtectedSamples > 0)
            assertTrue(mode.name, stats.gain <= config.safePeak / 5000f)
        }
    }

    @Test
    fun `极值静音奇数字节和异常长度均安全处理`() {
        val input = pcm(intArrayOf(0, -32768, 32767, -1, 1, 0)) + byteArrayOf(0x55)
        for (mode in AgcMode.entries) {
            val bytes = input.copyOf()
            val stats = SoftwareAgc(config, mode).process(bytes, bytes.size)
            assertEquals(mode.name, 6, stats.sampleCount)
            assertEquals(mode.name, 32768, stats.rawPeak)
            if (mode != AgcMode.LEGACY && mode != AgcMode.BYPASS) {
                assertTrue(mode.name, stats.outputPeak <= config.safePeak)
                assertEquals(mode.name, 0, stats.hardClippedSamples)
            }
            assertEquals(0x55.toByte(), bytes.last())
        }
        val empty = SoftwareAgc(config, AgcMode.LEGACY_SAFE).process(ByteArray(0), 0)
        assertEquals(0, empty.rawPeak)
        assertEquals(0, empty.outputPeak)
    }

    @Test
    fun `静音不会持续提升增益且底噪不被推到人声电平`() {
        val agc = SoftwareAgc(config, AgcMode.ASYMMETRIC)
        repeat(250) {
            val stats = agc.process(frame(320, 8), 640)
            assertTrue(stats.gain <= 1.0001f)
            assertTrue(stats.outputPeak <= 8)
        }
        repeat(100) { agc.process(frame(320, 20), 640) }
        assertTrue(agc.gain <= 1.0001f)
    }

    @Test
    fun `轻声可以上升增益且大声后快速下降小声后缓慢恢复`() {
        val agc = SoftwareAgc(config, AgcMode.ASYMMETRIC)
        repeat(2) { agc.process(frame(320, 8), 640) }
        repeat(80) { agc.process(frame(320, 100), 640) }
        val quietGain = agc.gain
        assertTrue(quietGain > 4f)
        agc.process(frame(320, 5000), 640)
        val loudGain = agc.gain
        assertTrue(loudGain < quietGain / 2)
        val beforeRecovery = agc.gain
        agc.process(frame(320, 100), 640)
        assertTrue(agc.gain > beforeRecovery)
        assertTrue((agc.gain - beforeRecovery) / (config.maxGain - beforeRecovery) <= 0.0501f)
    }

    @Test
    fun `连续讲话和突发噪声不产生数值溢出或新增满幅`() {
        val agc = SoftwareAgc(config, AgcMode.ASYMMETRIC)
        var maxProcessNs = 0L
        repeat(1500) { index ->
            val peak = when {
                index % 200 == 0 -> 30000
                index % 97 == 0 -> 12000
                index % 11 < 7 -> 500 + index % 300
                else -> 30
            }
            val stats = agc.process(frame(320, peak, sine = true), 640)
            maxProcessNs = maxOf(maxProcessNs, stats.processNanos)
            assertTrue(stats.outputPeak <= config.safePeak)
            assertEquals(0, stats.hardClippedSamples)
        }
        assertTrue(maxProcessNs > 0)
    }

    @Test
    fun `播放帧旁路上行增益且播放结束立即讲话受峰值保护`() {
        val agc = SoftwareAgc(config, AgcMode.ASYMMETRIC)
        repeat(50) { agc.process(frame(320, 200), 640) }
        val before = agc.gain
        val playback = frame(320, 1000)
        val original = playback.copyOf()
        agc.process(playback, playback.size, playbackActive = true)
        assertTrue(playback.contentEquals(original))
        assertEquals(before, agc.gain, 0.0001f)
        val stats = agc.process(frame(320, 10000), 640)
        assertTrue(stats.outputPeak <= config.safePeak)
        assertEquals(0, stats.hardClippedSamples)
    }

    @Test
    fun `旁路保留原始PCM用于实验对照`() {
        val original = frame(320, 250, sine = true)
        val processed = original.copyOf()
        val stats = SoftwareAgc(config, AgcMode.BYPASS).process(processed, processed.size)
        assertTrue(original.contentEquals(processed))
        assertEquals(1f, stats.gain, 0f)
        assertEquals(stats.rawPeak, stats.outputPeak)
    }

    private fun frame(samples: Int, peak: Int, sine: Boolean = false): ByteArray {
        val values = IntArray(samples) { i ->
            if (sine) (sin(2.0 * Math.PI * 220.0 * i / 16000.0) * peak).toInt()
            else if (i % 2 == 0) peak else -peak
        }
        return pcm(values)
    }

    private fun pcm(samples: IntArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i]
            out[i * 2] = (v and 0xff).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }
}
