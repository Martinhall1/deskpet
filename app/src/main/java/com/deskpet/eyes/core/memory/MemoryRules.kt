package com.deskpet.eyes.core.memory

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.BuildConfig
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.domain.DEFAULT_USER_ID
import com.deskpet.eyes.core.domain.Memory
import com.deskpet.eyes.core.domain.MemoryScope
import com.deskpet.eyes.core.domain.MemoryStatus
import com.deskpet.eyes.core.domain.MemoryType
import com.deskpet.eyes.core.device.DeviceIdentity
import com.deskpet.eyes.core.event.EventBus
import com.deskpet.eyes.voice.SecureStore
import com.deskpet.eyes.voice.VoiceStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** 从用户话语中抽取出的候选记忆事实。 */
data class ExtractedFact(
    val type: MemoryType,
    val content: String,
    val keywords: String = "",
    val importance: Float = 0.6f,
    val profileKey: String? = null,
    val profileValue: String? = null,
    /** 用户明确纠正偏好（"其实我现在更喜欢…"）时替换旧偏好。 */
    val replaceOldPreference: Boolean = false,
    /** P4.7 有效期（毫秒，0 表示长期）：临时状态不写入长期事实。 */
    val ttlMs: Long = 0L,
)

data class ExtractionResult(
    val facts: List<ExtractedFact> = emptyList(),
    val forgetQueries: List<String> = emptyList(),
    val correction: Boolean = false,
    val rejectedSensitive: Boolean = false,
)

/**
 * 确定性本地规则抽取：覆盖「我叫… / 以后叫我… / 我喜欢… / 我不喜欢… /
 * 我正在做… / 帮我记住… / 请忘掉… / 刚才说错了」等明确表达。
 * 不调用任何外部模型，不产生费用。
 */
object MemoryRules {

    private val NAME = Regex("^(?:我叫|我的名字是|我名字叫|用户的名字是|用户名字是|用户名字叫|用户叫)\\s*([\\u4e00-\\u9fa5A-Za-z0-9·]{1,12})")
    private val CALL_ME = Regex("(?:以后|今后)?(?:叫我|用户希望被称呼为|用户称呼是)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,12})")
    private val DISLIKE = Regex("^(?:其实|不过|嗯)?[，,\\s]*(?:用户)?我?(?:现在|目前)?(?:不太喜欢|不喜欢|不爱|讨厌)\\s*(.+)")
    private val LIKE = Regex("^(?:其实|不过|嗯)?[，,\\s]*(?:用户)?我?(?:现在|目前|如今)?(?:更|最|很|比较|特别|超|挺|也)?喜欢\\s*(.+)")
    private val LIKE_INNER = Regex("^(?:用户)?(?:我)?(?:现在|目前)?(?:更|最|很|比较|特别|超|挺|也)?(?:不喜欢|不太喜欢|不爱|讨厌|喜欢)\\s*(.+)")
    private val DOING = Regex("^我(?:正在|在)做\\s*(.+)")
    private val REMEMBER = Regex("^(?:请|你)?(?:帮我)?(?:记住|记得)\\s*(.+)")
    private val FORGET = Regex("^(?:请|你)?(?:帮我)?(?:忘掉|忘记|别记|不要记|删除记忆)\\s*(.+)")
    private val SENSITIVE = Regex("(密码|验证码|银行卡|信用卡|身份证|api\\s*key|apikey|密钥|口令|支付密码)", RegexOption.IGNORE_CASE)

    /** 数据保护：包含敏感凭据的内容不进入任何记忆链路。 */
    fun containsSensitive(text: String): Boolean = SENSITIVE.containsMatchIn(text)

    private val CORRECTION_CUE = Regex("(其实|现在|目前|如今|更喜欢|改成|换成|改为|不喜欢了|变了)")

    // ---- P4.7 新类型：人物关系 / 物品位置 / 经历 / 项目进展 / 临时状态 / 习惯 / 计划 ----
    private val KIN = "妈妈|妈|爸爸|爸|老婆|老公|妻子|丈夫|女朋友|男友|男朋友|女友|儿子|女儿|弟弟|妹妹|哥哥|姐姐|爷爷|奶奶|姥姥|姥爷|同事|老板|领导|室友|闺蜜"
    private val RELATION_NAME = Regex("(?:我|用户)(?:的)?($KIN)(?:叫|名叫|是|名字叫)\\s*([\\u4e00-\\u9fa5A-Za-z0-9·]{1,10})")
    private val PET_NAME = Regex("(?:我|用户)(?:养的|家的)?(猫|狗|仓鼠|兔子|鹦鹉)(?:叫|名叫|是)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})")
    private val ITEM = "钥匙|钱包|充电器|充电线|快递|身份证|眼镜|耳机|药|雨伞|伞|护照|遥控器|电池|工具|发票|门禁卡|银行卡|硬盘|U盘"
    private val LOC_VERB = Regex("(?:我的|用户的)?($ITEM)(?:放|搁|收|藏)(?:在|到)?\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,12})")
    private val LOC_IN = Regex("(?:我的|用户的)?($ITEM)(?:放|搁|收)?在\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,12})")
    private val PROGRESS = Regex("(?:我的|用户的)?(项目|工作|作业|论文|方案|系统|代码|需求|设计|产品)(?:已经|刚|终于|差不多)?(完成了|做完了|搞定了|上线了|卡住了|遇到问题|延期了|有进展)")
    private val EVENT = Regex("^我(?:昨天|今天|前天|上周|周末|刚刚|刚才|晚上|早上|下午)?(?:去|参加了|见了|吃了|看了|买了|玩了|开了)(.{2,40})")
    private val TEMP = Regex("^(?:我)?(在开会|在忙|在开车|在吃饭|在路上|在加班|在外面|在睡觉|在上班|在通勤|在赶路|正在开会|正在忙)")
    private val HABIT = Regex("^我(?:每天|每天都会|一般|通常|习惯)(.{2,30})")
    private val GOAL = Regex("^我(?:打算|计划|想要|准备)(.{2,40})")

    private val COFFEE = listOf("咖啡", "拿铁", "美式", "卡布奇诺", "摩卡", "浓缩", "澳白", "馥芮白", "生椰", "瑞幸", "星巴克", "雀巢")
    private val TEA = listOf("茶", "奶茶", "龙井", "普洱", "铁观音", "红茶", "绿茶", "乌龙")
    private val STOPWORDS = setOf("用户", "喜欢", "不喜欢", "不太", "现在", "目前", "其实", "什么", "咖啡偏好", "偏好")

    private val TAIL = Regex("[。.!！?？,，、\\s]+$")
    private val TAIL_LE = Regex("[了啦呢哦啊嘛]+$")

    fun extract(raw: String): ExtractionResult {
        val text = raw.trim().replace(Regex("\\s+"), " ")
        if (text.isEmpty()) return ExtractionResult()
        if (SENSITIVE.containsMatchIn(text)) return ExtractionResult(rejectedSensitive = true)

        val facts = ArrayList<ExtractedFact>()
        val forgets = ArrayList<String>()

        FORGET.find(text)?.let { m ->
            val q = clean(m.groupValues[1])
            if (q.isNotEmpty()) forgets.add(q)
        }
        if (forgets.isNotEmpty()) return ExtractionResult(forgetQueries = forgets)

        // Phase 6.5.1：不再根据“说错了/记错了”等语义正则自动遗忘最近记忆（质疑回答不得改删记忆）。
        // 疑问句（如“你记得我叫什么吗”）不得被当作“记住…”指令提取成事实。
        val explicit = if (looksQuestion(text)) null else REMEMBER.find(text)?.let { m -> clean(m.groupValues[1]) }
        if (explicit != null && explicit.length >= 2) {
            // "记住我喜欢喝拿铁" 归类为偏好，便于后续纠正/遗忘
            val innerLike = LIKE_INNER.find(explicit)
            if (innerLike != null && !looksQuestion(explicit)) {
                preferenceFact(innerLike.groupValues[1], isDislike = false, replace = true)?.let { facts.add(it) }
            } else if (domainOf(explicit) != null && explicit.contains("喜欢")) {
                val after = explicit.substringAfter("喜欢", explicit).trim()
                preferenceFact(after.ifBlank { explicit }, isDislike = false, replace = true)?.let { facts.add(it) }
            }
            // “记住我叫安德 / 记住钥匙放在抽屉”等：对显式内容按同一套格式规则解析（含画像键），避免把整句原样当事实
            if (facts.isEmpty() && explicit != text && !explicit.startsWith("记住") && !explicit.startsWith("记得")) {
                val inner = extract(explicit)
                if (inner.rejectedSensitive) return ExtractionResult(rejectedSensitive = true)
                if (inner.forgetQueries.isEmpty() && inner.facts.isNotEmpty()) facts.addAll(inner.facts)
            }
            if (facts.isEmpty()) {
                facts.add(ExtractedFact(MemoryType.EXPLICIT_MEMORY, explicit, keywords = keywordsOf(explicit), importance = 0.85f))
            }
        }
        if (facts.isEmpty()) {
            NAME.find(text)?.let { m ->
                val name = clean(m.groupValues[1])
                if (name.length in 1..12 && !looksQuestion(text)) {
                    facts.add(
                        ExtractedFact(
                            MemoryType.BASIC_INFO, "用户的名字是$name", keywords = "名字,姓名,$name",
                            importance = 0.95f, profileKey = "姓名", profileValue = name,
                        )
                    )
                }
            }
            CALL_ME.find(text)?.let { m ->
                val call = clean(m.groupValues[1])
                if (call.length in 1..12 && !looksQuestion(text)) {
                    facts.add(
                        ExtractedFact(
                            MemoryType.BASIC_INFO, "用户希望被称呼为$call", keywords = "称呼,叫我,$call",
                            importance = 0.95f, profileKey = "称呼", profileValue = call,
                        )
                    )
                }
            }
            DISLIKE.find(text)?.let { m ->
                val x = clean(m.groupValues[1])
                if (x.length in 1..40) {
                    preferenceFact(x, isDislike = true, replace = CORRECTION_CUE.containsMatchIn(text))?.let { facts.add(it) }
                }
            }
            LIKE.find(text)?.let { m ->
                if (!looksQuestion(text)) {
                    val x = clean(m.groupValues[1])
                    if (x.length in 1..40) {
                        preferenceFact(x, isDislike = false, replace = CORRECTION_CUE.containsMatchIn(text))?.let { facts.add(it) }
                    }
                }
            }
            DOING.find(text)?.let { m ->
                val x = clean(m.groupValues[1])
                if (x.length in 2..50) facts.add(ExtractedFact(MemoryType.PROJECT, "用户正在做$x", keywordsOf(x), 0.65f))
            }
            // P4.7 物品位置（最高优先，避免被其它规则误分类）
            if (facts.isEmpty()) {
                (LOC_VERB.find(text) ?: LOC_IN.find(text))?.let { m ->
                    val item = m.groupValues[1]
                    val place = clean(m.groupValues[2]).take(12)
                    if (place.length in 1..12 && !looksQuestion(text)) {
                        facts.add(
                            ExtractedFact(
                                MemoryType.ITEM_LOCATION, "用户的${item}放在$place",
                                keywords = "$item,$place,位置", importance = 0.7f,
                            )
                        )
                    }
                }
            }
            // 人物关系
            if (facts.isEmpty()) {
                (RELATION_NAME.find(text) ?: PET_NAME.find(text))?.let { m ->
                    val who = m.groupValues[1]
                    val name = clean(m.groupValues[2])
                    if (name.length in 1..10 && !looksQuestion(text)) {
                        facts.add(
                            ExtractedFact(
                                MemoryType.RELATIONSHIP, "用户的${who}叫$name",
                                keywords = "$who,$name,关系", importance = 0.85f,
                                profileKey = if (who in listOf("妈妈", "妈", "爸爸", "爸")) "家人" else null,
                                profileValue = if (who in listOf("妈妈", "妈", "爸爸", "爸")) "$who=$name" else null,
                            )
                        )
                    }
                }
            }
            // 项目进展
            if (facts.isEmpty()) {
                PROGRESS.find(text)?.let { m ->
                    val what = m.groupValues[1]
                    val state = m.groupValues[2]
                    if (!looksQuestion(text)) {
                        facts.add(
                            ExtractedFact(
                                MemoryType.PROJECT, "用户的$what$state",
                                keywords = "$what,$state,进展", importance = 0.72f,
                            )
                        )
                    }
                }
            }
            // 临时状态（带过期时间，不作为长期事实）
            if (facts.isEmpty()) {
                TEMP.find(text)?.let { m ->
                    val state = m.groupValues[1].removePrefix("正在")
                    facts.add(
                        ExtractedFact(
                            MemoryType.TEMPORARY, "用户现在$state",
                            keywords = "$state,状态", importance = 0.4f, ttlMs = 2 * 3_600_000L,
                        )
                    )
                }
            }
            // 习惯 / 计划 / 经历
            if (facts.isEmpty()) {
                HABIT.find(text)?.let { m ->
                    val x = clean(m.groupValues[1])
                    if (x.length in 2..40 && !looksQuestion(text)) {
                        facts.add(ExtractedFact(MemoryType.HABIT, "用户习惯$x", keywordsOf(x), 0.6f))
                    }
                }
                GOAL.find(text)?.let { m ->
                    val x = clean(m.groupValues[1])
                    if (x.length in 2..40 && !looksQuestion(text)) {
                        facts.add(ExtractedFact(MemoryType.GOAL, "用户计划$x", keywordsOf(x), 0.62f))
                    }
                }
                EVENT.find(text)?.let { m ->
                    val x = clean(m.groupValues[1])
                    if (x.length in 2..40 && !looksQuestion(text)) {
                        facts.add(ExtractedFact(MemoryType.EVENT, "用户${text.removePrefix("我").take(40)}", keywordsOf(x), 0.55f))
                    }
                }
            }
        }
        return ExtractionResult(facts = facts)
    }

    fun looksQuestion(text: String): Boolean =
        text.contains("什么") || text.contains("哪") || text.contains("谁") || text.contains("多少") ||
            text.contains("怎么") || text.contains("为什么") || text.contains("是不是") || text.contains("是否") ||
            text.contains("吗") || text.endsWith("?") || text.endsWith("？")

    /** 构造偏好事实：扩展领域关键词（咖啡/茶），并设置画像键。 */
    fun preferenceFact(xRaw: String, isDislike: Boolean, replace: Boolean): ExtractedFact? {
        val x = clean(xRaw).replace(TAIL_LE, "").trim()
        if (x.length !in 1..40) return null
        val domain = domainOf(x)
        val content = if (isDislike) "用户不喜欢$x" else "用户喜欢$x"
        val kw = LinkedHashSet<String>()
        kw.addAll(keywordsOf(x).split(",").filter { it.isNotBlank() })
        kw.add(if (isDislike) "不喜欢" else "喜欢")
        if (x.startsWith("喝")) kw.add("喝")
        if (x.startsWith("吃")) kw.add("吃")
        if (domain != null) {
            kw.add(domain)
            if (domain == "咖啡") kw.add("咖啡偏好")
            if (domain == "茶") kw.add("茶偏好")
        }
        return ExtractedFact(
            type = MemoryType.PREFERENCE,
            content = content,
            keywords = kw.take(12).joinToString(","),
            importance = 0.75f,
            profileKey = domain?.let { "${it}偏好" },
            profileValue = domain?.let { x },
            replaceOldPreference = replace,
        )
    }

    /** 识别偏好领域（咖啡/茶），用于纠正与遗忘。 */
    fun domainOf(text: String): String? {
        if (COFFEE.any { text.contains(it) }) return "咖啡"
        if (TEA.any { text.contains(it) }) return "茶"
        return null
    }

    private fun clean(s: String): String =
        s.trim().replace(Regex("^[，,。.、；;\\s]+"), "").replace(TAIL, "").take(60)

    /** 轻量关键词：中文 2-gram + 连续字母数字词，最多 8 个。 */
    fun keywordsOf(text: String): String {
        val out = LinkedHashSet<String>()
        val cjk = text.filter { it.code in 0x4E00..0x9FFF }
        for (i in 0 until cjk.length - 1) out.add(cjk.substring(i, i + 2))
        Regex("[A-Za-z0-9]{2,}").findAll(text).forEach { out.add(it.value.lowercase()) }
        if (out.isEmpty()) out.add(text.take(8))
        return out.take(8).joinToString(",")
    }

    /**
     * 墓碑命中判定：只有命中"有辨识度"的词（≥3字词，或非通用词）才算命中，
     * 避免遗忘"充电器位置"后因为共有"放在/抽屉"等通用词而误拦其它无关记忆。
     */
    private val GENERIC_TOMBSTONE_TERMS = setOf(
        // 偏好/动作/模板结构词
        "喜欢", "不喜", "户喜", "户不", "爱吃", "爱喝", "欢吃", "欢喝", "讨厌", "不爱",
        "放在", "搁在", "收在", "摆在", "存在", "用户", "户的", "户叫", "户名", "户养", "户计",
        "户每", "户最", "户在", "户做", "户上", "户去", "户母", "户父", "户平", "户有", "户说",
        "户想", "户要", "我的", "你的", "他的", "她的", "我们", "你们", "他们", "她们", "自己",
        "的妈", "妈妈", "爸爸", "妈叫", "爸叫", "名叫", "名为", "叫做", "叫什", "叫啥", "名字",
        "称呼", "母亲", "父亲", "家人", "问题", "事情", "东西", "过敏", "过敏原", "健康", "饮食", "口味", "爱好",
        // 位置/家具/房间通用词
        "位置", "在哪", "哪里", "哪儿", "地方", "抽屉", "桌子", "柜子", "房间", "书房", "卧室",
        "客厅", "厨房", "餐厅", "阳台", "卫生间", "沙发", "椅子", "床头", "冰箱", "茶几", "电视",
        "空调", "衣柜", "书架", "鞋柜", "左边", "右边", "中间", "上面", "下面", "里面", "外面",
        "旁边", "附近", "第二", "第三", "第一", "第一个", "一个", "两个", "三个",
        // 时间/计划/语气词
        "什么", "怎么", "为什么", "最近", "之前", "以后", "准备", "每天", "每周", "晚上", "早上",
        "中午", "下午", "上午", "习惯", "周末", "今天", "明天", "昨天", "上周", "下周", "今年",
        "明年", "去年", "元旦", "假期", "时候", "已经", "现在", "可以", "不是", "就是", "还是",
        "但是", "因为", "所以", "如果", "然后", "一下", "这个", "那个", "这些", "那些", "还有",
        "打算", "计划", "没有", "不是",
    )

    /** 模型表示“没有信息”的占位值，不得写入用户画像。 */
    val PLACEHOLDER_PROFILE_VALUES = setOf("未提供", "未知", "无", "暂无", "不详", "不知道", "未提及", "未说明", "none", "null", "n/a", "na", "unknown", "-")

    /** 含这些虚词/数量/人称字的多为跨词边界的碎片二元组，不作为墓碑强匹配词。 */
    private const val TOMBSTONE_BOUNDARY_CHARS = "的了的在是有把被和与及就都也还又很太更最不没会能要想去来上下里外中边这那一二三两第个么吗呢吧啊呀户我你他她们人对主需避免食用过给跟"

    fun isTombstoned(text: String, tombstones: List<String>): Boolean {
        if (text.isBlank() || tombstones.isEmpty()) return false
        for (t in tombstones) {
            if (t.length < 2 || !text.contains(t)) continue
            if (t.any { it in TOMBSTONE_BOUNDARY_CHARS }) continue
            if (t.length >= 3) return true
            if (t !in GENERIC_TOMBSTONE_TERMS) return true
        }
        return false
    }

    /** 用于遗忘后过滤历史/摘要的墓碑词（去掉停用词）。 */
    fun tombstoneTermsOf(content: String, keywords: String = ""): List<String> {
        val terms = LinkedHashSet<String>()
        keywords.split(",").map { it.trim() }.filter { it.length >= 2 && it !in STOPWORDS }.forEach { terms.add(it) }
        // 去掉"用户喜欢/用户不喜欢"前缀再取 2-gram，避免产生跨词边界的噪声词
        val body = content.removePrefix("用户不喜欢").removePrefix("用户喜欢")
        val cjk = body.filter { it.code in 0x4E00..0x9FFF }
        for (i in 0 until cjk.length - 1) {
            val bg = cjk.substring(i, i + 2)
            if (bg.length >= 2 && bg !in STOPWORDS) terms.add(bg)
        }
        domainOf(content)?.let { terms.add(it) }
        return terms.filter { it !in STOPWORDS }.take(24)
    }
}

/**
 * 长期记忆管理器：抽取 → 去重/防复活 → 写入记忆与画像 → 来源追踪 → 事件 → 摘要。
 * 所有外部模型抽取都通过 [MemoryExtractor] 接口预留，默认只使用本地规则。
 */
interface MemoryExtractor {
    fun extract(text: String): ExtractionResult
    val name: String
}

class RuleMemoryExtractor : MemoryExtractor {
    override val name = "local_rules"
    override fun extract(text: String): ExtractionResult = MemoryRules.extract(text)
}

/** 外部低成本文本模型抽取的配置占位（默认关闭；未经用户开启不会发送任何聊天内容）。 */
data class ExternalExtractorConfig(
    val enabled: Boolean = false,
    val baseUrl: String = "",
    val model: String = "",
    val contextBudget: Int = 2000,
    val minIntervalSec: Int = 60,
)

class MemoryManager(private val ctx: Context) {
    private val appCtx = ctx.applicationContext
    private val repos = SqliteRepositories.get(appCtx)
    private val prefs = appCtx.getSharedPreferences("deskpet_memory", Context.MODE_PRIVATE)

    fun isMemoryAllowed(): Boolean = prefs.getBoolean("memory_enabled", true)

    fun setMemoryAllowed(on: Boolean) {
        val was = prefs.getBoolean("memory_enabled", true)
        prefs.edit().putBoolean("memory_enabled", on).apply()
        // P5.2 修复4b：记录记忆重新开启的时间点，关闭期间产生的消息不参与后续整理
        if (!was && on) prefs.edit().putLong("memory_enabled_since", System.currentTimeMillis()).apply()
        Log.i(TAG, "MEMORY_MODE enabled=$on")
    }

    /** 记忆模式重新开启后的时间戳（0=从未关闭过，所有消息均可整理）。 */
    fun memoryEnabledSince(): Long = prefs.getLong("memory_enabled_since", 0L)

    fun retentionDays(): Int = prefs.getInt("retention_days", 0)

    fun setRetentionDays(days: Int) {
        prefs.edit().putInt("retention_days", days.coerceIn(0, 3650)).apply()
    }

    /** 清理超过保留期的记忆（软删除 + 画像/关系/版本/索引级联，避免复活与残留）。 */
    fun applyRetention() {
        val days = retentionDays()
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        try {
            val ids = repos.memories.listActive(limit = 1000).filter { it.createdAt < cutoff }.map { it.id }
            var deleted = 0
            for (id in ids) {
                val m = repos.memories.getAny(id) ?: continue
                if (forgetCascade(m, "retention", "")) deleted++
            }
            if (deleted > 0) Log.i(TAG, "MEMORY_RETENTION deleted=$deleted days=$days")
        } catch (_: Exception) {
        }
    }

    /**
     * 处理单条用户消息（仅做数据保护与标记，不直接执行记忆变更）。
     *
     * Phase 6.5.1：取消依靠语义正则直接新增/修改/删除长期记忆。
     * - 明确要求记住/删除/纠正的意图，由 Realtime 工具（save_memory / forget_memory / update_memory）
     *   或模型结构化决策（MemoryDecisionEngine / MemoryConsolidator）完成；
     * - 质疑、疑问、普通陈述一律不改删已有记忆，本方法只标记 model_required 等待模型决策；
     * - 敏感信息在入口直接拒绝，不进入任何记忆链路；
     * - 身份由调用方按 turnId 绑定（MemoryScopeContext.withScopedOwner），避免异步竞争。
     */
    fun processUserMessage(text: String, sourceRef: String = ""): JSONObject {
        val result = JSONObject()
        if (!isMemoryAllowed()) return result.put("skipped", "memory_disabled")
        if (text.isBlank()) return result.put("model_required", false)
        if (MemoryRules.containsSensitive(text)) {
            Log.i(TAG, "MEMORY_REJECT sensitive")
            return result.put("rejected", "sensitive")
        }
        result.put("actions", JSONArray())
        result.put("model_required", true)
        result.put("deferred", "model_decision")
        return result
    }

    /**
     * 模型 save_memory 工具入口：直接保存明确要求记住的事实。
     * [shared]=家庭共享记忆（所有人可见）；身份未确认时暂存并标记待归属（家庭友好，不丢信息）。
     */
    fun saveExplicit(
        contentRaw: String,
        typeRaw: String = "EXPLICIT_MEMORY",
        shared: Boolean = false,
        sourceRef: String = "",
    ): JSONObject {
        if (!isMemoryAllowed()) return JSONObject().put("ok", false).put("error", "memory_disabled")
        val content = contentRaw.trim().take(200)
        if (content.isEmpty()) return JSONObject().put("ok", false).put("error", "invalid_content")
        if (Regex("(密码|验证码|银行卡|信用卡|身份证|api\\s*key|apikey|密钥|口令|支付密码)", RegexOption.IGNORE_CASE).containsMatchIn(content)) {
            return JSONObject().put("ok", false).put("error", "sensitive_rejected")
        }
        // 先按本地规则识别（含"其实我现在更喜欢…"纠正、"用户喜欢…"偏好），识别不到再按显式记忆保存
        val parsed = MemoryRules.extract(content)
        // 格式/执行约束：疑问句与“忘掉…”不能被工具误存为事实（删除必须走 forget 工具或模型 FORGET 决策）
        if (parsed.forgetQueries.isNotEmpty() || MemoryRules.looksQuestion(content)) {
            return JSONObject().put("ok", false).put("error", "not_a_fact_statement")
                .put("message", "这不是可保存的事实陈述")
        }
        val prefFact = parsed.facts.firstOrNull { it.type == MemoryType.PREFERENCE }
        val fact = prefFact ?: parsed.facts.firstOrNull() ?: ExtractedFact(
            MemoryType.from(typeRaw),
            if (content.startsWith("用户")) content else content,
            keywords = MemoryRules.keywordsOf(content),
            importance = 0.85f,
        )
        val r = saveFact(fact, sourceRef, allowRevive = true, shared = shared)
        val op = r.optString("op")
        try {
            if (op == "insert_failed" || op == "blocked_tombstone") {
                com.deskpet.eyes.core.metrics.RuntimeStats.event("mem_fail", meta = JSONObject().put("where", "save_explicit").put("op", op))
            } else {
                com.deskpet.eyes.core.metrics.RuntimeStats.event("mem_write", meta = JSONObject().put("op", op).put("type", fact.type.name).put("shared", shared))
            }
        } catch (_: Exception) {
        }
        val pendingNow = !shared && !com.deskpet.eyes.core.household.MemoryScopeContext.identityKnown
        // Phase 6.5.3：未知身份自然介绍姓名 → 建立临时成员档案（后续有效声纹可完善/归属）
        if (pendingNow && fact.profileKey == "姓名" && !fact.profileValue.isNullOrBlank()) {
            try {
                com.deskpet.eyes.core.household.SpeakerProfileStore.get(appCtx).ensureTempMember(fact.profileValue!!, sourceRef)
            } catch (_: Exception) {
            }
        }
        val msg = when (op) {
            "duplicate" -> "这条记忆已经存在"
            "revived" -> "已重新记住"
            "insert_failed" -> "保存失败"
            "blocked_tombstone" -> "该内容已被用户遗忘，未保存"
            else -> if (pendingNow) "已保存到本地长期记忆（身份暂未确认，确认后会自动归属）" else "已保存到本地长期记忆"
        }
        return JSONObject()
            .put("ok", op != "insert_failed" && op != "blocked_tombstone")
            .put("status", op)
            .put("id", r.optString("id"))
            .put("content", r.optString("content", fact.content))
            .put("pending_identity", pendingNow)
            .put("message", msg)
    }

    /** P4.7 供异步整理（低成本文本模型）写入已抽取事实：走同一套去重/防复活/墓碑规则。 */
    fun saveExtracted(f: ExtractedFact, sourceRef: String = ""): JSONObject {
        if (!isMemoryAllowed()) return JSONObject().put("op", "skipped")
        return saveFact(f, sourceRef, allowRevive = false)
    }

    /**
     * Phase 6.4 统一写入入口（决策 v2）：本地 0.6B / 云端 Flash / 用户显式指令/测试都经这里落库。
     * 实际执行由 MemoryDecisionWriter 完成：来源校验、身份绑定、实体/关系/时间/推论/版本、
     * 画像/向量索引/检索缓存同步，并返回逐条决策结果。
     */
    fun applyDecisions(
        decisions: JSONArray,
        defaultSourceRef: String = "",
        origin: String = "cloud",
        defaultOwner: String? = null,
        allowedMessageIds: Set<String>? = null,
        autoEvents: Boolean = true,
    ): JSONObject {
        val res = MemoryDecisionWriter(appCtx).apply(decisions, defaultSourceRef, origin, defaultOwner, allowedMessageIds, autoEvents)
        try {
            val created = res.optInt("created") + res.optInt("updated")
            val failed = res.optInt("failed")
            val r = com.deskpet.eyes.core.metrics.RuntimeStats
            if (created > 0) {
                r.event("mem_write", meta = JSONObject().put("origin", origin).put("created", res.optInt("created")).put("updated", res.optInt("updated")))
                if (res.optInt("updated") > 0) r.event("mem_correct", meta = JSONObject().put("origin", origin).put("updated", res.optInt("updated")))
            }
            if (res.optInt("deleted") > 0) r.event("mem_forget", meta = JSONObject().put("origin", origin).put("deleted", res.optInt("deleted")))
            if (failed > 0) r.event("mem_fail", meta = JSONObject().put("origin", origin).put("failed", failed))
        } catch (_: Exception) {
        }
        return res
    }

    internal fun decisionType(category: String, key: String, value: String): MemoryType = when (category) {
        "PREFERENCE" -> MemoryType.PREFERENCE
        "RELATION" -> MemoryType.RELATIONSHIP
        "PLAN" -> MemoryType.GOAL
        "EPISODIC" -> MemoryType.EPISODIC
        "TEMPORARY" -> MemoryType.TEMPORARY
        "SELF" -> MemoryType.SELF_MEMORY
        "FACT" -> if (value.contains("放在") || value.contains("位置") || key.contains("位置")) MemoryType.ITEM_LOCATION else MemoryType.BASIC_INFO
        "PROFILE", "CORE" -> MemoryType.BASIC_INFO
        else -> MemoryType.EXPLICIT_MEMORY
    }

    /** 核心画像同步：姓名/称呼/住处/职业/生日/过敏等常驻画像由统一决策入口同步到 user_profiles。 */
    internal fun decisionProfile(category: String, key: String, value: String): Pair<String?, String?> {
        if (category != "PROFILE" && category != "CORE") return null to null
        val k = key.trim().lowercase()
        val pk = when {
            k.contains("nickname") || k.contains("称呼") || k.contains("昵称") -> "称呼"
            k.contains("name") || k.contains("姓名") || k.contains("名字") || k == "叫" -> "姓名"
            k.contains("birthday") || k.contains("生日") -> "生日"
            k.contains("city") || k.contains("城市") || k.contains("住") -> "城市"
            k.contains("job") || k.contains("职业") || k.contains("工作") -> "职业"
            k.contains("allergy") || k.contains("过敏") -> "过敏"
            else -> null
        }
        if (pk != null) {
            val r = profileResidual(pk, value)
            return if (r != null) pk to r else null to null
        }
        // key 为空/泛化时按 value 的固定前缀识别（仅 PROFILE 分类）
        for (p in listOf("姓名", "称呼", "生日", "城市", "职业", "过敏")) {
            val r = profileResidual(p, value)
            if (r != null) return p to r
        }
        return null to null
    }

    /**
     * 提取画像短值并做形态校验：只接受真正的属性短值（如 张三 / 8月15日 / 北京 / 程序员），
     * 拒绝描述他人的句子（如“小雨是男主人的女朋友，名字为小雨。”），避免把他人信息写成本人画像。
     */
    internal fun profileResidual(pk: String, valueRaw: String): String? {
        // 先取第一个短句（例如“用户对花生过敏，需避免食用”取“用户对花生过敏”），再剥离前缀做短值校验
        val firstClause = valueRaw.trim().split(Regex("[，,。；;\\n\\r]")).firstOrNull { it.isNotBlank() }?.trim() ?: valueRaw.trim()
        var v = firstClause.trim('。', '，', ',', '.', '！', '!', '；', ';').trim()
        val prefixes = when (pk) {
            "姓名" -> listOf("用户的名字叫做", "用户的名字叫", "用户的名字是", "用户姓名是", "用户名字叫", "用户叫作", "用户叫", "名字叫做", "名字叫", "名字是", "姓名是", "叫")
            "称呼" -> listOf("用户希望被称呼为", "用户称呼是", "希望被称呼为", "称呼是", "叫我", "喊我")
            "生日" -> listOf("用户的生日是", "用户生日是", "生日是", "生日为", "生日")
            "城市" -> listOf("用户居住在", "用户住在", "用户的城市是", "城市是", "居住地是", "住在", "居住在")
            "职业" -> listOf("用户的职业是", "用户职业是", "用户是做", "用户是一名", "用户是", "职业是", "工作是", "是做")
            "过敏" -> listOf("用户过敏原", "用户对", "对")
            else -> emptyList()
        }
        for (p in prefixes.sortedByDescending { it.length }) {
            if (v.startsWith(p)) { v = v.removePrefix(p).trim(); break }
        }
        if (pk == "过敏") v = v.removeSuffix("过敏").trim()
        v = v.trim('。', '，', ',', '.', '！', '!').trim()
        if (v.isEmpty()) return null
        if (v.lowercase() in MemoryRules.PLACEHOLDER_PROFILE_VALUES) return null
        if (Regex("[，。；;,!?！？\\n\\r]").containsMatchIn(v)) return null
        // 注：多句值已在上面截取首句；首句仍含标点的属异常文本，拒绝写入画像
        val badWords = listOf("女朋友", "男朋友", "老婆", "老公", "朋友", "同事", "男主人", "女主人", "名字为", "处于", "关系")
        if (badWords.any { v.contains(it) }) return null
        return when (pk) {
            "姓名" -> if (v.length in 1..12 && !v.contains("是") && !v.contains("的") && !v.contains("叫")) v else null
            "称呼" -> if (v.length in 1..12 && !v.contains("是") && !v.contains("的")) v else null
            "生日" -> if (v.length in 1..16 && Regex("[0-9〇一二三四五六七八九十]|[月日号]").containsMatchIn(v)) v else null
            "城市" -> if (v.length in 1..12 && !v.contains("的")) v else null
            "职业" -> if (v.length in 1..16 && !v.contains("的")) v else null
            "过敏" -> if (v.length in 1..12) v else null
            else -> null
        }
    }

    /** P4.7 关联检索：直接命中 + 共享关键词的一跳关联（不引入向量库）。 */
    fun relatedMemories(query: String, limit: Int = 8): List<Memory> = searchSmart(query, limit, allowSemantic = false).memories

    /** P4.11 智能检索结果（含检索方式与耗时，便于对比与日志）。 */
    data class SmartSearchResult(
        val memories: List<Memory>,
        val retrieval: String,
        val elapsedMs: Long,
        val localHits: Int,
        val expandedTerms: List<String>,
    )

    /**
     * P4.11 自然语言关联检索：
     * 本地快速检索（关键词 + 同义/口语扩展 + 字面二元组 + 类型加权）
     * → 命中弱且允许语义时，用低成本文本模型对候选做一次重排序（仅显式检索时调用，不在每轮对话调用）
     * → 结果带 5 分钟缓存，避免重复请求。
     */
    fun searchSmart(query: String, limit: Int = 8, allowSemantic: Boolean = false): SmartSearchResult {
        val q = query.trim()
        val t0 = System.currentTimeMillis()
        if (q.isEmpty()) return SmartSearchResult(repos.memories.listActive(limit = limit), "local", 0, 0, emptyList())
        val terms = expandTerms(q)
        // P5.2 修复3：候选扫描上限 300 → 1000，长期使用后旧记忆仍可被召回（评分是纯本地字符串运算，成本低）
        val actives = try {
            repos.memories.listActive(limit = 1000)
        } catch (_: Exception) {
            emptyList()
        }
        val scored = ArrayList<Pair<Memory, Float>>()
        for (m in actives) {
            val s = scoreMemory(m, q, terms)
            if (s > 0f) scored.add(m to s)
        }
        scored.sortByDescending { it.second }
        var localHits = scored.size
        var result = scored.take(limit).map { it.first }
        var retrieval = "local"
        val topScore = scored.firstOrNull()?.second ?: 0f
        // 命中弱：本地分数低或候选很少时，才考虑低成本语义重排（且只对显式检索开启）
        if (allowSemantic && semanticEnabled() && (topScore < 6f || localHits < 2)) {
            val cacheKey = "sem_" + Integer.toHexString((q + "|" + limit).hashCode())
            val cached = try {
                val raw = prefs.getString(cacheKey, null)
                if (raw != null) {
                    val o = JSONObject(raw)
                    if (System.currentTimeMillis() - o.optLong("ts", 0) < 5 * 60_000L) o.optJSONArray("ids") else null
                } else null
            } catch (_: Exception) {
                null
            }
            if (cached != null) {
                val byId = actives.associateBy { it.id }
                val picked = ArrayList<Memory>()
                for (i in 0 until cached.length()) cached.optString(i).let { id -> byId[id]?.let { picked.add(it) } }
                if (picked.isNotEmpty()) {
                    result = picked.take(limit)
                    retrieval = "semantic_cache"
                }
            } else {
                val cands = (scored.take(15).map { it.first } + actives.sortedByDescending { it.importance }.take(15))
                    .distinctBy { it.id }.take(18)
                val sem = callSemanticRerank(q, cands)
                if (sem != null) {
                    val byId = actives.associateBy { it.id }
                    val picked = sem.mapNotNull { byId[it] }
                    if (picked.isNotEmpty()) {
                        result = picked.take(limit)
                        retrieval = "semantic"
                        try {
                            prefs.edit().putString(
                                cacheKey,
                                JSONObject().put("ts", System.currentTimeMillis())
                                    .put("ids", JSONArray(picked.map { it.id })).toString(),
                            ).apply()
                        } catch (_: Exception) {
                        }
                    }
                }
            }
        }
        val elapsed = System.currentTimeMillis() - t0
        try {
            com.deskpet.eyes.core.metrics.LatencyRegistry.record(
                if (retrieval.startsWith("semantic")) "mem_semantic" else "mem_local", elapsed,
            )
        } catch (_: Exception) {
        }
        return SmartSearchResult(result, retrieval, elapsed, localHits, terms)
    }

    private fun semanticEnabled(): Boolean = try {
        VoiceStore(appCtx).load().semanticMemoryEnabled
    } catch (_: Exception) {
        true
    }

    /** 同义/口语扩展：把用户口语词映射到记忆里可能出现的表达。 */
    fun expandTerms(query: String): List<String> {
        val out = LinkedHashSet<String>()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        for (group in SYNONYM_GROUPS) {
            if (group.any { q.contains(it) }) out.addAll(group)
        }
        // 连续中文/英文数字片段（去掉常见停用词与代词）
        val runs = Regex("[\\u4e00-\\u9fa5A-Za-z0-9]{2,}").findAll(q).map { it.value }.toList()
        for (r in runs) {
            if (r !in STOPWORDS && r.length in 2..12) out.add(r)
        }
        // 二元组：模糊描述也能部分命中
        val han = q.replace(Regex("[^\\u4e00-\\u9fa5]"), "")
        if (han.length >= 2) {
            for (i in 0 until han.length - 1) {
                val bg = han.substring(i, i + 2)
                if (bg !in STOPWORDS) out.add(bg)
            }
        }
        return out.take(40).toList()
    }

    private fun scoreMemory(m: Memory, query: String, terms: List<String>): Float {
        val content = m.content.lowercase()
        val kw = m.keywords.lowercase()
        var score = 0f
        var matched = 0
        for (t in terms) {
            if (t.length < 2) continue
            if (content.contains(t)) {
                matched++
                score += if (t.length >= 3) 3.0f else 2.0f
            } else if (kw.contains(t)) {
                matched++
                score += 1.6f
            }
        }
        if (matched == 0) return 0f
        score += matched * 0.8f
        score += m.importance * 1.2f
        // 类型加权：按问句意图偏向对应记忆类型
        val intent = when {
            Regex("(放哪|在哪|哪儿|哪里|位置|找不|钥匙|充电|快递)").containsMatchIn(query) -> MemoryType.ITEM_LOCATION
            Regex("(项目|板子|工程|进展|搞|调试|做|方案|系统)").containsMatchIn(query) -> MemoryType.PROJECT
            Regex("(旅游|旅行|度假|假期|打算|计划|准备|要去)").containsMatchIn(query) -> MemoryType.GOAL
            Regex("(喜欢|爱吃|爱喝|讨厌|口味|偏好)").containsMatchIn(query) -> MemoryType.PREFERENCE
            Regex("(妈妈|爸爸|老婆|老公|家人|朋友|同事|谁)").containsMatchIn(query) -> MemoryType.RELATIONSHIP
            Regex("(习惯|每天|一般|通常)").containsMatchIn(query) -> MemoryType.HABIT
            else -> null
        }
        if (intent != null && m.type == intent) score += 1.5f
        // 短查询更依赖精确词，长查询适当归一
        if (terms.size > 12) score *= 0.9f
        return score
    }

    /** 低成本模型语义重排序：返回按相关性排序的记忆 id 列表；失败返回 null。 */
    private fun callSemanticRerank(query: String, candidates: List<Memory>): List<String>? {
        if (candidates.isEmpty()) return null
        val key = com.deskpet.eyes.voice.SecureStore.get(appCtx).ifBlank { BuildConfig.QWEN_API_KEY }.trim()
        if (key.isEmpty()) return null
        val settings = try {
            VoiceStore(appCtx).load()
        } catch (_: Exception) {
            null
        }
        val model = settings?.semanticMemoryModel?.ifBlank { "qwen-flash" } ?: "qwen-flash"
        val host = if (settings?.region == "singapore") "dashscope-intl.aliyuncs.com" else "dashscope.aliyuncs.com"
        val url = "https://$host/api/v1/services/aigc/text-generation/generation"
        val items = JSONArray()
        for (m in candidates) items.put(JSONObject().put("id", m.id).put("content", m.content.take(60)))
        val system = "你是记忆检索助手。根据用户问题，从候选记忆里选出真正相关的记忆，按相关性从高到低排序。\n" +
            "规则：只选语义相关或能回答问题的；不要选仅字面相似但无关的；没有相关的就返回空数组；最多选 5 条。\n" +
            "只输出 JSON：{\"ids\":[\"id1\",\"id2\"]}"
        val body = JSONObject()
            .put("model", model)
            .put(
                "input",
                JSONObject().put(
                    "messages",
                    JSONArray()
                        .put(JSONObject().put("role", "system").put("content", system))
                        .put(JSONObject().put("role", "user").put("content", "问题：$query\n候选：$items")),
                ),
            )
            .put("parameters", JSONObject().put("result_format", "message").put("max_tokens", 200).put("temperature", 0.0))
        return try {
            val t0 = System.currentTimeMillis()
            val req = okhttp3.Request.Builder().url(url).header("Authorization", "Bearer $key")
                .header("Content-Type", "application/json")
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            client.newCall(req).execute().use { resp ->
                val text = resp.body?.string() ?: ""
                if (!resp.isSuccessful) {
                    Log.w(TAG, "MEM_SEMANTIC_HTTP ${resp.code}")
                    return null
                }
                val payload = JSONObject(text)
                val output = payload.optJSONObject("output") ?: JSONObject()
                val content = output.optJSONArray("choices")?.optJSONObject(0)
                    ?.optJSONObject("message")?.optString("content") ?: ""
                val usage = payload.optJSONObject("usage") ?: JSONObject()
                recordSemanticUsage(model, usage.optInt("input_tokens", 0), usage.optInt("output_tokens", 0), usage.optInt("total_tokens", 0))
                val ids = ArrayList<String>()
                val a = content.indexOf('[')
                val b = content.lastIndexOf(']')
                if (a >= 0 && b > a) {
                    val arr = JSONArray(content.substring(a, b + 1))
                    val valid = candidates.map { it.id }.toSet()
                    for (i in 0 until arr.length()) {
                        val id = arr.optString(i)
                        if (id in valid) ids.add(id)
                    }
                }
                Log.i(TAG, "MEM_SEMANTIC ok=true candidates=${candidates.size} picked=${ids.size} ms=${System.currentTimeMillis() - t0} tokens=${usage.optInt("total_tokens", 0)}")
                ids
            }
        } catch (e: Exception) {
            Log.w(TAG, "MEM_SEMANTIC_FAIL ${e.javaClass.simpleName}")
            null
        }
    }

    private fun recordSemanticUsage(model: String, tin: Int, tout: Int, ttotal: Int) {
        try {
            com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).writableDatabase.insert(
                "usage_records", null,
                android.content.ContentValues().apply {
                    put("id", com.deskpet.eyes.core.domain.Ids.newId())
                    put("session_id", "semantic_search")
                    put("conversation_id", "")
                    put("model", "semantic:$model")
                    put("input_tokens", tin)
                    put("output_tokens", tout)
                    put("total_tokens", if (ttotal > 0) ttotal else tin + tout)
                    put("cost_status", "ESTIMATE")
                    put("created_at", System.currentTimeMillis())
                },
            )
        } catch (_: Exception) {
        }
    }

    // ---------------- P4.11 记忆变更审计（最近新增/修改/遗忘） ----------------

    fun recordChange(op: String, content: String, id: String = "") {
        try {
            val arr = JSONArray(prefs.getString("recent_changes", "[]"))
            val out = JSONArray()
            val start = (arr.length() - 39).coerceAtLeast(0)
            for (i in start until arr.length()) out.put(arr.get(i))
            out.put(
                JSONObject().put("op", op).put("content", content.take(80))
                    .put("id", id).put("ts", System.currentTimeMillis()),
            )
            prefs.edit().putString("recent_changes", out.toString()).apply()
        } catch (_: Exception) {
        }
        // P5.4 向量索引增量维护（后台单线程，不阻塞调用方）
        if (id.isNotEmpty()) {
            try {
                when (op) {
                    "created", "updated", "revived" -> MemoryIndexer.onMemoryChanged(appCtx, id)
                    "forgotten", "superseded" -> MemoryIndexer.onMemoryDeleted(appCtx, id)
                }
            } catch (_: Exception) {
            }
        }
        // R7：事实变化后使检索缓存失效
        MemorySearch2.invalidateCaches(appCtx)
    }

    fun recentChanges(limit: Int = 20): List<JSONObject> = try {
        val arr = JSONArray(prefs.getString("recent_changes", "[]"))
        val out = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { out.add(it) }
        out.reversed().take(limit.coerceIn(1, 40))
    } catch (_: Exception) {
        emptyList()
    }

    /** 当前临时状态（未过期的 TEMPORARY 记忆），用于注入会话上下文。 */
    fun currentTemporary(): List<Memory> = try {
        repos.memories.listActive(limit = 50).filter { it.type == MemoryType.TEMPORARY }
    } catch (_: Exception) {
        emptyList()
    }

    private fun saveFact(f: ExtractedFact, sourceRef: String, allowRevive: Boolean = false, shared: Boolean = false): JSONObject {
        // 偏好纠正：同一领域的新偏好替换旧偏好（软删除 + 墓碑，避免历史/摘要把旧偏好带回来）
        // 只替换「用户本人」的偏好；第三人称（如“李娜喜欢吃火锅”）即使同类型也不能被用户偏好纠正误删
        if (f.type == MemoryType.PREFERENCE && f.content.startsWith("用户")) {
            val domain = MemoryRules.domainOf(f.content)
            val actives = try {
                // P5.2 修复3：偏好替换扫描上限同步提升，避免长期使用后旧偏好无法被纠正
                repos.memories.listActive(limit = 1000)
            } catch (_: Exception) {
                emptyList()
            }
            val olds = actives.filter { m ->
                if (!m.content.startsWith("用户")) return@filter false
                val isPref = m.content.contains("喜欢") || m.content.contains("偏好") || m.type == MemoryType.PREFERENCE
                if (!isPref) return@filter false
                val sameDomain = domain != null && MemoryRules.domainOf(m.content) == domain
                sameDomain || (f.replaceOldPreference && m.type == MemoryType.PREFERENCE) ||
                    (f.replaceOldPreference && domain == null && isPref)
            }
            for (old in olds) {
                if (old.content == f.content) continue
                if (forgetCascade(old, "supersede", sourceRef)) {
                    Log.i(TAG, "MEMORY_SUPERSEDED old_len=${old.content.length} new_len=${f.content.length}")
                }
            }
        }
        // P4.7 同类型近似事实合并：避免同一件事（物品位置/项目进展/当前状态）重复堆叠
        val similar = findSimilarActive(f)
        if (similar != null) {
            val now2 = System.currentTimeMillis()
            val kw = LinkedHashSet<String>()
            kw.addAll(f.keywords.split(",").filter { it.isNotBlank() })
            kw.addAll(similar.keywords.split(",").filter { it.isNotBlank() })
            val merged = similar.copy(
                content = f.content,
                keywords = kw.take(12).joinToString(","),
                importance = maxOf(similar.importance, f.importance),
                expiresAt = if (f.ttlMs > 0) now2 + f.ttlMs else similar.expiresAt,
                updatedAt = now2,
                version = similar.version + 1,
            )
            if (repos.memories.update(merged)) {
                if (sourceRef.isNotEmpty()) repos.memories.addSource(similar.id, "message", sourceRef, f.content)
                EventBus.emit(EventBus.Types.MEMORY_UPDATED, JSONObject().put("id", similar.id).put("reason", "merged"))
                Log.i(TAG, "MEMORY_MERGED id=${similar.id} old_len=${similar.content.length} new_len=${f.content.length}")
                recordChange("updated", f.content, similar.id)
                return JSONObject().put("op", "updated").put("id", similar.id).put("content", f.content)
            }
        }
        val existing = repos.memories.findByContent(f.content)
        if (existing != null) {
            // ARCHIVED / DELETED 都视为不可见旧记录：自动提取不允许复活，显式保存可恢复
            if (existing.status != MemoryStatus.ACTIVE || existing.deletedAt != null) {
                if (!allowRevive) {
                    // 自动提取不允许让已遗忘的记忆复活（历史/摘要不会重新带回旧偏好）
                    return JSONObject().put("op", "blocked_tombstone").put("content", f.content)
                }
                // 用户/模型显式重新保存：恢复该记忆
                val now = System.currentTimeMillis()
                val revived = existing.copy(
                    status = MemoryStatus.ACTIVE, deletedAt = null, keywords = f.keywords,
                    type = f.type, importance = f.importance, confirmed = true,
                    expiresAt = if (f.ttlMs > 0) System.currentTimeMillis() + f.ttlMs else null,
                    updatedAt = now, version = existing.version + 1,
                )
                if (!repos.memories.update(revived)) return JSONObject().put("op", "insert_failed").put("content", f.content)
                if (sourceRef.isNotEmpty()) repos.memories.addSource(existing.id, "message", sourceRef, f.content)
                prefs.edit().putString("last_memory_id", existing.id).apply()
                if (f.profileKey != null && f.profileValue != null) repos.profiles.put(f.profileKey, f.profileValue, 1f, existing.id)
                EventBus.emit(EventBus.Types.MEMORY_CREATED, JSONObject().put("id", existing.id).put("type", f.type.name).put("revived", true))
                Log.i(TAG, "MEMORY_REVIVED id=${existing.id} len=${f.content.length}")
                recordChange("revived", f.content, existing.id)
                return JSONObject().put("op", "revived").put("id", existing.id).put("content", f.content)
            }
            // P4.11 已过期的临时状态或带 TTL 的重复写入：刷新有效期，而不是当作重复忽略
            val nowEx = System.currentTimeMillis()
            val expired = existing.expiresAt != null && existing.expiresAt!! <= nowEx
            if (expired || f.ttlMs > 0) {
                val refreshed = existing.copy(
                    expiresAt = if (f.ttlMs > 0) nowEx + f.ttlMs else null,
                    keywords = if (f.keywords.isNotBlank()) f.keywords else existing.keywords,
                    updatedAt = nowEx,
                    version = existing.version + 1,
                )
                if (repos.memories.update(refreshed)) {
                    recordChange("updated", f.content, existing.id)
                    Log.i(TAG, "MEMORY_REFRESHED id=${existing.id} ttl=${f.ttlMs}")
                    return JSONObject().put("op", "updated").put("id", existing.id).put("content", f.content).put("refreshed", true)
                }
            }
            return JSONObject().put("op", "duplicate").put("id", existing.id).put("content", f.content)
        }
        val now = System.currentTimeMillis()
        val deviceId = DeviceIdentity.deviceId(appCtx)
        val m = Memory(
            userId = DEFAULT_USER_ID,
            assistantId = com.deskpet.eyes.core.domain.DEFAULT_ASSISTANT_ID,
            sourceDeviceId = deviceId,
            type = f.type,
            content = f.content,
            keywords = f.keywords,
            importance = f.importance,
            confidence = 1f,
            confirmed = true,
            createdAt = now,
            updatedAt = now,
            expiresAt = if (f.ttlMs > 0) now + f.ttlMs else null,
            visibility = if (shared) MemoryScope.HOUSEHOLD_SHARED else MemoryScope.LOCAL_ONLY,
        )
        val ok = repos.memories.insert(m)
        if (!ok) return JSONObject().put("op", "insert_failed").put("content", f.content)
        if (sourceRef.isNotEmpty()) repos.memories.addSource(m.id, "message", sourceRef, f.content)
        prefs.edit().putString("last_memory_id", m.id).apply()
        EventBus.emit(EventBus.Types.MEMORY_CREATED, JSONObject().put("id", m.id).put("type", m.type.name))
        recordChange("created", m.content, m.id)
        if (f.profileKey != null && f.profileValue != null) {
            // 同一画像键的旧记忆归档，避免冲突
            repos.profiles.all().filter { it.key == f.profileKey && it.sourceMemoryId != null && it.sourceMemoryId != m.id }
                .forEach { old ->
                    old.sourceMemoryId?.let { oldId ->
                        repos.memories.get(oldId)?.takeIf { it.status == MemoryStatus.ACTIVE }?.let {
                            repos.memories.update(it.copy(status = MemoryStatus.ARCHIVED, updatedAt = now, version = it.version + 1))
                        }
                    }
                }
            repos.profiles.put(f.profileKey, f.profileValue, 1f, m.id)
        }
        return JSONObject().put("op", "created").put("id", m.id).put("content", m.content)
    }

    /** 当前身份作用域是否允许修改这条记忆（R8：禁止跨成员遗忘/修改他人私有或待归属记忆）。 */
    private fun mayModify(memoryId: String): Boolean {
        return try {
            val db = com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase
            db.rawQuery("SELECT owner,owner_pending,status,visibility FROM memories WHERE id=?", arrayOf(memoryId)).use { c ->
                if (!c.moveToFirst()) return false
                val owner = c.getString(0) ?: ""
                val pending = c.getInt(1) != 0
                val status = c.getString(2) ?: "ACTIVE"
                // Phase 9.8.1 P0-5：家庭共享记忆全体家庭成员可维护（修正/更新/遗忘）
                val shared = c.getString(3) == "HOUSEHOLD_SHARED"
                if (status != "ACTIVE") return false
                if (shared) return true
                val scope = com.deskpet.eyes.core.household.MemoryScopeContext
                if (!scope.identityKnown) owner == "" && pending
                else (owner == scope.currentOwner && !pending) || (owner == "" && !pending)
            }
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 删除一条记忆的原子级联（Phase 6.5.1）：
     * 同一 SQLite 事务内完成 memories 软删除、sync_outbox、user_profiles 清理、关系结束与 history 版本；
     * 提交后再写墓碑、最近变更/向量索引/检索缓存与事件总线。外层已有事务时通过 [defer] 延后副作用到提交后。
     */
    internal fun forgetCascade(
        m: Memory,
        op: String = "forget",
        src: String = "",
        focus: String = "",
        defer: ((() -> Unit) -> Unit)? = null,
    ): Boolean {
        val d = com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).writableDatabase
        val ownTx = !d.inTransaction()
        val now = System.currentTimeMillis()
        val nextVersion = m.version + 1
        var ok = false
        try {
            if (ownTx) d.beginTransaction()
            val n = d.update(
                "memories",
                ContentValues().apply {
                    put("status", "DELETED"); put("deleted_at", now); put("updated_at", now); put("version", nextVersion)
                },
                "id=? AND status='ACTIVE'",
                arrayOf(m.id),
            )
            if (n > 0) {
                try {
                    d.insert("sync_outbox", null, ContentValues().apply {
                        put("entity_type", "memory"); put("entity_id", m.id); put("op", "delete")
                        put("payload", "{\"deleted_at\":$now}"); put("version", nextVersion); put("created_at", now)
                    })
                } catch (_: Exception) {
                }
                try {
                    d.execSQL(
                        "UPDATE user_profiles SET deleted_at=?, updated_at=?, version=version+1 WHERE source_memory_id=? AND deleted_at IS NULL",
                        arrayOf(now, now, m.id),
                    )
                    d.execSQL(
                        "UPDATE user_profiles SET deleted_at=?, updated_at=?, version=version+1 " +
                            "WHERE deleted_at IS NULL AND source_memory_id IS NULL AND value<>'' AND ? LIKE '%' || value || '%'",
                        arrayOf(now, now, m.content),
                    )
                } catch (_: Exception) {
                }
                try {
                    d.execSQL(
                        "UPDATE memory_relations SET status='ENDED', valid_until=?, updated_at=?, version=version+1 " +
                            "WHERE memory_id=? AND status='ACTIVE'",
                        arrayOf(now, now, m.id),
                    )
                } catch (_: Exception) {
                }
                try {
                    MemoryEntityStore(appCtx).recordVersion(
                        m.copy(status = MemoryStatus.DELETED, deletedAt = now, version = nextVersion), op, src,
                    )
                } catch (_: Exception) {
                }
                if (ownTx) d.setTransactionSuccessful()
                ok = true
            }
        } catch (e: Exception) {
            Log.w(TAG, "MEMORY_FORGET_FAIL ${e.javaClass.simpleName}")
            ok = false
        } finally {
            if (ownTx) try { d.endTransaction() } catch (_: Exception) {}
        }
        if (!ok) return false
        val superseded = op == "supersede"
        val sideEffect: () -> Unit = {
            if (focus.isBlank()) recordTombstone(m) else recordTombstoneFocused(m, focus)
            recordChange(if (superseded) "superseded" else "forgotten", m.content, m.id)
            val ev = JSONObject().put("id", m.id)
            if (superseded) ev.put("reason", "superseded")
            EventBus.emit(EventBus.Types.MEMORY_DELETED, ev)
        }
        if (ownTx) sideEffect() else (defer ?: { block: () -> Unit -> block() })(sideEffect)
        return true
    }

    fun forget(query: String): Int {
        val q = query.trim()
        if (q.isEmpty()) return 0
        var hits = repos.memories.search(q, limit = 10)
        if (hits.isEmpty()) {
            // 领域词扩展："我的咖啡偏好" 直接命中咖啡领域偏好
            val domain = MemoryRules.domainOf(q)
            if (domain != null) hits = repos.memories.search(domain, limit = 10)
        }
        var n = 0
        for (m in hits) {
            if (!mayModify(m.id)) continue
            if (forgetCascade(m, "forget", "", q)) n++
        }
        // 即使暂未命中长期记忆，也记录遗忘词：阻止未整理的原始消息/后续提取把已要求遗忘的信息重新带回上下文
        if (n == 0) {
            try {
                recordTombstoneTerms(MemoryRules.tombstoneTermsOf(q))
            } catch (_: Exception) {
            }
        }
        if (n > 0) Log.i(TAG, "MEMORY_FORGET qlen=${q.length} count=$n")
        try {
            com.deskpet.eyes.core.metrics.RuntimeStats.event("mem_forget", meta = JSONObject().put("by", "query").put("count", n))
        } catch (_: Exception) {
        }
        return n
    }

    /** P5.7.1 / 6.4 / 6.5.3：来源消息声纹确认后，把该消息产生的待归属记忆/画像/事件/实体/关系/推论归属给成员，
     *  并把对应临时成员档案及其其它来源消息一并归属；待归属的本人(self:*) 引用改写为该成员自己的稳定 self 实体。 */
    fun claimPendingBySource(sourceRef: String, owner: String): Int {
        if (sourceRef.isBlank() || owner.isBlank()) return 0
        val linkedTemp = try {
            com.deskpet.eyes.core.household.SpeakerProfileStore.get(appCtx).linkTempMemberBySource(sourceRef, owner)
        } catch (_: Exception) {
            null
        }
        val refs = LinkedHashSet<String>()
        refs.add(sourceRef)
        linkedTemp?.sourceMsgIds?.forEach { if (it.isNotBlank()) refs.add(it) }
        val db = try { com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).writableDatabase } catch (_: Exception) { null }
        val selfTarget = try { MemoryEntityStore(appCtx).selfEntity(owner, false).id } catch (_: Exception) { "self:$owner" }
        var totalM = 0
        var totalP = 0
        var totalExtra = 0
        for (ref in refs) {
            val m = try { repos.memories.claimPendingBySource(ref, owner) } catch (_: Exception) { 0 }
            val p = try { repos.profiles.claimPendingBySource(ref, owner) } catch (_: Exception) { 0 }
            var extra = 0
            try {
                extra += MemoryEventStore(appCtx).claimPendingBySource(ref, owner)
            } catch (_: Exception) {
            }
            if (db != null) {
                try {
                    val now = System.currentTimeMillis()
                    for (t in listOf("memory_entities", "memory_relations", "memory_inferences")) {
                        extra += db.update(
                            t,
                            ContentValues().apply { put("owner", owner); put("owner_pending", 0); put("updated_at", now) },
                            "owner_pending=1 AND owner='' AND source_msg_id=?",
                            arrayOf(ref),
                        )
                    }
                    // 待归属的本人引用统一改写成该成员的稳定 self 实体，避免两位成员共用 self:shared 串人
                    val sel = "(SELECT memory_id FROM memory_sources WHERE source_ref=?)"
                    extra += db.update(
                        "memories", ContentValues().apply { put("subject_ref", selfTarget) },
                        "id IN $sel AND subject_ref LIKE 'self:%' AND subject_ref<>?", arrayOf(ref, selfTarget),
                    )
                    extra += db.update(
                        "memory_relations", ContentValues().apply { put("from_entity", selfTarget) },
                        "source_msg_id=? AND from_entity LIKE 'self:%' AND from_entity<>?", arrayOf(ref, selfTarget),
                    )
                    extra += db.update(
                        "memory_relations", ContentValues().apply { put("to_entity", selfTarget) },
                        "source_msg_id=? AND to_entity LIKE 'self:%' AND to_entity<>?", arrayOf(ref, selfTarget),
                    )
                    extra += db.update(
                        "memory_inferences", ContentValues().apply { put("subject_ref", selfTarget) },
                        "source_msg_id=? AND subject_ref LIKE 'self:%' AND subject_ref<>?", arrayOf(ref, selfTarget),
                    )
                    extra += db.update(
                        "memory_inferences", ContentValues().apply { put("object_ref", selfTarget) },
                        "source_msg_id=? AND object_ref LIKE 'self:%' AND object_ref<>?", arrayOf(ref, selfTarget),
                    )
                    // 回填消息说话人（含临时档案的早期来源消息），后续模型决策按来源绑定正确归属
                    try {
                        db.update(
                            "messages", ContentValues().apply { put("speaker", owner) },
                            "uuid=? AND (speaker IS NULL OR speaker='' OR speaker='unknown')", arrayOf(ref),
                        )
                    } catch (_: Exception) {
                    }
                } catch (_: Exception) {
                }
            }
            totalM += m
            totalP += p
            totalExtra += extra
        }
        if (totalM > 0 || totalP > 0 || totalExtra > 0 || linkedTemp != null) {
            Log.i(TAG, "MEMORY_CLAIM refs=${refs.size} memories=$totalM profiles=$totalP extra=$totalExtra temp=${linkedTemp != null} owner_len=${owner.length}")
        }
        return totalM
    }

    fun forgetById(id: String): Int {
        if (!mayModify(id)) return 0
        val m = repos.memories.get(id) ?: return 0
        if (m.status != MemoryStatus.ACTIVE) return 0
        if (!forgetCascade(m, "forget", "")) return 0
        Log.i(TAG, "MEMORY_FORGET_BY_ID id=$id")
        try {
            com.deskpet.eyes.core.metrics.RuntimeStats.event("mem_forget", meta = JSONObject().put("by", "id").put("count", 1))
        } catch (_: Exception) {
        }
        return 1
    }

    /** 本机记忆管理界面（设备所有者视角）删除：走同一原子级联，避免画像/关系/索引残留。 */
    fun forgetFromUi(id: String): Int {
        val m = repos.memories.getAny(id) ?: return 0
        if (m.status != MemoryStatus.ACTIVE) return 0
        if (!forgetCascade(m, "forget", "")) return 0
        Log.i(TAG, "MEMORY_FORGET_UI id=$id")
        return 1
    }

    /** 「刚才说错了」：遗忘最近一条自动提取的记忆，并回滚它关联的画像。 */
    fun forgetLast(): Int {
        val id = prefs.getString("last_memory_id", null) ?: return 0
        if (!mayModify(id)) return 0
        val m = repos.memories.get(id) ?: return 0
        if (m.status != MemoryStatus.ACTIVE) return 0
        val ok = forgetCascade(m, "forget", "")
        if (ok) prefs.edit().remove("last_memory_id").apply()
        return if (ok) 1 else 0
    }

    fun updateMemory(id: String, newContent: String): Boolean {
        if (!mayModify(id)) return false
        val m = repos.memories.get(id) ?: return false
        val content = newContent.trim().take(200)
        if (content.isEmpty()) return false
        val domain = MemoryRules.domainOf(content)
        val kw = LinkedHashSet<String>()
        kw.addAll(MemoryRules.keywordsOf(content).split(",").filter { it.isNotBlank() })
        if (domain != null) kw.add(domain)
        val updated = m.copy(
            content = content, keywords = kw.take(12).joinToString(","),
            updatedAt = System.currentTimeMillis(), version = m.version + 1,
        )
        val d = com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).writableDatabase
        val ownTx = !d.inTransaction()
        var ok = false
        try {
            if (ownTx) d.beginTransaction()
            ok = repos.memories.update(updated)
            if (ok) {
                // 历史版本
                try {
                    val es = MemoryEntityStore(appCtx)
                    es.recordVersion(m, "manual_old", "")
                    es.recordVersion(updated, "manual_update", "")
                } catch (_: Exception) {
                }
                // 更新关联画像值（若该记忆是画像来源）
                for (f in repos.profiles.all()) {
                    if (f.sourceMemoryId == id) {
                        val v = if (content.startsWith("用户喜欢")) content.removePrefix("用户喜欢") else content
                        repos.profiles.put(f.key, v, 1f, id)
                    }
                }
                if (ownTx) d.setTransactionSuccessful()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MEMORY_UPDATE_FAIL ${e.javaClass.simpleName}")
            ok = false
        } finally {
            if (ownTx) try { d.endTransaction() } catch (_: Exception) {}
        }
        if (ok) {
            // 旧内容进墓碑，防止旧值从历史记录/摘要里被重新提起
            recordTombstone(m)
            EventBus.emit(EventBus.Types.MEMORY_UPDATED, JSONObject().put("id", id))
            Log.i(TAG, "MEMORY_UPDATED id=$id len=${content.length}")
            // 同步：向量索引 + 检索缓存失效（R7）
            recordChange("updated", content, id)
        }
        return ok
    }

    /** 找同类型且语义相近的活跃记忆（物品位置按物品、临时状态只保留一条）。 */
    private fun findSimilarActive(f: ExtractedFact): Memory? {
        if (f.type == MemoryType.PREFERENCE) return null
        val actives = try {
            repos.memories.listActive(limit = 1000)
        } catch (_: Exception) {
            return null
        }
        if (f.type == MemoryType.TEMPORARY) {
            return actives.firstOrNull { it.type == MemoryType.TEMPORARY && it.content != f.content }
        }
        val tokens = f.keywords.split(",").map { it.trim() }.filter { it.length >= 2 }.toSet()
        if (tokens.isEmpty()) return null
        return actives.firstOrNull { m ->
            if (m.type != f.type || m.content == f.content) {
                false
            } else if (f.type == MemoryType.ITEM_LOCATION) {
                val item = itemOf(f.content)
                item != null && m.content.contains(item)
            } else {
                val mt = m.keywords.split(",").map { it.trim() }.filter { it.length >= 2 }.toSet()
                mt.intersect(tokens).size >= 3
            }
        }
    }

    private fun itemOf(content: String): String? =
        Regex("用户的(.{1,8}?)放在").find(content)?.groupValues?.get(1)

    // ---------------- 墓碑（遗忘后过滤历史/摘要） ----------------

    fun recordTombstone(m: Memory) {
        recordTombstoneTerms(MemoryRules.tombstoneTermsOf(m.content, m.keywords))
    }

    /**
     * 遗忘时记录墓碑：优先使用用户明确指向的内容（如“花生”）做墓碑词，
     * 避免把整句里的抽象词（健康/确认/约束等）都记为墓碑导致误拦无关的新记忆。
     */
    fun recordTombstoneFocused(m: Memory, focus: String) {
        val f = focus.trim()
        if (f.isNotEmpty()) recordTombstoneTerms(MemoryRules.tombstoneTermsOf(f))
        else recordTombstone(m)
    }

    fun recordTombstoneTerms(terms: List<String>) {
        if (terms.isEmpty()) return
        val cur = tombstoneTerms().toMutableList()
        for (t in terms) {
            if (t.length >= 2 && t !in MemoryRules.let { setOf("用户", "喜欢", "不喜欢", "现在", "目前", "其实", "偏好") }) {
                cur.remove(t)
                cur.add(t)
            }
        }
        val trimmed = if (cur.size > 120) cur.takeLast(120) else cur
        prefs.edit().putString("tombstone_terms", JSONArray(trimmed).toString()).apply()
    }

    fun tombstoneTerms(): List<String> = try {
        val arr = JSONArray(prefs.getString("tombstone_terms", "[]"))
        val out = ArrayList<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.isNotBlank()) out.add(s)
        }
        out
    } catch (_: Exception) {
        emptyList()
    }

    fun clearTombstones() {
        prefs.edit().remove("tombstone_terms").apply()
    }

    /**
     * 会话结束后的收尾（由后台线程调用）。
     * Phase 6.4（Review R10）：不再用本地正则批量直写长期记忆；
     * 普通对话的语义提取统一交给 MemoryConsolidator → 云端统一决策（置信来源与历史判断由模型完成），
     * 明确记忆指令在对话当轮已由 processUserMessage 立即处理。这里只生成会话摘要。
     */
    fun onSessionEnd(conversationId: String, sessionId: Long) {
        try {
            if (!isMemoryAllowed()) return
            val msgs = repos.messages.recent(200, conversationId).filter { it.sessionId == sessionId }
            if (msgs.isEmpty()) return
            if (msgs.any { it.text.contains("测试第") && it.role == "user" }) {
                Log.i(TAG, "MEMORY_SKIP mock_or_test")
                return
            }
            if (msgs.size >= 2) generateSummary(conversationId)
        } catch (e: Exception) {
            Log.w(TAG, "MEMORY_SESSION_END_FAIL ${e.javaClass.simpleName}")
        }
    }

    /** 读取某条消息绑定的说话人（异常/未识别返回空，视为待归属）。R1：按 uuid 查询，不用自增 id。 */
    fun messageSpeaker(messageId: String): String = try {
        com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT speaker FROM messages WHERE uuid=?", arrayOf(messageId),
        ).use { c ->
            if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() && it != "unknown" } ?: "" else ""
        }
    } catch (_: Exception) {
        ""
    }

    private fun alreadyProcessed(ref: String): Boolean = try {
        com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT 1 FROM memory_sources WHERE source_ref=? LIMIT 1", arrayOf(ref),
        ).use { it.moveToFirst() }
    } catch (_: Exception) {
        false
    }

    /** 本地规则摘要：取关键几轮对话拼接，过滤已遗忘内容，控制长度，不调用模型。 */
    fun generateSummary(conversationId: String): String {
        val tombstones = tombstoneTerms()
        val msgs = repos.messages.ofConversation(conversationId, 40)
        if (msgs.isEmpty()) return ""
        val users = msgs.filter { it.role == "user" && !containsTombstone(it.text, tombstones) }
            .takeLast(4).map { it.text.take(60) }
        val lastAssistant = msgs.lastOrNull { it.role == "assistant" && !containsTombstone(it.text, tombstones) }?.text?.take(80) ?: ""
        val summary = buildString {
            if (users.isNotEmpty()) append("用户提到：").append(users.joinToString("；"))
            if (lastAssistant.isNotEmpty()) append("。助手回应：").append(lastAssistant)
        }.take(300)
        repos.conversations.saveSummary(conversationId, summary, MemoryRules.keywordsOf(users.joinToString(" ")), msgs.size.toLong())
        Log.i(TAG, "SUMMARY_SAVED conv=$conversationId len=${summary.length}")
        return summary
    }

    internal fun containsTombstone(text: String, tombstones: List<String>): Boolean =
        MemoryRules.isTombstoned(text, tombstones)

    /** 导出结构化 JSON（不含 API Key / 录音等敏感凭证）。 */
    fun exportJson(): JSONObject {
        val memories = JSONArray()
        for (m in repos.memories.listActive(limit = 1000)) {
            memories.put(JSONObject().apply {
                put("id", m.id); put("type", m.type.name); put("content", m.content)
                put("keywords", m.keywords); put("importance", m.importance)
                put("visibility", m.visibility.name); put("created_at", m.createdAt); put("updated_at", m.updatedAt)
            })
        }
        val profile = JSONArray()
        for (f in repos.profiles.all()) profile.put(JSONObject().put("key", f.key).put("value", f.value).put("confidence", f.confidence))
        val convs = JSONArray()
        for (c in repos.conversations.listRecent(100)) {
            val msgs = JSONArray()
            for (m in repos.messages.ofConversation(c.id, 200)) {
                msgs.put(JSONObject().put("role", m.role).put("text", m.text).put("ts", m.createdAt))
            }
            convs.put(JSONObject().put("id", c.id).put("created_at", c.createdAt).put("updated_at", c.updatedAt).put("messages", msgs))
        }
        return JSONObject()
            .put("schema_version", 2)
            .put("exported_at", System.currentTimeMillis())
            .put("device_id", DeviceIdentity.deviceId(appCtx))
            .put("memories", memories)
            .put("profile", profile)
            .put("conversations", convs)
    }

    companion object {
        private const val TAG = "DeskPetVoice"

        /** 中文口语/同义表达扩展组（用于本地快速检索，不调用模型）。 */
        private val SYNONYM_GROUPS: List<Set<String>> = listOf(
            setOf("钥匙", "锁匙", "开门", "门禁卡", "门卡"),
            setOf("放", "搁", "收", "摆", "存", "位置", "在哪", "哪里", "哪儿"),
            setOf("项目", "工程", "板子", "方案", "系统", "代码", "需求", "开发", "搞"),
            setOf("旅游", "旅行", "度假", "出去玩", "出游", "假期", "行程", "放假"),
            setOf("猫", "猫咪", "小猫", "狗", "狗狗", "宠物"),
            setOf("妈妈", "妈", "母亲", "爸爸", "爸", "父亲", "家人"),
            setOf("老婆", "妻子", "爱人", "老公", "丈夫"),
            setOf("喜欢", "爱吃", "爱喝", "偏好", "口味"),
            setOf("不喜欢", "讨厌", "不爱", "忌口"),
            setOf("累", "疲惫", "加班", "忙", "困"),
            setOf("电脑", "主机", "机器", "台式机"),
            setOf("手机", "电话"),
            setOf("充电器", "充电线", "充电头", "数据线"),
            setOf("药", "吃药", "药品"),
        )

        private val STOPWORDS: Set<String> = setOf(
            "我", "我的", "你", "你的", "他", "她", "它", "我们", "之前", "以前", "刚才", "那个", "这个",
            "什么", "怎么", "为什么", "哪个", "哪儿", "哪里", "谁", "多少", "几", "什么时候", "来着",
            "请问", "还记得", "记得", "一下", "一个", "把", "被", "在", "是", "有", "的", "了", "吗", "呢",
            "啊", "呀", "吧", "过", "呢", "事情", "东西", "时候", "那", "这", "我前几天", "前几天",
            "一直", "搞的", "什么来着", "放在哪", "放哪", "哪里来着", "去哪儿", "去哪",
        )

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
