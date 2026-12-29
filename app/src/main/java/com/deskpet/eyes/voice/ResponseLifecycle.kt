package com.deskpet.eyes.voice

/**
 * 单个 WebSocket 连接内的 response 生命周期。
 * 所有判断与状态变更原子执行，调用方只在 requestResponse 返回 true 时发送 response.create。
 */
internal class ResponseLifecycle {
    data class DoneDecision(val accept: Boolean, val createSource: String?)

    private var active = false
    private var createInFlight = false
    private var activeResponseId = ""
    private var pendingCreateSource = ""
    private val runningTools = HashSet<String>()

    val isActive: Boolean
        @Synchronized get() = active

    @Synchronized
    fun reset() {
        active = false
        createInFlight = false
        activeResponseId = ""
        pendingCreateSource = ""
        runningTools.clear()
    }

    @Synchronized
    fun requestResponse(source: String): Boolean {
        if (active || createInFlight || runningTools.isNotEmpty()) {
            pendingCreateSource = source
            return false
        }
        pendingCreateSource = ""
        createInFlight = true
        return true
    }

    @Synchronized
    fun responseCreateFailed(source: String) {
        createInFlight = false
        pendingCreateSource = source
    }

    @Synchronized
    fun onResponseCreated(responseId: String) {
        active = true
        createInFlight = false
        activeResponseId = responseId
        // 服务端已经用当前上下文创建回答，不为其后再补一个重复回答。
        pendingCreateSource = ""
    }

    @Synchronized
    fun onResponseDone(responseId: String): DoneDecision {
        // 新 create 尚未收到 created 时，done 只能属于旧回答，不能释放在途请求。
        if (!active && createInFlight) {
            return DoneDecision(accept = false, createSource = null)
        }
        if (activeResponseId.isNotBlank() && responseId.isNotBlank() && responseId != activeResponseId) {
            return DoneDecision(accept = false, createSource = null)
        }
        active = false
        createInFlight = false
        activeResponseId = ""
        if (runningTools.isNotEmpty() || pendingCreateSource.isBlank()) {
            return DoneDecision(accept = true, createSource = null)
        }
        val source = pendingCreateSource
        pendingCreateSource = ""
        createInFlight = true
        return DoneDecision(accept = true, createSource = source)
    }

    @Synchronized
    fun cancelPendingResponse() {
        pendingCreateSource = ""
    }

    @Synchronized
    fun onToolStarted(callId: String) {
        runningTools.add(callId.ifBlank { "anonymous" })
    }

    @Synchronized
    fun onToolFinished(callId: String) {
        runningTools.remove(callId.ifBlank { "anonymous" })
    }
}
