package com.deskpet.eyes.core.tasks

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.deskpet.eyes.core.assistant.TimeProvider
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.domain.DEFAULT_USER_ID
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.server.AlarmController
import com.deskpet.eyes.server.AlarmReceiver
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone

/**
 * P4.6.8 本地闹钟/提醒/周期任务系统（不依赖服务器）：
 * - SQLite（tasks + reminders）持久化，AlarmManager 精确/非精确调度
 * - 触发时由 AlarmReceiver 先调用 [handleFired]（去重 + 周期任务计算下一次），再交给 AlarmController 响铃
 * - 支持创建/查询/修改/取消/贪睡、重启与系统时间/时区变化后恢复
 */
class LocalTaskManager(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val alarmManager = appCtx.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private fun db() = DeskPetDb.get(appCtx).writableDatabase

    /** Phase 8：任务最近一次被创建/修改的来源作用域（"voice" 或 "term:<终端ID>"），用于 latest 精确解析。 */
    @Volatile var scopeKey: String = "voice"

    private fun recordTaskScope(taskId: String) {
        try {
            val p = appCtx.getSharedPreferences("deskpet_task_scope", Context.MODE_PRIVATE)
            val m = try { JSONObject(p.getString("map", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
            m.put(taskId, scopeKey.ifBlank { "voice" } + "|" + System.currentTimeMillis())
            if (m.length() > 300) {
                val keys = m.keys().asSequence().sortedBy { k ->
                    m.optString(k).substringAfter('|').toLongOrNull() ?: 0L
                }
                for (k in keys.take(m.length() - 300)) m.remove(k)
            }
            p.edit().putString("map", m.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun taskOpen(id: String): Boolean = try {
        db().rawQuery("SELECT status FROM tasks WHERE id=? AND deleted_at IS NULL", arrayOf(id)).use { c ->
            c.moveToFirst() && c.getString(0) == "open"
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Phase 8：latest 只解析当前终端/会话最近创建或修改的任务，避免误改其他终端或无关任务。
     * - 终端（term:*）：只认该终端创建/修改过的 open 任务；没有就返回空让模型先 list_tasks；
     * - 语音（voice）：优先本人当前会话映射，其次兼容未映射的旧任务；不会抢改其他终端的任务。
     */
    private fun latestScopedOpenTaskId(): String {
        val scope = scopeKey.ifBlank { "voice" }
        try {
            val p = appCtx.getSharedPreferences("deskpet_task_scope", Context.MODE_PRIVATE)
            val m = try { JSONObject(p.getString("map", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
            val cands = m.keys().asSequence()
                .filter { m.optString(it).substringBefore('|') == scope }
                .sortedByDescending { m.optString(it).substringAfter('|').toLongOrNull() ?: 0L }
                .toList()
            for (id in cands) if (taskOpen(id)) return id
            if (scope == "voice") {
                // 兼容历史未映射任务（旧版本全部来自语音）；已被其他终端映射的任务不参与
                try {
                    db().rawQuery(
                        "SELECT id FROM tasks WHERE status='open' AND deleted_at IS NULL ORDER BY updated_at DESC, created_at DESC LIMIT 20",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            val id = c.getString(0) ?: continue
                            if (id.isNotBlank() && !m.has(id)) return id
                        }
                    }
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        return ""
    }

    data class TaskRow(
        val id: String,
        val title: String,
        val content: String,
        val taskType: String,
        val status: String,
        val dueAt: Long?,
        val repeatRule: String,
        val triggerId: String,
        val triggerAt: Long,
    )

    // ---------------- 工具入口 ----------------

    fun create(args: JSONObject): JSONObject {
        val now = System.currentTimeMillis()
        val title = args.optString("title").trim().ifBlank { args.optString("content").trim() }.ifBlank { "提醒" }.take(80)
        val content = args.optString("content").trim().take(200)
        val repeatRaw = args.optString("repeat_rule").trim()
        val repeat = normalizeRepeat(repeatRaw)
        val taskTypeArg = args.optString("task_type").trim().uppercase()
        val taskType = when {
            repeat.isNotEmpty() -> "RECURRING"
            taskTypeArg in listOf("ALARM", "TIMER", "REMINDER", "RECURRING") -> taskTypeArg
            args.has("in_seconds") || args.has("in_minutes") -> "TIMER"
            else -> "REMINDER"
        }
        var triggerAt = resolveTrigger(args, now)
            ?: return error("invalid_time", "需要 trigger_time（ISO8601 或明天早上七点这类表达）或 in_seconds/in_minutes")
        if (repeat.isNotEmpty() && triggerAt <= now) {
            triggerAt = nextOccurrence(triggerAt, repeat, now) ?: triggerAt
        }
        if (triggerAt <= now) {
            return error("invalid_time", "触发时间已经过去了，请用未来的时间（可以先调用 get_datetime 获取当前时间）")
        }
        val taskId = Ids.newId()
        val triggerId = Ids.newId()
        try {
            val d = db()
            d.beginTransaction()
            try {
                d.insert("tasks", null, ContentValues().apply {
                    put("id", taskId)
                    put("user_id", DEFAULT_USER_ID)
                    put("title", title)
                    put("detail", content)
                    put("status", "open")
                    put("due_at", triggerAt)
                    put("created_at", now)
                    put("updated_at", now)
                    put("version", 1)
                    put("schema_version", 2)
                    put("task_type", taskType)
                })
                d.insert("reminders", null, ContentValues().apply {
                    put("id", triggerId)
                    put("task_id", taskId)
                    put("message", content.ifBlank { title })
                    put("trigger_at", triggerAt)
                    put("repeat_rule", canonicalRule(repeat))
                    put("status", "pending")
                    put("created_at", now)
                    put("updated_at", now)
                    put("version", 1)
                    put("schema_version", 2)
                })
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (e: Exception) {
            Log.e(TAG, "TASK_CREATE_DB_FAIL ${e.javaClass.simpleName}")
            return error("storage_failed", "任务保存失败")
        }
        val scheduled = schedule(triggerId, taskId, title, content, taskType, triggerAt, repeat)
        if (!scheduled) {
            // 调度失败：回滚数据库状态，不能口头答应但实际没有创建
            try {
                db().update("reminders", ContentValues().apply { put("status", "cancelled") }, "id=?", arrayOf(triggerId))
                db().update("tasks", ContentValues().apply { put("status", "cancelled") }, "id=?", arrayOf(taskId))
            } catch (_: Exception) {
            }
            return error("schedule_failed", "系统闹钟调度失败，请检查闹钟/通知权限后重试")
        }
        val exact = canScheduleExact()
        recordTaskScope(taskId)
        Log.i(TAG, "TASK_CREATED id=$taskId trigger=$triggerId at=$triggerAt iso=${TimeProvider.formatIso(triggerAt)} type=$taskType repeat=${canonicalRule(repeat)} exact=$exact scope=$scopeKey")
        return JSONObject()
            .put("ok", true)
            .put("task_id", taskId)
            .put("trigger_id", triggerId)
            .put("title", title)
            .put("content", content)
            .put("task_type", taskType)
            .put("repeat_rule", canonicalRule(repeat))
            .put("trigger_at", TimeProvider.formatIso(triggerAt))
            .put("trigger_at_ms", triggerAt)
            .put("scheduled", true)
            .put("exact", exact)
            .put("message", "任务已保存并完成系统调度")
    }

    fun list(args: JSONObject = JSONObject()): JSONObject {
        val status = args.optString("status", "active").trim().lowercase()
        val dateExpr = args.optString("date").trim()
        val typeFilter = args.optString("task_type").trim().uppercase()
        val limit = args.optInt("limit", 20).coerceIn(1, 50)
        val dateRange = if (dateExpr.isNotEmpty()) {
            val c = TimeProvider.resolveDateExpr(dateExpr)
                ?: return error("invalid_date", "无法识别日期：$dateExpr")
            val start = c.timeInMillis
            start to (start + 86_400_000L)
        } else null
        val out = ArrayList<TaskRow>()
        try {
            val where = if (status == "active" || status.isEmpty()) "t.status='open'" else "1=1"
            val sql = """SELECT t.id,t.title,t.detail,t.task_type,t.status,t.due_at,
                    COALESCE(r.repeat_rule,''),COALESCE(r.id,''),COALESCE(r.trigger_at, t.due_at)
                    FROM tasks t
                    LEFT JOIN reminders r ON r.task_id=t.id AND r.status='pending' AND r.deleted_at IS NULL
                    WHERE t.deleted_at IS NULL AND $where
                    ORDER BY COALESCE(r.trigger_at, t.due_at) ASC"""
            db().rawQuery(sql, null).use { c ->
                while (c.moveToNext()) {
                    val row = TaskRow(
                        id = c.getString(0),
                        title = c.getString(1) ?: "",
                        content = c.getString(2) ?: "",
                        taskType = c.getString(3) ?: "REMINDER",
                        status = c.getString(4) ?: "open",
                        dueAt = if (c.isNull(5)) null else c.getLong(5),
                        repeatRule = c.getString(6) ?: "",
                        triggerId = c.getString(7) ?: "",
                        triggerAt = if (c.isNull(8)) 0L else c.getLong(8),
                    )
                    if (typeFilter.isNotEmpty() && row.taskType != typeFilter) continue
                    if (dateRange != null && (row.triggerAt < dateRange.first || row.triggerAt >= dateRange.second)) continue
                    out.add(row)
                    if (out.size >= limit) break
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "TASK_LIST_FAIL ${e.javaClass.simpleName}")
        }
        val arr = JSONArray()
        val now = System.currentTimeMillis()
        for (t in out) {
            arr.put(
                JSONObject()
                    .put("task_id", t.id)
                    .put("trigger_id", t.triggerId)
                    .put("title", t.title)
                    .put("content", t.content)
                    .put("task_type", t.taskType)
                    .put("status", t.status)
                    .put("repeat_rule", t.repeatRule)
                    .put("trigger_at", if (t.triggerAt > 0) TimeProvider.formatIso(t.triggerAt) else "")
                    .put("trigger_at_ms", t.triggerAt)
                    .put("in_seconds", if (t.triggerAt > now) (t.triggerAt - now) / 1000 else 0)
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("tasks", arr)
            .put("count", arr.length())
            .put("now", TimeProvider.formatIso(now))
            .put("timezone", TimeProvider.tzName())
    }

    fun update(args: JSONObject): JSONObject {
        var taskId = args.optString("task_id").trim()
        // Phase 7.5：连续修改（改成八点/再晚十分钟）没带 id 时，默认指向最近创建/修改的进行中任务
        if (taskId.isEmpty() || taskId.equals("latest", true) || taskId == "刚才那个" || taskId == "上一个") {
            taskId = latestScopedOpenTaskId()
        }
        if (taskId.isEmpty()) return error("missing_task_id", "当前终端没有可连续修改的最近任务，请先 list_tasks 查询具体 task_id")
        val existing = findTask(taskId) ?: return error("task_not_found", "找不到任务：$taskId")
        if (existing.status != "open") return error("task_not_open", "任务已结束或已取消")
        val now = System.currentTimeMillis()
        val title = args.optString("title").trim().ifBlank { existing.title }.take(80)
        val content = args.optString("content").trim().ifBlank { existing.content }.take(200)
        val repeat = if (args.has("repeat_rule")) normalizeRepeat(args.optString("repeat_rule")) else parseRule(existing.repeatRule)
        var triggerAt = existing.dueAt ?: existing.triggerAt
        val hasNewTime = args.has("trigger_time") || args.has("in_minutes") || args.has("in_seconds")
        if (hasNewTime) {
            triggerAt = resolveTrigger(args, now) ?: return error("invalid_time", "无法识别新的触发时间")
        }
        // Phase 7.5：「再晚十分钟 / 提前一点」= 在原触发时间上顺延/提前 N 分钟（可叠加在 trigger_time 之后）
        val shiftMin = args.optInt("shift_minutes", 0)
        if (shiftMin != 0) {
            triggerAt += shiftMin.coerceIn(-7 * 24 * 60, 7 * 24 * 60) * 60_000L
        }
        if (repeat.isNotEmpty() && triggerAt <= now) {
            triggerAt = nextOccurrence(triggerAt, repeat, now) ?: triggerAt
        }
        if (triggerAt <= now) return error("invalid_time", "新的触发时间已经过去了")
        // P5.2 修复8：先记住旧调度信息，失败时补偿恢复（此前提前取消旧提醒后，
        // 存储/调度失败会让任务静默丢失，rescheduleAll 也无法恢复已被取消的旧提醒）
        val oldTrigger = try {
            db().rawQuery(
                "SELECT id,message,trigger_at,repeat_rule FROM reminders WHERE task_id=? AND status='pending' ORDER BY trigger_at DESC LIMIT 1",
                arrayOf(taskId),
            ).use { c -> if (c.moveToFirst()) c else null }?.let {
                JSONObject()
                    .put("id", it.getString(0))
                    .put("message", it.getString(1) ?: "")
                    .put("trigger_at", it.getLong(2))
                    .put("repeat_rule", it.getString(3) ?: "")
            }
        } catch (_: Exception) {
            null
        }
        // 取消旧的待触发提醒
        cancelPendingReminders(taskId)
        val triggerId = Ids.newId()
        val taskType = if (repeat.isNotEmpty()) "RECURRING" else existing.taskType
        try {
            val d = db()
            d.beginTransaction()
            try {
                d.update("tasks", ContentValues().apply {
                    put("title", title)
                    put("detail", content)
                    put("due_at", triggerAt)
                    put("updated_at", now)
                    put("version", existing.version + 1)
                    put("task_type", taskType)
                }, "id=?", arrayOf(taskId))
                d.insert("reminders", null, ContentValues().apply {
                    put("id", triggerId)
                    put("task_id", taskId)
                    put("message", content.ifBlank { title })
                    put("trigger_at", triggerAt)
                    put("repeat_rule", canonicalRule(repeat))
                    put("status", "pending")
                    put("created_at", now)
                    put("updated_at", now)
                    put("version", 1)
                    put("schema_version", 2)
                })
                d.setTransactionSuccessful()
            } finally {
                d.endTransaction()
            }
        } catch (e: Exception) {
            Log.w(TAG, "TASK_UPDATE_FAIL ${e.javaClass.simpleName}")
            // 失败补偿：恢复旧提醒行并重新调度，避免旧提醒被取消后任务静默丢失
            compensateRestore(oldTrigger, taskId, title)
            return error("storage_failed", "任务修改失败（已恢复原提醒）")
        }
        // 调度失败补偿：立即重试一次；仍失败则保留 pending 行（回前台/重启时 rescheduleAll 兜底恢复）
        var scheduled = schedule(triggerId, taskId, title, content, taskType, triggerAt, repeat)
        if (!scheduled) {
            Thread.sleep(300)
            scheduled = schedule(triggerId, taskId, title, content, taskType, triggerAt, repeat)
        }
        if (!scheduled) {
            Log.w(TAG, "TASK_SCHEDULE_FAIL_COMPENSATION id=$taskId trigger=$triggerId kept_pending=true")
            return error("schedule_failed", "系统闹钟调度失败，已保留任务，回到前台后自动恢复")
        }
        val exact = canScheduleExact()
        recordTaskScope(taskId)
        Log.i(TAG, "TASK_UPDATED id=$taskId at=${TimeProvider.formatIso(triggerAt)} exact=$exact scope=$scopeKey")
        return JSONObject()
            .put("ok", true)
            .put("task_id", taskId)
            .put("trigger_id", triggerId)
            .put("title", title)
            .put("content", content)
            .put("task_type", taskType)
            .put("repeat_rule", canonicalRule(repeat))
            .put("trigger_at", TimeProvider.formatIso(triggerAt))
            .put("trigger_at_ms", triggerAt)
            .put("exact", exact)
            .put("message", "任务已修改并重新调度")
    }

    fun cancel(args: JSONObject): JSONObject {
        val taskId = args.optString("task_id").trim()
        val cancelAll = taskId in listOf("all", "*") || args.optBoolean("cancel_all", false)
        val now = System.currentTimeMillis()
        if (cancelAll) {
            if (!args.optBoolean("confirm", false)) {
                return error("need_confirm", "取消全部任务需要用户明确确认（confirm=true）")
            }
            val ids = ArrayList<String>()
            try {
                db().rawQuery("SELECT id FROM tasks WHERE status='open' AND deleted_at IS NULL", null).use { c ->
                    while (c.moveToNext()) ids.add(c.getString(0))
                }
            } catch (_: Exception) {
            }
            var n = 0
            for (id in ids) {
                cancelPendingReminders(id)
                try {
                    db().update("tasks", ContentValues().apply {
                        put("status", "cancelled"); put("updated_at", now)
                    }, "id=?", arrayOf(id))
                    n++
                } catch (_: Exception) {
                }
            }
            Log.i(TAG, "TASK_CANCEL_ALL count=$n")
            return JSONObject().put("ok", true).put("cancelled", n).put("message", "已取消 $n 个任务")
        }
        if (taskId.isEmpty()) return error("missing_task_id", "需要 task_id；取消全部请用 task_id=all 且 confirm=true")
        val resolvedId = if (taskId.equals("latest", true) || taskId == "刚才那个" || taskId == "上一个") latestScopedOpenTaskId() else taskId
        if (resolvedId.isEmpty()) return error("task_not_found", "当前终端没有可取消的最近任务，请先 list_tasks 查询具体 task_id")
        val existing = findTask(resolvedId) ?: return error("task_not_found", "找不到任务：$taskId")
        cancelPendingReminders(resolvedId)
        try {
            db().update("tasks", ContentValues().apply {
                put("status", "cancelled"); put("updated_at", now)
            }, "id=?", arrayOf(resolvedId))
        } catch (_: Exception) {
            return error("storage_failed", "取消任务失败")
        }
        Log.i(TAG, "TASK_CANCELLED id=$resolvedId title=${existing.title}")
        return JSONObject().put("ok", true).put("cancelled", 1).put("task_id", resolvedId)
            .put("title", existing.title).put("message", "已取消：${existing.title}")
    }

    /** 贪睡：对正在响铃的任务创建一个延后提醒。 */
    fun createSnooze(taskId: String?, title: String, content: String, minutes: Int): JSONObject {
        val m = minutes.coerceIn(1, 240)
        return create(JSONObject().put("title", title.ifBlank { "提醒" }).put("content", content)
            .put("in_minutes", m).put("task_type", "SNOOZE"))
    }

    // ---------------- 触发与去重 ----------------

    /**
     * AlarmReceiver 收到广播后调用：校验 pending → 标记已触发 → 周期任务安排下一次。
     * 返回 ring=true 表示应当响铃（重复广播会被去重）。
     */
    fun handleFired(payload: JSONObject): JSONObject {
        val triggerId = payload.optString("trigger_id")
        if (triggerId.isEmpty()) return JSONObject().put("ok", false).put("ring", false).put("reason", "missing_trigger")
        val now = System.currentTimeMillis()
        var taskId = payload.optString("task_id")
        var repeatRule = ""
        var triggerAt = payload.optLong("trigger_at", now)
        try {
            db().rawQuery("SELECT task_id,status,repeat_rule,trigger_at FROM reminders WHERE id=?", arrayOf(triggerId)).use { c ->
                if (!c.moveToFirst()) return JSONObject().put("ok", true).put("ring", false).put("reason", "reminder_missing")
                val status = c.getString(1) ?: ""
                if (status != "pending") return JSONObject().put("ok", true).put("ring", false).put("reason", "already_$status")
                taskId = c.getString(0) ?: taskId
                repeatRule = c.getString(2) ?: ""
                triggerAt = c.getLong(3)
            }
        } catch (e: Exception) {
            Log.w(TAG, "TASK_FIRE_QUERY_FAIL ${e.javaClass.simpleName}")
        }
        try {
            db().update("reminders", ContentValues().apply {
                put("status", "fired"); put("updated_at", now)
            }, "id=?", arrayOf(triggerId))
        } catch (_: Exception) {
        }
        val task = if (taskId.isNotEmpty()) findTask(taskId) else null
        val title = payload.optString("title").ifBlank { task?.title ?: "提醒" }
        val content = payload.optString("content").ifBlank { task?.content ?: "" }
        val taskType = payload.optString("task_type").ifBlank { task?.taskType ?: "REMINDER" }
        if (task != null && task.status == "open") {
            if (repeatRule.isNotEmpty()) {
                val rule = parseRule(repeatRule)
                val next = nextOccurrence(triggerAt, rule, maxOf(now, triggerAt))
                if (next != null) {
                    val nextTriggerId = Ids.newId()
                    try {
                        val d = db()
                        d.beginTransaction()
                        try {
                            d.insert("reminders", null, ContentValues().apply {
                                put("id", nextTriggerId)
                                put("task_id", taskId)
                                put("message", content.ifBlank { title })
                                put("trigger_at", next)
                                put("repeat_rule", canonicalRule(rule))
                                put("status", "pending")
                                put("created_at", now)
                                put("updated_at", now)
                                put("version", 1)
                                put("schema_version", 2)
                            })
                            d.update("tasks", ContentValues().apply {
                                put("due_at", next); put("updated_at", now)
                            }, "id=?", arrayOf(taskId))
                            d.setTransactionSuccessful()
                        } finally {
                            d.endTransaction()
                        }
                        schedule(nextTriggerId, taskId, title, content, taskType, next, rule)
                        Log.i(TAG, "TASK_REPEAT_NEXT task=$taskId trigger=$nextTriggerId at=${TimeProvider.formatIso(next)} rule=${canonicalRule(rule)}")
                    } catch (e: Exception) {
                        Log.w(TAG, "TASK_REPEAT_SCHEDULE_FAIL ${e.javaClass.simpleName}")
                    }
                }
            } else {
                try {
                    db().update("tasks", ContentValues().apply {
                        put("status", "done"); put("updated_at", now)
                    }, "id=?", arrayOf(taskId))
                } catch (_: Exception) {
                }
            }
        }
        Log.i(TAG, "TASK_FIRED trigger=$triggerId task=$taskId title=$title")
        return JSONObject()
            .put("ok", true)
            .put("ring", true)
            .put("payload", JSONObject()
                .put("source", "local_task")
                .put("trigger_id", triggerId)
                .put("task_id", taskId)
                .put("title", title)
                .put("content", content)
                .put("task_type", taskType)
                .put("trigger_at", triggerAt))
    }

    // ---------------- 调度 ----------------

    private fun schedule(triggerId: String, taskId: String, title: String, content: String, taskType: String, triggerAt: Long, repeat: Map<String, Any>): Boolean {
        val payload = JSONObject()
            .put("source", "local_task")
            .put("trigger_id", triggerId)
            .put("task_id", taskId)
            .put("title", title)
            .put("content", content)
            .put("task_type", taskType)
            .put("trigger_at", triggerAt)
            .put("repeat_rule", canonicalRule(repeat))
        return try {
            val intent = Intent(appCtx, AlarmReceiver::class.java)
                .setAction(AlarmController.ACTION_LOCAL_ALARM)
                .putExtra(AlarmController.EXTRA_TRIGGER, payload.toString())
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pi = PendingIntent.getBroadcast(appCtx, triggerId.hashCode(), intent, flags)
            val exact = if (Build.VERSION.SDK_INT >= 31) alarmManager.canScheduleExactAlarms() else true
            if (Build.VERSION.SDK_INT >= 23 && exact) {
                // 使用 setAlarmClock：用户可见的闹钟级调度，vivo OriginOS 后台冻结时也不会被延迟
                try {
                    val show = PendingIntent.getActivity(
                        appCtx, 0,
                        Intent(appCtx, com.deskpet.eyes.MainActivity::class.java),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )
                    alarmManager.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, show), pi)
                } catch (_: Exception) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
                }
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "TASK_SCHEDULE_FAIL ${e.javaClass.simpleName}")
            false
        }
    }

    /** P5.2 修复8：update 失败补偿——按旧提醒信息重建 reminder 行并重新调度。 */
    private fun compensateRestore(old: JSONObject?, taskId: String, title: String) {
        if (old == null) return
        try {
            val rid = old.optString("id")
            val at = old.optLong("trigger_at")
            if (rid.isBlank() || at <= 0) return
            db().update("reminders", ContentValues().apply {
                put("status", "pending")
                put("trigger_at", at)
                put("updated_at", System.currentTimeMillis())
            }, "id=? AND status='cancelled'", arrayOf(rid))
            val ok = schedule(rid, taskId, title, old.optString("message").ifBlank { title },
                "REMINDER", at, parseRule(old.optString("repeat_rule")))
            Log.i(TAG, "TASK_UPDATE_COMPENSATE id=$taskId rid=$rid restored=$ok at=$at")
        } catch (e: Exception) {
            Log.w(TAG, "TASK_UPDATE_COMPENSATE_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun cancelPendingReminders(taskId: String) {        try {
            val ids = ArrayList<String>()
            db().rawQuery("SELECT id FROM reminders WHERE task_id=? AND status='pending'", arrayOf(taskId)).use { c ->
                while (c.moveToNext()) ids.add(c.getString(0))
            }
            for (rid in ids) {
                try {
                    val intent = Intent(appCtx, AlarmReceiver::class.java).setAction(AlarmController.ACTION_LOCAL_ALARM)
                    val pi = PendingIntent.getBroadcast(appCtx, rid.hashCode(), intent, PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)
                    if (pi != null) alarmManager.cancel(pi)
                } catch (_: Exception) {
                }
                db().update("reminders", ContentValues().apply {
                    put("status", "cancelled"); put("updated_at", System.currentTimeMillis())
                }, "id=?", arrayOf(rid))
            }
        } catch (_: Exception) {
        }
    }

    /** 开机 / 时间或时区变化 / 回到前台时恢复所有待触发提醒。返回恢复数量。 */
    fun rescheduleAll(): Int {
        val now = System.currentTimeMillis()
        var n = 0
        try {
            val rows = ArrayList<JSONObject>()
            val sql = """SELECT r.id,r.task_id,r.message,r.trigger_at,r.repeat_rule,t.title,t.detail,t.task_type,t.status
                    FROM reminders r JOIN tasks t ON t.id=r.task_id
                    WHERE r.status='pending' AND r.deleted_at IS NULL AND t.deleted_at IS NULL AND t.status='open'"""
            db().rawQuery(sql, null).use { c ->
                while (c.moveToNext()) {
                    rows.add(JSONObject()
                        .put("trigger_id", c.getString(0))
                        .put("task_id", c.getString(1) ?: "")
                        .put("message", c.getString(2) ?: "")
                        .put("trigger_at", c.getLong(3))
                        .put("repeat_rule", c.getString(4) ?: "")
                        .put("title", c.getString(5) ?: "")
                        .put("content", c.getString(6) ?: "")
                        .put("task_type", c.getString(7) ?: "REMINDER"))
                }
            }
            for (o in rows) {
                val rule = parseRule(o.optString("repeat_rule"))
                var at = o.optLong("trigger_at")
                if (at <= now) {
                    if (rule.isNotEmpty()) {
                        val next = nextOccurrence(at, rule, now) ?: continue
                        try {
                            db().update("reminders", ContentValues().apply {
                                put("trigger_at", next); put("updated_at", now)
                            }, "id=?", arrayOf(o.optString("trigger_id")))
                            db().update("tasks", ContentValues().apply {
                                put("due_at", next); put("updated_at", now)
                            }, "id=?", arrayOf(o.optString("task_id")))
                        } catch (_: Exception) {
                        }
                        at = next
                    } else {
                        // 错过的一次性提醒：尽快补响
                        at = now + 1500
                    }
                }
                if (schedule(
                        o.optString("trigger_id"), o.optString("task_id"),
                        o.optString("title").ifBlank { o.optString("message") }, o.optString("content"),
                        o.optString("task_type"), at, rule,
                    )
                ) n++
            }
        } catch (e: Exception) {
            Log.w(TAG, "TASK_RESCHEDULE_FAIL ${e.javaClass.simpleName}")
        }
        if (n > 0) Log.i(TAG, "TASK_RESCHEDULED count=$n")
        return n
    }

    fun pendingCount(): Int = try {
        db().rawQuery("SELECT COUNT(*) FROM reminders WHERE status='pending' AND deleted_at IS NULL", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
    } catch (_: Exception) {
        0
    }

    fun canScheduleExact(): Boolean =
        if (Build.VERSION.SDK_INT >= 31) alarmManager.canScheduleExactAlarms() else true

    // ---------------- 查询辅助 ----------------

    private data class FullTask(
        val id: String, val title: String, val content: String, val taskType: String,
        val status: String, val dueAt: Long?, val repeatRule: String, val triggerId: String, val triggerAt: Long,
        val version: Int,
    )

    /** Phase 7.5：最近创建/修改的进行中任务（连续修改/取消 "刚才那个" 时使用）。 */
    fun latestOpenTaskId(): String = try {
        db().rawQuery(
            "SELECT id FROM tasks WHERE status='open' AND deleted_at IS NULL ORDER BY updated_at DESC, created_at DESC LIMIT 1",
            null,
        ).use { c -> if (c.moveToFirst()) c.getString(0) ?: "" else "" }
    } catch (_: Exception) {
        ""
    }

    private fun findTask(taskId: String): FullTask? = try {
        db().rawQuery(
            """SELECT t.id,t.title,t.detail,t.task_type,t.status,t.due_at,t.version,
                COALESCE(r.repeat_rule,''),COALESCE(r.id,''),COALESCE(r.trigger_at,t.due_at)
                FROM tasks t LEFT JOIN reminders r ON r.task_id=t.id AND r.status='pending'
                WHERE t.id=? AND t.deleted_at IS NULL LIMIT 1""",
            arrayOf(taskId),
        ).use { c ->
            if (!c.moveToFirst()) null else FullTask(
                id = c.getString(0), title = c.getString(1) ?: "", content = c.getString(2) ?: "",
                taskType = c.getString(3) ?: "REMINDER", status = c.getString(4) ?: "open",
                dueAt = if (c.isNull(5)) null else c.getLong(5), version = c.getInt(6),
                repeatRule = c.getString(7) ?: "", triggerId = c.getString(8) ?: "",
                triggerAt = if (c.isNull(9)) 0L else c.getLong(9),
            )
        }
    } catch (_: Exception) {
        null
    }

    private fun resolveTrigger(args: JSONObject, now: Long): Long? {
        if (args.has("in_seconds") && !args.isNull("in_seconds")) {
            val s = args.optDouble("in_seconds", Double.NaN)
            if (!s.isNaN()) return now + (s * 1000).toLong()
        }
        if (args.has("in_minutes") && !args.isNull("in_minutes")) {
            val m = args.optDouble("in_minutes", Double.NaN)
            if (!m.isNaN()) return now + (m * 60_000).toLong()
        }
        val text = args.optString("trigger_time").trim()
        if (text.isNotEmpty()) return TimeProvider.parseDateTime(text, now)
        return null
    }

    // ---------------- 周期规则 ----------------

    private fun parseRule(raw: String): Map<String, Any> = normalizeRepeat(raw)

    /** 归一化为规范字符串：daily / weekdays / weekends / weekly:1,3 / monthly:15 / interval:秒 */
    fun normalizeRepeat(raw: String): Map<String, Any> {
        val text = raw.trim().lowercase()
        if (text.isEmpty() || text in listOf("none", "once", "single", "不重复", "一次")) return emptyMap()
        if (text in listOf("daily", "每天", "每日", "天天")) return mapOf("type" to "daily")
        if (text in listOf("weekdays", "工作日", "周一到周五", "周一至周五", "weekday", "每工作日")) return mapOf("type" to "weekdays")
        if (text in listOf("weekends", "周末", "每周末")) return mapOf("type" to "weekends")
        if (text.startsWith("weekly")) {
            val days = Regex("[a-z]+|\\d").findAll(text.substringAfter(":", "")).mapNotNull { parseWeekday(it.value) }.toSortedSet().toList()
            return mapOf("type" to "weekly", "days" to (days.ifEmpty { listOf(1) }))
        }
        if (text.startsWith("monthly")) {
            val day = Regex("\\d+").find(text.substringAfter(":", ""))?.value?.toIntOrNull()?.coerceIn(1, 31) ?: 1
            return mapOf("type" to "monthly", "day" to day)
        }
        if (text.startsWith("interval")) {
            val sec = Regex("\\d+").find(text.substringAfter(":", ""))?.value?.toIntOrNull() ?: 0
            return if (sec > 0) mapOf("type" to "interval", "seconds" to sec) else emptyMap()
        }
        // 中文：每周一至周五 / 每周一到周五 / 每周一、周三 / 每周一 / 每月15号 / 每30分钟
        Regex("每周\\s*([一二三四五六日天])\\s*(?:到|至|~|-)\\s*(?:周|星期)?([一二三四五六日天])").find(text)?.let { m ->
            val a = parseWeekday("周${m.groupValues[1]}") ?: 1
            val b = parseWeekday("周${m.groupValues[2]}") ?: 5
            val set = (minOf(a, b)..maxOf(a, b)).toList()
            return if (set == listOf(1, 2, 3, 4, 5)) mapOf("type" to "weekdays") else mapOf("type" to "weekly", "days" to set)
        }
        if (text.contains("每周") || text.contains("每星期") || text.contains("每礼拜")) {
            val days = Regex("[一二三四五六日天]").findAll(text).mapNotNull { parseWeekday("周${it.value}") }.toSortedSet().toList()
            return if (days.isEmpty()) emptyMap() else mapOf("type" to "weekly", "days" to days)
        }
        if (text.contains("每月") || text.contains("每个月")) {
            val day = Regex("(\\d{1,2})").find(text)?.value?.toIntOrNull()?.coerceIn(1, 31) ?: 1
            return mapOf("type" to "monthly", "day" to day)
        }
        Regex("每\\s*(\\d+)\\s*分钟").find(text)?.let { m ->
            val sec = (m.groupValues[1].toIntOrNull() ?: 0) * 60
            if (sec > 0) return mapOf("type" to "interval", "seconds" to sec)
        }
        Regex("每\\s*(\\d+)\\s*小时").find(text)?.let { m ->
            val sec = (m.groupValues[1].toIntOrNull() ?: 0) * 3600
            if (sec > 0) return mapOf("type" to "interval", "seconds" to sec)
        }
        return emptyMap()
    }

    fun canonicalRule(rule: Map<String, Any>): String {
        val type = rule["type"] as? String ?: return ""
        return when (type) {
            "daily" -> "daily"
            "weekdays" -> "weekdays"
            "weekends" -> "weekends"
            "weekly" -> "weekly:" + ((rule["days"] as? List<*>)?.joinToString(",") { it.toString() } ?: "1")
            "monthly" -> "monthly:${rule["day"] ?: 1}"
            "interval" -> "interval:${rule["seconds"] ?: 0}"
            else -> ""
        }
    }

    private fun parseWeekday(v: String): Int? {
        val t = v.trim().lowercase()
        t.toIntOrNull()?.let { if (it in 1..7) return it }
        return when (t) {
            "mon", "monday", "周一", "星期一", "1" -> 1
            "tue", "tues", "tuesday", "周二", "星期二", "2" -> 2
            "wed", "wednesday", "周三", "星期三", "3" -> 3
            "thu", "thur", "thurs", "thursday", "周四", "星期四", "4" -> 4
            "fri", "friday", "周五", "星期五", "5" -> 5
            "sat", "saturday", "周六", "星期六", "6" -> 6
            "sun", "sunday", "周日", "星期日", "星期天", "周天", "7" -> 7
            else -> null
        }
    }

    /** 计算严格晚于 afterMs 的下一次触发时间。 */
    fun nextOccurrence(baseMs: Long, rule: Map<String, Any>, afterMs: Long): Long? {
        if (rule.isEmpty()) return null
        val tz = TimeProvider.tz()
        val base = TimeProvider.calendar(baseMs, tz)
        val type = rule["type"] as? String ?: return null
        if (type == "interval") {
            val step = ((rule["seconds"] as? Number)?.toLong() ?: 0L) * 1000L
            if (step <= 0) return null
            if (baseMs > afterMs) return baseMs
            return baseMs + ((afterMs - baseMs) / step + 1) * step
        }
        if (baseMs > afterMs) return baseMs
        val after = TimeProvider.calendar(afterMs, tz)
        fun atLocal(dayCal: Calendar): Calendar = (dayCal.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, base.get(Calendar.HOUR_OF_DAY))
            set(Calendar.MINUTE, base.get(Calendar.MINUTE))
            set(Calendar.SECOND, base.get(Calendar.SECOND))
            set(Calendar.MILLISECOND, 0)
        }
        val cand = (after.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }
        when (type) {
            "daily" -> {
                for (i in 0 until 400) {
                    val c = atLocal(cand)
                    if (c.timeInMillis > afterMs) return c.timeInMillis
                    cand.add(Calendar.DAY_OF_YEAR, 1)
                }
                return null
            }
            "weekdays", "weekends", "weekly" -> {
                val days: Set<Int> = when (type) {
                    "weekdays" -> setOf(1, 2, 3, 4, 5)
                    "weekends" -> setOf(6, 7)
                    else -> ((rule["days"] as? List<*>)?.mapNotNull { (it as? Number)?.toInt() }?.toSet() ?: emptySet())
                        .ifEmpty { setOf(TimeProvider.weekdayIso(base.get(Calendar.DAY_OF_WEEK))) }
                }
                for (i in 0 until 800) {
                    if (TimeProvider.weekdayIso(cand.get(Calendar.DAY_OF_WEEK)) in days) {
                        val c = atLocal(cand)
                        if (c.timeInMillis > afterMs) return c.timeInMillis
                    }
                    cand.add(Calendar.DAY_OF_YEAR, 1)
                }
                return null
            }
            "monthly" -> {
                val targetDay = (rule["day"] as? Number)?.toInt() ?: base.get(Calendar.DAY_OF_MONTH)
                val y = cand.get(Calendar.YEAR)
                val m = cand.get(Calendar.MONTH)
                var year = y
                var month = m
                for (i in 0 until 240) {
                    val cal = (cand.clone() as Calendar).apply {
                        set(Calendar.YEAR, year)
                        set(Calendar.MONTH, month)
                        set(Calendar.DAY_OF_MONTH, 1)
                    }
                    val last = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
                    cal.set(Calendar.DAY_OF_MONTH, targetDay.coerceIn(1, last))
                    val c = atLocal(cal)
                    if (c.timeInMillis > afterMs) return c.timeInMillis
                    month++
                    if (month > 11) {
                        month = 0; year++
                    }
                }
                return null
            }
        }
        return null
    }

    private fun error(code: String, message: String): JSONObject =
        JSONObject().put("ok", false).put("error", code).put("message", message)

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
