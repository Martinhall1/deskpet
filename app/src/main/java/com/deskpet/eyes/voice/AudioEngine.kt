package com.deskpet.eyes.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.util.Log
import kotlin.math.sqrt

/**
 * 原生音频层：AudioRecord 采集 + AudioTrack 流式播放。
 *
 * 关键设计：
 * - 采集用 VOICE_COMMUNICATION 音源（系统会启用针对语音通话的预处理）
 * - 优先启用系统 AcousticEchoCanceler / NoiseSuppressor，解决「自己声音被麦克风重采」
 * - [halfDuplex] 为后备模式：扬声器出声时完全不上传麦克风
 * - [interruptPlayback] 立即丢弃待播队列，避免打断后继续播放过期内容
 */
class AudioEngine(private val ctx: Context) {

    companion object {
        const val TAG = "DeskPetVoice"
        const val SAMPLE_RATE_IN = 16000
        const val SAMPLE_RATE_OUT = 24000
        const val FRAME_MS = 20
        private const val MAX_QUEUE_CHUNKS = 60 // 约 1.2s，超过则丢弃最旧的音频，控制延迟
    }

    /** 采集到一帧 16k PCM16（回调在采集线程，禁止阻塞）。 */
    var onInput: ((ByteArray, Int) -> Unit)? = null

    @Volatile var aecEnabled = false
        private set
    @Volatile var nsEnabled = false
        private set
    @Volatile var halfDuplex = false
    @Volatile var isPlaying = false
        private set
    /** 播放音量 0..1，供眼睛 SPEAKING 状态使用。 */
    @Volatile var level = 0f
        private set
    @Volatile private var uploading = false
    @Volatile private var running = false

    private var record: AudioRecord? = null
    private var track: AudioTrack? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var captureThread: Thread? = null
    private var playThread: Thread? = null
    private var focusRequest: AudioFocusRequest? = null

    private val queue = ArrayDeque<ByteArray>()
    private val queueLock = Object()

    fun start(): Boolean {
        if (running) return true
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        requestFocus(am)

        val frameBytes = SAMPLE_RATE_IN * 2 * FRAME_MS / 1000
        val minIn = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_IN, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE_IN,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minIn, frameBytes * 10),
            )
        } catch (e: Exception) {
            Log.e(TAG, "RECORD_CREATE_FAIL ${e.javaClass.simpleName}")
            null
        }
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "RECORD_INIT_FAIL state=${rec?.state}")
            rec?.release()
            abandonFocus(am)
            return false
        }
        record = rec

        // 系统回声消除 / 降噪：可用则启用，失败不影响主流程（可能退化为半双工）
        if (AcousticEchoCanceler.isAvailable()) {
            aec = try {
                AcousticEchoCanceler.create(rec.audioSessionId)?.also { it.enabled = true }
            } catch (e: Exception) {
                null
            }
        }
        aecEnabled = aec?.enabled == true
        if (NoiseSuppressor.isAvailable()) {
            ns = try {
                NoiseSuppressor.create(rec.audioSessionId)?.also { it.enabled = true }
            } catch (e: Exception) {
                null
            }
        }
        nsEnabled = ns?.enabled == true
        Log.i(TAG, "AUDIO_IN session=${rec.audioSessionId} aec=$aecEnabled ns=$nsEnabled source=VOICE_COMMUNICATION")

        val minOut = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_OUT, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val format = AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE_OUT)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
        val trk = try {
            AudioTrack(attrs, format, maxOf(minOut, SAMPLE_RATE_OUT * 2), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        } catch (e: Exception) {
            Log.e(TAG, "TRACK_CREATE_FAIL ${e.javaClass.simpleName}")
            null
        }
        if (trk == null || trk.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "TRACK_INIT_FAIL")
            trk?.release()
            releaseRecord(am)
            return false
        }
        track = trk
        trk.play()

        running = true
        uploading = false
        startCapture(rec, frameBytes)
        startPlayer(trk)
        return true
    }

    fun stop() {
        if (!running) return
        running = false
        uploading = false
        synchronized(queueLock) {
            queue.clear()
            queueLock.notifyAll()
        }
        captureThread?.join(400)
        playThread?.join(400)
        captureThread = null
        playThread = null
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        releaseRecord(am)
        try {
            track?.pause()
            track?.flush()
            track?.stop()
        } catch (_: Exception) {
        }
        track?.release()
        track = null
        level = 0f
        isPlaying = false
        am?.mode = AudioManager.MODE_NORMAL
        Log.i(TAG, "AUDIO_RELEASED")
    }

    /** 是否允许上行音频（session.updated 之前不发，避免无效流量）。 */
    fun setUploading(on: Boolean) {
        uploading = on
    }

    fun play(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        synchronized(queueLock) {
            if (queue.size >= MAX_QUEUE_CHUNKS) queue.removeFirst()
            queue.addLast(pcm)
            queueLock.notifyAll()
        }
    }

    /** 用户打断：立刻停止出声并清空待播内容。 */
    fun interruptPlayback() {
        synchronized(queueLock) {
            queue.clear()
        }
        try {
            track?.pause()
            track?.flush()
            track?.play()
        } catch (_: Exception) {
        }
        isPlaying = false
        level = 0f
        Log.i(TAG, "PLAYBACK_INTERRUPTED")
    }

    private fun startCapture(rec: AudioRecord, frameBytes: Int) {
        captureThread = Thread({
            try {
                rec.startRecording()
            } catch (e: Exception) {
                Log.e(TAG, "RECORD_START_FAIL ${e.javaClass.simpleName}")
                return@Thread
            }
            val buf = ByteArray(frameBytes)
            while (running) {
                val n = try {
                    rec.read(buf, 0, frameBytes)
                } catch (e: Exception) {
                    -1
                }
                if (n <= 0) continue
                // 半双工后备：机器人说话期间不把扬声器的声音送回去，避免自问自答
                if (uploading && !(halfDuplex && isPlaying)) {
                    onInput?.invoke(buf, n)
                }
            }
            try {
                rec.stop()
            } catch (_: Exception) {
            }
        }, "deskpet-capture").apply { isDaemon = true; start() }
    }

    private fun startPlayer(trk: AudioTrack) {
        playThread = Thread({
            while (running) {
                var chunk: ByteArray? = null
                synchronized(queueLock) {
                    if (queue.isEmpty()) {
                        try {
                            queueLock.wait(120)
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                        if (!running) return@Thread
                    }
                    if (queue.isNotEmpty()) chunk = queue.removeFirst()
                }
                val data = chunk
                if (data == null) {
                    // 队列空了：进入静默，标记停止播放并让音量自然衰减（眼睛随之回落）
                    level *= 0.8f
                    if (level < 0.02f) {
                        level = 0f
                        isPlaying = false
                    }
                    continue
                }
                try {
                    trk.write(data, 0, data.size)
                    isPlaying = true
                    updateLevel(data)
                } catch (e: Exception) {
                    Log.w(TAG, "TRACK_WRITE_FAIL ${e.javaClass.simpleName}")
                }
            }
        }, "deskpet-player").apply { isDaemon = true; start() }
    }

    private fun updateLevel(chunk: ByteArray) {
        var sum = 0.0
        var i = 0
        while (i + 1 < chunk.size) {
            val s = (chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8)
            val v = s.toShort().toInt()
            sum += (v * v).toDouble()
            i += 2
        }
        val rms = sqrt(sum / (chunk.size / 2).coerceAtLeast(1))
        val v = (rms / 6000.0).coerceIn(0.0, 1.0).toFloat()
        level = maxOf(v, level * 0.82f) // 轻微平滑，避免眼睛抖动
        if (level < 0.02f) {
            isPlaying = false
        }
    }

    private fun releaseRecord(am: AudioManager?) {
        try {
            aec?.enabled = false
            aec?.release()
        } catch (_: Exception) {
        }
        aec = null
        aecEnabled = false
        try {
            ns?.enabled = false
            ns?.release()
        } catch (_: Exception) {
        }
        ns = null
        nsEnabled = false
        try {
            record?.stop()
        } catch (_: Exception) {
        }
        record?.release()
        record = null
        abandonFocus(am)
    }

    private fun requestFocus(am: AudioManager) {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .build()
                focusRequest = req
                am.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(
                    null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }
            Log.i(TAG, "AUDIO_FOCUS_GAIN")
        } catch (e: Exception) {
            Log.w(TAG, "FOCUS_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun abandonFocus(am: AudioManager?) {
        am ?: return
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                focusRequest?.let { am.abandonAudioFocusRequest(it) }
            } else {
                @Suppress("DEPRECATION")
                am.abandonAudioFocus(null)
            }
        } catch (_: Exception) {
        }
        focusRequest = null
    }
}
