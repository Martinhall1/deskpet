package com.deskpet.eyes

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.deskpet.eyes.core.persona.DiaryStore

/**
 * P5.6 朵朵的日记。
 *
 * 只展示真实记录：今天做过的事、新认识的信息、共同经历、完成的任务、正在关注的事、
 * 后续计划与人格偏好变化。不展示模型内部推理，也不虚构经历。
 */
class DiaryActivity : Activity() {

    private lateinit var list: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#101418"))
            setPadding(px(16), px(20), px(16), px(20))
        }
        root.addView(
            TextView(this).apply {
                text = "朵朵的日记"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            }
        )
        root.addView(
            TextView(this).apply {
                text = "只记录真实发生的事、做过的行动和可解释的决策摘要，不虚构经历。"
                setTextColor(Color.parseColor("#8FA0AE"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, px(6), 0, px(10))
            }
        )
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(
            Button(this).apply {
                text = "刷新"
                setOnClickListener { render() }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        row.addView(
            Button(this).apply {
                text = "生成今日复盘"
                setOnClickListener {
                    Thread({
                        try {
                            com.deskpet.eyes.core.agent.ReflectionEngine(applicationContext).run(force = true)
                        } catch (_: Exception) {
                        }
                        runOnUiThread { render() }
                    }, "diary-reflect").start()
                }
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        root.addView(row)

        list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, px(10), 0, 0)
        }
        root.addView(
            ScrollView(this).apply {
                addView(list)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
        )
        setContentView(root)
        render()
    }

    private fun render() {
        list.removeAllViews()
        val entries = try {
            DiaryStore(applicationContext).recent(30)
        } catch (_: Exception) {
            emptyList()
        }
        if (entries.isEmpty()) {
            list.addView(
                TextView(this).apply {
                    text = "还没有日记。朵朵会在有足够新内容时自动总结，也可以点上面的按钮。"
                    setTextColor(Color.parseColor("#8FA0AE"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                }
            )
            return
        }
        for (e in entries) {
            list.addView(
                TextView(this).apply {
                    val who = when (e.owner) {
                        "owner_male" -> "（男主）"
                        "owner_female" -> "（女主）"
                        else -> "（家庭）"
                    }
                    text = "${e.day} $who\n${e.content}"
                    setTextColor(Color.parseColor("#DDE5EC"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(0, px(8), 0, px(10))
                    gravity = Gravity.START
                }
            )
        }
    }

    private fun px(dp: Int): Int = (dp * resources.displayMetrics.density).toInt()
}
