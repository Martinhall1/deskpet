package com.deskpet.eyes.core.assistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.HandlerThread
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * P4.6.5 自动位置感知（Android 原生 LocationManager + Geocoder，不依赖 Google Play Services）：
 * - 仅申请使用期间的大致位置权限（ACCESS_COARSE_LOCATION）
 * - 优先用最近有效缓存 / lastKnownLocation，不常驻 GPS
 * - 异步获取，失败时降级到手动默认城市
 * - 对外只提供城市/区县，不暴露精确经纬度（经纬度仅存内部缓存用于反向地理编码）
 */
class LocationProvider(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_location", Context.MODE_PRIVATE)
    private val lm = appCtx.getSystemService(Context.LOCATION_SERVICE) as? LocationManager

    fun hasPermission(): Boolean =
        appCtx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun defaultCity(): String = prefs.getString("default_city", "")?.trim() ?: ""

    fun setDefaultCity(city: String) {
        prefs.edit().putString("default_city", city.trim()).apply()
    }

    /** 最近一次有效城市缓存（含时间戳），过期也可作为降级参考。 */
    private fun cachedJson(): JSONObject? {
        val raw = prefs.getString("cache", null) ?: return null
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            null
        }
    }

    fun cachedCity(maxAgeMs: Long = 30 * 60_000L): String {
        val c = cachedJson() ?: return ""
        val ts = c.optLong("ts", 0)
        if (ts <= 0 || System.currentTimeMillis() - ts > maxAgeMs) return ""
        return c.optString("city", "").ifBlank { "" }
    }

    fun cachedDistrict(): String = cachedJson()?.optString("district", "") ?: ""

    fun cacheInfo(): JSONObject {
        val c = cachedJson() ?: return JSONObject().put("cached", false)
        val age = System.currentTimeMillis() - c.optLong("ts", 0)
        return JSONObject()
            .put("cached", true)
            .put("city", c.optString("city"))
            .put("district", c.optString("district"))
            .put("source", c.optString("source"))
            .put("age_ms", age)
            .put("stale", age > 30 * 60_000L)
    }

    /** 工具入口：返回城市/区县（不含经纬度）。refresh=true 时尝试重新定位。 */
    fun getLocation(refresh: Boolean = false, timeoutMs: Long = 3000L): JSONObject {
        if (!refresh) {
            val cached = cachedJson()
            if (cached != null && System.currentTimeMillis() - cached.optLong("ts", 0) <= 30 * 60_000L &&
                cached.optString("city").isNotBlank()
            ) {
                return publicResult(cached.optString("city"), cached.optString("district"), "cache", false, cached.optLong("ts", 0))
            }
        }
        if (!hasPermission()) {
            val def = defaultCity()
            if (def.isNotBlank()) {
                return publicResult(def, "", "manual_default", false, 0).put("note", "未授予位置权限，使用默认城市")
            }
            return JSONObject()
                .put("ok", false)
                .put("error", "location_permission_denied")
                .put("message", "没有位置权限，也没设置默认城市；请告诉我你在哪个城市，或到设置里开启位置权限")
        }
        val fresh = locateBlocking(timeoutMs)
        if (fresh != null) {
            val loc = fresh.first
            val source = fresh.second
            val geo = reverseGeocode(loc.latitude, loc.longitude)
            val city = geo?.first?.ifBlank { "" } ?: ""
            val district = geo?.second ?: ""
            if (city.isNotBlank()) {
                val cache = JSONObject()
                    .put("city", city).put("district", district)
                    .put("lat", loc.latitude).put("lon", loc.longitude)
                    .put("ts", System.currentTimeMillis()).put("source", source)
                prefs.edit().putString("cache", cache.toString()).apply()
                return publicResult(city, district, source, false, cache.optLong("ts"))
            }
            // 定位成功但系统 Geocoder 无法解析城市：使用旧缓存/默认城市降级
            val cached = cachedJson()
            if (cached != null && cached.optString("city").isNotBlank()) {
                return publicResult(cached.optString("city"), cached.optString("district"), "cache_geocode_failed", true, cached.optLong("ts", 0))
                    .put("note", "定位成功但系统无法解析城市，使用最近缓存")
            }
            val def = defaultCity()
            if (def.isNotBlank()) {
                return publicResult(def, "", "manual_default", false, 0)
                    .put("note", "定位成功但系统无法解析城市，使用默认城市")
            }
            return JSONObject()
                .put("ok", false)
                .put("error", "geocode_unavailable")
                .put("message", "系统无法把位置解析成城市，请告诉我你在哪个城市，或在设置里填写默认城市")
        }
        val cached = cachedJson()
        if (cached != null && cached.optString("city").isNotBlank()) {
            val stale = System.currentTimeMillis() - cached.optLong("ts", 0) > 30 * 60_000L
            return publicResult(cached.optString("city"), cached.optString("district"), "cache", stale, cached.optLong("ts", 0))
        }
        val def = defaultCity()
        if (def.isNotBlank()) return publicResult(def, "", "manual_default", false, 0)
        return JSONObject()
            .put("ok", false)
            .put("error", "location_unavailable")
            .put("message", "暂时无法定位，请告诉我你在哪个城市，或稍后再试")
    }

    private fun publicResult(city: String, district: String, source: String, stale: Boolean, ts: Long): JSONObject =
        JSONObject()
            .put("ok", true)
            .put("city", city)
            .put("district", district)
            .put("source", source)
            .put("stale", stale)
            .put("updated_at", if (ts > 0) TimeProvider.formatIso(ts) else "")

    /** 异步定位：不阻塞实时语音连接/聊天。 */
    fun getLocationAsync(refresh: Boolean = false, callback: (JSONObject) -> Unit) {
        Thread({
            val res = try {
                getLocation(refresh, 4500L)
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", "location_exception").put("message", e.javaClass.simpleName)
            }
            callback(res)
        }, "deskpet-location").apply { isDaemon = true; start() }
    }

    private fun locateBlocking(timeoutMs: Long): Pair<Location, String>? {
        val manager = lm ?: return null
        // 1) 先看各 provider 的最近位置，取最新且不太旧的
        var best: Location? = null
        var bestSource = ""
        try {
            for (p in listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                if (!manager.isProviderEnabled(p) && p != LocationManager.PASSIVE_PROVIDER) continue
                val l = try {
                    manager.getLastKnownLocation(p)
                } catch (_: SecurityException) {
                    null
                } catch (_: Exception) {
                    null
                }
                if (l != null && (best == null || l.time > best.time)) {
                    best = l
                    bestSource = p
                }
            }
        } catch (_: Exception) {
        }
        val freshEnough = best != null && System.currentTimeMillis() - best.time <= 10 * 60_000L
        if (freshEnough) return best!! to bestSource
        // 2) 请求一次单次定位（network 优先，其次 gps），带超时
        val provider = when {
            manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER) -> LocationManager.NETWORK_PROVIDER
            manager.isProviderEnabled(LocationManager.GPS_PROVIDER) -> LocationManager.GPS_PROVIDER
            else -> ""
        }
        if (provider.isNotEmpty()) {
            val thread = HandlerThread("deskpet-loc").apply { start() }
            val looper = thread.looper
            val latch = CountDownLatch(1)
            var got: Location? = null
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    got = location
                    latch.countDown()
                }

                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

                override fun onProviderEnabled(provider: String) {}

                override fun onProviderDisabled(provider: String) {}
            }
            try {
                manager.requestSingleUpdate(provider, listener, looper)
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                try {
                    manager.removeUpdates(listener)
                } catch (_: Exception) {
                }
            } catch (_: SecurityException) {
            } catch (_: Exception) {
            } finally {
                thread.quitSafely()
            }
            got?.let { return it to provider }
        }
        if (best != null) return best to bestSource
        return null
    }

    private fun reverseGeocode(lat: Double, lon: Double): Pair<String, String>? {
        try {
            if (!Geocoder.isPresent()) return null
            val geocoder = Geocoder(appCtx, Locale.CHINA)
            @Suppress("DEPRECATION")
            val list: List<Address>? = geocoder.getFromLocation(lat, lon, 1)
            val a = list?.firstOrNull() ?: return null
            val city = listOfNotNull(
                a.locality, a.subAdminArea, a.adminArea, a.featureName,
            ).firstOrNull { it.isNotBlank() && it != "中国" }?.trim() ?: ""
            val district = listOfNotNull(a.subLocality, a.subAdminArea, a.locality)
                .firstOrNull { it.isNotBlank() && it != city && it != "中国" }?.trim() ?: ""
            if (city.isBlank()) return null
            return city to district
        } catch (e: Exception) {
            Log.w(TAG, "LOC_GEOCODE_FAIL ${e.javaClass.simpleName}")
            return null
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
