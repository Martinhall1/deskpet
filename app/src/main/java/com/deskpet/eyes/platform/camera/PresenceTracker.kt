package com.deskpet.eyes.platform.camera

/**
 * P3.5 人物存在/位置跟踪纯逻辑（不依赖相机与 Android API，可在任意设备上自动化验证）。
 *
 * 处理：低通滤波、迟滞区间、目标稳定时间、短暂丢失容错、多人时选择主要人物（由调用方传入已选人脸）。
 * 所有时间均为调用方传入的单调毫秒，便于测试注入。
 */
class PresenceTracker(
    private val enterStableMs: Long = 600L,
    private val leaveToleranceMs: Long = 1500L,
    private val deadband: Float = 0.03f,
    private val alpha: Float = 0.25f,
    private val nearSize: Float = 0.45f,
) {
    data class Snapshot(
        val present: Boolean,
        val x: Float,
        val y: Float,
        val size: Float,
        val near: Boolean,
        /** entered | left | near | none */
        val event: String,
    )

    private var rawPresent = false
    private var stablePresent = false
    private var pendingSince = 0L
    private var lastSeenAt = 0L
    private var fx = 0f
    private var fy = 0f
    private var fs = 0f
    private var wasNear = false

    fun update(present: Boolean, x: Float, y: Float, size: Float, now: Long): Snapshot {
        var event = "none"
        if (present) {
            lastSeenAt = now
            if (!rawPresent) {
                rawPresent = true
                pendingSince = now
                fx = x; fy = y; fs = size // 首次出现直接对齐，避免从 0 缓慢漂移
            } else {
                val nx = if (kotlin.math.abs(x - fx) > deadband) fx + (x - fx) * alpha else fx
                val ny = if (kotlin.math.abs(y - fy) > deadband) fy + (y - fy) * alpha else fy
                val ns = fs + (size - fs) * alpha
                fx = nx; fy = ny; fs = ns
            }
            if (!stablePresent && now - pendingSince >= enterStableMs) {
                stablePresent = true
                event = "entered"
            }
            val near = fs >= nearSize
            if (stablePresent && near && !wasNear) {
                if (event == "none") event = "near"
            }
            wasNear = near
        } else {
            if (rawPresent && now - lastSeenAt > leaveToleranceMs) {
                rawPresent = false
                if (stablePresent) {
                    stablePresent = false
                    event = "left"
                    wasNear = false
                }
            }
        }
        return Snapshot(stablePresent, fx, fy, fs, stablePresent && wasNear, event)
    }

    fun reset() {
        rawPresent = false
        stablePresent = false
        pendingSince = 0L
        lastSeenAt = 0L
        fx = 0f; fy = 0f; fs = 0f
        wasNear = false
    }
}
