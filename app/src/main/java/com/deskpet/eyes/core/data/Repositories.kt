package com.deskpet.eyes.core.data

import com.deskpet.eyes.core.domain.Conversation
import com.deskpet.eyes.core.domain.ConversationSummary
import com.deskpet.eyes.core.domain.DEFAULT_USER_ID
import com.deskpet.eyes.core.domain.DeviceInfo
import com.deskpet.eyes.core.domain.Memory
import com.deskpet.eyes.core.domain.Message
import com.deskpet.eyes.core.domain.PetEvent
import com.deskpet.eyes.core.domain.ProfileFact
import com.deskpet.eyes.core.domain.Reminder
import com.deskpet.eyes.core.domain.TaskItem
import com.deskpet.eyes.core.domain.ToolDefinition
import com.deskpet.eyes.core.domain.UsageRecord

/**
 * Phase 3 Repository 接口。
 *
 * 当前实现均为本地 SQLite（[SqliteRepositories]）。
 * 未来接 NAS 时可替换为 RemoteRepository / CachedRepository / SyncRepository，
 * 调用方只依赖这些接口。
 */
interface MemoryRepository {
    fun insert(m: Memory): Boolean
    fun update(m: Memory): Boolean
    fun get(id: String): Memory?
    /** 不做身份作用域过滤的原始读取（仅程序内部索引重建等使用，不用于注入上下文）。 */
    fun getAny(id: String): Memory?
    fun listActive(userId: String = DEFAULT_USER_ID, limit: Int = 200): List<Memory>
    /** Phase 6.4：历史事实（被取代 SUPERSEDED 的旧版本），仅在历史/时间范围查询时用于回顾，不作为当前事实。 */
    fun listHistory(userId: String = DEFAULT_USER_ID, limit: Int = 300): List<Memory>
    /** 本地关键词/子串相关性检索，已过滤删除、过期与未确认项。 */
    fun search(query: String, userId: String = DEFAULT_USER_ID, limit: Int = 12): List<Memory>
    /** 含墓碑记录，用于阻止「已删除记忆被旧消息重新提取复活」。 */
    fun findByContent(content: String, userId: String = DEFAULT_USER_ID): Memory?
    fun softDelete(id: String): Boolean
    fun addSource(memoryId: String, sourceType: String, sourceRef: String, excerpt: String, evidenceType: String = "USER_STATED", speaker: String = "")
    fun sources(memoryId: String): List<Pair<String, String>>
    fun touchUsed(ids: List<String>)
    fun statsJson(): String
    /** P5.7.1：把来源消息（sourceRef=消息 uuid）对应的待归属记忆归属给 owner。 */
    fun claimPendingBySource(sourceRef: String, owner: String): Int
}

interface ProfileRepository {
    fun all(userId: String = DEFAULT_USER_ID): List<ProfileFact>
    fun get(key: String, userId: String = DEFAULT_USER_ID): ProfileFact?
    fun put(key: String, value: String, confidence: Float = 1f, sourceMemoryId: String? = null, userId: String = DEFAULT_USER_ID): ProfileFact
    fun remove(key: String, userId: String = DEFAULT_USER_ID): Boolean
    /** P5.7.1：把来源记忆对应的待归属画像归属给 owner。 */
    fun claimPendingBySource(sourceRef: String, owner: String): Int
    /** 跨 owner 清理指定画像键（用于删除姓名/称呼及修复错误记录）。 */
    fun removeAllOwners(key: String, userId: String = DEFAULT_USER_ID): Int
}

interface ConversationRepository {
    fun currentId(): String
    fun newConversation(): Conversation
    fun touch(conversationId: String)
    fun listRecent(limit: Int = 30): List<Conversation>
    fun saveSummary(conversationId: String, summary: String, keywords: String, coveredUntilMessageId: Long): ConversationSummary
    fun latestSummary(conversationId: String): ConversationSummary?
}

interface MessageRepository {
    fun recent(limit: Int = 12, conversationId: String? = null): List<Message>
    fun ofConversation(conversationId: String, limit: Int = 100): List<Message>
    fun count(): Int

    /**
     * Phase 9.8 全表待整理扫描（替代 recent(400) 窗口，旧消息不会被漏掉）：
     * real 用户消息，按 (ts,id) 升序；包含游标之后的新消息，以及游标之前仍处于 WAIT_CLOUD
     * （云端整理滞留）的消息。游标为 messages 自增 id，时间戳相同也不会遗漏或重复。
     */
    fun pendingForConsolidation(afterRowId: Long, enabledSince: Long): List<Message>

    /** 转录窗口：取 [fromTs,toTs] 内的**有效交流**消息（real 数据类、排除 CONTROL/AMBIENT，与整理队列同口径）。 */
    fun between(fromTs: Long, toTs: Long, limit: Int = 500): List<Message>

    /** 有效交流版本的 recent（供上下文历史注入，排除测试/旁聊/控制指令）。 */
    fun recentEligible(limit: Int, conversationId: String? = null): List<Message>

    /** messages 自增 id（游标推进用）。 */
    fun rowIdOf(uuid: String): Long

    /** ts 对应（或之前最近）消息的自增 id（游标迁移用）。 */
    fun rowIdAtOrBefore(ts: Long): Long

    /** 历史补处理清单：无 turn_state 或 WAIT_CLOUD 的真实用户消息（从未被云端整理过）。 */
    fun backfillCandidates(): List<Message>
}

interface DeviceRepository {
    fun list(): List<DeviceInfo>
}

interface EventRepository {
    fun append(event: PetEvent)
    fun recent(limit: Int = 50): List<PetEvent>
    fun count(): Int
}

interface UsageRepository {
    fun record(r: UsageRecord)
    fun list(limit: Int = 100): List<UsageRecord>
}

interface TaskRepository {
    fun insert(t: TaskItem): Boolean
    fun listOpen(userId: String = DEFAULT_USER_ID): List<TaskItem>
    fun complete(id: String): Boolean
}

interface ReminderRepository {
    fun insert(r: Reminder): Boolean
    fun listPending(now: Long): List<Reminder>
    fun markDone(id: String): Boolean
}

interface ToolRepository {
    fun upsert(t: ToolDefinition)
    fun list(): List<ToolDefinition>
}
