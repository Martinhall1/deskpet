package com.deskpet.eyes.core.household

import android.content.Context
import android.content.res.AssetManager
import android.util.Log
import com.deskpet.eyes.core.dev.DevConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * P5.0 双人声纹识别引擎（复用 P4.12 已评测的 CAM++ 模型 + sherpa-onnx 提取器）。
 *
 * 设计要点：
 * - 单线程后台串行提取，不阻塞 Realtime 上行、不抢占麦克风（复用会话采集 PCM）。
 * - 每轮独立识别，支持同一会话两人交替讲话。
 * - 判定：有效语音时长 → 单人相似度阈值 → 候选分差；不满足一律 UNKNOWN，不强行二选一。
 * - 识别在后台异步完成，调用方必须携带 turnId 关联语音轮次。
 */
class SpeakerEngine(private val ctx: Context) {

    private val store = SpeakerProfileStore.get(ctx)
    private val exec: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-speaker").apply { isDaemon = true }
    }

    @Volatile private var extractor: SpeakerEmbeddingExtractor? = null
    @Volatile private var loading = false
    @Volatile var loadMs = 0L
        private set
    private val turnCounter = AtomicInteger(0)

    // P5.7 声纹自动学习：高置信样本先加密暂存，跨独立会话再次确认后才追加到成员段。
    // 排除项：短语音、低相似度/低分差、朵朵自身播报期间、学习关闭；同成员 10 分钟内最多学 1 段。
    @Volatile private var lastLearnAt = HashMap<String, Long>()
    /** 冷启动缓存：最近一次 UNKNOWN 轮的 embedding（仅内存，15s 有效），用于「我是XX」自助绑定。 */
    @Volatile private var pendingBootstrap: PendingBootstrap? = null
    @Volatile var autoLearnCount = 0
        private set

    // Phase 9.7 声明锚定学习：自我介绍绑定成功后 15 分钟内，该成员后续高相似轮次
    // 以放宽门槛（但不低于硬底线）追加 anchor 段，把「近场注册 vs 日常远场」的域差距补进注册库。
    @Volatile private var anchorOwner = ""
    @Volatile private var anchorUntil = 0L
    @Volatile private var anchorCount = 0

    /** 声明锚定学习窗口开启（VoiceSession 在自我介绍绑定成功处调用）。 */
    fun markAnchor(owner: SpeakerId) {
        if (owner == SpeakerId.UNKNOWN) return
        anchorOwner = owner.id
        anchorUntil = System.currentTimeMillis() + 15 * 60_000L
        anchorCount = 0
        Log.i(TAG, "SPEAKER_ANCHOR_OPEN member=${owner.id}")
    }

    /** 可调判定参数（deskpet_devconfig，管理界面/调试命令可改；重启后保留）。 */
    @Volatile var threshold: Float = 0.60f
        private set
    @Volatile var margin: Float = 0.04f
        private set
    @Volatile var minSpeechMs: Long = 1200L
        private set

    init {
        reloadTuning()
    }

    /** 从运行时配置重新加载判定参数；下一轮识别立即生效。 */
    fun reloadTuning() {
        threshold = DevConfig.float(ctx, "speaker_threshold", 0.56f).coerceIn(0.3f, 0.95f)
        margin = DevConfig.float(ctx, "speaker_margin", 0.04f).coerceIn(0f, 0.3f)
        minSpeechMs = DevConfig.long(ctx, "speaker_min_speech_ms", 1200L).coerceIn(200L, 5000L)
        Log.i(TAG, "SPEAKER_TUNING t=$threshold m=$margin min_ms=$minSpeechMs")
    }

    val dim: Int get() = extractor?.dim() ?: 0
    val isLoaded: Boolean get() = extractor != null

    /** 确保模型已加载（后台线程）；另一加载正在进行时最多等待 30s。返回是否可用。 */
    fun ensureLoaded(waitOther: Boolean = true): Boolean {
        if (extractor != null) return true
        var shouldLoad = false
        val deadline = System.currentTimeMillis() + 30_000L
        while (!shouldLoad) {
            synchronized(this) {
                if (extractor != null) return true
                if (!loading) {
                    loading = true
                    shouldLoad = true
                }
            }
            if (!shouldLoad) {
                if (!waitOther || System.currentTimeMillis() > deadline) return false
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                    return false
                }
            }
        }
        return try {
            val t0 = System.currentTimeMillis()
            val cfg = SpeakerEmbeddingExtractorConfig(
                model = ASSET_MODEL, numThreads = 1, debug = false, provider = "cpu",
            )
            val ext = SpeakerEmbeddingExtractor(ctx.assets as AssetManager, cfg)
            loadMs = System.currentTimeMillis() - t0
            extractor = ext
            Log.i(TAG, "SPEAKER_MODEL_LOADED asset=$ASSET_MODEL dim=${ext.dim()} load_ms=$loadMs")
            true
        } catch (e: Exception) {
            Log.w(TAG, "SPEAKER_MODEL_LOAD_FAIL ${e.javaClass.simpleName}")
            false
        } finally {
            synchronized(this) { loading = false }
        }
    }

    /** 预加载（APP 启动后调用一次，不阻塞主线程）。 */
    fun preloadAsync() {
        exec.execute { ensureLoaded() }
    }

    // ---------------- 注册 ----------------

    /**
     * 注册一段语音（3~5 段不同自然语音）：提取 embedding 后立即加密入库，PCM 随即丢弃。
     * @param pcm16k 16kHz 单声道 PCM16
     * @return 注册后总段数；-1 表示提取失败
     */
    fun enroll(speakerId: SpeakerId, pcm16k: ShortArray, src: String = "core", ref: String = ""): Int {
        if (speakerId == SpeakerId.UNKNOWN) return -1
        if (!ensureLoaded()) return -1
        val emb = extract(pcm16k) ?: return -1
        return try {
            store.appendEmbedding(speakerId, emb, src = src, ref = ref)
        } catch (e: Exception) {
            Log.w(TAG, "SPEAKER_ENROLL_FAIL ${e.javaClass.simpleName}")
            -1
        }
    }

    fun clearEnrollment(speakerId: SpeakerId) {
        store.clearEmbeddings(speakerId)
    }

    // ---------------- 识别 ----------------

    /**
     * 提交一轮语音异步识别。结果通过回调返回（带 turnId，调用方据此绑定转录）。
     * 回调在后台线程，调用方自行切主线程。
     */
    fun identifyAsync(turnId: Int, pcm16k: ShortArray, speechMs: Long, startedAtWall: Long, stoppedAtWall: Long,
                      taskContext: SpeakerTaskContext, callback: (SpeakerTurn) -> Unit) {
        exec.execute {
            val turn = try {
                identifyInternal(turnId, pcm16k, speechMs, startedAtWall, stoppedAtWall, null, taskContext)
            } catch (e: Exception) {
                Log.w(TAG, "SPEAKER_IDENTIFY_CALLBACK_FAIL ${e.javaClass.simpleName}: ${e.message}")
                val stopped = stoppedAtWall.takeIf { it > 0 } ?: System.currentTimeMillis()
                val fallback = SpeakerTurn(
                    turnId, SpeakerId.UNKNOWN, 0f, 0f, 0f, speechMs, 0L,
                    startedAtWall.takeIf { it > 0 } ?: (stopped - speechMs), stopped,
                    "ERROR", identifiedAt = System.currentTimeMillis(),
                )
                try { recordTurnObservation(fallback, assessQuality(pcm16k), null) } catch (_: Exception) {}
                fallback
            }
            try {
                callback(turn)
            } catch (e: Exception) {
                Log.w(TAG, "SPEAKER_RESULT_CALLBACK_FAIL ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    data class ReplayReference(val embedding: FloatArray, val sourceGroup: String = "")
    data class ReplayOptions(
        val threshold: Float,
        val margin: Float,
        val minSpeechMs: Long,
        val references: Map<SpeakerId, List<ReplayReference>>,
        val excludeReferenceGroup: String = "",
        val topK: Int = 1,
    )

    fun identifySync(turnId: Int, pcm16k: ShortArray, speechMs: Long, startedAtWall: Long, stoppedAtWall: Long): SpeakerTurn {
        val taskContext = SpeakerTaskContext(
            com.deskpet.eyes.core.capture.CaptureStore.isProtectedData(), 0L, 0,
        ) { _, _ -> true }
        return identifyInternal(turnId, pcm16k, speechMs, startedAtWall, stoppedAtWall, null, taskContext)
    }

    /** 仅供只读回放构建临时候选库；返回向量不落盘、不写注册库。 */
    fun replayEmbedding(pcm16k: ShortArray): FloatArray? = if (ensureLoaded()) extract(pcm16k) else null

    /** 正式识别核心的只读回放：不写观察/recent/自动学习/bootstrap，也不触碰聊天、记忆或数据库。 */
    fun replayIdentify(turnId: Int, pcm16k: ShortArray, speechMs: Long, startedAtWall: Long,
                       stoppedAtWall: Long, options: ReplayOptions): org.json.JSONObject {
        val turn = identifyInternal(turnId, pcm16k, speechMs, startedAtWall, stoppedAtWall, options)
        val q = assessQuality(pcm16k)
        return turn.toJson().put("ok", true).put("offline", true).put("quality", org.json.JSONObject()
            .put("ok", q.ok).put("reason", q.reason).put("duration_ms", q.durationMs)
            .put("voiced_ms", q.voicedMs).put("speech_rms_dbfs", q.speechRmsDbfs)
            .put("noise_dbfs", q.noiseDbfs).put("snr_db", q.snrDb)
            .put("peak", q.peak).put("clipped", q.clipped))
    }

    private fun identifyInternal(turnId: Int, pcm16k: ShortArray, speechMs: Long, startedAtWall: Long,
                                 stoppedAtWall: Long, replay: ReplayOptions?,
                                 taskContext: SpeakerTaskContext? = null): SpeakerTurn {
        val stopped = stoppedAtWall.takeIf { it > 0 } ?: System.currentTimeMillis()
        val started = startedAtWall.takeIf { it > 0 } ?: (stopped - speechMs)
        val replayThreshold = replay?.threshold ?: threshold
        val replayMargin = replay?.margin ?: margin
        val replayMinSpeechMs = replay?.minSpeechMs ?: minSpeechMs
        fun result(speaker: SpeakerId, sim: Float, runner: Float, decision: String, infer: Long,
                   scores: Map<String, Float> = emptyMap()) =
            SpeakerTurn(turnId, speaker, sim, runner, sim - runner, speechMs, infer, started, stopped, decision, scores,
                identifiedAt = if (infer > 0) System.currentTimeMillis() else 0L)

        fun early(turn: SpeakerTurn): SpeakerTurn {
            if (replay == null) {
                try {
                    recordTurnObservation(turn, assessQuality(pcm16k), null)
                } catch (_: Exception) {
                }
            }
            return turn
        }
        if (!ensureLoaded()) return early(result(SpeakerId.UNKNOWN, 0f, 0f, "ERROR", 0))
        if (speechMs < replayMinSpeechMs) return early(result(SpeakerId.UNKNOWN, 0f, 0f, "UNKNOWN_SHORT", 0))
        val t0 = System.currentTimeMillis()
        val emb = extract(pcm16k)
        val inferMs = System.currentTimeMillis() - t0
        if (emb == null || emb.isEmpty()) return early(result(SpeakerId.UNKNOWN, 0f, 0f, "ERROR", inferMs))

        val references = replay?.references ?: store.members().filter { it.registered }.associate { m ->
            m.speakerId to store.loadEmbeddings(m.speakerId).map { ReplayReference(it) }
        }
        var best: Pair<SpeakerId, Float>? = null
        var runner = 0f
        val scores = LinkedHashMap<String, Float>()
        for ((member, allRefs) in references) {
            val refs = if (replay == null || replay.excludeReferenceGroup.isBlank()) allRefs
            else allRefs.filter { it.sourceGroup.isBlank() || it.sourceGroup != replay.excludeReferenceGroup }
            if (refs.isEmpty()) continue
            val similarities = refs.map { cosine(emb, it.embedding) }.sortedDescending()
            val k = (replay?.topK ?: 1).coerceIn(1, similarities.size)
            val max = if (k == 1) similarities[0] else similarities.take(k).average().toFloat()
            scores[member.id] = max
            if (best == null || max > best.second) {
                runner = best?.second ?: 0f
                best = member to max
            } else if (max > runner) {
                runner = max
            }
        }
        if (references.isEmpty() || scores.isEmpty()) {
            if (replay == null && taskContext?.canMutate() == true && speechMs >= 2000L &&
                DevConfig.bool(ctx, "speaker_bootstrap_enabled", true)
            ) {
                pendingBootstrap = PendingBootstrap(emb, System.currentTimeMillis(), taskContext)
            }
            return early(result(SpeakerId.UNKNOWN, 0f, 0f, "NO_REF", inferMs, scores))
        }
        val (spk, sim) = best!!
        val decision = when {
            sim < replayThreshold -> "UNKNOWN_LOW"
            runner >= replayThreshold && sim - runner < replayMargin -> "UNKNOWN_MARGIN"
            else -> "MATCH"
        }
        val speaker = if (decision == "MATCH") spk else SpeakerId.UNKNOWN
        val turn = result(speaker, sim, runner, decision, inferMs, scores)
        if (replay != null) return turn

        Log.i(TAG, "SPEAKER_TURN $turn")
        val quality = assessQuality(pcm16k)
        val savedName = if (quality.ok) saveRecentSample(turn, pcm16k) else null
        recordTurnObservation(turn, quality, savedName)
        if (taskContext?.canMutate() == true) {
            autoLearn(turnId, spk, decision, emb, sim, runner, speechMs, quality, taskContext)
        }
        if (decision != "MATCH" && speechMs >= 2000L && taskContext?.canMutate() == true) {
            pendingBootstrap = PendingBootstrap(emb, System.currentTimeMillis(), taskContext)
        }
        return turn
    }

    /**
     * P5.7 高置信自动学习。只接收已通过阈值+分差判定的段；
     * 与已有段相似度过高（重复样本）不重复学习；低置信/重叠/电视声/朵朵播报一律不学。
     */
    private fun autoLearn(turnId: Int, spk: SpeakerId, decision: String, emb: FloatArray, sim: Float, runner: Float,
                          speechMs: Long, quality: SpeechQuality, taskContext: SpeakerTaskContext) {
        var action = "skip"
        var reason = ""
        var src = if (decision == "MATCH") "learn" else "anchor"
        var backup = ""
        var segments = -1
        try {
            if (!taskContext.canMutate()) return
            if (!DevConfig.bool(ctx, "speaker_autolearn_enabled", true)) return
            val gate = SpeakerLearningPolicy.shouldLearn(
                decision = decision, candidate = spk.id, anchorOwner = anchorOwner,
                anchorActive = anchorCount < 2 && System.currentTimeMillis() < anchorUntil,
                similarity = sim, runner = runner, threshold = threshold, margin = margin,
                qualityOk = quality.ok, speechMs = speechMs,
            )
            if (!gate.allowed) {
                reason = gate.reason
                Log.d(TAG, "SPEAKER_LEARN_SKIP reason=$reason decision=$decision sim=$sim")
                return
            }
            val anchored = gate.anchored
            src = if (anchored) "anchor" else "learn"
            val pm = try { com.deskpet.eyes.EngineHolder.proactive } catch (_: Exception) { null }
            if (pm?.isSpeaking() == true) {
                reason = "self_playback"
                return
            }
            try {
                if (com.deskpet.eyes.EngineHolder.voice?.isAssistantSpeaking() == true) {
                    reason = "assistant_playback"
                    return
                }
            } catch (_: Exception) {
            }
            val now = System.currentTimeMillis()
            if (!anchored) {
                val last = lastLearnAt[spk.id] ?: 0L
                if (now - last < 10 * 60_000L) {
                    reason = "rate_limited"
                    return
                }
            }
            for (ref in store.loadEmbeddings(spk)) {
                if (cosine(emb, ref) >= 0.985f) {
                    reason = "duplicate"
                    return
                }
            }
            val sessionKey = taskContext.sessionId.toString()
            val pending = store.loadLearningCandidate(spk)
            val candidateSimilarity = pending?.let { cosine(emb, it.embedding) } ?: 0f
            val candidate = SpeakerLearningPolicy.candidateAction(
                pendingSession = pending?.sessionKey ?: "", pendingAt = pending?.createdAt ?: 0L,
                currentSession = sessionKey, now = now,
                similarityToPending = candidateSimilarity, threshold = threshold,
            )
            reason = candidate.reason
            when (candidate.action) {
                "wait" -> {
                    action = "candidate_wait"
                    return
                }
                "stage", "replace" -> {
                    store.saveLearningCandidate(spk, emb, sessionKey, "${taskContext.generation}:$turnId", sim)
                    action = if (candidate.action == "stage") "candidate_staged" else "candidate_replaced"
                    return
                }
            }
            if (!taskContext.canMutate()) return
            val backupResult = store.backupBlobs()
            backup = java.io.File(backupResult.optString("path")).name
            action = "confirmed"
            val n = store.appendEmbedding(spk, emb, src = src,
                ref = "auto:${taskContext.sessionId}:${taskContext.generation}:$turnId")
            segments = n
            if (n <= 0) {
                action = "skip"
                reason = "append_refused"
                return
            }
            store.clearLearningCandidate(spk)
            if (anchored) anchorCount++
            lastLearnAt[spk.id] = now
            autoLearnCount++
            reason = candidate.reason
            Log.i(TAG, "SPEAKER_AUTOLEARN member=${spk.id} src=$src segments=$n sim=$sim backup=$backup")
        } catch (e: Exception) {
            action = "skip"
            reason = "error_${e.javaClass.simpleName}"
            Log.w(TAG, "SPEAKER_AUTOLEARN_FAIL ${e.javaClass.simpleName}")
        } finally {
            if (reason.isNotBlank()) {
                recordLearningAudit(turnId, spk, decision, action, reason, src, sim, runner, speechMs,
                    quality, taskContext, backup, segments)
            }
        }
    }

    /** 每次候选/确认/拒绝都记录来源与原因；不含原始向量或对话正文，滚动保留300条。 */
    private fun recordLearningAudit(turnId: Int, spk: SpeakerId, decision: String, action: String, reason: String,
                                    src: String, sim: Float, runner: Float, speechMs: Long, quality: SpeechQuality,
                                    taskContext: SpeakerTaskContext, backup: String, segments: Int) {
        try {
            val f = java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "vp/learning_audit.jsonl")
            f.parentFile?.mkdirs()
            val o = org.json.JSONObject().put("ts", System.currentTimeMillis())
                .put("session_id", taskContext.sessionId).put("generation", taskContext.generation).put("turn_id", turnId)
                .put("member", spk.id).put("decision", decision).put("action", action).put("reason", reason)
                .put("src", src).put("similarity", round3(sim)).put("runner_up", round3(runner))
                .put("speech_ms", speechMs).put("quality_ok", quality.ok).put("quality_reason", quality.reason)
                .put("snr_db", quality.snrDb).put("backup", backup).put("segments", segments)
            f.appendText(o.toString() + "\n")
            if (f.length() > 200_000L) f.writeText(f.readLines().takeLast(300).joinToString("\n") + "\n")
        } catch (_: Exception) {
        }
    }

    // ---------------- 自然采集：质量评估 / 低置信暂存 / 近期样本 ----------------

    /** 一轮语音的相对质量指标（20ms 帧能量统计；不依赖绝对音量，兼容真实低电平输入）。 */
    data class SpeechQuality(
        val ok: Boolean,
        val reason: String,
        val durationMs: Long,
        val voicedMs: Long,
        val speechRmsDbfs: Double,
        val noiseDbfs: Double,
        val snrDb: Double,
        val peak: Int,
        val clipped: Int,
    )

    /**
     * 自然对话轮次质量评估：
     * - 噪声底取 20ms 帧能量的 20 分位；语音帧门限 max(噪声底+9dB, -52dBFS)；
     * - 不合格原因：too_short / short_voiced / too_quiet / too_loud / clipping / low_snr。
     */
    fun assessQuality(pcm16k: ShortArray): SpeechQuality {
        if (pcm16k.isEmpty()) return SpeechQuality(false, "empty", 0, 0, -99.0, -99.0, 0.0, 0, 0)
        val frame = 320
        val nf = pcm16k.size / frame
        var peak = 0
        var clipped = 0
        for (v in pcm16k) {
            val a = kotlin.math.abs(v.toInt())
            if (a > peak) peak = a
            if (a >= 32767) clipped++
        }
        if (nf < 10) return SpeechQuality(false, "too_short", pcm16k.size / 16L, 0, -99.0, -99.0, 0.0, peak, clipped)
        val db = DoubleArray(nf)
        for (f in 0 until nf) {
            var s = 0.0
            val base = f * frame
            for (i in 0 until frame) {
                val x = pcm16k[base + i].toDouble()
                s += x * x
            }
            val r = kotlin.math.sqrt(s / frame)
            db[f] = if (r > 1e-9) 20.0 * kotlin.math.log10(r / 32768.0) else -99.0
        }
        val sorted = db.sortedArray()
        val noise = sorted[(nf * 20 / 100).coerceIn(0, nf - 1)]
        val thr = maxOf(noise + 9.0, -52.0)
        var active = 0
        var sqSum = 0.0
        var count = 0
        for (f in 0 until nf) {
            if (db[f] > thr) {
                active++
                val base = f * frame
                for (i in 0 until frame) {
                    val x = pcm16k[base + i].toDouble()
                    sqSum += x * x
                }
                count += frame
            }
        }
        val voicedMs = active * 20L
        val speechRms = if (count > 0) kotlin.math.sqrt(sqSum / count) else 0.0
        val speechDb = if (speechRms > 1e-9) 20.0 * kotlin.math.log10(speechRms / 32768.0) else -99.0
        val snr = speechDb - noise
        val reason = when {
            voicedMs < 1200L -> "short_voiced"
            speechDb < -50.0 -> "too_quiet"
            speechDb > -6.0 -> "too_loud"
            clipped > 30 -> "clipping"
            snr < 12.0 -> "low_snr"
            else -> "ok"
        }
        return SpeechQuality(
            ok = reason == "ok", reason = reason, durationMs = pcm16k.size / 16L, voicedMs = voicedMs,
            speechRmsDbfs = round1(speechDb), noiseDbfs = round1(noise), snrDb = round1(snr),
            peak = peak, clipped = clipped,
        )
    }

    private fun round1(x: Double): Double = Math.round(x * 10.0) / 10.0
    private fun round3(x: Float): Double = Math.round(x * 1000.0) / 1000.0

    /** 保存本轮有效语音为 16k 单声道 WAV 到外部 files/vp/recent/，滚动保留最近 [MAX_RECENT_SAMPLES] 条；可被配置关闭。 */
    private fun saveRecentSample(turn: SpeakerTurn, pcm16k: ShortArray): String? {
        try {
            if (!DevConfig.bool(ctx, "speaker_keep_samples", true)) return null
            val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val dir = java.io.File(base, "vp/recent").apply { mkdirs() }
            val name = "turn_%d_%s_s%d.wav".format(
                System.currentTimeMillis(), turn.decision.lowercase(), (turn.similarity * 100).toInt(),
            )
            val f = java.io.File(dir, name)
            val out = java.io.ByteArrayOutputStream(44 + pcm16k.size * 2)
            fun le32(v: Int) {
                out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
                out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
            }
            fun le16(v: Int) {
                out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            }
            val dataLen = pcm16k.size * 2
            out.write("RIFF".toByteArray(Charsets.US_ASCII)); le32(36 + dataLen)
            out.write("WAVE".toByteArray(Charsets.US_ASCII))
            out.write("fmt ".toByteArray(Charsets.US_ASCII)); le32(16); le16(1); le16(1)
            le32(16000); le32(32000); le16(2); le16(16)
            out.write("data".toByteArray(Charsets.US_ASCII)); le32(dataLen)
            for (v in pcm16k) le16(v.toInt() and 0xFFFF)
            f.writeBytes(out.toByteArray())
            val files = dir.listFiles { x -> x.isFile && x.name.endsWith(".wav") }
                ?.sortedBy { it.name } ?: emptyList()
            if (files.size > MAX_RECENT_SAMPLES) {
                for (i in 0 until files.size - MAX_RECENT_SAMPLES) files[i].delete()
            }
            return name
        } catch (e: Exception) {
            Log.w(TAG, "SPEAKER_SAMPLE_SAVE_FAIL ${e.javaClass.simpleName}")
            return null
        }
    }

    /** 每轮识别统计写入本地 JSONL（外部 files/vp/speaker_turns.jsonl，超限滚动保留 300 行）；低置信轮次同样暂存供后续分析。 */
    private fun recordTurnObservation(turn: SpeakerTurn, q: SpeechQuality, sampleName: String?) {
        try {
            val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val f = java.io.File(base, "vp/speaker_turns.jsonl")
            f.parentFile?.mkdirs()
            val o = org.json.JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("turn", turn.turnId)
                .put("speaker", turn.speakerId.id)
                .put("decision", turn.decision)
                .put("similarity", round3(turn.similarity))
                .put("runner_up", round3(turn.runnerUpSimilarity))
                .put("margin", round3(turn.margin))
                .put("scores", org.json.JSONObject().apply { for ((k, v) in turn.scores) put(k, round3(v)) })
                .put("speech_ms", turn.speechMs)
                .put("infer_ms", turn.inferMs)
                .put("identified_at", turn.identifiedAt)
                .put("q_ok", q.ok).put("q_reason", q.reason)
                .put("voiced_ms", q.voicedMs).put("dur_ms", q.durationMs)
                .put("rms_dbfs", q.speechRmsDbfs).put("snr_db", q.snrDb).put("peak", q.peak)
            if (sampleName != null) o.put("sample", sampleName)
            f.appendText(o.toString() + "\n")
            if (f.length() > 200_000L) {
                val lines = f.readLines().takeLast(300)
                f.writeText(lines.joinToString("\n") + "\n")
            }
        } catch (e: Exception) {
            Log.w(TAG, "SPEAKER_OBSERVE_FAIL ${e.javaClass.simpleName}")
        }
    }

    /**
     * P5.7 冷启动自助绑定：用户说「我是XX / 叫我XX」且与花名册昵称/称呼/姓名匹配时，
     * 把 15s 内最近一段较长 UNKNOWN 语音的 embedding 写为该成员第一段声纹（无需手动录多段）。
     * 只在成员尚无任何段时生效；匹配不到一律不动，绝不强行绑定。
     */
    fun tryBootstrap(text: String): String? {
        try {
            if (!DevConfig.bool(ctx, "speaker_bootstrap_enabled", true)) return null
            val t = text.trim()
            if (t.length !in 2..24) return null
            if (!Regex("(我是|叫我|我是说|这里是)").containsMatchIn(t)) return null
            val cand = Regex("(?:我是|叫我|这里是)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})").find(t)
                ?.groupValues?.get(1)?.trim() ?: return null
            val boot = pendingBootstrap ?: return null
            if (!boot.isValidAt(System.currentTimeMillis())) {
                if (pendingBootstrap === boot) pendingBootstrap = null
                return null
            }
            val member = store.members().firstOrNull { m ->
                !m.registered && listOfNotNull(m.nickname, m.callName, m.name)
                    .any { it.isNotBlank() && (it == cand || cand.contains(it) || it.contains(cand)) }
            } ?: return null
            val n = store.appendEmbedding(member.speakerId, boot.embedding, src = "boot")
            pendingBootstrap = null
            if (n > 0) markAnchor(member.speakerId)
            val display = member.callName.ifBlank { member.nickname.ifBlank { member.name } }
            Log.i(TAG, "SPEAKER_BOOTSTRAP member=${member.speakerId.id} segments=$n")
            return display.ifBlank { member.speakerId.id }
        } catch (e: Exception) {
            Log.w(TAG, "SPEAKER_BOOTSTRAP_FAIL ${e.javaClass.simpleName}")
            return null
        }
    }

    data class SelfIntroResult(
        val name: String,
        val tempId: String,
        val boundOwner: String,
        val sourceMsgIds: List<String>,
        val voiceprintBound: Boolean,
    )

    /**
     * Phase 6.5.3：自然自我介绍入口（身份未知时调用）。
     * - 解析“我叫X / 我是X / 叫我X / 这里是X”，建立/更新临时成员档案（保存来源消息）；
     * - 若 15s 内存在有效未知语音 embedding：
     *   a) 花名册里已有同名未注册成员 → 绑定为其第一段声纹；
     *   b) 否则存在完全空白的未注册成员槽位 → 以该姓名建立成员档案并写入第一段声纹；
     *   c) 没有可用槽位 → 仅保留临时档案，不强行绑定。
     * 不把任何人的声纹或姓名硬塞给已有配置的其它成员。
     */
    fun noteSelfIntro(text: String, sourceMsgUuid: String = ""): SelfIntroResult? {
        try {
            if (!DevConfig.bool(ctx, "speaker_bootstrap_enabled", true)) return null
            val t = text.trim()
            if (t.length !in 2..30) return null
            if (t.contains("你是") || t.contains("他说") || t.contains("她说") || t.startsWith("我是说")) return null
            if (!Regex("(我是|我叫|叫我|这里是)").containsMatchIn(t)) return null
            val cand = Regex("(?:我是|我叫|叫我|这里是)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,10})").find(t)
                ?.groupValues?.get(1)?.trim()?.trimEnd('。', '，', ',', '！', '!') ?: return null
            if (cand.isEmpty() || cand in setOf("谁", "什么", "我")) return null
            val temp = store.ensureTempMember(cand, sourceMsgUuid) ?: return null
            var boundOwner = temp.linkedOwner
            var voiceBound = boundOwner.isNotBlank()
            if (boundOwner.isBlank()) {
                val boot = pendingBootstrap
                val bootOk = boot?.isValidAt(System.currentTimeMillis()) == true
                if (boot != null && !bootOk && pendingBootstrap === boot) pendingBootstrap = null
                if (bootOk) {
                    val emb = boot!!.embedding
                    val members = store.members()
                    var target = members.firstOrNull { m ->
                        !m.registered && listOfNotNull(m.name, m.nickname, m.callName)
                            .any { it.isNotBlank() && (it == cand || cand.contains(it) || it.contains(cand)) }
                    }?.speakerId
                    if (target == null) {
                        // 仅占用完全空白且未注册的槽位，绝不覆盖已配置姓名的成员
                        target = members.firstOrNull { m ->
                            !m.registered && m.name.isBlank() && m.nickname.isBlank() && m.callName.isBlank()
                        }?.speakerId
                        if (target != null) store.updateMember(target, cand, null, null)
                    }
                    if (target != null) {
                        val n = store.appendEmbedding(target, emb, src = "boot")
                        pendingBootstrap = null
                        if (n > 0) markAnchor(target)
                        store.linkTempMemberToOwner(temp.id, target.id)
                        boundOwner = target.id
                        voiceBound = true
                        Log.i(TAG, "SPEAKER_SELFINTRO_BIND member=${target.id} segments=$n")
                    }
                }
            }
            // Phase 9.7：已注册成员再说「我是XX/叫我XX」→ 不重复绑定声纹，但开启声明锚定窗口：
            // 之后 15 分钟内其本人自然对话中 sim≥0.55 的高质量轮次可补入 anchor 段，
            // 逐步弥合近场注册与日常远场的域差距（无需重新朗读注册）。
            if (boundOwner.isBlank()) {
                val matched = store.members().firstOrNull { m ->
                    m.registered && listOfNotNull(m.name, m.nickname, m.callName)
                        .any { it.isNotBlank() && (it == cand || cand.contains(it) || it.contains(cand)) }
                }
                if (matched != null) {
                    markAnchor(matched.speakerId)
                    Log.i(TAG, "SPEAKER_SELFINTRO_REANCHOR member=${matched.speakerId.id}")
                }
            }
            return SelfIntroResult(cand, temp.id, boundOwner, temp.sourceMsgIds, voiceBound)
        } catch (e: Exception) {
            Log.w(TAG, "SPEAKER_SELFINTRO_FAIL ${e.javaClass.simpleName}")
            return null
        }
    }

    /** 测试识别（管理界面/调试）：返回带判定的结果，不落任何音频。 */
    fun testIdentify(pcm16k: ShortArray): SpeakerTurn =
        identifySync(turnCounter.incrementAndGet(), pcm16k, pcm16k.size / 16L, 0L, 0L)

    /**
     * 离线排查（Debug/评测）：返回该段 PCM 与两成员每一段注册声纹的余弦相似度序列 + 每人最大相似度，
     * 用于定位低相似度来源；不改变任何注册数据与识别状态。
     */
    fun probeSegments(pcm16k: ShortArray): org.json.JSONObject {
        val out = org.json.JSONObject()
        if (!ensureLoaded()) return out.put("ok", false).put("error", "model_not_loaded")
        val emb = extract(pcm16k) ?: return out.put("ok", false).put("error", "extract_failed")
        for (m in store.members()) {
            val arr = org.json.JSONArray()
            var max = -2f
            for (ref in store.loadEmbeddings(m.speakerId)) {
                val s = cosine(emb, ref)
                arr.put(Math.round(s * 1000.0) / 1000.0)
                if (s > max) max = s
            }
            out.put(m.speakerId.id, arr)
            out.put(m.speakerId.id + "_max", Math.round(max * 1000.0) / 1000.0)
        }
        return out.put("ok", true)
    }

    // ---------------- 内部 ----------------

    /** PCM16 → 192 维 embedding；短音频/模型未就绪返回 null。 */
    private fun extract(pcm16k: ShortArray): FloatArray? {
        val ext = extractor ?: return null
        if (pcm16k.size < 16000 / 2) return null // <0.5s 无法提取
        val floats = FloatArray(pcm16k.size)
        for (i in pcm16k.indices) floats[i] = pcm16k[i] / 32768f
        return try {
            val stream = ext.createStream()
            stream.acceptWaveform(floats, 16000)
            stream.inputFinished()
            var wait = 0
            while (!ext.isReady(stream) && wait < 500) {
                Thread.sleep(5)
                wait += 5
            }
            val emb = if (ext.isReady(stream)) ext.compute(stream) else null
            stream.release()
            emb
        } catch (e: Exception) {
            Log.w(TAG, "SPEAKER_EXTRACT_FAIL ${e.javaClass.simpleName}")
            null
        }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = kotlin.math.sqrt(na) * kotlin.math.sqrt(nb)
        return if (denom <= 1e-9) 0f else (dot / denom).toFloat()
    }

    fun statsJson(): String {
        val o = org.json.JSONObject()
            .put("loaded", isLoaded)
            .put("load_ms", loadMs)
            .put("dim", dim)
            .put("threshold", threshold.toDouble())
            .put("margin", margin.toDouble())
            .put("min_speech_ms", minSpeechMs)
            .put("turns_identified", turnCounter.get())
            .put("profiles", store.statsJson())
        return o.toString()
    }

    fun release() {
        exec.shutdown()
        try {
            extractor?.release()
        } catch (_: Exception) {
        }
        extractor = null
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val ASSET_MODEL = "speaker/campplus_zh_en.onnx"
        private const val MAX_RECENT_SAMPLES = 24
    }
}
