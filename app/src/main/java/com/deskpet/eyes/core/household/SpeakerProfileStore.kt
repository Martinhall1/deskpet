package com.deskpet.eyes.core.household

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * P5.0 声纹特征存储：AndroidKeyStore AES-GCM 加密，SQLite BLOB 持久化。
 *
 * 安全约束：
 * - 密钥在 AndroidKeyStore 内生成，不可导出；仅本机解密。
 * - 数据库只存密文 BLOB，绝无明文向量；注册录音不落盘（提取完 embedding 立即丢弃 PCM）。
 * - 不上传声纹；调试接口只输出统计信息（相似度/耗时/段数），禁止原始向量。
 */
class SpeakerProfileStore(private val ctx: Context) {

    private val prefs = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val db get() = DeskPetDb.get(ctx.applicationContext).writableDatabase

    // ---------------- 成员显示信息 ----------------

    fun members(): List<MemberInfo> {
        val out = ArrayList<MemberInfo>()
        for (sid in listOf(SpeakerId.OWNER_MALE, SpeakerId.OWNER_FEMALE)) {
            val o = memberJson(sid)
            val seg = segmentCount(sid)
            out.add(
                MemberInfo(
                    speakerId = sid,
                    name = o.optString("name"),
                    nickname = o.optString("nickname"),
                    callName = o.optString("call_name"),
                    registered = seg > 0,
                    segments = seg,
                    updatedAt = o.optLong("updated_at", 0L),
                )
            )
        }
        return out
    }

    private fun memberJson(sid: SpeakerId): JSONObject = try {
        JSONObject(prefs.getString(sid.id, "{}") ?: "{}")
    } catch (_: Exception) {
        JSONObject()
    }

    fun updateMember(sid: SpeakerId, name: String?, nickname: String?, callName: String?): MemberInfo {
        val o = memberJson(sid)
        if (name != null) o.put("name", name.trim().take(20))
        if (nickname != null) o.put("nickname", nickname.trim().take(20))
        if (callName != null) o.put("call_name", callName.trim().take(20))
        o.put("updated_at", System.currentTimeMillis())
        prefs.edit().putString(sid.id, o.toString()).apply()
        return members().first { it.speakerId == sid }
    }

    /** 全部成员的一句话花名册（供大模型解析收件人）。 */
    fun rosterText(current: SpeakerId = SpeakerId.UNKNOWN): String {
        val sb = StringBuilder()
        for (m in members()) {
            val tag = if (m.speakerId == current) "（当前说话人）" else ""
            val display = m.nickname.ifBlank { m.name.ifBlank { m.speakerId.id } }
            sb.append("- ${m.speakerId.id}：")
            if (m.name.isNotBlank()) sb.append("姓名${m.name}")
            if (m.nickname.isNotBlank()) sb.append("，昵称${m.nickname}")
            if (m.callName.isNotBlank()) sb.append("，家人称呼${m.callName}")
            sb.append("$tag\n")
        }
        return sb.toString().trimEnd()
    }

    // ---------------- 加密声纹段 ----------------

    /** 追加一段声纹特征；返回当前总段数。embedding 只在内存中短暂存在。 */
    fun appendEmbedding(sid: SpeakerId, embedding: FloatArray): Int {
        val key = getOrCreateKey()
        val plain = ByteArray(embedding.size * 4)
        for (i in embedding.indices) {
            val bits = java.lang.Float.floatToIntBits(embedding[i])
            plain[i * 4] = (bits shr 24).toByte()
            plain[i * 4 + 1] = (bits shr 16).toByte()
            plain[i * 4 + 2] = (bits shr 8).toByte()
            plain[i * 4 + 3] = bits.toByte()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        java.util.Arrays.fill(plain, 0)

        val cur = loadBlob(sid)
        val segments = JSONArray()
        if (cur != null) {
            val arr = cur.optJSONArray("segments") ?: JSONArray()
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { segments.put(it) }
        }
        val seg = JSONObject()
            .put("iv", Base64.encodeToString(iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(ct, Base64.NO_WRAP))
        segments.put(seg)
        // 上限 8 段：超出时淘汰最旧段，保持特征新鲜
        val trimmed = JSONArray()
        val start = (segments.length() - MAX_SEGMENTS).coerceAtLeast(0)
        for (i in start until segments.length()) trimmed.put(segments.get(i))

        val blob = JSONObject().put("v", 1).put("dim", embedding.size).put("segments", trimmed)
        saveBlob(sid, blob, trimmed.length())
        return trimmed.length()
    }

    fun segmentCount(sid: SpeakerId): Int {
        val blob = loadBlob(sid) ?: return 0
        return blob.optJSONArray("segments")?.length() ?: 0
    }

    /** 解密读出全部段（仅进程内使用，返回值不落日志）。 */
    fun loadEmbeddings(sid: SpeakerId): List<FloatArray> {
        val blob = loadBlob(sid) ?: return emptyList()
        val dim = blob.optInt("dim", 192)
        val arr = blob.optJSONArray("segments") ?: return emptyList()
        val key = getOrCreateKey()
        val out = ArrayList<FloatArray>(arr.length())
        for (i in 0 until arr.length()) {
            val seg = arr.optJSONObject(i) ?: continue
            try {
                val iv = Base64.decode(seg.optString("iv"), Base64.NO_WRAP)
                val ct = Base64.decode(seg.optString("ct"), Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
                val plain = cipher.doFinal(ct)
                val emb = FloatArray(minOf(dim, plain.size / 4))
                for (j in emb.indices) {
                    val bits = ((plain[j * 4].toInt() and 0xFF) shl 24) or
                        ((plain[j * 4 + 1].toInt() and 0xFF) shl 16) or
                        ((plain[j * 4 + 2].toInt() and 0xFF) shl 8) or
                        (plain[j * 4 + 3].toInt() and 0xFF)
                    emb[j] = java.lang.Float.intBitsToFloat(bits)
                }
                java.util.Arrays.fill(plain, 0)
                out.add(emb)
            } catch (e: Exception) {
                Log.w(TAG, "VP_DECRYPT_FAIL seg=$i ${e.javaClass.simpleName}")
            }
        }
        return out
    }

    /** 删除成员声纹（重新录入/移除时调用）。 */
    fun clearEmbeddings(sid: SpeakerId) {
        try {
            db.delete("household_voiceprints", "member_id=?", arrayOf(sid.id))
            Log.i(TAG, "VP_CLEAR member=${sid.id}")
        } catch (e: Exception) {
            Log.w(TAG, "VP_CLEAR_FAIL ${e.javaClass.simpleName}")
        }
    }

    fun statsJson(): JSONObject {
        val o = JSONObject()
        for (m in members()) {
            o.put(m.speakerId.id, JSONObject()
                .put("registered", m.registered)
                .put("segments", m.segments)
                .put("updated_at", m.updatedAt))
        }
        return o
    }

    // ---------------- 私有 ----------------

    private fun loadBlob(sid: SpeakerId): JSONObject? = try {
        db.rawQuery("SELECT data FROM household_voiceprints WHERE member_id=?", arrayOf(sid.id)).use { c ->
            if (!c.moveToFirst()) null
            else {
                val bytes = c.getBlob(0) ?: return@use null
                JSONObject(String(bytes, Charsets.UTF_8))
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "VP_LOAD_FAIL ${e.javaClass.simpleName}")
        null
    }

    private fun saveBlob(sid: SpeakerId, blob: JSONObject, segments: Int) {
        val now = System.currentTimeMillis()
        val bytes = blob.toString().toByteArray(Charsets.UTF_8)
        db.execSQL(
            "INSERT OR REPLACE INTO household_voiceprints(member_id,segments,data,updated_at) VALUES (?,?,?,?)",
            arrayOf(sid.id, segments, bytes, now),
        )
        Log.i(TAG, "VP_SAVE member=${sid.id} segments=$segments bytes=${bytes.size}")
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return gen.generateKey()
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        private const val PREFS = "household_prefs"
        private const val KEY_ALIAS = "deskpet_household_vp_v1"
        private const val MAX_SEGMENTS = 8

        @Volatile private var instance: SpeakerProfileStore? = null
        fun get(ctx: Context): SpeakerProfileStore =
            instance ?: synchronized(this) {
                instance ?: SpeakerProfileStore(ctx).also { instance = it }
            }
    }
}
