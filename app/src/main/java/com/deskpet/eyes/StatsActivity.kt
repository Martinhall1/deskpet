package com.deskpet.eyes

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.deskpet.eyes.core.metrics.RuntimeStats
import org.json.JSONObject

/**
 * Phase 7.0 运行统计页：最近 1 小时 / 24 小时 / 7 天的轻量运行指标。
 * 数据全部来自本机 RuntimeStats（不含原始录音与记忆正文）；疑似项明确标注为疑似。
 */
class StatsActivity : Activity() {

    private lateinit var body: TextView
    private var windowLabel = "24h"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(0xFF000000.toInt())
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(14))
        }
        root.addView(TextView(this).apply {
            text = "朵朵 · 运行统计"
            textSize = 18f
            setTextColor(0xFFBEE9FF.toInt())
            setPadding(0, 0, 0, dp(8))
        })
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (w in listOf("1h", "24h", "7d")) {
            tabs.addView(Button(this).apply {
                text = when (w) {
                    "1h" -> "最近 1 小时"
                    "24h" -> "最近 24 小时"
                    else -> "最近 7 天"
                }
                setOnClickListener {
                    windowLabel = w
                    render()
                }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(tabs)
        body = TextView(this).apply {
            textSize = 12.5f
            setTextColor(0xFFE6F7FF.toInt())
            setLineSpacing(dp(3).toFloat(), 1f)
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
        val o = RuntimeStats.summary(windowLabel)
        if (!o.optBoolean("ok", false)) {
            body.text = "统计不可用：${o.optString("error", "unknown")}"
            return
        }
        val metrics = o.optJSONObject("metrics") ?: JSONObject()
        val sources = o.optJSONObject("sources") ?: JSONObject()
        val sb = StringBuilder()
        sb.append("窗口：$windowLabel ｜ 事件总数：${o.optInt("total")}\n")
        sb.append("数据来源：")
        if (sources.length() == 0) sb.append("暂无")
        else {
            val parts = ArrayList<String>()
            for (k in sources.keys()) parts.add("$k=${sources.optInt(k)}")
            sb.append(parts.joinToString(" / "))
        }
        sb.append("\n（real=真实用户  mock=模拟  debug=调试/脚本  auto=后台自动）\n\n")

        fun n(name: String): Int = metrics.optJSONObject(name)?.optInt("n") ?: 0
        fun ms(name: String): String {
            val m = metrics.optJSONObject(name)?.optJSONObject("ms") ?: return "UNKNOWN"
            return "P50 ${m.optLong("p50")}ms / P95 ${m.optLong("p95")}ms / 均 ${m.optLong("avg")}ms / n=${m.optInt("n")}"
        }
        val trigger = n("speech_trigger")
        val answered = n("turn_user")
        sb.append("一、语音与对话\n")
        sb.append("  开口触发：$trigger 次 ｜ 有效对话轮：${n("turn_user")} 轮 ｜ 会话：${n("session_start")} 场\n")
        sb.append("  短促噪声本地拦截：${n("speech_reject")} 次 ｜ 误响应（疑似）：${n("suspected_false_trigger")} 次 ｜ 漏响应（疑似）：${n("suspected_missed_response")} 次\n")
        sb.append("  保持安静(未对朵朵说)：${n("keep_quiet")} 次 ｜ 噪声期临时称呼词门控：${n("ambient_fallback")} 次\n")
        sb.append("  句末→服务端首帧：${ms("lat_first_audio")}\n")
        sb.append("  句末→实际开始播放：${ms("lat_play_start")}\n")
        sb.append("  打断次数：${n("barge")} ｜ 停播延迟：${ms("lat_barge_stop")}\n")
        sb.append("\n二、声纹与身份\n")
        sb.append("  识别：${n("speaker_identify")} 次 ｜ UNKNOWN：${n("speaker_unknown")} 次 ｜ 切换：${n("speaker_switch")} 次\n")
        sb.append("\n三、记忆\n")
        sb.append("  提取/写入：${n("mem_write")} ｜ 检索：${n("mem_search")} ｜ 纠正：${n("mem_correct")} ｜ 遗忘：${n("mem_forget")} ｜ 失败：${n("mem_fail")} ｜ 整理：${n("mem_consolidate")}\n")
        sb.append("  检索耗时：${ms("mem_search")}\n")
        sb.append("\n四、工具与模型\n")
        sb.append("  工具调用：${n("tool_call")} 次 ｜ 耗时：${ms("tool_call")}\n")
        sb.append("  模型调用：${n("model_call")} 次 ｜ 实时会话用量：${n("realtime_usage")} 次\n")
        val cost = metrics.optJSONObject("cost_cny_sum")
        sb.append("  预估费用（人民币）：")
        sb.append(if (cost != null) "%.4f（%d 次估算，仅供参考）".format(cost.optDouble("cny", 0.0), cost.optInt("n")) else "UNKNOWN")
        sb.append("\n")
        sb.append("\n五、自主思考与主动关怀\n")
        sb.append("  自主思考：${n("agent_think")} 次 ｜ 行动：${n("agent_action")} 次 ｜ 主动决策：${n("proactive_decision")} 次 ｜ 主动说话：${n("proactive_voice")} 次\n")
        sb.append("  用户反馈统计：接受 ${n("proactive_feedback_accepted")} ｜ 拒绝 ${n("proactive_feedback_rejected")} ｜ 未回应 ${n("proactive_feedback_ignored")}\n")
        sb.append("\n六、异常与资源\n")
        sb.append("  错误/异常：${n("error")} 次\n")
        val res = metrics.optJSONObject("resource")?.optJSONArray("samples")
        if (res != null && res.length() > 0) {
            sb.append("  资源采样（最近 ${res.length()} 条）：\n")
            for (i in 0 until res.length()) {
                val r = res.optJSONObject(i) ?: continue
                sb.append("    PSS ${r.optInt("pss_kb") / 1024}MB ｜ 可用 ${r.optInt("avail_mb")}MB ｜ 运行 ${r.optInt("uptime_s")}s\n")
            }
        } else {
            sb.append("  资源采样：UNKNOWN\n")
        }
        sb.append("\n说明：耗时在无样本时显示 UNKNOWN；疑似项是程序推断，不代表人工确认的准确率；不含原始录音。")
        body.text = sb.toString()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
