# Phase 6 TODO：智能记忆系统重构 + 手机端 0.6B 小模型

> 状态：TODO / IN_PROGRESS / IMPLEMENTED / PASS / PARTIAL / BLOCKED / NOT_TESTED
> 原则：编译通过 ≠ 验收通过；Mock 通过 ≠ 真机通过；模型评测不得由被测模型自定标准答案。
> 用户体验优先、记忆准确优先；模型负责语义理解，程序负责一致性/归属/校验/执行。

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
