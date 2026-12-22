package com.deskpet.eyes.core.assistant

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * P4.6.6 轻量天气查询（Open-Meteo，无需 API Key，结构化数据）：
 * - 地理编码：geocoding-api.open-meteo.com
 * - 预报：api.open-meteo.com（当前、逐小时、未来 7 天）
 * - 缓存 15 分钟（同一城市避免重复请求）
 * - 正式运行不使用 Mock 数据；获取失败返回明确错误，不编造温度和天气
 */
class WeatherProvider(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val prefs = appCtx.getSharedPreferences("deskpet_weather", Context.MODE_PRIVATE)

    data class Geo(val name: String, val admin: String, val lat: Double, val lon: Double)

    fun getWeather(
        city: String,
        whenRaw: String = "today",
        needRaw: String = "general",
        refresh: Boolean = false,
        timezone: String = TimeProvider.tzName(),
    ): JSONObject {
        val cityClean = city.trim().take(40)
        if (cityClean.isEmpty()) return error("need_city", "请先告诉我你要查询哪个城市")
        val geo = geocode(cityClean) ?: return error("city_not_found", "找不到城市：$cityClean")
        val forecast = forecast(geo, timezone, refresh)
            ?: return error("weather_unavailable", "天气数据暂时获取不到，稍后再试试")
        return buildResult(geo, forecast.first, forecast.second, whenRaw, needRaw, timezone)
    }

    private fun normalizeCity(city: String): String {
        var b = city.trim()
        for (suffix in listOf("特别行政区", "新区", "区", "县", "市")) {
            if (b.endsWith(suffix) && b.length > suffix.length) {
                b = b.dropLast(suffix.length)
                break
            }
        }
        return b
    }

    private fun localCoords(city: String): Geo? {
        val base = normalizeCity(city)
        LOCAL_CITIES[base]?.let { (lat, lon) -> return Geo(base, "", lat, lon) }
        val alias = DISTRICT_ALIAS[base]
        if (alias != null) LOCAL_CITIES[alias]?.let { (lat, lon) -> return Geo(alias, city, lat, lon) }
        return null
    }

    private fun geocode(city: String): Geo? {
        // v3 缓存键：修复"上海市"被解析到海外/同名社区的问题
        val key = "geo3_" + city.lowercase()
        localCoords(city)?.let {
            Log.i(TAG, "WX_GEOCODE local city=$city -> ${it.name}")
            return it
        }
        try {
            val cached = prefs.getString(key, null)?.let { JSONObject(it) }
            if (cached != null && System.currentTimeMillis() - cached.optLong("ts", 0) < 30L * 86_400_000L) {
                return Geo(cached.optString("name"), cached.optString("admin"), cached.optDouble("lat"), cached.optDouble("lon"))
            }
        } catch (_: Exception) {
        }
        val candidates = LinkedHashSet<String>()
        val base = normalizeCity(city)
        if (base.isNotEmpty()) candidates.add(base)
        if (city != base && city.isNotBlank()) candidates.add(city)
        if (base.length > 2) candidates.add(base.take(2))
        for (cand in candidates) {
            localCoords(cand)?.let {
                Log.i(TAG, "WX_GEOCODE local city=$city cand=$cand -> ${it.name}")
                return it
            }
            try {
                val url = "https://geocoding-api.open-meteo.com/v1/search?name=" +
                    URLEncoder.encode(cand, "UTF-8") + "&count=8&language=zh&format=json"
                val body = httpGet(url, 8) ?: continue
                val results = JSONObject(body).optJSONArray("results") ?: continue
                if (results.length() == 0) continue
                var best: JSONObject? = null
                var bestScore = Int.MIN_VALUE
                for (i in 0 until results.length()) {
                    val r = results.optJSONObject(i) ?: continue
                    val name = r.optString("name")
                    var score = 0
                    if (name == cand) score += 50 else if (name.startsWith(cand) || cand.startsWith(name)) score += 20
                    if (name.contains("社区") || name.contains("市场") || name.contains("村")) score -= 60
                    if (r.optString("country_code").equals("CN", true) || r.optString("country").contains("中国")) score += 30
                    val fc = r.optString("feature_code")
                    if (fc.startsWith("PPLA") || fc == "PPLC" || fc == "PPL") score += 10
                    if (r.optLong("population", 0) > 500_000) score += 8
                    if (score > bestScore) {
                        bestScore = score
                        best = r
                    }
                }
                val r = best ?: continue
                val name = r.optString("name").ifBlank { cand }
                val admins = listOf(r.optString("admin1"), r.optString("admin2"))
                    .filter { it.isNotBlank() && it != name }.distinct()
                val admin = admins.joinToString(" ")
                val geo = Geo(name, admin, r.optDouble("latitude"), r.optDouble("longitude"))
                val saved = JSONObject().put("name", geo.name).put("admin", geo.admin)
                    .put("lat", geo.lat).put("lon", geo.lon).put("ts", System.currentTimeMillis())
                prefs.edit().putString(key, saved.toString()).apply()
                Log.i(TAG, "WX_GEOCODE city=$city cand=$cand -> ${geo.name} (${geo.admin}) ${geo.lat},${geo.lon}")
                return geo
            } catch (e: Exception) {
                Log.w(TAG, "WX_GEOCODE_FAIL city=$cand ${e.javaClass.simpleName}")
            }
        }
        return null
    }

    /** 返回 (forecastJson, cached)。 */
    private fun forecast(geo: Geo, timezone: String, refresh: Boolean): Pair<JSONObject, Boolean>? {
        val key = "wx_" + "%.3f,%.3f".format(geo.lat, geo.lon) + "_" + timezone
        if (!refresh) {
            try {
                val cached = prefs.getString(key, null)?.let { JSONObject(it) }
                if (cached != null && System.currentTimeMillis() - cached.optLong("ts", 0) <= CACHE_TTL_MS) {
                    return cached.optJSONObject("data")?.let { it to true }
                }
            } catch (_: Exception) {
            }
        }
        val tzEnc = URLEncoder.encode(timezone, "UTF-8")
        val url = "https://api.open-meteo.com/v1/forecast?latitude=${geo.lat}&longitude=${geo.lon}" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m,is_day" +
            "&hourly=temperature_2m,precipitation_probability,weather_code" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,precipitation_sum,sunrise,sunset" +
            "&timezone=$tzEnc&forecast_days=7"
        var body = httpGet(url, 10)
        if (body == null) {
            // 网络抖动重试一次（天气为按需查询，不在每轮聊天路径上）
            try {
                Thread.sleep(350)
            } catch (_: InterruptedException) {
            }
            body = httpGet(url, 10)
        }
        if (body == null) return null
        return try {
            val data = JSONObject(body)
            if (!data.has("current") || !data.has("daily")) return null
            val packed = JSONObject()
                .put("ts", System.currentTimeMillis())
                .put("data", data)
            prefs.edit().putString(key, packed.toString()).apply()
            data to false
        } catch (e: Exception) {
            Log.w(TAG, "WX_FETCH_FAIL ${e.javaClass.simpleName}")
            null
        }
    }

    private fun buildResult(
        geo: Geo,
        data: JSONObject,
        cached: Boolean,
        whenRaw: String,
        needRaw: String,
        timezone: String,
    ): JSONObject {
        val current = data.optJSONObject("current") ?: JSONObject()
        val daily = data.optJSONObject("daily") ?: JSONObject()
        val hourly = data.optJSONObject("hourly") ?: JSONObject()
        val dates = daily.optJSONArray("time") ?: JSONArray()
        val dCode = daily.optJSONArray("weather_code") ?: JSONArray()
        val dMax = daily.optJSONArray("temperature_2m_max") ?: JSONArray()
        val dMin = daily.optJSONArray("temperature_2m_min") ?: JSONArray()
        val dPop = daily.optJSONArray("precipitation_probability_max") ?: JSONArray()
        val dPrecip = daily.optJSONArray("precipitation_sum") ?: JSONArray()

        val whenNorm = when (whenRaw.trim().lowercase()) {
            "now", "当前", "实时" -> "now"
            "tomorrow", "明天" -> "tomorrow"
            "day_after_tomorrow", "后天" -> "day_after_tomorrow"
            "next_3_days", "未来三天", "3days" -> "next_3_days"
            "week", "7days", "未来七天", "未来一周" -> "week"
            "hourly", "分时" -> "hourly"
            else -> "today"
        }
        val needNorm = when (needRaw.trim().lowercase()) {
            "rain", "降雨" -> "rain"
            "umbrella", "带伞" -> "umbrella"
            "clothing", "穿衣" -> "clothing"
            "temperature", "温度" -> "temperature"
            else -> "general"
        }

        val days = JSONArray()
        for (i in 0 until minOf(dates.length(), 7)) {
            val day = JSONObject()
                .put("date", dates.optString(i))
                .put("weekday_cn", weekdayOfDate(dates.optString(i)))
                .put("condition", wmoText(dCode.optInt(i, -1)))
                .put("temp_max_c", dMax.optDouble(i, Double.NaN).takeIf { !it.isNaN() })
                .put("temp_min_c", dMin.optDouble(i, Double.NaN).takeIf { !it.isNaN() })
                .put("rain_probability", dPop.optInt(i, 0))
                .put("precipitation_mm", dPrecip.optDouble(i, 0.0))
                .put("umbrella_needed", dPop.optInt(i, 0) >= 50 || dPrecip.optDouble(i, 0.0) >= 1.0)
            days.put(day)
        }

        val now = JSONObject()
            .put("time", current.optString("time"))
            .put("temperature_c", current.optDouble("temperature_2m", Double.NaN).takeIf { !it.isNaN() })
            .put("apparent_temperature_c", current.optDouble("apparent_temperature", Double.NaN).takeIf { !it.isNaN() })
            .put("humidity", current.optInt("relative_humidity_2m", -1).takeIf { it >= 0 })
            .put("precipitation_mm", current.optDouble("precipitation", 0.0))
            .put("wind_speed_kmh", current.optDouble("wind_speed_10m", Double.NaN).takeIf { !it.isNaN() })
            .put("condition", wmoText(current.optInt("weather_code", -1)))
            .put("is_day", current.optInt("is_day", 1) == 1)

        // 今天下午/晚上降雨概率（用于"下午会不会下雨/晚上呢"追问）
        val hourlyTimes = hourly.optJSONArray("time") ?: JSONArray()
        val hourlyPop = hourly.optJSONArray("precipitation_probability") ?: JSONArray()
        val hourlyTemp = hourly.optJSONArray("temperature_2m") ?: JSONArray()
        val hourlyCode = hourly.optJSONArray("weather_code") ?: JSONArray()
        val todayStr = dates.optString(0)
        var afternoonPop = 0
        var eveningPop = 0
        var afternoonTempMax = Double.NaN
        var afternoonTempMin = Double.NaN
        val hourlyOut = JSONArray()
        for (i in 0 until hourlyTimes.length()) {
            val t = hourlyTimes.optString(i)
            if (!t.startsWith(todayStr)) continue
            val hour = t.substringAfter("T").take(2).toIntOrNull() ?: continue
            val pop = hourlyPop.optInt(i, 0)
            if (hour in 12..17) {
                afternoonPop = maxOf(afternoonPop, pop)
                val temp = hourlyTemp.optDouble(i, Double.NaN)
                if (!temp.isNaN()) {
                    afternoonTempMax = if (afternoonTempMax.isNaN()) temp else maxOf(afternoonTempMax, temp)
                    afternoonTempMin = if (afternoonTempMin.isNaN()) temp else minOf(afternoonTempMin, temp)
                }
            }
            if (hour in 18..23) eveningPop = maxOf(eveningPop, pop)
            if (whenNorm == "hourly" && hour >= 6) {
                hourlyOut.put(
                    JSONObject().put("time", t.substringAfter("T").take(5))
                        .put("temperature_c", hourlyTemp.optDouble(i, Double.NaN).takeIf { it.isNaN().not() })
                        .put("rain_probability", pop)
                        .put("condition", wmoText(hourlyCode.optInt(i, -1)))
                )
            }
        }

        val today = days.optJSONObject(0)
        val tomorrow = days.optJSONObject(1)
        val dayAfter = days.optJSONObject(2)
        val targetDay = when (whenNorm) {
            "tomorrow" -> tomorrow
            "day_after_tomorrow" -> dayAfter
            else -> today
        }
        val umbrella = targetDay?.optBoolean("umbrella_needed", false) ?: false
        val clothing = clothingAdvice(
            (targetDay?.optDouble("temp_min_c") ?: Double.NaN).takeIf { !it.isNaN() },
            (targetDay?.optDouble("temp_max_c") ?: Double.NaN).takeIf { !it.isNaN() },
        )

        val result = JSONObject()
            .put("ok", true)
            .put("city", geo.name)
            .put("admin", geo.admin)
            .put("when", whenNorm)
            .put("need", needNorm)
            .put("source", "open-meteo")
            .put("source_url", "https://open-meteo.com/")
            .put("retrieved_at", TimeProvider.formatIso(System.currentTimeMillis()))
            .put("data_time", current.optString("time").ifBlank { TimeProvider.formatIso(System.currentTimeMillis()) })
            .put("timezone", timezone)
            .put("cached", cached)
            .put("now", now)
            .put("days", days)
            .put("today", today)
            .put("tomorrow", tomorrow)
            .put("day_after_tomorrow", dayAfter)
            .put("afternoon_rain_probability", afternoonPop)
            .put("evening_rain_probability", eveningPop)
            .put("umbrella_needed", umbrella)
            .put("clothing_advice", clothing)
        if (!afternoonTempMax.isNaN()) {
            result.put("afternoon_temp_min_c", afternoonTempMin).put("afternoon_temp_max_c", afternoonTempMax)
        }
        if (whenNorm == "hourly") result.put("hourly", hourlyOut)
        result.put("summary", buildSummary(geo.name, whenNorm, targetDay, now, umbrella, clothing, afternoonPop, eveningPop))
        return result
    }

    private fun buildSummary(
        city: String,
        whenNorm: String,
        target: JSONObject?,
        now: JSONObject,
        umbrella: Boolean,
        clothing: String,
        afternoonPop: Int,
        eveningPop: Int,
    ): String {
        val label = when (whenNorm) {
            "now" -> "现在"
            "tomorrow" -> "明天"
            "day_after_tomorrow" -> "后天"
            "next_3_days" -> "未来三天"
            "week" -> "未来一周"
            "hourly" -> "今天分时"
            else -> "今天"
        }
        val sb = StringBuilder("$city$label：")
        if (whenNorm == "now") {
            sb.append(now.optString("condition")).append("，")
            now.opt("temperature_c")?.let { sb.append("当前约${fmt(it)}℃，") }
            now.opt("apparent_temperature_c")?.let { sb.append("体感${fmt(it)}℃，") }
            now.opt("humidity")?.let { sb.append("湿度${it}%，") }
            now.opt("wind_speed_kmh")?.let { sb.append("风速${fmt(it)}km/h，") }
        }
        if (target != null) {
            sb.append(target.optString("condition")).append("，")
            sb.append("${fmt(target.opt("temp_min_c"))}~${fmt(target.opt("temp_max_c"))}℃，")
            sb.append("降水概率${target.optInt("rain_probability")}%，")
        }
        if (whenNorm != "tomorrow" && whenNorm != "day_after_tomorrow") {
            sb.append("今天下午降雨概率${afternoonPop}%、晚上${eveningPop}%，")
        }
        sb.append(if (umbrella) "建议带伞；" else "不用带伞；")
        sb.append(clothing).append("。")
        return sb.toString()
    }

    private fun clothingAdvice(minC: Double?, maxC: Double?): String {
        val t = maxC ?: minC ?: return "温度数据不足"
        return when {
            t >= 30 -> "天气炎热，穿短袖短裤，注意防晒补水"
            t >= 24 -> "温暖舒适，短袖或薄长袖即可"
            t >= 18 -> "早晚微凉，建议薄外套或长袖"
            t >= 10 -> "偏凉，建议夹克或毛衣"
            t >= 0 -> "较冷，建议厚外套或羽绒服"
            else -> "很冷，注意保暖，羽绒服加围巾手套"
        }
    }

    private fun fmt(v: Any?): String = when (v) {
        is Number -> {
            val d = v.toDouble()
            if (d == d.toLong().toDouble()) d.toLong().toString() else "%.1f".format(d)
        }
        else -> "-"
    }

    private fun weekdayOfDate(date: String): String = try {
        val parts = date.split("-")
        val c = java.util.Calendar.getInstance().apply {
            set(parts[0].toInt(), parts[1].toInt() - 1, parts[2].toInt())
        }
        TimeProvider.weekdayCn(c.get(java.util.Calendar.DAY_OF_WEEK))
    } catch (_: Exception) {
        ""
    }

    private fun wmoText(code: Int): String = when (code) {
        0 -> "晴"
        1 -> "晴间多云"
        2 -> "多云"
        3 -> "阴"
        45, 48 -> "雾"
        51, 53, 55 -> "毛毛雨"
        56, 57 -> "冻毛毛雨"
        61 -> "小雨"
        63 -> "中雨"
        65 -> "大雨"
        66, 67 -> "冻雨"
        71 -> "小雪"
        73 -> "中雪"
        75 -> "大雪"
        77 -> "米雪"
        80 -> "阵雨"
        81 -> "强阵雨"
        82 -> "暴雨"
        85 -> "阵雪"
        86 -> "强阵雪"
        95 -> "雷阵雨"
        96, 99 -> "雷阵雨伴冰雹"
        else -> "未知"
    }

    private fun httpGet(url: String, timeoutSec: Long): String? {
        return try {
            val req = Request.Builder().url(url).header("User-Agent", "DeskPet/1.2 (Android)").build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "WX_HTTP ${resp.code} ${url.substringBefore("?")}")
                    return null
                }
                resp.body?.string()
            }
        } catch (e: Exception) {
            Log.w(TAG, "WX_HTTP_FAIL ${e.javaClass.simpleName} ${url.substringBefore("?")}")
            null
        }
    }

    private fun error(code: String, message: String): JSONObject =
        JSONObject().put("ok", false).put("error", code).put("message", message)

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val CACHE_TTL_MS = 15 * 60_000L

        /** 常用城市坐标（Open-Meteo 地理编码对中文行政区名不稳定，本地兜底保证国内城市解析准确）。 */
        private val LOCAL_CITIES: Map<String, Pair<Double, Double>> = mapOf(
            "北京" to (39.9042 to 116.4074), "上海" to (31.2304 to 121.4737), "天津" to (39.3434 to 117.3616),
            "重庆" to (29.5630 to 106.5516), "广州" to (23.1291 to 113.2644), "深圳" to (22.5431 to 114.0579),
            "杭州" to (30.2741 to 120.1551), "南京" to (32.0603 to 118.7969), "苏州" to (31.2989 to 120.5853),
            "成都" to (30.5728 to 104.0668), "武汉" to (30.5928 to 114.3055), "西安" to (34.3416 to 108.9398),
            "郑州" to (34.7466 to 113.6253), "长沙" to (28.2282 to 112.9388), "沈阳" to (41.8057 to 123.4315),
            "青岛" to (36.0671 to 120.3826), "大连" to (38.9140 to 121.6147), "厦门" to (24.4798 to 118.0894),
            "福州" to (26.0745 to 119.2965), "济南" to (36.6512 to 117.1201), "合肥" to (31.8206 to 117.2272),
            "昆明" to (25.0389 to 102.7183), "哈尔滨" to (45.8038 to 126.5349), "长春" to (43.8171 to 125.3235),
            "石家庄" to (38.0428 to 114.5149), "太原" to (37.8706 to 112.5489), "南昌" to (28.6820 to 115.8579),
            "南宁" to (22.8170 to 108.3665), "贵阳" to (26.6470 to 106.6302), "兰州" to (36.0611 to 103.8343),
            "银川" to (38.4872 to 106.2309), "西宁" to (36.6171 to 101.7782), "乌鲁木齐" to (43.8256 to 87.6168),
            "呼和浩特" to (40.8426 to 111.7492), "拉萨" to (29.6520 to 91.1721), "海口" to (20.0440 to 110.1999),
            "三亚" to (18.2528 to 109.5119), "宁波" to (29.8683 to 121.5440), "无锡" to (31.4912 to 120.3119),
            "佛山" to (23.0218 to 113.1219), "东莞" to (23.0207 to 113.7518), "珠海" to (22.2711 to 113.5767),
            "温州" to (27.9938 to 120.6994), "嘉兴" to (30.7461 to 120.7555), "绍兴" to (30.0024 to 120.5810),
            "常州" to (31.8107 to 119.9740), "南通" to (31.9802 to 120.8943), "徐州" to (34.2044 to 117.2858),
            "烟台" to (37.4638 to 121.4479), "潍坊" to (36.7069 to 119.1618), "洛阳" to (34.6197 to 112.4540),
            "唐山" to (39.6309 to 118.1802), "保定" to (38.8739 to 115.4646), "泉州" to (24.8741 to 118.6757),
            "香港" to (22.3193 to 114.1694), "澳门" to (22.1987 to 113.5439), "台北" to (25.0330 to 121.5654),
        )

        /** 常见区县 → 所属城市（区县名做天气查询时的兜底）。 */
        private val DISTRICT_ALIAS: Map<String, String> = mapOf(
            "浦东" to "上海", "黄浦" to "上海", "徐汇" to "上海", "长宁" to "上海", "静安" to "上海",
            "普陀" to "上海", "虹口" to "上海", "杨浦" to "上海", "闵行" to "上海", "宝山" to "上海",
            "嘉定" to "上海", "松江" to "上海", "青浦" to "上海", "奉贤" to "上海", "金山" to "上海",
            "朝阳" to "北京", "海淀" to "北京", "丰台" to "北京", "通州" to "北京", "昌平" to "北京",
            "大兴" to "北京", "顺义" to "北京", "西城" to "北京", "东城" to "北京",
            "天河" to "广州", "越秀" to "广州", "海珠" to "广州", "番禺" to "广州",
            "南山" to "深圳", "福田" to "深圳", "罗湖" to "深圳", "宝安" to "深圳", "龙岗" to "深圳",
            "西湖" to "杭州", "滨江" to "杭州", "余杭" to "杭州", "萧山" to "杭州",
            "鼓楼" to "南京", "玄武" to "南京", "秦淮" to "南京", "建邺" to "南京",
            "武侯" to "成都", "锦江" to "成都", "青羊" to "成都", "成华" to "成都",
        )

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
    }
}
