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

    // P5.7 声纹自动学习：高置信 MATCH 轮次把 embedding 追加为成员新段（加密存储，上限裁剪）。
    // 排除项：短语音、低相似度/低分差、朵朵自身播报期间、学习关闭；同成员 10 分钟内最多学 1 段。
    @Volatile private var lastLearnAt = HashMap<String, Long>()
    /** 冷启动缓存：最近一次 UNKNOWN 轮的 embedding（仅内存，15s 有效），用于「我是XX」自助绑定。 */
    @Volatile private var pendingBootstrap: Pair<FloatArray, Long>? = null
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
                      callback: (SpeakerTurn) -> Unit) {
        exec.execute {
            val turn = try {
                identifySync(turnId, pcm16k, speechMs, startedAtWall, stoppedAtWall)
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

    fun identifySync(turnId: Int, pcm16k: ShortArray, speechMs: Long, startedAtWall: Long, stoppedAtWall: Long): SpeakerTurn {
        val stopped = stoppedAtWall.takeIf { it > 0 } ?: System.currentTimeMillis()
        val started = startedAtWall.takeIf { it > 0 } ?: (stopped - speechMs)
        fun result(speaker: SpeakerId, sim: Float, runner: Float, decision: String, infer: Long,
                   scores: Map<String, Float> = emptyMap()) =
            SpeakerTurn(turnId, speaker, sim, runner, sim - runner, speechMs, infer, started, stopped, decision, scores,
                identifiedAt = if (infer > 0) System.currentTimeMillis() else 0L)

        fun early(turn: SpeakerTurn): SpeakerTurn {
            try {
                recordTurnObservation(turn, assessQuality(pcm16k), null)
            } catch (_: Exception) {
            }
            return turn
        }
        if (!ensureLoaded()) return early(result(SpeakerId.UNKNOWN, 0f, 0f, "ERROR", 0))
        if (speechMs < minSpeechMs) return early(result(SpeakerId.UNKNOWN, 0f, 0f, "UNKNOWN_SHORT", 0))
        val t0 = System.currentTimeMillis()
        val emb = extract(pcm16k)
        val inferMs = System.currentTimeMillis() - t0
        if (emb == null || emb.isEmpty()) return early(result(SpeakerId.UNKNOWN, 0f, 0f, "ERROR", inferMs))

        // 对每个成员取所有注册段的最高余弦相似度；两边都有段才判分差
        var best: Pair<SpeakerId, Float>? = null
        var runner = 0f
        var anyRef = false
        val scores = LinkedHashMap<String, Float>()
        for (m in store.members()) {
            if (!m.registered) continue
            anyRef = true
            var max = -2f
            for (ref in store.loadEmbeddings(m.speakerId)) {
                val s = cosine(emb, ref)
                if (s > max) max = s
            }
            scores[m.speakerId.id] = max
            if (best == null || max > best.second) {
                runner = best?.second ?: 0f
                best = m.speakerId to max
            } else if (max > runner) {
                runner = max
            }
        }
        if (!anyRef) {
            // 冷启动候选：还没有可匹配的注册段时，缓存较长语音的 embedding，等「我是XX」自助绑定
            if (speechMs >= 2000L && DevConfig.bool(ctx, "speaker_bootstrap_enabled", true)) {
                pendingBootstrap = emb to System.currentTimeMillis()
            }
            return early(result(SpeakerId.UNKNOWN, 0f, 0f, "NO_REF", inferMs, scores))
        }
        val (spk, sim) = best!!
        val decision = when {
            sim < threshold -> "UNKNOWN_LOW"
            runner >= threshold && sim - runner < margin -> "UNKNOWN_MARGIN"
            else -> "MATCH"
        }
        val speaker = if (decision == "MATCH") spk else SpeakerId.UNKNOWN
        val turn = result(speaker, sim, runner, decision, inferMs, scores)
        Log.i(TAG, "SPEAKER_TURN $turn")
        // 自然采集：质量评估 + 低置信暂存统计 + 近期有效样本留存（不改变注册库）
        val quality = assessQuality(pcm16k)
        val savedName = if (quality.ok) saveRecentSample(turn, pcm16k) else null
        recordTurnObservation(turn, quality, savedName)
        // Phase 9.4/9.5：Mock/评测/注入音频（测试）会话禁止自动学习，防止测试语音污染声纹注册库；
        // 以会话级测试标志 + 数据类统一判定，inject 切换分类后防护仍然生效
        if (!com.deskpet.eyes.core.capture.CaptureStore.isProtectedData()) {
            autoLearn(spk, decision, emb, sim, runner, speechMs, quality)
        }
        if (decision != "MATCH" && speechMs >= 2000L) pendingBootstrap = emb to System.currentTimeMillis()
        return turn
    }

    /**
     * P5.7 高置信自动学习。只接收已通过阈值+分差判定的段；
     * 与已有段相似度过高（重复样本）不重复学习；低置信/重叠/电视声/朵朵播报一律不学。
     */
    private fun autoLearn(spk: SpeakerId, decision: String, emb: FloatArray, sim: Float, runner: Float, speechMs: Long, quality: SpeechQuality) {
        try {
            if (!DevConfig.bool(ctx, "speaker_autolearn_enabled", true)) return
            // 普通路径只学已过识别门限的高质量 MATCH，不再额外要求 threshold+0.05；
            // UNKNOWN 仅在可信自我介绍锚定窗口内按独立辅助门控学习，绝不降低全局识别阈值。
            val gate = SpeakerLearningPolicy.shouldLearn(
                decision = decision, candidate = spk.id, anchorOwner = anchorOwner,
                anchorActive = anchorCount < 2 && System.currentTimeMillis() < anchorUntil,
                similarity = sim, runner = runner, threshold = threshold, margin = margin,
                qualityOk = quality.ok, speechMs = speechMs,
            )
            if (!gate.allowed) {
                Log.d(TAG, "SPEAKER_LEARN_SKIP reason=${gate.reason} decision=$decision sim=$sim")
                return
            }
            val anchored = gate.anchored
            val pm = try {
                com.deskpet.eyes.EngineHolder.proactive
            } catch (_: Exception) {
                null
            }
            if (pm?.isSpeaking() == true) return // 自己播报被麦克风重采，不学
            try {
                if (com.deskpet.eyes.EngineHolder.voice?.isAssistantSpeaking() == true) return // 实时回复播报回声，不学
            } catch (_: Exception) {
            }
            val now = System.currentTimeMillis()
            if (!anchored) {
                val last = lastLearnAt[spk.id] ?: 0L
                if (now - last < 10 * 60_000L) return // 限频，避免一次长对话灌满
            }
            // 已有段足够相似则视为重复样本
            for (ref in store.loadEmbeddings(spk)) {
                if (cosine(emb, ref) >= 0.985f) return
            }
            val src = if (anchored) "anchor" else "learn"
            val n = store.appendEmbedding(spk, emb, src = src, ref = "auto")
            if (n <= 0) return // 追加失败或全 core 满员拒绝
            if (anchored) anchorCount++
            lastLearnAt[spk.id] = now
            autoLearnCount++
            Log.i(TAG, "SPEAKER_AUTOLEARN member=${spk.id} src=$src segments=$n sim=$sim")
        } catch (e: Exception) {
            Log.w(TAG, "SPEAKER_AUTOLEARN_FAIL ${e.javaClass.simpleName}")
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
            if (System.currentTimeMillis() - boot.second > 15_000L) return null
            val member = store.members().firstOrNull { m ->
                !m.registered && listOfNotNull(m.nickname, m.callName, m.name)
                    .any { it.isNotBlank() && (it == cand || cand.contains(it) || it.contains(cand)) }
            } ?: return null
            val n = store.appendEmbedding(member.speakerId, boot.first, src = "boot")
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
                val bootOk = boot != null && System.currentTimeMillis() - boot.second <= 15_000L
                if (bootOk) {
                    val emb = boot!!.first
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
