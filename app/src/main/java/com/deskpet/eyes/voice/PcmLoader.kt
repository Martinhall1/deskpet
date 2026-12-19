package com.deskpet.eyes.voice

/**
 * Debug 测试音频加载：把 WAV / 裸 PCM 转成协议要求的「16kHz 单声道 PCM16」。
 * 只用于自动化测试注入，不参与产品功能。
 */
object PcmLoader {

    /** @return 16k 单声道 PCM16；无法解析返回 null。 */
    fun to16kMonoPcm16(raw: ByteArray): ByteArray? {
        if (raw.size < 16) return null
        val isWav = raw.size >= 44 &&
            String(raw, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(raw, 8, 4, Charsets.US_ASCII) == "WAVE"
        if (!isWav) return raw // 视为已是 16k 单声道裸 PCM

        var channels = 1
        var sampleRate = 16000
        var bits = 16
        var dataOffset = -1
        var dataSize = 0
        var pos = 12
        while (pos + 8 <= raw.size) {
            val id = String(raw, pos, 4, Charsets.US_ASCII)
            val size = le32(raw, pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    channels = le16(raw, body + 2)
                    sampleRate = le32(raw, body + 4)
                    bits = le16(raw, body + 14)
                }

                "data" -> {
                    dataOffset = body
                    dataSize = minOf(size, raw.size - body)
                }
            }
            pos = body + size + (size and 1)
        }
        if (dataOffset < 0 || dataSize <= 0 || bits != 16) return null

        // 先降混为单声道
        val frames = dataSize / (2 * channels)
        val mono = ShortArray(frames)
        for (i in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) {
                sum += le16(raw, dataOffset + (i * channels + c) * 2).toShort().toInt()
            }
            mono[i] = (sum / channels).toShort()
        }
        if (sampleRate == AudioEngine.SAMPLE_RATE_IN) return shortToBytes(mono)

        // 线性插值重采样到 16k
        val outFrames = (frames.toLong() * AudioEngine.SAMPLE_RATE_IN / sampleRate).toInt()
        val out = ShortArray(outFrames)
        for (i in 0 until outFrames) {
            val src = i.toDouble() * sampleRate / AudioEngine.SAMPLE_RATE_IN
            val i0 = src.toInt().coerceIn(0, frames - 1)
            val i1 = (i0 + 1).coerceAtMost(frames - 1)
            val frac = src - i0
            out[i] = (mono[i0] * (1 - frac) + mono[i1] * frac).toInt().toShort()
        }
        return shortToBytes(out)
    }

    private fun shortToBytes(data: ShortArray): ByteArray {
        val out = ByteArray(data.size * 2)
        for (i in data.indices) {
            val v = data[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun le16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)
}
