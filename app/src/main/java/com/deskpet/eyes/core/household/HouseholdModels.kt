package com.deskpet.eyes.core.household

import org.json.JSONObject

/**
 * P5.0 家庭成员身份模型。
 *
 * 当前家庭固定两位成员（OWNER_MALE / OWNER_FEMALE），架构允许后续扩展更多成员：
 * SpeakerId 为稳定 ID（持久化/同步用），成员显示信息见 [MemberInfo]。
 * UNKNOWN 表示无法确认身份，不强行二选一。
 */
enum class SpeakerId(val id: String) {
    OWNER_MALE("owner_male"),
    OWNER_FEMALE("owner_female"),
    UNKNOWN("unknown");

    companion object {
        fun from(raw: String?): SpeakerId =
            entries.firstOrNull { it.id == raw } ?: UNKNOWN

        /** 解析模型/用户给出的收件人描述（ID、称呼、代词）。 */
        fun resolve(raw: String?, roster: List<MemberInfo>, speaker: SpeakerId): SpeakerId {
            val t = raw?.trim()?.lowercase() ?: return UNKNOWN
            if (t.isEmpty()) return UNKNOWN
            // 直接 ID
            entries.firstOrNull { it.id == t }?.let { return it }
            // 代词：「他/他(说话人以外)/对方/另一半」→ 另一个人；「我」→ 当前说话人
            if (t == "me" || t == "self" || t == "我" || t == "自己") return speaker
            if (t == "other" || t == "him" || t == "her" || t == "他" || t == "她" || t == "对方" ||
                t == "另一位" || t == "另一半" || t == "家里人" || t == "那个人"
            ) {
                return roster.firstOrNull { it.speakerId != SpeakerId.UNKNOWN && it.speakerId != speaker }?.speakerId ?: UNKNOWN
            }
            // 按成员姓名/昵称/相互称呼匹配
            for (m in roster) {
                val names = listOf(m.name, m.nickname, m.callName, m.speakerId.id).filter { it.isNotBlank() }
                if (names.any { it.lowercase() == t }) return m.speakerId
            }
            return UNKNOWN
        }
    }
}

/** 成员显示信息（非敏感，SharedPreferences 存储）。 */
data class MemberInfo(
    val speakerId: SpeakerId,
    val name: String,
    val nickname: String,
    val callName: String,
    val registered: Boolean,
    val segments: Int,
    val updatedAt: Long,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("speaker_id", speakerId.id)
        .put("name", name)
        .put("nickname", nickname)
        .put("call_name", callName)
        .put("registered", registered)
        .put("segments", segments)
        .put("updated_at", updatedAt)
}

/**
 * 一轮说话人识别结果。只包含统计与判定信息，绝不含原始声纹向量。
 * [turnId] 用于异步回调与语音轮次的绑定，防止识别结果串轮。
 */
data class SpeakerTurn(
    val turnId: Int,
    val speakerId: SpeakerId,
    val similarity: Float,
    val runnerUpSimilarity: Float,
    val margin: Float,
    val speechMs: Long,
    val inferMs: Long,
    val startedAtWall: Long,
    val stoppedAtWall: Long,
    val decision: String, // MATCH / UNKNOWN_SHORT / UNKNOWN_MARGIN / UNKNOWN_LOW / NO_REF / DISABLED / ERROR
    /** 每个已注册成员各自的最高相似度（key=成员 id），用于同时呈现两人分数而不是只看最高分。 */
    val scores: Map<String, Float> = emptyMap(),
    /** 声纹推理完成（身份确认）的墙钟时间，用于与首次回答时间对比；0=未识别/无语音。 */
    val identifiedAt: Long = 0L,
) {
    fun toJson(): JSONObject {
        val o = JSONObject()
            .put("turn_id", turnId)
            .put("speaker", speakerId.id)
            .put("similarity", similarity.toDouble())
            .put("runner_up", runnerUpSimilarity.toDouble())
            .put("margin", margin.toDouble())
            .put("speech_ms", speechMs)
            .put("infer_ms", inferMs)
            .put("decision", decision)
            .put("identified_at", identifiedAt)
        if (scores.isNotEmpty()) {
            val s = JSONObject()
            for ((k, v) in scores) s.put(k, v.toDouble())
            o.put("scores", s)
        }
        return o
    }
}

/** 家庭留言（P5.1）。 */
data class HouseholdMessage(
    val id: String,
    val senderId: SpeakerId,
    val recipientId: SpeakerId,
    var content: String,
    val privacy: String,       // NORMAL / PRIVATE
    val priority: Int,         // 0 普通 1 高
    var status: String,        // PENDING/WAITING_TIME/READY/DELIVERING/DELIVERED/ACKNOWLEDGED/CANCELLED/EXPIRED
    val deliverAfter: Long,    // 该时刻之后首次遇到接收人才投递（0=不限）
    val windowStart: Long,     // 指定时间段内遇到才投递（0=不限）
    val windowEnd: Long,
    val expiresAt: Long,       // 过期时间（0=不限）
    val relatedId: String,     // 回复关联的原留言
    var attempts: Int,
    var lastError: String,
    var deliveredAt: Long,
    var ackedAt: Long,
    val deviceId: String,
    val version: Int,
    val createdAt: Long,
    var updatedAt: Long,
    /** 周期投递间隔（毫秒，0=一次性）。投递完成后自动生成下一条。 */
    val repeatMs: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("sender", senderId.id)
        .put("recipient", recipientId.id)
        .put("content", content)
        .put("privacy", privacy)
        .put("priority", priority)
        .put("status", status)
        .put("deliver_after", deliverAfter)
        .put("window_start", windowStart)
        .put("window_end", windowEnd)
        .put("expires_at", expiresAt)
        .put("related_id", relatedId)
        .put("attempts", attempts)
        .put("last_error", lastError)
        .put("delivered_at", deliveredAt)
        .put("acked_at", ackedAt)
        .put("created_at", createdAt)
        .put("updated_at", updatedAt)
        .put("repeat_ms", repeatMs)

    companion object {
        val STATUSES = listOf(
            "PENDING", "WAITING_TIME", "READY", "DELIVERING",
            "DELIVERED", "ACKNOWLEDGED", "CANCELLED", "EXPIRED",
        )
    }
}

/** 投递回执：生成内容 ≠ 播放完成 ≠ 本人确认，各阶段独立留痕。 */
data class HouseholdReceipt(
    val id: String,
    val messageId: String,
    val event: String, // DELIVERED / ACKNOWLEDGED / CANCELLED / FAILED / EXPIRED / CREATED
    val detail: String,
    val createdAt: Long,
)

/**
 * P5.2 记忆归属作用域。
 *
 * owner 取值："" = 家庭共享/历史未归属；owner_male / owner_female = 个人记忆与画像。
 * 读取：个人条目 + 共享条目；写入：当前身份（未确认身份时只能写共享）。
 * 该对象只保存当前身份字符串，不保存任何记忆内容。
 */
object MemoryScopeContext {
    @Volatile var owner: String = ""

    /**
     * P5.7.1：按轮次/线程绑定身份，解决声纹识别与记忆提取的异步竞争。
     * 语音转录在后台线程处理时，用 withScopedOwner(该轮 turnId 对应身份) 包裹，
     * 避免线程执行期间全局 owner 被下一轮切换。
     */
    private val scoped = ThreadLocal<String?>()

    fun <T> withScopedOwner(owner: String, block: () -> T): T {
        val prev = scoped.get()
        scoped.set(owner)
        try {
            return block()
        } finally {
            if (prev == null) scoped.remove() else scoped.set(prev)
        }
    }

    /** 当前生效身份（线程绑定优先，其次全局）。 */
    val currentOwner: String get() = scoped.get() ?: owner

    /** 当前身份是否已确认（未知身份不注入私人信息）。 */
    val identityKnown: Boolean get() = currentOwner.isNotBlank()

    fun reset() {
        owner = ""
    }

    fun allowedOwners(): List<String> {
        val o = currentOwner
        return if (o.isBlank()) listOf("") else listOf("", o)
    }

    fun writeOwner(shared: Boolean): String {
        val o = currentOwner
        return if (shared || o.isBlank()) "" else o
    }

    /** P5.7.1 家庭友好：身份未确认且非共享写入时，先暂存并标记待归属，不丢弃信息。 */
    fun isPendingWrite(shared: Boolean): Boolean = !shared && currentOwner.isBlank()
}
