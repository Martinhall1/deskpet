package com.deskpet.eyes.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.deskpet.eyes.core.tasks.LocalTaskManager

/** 设备重启 / 系统时间或时区改变 / 应用更新后恢复本地任务闹钟。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            -> {
                val n = try {
                    LocalTaskManager(context).rescheduleAll()
                } catch (e: Exception) {
                    Log.w("DeskPetVoice", "BOOT_RESCHEDULE_FAIL ${e.javaClass.simpleName}")
                    0
                }
                Log.i("DeskPetVoice", "BOOT_RESCHEDULE action=${intent.action} count=$n")
            }
        }
    }
}
