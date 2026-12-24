package com.deskpet.eyes.core.persona

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeEngine
import org.json.JSONObject
import java.util.Calendar

/**
 * P4.7 人格成长与情绪连续性。
 *
 * 设计（借鉴 Alice Engine 的「动态情绪 + 情绪衰减 + 人格逐步成长」思路，轻量本地实现）：
 * - 核心人格稳定（提示词里的性格不变），只让「动态情绪」和「交流习惯」随时间变化；
 * - 四个情绪维度：愉悦度 pleasure / 活跃度 arousal / 好奇度 curiosity / 关切度 care，
 *   取值 0..1，交互事件推高或压低，之后按半衰期自然回落到基线（指数衰减，不跳变）；
 * - 情绪以低强度、短时保持的方式驱动现有动态面部引擎（EyeEngine.setEmotion），不抢语音链路的表情控制；
 * - 交流习惯（称呼、回答长度、幽默程度、追问习惯）由用户反馈缓慢学习，写入提示词后缀；
 * - 全部状态本地持久化，重启 APP / 切换云端模型后依旧连续；可一键重置。
 */
data class PersonaState(
    /** 愉悦度 */
    var pleasure: Float = 0.62f,
    /** 活跃度 */
    var arousal: Float = 0.5f,
    /** 好奇度 */
    var curiosity: Float = 0.58f,
    /** 关切度 */
    var care: Float = 0.5f,
    /** 熟悉度（长期成长，0..1） */
    var familiarity: Float = 0f,
    /** 回答长度偏好：-1 更短 … +1 更长 */
    var lengthPref: Float = 0f,
    /** 幽默程度 0..1 */
    var humor: Float = 0.4f,
    /** 追问习惯 0..1 */
    var followUp: Float = 0.35f,
    /** 累计用户交互次数 */
    var interactions: Long = 0,
    /** 认识天数 */
    var days: Int = 0,
    /** 最后出现日期（yyyy-MM-dd） */
    var lastSeenDay: String = "",
    /** 上次衰减时间 */
    var lastDecayAt: Long = System.currentTimeMillis(),
)

enum class PersonaEvent {
    USER_MESSAGE, QUESTION, PRAISE, COMPLAINT, USER_SAD, LAUGH, INTERRUPT,
    TOOL_FAIL, PROACTIVE_ACCEPTED, PROACTIVE_REJECTED, PROACTIVE_IGNORED,
    SESSION_END, ALARM_RING, WAKE,
    // P4.11 对话事件即时驱动
    USER_SPEAK_START, USER_HAPPY, USER_TIRED, USER_CONFUSED, TASK_DONE,
}

/**
 * P5.2 修复1：PersonaEngine 必须进程内唯一实例。
 * 之前 VoiceSession / MainActivity / SettingsActivity / MemoryActivity 各自 new 一个实例，
 * 各实例内存状态独立、写回时互相覆盖（情绪/熟悉度漂移丢失）。
 * 统一通过 [get] 获取单例；构造器保留 internal 仅供本包。
 */
class PersonaEngine private constructor(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_persona", Context.MODE_PRIVATE)
    private var state: PersonaState = load()
    private var lastBaselineAt = 0L

    // ---------------- 持久化 ----------------

    private fun load(): PersonaState = try {
        val raw = prefs.getString("state", null)
        if (raw.isNullOrBlank()) PersonaState() else {
            val o = JSONObject(raw)
            PersonaState(
                pleasure = o.optDouble("pleasure", 0.62).toFloat(),
                arousal = o.optDouble("arousal", 0.5).toFloat(),
                curiosity = o.optDouble("curiosity", 0.58).toFloat(),
                care = o.optDouble("care", 0.5).toFloat(),
                familiarity = o.optDouble("familiarity", 0.0).toFloat(),
                lengthPref = o.optDouble("length_pref", 0.0).toFloat(),
                humor = o.optDouble("humor", 0.4).toFloat(),
                followUp = o.optDouble("follow_up", 0.35).toFloat(),
                interactions = o.optLong("interactions", 0),
                days = o.optInt("days", 0),
                lastSeenDay = o.optString("last_seen_day", ""),
                lastDecayAt = o.optLong("last_decay_at", System.currentTimeMillis()),
            )
        }
    } catch (_: Exception) {
        PersonaState()
    }

    private fun persist() {
        try {
            prefs.edit().putString(
                "state",
                JSONObject()
                    .put("pleasure", state.pleasure.toDouble())
                    .put("arousal", state.arousal.toDouble())
                    .put("curiosity", state.curiosity.toDouble())
                    .put("care", state.care.toDouble())
                    .put("familiarity", state.familiarity.toDouble())
                    .put("length_pref", state.lengthPref.toDouble())
                    .put("humor", state.humor.toDouble())
                    .put("follow_up", state.followUp.toDouble())
                    .put("interactions", state.interactions)
                    .put("days", state.days)
                    .put("last_seen_day", state.lastSeenDay)
                    .put("last_decay_at", state.lastDecayAt)
                    .toString(),
            ).apply()
        } catch (_: Exception) {
        }
    }

    fun enabled(): Boolean = prefs.getBoolean("enabled", true)

    // ---------------- P5.2 分身份熟悉度 ----------------

    /** 当前说话人键（owner_male/owner_female）；身份未知时返回空串（只更新全局熟悉度）。 */
    private fun speakerKey(): String = com.deskpet.eyes.core.household.MemoryScopeContext.owner

    private fun famMap(): JSONObject = try {
        JSONObject(prefs.getString("fam_by_speaker", "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }

    /** 当前对话对象的熟悉度（身份未知时退回全局熟悉度）。 */
    fun familiarityForCurrent(): Float {
        val key = speakerKey()
        if (key.isBlank()) return state.familiarity
        return famMap().optDouble(key, 0.0).toFloat().coerceIn(0f, 1f)
    }

    private fun growSpeakerFamiliarity(delta: Float) {
        val key = speakerKey()
        if (key.isBlank() || delta <= 0f) return
        try {
            val map = famMap()
            val cur = map.optDouble(key, 0.0).toFloat().coerceIn(0f, 1f)
            map.put(key, (cur + delta).coerceAtMost(1f).toDouble())
            prefs.edit().putString("fam_by_speaker", map.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun setEnabled(on: Boolean) {
        prefs.edit().putBoolean("enabled", on).apply()
        Log.i(TAG, "PERSONA_ENABLED $on")
    }

    // ---------------- Phase 7.7 分成员交流习惯（长度/幽默/追问） ----------------

    private fun styleMap(): JSONObject = try {
        JSONObject(prefs.getString("style_by_speaker", "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }

    /** 当前说话人自己的交流风格 [长度偏好(-1..1), 幽默(0..1), 追问(0..1)]；未学习过返回 null。 */
    private fun currentSpeakerStyle(): Triple<Float, Float, Float>? {
        val key = speakerKey()
        if (key.isBlank()) return null
        val o = styleMap().optJSONObject(key) ?: return null
        return Triple(
            o.optDouble("length_pref", 0.0).toFloat().coerceIn(-1f, 1f),
            o.optDouble("humor", 0.4).toFloat().coerceIn(0f, 1f),
            o.optDouble("follow_up", 0.35).toFloat().coerceIn(0f, 1f),
        )
    }

    private fun updateSpeakerStyle(dLength: Float = 0f, dHumor: Float = 0f, dFollow: Float = 0f) {
        val key = speakerKey()
        if (key.isBlank()) return
        try {
            val map = styleMap()
            val o = map.optJSONObject(key) ?: JSONObject()
                .put("length_pref", state.lengthPref.toDouble())
                .put("humor", state.humor.toDouble())
                .put("follow_up", state.followUp.toDouble())
            o.put("length_pref", (o.optDouble("length_pref", state.lengthPref.toDouble()) + dLength).toFloat().coerceIn(-1f, 1f).toDouble())
            o.put("humor", (o.optDouble("humor", state.humor.toDouble()) + dHumor).toFloat().coerceIn(0f, 1f).toDouble())
            o.put("follow_up", (o.optDouble("follow_up", state.followUp.toDouble()) + dFollow).toFloat().coerceIn(0f, 1f).toDouble())
            map.put(key, o)
            prefs.edit().putString("style_by_speaker", map.toString()).apply()
        } catch (_: Exception) {
        }
    }

    // ---------------- 情绪衰减 ----------------

    /** 指数衰减到基线：v = base + (v - base) * 0.5^(elapsed/halfLife)。 */
    private fun decay(now: Long) {
        val elapsed = (now - state.lastDecayAt).coerceAtLeast(0L)
        if (elapsed < 60_000L) return
        fun d(v: Float, base: Float, halfLifeH: Float): Float {
            val t = elapsed / 3_600_000f
            val k = Math.pow(0.5, (t / halfLifeH).toDouble()).toFloat()
            return (base + (v - base) * k).coerceIn(0f, 1f)
        }
        state.pleasure = d(state.pleasure, 0.62f, 6f)
        state.arousal = d(state.arousal, 0.5f, 3f)
        state.curiosity = d(state.curiosity, 0.58f, 2.5f)
        state.care = d(state.care, 0.5f, 2f)
        state.lastDecayAt = now
    }

    @Synchronized
    fun snapshot(): PersonaState {
        val now = System.currentTimeMillis()
        decay(now)
        trackDay(now)
        persist()
        return state
    }

    private fun trackDay(now: Long) {
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val day = String.format("%04d-%02d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
        if (day != state.lastSeenDay) {
            if (state.lastSeenDay.isNotEmpty()) state.days += 1
            state.lastSeenDay = day
        }
    }

    // ---------------- 事件驱动 ----------------

    @Synchronized
    fun onEvent(event: PersonaEvent, text: String = "", turns: Int = 0) {
        if (!enabled()) return
        val now = System.currentTimeMillis()
        decay(now)
        trackDay(now)
        when (event) {
            PersonaEvent.USER_MESSAGE -> {
                state.interactions += 1
                state.arousal = bump(state.arousal, 0.06f)
                state.curiosity = bump(state.curiosity, 0.04f)
                // 熟悉度缓慢成长：前 50 轮增长快，之后趋缓（个人熟悉度按身份独立累积）
                val grow = 0.004f * (1f - familiarityForCurrent() * 0.6f)
                state.familiarity = (state.familiarity + grow).coerceAtMost(1f)
                growSpeakerFamiliarity(grow)
                learnFromText(text)
            }
            PersonaEvent.QUESTION -> {
                state.curiosity = bump(state.curiosity, 0.08f)
                state.arousal = bump(state.arousal, 0.03f)
            }
            PersonaEvent.PRAISE -> {
                state.pleasure = bump(state.pleasure, 0.12f)
                state.care = bump(state.care, 0.03f)
                state.humor = bump(state.humor, 0.02f)
            }
            PersonaEvent.COMPLAINT -> {
                state.pleasure = bump(state.pleasure, -0.14f)
                state.care = bump(state.care, 0.10f)
                state.humor = bump(state.humor, -0.03f)
            }
            PersonaEvent.USER_SAD -> {
                state.care = bump(state.care, 0.15f)
                state.pleasure = bump(state.pleasure, -0.05f)
                state.arousal = bump(state.arousal, -0.05f)
            }
            PersonaEvent.LAUGH -> {
                state.pleasure = bump(state.pleasure, 0.08f)
                state.humor = bump(state.humor, 0.05f)
                state.followUp = bump(state.followUp, 0.02f)
            }
            PersonaEvent.INTERRUPT -> {
                // 用户打断：说明回答太长或太啰嗦，缩短长度偏好、降低追问
                state.lengthPref = (state.lengthPref - 0.08f).coerceIn(-1f, 1f)
                state.followUp = bump(state.followUp, -0.05f)
                state.arousal = bump(state.arousal, 0.04f)
                // Phase 7.7：打断反馈只作用于当前这位家人的风格，避免把 A 的习惯强加给 B
                updateSpeakerStyle(dLength = -0.08f, dFollow = -0.05f)
            }
            PersonaEvent.TOOL_FAIL -> state.pleasure = bump(state.pleasure, -0.03f)
            PersonaEvent.PROACTIVE_ACCEPTED -> {
                state.pleasure = bump(state.pleasure, 0.10f)
                state.followUp = bump(state.followUp, 0.04f)
            }
            PersonaEvent.PROACTIVE_REJECTED -> {
                state.pleasure = bump(state.pleasure, -0.04f)
                state.followUp = bump(state.followUp, -0.06f)
            }
            PersonaEvent.PROACTIVE_IGNORED -> {
                state.pleasure = bump(state.pleasure, -0.03f)
                state.followUp = bump(state.followUp, -0.05f)
            }
            PersonaEvent.SESSION_END -> {
                state.interactions += turns.coerceAtLeast(0).toLong()
                state.familiarity = (state.familiarity + 0.01f + turns * 0.002f).coerceAtMost(1f)
                growSpeakerFamiliarity(0.01f + turns * 0.002f)
                state.arousal = bump(state.arousal, -0.02f)
            }
            PersonaEvent.ALARM_RING -> {
                state.arousal = bump(state.arousal, 0.10f)
                state.care = bump(state.care, 0.05f)
            }
            PersonaEvent.WAKE -> {
                state.arousal = bump(state.arousal, 0.05f)
                state.curiosity = bump(state.curiosity, 0.03f)
            }
            PersonaEvent.USER_SPEAK_START -> {
                state.curiosity = bump(state.curiosity, 0.015f)
                state.arousal = bump(state.arousal, 0.02f)
            }
            PersonaEvent.USER_HAPPY -> {
                state.pleasure = bump(state.pleasure, 0.07f)
                state.arousal = bump(state.arousal, 0.04f)
            }
            PersonaEvent.USER_TIRED -> {
                state.care = bump(state.care, 0.12f)
                state.arousal = bump(state.arousal, -0.04f)
                state.pleasure = bump(state.pleasure, -0.02f)
            }
            PersonaEvent.USER_CONFUSED -> {
                state.curiosity = bump(state.curiosity, 0.06f)
                state.care = bump(state.care, 0.03f)
            }
            PersonaEvent.TASK_DONE -> {
                state.pleasure = bump(state.pleasure, 0.06f)
                state.arousal = bump(state.arousal, 0.04f)
            }
        }
        persist()
    }

    private fun bump(v: Float, delta: Float): Float = (v + delta).coerceIn(0f, 1f)

    /** 从用户话语中做轻量反馈学习（不调用模型）。 */
    private fun learnFromText(text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (Regex("(别啰嗦|说重点|太长了|简短点|别废话)").containsMatchIn(t)) {
            state.lengthPref = (state.lengthPref - 0.12f).coerceIn(-1f, 1f)
            state.followUp = (state.followUp - 0.05f).coerceIn(0f, 1f)
            updateSpeakerStyle(dLength = -0.12f, dFollow = -0.05f)
        }
        if (Regex("(多说点|详细说|展开说|讲详细)").containsMatchIn(t)) {
            state.lengthPref = (state.lengthPref + 0.10f).coerceIn(-1f, 1f)
            updateSpeakerStyle(dLength = 0.10f)
        }
        if (Regex("(别问了|不用问|别老问)").containsMatchIn(t)) {
            state.followUp = (state.followUp - 0.12f).coerceIn(0f, 1f)
            updateSpeakerStyle(dFollow = -0.12f)
        }
        if (Regex("哈哈|嘿嘿|笑死|真逗|有意思").containsMatchIn(t)) {
            state.humor = (state.humor + 0.04f).coerceIn(0f, 1f)
            state.pleasure = (state.pleasure + 0.03f).coerceIn(0f, 1f)
            updateSpeakerStyle(dHumor = 0.03f)
        }
    }

    /** 用户打断/长回答无回应时调用：缩短回答长度偏好。 */
    @Synchronized
    fun noteAnswerLength(chars: Int, interrupted: Boolean) {
        if (!enabled()) return
        if (interrupted) {
            state.lengthPref = (state.lengthPref - 0.06f).coerceIn(-1f, 1f)
        } else if (chars in 1..40) {
            state.lengthPref = (state.lengthPref + 0.01f).coerceIn(-1f, 1f)
        }
        persist()
    }

    // ---------------- 情绪 -> 表情 ----------------

    /** 当前主导情绪与强度（视觉基线，不覆盖语音链路的实时表情）。 */
    fun dominantEmotion(): Pair<Emotion, Float> {
        val s = snapshot()
        return when {
            s.care > 0.68f && s.pleasure < 0.5f -> Emotion.CONCERNED to 0.5f
            s.pleasure > 0.75f && s.arousal > 0.72f -> Emotion.EXCITED to 0.5f
            s.pleasure > 0.7f -> Emotion.HAPPY to 0.42f
            s.humor > 0.6f && s.pleasure > 0.6f && s.arousal > 0.55f -> Emotion.PLAYFUL to 0.42f
            s.curiosity > 0.68f -> Emotion.CURIOUS to 0.45f
            s.pleasure < 0.35f && s.arousal < 0.42f -> Emotion.SAD to 0.38f
            s.arousal < 0.35f -> Emotion.RELAXED to 0.35f
            else -> Emotion.NEUTRAL to 0.3f
        }
    }

    /**
     * 待机时把情绪基线刷到脸上（低频、短保持、低强度）。
     * 只在语音链路空闲时调用，避免与对话表情互相覆盖。
     */
    fun tick(engine: EyeEngine?, idle: Boolean) {
        if (!enabled() || engine == null) return
        if (!idle || engine.isSleeping) return
        val now = System.currentTimeMillis()
        if (now - lastBaselineAt < 25_000L) return
        lastBaselineAt = now
        val (emo, k) = dominantEmotion()
        engine.setEmotion(emo, k, 9000L)
        Log.i(TAG, "PERSONA_TICK emotion=${emo.id} intensity=$k familiarity=${"%.2f".format(snapshot().familiarity)}")
    }

    // ---------------- 提示词后缀 ----------------

    /** 称呼：优先「用户明确设置的称呼」，其次用户画像里的「称呼」，再次「姓名」。 */
    fun petName(): String {
        try {
            // Phase 7.8：自然语言「以后叫我安德」的个人称呼优先
            val pref = com.deskpet.eyes.core.prefs.UserPreferences.addressName(appCtx)
            if (pref.isNotBlank()) return pref
        } catch (_: Exception) {
        }
        return try {
            val all = SqliteRepositories.get(appCtx).profiles.all()
            all.firstOrNull { it.key == "称呼" }?.value?.takeIf { it.isNotBlank() }
                ?: all.firstOrNull { it.key == "姓名" }?.value?.takeIf { it.isNotBlank() }
                ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    /** 把「当前心情 + 交流习惯 + 熟悉度」压缩成一小段提示词，控制 Token 开销。 */
    fun promptSuffix(): String {
        if (!enabled()) return ""
        val s = snapshot()
        val name = petName()
        val mood = buildString {
            append("你现在的心情：")
            append(if (s.pleasure > 0.7f) "心情不错" else if (s.pleasure < 0.4f) "有点低落" else "比较平静")
            append("，")
            append(if (s.arousal > 0.65f) "精神头足" else if (s.arousal < 0.4f) "有点懒洋洋" else "状态一般")
            append("，")
            append(if (s.curiosity > 0.65f) "对用户的事很好奇" else "比较安静")
            if (s.care > 0.65f) append("，很关心用户")
            append("。")
        }
        // Phase 7.7：优先使用当前说话人自己的风格偏好（分成员适应），否则用全局状态
        val sp = currentSpeakerStyle()
        val effLen = sp?.first ?: s.lengthPref
        val effHumor = sp?.second ?: s.humor
        val effFollow = sp?.third ?: s.followUp
        val style = buildString {
            if (name.isNotEmpty()) append("称呼用户为「$name」。")
            when {
                effLen < -0.25f -> append("回答尽量一句话，别啰嗦。")
                effLen > 0.3f -> append("可以稍微多说两句。")
                else -> append("日常闲聊简短口语；遇到复杂问题按需讲清楚、讲深入，不要刻意压缩。")
            }
            when {
                effHumor > 0.65f -> append("可以适当开个玩笑。")
                effHumor < 0.2f -> append("这次别开玩笑。")
            }
            if (effFollow < 0.2f) append("少反问少追问。") else if (effFollow > 0.6f) append("可以自然地关心一句。")
            if (familiarityForCurrent() > 0.6f) append("你们已经很熟了，说话可以更随意亲近。")
        }
        // P5.6 长期性格偏好（来自模型对真实反馈的理解，缓慢成长，分成员）
        val growth = try {
            PersonaGrowth.get(appCtx).promptSuffix()
        } catch (_: Exception) {
            ""
        }
        // Phase 7.8：用户用自然语言明确设置过的个人交流偏好（称呼/长短/幽默/追问）
        val userPrefs = try {
            com.deskpet.eyes.core.prefs.UserPreferences.promptSuffix(appCtx, speakerKey())
        } catch (_: Exception) {
            ""
        }
        return "\n\n【当前人格状态】\n$mood$style$userPrefs\n（这些只影响语气和长度，不改变你的身份和规则）$growth"
    }

    @Synchronized
    fun reset() {
        state = PersonaState(lastSeenDay = state.lastSeenDay, days = 0)
        persist()
        lastBaselineAt = 0L
        Log.i(TAG, "PERSONA_RESET")
    }

    fun json(): String {
        val s = snapshot()
        val (emo, k) = dominantEmotion()
        return JSONObject()
            .put("enabled", enabled())
            .put("pleasure", s.pleasure.toDouble())
            .put("arousal", s.arousal.toDouble())
            .put("curiosity", s.curiosity.toDouble())
            .put("care", s.care.toDouble())
            .put("familiarity", s.familiarity.toDouble())
            .put("length_pref", s.lengthPref.toDouble())
            .put("humor", s.humor.toDouble())
            .put("follow_up", s.followUp.toDouble())
            .put("interactions", s.interactions)
            .put("days", s.days)
            .put("emotion", emo.id)
            .put("emotion_intensity", k.toDouble())
            .put("pet_name", petName())
            .put("prompt_suffix_chars", promptSuffix().length)
            .toString()
    }

    /** 供调试：按文本推断事件类型（不产生费用）。 */
    fun classify(text: String): PersonaEvent {
        val t = text.trim()
        return when {
            Regex("(累死了|好累|累了|困了|没睡好|加班|疲惫|撑不住|压力好大|烦死了)").containsMatchIn(t) -> PersonaEvent.USER_TIRED
            Regex("(不懂|没听懂|什么意思|糊涂|搞不清|怎么回事|疑惑)").containsMatchIn(t) -> PersonaEvent.USER_CONFUSED
            Regex("(谢谢|辛苦了|真好|喜欢你|厉害|棒|可爱|聪明)").containsMatchIn(t) -> PersonaEvent.PRAISE
            Regex("(烦|讨厌|你怎么这样|不对|错了|笨)").containsMatchIn(t) -> PersonaEvent.COMPLAINT
            Regex("(难过|伤心|不开心|郁闷)").containsMatchIn(t) -> PersonaEvent.USER_SAD
            Regex("哈哈|嘿嘿|笑死|真逗|太好笑").containsMatchIn(t) -> PersonaEvent.LAUGH
            Regex("(开心|高兴|太好了|好耶|真爽|棒极了)").containsMatchIn(t) -> PersonaEvent.USER_HAPPY
            t.endsWith("?") || t.endsWith("？") || Regex("(吗|呢|什么|怎么|为什么|哪)").containsMatchIn(t) -> PersonaEvent.QUESTION
            else -> PersonaEvent.USER_MESSAGE
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"

        @Volatile private var instance: PersonaEngine? = null
        fun get(ctx: Context): PersonaEngine =
            instance ?: synchronized(this) {
                instance ?: PersonaEngine(ctx).also { instance = it }
            }
    }
}
