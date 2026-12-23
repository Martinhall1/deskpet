package com.deskpet.bench

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean

/** 评估5（离线指令链路）/ KWS / 多模型并发 压测任务。 */
object OfflineTasks {

    private fun buildRecognizer(spec: JSONObject, dir: File): Pair<OnlineRecognizer, Long> {
        val enc = BenchCore.inFile(dir, spec.getString("encoder")).absolutePath
        val dec = if (spec.has("decoder")) BenchCore.inFile(dir, spec.getString("decoder")).absolutePath else ""
        val joi = if (spec.has("joiner")) BenchCore.inFile(dir, spec.getString("joiner")).absolutePath else ""
        val tokens = BenchCore.inFile(dir, spec.getString("tokens")).absolutePath
        val threads = spec.optInt("threads", 2)
        val modelType = spec.optString("model_type", "zipformer")
        val mc = if (modelType == "zipformer2_ctc") {
            OnlineModelConfig(
                zipformer2Ctc = com.k2fsa.sherpa.onnx.OnlineZipformer2CtcModelConfig(model = enc),
                tokens = tokens, numThreads = threads, debug = false, provider = "cpu", modelType = "zipformer2_ctc",
            )
        } else {
            OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(encoder = enc, decoder = dec, joiner = joi),
                tokens = tokens, numThreads = threads, debug = false, provider = "cpu", modelType = "zipformer",
            )
        }
        val config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = mc,
            enableEndpoint = true,
            decodingMethod = "greedy_search",
        )
        val t0 = System.nanoTime()
        val r = SherpaFile.createFromFile(OnlineRecognizer::class.java, config)
        return r to (System.nanoTime() - t0) / 1_000_000
    }

    private fun buildTts(spec: JSONObject, dir: File): Pair<OfflineTts, Long> {
        val modelDir = BenchCore.inFile(dir, spec.getString("model_dir")).absolutePath
        val vits = OfflineTtsVitsModelConfig(
            model = "$modelDir/model.onnx", lexicon = "$modelDir/lexicon.txt",
            tokens = "$modelDir/tokens.txt", dataDir = "", dictDir = "",
        )
        val config = OfflineTtsConfig(
            model = OfflineTtsModelConfig(vits = vits, numThreads = spec.optInt("threads", 2), debug = false, provider = "cpu"),
            ruleFsts = "$modelDir/phone.fst,$modelDir/date.fst,$modelDir/number.fst",
            ruleFars = "$modelDir/rule.far",
        )
        val t0 = System.nanoTime()
        val t = SherpaFile.createFromFile(OfflineTts::class.java, config)
        return t to (System.nanoTime() - t0) / 1_000_000
    }

    private fun buildKws(spec: JSONObject, dir: File): Pair<KeywordSpotter, Long> {
        val enc = BenchCore.inFile(dir, spec.getString("encoder")).absolutePath
        val dec = BenchCore.inFile(dir, spec.getString("decoder")).absolutePath
        val joi = BenchCore.inFile(dir, spec.getString("joiner")).absolutePath
        val tokens = BenchCore.inFile(dir, spec.getString("tokens")).absolutePath
        val keywords = BenchCore.inFile(dir, spec.getString("keywords")).absolutePath
        val config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = 16000, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(encoder = enc, decoder = dec, joiner = joi),
                tokens = tokens, numThreads = spec.optInt("threads", 1), debug = false, provider = "cpu", modelType = "zipformer2",
            ),
            keywordsFile = keywords,
            keywordsScore = 1.5f,
            keywordsThreshold = 0.25f,
            numTrailingBlanks = 1,
        )
        val t0 = System.nanoTime()
        val k = SherpaFile.createFromFile(KeywordSpotter::class.java, config)
        return k to (System.nanoTime() - t0) / 1_000_000
    }

    private fun asrDecode(rec: OnlineRecognizer, samples: FloatArray, chunkSamples: Int, tailMs: Int): Pair<String, Long> {
        val stream = rec.createStream()
        var decodeNs = 0L
        var off = 0
        while (off < samples.size) {
            val n = minOf(chunkSamples, samples.size - off)
            val chunk = samples.copyOfRange(off, off + n)
            val c0 = System.nanoTime()
            stream.acceptWaveform(chunk, 16000)
            while (rec.isReady(stream)) rec.decode(stream)
            decodeNs += System.nanoTime() - c0
            off += n
        }
        val tail = 16000 * tailMs / 1000
        var fed = 0
        while (fed < tail) {
            val n = minOf(chunkSamples, tail - fed)
            val c0 = System.nanoTime()
            stream.acceptWaveform(FloatArray(n), 16000)
            while (rec.isReady(stream)) rec.decode(stream)
            decodeNs += System.nanoTime() - c0
            fed += n
        }
        stream.inputFinished()
        val c0 = System.nanoTime()
        while (rec.isReady(stream)) rec.decode(stream)
        decodeNs += System.nanoTime() - c0
        val text = rec.getResult(stream).text
        stream.release()
        return text to decodeNs / 1_000_000
    }

    // ---------- 中文数字解析 ----------
    private val CN = mapOf('零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)

    private fun cnToInt(s: String): Int {
        s.toIntOrNull()?.let { return it }
        if (s == "十") return 10
        var ten = 0
        var rest = s
        if (s.contains('十')) {
            val p = s.split('十')
            ten = (if (p[0].isEmpty()) 1 else CN[p[0][0]] ?: 0) * 10
            rest = p.getOrElse(1) { "" }
        }
        var one = 0
        if (rest.isNotEmpty()) one = CN[rest[0]] ?: 0
        return ten + one
    }

    private val TIME_RE = Regex("(早上|上午|下午|晚上|中午|凌晨)?([零一二两三四五六七八九十\\d]{1,3})点(半|[零一二三四五六七八九十\\d]{1,3}分?)?")

    private fun parseTimeMinutes(text: String): Int {
        val m = TIME_RE.find(text) ?: return -1
        var h = cnToInt(m.groupValues[2])
        val period = m.groupValues[1]
        if (period == "下午" || period == "晚上") {
            if (h in 1..11) h += 12
        }
        val minStr = m.groupValues[3]
        val min = when {
            minStr == "半" -> 30
            minStr.isNotEmpty() -> cnToInt(minStr.removeSuffix("分"))
            else -> 0
        }
        return h * 60 + min
    }

    private fun extractMemoryFact(text: String): String {
        val t = text.trim()
        for (p in listOf("记住", "记一下", "帮我记着", "别忘了")) {
            val i = t.indexOf(p)
            if (i >= 0) return t.substring(i + p.length).trim('，', '。', ' ', '、')
        }
        return t
    }

    /** 本地工具执行：返回 (action, reply, detail) */
    private fun executeIntent(intent: String, text: String, memFile: File): Triple<String, String, JSONObject> {
        val detail = JSONObject()
        when (intent) {
            "time" -> {
                val c = Calendar.getInstance()
                val h = c.get(Calendar.HOUR_OF_DAY)
                val mi = c.get(Calendar.MINUTE)
                detail.put("hour", h).put("minute", mi)
                return Triple("time", "现在是${h}点${mi}分。", detail)
            }
            "alarm" -> {
                if (text.contains("倒计时")) {
                    val m = Regex("倒计时([零一二两三四五六七八九十\\d]{1,3})分钟").find(text)
                    val n = if (m != null) cnToInt(m.groupValues[1]) else -1
                    detail.put("countdown_min", n)
                    return Triple("countdown", if (n > 0) "好的，开始倒计时${n}分钟。" else "好的，开始倒计时。", detail)
                }
                val mins = parseTimeMinutes(text)
                val h = mins / 60
                val mi = mins % 60
                detail.put("minutes", mins).put("hhmm", String.format("%02d:%02d", h, mi))
                return Triple("alarm", "好的，已经帮你定好${h}点${mi}分的闹钟。", detail)
            }
            "reminder" -> {
                val mins = parseTimeMinutes(text)
                detail.put("minutes", mins)
                return Triple("reminder", "好的，到时间我会提醒你。", detail)
            }
            "memory" -> {
                if (text.contains("记住") || text.contains("记一下") || text.contains("帮我记着")) {
                    val fact = extractMemoryFact(text)
                    val arr = if (memFile.exists()) JSONArray(memFile.readText()) else JSONArray()
                    arr.put(fact)
                    memFile.writeText(arr.toString())
                    detail.put("saved", fact)
                    return Triple("memory_save", "好的，我记住了。", detail)
                }
                val arr = if (memFile.exists()) JSONArray(memFile.readText()) else JSONArray()
                val hit = (0 until arr.length()).map { arr.getString(it) }.firstOrNull { it.isNotEmpty() }
                detail.put("found", hit ?: "")
                return if (hit != null) Triple("memory_query", "我记得你说过：$hit。", detail)
                else Triple("memory_query", "这个我还不记得，你可以再告诉我一次。", detail)
            }
            "stop_playback" -> return Triple("stop_playback", "好的，已经停止播放。", detail)
            "volume" -> {
                val dir = when {
                    text.contains("静音") -> "mute"
                    text.contains("大") || text.contains("响") -> "up"
                    text.contains("小") -> "down"
                    else -> "set"
                }
                val pct = Regex("百分之([零一二三四五六七八九十\\d]{1,3})").find(text)?.let { cnToInt(it.groupValues[1]) } ?: -1
                detail.put("direction", dir).put("percent", pct)
                val reply = when (dir) {
                    "mute" -> "好的，已经静音。"
                    "up" -> "好的，音量调大一点。"
                    "down" -> "好的，音量调小一点。"
                    else -> if (pct >= 0) "好的，音量调到百分之${pct}。" else "好的，音量已调整。"
                }
                return Triple("volume", reply, detail)
            }
            "weather" -> return Triple("weather_offline_fallback", "现在是离线模式，查不到实时天气。", detail)
            "complex" -> return Triple("complex_cloud_required", "这个需要联网才能完成，我先帮你记下来。", detail)
            "chitchat" -> return Triple("chitchat", "你好呀，我在呢。", detail)
            else -> return Triple("unknown", "我没听清，可以再说一遍吗？", detail)
        }
    }

    fun offlineCmd(ctx: Context, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        val (rec, asrLoad) = buildRecognizer(spec.getJSONObject("asr"), dir)
        val (tts, ttsLoad) = buildTts(spec.getJSONObject("tts"), dir)
        val sid = spec.optInt("sid", 0)
        val speed = spec.optDouble("speed", 1.0).toFloat()
        val chunkSamples = 16000 * spec.optInt("chunk_ms", 100) / 1000
        val tailMs = spec.optInt("tail_pad_ms", 500)
        val memFile = File(dir, "offline_memory.json")
        if (spec.optBoolean("reset_memory", true)) memFile.delete()
        val cmds = spec.getJSONArray("commands")
        val out = JSONArray()
        var correct = 0
        for (i in 0 until cmds.length()) {
            val c = cmds.getJSONObject(i)
            val data = Wav.read(BenchCore.inFile(dir, c.getString("path")), 16000)
            val t0 = System.nanoTime()
            val (text, decodeMs) = asrDecode(rec, data.samples, chunkSamples, tailMs)
            val t1 = System.nanoTime()
            val intent = if (text.contains("倒计时")) "alarm" else TextIntent.ruleClassify(text)
            val kwIntent = TextIntent.keywordClassify(text)
            val (action, reply, detail) = executeIntent(intent, text, memFile)
            val t2 = System.nanoTime()
            val audio = tts.generate(reply, sid, speed)
            val t3 = System.nanoTime()
            val outName = "resp_${c.getString("id")}.wav"
            try {
                Wav.write(File(dir, outName), audio.samples, audio.sampleRate)
            } catch (_: Throwable) {
            }
            val goldAction = c.optString("gold_action", "")
            val goldSlot = c.optString("gold_slot", "")
            val actionOk = goldAction.isEmpty() || action == goldAction
            val slotOk = goldSlot.isEmpty() || text.contains(goldSlot) || reply.contains(goldSlot) ||
                detail.toString().contains(goldSlot) || detail.optString("hhmm", "") == goldSlot ||
                (detail.has("minutes") && detail.getInt("minutes") == parseTimeMinutes(goldSlot.replace(":", "点").replace("00", "整")))
            val ok = actionOk && slotOk
            if (ok) correct++
            out.put(
                JSONObject()
                    .put("id", c.getString("id"))
                    .put("gold_action", goldAction)
                    .put("gold_slot", goldSlot)
                    .put("text", text)
                    .put("intent", intent)
                    .put("kw_intent", kwIntent)
                    .put("action", action)
                    .put("reply", reply)
                    .put("detail", detail)
                    .put("ok", ok)
                    .put("asr_ms", decodeMs)
                    .put("intent_ms", (t2 - t1) / 1_000_000.0)
                    .put("tts_ms", (t3 - t2) / 1_000_000)
                    .put("tts_audio_ms", audio.samples.size * 1000L / audio.sampleRate)
                    .put("chain_ms", (t3 - t0) / 1_000_000)
                    .put("wav", outName),
            )
            progress("offline_cmd $i/${cmds.length()} ok=$ok")
        }
        rec.release()
        tts.release()
        return JSONObject().put("ok", true).put("asr_load_ms", asrLoad).put("tts_load_ms", ttsLoad)
            .put("n", cmds.length()).put("correct", correct).put("results", out)
    }

    fun kws(ctx: Context, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        progress("kws loading model")
        val (kws, loadMs) = buildKws(spec, dir)
        progress("kws loaded load_ms=$loadMs")
        val chunkSamples = 16000 * spec.optInt("chunk_ms", 100) / 1000
        val wavs = spec.getJSONArray("wavs")
        val out = JSONArray()
        var tp = 0
        var fp = 0
        var fn = 0
        var tn = 0
        for (i in 0 until wavs.length()) {
            val w = wavs.getJSONObject(i)
            val data = Wav.read(BenchCore.inFile(dir, w.getString("path")), 16000)
            val samples = data.samples
            val stream = kws.createStream(spec.optString("keywords_pinyin", "d uǒ d uǒ @朵朵 #0.58/"))
            var off = 0
            var decodeNs = 0L
            var hit = ""
            var hitAtMs = -1L
            var chunks = 0
            val chunkMs = ArrayList<Long>()
            while (off < samples.size) {
                val n = minOf(chunkSamples, samples.size - off)
                val chunk = samples.copyOfRange(off, off + n)
                val c0 = System.nanoTime()
                stream.acceptWaveform(chunk, 16000)
                var guard = 0
                while (kws.isReady(stream) && guard < 4) {
                    kws.decode(stream)
                    guard++
                }
                val r = kws.getResult(stream)
                val ms = (System.nanoTime() - c0) / 1_000_000
                decodeNs += ms
                chunkMs.add(ms)
                chunks++
                if (hit.isEmpty() && r.keyword.isNotEmpty()) {
                    hit = r.keyword
                    hitAtMs = (off + n) * 1000L / 16000
                }
                off += n
            }
            stream.release()
            val positive = w.optBoolean("positive", false)
            if (positive && hit.isNotEmpty()) tp++
            if (positive && hit.isEmpty()) fn++
            if (!positive && hit.isNotEmpty()) fp++
            if (!positive && hit.isEmpty()) tn++
            val cm = chunkMs.sorted()
            out.put(
                JSONObject().put("id", w.getString("id")).put("positive", positive).put("hit", hit)
                    .put("hit_at_ms", hitAtMs).put("decode_ms", decodeNs / 1_000_000)
                    .put("chunk_p50", if (cm.isNotEmpty()) cm[cm.size / 2] else 0)
                    .put("chunk_p95", if (cm.isNotEmpty()) cm[(cm.size * 0.95).toInt().coerceAtMost(cm.size - 1)] else 0)
                    .put("chunks", chunks),
            )
            progress("kws $i/${wavs.length()}")
        }
        kws.release()
        return JSONObject().put("ok", true).put("load_ms", loadMs).put("tp", tp).put("fn", fn)
            .put("fp", fp).put("tn", tn).put("results", out)
    }

    private fun pctOf(sorted: List<Long>, p: Double): Long {
        if (sorted.isEmpty()) return 0
        return sorted[((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)]
    }

    /** 多模型并发：ASR + VAD + 声纹 + TTS 同时跑，同时统计主线程 Choreographer 帧间隔、CPU/PSS。 */
    fun concurrency(ctx: Context, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        val durationMs = spec.optLong("duration_ms", 20000)
        val asrSpec = spec.getJSONObject("asr")
        val (rec, asrLoad) = buildRecognizer(asrSpec, dir)
        val (tts, ttsLoad) = buildTts(spec.getJSONObject("tts"), dir)
        val vadModel = BenchCore.inFile(dir, spec.getString("vad_model")).absolutePath
        val vadCfg = VadModelConfig(
            sileroVadModelConfig = SileroVadModelConfig(
                model = vadModel, threshold = 0.5f, minSilenceDuration = 0.25f, minSpeechDuration = 0.25f, windowSize = 512,
            ),
            sampleRate = 16000, numThreads = 1, provider = "cpu", debug = false,
        )
        val vad = SherpaFile.createFromFile(Vad::class.java, vadCfg)
        val spk = SherpaFile.createFromFile(
            SpeakerEmbeddingExtractor::class.java,
            SpeakerEmbeddingExtractorConfig(model = BenchCore.inFile(dir, spec.getString("speaker_model")).absolutePath, numThreads = 1, debug = false, provider = "cpu"),
        )
        val kwsSpec = spec.optJSONObject("kws")
        val kws = if (kwsSpec != null) buildKws(kwsSpec, dir).first else null
        val kwsWav = if (kwsSpec != null) Wav.read(BenchCore.inFile(dir, spec.getString("kws_wav")), 16000).samples else FloatArray(0)
        val kwsPinyin = spec.optString("keywords_pinyin", "d uǒ d uǒ @朵朵 #0.58/")
        val kwsChunks = java.util.concurrent.atomic.AtomicLong(0)
        val kwsMs = java.util.concurrent.atomic.AtomicLong(0)
        val kwsHits = java.util.concurrent.atomic.AtomicLong(0)
        val asrWav = Wav.read(BenchCore.inFile(dir, spec.getString("asr_wav")), 16000).samples
        val vadWav = Wav.read(BenchCore.inFile(dir, spec.getString("vad_wav")), 16000).samples
        val spkWav = Wav.read(BenchCore.inFile(dir, spec.getString("spk_wav")), 16000).samples
        val ttsText = spec.optString("tts_text", "好的，我在呢。")
        val chunkSamples = 1600
        val stop = AtomicBoolean(false)
        val asrChunks = java.util.concurrent.atomic.AtomicLong(0)
        val asrMs = java.util.concurrent.atomic.AtomicLong(0)
        val vadWins = java.util.concurrent.atomic.AtomicLong(0)
        val vadMs = java.util.concurrent.atomic.AtomicLong(0)
        val spkN = java.util.concurrent.atomic.AtomicLong(0)
        val spkMs = java.util.concurrent.atomic.AtomicLong(0)
        val ttsN = java.util.concurrent.atomic.AtomicLong(0)
        val ttsMs = java.util.concurrent.atomic.AtomicLong(0)

        val memBefore = Mem.snapshot(ctx)
        val cpuBefore = android.os.Process.getElapsedCpuTime()

        // 主线程帧率采样
        val frameTimes = java.util.Collections.synchronizedList(ArrayList<Long>())
        val handler = Handler(Looper.getMainLooper())
        var lastFrame = 0L
        val frameCb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (stop.get()) return
                if (lastFrame != 0L) frameTimes.add((frameTimeNanos - lastFrame) / 1_000_000)
                lastFrame = frameTimeNanos
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
        handler.post { Choreographer.getInstance().postFrameCallback(frameCb) }

        val tAsr = Thread({
            while (!stop.get()) {
                val stream = rec.createStream()
                var off = 0
                while (off + chunkSamples <= asrWav.size && !stop.get()) {
                    val chunk = asrWav.copyOfRange(off, off + chunkSamples)
                    val c0 = System.nanoTime()
                    stream.acceptWaveform(chunk, 16000)
                    while (rec.isReady(stream)) rec.decode(stream)
                    asrMs.addAndGet((System.nanoTime() - c0) / 1_000_000)
                    asrChunks.incrementAndGet()
                    off += chunkSamples
                }
                stream.release()
            }
        }, "conc-asr")
        val tVad = Thread({
            while (!stop.get()) {
                var off = 0
                while (off + 512 <= vadWav.size && !stop.get()) {
                    val chunk = vadWav.copyOfRange(off, off + 512)
                    val c0 = System.nanoTime()
                    vad.acceptWaveform(chunk)
                    vad.isSpeechDetected()
                    vadMs.addAndGet((System.nanoTime() - c0) / 1_000_000)
                    vadWins.incrementAndGet()
                    off += 512
                }
                vad.flush()
            }
        }, "conc-vad")
        val tSpk = Thread({
            while (!stop.get()) {
                val s0 = System.nanoTime()
                val stream = spk.createStream()
                stream.acceptWaveform(spkWav, 16000)
                stream.inputFinished()
                var w = 0
                while (!spk.isReady(stream) && w < 2000) {
                    Thread.sleep(5)
                    w += 5
                }
                spk.compute(stream)
                stream.release()
                spkMs.addAndGet((System.nanoTime() - s0) / 1_000_000)
                spkN.incrementAndGet()
            }
        }, "conc-spk")
        val tTts = Thread({
            while (!stop.get()) {
                val c0 = System.nanoTime()
                tts.generate(ttsText, 0, 1.0f)
                ttsMs.addAndGet((System.nanoTime() - c0) / 1_000_000)
                ttsN.incrementAndGet()
            }
        }, "conc-tts")

        val tKws = Thread({
            while (!stop.get() && kws != null) {
                val stream = kws.createStream(kwsPinyin)
                var off = 0
                while (off + chunkSamples <= kwsWav.size && !stop.get()) {
                    val chunk = kwsWav.copyOfRange(off, off + chunkSamples)
                    val c0 = System.nanoTime()
                    stream.acceptWaveform(chunk, 16000)
                    var guard = 0
                    while (kws.isReady(stream) && guard < 4) {
                        kws.decode(stream)
                        guard++
                    }
                    val r = kws.getResult(stream)
                    kwsMs.addAndGet((System.nanoTime() - c0) / 1_000_000)
                    kwsChunks.incrementAndGet()
                    if (r.keyword.isNotEmpty()) kwsHits.incrementAndGet()
                    off += chunkSamples
                }
                stream.release()
            }
        }, "conc-kws")

        tAsr.start(); tVad.start(); tSpk.start(); tTts.start(); if (kws != null) tKws.start()
        val start = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - start < durationMs) {
            Thread.sleep(200)
            progress("concurrency ${SystemClock.elapsedRealtime() - start}ms")
        }
        stop.set(true)
        tAsr.join(5000); tVad.join(5000); tSpk.join(5000); tTts.join(5000); if (kws != null) tKws.join(5000)
        val wall = SystemClock.elapsedRealtime() - start
        val cpuAfter = android.os.Process.getElapsedCpuTime()
        val memAfter = Mem.snapshot(ctx)

        val frames = ArrayList<Long>(frameTimes)
        frames.sort()
        val totalFrames = frames.size
        val dropped = frames.count { it > 25 }
        rec.release(); tts.release(); vad.release(); spk.release(); kws?.release()
        return JSONObject()
            .put("ok", true)
            .put("wall_ms", wall)
            .put("load_ms", JSONObject().put("asr", asrLoad).put("tts", ttsLoad))
            .put("cpu_ms", cpuAfter - cpuBefore)
            .put("cpu_pct", (cpuAfter - cpuBefore).toDouble() / wall * 100.0)
            .put("mem_before", memBefore).put("mem_after", memAfter)
            .put("asr", JSONObject().put("chunks", asrChunks.get()).put("decode_ms", asrMs.get())
                .put("audio_ms", asrChunks.get() * 100L).put("rtf", asrMs.get().toDouble() / maxOf(1, asrChunks.get() * 100L)))
            .put("vad", JSONObject().put("windows", vadWins.get()).put("infer_ms", vadMs.get())
                .put("ms_per_window", vadMs.get().toDouble() / maxOf(1, vadWins.get())))
            .put("speaker", JSONObject().put("n", spkN.get()).put("ms", spkMs.get())
                .put("ms_mean", spkMs.get().toDouble() / maxOf(1, spkN.get())))
            .put("tts", JSONObject().put("n", ttsN.get()).put("ms", ttsMs.get())
                .put("ms_mean", ttsMs.get().toDouble() / maxOf(1, ttsN.get())))
            .put("kws", JSONObject().put("chunks", kwsChunks.get()).put("ms", kwsMs.get())
                .put("ms_per_chunk", kwsMs.get().toDouble() / maxOf(1, kwsChunks.get()))
                .put("hits", kwsHits.get()))
            .put("frames", JSONObject().put("n", totalFrames).put("p50_ms", pctOf(frames, 0.5))
                .put("p95_ms", pctOf(frames, 0.95)).put("max_ms", if (frames.isNotEmpty()) frames.last() else 0)
                .put("dropped_gt25ms", dropped).put("fps", totalFrames * 1000.0 / maxOf(1, wall)))
    }
}
