package com.deskpet.eyes.core.capture

/** worker 单线程内使用；写库抛异常或返回失败时不消费，成功后才移除本次快照。 */
internal class PendingSpeakerBackfill<T>(private val maxSize: Int = 64) {
    private data class Entry<T>(val createdAt: Long, val value: T)

    private val entries = LinkedHashMap<String, Entry<T>>()

    fun put(turnKey: String, createdAt: Long, value: T) {
        if (entries.size >= maxSize) {
            val oldest = entries.entries.minByOrNull { it.value.createdAt }?.key
            if (oldest != null) entries.remove(oldest)
        }
        entries[turnKey] = Entry(createdAt, value)
    }

    fun peek(turnKey: String): T? = entries[turnKey]?.value

    fun commit(turnKey: String, write: (T?) -> Boolean): Boolean {
        val expected = entries[turnKey]
        val succeeded = write(expected?.value)
        if (succeeded && expected != null && entries[turnKey] === expected) {
            entries.remove(turnKey)
        }
        return succeeded
    }
}
