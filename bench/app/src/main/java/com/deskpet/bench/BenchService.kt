package com.deskpet.bench

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** 前台服务：避免 vivo 后台冻结导致长任务被挂起，同时持有 PARTIAL_WAKE_LOCK 保证计时准确。 */
class BenchService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel("bench", "Bench", NotificationManager.IMPORTANCE_LOW)
            nm.createNotificationChannel(ch)
            val n = Notification.Builder(this, "bench")
                .setContentTitle("DeskPet Benchmark running")
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .build()
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(1, n)
            }
        } catch (e: Throwable) {
            android.util.Log.e("DeskPetBench", "startForeground failed", e)
        }
        try {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "deskpet:bench").apply {
                setReferenceCounted(false)
                acquire(30 * 60 * 1000L)
            }
        } catch (_: Throwable) {
        }
        return START_STICKY
    }

    override fun onDestroy() {
        try {
            wakeLock?.release()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
