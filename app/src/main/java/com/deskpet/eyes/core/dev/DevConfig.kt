package com.deskpet.eyes.core.dev

import android.content.Context
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.voice.VoiceStore
import org.json.JSONArray
import org.json.JSONObject

/**
 * Phase 5.DEV 运行时参数中心（仅 Debug 构建通过 DebugReceiver 暴露）。
 *
 * 目标：把高频调试参数从硬编码改为可查询/可修改/可导入导出，
 * 调整后无需重新编译安装。正式版本不包含任何调试入口。
 *
 * 存储分两类：
 * - 语音/人格/AI 参数写回 VoiceStore 的 SharedPreferences，设置页与调试入口共用同一份配置；
 * - 声纹阈值与播放增益写入 deskpet_devconfig，由 SpeakerEngine / AudioEngine 启动时读取。
 *
 * 只允许白名单键；值做范围校验；不读写 API Key、聊天正文或声纹特征。
 */
object DevConfig {

    private const val TAG = "DeskPetDebug"
    private const val PREFS = "deskpet_devconfig"

    /** 参数作用范围。 */
    enum class Scope { VOICE, SPEAKER, AUDIO, PERSONA, AI }

    data class Spec(
        val key: String,
        val type: String,          // float / int / string
        val min: Double,
        val max: Double,
        val default: Any,
        val scope: Scope,
        val desc: String,
    )

    val SPECS: List<Spec> = listOf(
        // ---- 语音 ----
        Spec("output_gain", "float", 0.5, 3.0, 1.0, Scope.AUDIO, "播放软件增益（1.0=原始）"),
        Spec("desktop_vad_threshold", "float", 0.02, 0.6, 0.08, Scope.VOICE, "DESKTOP 开口门限（占满量程）"),
        Spec("desktop_confirm_ms", "int", 0.0, 2000.0, 300, Scope.VOICE, "开口二次确认时长 ms"),
        Spec("vad_silence_ms", "int", 400.0, 2000.0, 800, Scope.VOICE, "云端 VAD 尾部静音 ms"),
        Spec("barge_in_threshold", "float", 0.005, 0.5, 0.02, Scope.VOICE, "本地打断门限"),
        Spec("barge_in_confirm_ms", "int", 40.0, 500.0, 100, Scope.VOICE, "本地打断确认 ms"),
        Spec("barge_in_echo_margin", "float", 1.1, 4.0, 1.7, Scope.VOICE, "打断回声门限系数"),
        Spec("follow_up_sec", "int", 5.0, 180.0, 15, Scope.VOICE, "连续交流窗口秒数"),
        Spec("idle_timeout_sec", "int", 10.0, 600.0, 60, Scope.VOICE, "无交互自动断开秒数"),
        Spec("input_soft_agc", "bool", 0.0, 1.0, 1, Scope.AUDIO, "上行软件增益总开关（0=旁路增益做对照实验，默认开行为不变）"),
        Spec("input_agc_mode", "string", 0.0, 0.0, "legacy_safe", Scope.AUDIO, "AGC策略：legacy_safe/asymmetric/asymmetric_soft/bypass；legacy仅限离线实验"),
        Spec("mock_ready_delay_ms", "float", 0.0, 10000.0, 0, Scope.AUDIO, "Mock 供应商建连延迟 ms（交接/补发自动化测试用）"),
        Spec("voice_wake_hint_enabled", "bool", 0.0, 1.0, 1, Scope.AUDIO, "叫名字简短回应提示词开关（9.5 敷衍回复对照实验，默认开=正式行为）"),
        Spec("voice_prompt_minimal", "bool", 0.0, 1.0, 0, Scope.AUDIO, "精简聊天系统提示词开关（9.5 提示词对照实验，默认关）"),
        Spec("voice_prompt_fixed", "bool", 0.0, 1.0, 0, Scope.AUDIO, "audio_test固定精简系统提示词（禁动态后缀，默认关）"),
        // ---- 声纹 ----
        Spec("speaker_threshold", "float", 0.3, 0.95, 0.56, Scope.SPEAKER, "声纹相似度阈值（按现有15段实测分布校准：组内留一最低0.582/跨组最高0.536）"),
        Spec("speaker_margin", "float", 0.0, 0.3, 0.04, Scope.SPEAKER, "两个候选最小分差"),
        Spec("speaker_min_speech_ms", "int", 200.0, 5000.0, 1200, Scope.SPEAKER, "最短有效语音 ms"),
        Spec("speaker_autolearn_enabled", "bool", 0.0, 1.0, 1, Scope.SPEAKER, "声纹自动学习开关（高置信轮次自动补段）"),
        Spec("speaker_bootstrap_enabled", "bool", 0.0, 1.0, 1, Scope.SPEAKER, "声纹冷启动自助绑定开关（我是XX）"),
        Spec("speaker_keep_samples", "bool", 0.0, 1.0, 1, Scope.SPEAKER, "保存近期有效语音样本与原位统计（仅本地，离线调试用）"),
        // ---- 人格/主动 ----
        Spec("proactive_min_interval", "int", 5.0, 720.0, 45, Scope.PERSONA, "主动语音最小间隔分钟"),
        Spec("proactive_daily_max", "int", 0.0, 48.0, 6, Scope.PERSONA, "每天主动语音上限"),
        // ---- AI ----
        Spec("search_model", "string", 0.0, 0.0, "qwen-flash", Scope.AI, "联网查询文本模型"),
        Spec("semantic_memory_model", "string", 0.0, 0.0, "qwen-flash", Scope.AI, "记忆语义重排模型"),
    )

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---------------- 供 AudioEngine / SpeakerEngine 读取 ----------------

    fun float(ctx: Context, key: String, def: Float): Float =
        prefs(ctx).getFloat(key, def)

    fun long(ctx: Context, key: String, def: Long): Long = try {
        prefs(ctx).getLong(key, def)
    } catch (_: ClassCastException) {
        // set() 对 float 型 Spec 存的是 putFloat，读取时兼容回退
        try {
            prefs(ctx).getFloat(key, def.toFloat()).toLong()
        } catch (_: Exception) {
            def
        }
    }

    fun bool(ctx: Context, key: String, def: Boolean): Boolean =
        prefs(ctx).getBoolean(key, def)

    fun string(ctx: Context, key: String, def: String): String =
        prefs(ctx).getString(key, def) ?: def

    // ---------------- 查询 ----------------

    /** 有效值：语音/人格/AI 参数优先读当前 VoiceSettings，其余读 devconfig。 */
    private fun effective(ctx: Context, spec: Spec): Any = when (spec.scope) {
        Scope.VOICE, Scope.PERSONA, Scope.AI -> {
            val s = VoiceStore(ctx).load()
            when (spec.key) {
                "desktop_vad_threshold" -> s.desktopVadThreshold
                "desktop_confirm_ms" -> s.desktopConfirmMs
                "vad_silence_ms" -> s.vadSilenceMs
                "barge_in_threshold" -> s.bargeInThreshold
                "barge_in_confirm_ms" -> s.bargeInConfirmMs
                "barge_in_echo_margin" -> s.bargeInEchoMargin
                "follow_up_sec" -> s.followUpSec
                "idle_timeout_sec" -> s.idleTimeoutSec
                "proactive_min_interval" -> s.proactiveMinIntervalMin
                "proactive_daily_max" -> s.proactiveDailyMax
                "search_model" -> s.searchModel
                "semantic_memory_model" -> s.semanticMemoryModel
                else -> spec.default
            }
        }
        Scope.SPEAKER -> {
            val e = EngineHolder.voice?.speakerEngine()
            when (spec.key) {
                "speaker_threshold" -> e?.threshold ?: prefs(ctx).getFloat(spec.key, (spec.default as Number).toFloat())
                "speaker_margin" -> e?.margin ?: prefs(ctx).getFloat(spec.key, (spec.default as Number).toFloat())
                "speaker_autolearn_enabled" -> if (prefs(ctx).getBoolean(spec.key, (spec.default as Number).toDouble() > 0.5)) 1 else 0
                "speaker_bootstrap_enabled" -> if (prefs(ctx).getBoolean(spec.key, (spec.default as Number).toDouble() > 0.5)) 1 else 0
                "speaker_keep_samples" -> if (prefs(ctx).getBoolean(spec.key, (spec.default as Number).toDouble() > 0.5)) 1 else 0
                else -> e?.minSpeechMs ?: prefs(ctx).getLong(spec.key, (spec.default as Number).toLong())
            }
        }
        Scope.AUDIO -> when (spec.key) {
            "output_gain" -> EngineHolder.voice?.outputGainNow()
                ?: prefs(ctx).getFloat(spec.key, (spec.default as Number).toFloat())
            "input_soft_agc" -> if (prefs(ctx).getBoolean(spec.key, (spec.default as Number).toDouble() > 0.5)) 1 else 0
            "input_agc_mode" -> prefs(ctx).getString(spec.key, spec.default as String) ?: spec.default
            "voice_wake_hint_enabled", "voice_prompt_minimal", "voice_prompt_fixed" ->
                if (prefs(ctx).getBoolean(spec.key, (spec.default as Number).toDouble() > 0.5)) 1 else 0
            else -> prefs(ctx).getFloat(spec.key, (spec.default as Number).toFloat())
        }
    }

    fun list(ctx: Context): String {
        val arr = JSONArray()
        for (s in SPECS) {
            arr.put(
                JSONObject()
                    .put("key", s.key)
                    .put("value", effective(ctx, s))
                    .put("default", s.default)
                    .put("min", s.min)
                    .put("max", s.max)
                    .put("scope", s.scope.name.lowercase())
                    .put("desc", s.desc),
            )
        }
        return JSONObject().put("ok", true).put("count", SPECS.size).put("items", arr).toString()
    }

    fun get(ctx: Context, key: String): String {
        val spec = SPECS.firstOrNull { it.key == key }
            ?: return JSONObject().put("ok", false).put("error", "unknown_key").put("key", key).toString()
        return JSONObject().put("ok", true).put("key", key).put("value", effective(ctx, spec)).toString()
    }

    fun exportJson(ctx: Context): String {
        val obj = JSONObject()
        for (s in SPECS) obj.put(s.key, effective(ctx, s))
        return JSONObject().put("ok", true).put("version", 1).put("config", obj).toString()
    }

    // ---------------- 修改 ----------------

    fun set(ctx: Context, key: String, raw: String): String {
        val spec = SPECS.firstOrNull { it.key == key }
            ?: return JSONObject().put("ok", false).put("error", "unknown_key").put("key", key).toString()
        val parsed: Any = when (spec.type) {
            "float" -> raw.trim().toFloatOrNull()
                ?: return JSONObject().put("ok", false).put("error", "bad_number").put("key", key).toString()
            "int" -> raw.trim().toIntOrNull()
                ?: return JSONObject().put("ok", false).put("error", "bad_number").put("key", key).toString()
            "bool" -> when (raw.trim().lowercase()) {
                "1", "true", "on", "开" -> true
                "0", "false", "off", "关" -> false
                else -> return JSONObject().put("ok", false).put("error", "bad_bool").put("key", key).toString()
            }
            else -> raw.trim()
        }
        if (key == "input_agc_mode" && parsed !in listOf("legacy_safe", "asymmetric", "asymmetric_soft", "bypass")) {
            return JSONObject().put("ok", false).put("error", "unsupported_agc_mode").toString()
        }
        if (spec.type != "string" && spec.type != "bool") {
            val v = (parsed as Number).toDouble()
            if (v < spec.min || v > spec.max) {
                return JSONObject().put("ok", false).put("error", "out_of_range")
                    .put("min", spec.min).put("max", spec.max).put("value", v).toString()
            }
        }
        return try {
            apply(ctx, spec, parsed)
            JSONObject().put("ok", true).put("key", key).put("value", effective(ctx, spec))
                .put("scope", spec.scope.name.lowercase())
                .put("note", noteFor(spec.scope)).toString()
        } catch (e: Exception) {
            Log.w(TAG, "DEVCONFIG_SET_FAIL $key ${e.javaClass.simpleName}")
            JSONObject().put("ok", false).put("error", "apply_failed").put("key", key).toString()
        }
    }

    fun reset(ctx: Context, target: String): String {
        if (target.isBlank() || target == "all") {
            prefs(ctx).edit().clear().apply()
            for (s in SPECS) apply(ctx, s, s.default)
            return JSONObject().put("ok", true).put("reset", "all").toString()
        }
        val spec = SPECS.firstOrNull { it.key == target }
            ?: return JSONObject().put("ok", false).put("error", "unknown_key").put("key", target).toString()
        prefs(ctx).edit().remove(spec.key).apply()
        apply(ctx, spec, spec.default)
        return JSONObject().put("ok", true).put("reset", target).put("value", effective(ctx, spec)).toString()
    }

    fun importJson(ctx: Context, json: String): String {
        val obj = try {
            JSONObject(json)
        } catch (e: Exception) {
            return JSONObject().put("ok", false).put("error", "bad_json").toString()
        }
        val applied = JSONArray()
        val errors = JSONArray()
        for (s in SPECS) {
            if (!obj.has(s.key)) continue
            val raw = obj.opt(s.key)?.toString() ?: continue
            val r = JSONObject(set(ctx, s.key, raw))
            if (r.optBoolean("ok")) applied.put(s.key) else errors.put(JSONObject().put("key", s.key).put("error", r.optString("error")))
        }
        return JSONObject().put("ok", errors.length() == 0).put("applied", applied).put("errors", errors).toString()
    }

    private fun noteFor(scope: Scope): String = when (scope) {
        Scope.SPEAKER -> "下一轮识别立即生效"
        Scope.AUDIO -> "下一帧播放立即生效"
        Scope.VOICE, Scope.PERSONA -> "打断/门限类参数即时生效，会话结构参数下一次会话生效"
        Scope.AI -> "下一次调用生效"
    }

    private fun apply(ctx: Context, spec: Spec, value: Any) {
        when (spec.scope) {
            Scope.SPEAKER -> {
                when (spec.key) {
                    "speaker_threshold" -> prefs(ctx).edit().putFloat(spec.key, (value as Number).toFloat()).apply()
                    "speaker_margin" -> prefs(ctx).edit().putFloat(spec.key, (value as Number).toFloat()).apply()
                    "speaker_autolearn_enabled", "speaker_bootstrap_enabled", "speaker_keep_samples" ->
                        prefs(ctx).edit().putBoolean(
                            spec.key,
                            value == true || (value is Number && value.toDouble() > 0.5),
                        ).apply()
                    else -> prefs(ctx).edit().putLong(spec.key, (value as Number).toLong()).apply()
                }
                EngineHolder.voice?.speakerEngine()?.reloadTuning()
            }
            Scope.AUDIO -> when (spec.key) {
                "output_gain" -> {
                    val g = (value as Number).toFloat()
                    prefs(ctx).edit().putFloat(spec.key, g).apply()
                    EngineHolder.voice?.setOutputGainNow(g)
                }
                "input_soft_agc" -> prefs(ctx).edit().putBoolean(
                    spec.key,
                    value == true || (value is Number && value.toDouble() > 0.5),
                ).apply()
                "input_agc_mode" -> prefs(ctx).edit().putString(spec.key, value.toString()).apply()
                "voice_wake_hint_enabled", "voice_prompt_minimal", "voice_prompt_fixed" -> prefs(ctx).edit().putBoolean(
                    spec.key,
                    value == true || (value is Number && value.toDouble() > 0.5),
                ).apply()
                else -> prefs(ctx).edit().putFloat(spec.key, (value as Number).toFloat()).apply()
            }
            Scope.VOICE, Scope.PERSONA, Scope.AI -> {
                val store = VoiceStore(ctx)
                val s = store.load()
                when (spec.key) {
                    "desktop_vad_threshold" -> s.desktopVadThreshold = (value as Number).toFloat()
                    "desktop_confirm_ms" -> s.desktopConfirmMs = (value as Number).toInt()
                    "vad_silence_ms" -> s.vadSilenceMs = (value as Number).toInt()
                    "barge_in_threshold" -> s.bargeInThreshold = (value as Number).toFloat()
                    "barge_in_confirm_ms" -> s.bargeInConfirmMs = (value as Number).toInt()
                    "barge_in_echo_margin" -> s.bargeInEchoMargin = (value as Number).toFloat()
                    "follow_up_sec" -> s.followUpSec = (value as Number).toInt()
                    "idle_timeout_sec" -> s.idleTimeoutSec = (value as Number).toInt()
                    "proactive_min_interval" -> s.proactiveMinIntervalMin = (value as Number).toInt()
                    "proactive_daily_max" -> s.proactiveDailyMax = (value as Number).toInt()
                    "search_model" -> s.searchModel = value.toString()
                    "semantic_memory_model" -> s.semanticMemoryModel = value.toString()
                }
                store.save(s)
                EngineHolder.voice?.reapplyRuntimeTuning()
            }
        }
    }

    /** 调试命令入口：devconfig list|get|set|reset|export|import。 */
    fun handle(ctx: Context, arg: String): String {
        val t = arg.trim()
        return when {
            t.isBlank() || t == "list" -> list(ctx)
            t.startsWith("get ") -> get(ctx, t.removePrefix("get ").trim())
            t.startsWith("set ") -> {
                val rest = t.removePrefix("set ").trim()
                val key = rest.substringBefore(' ').trim()
                val value = rest.substringAfter(' ', "").trim()
                if (key.isBlank() || value.isBlank()) {
                    JSONObject().put("ok", false).put("error", "usage").put("hint", "devconfig set <key> <value>").toString()
                } else {
                    set(ctx, key, value)
                }
            }
            t.startsWith("reset") -> reset(ctx, t.removePrefix("reset").trim())
            t.startsWith("export") -> exportJson(ctx)
            t.startsWith("import ") -> importJson(ctx, t.removePrefix("import ").trim())
            else -> JSONObject().put("ok", false).put("error", "unknown_devconfig_cmd").toString()
        }
    }
}
