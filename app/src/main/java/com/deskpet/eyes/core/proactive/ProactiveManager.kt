package com.deskpet.eyes.core.proactive

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.core.assistant.LocationProvider
import com.deskpet.eyes.core.assistant.WeatherProvider
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.domain.MemoryType
import com.deskpet.eyes.core.persona.PersonaEngine
import com.deskpet.eyes.core.persona.PersonaEvent
import com.deskpet.eyes.core.tasks.AsyncTaskCenter
import com.deskpet.eyes.core.tasks.LocalTaskManager
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.voice.ChatStore
import com.deskpet.eyes.voice.VoiceStore
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.Executors

/**
 * P4.8 主动关怀与交流。
 *
 * 借鉴「念起」的主动交流决策（候选 → 打分 → 打扰成本 → 冷却）与 Home Assistant 的
 * 「先询问、等确认、再动作」流程，全部在本地完成，不做高频云端轮询：
 *
 * 候选来源：时间问候、天气提醒、临近的本地提醒、上次没聊完的话题、异步查询结果、关心问候。
 * 三级表达：保持安静（0）/ 仅表情互动（1）/ 主动语音（2）。
 * 打扰控制：免打扰时段、最小间隔、每日上限、用户刚说过话/正在会话/闹钟响铃/连续未回应时降低或静默。
 * 条件触发：「下次我说出门时提醒我拿快递」这类条件提醒在本地做关键词匹配，不依赖云端。
 */
class ProactiveManager(
    private val ctx: Context,
    private val engine: EyeEngine,
    private val persona: PersonaEngine,
) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_proactive", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-proactive").apply { isDaemon = true }
    }
    private val repos = SqliteRepositories.get(appCtx)
    private val tasks = LocalTaskManager(appCtx)
    private val location = LocationProvider(appCtx)
    private val weather = WeatherProvider(appCtx)

    @Volatile private var running = false
    private var tickCount = 0
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsSpeaking = false

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            tickCount++
            // 每 30s：把人格情绪基线刷到脸上（只在空闲时）
            val voice = EngineHolder.voice
            persona.tick(engine, voice == null || !voice.isActive)
            // 每 5 分钟评估一次是否需要主动交流（本地计算，无云端轮询）
            if (tickCount % 10 == 0) {
                evaluateAsync("timer")
                // Phase 7.0：每 5 分钟记录一次资源快照（PSS/可用内存）
                try {
                    com.deskpet.eyes.core.metrics.RuntimeStats.event(
                        "meta:resource", source = com.deskpet.eyes.core.metrics.RuntimeStats.SRC_AUTO,
                        meta = com.deskpet.eyes.core.metrics.RuntimeStats.sampleResource(),
                    )
                } catch (_: Exception) {
                }
            }
            main.postDelayed(this, 30_000L)
        }
    }

    // ---------------- 生命周期 ----------------

    fun onForeground() {
        if (running) return
        running = true
        tickCount = 0
        main.postDelayed(ticker, 45_000L)
        // 启动后延迟一分钟做首次评估，避免每次回到前台就说话
        main.postDelayed({ if (running) evaluateAsync("startup") }, 60_000L)
        Log.i(TAG, "PROACTIVE_ON")
    }

    fun onBackground() {
        running = false
        main.removeCallbacks(ticker)
        stopSpeech()
        Log.i(TAG, "PROACTIVE_OFF")
    }

    fun release() {
        onBackground()
        try {
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ttsReady = false
    }

    // ---------------- 评估 ----------------

    fun evaluateAsync(reason: String) {
        if (!running) return
        worker.execute {
            val decision = try {
                evaluate(reason)
            } catch (e: Exception) {
                Log.w(TAG, "PROACTIVE_EVAL_FAIL ${e.javaClass.simpleName}")
                return@execute
            }
            main.post { apply(decision) }
        }
    }

    /** 同步评估（调试/回归用）：返回候选与打分，不直接表达。 */
    fun evaluate(reason: String, force: Boolean = false): JSONObject {
        val settings = VoiceStore(appCtx).load()
        val now = System.currentTimeMillis()
        val nowCal = Calendar.getInstance().apply { timeInMillis = now }
        val hour = nowCal.get(Calendar.HOUR_OF_DAY)
        val scoreDebug = JSONArray()
        if (!settings.proactiveEnabled) return result("silent", "disabled", null, scoreDebug)
        // Phase 7.8：用户明确说“今天别主动打扰我/先别说话”期间保持安静
        if (com.deskpet.eyes.core.prefs.UserPreferences.isProactivePaused(appCtx, now)) {
            return result("silent", "user_paused", null, scoreDebug)
        }

        val quiet = inQuietHours(nowCal, settings.proactiveQuietStart, settings.proactiveQuietEnd)
        val sinceVoiceMin = (now - prefs.getLong("last_voice_at", 0L)) / 60_000L
        val sinceExprMin = (now - prefs.getLong("last_expr_at", 0L)) / 60_000L
        val sinceUserMin = (now - prefs.getLong("last_user_at", 0L)) / 60_000L
        // P4.11 C 类主动交流动态频率：按用户近期回应调整意愿（0.6~1.3）
        val willingness = if (settings.proactiveAdaptive) willingness() else 1f
        val effMinInterval = (settings.proactiveMinIntervalMin * (1.0f + (1f - willingness) * 0.9f)).toInt().coerceAtLeast(5)
        val effDailyMax = if (settings.proactiveDailyMax <= 0) 0
        else kotlin.math.ceil(settings.proactiveDailyMax * willingness).toInt().coerceIn(1, 48)
        val cooldownVoiceOk = force || sinceVoiceMin >= effMinInterval
        val dayKey = dayKey(nowCal)
        val dayCount = if (prefs.getString("day_key", "") == dayKey) prefs.getInt("day_count", 0) else 0
        val capOk = force || dayCount < effDailyMax
        val unanswered = prefs.getInt("unanswered", 0)
        // 上一次 C 类主动说话超过 10 分钟无回应：记为忽略，降低后续频率
        maybeMarkIgnored(now)

        val candidates = ArrayList<Candidate>()
        val seen = seenIds()

        // 1) 异步查询结果（最高优先：用户明确要过的东西）
        for (j in AsyncTaskCenter.pendingJobs()) {
            candidates.add(
                Candidate(
                    id = "async:" + j.optString("id"), kind = "ASYNC_RESULT",
                    text = buildAsyncText(j),
                    importance = 0.9f, relevance = 0.95f, novelty = 0.9f,
                )
            )
        }

        // 1.5) Phase 7.8：用户预约的聊天（“半小时之后再和我聊”）——用户发起，不占 C 类额度
        try {
            val chats = JSONArray(prefs.getString("scheduled_chats", "[]"))
            for (i in 0 until chats.length()) {
                val c = chats.optJSONObject(i) ?: continue
                val at = c.optLong("at", 0L)
                if (at <= 0L || at > now) continue
                val text = c.optString("text").ifBlank { "到时间啦，我来陪你聊会儿天" }
                candidates.add(
                    Candidate(
                        id = "chat:$at", kind = "USER_SCHEDULED_CHAT", text = text.take(80),
                        importance = 0.9f, relevance = 0.95f, novelty = 0.9f,
                    )
                )
            }
        } catch (_: Exception) {
        }

        // 2) 临近的本地提醒
        try {
            val list = tasks.list(JSONObject().put("status", "active").put("limit", 10))
            val arr = list.optJSONArray("tasks")
            if (arr != null) for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val sec = t.optLong("in_seconds", 0)
                if (sec in 300..7200) {
                    val title = t.optString("title")
                    val minutes = (sec / 60).coerceAtLeast(1)
                    candidates.add(
                        Candidate(
                            id = "task:" + t.optString("task_id") + ":" + dayKey,
                            kind = "TASK_DUE",
                            text = "${minutes}分钟后有个提醒：$title，别忘了",
                            importance = 0.66f, relevance = 0.8f, novelty = 0.75f,
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }

        // 3) 天气提醒（只用本地缓存优先，失败不影响其他候选）
        if (hour in 6..20) {
            try {
                val city = location.cachedCity(6 * 3_600_000L).ifBlank { location.defaultCity() }
                if (city.isNotBlank()) {
                    val w = weather.getWeather(city, "today", "rain", false)
                    if (w.optBoolean("ok")) {
                        val raw = w.toString()
                        val rainy = raw.contains("雨") || raw.contains("雪")
                        if (rainy) {
                            candidates.add(
                                Candidate(
                                    id = "weather:$dayKey",
                                    kind = "WEATHER",
                                    text = "今天${city}可能有雨，出门记得带伞",
                                    importance = 0.7f, relevance = 0.75f, novelty = 0.85f,
                                    offerKind = "UMBRELLA",
                                    offerTitle = "出门记得带伞",
                                    offerMinutes = 60,
                                    offerAsk = "要不要我一小时后提醒你带伞？",
                                )
                            )
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        // 4) 上次没聊完的话题（项目/目标类记忆，非当天）
        try {
            val mems = repos.memories.listActive(limit = 60).filter {
                (it.type == MemoryType.PROJECT || it.type == MemoryType.GOAL) &&
                    now - it.updatedAt > 3 * 3_600_000L && now - it.updatedAt < 7 * 86_400_000L
            }.take(3)
            for (m in mems) {
                val topic = m.content.removePrefix("用户").removePrefix("正在做").trim().take(30)
                if (topic.isBlank()) continue
                candidates.add(
                    Candidate(
                        id = "topic:" + m.id,
                        kind = "TOPIC_FOLLOWUP",
                        text = "上次你说在做$topic，后来顺利吗",
                        importance = 0.62f, relevance = 0.7f, novelty = 0.85f,
                        offerKind = "FOLLOWUP_REMINDER",
                        offerTitle = "跟进：$topic",
                        offerMinutes = 120,
                        offerAsk = "要不要我两小时后提醒你跟进一下？",
                    )
                )
            }
        } catch (_: Exception) {
        }

        // 4.5) P5.5 智能体准备好的话题（自主思考的产物，不额外调用模型）
        try {
            val topic = com.deskpet.eyes.core.agent.AgentStore(appCtx).kv("next_topic", "").trim()
            if (topic.length >= 2) {
                candidates.add(
                    Candidate(
                        id = "agent_topic:" + topic.hashCode(), kind = "AGENT_TOPIC",
                        text = topic.take(40),
                        importance = 0.55f, relevance = 0.7f, novelty = 0.85f,
                    )
                )
            }
        } catch (_: Exception) {
        }

        // 5) 时间问候
        val slot = greetingSlot(hour)
        if (slot != null) {
            candidates.add(
                Candidate(
                    id = "greet:$slot:$dayKey", kind = "GREETING", text = greetingText(slot),
                    importance = 0.48f, relevance = 0.7f, novelty = 0.95f,
                )
            )
        }

        // 6) 深夜关心
        if (hour >= 22 || hour <= 1) {
            candidates.add(
                Candidate(
                    id = "care:night:$dayKey", kind = "CARE",
                    text = "还不休息吗，别熬太晚",
                    importance = 0.55f, relevance = 0.7f, novelty = 0.9f,
                )
            )
        }

        // 打分：重要性 35% + 相关性 30% + 新颖度 20% + 低打扰 15%
        // A/B 类（用户明确要求的任务 / 用户发起的后台结果）不走打扰成本、不消耗 C 类额度
        var best: Candidate? = null
        var bestScore = 0f
        for (c in candidates) {
            if (c.id in seen) continue
            val userInitiated = isUserInitiated(c.kind)
            var cost = 0.15f
            if (!userInitiated) {
                if (sinceUserMin < 10) cost += 0.35f
                if (quiet) cost += 0.6f
                if (!cooldownVoiceOk) cost += 0.25f
                if (unanswered >= 2) cost += 0.45f
            }
            if (EngineHolder.alarm?.hasActive() == true) cost += 0.7f
            cost = cost.coerceIn(0f, 1f)
            val score = if (userInitiated) {
                0.95f - cost * 0.3f
            } else {
                0.35f * c.importance + 0.30f * c.relevance + 0.20f * c.novelty + 0.15f * (1f - cost)
            }
            scoreDebug.put(
                JSONObject().put("id", c.id).put("kind", c.kind).put("score", score.toDouble())
                    .put("cost", cost.toDouble()).put("class", if (userInitiated) "A/B" else "C"),
            )
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }

        val chosen = best ?: return result("silent", "no_candidate", null, scoreDebug)
        val level = when {
            isUserInitiated(chosen.kind) && EngineHolder.alarm?.hasActive() != true &&
                settings.proactiveVoice -> "voice"
            bestScore >= 0.62f && quiet.not() && capOk && settings.proactiveVoice && cooldownVoiceOk -> "voice"
            bestScore >= 0.42f && settings.proactiveExpression -> "expression"
            else -> "silent"
        }
        return result(level, reason, chosen, scoreDebug, bestScore)
            .put("willingness", willingness.toDouble())
            .put("eff_min_interval", effMinInterval)
            .put("eff_daily_max", effDailyMax)
    }

    /** A/B 类：用户明确要求的任务、用户发起的后台任务结果（不计入自主关怀额度）。 */
    private fun isUserInitiated(kind: String): Boolean =
        kind == "ASYNC_RESULT" || kind == "TASK_DUE" || kind == "USER_SCHEDULED_CHAT"

    private fun apply(decision: JSONObject) {
        if (!running) return
        val level = decision.optString("level")
        val cand = decision.optJSONObject("candidate") ?: return
        val kind = cand.optString("kind")
        val text = cand.optString("text")
        val id = cand.optString("id")
        try {
            com.deskpet.eyes.core.metrics.RuntimeStats.event(
                "proactive_decision", source = com.deskpet.eyes.core.metrics.RuntimeStats.SRC_AUTO,
                meta = JSONObject().put("level", level).put("kind", kind).put("score", decision.optDouble("score", 0.0)),
            )
        } catch (_: Exception) {
        }
        // Phase 7.8：记录最近一次主动提醒的来源/原因，供「你刚才为什么提醒我」解释（只存内部标识与短文本）；
        // 只记录真正表达（口头或表情）的决策，silent 不写入，避免解释时只看到「保持安静」
        if (level == "silent") return
        try {
            val logArr = JSONArray(prefs.getString("decision_log", "[]"))
            logArr.put(
                JSONObject().put("at", System.currentTimeMillis()).put("level", level).put("kind", kind)
                    .put("reason", decision.optString("reason")).put("score", decision.optDouble("score", 0.0))
                    .put("text", text.take(60)),
            )
            val keep = JSONArray()
            val start = (logArr.length() - 10).coerceAtLeast(0)
            for (i in start until logArr.length()) keep.put(logArr.get(i))
            prefs.edit().putString("decision_log", keep.toString()).apply()
        } catch (_: Exception) {
        }
        if (level == "silent") {
            Log.i(TAG, "PROACTIVE_SILENT kind=$kind score=${decision.optDouble("score")}")
            return
        }
        // 正在语音会话 / 闹钟响铃时不插嘴
        if (EngineHolder.voice?.isActive == true || EngineHolder.alarm?.hasActive() == true) {
            Log.i(TAG, "PROACTIVE_SKIP busy kind=$kind")
            return
        }
        if (level == "expression") {
            val emo = when (kind) {
                "GREETING" -> Emotion.HAPPY
                "CARE" -> Emotion.CONCERNED
                "TOPIC_FOLLOWUP" -> Emotion.CURIOUS
                "WEATHER" -> Emotion.CONCERNED
                else -> Emotion.CURIOUS
            }
            engine.lookAt(0.1f, -0.1f)
            engine.setEmotion(emo, 0.5f, 5000L)
            prefs.edit().putLong("last_expr_at", System.currentTimeMillis()).apply()
            markSeen(id)
            Log.i(TAG, "PROACTIVE_EXPRESSION kind=$kind emotion=${emo.id}")
            return
        }
        // 语音：首次开口时 TTS 引擎可能还在初始化，失败会重试；成功后才记提议/计数
        val offerKind = cand.optString("offer_kind", "")
        val ask = cand.optString("offer_ask", "")
        val speakText = if (offerKind.isNotEmpty() && ask.isNotEmpty()) "$text。$ask" else text
        speakWithRetry(speakText, recordAsAssistant = true) { spoken ->
            if (!spoken) {
                engine.setEmotion(Emotion.CURIOUS, 0.4f, 4000L)
                Log.w(TAG, "PROACTIVE_TTS_UNAVAILABLE kind=$kind fallback=expression")
                return@speakWithRetry
            }
            if (offerKind.isNotEmpty()) {
                saveOffer(
                    JSONObject().put("kind", offerKind).put("title", cand.optString("offer_title"))
                        .put("minutes", cand.optInt("offer_minutes", 60))
                        .put("text", speakText).put("created_at", System.currentTimeMillis()),
                )
            }
            // 只有 C 类（朵朵自主发起的交流）计入每日上限/冷却/回应统计；A/B 类不消耗额度
            val cType = !isUserInitiated(kind)
            if (cType) {
                val now2 = System.currentTimeMillis()
                prefs.edit()
                    .putLong("last_voice_at", now2)
                    .putString("day_key", dayKey(Calendar.getInstance()))
                    .putInt("day_count", currentDayCount() + 1)
                    .putLong("pending_outcome_at", now2)
                    .putString("pending_outcome_kind", kind)
                    .apply()
            }
            markSeen(id)
            // 异步查询结果已口头送达：从待投递队列移除，避免下次再播
            if (kind == "ASYNC_RESULT") AsyncTaskCenter.markDelivered(id.removePrefix("async:"))
            // 预约聊天已说出口：移除，避免重复
            if (kind == "USER_SCHEDULED_CHAT") {
                try {
                    val at = id.removePrefix("chat:").toLongOrNull() ?: 0L
                    removeScheduledChat(at)
                } catch (_: Exception) {
                }
            }
            // 智能体准备的话题已说出口：清掉，避免重复
            if (kind == "AGENT_TOPIC") {
                try {
                    com.deskpet.eyes.core.agent.AgentStore(appCtx).putKv("next_topic", "")
                } catch (_: Exception) {
                }
            }
            Log.i(
                TAG,
                "PROACTIVE_VOICE kind=$kind class=${if (cType) "C" else "A/B"} score=${decision.optDouble("score")} text=${speakText.take(40)}",
            )
            try {
                com.deskpet.eyes.core.metrics.RuntimeStats.event(
                    "proactive_voice", source = com.deskpet.eyes.core.metrics.RuntimeStats.SRC_AUTO,
                    meta = JSONObject().put("kind", kind).put("class", if (cType) "C" else "A/B"),
                )
            } catch (_: Exception) {
            }
        }
    }

    // ---------------- P4.11 C 类动态频率（按用户回应） ----------------

    /** 最近 14 次 C 类交流的回应记录：accepted / rejected / ignored / engaged。 */
    private fun outcomes(): List<String> = try {
        val arr = JSONArray(prefs.getString("outcomes", "[]"))
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) out.add(arr.optString(i))
        out
    } catch (_: Exception) {
        emptyList()
    }

    private fun recordOutcome(kind: String) {
        try {
            val arr = JSONArray(prefs.getString("outcomes", "[]"))
            val out = ArrayList<String>()
            for (i in 0 until arr.length()) out.add(arr.optString(i))
            out.add(kind)
            val trimmed = out.takeLast(14)
            prefs.edit().putString("outcomes", JSONArray(trimmed).toString()).apply()
            try {
                com.deskpet.eyes.core.metrics.RuntimeStats.event("proactive_feedback_$kind", source = com.deskpet.eyes.core.metrics.RuntimeStats.SRC_AUTO)
            } catch (_: Exception) {
            }
        } catch (_: Exception) {
        }
    }

    /** 意愿系数：0.6（经常被忽略/拒绝）~ 1.3（积极回应）。 */
    fun willingness(): Float {
        val list = outcomes()
        if (list.isEmpty()) return 1f
        var sum = 0f
        for (o in list) {
            sum += when (o) {
                "accepted" -> 1f
                "engaged" -> 0.7f
                "rejected" -> 0f
                "ignored" -> 0.25f
                else -> 0.5f
            }
        }
        val ratio = sum / list.size
        return (0.6f + ratio * 0.7f).coerceIn(0.6f, 1.3f)
    }

    private fun maybeMarkIgnored(now: Long) {
        val at = prefs.getLong("pending_outcome_at", 0L)
        if (at <= 0L) return
        if (now - at > 10 * 60_000L) {
            recordOutcome("ignored")
            prefs.edit().putLong("pending_outcome_at", 0L).putInt("unanswered", prefs.getInt("unanswered", 0) + 1).apply()
            Log.i(TAG, "PROACTIVE_OUTCOME ignored unanswered=${prefs.getInt("unanswered", 0)} willingness=${"%.2f".format(willingness())}")
        }
    }

    // ---------------- 语音播报 ----------------

    /** 主动播报；返回 false 表示本机 TTS 不可用（调用方退化为表情互动）。需在主线程调用。 */
    fun speak(text: String, recordAsAssistant: Boolean): Boolean {
        if (text.isBlank()) return false
        // Phase 9.6：安静模式禁止主动关怀/心情互动/反思播报等一切非必要主动出声
        if (com.deskpet.eyes.core.quiet.QuietModeStore.isActive(appCtx)) {
            Log.i(TAG, "PROACTIVE_SPEAK_SKIP quiet_mode")
            return false
        }
        // Phase 7.2：多音源互斥——语音会话进行中/闹钟响铃时不允许 TTS 同时播报
        if (EngineHolder.voice?.isActive == true || EngineHolder.alarm?.hasActive() == true) {
            Log.i(TAG, "PROACTIVE_SPEAK_SKIP busy")
            return false
        }
        ensureTts()
        val t = tts ?: return false
        val utteranceId = "proactive-${System.currentTimeMillis()}"
        val ok = try {
            // Phase 7.8：家庭音量偏好（0.3~1.5）作用于 TTS 播报（KEY_PARAM_VOLUME 0..1）
            val vol = com.deskpet.eyes.core.prefs.UserPreferences.volume(appCtx).coerceIn(0.3f, 1f)
            val params = android.os.Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, vol)
            }
            t.speak(text, TextToSpeech.QUEUE_FLUSH, params, utteranceId)
        } catch (_: Exception) {
            TextToSpeech.ERROR
        }
        if (ok != TextToSpeech.SUCCESS) {
            Log.w(TAG, "PROACTIVE_TTS_FAIL tts_ready=$ttsReady")
            return false
        }
        ttsSpeaking = true
        idleInterrupted = false
        engine.setEmotion(Emotion.HAPPY, 0.45f, 3500L)
        if (recordAsAssistant) {
            try {
                ChatStore(appCtx).addProactiveMessage(text)
            } catch (_: Exception) {
            }
        }
        // 播报时先停本地唤醒/桌面监听，避免自己的声音把会话叫起来
        try {
            EngineHolder.voice?.onProactiveSpeechStart()
        } catch (_: Exception) {
        }
        Log.i(TAG, "PROACTIVE_SPEAK len=${text.length} tts_ready=$ttsReady")
        return true
    }

    /**
     * 带重试的播报：TextToSpeech 首次初始化通常需要几百毫秒，
     * 首次调用会返回失败，这里最多重试 3 次（约 2 秒），避免「第一次主动说话没声音」。
     * done(true) 表示 TTS 已成功接受本次播报（≠播放完成；真实结束走 addSpeechEndListener）。
     */
    fun speakWithRetry(text: String, recordAsAssistant: Boolean, attempt: Int = 0, done: (Boolean) -> Unit) {
        if (speak(text, recordAsAssistant)) {
            done(true)
            return
        }
        if (!ttsReady && attempt < 3) {
            Log.i(TAG, "PROACTIVE_TTS_RETRY attempt=${attempt + 1}")
            main.postDelayed({ speakWithRetry(text, recordAsAssistant, attempt + 1, done) }, 700L)
            return
        }
        done(false)
    }

    fun stopSpeech() {
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        if (ttsSpeaking) {
            ttsSpeaking = false
            idleInterrupted = true
            try {
                EngineHolder.voice?.onProactiveSpeechEnd()
            } catch (_: Exception) {
            }
            // 被打断也要让留言投递等调用方知道本次播报结束（按中断处理）
            try {
                idleDone?.invoke()
            } catch (_: Exception) {
            }
            fireSpeechEnd(interrupted = true)
        }
    }

    fun isSpeaking(): Boolean = ttsSpeaking

    fun isRunning(): Boolean = running

    // P5.7 播报结束一次性监听：供智能体等调用方拿到真实播放结果（成功/被中断），
    // 与留言投递的 idleDone 单槽互不干扰。触发后自动移除。
    private val speechEndListeners = java.util.concurrent.CopyOnWriteArrayList<(Boolean) -> Unit>()

    fun addSpeechEndListener(listener: (interrupted: Boolean) -> Unit) {
        speechEndListeners.add(listener)
    }

    private fun fireSpeechEnd(interrupted: Boolean) {
        if (speechEndListeners.isEmpty()) return
        val ls = speechEndListeners.toList()
        speechEndListeners.clear()
        for (l in ls) {
            try {
                l(interrupted)
            } catch (_: Exception) {
            }
        }
    }

    /** 现在能否安全地开口（前台运行、无会话、无闹钟、不在播报中、非安静模式）。 */
    fun canSpeakNow(): Boolean =
        running && !ttsSpeaking &&
            EngineHolder.alarm?.hasActive() != true &&
            EngineHolder.voice?.isActive != true &&
            !com.deskpet.eyes.core.quiet.QuietModeStore.isActive(appCtx)

    private fun ensureTts() {
        if (tts != null) return
        try {
            tts = TextToSpeech(appCtx) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    try {
                        tts?.language = Locale.SIMPLIFIED_CHINESE
                    } catch (_: Exception) {
                    }
                    tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) = finishSpeech()
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) = finishSpeech()
                    })
                }
                Log.i(TAG, "PROACTIVE_TTS_READY ready=$ttsReady")
            }
        } catch (e: Exception) {
            Log.w(TAG, "PROACTIVE_TTS_INIT_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun finishSpeech() {
        main.post {
            val wasSpeaking = ttsSpeaking
            ttsSpeaking = false
            idleInterrupted = false
            try {
                EngineHolder.voice?.onProactiveSpeechEnd()
            } catch (_: Exception) {
            }
            // P5.1 家庭留言空闲投递完成回调（成功或失败都算本次结束）
            try {
                idleDone?.invoke()
            } catch (_: Exception) {
            }
            if (wasSpeaking) fireSpeechEnd(interrupted = false)
            Log.i(TAG, "PROACTIVE_SPEAK_DONE")
        }
    }

    /** P5.1 空闲播报结束回调（TTS onDone/onError 触发；主动 stopSpeech 也会触发并按中断处理）。 */
    @Volatile var idleDone: (() -> Unit)? = null

    /** 最近一次空闲播报是否被主动中断（true=打断/取消，不得标记为已传达）。 */
    @Volatile var idleInterrupted: Boolean = false
        private set

    // ---------------- 用户回应处理（条件提醒 / 提议确认） ----------------

    /**
     * 处理一条用户最终转写文本：
     * - 命中条件提醒 → 返回需要告知用户的句子；
     * - 有待确认的提议 → 识别「好啊 / 不用了」并执行对应动作。
     */
    fun noteUserUtterance(text: String): JSONObject {
        val out = JSONObject()
        val now = System.currentTimeMillis()
        prefs.edit().putLong("last_user_at", now).putInt("unanswered", 0).apply()
        val t = text.trim()
        if (t.isEmpty()) return out
        // P4.11 C 类回应统计：3 分钟内回应视为积极（同意/拒绝单独区分）
        val pendingAt = prefs.getLong("pending_outcome_at", 0L)
        if (pendingAt > 0L && now - pendingAt <= 10 * 60_000L) {
            val positive = Regex("(好|可以|行|嗯|谢谢|不错|哈哈|对|是的|知道了)").containsMatchIn(t)
            val negative = Regex("(不用|不要|算了|别|烦|不需要|不想)").containsMatchIn(t)
            recordOutcome(if (negative) "rejected" else if (positive) "engaged" else "engaged")
            prefs.edit().putLong("pending_outcome_at", 0L).apply()
        }
        // 条件提醒
        val hits = matchConditions(t)
        if (hits.isNotEmpty()) out.put("conditions", JSONArray(hits))
        // 提议确认
        val offer = loadOffer()
        if (offer != null) {
            val ageMin = (now - offer.optLong("created_at", 0L)) / 60_000L
            if (ageMin > OFFER_TTL_MIN) {
                clearOffer()
                out.put("offer", "expired")
                Log.i(TAG, "PROACTIVE_OFFER_EXPIRED age_min=$ageMin")
            } else {
                val accept = Regex("^(好|好啊|好的|可以|行|要|需要|嗯|嗯嗯|麻烦你|帮我|谢谢|好呀|当然|OK|ok)").containsMatchIn(t) ||
                    t.contains("提醒我") || t.contains("可以啊") || t.contains("好啊")
                val reject = Regex("(不用|不要|不需要|算了|不必|免了|不用了|先不用)").containsMatchIn(t) ||
                    Regex("^(别|不用)").containsMatchIn(t)
                val postpone = Regex("(等会|等一会|等会儿|待会|稍后|回头再说|晚点再说|一会再说|等一下再说)").containsMatchIn(t)
                val reminderWord = Regex("(提醒|闹钟|记一下|记得)").containsMatchIn(t)
                if (reject) {
                    clearOffer()
                    persona.onEvent(PersonaEvent.PROACTIVE_REJECTED)
                    out.put("offer", "rejected")
                } else if (postpone && t.length <= 16) {
                    clearOffer()
                    out.put("offer", "postponed")
                    out.put("notice", "系统提示：用户说等会再说，已取消刚才的提议，不要再追问。")
                    Log.i(TAG, "PROACTIVE_OFFER_POSTPONED")
                } else if (accept && t.length <= 20) {
                    val minutes = offer.optInt("minutes", 60).coerceIn(1, 24 * 60)
                    val title = offer.optString("title").ifBlank { "提醒" }
                    // 防止重复：已有同名活跃任务时不再重复创建
                    val dupId = findActiveTaskByTitle(title)
                    if (dupId.isNotEmpty()) {
                        clearOffer()
                        out.put("offer", "already_exists")
                        out.put("notice", "系统提示：用户同意了你的提议，但提醒「$title」已经存在（任务 $dupId），不需要重复创建，简短确认即可。")
                        Log.i(TAG, "PROACTIVE_OFFER_DUPLICATE title=$title id=$dupId")
                    } else {
                        val r = tasks.create(
                            JSONObject().put("title", title).put("content", title)
                                .put("task_type", "REMINDER").put("in_minutes", minutes),
                        )
                        clearOffer()
                        persona.onEvent(PersonaEvent.PROACTIVE_ACCEPTED)
                        val ok = r.optBoolean("ok")
                        out.put("offer", if (ok) "accepted" else "failed")
                        out.put("task_id", r.optString("task_id"))
                        out.put("notice", if (ok) "系统提示：用户刚才同意了你的提议，你已经成功创建提醒「$title」（${minutes}分钟后）。直接简短确认即可，不要重复创建。" else "系统提示：创建提醒失败，请如实告诉用户没有设置成功。")
                        Log.i(TAG, "PROACTIVE_OFFER_ACCEPTED title=$title minutes=$minutes ok=$ok")
                    }
                } else if (t.length > 12 && !reminderWord && !accept) {
                    // 话题已切换：用户说了无关的长句，作废旧提议，避免以后误执行
                    clearOffer()
                    out.put("offer", "topic_switched")
                    Log.i(TAG, "PROACTIVE_OFFER_TOPIC_SWITCHED")
                }
            }
        }
        return out
    }

    private fun findActiveTaskByTitle(title: String): String {
        return try {
            val list = tasks.list(JSONObject().put("status", "active").put("limit", 50))
            val arr = list.optJSONArray("tasks") ?: return ""
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("title") == title) return o.optString("task_id")
            }
            ""
        } catch (_: Exception) {
            ""
        }
    }

    /** 调试：直接模拟用户回应。 */
    fun debugHandleUtterance(text: String): String = noteUserUtterance(text).toString()

    // ---------------- 条件提醒 ----------------

    fun addCondition(trigger: String, message: String): JSONObject {
        val tr = trigger.trim().take(20)
        val msg = message.trim().take(120)
        if (tr.isEmpty() || msg.isEmpty()) return JSONObject().put("ok", false).put("error", "invalid_condition")
        return try {
            val arr = JSONArray(prefs.getString("conditions", "[]"))
            val out = JSONArray()
            var replaced = false
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("trigger") == tr && o.optString("message") == msg) {
                    replaced = true
                }
                out.put(o)
            }
            out.put(
                JSONObject().put("id", "cond-" + System.currentTimeMillis().toString(36))
                    .put("trigger", tr).put("message", msg).put("created_at", System.currentTimeMillis()),
            )
            val trimmed = JSONArray()
            val start = (out.length() - 20).coerceAtLeast(0)
            for (i in start until out.length()) trimmed.put(out.get(i))
            prefs.edit().putString("conditions", trimmed.toString()).apply()
            Log.i(TAG, "PROACTIVE_CONDITION_ADD trigger=$tr replaced=$replaced")
            JSONObject().put("ok", true).put("trigger", tr).put("message", msg)
                .put("count", trimmed.length()).put("message_text", "记住了，下次你说「$tr」时我会提醒你$msg")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "storage_failed")
        }
    }

    fun conditionsJson(): String = prefs.getString("conditions", "[]") ?: "[]"

    private fun matchConditions(text: String): List<String> {
        val out = ArrayList<String>()
        try {
            val arr = JSONArray(prefs.getString("conditions", "[]"))
            if (arr.length() == 0) return out
            val remain = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val trigger = o.optString("trigger")
                val msg = o.optString("message")
                if (trigger.isNotEmpty() && shouldTrigger(text, trigger)) {
                    out.add("系统提示：用户刚说到了「$trigger」。你之前答应过要在这种时候提醒他：$msg。请自然地提醒他。")
                    Log.i(TAG, "PROACTIVE_CONDITION_HIT trigger=$trigger len=${text.length}")
                } else {
                    remain.put(o)
                }
            }
            if (out.isNotEmpty()) prefs.edit().putString("conditions", remain.toString()).apply()
        } catch (_: Exception) {
        }
        return out
    }

    /**
     * P4.11 条件触发判定：过滤否定句、假设句、历史引用和「定义条件」本身，避免误触发。
     * 例：触发词「出门」
     *  - 「我准备出门了」→ 触发
     *  - 「我今天不出门」/「没打算出门」→ 否定，不触发
     *  - 「如果我出门的话」→ 假设，不触发
     *  - 「昨天出门忘了带伞」→ 历史引用，不触发
     *  - 「下次我说出门时提醒我拿快递」→ 定义条件本身，不触发
     */
    fun shouldTrigger(text: String, trigger: String): Boolean {
        if (trigger.isEmpty()) return false
        var idx = text.indexOf(trigger)
        if (idx < 0) return false
        // 定义条件/引用条件的句子不触发
        if (text.contains("提醒我") && (text.contains("说$trigger") || text.contains("我说$trigger") || text.contains("下次"))) return false
        if (text.contains("的时候") && text.contains(trigger)) {
            // 「出门的时候」常是定义/假设语境；仅当没有明确「我现在/准备/要」时跳过
            if (!Regex("(准备|现在|马上|就要|要出|得出)").containsMatchIn(text)) return false
        }
        while (idx >= 0) {
            val before = text.substring((idx - 8).coerceAtLeast(0), idx)
            val after = text.substring(idx + trigger.length, (idx + trigger.length + 3).coerceAtMost(text.length))
            val negated = Regex("(不|没|别|未|甭|勿|无需|不用|不想|不打算|没打算|不准备|不要)[^，。,.!?！？]{0,4}$").containsMatchIn(before)
            val hypothetical = Regex("(如果|要是|假如|假设|万一|除非|等到|等|以后|下次|将来|改天)[^，。,.!?！？]{0,6}$").containsMatchIn(before)
            val historical = Regex("(昨天|前天|上次|之前|以前|刚才|那天|当时|曾经|小时候)[^，。,.!?！？]{0,6}$").containsMatchIn(before)
            val quoted = Regex("(说|提到|说过|说好|答应)[^，。,.!?！？]{0,4}$").containsMatchIn(before)
            val question = after.startsWith("吗") || after.startsWith("？") || after.startsWith("?")
            if (!negated && !hypothetical && !historical && !quoted && !question) return true
            Log.i(TAG, "PROACTIVE_CONDITION_FILTER trigger=$trigger neg=$negated hyp=$hypothetical hist=$historical quoted=$quoted q=$question")
            idx = text.indexOf(trigger, idx + 1)
        }
        return false
    }

    // ---------------- 提议存取 ----------------

    private fun saveOffer(o: JSONObject) {
        prefs.edit().putString("offer", o.toString()).apply()
    }

    private fun loadOffer(): JSONObject? = try {
        prefs.getString("offer", null)?.let { JSONObject(it) }
    } catch (_: Exception) {
        null
    }

    private fun clearOffer() {
        prefs.edit().remove("offer").apply()
    }

    fun clearOfferDebug() {
        clearOffer()
        Log.i(TAG, "PROACTIVE_OFFER_CLEARED_DEBUG")
    }

    /** 调试：直接写入一条待确认提议（不依赖 TTS）。 */
    fun setOfferDebug(minutes: Int, title: String, text: String): JSONObject {
        saveOffer(
            JSONObject().put("kind", "DEBUG").put("title", title).put("minutes", minutes.coerceIn(1, 24 * 60))
                .put("text", text.ifBlank { "要不要我提醒你一下？" }).put("created_at", System.currentTimeMillis()),
        )
        return JSONObject().put("ok", true).put("title", title).put("minutes", minutes)
    }

    fun pendingOfferJson(): JSONObject = loadOffer() ?: JSONObject()

    /** 把待确认提议写进系统提示词，让模型理解用户的「好啊 / 不用了」。 */
    fun offerPromptSuffix(): String {
        val o = loadOffer() ?: return ""
        val ageMin = (System.currentTimeMillis() - o.optLong("created_at", 0L)) / 60_000L
        if (ageMin > OFFER_TTL_MIN) {
            clearOffer()
            return ""
        }
        val text = o.optString("text").take(60)
        return "\n\n【你刚才主动说过】$text\n如果用户同意（好啊/可以/需要），系统会自动创建提醒并告诉你结果，你只要简短确认；" +
            "如果用户拒绝（不用了/算了），就自然接受，不要再追问。"
    }

    // ---------------- 工具/调试 ----------------

    /** Phase 7.8：预约一次主动聊天（“半小时之后再和我聊”）。用户发起，不占 C 类额度。 */
    fun scheduleChat(afterMinutes: Int, text: String): JSONObject {
        val min = afterMinutes.coerceIn(1, 24 * 60)
        val at = System.currentTimeMillis() + min * 60_000L
        val body = text.trim().take(120).ifBlank { "到时间啦，我来陪你聊会儿天" }
        return try {
            val arr = JSONArray(prefs.getString("scheduled_chats", "[]"))
            arr.put(JSONObject().put("at", at).put("text", body))
            val trimmed = JSONArray()
            val start = (arr.length() - 8).coerceAtLeast(0)
            for (i in start until arr.length()) trimmed.put(arr.get(i))
            prefs.edit().putString("scheduled_chats", trimmed.toString()).apply()
            Log.i(TAG, "PROACTIVE_CHAT_SCHEDULED min=$min")
            JSONObject().put("ok", true).put("at", at).put("after_minutes", min).put("text", body)
                .put("message", "已预约 ${min} 分钟后再聊")
        } catch (e: Exception) {
            JSONObject().put("ok", false).put("error", "storage_failed")
        }
    }

    private fun removeScheduledChat(at: Long) {
        try {
            val arr = JSONArray(prefs.getString("scheduled_chats", "[]"))
            val out = JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optLong("at", 0L) != at) out.put(o)
            }
            prefs.edit().putString("scheduled_chats", out.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun scheduledChatsJson(): JSONArray = try {
        JSONArray(prefs.getString("scheduled_chats", "[]"))
    } catch (_: Exception) {
        JSONArray()
    }

    /** Phase 7.8：“你刚才为什么提醒我”——返回最近 10 次主动决策记录（时间/级别/类型/分数/短文本）。 */
    fun recentDecisionLog(): JSONArray = try {
        JSONArray(prefs.getString("decision_log", "[]"))
    } catch (_: Exception) {
        JSONArray()
    }

    fun stateJson(): String {
        val now = System.currentTimeMillis()
        val settings = VoiceStore(appCtx).load()
        return JSONObject()
            .put("running", running)
            .put("enabled", settings.proactiveEnabled)
            .put("user_paused_until", com.deskpet.eyes.core.prefs.UserPreferences.proactivePausedUntil(appCtx))
            .put("scheduled_chats", scheduledChatsJson())
            .put("voice_allowed", settings.proactiveVoice)
            .put("expression_allowed", settings.proactiveExpression)
            .put("quiet", "${settings.proactiveQuietStart}-${settings.proactiveQuietEnd}")
            .put("min_interval_min", settings.proactiveMinIntervalMin)
            .put("daily_max", settings.proactiveDailyMax)
            .put("day_count", currentDayCount())
            .put("last_voice_age_min", if (prefs.getLong("last_voice_at", 0L) > 0) (now - prefs.getLong("last_voice_at", 0L)) / 60_000L else -1)
            .put("last_user_age_min", if (prefs.getLong("last_user_at", 0L) > 0) (now - prefs.getLong("last_user_at", 0L)) / 60_000L else -1)
            .put("unanswered", prefs.getInt("unanswered", 0))
            .put("willingness", willingness().toDouble())
            .put("outcomes", JSONArray(outcomes()))
            .put("pending_outcome_age_sec", if (prefs.getLong("pending_outcome_at", 0L) > 0) (now - prefs.getLong("pending_outcome_at", 0L)) / 1000 else -1)
            .put("conditions", JSONArray(conditionsJson()))
            .put("offer", pendingOfferJson())
            .put("speaking", ttsSpeaking)
            .put("tts_ready", ttsReady)
            .put("pending_async", AsyncTaskCenter.pendingJobs().size)
            .toString()
    }

    fun debugSay(text: String): JSONObject {
        main.post { speakWithRetry(text, recordAsAssistant = true) { } }
        return JSONObject().put("ok", true).put("text", text)
    }

    /** 调试：强制按级别表达一次（不写入「已说过」记录，便于反复验证）。 */
    fun debugForce(level: String, text: String): JSONObject {
        val t = text.ifBlank { "我是朵朵，正在测试主动交流" }
        return when (level) {
            "voice" -> {
                main.post {
                    speakWithRetry(t, recordAsAssistant = true) { ok ->
                        if (ok) {
                            saveOffer(
                                JSONObject().put("kind", "TEST").put("title", "").put("minutes", 5)
                                    .put("text", t).put("created_at", System.currentTimeMillis()),
                            )
                        }
                        Log.i(TAG, "PROACTIVE_DEBUG_VOICE ok=$ok")
                    }
                }
                JSONObject().put("ok", true).put("level", "voice")
            }
            "expression" -> {
                engine.lookAt(0.1f, -0.1f)
                engine.setEmotion(Emotion.HAPPY, 0.5f, 5000L)
                JSONObject().put("ok", true).put("level", "expression")
            }
            else -> JSONObject().put("ok", true).put("level", "silent")
        }
    }

    // ---------------- 工具函数 ----------------

    private fun result(level: String, reason: String, c: Candidate?, scores: JSONArray, score: Float = 0f): JSONObject =
        JSONObject().put("ok", true).put("level", level).put("reason", reason)
            .put("score", score.toDouble())
            .put("candidate", c?.let {
                JSONObject().put("id", it.id).put("kind", it.kind).put("text", it.text)
                    .put("offer_kind", it.offerKind).put("offer_title", it.offerTitle)
                    .put("offer_minutes", it.offerMinutes).put("offer_ask", it.offerAsk)
            } ?: JSONObject())
            .put("scores", scores)

    private fun seenIds(): Set<String> = try {
        val arr = JSONArray(prefs.getString("seen", "[]"))
        val set = HashSet<String>()
        for (i in 0 until arr.length()) set.add(arr.optString(i))
        set
    } catch (_: Exception) {
        emptySet()
    }

    private fun markSeen(id: String) {
        try {
            val arr = JSONArray()
            val cur = prefs.getString("seen", "[]")
            val old = JSONArray(cur)
            val start = (old.length() - 79).coerceAtLeast(0)
            for (i in start until old.length()) arr.put(old.optString(i))
            arr.put(id)
            prefs.edit().putString("seen", arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun currentDayCount(): Int {
        val key = dayKey(Calendar.getInstance())
        return if (prefs.getString("day_key", "") == key) prefs.getInt("day_count", 0) else 0
    }

    private fun dayKey(cal: Calendar): String =
        String.format("%04d%02d%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))

    private fun greetingSlot(hour: Int): String? = when (hour) {
        in 6..9 -> "morning"
        in 11..13 -> "noon"
        in 14..17 -> "afternoon"
        in 18..21 -> "evening"
        else -> null
    }

    /** 问候语轮换：按日期/时段选一条，减少每天同一句的模板感。 */
    private fun greetingText(slot: String): String {
        val cal = Calendar.getInstance()
        val seed = cal.get(Calendar.DAY_OF_YEAR) + cal.get(Calendar.HOUR_OF_DAY)
        val list = when (slot) {
            "morning" -> listOf("早上好呀，今天想做点什么", "早呀，睡得好吗", "早上好，今天也要顺顺利利的")
            "noon" -> listOf("中午了，记得吃饭", "到饭点了，别饿着", "中午好，先吃点东西吧")
            "afternoon" -> listOf("下午好，忙到现在要不要歇一会儿", "下午好呀，喝口水放松一下", "下午啦，今天还顺利吗")
            else -> listOf("晚上好呀，今天过得怎么样", "晚上好，忙完了吗", "晚上好呀，今天有什么开心的事吗")
        }
        return list[seed % list.size]
    }

    private fun buildAsyncText(j: JSONObject): String {
        val q = j.optString("query").take(24)
        val summary = j.optString("summary").take(90)
        return if (summary.isNotBlank()) "你要查的${q}有结果了：$summary" else "你要查的${q}还是没查到"
    }

    private fun inQuietHours(cal: Calendar, startRaw: String, endRaw: String): Boolean {
        val start = parseHm(startRaw) ?: return false
        val end = parseHm(endRaw) ?: return false
        val now = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        return if (start <= end) now in start until end else now >= start || now < end
    }

    private fun parseHm(raw: String): Int? {
        val parts = raw.trim().split(":")
        if (parts.size != 2) return null
        val h = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        if (h !in 0..23 || m !in 0..59) return null
        return h * 60 + m
    }

    private data class Candidate(
        val id: String,
        val kind: String,
        val text: String,
        val importance: Float,
        val relevance: Float,
        val novelty: Float,
        val offerKind: String = "",
        val offerTitle: String = "",
        val offerMinutes: Int = 60,
        val offerAsk: String = "",
    )

    companion object {
        private const val TAG = "DeskPetVoice"
        /** 主动提议有效期（分钟）：过期不再执行，避免隔很久误触发 */
        private const val OFFER_TTL_MIN = 10
    }
}
