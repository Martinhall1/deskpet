package com.deskpet.eyes.core.memory

import android.content.ContentValues
import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.domain.Memory
import com.deskpet.eyes.core.household.MemoryScopeContext
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * P5.4 记忆向量索引（SQLite 持久化）。
 *
 * - 增量：新增/修改记忆后立即写一条向量；遗忘/删除时删除对应向量；
 * - 回填：已有记忆由后台分批补齐（默认每批 20 条，避免一次占满 CPU）；
 * - 版本：向量记录带 model 标签，模型更换时旧向量不参与检索，并可按新模型重建；
 * - 只读当前身份可见的记忆（读不到别人私有记忆的向量，也就无法泄漏）。
 */
class MemoryVectorStore(private val ctx: Context) {

    private val appCtx = ctx.applicationContext

    private fun db() = DeskPetDb.get(appCtx).writableDatabase

    // ---------------- 写入 / 删除 ----------------

    fun put(memoryId: String, vec: FloatArray): Boolean {
        if (vec.isEmpty()) return false
        return try {
            val bytes = ByteArray(vec.size * 4)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            bb.asFloatBuffer().put(vec)
            db().insertWithOnConflict(
                "memory_vectors", null,
                ContentValues().apply {
                    put("memory_id", memoryId)
                    put("model", LocalEmbedder.MODEL_TAG)
                    put("dim", vec.size)
                    put("vec", bytes)
                    put("updated_at", System.currentTimeMillis())
                },
                android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE,
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "MVEC_PUT_FAIL ${e.javaClass.simpleName}")
            false
        }
    }

    fun delete(memoryId: String) {
        try {
            db().delete("memory_vectors", "memory_id=?", arrayOf(memoryId))
        } catch (_: Exception) {
        }
    }

    /** 记忆内容变化后重建向量（后台调用，失败忽略：下次回填会重试）。 */
    fun reindex(ctx: Context, memory: Memory) {
        try {
            if (!LocalEmbedder.isLoaded() && !LocalEmbedder.ensureLoaded(ctx)) return
            val v = LocalEmbedder.embed(ctx, indexText(memory)) ?: return
            put(memory.id, v)
        } catch (_: Exception) {
        }
    }

    private fun indexText(m: Memory): String = if (m.keywords.isBlank()) m.content else "${m.content} ${m.keywords}"

    // ---------------- 回填 ----------------

    /** 统计还没建索引（或模型不匹配）的可见记忆条数。 */
    fun missingCount(actives: List<Memory>? = null): Int {
        val list = actives ?: loadActives()
        if (list.isEmpty()) return 0
        val have = indexedIds()
        return list.count { it.id !in have }
    }

    private fun loadActives(): List<Memory> = try {
        com.deskpet.eyes.core.data.SqliteRepositories.get(appCtx).memories.listActive(limit = 1000)
    } catch (_: Exception) {
        emptyList()
    }

    private fun indexedIds(): Set<String> {
        val out = HashSet<String>()
        try {
            db().rawQuery("SELECT memory_id FROM memory_vectors WHERE model=?", arrayOf(LocalEmbedder.MODEL_TAG)).use { c ->
                while (c.moveToNext()) out.add(c.getString(0))
            }
        } catch (_: Exception) {
        }
        return out
    }

    /**
     * 后台分批回填。返回本批处理结果；调用方按需循环（不要在主线程循环）。
     */
    fun backfill(ctx: Context, batch: Int = 20): JSONObject {
        val t0 = System.currentTimeMillis()
        val actives = loadActives()
        if (!LocalEmbedder.ensureLoaded(ctx)) {
            return JSONObject().put("ok", false).put("reason", "model_unavailable")
        }
        val have = indexedIds()
        val todo = actives.filter { it.id !in have }.take(batch.coerceIn(1, 100))
        var done = 0
        for (m in todo) {
            val v = LocalEmbedder.embed(ctx, indexText(m)) ?: continue
            if (put(m.id, v)) done++
        }
        // 清理已不存在/已删除记忆的向量，避免索引膨胀
        var cleaned = 0
        try {
            val visible = actives.map { it.id }.toHashSet()
            db().rawQuery("SELECT memory_id FROM memory_vectors", null).use { c ->
                val stale = ArrayList<String>()
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    if (id !in visible) stale.add(id)
                }
                for (id in stale) {
                    db().delete("memory_vectors", "memory_id=?", arrayOf(id))
                    cleaned++
                }
            }
        } catch (_: Exception) {
        }
        val ms = System.currentTimeMillis() - t0
        Log.i(TAG, "MVEC_BACKFILL done=$done missing=${(actives.size - have.size - done).coerceAtLeast(0)} cleaned=$cleaned ms=$ms")
        return JSONObject()
            .put("ok", true)
            .put("total", actives.size)
            .put("indexed_before", have.size)
            .put("done", done)
            .put("cleaned", cleaned)
            .put("remaining", (actives.size - have.size - done).coerceAtLeast(0))
            .put("ms", ms)
    }

    // ---------------- 检索 ----------------

    /** 与查询向量最相近的若干记忆 id（受身份可见性约束）。 */
    fun search(query: FloatArray, limit: Int = 20, threshold: Float = 0.35f): List<Pair<String, Float>> {
        if (query.isEmpty()) return emptyList()
        val owners = MemoryScopeContext.allowedOwners()
        val ph = owners.joinToString(",") { "?" }
        val args = ArrayList<String>()
        args.add(LocalEmbedder.MODEL_TAG)
        args.addAll(owners)
        val out = ArrayList<Pair<String, Float>>()
        try {
            db().rawQuery(
                "SELECT v.memory_id, v.vec FROM memory_vectors v JOIN memories m ON m.id=v.memory_id " +
                    "WHERE v.model=? AND m.status='ACTIVE' AND m.deleted_at IS NULL AND m.owner IN ($ph) " +
                    "AND (m.expires_at IS NULL OR m.expires_at > ?)",
                (args + System.currentTimeMillis().toString()).toTypedArray(),
            ).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val blob = c.getBlob(1) ?: continue
                    val v = decode(blob) ?: continue
                    if (v.size != query.size) continue
                    var dot = 0f
                    for (i in query.indices) dot += query[i] * v[i]
                    if (dot >= threshold) out.add(id to dot)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "MVEC_SEARCH_FAIL ${e.javaClass.simpleName}")
        }
        out.sortByDescending { it.second }
        return out.take(limit)
    }

    private fun decode(bytes: ByteArray): FloatArray? {
        if (bytes.size < 4 || bytes.size % 4 != 0) return null
        val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        val out = FloatArray(fb.remaining())
        fb.get(out)
        return out
    }

    /** 模型更换后：删除非当前模型标签的向量（会在下一次回填中按新模型重建）。 */
    fun migrateIfModelChanged(): Int {
        return try {
            db().delete("memory_vectors", "model<>?", arrayOf(LocalEmbedder.MODEL_TAG))
        } catch (_: Exception) {
            0
        }
    }

    fun statsJson(): JSONObject {
        var total = 0
        var current = 0
        try {
            db().rawQuery("SELECT model, COUNT(*) FROM memory_vectors GROUP BY model", null).use { c ->
                while (c.moveToNext()) {
                    val n = c.getInt(1)
                    total += n
                    if (c.getString(0) == LocalEmbedder.MODEL_TAG) current = n
                }
            }
        } catch (_: Exception) {
        }
        val actives = loadActives()
        return JSONObject()
            .put("model", LocalEmbedder.MODEL_TAG)
            .put("dim", LocalEmbedder.DIM)
            .put("vectors_total", total)
            .put("vectors_current", current)
            .put("memories_visible", actives.size)
            .put("missing", (actives.size - current).coerceAtLeast(0))
            .put("embedder", LocalEmbedder.statsJson())
    }

    companion object {
        private const val TAG = "DeskPetVoice"
    }
}
