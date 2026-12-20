package com.deskpet.eyes.core.event

import com.deskpet.eyes.core.domain.PetEvent
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 轻量本地事件总线（Kotlin 原生，不引入协程/消息框架）。
 *
 * - 只承载低/中频业务事件（状态变化、唤醒、会话、记忆、提醒等）。
 * - 原始音频、视频帧、动画帧禁止走这里（直接走各自回调）。
 * - 按 event_id 去重，重复事件只分发一次。
 * - 可选持久化到 events 表（由 [persistSink] 注入），用于未来同步与审计。
 */
object EventBus {

    interface Listener {
        fun onEvent(event: PetEvent)
    }

    /** 事件类型常量（与 contracts/events 保持一致）。 */
    object Types {
        const val DEVICE_ONLINE = "device.online"
        const val DEVICE_OFFLINE = "device.offline"
        const val DEVICE_STATE_CHANGED = "device.state_changed"
        const val USER_ARRIVED = "user.arrived"
        const val USER_LEFT = "user.left"
        const val VOICE_WAKE_DETECTED = "voice.wake_detected"
        const val VOICE_SPEECH_STARTED = "voice.speech_started"
        const val VOICE_SPEECH_ENDED = "voice.speech_ended"
        const val CONVERSATION_STARTED = "conversation.started"
        const val CONVERSATION_ENDED = "conversation.ended"
        const val MESSAGE_CREATED = "message.created"
        const val MEMORY_CREATED = "memory.created"
        const val MEMORY_UPDATED = "memory.updated"
        const val MEMORY_DELETED = "memory.deleted"
        const val EMOTION_CHANGED = "emotion.changed"
        const val TASK_CREATED = "task.created"
        const val TASK_COMPLETED = "task.completed"
        const val REMINDER_TRIGGERED = "reminder.triggered"
        const val MODE_CHANGED = "device.mode_changed"
    }

    private val listeners = CopyOnWriteArrayList<Listener>()
    private val recent = ArrayDeque<PetEvent>()
    private val seen = LinkedHashMap<String, Long>(256, 0.75f, true)
    private const val RECENT_MAX = 60
    private const val SEEN_MAX = 512

    @Volatile var persistSink: ((PetEvent) -> Unit)? = null
    @Volatile var sourceDeviceId: String = ""
    @Volatile var logger: ((String) -> Unit)? = null

    fun subscribe(l: Listener): () -> Unit {
        listeners.add(l)
        return { listeners.remove(l) }
    }

    /** @return true 表示新事件已分发；false 表示重复事件被丢弃。 */
    @Synchronized
    fun emit(event: PetEvent): Boolean {
        if (seen.containsKey(event.eventId)) return false
        seen[event.eventId] = event.timestamp
        while (seen.size > SEEN_MAX) {
            val it = seen.entries.iterator()
            if (it.hasNext()) { it.next(); it.remove() }
        }
        recent.addLast(event)
        while (recent.size > RECENT_MAX) recent.removeFirst()
        logger?.invoke("EVENT ${event.eventType} id=${event.eventId.take(8)}")
        try {
            persistSink?.invoke(event)
        } catch (_: Exception) {
        }
        for (l in listeners) {
            try {
                l.onEvent(event)
            } catch (_: Exception) {
            }
        }
        return true
    }

    fun emit(type: String, payload: JSONObject = JSONObject(), correlationId: String = ""): PetEvent {
        val e = PetEvent(
            eventType = type,
            sourceDeviceId = sourceDeviceId,
            payload = payload.toString(),
            correlationId = correlationId,
        )
        emit(e)
        return e
    }

    @Synchronized
    fun recentJson(limit: Int = 20): String {
        val sb = StringBuilder("[")
        val list = recent.toList().takeLast(limit)
        for (e in list) {
            if (sb.length > 1) sb.append(',')
            sb.append("{\"id\":${JSONObject.quote(e.eventId)},\"type\":${JSONObject.quote(e.eventType)},\"ts\":${e.timestamp},\"payload\":${e.payload}}")
        }
        return sb.append(']').toString()
    }
}
