package com.deskpet.eyes.voice

/** AudioTrack 已写入但播放头尚未播出的时长；避免用视觉音量估算实际上行门控。 */
internal fun remainingPlaybackMs(writtenBytes: Long, playbackHeadPosition: Int, sampleRate: Int = 24000): Long {
    if (sampleRate <= 0 || playbackHeadPosition < 0) return 0L
    val remainingFrames = (writtenBytes / 2L - playbackHeadPosition.toLong()).coerceAtLeast(0L)
    return remainingFrames * 1000L / sampleRate
}

/** 视觉音量只驱动表情；上行门控继续服从实际播放头。 */
@Suppress("UNUSED_PARAMETER")
internal fun playbackActiveAfterVisualLevel(currentlyPlaying: Boolean, remainingMs: Long, visualLevel: Float): Boolean {
    return currentlyPlaying && remainingMs > 0L
}

internal fun shouldBlockPlaybackUplink(halfDuplex: Boolean, playing: Boolean): Boolean = halfDuplex && playing

/** flush会重置AudioTrack播放头，因此尾窗必须使用当前播放代次的写入量。 */
internal data class AudioWriteSlice(
    val offset: Int,
    val size: Int,
)

internal fun audioWriteSlice(total: Int, remaining: Int, partialWritten: Int): AudioWriteSlice {
    require(total in 1..remaining) { "total=$total remaining=$remaining" }
    require(partialWritten in 0 until total) { "partialWritten=$partialWritten total=$total" }
    val size = remaining.coerceAtMost(total - partialWritten)
    return AudioWriteSlice(offset = partialWritten, size = size)
}

class PlaybackWriteClock {
    private var generationBytes: Long = 0L
    private var wallBaseBytes: Long = 0L
    private var wallStartedAtMs: Long = 0L

    @Synchronized fun onWriteStarted(nowMs: Long, playbackHeadPosition: Int) {
        val headRemaining = remainingPlaybackMs(generationBytes, playbackHeadPosition)
        if (wallStartedAtMs == 0L || headRemaining <= 0L && wallRemainingMs(nowMs) <= 0L) {
            // 连续分片共享自然时长起点；真正播完后再次出现的新分片属于新播放段，空闲间隔不计时。
            wallBaseBytes = generationBytes
            wallStartedAtMs = nowMs
        }
    }

    @Synchronized fun onWritten(bytes: Int) {
        if (bytes > 0) generationBytes += bytes
    }

    @Synchronized fun onFlush() {
        generationBytes = 0L
        wallBaseBytes = 0L
        wallStartedAtMs = 0L
    }

    @Synchronized fun currentGenerationBytes(): Long = generationBytes

    /**
     * vivo 的播放头可能在一个缓冲区周期内追平写入量，但对应 PCM 尚未按采样率播完。
     * 实际播放头与未播 PCM 的自然时长下限取较晚者；二者都结束时不附加任何固定等待。
     */
    @Synchronized fun remainingMs(playbackHeadPosition: Int, nowMs: Long, sampleRate: Int = 24000): Long {
        return maxOf(
            remainingPlaybackMs(generationBytes, playbackHeadPosition, sampleRate),
            wallRemainingMs(nowMs, sampleRate),
        )
    }

    private fun wallRemainingMs(nowMs: Long, sampleRate: Int = 24000): Long {
        if (sampleRate <= 0 || wallStartedAtMs <= 0L) return 0L
        val durationMs = (generationBytes - wallBaseBytes) / 2L * 1000L / sampleRate
        return (wallStartedAtMs + durationMs - nowMs).coerceAtLeast(0L)
    }
}

internal fun countClippedPcm16(bytes: ByteArray, len: Int): Int {
    var count = 0
    var i = 0
    while (i + 1 < len) {
        val sample = (bytes[i].toInt() and 0xFF) or (bytes[i + 1].toInt() shl 8)
        if (sample >= 32700 || sample <= -32700) count++
        i += 2
    }
    return count
}
