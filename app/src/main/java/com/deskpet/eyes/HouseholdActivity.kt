package com.deskpet.eyes

import android.app.Activity
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.deskpet.eyes.core.household.HouseholdManager
import com.deskpet.eyes.core.household.SpeakerEngine
import com.deskpet.eyes.core.household.SpeakerId
import com.deskpet.eyes.core.household.SpeakerProfileStore

/**
 * P5.0 家庭成员管理：姓名/昵称/相互称呼、声纹注册（3~5 段自然语音）、
 * 重新录入、删除、测试识别、识别统计。
 *
 * 隐私约束：本人知情注册；本地提取声纹特征后加密保存；录音不落盘，提取完立即丢弃。
 */
class HouseholdActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var engine: SpeakerEngine
    private lateinit var store: SpeakerProfileStore
    private lateinit var statusText: TextView
    private lateinit var messageBox: LinearLayout
    private var debugText: TextView? = null
    private val nameInputs = HashMap<SpeakerId, EditText>()
    private val nickInputs = HashMap<SpeakerId, EditText>()
    private val callInputs = HashMap<SpeakerId, EditText>()
    @Volatile private var capturing = false

    /** P5.2.1 修复10：声纹实时调试面板（仅 Debug 构建，正常使用隐藏）。 */
    private val debugTick = object : Runnable {
        override fun run() {
            refreshSpeakerPanel()
            main.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = HouseholdManager.get(this).let {
            // 引擎随 VoiceSession 生命周期；此处独立实例仅用于注册/测试也可以，但为共享模型缓存
            // 通过 VoiceSession 持有的单例访问
            com.deskpet.eyes.EngineHolder.voice?.speakerEngine() ?: SpeakerEngine(this)
        }
        store = SpeakerProfileStore.get(this)
        setContentView(buildUi())
        refreshStatus()
        refreshMessages()
    }

    override fun onResume() {
        super.onResume()
        if (BuildConfig.DEBUG) main.post(debugTick)
    }

    override fun onPause() {
        main.removeCallbacks(debugTick)
        super.onPause()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildUi(): android.view.View {
        val root = ScrollView(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        root.addView(box)

        val title = TextView(this).apply {
            text = "家庭成员"
            textSize = 20f
            setPadding(0, dp(8), 0, dp(12))
        }
        box.addView(title)

        box.addView(memberCard(SpeakerId.OWNER_MALE, "男主"))
        box.addView(memberCard(SpeakerId.OWNER_FEMALE, "女主"))

        val testBtn = button("测试识别（对着手机说一句话，约 4 秒）")
        testBtn.setOnClickListener { testIdentify() }
        box.addView(testBtn)

        statusText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(12), 0, 0)
        }
        box.addView(statusText)

        // ---- 家庭留言管理（P5.2.1 修复8）----
        val msgTitle = TextView(this).apply {
            text = "家庭留言"
            textSize = 18f
            setPadding(0, dp(20), 0, dp(6))
        }
        box.addView(msgTitle)
        val msgRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val refreshMsgs = button("刷新留言")
        refreshMsgs.setOnClickListener { refreshMessages() }
        msgRow.addView(refreshMsgs)
        box.addView(msgRow)
        messageBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(messageBox)

        // ---- 声纹实时调试面板（仅 Debug 构建）----
        if (BuildConfig.DEBUG) {
            val dbgTitle = TextView(this).apply {
                text = "声纹实时调试（仅调试版可见）"
                textSize = 18f
                setPadding(0, dp(20), 0, dp(6))
            }
            box.addView(dbgTitle)
            debugText = TextView(this).apply {
                textSize = 11f
                setTextColor(Color.rgb(30, 60, 90))
                setTextIsSelectable(true)
                text = "等待识别数据…"
            }
            box.addView(debugText)
        }

        val note = TextView(this).apply {
            text = "说明：注册请用 3 段以上不同语速的自然说话（每段约 5 秒）。声纹仅保存在本机并加密，不上传、不留录音。"
            textSize = 11f
            setTextColor(Color.GRAY)
            setPadding(0, dp(12), 0, 0)
        }
        box.addView(note)
        return root
    }

    private fun memberCard(sid: SpeakerId, label: String): android.view.View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            setBackgroundColor(Color.rgb(245, 245, 247))
        }
        val info = store.members().first { it.speakerId == sid }
        val head = TextView(this).apply {
            text = "$label（${sid.id}）" + if (info.registered) "  已注册 ${info.segments} 段" else "  未注册"
            textSize = 15f
        }
        card.addView(head)

        fun input(hint: String, value: String): EditText = EditText(this).apply {
            this.hint = hint
            setText(value)
            textSize = 13f
            isSingleLine = true
        }
        val name = input("姓名", info.name).also { nameInputs[sid] = it }
        val nick = input("昵称（朵朵怎么叫他/她）", info.nickname).also { nickInputs[sid] = it }
        val call = input("相互称呼（如 老公/老婆）", info.callName).also { callInputs[sid] = it }
        card.addView(name)
        card.addView(nick)
        card.addView(call)

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val save = button("保存资料")
        save.setOnClickListener {
            store.updateMember(sid, name.text.toString(), nick.text.toString(), call.text.toString())
            toast("已保存")
            refreshStatus()
        }
        val enroll = button("录声纹")
        enroll.setOnClickListener { enrollSegment(sid, enroll) }
        val clear = button("清除")
        clear.setOnClickListener {
            engine.clearEnrollment(sid)
            toast("已清除声纹")
            refreshStatus()
        }
        for (b in listOf(save, enroll, clear)) {
            b.layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(dp(2), dp(4), dp(2), dp(4)) }
            row.addView(b)
        }
        card.addView(row)
        return card
    }

    private fun button(text: String): Button = Button(this).apply {
        this.text = text
        textSize = 13f
    }

    // ---------------- 录音（独立 AudioRecord，不占用会话麦克风） ----------------

    private fun captureOnce(durationMs: Long, done: (ShortArray?) -> Unit) {
        if (capturing) {
            toast("正在录音，请稍候")
            done(null)
            return
        }
        capturing = true
        toast("开始录音，请说话…")
        Thread({
            var rec: AudioRecord? = null
            try {
                engine.ensureLoaded()
                val minBuf = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, 16000),
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    main.post { toast("麦克风不可用") }
                    main.post { done(null) }
                    return@Thread
                }
                rec.startRecording()
                val total = 16000 * durationMs / 1000
                val collected = ArrayList<ShortArray>()
                var got = 0
                val buf = ShortArray(1600)
                while (got < total) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) {
                        collected.add(buf.copyOf(n))
                        got += n
                    }
                }
                rec.stop()
                val pcm = ShortArray(got)
                var off = 0
                for (c in collected) {
                    System.arraycopy(c, 0, pcm, off, c.size)
                    off += c.size
                }
                main.post { done(pcm) }
            } catch (e: Exception) {
                Log.w("Household", "CAPTURE_FAIL ${e.javaClass.simpleName}")
                main.post { toast("录音失败：${e.javaClass.simpleName}") }
                main.post { done(null) }
            } finally {
                try { rec?.release() } catch (_: Exception) {}
                capturing = false
            }
        }, "household-rec").apply { isDaemon = true; start() }
    }

    private fun enrollSegment(sid: SpeakerId, btn: Button) {
        if (capturing) return
        btn.isEnabled = false
        captureOnce(5000) { pcm ->
            if (pcm == null) {
                btn.isEnabled = true
                return@captureOnce
            }
            Thread({
                val segs = engine.enroll(sid, pcm)
                main.post {
                    btn.isEnabled = true
                    if (segs >= 0) {
                        toast("注册成功，当前 $segs 段" + if (segs < 3) "（建议再录 ${3 - segs} 段）" else "")
                    } else {
                        toast("声纹提取失败，请重试")
                    }
                    refreshStatus()
                }
            }, "household-enroll").apply { isDaemon = true; start() }
        }
    }

    private fun testIdentify() {
        captureOnce(4000) { pcm ->
            if (pcm == null) return@captureOnce
            Thread({
                val r = engine.testIdentify(pcm)
                main.post {
                    val names = store.members()
                    val who = when (r.speakerId) {
                        SpeakerId.OWNER_MALE -> names.firstOrNull { it.speakerId == SpeakerId.OWNER_MALE }?.let { it.nickname.ifBlank { it.name }.ifBlank { "男主" } }
                        SpeakerId.OWNER_FEMALE -> names.firstOrNull { it.speakerId == SpeakerId.OWNER_FEMALE }?.let { it.nickname.ifBlank { it.name }.ifBlank { "女主" } }
                        else -> null
                    } ?: "无法确认"
                    statusText.text = "识别结果：$who（${r.decision}）\n相似度 ${"%.3f".format(r.similarity)}，次高 ${"%.3f".format(r.runnerUpSimilarity)}，推理 ${r.inferMs}ms"
                    refreshStatus()
                }
            }, "household-test").apply { isDaemon = true; start() }
        }
    }

    // ---------------- P5.2.1 留言管理 / 声纹调试面板 ----------------

    private fun memberLabel(id: String): String = when (id) {
        "owner_male" -> store.members().firstOrNull { it.speakerId == SpeakerId.OWNER_MALE }
            ?.let { it.nickname.ifBlank { it.name }.ifBlank { "男主" } } ?: "男主"
        "owner_female" -> store.members().firstOrNull { it.speakerId == SpeakerId.OWNER_FEMALE }
            ?.let { it.nickname.ifBlank { it.name }.ifBlank { "女主" } } ?: "女主"
        else -> "未确认"
    }

    private fun refreshMessages() {
        try {
            val hm = HouseholdManager.get(this)
            val actor = hm.identityFresh()
            messageBox.removeAllViews()
            val arr = hm.allMessagesForUi(30)
            if (arr.length() == 0) {
                messageBox.addView(TextView(this).apply {
                    text = "暂无留言"
                    textSize = 12f
                    setTextColor(Color.GRAY)
                })
                return
            }
            for (i in 0 until arr.length()) {
                val m = arr.getJSONObject(i)
                val id = m.optString("id")
                val status = m.optString("status")
                val sender = m.optString("sender")
                val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                val info = TextView(this).apply {
                    textSize = 12f
                    text = "${memberLabel(sender)} → ${memberLabel(m.optString("recipient"))}  [$status]" +
                        if (m.optInt("repeat_ms", 0) > 0) " 周期${m.optInt("repeat_ms") / 60000}分钟" else ""
                    setPadding(0, dp(6), 0, 0)
                }
                row.addView(info)
                val content = TextView(this).apply {
                    textSize = 12f
                    text = m.optString("content")
                    setTextColor(Color.DKGRAY)
                }
                row.addView(content)
                if (status !in listOf("DELIVERED", "ACKNOWLEDGED", "CANCELLED", "EXPIRED")) {
                    val cancel = button("撤回")
                    cancel.isEnabled = actor != SpeakerId.UNKNOWN && sender == actor.id
                    cancel.setOnClickListener {
                        val r = hm.cancelMessage(id, actor)
                        toast(if (r.optBoolean("ok")) "已撤回" else "撤回失败：${r.optString("error")}")
                        refreshMessages()
                    }
                    row.addView(cancel)
                }
                messageBox.addView(row)
            }
            if (actor == SpeakerId.UNKNOWN) {
                messageBox.addView(TextView(this).apply {
                    text = "提示：撤回/回复需要先确认身份（对着手机说一句话）"
                    textSize = 11f
                    setTextColor(Color.GRAY)
                })
            }
        } catch (e: Exception) {
            Log.w("Household", "MSG_LIST_FAIL ${e.javaClass.simpleName}")
        }
    }

    private fun refreshSpeakerPanel() {
        val t = debugText ?: return
        try {
            val v = EngineHolder.voice
            if (v == null) {
                t.text = "VoiceSession 未启动（先回到主界面）"
                return
            }
            val o = org.json.JSONObject(v.speakerStatsJson())
            val cur = o.optString("current_speaker", "unknown")
            val sb = StringBuilder()
            sb.append("当前说话人：").append(memberLabel(cur))
            sb.append("（turn=").append(o.optInt("current_turn_id")).append("）\n")
            val eng = o.optJSONObject("engine")
            if (eng != null) {
                sb.append("引擎：").append(if (eng.optBoolean("loaded")) "已加载" else "未加载")
                sb.append("  阈值 ").append(eng.optDouble("threshold", 0.0))
                sb.append("  分差 ").append(eng.optDouble("margin", 0.0)).append('\n')
            }
            val turns = o.optJSONArray("turns")
            sb.append("最近识别轮次（新→旧）：\n")
            if (turns == null || turns.length() == 0) {
                sb.append("  （暂无，先对手机说一句话）")
            } else {
                for (i in turns.length() - 1 downTo 0) {
                    val x = turns.getJSONObject(i)
                    sb.append("  #").append(x.optInt("turn_id"))
                        .append(' ').append(memberLabel(x.optString("speaker")))
                        .append("  sim=").append("%.3f".format(x.optDouble("similarity", 0.0)))
                        .append(" 次=").append("%.3f".format(x.optDouble("runner_up", 0.0)))
                        .append(" 分差=").append("%.3f".format(x.optDouble("margin", 0.0)))
                        .append(" 语音=").append(x.optLong("speech_ms")).append("ms")
                        .append(" 推理=").append(x.optLong("infer_ms")).append("ms")
                        .append(" 判定=").append(x.optString("decision")).append('\n')
                }
            }
            t.text = sb.toString().trimEnd()
        } catch (e: Exception) {
            t.text = "读取失败：${e.javaClass.simpleName}"
        }
    }

    private fun refreshStatus() {
        try {
            statusText.text = "识别引擎：${if (engine.isLoaded) "已加载（${engine.loadMs}ms）" else "未加载"}｜阈值 ${engine.threshold}｜分差 ${engine.margin}\n" +
                store.statsJson().toString(2)
        } catch (_: Exception) {
        }
    }

    private fun toast(msg: String) =
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).apply {
            setGravity(Gravity.CENTER, 0, dp(120))
            show()
        }
}
