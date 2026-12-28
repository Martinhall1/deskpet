package com.deskpet.eyes.core.agent

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.ai.LlmGateway
import com.deskpet.eyes.core.dev.DevClock
import com.deskpet.eyes.core.memory.MemoryIndexer
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * P5.5 自主智能体运行时。
 *
 * 让朵朵独立于语音会话持续运行：
 * - 每 45 秒做一次本地状态检查（纯本地，不调模型）；
 * - 只有世界状态「有变化」或到了低频思考间隔（默认 20 分钟）才调用一次低成本模型；
 * - 没有变化、免打扰、会话中、预算用尽、同一动作重复时保持安静；
 * - 每天一次自主反思（有内容才做），并把待关注事项留到第二天。
 *
 * 所有参数都能在运行时调整（见 ToolRegistry / 调试命令 agent config）。
 */
class AgentRuntime private constructor(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_agent", Context.MODE_PRIVATE)
    private val store = AgentStore(appCtx)
    private val world = WorldState(appCtx)
    private val brain = AgentBrain(appCtx)
    private val executor by lazy { ActionExecutor(appCtx, store) }
    private val reflection = ReflectionEngine(appCtx)
    private var scheduler: ScheduledExecutorService = newScheduler()
    @Volatile private var scheduledTask: java.util.concurrent.ScheduledFuture<*>? = null

    private fun newScheduler(): ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "deskpet-agent").apply { isDaemon = true }
        }

    @Volatile private var running = false
    @Volatile private var lastThinkAt = 0L
    @Volatile private var lastHash = ""
    @Volatile private var lastCheckAt = 0L
    @Volatile private var lastCheckMs = 0L
    @Volatile private var lastSkippedReason = ""
    @Volatile private var lastResult: JSONObject = JSONObject()

    // ---------------- 参数 ----------------

    fun enabled(): Boolean = prefs.getBoolean("enabled", true)
    fun setEnabled(on: Boolean) = prefs.edit().putBoolean("enabled", on).apply()
    fun thinkIntervalMin(): Int = prefs.getInt("think_interval_min", 20).coerceIn(5, 240)
    fun minGapMin(): Int = prefs.getInt("min_gap_min", 3).coerceIn(1, 60)
    fun maxPerHour(): Int = prefs.getInt("max_per_hour", 6).coerceIn(1, 20)

    fun setConfig(thinkIntervalMin: Int? = null, minGapMin: Int? = null, maxPerHour: Int? = null): JSONObject {
        thinkIntervalMin?.let { prefs.edit().putInt("think_interval_min", it.coerceIn(5, 240)).apply() }
        minGapMin?.let { prefs.edit().putInt("min_gap_min", it.coerceIn(1, 60)).apply() }
        maxPerHour?.let { prefs.edit().putInt("max_per_hour", it.coerceIn(1, 20)).apply() }
        return configJson()
    }

    fun configJson(): JSONObject = JSONObject()
        .put("enabled", enabled())
        .put("check_sec", CHECK_SEC)
        .put("think_interval_min", thinkIntervalMin())
        .put("min_gap_min", minGapMin())
        .put("max_per_hour", maxPerHour())
        .put("note", "本地检查 45s；无变化不调用模型；思考预算见 llm budget")

    // ---------------- 生命周期 ----------------

    fun start() {
        if (running) return
        running = true
        DevClock.init(appCtx)
        // 与 Activity 生命周期解耦：stop() 只取消任务不关闭线程池，start() 可安全重启
        val sched = if (scheduler.isShutdown) newScheduler().also { scheduler = it } else scheduler
        scheduledTask = sched.scheduleWithFixedDelay({ safeCheck("timer") }, 15, CHECK_SEC, TimeUnit.SECONDS)
        MemoryIndexer.backfillAsync(appCtx, rounds = 3)
        try {
            com.deskpet.eyes.core.memory.MemoryDecisionEngine.get(appCtx).resumePendingAsync()
        } catch (_: Exception) {
        }
        Log.i(TAG, "AGENT_ON think_interval=${thinkIntervalMin()}min")
    }

    fun stop() {
        running = false
        try {
            scheduledTask?.cancel(false)
        } catch (_: Exception) {
        }
        scheduledTask = null
        Log.i(TAG, "AGENT_OFF")
    }

    fun isRunning(): Boolean = running

    /** 事件驱动触发（新记忆/会话结束/家庭留言等）：只唤醒一次本地检查，由检查决定是否真的要思考。 */
    fun notify(reason: String) {
        if (!running) return
        try {
            scheduler.execute { safeCheck(reason) }
        } catch (_: Exception) {
        }
    }

    private fun safeCheck(reason: String) {
        try {
            check(reason)
        } catch (e: Exception) {
            Log.w(TAG, "AGENT_CHECK_FAIL ${e.javaClass.simpleName}: ${(e.message ?: "").take(80)}")
        }
    }

    // ---------------- 核心检查 ----------------

    private fun check(reason: String, force: Boolean = false) {
        if (!running && !force) return
        lastCheckAt = DevClock.now()
        val t0 = System.currentTimeMillis()
        if (!enabled() && !force) {
            lastSkippedReason = "disabled"
            return
        }
        // 会话中不思考（避免和实时语音抢资源/抢话说）
        if (!force && com.deskpet.eyes.EngineHolder.voice?.isActive == true) {
            lastSkippedReason = "voice_active"
            return
        }
        // Phase 9.6：安静模式不做主动思考/主动聊天/反思播报（到期自动恢复，闹钟等本地任务不受影响）
        if (!force && com.deskpet.eyes.core.quiet.QuietModeStore.isActive(appCtx)) {
            lastSkippedReason = "quiet_mode"
            return
        }
        // 免打扰/睡前不做后台思考（省电，也不产生费用）
        if (!force && DevClock.hour() in 1..6) {
            lastSkippedReason = "night"
            return
        }
        val deferUntil = store.kvLong("defer_until", 0L)
        if (!force && deferUntil > DevClock.now()) {
            lastSkippedReason = "deferred"
            return
        }
        val snapshot = world.build()
        val now = DevClock.now()
        val changed = snapshot.hash != lastHash
        val dueGoals = snapshot.dueGoalCount > 0
        val sinceThink = if (lastThinkAt > 0) now - lastThinkAt else Long.MAX_VALUE
        val gapMs = minGapMin() * 60_000L

        // P5.7 可靠性：只有「真实信息变化」或「有到期目标」才值得调用模型。
        // 纯时间流逝 / 内部状态变化（last_action、canSpeak）不触发；无新信息时只做本地检查。
        if (!force && !changed && !dueGoals) {
            lastSkippedReason = "no_change"
            lastCheckMs = System.currentTimeMillis() - t0
            maybeReflect(now)
            return
        }
        if (!force && changed && !dueGoals && snapshot.triggers.isEmpty()) {
            // 有变化但没有任何真实触发源（例如只是待整理计数清零）：记录指纹并跳过
            lastHash = snapshot.hash
            lastSkippedReason = "no_trigger"
            lastCheckMs = System.currentTimeMillis() - t0
            maybeReflect(now)
            return
        }
        if (!force && sinceThink < gapMs && !dueGoals) {
            lastSkippedReason = "min_gap"
            lastCheckMs = System.currentTimeMillis() - t0
            return
        }
        // 每小时思考次数上限
        val hourAgo = now - 3_600_000L
        val thinkCount = store.actionCountSince("THINK", hourAgo)
        if (thinkCount >= maxPerHour()) {
            lastSkippedReason = "hour_cap"
            lastCheckMs = System.currentTimeMillis() - t0
            return
        }
        // 预算
        val gateway = LlmGateway.get(appCtx)
        if (!gateway.hasKey()) {
            lastSkippedReason = "no_key"
            return
        }

        lastThinkAt = now
        lastHash = snapshot.hash
        store.putKv("last_think_at", now.toString())
        store.recordAction(
            kind = "THINK",
            payload = JSONObject().put("reason", reason).put("triggers", org.json.JSONArray(snapshot.triggers)),
            result = JSONObject(),
            status = "DONE",
        )
        val decision = brain.decide(snapshot.json, store.recentActions(6))
        if (decision == null) {
            lastSkippedReason = "model_fail"
            lastResult = JSONObject().put("ok", false).put("error", "model_fail")
            lastCheckMs = System.currentTimeMillis() - t0
            try {
                val rs = com.deskpet.eyes.core.metrics.RuntimeStats
                rs.event("agent_think", ms = lastCheckMs, source = rs.SRC_AUTO, meta = JSONObject().put("reason", reason).put("ok", false))
                rs.event("error", source = rs.SRC_AUTO, meta = JSONObject().put("where", "agent_think"))
            } catch (_: Exception) {
            }
            maybeReflect(now)
            return
        }
        val result = executor.execute(decision)
        lastResult = result.put("decision_action", decision.optString("action"))
            .put("reason", decision.optString("reason").take(80))
        lastSkippedReason = ""
        lastCheckMs = System.currentTimeMillis() - t0
        try {
            val rs = com.deskpet.eyes.core.metrics.RuntimeStats
            rs.event("agent_think", ms = lastCheckMs, source = rs.SRC_AUTO, meta = JSONObject().put("reason", reason).put("ok", true).put("action", decision.optString("action")))
            rs.event("agent_action", source = rs.SRC_AUTO, meta = JSONObject().put("action", decision.optString("action")).put("ok", result.optBoolean("ok")).put("detail", result.optString("detail").take(40)))
        } catch (_: Exception) {
        }
        Log.i(
            TAG,
            "AGENT_TICK reason=$reason action=${decision.optString("action")} ok=${result.optBoolean("ok")} " +
                "ms=$lastCheckMs triggers=${snapshot.triggers}",
        )
        maybeReflect(now)
    }

    /** 每日反思：夜里（21 点后）或有足够内容时做一次；没有新内容自动跳过。 */
    private fun maybeReflect(now: Long) {
        try {
            if (reflection.reflectedToday()) return
            val hour = DevClock.hour(now)
            val worth = reflection.shouldRun()
            if (!worth) return
            if (hour in 7..20 && !forceReflectEarly()) return
            val r = reflection.run(force = false)
            Log.i(TAG, "AGENT_REFLECT ok=${r.optBoolean("ok")} reason=${r.optString("reason")}")
        } catch (e: Exception) {
            Log.w(TAG, "AGENT_REFLECT_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun forceReflectEarly(): Boolean = prefs.getBoolean("reflect_anytime", false)

    // ---------------- 调试 ----------------

    /** 手动触发一次完整检查（调试/自动化测试用）。force=true 绕过触发门控，但仍受预算约束。 */
    fun tick(force: Boolean = true): JSONObject {
        val t0 = System.currentTimeMillis()
        check("debug", force = force)
        return JSONObject()
            .put("ok", true)
            .put("skipped", lastSkippedReason)
            .put("ms", System.currentTimeMillis() - t0)
            .put("result", lastResult)
            .put("state", JSONObject(stateJson()))
    }

    fun stateJson(): String {
        val snapshot = try {
            world.build()
        } catch (_: Exception) {
            null
        }
        val gateway = LlmGateway.get(appCtx)
        return JSONObject()
            .put("running", running)
            .put("enabled", enabled())
            .put("config", configJson())
            .put("last_check_age_sec", if (lastCheckAt > 0) (DevClock.now() - lastCheckAt) / 1000 else -1)
            .put("last_check_ms", lastCheckMs)
            .put("last_think_age_min", if (lastThinkAt > 0) (DevClock.now() - lastThinkAt) / 60_000L else -1)
            .put("last_skipped", lastSkippedReason)
            .put("last_result", lastResult)
            .put("world_hash", snapshot?.hash ?: "")
            .put("triggers", snapshot?.let { org.json.JSONArray(it.triggers) } ?: org.json.JSONArray())
            .put("open_events", snapshot?.openEventCount ?: 0)
            .put("due_goals", snapshot?.dueGoalCount ?: 0)
            .put("budget", gateway.budgetJson())
            .put("reflection", reflection.json())
            .put("store", store.stateJson())
            .put("index", MemoryIndexer.statusJson())
            .toString()
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val CHECK_SEC = 45L

        @Volatile private var instance: AgentRuntime? = null

        fun get(ctx: Context): AgentRuntime =
            instance ?: synchronized(this) {
                instance ?: AgentRuntime(ctx).also { instance = it }
            }
    }
}
