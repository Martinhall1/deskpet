package com.deskpet.bench

import org.json.JSONArray
import org.json.JSONObject

/**
 * 本地意图识别评测：纯规则 / 关键词 / 轻量分类模型（字符 n-gram 哈希 softmax）。
 * 说明：正式工程当前由云端模型做意图与工具选择，这里实现的是"若迁移到本地"的候选方案对照。
 */
object TextIntent {
    val LABELS = listOf(
        "time", "weather", "alarm", "reminder", "memory", "stop_playback",
        "volume", "chitchat", "complex", "unknown",
    )

    // ---------- 纯规则 ----------
    private val RULE_STOP = Regex("(别说了|不要说了|停下|停一下|停止播放|别播了|闭嘴|安静|暂停播放|先别说话)")
    private val RULE_VOLUME = Regex("(音量|声音(大|小|调)|小声点|大声点|大点声|小点声|调大|调小|静音|外放小一点|响一点)")
    private val RULE_ALARM = Regex("(闹钟|叫我起床|叫醒我|定.{0,6}闹钟|设.{0,6}闹钟|早上.{0,4}叫我)")
    private val RULE_REMINDER = Regex("(提醒我|记得提醒|到点提醒|待办|提醒一下|别让我忘|帮我记着)")
    private val RULE_MEMORY = Regex("(还记得|记得.{0,8}吗|我(喜欢|爱吃|爱喝)(什么|啥)|我上次|忘掉|忘记|记住|我(的)?(生日|偏好|习惯|妈妈|爸爸|老婆|老公)|我(把|放在|放哪))")
    private val RULE_TIME = Regex("(几点|现在时间|什么时间|几号|星期几|周几|今天日期|今天是几月|今天星期)")
    private val RULE_WEATHER = Regex("(天气|下雨|气温|温度|冷不冷|热不热|刮风|带伞|穿什么衣服)")
    private val RULE_CHITCHAT = Regex("(你好|在吗|嗨|早上好|晚上好|晚安|陪我|聊聊天|讲个笑话|笑话|你叫什么|你是谁|你怎么样|谢谢你|开心吗|无聊)")
    private val RULE_COMPLEX = Regex("(然后|之后|顺便|并且|再去|先.{1,10}再|如果.{1,15}就|同时|一边.{1,8}一边|帮我查.{0,10}再|不仅|还要)")
    private val RULE_NEGATE_ACTION = Regex("(别|不要|不用|不需要)(提醒|定闹钟|设闹钟|播放|帮我查|告诉我天气|记一下)")

    fun ruleClassify(text: String): String {
        val t = text.trim()
        if (RULE_STOP.containsMatchIn(t)) return "stop_playback"
        if (RULE_NEGATE_ACTION.containsMatchIn(t)) return "unknown"
        if (RULE_COMPLEX.containsMatchIn(t)) return "complex"
        if (RULE_VOLUME.containsMatchIn(t)) return "volume"
        if (RULE_ALARM.containsMatchIn(t)) return "alarm"
        if (RULE_REMINDER.containsMatchIn(t)) return "reminder"
        if (RULE_TIME.containsMatchIn(t)) return "time"
        if (RULE_WEATHER.containsMatchIn(t)) return "weather"
        if (RULE_MEMORY.containsMatchIn(t)) return "memory"
        if (RULE_CHITCHAT.containsMatchIn(t)) return "chitchat"
        return "unknown"
    }

    // ---------- 关键词打分 ----------
    private val KEYWORDS: Map<String, List<String>> = mapOf(
        "time" to listOf("几点", "时间", "几号", "星期", "周几", "日期", "几月", "星期几"),
        "weather" to listOf("天气", "下雨", "气温", "温度", "冷", "热", "刮风", "伞", "衣服"),
        "alarm" to listOf("闹钟", "起床", "叫醒", "叫我", "定个", "设个"),
        "reminder" to listOf("提醒", "待办", "别忘了", "记着", "到点"),
        "memory" to listOf("记得", "还记得", "喜欢", "爱吃", "上次", "忘掉", "忘记", "记住", "生日", "习惯", "放哪"),
        "stop_playback" to listOf("别说了", "停下", "停止", "别播", "闭嘴", "安静", "暂停"),
        "volume" to listOf("音量", "声音", "小声", "大声", "调大", "调小", "静音", "响"),
        "chitchat" to listOf("你好", "在吗", "嗨", "陪我", "聊", "笑话", "你叫什么", "你是谁", "谢谢", "开心", "无聊", "晚安", "早上好"),
        "complex" to listOf("然后", "之后", "顺便", "并且", "再", "如果", "同时", "一边", "还要", "不仅"),
    )

    fun keywordClassify(text: String): String {
        val t = text.trim()
        var best = "unknown"
        var bestScore = 0.0
        for ((label, kws) in KEYWORDS) {
            var s = 0.0
            for (k in kws) if (t.contains(k)) s += k.length.toDouble()
            if (s > bestScore) {
                bestScore = s
                best = label
            }
        }
        // 否定句拦截（与规则一致的最小安全策略）
        if (RULE_NEGATE_ACTION.containsMatchIn(t)) return "unknown"
        return if (bestScore >= 2.0) best else "unknown"
    }

    // ---------- 轻量分类模型：字符 1/2-gram 特征哈希 + softmax 线性分类器 ----------
    private const val HASH_DIM = 4096

    private fun fnv1a(s: String): Int {
        var h = 0x811c9dc5.toInt()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            h = h xor (b.toInt() and 0xff)
            h *= 16777619
        }
        return h
    }

    class LinearModel(json: JSONObject) {
        val labels: List<String>
        val weights: Array<FloatArray>
        val bias: FloatArray
        val threshold: Float
        val dim: Int

        init {
            val la = json.getJSONArray("labels")
            labels = (0 until la.length()).map { la.getString(it) }
            dim = json.getInt("dim")
            weights = Array(labels.size) { li ->
                val wa = json.getJSONArray("weights").getJSONArray(li)
                FloatArray(wa.length()) { wa.getDouble(it).toFloat() }
            }
            val ba = json.getJSONArray("bias")
            bias = FloatArray(ba.length()) { ba.getDouble(it).toFloat() }
            threshold = json.optDouble("threshold", 0.55).toFloat()
        }

        fun predict(text: String): Pair<String, Float> {
            val t = text.trim().lowercase()
            val scores = FloatArray(labels.size)
            for (i in scores.indices) scores[i] = bias[i]
            val chars = t.toCharArray()
            fun add(tok: String) {
                val h = Math.floorMod(fnv1a(tok), HASH_DIM)
                for (i in scores.indices) scores[i] += weights[i][h]
            }
            for (c in chars) {
                if (c.code in 0x4e00..0x9fff) add(c.toString())
                else if (!Character.isWhitespace(c)) add(c.toString())
            }
            for (i in 0 until chars.size - 1) {
                val bg = chars[i].toString() + chars[i + 1]
                if (chars[i].code in 0x4e00..0x9fff || chars[i + 1].code in 0x4e00..0x9fff) add(bg)
            }
            var maxI = 0
            var maxV = scores[0]
            var sum = 0.0
            for (i in scores.indices) {
                if (scores[i] > maxV) {
                    maxV = scores[i]; maxI = i
                }
            }
            for (s in scores) sum += Math.exp((s - maxV).toDouble())
            val prob = (1.0 / sum).toFloat()
            val label = if (prob < threshold) "unknown" else labels[maxI]
            return label to prob
        }
    }

    fun task(spec: JSONObject): JSONObject {
        val queries = spec.getJSONArray("queries")
        val modelJson = spec.optJSONObject("linear_model")
        val model = modelJson?.let { LinearModel(it) }
        val out = JSONArray()
        var ruleNs = 0L
        var kwNs = 0L
        var linNs = 0L
        for (i in 0 until queries.length()) {
            val q = queries.getJSONObject(i)
            val text = q.getString("text")
            var t0 = System.nanoTime()
            val rule = ruleClassify(text)
            ruleNs += System.nanoTime() - t0
            t0 = System.nanoTime()
            val kw = keywordClassify(text)
            kwNs += System.nanoTime() - t0
            val o = JSONObject().put("id", q.getString("id")).put("text", text)
                .put("rule", rule).put("keyword", kw)
            if (model != null) {
                t0 = System.nanoTime()
                val (l, p) = model.predict(text)
                linNs += System.nanoTime() - t0
                o.put("linear", l).put("linear_prob", p.toDouble())
            }
            out.put(o)
        }
        val res = JSONObject().put("ok", true).put("results", out)
            .put("rule_total_ms", ruleNs / 1_000_000.0)
            .put("keyword_total_ms", kwNs / 1_000_000.0)
            .put("linear_total_ms", linNs / 1_000_000.0)
            .put("queries", queries.length())
        return res
    }
}
