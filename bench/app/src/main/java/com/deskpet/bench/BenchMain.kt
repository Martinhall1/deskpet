package com.deskpet.bench

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 任务分发与通用任务（不依赖具体推理引擎 flavor）。 */
object BenchMain {
    fun run(ctx: Context, task: String, spec: JSONObject, dir: File, progress: (String) -> Unit): JSONObject {
        return when (task) {
            "probe" -> probe(ctx)
            "keyword_search" -> KeywordSearch.task(spec)
            "text_intent" -> TextIntent.task(spec)
            "acoustic" -> Acoustic.task(spec, dir)
            "turn_vad_energy" -> TurnVad.task(spec, dir)
            else -> FlavorTasks.run(ctx, task, spec, dir, progress)
                ?: JSONObject().put("ok", false).put("error", "unknown_task:$task")
        }
    }

    private fun probe(ctx: Context): JSONObject {
        val o = JSONObject()
        o.put("flavor", FlavorTasks.flavor())
        o.put("model", Build.MODEL)
        o.put("manufacturer", Build.MANUFACTURER)
        o.put("android", Build.VERSION.RELEASE)
        o.put("sdk", Build.VERSION.SDK_INT)
        o.put("abis", JSONArray(Build.SUPPORTED_ABIS.toList()))
        o.put("cores", Runtime.getRuntime().availableProcessors())

        // CPU 频率/簇
        val freq = JSONArray()
        for (i in 0 until 8) {
            try {
                val max = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLongOrNull()
                val min = File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_min_freq").readText().trim().toLongOrNull()
                if (max != null) freq.put(JSONObject().put("cpu", i).put("max_khz", max).put("min_khz", min ?: -1))
            } catch (_: Throwable) {
            }
        }
        o.put("cpu_freq", freq)

        // 内存
        try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am.getMemoryInfo(mi)
            o.put("mem_total_kb", mi.totalMem / 1024)
            o.put("mem_avail_kb", mi.availMem / 1024)
            o.put("low_memory", mi.lowMemory)
            o.put("mem_class_mb", am.memoryClass)
            o.put("large_mem_class_mb", am.largeMemoryClass)
        } catch (_: Throwable) {
        }
        try {
            val mem = JSONObject()
            for (line in File("/proc/meminfo").readLines()) {
                val k = line.substringBefore(":")
                if (k in listOf("MemTotal", "MemAvailable", "MemFree", "SwapTotal", "SwapFree", "Cached", "Buffers")) {
                    mem.put(k, line.substringAfter(":").trim())
                }
            }
            o.put("proc_meminfo", mem)
        } catch (_: Throwable) {
        }

        // 特性
        val feats = JSONArray()
        for (f in listOf(
            "android.hardware.vulkan.compute", "android.hardware.vulkan.level", "android.hardware.vulkan.version",
            "android.hardware.neuralnetworks", "android.hardware.gpu", "android.hardware.opencl",
            "android.hardware.audio.low_latency", "android.hardware.microphone",
        )) {
            feats.put(JSONObject().put("name", f).put("has", ctx.packageManager.hasSystemFeature(f)))
        }
        o.put("features", feats)

        // NNAPI 实际可用后端（API 29+，反射调用，缺失时如实记录）
        try {
            val cls = Class.forName("android.neuralnetworks.NeuralNetworks")
            val nn = JSONObject()
            nn.put("device_count", cls.getMethod("getDeviceCount").invoke(null) as Int)
            nn.put("accelerated_service", (cls.getMethod("getAcceleratedServiceName").invoke(null) as? String) ?: "")
            o.put("nnapi", nn)
        } catch (e: Throwable) {
            o.put("nnapi_error", e.javaClass.simpleName + ": " + (e.message ?: ""))
        }

        // 电池 / 温度
        try {
            val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (bat != null) {
                o.put(
                    "battery",
                    JSONObject()
                        .put("level", bat.getIntExtra(BatteryManager.EXTRA_LEVEL, -1))
                        .put("temp_c", bat.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0)
                        .put("voltage_mv", bat.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1))
                        .put("charging", bat.getIntExtra(BatteryManager.EXTRA_STATUS, -1)),
                )
            }
        } catch (_: Throwable) {
        }
        try {
            val zones = JSONArray()
            val dir = File("/sys/class/thermal")
            dir.listFiles()?.sortedBy { it.name }?.forEach { z ->
                try {
                    val type = File(z, "type").readText().trim()
                    val temp = File(z, "temp").readText().trim().toLongOrNull() ?: return@forEach
                    if (temp in 10000..200000) zones.put(JSONObject().put("zone", z.name).put("type", type).put("temp_c", temp / 1000.0))
                } catch (_: Throwable) {
                }
            }
            o.put("thermal_zones", zones)
        } catch (_: Throwable) {
        }
        o.put("display_refresh_hz", try {
            ctx.getSystemService(android.view.WindowManager::class.java).defaultDisplay.refreshRate.toDouble()
        } catch (_: Throwable) {
            -1.0
        })

        // flavor 扩展（sherpa 版本 / ORT providers / NNAPI EP 实测）
        try {
            o.put("engine", FlavorTasks.probe(ctx))
        } catch (e: Throwable) {
            o.put("engine_error", e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
        o.put("ok", true)
        return o
    }
}
