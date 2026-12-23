package com.deskpet.bench

import org.json.JSONArray
import org.json.JSONObject

/**
 * 现有 MemoryRules.searchSmart 的本地关键词检索基线移植（与正式工程算法一致，用于对照）。
 * 同义词扩展 + 停用词 + 字面二元组 + 类型加权，不调用模型。
 */
object KeywordSearch {
    private val SYNONYM_GROUPS: List<Set<String>> = listOf(
        setOf("钥匙", "锁匙", "开门", "门禁卡", "门卡"),
        setOf("放", "搁", "收", "摆", "存", "位置", "在哪", "哪里", "哪儿"),
        setOf("项目", "工程", "板子", "方案", "系统", "代码", "需求", "开发", "搞"),
        setOf("旅游", "旅行", "度假", "出去玩", "出游", "假期", "行程", "放假"),
        setOf("猫", "猫咪", "小猫", "狗", "狗狗", "宠物"),
        setOf("妈妈", "妈", "母亲", "爸爸", "爸", "父亲", "家人"),
        setOf("老婆", "妻子", "爱人", "老公", "丈夫"),
        setOf("喜欢", "爱吃", "爱喝", "偏好", "口味"),
        setOf("不喜欢", "讨厌", "不爱", "忌口"),
        setOf("累", "疲惫", "加班", "忙", "困"),
        setOf("电脑", "主机", "机器", "台式机"),
        setOf("手机", "电话"),
        setOf("充电器", "充电线", "充电头", "数据线"),
        setOf("药", "吃药", "药品"),
    )
    private val STOPWORDS: Set<String> = setOf(
        "我", "我的", "你", "你的", "他", "她", "它", "我们", "之前", "以前", "刚才", "那个", "这个",
        "什么", "怎么", "为什么", "哪个", "哪儿", "哪里", "谁", "多少", "几", "什么时候", "来着",
        "请问", "还记得", "记得", "一下", "一个", "把", "被", "在", "是", "有", "的", "了", "吗", "呢",
        "啊", "呀", "吧", "过", "呢", "事情", "东西", "时候", "那", "这", "我前几天", "前几天",
        "一直", "搞的", "什么来着", "放在哪", "放哪", "哪里来着", "去哪儿", "去哪",
    )
    private val RUN_RE = Regex("[\\u4e00-\\u9fa5A-Za-z0-9]{2,}")
    private val HAN_RE = Regex("[^\\u4e00-\\u9fa5]")
    private val INTENT_RULES: List<Pair<Regex, String>> = listOf(
        Regex("(放哪|在哪|哪儿|哪里|位置|找不|钥匙|充电|快递)") to "ITEM_LOCATION",
        Regex("(项目|板子|工程|进展|搞|调试|做|方案|系统)") to "PROJECT",
        Regex("(旅游|旅行|度假|假期|打算|计划|准备|要去)") to "GOAL",
        Regex("(喜欢|爱吃|爱喝|讨厌|口味|偏好)") to "PREFERENCE",
        Regex("(妈妈|爸爸|老婆|老公|家人|朋友|同事|谁)") to "RELATIONSHIP",
        Regex("(习惯|每天|一般|通常)") to "HABIT",
    )

    class Item(val id: String, val content: String, val keywords: String, val importance: Float, val type: String)

    fun expandTerms(query: String): List<String> {
        val out = LinkedHashSet<String>()
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        for (group in SYNONYM_GROUPS) {
            if (group.any { q.contains(it) }) out.addAll(group)
        }
        for (m in RUN_RE.findAll(q)) {
            val r = m.value
            if (r !in STOPWORDS && r.length in 2..12) out.add(r)
        }
        val han = HAN_RE.replace(q, "")
        if (han.length >= 2) {
            for (i in 0 until han.length - 1) {
                val bg = han.substring(i, i + 2)
                if (bg !in STOPWORDS) out.add(bg)
            }
        }
        return out.take(40).toList()
    }

    fun score(m: Item, query: String, terms: List<String>): Float {
        val content = m.content.lowercase()
        val kw = m.keywords.lowercase()
        var score = 0f
        var matched = 0
        for (t in terms) {
            if (t.length < 2) continue
            if (content.contains(t)) {
                matched++
                score += if (t.length >= 3) 3.0f else 2.0f
            } else if (kw.contains(t)) {
                matched++
                score += 1.6f
            }
        }
        if (matched == 0) return 0f
        score += matched * 0.8f
        score += m.importance * 1.2f
        val intent = INTENT_RULES.firstOrNull { it.first.containsMatchIn(query) }?.second
        if (intent != null && m.type == intent) score += 1.5f
        if (terms.size > 12) score *= 0.9f
        return score
    }

    fun search(items: List<Item>, query: String, limit: Int = 5): List<Pair<String, Float>> {
        val terms = expandTerms(query)
        val scored = ArrayList<Pair<Item, Float>>()
        for (m in items) {
            val s = score(m, query, terms)
            if (s > 0f) scored.add(m to s)
        }
        scored.sortByDescending { it.second }
        return scored.take(limit).map { it.first.id to it.second }
    }

    fun parseItems(arr: JSONArray): List<Item> {
        val out = ArrayList<Item>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                Item(
                    o.optString("id"), o.optString("content"), o.optString("keywords"),
                    o.optDouble("importance", 0.6).toFloat(), o.optString("type", "FACT"),
                ),
            )
        }
        return out
    }

    fun task(spec: JSONObject): JSONObject {
        val items = parseItems(spec.getJSONArray("items"))
        val queries = spec.getJSONArray("queries")
        val scales = spec.optJSONArray("scales") ?: JSONArray(listOf(100, 1000, 10000))
        val topK = spec.optInt("top_k", 5)
        val out = JSONObject()
        val res = JSONObject()
        for (si in 0 until scales.length()) {
            val n = scales.getInt(si)
            val sub = items.take(n)
            val arr = JSONArray()
            var total = 0L
            var max = 0L
            for (qi in 0 until queries.length()) {
                val q = queries.getJSONObject(qi)
                val t0 = System.nanoTime()
                val hits = search(sub, q.getString("text"), topK)
                val ms = (System.nanoTime() - t0) / 1_000_000
                total += ms
                if (ms > max) max = ms
                val ids = JSONArray()
                for (h in hits) ids.put(h.first)
                arr.put(JSONObject().put("id", q.getString("id")).put("ms", ms).put("ids", ids))
            }
            res.put(n.toString(), JSONObject().put("results", arr).put("total_ms", total).put("max_ms", max))
        }
        out.put("ok", true)
        out.put("scales", res)
        return out
    }
}
