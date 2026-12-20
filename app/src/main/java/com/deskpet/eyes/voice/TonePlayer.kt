package com.deskpet.eyes.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlin.math.PI
import kotlin.math.sin

/**
 * 本地测试音（600Hz，0.8 秒）。
 *
 * 用途有二：
 * 1. 用户判断「听不到声音」是播放通路还是云端问题；
 * 2. 调试时对着麦克风放一声，用 MIC_PEAK 验证拾音电平（声学回环自测）。
 */
object TonePlayer {

    fun play(freq: Double = 600.0, ms: Int = 800, amplitude: Int = 14000): Boolean = try {
        val sr = 24000
        val n = sr * ms / 1000
        val buf = ByteArray(n * 2)
        for (i in 0 until n) {
            val v = (sin(2 * PI * freq * i / sr) * amplitude).toInt()
            buf[i * 2] = (v and 0xFF).toByte()
            buf[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(sr)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            buf.size,
            AudioTrack.MODE_STATIC,
            android.media.AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        track.write(buf, 0, buf.size)
        track.play()
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                track.stop()
                track.release()
            } catch (_: Exception) {
            }
        }, (ms + 300).toLong())
        true
    } catch (e: Exception) {
        false
    }
}
