package com.deskpet.eyes.core.sync

import com.deskpet.eyes.core.domain.Memory
import com.deskpet.eyes.core.domain.MemoryStatus
import org.json.JSONObject

/**
 * 数据同步预留设计（P3.0）。
 *
 * 规则：
 * - 以全局 UUID 作为实体主键，version 单调递增，删除采用墓碑（status=DELETED + deleted_at）。
 * - 写入必须幂等：同一 entityId + version 重复推送只生效一次。
 * - 冲突判定不依赖设备本地时钟：version 高者胜；同 version 不同内容由服务端裁决（last-writer-wins by server seq）。
 * - 墓碑优先：删除后的记忆即使旧设备重新上线推送旧版本，也不能复活。
 * - 本地每次写业务数据时同事务写 sync_outbox，断网恢复后按 outbox 增量推送，游标记录最后同步版本。
 */
data class SyncRecord(
    val entityType: String,
    val entityId: String,
    val version: Int,
    val deleted: Boolean,
    val updatedAt: Long,
    val payload: String,
    val serverSeq: Long = 0L,
)

data class PushResult(val accepted: Int, val rejected: Int, val conflicts: Int, val serverCursor: Long)

data class PullResult(val records: List<SyncRecord>, val cursor: Long, val hasMore: Boolean)

interface RemoteRepository {
    /** 幂等推送：相同 entityId+version 重复推送不会产生重复数据。 */
    fun push(records: List<SyncRecord>): PushResult
    /** 增量拉取：cursor 之后的变化。 */
    fun pull(cursor: Long, limit: Int = 200): PullResult
}

/** 仅用于验证同步接口语义的本地假远端，不参与真实网络通信。 */
class FakeRemoteRepository : RemoteRepository {
    private val store = LinkedHashMap<String, SyncRecord>()
    private var seq = 0L

    @Synchronized
    override fun push(records: List<SyncRecord>): PushResult {
        var accepted = 0
        var rejected = 0
        var conflicts = 0
        for (r in records) {
            val key = "${r.entityType}:${r.entityId}"
            val cur = store[key]
            when {
                cur == null -> {
                    seq++
                    store[key] = r.copy(serverSeq = seq)
                    accepted++
                }
                cur.version == r.version && cur.deleted == r.deleted && cur.payload == r.payload -> rejected++ // 幂等重复
                cur.deleted -> rejected++ // 墓碑不可被旧版本复活
                r.deleted -> {
                    seq++
                    store[key] = r.copy(serverSeq = seq)
                    accepted++
                }
                r.version > cur.version -> {
                    seq++
                    store[key] = r.copy(serverSeq = seq)
                    accepted++
                }
                else -> conflicts++
            }
        }
        return PushResult(accepted, rejected, conflicts, seq)
    }

    @Synchronized
    override fun pull(cursor: Long, limit: Int): PullResult {
        val all = store.values.filter { it.serverSeq > cursor }.sortedBy { it.serverSeq }
        val page = all.take(limit)
        return PullResult(page, page.lastOrNull()?.serverSeq ?: cursor, all.size > page.size)
    }

    @Synchronized
    fun snapshotJson(): JSONObject = JSONObject().put("records", store.size).put("seq", seq)

    @Synchronized
    fun get(entityType: String, entityId: String): SyncRecord? = store["$entityType:$entityId"]

    @Synchronized
    fun reset() {
        store.clear()
        seq = 0
    }

    companion object {
        fun fromMemory(m: Memory): SyncRecord = SyncRecord(
            entityType = "memory",
            entityId = m.id,
            version = m.version,
            deleted = m.status == MemoryStatus.DELETED || m.deletedAt != null,
            updatedAt = m.updatedAt,
            payload = JSONObject().apply {
                put("content", m.content); put("type", m.type.name); put("importance", m.importance)
                put("visibility", m.visibility.name); put("status", m.status.name)
            }.toString(),
        )
    }
}
