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

    /**
     * 仅调试构建使用的“投递接收器”：让 READY→DELIVERING→DELIVERED 走完整生产状态机，
     * 但不出声（自动产生播放完成回执）。用于 WSA/真机自动化测试，不代表真实音频验收。
     */
    @Volatile private var debugSink: DeliveryDelegate? = null

    fun installDebugSink(autoDoneMs: Long = 400L) {
        debugSink = object : DeliveryDelegate {
            override fun deliverInSession(text: String, messageIds: List<String>): Boolean {
                scheduleSinkDone(messageIds, autoDoneMs)
                return true
            }

            override fun deliverIdle(text: String, messageIds: List<String>): Boolean {
                scheduleSinkDone(messageIds, autoDoneMs)
                return true
            }
        }
        Log.i(TAG, "HMSG_DEBUG_SINK on autoDoneMs=$autoDoneMs")
    }

    fun removeDebugSink() {
        debugSink = null
        Log.i(TAG, "HMSG_DEBUG_SINK off")
    }

    private fun scheduleSinkDone(ids: List<String>, delayMs: Long) {
        worker.execute {
            try {
                Thread.sleep(delayMs)
            } catch (_: InterruptedException) {
            }
            onDeliveryPlaybackDone(false, ids)
        }
    }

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

    /**
     * 每轮识别完成后调用（main 线程）：更新当前说话人并触发到期检查。
     *
     * P5.2.1 修复1：UNKNOWN 也必须覆盖当前身份。此前只在识别成功时更新，
     * 未知声音（电视/访客/短语音）会沿用上一位说话人的身份，
     * 从而继承留言权限和私人记忆。现在 UNKNOWN 立即让身份失效，工具层直接拒绝。
     */
    fun onSpeakerTurn(turn: SpeakerTurn) {
        val changed = turn.speakerId != currentSpeaker
        currentSpeaker = turn.speakerId
        currentSpeakerAt = turn.stoppedAtWall
        if (changed) speakerChangedAt = turn.stoppedAtWall
        if (turn.speakerId != SpeakerId.UNKNOWN) {
            worker.execute { checkDueFor(turn.speakerId) }
        } else {
            // 身份失效：放弃尚未确认的私密留言征询，避免被下一段未知语音错误确认
            pendingPrivate.clear()
        }
    }

    /**
     * 当前身份的“新鲜度”校验：超过 [maxAgeMs] 未更新则视为未知。
     * 防止长时间静默后仍用旧身份执行留言/记忆等敏感操作。
     */
    fun identityFresh(maxAgeMs: Long = DEFAULT_IDENTITY_TTL_MS): SpeakerId {
        val now = System.currentTimeMillis()
        if (currentSpeaker == SpeakerId.UNKNOWN) return SpeakerId.UNKNOWN
        if (currentSpeakerAt <= 0 || now - currentSpeakerAt > maxAgeMs) return SpeakerId.UNKNOWN
        return currentSpeaker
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
        repeatMs: Long = 0L,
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
            repeatMs = repeatMs.coerceIn(0L, 30L * 24 * 3600_000L),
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

    /** 回复留言：自动建立反向留言并关联原留言。只允许原留言的接收人回复。 */
    fun replyMessage(originalId: String, sender: SpeakerId, content: String): JSONObject {
        val origin = getMessage(originalId) ?: return JSONObject().put("ok", false).put("error", "message_not_found")
        if (sender == SpeakerId.UNKNOWN) {
            return JSONObject().put("ok", false).put("error", "unknown_sender")
                .put("message", "无法确认你的身份，请先完成声纹注册")
        }
        if (origin.recipientId != sender) {
            return JSONObject().put("ok", false).put("error", "not_recipient")
                .put("message", "这条留言不是发给你的，不能回复")
        }
        if (origin.status in listOf("CANCELLED", "EXPIRED")) {
            return JSONObject().put("ok", false).put("error", "message_inactive").put("status", origin.status)
        }
        return createMessage(
            sender = sender, recipient = origin.senderId, content = content, relatedId = originalId,
        )
    }

    /**
     * 留言列表：默认只返回与当前身份相关的条目（发出/收到）。
     * P5.2.1 修复7：身份未知时返回空列表，避免通过 all 读取他人私人留言。
     */
    fun listMessages(scope: String = "all", status: String = "", limit: Int = 10, byUser: SpeakerId = currentSpeaker): JSONArray {
        val arr = JSONArray()
        if (byUser == SpeakerId.UNKNOWN) return arr
        val items = ArrayList(getActiveMessages(limit = 60))
        when (scope) {
            "sent" -> items.removeAll { it.senderId != byUser }
            "received" -> items.removeAll { it.recipientId != byUser }
            else -> items.removeAll { it.senderId != byUser && it.recipientId != byUser }
        }
        if (status.isNotBlank()) items.removeAll { it.status != status }
        for (m in items.sortedByDescending { it.updatedAt }.take(limit.coerceIn(1, 30))) arr.put(m.toJson())
        return arr
    }

    /** 本机家庭留言管理界面：返回最近留言（设备所有者可见，不受当前说话人限制）。 */
    fun allMessagesForUi(limit: Int = 30): JSONArray {
        val arr = JSONArray()
        for (m in getActiveMessages(limit = limit.coerceIn(1, 60)).sortedByDescending { it.updatedAt }) {
            arr.put(m.toJson())
        }
        return arr
    }

    /** 修改留言：仅发送人、且尚未投递时可改。 */
    fun updateMessage(id: String, content: String?, byUser: SpeakerId = currentSpeaker): JSONObject {
        val m = getMessage(id) ?: return JSONObject().put("ok", false).put("error", "message_not_found")
        if (byUser == SpeakerId.UNKNOWN) return JSONObject().put("ok", false).put("error", "unknown_sender")
        if (m.senderId != byUser) {
            return JSONObject().put("ok", false).put("error", "not_owner").put("message", "只有留言人本人可以修改")
        }
        if (m.status in listOf("DELIVERED", "ACKNOWLEDGED", "CANCELLED", "EXPIRED")) {
            return JSONObject().put("ok", false).put("error", "not_editable").put("status", m.status)
        }
        if (!content.isNullOrBlank()) {
            m.content = content.trim().take(300)
        }
        touchMessage(m)
        receipt(m.id, "UPDATED", "by=${byUser.id}")
        return JSONObject().put("ok", true).put("message", m.toJson())
    }

    /** 撤回留言：仅发送人本人。 */
    fun cancelMessage(id: String, bySender: SpeakerId): JSONObject {
        val m = getMessage(id) ?: return JSONObject().put("ok", false).put("error", "message_not_found")
        if (bySender == SpeakerId.UNKNOWN) return JSONObject().put("ok", false).put("error", "unknown_sender")
        if (m.senderId != bySender) {
            return JSONObject().put("ok", false).put("error", "not_owner").put("message", "只有留言人本人可以撤回")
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

    /** 查询投递状态：仅发送人/接收人本人可查。 */
    fun getStatus(id: String, byUser: SpeakerId = currentSpeaker): JSONObject {
        val m = getMessage(id) ?: return JSONObject().put("ok", false).put("error", "message_not_found")
        if (byUser == SpeakerId.UNKNOWN || (m.senderId != byUser && m.recipientId != byUser)) {
            return JSONObject().put("ok", false).put("error", "not_authorized")
        }
        val receipts = JSONArray()
        db.rawQuery("SELECT event,detail,created_at FROM household_receipts WHERE message_id=? ORDER BY created_at", arrayOf(id)).use { c ->
            while (c.moveToNext()) {
                receipts.put(JSONObject().put("event", c.getString(0)).put("detail", c.getString(1)).put("at", c.getLong(2)))
            }
        }
        return JSONObject().put("ok", true).put("message", m.toJson()).put("receipts", receipts)
    }

    /** 接收人确认收到（"知道了/收到"）。仅已真实播放完成（DELIVERED）的留言可确认。 */
    fun acknowledge(speaker: SpeakerId): JSONObject {
        if (speaker == SpeakerId.UNKNOWN) return JSONObject().put("ok", false).put("error", "unknown_speaker")
        val m = getActiveMessages(limit = 30).firstOrNull {
            it.recipientId == speaker && it.status == "DELIVERED"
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
        // 调试接收器优先：自动化测试不触发真实 TTS/云端注入，但仍走完整状态机
        val d = debugSink ?: delegate ?: run {
            Log.i(TAG, "HMSG_NO_DELEGATE due=${due.size}")
            return
        }
        if (speaker == SpeakerId.UNKNOWN) return
        // P5.2.1 修复3/9：投递前逐条复核身份、状态、时间窗与过期，防止排队期间条件已变化
        val now = System.currentTimeMillis()
        val valid = due.filter { m ->
            m.recipientId == speaker && m.status == "READY" &&
                timeWindowOk(m, now) && !(m.expiresAt in 1..now)
        }
        if (valid.isEmpty()) return
        val batch = valid.take(3)

        // 私密留言：先征询，不直接转述
        if (mContainsPrivate(batch)) {
            val first = batch.first { it.privacy == "PRIVATE" }
            pendingPrivate[speaker.id] = first.id
            val senderName = memberName(first.senderId)
            val ask = "$senderName 有一条私密留言给你，要现在听吗？"
            val ok = if (canInjectNow()) d.deliverInSession(ask, listOf()) else d.deliverIdle(ask, listOf())
            Log.i(TAG, "HMSG_PRIVATE_ASK id=${first.id} ok=$ok")
            return
        }

        // 投递文本：多条合并一次说
        val sb = StringBuilder()
        val ids = ArrayList<String>()
        for (m in batch) {
            sb.append("${memberName(m.senderId)}让我转告你：${m.content}。")
            ids.add(m.id)
        }
        val text = sb.toString()

        for (id in ids) {
            val m = getMessage(id) ?: continue
            m.status = "DELIVERING"
            touchMessage(m)
        }
        synchronized(deliveringIds) { deliveringIds.addAll(ids) }
        receipt(ids.first(), "DELIVERING_STARTED", "mode=${if (canInjectNow()) "session" else "idle"}")
        val inject = canInjectNow()
        val started = if (inject) d.deliverInSession(text, ids) else d.deliverIdle(text, ids)
        if (!started) {
            // 投递未开始：回退 READY，等下一个交流窗口由 onConversationWindow 重试
            for (id in ids) {
                val m = getMessage(id) ?: continue
                m.status = "READY"
                m.attempts += 1
                m.lastError = "delivery_not_started"
                touchMessage(m)
            }
            synchronized(deliveringIds) { deliveringIds.removeAll(ids.toSet()) }
            Log.w(TAG, "HMSG_DELIVERY_DEFERRED ids=$ids inject=$inject attempts_limit=$DELIVERY_MAX_ATTEMPTS")
        } else {
            // 修复7：日志不输出留言正文，只记录条数与长度
            Log.i(TAG, "HMSG_DELIVERY_STARTED count=${ids.size} chars=${text.length} mode=${if (inject) "session" else "idle"}")
        }
    }

    private fun memberName(id: SpeakerId): String {
        val m = store.members().firstOrNull { it.speakerId == id }
        return m?.nickname?.ifBlank { m.name }?.ifBlank { "家人" } ?: "家人"
    }

    /**
     * 交流窗口打开（一句话回答真实播放完成/进入连续交流）时调用：
     * 重试此前因时机不合适而暂缓的留言。投递前重新校验当前身份与时间条件。
     */
    fun onConversationWindow() {
        worker.execute {
            val spk = identityFresh()
            if (spk == SpeakerId.UNKNOWN) return@execute
            try {
                checkDueFor(spk)
            } catch (e: Exception) {
                Log.w(TAG, "HMSG_WINDOW_FAIL ${e.javaClass.simpleName}")
            }
        }
    }

    /** 是否有等待中的可投递留言（供空闲播报/会话窗口判断，不含 DELIVERING）。 */
    fun hasReadyFor(speaker: SpeakerId): Boolean =
        speaker != SpeakerId.UNKNOWN && getActiveMessages(limit = 60).any {
            it.recipientId == speaker && it.status == "READY" && it.attempts < DELIVERY_MAX_ATTEMPTS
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

    /** 播放完成回执（由 delegate 在「音频真实播放完成」时调用；打断/失败传 interrupted=true）。
     *  [explicitIds] 非空时只处理这些留言；为空时不处理任何条目，绝不无差别批量标记成功。 */
    fun onDeliveryPlaybackDone(interrupted: Boolean, explicitIds: List<String>? = null) {
        if (explicitIds.isNullOrEmpty()) {
            Log.w(TAG, "HMSG_DELIVERY_DONE_IGNORED reason=no_explicit_ids")
            return
        }
        synchronized(deliveringIds) { deliveringIds.removeAll(explicitIds.toSet()) }
        var delivered = 0
        var failed = 0
        for (id in explicitIds) {
            val m = getMessage(id) ?: continue
            if (m.status != "DELIVERING") continue
            if (interrupted) {
                m.status = "READY"
                m.attempts += 1
                m.lastError = "interrupted"
                failed++
                receipt(m.id, "FAILED", "interrupted")
            } else {
                m.status = "DELIVERED"
                m.deliveredAt = System.currentTimeMillis()
                delivered++
                receipt(m.id, "DELIVERED", "playback_completed")
                scheduleNextRepeat(m)
            }
            touchMessage(m)
        }
        Log.i(TAG, "HMSG_DELIVERY_DONE interrupted=$interrupted delivered=$delivered failed=$failed")
    }

    /** 周期留言：真实播放完成后生成下一次待投递条目（只保留一条，避免堆积）。 */
    private fun scheduleNextRepeat(m: HouseholdMessage) {
        if (m.repeatMs <= 0) return
        val now = System.currentTimeMillis()
        val base = if (m.deliverAfter > 0) maxOf(m.deliverAfter, m.deliveredAt) else m.deliveredAt
        var next = base + m.repeatMs
        while (next <= now) next += m.repeatMs
        val clone = HouseholdMessage(
            id = Ids.newId(), senderId = m.senderId, recipientId = m.recipientId, content = m.content,
            privacy = m.privacy, priority = m.priority,
            status = if (next > now) "WAITING_TIME" else "READY",
            deliverAfter = next,
            windowStart = if (m.windowStart > 0) m.windowStart + m.repeatMs else 0L,
            windowEnd = if (m.windowEnd > 0) m.windowEnd + m.repeatMs else 0L,
            expiresAt = if (m.expiresAt > 0) m.expiresAt + m.repeatMs else 0L,
            relatedId = m.id, attempts = 0, lastError = "", deliveredAt = 0, ackedAt = 0,
            deviceId = m.deviceId, version = 1, createdAt = now, updatedAt = now, repeatMs = m.repeatMs,
        )
        insert(clone)
        receipt(clone.id, "CREATED", "repeat_of=${m.id} next_at=$next")
        Log.i(TAG, "HMSG_REPEAT_NEXT id=${clone.id} next_at=$next")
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

    /** 有待投递留言时的系统提示词后缀（会话建立时注入，让模型知道家庭名单与留言状态）。
     *  注意：只注入数量，不注入留言正文，避免把他人私人留言带进当前说话人的上下文。 */
    fun promptSuffix(): String {
        val roster = store.rosterText(identityFresh())
        val unknown = identityFresh() == SpeakerId.UNKNOWN
        val pending = if (unknown) emptyList() else getActiveMessages(limit = 10).filter {
            it.status == "READY" && (it.senderId == currentSpeaker || it.recipientId == currentSpeaker)
        }
        val sb = StringBuilder("\n\n【家庭成员】\n$roster\n")
        if (unknown) {
            sb.append("当前说话人身份未确认：不要调用家庭留言、私人记忆等需要身份的工具，也不要假设是谁在说话。\n")
            return sb.toString()
        }
        sb.append("当前说话人：${currentSpeaker.id}（由本地声纹识别，发言时保持一致）。\n")
        sb.append("涉及传话、留言、转告用 leave_message/reply_message/list_messages/cancel_message 等家庭留言工具；")
        sb.append("发送人用当前说话人，不要凭内容猜测；接收人按花名册解析姓名/昵称/称呼/代词（“他/她/对方”指另一位成员）。\n")
        if (pending.isNotEmpty()) {
            sb.append("已有 ${pending.size} 条待转达留言（系统会在合适时机自动转告，不要重复追问，也不要猜测内容）。\n")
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
            put("repeat_ms", m.repeatMs)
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
            "SELECT $MSG_COLS FROM household_messages WHERE id=? AND deleted_at IS NULL",
            arrayOf(id),
        ).use { c -> if (c.moveToFirst()) rowTo(c) else null }
    } catch (e: Exception) {
        Log.w(TAG, "HMSG_GET_FAIL ${e.javaClass.simpleName}")
        null
    }

    private fun getActiveMessages(limit: Int): List<HouseholdMessage> = try {
        val out = ArrayList<HouseholdMessage>()
        db.rawQuery(
            "SELECT $MSG_COLS FROM household_messages WHERE deleted_at IS NULL ORDER BY updated_at DESC LIMIT ?",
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
            repeatMs = if (c.columnCount > 20) c.getLong(20) else 0L,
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
        /** 身份有效期：超过 10 分钟未更新则视为 UNKNOWN（防止旧身份长期有效）。 */
        const val DEFAULT_IDENTITY_TTL_MS = 10 * 60_000L
        /** 单条留言最多尝试投递次数（超过后等接收人下次主动说话再试，不无限重试）。 */
        const val DELIVERY_MAX_ATTEMPTS = 8
        private const val MSG_COLS =
            "id,sender_id,recipient_id,content,privacy,priority,status,deliver_after,window_start,window_end," +
                "expires_at,related_id,attempts,last_error,delivered_at,acked_at,device_id,version,created_at,updated_at,repeat_ms"

        @Volatile private var instance: HouseholdManager? = null
        fun get(ctx: Context): HouseholdManager =
            instance ?: synchronized(this) {
                instance ?: HouseholdManager(ctx).also { instance = it }
            }
    }
}
