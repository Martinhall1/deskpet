# Phase 7 TODO：日常体验与自主智能优化

基线：Phase 6.5，提交 `ba98a8f`（已推送）。vivo 真机 `10AD141NKB0011G` 优先；默认 arm64-v8a 增量构建；不等待 WSA。

状态约定：PASS（有实测证据）/ PARTIAL（部分验证）/ NOT TESTED / NOT DONE。
证据优先：真机日志、debug 导出 JSON、脚本输出；模拟/Mock 与真实模型结果分开标记。
验收脚本：`tools/phase7/accept7.py`（默认零费用 26 项；`--real` 追加真实模型语义门控 1 项）。
本轮结果：`tools/phase7/results/accept7_mock.json` 26/26 PASS；`accept7_real.json` 27/27 PASS。

## 7.0 运行观测与体验诊断

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.0.1 | RuntimeStats 轻量持久化（1h/24h/7d，事件+耗时，来源区分 real/mock/debug/auto） | PASS | 新增 `core/metrics/RuntimeStats.kt`：独立 SQLite `deskpet_stats.db`（WAL、索引、8 天保留、单写线程不阻塞语音线程）；来源 real/mock/debug/auto；实测 `stats export` 返回 1h/24h/7d 三窗口（24h total=812，sources auto=101/real=581/mock=129/debug=1） | `real` 中含调试工具调用与沙盒真实模型调用（调试命令未逐一标 debug），生产环境仅真实使用 |
| 7.0.2 | 语音/记忆/工具/主动/模型/异常/资源埋点 | PASS | VoiceSession（触发/短噪拦截/会话冷热/首帧/实际播放起止/打断/声纹/UNKNOWN/切换/keep_quiet/疑似误触发/用量费用/错误）、MemoryRules/Search2/Consolidator（写入/纠正/遗忘/检索/整理/失败）、ToolExecutor（tool_call 耗时）、ProactiveManager（决策/反馈/每 5 分钟 PSS 资源采样）、AgentRuntime（思考/行动）、LlmGateway（文本模型调用与费用） | crash/ANR 暂无全局句柄，仅记录关键异常事件（error 12 次均为取消回答期间旧版服务端提示，已修） |
| 7.0.3 | 应用内统计页 + 调试导出接口（无需 ADB 持续记录，不存原始录音） | PASS | `StatsActivity`（1 小时/24 小时/7 天切换，来源图例、疑似项标注、无样本 UNKNOWN、费用估算、资源采样）；设置页入口「运行统计」；调试 `stats export / stats 1h|24h|7d / stats sample / stats reset / stats open`；截图 `artifacts/p7_stats.png` | 长时趋势图未做（只需简洁页面） |
| 7.0.4 | 真机积累真实运行数据 | PASS | 安装后持续采集，24h 快照示例：真实会话 26、用户轮次 54、keep_quiet 15、speech_reject 36、mem_search 38（P95 14ms）、agent_think 15、realtime 用量 19 次、费用估算 0.2419 元（含测试与沙盒整理，真实单次静默约 0.010 元） | 24h/7d 长测待持续运行 |

## 7.1 无唤醒词自然交流

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.1.1 | DESKTOP 监听链路与现有门控检查 | PASS | 现网原为本地称呼词门控；已迁移为默认「本地 VAD + Realtime 语义门控」（`desktop_require_name=false`、`desktop_semantic_gate=true`，一次性迁移旧默认）；称呼词门控保留为回退 | — |
| 7.1.2 | 对话对象语义判断（复用 Realtime，无逐句文本模型） | PASS | `QwenOmniProvider` 语义门控时下发 `stay_quiet(reason)` 工具（置顶）；`SEMANTIC_GATE_PROMPT_SUFFIX` 放在指令末尾并强化“默认保持安静/仅叫名字、明确提问求助、连续对话三情形才回答”；`onStayQuiet` 回调 → `VoiceSession.handleStayQuiet` 立即取消回答+停播+丢弃音频，未产生对话的 VAD 会话 500ms 后自动结束；不增加任何文本模型串行调用 | 同一模型偶发把旁聊当陈述而回答（见真实问题 3）；已用更强提示后复测通过，仍需真人多场景复核 |
| 7.1.3 | 直接回答/继续聆听/保持安静/澄清 决策与统计（漏响应、误响应、额外消耗） | PASS | 统计 `keep_quiet`、`gate_name_called/other`、`suspected_missed_response`（叫了朵朵却 quiet）、`suspected_false_trigger`（VAD 触发但无有效对话）、`ambient_fallback`、`cost`；真实 1h 实测 21 次触发/12 次 keep_quiet 前后，发现旁聊持续触发会产生约 0.01 元/次费用，新增「连续 3 次旁聊保持安静 → 10 分钟临时本地称呼词门控（叫朵朵仍可唤醒）→ 自动恢复」自适应降级（代码路径已触发记录 `ambient_fallback`） | 自适应降级的完整 10 分钟切换-恢复周期未做长测；漏响应为程序推断非人工确认准确率 |
| 7.1.4 | 真机真实验证（对朵朵说 vs 两人互聊/背景声） | PASS（注入音频） | 真实 `qwen-audio-3.1-realtime-flash`：注入 `p7_s07.wav`（工作分工陈述，非对朵朵说）→ `STAY_QUIET` → 本地静默、`quiet_streak=1`、会话自动结束、无回答；注入 `p7_time.wav`（“现在几点了”）→ 正常回答“现在是傍晚六点五十八分，星期四”；`accept7_real.json` 7.9 PASS | 真人自然对话、电视/音乐/两人同时说话需真人实测（NOT TESTED） |

## 7.2 对话速度与自然度

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.2.1 | 完整生产链路耗时检查（开口/截断/首帧/播放/打断/多轮） | PASS（有限样本） | 真实注入：句末→服务端首帧 P50 642ms / P95 792ms（n=2 真实样本）；句末→AudioTrack 实际开始播放 P50 658ms / P95 805ms；整轮完成 P50 455ms/P95 1577ms（含工具调用轮）；握手 0.37s（`SESSION_START→SESSION_READY`）；工具 get_datetime 21ms、搜索 1254ms | 样本量小（真实 2 轮），热会话多轮/多模型/远场未成批实测；Mock 样本不计入结论 |
| 7.2.2 | 真实音频播放时间与各阶段耗时区分统计 | PASS | 新增 `AudioEngine.onPlayEnd`（队列播空+电平静音）与 `writtenBytes`；`turn_playback` 记录 first_audio_ms / play_start_ms / 实际播放结束 end_ms / AudioTrack 写入 written_ms（真机 2 次：写入 3949ms，播放起止统计成功） | — |
| 7.2.3 | 多音源互斥（会话/TTS/闹钟）与延迟参数真机对比 | PASS | VoiceSession 开始会话先停主动 TTS；ProactiveManager.speak 在语音会话/闹钟响铃时拒绝播报；闹钟响铃停止会话与本地监听（既有）；Omni 家族尾部静音默认 800→600ms（旧默认迁移，DevConfig 仍可调） | 未做多套录音源/AEC 组合的扬声器真机对比（沿用 Phase 4.11 结论） |
| 7.2.4 | 体验目标实测（P50/P95、打断停播） | PARTIAL | 有限真实样本达到：句末→实际出声 P50 658ms（≤1s）、P95 805ms（≤2s）；冷启动握手 0.37s；打断停播本地 `suppressOutput` 历史 4~12ms（本阶段未重新制造真人插话） | 真人插话至停播 ≤200ms、长时间多轮延迟增长、电视环境需真人实测（NOT TESTED） |

## 7.3 双人家庭自然交互

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.3.1 | 身份切换后云端上下文隔离验证（不混用上一人信息/称呼/任务） | PASS（本地链路）+ PARTIAL（真实云端） | `applyIdentity` A→B 切换时注入「说话人切换」指令（明确上一人/当前人、不要混用称呼与信息），同步重建仅含当前成员作用域的 ContextBuilder 上下文并 `updateInstructions`；Mock 会话实测 male→female：`switch_note=true`、persona 提示 +111 字符、ctx 刷新为当前成员（`ctx_chars=333`）；unknown 时提示清空、不注入私人记忆 | 真实云端双人交替对话需真人声纹实测，验证模型实际不混用（NOT TESTED_BY_HUMAN） |
| 7.3.2 | 双人交替/同一话题/指代/澄清/声纹纠正链路检查 | PASS（复用）+ PARTIAL | 复用 6.5 声纹 turnId 绑定/迟到回填/临时成员/自我介绍的已验证链路；`speaker_switch` 统计已埋点；identityFresh TTL 与未知身份拒绝查询留言（accept7 验证 unknown_speaker） | 真实声纹双人交替/纠正需真人语音验收 |
| 7.3.3 | 留言实际体验（双向、时机、打断保留、合并、不重复播报） | PASS（复用 6.5 实现，代码检查）+ NOT TESTED（真机语音闭环） | 复用 HouseholdManager 待投递队列/播放完成回执/打断保留/合并投递；本轮新增 `get_pending_items` 可查待转达留言；`list_messages` 只读验证与未知身份拒绝 | 真机双向留言实际播放/打断/多条合并需真人口述验收 |

## 7.4 记忆主动运用

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.4.1 | 记忆链路检查（未整理即时回忆/4条异步整理/跨会话/重启） | PASS（复用 6.5）+ 本轮抽检 | 复用 PendingRecall 即时回忆、4 条阈值异步整理、跨会话/重启持久；沙盒真实 Flash 4 条旅游消息 → 5 条记忆（4 偏好 + 1 计划）+ 事件「2027年元旦旅游计划」，会话结束写回 `mem_consolidate` 统计（真实 9614ms） | — |
| 7.4.2 | 日常普通聊天主动使用记忆（非仅“你还记得吗”） | PASS | `ContextBuilder` 新增「用户长期偏好」常驻块（PREFERENCE 最多 10 条）+ 长期记忆提示“与当前话题相关时主动运用”；用户每句最终转录后台用**当前这句话**做检索并刷新云端指令（节流 2.5s，纯本地不调模型）；沙盒普通提问“元旦去哪玩比较好”上下文已包含上海出发/高铁≤5h/不喜寒冷/自然景观/预算/两三天全部偏好，`retrieval=keyword` 命中 GOAL | 真实 Realtime 对话中的自然引用需真人验收；`mem sandbox answer` 输出被截断未保存完整答复（上下文证据已确认） |
| 7.4.3 | 关系变化/事实纠正/同事偏好不污染画像/临时状态不永久化 | PARTIAL | 复用 Phase 6.4/6.5 已有真实模型验收（关系演变/纠正/临时状态）；本轮沙盒真实整理中观察到错误推断风险：模型把“改去香港”外推为“不再偏好自然景观/不再要求高铁五小时”（见真实问题 5），需继续依赖程序约束与模型提示；未重复付费压测全部场景 | 同事偏好不污染画像、女友→妻子跨阶段抽检未在本轮单独跑（引用 6.4 记录），建议下次真人回归 |
| 7.4.4 | 遗忘不复活；默认关闭本地 0.6B 重复候选推理（保留能力） | PASS | `LocalModelInference.enabled()` 默认 false + 一次性迁移 `local_default_off_v1`；`processTurn` 先判 localEnabled → 直接 WAIT_CLOUD（不加载模型、不计降级）；`mem model on` 仍可启用 JNI/HTTP；遗忘不复活沿用墓碑+来源 DELETED 过滤（本轮清理测试记忆后 `mem search2 小王` 无命中） | — |

## 7.5 家庭秘书任务可靠性

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.5.1 | 连续修改/顺延/取消同一任务（改成八点/再晚十分钟/算了） | PASS | `LocalTaskManager`：`update_task/cancel_task` 支持 `task_id=latest`（自动解析最近进行中任务）、新增 `shift_minutes`（顺延/提前，可叠加 trigger_time）；工具 Schema 与提示词引导“连续修改不新建”；accept7 实测：创建→latest 顺延 10 分钟（trigger_at_ms 精确 +600000）→latest 改明天 08:00（同一 task_id）→latest 取消并从活跃列表消失 | 语音自然语言连续修改需真人对话验证（工具层已验证） |
| 7.5.2 | 多任务同时到期、跨天/重复、进程回收恢复、时间变化重排 | PASS（代码检查+复用）+ PARTIAL | 复用 P4.6.8 周期任务下一次调度、重复广播去重、BootReceiver（BOOT/TIME_SET/TIMEZONE/MY_PACKAGE_REPLACED）→`rescheduleAll`、AlarmReceiver 进程不在时保存 pending+通知+拉起；本轮未重新制造多任务同时到期/跨天实测 | 多任务同时到期响铃排队与进程被杀恢复的实际体验需真机长测 |
| 7.5.3 | vivo 锁屏/后台准时触发实测与延迟复查 | PARTIAL（真机实测复现延迟） | 真机实测：`setAlarmClock`+精确调度 `exact=true`，19:11:19 到期、锁屏期间未响，唤醒后 19:13:05 才 `TASK_FIRED`（延迟 106s）；加入系统 doze 白名单（`cmd deviceidle whitelist +com.deskpet.eyes`）后复测 19:16:21 到期、19:17:00 才触发（延迟 39s，仍随唤醒触发）→ vivo OriginOS 锁屏冻结后台进程导致广播延迟，应用层无法绕过；已新增设置页入口「后台运行与锁屏提醒保护（vivo 建议开启）」（请求忽略电池优化/跳转应用电池设置并提示开启后台高耗电/自启动）；任务触发后的响铃/语音抑制/停止链路本身正常（测试任务已清理） | 需用户在系统设置中手动允许 vivo「后台高耗电/自启动」后复测锁屏准时；或后续评估常驻前台服务（本轮未引入，避免常驻通知与耗电） |
| 7.5.4 | 工具失败如实反馈/用户委托不占主动额度 | PASS（复用）+ 代码检查 | 复用 `create/update` 失败错误码与提示词“只有 ok=true 才能说设置好”；`isUserInitiated` 含 ASYNC_RESULT/TASK_DUE/USER_SCHEDULED_CHAT，不占 C 类额度；时间变化/重排复用既有逻辑 | 模型谎报防护仍依赖提示词+工具返回，未做对抗性模型压测 |

## 7.6 自主思考与主动关怀

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.6.1 | 从自然聊天发现关注信息→内部目标→步骤 | PASS（真实模型，沙盒） | 沙盒注入 4 条旅游消息 → 真实 Flash 整理 → `agent tick`：`CREATE_GOAL`「元旦上海周边自然景观旅游地推荐」，含 4 个可执行步骤与 next_check；WorldState 新增 `recent_user_chat`/`plans` 跨成员读取（修复空闲时 owner 为空看不到成员计划的问题） | 真实家庭长期使用中的噪声/误建计划需观察（提示词已约束最多少量计划） |
| 7.6.2 | 自主调用查询工具并根据结果继续规划→合适时机主动交流 | PASS（真实模型，沙盒） | `clock add 90` 使计划到期 → `agent tick`：`QUERY_INFO` 真实联网查黄山/莫干山/千岛湖气温（5.8s），返回 -7℃ 等；`ActionExecutor.queryInfo` 支持 `goal.id` 将摘要写回 plan.progress、check_count+1、next_check_at+15min（`goal_updated=true`）；`SPEAK/FOLLOW_UP` 同样写回目标进度 | 真实主动开口的合适时机/频率与 TTS 实际播放（Mock 链路验证过）需真人体验 |
| 7.6.3 | 用户改主意/取消后停止旧计划；反馈修改/结束目标 | PASS（真实模型，沙盒） | 改主意“去香港”：真实整理 `SUPERSEDE` 旧计划、新计划事件；tick 新建「2027年元旦香港旅行行程规划」目标（4 步）；初版未中止旧目标 → 新增 `goals_need_review`（目标与已取消/已完成事件二元组重叠检测+`goal_stale` 触发）、`CREATE_GOAL.goal.supersedes` 自动中止旧计划、提示词硬约束第 0 条；取消“算了不去了”：真实整理 CANCELLED → 两次 `agent tick` 分别 `ABANDON_GOAL` 两个旧计划，`agent state` 确认 `goals=[]` | 改主意场景的 supersedes 自动中止在沙盒只验证了“旧目标遗留→后续 tick 中止”，未从头再跑一遍完整改主意流程；真人语音取消需验证 |
| 7.6.4 | 真实模型验收（旅游偏好整理、改香港、取消） | PASS | 沙盒隔离库（真实 Flash，非付费压力测试）：创建→查询推进→改主意→取消全部已实测（文件：`tools/output/raw/p7_agent_*.txt`）；成本 3 次 text 调用约 ¥0.01；真实库未被写入（测试后 `mem sandbox off`，`mem list` 仅剩真实历史记忆） | 长周期自主行为（多天、预算/冷却/安静时段）NOT TESTED |

## 7.7 人格与情绪连续性

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.7.1 | 模型切换后身份/性格/称呼一致 | PASS（结构验证） | 人格/身份/称呼均来自系统提示词+人格后缀，不依赖模型；`VoiceModels.normalizeVoice` 自动匹配音色；`PROMPT_BUILD chars=3230` 在两个模型家族下结构一致（本轮仅验证配置切换 `voice model` 与模型目录，未在 omni 家族跑整套真实对话） | 跨模型真实对话语气/称呼一致性待真人抽样（PARTIAL/真人） |
| 7.7.2 | 分成员交流习惯适应（长度/幽默/追问/称呼） | PASS（本地链路） | `PersonaEngine` 新增 `style_by_speaker`（打断/啰嗦/详细/别问/玩笑反馈按当前成员独立累积），提示词优先取当前成员 style；`UserPreferences` 个人设置（称呼/长度/幽默/追问）优先覆盖；Mock 会话 male→female 切换后 persona suffix 随成员刷新（170→281 chars）；实测个人 `address_name=安德` → `persona prompt` 含「称呼用户为安德」 | 长期自然反馈学习效果需真人多日使用 |
| 7.7.3 | 情绪→表情/语气连续与打扰判断 | PASS（复用）+ 代码检查 | 复用情绪衰减/事件驱动表情（被打断、夸奖、质疑、开心、疲惫等本地低强度短保持）；`UserPreferences.isProactivePaused` + 免打扰时段 + 冷却/未回应降频继续控制打扰；`tool_fail` 表情反馈既有 | 表情与语音情绪同步的实际观感需真人观察 |

## 7.8 自然语言管理

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.8.1 | 偏好/风格（回答短一点、叫我安德）个人 vs 家庭作用域、可查询/修改/撤销 | PASS | 新增 `UserPreferences`（白名单 6 项，个人/家庭作用域，历史栈最长 3 可撤销）+ 工具 `manage_preferences`（set/get/list/reset）+ 调试 `prefs`；实测 answer_length=short 写入→查询→reset 删除；个人 `address_name` 需已确认身份，未知时自动归家庭避免丢失；`address_name` 同步写入画像记忆（saveExplicit） | 个人/家庭冲突优先级目前“个人覆盖家庭”，界面无设置页（仅语音/工具管理） |
| 7.8.2 | 音量、今天别主动打扰、半小时后再聊 | PASS | 家庭音量 `volume`（0.3~1.5）作用于语音播放增益（会话启动/设置即时）与 TTS `KEY_PARAM_VOLUME`；`proactive_paused_until=today` → `proactive eval` 返回 `user_paused`；工具 `schedule_chat`（写入预约队列，用户发起不占 C 类额度）；实测 set→状态→clear 全部通过 | 语音 TTS 实际音量听感需真人确认；预约到点实际主动开口需真人体验（执行器逻辑已有） |
| 7.8.3 | 记住什么/未完成事项/为什么提醒我 | PASS | `search_memory` 沿用（提示词指引“最近记住了我什么”用 search_memory 汇总真实记忆）；新增工具 `get_pending_items`（任务/智能体计划/待转达留言/条件提醒/预约聊天）；新增工具 `explain_reminder`（最近主动决策 10 条只记非 silent + 免打扰状态）；实测两者返回结构化数据；`explain_reminder` 初期只看到 silent，已修为只记录实际表达决策 | 模型把结构化结果转成自然语言回答需真实对话抽样 |

## 7.9 综合验收

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.9.1 | 可重复验收脚本（A-M 场景分级：单元/模拟/真实模型/真实音频/真人） | PASS | `tools/phase7/accept7.py`（默认零费用覆盖 7.0–7.8 及 7.9 模拟；`--real` 追加真实模型语义门控；`--sandbox` 预留）；`dbg7.py`/`summarize_stats.py` 辅助 | 7.9 A-M 中需真人的场景未包含在脚本自动断言（见 7.9.2 清单） |
| 7.9.2 | 自动化验收结果 + 真人集中最小清单 | PASS（自动化）/ NOT TESTED（真人） | `accept7_mock.json` 26/26 PASS；`accept7_real.json` 27/27 PASS；真人清单见下 | 真人项目待用户集中一次执行 |
| 7.9.3 | 文档更新、真实数据保护、提交推送 | PASS | 本文件 + PROGRESS.md + TOOL_REGISTRY.md；测试写入真实库的 2 条测试记忆/3 条测试转录已清理（含遗忘墓碑防复活），沙盒数据已清；测试任务已取消；时钟/偏好/桌面模式已恢复；API Key 未入日志/仓库 | adb doze 白名单 `com.deskpet.eyes` 已加入设备（可逆 `cmd deviceidle whitelist -com.deskpet.eyes`），需用户在 vivo 系统设置另行允许后台高耗电/自启动 |

### 真人集中最小清单（NOT TESTED）

1. 自然交流 A/B：坐在桌边正常与朵朵聊天（不叫名字直接提问/请求）；再让两人在旁边正常聊天 1–2 分钟，确认朵朵不插话；观察 `stats` 的 keep_quiet/疑似误触发与费用变化。
2. 双人 C：两人交替（最好各说 3 轮，含姓名/称呼/各自偏好）与朵朵对话，确认身份切换后不混用上一个人的称呼和信息；喊“我是 XXX”确认声纹纠正/绑定。
3. 语音打断 D：朵朵长回答中途真人插话，“停一下”立即停播（体感/测量 ≤200ms）。
4. 记忆 E/F：随口说“记住我喜欢…/元旦想…”→ 杀进程/隔天再问相关开放问题；纠正同事偏好；说“刚才那件事不要记了”；确认遗忘后不再提起。
5. 留言 G：男主人留言给女主人（普通/私密各一条），女主人开口后合适时机转达，确认被打断后还会补播、多条不重复。
6. 闹钟 H：系统设置里允许 DeskPet「后台高耗电/自启动」后，创建 2 分钟后到期的提醒，锁屏等待，确认准时响铃；并试“改成八点/再晚十分钟/算了”连续修改。
7. 自主智能体 I/J：对朵朵说“元旦想去某地旅游”并给出偏好 → 一段时间后看是否被主动建议/询问；再说“改去香港”“算了不去了”，确认不再推荐旧目的地。
8. 人格/管理 K/7.8：说“以后回答短一点”“以后叫我 XX”“今天别主动打扰我”“半小时后再和我聊”“你今天还有什么没完成”“刚才为什么提醒我”，确认执行且可撤销。

## 真实问题与修复记录

1. **旁聊持续触发云端会话产生费用**：1 小时真实统计出现 22 场会话（大量旁聊触发），每场静默约 6655 输入 Token≈¥0.010，1h 估算 ¥0.184。修复：门控会话上下文预算 1800→1000 字符；连续 3 次旁聊保持安静后临时切回本地称呼词门控 10 分钟（叫朵朵仍可唤醒，自动恢复语义门控）；真实回答后清除降级；统计 `ambient_fallback`。验证：代码路径触发记录已见（Mock 路径）；真实长时间→需真人观察。
2. **stay_quiet 取消回答后服务端报 `Conversation has no active response`**：取消后服务端可能先回 response.done 再回该错误，原逻辑仅看 cancelRequested（已被 response.done 清零）。修复：`cancelGraceUntil` 3 秒宽限 + 跳过重复 cancel；日志不再出现该错误（代码修复+后续真实门控验收 keep_quiet 正常）。
3. **语义门控对工作/日常陈述误响应**：真实注入 `s07.wav`（项目分工陈述）初版模型回答“记下了…”并调用保存工具把测试内容写入真实记忆。修复：语义门控提示强化（默认安静、三情形才答、陈述句一律安静并禁止调用其他工具），提示放到指令末尾；测试记忆已按遗忘级联清理并加墓碑防复活，测试转录已清理。复测同一音频 → `keep_quiet`、`quiet_streak=1`、无回答。
4. **智能体空闲时看不到成员事件/计划**：空闲 `MemoryScopeContext.owner` 为空，按 owner 过滤的事件/计划查不到。修复：WorldState 跨成员只读查询未完成/已取消事件与计划类记忆、近 6h 新记忆计数；哈希与触发同步。
5. **智能体改主意后旧计划未停 / 取消后仍 KEEP_QUIET**：真实模型曾新建香港计划但保留旧上海计划；用户取消后仍回答“所有计划已取消”而 goals 仍 ACTIVE。修复：`goals_need_review`（与已取消/完成事件的二元组重叠）+ `goal_stale` 触发 + 提示词硬约束第 0 条 + `CREATE_GOAL.goal.supersedes` 自动中止旧计划。复测：取消后两次 tick 分别 ABANDON_GOAL 两个旧计划，`goals=[]`。
6. **explain_reminder 只看到 silent 记录**：`decision_log` 原先记录每次评估（5 分钟一次，多为 silent）。修复：仅记录非 silent 实际表达决策（含类型/分数/原因/短文本），`explain_reminder` 返回真实最近提醒。
7. **会话握手统计 `session_connect` 失真**：重连时 `connectStartedAt` 未重置，connect_ms 可被算成整场时长（P95 219s）。修复：每次 `connect()` 重置握手计时；实际握手 0.37s。
8. **vivo 锁屏提醒延迟**：实测锁屏后提醒延迟 106s，加 doze 白名单后仍延迟 39s（随屏幕唤醒才触发），确认 OriginOS 后台冻结导致；新增设置入口引导开启后台高耗电/自启动并记录；应用层闹钟触发/响铃/TTS/停止链路本身正常。
9. **模型整理改主意时的过度推断**：真实 Flash 把“改去香港”外推为“不再偏好自然景观/不再要求高铁五小时”并写入 PREFERENCE。属于模型语义判断风险，本轮未加正则；建议后续在整理提示中强化“只记录用户明确表达，不要由改变地点推导放弃既有偏好”，并在真人回归观察。
