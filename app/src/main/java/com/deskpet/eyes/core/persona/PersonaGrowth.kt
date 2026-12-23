package com.deskpet.eyes.core.persona

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.dev.DevClock
import com.deskpet.eyes.core.domain.Ids
import com.deskpet.eyes.core.household.MemoryScopeContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * P5.6 长期性格（缓慢成长）。
 *
 * 与 [PersonaEngine] 的分工：
 * - PersonaEngine 管「核心人格 + 短期心情 + 熟悉度」（数值型、会衰减）；
 * - 这里管「用户希望怎么被对待」这类语义偏好（回答长度、玩笑尺度、话题、适合关心的时机、
 *   容易被什么打扰、知识背景），来自模型对真实反馈的理解，而不是关键词计数。
 *
 * 防抖：单次偶然反馈不会改长期人格。新偏好先低置信度记录，同类证据累积到 2 次以上才进入提示词；
 * 与已有偏好冲突时先降低旧偏好置信度，连续冲突才替换。不同家庭成员分别存储，互不影响。
 */
class PersonaGrowth private constructor(private val ctx: Context) {

    private val appCtx = ctx.applicationContext
    /** 允许出现在提示词里的偏好键（模型可能给出别的，直接忽略，避免乱写）。 */
    private val allowedKeys = setOf(
        "answer_length", "humor", "topics", "care_time", "annoyance", "background",
        "address_style", "proactive_tolerance",
    )

    private fun db() = DeskPetDb.get(appCtx).writableDatabase

    private fun ownerKey(): String = MemoryScopeContext.writeOwner(false)

    data class Trait(val key: String, val value: String, val confidence: Float, val evidence: Int, val owner: String)

    /**
     * 记录一次偏好证据。返回是否「已经成为稳定偏好」。
     */
    @Synchronized
    fun learn(key: String, value: String, confidence: Float = 0.6f, source: String = ""): Boolean {
        val k = key.trim().lowercase()
        val v = value.trim().take(80)
        if (k.length !in 2..40 || v.length < 2) return false
        if (k !in allowedKeys) {
            Log.i(TAG, "PGROWTH_SKIP key=$k")
            return false
        }
        val owner = ownerKey()
        val now = DevClock.now()
        val existing = get(owner, k)
        return try {
            if (existing == null) {
                db().insertWithOnConflict(
                    "persona_traits", null,
                    ContentValues().apply {
                        put("id", Ids.newId())
                        put("owner", owner)
                        put("key", k)
                        put("value", v)
                        put("confidence", (confidence * 0.5f).coerceIn(0.05f, 0.9f))
                        put("evidence_count", 1)
                        put("updated_at", now)
                    },
                    android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
                )
                Log.i(TAG, "PGROWTH_NEW key=$k owner=${if (owner.isBlank()) "shared" else owner}")
                false
            } else if (similar(existing.value, v)) {
                val ev = existing.evidence + 1
                val conf = (existing.confidence + 0.2f).coerceAtMost(1f)
                update(owner, k, existing.value, conf, ev)
                Log.i(TAG, "PGROWTH_CONFIRM key=$k evidence=$ev conf=$conf")
                ev >= 2
            } else {
                // 冲突：先降旧偏好置信度；连续冲突才替换（单次偶然反馈不改变长期人格）
                val conf = existing.confidence - 0.2f
                if (conf <= 0.2f) {
                    update(owner, k, v, 0.45f, 1)
                    Log.i(TAG, "PGROWTH_REPLACE key=$k source=$source")
                    false
                } else {
                    update(owner, k, existing.value, conf, existing.evidence)
                    Log.i(TAG, "PGROWTH_CONFLICT key=$k conf=$conf")
                    false
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "PGROWTH_FAIL ${e.javaClass.simpleName}")
            false
        }
    }

    private fun similar(a: String, b: String): Boolean {
        if (a == b) return true
        val ta = a.replace(Regex("[\\s，。,.!！?？、]"), "")
        val tb = b.replace(Regex("[\\s，。,.!！?？、]"), "")
        if (ta == tb) return true
        if (ta.isEmpty() || tb.isEmpty()) return false
        // 字符级 Jaccard，口语改写也能归为同一偏好
        val sa = ta.toHashSet()
        val sb = tb.toHashSet()
        val inter = sa.intersect(sb).size
        val union = sa.union(sb).size
        return union > 0 && inter.toFloat() / union >= 0.6f
    }

    private fun update(owner: String, key: String, value: String, confidence: Float, evidence: Int) {
        db().execSQL(
            "UPDATE persona_traits SET value=?, confidence=?, evidence_count=?, updated_at=? WHERE owner=? AND key=?",
            arrayOf(value, confidence, evidence, DevClock.now(), owner, key),
        )
    }

    private fun get(owner: String, key: String): Trait? {
        val out = ArrayList<Trait>()
        try {
            db().rawQuery(
                "SELECT key,value,confidence,evidence_count,owner FROM persona_traits WHERE owner=? AND key=?",
                arrayOf(owner, key),
            ).use { c -> while (c.moveToNext()) out.add(read(c)) }
        } catch (_: Exception) {
        }
        return out.firstOrNull()
    }

    /** 当前身份可见的偏好（本人 + 家庭共享），只返回已经稳定的。 */
    fun stableTraits(limit: Int = 8): List<Trait> {
        val owners = MemoryScopeContext.allowedOwners()
        val ph = owners.joinToString(",") { "?" }
        val out = ArrayList<Trait>()
        try {
            db().rawQuery(
                "SELECT key,value,confidence,evidence_count,owner FROM persona_traits " +
                    "WHERE owner IN ($ph) AND evidence_count >= 2 AND confidence >= 0.4 " +
                    "ORDER BY confidence DESC, updated_at DESC LIMIT ?",
                (owners + limit.toString()).toTypedArray(),
            ).use { c -> while (c.moveToNext()) out.add(read(c)) }
        } catch (_: Exception) {
        }
        return out
    }

    /** 注入提示词：只描述偏好，不描述内部推理。 */
    fun promptSuffix(): String {
        val traits = stableTraits(6)
        if (traits.isEmpty()) return ""
        val label = mapOf(
            "answer_length" to "回答长度",
            "humor" to "玩笑尺度",
            "topics" to "喜欢的话题",
            "care_time" to "适合关心的时候",
            "annoyance" to "容易打扰他的地方",
            "background" to "他的知识背景",
            "address_style" to "称呼习惯",
            "proactive_tolerance" to "主动说话的接受度",
        )
        val sb = StringBuilder("\n\n【你从以往相处中学到的偏好】")
        for (t in traits) {
            sb.append("\n- ").append(label[t.key] ?: t.key).append("：").append(t.value.take(50))
        }
        sb.append("\n（按这些偏好调整表达，不要直接复述这些条目）")
        return sb.toString()
    }

    private fun read(c: Cursor): Trait = Trait(
        key = c.getString(0) ?: "",
        value = c.getString(1) ?: "",
        confidence = c.getFloat(2),
        evidence = c.getInt(3),
        owner = c.getString(4) ?: "",
    )

    fun json(): JSONObject {
        val owners = MemoryScopeContext.allowedOwners()
        val ph = owners.joinToString(",") { "?" }
        val arr = JSONArray()
        try {
            db().rawQuery(
                "SELECT key,value,confidence,evidence_count,owner FROM persona_traits WHERE owner IN ($ph) " +
                    "ORDER BY updated_at DESC LIMIT 30",
                owners.toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    val t = read(c)
                    arr.put(
                        JSONObject().put("key", t.key).put("value", t.value)
                            .put("confidence", t.confidence.toDouble())
                            .put("evidence", t.evidence).put("owner", t.owner),
                    )
                }
            }
        } catch (_: Exception) {
        }
        return JSONObject()
            .put("owner", MemoryScopeContext.owner)
            .put("stable", stableTraits(8).size)
            .put("traits", arr)
            .put("prompt_chars", promptSuffix().length)
    }

    fun reset() {
        try {
            val owners = MemoryScopeContext.allowedOwners()
            val ph = owners.joinToString(",") { "?" }
            db().delete("persona_traits", "owner IN ($ph)", owners.toTypedArray())
            Log.i(TAG, "PGROWTH_RESET")
        } catch (_: Exception) {
        }
    }

    companion object {
        private const val TAG = "DeskPetVoice"

        @Volatile private var instance: PersonaGrowth? = null

        fun get(ctx: Context): PersonaGrowth =
            instance ?: synchronized(this) {
                instance ?: PersonaGrowth(ctx).also { instance = it }
            }
    }
}

/**
 * P5.6 朵朵的日记。
 *
 * 只记录真实发生的事、做过的行动和可解释的决策摘要，不写模型内部推理过程，也不虚构经历。
 * 每天每位成员一篇（UNIQUE(day, owner)），家庭共享日记 owner=""。
 */
class DiaryStore(private val ctx: Context) {

    private val appCtx = ctx.applicationContext

    fun save(
        day: String = DevClock.dayKey(),
        owner: String = MemoryScopeContext.writeOwner(false),
        content: String,
        stats: JSONObject = JSONObject(),
    ): Boolean {
        val body = content.trim()
        if (body.isEmpty()) return false
        return try {
            val now = DevClock.now()
            val db = DeskPetDb.get(appCtx).writableDatabase
            val exists = try {
                db.rawQuery("SELECT id FROM persona_diary WHERE day=? AND owner=?", arrayOf(day, owner)).use { c -> c.moveToFirst() }
            } catch (_: Exception) {
                false
            }
            if (exists) {
                db.execSQL(
                    "UPDATE persona_diary SET content=?, stats=?, created_at=? WHERE day=? AND owner=?",
                    arrayOf(body.take(4000), stats.toString(), now, day, owner),
                )
            } else {
                db.insert("persona_diary", null, ContentValues().apply {
                    put("id", Ids.newId())
                    put("day", day)
                    put("owner", owner)
                    put("content", body.take(4000))
                    put("stats", stats.toString())
                    put("created_at", now)
                })
            }
            Log.i(TAG, "DIARY_SAVED day=$day owner=${if (owner.isBlank()) "shared" else owner} chars=${body.length}")
            true
        } catch (e: Exception) {
            Log.w(TAG, "DIARY_SAVE_FAIL ${e.javaClass.simpleName}")
            false
        }
    }

    data class Entry(val day: String, val owner: String, val content: String, val stats: String, val createdAt: Long)

    fun recent(limit: Int = 30): List<Entry> {
        val owners = MemoryScopeContext.allowedOwners()
        val ph = owners.joinToString(",") { "?" }
        val out = ArrayList<Entry>()
        try {
            DeskPetDb.get(appCtx).readableDatabase.rawQuery(
                "SELECT day,owner,content,stats,created_at FROM persona_diary WHERE owner IN ($ph) " +
                    "ORDER BY day DESC, created_at DESC LIMIT ?",
                (owners + limit.toString()).toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    out.add(Entry(c.getString(0) ?: "", c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "{}", c.getLong(4)))
                }
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun today(): Entry? {
        val day = DevClock.dayKey()
        return recent(40).firstOrNull { it.day == day }
    }

    fun json(limit: Int = 20): JSONObject {
        val arr = JSONArray()
        for (e in recent(limit)) {
            arr.put(
                JSONObject().put("day", e.day).put("owner", e.owner).put("content", e.content)
                    .put("stats", e.stats).put("created_at", e.createdAt),
            )
        }
        return JSONObject().put("count", arr.length()).put("entries", arr)
    }

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
