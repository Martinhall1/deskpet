package com.deskpet.eyes.core.household

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import com.deskpet.eyes.core.data.DeskPetDb
import com.deskpet.eyes.core.device.DeviceIdentity
import com.deskpet.eyes.core.domain.Ids
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/**
 * P5.1 家庭留言与定向投递。
 *
 * 状态机：
 * PENDING → WAITING_TIME（未到投递时间）→ READY（时间条件满足，等接收人出现）
 *         → DELIVERING（正在播报/注入会话）→ DELIVERED（播放完成）→ ACKNOWLEDGED（本人确认）
 * 任一阶段 → CANCELLED（发送人撤回）/ EXPIRED（过期）/ READY（投递失败重试）
 *
 * 投递原则：
 * - 接收人出现 = 实际开口且声纹识别成功，不做无声状态的人员猜测。
 * - 不打断进行中的回答；等 FOLLOW_UP / 聆听空档注入，或空闲时主动 TTS。
 * - 留言是用户明确委托（A/B 类），不占用自主关怀额度。
 * - 回执独立留痕：CREATED/DELIVERED/ACKNOWLEDGED/CANCELLED/FAILED/EXPIRED。
 * - 私密留言先征询，声纹不作为唯一认证。
 */
class HouseholdManager private constructor(ctx: Context) {

    private val appCtx = ctx.applicationContext
    private val db: SQLiteDatabase get() = DeskPetDb.get(appCtx).writableDatabase
    private val store = SpeakerProfileStore.get(appCtx)

    /** 投递委托（由 VoiceSession 实现：会话内注入 / 空闲主动播报）。 */
    interface DeliveryDelegate {
        /** 会话内注入系统提示（不打断当前回答）；返回是否接受。 */
        fun deliverInSession(text: String, messageIds: List<String>): Boolean
        /** 空闲时主动 TTS 播报；返回是否开始成功（完成时回调 onIdleDeliveryDone）。 */
        fun deliverIdle(text: String, messageIds: List<String>): Boolean
    }

    @Volatile var delegate: DeliveryDelegate? = null

    /** 当前说话人（最近一轮识别结果）。 */
    @Volatile var currentSpeaker: SpeakerId = SpeakerId.UNKNOWN
        private set
    @Volatile var currentSpeakerAt: Long = 0
        private set
    /** 说话人切换时间戳（识别到不同的人时更新）。 */
    @Volatile var speakerChangedAt: Long = 0
        private set

    /** 待确认的私密留言：recipient → message id。 */
    private val pendingPrivate = HashMap<String, String>()
    /** 正在投递中的消息（等播放完成回执）。 */
    private val deliveringIds = java.util.Collections.synchronizedSet(LinkedHashSet<String>())

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "deskpet-household").apply { isDaemon = true }
    }

    init {
        recoverStuck()
    }

    // ---------------- 说话人事件入口 ----------------

    /** 每轮识别完成后调用（main 线程）：更新当前说话人并触发到期检查。 */
    fun onSpeakerTurn(turn: SpeakerTurn) {
        val changed = turn.speakerId != currentSpeaker && turn.speakerId != SpeakerId.UNKNOWN
        if (turn.speakerId != SpeakerId.UNKNOWN) {
            currentSpeaker = turn.speakerId
            currentSpeakerAt = turn.stoppedAtWall
            if (changed) speakerChangedAt = turn.stoppedAtWall
        }
        if (turn.speakerId != SpeakerId.UNKNOWN) {
            worker.execute { checkDueFor(turn.speakerId) }
        }
    }

    /**
     * 用户最终转录到达时调用（main 线程）：
     * - 处理私密留言确认（好/可以/不用了）；
     * - 返回需要注入会话的系统提示（无则空串）。
     */
    fun noteUtterance(speaker: SpeakerId, text: String): String {
        val t = text.trim()
        if (t.isEmpty()) return ""
        val privKey = pendingPrivate[speaker.id] ?: return ""
        val msg = getMessage(privKey) ?: run {
            pendingPrivate.remove(speaker.id)
            return ""
        }
        val accept = Regex("^(好|好啊|好的|可以|行|要|需要|嗯|嗯嗯|好呀|当然|ok|OK|听听|念|说吧)").containsMatchIn(t)
        val reject = Regex("(不用|不要|不需要|算了|不必|免了|先不用|别念|不听了)").containsMatchIn(t)
        return when {
            accept -> {
                pendingPrivate.remove(speaker.id)
                msg.status = "READY"
                touchMessage(msg)
                "系统提示：接收人同意听取私密留言，请自然转述：${msg.content}"
            }
            reject -> {
                pendingPrivate.remove(speaker.id)
                msg.status = "READY"
                msg.attempts += 1
                touchMessage(msg)
                ""
            }
            else -> ""
        }
    }

    // ---------------- 留言 CRUD ----------------

    /**
     * 创建留言。时间参数为 epoch 毫秒（由大模型结合 calculate_date 工具换算后传入）。
     * @return ok + message JSON；10 分钟内完全相同的留言自动去重（返回已有条目 dedup=true）
     */
    fun createMessage(
        sender: SpeakerId,
        recipient: SpeakerId,
        content: String,
        privacy: String = "NORMAL",
        priority: Int = 0,
        deliverAfter: Long = 0L,
        windowStart: Long = 0L,
        windowEnd: Long = 0L,
        expiresAt: Long = 0L,
        relatedId: String = "",
    ): JSONObject {
        if (sender == SpeakerId.UNKNOWN) return JSONObject().put("ok", false).put("error", "unknown_sender")
            .put("message", "无法确认留言人身份，请先完成声纹注册")
        if (recipient == SpeakerId.UNKNOWN) return JSONObject().put("ok", false).put("error", "unknown_recipient")
            .put("message", "无法确定接收人，请说明收件人是谁")
        val text = content.trim()
        if (text.isEmpty()) return JSONObject().put("ok", false).put("error", "empty_content")
        val now = System.currentTimeMillis()
        // 去重：同发送人+接收人+相同内容，10 分钟内且尚未投递
        getActiveMessages(limit = 50).firstOrNull { m ->
            m.senderId == sender && m.recipientId == recipient &&
                m.content == text && now - m.createdAt < 10 * 60_000L &&
                m.status !in listOf("DELIVERED", "ACKNOWLEDGED", "CANCELLED", "EXPIRED")
        }?.let {
            return JSONObject().put("ok", true).put("dedup", true).put("message", it.toJson())
                .put("message_text", "这条留言刚才已经记下了，不用担心。")
        }
        val status = if (deliverAfter > now) "WAITING_TIME" else "READY"
        val msg = HouseholdMessage(
            id = Ids.newId(), senderId = sender, recipientId = recipient, content = text.take(300),
            privacy = if (privacy.equals("PRIVATE", true)) "PRIVATE" else "NORMAL",
            priority = priority.coerceIn(0, 1), status = status,
            deliverAfter = deliverAfter, windowStart = windowStart, windowEnd = windowEnd,
            expiresAt = expiresAt, relatedId = relatedId,
            attempts = 0, lastError = "", deliveredAt = 0, ackedAt = 0,
            deviceId = DeviceIdentity.deviceId(appCtx), version = 1, createdAt = now, updatedAt = now,
        )
        insert(msg)
        receipt(msg.id, "CREATED", "status=$status")
        Log.i(TAG, "HMSG_CREATE id=${msg.id} ${msg.senderId.id}->${msg.recipientId.id} status=$status privacy=${msg.privacy}")
        return JSONObject().put("ok", true).put("message", msg.toJson())
            .put("message_text", replyForCreate(msg))
    }

    private fun replyForCreate(m: HouseholdMessage): String {
        val to = store.members().firstOrNull { it.speakerId == m.recipientId }
        val name = to?.nickname?.ifBlank { to.name }?.ifBlank { "家人" } ?: "家人"
        val base = "好的，等${name}回来我会告诉他：${m.content}"
        return when {
            m.status == "WAITING_TIME" -> "好的，到时间后等${name}回来我会告诉他。$base"
            m.privacy == "PRIVATE" -> "记下了，这是私密留言，我会在${name}出现时先问过他再转达。"
            else -> base
        }
    }

    /** 回复留言：自动建立反向留言并关联原留言。 */
    fun replyMessage(originalId: String, sender: SpeakerId, content: String): JSONObject {
        val origin = getMessage(originalId) ?: return JSONObject().put("ok", false).put("error", "message_not_found")
        return createMessage(
            sender = sender, recipient = origin.senderId, content = content, relatedId = originalId,
        )
    }

    fun listMessages(scope: String = "all", status: String = "", limit: Int = 10): JSONArray {
        val arr = JSONArray()
        val now = System.currentTimeMillis()
        val items = ArrayList(getActiveMessages(limit = 60))
        if (scope == "sent" && currentSpeaker != SpeakerId.UNKNOWN) {
            items.removeAll { it.senderId != currentSpeaker }
        } else if (scope == "received" && currentSpeaker != SpeakerId.UNKNOWN) {
            items.removeAll { it.recipientId != currentSpeaker }
        }
        if (status.isNotBlank()) items.removeAll { it.status != status }
        for (m in items.sortedByDescending { it.updatedAt }.take(limit.coerceIn(1, 30))) arr.put(m.toJson())
        return arr
    }

    fun updateMessage(id: String, content: String?): JSONObject {
        val m = getMessage(id) ?: return JSONObject().put("ok", false).put("error", "message_not_found")
        if (m.status in listOf("DELIVERED", "ACKNOWLEDGED", "CANCELLED")) {
            return JSONObject().put("ok", false).put("error", "not_editable").put("status", m.status)
        }
        if (!content.isNullOrBlank()) {
            m.content = content.trim().take(300)
        }
        touchMessage(m)
        return JSONObject().put("ok", true).put("message", m.toJson())
    }

    fun cancelMessage(id: String, bySender: SpeakerId): JSONObject {
        val m = getMessage(id) ?: return JSONObject().put("ok", false).put("error", "message_not_found")
        if (m.senderId != bySender && bySender == SpeakerId.UNKNOWN) {
            return JSONObject().put("ok", false).put("error", "unknown_sender")
        }
        if (m.status in listOf("DELIVERED", "ACKNOWLEDGED")) {
            return JSONObject().put("ok", false).put("error", "already_delivered")
        }
        m.status = "CANCELLED"
        touchMessage(m)
        receipt(m.id, "CANCELLED", "by=${bySender.id}")
        Log.i(TAG, "HMSG_CANCEL id=${m.id} by=${bySender.id}")
        return JSONObject().put("ok", true).put("message", m.toJson())
    }

    /** 查询投递状态（"我让她说的事情说了吗"）。 */
    fun getStatus(id: String): JSONObject {
        val m = getMessage(id) ?: return JSONObject().put("ok", false).put("error", "message_not_found")
        val receipts = JSONArray()
        db.rawQuery("SELECT event,detail,created_at FROM household_receipts WHERE message_id=? ORDER BY created_at", arrayOf(id)).use { c ->
            while (c.moveToNext()) {
                receipts.put(JSONObject().put("event", c.getString(0)).put("detail", c.getString(1)).put("at", c.getLong(2)))
            }
        }
        return JSONObject().put("ok", true).put("message", m.toJson()).put("receipts", receipts)
    }

    /** 接收人确认收到（"知道了/收到"）。 */
    fun acknowledge(speaker: SpeakerId): JSONObject {
        if (speaker == SpeakerId.UNKNOWN) return JSONObject().put("ok", false).put("error", "unknown_speaker")
        val m = getActiveMessages(limit = 30).firstOrNull {
            it.recipientId == speaker && (it.status == "DELIVERED" || it.status == "DELIVERING")
        } ?: return JSONObject().put("ok", false).put("error", "nothing_to_ack")
        m.status = "ACKNOWLEDGED"
        m.ackedAt = System.currentTimeMillis()
        touchMessage(m)
        receipt(m.id, "ACKNOWLEDGED", "by=${speaker.id}")
        Log.i(TAG, "HMSG_ACK id=${m.id} by=${speaker.id}")
        return JSONObject().put("ok", true).put("message", m.toJson())
    }

    // ---------------- 投递 ----------------

    /** 检查该成员作为接收人的到期留言并尝试投递（后台线程）。 */
    private fun checkDueFor(speaker: SpeakerId) {
        try {
            val now = System.currentTimeMillis()
            // 过期扫描
            for (m in getActiveMessages(limit = 60)) {
                if (m.expiresAt in 1..now) {
                    m.status = "EXPIRED"
                    touchMessage(m)
                    receipt(m.id, "EXPIRED", "")
                    Log.i(TAG, "HMSG_EXPIRE id=${m.id}")
                } else if (m.status == "WAITING_TIME" && m.deliverAfter in 1..now) {
                    m.status = "READY"
                    touchMessage(m)
                }
            }
            val due = getActiveMessages(limit = 30).filter { it.recipientId == speaker && it.status == "READY" }
                .filter { timeWindowOk(it, now) }
                .sortedWith(compareByDescending<HouseholdMessage> { it.priority }.thenBy { it.createdAt })
            Log.i(TAG, "HMSG_CHECKDUE speaker=${speaker.id} due=${due.size} delegate=${delegate != null}")
            if (due.isEmpty()) return
            deliverBatch(speaker, due)
        } catch (e: Exception) {
            Log.w(TAG, "HMSG_CHECKDUE_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun deliverBatch(speaker: SpeakerId, due: List<HouseholdMessage>) {
        val d = delegate ?: run {
            Log.i(TAG, "HMSG_NO_DELEGATE due=${due.size}")
            return
        }
        // 投递文本：多条合并一次说
        val sb = StringBuilder()
        val ids = ArrayList<String>()
        for (m in due.take(3)) {
            val sender = store.members().firstOrNull { it.speakerId == m.senderId }
            val senderName = sender?.nickname?.ifBlank { sender?.name }?.ifBlank { "家人" } ?: "家人"
            sb.append("${senderName}让我转告你：${m.content}。")
            ids.add(m.id)
        }
        val text = sb.toString()
        if (mContainsPrivate(due.take(3))) {
            // 私密留言：先征询，不直接转述
            val first = due.first { it.privacy == "PRIVATE" }
            pendingPrivate[speaker.id] = first.id
            val sender = store.members().firstOrNull { it.speakerId == first.senderId }
            val senderName = sender?.nickname?.ifBlank { sender?.name }?.ifBlank { "家人" } ?: "家人"
            val ask = "$senderName 有一条私密留言给你，要现在听吗？"
            val ok = if (canInjectNow()) d.deliverInSession(ask, listOf()) else d.deliverIdle(ask, listOf())
            Log.i(TAG, "HMSG_PRIVATE_ASK id=${first.id} ok=$ok")
            return
        }
        for (id in ids) {
            val m = getMessage(id) ?: continue
            m.status = "DELIVERING"
            touchMessage(m)
        }
        deliveringIds.addAll(ids)
        val inject = canInjectNow()
        val started = if (inject) d.deliverInSession(text, ids) else d.deliverIdle(text, ids)
        if (!started) {
            // 投递未开始：回退 READY 等待下次机会，attempts 计数防无限重试
            for (id in ids) {
                val m = getMessage(id) ?: continue
                m.status = "READY"
                m.attempts += 1
                m.lastError = "delivery_not_started"
                touchMessage(m)
            }
            deliveringIds.removeAll(ids.toSet())
            Log.w(TAG, "HMSG_DELIVERY_DEFERRED ids=$ids inject=$inject")
        } else {
            Log.i(TAG, "HMSG_DELIVERY_STARTED ids=$ids mode=${if (inject) "session" else "idle"} text=${text.take(40)}")
        }
    }

    private fun mContainsPrivate(ms: List<HouseholdMessage>) = ms.any { it.privacy == "PRIVATE" }

    private fun timeWindowOk(m: HouseholdMessage, now: Long): Boolean {
        if (m.deliverAfter > 0 && now < m.deliverAfter) return false
        if (m.windowStart > 0 && m.windowEnd > m.windowStart && (now < m.windowStart || now > m.windowEnd)) return false
        return true
    }

    private fun canInjectNow(): Boolean {
        val v = com.deskpet.eyes.EngineHolder.voice ?: return false
        return v.isActive && (v.state == com.deskpet.eyes.voice.VoiceSession.State.FOLLOW_UP ||
            v.state == com.deskpet.eyes.voice.VoiceSession.State.LISTENING)
    }

    /** 播放完成回执（由 delegate 在回答完成/播报结束时调用；打断则传 interrupted=true）。
     *  [explicitIds] 非空时只处理这些留言（测试/定向回执），绝不无差别批量标记成功。 */
    fun onDeliveryPlaybackDone(interrupted: Boolean, explicitIds: List<String>? = null) {
        val ids = if (explicitIds != null) {
            synchronized(deliveringIds) { deliveringIds.removeAll(explicitIds.toSet()) }
            ArrayList(explicitIds)
        } else {
            synchronized(deliveringIds) { ArrayList<String>(deliveringIds).also { deliveringIds.clear() } }
        }
        if (ids.isEmpty()) return
        for (id in ids) {
            val m = getMessage(id) ?: continue
            if (interrupted) {
                m.status = "READY"
                m.attempts += 1
                m.lastError = "interrupted"
            } else {
                m.status = "DELIVERED"
                m.deliveredAt = System.currentTimeMillis()
                receipt(m.id, "DELIVERED", "")
            }
            touchMessage(m)
        }
        Log.i(TAG, "HMSG_DELIVERY_DONE interrupted=$interrupted count=${ids.size}")
    }

    /** 测试/调试入口：按生产状态机开始投递（READY→DELIVERING），不做直接改库的旁路。 */
    fun debugBeginDelivery(id: String): JSONObject {
        val m = getMessage(id) ?: return JSONObject().put("ok", false).put("error", "message_not_found")
        if (m.status in listOf("DELIVERED", "ACKNOWLEDGED", "CANCELLED", "EXPIRED")) {
            return JSONObject().put("ok", false).put("error", "not_deliverable").put("status", m.status)
        }
        m.status = "DELIVERING"
        m.attempts += 1
        touchMessage(m)
        synchronized(deliveringIds) { deliveringIds.add(id) }
        receipt(id, "DELIVERING_STARTED", "debug")
        Log.i(TAG, "HMSG_DELIVERY_STARTED id=$id mode=debug")
        return JSONObject().put("ok", true).put("message", m.toJson())
            .put("state", JSONObject(statsJson()))
    }

    /** 应用启动/恢复：DELIVERING 卡住的消息回 READY（可重试），防止漏投。 */
    private fun recoverStuck() {
        try {
            val now = System.currentTimeMillis()
            db.update(
                "household_messages",
                ContentValues().apply {
                    put("status", "READY")
                    put("last_error", "recovered_on_restart")
                    put("updated_at", now)
                },
                "status='DELIVERING'", null,
            )
            Log.i(TAG, "HMSG_RECOVER done")
        } catch (e: Exception) {
            Log.w(TAG, "HMSG_RECOVER_FAIL ${e.javaClass.simpleName}")
        }
    }

    /** 有待投递留言时的系统提示词后缀（会话建立时注入，让模型知道家庭名单与留言状态）。 */
    fun promptSuffix(): String {
        val roster = store.rosterText(currentSpeaker)
        val pending = getActiveMessages(limit = 5).filter { it.status == "READY" }
        val sb = StringBuilder("\n\n【家庭成员】\n$roster\n")
        sb.append("当前说话人：${currentSpeaker.id}（由本地声纹识别，发言时保持一致）。\n")
        sb.append("涉及传话、留言、转告用 leave_message/reply_message/list_messages/cancel_message 等家庭留言工具；")
        sb.append("发送人用当前说话人，不要凭内容猜测；接收人按花名册解析姓名/昵称/称呼/代词（“他/她/对方”指另一位成员）。\n")
        if (pending.isNotEmpty()) {
            sb.append("已有 ${pending.size} 条待转达留言（系统会在合适时机自动转告，不要重复追问）：")
            for (m in pending.take(3)) sb.append("\n- 给${m.recipientId.id}：${m.content.take(24)}")
            sb.append('\n')
        }
        return sb.toString()
    }

    // ---------------- 存储 ----------------

    private fun insert(m: HouseholdMessage) {
        db.insert("household_messages", null, ContentValues().apply {
            put("id", m.id)
            put("sender_id", m.senderId.id)
            put("recipient_id", m.recipientId.id)
            put("content", m.content)
            put("privacy", m.privacy)
            put("priority", m.priority)
            put("status", m.status)
            put("deliver_after", m.deliverAfter)
            put("window_start", m.windowStart)
            put("window_end", m.windowEnd)
            put("expires_at", m.expiresAt)
            put("related_id", m.relatedId)
            put("attempts", m.attempts)
            put("last_error", m.lastError)
            put("device_id", m.deviceId)
            put("version", m.version)
            put("created_at", m.createdAt)
            put("updated_at", m.updatedAt)
        })
    }

    private fun touchMessage(m: HouseholdMessage) {
        m.updatedAt = System.currentTimeMillis()
        db.update("household_messages", ContentValues().apply {
            put("content", m.content)
            put("status", m.status)
            put("attempts", m.attempts)
            put("last_error", m.lastError)
            put("delivered_at", m.deliveredAt.takeIf { it > 0 })
            put("acked_at", m.ackedAt.takeIf { it > 0 })
            put("version", m.version + 1)
            put("updated_at", m.updatedAt)
        }, "id=?", arrayOf(m.id))
    }

    private fun receipt(messageId: String, event: String, detail: String) {
        try {
            db.insert("household_receipts", null, ContentValues().apply {
                put("id", Ids.newId())
                put("message_id", messageId)
                put("event", event)
                put("detail", detail.take(120))
                put("created_at", System.currentTimeMillis())
            })
        } catch (e: Exception) {
            Log.w(TAG, "HRECEIPT_FAIL ${e.javaClass.simpleName}")
        }
    }

    fun getMessage(id: String): HouseholdMessage? = try {
        db.rawQuery(
            "SELECT id,sender_id,recipient_id,content,privacy,priority,status,deliver_after,window_start,window_end," +
                "expires_at,related_id,attempts,last_error,delivered_at,acked_at,device_id,version,created_at,updated_at " +
                "FROM household_messages WHERE id=? AND deleted_at IS NULL",
            arrayOf(id),
        ).use { c -> if (c.moveToFirst()) rowTo(c) else null }
    } catch (e: Exception) {
        Log.w(TAG, "HMSG_GET_FAIL ${e.javaClass.simpleName}")
        null
    }

    private fun getActiveMessages(limit: Int): List<HouseholdMessage> = try {
        val out = ArrayList<HouseholdMessage>()
        db.rawQuery(
            "SELECT id,sender_id,recipient_id,content,privacy,priority,status,deliver_after,window_start,window_end," +
                "expires_at,related_id,attempts,last_error,delivered_at,acked_at,device_id,version,created_at,updated_at " +
                "FROM household_messages WHERE deleted_at IS NULL ORDER BY updated_at DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) rowTo(c)?.let { out.add(it) }
        }
        out
    } catch (e: Exception) {
        Log.w(TAG, "HMSG_LIST_FAIL ${e.javaClass.simpleName}")
        emptyList()
    }

    private fun rowTo(c: android.database.Cursor): HouseholdMessage? = try {
        HouseholdMessage(
            id = c.getString(0),
            senderId = SpeakerId.from(c.getString(1)),
            recipientId = SpeakerId.from(c.getString(2)),
            content = c.getString(3) ?: "",
            privacy = c.getString(4) ?: "NORMAL",
            priority = c.getInt(5),
            status = c.getString(6) ?: "PENDING",
            deliverAfter = c.getLong(7),
            windowStart = c.getLong(8),
            windowEnd = c.getLong(9),
            expiresAt = c.getLong(10),
            relatedId = c.getString(11) ?: "",
            attempts = c.getInt(12),
            lastError = c.getString(13) ?: "",
            deliveredAt = c.getLong(14),
            ackedAt = c.getLong(15),
            deviceId = c.getString(16) ?: "",
            version = c.getInt(17),
            createdAt = c.getLong(18),
            updatedAt = c.getLong(19),
        )
    } catch (e: Exception) {
        null
    }

    fun statsJson(): String {
        val now = System.currentTimeMillis()
        val counts = JSONObject()
        val active = getActiveMessages(limit = 100)
        for (s in HouseholdMessage.STATUSES) counts.put(s, active.count { it.status == s })
        return JSONObject()
            .put("current_speaker", currentSpeaker.id)
            .put("current_speaker_age_sec", if (currentSpeakerAt > 0) (now - currentSpeakerAt) / 1000 else -1)
            .put("counts", counts)
            .put("pending_private", org.json.JSONObject(pendingPrivate as Map<*, *>))
            .put("delivering", JSONArray(synchronized(deliveringIds) { ArrayList(deliveringIds) }))
            .put("delegate_bound", delegate != null)
            .toString()
    }

    companion object {
        private const val TAG = "DeskPetVoice"

        @Volatile private var instance: HouseholdManager? = null
        fun get(ctx: Context): HouseholdManager =
            instance ?: synchronized(this) {
                instance ?: HouseholdManager(ctx).also { instance = it }
            }
    }
}
