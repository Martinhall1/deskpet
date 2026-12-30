package com.deskpet.eyes.voice

/**
 * 单个 WebSocket 连接内的 response 生命周期。
 * 所有判断与状态变更原子执行，调用方只在 requestResponse 或工具完成决策允许时发送 response.create。
 */
internal class ResponseLifecycle {
    data class DoneDecision(val accept: Boolean, val createSource: String?, val metadataOnly: Boolean = false)
    data class ToolDecision(val accept: Boolean, val createSource: String?)

    private var active = false
    private var createInFlight = false
    private var activeResponseId = ""
    private var lastDoneResponseId = ""
    private var pendingCreateSource = ""
    private var toolOutputFailed = false
    private val runningTools = HashSet<String>()

    val isActive: Boolean
        @Synchronized get() = active

    @Synchronized
    fun reset() {
        active = false
        createInFlight = false
        activeResponseId = ""
        lastDoneResponseId = ""
        pendingCreateSource = ""
        toolOutputFailed = false
        runningTools.clear()
    }

    @Synchronized
    fun requestResponse(source: String): Boolean {
        toolOutputFailed = false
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
        toolOutputFailed = false
        // 服务端已经用当前上下文创建回答，不为其后再补一个重复回答。
        pendingCreateSource = ""
    }

    @Synchronized
    fun onResponseDone(responseId: String): DoneDecision {
        // 新 create 尚未收到 created 时，旧重复done只能补自己的usage，不能释放在途请求。
        if (!active && createInFlight) {
            val lateUsage = responseId.isNotBlank() && responseId == lastDoneResponseId
            return DoneDecision(accept = false, createSource = null, metadataOnly = lateUsage)
        }
        if (!active && responseId.isNotBlank() && responseId == lastDoneResponseId) {
            // create 失败后必须等待显式重试，不能用重复 done 绕过；其他迟到 done 仅补 usage。
            val createRetryPending = pendingCreateSource.isNotBlank()
            return DoneDecision(accept = !createRetryPending, createSource = null)
        }
        if (activeResponseId.isNotBlank() && responseId.isNotBlank() && responseId != activeResponseId) {
            return DoneDecision(accept = false, createSource = null)
        }
        active = false
        createInFlight = false
        activeResponseId = ""
        if (responseId.isNotBlank()) lastDoneResponseId = responseId
        if (runningTools.isNotEmpty() || toolOutputFailed || pendingCreateSource.isBlank()) {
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
        toolOutputFailed = false
        runningTools.clear()
    }

    @Synchronized
    fun onToolStarted(callId: String) {
        runningTools.add(callId.ifBlank { "anonymous" })
    }

    /** 工具执行完成不算完成；只有结果发送成功才允许合并并触发一次续答。 */
    @Synchronized
    fun onToolFinished(callId: String, outputSent: Boolean, source: String): ToolDecision {
        if (!runningTools.remove(callId.ifBlank { "anonymous" })) {
            return ToolDecision(accept = false, createSource = null)
        }
        if (!outputSent) {
            // 本批任一结果缺失都不自动续答；后续显式新请求可清除失败并恢复。
            toolOutputFailed = true
            pendingCreateSource = ""
            return ToolDecision(accept = true, createSource = null)
        }
        if (toolOutputFailed) {
            return ToolDecision(accept = true, createSource = null)
        }
        pendingCreateSource = source
        if (active || createInFlight || runningTools.isNotEmpty()) {
            return ToolDecision(accept = true, createSource = null)
        }
        pendingCreateSource = ""
        createInFlight = true
        return ToolDecision(accept = true, createSource = source)
    }
}
