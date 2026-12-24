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

---

# Phase 7.10～7.13（2026-12-24 续）

验收脚本：`tools/phase7/accept_p7b.py`（20/20 PASS，`tools/phase7/results/accept_p7b.json`）；真实模型评测 `tools/phase7/results/eval7_{A,B,D,E}_*.json`、`farfield_sim.json`。真机 `10AD141NKB0011G`，基线 `3c019cc`。

## 7.10 真实交互数据采集

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.10.1 | 采集基础（SQLite元数据+音频WAV+按天索引+异步写入+保留策略） | PASS | 新增 `core/capture/CaptureStore.kt`：独立 SQLite `deskpet_capture.db`（sessions/turns/events/snapshots/marks）；外部私有目录 `Android/data/com.deskpet.eyes/files/captures/{audio/YYYY-MM-DD,index/YYYY-MM-DD.jsonl}`；单线程异步写，实测平均写耗时 0.32~0.38ms/帧、write_errors=0；默认 30 天/20GB，超限优先清理已导出→最旧；`capture state/on/off/prune/retention/maxgb/export/mark/markexported/snapshot`；设置页采集总开关；升级后既有采集会话/音频保留（连续升级验证 sessions 递增、旧 s225 数据仍在） | 音频未做压缩（WAV 无损，按 30 天/20GB 管理），实际大量旁聊长期占用需持续观察 |
| 7.10.2 | 语音数据（原始/处理后/回答音频、播放与打断、唤醒前后片段、未成功唤醒有效人声） | PASS | `AudioEngine.onRawFrame` 记录增益前原始帧；`onInput` 记录上传处理后音频；`onAudio` 记录朵朵完整 24k 音频；DesktopListener `SegmentSink` 用环形预录+本地 VAD 捕获纯人声片段：`triggered`（唤醒前及首句）、`rejected_short`（短噪/未确认）、`kws_wake`（唤醒词前后）、`weak_voice`（未达门限的弱人声漏唤醒候选，仅>300ms有效且3s节流）、`noise_only`；不保存纯静音长段；Mock 会话实测产出 `s226_raw/proc/assistant.wav` 与 `seg_*.wav`；打断/停一下在事件中记录 received_bytes/written_bytes/stop_ms（`barge`、`stop_command`）；采集关闭时零开销不挂接 | 未在真实双人/电视场景长时检查磁盘增长；播放“实际播完位置”以已写字节估算（AudioTrack 无逐帧回读写指针） |
| 7.10.3 | 完整对话数据（每轮结构化记录+快照+工具+门控+记忆+耗时/Token/费用） | PASS | 每轮 payload：session/turn/index/时间戳/data_class/model/voice/prompt_hashes/gate_armed/user_text/assistant_text/repeat_question/speaker(声纹相似度+次高+分差+decision)/timings(speech_started/stopped/response/first_audio/audio_done/total_ms/first_audio_ms)/usage(服务端原始)/cost_est_cny/interrupted/error/memory_result/playback；重复内容用 `sha256:` 哈希引用 `snapshots` 表（system_prompt/tools_schema/context/persona/gate 均可 `capture snapshot <hash>` 还原）；工具调用事件（name/args/result/ok/exec_ms，敏感键脱敏）；记忆处理事件（memory_turn/memory_fail）；门控事件（stay_quiet、ambient_discarded）；错误/断线事件；不记录 API Key/凭证 | 声音播放中途精确位置未记录逐字节帧；背景旁聊中模型误回答的轮次仍会进入正式聊天历史（仅 turns==0 被门控静默的会删除） |
| 7.10.4 | 音频分析数据（VAD/KWS/音量/增益/削波/唤醒/声纹/时间线/回声与疑似） | PASS | `RuntimeStats` 既有事件 + 新增 `kws_wake/voice_segment/weak_segments/speech_reject` 统计；片段 meta 含 raw_peak/peak/gain/noise/threshold/rms_ratio/latency/outcome/weak_ms；KWS 命中记录 keyword/raw_peak/gain/threshold/score=UNKNOWN（sherpa 不暴露分数，标 UNKNOWN 不伪造）；`voice desktop state` 展示 VAD/拒绝/弱人声/KWS命中/帧数；`capture export` 含全部 events 与时间戳可还原一次完整交互 | 真实播报期间回声/双讲数值仍主要依赖 AudioEngine 诊断，未全部结构化进采集事件 |
| 7.10.5 | 存储导出（增量ADB脚本、去重、断点续传、完整性、按日期归档、禁止自动上传） | PASS | `tools/phase7/capture_tool.py export`：按索引文件大小增量拉取（变更才整文件更替）、扫描 session_end/segment 音频引用、先比对本地 size/manifest sha1 跳过已传、先拉 `.part` 再校验大小与 RIFF 头后原子替换、失败列表、成功后 `capture markexported`；首次导出 15 文件 0.9MB；修复后全量增量 49 文件 10.8MB、refs=70、failed=[]；归档默认 `D:\Codex\22-手机宠物-data\capture_archive`（仓库外、不入 Git） | 索引文件变更采用整文件重拉（当前体量小）；断点续传为文件级重拉（大文件未做字节区间续传） |
| 7.10.6 | 数据分类与标记（真实/自动/Mock/注入/调试/评测；背景旁聊隔离；单次标记；自然语言差评） | PASS | 数据分类 real/auto_test/mock/audio_inject/debug/eval_real：`startMock`→mock、调试触发→debug、`voice inject`→audio_inject 并可更新会话分类、KWS调试唤醒→debug；语义门控 turns==0 被 stay_quiet 静默时：**不执行记忆写入、删除正式聊天记录中该转录**（`ambient_discarded`，修复了此前测试音频/旁聊可能写入真实记忆的问题），只保留采集样本；`capture mark <label>`、工具 `mark_feedback`（提示词引导“刚才回答得不好/听错/答错/记错/认错人”调用并关联最近回答）、PC `capture_tool.py mark`；实测标记写入并在本地 list 显示 `MARK:poor_quality` | 8 类标记目前为标签集合，UI 无集中查看页（PC 端均可查） |
| 7.10.7 | PC 查询/回放/标记/导出 | PASS | `capture_tool.py`：`export / list / show <turnId|last> / play <turn> [--kind assistant|raw|proc] / mark / snapshot <hash> / stats`；实测 list 输出时间/数据分类/状态/模型/用户句/回答/标记；归档外置 | `play` 依赖 Windows winsound，未做 GUI 波形/时间轴回放（保持轻量） |
| 7.10.8 | 性能与存储影响 | PASS | 采集写盘单线程异步，实测平均 0.32~0.38ms/帧、队列深度 0、write_errors=0；采集期间桌面监听帧率/MIC 无下降（`voice desktop state` 正常，Mock 会话响应与时延不变）；11 场采集（含 20 段语音片段）本地 used_mb≈11MB（其中含多段 3~10s 音频）；设备现有存储余量充足（系统可用 5.6GB/总 11GB），默认上限 20GB 目前不触发清理 | 长时间真实使用（每天数小时电视/聊天）下的磁盘与 CPU 微增未做 7 天测量；建议首周观察 `capture state` used_mb |

## 7.11 单次“朵朵”自然唤醒

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.11.1 | 现有KWS模型/词表/阈值检查与单次“朵朵”优化 | PASS | 现有 sherpa-onnx KWS（zipformer 3.3M int8，41 条口语词表）；两字“朵朵”关键词阈值由 `#0.58` 调整为 `#0.48`（7.11 召回优先）；新增 `desktopKwsEnabled/desktopKwsKeywords/desktopKwsThreshold(0.20)/desktopKwsScore(1.5)` 可动态调整（`voice desktop kws on|off|threshold|score`），词表支持每词 `#阈值` | 阈值 0.48 为经验值，需用 7.10 采集的真实唤醒/误唤醒样本继续离线优化（本轮不自动改参） |
| 7.11.2 | 与VAD复用同一麦克风流（不新增采集器/不抢麦克风） | PASS | `WakeWordEngine.prepareShared/feedShared/releaseShared`：共享同一 KeywordSpotter 与 stream，由 `DesktopListener` 每 100ms 喂入已做软件增益的 16k PCM16；单次“朵朵”与“朵朵，帮我查一下天气”在真机共享路径（`voice kws feed`）均命中 `朵朵`；离线 TTS 回放：原声/衰减到 -18dB 均可命中（AGC 后重新得到规范“朵朵”），-12dB+10dB SNR 噪声下“朵朵朵朵/你好朵朵/朵朵在吗/朵朵帮我查一下天气”可命中（单次“朵朵”在该强噪声条件下漏检，标记录待优化） | 真实家庭环境（真人/电视/远距离）唤醒率、误唤醒率需真人及后续采集数据评估 |
| 7.11.3 | 交互：单叫回应/连续指令不重复应答/重复呼叫只触发一次/优先于门控/保留无唤醒词 | PASS（逻辑+Mock/真实路径验证） | 新增 `WAKE_INTERACTION_HINT` 提示：只叫名字自然回应“嗯？/我在呀/怎么啦”后聆听；名字后直接跟问题/请求则直接回答不重复应答；KWS 命中设 `wakeNameConfirmed=true` → 本次会话 `gate_armed=false`（优先于语义门控/噪声降级），并清除降级窗口；KWS 命中后 `holdMode` 缓冲首句（最多 3s）随会话补发；冷却 700ms + 会话期间不再喂 KWS → “朵朵朵朵”只触发一次；`voice kws wake mock` 实测 gate_armed=false 且进入会话/连续交流，停止后恢复 VAD 监听 | 真人只叫“朵朵”听“嗯？我在呀”的实际听觉体验、首句完整性（≥1s 连续指令）需真人测试 |
| 7.11.4 | 避免播放自身名字时唤醒自己 | PASS（架构保证） | KWS 仅在 `DesktopListener` 空闲监听（LOCAL_LISTENING）运行；开始云端会话/主动 TTS/闹钟响铃时停止本地监听并 `releaseShared`，播放期间不运行 KWS | 实时会话播放期间本地 VAD 回声复发仍由既有 barge 门控控制（本阶段未改动） |
| 7.11.5 | 唤醒数据记录（置信度/后续对话/疑似误触发/漏唤醒） | PASS | KWS 命中写入采集事件 `kws_wake`（keyword/raw_peak/gain/threshold/score=UNKNOWN）+ RuntimeStats `kws_wake`；唤醒前后音频片段 `kws_wake`；后续对话完整采集；弱人声/拒绝片段用于漏唤醒候选；`suspected_false_trigger`/`keep_quiet` 记录疑似误触发/误响应 | 真机真实距离/音量/多场景唤醒率测试未做（仅 TTS+离线衰减回放，不能替代真人远场） |
| 7.11.6 | vivo真机验证不同距离/音量/连续指令/重复呼叫 | PARTIAL | 连续指令/重复呼叫/单次命中的共享路径与 Mock 会话流程已验证（`accept_p7b` PASS）；PC 扬声器播放尝试未触发（PC 音频未达手机麦克风，kws_hits=0，环境原因）；TTS 衰减离线回放完成 | **需真人做 0.3/1/2/3m 距离与不同音量测试**；PC 音频回放设备链路不可用（未增加虚拟声卡依赖） |

## 7.12 对话智力评估与模型优化

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.12.1 | 检查实际生效对话链路与模型输入 | PASS | 采集快照可还原实际生效系统提示词（v2 后 `PROMPT_BUILD chars≈3845~4000`，含 time/persona/ctx/tools/wake_hint/gate；工具 Schema 独立快照）；定位“不够聪明”的主要原因：(1) 旧提示词强制“1~3句话”+人格“回答保持简短口语”+门控强安静 → 回答短、浅、敷衍（A方案平均输出 43.9 Token/题，很多只有一句话）；(2) 默认 auto 在 flash 与 omni 两个模型间轮换，质量/表现不一致；(3) 当前问题记忆检索在最终转录后才刷新，模型开始回答时可能还没用上相关记忆（已改为识别预览阶段 700ms 节流提前刷新 + 长期偏好/计划常驻上下文）；(4) ContextBuilder 历史/摘要预算 1000~1500 字符，长对话可能截断（保持轻量，未扩增）；(5) 工具可用且被提示词约束必须调用，未见工具不可用或 Schema 冲突。 | Token 级“实际收到的输入”已快照保存，未做逐 Token 解码核对；记忆未命中场景仍需通过采集数据分析 |
| 7.12.2 | 模型/API 实际可用性调查 | PASS | 文本模型真机探测：qwen-flash/qwen-plus/qwen-max 全部可用（320~684ms 极小请求），qwen-turbo 返回 404 Model not exist（保持从推荐/兜底移除）；实时模型探测：`qwen-audio-3.1-realtime-plus` 会话握手成功进入 LISTENING；`qwen-audio-3.1-live` 不在实时 WebSocket 目录且本地校验拒绝，按既有结论（Live 使用不同协议）不作为当前接入方案；`qwen3.8-omni-flash-realtime` 为历史已验证可用；当前账号未新增其他供应商 Key（保留 SiliconFlow/DeepSeek 扩展位） | qwen-audio-3.1-realtime-plus 未做真实语音质量/延迟完整付费对比；qwen-audio-3.1-live 的官方任务委派机制未接入（本轮未获取到可复用的现有协议接口，不虚构） |
| 7.12.3 | 20题代表性对话质量对比（A当前提示词/B优化提示词/D高能力文本/E后台专家+朵朵口吻） | PASS | `tools/phase7/eval7_cases.json` 20 题覆盖闲聊/共情/多轮/隐含意图/记忆关系/规划/技术/逻辑/观点/纠正/反问/诚实未知；真机 LlmGateway 调用（脱敏文本+统一家庭背景资料）：A(qwen-flash+旧提示词) 20/20、avg 780ms、总输出 877 Token、估算 ¥0.0021；B(qwen-flash+新提示词) 20/20、avg 2276ms、输出 4398 Token、¥0.0079；D(qwen-plus+新提示词) 20/20、avg 7534ms、输出 6319 Token、¥0.0194；E(qwen-plus+后台专家口吻) 20/20、avg 7175ms、输出 6008 Token、¥0.0194；原始回答见 `results/eval7_*.json`，典型对比 c05/c10/c13/c17 见 `tools/output/raw/p7b_eval_report.txt`。人工观察：B 明显比 A 有判断、有结构、能结合偏好给出可执行建议（如 c10 分 JDK7/JDK8、c13 明确指出剩饭风险并给替代、c17 给具体两地+预算）；A 常一句话带过且遗漏关键信息；D/E 更深入但更啰嗦、且在未查工具时编造具体票价/气温/“我刚查了”等事实（已在提示词 v2.1 增补“不得编造具体数据/我刚查了”约束）。未做自动主观打分，避免伪造质量结论 | 评测为文本转录对比，不是音频端到端；未测 qwen-audio-3.1-realtime-plus 与 omni 的逐题质量；E 方案为文本模拟“专家+朵朵口吻”，非真实双模型链路 |
| 7.12.4 | 优化模型选择原则与默认模型 | PASS | `ModelRouter` 调整：从“免费额度轮换优先”改为质量优先——auto 固定主选 `qwen-audio-3.1-realtime-flash`（smart_turn_v2 语义轮次、Function Calling、中文自然度、速度与成本综合最优），不再为消耗免费额度在差异明显的模型间切换；保留手动 `voice model <id>` 与完整模型目录/回退；`voice model auto` 返回 preferred_auto | 若后续实测某模型明显更优可直接手动切换并调整 `PREFERRED_AUTO_MODEL`；主选额度耗尽后的降级策略仍由手动/后续配置决定（当前价格与另一免费模型同档，固定使用影响可控） |
| 7.12.5 | 快慢思考/后台强模型委派评估 | PASS（评估后不引入双模型架构） | 依据 7.12.3：新提示词 + 默认实时模型已明显改善回答质量/判断/建议；D/E 强文本模型虽在专业知识上更深，但平均 7.5s（比 B 慢 3.3 倍）且出现具体数据编造风险；按“如果评测证明只需更换默认模型或优化提示词，直接采用简单方案，不强制开发双模型架构”，本轮未新增 `ask_expert` 工具/固定分类请求/关键词复杂度规则，仅保留既有 `LlmGateway.complete` 供后续需要时复用；官方 Live 任务委派未接入 | 复杂专业问题若真人体验仍不足，可在后续以“模型自主调用工具”的方式接入强文本模型（复用 ToolExecutor/LlmGateway，仅模型判断需要时调用） |
| 7.12.6 | 回答风格目标与提示词落地 | PASS（提示词/迁移+评测） | 新 `DEFAULT_SYSTEM_PROMPT`（v2.1）：强调理解真实意图、有自己判断不盲从、结合背景给针对性建议、简单简洁/复杂可深入、诚实未知+工具查询、不编造具体数据、不说“我刚查了”、语音输出禁用星号/井号/emoji/表格/项目符号、避免客服腔/机械复述/每次追问/复述名字；`PersonaEngine` 默认风格由“保持简短口语”改为“日常闲聊简短、复杂问题按需讲清讲深入”；`VoiceSettings.migratePromptV2` 自动迁移旧默认/早期v2默认、不覆盖自定义提示词（实测 `PROMPT_MIGRATED_V2`，快照含“不要出现星号*”）。 | 新提示词下真机实时语音的音色/语气与回答长度体感需真人对话验证 |

## 7.13 远场拾音与自然发音适应性优化（P0）

| # | 任务 | 状态 | 证据 | 遗留 |
|---|------|------|------|------|
| 7.13.1 | 未响应原因分层诊断 | PASS | 分层诊断数据：`voice desktop state`（threshold/rms_ratio/rejects/weak_segments/kws_hits/frames/peak/raw_peak/gain/noise/threshold_now/last_trigger）、RuntimeStats `speech_trigger/speech_reject/kws_wake/voice_segment/keep_quiet/suspected_false_trigger/unresponsive`、CapturStore events/segments（触发/短噪拒绝/弱人声/噪声/唤醒）、turns 状态（answered/keep_quiet/interrupted/session_stop）；`accept_p7b` 验证字段可用；此前测试也直接定位出“旁聊持续触发→保持安静”“语义门控误答”等无响应/误响应原因 | 目前原因由组合事件推断（未做单一枚举 `no_response_reason` 聚合统计），PC 查询可人工关联时间线 |
| 7.13.2 | 远场拾音优化（音源/增益/噪声底/VAD/上传链路一致性） | PASS（离线回放+参数落地） | 发现并修复两个根因：(1) DesktopListener RMS 门限 `0.22×absThr` 对远场弱人声过严 → 改为可调 `rmsRatio=0.12`；(2) AGC 对 raw≥45~60 的持续背景噪声也放大，导致噪声底抬高、强噪声下 VAD 完全失效 → DesktopListener 与 AudioEngine 均改为“仅放大显著高于原始噪声底（>max(45, floor×2.2)）的帧”；离线回放（真机同一套代码）对比：修复前 -12dB+10dB SNR 噪声全部 0 检出，修复后 `chat_work` 6 窗、`ask_time` 1、`kws_duoduo` 1、`chat_breakfast` 5 检出；纯静音/轻噪声/室内噪声 5s 均 0 误触发（阈值 0.06/确认250 同样 0 误触发）；默认桌面 VAD 门限 0.08→0.06、确认 300→250ms（自动迁移旧默认）；上传 AudioEngine 自然配置噪声底门控 + 增益上限 8→24、目标 6000→7000（远场 raw 50~150 可被放大）；新增 `farfield` 实验 profile（VOICE_RECOGNITION+32x/8000+云端 VAD 0.25）供真机 A/B 与回退；本地 VAD/KWS/声纹/上传分别使用适合自身的预处理（VAD/KWS 共用已增益处理流；声纹复用上传/采集帧） | 真实远距离拾音音量/音源 A/B（VOICE_COMMUNICATION vs VOICE_RECOGNITION）需真人+真机实测；离线衰减+白噪声不能替代真实房间混响/手机方向/麦克风硬件差异 |
| 7.13.3 | 自然发音适应性（音量/语速/音调/方向/两位成员/自然叫法） | PARTIAL | TTS 语料（正常语速/多短句）衰减 -24dB 纯衰减仍可被 VAD 检出（AGC 作用）；-12dB+10dB SNR 噪声可检出；单次“朵朵”在 -18dB 可 KWS 命中；不同叫法词表 41 条覆盖朵朵/朵朵朵朵/你好朵朵/朵朵在吗/朵朵帮我…；`kws_weather` 首句完整缓冲交接；但语速/音调/侧对/站立/两位真人发音差异未做样本回放 | 需要用 7.10 采集的真实语音（不同成员/距离/音量/发音）做离线回放筛选阈值，再进行真人体验 |
| 7.13.4 | 避免声纹限制正常交流 | PASS（代码+链路） | 声纹仅用于身份归属/记忆/留言权限：UNKNOWN 不影响 VAD/KWS 唤醒与云端对话（KWS 路径 `gate_armed=false`；VAD 路径语义门控不依赖声纹）；记忆在身份未知时走待归属/延迟写入而不是丢弃；`speaker_min_speech_ms=1200` 只影响识别不阻断聊天；`identityFresh` 仅限制私人留言查询（accept7 已验 unknown_speaker） | 真实低置信/UNKNOWN 下多轮对话体验需真人确认；身份未知时语义门控是否过度保守待观察 |
| 7.13.5 | 远场目标与验收（距离/音量/召回/误唤醒/有效回答率） | PARTIAL | 离线回放通过了“衰减+噪声”初筛与纯噪声 0 误触发；`accept_p7b` 20/20 含远场参数/噪声/衰减检测；KWS 共享路径单次与连续指令命中 | **未完成真人 0.3~5m 距离、不同音量/朝向的完整指标统计**（人声检测率/唤醒成功率/声纹识别率/首句完整率/有效回答率/误唤醒）；需要一次集中真人距离测试（见下表） |
| 7.13.6 | 真实数据持续优化与配置回退 | PASS（工具/配置就绪） | 采集音频保存 raw（增益前）/proc（增益后）双路，可用于后续离线批量对比不同增益/VAD/KWS 参数；`voice desktop sim` 支持阈值/确认/rmsRatio 参数扫描；`farfield_sim.py` 生成衰减/加噪变体并真机回放；旧配置可回退：阈值/确认/增益在设置与 `devconfig`/调试命令可调，AudioProfile 保留 natural（已调优）与新增 farfield、baseline 等；`releaseShared` 保证 KWS 可释放回退到纯 VAD/称呼词门控 | 批量参数优化尚未用真实 7.10 录音跑（当前仅 TTS 模拟）；未训练新模型（本阶段不做） |

### 7.10–7.13 真人集中最小清单

1. **唤醒与远场（7.11/7.13）**：手机横放桌面支架，分别在 0.3m / 1m / 2m / 3m 用正常音量、小声、偏快/偏慢语速叫“朵朵”“朵朵在吗”“你好朵朵”“朵朵，帮我查一下天气”，记录是否唤醒/首句是否完整/回答是否到出声；同时让电视或两人在旁聊天 1–2 分钟看是否误唤醒/误应答。查看 `capture state` 或 PC `capture_tool.py list` 中的 `kws_wake/weak_voice/keep_quiet` 样本。
2. **单叫与连续指令体验（7.11）**：只叫“朵朵”应听到“嗯？/我在呀”，随后直接提问能连续回答；叫“朵朵朵朵”只应答一次；“朵朵，帮我查一下天气”应直接查天气，不先说“我在”。
3. **回答智力体感（7.12）**：问 3–5 个之前觉得答得不好的问题（可参考 `eval7_cases.json` 的 c05/c10/c13/c17），确认新提示词下更有判断、更贴合背景；若仍不满意，可试 `voice model qwen-audio-3.1-realtime-plus` 对比（注意单价更高）。
4. **反馈标记（7.10）**：遇到答得不好时说“朵朵，刚才回答得不好”，确认系统标记到对应回答（PC `capture_tool.py list` 显示 MARK）。
5. **采集导出与隐私确认（7.10）**：确认两件事：设置页“交互数据采集”状态符合预期；电脑归档目录 `D:\Codex\22-手机宠物-data\capture_archive` 仅在本机、不提交 Git。
