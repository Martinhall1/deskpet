package com.deskpet.bench

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import org.json.JSONObject

/** 进程资源快照：PSS / RSS / HWM / CPU 时间 / 线程数。 */
object Mem {
    fun snapshot(ctx: Context): JSONObject {
        val o = JSONObject()
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val infos = am.getProcessMemoryInfo(intArrayOf(Process.myPid()))
            val mi = infos?.firstOrNull()
            if (mi != null) {
                o.put("pss_kb", mi.totalPss)
                o.put("rss_kb", mi.totalPrivateDirty + mi.totalSharedDirty)
                o.put("private_dirty_kb", mi.totalPrivateDirty)
                o.put("shared_dirty_kb", mi.totalSharedDirty)
            }
        } catch (_: Throwable) {
        }
        try {
            val status = java.io.File("/proc/self/status").readText()
            for (line in status.lines()) {
                if (line.startsWith("VmRSS:")) o.put("vm_rss_kb", line.filter { it.isDigit() }.toLongOrNull() ?: -1)
                if (line.startsWith("VmHWM:")) o.put("vm_hwm_kb", line.filter { it.isDigit() }.toLongOrNull() ?: -1)
                if (line.startsWith("Threads:")) o.put("threads", line.filter { it.isDigit() }.toIntOrNull() ?: -1)
            }
        } catch (_: Throwable) {
        }
        try {
            val stat = java.io.File("/proc/self/stat").readText().split(" ")
            // utime=14, stime=15 (1-based) -> index 13,14 after comm split handled by rparen
            val idx = java.io.File("/proc/self/stat").readText().lastIndexOf(')')
            val rest = java.io.File("/proc/self/stat").readText().substring(idx + 2).split(" ")
            val utime = rest.getOrNull(11)?.toLongOrNull() ?: 0L
            val stime = rest.getOrNull(12)?.toLongOrNull() ?: 0L
            val clk = 100.0
            o.put("cpu_self_ms", ((utime + stime) * 1000.0 / clk).toLong())
            o.put("_unused", stat.size)
        } catch (_: Throwable) {
        }
        return o
    }
}
