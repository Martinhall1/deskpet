package com.deskpet.eyes.core.memory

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

    private val NAME = Regex("^(?:我叫|我的名字是|我名字叫)\\s*([\\u4e00-\\u9fa5A-Za-z0-9·]{1,12})")
    private val CALL_ME = Regex("(?:以后|今后)?叫我\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,12})")
    private val DISLIKE = Regex("^(?:其实|不过|嗯)?[，,\\s]*(?:用户)?我?(?:现在|目前)?(?:不太喜欢|不喜欢|不爱|讨厌)\\s*(.+)")
    private val LIKE = Regex("^(?:其实|不过|嗯)?[，,\\s]*(?:用户)?我?(?:现在|目前|如今)?(?:更|最|很|比较|特别|超|挺|也)?喜欢\\s*(.+)")
    private val LIKE_INNER = Regex("^(?:用户)?(?:我)?(?:现在|目前)?(?:更|最|很|比较|特别|超|挺|也)?(?:不喜欢|不太喜欢|不爱|讨厌|喜欢)\\s*(.+)")
    private val DOING = Regex("^我(?:正在|在)做\\s*(.+)")
    private val REMEMBER = Regex("^(?:请|你)?(?:帮我)?(?:记住|记得)\\s*(.+)")
    private val FORGET = Regex("^(?:请|你)?(?:帮我)?(?:忘掉|忘记|别记|不要记|删除记忆)\\s*(.+)")
    private val SENSITIVE = Regex("(密码|验证码|银行卡|信用卡|身份证|api\\s*key|apikey|密钥|口令|支付密码)", RegexOption.IGNORE_CASE)
    private val CORRECTION = Regex("(刚才|刚刚|我)说错了|记错了|说错了")
    private val CORRECTION_CUE = Regex("(其实|现在|目前|如今|更喜欢|改成|换成|改为|不喜欢了|变了)")

    // ---- P4.7 新类型：人物关系 / 物品位置 / 经历 / 项目进展 / 临时状态 / 习惯 / 计划 ----
    private val KIN = "妈妈|妈|爸爸|爸|老婆|老公|妻子|丈夫|女朋友|男友|男朋友|女友|儿子|女儿|弟弟|妹妹|哥哥|姐姐|爷爷|奶奶|姥姥|姥爷|同事|老板|领导|室友|闺蜜"
    private val RELATION_NAME = Regex("我(?:的)?($KIN)(?:叫|名叫|是|名字叫)\\s*([\\u4e00-\\u9fa5A-Za-z0-9·]{1,10})")
    private val PET_NAME = Regex("我(?:养的|家的)?(猫|狗|仓鼠|兔子|鹦鹉)(?:叫|名叫|是)\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,8})")
    private val ITEM = "钥匙|钱包|充电器|充电线|快递|身份证|眼镜|耳机|药|雨伞|伞|护照|遥控器|电池|工具|发票|门禁卡|银行卡|硬盘|U盘"
    private val LOC_VERB = Regex("(?:我的)?($ITEM)(?:放|搁|收|藏)(?:在|到)?\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,12})")
    private val LOC_IN = Regex("(?:我的)?($ITEM)(?:放|搁|收)?在\\s*([\\u4e00-\\u9fa5A-Za-z0-9]{1,12})")
    private val PROGRESS = Regex("(?:我的)?(项目|工作|作业|论文|方案|系统|代码|需求|设计|产品)(?:已经|刚|终于|差不多)?(完成了|做完了|搞定了|上线了|卡住了|遇到问题|延期了|有进展)")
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

        if (CORRECTION.containsMatchIn(text) && text.length <= 12) return ExtractionResult(correction = true)

        val explicit = REMEMBER.find(text)?.let { m -> clean(m.groupValues[1]) }
        if (explicit != null && explicit.length >= 2) {
            // "记住我喜欢喝拿铁" 归类为偏好，便于后续纠正/遗忘
            val innerLike = LIKE_INNER.find(explicit)
            if (innerLike != null && !looksQuestion(explicit)) {
                preferenceFact(innerLike.groupValues[1], isDislike = false, replace = true)?.let { facts.add(it) }
            } else if (domainOf(explicit) != null && explicit.contains("喜欢")) {
                val after = explicit.substringAfter("喜欢", explicit).trim()
                preferenceFact(after.ifBlank { explicit }, isDislike = false, replace = true)?.let { facts.add(it) }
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

    private fun looksQuestion(text: String): Boolean =
        text.contains("什么") || text.contains("哪") || text.contains("谁") || text.contains("多少") ||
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
        "称呼", "母亲", "父亲", "家人", "问题", "事情", "东西",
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

    /** 含这些虚词/数量/人称字的多为跨词边界的碎片二元组，不作为墓碑强匹配词。 */
    private const val TOMBSTONE_BOUNDARY_CHARS = "的了的在是有把被和与及就都也还又很太更最不没会能要想去来上下里外中边这那一二三两第个么吗呢吧啊呀户我你他她们"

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
    private val extractor: MemoryExtractor = RuleMemoryExtractor()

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

    /** 清理超过保留期的记忆（软删除，避免复活）。 */
    fun applyRetention() {
        val days = retentionDays()
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        try {
            val ids = repos.memories.listActive(limit = 1000).filter { it.createdAt < cutoff }.map { it.id }
            for (id in ids) repos.memories.softDelete(id)
            if (ids.isNotEmpty()) Log.i(TAG, "MEMORY_RETENTION deleted=${ids.size} days=$days")
        } catch (_: Exception) {
        }
    }

    /** 处理单条用户消息。返回动作摘要 JSON，便于日志与自动化断言。 */
    fun processUserMessage(text: String, sourceRef: String = ""): JSONObject {
        val result = JSONObject()
        if (!isMemoryAllowed()) return result.put("skipped", "memory_disabled")
        // P5.7.1 家庭友好模式：身份未确认时也提取并暂存有效事实（owner_pending=1），
        // 后续声纹确认 / 姓名介绍自动归属到对应成员，不再直接丢弃有价值的信息。
        // 身份由调用方按 turnId 绑定（MemoryScopeContext.withScopedOwner），避免异步竞争。
        val ex = extractor.extract(text)
        val actions = JSONArray()
        if (ex.rejectedSensitive) {
            Log.i(TAG, "MEMORY_REJECT sensitive")
            return result.put("rejected", "sensitive")
        }
        if (ex.correction) {
            val n = forgetLast()
            actions.put(JSONObject().put("op", "correction").put("forgotten", n))
        }
        for (q in ex.forgetQueries) {
            val n = forget(q)
            actions.put(JSONObject().put("op", "forget").put("query", q).put("count", n))
        }
        for (f in ex.facts) {
            actions.put(saveFact(f, sourceRef))
        }
        result.put("actions", actions)
        if (!com.deskpet.eyes.core.household.MemoryScopeContext.identityKnown && actions.length() > 0) {
            result.put("pending_identity", true)
        }
        if (actions.length() > 0) {
            // P5.2 修复5：只记动作类型计数，不落记忆正文
            val ops = JSONObject()
            for (i in 0 until actions.length()) {
                val op = actions.optJSONObject(i)?.optString("op") ?: "?"
                ops.put(op, ops.optInt(op) + 1)
            }
            Log.i(TAG, "MEMORY_EXTRACT ops=$ops")
        }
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
        val prefFact = parsed.facts.firstOrNull { it.type == MemoryType.PREFERENCE }
        val fact = prefFact ?: ExtractedFact(
            MemoryType.from(typeRaw),
            if (content.startsWith("用户")) content else content,
            keywords = MemoryRules.keywordsOf(content),
            importance = 0.85f,
        )
        val r = saveFact(fact, sourceRef, allowRevive = true, shared = shared)
        val op = r.optString("op")
        val pendingNow = !shared && !com.deskpet.eyes.core.household.MemoryScopeContext.identityKnown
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
     * Phase 6.2.3 统一写入入口：本地 0.6B / 云端 Flash / 用户显式指令的决策都经这里落库。
     * - 身份与归属一律由程序按来源消息声纹绑定，严禁使用模型自报的 owner/证明；
     * - 动作支持 ADD / UPDATE / MERGE / FORGET / SKIP / RESOLVE / PENDING；
     * - 幂等：同一消息来源 + 相同内容去重；墓碑内容不会被重新写入；
     * - 只记录计数与类型，不输出真实记忆正文日志。
     */
    fun applyDecisions(
        decisions: JSONArray,
        defaultSourceRef: String = "",
        origin: String = "cloud",
        defaultOwner: String? = null,
    ): JSONObject {
        if (!isMemoryAllowed()) return JSONObject().put("ok", false).put("error", "memory_disabled")
        val sensitive = Regex("(密码|验证码|银行卡|信用卡|身份证|api\\s?key|apikey|密钥|口令|支付密码)", RegexOption.IGNORE_CASE)
        val counts = JSONObject()
            .put("ok", true).put("created", 0).put("updated", 0).put("forgotten", 0)
            .put("skipped", 0).put("pending", 0).put("failed", 0)
        val tombstones = try { tombstoneTerms() } catch (_: Exception) { emptyList() }
        val engine = try { MemoryDecisionEngine.get(appCtx) } catch (_: Exception) { null }
        val auditList = ArrayList<MemoryDecision>()
        fun inc(k: String) = counts.put(k, counts.optInt(k) + 1)
        for (i in 0 until decisions.length()) {
            val decObj = decisions.optJSONObject(i) ?: continue
            val d = MemoryDecision.fromJson(decObj, defaultSourceRef) ?: continue
            auditList.add(d)
            val ref = d.sourceMessageId
            // 身份绑定：优先来源消息自身声纹，其次调用方指定（批量上下文），绝不采用模型自报身份
            val msgSpeaker = if (ref.isNotBlank()) messageSpeaker(ref) else ""
            val owner = msgSpeaker.ifBlank { defaultOwner ?: "" }
            when (d.action) {
                "SKIP" -> inc("skipped")
                "PENDING" -> {
                    if (d.value.isNotBlank() && engine != null) {
                        engine.storeCandidate(ref, owner, d.copy(action = "PENDING"), status = "PENDING")
                    }
                    inc("pending")
                }
                "FORGET" -> {
                    var n = 0
                    val tid = d.targetMemoryId
                    if (!tid.isNullOrBlank()) n += forgetById(tid)
                    if (n == 0 && d.value.isNotBlank()) n += forget(d.value.take(40))
                    if (n == 0 && d.key.isNotBlank()) n += forget(d.key.take(30))
                    if (n == 0 && d.subject.isNotBlank() && d.subject != "SELF") n += forget(d.subject.take(20))
                    if (n > 0) counts.put("forgotten", counts.optInt("forgotten") + n) else inc("skipped")
                }
                "ADD", "UPDATE", "MERGE", "RESOLVE" -> {
                    val value = d.value.trim().take(200)
                    if (value.isEmpty() || sensitive.containsMatchIn(value)) {
                        inc("failed")
                        continue
                    }
                    if (containsTombstone(value, tombstones)) {
                        inc("skipped")
                        continue
                    }
                    // UPDATE：有合法目标 id（且属于可见归属）时原地更新，保留版本历史
                    val tid = d.targetMemoryId
                    if (d.action == "UPDATE" && !tid.isNullOrBlank()) {
                        val old = try {
                            com.deskpet.eyes.core.household.MemoryScopeContext.withScopedOwner(owner) {
                                repos.memories.get(tid)
                            }
                        } catch (_: Exception) {
                            null
                        }
                        if (old != null && old.status == MemoryStatus.ACTIVE && old.deletedAt == null && old.content != value) {
                            val owned = try {
                                com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase.rawQuery(
                                    "SELECT owner FROM memories WHERE id=?", arrayOf(tid),
                                ).use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" }
                            } catch (_: Exception) {
                                ""
                            }
                            if (owned == owner) {
                                val now = System.currentTimeMillis()
                                val ok = repos.memories.update(
                                    old.copy(
                                        content = value,
                                        keywords = MemoryRules.keywordsOf(value),
                                        importance = maxOf(old.importance, d.importance),
                                        updatedAt = now, version = old.version + 1,
                                    )
                                )
                                if (ok) {
                                    if (ref.isNotBlank()) repos.memories.addSource(old.id, "message", ref, value)
                                    recordChange("updated", value, old.id)
                                    counts.put("updated", counts.optInt("updated") + 1)
                                    continue
                                }
                            }
                        }
                    }
                    val type = decisionType(d.category, d.key, value)
                    val (pk, pv) = decisionProfile(d.category, d.key, value)
                    val subjectKw = if (d.subject.isNotBlank() && d.subject != "SELF") d.subject + "," else ""
                    val f = ExtractedFact(
                        type = type,
                        content = value,
                        keywords = subjectKw + (if (d.key.isNotBlank()) d.key + "," else "") + MemoryRules.keywordsOf(value),
                        importance = d.importance.coerceIn(0.1f, 1f),
                        profileKey = pk,
                        profileValue = pv,
                        replaceOldPreference = d.category == "PREFERENCE" && (d.action == "UPDATE" || d.action == "MERGE"),
                        ttlMs = if (d.category == "TEMPORARY" && d.expiresAt != null) (d.expiresAt - System.currentTimeMillis()).coerceAtLeast(60_000L) else 0L,
                    )
                    val r = com.deskpet.eyes.core.household.MemoryScopeContext.withScopedOwner(owner) {
                        saveFact(f, ref, allowRevive = d.action == "UPDATE" || d.action == "RESOLVE" || origin == "user")
                    }
                    when (r.optString("op")) {
                        "created", "revived" -> counts.put("created", counts.optInt("created") + 1)
                        "updated" -> counts.put("updated", counts.optInt("updated") + 1)
                        "duplicate", "blocked_tombstone" -> inc("skipped")
                        else -> inc("failed")
                    }
                    if (r.optString("op") == "created" || r.optString("op") == "revived" || r.optString("op") == "updated") {
                        // 6.3：计划/事件类决策同步事件时间线，保留进展并标识已完成，避免已解决事项被反复追问
                        if (d.category == "PLAN" || d.category == "EPISODIC" || d.action == "RESOLVE") {
                            try {
                                val es = MemoryEventStore(appCtx)
                                val status = when {
                                    d.action == "RESOLVE" -> EventStatus.DONE
                                    value.contains("回来") || value.contains("完成") || value.contains("结束") ||
                                        value.contains("已经回来") || value.contains("搞定") -> EventStatus.DONE
                                    d.category == "PLAN" && (value.contains("计划") || value.contains("准备") || value.contains("打算")) -> EventStatus.PLANNED
                                    else -> EventStatus.ACTIVE
                                }
                                val title = (if (d.key.isNotBlank()) d.key else value.take(18)).take(60)
                                val series = (if (d.key.isNotBlank()) d.key else (if (d.subject != "SELF") d.subject else title))
                                    .lowercase().replace(Regex("\\s+"), "_").take(40)
                                es.append(
                                    title = title,
                                    status = status,
                                    summary = value.take(120),
                                    seriesKey = series,
                                    source = "USER_STATEMENT",
                                    confidence = d.confidence.coerceAtLeast(0.7f),
                                    importance = d.importance.coerceAtLeast(0.5f),
                                )
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                else -> inc("skipped")
            }
        }
        try {
            if (engine != null && auditList.isNotEmpty()) engine.audit(defaultSourceRef, defaultOwner ?: "", origin, "APPLIED", auditList, 0)
        } catch (_: Exception) {
        }
        Log.i(
            TAG,
            "MEM_DECISIONS origin=$origin n=${decisions.length()} created=${counts.optInt("created")} " +
                "updated=${counts.optInt("updated")} forgotten=${counts.optInt("forgotten")} " +
                "skipped=${counts.optInt("skipped")} pending=${counts.optInt("pending")} failed=${counts.optInt("failed")}",
        )
        if (counts.optInt("created") + counts.optInt("updated") > 0) {
            try {
                com.deskpet.eyes.core.agent.AgentRuntime.get(appCtx).notify("memory_changed")
            } catch (_: Exception) {
            }
        }
        return counts
    }

    private fun decisionType(category: String, key: String, value: String): MemoryType = when (category) {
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
    private fun decisionProfile(category: String, key: String, value: String): Pair<String?, String?> {
        if (category != "PROFILE" && category != "CORE") return null to null
        val k = key.trim()
        val candidates = listOf(
            Triple("姓名", listOf("姓名", "名字", "叫"), listOf("用户的名字是", "用户姓名是", "用户叫", "名字是", "姓名是")),
            Triple("称呼", listOf("称呼", "昵称", "叫我"), listOf("用户希望被称呼为", "用户称呼是", "称呼是")),
            Triple("城市", listOf("城市", "住在", "住址", "居住地"), listOf("用户住在", "用户居住在", "用户的城市是", "城市是")),
            Triple("职业", listOf("职业", "工作"), listOf("用户的职业是", "用户职业是", "用户是做", "职业是")),
            Triple("生日", listOf("生日"), listOf("用户的生日是", "用户生日是", "生日是")),
            Triple("过敏", listOf("过敏"), listOf("用户对", "用户过敏原", "过敏原")),
        )
        for ((profileKey, keys, prefixes) in candidates) {
            if (keys.any { k.contains(it) } || (category == "PROFILE" && prefixes.any { value.startsWith(it) })) {
                var v = value
                for (p in prefixes) if (v.startsWith(p)) { v = v.removePrefix(p); break }
                v = v.trim().trim('。', '，', ',', '.', '！', '!').take(40)
                if (profileKey == "过敏" && v.endsWith("过敏")) v = v.removeSuffix("过敏")
                if (profileKey == "姓名" && (v.contains("叫") || v.length > 12)) return null to null
                if (v.length !in 1..20) return null to null
                return profileKey to v
            }
        }
        return null to null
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
                if (repos.memories.softDelete(old.id)) {
                    recordTombstone(old)
                    for (p in repos.profiles.all()) {
                        if (p.sourceMemoryId == old.id) repos.profiles.remove(p.key)
                    }
                    Log.i(TAG, "MEMORY_SUPERSEDED old_len=${old.content.length} new_len=${f.content.length}")
                    recordChange("superseded", old.content, old.id)
                    EventBus.emit(EventBus.Types.MEMORY_DELETED, JSONObject().put("id", old.id).put("reason", "superseded"))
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
            if (repos.memories.softDelete(m.id)) {
                n++
                recordTombstone(m)
                recordChange("forgotten", m.content, m.id)
                for (f in repos.profiles.all()) {
                    if (f.sourceMemoryId == m.id) repos.profiles.remove(f.key)
                }
                EventBus.emit(EventBus.Types.MEMORY_DELETED, JSONObject().put("id", m.id))
            }
        }
        if (n > 0) Log.i(TAG, "MEMORY_FORGET qlen=${q.length} count=$n")
        return n
    }

    /** P5.7.1：来源消息声纹确认后，把该消息产生的待归属记忆/画像归属给成员（解决身份迟到竞态）。 */
    fun claimPendingBySource(sourceRef: String, owner: String): Int {
        if (sourceRef.isBlank() || owner.isBlank()) return 0
        val m = try {
            repos.memories.claimPendingBySource(sourceRef, owner)
        } catch (_: Exception) {
            0
        }
        val p = try {
            repos.profiles.claimPendingBySource(sourceRef, owner)
        } catch (_: Exception) {
            0
        }
        if (m > 0 || p > 0) Log.i(TAG, "MEMORY_CLAIM memories=$m profiles=$p owner_len=${owner.length}")
        return m
    }

    fun forgetById(id: String): Int {
        val m = repos.memories.get(id) ?: return 0
        if (m.status != MemoryStatus.ACTIVE) return 0
        if (!repos.memories.softDelete(id)) return 0
        recordTombstone(m)
        recordChange("forgotten", m.content, m.id)
        for (f in repos.profiles.all()) {
            if (f.sourceMemoryId == id) repos.profiles.remove(f.key)
        }
        EventBus.emit(EventBus.Types.MEMORY_DELETED, JSONObject().put("id", id))
        Log.i(TAG, "MEMORY_FORGET_BY_ID id=$id")
        return 1
    }

    /** 「刚才说错了」：遗忘最近一条自动提取的记忆，并回滚它关联的画像。 */
    fun forgetLast(): Int {
        val id = prefs.getString("last_memory_id", null) ?: return 0
        val m = repos.memories.get(id) ?: return 0
        if (m.status != MemoryStatus.ACTIVE) return 0
        val ok = repos.memories.softDelete(id)
        if (ok) {
            recordTombstone(m)
            recordChange("forgotten", m.content, m.id)
            for (f in repos.profiles.all()) {
                if (f.sourceMemoryId == id) repos.profiles.remove(f.key)
            }
            prefs.edit().remove("last_memory_id").apply()
            EventBus.emit(EventBus.Types.MEMORY_DELETED, JSONObject().put("id", id).put("reason", "correction"))
        }
        return if (ok) 1 else 0
    }

    fun updateMemory(id: String, newContent: String): Boolean {
        val m = repos.memories.get(id) ?: return false
        val content = newContent.trim().take(200)
        if (content.isEmpty()) return false
        // 旧内容进墓碑，防止旧值从历史记录/摘要里被重新提起
        recordTombstone(m)
        val domain = MemoryRules.domainOf(content)
        val kw = LinkedHashSet<String>()
        kw.addAll(MemoryRules.keywordsOf(content).split(",").filter { it.isNotBlank() })
        if (domain != null) kw.add(domain)
        val updated = m.copy(
            content = content, keywords = kw.take(12).joinToString(","),
            updatedAt = System.currentTimeMillis(), version = m.version + 1,
        )
        val ok = repos.memories.update(updated)
        if (ok) {
            // 更新关联画像值（若该记忆是画像来源）
            for (f in repos.profiles.all()) {
                if (f.sourceMemoryId == id) {
                    val v = if (content.startsWith("用户喜欢")) content.removePrefix("用户喜欢") else content
                    repos.profiles.put(f.key, v, 1f, id)
                }
            }
            EventBus.emit(EventBus.Types.MEMORY_UPDATED, JSONObject().put("id", id))
            Log.i(TAG, "MEMORY_UPDATED id=$id len=${content.length}")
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

    /** 会话结束后的异步批处理（由后台线程调用）。 */
    fun onSessionEnd(conversationId: String, sessionId: Long) {
        try {
            if (!isMemoryAllowed()) return
            val msgs = repos.messages.recent(200, conversationId).filter { it.sessionId == sessionId }
            if (msgs.isEmpty()) return
            if (msgs.any { it.text.contains("测试第") && it.role == "user" }) {
                Log.i(TAG, "MEMORY_SKIP mock_or_test")
                return
            }
            val tombstones = tombstoneTerms()
            for (m in msgs) {
                if (m.role != "user") continue
                // 已遗忘主题的旧消息不再参与批处理提取，避免被摘要/历史重新恢复
                if (containsTombstone(m.text, tombstones)) continue
                val ref = m.id
                if (alreadyProcessed(ref)) continue
                // 按该条消息自身归属的身份处理（未知则待归属），不沿用会话最后一位说话人
                val spk = messageSpeaker(ref)
                com.deskpet.eyes.core.household.MemoryScopeContext.withScopedOwner(spk) {
                    processUserMessage(m.text, ref)
                }
            }
            if (msgs.size >= 2) generateSummary(conversationId)
        } catch (e: Exception) {
            Log.w(TAG, "MEMORY_SESSION_END_FAIL ${e.javaClass.simpleName}")
        }
    }

    /** 读取某条消息绑定的说话人（异常/未识别返回空，视为待归属）。 */
    fun messageSpeaker(messageId: String): String = try {
        com.deskpet.eyes.core.data.DeskPetDb.get(appCtx).readableDatabase.rawQuery(
            "SELECT speaker FROM messages WHERE id=?", arrayOf(messageId),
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

    private fun containsTombstone(text: String, tombstones: List<String>): Boolean =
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
