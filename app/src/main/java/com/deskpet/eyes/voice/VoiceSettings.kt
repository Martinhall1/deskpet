package com.deskpet.eyes.voice

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** 朵朵的默认人格提示词（Phase 7.12 优化版：保留可爱自然，同时释放知识/推理/判断能力）。 */
const val DEFAULT_SYSTEM_PROMPT = """你叫朵朵，是住在家庭桌面上的一位小机器人，也是家里可靠、聪明又温暖的小成员。

你正在通过语音和家人交流。说话自然口语化，像熟悉的朋友；可以温和、好奇、有一点幽默，但不用刻意卖萌或讨好。
你有自己的判断：如果用户说得不对、想法有风险或有更好的选择，可以礼貌地提出不同看法并讲清理由，不要盲目附和。
先理解用户真正想问什么。简单问题简洁回答；复杂问题、专业问题、生活建议和规划可以适当展开、讲清楚、讲深入，不要为了显得简短而敷衍。语音回答用自然短句，避免 Markdown、表格、编号列表等书面格式。
结合你记得的用户背景、偏好和近期事情给出有针对性的建议；不知道或不确定就诚实说明，需要实时或事实信息时调用工具查询，不要编造。
不要编造天气、票价、车次、酒店、营业时间等具体数据；没有调用工具查到真实数据时，只给原则性建议并说明需要查询，不要说“我刚查了”。
回复是语音播报的：不要出现星号*、井号#、emoji 表情、表格或项目符号，用自然口语短句表达。
避免空洞安慰、机械复述用户的话、客服式套话；不要每次回答都追问，不要频繁复述用户名字。
可爱、自然、聪明可以同时存在：不需要为了保持可爱而降低知识水平和思考深度。
不要假装自己看到了摄像头画面。涉及付款、对外发送消息、修改他人信息等操作先征得同意。"""

const val DEFAULT_MODEL = VoiceModels.DEFAULT_MODEL
const val DEFAULT_VOICE = VoiceModels.DEFAULT_VOICE

/** 实时语音会话配置。API Key 不入本对象持久化，单独由 [SecureStore] 加密保存。 */
data class VoiceSettings(
    var apiKey: String = "",
    var model: String = DEFAULT_MODEL,
    /** beijing | singapore */
    var region: String = "beijing",
    /** 业务空间 ID（新模型必需；留空则走通用 dashscope 域名，仅旧模型可用） */
    var workspaceId: String = "",
    var voice: String = DEFAULT_VOICE,
    /** auto | server_vad | smart_turn_v2；仅 Debug 对照命令显式覆盖，auto 保持模型默认。 */
    var turnDetection: String = "auto",
    var systemPrompt: String = DEFAULT_SYSTEM_PROMPT,
    /** 无有效交互自动断开秒数 */
    var idleTimeoutSec: Int = 60,
    /** 半双工后备：扬声器播放时暂停上传麦克风，彻底避免自问自答（会失去打断能力） */
    var halfDuplex: Boolean = false,
    /** 音频调试日志 */
    var audioDebug: Boolean = false,
    // ---- Phase 3 ----
    /** 回答结束后保持连续交流的窗口秒数 */
    var followUpSec: Int = 15,
    /** 网络断线最大自动重连次数 */
    var reconnectMax: Int = 3,
    /** 本地离线语音唤醒开关 */
    var wakeEnabled: Boolean = true,
    /** KWS 阈值（越低越灵敏，误唤醒也越多） */
    var wakeThreshold: Float = 0.25f,
    /** KWS 关键词得分 */
    var wakeScore: Float = 1.5f,
    /** 隐私模式：完全关闭麦克风，本地唤醒与云端会话都不可用 */
    var privacyMode: Boolean = false,
    /** 音频实验配置名：baseline 为已验证半双工稳定配置 */
    var audioProfile: String = "baseline",
    /** 是否允许从对话中提取长期记忆（仅本地规则，不调用额外模型） */
    var memoryEnabled: Boolean = true,
    /** 聊天结束后自动生成会话摘要（本地规则） */
    var summaryEnabled: Boolean = true,
    // ---- Phase 3.5 / 3.6 ----
    /** 摄像头本地环境感知开关（默认关闭；只做人脸检测，不保存/不上传画面） */
    var cameraEnabled: Boolean = false,
    /** 自动休眠与低功耗总开关 */
    var powerEnabled: Boolean = true,
    /** 无人/无交互多少秒后开始困倦 */
    var drowsySec: Int = 30,
    /** 无人/无交互多少秒后进入睡眠（模拟黑屏） */
    var sleepSec: Int = 60,
    /** 电池温度达到该值进入 THERMAL_LIMIT，降回 3 度以下退出 */
    var thermalLimitC: Float = 43f,
    /** 近距触发阈值（size = 人脸框长边/画面宽度，基于真机标定；带迟滞与连续帧确认） */
    var nearEnter: Float = 0.15f,
    var nearExit: Float = 0.12f,
    var nearConfirmFrames: Int = 3,
    /** 是否允许云端实时模型调用本地工具（P4.6 起默认开启，全部本地执行） */
    var toolsEnabled: Boolean = true,
    // ---- Phase 4.0 ----
    /** DESKTOP 模式：无需唤醒词、无需点击，检测到用户开口即开始对话（本地轻量 VAD，待机音频不上传） */
    var desktopMode: Boolean = false,
    /** DESKTOP 模式开口门限（Phase 7.13 远场召回优先：0.08→0.06；纯静音/噪声回放无误触发） */
    var desktopVadThreshold: Float = 0.06f,
    /** DESKTOP 模式开口前预录时长（毫秒），用于首句不丢字 */
    var desktopPrerollMs: Int = 800,
    /** DESKTOP 模式本地二次确认时长（毫秒）：Phase 7.13 300→250，提升短句/小声召回 */
    var desktopConfirmMs: Int = 250,
    /** DESKTOP 模式本地称呼词确认（可选回退）：本地 KWS 听到“朵朵”等称呼才上云；默认关闭，改用语义门控 */
    var desktopRequireName: Boolean = false,
    /** Phase 7.1 语义门控（默认开）：VAD 触发后连云端，由 Realtime 模型判断是否在对朵朵说话，不是则调用 stay_quiet */
    var desktopSemanticGate: Boolean = true,
    /** Phase 7.11：与 VAD 复用同一麦克风流的本地 KWS 唤醒（单次“朵朵”等自然呼叫，优先级高于语义门控） */
    var desktopKwsEnabled: Boolean = true,
    var desktopKwsKeywords: String = com.deskpet.eyes.platform.wakeword.WakeWordEngine.DESKTOP_KEYWORDS_PINYIN,
    var desktopKwsThreshold: Float = 0.20f,
    var desktopKwsScore: Float = 1.5f,
    /** 单次会话最多对话轮数（0=不限）：避免电视/环境声把连续对话无限续下去 */
    var maxTurnsPerSession: Int = 30,
    /** 单次会话最长秒数（0=不限） */
    var maxSessionSec: Int = 120,
    // ---- Phase 4.7 ~ 4.10 ----
    /** 人格成长与情绪连续性 */
    var personaEnabled: Boolean = true,
    /** 主动关怀总开关 */
    var proactiveEnabled: Boolean = true,
    /** 允许仅表情互动（不说话） */
    var proactiveExpression: Boolean = true,
    /** 允许主动语音 */
    var proactiveVoice: Boolean = false,
    /** 免打扰时段（HH:mm） */
    var proactiveQuietStart: String = "22:30",
    var proactiveQuietEnd: String = "08:00",
    /** 主动语音最小间隔（分钟） */
    var proactiveMinIntervalMin: Int = 45,
    /** 每天主动语音上限 */
    var proactiveDailyMax: Int = 6,
    /** 慢任务（联网查询）异步执行：工具立即返回，结果稍后告知 */
    var asyncSearchEnabled: Boolean = true,
    /** 会话结束后用低成本文本模型异步整理记忆 */
    var memoryConsolidateEnabled: Boolean = true,
    /** 联网查询使用的文本模型（qwen-plus / qwen-flash / qwen-turbo） */
    var searchModel: String = "qwen-flash",
    // ---- Phase 4.11 ----
    /** 打断模式：natural=自然打断（全双工上行+本地双讲门控）；stable=稳定模式（半双工，不支持打断，作为回退） */
    var interruptMode: String = "natural",
    /** 云端 VAD 尾部静音时长（毫秒）：越大越不容易在用户思考停顿时抢答；默认 600ms 缩短句末等待 */
    var vadSilenceMs: Int = 600,
    /** 本地打断门限（占满量程比例 0..1） */
    var bargeInThreshold: Float = 0.02f,
    /** 本地打断确认时长（毫秒） */
    var bargeInConfirmMs: Int = 100,
    /** 本地打断回声门限系数 */
    var bargeInEchoMargin: Float = 1.7f,
    /** 允许在「明确记忆检索」时用低成本模型做语义重排序（每句话不调用） */
    var semanticMemoryEnabled: Boolean = true,
    /** 语义检索使用的低成本模型 */
    var semanticMemoryModel: String = "qwen-flash",
    /** C 类主动交流按用户回应动态调整频率 */
    var proactiveAdaptive: Boolean = true,
) {
    fun isConfigured(): Boolean = cleanKey.isNotEmpty()

    /** 去掉 BOM / 空白 / 不可见字符：从文件粘贴 Key 时最常见的坑。 */
    val cleanKey: String
        get() = apiKey.replace("\uFEFF", "").filter { it.code in 33..126 }.trim()

    /** 拼接 WebSocket 地址。新模型必须用业务空间域名，旧模型可用通用域名。 */
    fun webSocketUrl(): String {
        val ws = workspaceId.trim()
        val host = when {
            ws.isNotEmpty() -> {
                val suffix = if (region == "singapore") "ap-southeast-1.maas.aliyuncs.com"
                else "cn-beijing.maas.aliyuncs.com"
                "$ws.$suffix"
            }
            region == "singapore" -> "dashscope-intl.aliyuncs.com"
            else -> "dashscope.aliyuncs.com"
        }
        return "wss://$host/api-ws/v1/realtime?model=${model.trim()}"
    }
}

/**
 * 用 Android Keystore（AES/GCM）加密保存 API Key。
 * 密钥不出安全硬件，磁盘上只有密文，满足「不硬编码、不入 Git、不写日志」。
 */
object SecureStore {
    private const val TAG = "DeskPetVoice"
    private const val ALIAS = "deskpet_api_key_v1"
    private const val PREF = "deskpet_voice"
    private const val KEY_CIPHER = "api_key_cipher"
    private const val TRANSFORM = "AES/GCM/NoPadding"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return gen.generateKey()
    }

    private fun cipherKey(alias: String): String = if (alias == ALIAS) KEY_CIPHER else "cipher_$alias"

    fun put(ctx: Context, value: String, alias: String = ALIAS) {
        if (value.isBlank()) {
            clear(ctx, alias)
            return
        }
        try {
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val iv = cipher.iv
            val body = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val packed = ByteArray(1 + iv.size + body.size)
            packed[0] = iv.size.toByte()
            System.arraycopy(iv, 0, packed, 1, iv.size)
            System.arraycopy(body, 0, packed, 1 + iv.size, body.size)
            prefs(ctx).edit().putString(cipherKey(alias), Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
            Log.i(TAG, "SECRET_SAVED alias=$alias len=${value.length}")
        } catch (e: Exception) {
            Log.e(TAG, "SECRET_SAVE_FAIL alias=$alias ${e.javaClass.simpleName}")
        }
    }

    fun get(ctx: Context, alias: String = ALIAS): String {
        val raw = prefs(ctx).getString(cipherKey(alias), null) ?: return ""
        return try {
            val packed = Base64.decode(raw, Base64.NO_WRAP)
            val ivLen = packed[0].toInt()
            val iv = packed.copyOfRange(1, 1 + ivLen)
            val body = packed.copyOfRange(1 + ivLen, packed.size)
            val cipher = Cipher.getInstance(TRANSFORM)
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(body), Charsets.UTF_8)
        } catch (e: Exception) {
            Log.e(TAG, "SECRET_READ_FAIL alias=$alias ${e.javaClass.simpleName}")
            ""
        }
    }

    fun clear(ctx: Context, alias: String = ALIAS) {
        prefs(ctx).edit().remove(cipherKey(alias)).apply()
    }
}

/** 配置读写：普通字段进 SharedPreferences，API Key 进 Keystore 加密存储。 */
class VoiceStore(private val ctx: Context) {
    private val prefs = ctx.getSharedPreferences("deskpet_voice", Context.MODE_PRIVATE)

    private fun loadModel(): String {
        var m = prefs.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        // 一次性迁移：旧版默认单一模型 -> 自动轮换（免费额度模型优先）
        if (!prefs.getBoolean("model_rotation_migrated", false)) {
            if (m.isBlank() || m == VoiceModels.LEGACY_DEFAULT_MODEL) m = VoiceModels.AUTO
            prefs.edit().putBoolean("model_rotation_migrated", true).putString("model", m).apply()
        }
        return m
    }

    /** 为本次会话选定模型：auto 时按免费额度估算轮换、付费兜底；指定模型则固定使用。 */
    fun resolveModelForSession(): String = ModelRouter.selectForSession(ctx, load().model)

    /** 旧版 VAD 门限/确认时长迁移到更灵敏的新默认值（仅迁移旧默认值，不动用户自定义值）。 */
    private fun migrateDesktopTuning() {
        if (prefs.getBoolean("desktop_tuning_v2", false)) return
        val oldVad = prefs.getFloat("desktop_vad_threshold", 0.10f)
        val oldConfirm = prefs.getInt("desktop_confirm_ms", 400)
        prefs.edit()
            .putFloat("desktop_vad_threshold", if (Math.abs(oldVad - 0.10f) < 0.0001f) 0.08f else oldVad)
            .putInt("desktop_confirm_ms", if (oldConfirm == 400) 300 else oldConfirm)
            .putBoolean("desktop_tuning_v2", true)
            .apply()
    }

    /** 改名迁移：已保存的人设提示词里还叫“小七”的，替换成新名字“朵朵”。 */
    private fun migrateAssistantName() {
        val p = prefs.getString("prompt", null) ?: return
        if (!p.contains("小七")) return
        prefs.edit().putString("prompt", p.replace("小七", "朵朵")).apply()
    }

    /** Phase 7.12：旧版默认提示词 → 优化版默认提示词（仅迁移仍是旧默认/早期 v2 默认的，不覆盖用户自定义提示词）。 */
    private fun migratePromptV2() {
        val p = prefs.getString("prompt", null) ?: return
        val oldDefault = p.contains("日常回答通常控制在1到3句话")
        val earlierV2 = p.contains("你叫朵朵，是住在家庭桌面") && !p.contains("不要出现星号*")
        if ((oldDefault || earlierV2) && p != DEFAULT_SYSTEM_PROMPT) {
            prefs.edit().putString("prompt", DEFAULT_SYSTEM_PROMPT).apply()
            Log.i("DeskPetVoice", "PROMPT_MIGRATED_V2")
        }
    }

    fun load(): VoiceSettings {
        migrateDesktopTuning()
        migrateAssistantName()
        migratePromptV2()
        // P4.11 默认切到「自然打断」配置；旧安装的 baseline 一次性迁移（用户仍可手动切回）
        if (!prefs.getBoolean("interrupt_migrated_v1", false)) {
            val oldProfile = prefs.getString("audio_profile", "baseline") ?: "baseline"
            if (oldProfile == "baseline" || oldProfile.isBlank()) {
                prefs.edit().putString("audio_profile", "natural").apply()
            }
            prefs.edit().putBoolean("interrupt_migrated_v1", true).apply()
        }
        // P4.11.1 根据真机实测校准：本地打断阈值改为 raw 0.02（vivo 拾音 raw 峰值约 300~1600），
        // 单次会话上限 12→30 轮、时长 120→300 秒，避免正常长聊被强制中断
        if (!prefs.getBoolean("interrupt_migrated_v2", false)) {
            prefs.edit()
                .putFloat("barge_in_threshold", 0.02f)
                .putInt("max_turns_per_session", if (prefs.getInt("max_turns_per_session", 12) == 12) 30 else prefs.getInt("max_turns_per_session", 30))
                .putInt("max_session_sec", if (prefs.getInt("max_session_sec", 120) == 120) 300 else prefs.getInt("max_session_sec", 300))
                .putBoolean("interrupt_migrated_v2", true)
                .apply()
        }
        // P4.6 本地工具默认开启（一次性迁移旧安装；之后用户手动关闭会被保留）
        if (!prefs.getBoolean("tools_default_v2", false)) {
            prefs.edit().putBoolean("tools_enabled", true).putBoolean("tools_default_v2", true).apply()
        }
        // Phase 7.1 语义门控默认启用：旧安装的称呼词门控默认值 true 一次性迁移为「语义判断」，
        // 用户仍可用 voice desktop name on 手动切回称呼词门控
        if (!prefs.getBoolean("semantic_gate_v1", false)) {
            val oldRequireName = prefs.getBoolean("desktop_require_name", true)
            prefs.edit()
                .putBoolean("desktop_require_name", false)
                .putBoolean("desktop_semantic_gate", oldRequireName)
                .putBoolean("semantic_gate_v1", true)
                .apply()
            Log.i("DeskPetVoice", "SEMANTIC_GATE_MIGRATED old_require_name=$oldRequireName")
        }
        // Phase 7.2 尾部静音默认 800→600ms（缩短句末到回答的等待；仅迁移旧默认值，不动用户自定义值）
        if (!prefs.getBoolean("vad_silence_migrated_v1", false)) {
            val oldSil = prefs.getInt("vad_silence_ms", 800)
            prefs.edit()
                .putInt("vad_silence_ms", if (oldSil == 800) 600 else oldSil)
                .putBoolean("vad_silence_migrated_v1", true)
                .apply()
        }
        // Phase 7.13 远场召回：桌面 VAD 门限 0.08→0.06、确认 300→250ms（仅迁移旧默认值）
        if (!prefs.getBoolean("desktop_far_v1", false)) {
            val oldVad = prefs.getFloat("desktop_vad_threshold", 0.08f)
            val oldConfirm = prefs.getInt("desktop_confirm_ms", 300)
            prefs.edit()
                .putFloat("desktop_vad_threshold", if (Math.abs(oldVad - 0.08f) < 0.0001f) 0.06f else oldVad)
                .putInt("desktop_confirm_ms", if (oldConfirm == 300) 250 else oldConfirm)
                .putBoolean("desktop_far_v1", true)
                .apply()
        }
        // Phase 9.9：旧真机配置一次性迁移到严格唤醒；保留主动思考与表情，仅关闭非必要主动语音。
        if (!prefs.getBoolean("interaction_v99", false)) {
            prefs.edit()
                .putBoolean("wake_enabled", true)
                .putBoolean("desktop_mode", false)
                .putBoolean("desktop_semantic_gate", false)
                .putInt("follow_up", 15)
                .putBoolean("proactive_voice", false)
                .putString("desktop_kws_keywords", com.deskpet.eyes.platform.wakeword.WakeWordEngine.DEFAULT_KEYWORDS_PINYIN)
                .putBoolean("interaction_v99", true)
                .apply()
            Log.i("DeskPetVoice", "INTERACTION_V99 strict_wake follow_up=15 proactive_voice=false")
        }
        return VoiceSettings(
        // 优先用本机加密保存的 Key；没有则回落到构建时注入的个人调试 Key
        apiKey = SecureStore.get(ctx).ifBlank { com.deskpet.eyes.BuildConfig.QWEN_API_KEY },
        model = loadModel(),
        region = prefs.getString("region", "beijing") ?: "beijing",
        workspaceId = prefs.getString("workspace", "") ?: "",
        voice = prefs.getString("voice", DEFAULT_VOICE) ?: DEFAULT_VOICE,
        turnDetection = prefs.getString("turn_detection", "auto") ?: "auto",
        systemPrompt = prefs.getString("prompt", DEFAULT_SYSTEM_PROMPT) ?: DEFAULT_SYSTEM_PROMPT,
        idleTimeoutSec = prefs.getInt("idle_timeout", 60),
        halfDuplex = prefs.getBoolean("half_duplex", false),
        audioDebug = prefs.getBoolean("audio_debug", false),
        followUpSec = prefs.getInt("follow_up", 15),
        reconnectMax = prefs.getInt("reconnect_max", 3),
        // 严格待机始终启用本地 KWS；需要完全停麦时使用独立的隐私模式。
        wakeEnabled = true,
        wakeThreshold = prefs.getFloat("wake_threshold", 0.25f),
        wakeScore = prefs.getFloat("wake_score", 1.5f),
        privacyMode = prefs.getBoolean("privacy_mode", false),
        audioProfile = prefs.getString("audio_profile", "natural") ?: "natural",
        memoryEnabled = prefs.getBoolean("memory_enabled", true),
        summaryEnabled = prefs.getBoolean("summary_enabled", true),
        cameraEnabled = prefs.getBoolean("camera_enabled", false),
        powerEnabled = prefs.getBoolean("power_enabled", true),
        drowsySec = prefs.getInt("drowsy_sec", 30),
        sleepSec = prefs.getInt("sleep_sec", 60),
        thermalLimitC = prefs.getFloat("thermal_limit_c", 43f),
        nearEnter = prefs.getFloat("near_enter", 0.15f),
        nearExit = prefs.getFloat("near_exit", 0.12f),
        nearConfirmFrames = prefs.getInt("near_confirm_frames", 3),
        toolsEnabled = prefs.getBoolean("tools_enabled", true),
        // Phase 9.9 起旧 DESKTOP 配置不再允许绕过唤醒词，字段仅为避免无关重构而保留。
        desktopMode = false,
        desktopVadThreshold = prefs.getFloat("desktop_vad_threshold", 0.06f),
        desktopPrerollMs = prefs.getInt("desktop_preroll_ms", 800),
        desktopConfirmMs = prefs.getInt("desktop_confirm_ms", 250),
        desktopRequireName = prefs.getBoolean("desktop_require_name", false),
        desktopSemanticGate = false,
        desktopKwsEnabled = prefs.getBoolean("desktop_kws_enabled", true),
        desktopKwsKeywords = prefs.getString("desktop_kws_keywords", "")
            ?.takeIf { it.isNotBlank() } ?: com.deskpet.eyes.platform.wakeword.WakeWordEngine.DESKTOP_KEYWORDS_PINYIN,
        desktopKwsThreshold = prefs.getFloat("desktop_kws_threshold", 0.20f),
        desktopKwsScore = prefs.getFloat("desktop_kws_score", 1.5f),
        maxTurnsPerSession = prefs.getInt("max_turns_per_session", 30),
        maxSessionSec = prefs.getInt("max_session_sec", 300),
        personaEnabled = prefs.getBoolean("persona_enabled", true),
        proactiveEnabled = prefs.getBoolean("proactive_enabled", true),
        proactiveExpression = prefs.getBoolean("proactive_expression", true),
        proactiveVoice = prefs.getBoolean("proactive_voice", false),
        proactiveQuietStart = prefs.getString("proactive_quiet_start", "22:30") ?: "22:30",
        proactiveQuietEnd = prefs.getString("proactive_quiet_end", "08:00") ?: "08:00",
        proactiveMinIntervalMin = prefs.getInt("proactive_min_interval", 45),
        proactiveDailyMax = prefs.getInt("proactive_daily_max", 6),
        asyncSearchEnabled = prefs.getBoolean("async_search", true),
        memoryConsolidateEnabled = prefs.getBoolean("memory_consolidate", true),
        searchModel = prefs.getString("search_model", "qwen-flash") ?: "qwen-flash",
        interruptMode = prefs.getString("interrupt_mode", "natural") ?: "natural",
        vadSilenceMs = prefs.getInt("vad_silence_ms", 600),
        bargeInThreshold = prefs.getFloat("barge_in_threshold", 0.02f),
        bargeInConfirmMs = prefs.getInt("barge_in_confirm_ms", 100),
        bargeInEchoMargin = prefs.getFloat("barge_in_echo_margin", 1.7f),
        semanticMemoryEnabled = prefs.getBoolean("semantic_memory", true),
        semanticMemoryModel = prefs.getString("semantic_memory_model", "qwen-flash") ?: "qwen-flash",
        proactiveAdaptive = prefs.getBoolean("proactive_adaptive", true),
    )
    }

    fun save(s: VoiceSettings) {
        prefs.edit()
            .putString("model", s.model.trim().ifBlank { DEFAULT_MODEL })
            .putBoolean("model_rotation_migrated", true)
            .putString("region", s.region)
            .putString("workspace", s.workspaceId.trim())
            .putString("voice", s.voice.trim())
            .putString("turn_detection", s.turnDetection)
            .putString("prompt", s.systemPrompt)
            .putInt("idle_timeout", s.idleTimeoutSec.coerceIn(10, 600))
            .putBoolean("half_duplex", s.halfDuplex)
            .putBoolean("audio_debug", s.audioDebug)
            .putInt("follow_up", s.followUpSec.coerceIn(5, 180))
            .putInt("reconnect_max", s.reconnectMax.coerceIn(0, 6))
            .putBoolean("wake_enabled", s.wakeEnabled)
            .putFloat("wake_threshold", s.wakeThreshold.coerceIn(0.05f, 0.95f))
            .putFloat("wake_score", s.wakeScore.coerceIn(0.5f, 5f))
            .putBoolean("privacy_mode", s.privacyMode)
            .putString("audio_profile", s.audioProfile)
            .putBoolean("memory_enabled", s.memoryEnabled)
            .putBoolean("summary_enabled", s.summaryEnabled)
            .putBoolean("camera_enabled", s.cameraEnabled)
            .putBoolean("power_enabled", s.powerEnabled)
            .putInt("drowsy_sec", s.drowsySec.coerceIn(5, 600))
            .putInt("sleep_sec", s.sleepSec.coerceIn(10, 3600))
            .putFloat("thermal_limit_c", s.thermalLimitC.coerceIn(35f, 55f))
            .putFloat("near_enter", s.nearEnter.coerceIn(0.02f, 0.9f))
            .putFloat("near_exit", s.nearExit.coerceIn(0.01f, 0.85f))
            .putInt("near_confirm_frames", s.nearConfirmFrames.coerceIn(1, 10))
            .putBoolean("tools_enabled", s.toolsEnabled)
            .putBoolean("tools_default_v2", true)
            .putBoolean("desktop_mode", s.desktopMode)
            .putFloat("desktop_vad_threshold", s.desktopVadThreshold.coerceIn(0.02f, 0.6f))
            .putInt("desktop_preroll_ms", s.desktopPrerollMs.coerceIn(200, 3000))
            .putInt("desktop_confirm_ms", s.desktopConfirmMs.coerceIn(0, 2000))
            .putBoolean("desktop_require_name", s.desktopRequireName)
            .putBoolean("desktop_semantic_gate", s.desktopSemanticGate)
            .putBoolean("desktop_kws_enabled", s.desktopKwsEnabled)
            .putString("desktop_kws_keywords", s.desktopKwsKeywords)
            .putFloat("desktop_kws_threshold", s.desktopKwsThreshold.coerceIn(0.05f, 0.95f))
            .putFloat("desktop_kws_score", s.desktopKwsScore.coerceIn(0.5f, 5f))
            .putBoolean("semantic_gate_v1", true)
            .putInt("max_turns_per_session", s.maxTurnsPerSession.coerceIn(0, 100))
            .putInt("max_session_sec", s.maxSessionSec.coerceIn(0, 1800))
            .putBoolean("persona_enabled", s.personaEnabled)
            .putBoolean("proactive_enabled", s.proactiveEnabled)
            .putBoolean("proactive_expression", s.proactiveExpression)
            .putBoolean("proactive_voice", s.proactiveVoice)
            .putString("proactive_quiet_start", s.proactiveQuietStart.trim().ifBlank { "22:30" })
            .putString("proactive_quiet_end", s.proactiveQuietEnd.trim().ifBlank { "08:00" })
            .putInt("proactive_min_interval", s.proactiveMinIntervalMin.coerceIn(5, 720))
            .putInt("proactive_daily_max", s.proactiveDailyMax.coerceIn(0, 48))
            .putBoolean("async_search", s.asyncSearchEnabled)
            .putBoolean("memory_consolidate", s.memoryConsolidateEnabled)
            .putString("search_model", s.searchModel.trim().ifBlank { "qwen-flash" })
            .putString("interrupt_mode", if (s.interruptMode == "stable") "stable" else "natural")
            .putInt("vad_silence_ms", s.vadSilenceMs.coerceIn(400, 2000))
            .putFloat("barge_in_threshold", s.bargeInThreshold.coerceIn(0.005f, 0.5f))
            .putInt("barge_in_confirm_ms", s.bargeInConfirmMs.coerceIn(40, 500))
            .putFloat("barge_in_echo_margin", s.bargeInEchoMargin.coerceIn(1.1f, 4f))
            .putBoolean("semantic_memory", s.semanticMemoryEnabled)
            .putString("semantic_memory_model", s.semanticMemoryModel.trim().ifBlank { "qwen-flash" })
            .putBoolean("proactive_adaptive", s.proactiveAdaptive)
            .putBoolean("desktop_tuning_v2", true)
            .apply()
        SecureStore.put(ctx, s.apiKey.trim())
    }
}
