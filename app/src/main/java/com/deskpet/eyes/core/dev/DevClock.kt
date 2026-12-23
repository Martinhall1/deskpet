package com.deskpet.eyes.core.dev

import android.content.Context
import java.util.Calendar

/**
 * P5.4/5.5 可注入时钟。
 *
 * 自主智能体的跨天行为（每日反思、事件到期、目标下次检查、记忆过期）如果只能靠真实时间等待，
 * 自动化验证成本极高。这里在 Debug 调试通道上提供一个「时钟偏移」：只影响智能体/反思/日记等
 * 后台逻辑，不改手机系统时间，不影响实时语音会话与闹钟的真实时间。
 */
object DevClock {

    private const val PREF = "deskpet_devclock"
    private const val KEY_OFFSET = "offset_ms"

    @Volatile private var offsetMs: Long = 0L
    @Volatile private var loaded = false

    fun init(ctx: Context) {
        if (loaded) return
        offsetMs = try {
            ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .getLong(KEY_OFFSET, 0L)
        } catch (_: Exception) {
            0L
        }
        loaded = true
    }

    /** 当前逻辑时间（真实时间 + 调试偏移）。 */
    fun now(): Long = System.currentTimeMillis() + offsetMs

    fun offset(): Long = offsetMs

    fun setOffset(ctx: Context, ms: Long) {
        offsetMs = ms
        loaded = true
        try {
            ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit().putLong(KEY_OFFSET, ms).apply()
        } catch (_: Exception) {
        }
    }

    fun reset(ctx: Context) = setOffset(ctx, 0L)

    /** yyyy-MM-dd（按逻辑时间）。 */
    fun dayKey(now: Long = now()): String = try {
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        String.format("%04d-%02d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
    } catch (_: Exception) {
        ""
    }

    fun hour(now: Long = now()): Int = try {
        Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.HOUR_OF_DAY)
    } catch (_: Exception) {
        12
    }

    fun json(): String = org.json.JSONObject()
        .put("offset_ms", offsetMs)
        .put("logical_now", now())
        .put("day", dayKey())
        .put("hour", hour())
        .toString()
}
