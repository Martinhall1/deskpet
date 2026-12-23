package com.deskpet.bench

import android.content.Context
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.k2fsa.sherpa.onnx.VersionInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** sherpa-onnx flavor：ASR / TTS / 声纹 / VAD 评测任务。 */
object FlavorTasks {
    fun flavor(): String = "sherpa"

    fun probe(ctx: Context): JSONObject {
        val o = JSONObject()
        o.put("sherpa_version", try {
            VersionInfo.version
        } catch (e: Throwable) {
            "unknown:${e.message}"
        })
        o.put("onnxruntime_version", try {
            VersionInfo.onnxruntimeVersion
        } catch (e: Throwable) {
            "unknown:${e.message}"
        })
        return o
    }

    fun run(ctx: Context, task: String, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject? {
        return when (task) {
            "asr" -> asr(ctx, spec, dir, progress)
            "tts" -> tts(ctx, spec, dir, progress)
            "speaker" -> speaker(ctx, spec, dir, progress)
            "vad" -> vadTask(ctx, spec, dir, progress)
            "offline_cmd" -> OfflineTasks.offlineCmd(ctx, spec, dir, progress)
            "kws" -> OfflineTasks.kws(ctx, spec, dir, progress)
            "concurrency" -> OfflineTasks.concurrency(ctx, spec, dir, progress)
            "diag" -> diag(ctx, spec, dir)
            else -> null
        }
    }

    private fun diag(ctx: Context, spec: JSONObject, dir: File): JSONObject {
        val o = JSONObject()
        o.put("filesDir", ctx.filesDir.absolutePath)
        o.put("dir", dir.absolutePath)
        o.put("extDir", BenchCore.extDir?.absolutePath ?: "")
        val rel = spec.optString("model", "models/speaker_campplus_zh_en.onnx")
        val f = BenchCore.inFile(dir, rel)
        o.put("path", f.absolutePath)
        o.put("exists", f.exists())
        o.put("canRead", f.canRead())
        o.put("length", f.length())
        try {
            val head = f.inputStream().use { ins ->
                val b = ByteArray(8)
                val n = ins.read(b)
                b.take(n).joinToString(" ") { String.format("%02x", it) }
            }
            o.put("head_hex", head)
        } catch (e: Throwable) {
            o.put("read_error", e.javaClass.simpleName + ": " + e.message)
        }
        return o.put("ok", true)
    }

    private fun pct(sorted: LongArray, p: Double): Long {
        if (sorted.isEmpty()) return 0
        val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }

    private fun asr(ctx: Context, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        val enc = BenchCore.inFile(dir, spec.getString("encoder")).absolutePath
        val dec = if (spec.has("decoder")) BenchCore.inFile(dir, spec.getString("decoder")).absolutePath else ""
        val joi = if (spec.has("joiner")) BenchCore.inFile(dir, spec.getString("joiner")).absolutePath else ""
        val tokens = BenchCore.inFile(dir, spec.getString("tokens")).absolutePath
        val threads = spec.optInt("threads", 2)
        val chunkMs = spec.optInt("chunk_ms", 100)
        val repeat = spec.optInt("repeat", 1)
        val warmup = spec.optInt("warmup", 1)
        val t0 = System.nanoTime()
        val modelType = spec.optString("model_type", "zipformer")
        val modelConfig = if (modelType == "zipformer2_ctc") {
            OnlineModelConfig(
                zipformer2Ctc = com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig(model = enc),
                tokens = tokens,
                numThreads = threads,
                debug = false,
                provider = "cpu",
                modelType = "zipformer2_ctc",
            )
        } else {
            OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(encoder = enc, decoder = dec, joiner = joi),
                tokens = tokens,
                numThreads = threads,
                debug = false,
                provider = "cpu",
                modelType = "zipformer",
            )
        }
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = modelConfig,
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        )
        val recognizer = SherpaFile.createFromFile(OnlineRecognizer::class.java, config)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        val wavs = spec.getJSONArray("wavs")
        val out = JSONArray()
        val chunkSamples = 16000 * chunkMs / 1000
        var run = 0
        var totalRuns = repeat
        while (run < totalRuns + warmup) {
            val isWarm = run < warmup
            for (i in 0 until wavs.length()) {
                val w = wavs.getJSONObject(i)
                val data = Wav.read(BenchCore.inFile(dir, w.getString("path")), 16000)
                val samples = data.samples
                val stream = recognizer.createStream()
                var decodeNs = 0L
                var firstCharAudioMs = -1L
                var firstCharWallMs = -1L
                var chunkCount = 0
                var off = 0
                val chunkDecodeMs = ArrayList<Long>()
                val audioStart = System.nanoTime()
                while (off < samples.size) {
                    val n = minOf(chunkSamples, samples.size - off)
                    val chunk = samples.copyOfRange(off, off + n)
                    val c0 = System.nanoTime()
                    stream.acceptWaveform(chunk, 16000)
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    val cms = (System.nanoTime() - c0) / 1_000_000
                    chunkDecodeMs.add(cms)
                    decodeNs += (System.nanoTime() - c0)
                    chunkCount++
                    off += n
                    val textNow = recognizer.getResult(stream).text
                    if (firstCharAudioMs < 0 && textNow.isNotEmpty()) {
                        firstCharAudioMs = off * 1000L / 16000
                        firstCharWallMs = (System.nanoTime() - audioStart) / 1_000_000
                    }
                }
                // 流式模型需要尾部静音填充才能吐出最后一个词
                val tailSamples = 16000 * spec.optInt("tail_pad_ms", 700) / 1000
                var fed = 0
                while (fed < tailSamples) {
                    val n = minOf(chunkSamples, tailSamples - fed)
                    val z = FloatArray(n)
                    val c0 = System.nanoTime()
                    stream.acceptWaveform(z, 16000)
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    decodeNs += (System.nanoTime() - c0)
                    fed += n
                }
                stream.inputFinished()
                val f0 = System.nanoTime()
                while (recognizer.isReady(stream)) recognizer.decode(stream)
                val finalLatencyMs = (System.nanoTime() - f0) / 1_000_000
                val text = recognizer.getResult(stream).text
                val audioMs = samples.size * 1000L / 16000
                stream.release()
                if (!isWarm) {
                    val cm = chunkDecodeMs.sorted()
                    out.put(
                        JSONObject()
                            .put("id", w.getString("id"))
                            .put("ref", w.optString("ref", ""))
                            .put("text", text)
                            .put("audio_ms", audioMs)
                            .put("decode_ms", decodeNs / 1_000_000)
                            .put("rtf", (decodeNs / 1_000_000.0) / maxOf(1, audioMs))
                            .put("first_char_audio_ms", firstCharAudioMs)
                            .put("first_char_wall_ms", firstCharWallMs)
                            .put("final_latency_ms", finalLatencyMs)
                            .put("chunks", chunkCount)
                            .put("chunk_ms_p50", if (cm.isNotEmpty()) cm[cm.size / 2] else 0)
                            .put("chunk_ms_p95", pct(cm.toLongArray(), 0.95))
                            .put("run", run - warmup),
                    )
                }
                progress("asr run=$run wav=$i/${wavs.length()}")
            }
            run++
        }
        recognizer.release()
        return JSONObject()
            .put("ok", true)
            .put("load_ms", loadMs)
            .put("threads", threads)
            .put("chunk_ms", chunkMs)
            .put("results", out)
    }

    private fun tts(ctx: Context, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        val modelDir = BenchCore.inFile(dir, spec.getString("model_dir")).absolutePath
        val vits = OfflineTtsVitsModelConfig(
            model = "$modelDir/model.onnx",
            lexicon = "$modelDir/lexicon.txt",
            tokens = "$modelDir/tokens.txt",
            dataDir = "",
            dictDir = "",
        )
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(
                vits = vits,
                numThreads = spec.optInt("threads", 2),
                debug = false,
                provider = "cpu",
            ),
            ruleFsts = "$modelDir/phone.fst,$modelDir/date.fst,$modelDir/number.fst",
            ruleFars = "$modelDir/rule.far",
        )
        val t0 = System.nanoTime()
        val tts = SherpaFile.createFromFile(OfflineTts::class.java, config)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        val texts = spec.getJSONArray("texts")
        val sid = spec.optInt("sid", 0)
        val speed = spec.optDouble("speed", 1.0).toFloat()
        val out = JSONArray()
        val outPrefix = spec.optString("out_prefix", "tts")
        for (i in 0 until texts.length()) {
            val it = texts.getJSONObject(i)
            val text = it.getString("text")
            val g0 = System.nanoTime()
            val audio = tts.generate(text, sid, speed)
            val ms = (System.nanoTime() - g0) / 1_000_000
            val samples = audio.samples
            val audioMs = samples.size * 1000L / audio.sampleRate
            val outName = "${outPrefix}_${it.getString("id")}.wav"
            try {
                Wav.write(File(dir, outName), samples, audio.sampleRate)
            } catch (_: Throwable) {
            }
            out.put(
                JSONObject()
                    .put("id", it.getString("id"))
                    .put("text", text)
                    .put("ms", ms)
                    .put("audio_ms", audioMs)
                    .put("rtf", ms.toDouble() / maxOf(1, audioMs))
                    .put("sample_rate", audio.sampleRate)
                    .put("samples", samples.size)
                    .put("wav", outName),
            )
            progress("tts $i/${texts.length()}")
        }
        tts.release()
        return JSONObject().put("ok", true).put("load_ms", loadMs).put("num_speakers", 1).put("results", out)
    }

    private fun speaker(ctx: Context, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        val model = BenchCore.inFile(dir, spec.getString("model")).absolutePath
        val cfg = SpeakerEmbeddingExtractorConfig(
            model = model,
            numThreads = spec.optInt("threads", 2),
            debug = false,
            provider = "cpu",
        )
        val t0 = System.nanoTime()
        val ex = SherpaFile.createFromFile(SpeakerEmbeddingExtractor::class.java, cfg)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        val dim = ex.dim()
        val wavs = spec.getJSONArray("wavs")
        val out = JSONArray()
        for (i in 0 until wavs.length()) {
            val w = wavs.getJSONObject(i)
            val data = Wav.read(BenchCore.inFile(dir, w.getString("path")), 16000)
            val s0 = System.nanoTime()
            val stream = ex.createStream()
            stream.acceptWaveform(data.samples, 16000)
            stream.inputFinished()
            var waited = 0
            while (!ex.isReady(stream) && waited < 2000) {
                Thread.sleep(5)
                waited += 5
            }
            val emb = ex.compute(stream)
            val ms = (System.nanoTime() - s0) / 1_000_000
            stream.release()
            val ea = JSONArray()
            for (v in emb) ea.put(v.toDouble())
            out.put(JSONObject().put("id", w.getString("id")).put("ms", ms).put("embedding", ea))
            progress("speaker $i/${wavs.length()}")
        }
        ex.release()
        return JSONObject().put("ok", true).put("load_ms", loadMs).put("dim", dim).put("results", out)
    }

    private fun vadTask(ctx: Context, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        val model = BenchCore.inFile(dir, spec.getString("model")).absolutePath
        val windowSize = spec.optInt("window_size", 512)
        val minSilence = spec.optDouble("min_silence", 0.25).toFloat()
        val minSpeech = spec.optDouble("min_speech", 0.25).toFloat()
        val threshold = spec.optDouble("threshold", 0.5).toFloat()
        val wavs = spec.getJSONArray("wavs")
        val ta = spec.optJSONArray("thresholds_ms") ?: JSONArray(listOf(300, 500, 800, 1200))
        val thresholds = (0 until ta.length()).map { ta.getInt(it) }
        val results = JSONArray()
        var loadMs = 0L
        for (i in 0 until wavs.length()) {
            val w = wavs.getJSONObject(i)
            val data = Wav.read(BenchCore.inFile(dir, w.getString("path")), 16000)
            val samples = data.samples
            val cfg = VadModelConfig(
                sileroVadModelConfig = SileroVadModelConfig(
                    model = model,
                    threshold = threshold,
                    minSilenceDuration = minSilence,
                    minSpeechDuration = minSpeech,
                    windowSize = windowSize,
                ),
                sampleRate = 16000,
                numThreads = 1,
                provider = "cpu",
                debug = false,
            )
            val t0 = System.nanoTime()
            val vad = SherpaFile.createFromFile(Vad::class.java, cfg)
            if (i == 0) loadMs = (System.nanoTime() - t0) / 1_000_000
            var off = 0
            val flags = StringBuilder()
            var speechWindows = 0
            var lastSpeechWindow = -1
            var winCount = 0
            val inferStart = System.nanoTime()
            while (off + windowSize <= samples.size) {
                val chunk = samples.copyOfRange(off, off + windowSize)
                vad.acceptWaveform(chunk)
                val det = vad.isSpeechDetected()
                flags.append(if (det) '1' else '0')
                if (det) {
                    speechWindows++
                    lastSpeechWindow = winCount
                }
                winCount++
                off += windowSize
            }
            vad.flush()
            val inferMs = (System.nanoTime() - inferStart) / 1_000_000
            val totalMs = winCount * windowSize * 1000L / 16000
            val trailingMs = if (lastSpeechWindow >= 0) totalMs - (lastSpeechWindow + 1) * windowSize * 1000L / 16000 else totalMs
            val decisions = JSONObject()
            for (t in thresholds) decisions.put(t.toString(), trailingMs >= t)
            results.put(
                JSONObject()
                    .put("id", w.getString("id"))
                    .put("duration_ms", totalMs)
                    .put("speech_windows", speechWindows)
                    .put("speech_ms", speechWindows * windowSize * 1000L / 16000)
                    .put("last_speech_end_ms", if (lastSpeechWindow >= 0) (lastSpeechWindow + 1) * windowSize * 1000L / 16000 else -1)
                    .put("trailing_silence_ms", trailingMs)
                    .put("infer_ms", inferMs)
                    .put("ms_per_window", if (winCount > 0) inferMs.toDouble() / winCount else 0.0)
                    .put("decisions", decisions)
                    .put("flags", flags.toString()),
            )
            vad.release()
            progress("vad $i/${wavs.length()}")
        }
        return JSONObject().put("ok", true).put("load_ms", loadMs).put("results", results)
    }
}
