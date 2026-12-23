package com.deskpet.bench

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt

/** ONNX Runtime flavor：bge 语义向量 / Smart Turn 语义结束判断。 */
object FlavorTasks {
    fun flavor(): String = "ort"

    fun probe(ctx: Context): JSONObject {
        val o = JSONObject()
        try {
            val providers = OrtEnvironment.getAvailableProviders().map { it.name }
            o.put("ort_providers", JSONArray(providers))
        } catch (e: Throwable) {
            o.put("ort_providers_error", e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
        try {
            OrtSession.SessionOptions().use { it.addNnapi() }
            o.put("nnapi_ep_option_ok", true)
        } catch (e: Throwable) {
            o.put("nnapi_ep_option_ok", false)
            o.put("nnapi_ep_error", e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
        return o
    }

    fun run(ctx: Context, task: String, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject? {
        return when (task) {
            "embed" -> embed(spec, dir, progress)
            "turn_smart" -> turnSmart(spec, dir, progress)
            "concurrency" -> concurrency(ctx, spec, dir, progress)
            else -> null
        }
    }

    private fun pct(sorted: LongArray, p: Double): Long {
        if (sorted.isEmpty()) return 0
        val idx = ((sorted.size - 1) * p).toInt().coerceIn(0, sorted.size - 1)
        return sorted[idx]
    }

    private fun stats(times: List<Long>): JSONObject {
        val s = times.sorted().toLongArray()
        val mean = if (times.isEmpty()) 0.0 else times.average()
        return JSONObject()
            .put("n", times.size)
            .put("p50_ms", pct(s, 0.5))
            .put("p95_ms", pct(s, 0.95))
            .put("min_ms", if (s.isEmpty()) 0 else s.first())
            .put("max_ms", if (s.isEmpty()) 0 else s.last())
            .put("mean_ms", Math.round(mean * 100.0) / 100.0)
    }

    private fun createSession(env: OrtEnvironment, path: String, threads: Int, nnapi: Boolean): OrtSession {
        val opts = OrtSession.SessionOptions()
        opts.setIntraOpNumThreads(threads)
        opts.setInterOpNumThreads(1)
        opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        if (nnapi) opts.addNnapi()
        return env.createSession(path, opts)
    }

    private class EmbedModel(val env: OrtEnvironment, val session: OrtSession) {
        val inputNames: Set<String> = session.inputNames
        val hasTypeIds = inputNames.contains("token_type_ids")
        var dim: Int = 0

        fun run(idsList: List<LongArray>, padTo: Int = -1): FloatArray {
            val b = idsList.size
            val L = if (padTo > 0) padTo else idsList.maxOf { it.size }
            val ids = LongArray(b * L)
            val mask = LongArray(b * L)
            val type = LongArray(b * L)
            for (bi in 0 until b) {
                val src = idsList[bi]
                for (j in 0 until L) {
                    if (j < src.size) {
                        ids[bi * L + j] = src[j]
                        mask[bi * L + j] = 1L
                    }
                }
            }
            val tensors = ArrayList<OnnxTensor>()
            try {
                val tIds = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(b.toLong(), L.toLong()))
                tensors.add(tIds)
                val tMask = OnnxTensor.createTensor(env, LongBuffer.wrap(mask), longArrayOf(b.toLong(), L.toLong()))
                tensors.add(tMask)
                val feeds = HashMap<String, OnnxTensor>()
                feeds["input_ids"] = tIds
                feeds["attention_mask"] = tMask
                if (hasTypeIds) {
                    val tType = OnnxTensor.createTensor(env, LongBuffer.wrap(type), longArrayOf(b.toLong(), L.toLong()))
                    tensors.add(tType)
                    feeds["token_type_ids"] = tType
                }
                session.run(feeds).use { res ->
                    val outTensor = res.get(0) as OnnxTensor
                    val shape = outTensor.info.shape
                    val d = if (shape.size >= 3) shape[2].toInt() else shape[1].toInt()
                    dim = d
                    val fb: FloatBuffer = outTensor.floatBuffer
                    val result = FloatArray(b * d)
                    for (bi in 0 until b) {
                        // CLS pooling：取每个样本第一个 token
                        val off = bi * L * d
                        var norm = 0.0
                        for (j in 0 until d) {
                            val v = fb.get(off + j)
                            result[bi * d + j] = v
                            norm += v.toDouble() * v
                        }
                        val inv = (1.0 / (sqrt(norm) + 1e-12)).toFloat()
                        for (j in 0 until d) result[bi * d + j] *= inv
                    }
                    return result
                }
            } finally {
                for (t in tensors) try {
                    t.close()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun embed(spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        val modelPath = BenchCore.inFile(dir, spec.getString("model")).absolutePath
        val vocabPath = BenchCore.inFile(dir, spec.getString("vocab"))
        val threads = spec.optInt("threads", 4)
        val maxLen = spec.optInt("max_len", 128)
        val batchSize = spec.optInt("batch_size", 8)
        val warmup = spec.optInt("warmup", 10)
        val iters = spec.optInt("iters", 100)
        val timingText = spec.optString("timing_text", "我今天早上吃了两个包子，然后去公司上班。")
        val topK = spec.optInt("top_k", 5)
        val out = JSONObject()

        val tokenizer = BertTokenizer(vocabPath)
        val env = OrtEnvironment.getEnvironment()
        val tLoad = System.nanoTime()
        val session = createSession(env, modelPath, threads, false)
        val model = EmbedModel(env, session)
        out.put("load_ms", (System.nanoTime() - tLoad) / 1_000_000)
        out.put("threads", threads)

        val timingIds = tokenizer.encode(timingText, maxLen)
        out.put("timing_tokens", timingIds.size)
        // 预热 + 计时
        for (i in 0 until warmup) model.run(listOf(timingIds))
        val times = ArrayList<Long>(iters)
        for (i in 0 until iters) {
            val t0 = System.nanoTime()
            model.run(listOf(timingIds))
            times.add((System.nanoTime() - t0) / 1_000_000)
            if (i % 20 == 0) progress("embed timing $i/$iters")
        }
        out.put("infer", stats(times))
        out.put("dim", model.dim)

        // NNAPI EP 实测（同一模型）
        if (spec.optBoolean("nnapi", false)) {
            try {
                val ns = createSession(env, modelPath, threads, true)
                val nm = EmbedModel(env, ns)
                val nTimes = ArrayList<Long>()
                var ref: FloatArray? = null
                for (i in 0 until 3) {
                    val t0 = System.nanoTime()
                    ref = nm.run(listOf(timingIds))
                    nTimes.add((System.nanoTime() - t0) / 1_000_000)
                }
                val cpu = model.run(listOf(timingIds))
                var dot = 0.0
                for (j in cpu.indices) dot += cpu[j].toDouble() * ref!![j]
                out.put("nnapi_ep", JSONObject().put("ok", true).put("times_ms", JSONArray(nTimes)).put("cosine_vs_cpu", dot))
                ns.close()
            } catch (e: Throwable) {
                out.put("nnapi_ep", JSONObject().put("ok", false).put("error", e.javaClass.simpleName + ": " + (e.message ?: "").take(300)))
            }
        }

        val docs = spec.optJSONArray("docs")
        if (docs != null && docs.length() > 0) {
            val n = docs.length()
            val tokenized = ArrayList<LongArray>(n)
            progress("tokenize $n docs")
            val tokStart = System.nanoTime()
            for (i in 0 until n) {
                tokenized.add(tokenizer.encode(docs.getJSONObject(i).getString("text"), maxLen))
            }
            out.put("tokenize_docs_ms", (System.nanoTime() - tokStart) / 1_000_000)
            val dim = model.dim
            val all = FloatArray(n * dim)
            val preStart = System.nanoTime()
            var i = 0
            val perDocMs = ArrayList<Long>()
            progress("embed docs start")
            while (i < n) {
                val end = minOf(i + batchSize, n)
                val batch = tokenized.subList(i, end)
                val t0 = System.nanoTime()
                val embs = model.run(batch)
                val ms = (System.nanoTime() - t0) / 1_000_000
                val per = ms.toDouble() / batch.size
                for (k in 0 until batch.size) perDocMs.add(Math.round(per * 100.0) / 100)
                System.arraycopy(embs, 0, all, i * dim, batch.size * dim)
                i = end
                if (i % 100 < batchSize) progress("embed docs $i/$n")
            }
            val preMs = (System.nanoTime() - preStart) / 1_000_000
            out.put("docs", n)
            out.put("precompute_ms", preMs)
            out.put("per_doc_ms_mean", Math.round(preMs.toDouble() / n * 100.0) / 100.0)
            out.put("dim", dim)
            val binName = spec.optString("out_bin", "emb_docs.bin")
            val binFile = File(dir, binName)
            FileOutputStream(binFile).use { fos ->
                val bb = ByteBuffer.allocate(all.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                bb.asFloatBuffer().put(all)
                fos.write(bb.array())
            }
            out.put("out_bin", binName)

            val queries = spec.optJSONArray("queries")
            if (queries != null && queries.length() > 0) {
                val qn = queries.length()
                val qEmb = Array(qn) { FloatArray(dim) }
                val qTimes = ArrayList<Long>(qn)
                val qTokStart = System.nanoTime()
                val qIds = ArrayList<LongArray>(qn)
                for (qi in 0 until qn) qIds.add(tokenizer.encode(queries.getJSONObject(qi).getString("text"), maxLen))
                out.put("tokenize_queries_ms", (System.nanoTime() - qTokStart) / 1_000_000)
                for (qi in 0 until qn) {
                    val t0 = System.nanoTime()
                    val e = model.run(listOf(qIds[qi]))
                    qTimes.add((System.nanoTime() - t0) / 1_000_000)
                    System.arraycopy(e, 0, qEmb[qi], 0, dim)
                    if (qi % 20 == 0) progress("embed queries $qi/$qn")
                }
                out.put("query_embed", stats(qTimes))
                val scales = spec.optJSONArray("scales") ?: JSONArray(listOf(100, 1000, 10000))
                val scaleOut = JSONObject()
                for (si in 0 until scales.length()) {
                    val scale = minOf(scales.getInt(si), n)
                    val arr = JSONArray()
                    val dotTimes = ArrayList<Long>(qn)
                    for (qi in 0 until qn) {
                        val t0 = System.nanoTime()
                        val bestIds = IntArray(topK) { -1 }
                        val bestVals = FloatArray(topK) { -2f }
                        val q = qEmb[qi]
                        for (di in 0 until scale) {
                            val off = di * dim
                            var s = 0f
                            for (j in 0 until dim) s += q[j] * all[off + j]
                            if (s > bestVals[topK - 1]) {
                                var pos = topK - 1
                                while (pos > 0 && s > bestVals[pos - 1]) {
                                    bestVals[pos] = bestVals[pos - 1]
                                    bestIds[pos] = bestIds[pos - 1]
                                    pos--
                                }
                                bestVals[pos] = s
                                bestIds[pos] = di
                            }
                        }
                        dotTimes.add((System.nanoTime() - t0) / 1_000_000)
                        val ids = JSONArray()
                        val scores = JSONArray()
                        for (k in 0 until topK) {
                            if (bestIds[k] >= 0) {
                                ids.put(docs.getJSONObject(bestIds[k]).getString("id"))
                                scores.put(Math.round(bestVals[k] * 10000.0) / 10000.0)
                            }
                        }
                        arr.put(JSONObject().put("id", queries.getJSONObject(qi).getString("id")).put("ids", ids).put("scores", scores))
                    }
                    scaleOut.put(scale.toString(), JSONObject().put("results", arr).put("dot", stats(dotTimes)))
                }
                out.put("retrieval", scaleOut)
            }
        }
        session.close()
        out.put("ok", true)
        return out
    }

    // ---------------- Smart Turn ----------------

    /** 多模型并发：bge 向量 + Smart Turn 同时推理，同时统计主线程帧率 / CPU / PSS。 */
    private fun concurrency(ctx: Context, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        val durationMs = spec.optLong("duration_ms", 20000)
        val env = OrtEnvironment.getEnvironment()
        val embedPath = BenchCore.inFile(dir, spec.getString("model")).absolutePath
        val vocab = BertTokenizer(BenchCore.inFile(dir, spec.getString("vocab")))
        val embedThreads = spec.optInt("embed_threads", 4)
        val turnThreads = spec.optInt("turn_threads", 1)
        val embedSession = createSession(env, embedPath, embedThreads, false)
        val embedModel = EmbedModel(env, embedSession)
        val turnPath = BenchCore.inFile(dir, spec.getString("turn_model")).absolutePath
        val turnSession = createSession(env, turnPath, turnThreads, false)
        val mel = loadMelFilters(BenchCore.inFile(dir, spec.optString("mel_filters", "models/smart-turn/mel_filters.bin")))
        val melObj = WhisperMel(mel)
        val wav = Wav.read(BenchCore.inFile(dir, spec.getString("wav")), 16000)
        val feats = melObj.logMel8s(wav.samples)
        val text = spec.optString("text", "帮我定一个早上七点的闹钟")
        val ids = vocab.encode(text, 64)
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(feats), longArrayOf(1, 80, 800))
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val embN = java.util.concurrent.atomic.AtomicLong(0)
        val embMs = java.util.concurrent.atomic.AtomicLong(0)
        val turnN = java.util.concurrent.atomic.AtomicLong(0)
        val turnMs = java.util.concurrent.atomic.AtomicLong(0)
        val memBefore = Mem.snapshot(ctx)
        val cpuBefore = android.os.Process.getElapsedCpuTime()
        val frameTimes = java.util.Collections.synchronizedList(ArrayList<Long>())
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var lastFrame = 0L
        val frameCb = object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (stop.get()) return
                if (lastFrame != 0L) frameTimes.add((frameTimeNanos - lastFrame) / 1_000_000)
                lastFrame = frameTimeNanos
                android.view.Choreographer.getInstance().postFrameCallback(this)
            }
        }
        handler.post { android.view.Choreographer.getInstance().postFrameCallback(frameCb) }
        val tEmb = Thread({
            while (!stop.get()) {
                val c0 = System.nanoTime()
                embedModel.run(listOf(ids))
                embMs.addAndGet((System.nanoTime() - c0) / 1_000_000)
                embN.incrementAndGet()
            }
        }, "conc-embed")
        val tTurn = Thread({
            while (!stop.get()) {
                val c0 = System.nanoTime()
                turnSession.run(mapOf("input_features" to tensor)).use { it.get(0) }
                turnMs.addAndGet((System.nanoTime() - c0) / 1_000_000)
                turnN.incrementAndGet()
            }
        }, "conc-turn")
        tEmb.start(); tTurn.start()
        val start = android.os.SystemClock.elapsedRealtime()
        while (android.os.SystemClock.elapsedRealtime() - start < durationMs) {
            Thread.sleep(200)
            progress("ort concurrency ${android.os.SystemClock.elapsedRealtime() - start}ms")
        }
        stop.set(true)
        tEmb.join(5000); tTurn.join(5000)
        val wall = android.os.SystemClock.elapsedRealtime() - start
        val cpuAfter = android.os.Process.getElapsedCpuTime()
        val memAfter = Mem.snapshot(ctx)
        val frames = ArrayList(frameTimes).sorted()
        tensor.close(); embedSession.close(); turnSession.close()
        return JSONObject().put("ok", true).put("wall_ms", wall)
            .put("cpu_ms", cpuAfter - cpuBefore).put("cpu_pct", (cpuAfter - cpuBefore).toDouble() / wall * 100.0)
            .put("mem_before", memBefore).put("mem_after", memAfter)
            .put("embed", JSONObject().put("n", embN.get()).put("ms", embMs.get())
                .put("ms_mean", embMs.get().toDouble() / maxOf(1, embN.get())).put("threads", embedThreads))
            .put("turn", JSONObject().put("n", turnN.get()).put("ms", turnMs.get())
                .put("ms_mean", turnMs.get().toDouble() / maxOf(1, turnN.get())).put("threads", turnThreads))
            .put("frames", JSONObject().put("n", frames.size).put("p50_ms", pct(frames.toLongArray(), 0.5))
                .put("p95_ms", pct(frames.toLongArray(), 0.95))
                .put("max_ms", if (frames.isNotEmpty()) frames.last() else 0)
                .put("dropped_gt25ms", frames.count { it > 25 })
                .put("fps", frames.size * 1000.0 / maxOf(1, wall)))
    }

    private fun turnSmart(spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        val modelPath = BenchCore.inFile(dir, spec.getString("model")).absolutePath
        val threads = spec.optInt("threads", 4)
        val warmup = spec.optInt("warmup", 3)
        val repeat = spec.optInt("repeat", 1)
        val melPath = BenchCore.inFile(dir, spec.optString("mel_filters", "models/smart-turn/mel_filters.bin")).absolutePath
        val mel = loadMelFilters(File(melPath))
        val env = OrtEnvironment.getEnvironment()
        val t0 = System.nanoTime()
        val session = createSession(env, modelPath, threads, false)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        val wavs = spec.getJSONArray("wavs")
        val results = JSONArray()
        val feats = WhisperMel(mel)
        val featTimes = ArrayList<Long>()
        val inferTimes = ArrayList<Long>()
        var run = 0
        while (run < repeat + warmup) {
            val isWarm = run < warmup
            for (i in 0 until wavs.length()) {
                val w = wavs.getJSONObject(i)
                val data = Wav.read(BenchCore.inFile(dir, w.getString("path")), 16000)
                val f0 = System.nanoTime()
                val features = feats.logMel8s(data.samples)
                val featMs = (System.nanoTime() - f0) / 1_000_000
                val t1 = System.nanoTime()
                val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(features), longArrayOf(1, 80, 800))
                val prob: Float
                try {
                    session.run(mapOf("input_features" to tensor)).use { res ->
                        val outT = res.get(0) as OnnxTensor
                        prob = outT.floatBuffer.get(0)
                    }
                } finally {
                    tensor.close()
                }
                val inferMs = (System.nanoTime() - t1) / 1_000_000
                if (!isWarm) {
                    featTimes.add(featMs)
                    inferTimes.add(inferMs)
                    results.put(
                        JSONObject()
                            .put("id", w.getString("id"))
                            .put("label", w.optInt("label", -1))
                            .put("prob", Math.round(prob * 10000.0) / 10000.0)
                            .put("pred", if (prob > 0.5f) 1 else 0)
                            .put("feature_ms", featMs)
                            .put("infer_ms", inferMs)
                            .put("run", run - warmup),
                    )
                }
                progress("turn_smart run=$run wav=$i/${wavs.length()}")
            }
            run++
        }
        session.close()
        return JSONObject()
            .put("ok", true)
            .put("load_ms", loadMs)
            .put("threads", threads)
            .put("feature", stats(featTimes))
            .put("infer", stats(inferTimes))
            .put("results", results)
    }

    private fun loadMelFilters(file: File): FloatArray {
        val bytes = file.readBytes()
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val fb = bb.asFloatBuffer()
        val out = FloatArray(fb.remaining())
        fb.get(out)
        return out
    }

    /**
     * WhisperFeatureExtractor(chunk_length=8) 的等价实现：
     * 8s 波形（不足前补零/超长取末尾）→ 反射填充 200 → 400 点 Hann 窗 STFT（帧长 400、hop 160、400 帧）
     * → 功率谱 → 80 mel 滤波器 → log10 → 全局 max-8 截断 → (x+4)/4 → 补零到 800 帧。
     */
    class WhisperMel(private val melFilters: FloatArray) { // [201][80] row-major
        private val win = FloatArray(400) { i -> 0.5f - 0.5f * cos(2.0 * Math.PI * i / 400.0).toFloat() }
        private val cosTab = FloatArray(201 * 400)
        private val sinTab = FloatArray(201 * 400)

        init {
            for (k in 0..200) {
                for (n in 0..399) {
                    val a = 2.0 * Math.PI * k * n / 400.0
                    cosTab[k * 400 + n] = cos(a).toFloat()
                    sinTab[k * 400 + n] = sin(a).toFloat()
                }
            }
        }

        fun logMel8s(samples: FloatArray): FloatArray {
            val n = 8 * 16000 // 128000 samples = 8s @16k
            val x = FloatArray(n)
            if (samples.size >= n) {
                System.arraycopy(samples, samples.size - n, x, 0, n)
            } else {
                System.arraycopy(samples, 0, x, n - samples.size, samples.size)
            }
            // 反射填充 200（与 np.pad mode=reflect 一致）
            val padded = FloatArray(n + 400)
            for (i in 0 until 200) {
                padded[i] = x[200 - i]
                padded[n + 200 + i] = x[n - 2 - i]
            }
            System.arraycopy(x, 0, padded, 200, n)
            val frames = 800
            val melSpec = FloatArray(80 * frames)
            val frame = FloatArray(400)
            val power = FloatArray(201)
            for (t in 0 until frames) {
                val base = t * 160
                for (i in 0 until 400) frame[i] = padded[base + i] * win[i]
                for (k in 0..200) {
                    var re = 0f
                    var im = 0f
                    val co = k * 400
                    for (i in 0 until 400) {
                        val v = frame[i]
                        re += v * cosTab[co + i]
                        im -= v * sinTab[co + i]
                    }
                    power[k] = re * re + im * im
                }
                for (m in 0 until 80) {
                    var acc = 0f
                    for (k in 0..200) acc += melFilters[k * 80 + m] * power[k]
                    melSpec[m * frames + t] = if (acc < 1e-10f) 1e-10f else acc
                }
            }
            var maxLog = -1e30f
            for (i in melSpec.indices) {
                val v = (ln(melSpec[i].toDouble()) / ln(10.0)).toFloat()
                melSpec[i] = v
                if (v > maxLog) maxLog = v
            }
            val out = FloatArray(80 * 800)
            val floor = maxLog - 8f
            for (m in 0 until 80) {
                for (t in 0 until frames) {
                    var v = melSpec[m * frames + t]
                    if (v < floor) v = floor
                    out[m * 800 + t] = (v + 4f) / 4f
                }
            }
            return out
        }
    }
}
