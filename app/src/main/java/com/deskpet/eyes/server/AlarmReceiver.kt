package com.deskpet.eyes.server

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.MainActivity
import com.deskpet.eyes.core.tasks.LocalTaskManager
import org.json.JSONObject

/**
 * 本地闹钟广播：
 * - 本地任务（source=local_task）：先去重并处理周期任务下一次调度，再响铃
 * - 服务器备用计划（旧格式）：保持原有行为
 * App 不在前台/进程被回收时：保存待处理、发高优先级通知并尝试拉起桌宠界面。
 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AlarmController.ACTION_LOCAL_ALARM) return
        val raw = intent.getStringExtra(AlarmController.EXTRA_TRIGGER) ?: return
        val payload = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return
        }
        var ringPayload = payload
        if (payload.optString("source") == "local_task") {
            val fired = try {
                LocalTaskManager(context).handleFired(payload)
            } catch (e: Exception) {
                Log.w(TAG, "LOCAL_TASK_FIRE_FAIL ${e.javaClass.simpleName}")
                JSONObject().put("ring", true).put("payload", payload)
            }
            if (!fired.optBoolean("ring", false)) {
                Log.i(TAG, "LOCAL_TASK_DEDUP trigger=${payload.optString("trigger_id")} reason=${fired.optString("reason")}")
                return
            }
            ringPayload = fired.optJSONObject("payload") ?: payload
        }
        val holder = EngineHolder.alarm
        if (holder != null) {
            try {
                holder.fireLocalBackup(ringPayload)
                return
            } catch (_: Exception) {
            }
        }
        context.getSharedPreferences("deskpet_alarm", Context.MODE_PRIVATE)
            .edit().putString("pending_local_alarm", ringPayload.toString()).apply()
        notifyAlarm(context, ringPayload)
        try {
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("local_alarm", ringPayload.toString())
            context.startActivity(launch)
        } catch (_: Exception) {
        }
    }

    private fun notifyAlarm(context: Context, payload: JSONObject) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "deskpet_alarm"
            if (Build.VERSION.SDK_INT >= 26) {
                val ch = NotificationChannel(channelId, "朵朵闹钟提醒", NotificationManager.IMPORTANCE_HIGH)
                ch.description = "本地闹钟与事项提醒"
                ch.enableVibration(true)
                nm.createNotificationChannel(ch)
            }
            val pi = PendingIntent.getActivity(
                context,
                payload.optString("trigger_id").hashCode(),
                Intent(context, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra("local_alarm", payload.toString()),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val builder = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(context, channelId)
            else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }
            val title = payload.optString("title").ifBlank { "提醒" }
            val content = payload.optString("content").ifBlank { payload.optString("message") }
            builder.setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(title)
                .setContentText(content)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
            nm.notify(payload.optString("trigger_id").hashCode(), builder.build())
        } catch (e: Exception) {
            Log.w(TAG, "ALARM_NOTIFY_FAIL ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
