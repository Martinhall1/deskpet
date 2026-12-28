package com.deskpet.eyes.core.quiet

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.dev.DevClock
import org.json.JSONObject
import java.util.Calendar

/**
 * Phase 9.6 持久化安静模式（QUIET_UNTIL_MORNING），独立于 VoiceSession 生命周期。
 *
 * - 进入后只保留本地称呼词 KWS；普通环境声不建云端会话、不录音、不写聊天与记忆；
 * - 状态落盘（进入时间/自动恢复时间/触发原因/恢复方式），应用重启、进程重建、
 *   手机重启、前后台切换后仍然有效；Realtime 会话结束不会解除安静；
 * - 默认次日本地时区 07:00 自动恢复（严格下一个自然日，不是固定 24 小时），
 *   恢复时间可通过调试命令调整；
 * - 自动恢复时静默回到原有自然待机策略：不主动说早安、不播放任何声音、
 *   不补播安静期间积压的主动聊天。
 * - 隐私模式优先级高于安静模式：isActive 只描述安静状态，不替代隐私判定。
 */
object QuietModeStore {

    private const val TAG = "DeskPetVoice"
    private const val PREFS = "deskpet_quiet"

    private const val K_ACTIVE = "active"
    private const val K_ENTERED_AT = "entered_at"
    private const val K_RESUME_AT = "resume_at"
    private const val K_REASON = "reason"
    private const val K_RESUME_BY = "resume_by"
    private const val K_HOUR = "resume_hour"
    private const val K_MINUTE = "resume_minute"

    const val BY_AUTO = "auto_expire"
    const val BY_NAME = "name_wake"
    const val BY_TOUCH = "touch"
    const val BY_DEBUG = "debug"

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun resumeHour(ctx: Context): Int = prefs(ctx).getInt(K_HOUR, 7).coerceIn(0, 23)

    fun resumeMinute(ctx: Context): Int = prefs(ctx).getInt(K_MINUTE, 0).coerceIn(0, 59)

    /** 调整自动恢复时刻（设备本地时区，默认 07:00）。 */
    fun setResumeTime(ctx: Context, hour: Int, minute: Int = 0) {
        prefs(ctx).edit()
            .putInt(K_HOUR, hour.coerceIn(0, 23))
            .putInt(K_MINUTE, minute.coerceIn(0, 59))
            .apply()
    }

    /** 严格下一个本地自然日的 resumeHour:resumeMinute（进入当天不算「次日」）。 */
    fun nextResumeMillis(ctx: Context, now: Long = DevClock.now()): Long {
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            add(Calendar.DAY_OF_YEAR, 1)
            set(Calendar.HOUR_OF_DAY, resumeHour(ctx))
            set(Calendar.MINUTE, resumeMinute(ctx))
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return cal.timeInMillis
    }

    /**
     * 当前是否处于安静模式。到期时在此静默退出（不主动说话、不补播），
     * 由调用方随后恢复自然待机。
     */
    fun isActive(ctx: Context): Boolean {
        if (!prefs(ctx).getBoolean(K_ACTIVE, false)) return false
        val resumeAt = prefs(ctx).getLong(K_RESUME_AT, 0L)
        if (resumeAt <= 0L) return false
        if (DevClock.now() >= resumeAt) {
            Log.i(TAG, "QUIET_MODE_AUTO_EXPIRED resume_at=$resumeAt")
            exit(ctx, BY_AUTO)
            return false
        }
        return true
    }

    /** 不做到期判断的原始持久化状态（状态展示/调试用）。 */
    fun rawActive(ctx: Context): Boolean = prefs(ctx).getBoolean(K_ACTIVE, false)

    fun enter(ctx: Context, reason: String, untilMs: Long = 0L, by: String = BY_AUTO) {
        val now = DevClock.now()
        val resumeAt = if (untilMs > 0L) untilMs else nextResumeMillis(ctx, now)
        prefs(ctx).edit()
            .putBoolean(K_ACTIVE, true)
            .putLong(K_ENTERED_AT, now)
            .putLong(K_RESUME_AT, resumeAt)
            .putString(K_REASON, reason.take(60))
            .putString(K_RESUME_BY, by)
            .apply()
        Log.i(TAG, "QUIET_MODE_STORE_ENTER reason=$reason resume_at=$resumeAt by=$by")
    }

    fun exit(ctx: Context, by: String) {
        if (!prefs(ctx).getBoolean(K_ACTIVE, false)) return
        val enteredAt = prefs(ctx).getLong(K_ENTERED_AT, 0L)
        prefs(ctx).edit()
            .putBoolean(K_ACTIVE, false)
            .remove(K_ENTERED_AT)
            .remove(K_RESUME_AT)
            .remove(K_REASON)
            .putString(K_RESUME_BY, by)
            .apply()
        Log.i(TAG, "QUIET_MODE_STORE_EXIT by=$by held_min=${(DevClock.now() - enteredAt).coerceAtLeast(0L) / 60000}")
    }

    fun json(ctx: Context): JSONObject {
        val p = prefs(ctx)
        // 先做到期判断（内部可能自动退出），再读原始状态，避免展示顺序造成的假读数
        val computed = isActive(ctx)
        return JSONObject()
            .put("active", p.getBoolean(K_ACTIVE, false))
            .put("entered_at", p.getLong(K_ENTERED_AT, 0L))
            .put("resume_at", p.getLong(K_RESUME_AT, 0L))
            .put("reason", p.getString(K_REASON, "") ?: "")
            .put("resume_by", p.getString(K_RESUME_BY, "") ?: "")
            .put("resume_hour", resumeHour(ctx))
            .put("resume_minute", resumeMinute(ctx))
            .put("now", DevClock.now())
            .put("computed_active", computed)
    }
}
