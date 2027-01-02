package com.deskpet.eyes.voice

import java.io.File
import kotlin.math.sqrt

/** 离线真实 WAV 回放；生产算法只引用 app/main 的 SoftwareAgc，不在 Python 重新实现。 */
object AgcReplayCli {
    private data class Variant(val id: String, val mode: AgcMode, val maxGain: Float)
    private val variants = listOf(
        Variant("A_legacy_24x", AgcMode.LEGACY, 24f),
        Variant("B_legacy_safe_24x", AgcMode.LEGACY_SAFE, 24f),
        Variant("C_asymmetric_24x", AgcMode.ASYMMETRIC, 24f),
        Variant("D_asymmetric_soft_24x", AgcMode.ASYMMETRIC_SOFT, 24f),
        Variant("E_legacy_safe_4x", AgcMode.LEGACY_SAFE, 4f),
        Variant("E_legacy_safe_8x", AgcMode.LEGACY_SAFE, 8f),
        Variant("E_asymmetric_8x", AgcMode.ASYMMETRIC, 8f),
        Variant("F_original", AgcMode.BYPASS, 24f),
    )

    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 2) { "usage: AgcReplayCli <case_id<TAB>path manifest> <output_dir>" }
        val manifest = File(args[0])
        val destination = File(args[1]).apply { mkdirs() }
        val summary = File(destination, "kotlin_summary.csv")
        summary.writeText("case_id,variant,input_path,output_path,sample_rate,samples,duration_ms,raw_peak,output_peak,raw_rms,output_rms,hard_clipped_samples,peak_protected_samples,peak_protected_frames,soft_limited_samples,process_avg_ns,process_max_ns,frames\n")
        manifest.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val columns = line.split('\t', limit = 2)
            require(columns.size == 2) { "bad manifest line" }
            replay(columns[0], File(columns[1]), destination, summary)
        }
    }

    private fun replay(caseId: String, input: File, destination: File, summary: File) {
        val wav = readWav(input)
        val rate = wav.sampleRate
        require(rate == 16000) { "16kHz required: $input" }
        val original = wav.pcm
        for (variant in variants) {
            val agc = SoftwareAgc(AgcConfig(maxGain = variant.maxGain, targetPeak = 7000f), variant.mode)
            val processed = original.copyOf()
            val caseDir = File(destination, caseId).apply { mkdirs() }
            val frameFile = File(caseDir, "${variant.id}_frames.csv")
            var protectedFrames = 0L
            var totalProtected = 0L
            var totalClipped = 0L
            var totalSoft = 0L
            var totalNs = 0L
            var maxNs = 0L
            var rawSquare = 0.0
            var outSquare = 0.0
            var rawPeak = 0
            var outPeak = 0
            var sequence = 0L
            frameFile.bufferedWriter().use { writer ->
                writer.write("frame_sequence,pcm_start_sample,sample_count,raw_peak,output_peak,requested_gain,gain,previous_gain,noise_floor,speech_active,peak_protected_samples,hard_clipped_samples,soft_limited_samples,process_ns,raw_rms,output_rms\n")
                var offset = 0
                var sampleStart = 0L
                while (offset + 1 < original.size) {
                    val n = minOf(640, original.size - offset)
                    val frame = original.copyOfRange(offset, offset + n)
                    val rawRms = rms(frame)
                    val stats = agc.process(frame, n, playbackActive = false)
                    val outRms = rms(frame)
                    System.arraycopy(frame, 0, processed, offset, n)
                    writer.write(buildString {
                        append(sequence).append(',').append(sampleStart).append(',').append(stats.sampleCount)
                        append(',').append(stats.rawPeak).append(',').append(stats.outputPeak)
                        append(',').append(stats.requestedGain).append(',').append(stats.gain).append(',').append(stats.previousGain)
                        append(',').append(stats.noiseFloor).append(',').append(stats.speechActive)
                        append(',').append(stats.peakProtectedSamples).append(',').append(stats.hardClippedSamples)
                        append(',').append(stats.softLimitedSamples).append(',').append(stats.processNanos)
                        append(',').append(rawRms).append(',').append(outRms).append('\n')
                    })
                    if (stats.peakProtectedSamples > 0) protectedFrames++
                    totalProtected += stats.peakProtectedSamples
                    totalClipped += stats.hardClippedSamples
                    totalSoft += stats.softLimitedSamples
                    totalNs += stats.processNanos
                    maxNs = maxOf(maxNs, stats.processNanos)
                    rawSquare += rawRms * rawRms * stats.sampleCount
                    outSquare += outRms * outRms * stats.sampleCount
                    rawPeak = maxOf(rawPeak, stats.rawPeak)
                    outPeak = maxOf(outPeak, stats.outputPeak)
                    sequence++
                    sampleStart += stats.sampleCount
                    offset += n
                }
            }
            val output = File(caseDir, "${variant.id}.wav")
            writeWav(output, processed, rate)
            val samples = original.size / 2
            val row = listOf(
                caseId, variant.id, input.absolutePath, output.absolutePath, rate.toString(), samples.toString(),
                (samples * 1000.0 / rate).toString(), rawPeak.toString(), outPeak.toString(),
                sqrt(rawSquare / samples).toString(), sqrt(outSquare / samples).toString(), totalClipped.toString(),
                totalProtected.toString(), protectedFrames.toString(), totalSoft.toString(),
                (if (sequence > 0) totalNs / sequence else 0).toString(), maxNs.toString(), sequence.toString(),
            )
            summary.appendText(row.joinToString(",") { csv(it) } + "\n")
        }
    }

    private fun csv(value: String): String = "\"${value.replace("\"", "\"\"")}\""

    internal data class WavData(val sampleRate: Int, val pcm: ByteArray)

    internal fun readWav(file: File): WavData {
        val bytes = file.readBytes()
        require(bytes.size >= 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE")
        var offset = 12
        var rate = 0
        var channels = 0
        var bits = 0
        var data: ByteArray? = null
        while (offset + 8 <= bytes.size) {
            val size = le32(bytes, offset + 4)
            require(size >= 0 && offset + 8L + size <= bytes.size) { "invalid WAV chunk" }
            when (String(bytes, offset, 4)) {
                "fmt " -> {
                    require(size >= 16)
                    channels = le16(bytes, offset + 10)
                    rate = le32(bytes, offset + 12)
                    bits = le16(bytes, offset + 22)
                }
                "data" -> data = bytes.copyOfRange(offset + 8, offset + 8 + size)
            }
            offset += 8 + size + (size and 1)
        }
        require(rate > 0 && channels == 1 && bits == 16 && data != null) { "PCM16 mono WAV required" }
        return WavData(rate, data)
    }

    internal fun writeWav(file: File, pcm: ByteArray, sampleRate: Int) {
        val header = ByteArray(44)
        fun text(offset: Int, value: String) {
            for (i in value.indices) header[offset + i] = value[i].code.toByte()
        }
        fun dword(offset: Int, value: Int) {
            for (i in 0 until 4) header[offset + i] = ((value shr (8 * i)) and 0xff).toByte()
        }
        fun word(offset: Int, value: Int) {
            header[offset] = (value and 0xff).toByte()
            header[offset + 1] = ((value shr 8) and 0xff).toByte()
        }
        text(0, "RIFF"); dword(4, 36 + pcm.size); text(8, "WAVE"); text(12, "fmt ")
        dword(16, 16); word(20, 1); word(22, 1); dword(24, sampleRate); dword(28, sampleRate * 2)
        word(32, 2); word(34, 16); text(36, "data"); dword(40, pcm.size)
        file.outputStream().buffered().use { it.write(header); it.write(pcm) }
    }

    private fun le16(bytes: ByteArray, offset: Int) =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun le32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or ((bytes[offset + 3].toInt() and 0xff) shl 24)

    private fun rms(pcm: ByteArray): Double {
        var sum = 0.0
        var count = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = SoftwareAgc.readSample(pcm, i)
            sum += sample.toDouble() * sample
            count++
            i += 2
        }
        return if (count > 0) sqrt(sum / count) else 0.0
    }
}
