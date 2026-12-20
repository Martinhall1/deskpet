package com.deskpet.eyes.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Phase 3.10 全双工本地声学探针（不连云端、零费用）。
 *
 * 用途：在同一路由（外放媒体）、同一软件增益（1x、不做 AGC）、同一输入 WAV 下，
 * 对比不同 AudioProfile / AEC 开关 / 播放音量时，麦克风回采到的：
 * - 播放前底噪（噪声地板）
 * - 播放期间回声电平（全频 RMS 与 300~3400Hz 人声频段）
 * - 回声相对底噪的抬升、能量型 VAD 误触发帧比例（代理指标）
 * - 逐帧时间线（供工具分析双讲段用户声音是否保留）
 *
 * 结果通过 Debug 通道轮询读取；不保存任何录音。
 */
object DuplexProbe {
    private const val TAG = "DeskPetVoice"
    private const val SAMPLE_RATE = 16000
    private const val FRAME_MS = 20
    private const val PRE_ROLL_MS = 1200
    private const val TAIL_MS = 900

    @Volatile private var busy = false
    @Volatile private var lastResult: String? = null

    fun isBusy(): Boolean = busy

    fun resultJson(): String = """{"ok":true,"pending":$busy,"probe":${lastResult ?: "null"}}"""

    private class Frame(val tMs: Long, val rmsDb: Double, val bandDb: Double, val peak: Int)

    /**
     * @param aecOverride -1 按 profile；0 强制关闭；1 强制开启
     * @param nsOverride  -1 按 profile；0 强制关闭；1 强制开启
     */
    fun start(
        ctx: Context,
        path: String,
        profileId: String,
        volume: Float = 1f,
        aecOverride: Int = -1,
        nsOverride: Int = -1,
    ): String {
        if (busy) return """{"ok":false,"error":"busy"}"""
        val appCtx = ctx.applicationContext
        val file = if (File(path).isAbsolute) File(path) else {
            val ext = appCtx.getExternalFilesDir(null)?.let { File(it, path) }
            if (ext != null && ext.exists()) ext else File(appCtx.filesDir, path)
        }
        if (!file.exists() || !file.canRead()) {
            return """{"ok":false,"error":"file_missing","path":${JSONObject.quote(path)}}"""
        }
        val pcm = PcmLoader.to16kMonoPcm16(file.readBytes())
            ?: return """{"ok":false,"error":"bad_audio_format"}"""
        if (pcm.size < 3200) return """{"ok":false,"error":"too_short"}"""
        val profile = AudioProfile.from(profileId)
        val useAec = when (aecOverride) { 0 -> false; 1 -> true; else -> profile.useAec }
        val useNs = when (nsOverride) { 0 -> false; 1 -> true; else -> profile.useNs }
        val vol = volume.coerceIn(0.05f, 1f)
        busy = true
        lastResult = null
        Thread({
            val res = try {
                runProbe(appCtx, file.name, pcm, profile, useAec, useNs, vol)
            } catch (e: Exception) {
                Log.w(TAG, "DUPLEX_PROBE_FAIL ${e.javaClass.simpleName}: ${e.message}")
                JSONObject().put("ok", false).put("error", "${e.javaClass.simpleName}:${e.message}")
            }
            lastResult = res.toString()
            busy = false
            Log.i(TAG, "DUPLEX_PROBE_DONE ${res.toString().take(400)}")
        }, "deskpet-duplex-probe").apply { isDaemon = true; start() }
        return """{"ok":true,"started":true,"file":${JSONObject.quote(file.name)},"profile":"${profile.id}","volume":$vol,"aec":$useAec,"ns":$useNs}"""
    }

    private fun runProbe(
        ctx: Context,
        fileName: String,
        pcm: ByteArray,
        profile: AudioProfile,
        useAec: Boolean,
        useNs: Boolean,
        volume: Float,
    ): JSONObject {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        am?.mode = AudioManager.MODE_NORMAL
        val frameBytes = SAMPLE_RATE * 2 * FRAME_MS / 1000
        val minIn = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val rec = AudioRecord(
            profile.source,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            max(minIn, frameBytes * 12),
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            try { rec.release() } catch (_: Exception) {}
            return JSONObject().put("ok", false).put("error", "record_init_failed")
        }
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        var aecEnabled = false
        var nsEnabled = false
        val aecAvailable = try { AcousticEchoCanceler.isAvailable() } catch (_: Exception) { false }
        val nsAvailable = try { NoiseSuppressor.isAvailable() } catch (_: Exception) { false }
        if (useAec && aecAvailable) {
            aec = try {
                AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true; aecEnabled = it.enabled }
            } catch (e: Exception) { null }
        }
        if (useNs && nsAvailable) {
            ns = try {
                NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = true; nsEnabled = it.enabled }
            } catch (e: Exception) { null }
        }

        val minOut = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build(),
            max(minOut, SAMPLE_RATE * 2 * 2),
            AudioTrack.MODE_STREAM,
            AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            try { track.release() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
            return JSONObject().put("ok", false).put("error", "track_init_failed")
        }
        track.setVolume(volume)

        val route = try {
            val types = ArrayList<String>()
            am?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.forEach { d -> types.add(d.type.toString()) }
            types.joinToString(",")
        } catch (_: Exception) { "unknown" }
        val mediaVol = try { am?.getStreamVolume(AudioManager.STREAM_MUSIC) ?: -1 } catch (_: Exception) { -1 }

        val frames = ArrayList<Frame>()
        val lock = Object()
        val captureRunning = java.util.concurrent.atomic.AtomicBoolean(true)
        val capThread = Thread({
            try {
                rec.startRecording()
            } catch (e: Exception) {
                Log.w(TAG, "DUPLEX_REC_START_FAIL ${e.javaClass.simpleName}")
                captureRunning.set(false)
                return@Thread
            }
            val buf = ByteArray(frameBytes)
            // 300~3400Hz 近似带通（RBJ bandpass, f0=1010Hz, Q≈0.33）
            val f0 = 1010.0
            val q = 0.33
            val w0 = 2.0 * PI * f0 / SAMPLE_RATE
            val alpha = sin(w0) / (2.0 * q)
            val b0 = alpha
            val b2 = -alpha
            val a0 = 1.0 + alpha
            val a1 = -2.0 * cos(w0)
            val a2 = 1.0 - alpha
            var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
            while (captureRunning.get()) {
                val n = try { rec.read(buf, 0, frameBytes) } catch (_: Exception) { -1 }
                if (n <= 0) continue
                val at = SystemClock.elapsedRealtime()
                var sum = 0.0
                var bandSum = 0.0
                var peak = 0
                var count = 0
                var i = 0
                while (i + 1 < n) {
                    val s = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort().toInt()
                    val a = if (s < 0) -s else s
                    if (a > peak) peak = a
                    sum += (s.toDouble() * s)
                    val x = s.toDouble()
                    val y = (b0 * x + b2 * x2 - a1 * y1 - a2 * y2) / a0
                    x2 = x1; x1 = x
                    y2 = y1; y1 = y
                    bandSum += y * y
                    count++
                    i += 2
                }
                if (count > 0) {
                    val rms = sqrt(sum / count)
                    val bandRms = sqrt(bandSum / count)
                    synchronized(lock) {
                        frames.add(Frame(at, toDb(rms), toDb(bandRms), peak))
                    }
                }
            }
        }, "deskpet-duplex-cap").apply { isDaemon = true; start() }

        // 预录底噪
        Thread.sleep(PRE_ROLL_MS.toLong())
        val playStartAt = SystemClock.elapsedRealtime()
        try {
            track.play()
            var off = 0
            while (off < pcm.size) {
                val n = minOf(frameBytes, pcm.size - off)
                val w = track.write(pcm, off, n, AudioTrack.WRITE_BLOCKING)
                if (w <= 0) break
                off += w
            }
            // 等待最后一帧播完 + 尾部回采
            Thread.sleep(TAIL_MS.toLong())
        } catch (e: Exception) {
            Log.w(TAG, "DUPLEX_PLAY_FAIL ${e.javaClass.simpleName}")
        } finally {
            try { track.pause(); track.flush(); track.stop() } catch (_: Exception) {}
            try { track.release() } catch (_: Exception) {}
            captureRunning.set(false)
            try { rec.stop() } catch (_: Exception) {}
            try { capThread.join(500) } catch (_: Exception) {}
            try { aec?.enabled = false; aec?.release() } catch (_: Exception) {}
            try { ns?.enabled = false; ns?.release() } catch (_: Exception) {}
            try { rec.release() } catch (_: Exception) {}
        }
        val playDurMs = (pcm.size / 2L) * 1000 / SAMPLE_RATE
        val timeline = ArrayList<Frame>()
        synchronized(lock) {
            for (f in frames) {
                timeline.add(Frame(f.tMs - playStartAt, f.rmsDb, f.bandDb, f.peak))
            }
        }

        val pre = timeline.filter { it.tMs < -80 }
        val during = timeline.filter { it.tMs in 0..playDurMs }
        fun avgDb(list: List<Frame>, band: Boolean): Double =
            if (list.isEmpty()) -100.0 else list.map { if (band) it.bandDb else it.rmsDb }.average()
        fun p95(list: List<Frame>, band: Boolean): Double {
            if (list.isEmpty()) return -100.0
            val s = list.map { if (band) it.bandDb else it.rmsDb }.sorted()
            return s[((s.size - 1) * 0.95).toInt().coerceIn(0, s.size - 1)]
        }
        val noiseFloorDb = avgDb(pre, false)
        val noiseBandDb = avgDb(pre, true)
        val echoAvgDb = avgDb(during, false)
        val echoBandAvgDb = avgDb(during, true)
        val echoP95Db = p95(during, false)
        val echoBandP95Db = p95(during, true)
        // 能量型 VAD 代理：高于底噪 10dB 视为「被判为语音」
        val triggerDb = noiseFloorDb + 10.0
        val triggered = during.count { it.rmsDb > triggerDb }
        val triggerRatio = if (during.isNotEmpty()) triggered.toDouble() / during.size else 0.0
        // 双讲/回声连续性：播放期间电平超过底噪+6dB 的帧占比
        val echoFrames = during.count { it.rmsDb > noiseFloorDb + 6.0 }
        val totalSamples = during.size
        val clipCount = during.count { it.peak >= 32700 }
        val out = JSONObject()
        out.put("ok", true)
        out.put("file", fileName)
        out.put("profile", profile.id)
        out.put("source", profile.source)
        out.put("aec_available", aecAvailable)
        out.put("aec_requested", useAec)
        out.put("aec_enabled", aecEnabled)
        out.put("ns_available", nsAvailable)
        out.put("ns_enabled", nsEnabled)
        out.put("volume", (volume * 100).toInt() / 100.0)
        out.put("media_volume_step", mediaVol)
        out.put("route", route)
        out.put("sample_rate", SAMPLE_RATE)
        out.put("play_ms", playDurMs)
        out.put("pre_roll_ms", PRE_ROLL_MS)
        out.put("tail_ms", TAIL_MS)
        out.put("noise_floor_db", round1(noiseFloorDb))
        out.put("noise_band_db", round1(noiseBandDb))
        out.put("echo_avg_db", round1(echoAvgDb))
        out.put("echo_p95_db", round1(echoP95Db))
        out.put("echo_band_avg_db", round1(echoBandAvgDb))
        out.put("echo_band_p95_db", round1(echoBandP95Db))
        out.put("echo_over_noise_db", round1(echoAvgDb - noiseFloorDb))
        out.put("echo_band_over_noise_db", round1(echoBandAvgDb - noiseBandDb))
        out.put("vad_proxy_threshold_db", round1(triggerDb))
        out.put("vad_proxy_trigger_frames", triggered)
        out.put("vad_proxy_total_frames", totalSamples)
        out.put("vad_proxy_trigger_ratio", round3(triggerRatio))
        out.put("echo_active_ratio", round3(if (totalSamples > 0) echoFrames.toDouble() / totalSamples else 0.0))
        out.put("clip_pct", round3(if (totalSamples > 0) clipCount * 100.0 / totalSamples else 0.0))
        val tl = JSONArray()
        for (f in timeline) {
            tl.put(JSONArray().put(f.tMs).put(round1(f.rmsDb)).put(round1(f.bandDb)))
        }
        out.put("timeline_ms_db_band_db", tl)
        return out
    }

    private fun toDb(v: Double): Double = if (v <= 1e-9) -100.0 else 20.0 * log10(v / 32768.0)
    private fun round1(v: Double): Double = kotlin.math.round(v * 10.0) / 10.0
    private fun round3(v: Double): Double = kotlin.math.round(v * 1000.0) / 1000.0
}
