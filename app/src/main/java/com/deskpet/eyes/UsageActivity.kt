package com.deskpet.eyes

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.deskpet.eyes.voice.ChatStore
import org.json.JSONObject

/**
 * Phase 2.1：本地使用统计页。
 *
 * 只展示本机 SQLite 里真实发生过的会话数据：轮次、时长、服务端返回的 Token 用量。
 * 费用单价未内置（也不该猜），无法统计的一律显示 UNKNOWN，实际账单以百炼控制台为准。
 */
class UsageActivity : Activity() {

    private lateinit var body: TextView
    private val store by lazy { ChatStore(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(0xFF000000.toInt())
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        root.addView(TextView(this).apply {
            text = "朵朵 · 使用统计"
            textSize = 18f
            setTextColor(0xFFBEE9FF.toInt())
            setPadding(0, 0, 0, dp(10))
        })
        body = TextView(this).apply {
            textSize = 13f
            setTextColor(0xFFE6F7FF.toInt())
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        root.addView(ScrollView(this).apply { addView(body) }, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(Button(this).apply {
            text = "刷新"
            setOnClickListener { render() }
        })
        root.addView(Button(this).apply {
            text = "关闭"
            setOnClickListener { finish() }
        })
        setContentView(root)
        render()
    }

    private fun render() {
        val o = try {
            JSONObject(store.usageSummaryJson())
        } catch (e: Exception) {
            body.text = "读取失败：${e.javaClass.simpleName}"
            return
        }
        if (o.has("error")) {
            body.text = "读取失败：${o.optString("error")}"
            return
        }
        val sessions = o.optInt("sessions")
        val turns = o.optInt("turns")
        val upMin = o.optLong("uplink_ms") / 60000.0
        val downMin = o.optLong("downlink_ms") / 60000.0
        val tok = o.optJSONObject("tokens")
        val tin = tok?.optInt("input") ?: 0
        val tout = tok?.optInt("output") ?: 0
        val ttotal = tok?.optInt("total") ?: 0
        val unknown = o.optInt("tokens_unknown")
        val perTurn = if (turns > 0) ttotal / turns else 0
        val perMin = if (upMin > 0.01) (ttotal / upMin).toInt() else 0
        val sb = StringBuilder()
        sb.append("真实会话：$sessions 场\n")
        sb.append("累计对话：$turns 轮\n")
        sb.append("上行时长：${"%.1f".format(upMin)} 分钟\n")
        sb.append("下行时长：${"%.1f".format(downMin)} 分钟\n\n")
        sb.append("Token（服务端 response.done 返回）\n")
        sb.append("  输入 $tin ／ 输出 $tout ／ 合计 $ttotal\n")
        sb.append("  平均每轮：")
        sb.append(if (turns > 0) "$perTurn" else "UNKNOWN")
        sb.append("\n  每分钟约：")
        sb.append(if (perMin > 0) "$perMin" else "UNKNOWN")
        sb.append("\n")
        if (unknown > 0) sb.append("  （有 $unknown 场未返回 usage，未计入）\n")
        sb.append("\n费用：UNKNOWN\n")
        sb.append("  未内置单价，也未读取账单；免费额度与实付以\n")
        sb.append("  百炼控制台「费用中心」为准。Mock 会话不计入。\n")
        body.text = sb.toString()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
