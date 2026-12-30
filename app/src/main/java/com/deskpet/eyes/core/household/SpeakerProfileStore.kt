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

    // ---------------- 临时成员档案（Phase 6.5.3） ----------------

    /**
     * 自然介绍姓名后建立的临时成员档案：先保存姓名与来源消息，不强行占用成员槽位；
     * 后续通过有效声纹（自助绑定/迟到回填/高置信自动学习）逐步完善为正式成员身份。
     */
    data class TempMember(
        val id: String,
        val name: String,
        val sourceMsgIds: List<String> = emptyList(),
        val linkedOwner: String = "",
        val createdAt: Long = 0L,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id).put("name", name)
            .put("source_msg_ids", JSONArray(sourceMsgIds))
            .put("linked_owner", linkedOwner).put("created_at", createdAt)
    }

    fun tempMembers(): List<TempMember> {
        val out = ArrayList<TempMember>()
        try {
            val arr = JSONArray(prefs.getString("temp_members", "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name").trim()
                if (name.isEmpty()) continue
                val ids = ArrayList<String>()
                o.optJSONArray("source_msg_ids")?.let { a -> for (j in 0 until a.length()) a.optString(j).takeIf { it.isNotBlank() }?.let { ids.add(it) } }
                out.add(
                    TempMember(
                        id = o.optString("id").ifBlank { "temp:" + name },
                        name = name, sourceMsgIds = ids,
                        linkedOwner = o.optString("linked_owner"),
                        createdAt = o.optLong("created_at", 0L),
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun saveTempMembers(list: List<TempMember>) {
        try {
            val arr = JSONArray()
            for (t in list.takeLast(10)) arr.put(t.toJson())
            prefs.edit().putString("temp_members", arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    fun tempMemberByName(nameRaw: String): TempMember? {
        val n = nameRaw.trim()
        if (n.isEmpty()) return null
        return tempMembers().firstOrNull { it.name == n && it.linkedOwner.isBlank() }
            ?: tempMembers().firstOrNull { it.name == n }
    }

    /** 记录一次自然自我介绍；同一姓名合并来源消息，不产生重复档案。 */
    fun ensureTempMember(nameRaw: String, sourceMsgId: String = ""): TempMember? {
        val name = nameRaw.trim().take(20)
        if (name.isEmpty()) return null
        val list = tempMembers().toMutableList()
        val idx = list.indexOfFirst { it.name == name }
        if (idx >= 0) {
            val cur = list[idx]
            val ids = LinkedHashSet(cur.sourceMsgIds)
            if (sourceMsgId.isNotBlank()) ids.add(sourceMsgId)
            val upd = cur.copy(sourceMsgIds = ids.toList().takeLast(6))
            list[idx] = upd
            saveTempMembers(list)
            return upd
        }
        val t = TempMember(
            id = "temp:" + java.util.UUID.randomUUID().toString(),
            name = name,
            sourceMsgIds = listOfNotNull(sourceMsgId.takeIf { it.isNotBlank() }),
            linkedOwner = "", createdAt = System.currentTimeMillis(),
        )
        list.add(t)
        saveTempMembers(list)
        Log.i(TAG, "TEMP_MEMBER_ADD len=${name.length}")
        return t
    }

    private fun fillMemberNameIfBlank(sid: SpeakerId, name: String) {
        val o = memberJson(sid)
        if (o.optString("name").isBlank() && o.optString("nickname").isBlank() && o.optString("call_name").isBlank()) {
            updateMember(sid, name, null, null)
        }
    }

    /** 临时成员绑定到正式成员槽位（自然命名 + 有效声纹后调用）。 */
    fun linkTempMemberToOwner(tempId: String, owner: String): TempMember? {
        if (tempId.isBlank() || owner.isBlank()) return null
        val sid = SpeakerId.from(owner)
        if (sid == SpeakerId.UNKNOWN) return null
        val list = tempMembers().toMutableList()
        val idx = list.indexOfFirst { it.id == tempId }
        if (idx < 0) return null
        val upd = list[idx].copy(linkedOwner = owner)
        list[idx] = upd
        saveTempMembers(list)
        fillMemberNameIfBlank(sid, upd.name)
        Log.i(TAG, "TEMP_MEMBER_LINKED owner=$owner")
        return upd
    }

    /** 来源消息声纹确认后，把对应临时成员档案归属给该成员（不覆盖其已有姓名/昵称配置）。 */
    fun linkTempMemberBySource(sourceRef: String, owner: String): TempMember? {
        if (sourceRef.isBlank() || owner.isBlank()) return null
        val sid = SpeakerId.from(owner)
        if (sid == SpeakerId.UNKNOWN) return null
        val list = tempMembers().toMutableList()
        val idx = list.indexOfFirst { it.linkedOwner.isBlank() && it.sourceMsgIds.contains(sourceRef) }
        if (idx < 0) return null
        val upd = list[idx].copy(linkedOwner = owner)
        list[idx] = upd
        saveTempMembers(list)
        fillMemberNameIfBlank(sid, upd.name)
        Log.i(TAG, "TEMP_MEMBER_CLAIMED_BY_SOURCE owner=$owner")
        return upd
    }

    /** 清理测试/调试用：清空临时成员档案（仅隔离沙盒调用）。 */
    fun clearTempMembers() {
        try {
            prefs.edit().remove("temp_members").apply()
        } catch (_: Exception) {
        }
    }

    // ---------------- 加密声纹段 ----------------

    /**
     * 追加一段声纹特征；返回当前总段数。embedding 只在内存中短暂存在。
     * Phase 9.7 来源标记：core=人工注册（永不自动淘汰）/ learn=自动学习 / boot=自我介绍绑定 / anchor=声明锚定学习。
     * 裁剪只淘汰最旧非 core 段；全 core 且满员时拒绝追加，防止自动学习挤掉核心注册声纹。
     */
    fun appendEmbedding(sid: SpeakerId, embedding: FloatArray, src: String = "core", ref: String = ""): Int {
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
            .put("src", src.take(16))
            .put("ts", System.currentTimeMillis())
        if (ref.isNotBlank()) seg.put("ref", ref.take(64))
        segments.put(seg)
        // Phase 9.7 核心保护：超上限时只淘汰最旧非 core 段；全 core 满员则拒绝追加（自动学习不得挤掉注册声纹）
        var trimmed = segments
        if (trimmed.length() > MAX_SEGMENTS) {
            var evict = -1
            for (i in 0 until trimmed.length()) {
                val s = trimmed.optJSONObject(i) ?: continue
                if (s.optString("src", "core") != "core") { evict = i; break }
            }
            if (evict >= 0) {
                val next = JSONArray()
                for (i in 0 until trimmed.length()) if (i != evict) next.put(trimmed.get(i))
                trimmed = next
                Log.i(TAG, "VP_EVICT_OLDEST_LEARN member=${sid.id} index=$evict")
            } else {
                Log.w(TAG, "VP_APPEND_REFUSED_FULL_CORE member=${sid.id} segments=${trimmed.length()}")
                return -1
            }
        }

        val blob = JSONObject().put("v", 2).put("dim", embedding.size).put("segments", trimmed)
        saveBlob(sid, blob, trimmed.length())
        return trimmed.length()
    }

    fun segmentCount(sid: SpeakerId): Int {
        val blob = loadBlob(sid) ?: return 0
        return blob.optJSONArray("segments")?.length() ?: 0
    }

    /**
     * 解密读出全部段（仅进程内使用，返回值不落日志）。
     * Phase 9.7：默认跳过隔离（quar=true）段；诊断对比时可显式 includeQuarantined=true。
     */
    fun loadEmbeddings(sid: SpeakerId, includeQuarantined: Boolean = false): List<FloatArray> {
        val blob = loadBlob(sid) ?: return emptyList()
        val dim = blob.optInt("dim", 192)
        val arr = blob.optJSONArray("segments") ?: return emptyList()
        val key = getOrCreateKey()
        val out = ArrayList<FloatArray>(arr.length())
        for (i in 0 until arr.length()) {
            val seg = arr.optJSONObject(i) ?: continue
            if (!includeQuarantined && seg.optBoolean("quar", false)) continue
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

    data class LearningCandidate(
        val embedding: FloatArray,
        val sessionKey: String,
        val turnKey: String,
        val createdAt: Long,
        val similarity: Float,
    )

    /** 自动学习候选与正式segments分离，AES-GCM加密且不参与识别；24小时后自动淘汰。 */
    fun saveLearningCandidate(sid: SpeakerId, embedding: FloatArray, sessionKey: String, turnKey: String, similarity: Float) {
        val plain = ByteArray(embedding.size * 4)
        for (i in embedding.indices) {
            val bits = java.lang.Float.floatToIntBits(embedding[i])
            plain[i * 4] = (bits shr 24).toByte()
            plain[i * 4 + 1] = (bits shr 16).toByte()
            plain[i * 4 + 2] = (bits shr 8).toByte()
            plain[i * 4 + 3] = bits.toByte()
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val o = JSONObject()
            .put("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(cipher.doFinal(plain), Base64.NO_WRAP))
            .put("dim", embedding.size).put("session", sessionKey.take(64)).put("turn", turnKey.take(64))
            .put("ts", System.currentTimeMillis()).put("similarity", similarity.toDouble())
        java.util.Arrays.fill(plain, 0)
        prefs.edit().putString("learning_candidate_${sid.id}", o.toString()).apply()
    }

    fun loadLearningCandidate(sid: SpeakerId): LearningCandidate? {
        val raw = prefs.getString("learning_candidate_${sid.id}", "") ?: ""
        if (raw.isBlank()) return null
        return try {
            val o = JSONObject(raw)
            if (System.currentTimeMillis() - o.optLong("ts", 0L) > 24 * 60 * 60_000L) {
                clearLearningCandidate(sid)
                return null
            }
            val iv = Base64.decode(o.optString("iv"), Base64.NO_WRAP)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            val plain = cipher.doFinal(Base64.decode(o.optString("ct"), Base64.NO_WRAP))
            val emb = FloatArray(minOf(o.optInt("dim", 192), plain.size / 4))
            for (j in emb.indices) {
                val bits = ((plain[j * 4].toInt() and 0xFF) shl 24) or
                    ((plain[j * 4 + 1].toInt() and 0xFF) shl 16) or
                    ((plain[j * 4 + 2].toInt() and 0xFF) shl 8) or (plain[j * 4 + 3].toInt() and 0xFF)
                emb[j] = java.lang.Float.intBitsToFloat(bits)
            }
            java.util.Arrays.fill(plain, 0)
            LearningCandidate(emb, o.optString("session"), o.optString("turn"), o.optLong("ts"),
                o.optDouble("similarity", 0.0).toFloat())
        } catch (_: Exception) {
            clearLearningCandidate(sid)
            null
        }
    }

    fun clearLearningCandidate(sid: SpeakerId) {
        prefs.edit().remove("learning_candidate_${sid.id}").apply()
    }

    /** 只读密文指纹：诊断回放前后是否改写声纹库，不解密、不导出向量。 */
    fun fingerprintJson(): JSONObject {
        val out = JSONObject().put("ok", true)
        for (sid in listOf(SpeakerId.OWNER_MALE, SpeakerId.OWNER_FEMALE)) {
            val raw = loadBlob(sid)?.toString() ?: ""
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            out.put(sid.id, JSONObject().put("sha256", digest.joinToString("") { "%02x".format(it) })
                .put("bytes", raw.length).put("segments", segmentCount(sid)))
        }
        return out
    }

    /** Phase 9.7 段元信息（来源/时间/引用/隔离标记，不含向量）：用于样本来源审计与异常隔离。 */
    fun segmentInfo(sid: SpeakerId): JSONArray {
        val arr = JSONArray()
        val blob = loadBlob(sid) ?: return arr
        val segs = blob.optJSONArray("segments") ?: return arr
        for (i in 0 until segs.length()) {
            val s = segs.optJSONObject(i) ?: continue
            arr.put(
                JSONObject()
                    .put("i", i)
                    .put("src", s.optString("src", "core"))
                    .put("ts", s.optLong("ts", 0L))
                    .put("ref", s.optString("ref", ""))
                    .put("quar", s.optBoolean("quar", false))
            )
        }
        return arr
    }

    /** Phase 9.7 逻辑隔离某一段（隔离后识别/学习默认不使用；原始密文保留，不删除用户数据）。 */
    fun setQuarantine(sid: SpeakerId, index: Int, on: Boolean): Boolean {
        val blob = loadBlob(sid) ?: return false
        val segs = blob.optJSONArray("segments") ?: return false
        val seg = segs.optJSONObject(index) ?: return false
        if (on) seg.put("quar", true) else seg.remove("quar")
        saveBlob(sid, blob, segs.length())
        Log.i(TAG, "VP_QUARANTINE member=${sid.id} index=$index on=$on")
        return true
    }

    /**
     * Phase 9.7 声纹库备份：把当前加密 BLOB 原样导出到 files/vp/backup/（仍为 AES-GCM 密文，无明文向量）。
     * 返回备份文件路径与各成员段数，供回退（restoreBlobs）使用。
     */
    fun backupBlobs(): JSONObject {
        val root = JSONObject()
        var total = 0
        for (sid in listOf(SpeakerId.OWNER_MALE, SpeakerId.OWNER_FEMALE)) {
            val blob = loadBlob(sid) ?: continue
            root.put(sid.id, blob)
            total += blob.optJSONArray("segments")?.length() ?: 0
        }
        val dir = java.io.File(ctx.getExternalFilesDir(null), "vp/backup").apply { mkdirs() }
        val f = java.io.File(dir, "vp_backup_%d.json".format(System.currentTimeMillis()))
        f.writeText(root.toString())
        Log.i(TAG, "VP_BACKUP path=${f.name} segments=$total")
        return JSONObject().put("ok", true).put("path", f.absolutePath).put("segments", total)
            .put("bytes", f.length())
    }

    /** Phase 9.7 从备份回退声纹库（备份为密文 BLOB 原样写回，仅用于优化前状态恢复）。 */
    fun restoreBlobs(backupFile: String): JSONObject {
        val f = java.io.File(backupFile)
        if (!f.exists()) {
            val alt = java.io.File(java.io.File(ctx.getExternalFilesDir(null), "vp/backup"), backupFile)
            if (!alt.exists()) return JSONObject().put("ok", false).put("error", "backup_not_found")
            return restoreBlobs(alt.absolutePath)
        }
        val root = JSONObject(f.readText())
        var restored = 0
        for (sid in listOf(SpeakerId.OWNER_MALE, SpeakerId.OWNER_FEMALE)) {
            val blob = root.optJSONObject(sid.id) ?: continue
            val segs = blob.optJSONArray("segments")?.length() ?: 0
            saveBlob(sid, blob, segs)
            restored += segs
        }
        Log.i(TAG, "VP_RESTORE path=${f.name} segments=$restored")
        return JSONObject().put("ok", true).put("segments", restored)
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
        /** Phase 9.7：每成员上限 12 段；core（人工注册）段永不自动淘汰。 */
        private const val MAX_SEGMENTS = 12

        @Volatile private var instance: SpeakerProfileStore? = null
        fun get(ctx: Context): SpeakerProfileStore =
            instance ?: synchronized(this) {
                instance ?: SpeakerProfileStore(ctx).also { instance = it }
            }
    }
}
