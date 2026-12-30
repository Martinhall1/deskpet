package com.deskpet.eyes.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class AgcReplayCliTest {
    @Test
    fun `CLI使用逐帧生产算法且旁路逐字节一致`() {
        val dir = Files.createTempDirectory("agc-replay").toFile()
        val pcm = ByteArray(16000)
        for (i in 0 until pcm.size / 2) {
            val value = if (i < 1000) 100 else if (i < 1400) 5000 else 300
            pcm[i * 2] = (value and 0xff).toByte()
            pcm[i * 2 + 1] = ((value shr 8) and 0xff).toByte()
        }
        val input = java.io.File(dir, "input.wav")
        AgcReplayCli.writeWav(input, pcm, 16000)
        val manifest = java.io.File(dir, "manifest.tsv").apply { writeText("known\t${input.absolutePath}\n") }
        val output = java.io.File(dir, "out")
        AgcReplayCli.main(arrayOf(manifest.absolutePath, output.absolutePath))
        val originalOut = java.io.File(output, "known/F_original.wav")
        val decoded = AgcReplayCli.readWav(originalOut).pcm
        assertArrayEquals(pcm, decoded)
        val lines = java.io.File(output, "kotlin_summary.csv").readLines()
        assertEquals(9, lines.size)
        assertTrue(lines.any { it.startsWith("\"known\",\"B_legacy_safe_24x\"") })
        assertTrue(java.io.File(output, "known/C_asymmetric_24x_frames.csv").readLines().size > 2)
    }
}
