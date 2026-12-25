package com.deskpet.eyes.core.capture

/**
 * Phase 8：仅用于本地采集的弱信号分类（不参与回答生成，不做正则规则修补业务）。
 * 把真实使用中的用户纠正、否定、重复提问、抱怨标注到轮次数据里，便于后续基于真实失败案例优化。
 */
object CaptureFeedback {

    private val CORRECTION = Regex("(不对|错了|你记错|记错了|我没说|没说过|不是这样|不是这个意思|理解错|答非所问|说错了|不是让你)")
    private val COMPLAINT = Regex("(听不懂|没听懂|不明白|太机械|太敷衍|答得不好|不好用|真笨|笨死)")
    private val NEGATION = Regex("(不用了|不要了|算了|取消了?|先不用|别提醒|别记)")

    /** @return Pair(kind, note); kind 为空表示没有明显反馈信号。 */
    fun classify(text: String, repeatQuestion: Boolean): Pair<String, String> {
        val t = text.trim()
        if (t.isEmpty()) return "" to ""
        return when {
            CORRECTION.containsMatchIn(t) -> "correction" to "用户纠正/否定前文"
            COMPLAINT.containsMatchIn(t) -> "complaint" to "用户表达不满意"
            repeatQuestion -> "repeat_question" to "与上一轮用户问题相同"
            NEGATION.containsMatchIn(t) -> "negation" to "用户否定/取消"
            t.endsWith("?") || t.endsWith("？") -> "follow_up_question" to ""
            else -> "" to ""
        }
    }
}
