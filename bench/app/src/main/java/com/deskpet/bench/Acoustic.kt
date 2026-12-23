package com.deskpet.bench

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/** 声学特征提取（音量/音高/语速/停顿），用于评估本地情绪识别的声学通道可行性与耗时。 */
object Acoustic {
    fun extract(samples: FloatArray, sr: Int = 16000): JSONObject {
        val frameLen = (sr * 0.025).toInt() // 25ms
        val hop = (sr * 0.010).toInt()     // 10ms
        val nFrames = if (samples.size >= frameLen) (samples.size - frameLen) / hop + 1 else 0
        val rmsDb = FloatArray(nFrames)
        val pitchHz = FloatArray(nFrames) // 0 = unvoiced
        for (f in 0 until nFrames) {
            val off = f * hop
            var sum = 0.0
            for (i in 0 until frameLen) {
                val s = samples[off + i]
                sum += s * s
            }
            val rms = sqrt(sum / frameLen).toFloat()
            rmsDb[f] = if (rms > 1e-6f) (20.0 * log10(rms.toDouble())).toFloat() else -120f
            if (rms > 0.01f) {
                pitchHz[f] = pitch(samples, off, frameLen, sr)
            }
        }
        // 能量阈值（相对峰值）
        var maxDb = -120f
        for (v in rmsDb) if (v > maxDb) maxDb = v
        val thr = maxDb - 25f
        var voicedFrames = 0
        var pitchSum = 0.0
        var pitchSqSum = 0.0
        var pitchCount = 0
        var dbSum = 0.0
        var dbSq = 0.0
        var dbCount = 0
        for (f in 0 until nFrames) {
            if (rmsDb[f] > thr) {
                voicedFrames++
                dbSum += rmsDb[f]; dbSq += rmsDb[f] * rmsDb[f]; dbCount++
                if (pitchHz[f] > 0f) {
                    pitchSum += pitchHz[f]; pitchSqSum += pitchHz[f] * pitchHz[f]; pitchCount++
                }
            }
        }
        val voicedRatio = if (nFrames > 0) voicedFrames.toDouble() / nFrames else 0.0
        val dbMean = if (dbCount > 0) dbSum / dbCount else -120.0
        val dbStd = if (dbCount > 0) sqrt(maxOf(0.0, dbSq / dbCount - dbMean * dbMean)) else 0.0
        val pMean = if (pitchCount > 0) pitchSum / pitchCount else 0.0
        val pStd = if (pitchCount > 0) sqrt(maxOf(0.0, pitchSqSum / pitchCount - pMean * pMean)) else 0.0
        // 语速近似：能量包络（10ms 平滑）的峰值个数 / 有声时长（音节核近似）
        val peaks = countEnergyPeaks(rmsDb, thr)
        val voicedSec = voicedFrames * 0.010
        val syllableRate = if (voicedSec > 0.2) peaks / voicedSec else 0.0
        // 停顿：连续静音 >= 150ms 段数与总占比
        var pauses = 0
        var pauseRun = 0
        var pauseFrames = 0
        for (f in 0 until nFrames) {
            if (rmsDb[f] <= thr) {
                pauseRun++
            } else {
                if (pauseRun * 10 >= 150) {
                    pauses++; pauseFrames += pauseRun
                }
                pauseRun = 0
            }
        }
        if (pauseRun * 10 >= 150) {
            pauses++; pauseFrames += pauseRun
        }
        return JSONObject()
            .put("duration_ms", (samples.size * 1000L) / sr)
            .put("peak", maxOfAbs(samples).toDouble())
            .put("rms_db_mean", round2(dbMean))
            .put("rms_db_std", round2(dbStd))
            .put("voiced_ratio", round2(voicedRatio))
            .put("pitch_mean_hz", round2(pMean))
            .put("pitch_std_hz", round2(pStd))
            .put("pitch_voiced_frames", pitchCount)
            .put("syllable_peaks", peaks)
            .put("syllable_rate_per_s", round2(syllableRate))
            .put("pause_count", pauses)
            .put("pause_ratio", if (nFrames > 0) round2(pauseFrames.toDouble() / nFrames) else 0.0)
    }

    private fun countEnergyPeaks(rmsDb: FloatArray, thr: Float): Int {
        if (rmsDb.isEmpty()) return 0
        // 简单平滑
        val sm = FloatArray(rmsDb.size)
        for (i in rmsDb.indices) {
            val a = rmsDb[maxOf(0, i - 2)]
            val b = rmsDb[minOf(rmsDb.size - 1, i + 2)]
            sm[i] = (a + rmsDb[i] * 2 + b) / 4f
        }
        var count = 0
        var lastPeak = -1000
        for (i in 2 until sm.size - 2) {
            if (sm[i] > thr && sm[i] >= sm[i - 1] && sm[i] > sm[i + 1] && sm[i] >= sm[i - 2] && sm[i] > sm[i + 2]) {
                if (i - lastPeak >= 15) { // 最小间隔 150ms
                    count++
                    lastPeak = i
                }
            }
        }
        return count
    }

    private fun pitch(x: FloatArray, off: Int, len: Int, sr: Int): Float {
        val minLag = (sr / 400).toInt()
        val maxLag = (sr / 60).toInt()
        if (len <= maxLag + 2) return 0f
        var bestLag = -1
        var bestVal = 0.0
        var energy = 0.0
        for (i in 0 until len) energy += x[off + i] * x[off + i]
        if (energy <= 0.0) return 0f
        for (lag in minLag..maxLag) {
            var sum = 0.0
            var e1 = 0.0
            var e2 = 0.0
            val n = len - lag
            for (i in 0 until n) {
                val a = x[off + i].toDouble()
                val b = x[off + i + lag].toDouble()
                sum += a * b
                e1 += a * a
                e2 += b * b
            }
            val denom = sqrt(e1 * e2)
            if (denom > 0.0) {
                val corr = sum / denom
                if (corr > bestVal) {
                    bestVal = corr
                    bestLag = lag
                }
            }
        }
        if (bestLag <= 0 || bestVal < 0.45) return 0f
        return sr.toFloat() / bestLag
    }

    private fun maxOfAbs(a: FloatArray): Float {
        var m = 0f
        for (v in a) if (abs(v) > m) m = abs(v)
        return m
    }

    private fun round2(v: Double): Double = Math.round(v * 100.0) / 100.0

    fun task(spec: JSONObject, dir: File): JSONObject {
        val wavs = spec.getJSONArray("wavs")
        val out = JSONArray()
        val times = ArrayList<Long>()
        for (i in 0 until wavs.length()) {
            val w = wavs.getJSONObject(i)
            val file = BenchCore.inFile(dir, w.getString("path"))
            val data = Wav.read(file, 16000)
            // 预热一次
            if (i == 0) extract(data.samples)
            val t0 = System.nanoTime()
            val feat = extract(data.samples)
            val ms = (System.nanoTime() - t0) / 1_000_000
            times.add(ms)
            feat.put("id", w.getString("id"))
            feat.put("ms", ms)
            out.put(feat)
        }
        val sorted = times.sorted()
        val res = JSONObject().put("ok", true).put("results", out).put("count", times.size)
        if (sorted.isNotEmpty()) {
            res.put("ms_p50", sorted[sorted.size / 2])
            res.put("ms_max", sorted.last())
            res.put("ms_mean", round2(times.average()))
        }
        return res
    }
}
