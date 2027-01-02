package com.deskpet.eyes.voice

/** AudioEngine 每帧复用；需要异步保存或入队时必须复制字段，禁止保留此对象引用。 */
class AudioFrameMetadata {
    var sessionId: Long = -1L
    var turnId: String = ""
    var captureGeneration: Int = 0
    var frameSequence: Long = 0L
    var capturedAtMonoMs: Long = 0L
    var pcmStartSample: Long = 0L
    var sampleCount: Int = 0
    var source: String = "realtime"
    var gain: Float = 1f
    var rawPeak: Int = 0
    var processedPeak: Int = 0
    var playing: Boolean = false
    var buffered: Boolean = false
    var gated: Boolean = false
    var queued: Boolean = false
    var webSocketAccepted: Boolean = false
    var dropReason: String = ""
    var processNanos: Long = 0L
}
