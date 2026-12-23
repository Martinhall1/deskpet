package com.deskpet.bench

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** WAV 读取/写入（16-bit PCM），统一重采样到 16k 单声道。 */
object Wav {
    class Data(val samples: FloatArray, val sampleRate: Int)

    fun read(path: File, targetRate: Int = 16000): Data {
        val b = path.readBytes()
        require(b.size > 44 && String(b, 0, 4, Charsets.US_ASCII) == "RIFF") { "not wav: ${path.name}" }
        var pos = 12
        var fmtTag = 1
        var channels = 1
        var rate = 16000
        var bits = 16
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4, Charsets.US_ASCII)
            val size = le32(b, pos + 4)
            if (id == "fmt ") {
                fmtTag = le16(b, pos + 8)
                channels = le16(b, pos + 10)
                rate = le32(b, pos + 12)
                bits = le16(b, pos + 22)
            } else if (id == "data") {
                dataOff = pos + 8
                dataLen = minOf(size, b.size - dataOff)
                break
            }
            pos += 8 + size + (size and 1)
        }
        require(dataOff >= 0) { "no data chunk" }
        val bytesPer = bits / 8
        val frames = dataLen / (bytesPer * channels)
        val mono = FloatArray(frames)
        val buf = ByteBuffer.wrap(b, dataOff, dataLen).order(ByteOrder.LITTLE_ENDIAN)
        if (bits == 16) {
            for (i in 0 until frames) {
                var s = 0f
                for (c in 0 until channels) s += buf.short.toFloat() / 32768f
                mono[i] = s / channels
            }
        } else if (bits == 8) {
            for (i in 0 until frames) {
                var s = 0f
                for (c in 0 until channels) s += (buf.get().toInt() - 128) / 128f
                mono[i] = s / channels
            }
        } else {
            throw IllegalArgumentException("unsupported bits=$bits")
        }
        if (rate == targetRate) return Data(mono, rate)
        return Data(resample(mono, rate, targetRate), targetRate)
    }

    fun resample(src: FloatArray, from: Int, to: Int): FloatArray {
        if (from == to) return src
        val outLen = (src.size.toLong() * to / from).toInt()
        val out = FloatArray(outLen)
        val step = from.toDouble() / to
        for (i in 0 until outLen) {
            val p = i * step
            val i0 = p.toInt()
            val frac = (p - i0).toFloat()
            val a = src.getOrElse(i0) { 0f }
            val c = src.getOrElse(i0 + 1) { a }
            out[i] = a + (c - a) * frac
        }
        return out
    }

    fun write(path: File, samples: FloatArray, sampleRate: Int) {
        val n = samples.size
        val buf = ByteBuffer.allocate(44 + n * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.put("RIFF".toByteArray())
        buf.putInt(36 + n * 2)
        buf.put("WAVEfmt ".toByteArray())
        buf.putInt(16)
        buf.putShort(1)
        buf.putShort(1)
        buf.putInt(sampleRate)
        buf.putInt(sampleRate * 2)
        buf.putShort(2)
        buf.putShort(16)
        buf.put("data".toByteArray())
        buf.putInt(n * 2)
        for (s in samples) {
            val v = (s * 32767f).roundToInt().coerceIn(-32768, 32767)
            buf.putShort(v.toShort())
        }
        path.writeBytes(buf.array())
    }

    fun pcm16ToFloat(pcm: ByteArray): FloatArray {
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val n = pcm.size / 2
        val out = FloatArray(n)
        for (i in 0 until n) out[i] = buf.short / 32768f
        return out
    }

    private fun le16(b: ByteArray, off: Int): Int = (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8)
    private fun le32(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xff) or ((b[off + 1].toInt() and 0xff) shl 8) or
            ((b[off + 2].toInt() and 0xff) shl 16) or ((b[off + 3].toInt() and 0xff) shl 24)
}
