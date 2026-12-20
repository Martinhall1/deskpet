package com.deskpet.eyes.platform.camera

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

/**
 * P3.5 人物存在/位置跟踪纯逻辑（不依赖相机与 Android API，可在任意设备上自动化验证）。
 *
 * Phase 3.10 调整：
 * - `size` 的数学定义（由 PresenceController 计算后传入）：
 *   `max(faceBox.width, faceBox.height) / frameWidth`，其中 frameWidth 为未旋转缓冲宽度；
 *   即「人脸框长边占画面宽度的比例」，不是面积比例。
 * - 近距阈值改为可配置迟滞 + 连续帧确认：size >= nearEnter 连续 N 帧进入 near，
 *   size <= nearExit 连续 N 帧退出，避免阈值边界抖动。
 * - 滤波按真实时间步长归一化（低帧率时也能跟上，高帧率时不抖动）。
 * - 运动检测：根据原始坐标速度判断 `moving`，用于动态人脸检测频率。
 */
class PresenceTracker(
    private val enterStableMs: Long = 600L,
    private val leaveToleranceMs: Long = 1500L,
    private val deadband: Float = 0.025f,
    private val baseAlpha: Float = 0.30f,
    nearEnter: Float = 0.15f,
    nearExit: Float = 0.12f,
    nearConfirmFrames: Int = 3,
    private val farThreshold: Float = 0.055f,
    private val moveSpeedThreshold: Float = 0.22f,
) {
    data class Snapshot(
        val present: Boolean,
        val x: Float,
        val y: Float,
        val size: Float,
        val near: Boolean,
        /** entered | left | near | none */
        val event: String,
        val rawSize: Float = 0f,
        val moving: Boolean = false,
        val far: Boolean = false,
        val staticMs: Long = 0L,
    )

    var nearEnter: Float = nearEnter
        private set
    var nearExit: Float = nearExit
        private set
    var nearConfirmFrames: Int = nearConfirmFrames
        private set

    private var rawPresent = false
    private var stablePresent = false
    private var pendingSince = 0L
    private var lastSeenAt = 0L
    private var lastPresentSampleAt = 0L
    private var fx = 0f
    private var fy = 0f
    private var fs = 0f
    private var rawSizeLast = 0f
    private var prevRawX = 0f
    private var prevRawY = 0f
    private var prevRawAt = 0L
    private var speed = 0f
    private var lastMotionAt = 0L
    private var nearState = false
    private var aboveCount = 0
    private var belowCount = 0

    fun updateThresholds(nearEnterV: Float? = null, nearExitV: Float? = null, confirm: Int? = null) {
        if (nearEnterV != null && nearEnterV > 0f) nearEnter = nearEnterV
        if (nearExitV != null && nearExitV > 0f) nearExit = nearExitV
        if (nearEnter <= nearExit) nearExit = (nearEnter * 0.8f).coerceAtLeast(0.01f)
        if (confirm != null) nearConfirmFrames = confirm.coerceIn(1, 10)
        aboveCount = 0
        belowCount = 0
    }

    fun configJson(): String =
        """{"near_enter":${"%.3f".format(nearEnter)},"near_exit":${"%.3f".format(nearExit)},"confirm_frames":$nearConfirmFrames,"far_threshold":${"%.3f".format(farThreshold)},"size_def":"max(faceW,faceH)/frameWidth","alpha":${"%.2f".format(baseAlpha)},"move_speed":$moveSpeedThreshold}"""

    fun update(present: Boolean, x: Float, y: Float, size: Float, now: Long): Snapshot {
        var event = "none"
        if (present) {
            lastSeenAt = now
            rawSizeLast = size
            val dt = if (lastPresentSampleAt > 0L) ((now - lastPresentSampleAt) / 1000f).coerceIn(0.02f, 1.5f) else 0.1f
            lastPresentSampleAt = now
            if (!rawPresent) {
                rawPresent = true
                pendingSince = now
                fx = x; fy = y; fs = size // 首次出现直接对齐，避免从 0 缓慢漂移
                prevRawX = x; prevRawY = y; prevRawAt = now
                speed = 0f
            } else {
                // 速度估计（单位：归一化坐标/秒），低通避免单帧噪声误判为快速移动
                val pdt = if (prevRawAt > 0L) ((now - prevRawAt) / 1000f).coerceAtLeast(0.02f) else 0.1f
                val instSpeed = hypot(x - prevRawX, y - prevRawY) / pdt
                speed = speed * 0.5f + instSpeed * 0.5f
                if (speed > moveSpeedThreshold) lastMotionAt = now
                prevRawX = x; prevRawY = y; prevRawAt = now

                // 时间归一化滤波：alpha = 1 - exp(-dt / tau)
                val a = (1f - exp(-dt / 0.10f)).coerceIn(0.20f, 0.85f)
                val nx = if (abs(x - fx) > deadband) fx + (x - fx) * a else fx
                val ny = if (abs(y - fy) > deadband) fy + (y - fy) * a else fy
                val ns = fs + (size - fs) * a.coerceAtLeast(baseAlpha)
                fx = nx; fy = ny; fs = ns
            }
            if (!stablePresent && now - pendingSince >= enterStableMs) {
                stablePresent = true
                event = "entered"
            }
            // 近距：迟滞 + 连续帧确认（基于滤波后的 size）
            if (fs >= nearEnter) {
                aboveCount++
                belowCount = 0
            } else if (fs <= nearExit) {
                belowCount++
                aboveCount = 0
            } else {
                // 处于迟滞区间：保持当前状态，重置计数避免边界反复
                aboveCount = 0
                belowCount = 0
            }
            if (stablePresent && !nearState && aboveCount >= nearConfirmFrames) {
                nearState = true
                if (event == "none") event = "near"
            } else if (nearState && belowCount >= nearConfirmFrames) {
                nearState = false
            }
        } else {
            speed = 0f
            aboveCount = 0
            belowCount = 0
            if (rawPresent && now - lastSeenAt > leaveToleranceMs) {
                rawPresent = false
                lastPresentSampleAt = 0L
                if (stablePresent) {
                    stablePresent = false
                    nearState = false
                    event = "left"
                }
            }
        }
        val moving = stablePresent && lastMotionAt > 0L && now - lastMotionAt <= 800L
        val staticMs = if (stablePresent && lastMotionAt > 0L) (now - lastMotionAt).coerceAtLeast(0L) else 0L
        val far = stablePresent && fs < farThreshold
        return Snapshot(stablePresent, fx, fy, fs, stablePresent && nearState, event, rawSizeLast, moving, far, staticMs)
    }

    fun reset() {
        rawPresent = false
        stablePresent = false
        pendingSince = 0L
        lastSeenAt = 0L
        lastPresentSampleAt = 0L
        fx = 0f; fy = 0f; fs = 0f
        rawSizeLast = 0f
        prevRawX = 0f; prevRawY = 0f; prevRawAt = 0L
        speed = 0f
        lastMotionAt = 0L
        nearState = false
        aboveCount = 0
        belowCount = 0
    }
}
