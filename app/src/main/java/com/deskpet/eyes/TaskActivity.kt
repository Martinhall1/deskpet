package com.deskpet.eyes

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.deskpet.eyes.server.ServerClient
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** P4.5 任务管理页：查看服务器上的闹钟/提醒/周期任务，支持取消。 */
class TaskActivity : Activity() {

    private val main = Handler(Looper.getMainLooper())
    private lateinit var list: LinearLayout
    private lateinit var status: TextView

    private val bg = Color.parseColor("#0B0F14")
    private val fg = Color.parseColor("#DDF1F6")
    private val accent = Color.parseColor("#63D3E8")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(28))
            setBackgroundColor(bg)
        }
        root.addView(TextView(this).apply {
            text = "小七 · 任务管理"
            setTextColor(accent)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(0, 0, 0, dp(10))
        })
        status = TextView(this).apply {
            setTextColor(Color.parseColor("#7E96A0"))
            textSize = 13f
            text = "加载中…"
        }
        root.addView(status)
        root.addView(Button(this).apply {
            text = "刷新"
            setTextColor(fg)
            setBackgroundColor(Color.parseColor("#1B262F"))
            setOnClickListener { load() }
        })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(list)
        root.addView(Button(this).apply {
            text = "关闭"
            setTextColor(fg)
            setBackgroundColor(Color.parseColor("#1B262F"))
            setOnClickListener { finish() }
        })
        setContentView(ScrollView(this).apply {
            setBackgroundColor(bg)
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    private fun load() {
        val sc = ServerClient.get(this)
        if (!sc.configured()) {
            status.text = "尚未配对服务器，请先在设置页填写服务器地址和配对码"
            return
        }
        status.text = "加载中…"
        Thread({
            val res = sc.fetchTasksSync("all")
            main.post {
                if (isFinishing) return@post
                render(res)
            }
        }, "deskpet-tasks").apply { isDaemon = true; start() }
    }

    private fun render(res: JSONObject) {
        list.removeAllViews()
        if (!res.optBoolean("ok")) {
            status.text = "加载失败：${res.optString("error", "unknown")}"
            return
        }
        val tasks = res.optJSONArray("tasks") ?: org.json.JSONArray()
        status.text = "共 ${tasks.length()} 条任务（服务器：${ServerClient.get(this).settings.serverUrl}）"
        if (tasks.length() == 0) {
            list.addView(TextView(this).apply {
                text = "还没有任务。回到桌宠，说「明天早上七点叫我起床」试试。"
                setTextColor(Color.parseColor("#7E96A0"))
                setPadding(0, dp(12), 0, dp(12))
            })
            return
        }
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.CHINA)
        for (i in 0 until tasks.length()) {
            val t = tasks.optJSONObject(i) ?: continue
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#141C23"))
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(10)
                }
            }
            val title = t.optString("title", "(无标题)")
            val type = t.optString("task_type", "")
            val st = t.optString("status", "")
            val next = t.optLong("next_trigger_at", 0L)
            val repeat = t.optString("repeat_rule", "")
            val policy = t.optString("delivery_policy", "")
            val content = t.optString("content", "")
            val nextText = if (next > 0) fmt.format(Date(next)) else "—"
            card.addView(TextView(this).apply {
                text = "$title  [$type · $st]"
                setTextColor(fg)
                textSize = 16f
            })
            card.addView(TextView(this).apply {
                text = "下次：$nextText　策略：$policy" + if (repeat.isNotBlank()) "　周期：$repeat" else ""
                setTextColor(Color.parseColor("#7E96A0"))
                textSize = 12f
                setPadding(0, dp(4), 0, 0)
            })
            if (content.isNotBlank()) {
                card.addView(TextView(this).apply {
                    text = content
                    setTextColor(Color.parseColor("#BEE9FF"))
                    textSize = 13f
                    setPadding(0, dp(4), 0, 0)
                })
            }
            val id = t.optString("id")
            if (st == "active" || st == "paused") {
                val btn = Button(this).apply {
                    text = "取消任务"
                    setTextColor(fg)
                    setBackgroundColor(Color.parseColor("#3A1F24"))
                    setOnClickListener { confirmCancel(id, title) }
                }
                card.addView(btn)
            }
            list.addView(card)
        }
    }

    private fun confirmCancel(taskId: String, title: String) {
        AlertDialog.Builder(this)
            .setTitle("取消任务")
            .setMessage("确定取消「$title」吗？周期任务会取消全部后续提醒。")
            .setPositiveButton("确定取消") { _, _ -> cancel(taskId) }
            .setNegativeButton("再想想", null)
            .show()
    }

    private fun cancel(taskId: String) {
        val sc = ServerClient.get(this)
        Thread({
            val res = sc.cancelTaskSync(taskId)
            main.post {
                Toast.makeText(
                    this,
                    if (res.optBoolean("ok")) "已取消" else "取消失败：${res.optString("error", res.optString("message"))}",
                    Toast.LENGTH_SHORT,
                ).show()
                load()
            }
        }, "deskpet-cancel").apply { isDaemon = true; start() }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
