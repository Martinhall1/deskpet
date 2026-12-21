package com.deskpet.eyes.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.deskpet.eyes.EngineHolder
import com.deskpet.eyes.MainActivity
import org.json.JSONObject

/** 本地备用闹钟广播：App 在前台时直接响铃；不在前台时保存待处理并尝试拉起桌宠界面。 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AlarmController.ACTION_LOCAL_ALARM) return
        val raw = intent.getStringExtra(AlarmController.EXTRA_TRIGGER) ?: return
        val holder = EngineHolder.alarm
        if (holder != null) {
            try {
                holder.fireLocalBackup(JSONObject(raw))
                return
            } catch (_: Exception) {
            }
        }
        context.getSharedPreferences("deskpet_alarm", Context.MODE_PRIVATE)
            .edit().putString("pending_local_alarm", raw).apply()
        try {
            val launch = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra("local_alarm", raw)
            context.startActivity(launch)
        } catch (_: Exception) {
        }
    }
}
