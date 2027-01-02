package com.deskpet.eyes.voice

import kotlin.math.abs
import kotlin.math.tanh

/** 可回滚的生产/实验策略；LEGACY 仅用于离线复现旧缺陷，不应作为生产默认值。 */
enum class AgcMode(val id: String) {
    LEGACY("legacy"),
    LEGACY_SAFE("legacy_safe"),
    ASYMMETRIC("asymmetric"),
    ASYMMETRIC_SOFT("asymmetric_soft"),
    BYPASS("bypass");

    companion object {
        fun from(id: String?): AgcMode = entries.firstOrNull { it.id.equals(id?.trim(), ignoreCase = true) } ?: LEGACY_SAFE
    }
}

data class AgcConfig(
    val maxGain: Float = 24f,
    val targetPeak: Float = 7000f,
    val safePeak: Int = 30000,
    val softKnee: Int = 24000,
)

/** 可变统计对象由 SoftwareAgc 复用；调用方不得跨帧保存引用。 */
class AgcFrameStats {
    var rawPeak: Int = 0
        internal set
    var outputPeak: Int = 0
        internal set
    var sampleCount: Int = 0
        internal set
    var requestedGain: Float = 1f
        internal set
    var gain: Float = 1f
        internal set
    var previousGain: Float = 1f
        internal set
    var noiseFloor: Double = 0.0
        internal set
    var speechActive: Boolean = false
        internal set
    var peakProtectedSamples: Int = 0
        internal set
    var hardClippedSamples: Int = 0
        internal set
    var softLimitedSamples: Int = 0
        internal set
    var processNanos: Long = 0
        internal set
}

/**
 * Android/JVM 共用的 PCM16LE 软件 AGC。process 不分配帧对象、不做 IO/网络/锁等待。
 * 峰值保护逐采样执行，可正确处理 -32768；ASYMMETRIC 在帧内渐变以降低增益跳变。
 */
class SoftwareAgc(var config: AgcConfig, var mode: AgcMode) {
    var gain: Float = 1f
        private set
    var noiseFloor: Double = 0.0
        private set
    private var speechHangoverFrames = 0
    val last = AgcFrameStats()

    fun reset() {
        gain = 1f
        noiseFloor = 0.0
        speechHangoverFrames = 0
    }

    fun process(pcm: ByteArray, len: Int, playbackActive: Boolean = false): AgcFrameStats {
        val started = System.nanoTime()
        val safeLen = len.coerceIn(0, pcm.size)
        val samples = safeLen / 2
        var rawPeak = 0
        var i = 0
        while (i + 1 < safeLen) {
            val sample = readSample(pcm, i)
            val magnitude = if (sample < 0) -sample else sample
            if (magnitude > rawPeak) rawPeak = magnitude
            i += 2
        }
        val previous = gain
        var requested = 1f
        var active = false
        if (!playbackActive && mode != AgcMode.BYPASS) {
            when (mode) {
                AgcMode.LEGACY, AgcMode.LEGACY_SAFE -> {
                    updateLegacyTarget(rawPeak)
                    requested = lastRequested
                    active = lastSpeechLike
                }
                AgcMode.ASYMMETRIC, AgcMode.ASYMMETRIC_SOFT -> {
                    updateAsymmetricTarget(rawPeak)
                    requested = lastRequested
                    active = lastSpeechLike
                }
                AgcMode.BYPASS -> Unit
            }
        }
        if (playbackActive || mode == AgcMode.BYPASS) gain = if (playbackActive) previous else 1f
        val frameCeiling = config.safePeak.coerceIn(1, 32767)
        val frameCap = if (rawPeak > 0) frameCeiling.toFloat() / rawPeak else config.maxGain
        val unprotectedGain = gain
        val targetGain = when (mode) {
            AgcMode.LEGACY -> gain
            AgcMode.BYPASS -> 1f
            else -> if (playbackActive) 1f else minOf(gain, frameCap)
        }
        gain = when {
            playbackActive -> previous
            mode == AgcMode.BYPASS -> 1f
            else -> targetGain
        }

        var outputPeak = 0
        var protectedSamples = 0
        var clippedSamples = 0
        var softSamples = 0
        i = 0
        var sampleIndex = 0
        while (i + 1 < safeLen) {
            val sample = readSample(pcm, i)
            var sampleGain = targetGain
            if ((mode == AgcMode.ASYMMETRIC || mode == AgcMode.ASYMMETRIC_SOFT) && !playbackActive && samples > 1) {
                val start = previous.coerceAtMost(frameCap)
                sampleGain = start + (targetGain - start) * sampleIndex.toFloat() / (samples - 1)
            }
            if (mode != AgcMode.LEGACY && mode != AgcMode.BYPASS && !playbackActive && sample != 0) {
                val magnitude = if (sample < 0) -sample else sample
                val sampleCap = frameCeiling.toFloat() / magnitude
                if (sampleGain > sampleCap || unprotectedGain > sampleCap) {
                    if (sampleGain > sampleCap) sampleGain = sampleCap
                    protectedSamples++
                }
            }
            var scaled = sample * sampleGain
            if ((mode == AgcMode.ASYMMETRIC_SOFT) && !playbackActive && abs(scaled) > config.softKnee) {
                scaled = softLimit(scaled, config.softKnee, frameCeiling)
                softSamples++
            }
            if (scaled > 32767f || scaled < -32768f) clippedSamples++
            val value = scaled.toInt().coerceIn(-32768, 32767)
            writeSample(pcm, i, value)
            val outMagnitude = if (value < 0) -value else value
            if (outMagnitude > outputPeak) outputPeak = outMagnitude
            i += 2
            sampleIndex++
        }
        return last.apply {
            this.rawPeak = rawPeak
            this.outputPeak = outputPeak
            this.sampleCount = samples
            this.requestedGain = requested
            this.gain = targetGain
            this.previousGain = previous
            this.noiseFloor = noiseFloor
            this.speechActive = active
            this.peakProtectedSamples = protectedSamples
            this.hardClippedSamples = clippedSamples
            this.softLimitedSamples = softSamples
            this.processNanos = System.nanoTime() - started
        }
    }

    private var lastRequested = 1f
    private var lastSpeechLike = false

    private fun updateLegacyTarget(rawPeak: Int) {
        if (noiseFloor <= 0.0) noiseFloor = maxOf(rawPeak.toDouble(), 8.0)
        val speechLike = rawPeak > maxOf(40.0, noiseFloor * 2.2) && rawPeak <= 6000
        val want = if (speechLike) (config.targetPeak / rawPeak).coerceIn(1f, config.maxGain) else 1f
        if (!speechLike) updateNoiseFloor(rawPeak)
        gain += (want - gain) * 0.25f
        lastRequested = want
        lastSpeechLike = speechLike
    }

    private fun updateAsymmetricTarget(rawPeak: Int) {
        if (noiseFloor <= 0.0) noiseFloor = maxOf(rawPeak.toDouble(), 8.0)
        val speechNow = rawPeak > maxOf(40.0, noiseFloor * 2.2)
        if (speechNow) speechHangoverFrames = 10
        val active = speechNow || speechHangoverFrames > 0
        val want = when {
            speechNow -> (config.targetPeak / rawPeak).coerceIn(1f, config.maxGain)
            speechHangoverFrames > 0 -> gain.coerceIn(1f, config.maxGain)
            else -> 1f
        }
        if (!speechNow && speechHangoverFrames > 0) speechHangoverFrames--
        if (!active) updateNoiseFloor(rawPeak)
        // 强信号优先快降；提升增益约 500ms 时间常数，避免噪声泵升和相邻帧突变。
        val alpha = when {
            rawPeak > 6000 && want < gain -> 0.75f
            want < gain -> 0.45f
            else -> 0.04f
        }
        gain += (want - gain) * alpha
        lastRequested = want
        lastSpeechLike = active
    }

    private fun updateNoiseFloor(rawPeak: Int) {
        noiseFloor = if (rawPeak < noiseFloor) noiseFloor * 0.9 + rawPeak * 0.1 else noiseFloor * 0.995 + rawPeak * 0.005
        if (noiseFloor < 8.0) noiseFloor = 8.0
    }

    private fun softLimit(value: Float, knee: Int, ceiling: Int): Float {
        val sign = if (value < 0) -1f else 1f
        val magnitude = abs(value)
        val range = (ceiling - knee).coerceAtLeast(1).toFloat()
        val compressed = knee + range * tanh((magnitude - knee) / range)
        return sign * compressed.coerceAtMost(ceiling.toFloat())
    }

    companion object {
        internal fun readSample(pcm: ByteArray, offset: Int): Int =
            ((pcm[offset].toInt() and 0xff) or (pcm[offset + 1].toInt() shl 8)).toShort().toInt()

        internal fun writeSample(pcm: ByteArray, offset: Int, value: Int) {
            pcm[offset] = (value and 0xff).toByte()
            pcm[offset + 1] = ((value shr 8) and 0xff).toByte()
        }
    }
}
