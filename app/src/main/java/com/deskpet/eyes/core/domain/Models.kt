package com.deskpet.eyes.core.domain

import java.util.UUID

/**
 * Phase 3 统一领域模型。
 *
 * 约定：
 * - 所有主键为全局唯一 UUID 字符串（跨设备同步可用），旧表自增 id 保留用于兼容。
 * - 所有时间字段为 UTC 毫秒（System.currentTimeMillis），展示时再按设备时区转换。
 * - 所有可同步实体带 version / deleted_at / schema_version，删除采用软删除（墓碑）。
 */
object Ids {
    fun newId(): String = UUID.randomUUID().toString()
}

enum class MemoryType {
    BASIC_INFO, PREFERENCE, HABIT, INTEREST, RELATIONSHIP, PROJECT, EVENT, GOAL, EXPLICIT_MEMORY,
    /** P4.7 物品位置（钥匙放玄关、充电器在书房…） */
    ITEM_LOCATION,
    /** P4.7 临时状态（正在开会/在忙/在加班），带过期时间，不作为长期事实 */
    TEMPORARY,

    /** Phase 6.2.5：带时间线的情景记忆（事件发生过程/结果） */
    EPISODIC,

    /** Phase 6.2.5：朵朵自身记忆（自我偏好、承诺、身份设定） */
    SELF_MEMORY;

    companion object {
        fun from(raw: String?): MemoryType =
            entries.firstOrNull { it.name.equals(raw, ignoreCase = true) } ?: EXPLICIT_MEMORY
    }
}

enum class MemoryScope { LOCAL_ONLY, USER_SHARED, HOUSEHOLD_SHARED }

/**
 * 记忆状态：
 * - ACTIVE：当前有效事实；
 * - SUPERSEDED：被新事实取代（保留历史与有效时间，不参与当前检索，也不算遗忘）；
 * - ARCHIVED：归档（非当前事实，例如旧画像来源）；
 * - DELETED：用户明确遗忘（墓碑，不得被后台整理复活）。
 */
enum class MemoryStatus { ACTIVE, SUPERSEDED, ARCHIVED, DELETED }

enum class DeviceRole {
    DESKTOP_PET, MOBILE_APP, SMART_SPEAKER, DESKTOP_COMPUTER, WEB_CLIENT, ROBOT, IOT_DEVICE;

    val wire: String get() = name.lowercase()
}

/** 长期记忆条目。content 只保存已确认事实，不保存模型猜测。 */
data class Memory(
    val id: String = Ids.newId(),
    val userId: String = DEFAULT_USER_ID,
    val assistantId: String = DEFAULT_ASSISTANT_ID,
    val sourceDeviceId: String = "",
    val type: MemoryType = MemoryType.EXPLICIT_MEMORY,
    val content: String,
    val keywords: String = "",
    val importance: Float = 0.5f,
    val confidence: Float = 1f,
    val confirmed: Boolean = true,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastUsedAt: Long = 0L,
    val expiresAt: Long? = null,
    val status: MemoryStatus = MemoryStatus.ACTIVE,
    val visibility: MemoryScope = MemoryScope.LOCAL_ONLY,
    val version: Int = 1,
    val deletedAt: Long? = null,
    val schemaVersion: Int = SCHEMA_VERSION,
    /** Phase 6.4：事实主体（实体 id 或 SELF / 待解析名字）。 */
    val subjectRef: String = "SELF",
    /** Phase 6.4：归一化谓词（如 likes / birthday / location / employer）。 */
    val predicate: String = "",
    /** Phase 6.4：客体引用（实体 id 或属性值引用）。 */
    val objectRef: String = "",
    /** Phase 6.4：证据类型（USER_STATED/USER_CONFIRMED/OBSERVED/INFERRED/UNCONFIRMED）。 */
    val evidenceType: String = "USER_STATED",
    /** 生效时间（0=记录时间）。 */
    val validFrom: Long = 0L,
    /** 失效时间（0=仍有效）。 */
    val validUntil: Long = 0L,
    /** 本事实取代的旧事实 id。 */
    val supersedesId: String = "",
    /** 本事实被哪个新事实取代。 */
    val supersededBy: String = "",
    /** Phase 8 Review：owner='' 且 owner_pending=1 的待归属记忆；上下文必须标记归属未知，不等同于家庭共享事实。 */
    val ownerPending: Boolean = false,
)

/** Phase 6.4 通用实体（人物/物品/地点/项目/组织等），id 稳定，不随称呼/关系变化。 */
data class MemoryEntity(
    val id: String,
    val owner: String = "",
    val kind: String = "PERSON",
    val name: String,
    val canonicalName: String = "",
    val attributes: String = "{}",
    val status: String = "ACTIVE",
    val mergedInto: String = "",
    val sourceMsgId: String = "",
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val version: Int = 1,
)

data class MemoryEntityAlias(
    val id: String,
    val entityId: String,
    val alias: String,
    val aliasType: String = "NAME",
    val status: String = "ACTIVE",
    val validFrom: Long = 0L,
    val validUntil: Long = 0L,
    val sourceMsgId: String = "",
)

data class MemoryRelation(
    val id: String,
    val owner: String = "",
    val fromEntity: String,
    val relation: String,
    val toEntity: String,
    val label: String = "",
    val status: String = "ACTIVE",
    val validFrom: Long = 0L,
    val validUntil: Long = 0L,
    val sourceMsgId: String = "",
    val evidenceType: String = "USER_STATED",
    val confidence: Float = 0.8f,
    val memoryId: String = "",
)

data class MemoryInference(
    val id: String,
    val owner: String = "",
    val subjectRef: String = "",
    val predicate: String = "",
    val objectRef: String = "",
    val inference: String,
    val basisIds: String = "",
    val confidence: Float = 0.5f,
    val status: String = "UNCONFIRMED",
    val sourceMsgId: String = "",
    val createdAt: Long = 0L,
)

/** Phase 6.4 事实证据类型（程序校验，模型不得用推论冒充已确认事实）。 */
object EvidenceTypes {
    const val USER_STATED = "USER_STATED"
    const val USER_CONFIRMED = "USER_CONFIRMED"
    const val OBSERVED = "OBSERVED"
    const val INFERRED = "INFERRED"
    const val UNCONFIRMED = "UNCONFIRMED"
    val ALL = setOf(USER_STATED, USER_CONFIRMED, OBSERVED, INFERRED, UNCONFIRMED)
    fun isConfirmed(t: String): Boolean = t == USER_STATED || t == USER_CONFIRMED || t == OBSERVED
    fun normalize(raw: String?): String {
        val t = (raw ?: "").trim().uppercase()
        if (t in ALL) return t
        // 兼容中文枚举（部分本地模型/评测会输出中文）
        return when {
            t.contains("确认") -> USER_CONFIRMED
            t.contains("用户") || t.contains("陈述") -> USER_STATED
            t.contains("观察") -> OBSERVED
            t.contains("推论") || t.contains("推测") || t.contains("推断") -> INFERRED
            t.contains("待确认") || t.contains("未确认") -> UNCONFIRMED
            else -> UNCONFIRMED
        }
    }
}

/** 用户画像事实（key -> value），由已确认记忆汇总而来。 */
data class ProfileFact(
    val id: String = Ids.newId(),
    val userId: String = DEFAULT_USER_ID,
    val key: String,
    val value: String,
    val confidence: Float = 1f,
    val confirmed: Boolean = true,
    val sourceMemoryId: String? = null,
    val updatedAt: Long = System.currentTimeMillis(),
    val version: Int = 1,
    val deletedAt: Long? = null,
    /** Phase 8 Review：待归属画像（归属未知，不等同于家庭共享画像）。 */
    val ownerPending: Boolean = false,
)

data class Conversation(
    val id: String = Ids.newId(),
    val userId: String = DEFAULT_USER_ID,
    val assistantId: String = DEFAULT_ASSISTANT_ID,
    val householdId: String = DEFAULT_HOUSEHOLD_ID,
    val title: String = "",
    val status: String = "active",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val version: Int = 1,
    val deletedAt: Long? = null,
)

/** 一次模型连接（旧 sessions 表的新模型视图）。 */
data class ConversationSession(
    val id: String = Ids.newId(),
    val conversationId: String,
    val deviceId: String,
    val model: String,
    val startedAt: Long = System.currentTimeMillis(),
    val endedAt: Long? = null,
)

data class ConversationSummary(
    val id: String = Ids.newId(),
    val conversationId: String,
    val summary: String,
    val keywords: String = "",
    val coveredUntilMessageId: Long = 0L,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val version: Int = 1,
    val deletedAt: Long? = null,
)

data class Message(
    val id: String = Ids.newId(),
    val conversationId: String,
    val sessionId: Long = -1L,
    val role: String,
    val text: String,
    val createdAt: Long = System.currentTimeMillis(),
    val version: Int = 1,
    val deletedAt: Long? = null,
)

/** 统一事件（低/中频业务事件，不承载原始音频、视频帧、动画帧）。 */
data class PetEvent(
    val eventId: String = Ids.newId(),
    val eventType: String,
    val sourceDeviceId: String = "",
    val targetDeviceId: String = "",
    val userId: String = DEFAULT_USER_ID,
    val assistantId: String = DEFAULT_ASSISTANT_ID,
    val timestamp: Long = System.currentTimeMillis(),
    val payload: String = "{}",
    val schemaVersion: Int = SCHEMA_VERSION,
    val correlationId: String = "",
)

data class DeviceInfo(
    val id: String,
    val role: DeviceRole,
    val name: String,
    val capabilitiesJson: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val version: Int = 1,
)

data class TaskItem(
    val id: String = Ids.newId(),
    val userId: String = DEFAULT_USER_ID,
    val title: String,
    val detail: String = "",
    val status: String = "open",
    val dueAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val version: Int = 1,
    val deletedAt: Long? = null,
)

data class Reminder(
    val id: String = Ids.newId(),
    val taskId: String? = null,
    val message: String,
    val triggerAt: Long,
    val repeatRule: String = "",
    val status: String = "pending",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val version: Int = 1,
    val deletedAt: Long? = null,
)

data class ToolDefinition(
    val id: String = Ids.newId(),
    val name: String,
    val description: String,
    val paramsSchema: String = "{}",
    val permission: String = "local",
    val timeoutMs: Int = 3000,
    val confirmPolicy: String = "none",
    val enabled: Boolean = true,
)

data class UsageRecord(
    val id: String = Ids.newId(),
    val sessionId: String = "",
    val conversationId: String = "",
    val model: String = "",
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val totalTokens: Int = 0,
    val costStatus: String = "UNKNOWN",
    val createdAt: Long = System.currentTimeMillis(),
)

const val SCHEMA_VERSION = 2
const val DEFAULT_USER_ID = "local-user"
const val DEFAULT_ASSISTANT_ID = "xiaoqi"
const val DEFAULT_HOUSEHOLD_ID = "local-household"
