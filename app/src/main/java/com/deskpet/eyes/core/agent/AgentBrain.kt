package com.deskpet.eyes.core.agent

import android.content.Context
import android.util.Log
import com.deskpet.eyes.core.ai.ChatMsg
import com.deskpet.eyes.core.ai.LlmGateway
import org.json.JSONObject

/**
 * P5.5 自主思考：用一次低成本模型调用，让模型理解当前处境并输出结构化决定。
 *
 * 不为每种生活场景写 if/else：把「世界状态 + 可用动作 + 约束」交给模型，程序只负责校验与执行。
 */
class AgentBrain(private val ctx: Context) {

    private val appCtx = ctx.applicationContext

    /**
     * @return 模型决定（已通过字段校验）；失败返回 null（本次保持安静，不重试刷费用）
     */
    fun decide(world: JSONObject, recentActions: List<JSONObject>): JSONObject? {
        val gateway = LlmGateway.get(appCtx)
        val system = """
你是「朵朵」，一个住在桌面上的家庭陪伴机器人。现在没有人和你说话，你在自主思考接下来该做什么。

你要像有分寸的人一样：能自己做的事就去做，不该打扰的时候就安静待着。

可选动作（action 只能选一个）：
- KEEP_QUIET：什么都不做（最常用）。没有真正有价值的事就选它。
- QUERY_INFO：联网查一条信息（query 填要查的）。只在确实对当前目标有用时使用。
- CONSOLIDATE_MEMORY：整理记忆（把最近的对话整理成事实与事件）。
- PREPARE_TOPIC：准备一个下次聊天可以用的话题（speak_text 填话题，最多 20 字），先不要说出口。
- FOLLOW_UP：跟进一件还在进行的事（speak_text 填要说的一句话）。
- SPEAK：现在主动说一句话（speak_text，一句话，20 字以内）。
- CREATE_GOAL：创建一个内部计划（goal.title / goal.steps / goal.next_check_min）。
- UPDATE_GOAL：更新已有计划（goal.id 必填，可写 goal.progress、goal.next_check_min）。
- ABANDON_GOAL：放弃无效计划（goal.id 必填）。
- DEFER：这件事先放一放，defer_min 分钟后再看。
- REFLECT：做一次当日总结（写日记）。

硬性约束：
1. 只有 can_speak=true 且确实有值得说的内容时才选 SPEAK / FOLLOW_UP，否则选 PREPARE_TOPIC 或 KEEP_QUIET。
2. 已经解决（recent_resolved_events 里是 DONE/CANCELLED）的事不要再追问。
3. 不要重复 recent_actions 里刚做过的同类动作；同一件事没有新进展时不要反复处理。
4. 不要编造事实；不确定就留在计划里，不要当成已知事实说出口。
5. 计划要能落地：steps 写 2~4 个具体步骤，next_check_min 写清多久后再看（分钟）。
6. 不要自己创建大量计划；最多保留少量有价值的目标。
7. 区分「已发生的事实 / 可能的用户需求（推测） / 自己的推论 / 准备执行的行动」：推测只能用于 PREPARE_TOPIC 的关心话题，不能当成用户已确认事实说出口；没有新信息或已处理过的事项不要重复推理/重复整理。

只输出 JSON：
{"action":"KEEP_QUIET","reason":"简短理由","speak_text":"","query":"","defer_min":0,
 "goal":{"id":"","title":"","detail":"","kind":"SELF","priority":5,"steps":[],"next_check_min":60},
 "event":{"title":"","status":"ACTIVE","summary":""},
 "priority":1}
priority：1=普通关怀 2=重要提醒 3=用户明确委托的跟进。
""".trimIndent()

        val actionsArr = org.json.JSONArray()
        for (a in recentActions) actionsArr.put(a)
        val user = "当前状态：\n" + world.toString() + "\n\n最近动作：\n" + actionsArr
        val r = gateway.chat(
            task = LlmGateway.Tasks.AGENT,
            messages = listOf(ChatMsg("system", system), ChatMsg("user", user)),
            jsonMode = true,
            maxTokens = 400,
            temperature = 0.3,
            timeoutSec = 25,
            budgeted = true,
            estimatedTokens = 2600,
        )
        if (!r.ok) {
            Log.i(TAG, "AGENT_THINK_FAIL error=${r.error} budget=${r.budgetBlocked}")
            return null
        }
        val o = LlmGateway.extractJsonObject(r.text) ?: run {
            Log.i(TAG, "AGENT_THINK_PARSE_FAIL chars=${r.text.length}")
            return null
        }
        val action = o.optString("action").trim().uppercase()
        if (action !in ACTIONS) {
            Log.i(TAG, "AGENT_THINK_BAD_ACTION action=$action")
            return null
        }
        o.put("action", action)
        o.put("_model", r.model)
        o.put("_tokens", r.tokensIn + r.tokensOut)
        return o
    }

    companion object {
        private const val TAG = "DeskPetVoice"
        val ACTIONS = setOf(
            "KEEP_QUIET", "QUERY_INFO", "CONSOLIDATE_MEMORY", "PREPARE_TOPIC", "FOLLOW_UP", "SPEAK",
            "CREATE_GOAL", "UPDATE_GOAL", "ABANDON_GOAL", "DEFER", "REFLECT",
        )
    }
}
