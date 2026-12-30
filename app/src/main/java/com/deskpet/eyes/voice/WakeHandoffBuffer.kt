package com.deskpet.eyes.voice

/** 唤醒后允许保留的帧；唤醒前PCM不进入此缓存。 */
data class WakeHandoffFrame(
    val pcm: ByteArray,
    val capturedAtMonoMs: Long,
    val frameSequence: Long,
    val pcmStartSample: Long,
    val rawPeak: Int,
    val processedPeak: Int,
    val gain: Float,
)

/** 唤醒命中帧及后续帧的有界交接缓存；drain 与 append 串行，不丢原始采集坐标。 */
class WakeHandoffBuffer(private val maxBytes: Int) {
    private val frames = ArrayDeque<WakeHandoffFrame>()
    private var bytes = 0
    private var nextSequence = 0L
    private var nextSample = 0L
    var droppedBytes: Long = 0L
        private set

    @Synchronized
    fun append(
        pcm: ByteArray,
        capturedAtMonoMs: Long,
        rawPeak: Int = 0,
        processedPeak: Int = 0,
        gain: Float = 1f,
    ) {
        if (pcm.isEmpty()) return
        nextSequence++
        frames.addLast(WakeHandoffFrame(pcm.copyOf(), capturedAtMonoMs, nextSequence, nextSample, rawPeak, processedPeak, gain))
        nextSample += pcm.size / 2
        bytes += pcm.size
        while (bytes > maxBytes && frames.isNotEmpty()) {
            val removed = frames.removeFirst()
            bytes -= removed.pcm.size
            droppedBytes += removed.pcm.size
        }
    }

    @Synchronized
    fun drainFrames(): List<WakeHandoffFrame> {
        val out = frames.toList()
        frames.clear()
        bytes = 0
        return out
    }

    /** Desktop/兼容调用仍可取拼接字节；新KWS路径使用drainFrames保留坐标。 */
    @Synchronized
    fun drain(): ByteArray {
        val selected = drainFrames()
        if (selected.isEmpty()) return ByteArray(0)
        val out = ByteArray(selected.sumOf { it.pcm.size })
        var offset = 0
        for (frame in selected) {
            System.arraycopy(frame.pcm, 0, out, offset, frame.pcm.size)
            offset += frame.pcm.size
        }
        return out
    }

    @Synchronized
    fun clear() {
        frames.clear()
        bytes = 0
        droppedBytes = 0
        nextSequence = 0
        nextSample = 0
    }

    @Synchronized
    fun sizeBytes(): Int = bytes
}
