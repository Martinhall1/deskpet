package com.deskpet.bench

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.sqrt

/**
 * 现有 DesktopListener 本地 VAD 的离线回放移植（20ms 帧 + AGC + 噪声底 + 80ms 确认），
 * 用于对比固定静音阈值（300/500/800/1200ms）、自适应静音阈值与 Smart Turn 语义结束判断。
 */
object TurnVad {
    private const val SR = 16000
    private const val FRAME_MS = 20
    private const val FRAME_SAMPLES = SR * FRAME_MS / 1000
    private const val ONSET_FRAMES = 4
    private const val NOISE_RATIO = 3.0
    private const val AGC_TARGET = 9000f
    private const val AGC_MAX = 40f
    private const val AGC_UP = 0.6f
    private const val AGC_DOWN = 0.15f

    private class St {
        var noise = 0.0
        var speechRun = 0
    }

    class Frame(val peak: Int, val rms: Double, val speech: Boolean)

    /** 与 DesktopListener 相同的帧级判决（含软件 AGC，按项目现有阈值 0.10）。 */
    fun analyze(samples: FloatArray, threshold: Float = 0.10f): List<Frame> {
        val out = ArrayList<Frame>()
        val st = St()
        var agc = 1f
        var off = 0
        while (off + FRAME_SAMPLES <= samples.size) {
            var rawPeak = 0f
            for (i in 0 until FRAME_SAMPLES) {
                val v = kotlin.math.abs(samples[off + i])
                if (v > rawPeak) rawPeak = v
            }
            val rawPeakInt = (rawPeak * 32767f).toInt()
            val want = if (rawPeakInt in 60..6000) (AGC_TARGET / rawPeakInt).coerceIn(1f, AGC_MAX) else 1f
            agc += (want - agc) * (if (want > agc) AGC_UP else AGC_DOWN)
            val gain = if (agc > 1.05f) agc else 1f
            var peak = 0f
            var sq = 0.0
            for (i in 0 until FRAME_SAMPLES) {
                val v = kotlin.math.abs(samples[off + i] * gain)
                if (v > peak) peak = v
                val s = samples[off + i] * gain
                sq += s * s
            }
            val peakInt = (peak * 32767f).toInt()
            val rms = sqrt(sq / FRAME_SAMPLES) * 32767.0
            // evaluateWith
            if (st.noise <= 0.0) st.noise = maxOf(peakInt.toDouble(), 60.0)
            val absPeakThr = (threshold.coerceIn(0.02f, 0.6f) * 32767f).toDouble()
            val peakThr = maxOf(absPeakThr, st.noise * NOISE_RATIO)
            val speech = peakInt > peakThr && rms > absPeakThr * 0.22
            if (!speech) {
                st.noise = if (peakInt > st.noise) st.noise * 0.98 + peakInt * 0.02 else st.noise * 0.90 + peakInt * 0.10
                if (st.noise < 40.0) st.noise = 40.0
                st.speechRun = 0
                out.add(Frame(peakInt, rms, false))
            } else {
                st.speechRun++
                out.add(Frame(peakInt, rms, true))
                if (st.speechRun >= ONSET_FRAMES) st.speechRun = 0
            }
            off += FRAME_SAMPLES
        }
        return out
    }

    /**
     * 用「人声帧判定」计算句末静音时长（ms），并给出各静音阈值下的判定。
     * 判定口径：最后一个被判为人声的帧之后到音频结束的时长。
     */
    fun replay(wavs: JSONArray, dir: File, thresholds: List<Int>): JSONObject {
        val results = JSONArray()
        for (i in 0 until wavs.length()) {
            val w = wavs.getJSONObject(i)
            val data = Wav.read(BenchCore.inFile(dir, w.getString("path")), SR)
            val frames = analyze(data.samples)
            var lastSpeech = -1
            var speechFrames = 0
            var internalPauses = 0
            var pauseRun = 0
            var firstSpeech = -1
            for (fi in frames.indices) {
                if (frames[fi].speech) {
                    if (firstSpeech < 0) firstSpeech = fi
                    if (pauseRun * FRAME_MS >= 150) internalPauses++
                    pauseRun = 0
                    lastSpeech = fi
                    speechFrames++
                } else if (firstSpeech >= 0) {
                    pauseRun++
                }
            }
            val totalMs = frames.size * FRAME_MS
            val trailingMs = if (lastSpeech >= 0) totalMs - (lastSpeech + 1) * FRAME_MS else totalMs
            val speechMs = speechFrames * FRAME_MS
            val o = JSONObject()
                .put("id", w.getString("id"))
                .put("duration_ms", totalMs)
                .put("speech_ms", speechMs)
                .put("last_speech_end_ms", if (lastSpeech >= 0) (lastSpeech + 1) * FRAME_MS else -1)
                .put("trailing_silence_ms", trailingMs)
                .put("internal_pauses", internalPauses)
            // 自适应静音阈值：短句 450ms；有内部停顿或长句延长（最多 1000ms）
            var adaptive = 450
            if (speechMs >= 2500 || internalPauses >= 1) adaptive = 650
            if (internalPauses >= 2 || speechMs >= 5000) adaptive = 900
            o.put("adaptive_threshold_ms", adaptive)
            val decisions = JSONObject()
            for (t in thresholds + adaptive) {
                decisions.put(t.toString(), trailingMs >= t)
            }
            o.put("decisions", decisions)
            results.put(o)
        }
        return JSONObject().put("ok", true).put("results", results)
    }

    fun task(spec: JSONObject, dir: File): JSONObject {
        val wavs = spec.getJSONArray("wavs")
        val ta = spec.optJSONArray("thresholds_ms") ?: JSONArray(listOf(300, 500, 800, 1200))
        val thresholds = (0 until ta.length()).map { ta.getInt(it) }
        return replay(wavs, dir, thresholds)
    }
}
