package com.deskpet.eyes

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.deskpet.eyes.core.conversation.ConversationManager
import com.deskpet.eyes.core.data.SqliteRepositories
import com.deskpet.eyes.core.memory.MemoryManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * P3.4 本地管理界面（隐藏设置入口进入）：
 * 聊天历史 / 会话摘要 / 用户画像 / 长期记忆 / 搜索 / 编辑 / 删除 / 数据导出 /
 * 隐私与保留期限 / 禁止记忆模式 / 新建对话 / 使用费用统计。
 * 所有数据只在本机处理，导出文件不包含 API Key 与录音。
 */
class MemoryActivity : Activity() {

    private val repos by lazy { SqliteRepositories.get(this) }
    private val memory by lazy { MemoryManager(this) }
    private lateinit var content: LinearLayout
    private lateinit var searchField: EditText
    private var searchQuery: String = ""

    private val bg = Color.parseColor("#0B0F14")
    private val fg = Color.parseColor("#DDF1F6")
    private val accent = Color.parseColor("#63D3E8")
    private val dim = Color.parseColor("#7E96A0")
    private val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setBackgroundColor(bg)
        }
        root.addView(title("朵朵 · 记忆与历史"))
        root.addView(row(
            button("新建对话") { startNewConversation() },
            button("导出 JSON") { exportJson() },
            button("使用统计") { startActivity(android.content.Intent(this, UsageActivity::class.java)) },
        ))
        root.addView(row(
            button("刷新") { render() },
            button("整理记忆") { consolidateNow() },
            button("关闭") { finish() },
        ))

        val memoryOff = CheckBox(this).apply {
            text = "禁止记忆模式（不提取、不注入新记忆，已有记忆保留）"
            isChecked = !memory.isMemoryAllowed()
            setTextColor(fg)
            setOnCheckedChangeListener { _, checked -> memory.setMemoryAllowed(!checked) }
        }
        root.addView(memoryOff)

        val retentionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val retentionField = EditText(this).apply {
            hint = "保留天数（0=永久）"
            setText(memory.retentionDays().toString())
            inputType = InputType.TYPE_CLASS_NUMBER
            setTextColor(fg)
            setHintTextColor(dim)
            setBackgroundColor(Color.parseColor("#141C23"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        retentionRow.addView(retentionField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        retentionRow.addView(button("应用保留期限") {
            val days = retentionField.text.toString().toIntOrNull() ?: 0
            memory.setRetentionDays(days)
            memory.applyRetention()
            Toast.makeText(this, "保留期限：${if (days == 0) "永久" else "$days 天"}", Toast.LENGTH_SHORT).show()
            render()
        })
        root.addView(retentionRow)

        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        searchField = EditText(this).apply {
            hint = "搜索记忆（中文子串/关键词）"
            setTextColor(fg)
            setHintTextColor(dim)
            setBackgroundColor(Color.parseColor("#141C23"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        searchRow.addView(searchField, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchRow.addView(button("搜索") {
            searchQuery = searchField.text.toString().trim()
            render()
        })
        root.addView(searchRow)

        content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(content) }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        render()
    }

    private fun render() {
        content.removeAllViews()
        if (searchQuery.isNotEmpty()) {
            section("搜索结果：$searchQuery")
            val hits = repos.memories.search(searchQuery, limit = 30)
            if (hits.isEmpty()) content.addView(item("没有找到相关记忆", null))
            for (m in hits) content.addView(memoryRow(m.id, m.content, "重要度 ${m.importance} · ${m.type.name}"))
        }

        // P4.11 最近记忆变更（新增/修改/遗忘审计）
        section("最近记忆变更（P4.11）")
        try {
            val changes = MemoryManager(this).recentChanges()
            if (changes.isEmpty()) {
                content.addView(item("暂无变更记录（对话或手动整理后会出现）", null))
            } else {
                val sb = StringBuilder()
                val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                for (c in changes.take(12)) {
                    val op = when (c.optString("op")) {
                        "created" -> "新增"
                        "updated" -> "修改"
                        "revived" -> "恢复"
                        "forgotten" -> "遗忘"
                        "superseded" -> "覆盖"
                        else -> c.optString("op")
                    }
                    sb.append(fmt.format(java.util.Date(c.optLong("ts")))).append(" [").append(op).append("] ")
                        .append(c.optString("content").take(40)).append('\n')
                }
                content.addView(item(sb.toString().trim(), null))
            }
        } catch (e: Exception) {
            content.addView(item("变更记录读取失败：${e.javaClass.simpleName}", null))
        }

        section("用户画像")
        val profile = repos.profiles.all()
        if (profile.isEmpty()) content.addView(item("暂无画像信息（说「我叫…」「以后叫我…」即可建立）", null))
        for (f in profile) {
            val row = item("${f.key}：${f.value}", {
                repos.profiles.remove(f.key)
                render()
            })
            content.addView(row)
        }

        // P4.7 人格成长与情绪连续性
        section("人格与情绪（P4.7）")
        try {
            val pe = com.deskpet.eyes.core.persona.PersonaEngine.get(this)
            val pj = org.json.JSONObject(pe.json())
            content.addView(
                item(
                    "愉悦度 ${one(pj, "pleasure")}　活跃度 ${one(pj, "arousal")}　好奇度 ${one(pj, "curiosity")}　关切度 ${one(pj, "care")}\n" +
                        "熟悉度 ${one(pj, "familiarity")}　回答长度偏好 ${one(pj, "length_pref")}　幽默 ${one(pj, "humor")}\n" +
                        "当前表情基调：${pj.optString("emotion")}　称呼：${pj.optString("pet_name").ifBlank { "未设置" }}　交互 ${pj.optLong("interactions")} 次 · ${pj.optInt("days")} 天",
                    null,
                )
            )
            content.addView(button("重置人格成长与情绪状态") {
                pe.reset()
                Toast.makeText(this, "人格与情绪已重置", Toast.LENGTH_SHORT).show()
                render()
            })
        } catch (e: Exception) {
            content.addView(item("人格状态读取失败：${e.javaClass.simpleName}", null))
        }

        // P4.8 主动关怀
        section("主动关怀（P4.8）")
        try {
            val pj = org.json.JSONObject(com.deskpet.eyes.EngineHolder.proactive?.stateJson() ?: "{}")
            if (pj.length() == 0) {
                content.addView(item("主动关怀仅在眼睛主界面运行时可用（当前未初始化）", null))
            } else {
                content.addView(
                    item(
                        "运行中 ${pj.optBoolean("running")}　已启用 ${pj.optBoolean("enabled")}　免打扰 ${pj.optString("quiet")}\n" +
                            "今日已主动说话 ${pj.optInt("day_count")}/${pj.optInt("daily_max")}　最小间隔 ${pj.optInt("min_interval_min")} 分钟\n" +
                            "待确认提议：${pj.optJSONObject("offer")?.optString("text")?.take(60).orEmpty().ifBlank { "无" }}",
                        null,
                    )
                )
                val cond = pj.optJSONArray("conditions")
                if (cond != null && cond.length() > 0) {
                    val sb = StringBuilder("条件提醒：")
                    for (i in 0 until cond.length()) {
                        val o = cond.optJSONObject(i) ?: continue
                        sb.append("\n· 说到「${o.optString("trigger")}」时提醒：${o.optString("message")}")
                    }
                    content.addView(item(sb.toString(), null))
                }
            }
        } catch (e: Exception) {
            content.addView(item("主动关怀状态读取失败：${e.javaClass.simpleName}", null))
        }

        section("长期记忆（${repos.memories.listActive(limit = 200).size} 条）")
        val mems = repos.memories.listActive(limit = 50)
        if (mems.isEmpty()) content.addView(item("暂无长期记忆", null))
        for (m in mems) {
            content.addView(memoryRow(m.id, m.content, "${m.type.name} · 重要度 ${m.importance} · ${fmt.format(Date(m.createdAt))}"))
        }

        section("会话摘要")
        val convId = ConversationManager(this).currentId()
        val summary = repos.conversations.latestSummary(convId)
        content.addView(item(summary?.summary?.takeIf { it.isNotBlank() } ?: "当前对话暂无摘要（聊天结束后自动生成）", null))

        section("最近聊天记录")
        val msgs = repos.messages.recent(30)
        if (msgs.isEmpty()) content.addView(item("暂无聊天记录", null))
        for (m in msgs) {
            content.addView(item("${if (m.role == "user") "我" else "朵朵"}  ${fmt.format(Date(m.createdAt))}\n${m.text.take(200)}", null))
        }

        section("聊天历史（最近 10 场会话）")
        var count = 0
        try {
            repos.db().rawQuery(
                "SELECT model, turns, tokens, end_reason, started_at FROM sessions ORDER BY id DESC LIMIT 10", null,
            ).use { c ->
                while (c.moveToNext()) {
                    count++
                    val model = c.getString(0)
                    content.addView(item("${fmt.format(Date(c.getLong(4)))} · $model\n${c.getInt(1)} 轮 · tokens=${c.getString(2) ?: "UNKNOWN"} · ${c.getString(3) ?: ""}", null))
                }
            }
        } catch (_: Exception) {
        }
        if (count == 0) content.addView(item("暂无会话记录", null))
    }

    private fun memoryRow(id: String, text: String, meta: String): LinearLayout {
        val row = item("$text\n$meta", {
            AlertDialog.Builder(this).setTitle("删除这条记忆？").setMessage(text)
                .setPositiveButton("删除") { _, _ ->
                    repos.memories.softDelete(id)
                    render()
                }
                .setNegativeButton("取消", null).show()
        })
        row.addView(button("编辑") {
            val edit = EditText(this).apply {
                setText(text)
                setTextColor(fg)
                setBackgroundColor(Color.parseColor("#141C23"))
            }
            AlertDialog.Builder(this).setTitle("编辑记忆").setView(edit)
                .setPositiveButton("保存") { _, _ ->
                    if (memory.updateMemory(id, edit.text.toString())) render()
                }
                .setNegativeButton("取消", null).show()
        })
        return row
    }

    private fun one(o: org.json.JSONObject, key: String): String = "%.2f".format(o.optDouble(key, 0.0))

    /** P4.7 手动触发一次异步记忆整理（低成本模型；用户主动点击才会跑）。 */
    private fun consolidateNow() {
        Toast.makeText(this, "正在整理最近对话…", Toast.LENGTH_SHORT).show()
        val convId = ConversationManager(this).currentId()
        Thread({
            val r = try {
                com.deskpet.eyes.core.memory.MemoryConsolidator(applicationContext)
                    .consolidate(convId, sessionId = -1L, force = true)
            } catch (e: Exception) {
                org.json.JSONObject().put("ok", false).put("reason", e.javaClass.simpleName)
            }
            runOnUiThread {
                val msg = if (r.optBoolean("ok")) {
                    "整理完成：新记忆 ${r.optInt("kept")} 条（候选 ${r.optInt("facts")} 条，${r.optInt("ms")}ms）"
                } else {
                    "未整理：${r.optString("reason")}"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                render()
            }
        }, "deskpet-mem-consolidate").apply { isDaemon = true; start() }
    }

    private fun startNewConversation() {
        ConversationManager(this).newConversation()
        Toast.makeText(this, "已开启全新对话，不再注入旧对话记录", Toast.LENGTH_SHORT).show()
        render()
    }

    private fun exportJson() {
        try {
            val json = memory.exportJson()
            val dir = java.io.File(getExternalFilesDir(null) ?: filesDir, "export").apply { mkdirs() }
            val file = java.io.File(dir, "xiaoqi_export_${System.currentTimeMillis()}.json")
            file.writeText(json.toString())
            AlertDialog.Builder(this).setTitle("导出完成")
                .setMessage("已导出到：\n${file.absolutePath}\n\n包含 ${json.getJSONArray("memories").length()} 条记忆、${json.getJSONArray("profile").length()} 条画像、${json.getJSONArray("conversations").length()} 个对话。\n不包含 API Key 与录音。")
                .setPositiveButton("好", null).show()
        } catch (e: Exception) {
            Toast.makeText(this, "导出失败：${e.javaClass.simpleName}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun section(text: String) {
        content.addView(TextView(this).apply {
            this.text = text
            setTextColor(accent)
            textSize = 16f
            setPadding(0, dp(14), 0, dp(6))
        })
    }

    private fun item(text: String, onDelete: (() -> Unit)?): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#121920"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        row.addView(TextView(this).apply {
            this.text = text
            setTextColor(fg)
            textSize = 13f
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        if (onDelete != null) {
            row.addView(button("删除") { onDelete() })
        }
        return row
    }

    private fun row(vararg views: android.view.View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
    }

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(accent)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        setPadding(0, 0, 0, dp(8))
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        setBackgroundColor(Color.parseColor("#1B262F"))
        setOnClickListener { onClick() }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
