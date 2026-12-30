package com.deskpet.eyes.voice

/** AudioTrack 已写入但播放头尚未播出的时长；避免用视觉音量估算实际上行门控。 */
internal fun remainingPlaybackMs(writtenBytes: Long, playbackHeadPosition: Int, sampleRate: Int = 24000): Long {
    if (sampleRate <= 0 || playbackHeadPosition < 0) return 0L
    val remainingFrames = (writtenBytes / 2L - playbackHeadPosition.toLong()).coerceAtLeast(0L)
    return remainingFrames * 1000L / sampleRate
}

/** flush会重置AudioTrack播放头，因此尾窗必须使用当前播放代次的写入量。 */
internal class PlaybackWriteClock {
    private var generationBytes: Long = 0L

    @Synchronized fun onWritten(bytes: Int) {
        if (bytes > 0) generationBytes += bytes
    }

    @Synchronized fun onFlush() {
        generationBytes = 0L
    }

    @Synchronized fun currentGenerationBytes(): Long = generationBytes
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
