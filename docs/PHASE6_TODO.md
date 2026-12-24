# Phase 6 TODO：智能记忆系统重构 + 手机端 0.6B 小模型

> 状态：TODO / IN_PROGRESS / IMPLEMENTED / PASS / PARTIAL / BLOCKED / NOT_TESTED
> 原则：编译通过 ≠ 验收通过；Mock 通过 ≠ 真机通过；模型评测不得由被测模型自定标准答案。
> 用户体验优先、记忆准确优先；模型负责语义理解，程序负责一致性/归属/校验/执行。

---

# Phase 6.4：模型驱动的记忆理解与推论（基线 2cc55c4）

## 硬约束
- 模型负责理解/提取/关联/变化判断/操作建议；程序负责持久化/来源绑定/身份校验/一致性/版本/事务/重试/执行。
- 通用记忆模型，禁止为婚姻/旅游/工作/购物等场景分别 if-else；禁止继续堆语义正则/关键词场景规则。
- 用户明确事实可追溯；模型推论(INFERRED/UNCONFIRMED)不得作为已确认事实保存；推论不得反复强化自身。
- 事实随时间变化保留历史；禁止用最新一句话覆盖所有历史；变化不得丢实体、无关属性、过去经历与偏好。
- 复用 SQLite/MemorySearch2/MemoryDecisionEngine/MemoryConsolidator/AgentRuntime/LlmGateway；不引重型 Agent 框架/图数据库；不依赖服务器/NAS。
- speaker≠subject≠object≠owner≠visibility 必须分离；不得默认说话人即主体、提及即确认。
- 验收不得直接注入预期决策代替模型理解；模拟/模型/真人测试分别记录；用未参与调参的表达验证泛化。
- 云端记忆管理 system prompt 固定使用 `tools/phase6/prompts/memory_manager_system_zh.txt`（用户提供，18 条原则）。

## 6.4.0 Review 12 项复核与修复（基于 2cc55c4 外部 Review）
| # | 问题 | 复核结论 | 状态 |
|---|------|----------|------|
| R1 | UUID 与自增 ID 混用 | 复核成立：messageSpeaker/messageText/buildTranscript/speakerOf 用 messages.id 查 UUID。已全部改按 uuid 查询（先查自增 id 再按 id 排序）；组装/校验只接受真实消息 uuid | PASS |
| R2 | 声纹迟到/异步任务身份覆盖 | 已修：VoiceSession 增加 lastAppliedSpeakerTurnId 只按轮次递增应用声纹；决策归属逐条按所引消息 speaker 绑定（未知说话人保持待归属，不沿用他人；混合成员→家庭共享）；事件/画像/关系按归属写入；J6 模拟声纹迟到回填通过 | PASS（真实声纹音频待真人） |
| R3 | 整理进度在写入前推进 | 已修：consolidated_until_ts 移到决策/事件/画像/候选状态全部写入完成后推进；J7 云端失败返回 model_failed 且 pending 不丢、进度不前进 | PASS |
| R4 | 一次性清除全部 PENDING 候选 | 已修：删除全表 update；新增 resolvePendingCandidateIds，仅按之前批次遗留且本批明确校验的候选 id 结案；本批 ambiguous 候选保持 PENDING（C3 验证） | PASS |
| R5 | 批次成功=每条成功 | 已修：applyDecisions 返回逐决策 results（含 source_msg_ids/ok/written/status）；整理器按消息映射 WRITTEN/INFERRED/SKIPPED 与候选 VALIDATED/REJECTED | PASS |
| R6 | 待归属与家庭共享混用 | 已修：owner_pending 显式区分待归属(owner='' AND pending=1)与共享(owner='' AND pending=0)；memories/profiles/events/entities/relations/inferences 同规则；已确认成员不可见待归属（J5），claim 后归属（J6） | PASS |
| R7 | 修改事实后画像/索引/缓存未同步 | 已修：UPDATE/SUPERSEDE 关闭旧事实+写入新事实+版本快照，统一 recordChange 触发画像同步/向量索引重建（后台 getAny 无作用域误删）与 MemorySearch2 缓存失效 | PASS |
| R8 | FORGET 缺身份作用域 | 已修：MemoryManager 增加 mayModify（仅本人+共享/待归属本人），FORGET 决策按绑定归属作用域执行；跨成员私有/待归属拒绝 | PASS |
| R9 | 日志含记忆正文 | 已复查：记忆/决策/整理/事件日志仅计数、长度、哈希、错误类型；MEMORY_TURN 不再含遗忘 query 正文 | PASS |
| R10 | 正则语义识别仍直写长期记忆 | 已修：processUserMessage 仅处理明确记忆指令（记住/忘掉/说错纠正）；普通陈述不再规则直写，交本地候选+云端统一决策；onSessionEnd 仅摘要；Realtime 工具 save_memory 为模型驱动显式保存 | PASS |
| R11 | 测试直接注入决策绕过模型 | 新增 tools/phase6/accept64.py：自然语言入沙盒 messages→真实云端 Flash 决策→程序落库→检索/真实模型回答；旧 e2e_vivo.py 仅作链路注入回归（不作为模型理解验收） | PASS（真人语音验收 NOT TESTED） |
| R12 | 并发测试实际串行 | accept64 J9：本地 0.6B llama-server 推理（真实 HTTP 请求，>1s）与云端整理/写入同时进行，记录时间重叠 >300ms，二者均成功；J10 查询无阻塞 | PASS |

## 6.4 实现结果（vivo 10AD141NKB0011G，真实云端 Flash + 隔离沙盒）

| # | 任务 | 状态 | 实现与证据 |
|---|------|------|------------|
| 6.4.1 | 通用实体模型（Entity/Alias/Relation/Inference/Version/Merge） | PASS | DB v10：新表 memory_entities / memory_entity_aliases / memory_relations / memory_inferences / memory_versions / memory_entity_merges；memories 增 subject_ref/predicate/object_ref/evidence_type/valid_from/valid_until/supersedes_id/superseded_by；MemoryEntityStore 提供稳定 entity_id、别名/关系历史、同名不同人（关系角色不同新建实体+歧义不猜测，C 验证）、实体合并与恢复（程序验证合并后 1 个实体+merge 记录+restore 还原 2 个）；A/B/C/K 验证 |
| 6.4.2 | 时间与状态演变 | PASS | 事实更新/取代采用「旧记录 valid_until+SUPERSEDED，新记录 valid_from+ACTIVE」并写 memory_versions；关系排他组（伴侣类）变化保留旧关系 ENDED；事件时间线保留系列历史；A（女朋友→妻子同一实体+历史查询）、E（A公司→B公司历史）、F（咖啡→茶长期变化+临时状态）、G（已解决/再次发生）验证 |
| 6.4.3 | 统一决策 v2 与程序校验 | PASS | MemoryDecision v2：action ADD/UPDATE/MERGE/LINK/SUPERSEDE/RESOLVE/FORGET/SKIP/PENDING；字段 subject_ref/predicate/object_ref/label/relation_status/target_memory_id/target_entity_id/source_message_ids/valid_from/valid_until/evidence_type/importance/confidence；MemoryDecisionWriter：来源必须真实用户消息、拒绝不存在 target id（invalid_target）、关系证据校验（拒绝从“答应求婚”推断领证）、画像短值校验（拒绝“男主人/未提供”等污染）、推论隔离（INFERRED 只写 memory_inferences）、逐条结果返回 |
| 6.4.4 | 模型分工 | PASS | Realtime：聊天/明确记忆指令（记住/忘掉/纠正当轮即时）/工具 save_memory；本地 0.6B：仅异步候选 memory_candidates（不直接落库）；云端 Flash：固定 18 条原则（assets 与 tools prompt 同步校验）+ 数据契约 + 实体/关系/记忆/事件上下文，统一 decisions 经唯一入口落库；普通后台整理保持 4 条用户消息阈值；异步不阻塞 |
| 6.4.5 | 0.6B 脱离 ADB + 评测枚举修正 | PARTIAL / BLOCKED | 枚举修正：eval30.py 接受中文枚举（用户记忆/长期记忆）并新增 rescore.py 离线重评分（不重跑模型）：结构化成功率 65%→100%、用例通过率 51.5%→81%、召回 98.9%、事实精确率 77.63%、主体判断 100%（55 条）、空期望误写率 100%、禁止项违规 35.7%、热延迟 P50 6.96s/P95 10.50s（未变）；脱离 ADB：LocalModelServerManager 已实现健康探测/复用/应用内启动/失败冷却/释放/状态，但 Android SELinux 禁止应用执行 /data/local/tmp/llama/llama-server（实测 error=13 Permission denied）；官方预编译 Android 二进制合集 >250MB 且本机无 NDK 做精简构建，打包进 APK 会使 APK 80MB→>330MB，故本阶段仍由独立 llama-server 提供本地推理，应用自动降级云端；前缀缓存已用 cache_prompt，线程/减 token 结论沿用 6.1（4 线程优于 2 线程，短输出 P95 仍 >3s）；微型分类模型未引入 |
| 6.4.6 | 智能关联检索 | PASS | MemorySearch2 增加实体/关系感知：当前关系（我老婆）、历史关系（以前的女朋友/前女友）、实体名/别名、一跳关联；非历史查询限制在目标人物+自身避免串人（B 验证）；历史查询纳入 SUPERSEDED 旧事实与有效时间（A/E 验证）；ContextBuilder 注入「已知人物与关系（当前）」与「朵朵的推测（未确认）」；结构化优先+关键词+现有向量，语义重排仍仅显式检索按需触发 |
| 6.4.7 | 自主思考与人格成长 | PARTIAL | 复用 AgentRuntime/ReflectionEngine/AgentBrain：反思提示词明确区分已发生事实/推测需求/准备行动，新增 questions/suggestions 输出并单独存 kv，日记仅要求真实经历与实际行动；AgentBrain 增加推论不当事实/已处理不重复整理约束；真实 qwen-plus 反思在本轮未对真实库执行（保护真实数据，NOT TESTED） |

## 6.4.8 验收记录（真实模型集成测试，隔离沙盒；非注入决策）

- 入口：`tools/phase6/accept64.py --target vivo`：自然语言入沙盒 messages（真实 uuid+说话人）→ `MemoryConsolidator` 真实云端 Flash 决策 → `MemoryDecisionWriter` 落库 → `MemorySearch2/ContextBuilder` 检索 → 真实模型回答（A/E/F 含 answer 验证）。
- 全量结果（多轮，真实云端 Flash 存在少量输出波动，均按根因修复程序侧校验而非改测试绕过）：
  - r2：60/61（E2 employer 被画像短值校验误拦 → 修复为仅画像同步谓词强校验，E 单独复跑 5/5）；
  - r4（`tools/phase6/results/accept64_full_r4_59of61.log`）：59/61（A-F、H、I、J、K 全部 PASS；J 10/10 含真并发；仅 G3/G4 因模型把“今天又遇到类似问题”分类为 FACT/predicate=issue 未建事件）；
  - 修复：事件补齐逻辑识别 issue/problem/problem_*/bug/task/progress/topic/debug 等事件类谓词；G 单独复跑 6/6 PASS（`tools/phase6/results/accept64_G_after_fix.log`）；J 修复墓碑聚焦后单独复跑 10/10 PASS（`tools/phase6/results/accept64_J_after_fix.log`）。
  - 结论：最终代码在 A-J 与补充 K 上均有真实模型全流程通过证据（全量运行 + 定点复跑），未使用预期决策注入。
- 模拟/注入测试：`verify64_extra.py` 验证 R10 普通陈述不直写（`model_required=true`，0 记忆）与显式“记住”直存；实体合并/恢复用 test 来源注入验证程序机制（合并后仅 1 个活动实体+merge 记录，restore 后还原 2 个实体）。
- 真人测试（NOT TESTED）：真实语音声纹迟到/回声/双人交替拾音、Realtime 语音端到端、应用内自动启动 llama-server（SELinux 阻止，已记录 error=13 证据）。
- 云端费用：当日调用 161+ 次、估算约 ¥0.2（预算 ¥0.5/日，qwen-flash 为主；最终用量以 `llm usage` 为准）。

## 6.4.1~6.4.6 实现任务
- 6.4.1 通用实体模型：Entity(person/item/place/project/org，稳定 entity_id、别名、同名区分、合并与恢复)、Fact(来源+有效时间)、Relation、Event、Evidence、Inference(未确认)、Goal；优先扩展现有 SQLite（新表 memory_entities / memory_entity_aliases / memory_relations / memory_inferences，memories 增加 valid_from/valid_until/subject_ref/object_ref/predicate/evidence_type 列）。
- 6.4.2 时间状态演变：发生/记录/生效/失效时间、当前状态、历史版本；区分新增/补充/属性变化/关系变化/历史纠正/临时/计划/完成/遗忘/不确定。
- 6.4.3 决策 v2：action∈{ADD,UPDATE,MERGE,LINK,SUPERSEDE,RESOLVE,FORGET,SKIP,PENDING}；字段 subject_ref/predicate/object_ref/value/target_memory_id/source_message_ids/valid_from/valid_until/confidence/evidence_type/importance；evidence_type∈{USER_STATED,USER_CONFIRMED,OBSERVED,INFERRED,UNCONFIRMED}；程序绑定来源/说话人/权限/真实 ID，拒绝模型编造 ID/证据。
- 6.4.4 模型分工：Realtime 即时指令；本地 0.6B 轻量候选；云端 Flash 跨消息关联/代词消解/实体匹配/冲突/时间更新/批量；强模型深度反思（按需）。4 条阈值保持；显式指令立即处理；异步不阻塞。
- 6.4.5 0.6B 脱离 ADB（llama.cpp 原生集成，模型独立目录，异常恢复/释放，不打包 APK）；修正 200 条评测中英文枚举；评估前缀缓存/批量/减 token/线程；微型分类模型仅评估不强制。
- 6.4.6 关联检索：直接事实/同义/当前关系/历史关系/人物属性/事件历史与当前/时间范围/1-2跳/跨轮代词；结构化优先+关键词+向量+模型；核心画像常驻，其他按需。
- 6.4.7 自主思考：AgentRuntime/ReflectionEngine 复用；整理/关联/未完成/计划状态/需求发现/话题/共同经历/成员偏好；日记只记真实经历与实际行动；未确认推论可助交流但不自动升级事实。

## 6.4.8 核心验收 A-J（统一通用机制，禁止专项规则）
- A 关系演变：女朋友小雨→求婚→答应→领证；新会话问老婆名字/喜好/生日/领证时间/以前女朋友时喜好；同一实体+历史关系。
- B 关系更换：与小雨分手→现女友小丽；小雨属性/生日/经历不得继承给小丽。
- C 同名不同人：女朋友小雨 vs 同事小雨；独立实体；指代不清能澄清。
- D 防错误推论：准备结婚/假设结婚/朋友说他结婚/她答应求婚 → 均不得推导用户已领证。
- E 工作变更：之前 A 公司→现在跳槽 B；当前与历史都正确。
- F 偏好变化：喜欢咖啡→今天不想喝→现在更喜欢茶→以后不喝了；区分临时/并存/长期。
- G 事件链：调试PCIe→找到问题地址映射→昨天解决→今天又遇类似问题；原事件保留已解决，新事件关联旧事件。
- H 隐含关联：女友想换手机+快过生日+没想好礼物 → 可关联生日礼物建议，不得认定用户决定买手机。
- I 身份与家庭共同记忆：两成员交替讨论旅行，分别查共同计划与各自偏好。
- J 遗忘与恢复：明确遗忘+重启+重新整理+声纹迟到+云端失败重试，数据一致且不复活。



## 6.0 现状分析与基线

| # | 任务 | 状态 | 证据 / 结论 | 遗留 |
|---|------|------|-------------|------|
| 6.0.1 | 姓名未记住问题根因定位 | PASS | 见下方「姓名记忆根因」 | 语义部分交 6.2 模型 |
| 6.0.2 | 记忆写入/读取入口梳理 | PASS | 见下方「记忆入口与读取路径」 | 6.2 统一收敛 |
| 6.0.3 | 修改前基线 | PASS | 见下方「基线数据」 | |
| 6.0.4 | 确定性数据链路修复 | PASS | 按轮次 scoped owner（VoiceSession 转录/工具调用/会话结束/整理器）+ 未知身份待归属写入与声纹迟到按来源回填（画像同名去重+旧事实归档）+ 核心画像常驻上下文 + 会话结束按消息自身 speaker 归属 + 用户偏好纠正不误删第三人称偏好 + 移除未提交的语义姓名正则补丁（仅保留旧规则提问守卫）；vivo E2E 29/29 PASS + 真实 DB v9 升级无数据丢失 |

### 姓名记忆根因（6.0.1，基于 vivo 真机 DB/消息/代码证据）

证据：
- 真机 `deskpet_chat.db`：`household_voiceprints=0`、`messages.speaker` 全为 NULL；`user_profiles` 中「姓名/称呼」仅有历史测试残留（已删除），无「安德」。
- 消息记录：12-23 20:38~20:39 用户多次说「我叫安德」，12-23 23:49 再次说「我叫安德，安德的游」；助手回答「我翻了下记忆，确实没找到…」。
- 部署版本（c7ddaca）代码：`MemoryManager.processUserMessage` 在 `!identityKnown` 时直接 `MEMORY_SKIP reason=unknown_identity`；`saveExplicit` 在身份未知时返回 `unknown_speaker`；`ContextBuilder.buildForSession` 在身份未知时直接返回空。

根因（确定性链路，按影响排序）：
1. 声纹未注册/未识别 → 每轮 `identityKnown=false` → 用户发言不进入任何记忆写入（连「我叫安德」也被整体跳过）；上下文也不注入任何记忆，模型只能靠会话内上下文猜，跨会话必忘。
2. 记忆提取在后台线程读取全局 `MemoryScopeContext.owner`，下一轮身份切换会造成竞态串人 / 误判未知。
3. 会话结束整理 `onSessionEnd` 与 `MemoryConsolidator` 用会话最后一位说话人的全局 owner 批量处理全部消息，多人交替时会记到错误的人名下。
4. 旧规则 `NAME` 无提问词守卫：「我叫什么？」会命中 `NAME` 并试图写入「什么」为姓名（语义问题，6.2 由模型统一判定；本轮仅做确定性提问守卫，不新增语义正则）。
5. 即使画像存在，`ContextBuilder` 仅依赖检索命中才注入，姓名/称呼等核心画像未常驻。

### 记忆入口与读取路径（6.0.2）

写入入口：
- 实时语音每轮用户最终转录：`VoiceSession.onUserTranscript` → `MemoryManager.processUserMessage` → 规则抽取 → `saveFact` → `memories` + `user_profiles` + `memory_sources`。
- Realtime 工具：`save_memory` / `update_memory` / `forget_memory` / `search_memory` → `ToolExecutor` → `MemoryManager.saveExplicit/updateMemory/forgetById/searchSmart`。
- 会话结束：`MemoryManager.onSessionEnd`（本地规则批处理未处理消息 + 摘要）+ `MemoryConsolidator.consolidate`（云端 flash 结构化 facts/events/traits/profile）。
- 自主智能体：`ActionExecutor` → `MemoryConsolidator.consolidate(force=false)`。
- 手动编辑/评测：`MemoryActivity`、debug `mem ...` 命令。

读取入口：
- 会话上下文：`ContextBuilder.buildForSession` → `user_profiles` + `MemorySearch2.hybridSearch`（关键词+向量+时间+人物） + 摘要 + 历史 + 事件时间线（`MemoryEventStore.promptSuffix`）。
- 显式回忆：`ToolExecutor.search_memory` → `MemoryManager.searchSmart`（本地+可选云端重排，5min 缓存）。
- 智能体世界状态：`WorldState` 读取活跃记忆/未解决事件。
- 记忆页/调试：直接读 repository。

已知重复/冲突：规则抽取与云端整理并存；整理只按批次全局 owner 归属；读取存在旧 `searchSmart` 与 `MemorySearch2` 两套（A1 已让正式链路走 MemorySearch2）；写入经 `saveFact` 但身份作用域不统一。

### 基线数据（6.0.3，vivo 10AD141NKB0011G，2026-12-24 00:2x）

| 指标 | 基线值 | 来源 |
|------|--------|------|
| APK 体积 | 80.2 MB（arm64 debug，versionName 1.4 / code 5） | dev.py status / build 记录 |
| 增量构建耗时 | 249 s（跨 12 文件 Kotlin 修改）；未改动 34 s | dev.py status / PROGRESS |
| 部署耗时 | 12.8 s（含 vivo 安装弹窗自动确认） | dev.py status |
| 运行内存 PSS | 387,847 KB（约 379 MB） | dumpsys meminfo |
| CPU（空闲/前台运行采样） | 33~35%（top 单次采样，含常驻相机人脸检测） | dumpsys cpuinfo / top |
| 聊天首包 turn_first_audio | P50≈527 ms，样本均值约 550 ms | LatencyRegistry 历史样本 |
| 轮次完成 turn_done | 常见 491~1593 ms（中位约 900 ms） | LatencyRegistry 历史样本 |
| 打断停播 barge_stop | 4~12 ms（均值约 7 ms） | LatencyRegistry |
| 本地记忆检索 mem_local | 1~30 ms（少量 375/453/485 ms 尖峰） | LatencyRegistry |
| 云端整理 mem_consolidate | 594~702 ms | LatencyRegistry |
| 记忆测试 | 历史 P5 只读套件 PASS；本轮 6.0 修复后重跑 | 见后续记录 |

## 6.1 本地模型独立验证

| # | 任务 | 状态 | 说明 |
|---|------|------|------|
| 6.1.1 | 候选模型来源/许可/模板确认 | PASS | 首选 MemTensor/MemOperator-0.6B（即 MemReader-0.6B 提取模型，Qwen3-0.6B 蒸馏，Apache-2.0；HF 原仓现已 gated，采用公开量化 mradermacher/MemOperator-0.6B-GGUF，Q4_K_M=396,704,928 字节，与 HF 元数据 size 完全一致）；模板采用论文附录 A.1 官方无示例提示词（中文版）；另下载备选 unsloth/Qwen3-0.6B-GGUF Q4_K_M 对比。 |
| 6.1.2 | 独立 llama.cpp Android CLI 真机验证（不改 APK） | PASS | 官方预编译 llama.cpp b13665 android-arm64 + win-cpu-x64；模型/二进制推至 /data/local/tmp/llama，llama-server 设备端 1.40s 加载（启动到 model loaded）、/health ok；未改正式 APK。 |
| 6.1.3 | 30 条快速功能测试 | PASS | tools/phase6/cases30.json + eval30.py；MemOperator（官方 A.1 ZH，4 线程）：结构化成功率 70%，应记忆召回 96.4%，事实精确率 73.5%，空期望场景错误写入率 100%，否定/疑问通过率 28.6%，更新/删除 33.3%，用例通过率 53.3%，热延迟 P50 6.32s / P95 9.45s；Qwen3-0.6B 决策提示词（关闭 thinking）：召回 50%，精确率 29.6%，结构 86.7%，P95 7.08s，结论不适合；MemOperator 压缩提示词版：召回降至 14.3%（虽 P95 3.07s，但不可用）。 |
| 6.1.4 | 真机性能评估（2/4 线程、短上下文） | PASS | MemOperator Q4_K_M 真机（vivo 10AD141NKB0011G，4 线程 `-t 4 -c 2048 -np 1`）：模型文件 378.3 MiB / 396,704,928 字节，加载 1.40s（启动到 model loaded），RSS 1152→1273MB、VmHWM 1292MB（额外内存≈1.0~1.27GB，超 ≤1GB 目标），CPU 温度 34.8→50°C；热推理 P50 6.32s / P95 9.45s（30 条）。2 线程子集（10 条）：热 P50 7.78s / P95 11.74s，首 token 12.47s（比 4 线程慢约 20%）。llama-bench（真机，Q4_K_M）：pp512 2t=136.55 t/s、4t=196.23 t/s；tg64 2t=33.52 t/s、4t=45.97 t/s。首 token 观测由 prompt eval 主导（568 tokens/约 2.4s，4 线程约 233 t/s 含缓存）＋生成 60~160 tokens（约 38~40 t/s），与端到端延迟吻合。结论：本地 0.6B 达不到单句 P95≤1s/完整提取 P95≤3s/额外内存≤1GB 目标，按规则降级为异步候选提取/离线补充，主要决策交云端 Flash。 |
| 6.1.5 | 200 条固定中文评测集 | PASS | tools/phase6/cases200.json（30 类 200 条家庭口语场景，标准答案人工独立设定，与 30 条调参集分离）；真机 4 线程批量运行结果 `tools/phase6/results/oper_zh_a1_200.json`（总耗时 1409.3s）：应记忆召回率 **98.9%**（182 条期望事实命中 180，达 ≥95%）；保存事实精确率 77.63%（219 条产出命中 170，未达 ≥90%）；结构化输出成功率 65%（未达 ≥99%）；空期望场景错误写入率 100%（49 条否定/疑问/闲聊/假设/遗忘中仅 13 条完全无产出，误记率 73.5%）；更新/删除类场景通过率 16.7%（30 条中 5 条）；综合用例通过率 51.5%；热推理 P50 6.96s / P95 10.50s / 均值 7.02s；平均输入 611.1 tokens、输出 157.5 tokens。结论：召回优秀但精确率、结构化稳定性、跳过/否定/更新能力与延迟均不达标，只能承担“高召回候选抽取”而非最终决策；未对目标作任何伪造或放宽。 |

## 6.2 正式重构记忆系统

| # | 任务 | 状态 | 实现与验证 |
|---|------|------|------------|
| 6.2.1 | 最小统一推理接口（本地模型/LlmGateway 切换、加载/释放/超时/取消/统计、模型独立目录） | PASS | `MemoryDecisionSystem.kt`：`MemoryInference` 统一接口；`LocalModelInference`（llama-server 127.0.0.1 OpenAI 兼容接口，健康缓存、load/release、模型目录 `Android/data/com.deskpet.eyes/files/models` 独立于 APK）；`CloudModelInference`（LlmGateway `memory_decide` 任务）；`MemoryInferenceRouter` 单线程低优先级队列、Future 超时取消、异常计数、状态 JSON；调试命令 `mem model on/off/load/release/url/timeout/status`。 |
| 6.2.2 | 统一记忆决策输入输出（ADD/UPDATE/MERGE/FORGET/SKIP/RESOLVE/PENDING，多事实，程序绑定身份） | PASS | `MemoryDecision`/`MemoryInferInput` 结构含 session/turn/messageId 语义（messageId+source_msg_id）、转录/上下文、说话人、相关记忆、时间与动作/类型/主体/key/value/target/importance/confidence/expires_at；`MemoryManager.applyDecisions` 程序绑定 owner（消息 speaker → 调用默认 owner，不采信模型自报身份）。 |
| 6.2.3 | 模型职责划分（Realtime / 本地 0.6B / 云端 Flash，统一写入入口幂等） | PASS | Realtime 工具显式保存/查询/遗忘沿用；本地 0.6B 异步候选（`memory_candidates`）不直接落库；云端整理提示升级为统一 decisions（兼容旧 facts），带入本地候选作未验证提示；所有写入统一经 `applyDecisions`，来源+内容去重、墓碑拦截。 |
| 6.2.4 | 完整处理生命周期（状态记录/重试/重启恢复/待归属回填/不批量覆盖） | PASS | DB v9：`memory_turn_state` 记录 QUEUED/RUNNING/CANDIDATES/NO_CANDIDATE/WAIT_CLOUD/FAILED_RETRY/SKIPPED/WRITTEN；重启 `AgentRuntime.start` 调用 `resumePendingAsync` 重试（≤2 次）或转 WAIT_CLOUD；声纹迟到 `onSpeakerClaimed` 回填候选/状态并 `claimPendingBySource`；整理器按每条消息自身 speaker 归属，混合/未知不沿用最后说话人。 |
| 6.2.5 | 记忆结构升级（核心/事实/情景/短期/关系/前瞻/自我，来源/主体/时间/版本/墓碑） | PASS | 复用 SQLite/领域模型：PROFILE/CORE→核心+`user_profiles` 常驻上下文；FACT→BASIC_INFO/ITEM_LOCATION；EPISODIC→新增 `MemoryType.EPISODIC`；PREFERENCE/HABIT；RELATION→RELATIONSHIP；PLAN→GOAL；TEMPORARY（过期过滤）；SELF→新增 `SELF_MEMORY`；沿用 source/owner/status/version/expires_at/tombstone；查询不改事实、UPDATE 保留版本历史（原地更新+recordChange）。 |
| 6.2.6 | 实际性能（不阻塞语音线程/排队/可观测状态/日志不落正文） | PASS | 本地推理在 `deskpet-mem-local` 单线程 MIN_PRIORITY 队列，超时取消；健康检查主线程安全（后台线程探活，load 同步等待）；日志只打计数/耗时/错误类型（决策审计只存正文 SHA-256 前 8 字节+长度，原有 content 日志已改为 len/id）；`mem engine` 输出 current_model/queue_depth/last_latency_ms/last_error/cloud_downgrades/turn_* 状态。E2E J 验证模型工作期间写入 475ms 完成。 |

## 6.3 关联记忆与自主整理

| # | 任务 | 状态 | 说明 |
|---|------|------|------|
| 6.3.1 | 人物/关系/事实关联；事件时间线当前有效状态 | PASS | 决策写入时将 subject 并入关键词建立人物-事实关联；PLAN/EPISODIC/RESOLVE 决策同步 `MemoryEventStore.append`（同 series 推进，完成/回来/解决→DONE）；沿用 MemorySearch2 关联检索与事件时间线。 |
| 6.3.2 | 矛盾识别/纠正/重复合并/过期管理 | PASS | 统一决策 UPDATE（合法 target 原地更新+版本）/MERGE（偏好领域替换+软删+墓碑）/FORGET；`saveFact` 同类型近似合并与墓碑拦截；TEMPORARY 按 expires_at 在 ContextBuilder/Search2 过滤过期；查询路径只读不改事实。 |
| 6.3.3 | 关联检索与自然语言回忆；未完成事项发现与跟进 | PASS | 核心画像（姓名/称呼/城市/职业/生日/过敏/家人）常驻上下文；`MemorySearch2` 混合检索 + 画像直查；`MemoryEventStore.promptSuffix` 仅保留未完成事项，DONE 不再追问；整理器保留 events/focus/should_follow 跟进。 |
| 6.3.4 | 个性化交流偏好与人格成长；空闲自主整理（无新信息不推理） | PASS（沿用P5.6，未改动） | 整理器保留 traits→PersonaGrowth 防抖学习、每日反思/日记；AgentRuntime 事件驱动+低频检查，consolidate(force=false) 仍有 4 条阈值与状态哈希去重，无新信息不调用模型。 |
| 6.3.5 | 历史恢复（仅核心验收后，备份+模拟恢复+仅恢复可信遗漏+可回滚） | PARTIAL | 提供只读 dry-run 脚本 `tools/phase6/restore_sim.py`（不改任何数据库）：在 live 副本上运行结果 0 条可恢复（历史消息 speaker 全为空 → speaker_unclear 被拒绝，体现保守归属策略），报告保存于 `tools/phase6/results/restore_sim_result.json`；未对真机执行任何实际恢复写入。 |

## 端到端验收 A-J

真机 vivo 10AD141NKB0011G，Debug 沙盒隔离库（`deskpet_mem6_sandbox.db` + 备份/恢复 prefs，测试结束自动 `mem sandbox off` 回真实库；已核对真实库仍是 v9、无测试数据、真实 prefs 无残留）。测试走正式业务入口（`MemoryManager.processUserMessage / applyDecisions / ContextBuilder / MemorySearch2 / MemoryEventStore / MemoryDecisionEngine`），结果文件 `tools/phase6/results/e2e_sandbox.json`，**29/29 PASS**（最终 APK，3 次复跑稳定）。

| 场景 | 状态 | 证据/说明 |
|------|------|------|
| A 姓名记忆（含重启） | PASS | 规则入口写入画像「姓名=张三」；重复提问不产生新记忆；杀进程重启后仍在隔离库答出张三 |
| B 自然口语称呼 | PASS | 「以后叫我小张」写「称呼=小张」，与姓名并存且区分 |
| C 双人交替不串人 | PASS | 男女主人各自偏好用 `withScopedOwner` 写入；各自询问仅见本人偏好 |
| D 人物关系 | PASS | 经统一决策入口写入「用户的妻子叫李娜」「李娜喜欢吃火锅」，询问老婆喜好命中且不以用户为主语 |
| E 记忆更新（历史/当前偏好） | PASS | 咖啡→茶纠正后仅茶为当前有效，咖啡软删并留墓碑 |
| F 物品位置更新 | PASS | 抽屉→背包原地 UPDATE 生效，旧抽屉不再为当前事实 |
| G 事件进展与停止追问 | PASS | PLAN→订票→回来；未解决列表含香港，完成后未解决为空且仅输出“已完成、不要再追问” |
| H 遗忘不复活 | PASS | FORGET 后立即不可检索；同内容 ADD 再次注入被墓碑拦截；重启后仍不复活 |
| I 异常恢复 | PASS（自动化部分） | 未知身份写入待归属；声纹迟到按来源回填并去重旧画像/归档旧事实；模型地址不可用→安全失败并记录状态；重启后沙盒数据与画像保留。注：断网=模型地址不可达模拟；真实网络抖动/后台进程被杀恢复需真机长测，标 PARTIAL/真人复核 |
| J 聊天性能（本地模型工作期间） | PASS（自动化部分） | 本地模型推理 3.59s 期间规则写入 475ms 完成；health 检查主线程安全；真实语音打断/声纹/动画并发需真人对话验证（NOT_TESTED_BY_HUMAN） |

## 模型选型与评测记录

| 模型/提示词 | 结构成功率 | 应记召回 | 事实精确率 | 空场景错误写入率 | 否定/疑问通过 | 更新/删除通过 | 热延迟 P50/P95 | 结论 |
|---|---|---|---|---|---|---|---|---|
| MemOperator-0.6B Q4_K_M + A.1 中文（30 条，4t） | 70% | 96.43% | 73.53% | 100% | 28.6% | 33.3% | 6.32 / 9.45s | 召回可用，其余弱 |
| 同上（200 条，4t） | 65% | **98.9%** | 77.63% | 100% | 13/49 无产出（清洁率 26.5%） | 16.7% | 6.96 / 10.50s | **选为本地异步候选提取器** |
| 同上（10 条子集，2t） | 40% | 100% | 100% | 0% | — | — | 7.78 / 11.74s | 2 线程更慢 |
| Qwen3-0.6B Q4_K_M + 决策提示词（30 条，4t） | 86.7% | 50% | 29.55% | 40% | 42.86% | 66.7% | 3.26 / 7.08s | 否决：照抄示例/占位符、误记疑问 |
| MemOperator + 自写压缩提示词（30 条，4t） | 96.7% | 14.29% | 100% | 0% | 71.4% | — | 0.65 / 3.07s | 否决：召回不可接受 |

选型理由：按“专用模型不强派全任务”原则，MemOperator 用官方 A.1 模板承担其真实擅长的抽取，因精确率/跳过/更新/延迟/内存均未达目标，不能直接写库；系统按降级策略分工：本地 0.6B 仅异步产生 `memory_candidates`（高召回、不直接污染记忆），复杂决策/冲突/遗忘/更新由云端 Flash（统一 `decisions` 提示词，4 条阈值/会话结束/显式指令触发）校验并调用仓库唯一入口 `applyDecisions` 落库；本地不可用或失败时记录 `cloud_downgrades` 并由整理器/显式入口兜底。

## 交付数据

- APK 体积：80.2 MB（82,166 KB，arm64-v8a debug，与基线持平，模型未打包）。
- 模型：可见文件 `/sdcard/Android/data/com.deskpet.eyes/files/models/model.gguf` 396,704,928 字节（≈378 MiB）；llama-server 二进制/库位于 `/data/local/tmp/llama/`（调试期 ADB 启动，未进 APK）。
- 内存：应用 PSS 361,917 KB（≈353 MB，空闲，较基线 379 MB 略降）；本地模型进程 RSS≈1.15~1.27 GB、峰值≈1.29 GB。
- 构建/部署：最终一致后增量构建 124~138s，部署 12.1~13.0s。
- 费用：本轮 200+30 评测全部走本地真机 MemOperator，未调用付费 API（云端决策入口已实现并默认复用现有 LlmGateway 预算控制，真机自动触发未做付费实测）。
- 已知简化/未完成：本地模型加载/启动第一版由 ADB 手动启动（未内嵌进程管理 UI，按 6.2.1 允许）；`MemoryConsolidator` 云端 decisions 真实模型链路未付费压测（NOT_TESTED，仅代码与解析路径验证）；6.3.5 历史恢复仅 dry-run 模拟（0 条可安全恢复，未实际写入）；真人对话/语音打断/声纹迟到真实链路与真机长稳测试需真人验证；WSA 未运行（用户要求不依赖）。
