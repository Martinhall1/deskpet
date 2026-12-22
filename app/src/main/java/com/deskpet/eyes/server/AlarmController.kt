package com.deskpet.eyes.server

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.engine.Emotion
import com.deskpet.eyes.engine.EyeEngine
import com.deskpet.eyes.voice.VoiceSession
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * P4.5 桌宠端闹钟/提醒控制器：
 * - 接收服务器通知/备用计划/停止指令
 * - 响铃时唤醒表情、播放本地提示音、尽力 TTS 播报内容
 * - 触摸/按钮停止、稍后提醒（服务端创建贪睡任务）、语音控制
 * - 本地备用计划（AlarmManager + 前台 Handler），与服务器通知共享 trigger_id 去重
 * - 响铃期间抑制本地 VAD/唤醒，避免扬声器回声持续误触发
 */
class AlarmController(
    private val ctx: Context,
    private val engine: EyeEngine,
    private val session: VoiceSession,
) : ServerClient.Listener {

    data class ActiveAlarm(
        val triggerId: String,
        val taskId: String,
        val title: String,
        val content: String,
        val taskType: String,
        val triggerAt: Long,
        val fromBackup: Boolean,
    )

    data class Preplan(
        val triggerId: String,
        val taskId: String,
        val triggerAt: Long,
        val title: String,
        val content: String,
        val taskType: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("trigger_id", triggerId)
            .put("task_id", taskId)
            .put("trigger_at", triggerAt)
            .put("title", title)
            .put("content", content)
            .put("task_type", taskType)
    }

    private val appCtx = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val prefs = appCtx.getSharedPreferences("deskpet_alarm", Context.MODE_PRIVATE)
    private val store = ServerStore(appCtx)
    private val alarmManager = appCtx.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    @Volatile var active: ActiveAlarm? = null
        private set
    @Volatile private var mutedForVoice = false
    var onUiChanged: ((ActiveAlarm?) -> Unit)? = null
    var onNotice: ((String) -> Unit)? = null

    private var tone: ToneGenerator? = null
    private var ringingLoop: Runnable? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: String? = null
    private val handlerBackups = HashMap<String, Runnable>()
    private val preplans = HashMap<String, Preplan>()

    init {
        loadPreplans()
    }

    // ---------------- 生命周期 ----------------

    /** MainActivity onResume 调用：重新装载本地备用计划并补排未来备份；同时恢复本地任务闹钟。 */
    fun onForeground() {
        main.post {
            try {
                com.deskpet.eyes.core.tasks.LocalTaskManager(appCtx).rescheduleAll()
            } catch (_: Exception) {
            }
            loadPreplans()
            val now = System.currentTimeMillis()
            val it = ArrayList(preplans.values)
            for (p in it) {
                if (p.triggerAt <= now) {
                    preplans.remove(p.triggerId)
                    if (!isDone(p.triggerId)) fireLocalBackup(p.toJson())
                } else {
                    scheduleBackup(p)
                }
            }
            savePreplans()
            firePendingLocalAlarm()
        }
    }

    fun release() {
        stopTone()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Exception) {
        }
        tts = null
        ttsReady = false
        for (r in handlerBackups.values) main.removeCallbacks(r)
        handlerBackups.clear()
        onUiChanged = null
        onNotice = null
        active = null
    }

    // ---------------- ServerClient.Listener ----------------

    override fun onNotification(data: JSONObject) {
        main.post {
            val triggerId = data.optString("trigger_id")
            if (triggerId.isBlank()) return@post
            if (isDone(triggerId)) {
                Log.i(TAG, "ALARM_DEDUP trigger=$triggerId reason=done")
                ServerClient.get(appCtx).ack(triggerId, "acknowledged")
                return@post
            }
            val cur = active
            if (cur != null && cur.triggerId == triggerId) {
                Log.i(TAG, "ALARM_DEDUP trigger=$triggerId reason=ringing")
                return@post
            }
            removePreplan(triggerId)
            cancelBackup(triggerId)
            val alarm = ActiveAlarm(
                triggerId = triggerId,
                taskId = data.optString("task_id"),
                title = data.optString("title", "提醒"),
                content = data.optString("content", ""),
                taskType = data.optString("task_type", "REMINDER"),
                triggerAt = data.optLong("trigger_at", System.currentTimeMillis()),
                fromBackup = false,
            )
            startRinging(alarm)
        }
    }

    override fun onNotificationStop(triggerId: String) {
        main.post {
            cancelBackup(triggerId)
            removePreplan(triggerId)
            val cur = active
            if (cur != null && cur.triggerId == triggerId) {
                stopRingingInternal(markDone = true, sendAck = false, reason = "stopped_by_other")
            }
        }
    }

    override fun onPreplan(data: JSONObject) {
        main.post {
            val p = parsePreplan(data) ?: return@post
            if (isDone(p.triggerId)) return@post
            preplans[p.triggerId] = p
            savePreplans()
            scheduleBackup(p)
            Log.i(TAG, "ALARM_PREPLAN trigger=${p.triggerId} at=${p.triggerAt} title=${p.title}")
        }
    }

    override fun onPreplanCancel(triggerId: String) {
        main.post {
            removePreplan(triggerId)
            cancelBackup(triggerId)
            Log.i(TAG, "ALARM_PREPLAN_CANCEL trigger=$triggerId")
        }
    }

    override fun onStateSync(data: JSONObject) {
        main.post {
            val arr = data.optJSONArray("active_preplans") ?: JSONArray()
            val keep = HashSet<String>()
            for (i in 0 until arr.length()) {
                val p = parsePreplan(arr.optJSONObject(i) ?: continue) ?: continue
                if (isDone(p.triggerId)) continue
                keep.add(p.triggerId)
                preplans[p.triggerId] = p
                if (p.triggerAt > System.currentTimeMillis()) scheduleBackup(p)
            }
            // 服务端 active_preplans 是权威集合：本地多余的旧备用计划一律清理
            val stale = preplans.keys.filter { it !in keep }
            for (id in stale) {
                preplans.remove(id)
                cancelBackup(id)
            }
            savePreplans()
            Log.i(TAG, "ALARM_PREPLAN_SYNC active=${keep.size} cleared=${stale.size}")
        }
    }

    override fun onBroadcast(data: JSONObject) {
        main.post {
            val msg = data.optString("message")
            if (msg.isNotBlank()) {
                Log.i(TAG, "BROADCAST_TEST message=$msg")
                onNotice?.invoke("广播：$msg")
            }
        }
    }

    override fun onAlarmStoppedByTool() {
        main.post {
            val cur = active
            if (cur != null) {
                Log.i(TAG, "ALARM_STOP_BY_TOOL trigger=${cur.triggerId}")
                stopRingingInternal(markDone = true, sendAck = false, reason = "voice_tool")
            }
        }
    }

    // ---------------- 响铃控制 ----------------

    private fun startRinging(a: ActiveAlarm) {
        if (active != null) {
            stopRingingInternal(markDone = true, sendAck = true, reason = "replaced")
        }
        active = a
        mutedForVoice = false
        onUiChanged?.invoke(a)
        session.onAlarmStarted()
        engine.setEmotion(Emotion.CURIOUS, 0.9f, 2000)
        startTone()
        speak(a)
        if (!a.fromBackup) ServerClient.get(appCtx).sendReceipt(a.triggerId, "played")
        Log.i(TAG, "ALARM_RING trigger=${a.triggerId} source=${if (a.fromBackup) "local_backup" else "server"} title=${a.title} type=${a.taskType}")
    }

    private fun startTone() {
        stopTone()
        val volume = store.load().reminderVolume.coerceIn(0, 100)
        val gen = try {
            ToneGenerator(AudioManager.STREAM_MUSIC, volume.coerceAtLeast(1))
        } catch (e: Exception) {
            Log.w(TAG, "ALARM_TONE_INIT_FAIL ${e.javaClass.simpleName}")
            null
        }
        tone = gen
        val loop = object : Runnable {
            override fun run() {
                if (active == null || mutedForVoice) return
                try {
                    gen?.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 750)
                } catch (_: Exception) {
                }
                main.postDelayed(this, 1200L)
            }
        }
        ringingLoop = loop
        main.post(loop)
        Log.i(TAG, "ALARM_TONE volume=$volume")
    }

    private fun stopTone() {
        ringingLoop?.let { main.removeCallbacks(it) }
        ringingLoop = null
        try {
            tone?.stopTone()
            tone?.release()
        } catch (_: Exception) {
        }
        tone = null
        try {
            tts?.stop()
        } catch (_: Exception) {
        }
        pendingSpeech = null
    }

    private fun speak(a: ActiveAlarm) {
        val text = listOf(a.title, a.content).filter { it.isNotBlank() }.joinToString("，")
        if (text.isBlank()) return
        ensureTts()
        if (ttsReady) {
            try {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "alarm-${a.triggerId}")
            } catch (e: Exception) {
                Log.w(TAG, "ALARM_TTS_FAIL ${e.javaClass.simpleName}")
            }
        } else {
            pendingSpeech = text
        }
    }

    private fun ensureTts() {
        if (tts != null) return
        try {
            tts = TextToSpeech(appCtx) { status ->
                main.post {
                    ttsReady = status == TextToSpeech.SUCCESS
                    if (ttsReady) {
                        try {
                            tts?.language = Locale.SIMPLIFIED_CHINESE
                        } catch (_: Exception) {
                        }
                    }
                    val text = pendingSpeech
                    pendingSpeech = null
                    val cur = active
                    if (ttsReady && text != null && cur != null && !mutedForVoice) {
                        try {
                            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "alarm-${cur.triggerId}")
                        } catch (_: Exception) {
                        }
                    }
                    Log.i(TAG, "ALARM_TTS_READY ready=$ttsReady")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "ALARM_TTS_INIT_FAIL ${e.javaClass.simpleName}")
            ttsReady = false
        }
    }

    fun stopRinging(reason: String = "user_touch") {
        main.post { stopRingingInternal(markDone = true, sendAck = true, ackStatus = "acknowledged", reason = reason) }
    }

    fun snooze(minutes: Int = 5) {
        main.post {
            val a = active ?: return@post
            stopTone()
            markDone(a.triggerId)
            active = null
            mutedForVoice = false
            onUiChanged?.invoke(null)
            session.onAlarmFinished()
            engine.setEmotion(Emotion.RELAXED, 0.5f, 900)
            removePreplan(a.triggerId)
            cancelBackup(a.triggerId)
            // P4.6.8 本地贪睡：不依赖服务器，直接创建一个延后提醒
            try {
                com.deskpet.eyes.core.tasks.LocalTaskManager(appCtx)
                    .createSnooze(a.taskId, a.title, a.content, minutes)
            } catch (e: Exception) {
                Log.w(TAG, "ALARM_SNOOZE_LOCAL_FAIL ${e.javaClass.simpleName}")
            }
            ServerClient.get(appCtx).ack(a.triggerId, "snoozed", minutes)
            Log.i(TAG, "ALARM_SNOOZE trigger=${a.triggerId} minutes=$minutes local=true")
        }
    }

    /** 语音控制：暂时静音并让出麦克风，交给实时语音模型调用 stop_alarm / snooze_task。 */
    fun beginVoiceControl(): Boolean {
        val a = active ?: return false
        stopTone()
        mutedForVoice = true
        onUiChanged?.invoke(null)
        session.onAlarmFinished()
        Log.i(TAG, "ALARM_VOICE_CONTROL trigger=${a.triggerId}")
        return true
    }

    fun resumeIfActive() {
        main.post {
            val a = active ?: return@post
            if (!mutedForVoice) return@post
            mutedForVoice = false
            if (active != a) return@post
            onUiChanged?.invoke(a)
            session.onAlarmStarted()
            startTone()
            speak(a)
            Log.i(TAG, "ALARM_RESUME trigger=${a.triggerId}")
        }
    }

    private fun stopRingingInternal(markDone: Boolean, sendAck: Boolean, ackStatus: String = "acknowledged", reason: String) {
        val a = active ?: return
        stopTone()
        if (markDone) markDone(a.triggerId)
        active = null
        mutedForVoice = false
        onUiChanged?.invoke(null)
        session.onAlarmFinished()
        if (sendAck) ServerClient.get(appCtx).ack(a.triggerId, ackStatus)
        engine.setEmotion(Emotion.RELAXED, 0.5f, 900)
        removePreplan(a.triggerId)
        cancelBackup(a.triggerId)
        Log.i(TAG, "ALARM_STOP trigger=${a.triggerId} reason=$reason ack=$sendAck status=$ackStatus")
    }

    // ---------------- 本地备用计划 ----------------

    private fun parsePreplan(o: JSONObject): Preplan? {
        val id = o.optString("trigger_id")
        if (id.isBlank()) return null
        return Preplan(
            triggerId = id,
            taskId = o.optString("task_id"),
            triggerAt = o.optLong("trigger_at", 0L),
            title = o.optString("title", "提醒"),
            content = o.optString("content", ""),
            taskType = o.optString("task_type", "REMINDER"),
        )
    }

    private fun scheduleBackup(p: Preplan) {
        cancelBackup(p.triggerId)
        val delay = p.triggerAt - System.currentTimeMillis()
        if (delay <= 0) return
        val r = Runnable {
            handlerBackups.remove(p.triggerId)
            removePreplan(p.triggerId)
            fireLocalBackup(p.toJson())
        }
        handlerBackups[p.triggerId] = r
        main.postDelayed(r, delay)
        try {
            val intent = Intent(appCtx, AlarmReceiver::class.java)
                .setAction(ACTION_LOCAL_ALARM)
                .putExtra(EXTRA_TRIGGER, p.toJson().toString())
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            val pi = PendingIntent.getBroadcast(appCtx, p.triggerId.hashCode(), intent, flags)
            if (Build.VERSION.SDK_INT >= 31 && alarmManager.canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, p.triggerAt, pi)
            } else {
                alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, p.triggerAt, pi)
            }
        } catch (e: Exception) {
            Log.w(TAG, "ALARM_BACKUP_ALARM_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun cancelBackup(triggerId: String) {
        handlerBackups.remove(triggerId)?.let { main.removeCallbacks(it) }
        try {
            val intent = Intent(appCtx, AlarmReceiver::class.java).setAction(ACTION_LOCAL_ALARM)
            val flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            val pi = PendingIntent.getBroadcast(appCtx, triggerId.hashCode(), intent, flags)
            if (pi != null) alarmManager.cancel(pi)
        } catch (_: Exception) {
        }
    }

    fun fireLocalBackup(json: JSONObject) {
        main.post {
            val p = parsePreplan(json) ?: return@post
            if (isDone(p.triggerId)) return@post
            val cur = active
            if (cur != null && cur.triggerId == p.triggerId) return@post
            removePreplan(p.triggerId)
            cancelBackup(p.triggerId)
            val alarm = ActiveAlarm(
                triggerId = p.triggerId,
                taskId = p.taskId,
                title = p.title,
                content = p.content,
                taskType = p.taskType,
                triggerAt = p.triggerAt,
                fromBackup = true,
            )
            startRinging(alarm)
        }
    }

    fun firePendingLocalAlarm() {
        val raw = prefs.getString("pending_local_alarm", null) ?: return
        prefs.edit().remove("pending_local_alarm").apply()
        try {
            fireLocalBackup(JSONObject(raw))
        } catch (_: Exception) {
        }
    }

    // ---------------- 持久化 ----------------

    private fun loadPreplans() {
        preplans.clear()
        try {
            val arr = JSONArray(prefs.getString("preplans", "[]"))
            for (i in 0 until arr.length()) {
                val p = parsePreplan(arr.optJSONObject(i) ?: continue) ?: continue
                preplans[p.triggerId] = p
            }
        } catch (_: Exception) {
        }
    }

    private fun savePreplans() {
        val arr = JSONArray()
        for (p in preplans.values) arr.put(p.toJson())
        prefs.edit().putString("preplans", arr.toString()).apply()
    }

    private fun removePreplan(triggerId: String) {
        if (preplans.remove(triggerId) != null) savePreplans()
    }

    private fun doneSet(): LinkedHashSet<String> {
        val out = LinkedHashSet<String>()
        try {
            val arr = JSONArray(prefs.getString("done_triggers", "[]"))
            for (i in 0 until arr.length()) out.add(arr.optString(i))
        } catch (_: Exception) {
        }
        return out
    }

    private fun isDone(triggerId: String): Boolean = doneSet().contains(triggerId)

    private fun markDone(triggerId: String) {
        val set = doneSet()
        set.remove(triggerId)
        set.add(triggerId)
        while (set.size > 120) {
            val first = set.first()
            set.remove(first)
        }
        val arr = JSONArray()
        for (id in set) arr.put(id)
        prefs.edit().putString("done_triggers", arr.toString()).apply()
    }

    // ---------------- 调试 / 状态 ----------------

    fun hasActive(): Boolean = active != null

    fun activeJson(): JSONObject {
        val a = active ?: return JSONObject().put("active", false)
        return JSONObject()
            .put("active", true)
            .put("trigger_id", a.triggerId)
            .put("task_id", a.taskId)
            .put("title", a.title)
            .put("content", a.content)
            .put("task_type", a.taskType)
            .put("from_backup", a.fromBackup)
            .put("muted_for_voice", mutedForVoice)
            .put("tts_ready", ttsReady)
            .put("tone_active", tone != null)
            .put("preplans", preplans.size)
    }

    fun debugRing(title: String = "测试闹钟", content: String = "这是本地测试提醒"): JSONObject {
        val id = "debug-${System.currentTimeMillis()}"
        val a = ActiveAlarm(id, "debug", title, content, "ALARM", System.currentTimeMillis(), true)
        main.post { startRinging(a) }
        return JSONObject().put("ok", true).put("trigger_id", id)
    }

    fun debugStop(): JSONObject {
        stopRinging("debug")
        return JSONObject().put("ok", true)
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        const val ACTION_LOCAL_ALARM = "com.deskpet.eyes.LOCAL_ALARM"
        const val EXTRA_TRIGGER = "trigger_json"
    }
}
