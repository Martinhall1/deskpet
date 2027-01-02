# 项目进度

更新时间：2027-01-02（V2.0 R2）

> 项目总纲见 `docs/PROJECT_CONTEXT.md`；统一开发流程见 `docs/DEVELOPMENT_WORKFLOW.md`；本文件只记录动态任务、执行状态与实际证据。

## 2027-01-02 DeskPet V2.0 R0～R2 模块化首轮落地

- **R0/R1/R2 均已完成，R2 最终 `PHYSICAL_PASS / PASS`；下一阶段为 R3 记忆独立化。** R0 提交 `8759746`、R1 提交 `d17119d`；R2 代码回滚点为 `d17119d`，阶段提交以本次 Git log 为准。原始源码基线 `0e409557c7d9f1be3e69055e57de6fd2b3e57bb7`，未推翻工程或拆分 VoiceSession。
- 根工程由单一 app 变为 **app + modules/audio 两个 Gradle 模块**，四个卫星工程保持独立。迁移后 app main=117 文件/48,989 行、debug=3/4,143、test=8/720；audio main=4/593、test=5/636。迁移前后总代码量不变，VoiceSession 仍为 5,293 行。
- 实际原样迁移 4 个生产实现 `SoftwareAgc`、`OrderedUplinkBuffer`、`WakeHandoffBuffer`、`AudioFrameMetadata` 和 5 个测试/CLI 文件；包名/FQCN、内容哈希及算法不变。同步维护根/settings/app Gradle、run_jvm_tests、dev 源码摘要、AGC runtime、审查白名单和构建缓存自愈，无重复实现、无新 DI 框架、无 audio→app/Android 依赖。
- **R2 attempt 1=BLOCKED(3)，attempt 2=FAIL(2)，attempt 3=FAIL(1)，全部证据保留。** 分别为离线 plugin/中文缓存/Gradle worker，原始 CSV 将非确定性 process_ns 纳入比较，以及嵌套 gate 环境污染门禁自测。attempt 4 只修复该测试隔离，不改生产授权逻辑；最终 `python tools/dev.py gate verdict R2-AUDIO-CORE --attempt 4` 返回 PHYSICAL_PASS/PASS。
- 本地证据：门禁自测 **16/16**，module-only 直接 JDK **23/23**，app arm64-v8a assembleDebug 与部署 PASS。两模块测试发现共 12 类、68 项，仍有且仅有迁移前相同的 AudioTimingTest `total=480 remaining=300` 失败，**67 项通过、1 项既有失败不计为 R2 PASS**；WF-1～WF-6 不改判。
- AGC 同一输入 8 变体：**8/8 WAV 逐字节一致**，8 组 frames CSV 仅排除 process_ns 后所有其他字段一致，共 **2,112 行**；ASR=NOT_TESTED。vivo Mock 最终 **8/8 场景 PASS**，覆盖正常 FIFO、拒收重连、ready 延迟、容量/超时、安静、隐私/跨会话、旧注入隔离与 natural 时间轴；legacy_safe、clip=0 和帧关联保持。
- 物理门两次失败不隐藏：历史数据目录沙箱写权限不足、设备 reconnect_max=0 与重连场景前提冲突。基于状态证据临时设 reconnect=3 后通过，**已恢复原 reconnect_max=0**；其余 quiet/privacy/inject/capture/interrupt/profile/followup/wake 由脚本 finally 恢复。未调用真实付费云端，费用 0，未清写真实记忆、声纹或家庭数据。
- 真实云端对话、记忆/人格策略与 DB 升级、声纹、BoopFace 全视觉、功耗、WSA 和完整 ASR 仍 **NOT_TESTED**。未找到 deskpet-audio-core.patch，未应用补丁。五份 `docs/architecture/` 文档已更新为当前事实与 R3 七步执行计划，后续窗口从 `REFACTOR_PROGRESS.md` 续接。

## 2026-12-31 AI 开发强制门禁最小落地

- **已将文档要求落成 AI 规则 + 可执行门禁 + 独立 verdict，但不宣称绝对防 Shell 绕过。** `.trae/rules/project_rules.md` 新增第 42～46 条：无契约不得改代码/测试/配置，红测先行，禁止覆盖旧 attempt 和证据，受保护构建/设备/真实云端必须带任务上下文，PASS 后指纹变化即失效。绝对强制仍需外部 CI、分支保护和权限隔离。
- 新增 `tools/task_gate.py`、16 项对抗测试 `tools/test_task_gate.py` 和实际契约 `task_contracts/WF-1.attempt-1.json`；`dev.py` 新增 `gate` 及 `--task/--attempt`，构建、部署、设备测试接入授权。Phase 10.8 连续对话真实 `cmd_run` 已在场景检查、设备或网络动作前检查云端门禁，原预算与请求去重模块保持复用。
- **验证：门禁 16/16 PASS，Phase 10.8 Python 57/57 PASS；Python 语法编译与 `git diff --check` 无错误（仅既有换行提示）。** 实际 CLI：无任务 `dev.py build` 返回 3/`gate_context_required`，重复 WF-1 start 返回 3/`duplicate_attempt`，真实 B/C 直连返回 1/`gate_context_required`；均未进入编译、设备或云端执行。
- 当前 WF-1=`DEFINED / NOT_TESTED`，原因 `red_reproduction_not_recorded`，事件数 0；未运行其红测、未做 Android 编译或设备/真实云端验证。最新真实 B/C 仍为 FAIL，WF-2～WF-6 不变。本任务未修改 Android 生产代码，工作区既有生产改动保持原样。
- 强制边界已写入 `DEVELOPMENT_WORKFLOW.md` 第 15 节：指纹只覆盖契约声明路径，不等于完整 diff 审查；本地状态可被高权限 Agent 篡改，规则明确禁止；当前只接入 Phase 10.8 连续对话云端入口，其他历史付费入口仍须遵守授权和预算，新增真实云端入口必须先接门禁。

## 2026-12-31 项目开发文档体系

- 已形成三层文档：`PROJECT_CONTEXT.md` 定义需求/方案/验收边界，`DEVELOPMENT_WORKFLOW.md` 定义任务契约、状态机、七步闭环、自监督硬规则、证据层级、当前WF门和WF-1示例，`PROGRESS.md` 只记录当前执行与证据。
- 新指南明确区分文档约束和待实现机器监督器；`task_contract.json`、自动 verdict 和状态机代码均 **NOT IMPLEMENTED**。本次仅文档交付，WF-1～WF-6 状态不变，真实 B/C 仍 FAIL，未修改生产逻辑或调用设备/云端。

## 2026-12-31 自监督闭环调研结论

- **采用轻量 MAPE-K 反馈环 + 验收状态机 + vivo 硬件在环，不新建重型平台。** 外部方法依据：MAPE-K 的监测/分析/规划/执行/知识环；SRE 以用户结果 SLI/SLO 驱动可靠性优先级；分布式 Trace 的跨线程因果关联；HIL 的真实硬件在环。只借鉴原则，不引入 OpenTelemetry/SDK 或新服务。
- **建议任务状态：DEFINED → REPRODUCED → LOCAL_PASS → PHYSICAL_PASS → ACCEPTED；FAIL/BLOCKED/NOT_TESTED 独立保留。** 每次跃迁必须绑定机器可读证据；修改生产、驱动、配置或验收定义后，使受影响的后续状态失效。campaign 中禁止修改验收定义。
- **监督对象是开发过程而不只是测试结果**：需求/验收冻结、唯一假设、红测先行、最小 diff、证据完整、禁止跳级、禁止重复运行洗 PASS、失败保留、设备恢复均应由确定性检查监督。实现 Agent 可以执行修复，但最终 verdict 应由独立只读评估器从原始证据计算，不能由实现者口头覆盖。
- **最小落地不新增 dashboard/数据库**：后续可复用 `dev.py + PlanRequestLedger + capture + 现有原始PCM/事件`，只补一个任务契约和只读 verdict；先在 WF-1 单任务试点，证明监督有效后再复用，不一次建设全部框架。本轮仅调研，未修改生产逻辑、未新增脚本或云端调用。

## 2026-12-31 Phase 10.8 最小闭环工作流程（后续默认）

**目标：每次只推进一个可观察、可复现、可物理验收的基础能力；未通过当前门禁，不扩大场景、不调无关参数、不增加新架构。** 本流程不新增平台、角色或繁重审批，沿用现有 tools、预算账本和证据目录。

### 固定七步

1. **定义唯一目标与不做项**：用一句话写清用户可观察目标、固定配置、验收分母和证据目录；同时列出本阶段冻结项。完成条件：目标能用 PASS/FAIL/NOT_TESTED 判定，不能使用“优化一下/继续看看”。当前唯一目标是 stable 下 B0→完整回答→B1，无额外轮次/误 quiet，并能播放期精确关闭；冻结 natural、新模型/VAD/KWS 调参、新语料和其他业务功能。
2. **先保留证据再归因**：保存相关 raw/proc/uplink/assistant/played、事件、配置、状态与精简日志；将问题区分为驱动、产品代码、物理声学、云端或 UNKNOWN。缺少决定性数据时只补观测，不改行为。完成条件：有一条带时间的失败链和下一项决定性测量，不把猜测写成根因。
3. **在最低有效层级复现红测**：代码竞态用确定性线程/事件序列，声学问题用保存 PCM + vivo 物理 Mock；必须覆盖真实生产边界，不能只测一个脱离生产的 helper。完成条件：修复前测试稳定失败且失败机制与原始证据一致；无法复现则回到第 2 步，不直接修。
4. **单假设、最小修复**：一次只改一个因果假设；生产修复与测试驱动修复分开，修复运行与测量 campaign 分开。不顺手重构、不新增模式/框架、不用参数变化掩盖状态缺陷。完成条件：改动只涉及该机制，并能逐项说明每处修改对应哪条红测。
5. **按证据层级逐级晋升**：L0 编译/JVM/Python 只证明逻辑；L1 用真实 capture/PCM 回放起音、尾音、cancelled、迟到、重复和乱序；L2 用 vivo 真实 AudioRecord/AudioTrack + Mock 验证物理链；L3 才允许最小真实云端 campaign；L4 才扩展大矩阵、20 轮和长期稳定性。任何一级失败都停在该级，本地全绿不得跳称真实通过。
6. **真实 campaign 保持测量纯洁**：使用新 campaign、固定配置/容差、唯一计划 ID、预算预留和单次运行锁；进网后不改代码、不补播凑通过。生产异常即停，剩余项保留 NOT_TESTED；驱动异常单独修复，不改写产品结果。完成条件：每项均有实际执行、明确失败或未执行的独立记录及费用。
7. **收尾并只解冻一个下一项**：恢复设备/配置，核对 diff 和证据，更新当前状态与遗留问题。只有当前物理门通过才解冻下一场景；同一假设连续失败 3 次则标记 blocked，停止重复并更换取证路径。

### 每轮开始前的五个检查问题

- 当前是否只有一个阻塞目标？
- 上一轮是否产生了新的决定性证据，而非只增加代码/脚本？
- 测试层级是否真的能覆盖所声称的结论？
- 改动是否仍对应同一个红测和因果假设？
- 是否把编译、JVM 或 Mock 结果误写成了真实物理验收？

任一答案为“否”，不得扩大修改或测试范围。

### 当前任务清单与门禁

| ID | 状态 | 任务 | 明确完成条件 | 依赖 |
|---|---|---|---|---|
| WF-1 | DEFINED / NOT_TESTED | 起音写窗的确定性红测与最小修复 | 首分片 write 期间采集在修复前稳定红、修复后绿；stable 在首次写入前已阻断上行，natural 行为不被顺手改变；只改起音门控相关代码 | 无 |
| WF-2 | pending | cancelled 终态契约的红测与最小修复 | cancelled/迟到/重复 done 修复前红、修复后绿；responseId/status/generation 明确关联，cancelled 不走普通成功收尾；不与起音修复混为同一改动 | WF-1 |
| WF-3 | pending | 播放结束与 response.done 交错的红测与最小修复 | 两种先后顺序及并发交错均有确定性回归；追问窗口既不丢失也不提前开始；不引入新状态机框架 | WF-2 |
| WF-4 | pending | 零云端分级回归 | 相关及完整 JVM/Python PASS；真实事件/PCM 回放覆盖起音与尾音；vivo 物理 Mock 连续 3 轮均无播放高幅帧漏入上行、播放后可立即上行，且精确关闭/自身复述保护通过；恢复 PASS | WF-1～3 |
| WF-5 | pending | 最小真实 B/C 复验 | 新 campaign，保持既定模型、提示词、容差、预算和 8 段上限；无额外轮次/误 quiet，cancelled 正确收尾；已执行项有时延证据，未执行项保留 NOT_TESTED | WF-4 |
| WF-6 | pending | 解冻后续场景 | B/C 真实门禁通过后，一次只恢复 D/F、E/H 或 G 中的一组；不得同时恢复参数矩阵和非语音功能 | WF-5 |

## 2026-12-31 Phase 10.8 项目过度设计与基础故障只读审查

- **结论：存在明确的补丁式过度设计和开发顺序失控，是基础语音问题反复的重要放大器，但不是所有声学/硬件问题的唯一根因。** 本轮三路只读审查并由主会话复核关键代码；未修改生产逻辑、未执行新设备/云端测试，以下静态缺陷不等同于已量化其在最新失败中的占比。
- **体量与职责失控**：Android 主代码 121 个 Kotlin 文件约 49,582 行；`VoiceSession.kt` 5,293 行，直接持有音频、唤醒、Desktop、会话、数据库、记忆、人格、家庭等职责。Phase 10.8 另有 18 个 Python 文件约 8,853 行；`xiaoqi-core` 约 5,738 行且当前手机独立链路并不依赖它。问题不是行数本身，而是边界和状态所有权随功能扩张失去约束。
- **P0 起音门控缺口（静态确定，真实贡献 UNKNOWN）**：`AudioEngine.kt:741-784,842` 首个分片先阻塞 `AudioTrack.write`，返回后才置 `isPlaying=true`；采集线程 `:701-710` 同期按旧值放行。此前修复只覆盖视觉电平/尾窗（见历史“播放回声门控根因与唯一修复验证”节），没有覆盖完整播放生命周期，符合“修尾音、漏起音”的边界割裂。
- **P0 response 契约缺状态（静态确定）**：`RealtimeProvider.kt:42-43` 的完成回调只有 usage；`QwenOmniProvider.kt:578-620` 虽读取 status，却只把 failed 转错误，cancelled 仍进入普通 `onResponseDone`；`VoiceSession.kt:4802-4846` 只能依赖本地 seq/interruptedResponse 推测终态。最新真实 `cancelled/turn_detected` 因而不是一个显式、可关联 responseId 的产品终态。
- **P0 多线程状态所有权分散**：`AudioEngine.isPlaying`、`VoiceSession.state/responseActive/responsePlayStarted/responsePlayEndedAt/followUpAwaitingPlayback` 共同决定播放与追问。音频线程 `VoiceSession.kt:590-599` 与主线程 `:1577-1588` 以非原子的检查—设置顺序握手，存在追问窗口丢失交错；这不是最新自回声的已证实根因，但证明当前不是靠一个轮次终态驱动。
- **测试门禁错配**：`app/src/test` 无 AudioEngine/VoiceSession 并发集成测试，也无 androidTest；`AudioTimingTest` 只测计时 helper，`MockRealtimeProvider.kt:36-89,117-120` 使用固定事件序列、无 status 的 done，sendAudio 只计数且不分析回声。故 JVM/Python 全绿不能覆盖起音写窗、真实 mixer/硬件延迟、cancelled/迟到转录交错。
- **必要复杂度应保留**：有界 FIFO/唤醒交接、response 幂等、原始 PCM/事件证据、精确唤醒/关闭白名单、预算预留/去重/单次运行锁/恢复与 NOT_TESTED 均直接保护可靠性、费用和真实数据；不应以“简化”为由删除。冻结新增语料、双 GPU 聚合、大矩阵和 natural/高级回声策略，先保留 stable 最小链。
- **范围与入口漂移**：`PROJECT_CONTEXT.md:11-24` 和 `ARCHITECTURE.md:3-24` 仍停留 Phase 4；`dev.py:314-322,433-442` 的 regression 不含当前基础语音门。记忆、人格、主动关怀、家庭和服务器功能有价值，但在 B/C 未闭环前持续扩大状态与回归面，属于开发顺序失控，不建议推倒重写或删除既有功能。
- **收敛顺序**：冻结非语音新功能与参数矩阵 → 为起音写窗和 cancelled 终态补确定性红测 → 统一播放门控与 responseId/status/代次 → stable 下完成 B0→完整回答→B1、播放期精确关闭、无额外轮次的最小物理门 → 通过后才恢复大矩阵和其他场景。当前最新 B/C 仍 FAIL，未宣称任何修复已生效。

## 2026-12-31 Phase 10.8 B/C真实capture回放与新campaign复验

- **结论：新campaign B/C FAIL，不能进入D/F；D/F/E/H/G均NOT TESTED。** 新campaign=`p108-bc-real-20261231-v2`，独立目录 `conversation_bc_real_v2`，上一campaign及B0失败证据完整保留；本campaign未修改生产逻辑、固定容差或调度参数，未重试/补播。
- **进网前真实capture回放通过**：直接读取上一s1423的 `diagnostic.json + run_result.json`，`capture events`解析出 `SRV_RESPONSE_DONE=completed` 和T15，真实状态回放产生且仅产生一次 `ready`跃迁；B0重复claim被拦截，ready后才允许B1一次模拟请求。证据 `conversation_bc_real_v2/replay_previous_capture.json`。两次8段模拟均8/8、唯一HTTP=8、重复HTTP=0；零云端preflight及 `capture events`读取探针通过，预算不变。Python **57/57 PASS**。
- **真实执行只用1次会话**（上限2次）、reserve=0.70，建连无重连；新计划账本仅B0一次请求，第二次会话未用。B0物理HTTP与双ASR均正确：NCC=0.384369，SenseVoice/Paraformer「你是谁」、CER=0；首句完整=1/1实测（1/8计划）。
- **生产/声学异常即停**：首回复 `resp_O63ymDScl8WNkYnOBn27Q` 的 `status=cancelled / reason=turn_detected`，驱动正确读到并以 `response_not_completed` 停止；随后出现额外云端用户转录「我是我」及第二回复「你好呀」（`resp_Q4X6cnyvADrgo3rfVWH8P status=completed`）。额外/自身语音候选轮次=1，重复response候选=1，误quiet=0。不是capture读取失败，不在本campaign修后续跑。
- 8段时延：B0无上一回答目标不适用；B1/B2/C0及C200/500/1000/2000ms共7段均未播放、NOT TESTED，实际时延不可计算。B0 raw/proc/uplink/assistant/played、KWS、T0–T15、全部response.done状态、云文本/回复、usage与双GPU证据保存 `conversation_bc_real_v2/`；汇总 `analysis/summary.json`。
- **费用**：首轮usage缺失，不能只用第二轮usage少算，按整笔reserve保守结算 **0.70元≤1.40元**；总账本spent=4.713977，active/reserved=0。最终restore PASS，`LOCAL_LISTENING / wake_listening=true / privacy=false`，音量45。
- **D/F准入=NO**：B/C仅1/8物理覆盖，首回复被取消且存在额外云端轮次，B/C全部实际时序仍未测。需要新的授权与campaign，先解释/验证额外轮次且保持原验收口径，不得复用本campaign或补播其B0。未提交Git。

## 2026-12-31 Phase 10.8 仅B/C真实物理复验

- **结论：B/C FAIL，不能继续 D/F；D/F/E/H/G 均 NOT TESTED。** 新 campaign=`p108-bc-real-20261231-v1`，8个唯一计划ID：B0「你是谁」、B1「为什么」、B2「再说一遍」、C 0/200/500/1000/2000ms；不修改生产逻辑、模型/VAD、容差或历史失败。固定 Audio3.1、smart_turn_v2、全部防写/工具/搜索配置、reconnect=0、3903.75ms调度估计及0ms±500ms/其他±300ms。
- **真实准入先通过**：新campaign两次假设备模拟均8/8、唯一HTTP=8、重复HTTP=0、累计downlink=56000ms而单回复超限=0；零云端preflight通过且预算前后完全相同。真实仅使用1次会话（最多2次中的第1次），reserve=0.70，建连成功、无重连；第二次会话未使用。
- **实际只播放 B0，其他7段全部 NOT TESTED。** B0云端转录「你是谁？」、助手「我是朵朵，你桌面上的 AI 陪伴小伙伴。」；可切分用户段NCC=0.418522，SenseVoice/Paraformer均为「你是谁」、CER=0。首句完整=1/1实测（1/8计划）；自身回声额外轮次=0、误quiet=0、重复response候选=0，以上仅覆盖B0，不能外推B1/B2/C。
- **精确停止原因是测试驱动错误，不是生产缺done。** s1423诊断/logcat明确有 `SRV_RESPONSE_DONE status=completed`，但等待逻辑用了不含事件流的 `capture export 1`，把 done 错报为 `response_done_missing_after_playback` 并停止；已改为 `capture events 500` 且兼容字符串data，新增离线回归。原campaign唯一账本只有bc_00一次claim，B0未重放、第二次会话未启用；不能把离线补读改写为本轮通过。
- 8段时延：B0无上一回答目标不适用；B1/B2/C0（均0ms）及C200/500/1000/2000ms全部未播放、实际时延 NOT TESTED。固定容差未改，未命中项未删除。B0 raw/proc/uplink/assistant/played、KWS、T0–T15、云文本/回复、usage及双GPU结果均保存于 `tools/output/p108/conversation_bc_real/`；汇总 `analysis/summary.json`。
- **费用**：本轮1轮usage完整，官方token计算0.0008145元，账本结算 **0.000815元≤1.40元**；总账本spent=4.013977，reserved/active=0。驱动与分析修改后Python **55/55 PASS**；最终restore PASS，`LOCAL_LISTENING / wake_listening=true / privacy=false`，音量45。
- **D/F准入=NO**：B/C仅1/8物理覆盖，B/C实际时序完全未测，且需先验证 `capture events` 修复后的完整done/播放结束双边界。后续若获授权必须使用新campaign、重新模拟/preflight，不能复用本campaign或补播7段冒充本轮成功。未提交Git。

## 2026-12-31 Phase 10.8 连续交流测试驱动离线修复与D归因

- **本轮严格无真实云端、无物理播放、无预算新增。** 未调用 reserve/commit、未启动真实会话、未向小爱发 play_url；账本复核 spent=4.013162、reserved/active=0，预算新增 **0 元**。只修改 `tools/phase108` 测试驱动和离线证据脚本，未修改生产逻辑、KWS阈值或帧长。
- 新增 `p108_driver_core.py`：计划ID持久化一次性 claim（`PlanRequestLedger`）、独立 `ReplyProgress`、瞬态/恢复相位判定、固定容差与模拟时钟。真实驱动在进网前检查 campaign 重复，HTTP 请求前先落盘 claim；同一计划 ID 即使换 run_label 也不能重复请求，解决 B0 误判重复 HTTP。
- `p108_conversation.py` 的回复等待不再以会话累计 `downlink_ms` 判断单回复；每个请求记录基线，独立计算本轮音频时长。必须同时有 **response.done=completed + AudioTrack 播放结束** 才允许下一轮；9.36s 有下行但缺 done 只进入 `waiting_response_done`，超过事先 2s 完成宽限明确 `response_done_missing_after_playback`，120s 超时明确 `response_boundary_timeout`，均不补播。`RESTORING` 阶段测试停止不再归为生产故障。
- `not_attempted`/重复计划ID均标 **NOT_TESTED**，不再计入算法失败或“需重唤醒”；已播放但云端文本不符才列算法失败，覆盖缺口单独统计。假事件测试覆盖：瞬态 LOCAL_LISTENING/accepted_hit 不停止、首轮未完成绝不播下一条、同ID跨 run_label 仅一次、每轮时长独立、超时失败不补播、恢复停止不算生产故障。
- `p108_driver_offline.py` 使用 FakeVoice/FakeSpeaker 和18个真实计划ID完成 B/C/D/F 全模拟，**两次运行均18/18、唯一请求18、重复HTTP=0、累计downlink=126000ms而单回复超限=0、可重复结果一致**；无任何真实HTTP、设备或音箱调用。证据 `tools/output/p108/conversation_driver_offline/sim_summary.json`。
- 物理启动补偿仅做调度设计：`INITIAL_PHYSICAL_STARTUP_MS=3903.75`（B1=4036.25/C0=3771.25中位数），仅当 response.done 已完成且仍有预计播放剩余时可提前发 play_url；无可靠剩余时间则等待真实播放结束，不伪造提前量。最终仍以手机MIC声学起点相对真实播放结束计算。**事先声明容差固定：0ms±500ms，200/500/1000/2000ms±300ms**，不得在结果出来后调整；`SimClock` 验证调度不调用真实 sleep/播放。
- **D额外“你还告诉我”归因：自身回声优先但非排他。** 额外文本不在 D0「你觉得这个主意怎么样」或 D1「我想知道明天天气怎么样」源文本，不能由300ms停顿直接拆分；同一 s1420 仅一组 T7/T8/T9，无第二次建连。第二 T0=278307980、T11=278309396，与第一回答播放尾窗重叠；raw 对第一回答200ms短窗 NCC=**0.521279**，uplink 对第一回答短窗 NCC=**0.517172**，但整段 NCC 仅 **0.034748/0.025479**。因此不是用户句按停顿拆分，自身回声有支持，其他人声未被独立识别或完全排除。证据 `conversation_fix_validation/d/analysis/extra_turn_attribution.json`。
- D后续只允许单变量验证：保持 smart_turn_v2、阈值、帧长、提示词、D0素材不变，仅改变测试输出静音开关（正常外放 vs 测试静音），比较额外T0/T11及转录是否消失；若仍存在再查其他人声，本轮不调生产参数。
- **验证：Python 53/53 PASS，JVM 67/67 PASS。** 修复后零云端 preflight（B/C/D/F 三场景）全 PASS，素材本地HTTP校验成功、speaker_http_pulls=0、real_sessions=0、physical_playback=0、reservations=0，恢复全部通过。真实修复效果仍 NOT TESTED。
- **下一轮真实测试准入**：必须使用新 campaign，先确认18计划ID账本为空/无重复、模拟18/18与失败序列全绿、零云端preflight通过、固定容差和3903.75ms调度估计已写入计划、回复done/播放结束双证据可用、预算reserve与设备目标显式设置。然后才允许按 B/C→D→F 各自一次会话；生产缺陷/超时即停止相关场景，D另做一次上述静音单变量复验。未达到任一准入条件不得进网。

## 2026-12-31 Phase 10.8 B/C/D/F 真实连续修复验证

- **结论：整体 FAIL，暂不能进入 20 轮 G。** 本轮只复验 B/C/D/F，E/H/G 均 NOT TESTED；没有修改生产逻辑、KWS 阈值或帧长。复核另一任务尾窗“实际播放头与未播 PCM 自然时长取较晚”、关闭/主唤醒精确白名单均在，主/close 阈值均 0.25。arm64 增量构建 100.5s、vivo 安装启动 PASS；修正 preflight 对 IDLE 残留 `half_duplex` 的误判后，三场景零云端 preflight 全 PASS（云端/物理播放/预留均 0）。Phase 10.8 Python **45/45 PASS**。
- 固定 `qwen-audio-3.1-realtime-flash + longanqian_v3.1 + smart_turn_v2`、固定提示词、防写/工具/搜索、reconnect=0、stable half-duplex 物理 MIC；沿用首轮 18 段 WAV 及哈希。四次真实会话均建连、无 reconnect、各自 reserve=0.70，达到本会话上限后未再调用。计划覆盖 **8/18 段**，实际物理 HTTP 请求 **9 次**（含一次驱动误判后的 B0 重复）；未播放段全部 NOT TESTED。
- **驱动问题与修复（非生产改动）**：第一次 BC 在 KWS `accepted_hit` 后已经 SESSION_READY/SRV_SPEECH_START，旧驱动却把录音保存误判为未唤醒关闭，1.6s 上行即 debug stop；保留失败目录，使用四次上限内 `bc_r2` 独立锁复验。`accepted_hit` 不再等同窗口关闭，Python 回归通过。D/F 的“单回复10s”驱动护栏读取了会话累计 `downlink_ms`；D 各轮实际 PCM=1.2/2.0/9.92s，不能宣称单轮超10s，F 第三轮实际 11.6s 才构成真实超限。
- **修复前后量化（同 B/C/D/F 计划口径）**：物理覆盖 **3/18→8/18**；BC 自身语音第二轮 **1→0**、非预期 quiet 会话 **1→0**；D 完整云端转录 **0/4→2/4**；F 连续短句 **0/6→2/6**。B 的云端追问回复由无变为有，但立即性仍未达标；C 可测物理段 **0/5→1/5**，不能称 B/C 通过。
- **BC_r2**：B0/B1/C0 三段均获完整云端用户转录，无额外轮次、无误 quiet、无重复 response。B1 文本回复正常，raw MIC 源起点相对真实播放结束/FOLLOW_UP 为 **+4036.25ms**（NCC=0.494145），C0 为 **+3771.25ms**（NCC=0.511079），均 `timing_not_met`。请求前均 `playing=false`，所以不是尾窗继续阻塞，而是物理播放请求到声学起点仍有约4s延迟。第三轮「对」收到 9.36s 下行 PCM但 response.done/usage未完成，直到120s未形成下一边界；C200/500/1000/2000 四段未播放。
- **D**：300/600ms 两段获完整云端转录，但两次物理输入之间出现额外「你还告诉我」轮次，额外/自我语音候选=1；1000/1500ms NOT TESTED。D 因累计下行护栏停止，非单回复PCM>10s；额外轮次仍是进入 G 的阻塞。**F**：F0、「对」「不对」三轮转录及回复正常、无额外轮次/quiet；第三轮「不对」回复 11.6s 超单轮上限，之后「好的/不要/为什么/然后呢」未播放，短句成功 2/6。
- RTX 3060 Ti 双 GPU ASR：8 个已覆盖物理段中 **5 段可靠切分**，SenseVoice/Paraformer 均 **5/5 exact、mean CER=0**；D0/D1/F0 的 3 段切分 unknown，不纳入 CER。三个整 KWS 窗另存但不计用户段 CER。各会话保存 raw/proc/uplink/assistant/played、KWS、T0–T15、云文本/回复、usage 与原始 logcat；汇总 `tools/output/p108/conversation_fix_validation/analysis/summary.json`、`dual_asr.jsonl`。
- **费用**：第一次 BC 0.70（驱动提前停止、零轮次保守结算）、D 0.70（首轮 usage 缺失）、F 0.003360（usage完整）、BC_r2 0.70（第三轮 usage 缺失），新增结算 **2.103360 元≤2.80 元**；账本总 spent=4.013162，active/reserved/replay=0。四次 restore 均 PASS；最终 `LOCAL_LISTENING / wake=true / privacy=false`，小爱音量 45。
- **G 准入=NO**：8/18 覆盖不足、B/C 实际时延未达标、BC 第三轮未完成、D 额外轮次、F 2/6 且单轮11.6s。需先解决物理声学调度延迟、回复完成边界和额外轮次，再按相同条件复验未播放段；不得将本轮局部改善冒充连续交流全通过。未提交 Git。

## 2026-12-31 Phase 10.8 保存 PCM 受控矩阵与完整前缀采集

- 全程显式 `--target vivo`，真实云端/付费 API=0，未提交 Git。新增 `tools/phase108/p108_saved_pcm.py`、8 项纯 Python 指标/支配测试，以及同版本 PC 复核脚本 `p108_saved_pcm_pc.py`（sherpa-onnx **1.12.38**、相同 int8 模型/词表/maxActivePaths=64）。主唤醒使用 `20261231_151231_wake_physical` 的 **60 份实际 PCM**，close 使用既定核心 **38 份**：新八条件正词 24、自身复述 8、普通讲话 3、背景新闻 3；close 决策分母为 24 正+8 负，另 6 份自身复述因文本不一致或修复前状态保留诊断/NOT TESTED，不进入支配筛选。
- **主唤醒 Android 600/600 解码完成、0 NOT TESTED；100ms 与 20ms 各阈值计数一致**：0.15/0.20 均正 17/30、负样本误命中 15/30；0.25 正 17/30、负 14/30；0.30 正 16/30、负 14/30；0.35 正 13/30、负 13/30。没有任何“正不降低且负改善，或 D/F 改善且负不恶化”的候选，故未改生产阈值/帧长，也未做无依据物理 A/B。旧 60 份 PCM 均在 start 后才 arm，缺约 600~800ms 前缀，以上 17/30 只用于同 PCM 相对对照，绝不替代此前物理 29/30。PC 复核 600/600，与 Android **598/600 一致**；仅慢速「朵朵」0.35 的两个临界结果不同，未合并成收益。
- D/F 既有完整实际 PCM 起点相位对照（仅 2 份、不是物理通过率）：当前 0.25 下，0ms 为正式命中 0/2；20ms 为 1/2，D 返回非正式「朵朵你好呀」并被白名单拒绝；40/60/80ms 均为 2/2。证实起始特征/相位敏感，不证明可以靠生产帧长或阈值修复。证据为 `saved_pcm/wake_offsets_{20,40,60,80}ms_summary.json` 与既有 `kws_matrix/extra_traces/summary.json`。
- **close Android 380/380 解码完成、0 NOT TESTED；100ms/20ms 各阈值计数一致**：0.15 正 16/24、负样本候选 4/8；0.20/0.25/0.30/0.35 均正 15/24、负 2/8。0.15 虽多 1 个正词，却新增普通讲话 2 个候选且 phone2 由 6/6 降为 5/6；0.20 还有 phone0/phone2 之间的 trade-off；其余配置无净改善。高音量 phone15 在所有组合均仅 2/6 预期窗口命中，**无任何支配候选，不调整 close 阈值/帧长，NCC 不动**。自身复述 raw candidate 与最终文本守卫分开记录，离线候选不能宣称最终 quiet 安全。PC 复核 **378/380 一致**，两份差异均为 phone7/+12dB/0.15 的临界样本。
- 新增仅 Debug `wake test start ... capture`：`VoiceSession.startWakeTest` 在 stop 旧引擎后、start 新引擎前 arm 一次性 KWS 输入，启动失败撤销，默认 false 不改生产。`20261231_162115_wake_physical` 冒烟 **1/1 PASS**：arm 比播放请求早约 700ms、比 HTTP 拉流早约 6.5s，保存 8.2s 完整 PCM，实时与保存 WAV 离线均命中「你好朵朵」。只证明采集修复，不冒充主唤醒或 close 物理 A/B；因两组均无候选，A/B 为 **NOT TESTED（按规则不执行）**。
- 全阈值不可分后的本地二级确认评估：现有资产只有 KWS zipformer 与 CampPlus 说话人 embedding，没有通用本地 ASR；CampPlus 判断“谁在说”而非“是否说了唤醒词”，不能消除近音误唤醒，且 vivo 真实数据默认只读，未做新 enrollment。保留现有精确关键词白名单/文本守卫，不集成大模型，不虚构二级确认收益；新增本地 ASR/双模型二级确认仍 **NOT TESTED**。
- 最终直接 JDK/JUnit **67/67 PASS**，Phase 10.8 Python **44/44 PASS**；arm64 增量构建与 vivo 部署 PASS，`git diff --check` 无空白错误。恢复证据 `tools/output/p108/saved_pcm/final_restore.json`：`LOCAL_LISTENING / wake=true / playing=false / quiet=false`，手机音量 7、小爱停止、capture diag=false、一次性 KWS 输入 inactive。主矩阵证据 `saved_pcm/{wake_summary,close_summary,pc_wake_summary,pc_close_summary,inventory}.json`，逐样本命中/失败均保留。

## 2026-12-31 Phase 10.8 主唤醒逐帧诊断与精确白名单

- 全程显式 `--target vivo`，真实云端/付费 API=0。112 条源 WAV 仅用于离线敏感性：100ms/0.25、20ms/0.25、20ms/0.20 三配置均完成 **112/112**，每配置正式正样本 **24/24**、负样本 **86/88 无误报**（near05/06 各误报），guard=3；数字配置结果无差异，不能替代物理回归。逐帧 trace 保存输入样本/字节/ms 坐标、raw RMS/peak、decode 次数、keyword/tokens/timestamps 及配置 score/threshold；sherpa 绑定不暴露路径声学分数，所有 `path_score=UNKNOWN`，配置的 score=1.5 不冒充置信度。
- **D/F 旧实际 PCM 的确定根因边界**：0ms 起点在 100ms 与 20ms 下均 0 候选；只改变送样起点到 20/40/60/80ms 后均出现候选，证明存在起始特征/相位敏感性，不是阈值数字或 guard 拒绝可解释。旧 D 20ms 曾返回非正式自由文本「朵朵你好呀」并被旧逻辑当正式命中；因此新增 `isOfficialWakeKeyword`，独立主唤醒、Desktop 共享及默认离线入口只接受精确「你好朵朵/朵朵你好」，自由文本记录 `unlisted_reject`。播放期 close 的共享路径不启用该主唤醒白名单，仍把候选交给 NCC/文本守卫。新 APK 对同一 D20 实测 `official=0 / guard=0 / unlisted=1`，Desktop normal/D 命中、single/halou 不命中，feed **4/4 PASS**。
- 修复前完整物理基线 **84/84、HTTP 全有效、云端会话 0**：正 **41/42**，唯一失败低增益「你好朵朵」2/3；负 **22/42**。逐样本负例通过数：near01=0/3、near02=1/3、near03=2/3、near04=0/3、near05=0/3、near06=0/3，ordinary01~05 与 household_overlap 均 3/3，legacy_single=0/3、legacy_halou=1/3。所有 61 次实际命中文本都已是两个正式词，故这些历史结果不包含自由文本误计；98% 正 / 95% 负目标均未达到。
- liveTrace 诊断复测：低增益正样本 **3/3**，normal/D/F 各 **1/1**；near01/02 各误报 **1/1**，8 条轨迹均为正式词候选、guard=0。实时命中但保存 WAV 离线漏检的表观矛盾有采集前缀缺失：`startWakeTest` 内部先 stop 旧引擎，脚本只能在其后 arm，实际丢约 600~800ms 起始 PCM；`20261231_112456` 反序实验更只保存 700/900ms，已标无效且不纳入指标。旧 `103827` 的 4 个无有效 HTTP 轮也为 **NOT TESTED**，不计算法分母。正负 rawPeak/gain 重叠，未加绝对门控；主阈值、帧长与 close 算法未因此调参。
- 证据：`tools/output/p108/kws_matrix/offline/summary.json`、`offsets/summary.json`、`offsets/D_20_main_100ms_whitelist.json`、`desktop_feed_regression.json`、`20261231_104225_wake_physical/summary.json`、`20261231_111910_wake_physical/`、`20261231_112056_wake_physical/`。新增 JVM 白名单回归位于 `app/src/test/java/com/deskpet/eyes/platform/wakeword/WakeWordKeywordTest.kt`。未提交 Git。

### 白名单后新 APK 物理回归（10 正 + 10 负，各 3 轮）

- `20261231_151231_wake_physical` 共 **60/60 轮完成，HTTP 全有效、NOT TESTED=0、真实云端会话=0**。正式正样本 **29/30=96.67%**，负样本 **12/30=40.00%**，合计 **19 FAIL**；98% 正 / 95% 负目标均未达到。所有 47 次命中仍仅为两个正式词，guard=1、unlisted=0；D/F 新源各 3/3 只证明 wake_test 物理路径，不冒充旧真实云端对话场景已修复。

| 正样本 | 通过 | 负样本 | 通过（无误唤醒） |
|---|---:|---|---:|
| 你好普通 / 朵朵普通 | 3/3 / 3/3 | near_01 / near_02 | 0/3 / 2/3 |
| 你好快速 / 朵朵快速 | 3/3 / **2/3** | near_03 / near_04 | 0/3 / 1/3 |
| 你好慢速 / 朵朵慢速 | 3/3 / 3/3 | near_05 / near_06 | 0/3 / 0/3 |
| 你好 -12dB / 朵朵 +6dB | 3/3 / 3/3 | ordinary_01 / ordinary_02 | 3/3 / 3/3 |
| conversation_D / conversation_F | 3/3 / 3/3 | legacy_single / legacy_halou | 2/3 / 1/3 |

- 独立与 Desktop 共享入口对 D20 均返回空，close 干净源仍返回「闭嘴」，`kws_matrix/whitelist_entrypoint_regression.json` PASS。完整直接 JDK/JUnit **67/67 PASS**，Phase 10.8 Python **36/36 PASS**；arm64 增量构建与 vivo 部署 PASS，`git diff --check` 无空白错误。
- 最终恢复证据 `tools/output/p108/final_restore_whitelist_close.json`：`LOCAL_LISTENING / wake=true / playing=false / quiet=false / privacy=false`，手机音量 7、小爱停止、capture diag=false、一次性 KWS 输入采集 inactive。原 D/F 真实会话、真人长期稳定性和路径声学 score 均 **NOT TESTED/UNKNOWN**；未提交 Git。

## 2026-12-31 Phase 10.8 close_bi 八条件连续物理矩阵

- 全程显式 `--target vivo`、Mock/本地 KWS，真实云端/付费 API=0；复用中断前已经完成的 8 份 summary，不重复实验。手机音量 0/2/7/15 × 外部音源 0/+12dB，各 **3 轮**，小爱音量 45、中性回复重复 3 次；共 **24/24 轮完成且 HTTP 完整拉流有效、NOT TESTED=0**，每轮音量回读及口令 100% 落在 playing 区间均通过。总结果 **15/24 PASS、9 FAIL**，不凑分母。

| 手机 STREAM_MUSIC | 源 0dB | 源 +12dB |
|---|---:|---:|
| 0 | 2/3 | 3/3 |
| 2 | 3/3 | 3/3 |
| 7 | 1/3 | 1/3 |
| 15 | **0/3 FAIL** | **2/3 FAIL** |

- 9 个失败轮均为 `candidates=0 / hits=0 / echo_rejected=0`，不是 NCC 拒绝、文本守卫或播放门控把已有候选吃掉；失败轮仍持续送帧约 20.18~21.30s。源 +12dB 总计 9/12、0dB 总计 6/12，但 normal 7 没有改善，高音量 15 也不稳定；这只是外部讲话源增益，不是已证明安全的播放期软件增益，故未改生产阈值、帧长、NCC 或 AGC，close 高音量继续 **FAIL**。
- 既有高音量 6 份实际 playing-only 输入的 raw 0/+3/+6dB 与 proc 离线对照均为 **0/6 预期命中**，各对应负样本均 **0/6 误命中**，playing 区段 raw=proc；见 `close_physical/close_gain_diagnostics.json`。本矩阵文本拒绝分支未触发（中性文本），NCC 回声拒绝分支仍 **NOT TESTED**；既有自身复述文本保护与普通讲话/新闻负样本结论不被本次正词矩阵替代。
- 证据：`tools/output/p108/close_physical/` 下 8 个 `cont_phone{0,2,7,15}_close_bi_gain{0,12}` 独立时间戳目录；逐轮实际路径、通过/失败/NOT TESTED 均由统一审计 `physical_audit.json` 索引（含历史与本轮共 78 轮）。未提交 Git。

## 2026-12-31 Phase 10.8 BC 自我语音与非预期 quiet 根因修复

- **范围：仅 BC；本轮真实云端调用=0，D/F/E/H 未处理。** 复用 s1372 已保存 raw/proc/uplink/assistant/played、frames、T0–T15、KWS 与恢复事件，不重跑任何加锁真实场景。
- **根因一（生产尾窗缺陷）**：首轮写入 57600B=1.2s PCM，T15=247793618；旧逻辑仅信 AudioTrack 播放头，在 vivo 约一个 200ms 缓冲周期后提前得到 remaining=0。247793876 起 `playing=false` 再次放行，到 server barge=247794707 前接受 **31 个实时帧**（30 false+1 race true、 buffered=0），全部早于首轮 PCM 自然结束 247794818；第二次 T0=247794575，证明自身语音在 cancel 前已上行，不是 queued 旧帧。原始 playbackHeadPosition 数值未单独持久化，未伪造采样。VoiceSession 只有一个 AudioEngine，未见另一引擎路径。
- **根因二（独立 quiet 白名单缺陷）**：quiet 原因为 `playback_kws_朵朵你好呀`，NCC=0.2429；同一 `played.wav` 离线送入明确“闭嘴/别说了”关闭词表仍返回 `朵朵你好呀`、hit=1，证明 sherpa keyword 可为自由文本。生产代码此前接受任意非空 keyword，且助手文本「你好呀朵朵」与该字符串不完全相等，未触发自文本拒绝。quiet 先于 `RESPONSE_CANCEL reason=quiet_mode`，并远早于驱动恢复；不是云端工具/指令或测试恢复触发，与根因一不是同一缺陷。
- **最小生产修复**：`AudioTiming.kt:19-62` 让 `PlaybackWriteClock` 同时保留播放头与未播 PCM 自然时长下限，取较晚者；连续分片累计、空闲后新播放重新计时、flush 立即清零，不加固定长 sleep。`AudioEngine.kt:713,735,1036` 接入同一尾窗。`VoiceSession.kt:32,1758-1767` 仅允许精确「闭嘴/别说了」进入 quiet，其他 KWS 文本重置并拒绝；未调整 NCC、未关闭 quiet、未禁止 B 追问。
- **修复前后证据**：红测 `raw/p108_bc_red_tests_before.txt` 确定性失败于尾窗/白名单 API 不存在；修复后完整 JVM **66/66 PASS**（既有 `tools/run_jvm_tests.py --no-build` 直接 JDK/JUnit，Gradle 中文路径 worker ClassNotFound 不掩盖），Phase 10.8 Python **33/33 PASS**。arm64 增量构建、vivo 安装启动均 PASS。
- **物理 Mock（零云端）**：既有 review **6/6 PASS**（播放中关闭 KWS、播完才起 15s 窗、无音频立即起窗）。BC 同一 played PCM 的本地 Mock 完成首轮 FOLLOW_UP，KWS 候选 2、关闭命中 0、quiet=false；s1380 逐帧 **437 个 playing=true 帧全部 playback_gate、accepted=0**，201 个 accepted 全为 playing=false（17 个启动 buffered）。实际 played=8.92s、assistant=9.44s，二者不混用。证据 `conversation/bc/analysis/root_cause_fix.json`、`mock_played_after_capture3/`、`tools/output/p99/p990_review.json`；最终 restore PASS、LOCAL_LISTENING。
- **真实云端修复验证 NOT TESTED**：仍需统一验证 BC 同一物理 B0 不再产生自我语音第二轮/误 quiet、B 回答结束自然 0ms 追问、C 0/200/500/1000/2000ms 的手机 MIC/播放结束实测。不得用本轮 Mock 结果宣称真实 BC/B/C 已通过。未提交 Git。

## 2026-12-31 Phase 10.8 连续交流 A–F/H 第一轮真实物理测试

- **结论：整体 FAIL，不能宣称完成 21 段或连续交流验收通过。** 新增 `tools/phase108/p108_conversation.py` 与模拟/离线测试，固定 `qwen-audio-3.1-realtime-flash + longanqian_v3.1 + smart_turn_v2`、固定提示词、tools/search/记忆写保护、reconnect=0、15s 追问窗；G(20轮)按要求 **NOT TESTED**。Python **33/33 PASS**，五场景 preflight 全 PASS且云端/真实会话/物理播放/预留均为 0；本轮未改 Android 生产代码。
- 共使用 BC/D/E/F/H **五把单次锁**，失败不重试；实际真实云端会话 **3**（BC/E/H），D/F 未唤醒未建连。计划 21 段，实际发出 **6 次物理播放请求且小爱完整 HTTP 拉流 6 次**，其余 15 段因前序唤醒/会话终止未播放，保留 `not_attempted/not_tested`，没有数字注入或补播冒充完成。所有源≤5.607s；实际下行播放均<10s。BC/D 驱动观察窗 120.67s 含最后一次轮询开销，BC 实际云端会话约 14s、D 无云端会话；该驱动观察越界单独保留，不改写历史。
- **A** 只引用既有 `cloud_physical_fix1` 成功（1/1），无新会话/费用。**BC** 仅 B0 播放，「你是谁」双 ASR及云端转录完整，随后出现自身语音第二轮「我是朵朵。」和非预期 quiet；B1 立即追问未播放，B=0/1，C 的 0/200/500/1000/2000ms **0/5 可测**，不拿请求时刻伪造 0ms。
- **D** 仅 300ms 停顿源播放，600/1000/1500ms 未测。四段源 WAV 的分段文本、插入位置及精确零采样均校验；D0 整 KWS 窗双 ASR均能识别「你好朵朵，你觉得这个主意怎么样」，但未唤醒、无云端轮次，D 的精确用户切分/NCC=unknown，不归因云端 VAD。**F** 同样仅 F0 播放，整 KWS 窗双 ASR均完整识别「你好朵朵，我们明天去公园散步吧」但未唤醒；对/不对/好的/不要/为什么/然后呢 0/6 执行成功。
- **E** 两次 HTTP 拉流成立、能力问题转录完整且仅 1 个云端轮次，但 quiet=**0/1**。关闭词请求时 `playing=true / playback_close_active=true / fed=720ms` 只是请求状态；raw MIC 对「别说了」源匹配 NCC=0.108013，实际声学起点/相对播放结束时差保持 **unknown**，不把请求当作已达标播放中口令。**H** 热会话播放无命令两人普通聊天，双 ASR及云端均识别「周末一起去公园走走吧」，却产生回答「好呀，周末去公园走走挺舒服的……」，故热会话误插话 **1/1、H FAIL**。旧未唤醒负样本仅引用 `close_physical/20261231_033730_final_phone7_negative_speech` 与 `...033916_final_phone7_background_news`（各 1/1、paid_api=false），不与 H 混算。
- 统一口径：首句云端完整 **2/4 个已播放预期问题**；有效检测 **2/6 个已播放物理请求**；额外/自我语音轮 **1**；15 个计划后续音频均未进入下一轮，需重唤醒/新会话推断 **15**；过早判停 **0/3 个可测**，另 3 个已播放音频 unknown；明确非期望回答 **2**（BC自我语音、H误插话）；误 quiet **1**（BC）；E quiet 0/1。短反馈语义、长期稳定性与 C 实测延迟保持 NOT TESTED/unknown，不用缺失事件推断成功或失败。
- RTX 3060 Ti 双 GPU ASR完成：4 个可靠 NCC 用户段 + 4 个整 KWS 窗；D0/E1 因 NCC<0.25 保留双模型 unknown。raw/proc/uplink/assistant/played、逐轮 T0–T15 分组、KWS、云端文本/回复、usage 和原始 logcat 均按场景保存。总证据 `tools/output/p108/conversation/analysis/summary.json`、`dual_asr.jsonl`，素材 `manifest.json/plan.json`，逐场景 `analysis/{summary,t0_t15,steps_with_acoustics}.json`。
- 五次各 reserve=0.70；D/F 明确未建连均 abort=0，BC 因首轮 usage 缺失按整笔 **0.70** 保守结算，E/H usage 完整分别 **0.001373/0.001158**。本子任务新增结算 **0.702531 元≤4.20 元**，总账本 spent=1.909802，active/reserved/replay=0。五次 restore 均通过；最终回读 `auto/Tina/auto`、silence=600、reconnect=3、max_turns=30/max_session=900，`audio_test=false`，`LOCAL_LISTENING / wake_listening=true / privacy=false`，小爱音量 45。未提交 Git。

## 2026-12-31 Phase 10.8 c2_a 上行截断证据复测与第二条门控

- 先只做现有证据分析，再执行用户授权的最多 2 条、每条 reserve=0.30、总新增≤0.60 元真实会话。新增离线 `c2-evidence` 与单次 `c2-followup` 驱动，独立目录 `tools/output/p108/c2_a_followup` / `c2a_r4_default`；第二条由默认结果、完整上行、本地停止及 T11 共同门控，不自动追跑。Python **22/22 PASS**。
- 原 `vad_r3_c2_a` 与对照 `vad_r3_c1_a/vad_r3_c2_b` 的 accepted 帧逐帧和 `uplink.wav` 样本数完全对齐；KWS、建连、session.ready 均正常。KWS raw_peak 分别 7/8/7，WAKE_FRAME_CALLBACK delay=229/193/200ms，说明不是简单“采集无声/KWS未交接”。三者 accepted 上行分别为 **1.000s/42帧/peak30000**、**2.940s/139帧/peak27284**、**4.160s/200帧/peak30000**。
- 对实际 `uplink.wav` 运行 GPU SenseVoice/Paraformer：原 c2_a 分别为「你是。」「你 是」，均缺「谁」，CER=0.333333；c1_a 均完整识别「你是谁」，c2_b 均含「为什么」。Silero 在原 c2_a 仅测到末尾 592~1000ms 的 408ms speech，证明 PCM 末尾截在问题中间；c1_a/c2_b speech=992/1376ms。分段 RMS 估计 SNR=25.424/11.033/11.008dB，只作同算法参考，不是声学真值。
- 原 c2_a：T0 speech_started 后仅 97ms 出现 `STATE DISCONNECTING`，随后 12 帧以 `cancelled` 丢弃，无 T11、无 SERVER_ERROR、无重连，WS_CLOSE=1000 在本地停止后。`SESSION_STOP reason=debug/session_ended` 是确定事实，归因为**本地门控/提前停止造成截断**，不是已证实的云 VAD；具体是哪一个 IDLE/LOCAL_LISTENING 轮询分支触发停止仍为 **unknown**，未凭静态代码补写历史。采集与 KWS 不支持为主因，实际上行只证本地队列接受、不是云端逐字节 ACK。
- 默认复测 `c2a_r4_default` 保持 Audio3.1/longanqian/server_vad、threshold=0.35、silence=600、同一物理源 A，未改停止条件或云参数。它**未重现原零轮次症状**：实际 accepted 上行 5.340s/251帧，双 ASR 均含完整「你是谁」，Silero speech=2112ms、SNR估计14.730dB，T0→T11=1391ms，云端回答「我是朵朵，你桌面上的 AI 陪伴小伙伴。」。
- 但默认复测在第一轮回答播放时又出现 `speech_started`，自我语音被转写为「我是多。」并产生第二轮回答「朵朵？那咱俩重名啦。」，最终 `max_turns` 停止。因此严格 `pass_preliminary=false`，不能称整条 PASS，也不能借调 VAD 掩盖额外轮次；这是独立回声/额外轮次候选，不与原上行截断混为同一根因。
- 证据门控结果 `stop_not_cloud_vad_candidate`：默认已有 T11 和云端轮次，**第二条未预留、未创建运行目录、未进网**。本轮新增真实会话 **n=1**，无进网失败后重试，无任何 threshold/silence 改动，**不推荐变更生产 server_vad 参数**。
- 默认复测仅第二轮有 usage（部分实际价 0.000618 元），第一轮 usage 缺失，故按用户规则整条 **0.30 元保守结算**，不把未知记 0；本轮新增结算 0.30/上限0.60 元，总账本 spent=1.207271 元，active/reserved/replay=0。restore_exit=0，最终 `auto/Tina/auto`、silence=600、reconnect=3、max_turns=30/max_session=900，`audio_test=false`，`LOCAL_LISTENING / wake_listening=true / privacy=false`。
- 完整证据：`c2_a_followup/{evidence_comparison.json,rootcause.json,plan.json,cases/,frames/}` 与 `c2a_r4_default/{run_result.json,diagnostic.json,frames.jsonl,*.wav,restore.json}`；三次离线分析原始日志在 `tools/output/raw/p108_c2_evidence_*.log`。原 R3 结果未覆盖。Android 代码未改，未重复 JVM63/63；未提交 Git。

## 2026-12-31 Phase 10.8 R3 六条真实物理矩阵完成

- 用户明确授权本轮最多 6 会话、每条 reserve=0.30 元、总新增结算上限 1.80 元。新增独立 `--matrix-attempt r3`（`vad_matrix_r3 / vad_r3_*`）与通用 prep/check 失败立即停止驱动；fake 覆盖 check=false 后不得 run、预留必须 abort、后续案例不得执行。Python **20/20 PASS**；本轮 prep/check 全部通过，停止分支未在真机触发，R1/R2 原证据未覆盖。
- 六条均完成 1 次物理播放请求、1 个小爱 HTTP 完整拉流、1 个真实 WS 会话，六把 run 锁均存在；全部 connected=true、`WS_OPEN=1 / RECONNECT=0`，进网后失败不重试。固定源 A/B 与 R1/R2 矩阵 SHA 完全一致，A=3.348187s、B=3.248125s；最大下行 4.24s（<8s），最大观察窗 12.599s（<60s），固定提示词、真实 MIC、tools/search=false、audio_test+memory_test=false 防写及单轮/60s 约束均沿用。五条成功会话各有 1 条 `MEMORY_SKIPPED_MOCK`；失败条无云端轮次。
- 严格结果：**5/6 PASS，c1=2/2、c2=1/2、c3=2/2**。`vad_r3_c2_a` 已物理播放并建连，T0 speech_started=1，但 3.943s 后 session_ended，uplink=1.0s、response_created=0、云端用户轮次=0，标记 `failed_no_retry`，未修复或重跑。其余五条均恰好 1 轮，云端转录去标点/空白后 CER=0，自动问题匹配及回答规则通过；人工语义与事实正确性仍 `not_reviewed`。

| 案例 | 云端转录 → 回复 | 严格结果 | T14-T11 / T15-T11 代理 | 账本结算（元） |
|---|---|---|---:|---:|
| c1_a | 你是谁？→ 我是朵朵，你桌面上的 AI 陪伴小伙伴。 | PASS | 39 / 195ms | 0.000839 |
| c1_b | 为什么？→ 嗯？为什么什么呀？你好像没说完呢。 | PASS | 38 / 175ms | 0.000753 |
| c2_a | 无云端轮次/回复 | FAIL，不重试 | unknown | 0.300000（保守） |
| c2_b | 为什么。→ 嗯？什么为什么呀，你没说清楚呢。 | PASS | 901 / 1037ms | 0.000611 |
| c3_a | 你是谁？→ 我是朵朵，你桌面上的 AI 陪伴小伙伴。 | PASS | 513 / 593ms | 0.001779 |
| c3_b | 为什么？→ 你问的是哪方面的“为什么”呀？ | PASS | 476 / 554ms | 0.001594 |

- 延迟仅为服务端事件单调时钟差：T14-T11 是首云音频代理，T15-T11 是 AudioTrack 首次 write 返回代理；**不是人耳可闻播放头或声学延迟**。每例 `analysis/t0_t15.json` 均保留 observed/unknown；T3-T5 无独立主 KWS 路径证据，c2_a 的后续响应节点为 unknown，不以缺失事件补零。
- 双本地 ASR 首次误用系统 Python，24 个模型/区段结果报 `No module named torch`；原错误 CSV/JSON 保留为 `results_system_python_error.* / summary_system_python_error.json`。改用既有 `voice-analysis/.venv/Scripts/python.exe` 后，RTX 3060 Ti 上 12 次模型加载均为真实 cuda:0。六条 KWS 输入：SenseVoice 均识别「你好朵朵」、CER=0；Paraformer 均为「以 豪 朵 朵」、CER=0.5。实际用户问题段因服务端回调不是声学起点且 pre-roll 使裁切不可靠，双模型用户段与 CER 保持 **unknown**，不以整段 uplink 或固定源伪造结果。
- 六条预留均已结算或关闭，active/reserved/replay=0。五条 usage 完整，官方价合计 **0.005576 元**；c2_a 无 usage，不能把未知记 0，按该条 0.30 元保守结算。本轮账本新增 **0.305576 元**（上限 1.80），总账本 spent 从 0.601695 增至 **0.907271 元**，n_calls=8。分配置 c1=0.001592（actual complete）、c2=0.300611（actual unknown，含 0.30 保守）、c3=0.003373（actual complete）。
- 六次 restore 均 exit=0；最终回读 `model=auto / voice=Tina / turn_detection=auto / reconnect=3 / max_turns=30 / max_session=900`，提示词恢复 `minimal=false / fixed=false / wakehint=true`，`audio_test=false / inject_only=false`，capture diag=false；实时状态 `LOCAL_LISTENING / wake_listening=true / privacy=false`，无活动云端会话，小爱音量恢复 45。
- 汇总 `tools/output/p108/vad_matrix_r3/{summary.json,results.csv,results.json,analysis_index.json}`，逐例原始 PCM/事件/usage/restore 位于 `vad_r3_*`。仅 n=2/配置，c1 可作为下一轮 smart_turn 参数单变量候选；**不得据此宣称长期、真人或全面最优**。实际扬声器可闻播放头、真人语音、长期稳定性、阈值扫描和人工听感仍 NOT TESTED。Android 代码本轮未改，未重复上一轮 JVM63/63；未提交 Git。

## 2026-12-31 Phase 10.8 R2 fixed_prompt 根因修复与三配置零云端 preflight

- **真实矩阵仍未执行，真实模型/VAD/ASR/搜索/记忆写行为均 NOT TESTED。** 本轮只修配置驱动并做可重复的设备 preflight；未 reserve、未创建 run 锁、未准备/播放素材、未访问小爱音箱、未建连或启动真实会话，新增真实 API 费用 **0 元**，未修改 R1/R2 历史证据。
- R2 只保存聚合 `fixed_prompt=false`，没有三项查询回包，故历史 `minimal/fixed/wake_hint` actual 全部保留 **unknown**。静态确定的驱动缺陷为：`DevConfig.SPECS` 缺少 `voice_prompt_fixed`，`set()` 返回 `unknown_key`；`DebugReceiver` 丢弃该失败并伪报请求值 `ok=true`；Python 的 `all()` 短路且未保存分项，无法从旧 JSON 判断是哪一项失败。
- 最小修复：`voice_prompt_fixed` 纳入白名单并按 Boolean effective/apply；三个提示词写入命令返回真实 `set()` 结果与回读 `enabled`。`configure()` 保存每项 `actual/expected/pass/raw`，严格拒绝 minimal=false、fixed=false/缺失、wakehint=true 及任何写入失败，未放宽固定提示词、`audio_test`、工具/记忆防写、单轮/60s 或 reconnect=0 条件。
- 新增 `python tools/phase108/p108_cloud_physical.py preflight [--config all|c1|c2|c3]`，默认三配置；只配置、逐项回读和 finally 恢复，不调用 prepare/reservation/speaker/run，也不读取 `capture export`。fake 测试先红后绿，覆盖三种错误组合、写入失败、异常恢复、重复执行和禁止进入真实运行路径。
- vivo 三组均 PASS：c1=`qwen-audio-3.1-realtime-flash / longanqian_v3.1 / smart_turn_v2`，c2=同模型音色 + `server_vad`，c3=`qwen3.8-omni-flash-realtime / Tina / server_vad`。三组逐项均为 `minimal actual=true/expected=true`、`fixed actual=true/expected=true`、`wake_hint actual=false/expected=false`，模型/音色/VAD/vad_silence=600/tools=false/max_turns=1/max_session=60/reconnect=0/audio_test/privacy/KWS 单次接口检查全 true。证据 `tools/output/p108/preflight/{c1,c2,c3}.json`。
- 三组 `raw_global_memory_enabled=true` 是原全局配置，不误判为失败；有效保护依据为 `audio_test=true + memory_test=false`，并结合 `VoiceSession/CaptureStore` 的静态防写链。`tools=false` 使有效 extra tools/search 为 false，`QwenOmniProvider.session.update` 无 `enable_search` 字段；这些只是静态构造与设备标志证明，云端搜索和实际记忆写行为仍 NOT TESTED。
- 恢复检查全 true：最终 `model=auto / voice=Tina / turn_detection=auto / reconnect=3 / max_turns=30 / max_session=900`，`audio_test=false / memory_test=false`，三提示词标志恢复 `false/false/true`，capture diag 恢复原 false，最终 `LOCAL_LISTENING / wake_listening=true / privacy=false`。完整恢复证据 `tools/output/p108/preflight/summary.json`。
- 验证：Phase 10.8 Python **19/19 PASS**；arm64 Debug 构建并部署 vivo 成功。Gradle worker 因中文项目路径对 11 个测试类报初始化 `ClassNotFoundException`，复用既有 `tools/run_jvm_tests.py --no-build` 直接 JDK/JUnit 后 **63/63 PASS**，未改构建配置或 clean。真实矩阵配置前提已通过，但素材/音箱/预算本轮按要求 NOT TESTED，不代表真实矩阵已获授权或可以自动执行。未提交 Git。

## 2026-12-31 Phase 10.8 R2 真实矩阵重复预备失败停止

- **R2 真实会话 n=0，模型/VAD/ASR/时延/用量/T0~T15 均 NOT TESTED。** 使用完全相同的 3 配置×2 源、固定提示词、每案例 reserve=0.30 元及原验收口径，新结果独立写入 `vad_matrix_r2` 与 `vad_r2_c*_*`，R1 的六条 pre-network 失败记录未修改。R2 的 `RESERVE_ID` 传播正常，不再是 R1 的作用域错误。
- `vad_r2_c1_a`、`vad_r2_c1_b`、`vad_r2_c2_a` 均在 `check` 得到 `fixed_prompt=false`，其余配置检查（模型/音色/VAD/真实 MIC/单轮/60s/reconnect=0）为 true；三条均未播放、未建连、无 run 锁。第三个相同预备失败后按要求停止；停止时 `vad_r2_c2_b` 仅有 active 预留，随后无 run 锁证据下 abort。`vad_r2_c3_a/b` 未规划、未预留、未进网。
- R2 共创建 **4 笔** 0.30 元预留并全部 abort，新增结算 **0 元**；总账本仍为 `spent=0.601695 / reserved=0 / calls=2 / remaining=19.398305`。不存在真实会话音频或 diagnostic，因此未伪造双 ASR、文本、时延、usage、费用单价估算或 T0~T15。六行请求口径、四个实际规划案例和全部失败见 `vad_matrix_r2/{results.csv,results.json,summary.json}`。
- 工具增加 `--matrix-attempt r2` 独立路径、相同预留错误的立即停止测试、`matrix-finalize-stop` 外部停止后账本收尾、`matrix-analyze` 批量离线入口；修复离线费用说明的局部变量引用及多轮缺 usage 保守结算。完全离线 Python **15/15 PASS**，覆盖 R2 新路径、六条预留传播与相同预备错误首条即停。
- 最终 restore 回读全部通过：`model=auto / voice=Tina / turn_detection=auto / reconnect=3`，`LOCAL_LISTENING / wake_listening=true / privacy=false`，音箱音量 45。未再次运行真实矩阵，未提交 Git。

## 2026-12-31 Phase 10.8 真实模型/VAD 矩阵进网前失败与驱动修复

- **结论：本轮真实模型/VAD 对照 NOT TESTED，未获得任何新云端会话或 ASR 样本。** 新 APK 已部署 vivo；固定三配置（Audio 3.1 + smart_turn_v2、Audio 3.1 + server_vad、Omni 3.8 + server_vad）× A/B 两物理源的唯一矩阵共计划 6 条，但 `cmd_matrix` 将新预留 ID 赋给局部变量，未更新 `activate_experiment` 清空后的模块级 `RESERVE_ID`。六条均在 `prepare→reservation()` 以「既有预算预留不存在」中止，状态 `aborted_pre_network`，没有 `run_started.json`，云端会话/小爱物理播放/HTTP 拉流均为 0，严格遵循矩阵锁未重跑。
- 六个预留各 0.30 元均已 `abort`，不是六笔消费；本子任务新增结算 **0 元**。总账本保持 `spent=0.601695 / reserved=0 / calls=2 / remaining=19.398305`，仅增加六组 reserve/abort 资金流动记录。Audio 计划 n=4、Omni 计划 n=2，实际会话均 n=0；每模型实际费用、首音代理、文本对应及双 ASR 均无数据，不据驱动失败推荐敏感参数，也不宣称任何模型/VAD 优劣。
- 已补充 `global RESERVE_ID` 最小修复，并新增完全离线、临时账本的六案例模拟：每条 `prepare` 均能读取刚创建的唯一预留，六条独立 run 锁、结算合计 1.80 元且正式账本不受影响；Phase 10.8 Python **14/14 PASS**。该修复只经模拟验证，真实云端矩阵仍 **NOT TESTED**，既有 `vad_matrix/matrix_started.json` 继续禁止重跑。
- 新增只读 `matrix-summary`，输出 `tools/output/p108/vad_matrix/{results.csv,results.json,summary.json}`：逐条保留六个 reserve ID、失败明细、计划/实际样本数、每配置/每模型成本与空指标；汇总语义规则不代表人工评审，实际会话为 0 时相关字段为 null。六条原始状态保存在 `vad_matrix/matrix_state.json`。
- 验证与恢复：完整 JVM **63/63 PASS**；vivo `p107_device_regression.py` 八场景 PASS，`p990_accept.py --suite review` **6/6 PASS**，全程 Mock/无新增付费 API。恢复原 model=auto、Tina、turn_detection=auto、reconnect=3、原会话上限与音箱音量 45，最终 `LOCAL_LISTENING / wake_listening=true / privacy=false`。未提交 Git。

## 2026-12-31 Phase 10.8 播放回声门控根因与唯一修复验证

- **结论：根因已定位并最小修复，修复后唯一一次真实验证 PASS，自身尾音第二轮消除。** 修复前 `s1332` 为 2 个用户轮次/2 个 T0/2 次 response；修复后 `s1352` 为 1 个用户轮次/1 个 T0/1 次 response，`answered`、无 `turn_detected` 取消、无重连。两轮对照使用同一脚本、同一 3.348187s 物理源和同一帧口径，未删除第二轮历史或改判原结果。
- **证据根因不是凭文本猜测。** 首轮首次 AudioTrack 写入为 mono `234731076`，写入 PCM 1.2s；第 144 帧仍 `playing=true/playback_gate`，第 156 帧（258ms 后）却变为 `playing=false`，随后第 157~167 帧共 11 个高幅帧（rawPeak 最大 14659）逐字节进入 uplink，队列延迟 0~2ms；第 171 帧再次门控。1.2s PCM 不可能在 258ms 内播完，证明门控在播放中提前打开。播放后实时上行延迟中位 1ms、最大 4ms、无 >100ms 帧，排除 FIFO 恢复/旧帧积压。
- `response.done(cancelled/turn_detected)` 与第二个 T0 同毫秒返回；生产 `onResponseDone` 不清 `isPlaying`。随后 `onSpeechStarted→performBarge→AudioTrack pause/flush` 有真实日志，因此 turn_detected 是漏传回声的结果，不是提前清门控的根因。smart_turn_v2 只能对已上传 PCM 检测；stable 模式没有通用播放参考 NCC 上行过滤。既有 NCC 仅用于 natural 本地 barge 和 stable 关闭口令候选辅助，本轮 `localBarge=false`、关闭候选 0。离线麦克/播放 NCC 最高约 0.20，证据较弱，未拿它强行证明同源。
- 本地已有半双工与实际尾窗：空播放队列时用 `PlaybackWriteClock` 当前代次写入量与 `AudioTrack.playbackHeadPosition` 计算 `remainingPlaybackMs`，无固定 sleep；失效点是 `updateLevel` 在视觉 `level<0.02` 时直接清 `isPlaying`，绕过播放头。修复让视觉电平只驱动表情，`isPlaying` 继续服从剩余播放帧；抽出 `shouldBlockPlaybackUplink` 保持 natural 全双工不受影响。未全局禁追问、未改 `follow_up=15`、未加固定尾窗 sleep、未改本地关闭口令逻辑。
- 修改 `AudioTiming.kt`、`AudioEngine.kt` 和 `AudioTimingTest.kt`。修复前新增 JVM 序列测试先红（新决策接口 unresolved，3 条既有测试同时运行）；修复后该类 **5/5 PASS**，覆盖“播放中低视觉电平仍阻断 stable 上行、natural 仍可上传、播放头追平后 0ms 恢复追问”。完整 JVM **61/61 PASS**，报告 `tools/output/raw/jvm_tests.json`。
- vivo 物理 Mock：`tools/p107_device_regression.py` 八场景 PASS，包含播放中上传 0/0ms、结束后 2s 窗口、natural 播放期仍可上行和实际 FIFO 恢复；`p990_accept.py --suite review` **6/6 PASS**，连续追问/播放尾窗均正常。`p991_physical.py --suite close` 保留 **4/7 PASS、2 FAIL、1 NOT TESTED**：高手机音量下 close_bi/close_bie 均零候选，未隐藏失败；既有受控 `phone-volume=0` 场景另跑 **1/1 PASS**，播放覆盖 100%、候选/命中=1。自身复述文本保护通过，NCC 回声拒绝分支仍 NOT TESTED。
- 修复后真实调用前重新预留 **0.60 元**（`p108-f8655ee4877144959be6b60511665b54`），独立目录 `tools/output/p108/cloud_physical_fix1/` 原子单次锁；仍限 1 会话、1 轮、输入 3.348187s、播放 PCM 3.68s、观察窗 12.293s、重连 0。唯一回答：「我是朵朵，住在你家桌面上的小机器人。」；usage 完整：输入 687=文本675+音频12，输出59=文本13+音频46，官方价实际结算 **0.001695 元**。两次真实调用账本累计 **0.601695 元**，`reserved=0 / remaining=19.398305`。
- 同口径修复对照：高幅 `playing=false` 已接受帧 **11→0**，高幅 `playing=true` 门控帧 **52→123**；证据 `cloud_physical_fix1/analysis/fix_verification.json`。旧会话完整根因 `cloud_physical/analysis/root_cause.json`。已恢复原 model=auto、Tina、重连3、原上限及音箱音量，最终 LOCAL_LISTENING。实际扬声器可闻播放头仍 unknown；高音量物理关闭稳定性、真人追问及长期误触发率仍 NOT TESTED。未提交 Git。

## 2026-12-31 Phase 10.8 首个真实物理云端端到端会话

- **结论：真实物理链路打通，但严格单轮验收 FAIL。** 全程仅 1 次小爱播放请求、1 个小爱 HTTP 完整拉流、1 个真实 WS 会话 `s1332`，`WS_OPEN=1 / SESSION_START=1 / RECONNECT=0`，无数字注入、无 Mock 供应商、无重跑。`audio_test/data_class=mock` 仅复用为保护性隔离标签；实际日志明确为 `QwenOmniProvider`、`wss://dashscope.aliyuncs.com`、固定 `qwen-audio-3.1-realtime-flash / longanqian_v3.1 / smart_turn_v2 / tools=false`。
- 物理源为既有 `wake_nihao_normal.wav + daily_identity_01.wav`，拼接后 **3.348187s**、PCM16/16kHz、SHA-256 `52bf0b747d849326cf9a0914fe129b408fe271052c7e41ae1089ca7680d841`；小爱音量 45，HTTP 请求头 UA=`xiaoai` 且完整读取 107,186 bytes。实际唤醒前 KWS 输入单独落盘 **3.7s**，证明不是离线喂字或数字注入。运行观察窗 **13.273s**，低于 60s 硬上限。
- 同一 WS 内实际出现 **2 个用户轮次/2 次 response**：① 用户「你是谁？」→「我是朵朵，住在你桌面上的小机器人。」，随后因 `turn_detected` 取消；② 用户「我是。」（自身播报尾音）→「嗯？你是？」。因此真实链路、speech/transcription/response/AudioTrack 均有证据，但“只允许 1 轮问答”未满足；未为修复该问题再次调用云端。
- 已导出 raw/proc/uplink/assistant/played：`8.24 / 8.24 / 6.74 / 2.64 / 2.24s`，以及逐帧 `frames.jsonl`、42 个事件、完整 logcat。T0~T15 JSON 中 T0/T1/T2/T6~T15 有观察值；独立 KWS 路径未产生 T3/T4/T5，明确为 unknown。T1 只是小爱 HTTP GET、不是人耳可闻起点；T15 只是 `first_write_returned`，`played.wav` 不是扬声器播放头/实际可闻性证明。
- ASR：云端首轮「你是谁？」对参考「你是谁」CER=0。由于 T0 是服务端回调估计且存在预卷缓冲，首轮实际上行段无法可靠做声学起止切分，**实际用户段 SenseVoice/Paraformer CER 均为 unknown**；曾生成的错误候选切分不计入指标。作为独立证据，实际 KWS 输入双 ASR：SenseVoice「你好朵朵。」CER=0，Paraformer「李豪朵朵」CER=0.5。使用既有 `voice-analysis/.venv` + RTX 3060 Ti，未调用其他付费服务。
- 费用：首轮 interrupted 的 usage 为空；第二轮完整 usage 为输入 715（文本 697/音频 18）、输出 24（文本 6/音频 18），按官方价可确认部分费用 **0.0013965 元**。它不包含首轮已生成音频，不能冒充整次实际总费用；账本按既有预留 **0.60 元保守结算**，`spent=0.60 / reserved=0 / remaining=19.40 / calls=1`，未把未知费用记为 0。
- 最小代码改动：受保护会话停止时跳过记忆总结/合并/同步、人格收尾和家庭会话窗；OkHttp 禁止透明连接重试；新增 Debug 重连次数/音色配置及一次性、最长 12 秒的实际 KWS 输入采集（默认关闭）。三次增量构建 PASS，最终 APK 部署 vivo；实际运行中 `MEMORY_SKIPPED_MOCK` 两次，未走本轮家庭记忆/提醒/设备/个人资料写入路径。
- 已恢复原 `model=auto / voice=Tina / reconnect=3 / max_turns=30 / max_session=900`、原音箱音量 45、`audio_test=false`，最终 `LOCAL_LISTENING / wake_listening=true / privacy=false`。未提交 Git。完整证据：`tools/output/p108/cloud_physical/`，摘要为 `analysis/summary.json`，费用为 `analysis/usage_cost.json`，原始日志为 `tools/output/raw/p108_cloud_physical_logcat.txt`。驱动单次锁已存在，当前禁止直接重跑 `run`。

## 2026-12-31 Phase 10.8 中文语音素材与本地 GPU ASR 对照

- 新增 `tools/phase108/p108_dataset.py` 与 `test_p108_dataset.py`，复用 `phase412_huihui_tts.ps1` 本机 Huihui 离线 TTS、既有自身播放 TTS 缓存和 `voice-analysis` 双模型后端；`build / validate / asr` 支持幂等重建、全量校验、断点复用与指标重算。不足 100 条、缺参考文本、指定类别/语句缺失、WAV/SHA/组成时间异常均失败。连续两次重建 manifest 完全一致，SHA-256 `103b49722d6d3cef92c838196c951e462f770857ea0d664ad1ae172cc696de35`。
- 实际生成 **112 条** 16kHz 单声道 PCM16 WAV，112 个稳定 id/非空参考文本/文件 SHA 全部校验 PASS；总时长 **320.75s**、10,268,940 bytes，正样本 83、负样本 29。来源为本机 TTS 80、明确增益变体 18、拼接/停顿/背景混合 11、既有 TTS 缓存 3；**物理录制 0**。
- 类别：wake 22、daily 18、feedback 11、linguistic 19、close 11、household_chat 6、background 11、negative 11、self_playback 3。覆盖两种正式唤醒及音量/语速、连叫两次、唤醒后 0/800ms 讲话，身份/能力/情绪/天气/饮食/爱好/计划七类交流，指定短反馈与七类关闭口令，时间日期金额数字组合地名人名同音词，以及家庭聊天、电视新闻、程序化音乐背景下人声、相近发音、自身复述和无唤醒词讲话。混合音频保存前景/背景文本、源 SHA、增益和起止毫秒；背景不混入前景 ASR 参考，双模型一致不当真值。未执行这些语句的设备/家庭语义，未改 p990/p991 口径。
- RTX 3060 Ti、`cuda:0` 实测两模型均 **112/112、执行错误 0**；结果仅为本地 GPU ASR，不是云端结果。CER 去除标点/空白但不吸收数字 ITN 差异，数字/专名另按 manifest aliases 计分；关键词按条目出现计分，不统计重复次数。

| 本地模型 | 平均 CER | 完全匹配 | 关键词 | 数字/专名 | 平均/P95 延迟 | 音频实时倍速 |
|---|---:|---:|---:|---:|---:|---:|
| SenseVoiceSmall | 0.076855 | 78.5714% | 69/70 | 25/27 | 218.569/299.636ms | 13.1027× |
| Paraformer large | 0.026573 | 91.0714% | 69/70 | 26/27 | 213.019/312.276ms | 13.4440× |

- 双模型一致 **96/112=85.7143%**，仅为一致性。34 个模型行 CER 非零（含数字格式差异），关键词漏检 2 行、数字/专名漏检 3 行、执行错误 0。典型保留失败：`negative_near_01` 两模型均把「哈喽朵朵」识别为 hello 朵朵（CER 1.25，证明一致不等于正确）；两模型均把「幂次」写成「密次」、「沈悦」写成「沈月」；SenseVoice 把「一百零三元六角」写成「103元6元角」；`background_tv_wake` 两模型均把背景「是新闻」并入前景转录。逐条证据在 `asr/failures.json`，未删除或改判这些案例。
- 输出：`tools/output/p108/dataset/{manifest.json,manifest.csv,validation.json,wavs/}` 与 `asr/{sensevoice.jsonl,paraformer.jsonl,results.csv,aggregate.json,aggregate.csv,failures.json}`；初始 GPU 原始日志为 `tools/output/raw/p108_dataset_asr_initial.log`。Python **13/13 PASS**（新增 5 + 既有预算 8），最终 build/validate PASS。真人/物理采集、真机 KWS/回声/功耗、人工听感及真实云端 ASR 均 **NOT TESTED**；未调用真实云端 API、未操作真实家庭数据、未提交 Git。

## 2026-12-31 Phase 10.8 close_bi 物理声学定位与自身复述最小修复

- 全程显式 `--target vivo`、Mock/离线 KWS，无真实云端/付费 API、无 Git 提交。新增 `tools/phase108/p108_close_physical.py`，逐轮保存 voice state、原始/关键 logcat、CaptureStore 清单及 raw/proc/played/uplink、HTTP 时序、素材文本/SHA、精确 playing 帧输入；统一审计位于 `tools/output/p108/close_physical/physical_audit.json`（53 轮，不覆盖原始报告）。
- 原样 close_bi 基线 **0/3**：每轮 ready=true、约 13,020~13,040ms 送帧，candidates/hits/rejected 均 0。`playing=true` 帧数与 `playback_close_frames` 一致（第 2 轮均 652），播放期 software AGC target=1，故对应 raw/proc 字节一致；排除拾音断帧、active 门控和 AGC 改 PCM。raw 为软件 AGC 前、proc 为处理后，uplink 只含本地 WS 接受帧；播放半双工区段不上行。
- 原物理时序有测试缺口：首轮手机实际 playing 在约 7.63s 结束，小爱 HTTP 拉流约 8.54s 才到，口令落在非播放间隙并跨下一回复。完整 raw 离线命中包含实时从未送入的非播放 PCM，不能冒充实时应命中。改为 3 倍中性回复后，所有计分正词均要求 HTTP 后 0~4s 命中；无 HTTP 拉流为 NOT TESTED，迟到命中保留但不计召回。
- 干净源「闭嘴」20ms/100ms 均命中，但实际 playing-only 输入存在模型/声学边际波动。normal=7 原逻辑 0dB=0/3、+6dB=1/3、+12dB=2/3。阈值 0.1 出现非目标区段迟到命中，score=2.5 使完整中性回复误命中，100ms 零预注仅 6/12 且让部分原正样本退化；以上方案均未进入生产。SNR 仅保存为估算并明确 HTTP 不是可闻 T0，不用其伪造精确声学指标。
- **实际生产修复**：助手最终转录原先清空 `assistantBuf`，播放期自身复述候选到达时文本守卫已看不到本回复。新增 `PlaybackCloseTextTracker`，流式期可用、final 后保留当前回复快照，`response.created` 与停止时清除；`handlePlaybackClose` 改用该快照。修复前严格同文素材自身复述 **0/2**（candidates=4/3、hits=1、text_rejected=0），修复后 **2/2**（每轮 candidates=4、text_rejected=4、hits=0），日志分别覆盖「闭嘴/别说了」。JVM **59/59 PASS**，新增 3 项文本生命周期回归。
- 最终 APK 外部物理结果（音箱音量 45；讲话增益为独立源音频，不覆盖原始参考）：close_bi 手机静音/0dB=1/1，低音量 2/+12dB=1/1，normal 7/0dB=NOT TESTED（无 HTTP 拉流），normal 7/+12dB=1/2，高音量 15/0dB=0/1、15/+12dB=0/1；故 close_bi 高音量与稳定召回仍 **FAIL**，未宣称整体修复。close_bie 前序 0dB=0/2、+12dB=0/2，最终各 1/1，明确保留波动。
- 最终普通讲话 1/1、背景新闻 1/1 均无误关闭；此前普通讲话另有 2/2。自身复述文本拒绝 2/2；NCC 在候选时有求值，但 `playback_close_echo_rejected` 始终 0，**NCC 回声拒绝分支 NOT TESTED**。真人讲话、长期误触发率 NOT TESTED。
- FIFO 有效边界样本 `tools/output/p108/fifo/20261231_031952/result.json`：hold 2.86s，释放前 142 帧/2840ms；单次恢复 150 帧/96,000B，`flush_last=max=3.231615ms`，恢复期间新增 0、丢弃 0；取样至恢复间显式过期/容量丢弃 31 帧=620ms，账目一致，恢复后 pending=0。该耗时是 `@Synchronized flush` 方法体，不含等锁；无证据需要独立发送线程。前三次探针的超 3s/轮询扰动/播放门控失败目录均保留，未计入有效边界样本。
- 证据：`20261231_010513_baseline`（原始 3 轮）、`20261231_030800_before_text_snapshot_valid_self`、`20261231_031623_after_text_snapshot_valid_self_v2`、`physical_audit.json`；长原始日志在 `tools/output/raw/p108_*`。最终恢复 `LOCAL_LISTENING/wake=true/quiet=false/playing=false`，手机音乐音量 7，停止小爱测试播放，capture diag 已关闭。

## 2026-12-31 Phase 10.8 FIFO/上行可靠性

- 修复本地 WebSocket 已接受、随后 `onUplinkAccepted` 统计/日志/录音诊断抛异常时，异常被误当拒收并导致队首重发的问题。`OrderedUplinkBuffer.flush` 末尾新增默认 `afterAccept`：`sender=true` 后立即出队并统计，再逐帧隔离执行诊断；`VoiceSession` 仅在 sender 内调用 `sendAudio`/处理拒收，将元数据与 `onUplinkAccepted` 移到 `afterAccept`。旧调用参数顺序不变，发送线程模型未改。
- 新增低开销 flush 诊断：单次/最大耗时、单次接受帧数、单次恢复最大接受帧数/字节，以及恢复期间成功新入队/丢弃累计帧数，经 `voice uplink` JSON 输出。恢复口径为起始队列多于 1 帧或首帧 `wasBuffered`；耗时覆盖完整 `@Synchronized flush` 方法体，等价于本次锁持有时间且不含等锁，未伪称独立测得。正常路径仅增加内存计数与 `System.nanoTime`，无新增锁内文件 IO；构造器新增默认 `nanoTime` 仅供 JVM 确定性测试。
- 修复前红测：`python tools/run_jvm_tests.py com.deskpet.eyes.voice.OrderedUplinkBufferTest` 编译成功，10 项中新增项 1 项失败，断言期望接受 `[1, 2, 3]`、实际 `[1, 1, 2, 3]`，确定性证实首帧重发。
- 修复后绿测：同类 11/11 PASS；完整 `python tools/run_jvm_tests.py` 为 **56/56 PASS**（既有 54 + 新增 2，9 个测试类），新增计数测试使用确定时钟，不做耗时阈值断言，未修改 runner。
- 本节为前序本地实现记录：当时仅本地编译/JVM 测试，指标曾 **NOT TESTED**；同一工作区后续 vivo 真机边界实测见上方“close_bi 物理声学定位与自身复述最小修复”节。真实云端未调用、Git 未提交。

## 2026-12-31 Phase 10.8 独立云端预算账本

- 新增 `tools/phase108/p1080_budget.py`：复用 Phase 9.4 资金流动/重放/汇总辅助逻辑，独立账本固定上限 20 元；按唯一预留 ID 执行 reserve/commit/abort，重复终态幂等或明确拒绝，线程与进程文件锁防止并发超预留。实际费用未知时按整笔预留保守结算，不当 0 元；会突破上限的实际费用拒绝入账并保留预留。
- CLI 支持 `status/reserve/commit/abort`；首轮建议固定为 1 会话、2 轮、输入 8 秒、输出 16 秒、总音频 24 秒、墙钟 60 秒、首次预留 0.60 元，估算不扣免费额度。
- 本地 `python -m unittest discover -s tools/phase108 -p "test_*.py" -v`：8/8 PASS，覆盖 20 元边界、超额原子拒绝、未知/零实际费用、重复结算/中止及 40 路并发预留；全部费用路径为临时目录。正式 `tools/output/p108/budget.json` 仅初始化为 spent=0、reserved=0、calls=0、moves=0。
- 指定官方价格保存文本实际仅 324 行且截止于千问 Plus，四个目标 Realtime 模型价格/免费额度行均不存在，故与 `VoiceModels.kt` 是否匹配 **INCONCLUSIVE**，未改生产 App。真实云端 API、设备测试均按要求未执行，**NOT TESTED**；未改旧 `budget_94.json`，未提交 Git。

## 2026-12-30 Phase 10.7 音频采集、动态增益与上行可靠性

Phase 10.6.1独立归档提交：`f9810b906ad4c741f769f37c977ab98ec1c7f42f`。Phase10.7代码及审查包提交：`d33fe1509d68d35873b51a969eefbd42545ca43a`；后续仅文档交付记录见main。保留用户既有`.trae/rules/project_rules.md`修改且不纳入提交。

### 已落地修复

- 新增Android/JVM共用`SoftwareAgc`：默认`legacy_safe`保留旧目标/平滑，以当前帧及逐采样30,000峰值上限在写入前保护；旧`legacy`仅离线复现。`asymmetric/asymmetric_soft/bypass`保留Debug切换，不作为默认。
- 新增有界有序`OrderedUplinkBuffer`：96KB/3s容量与3s最大等待，WebSocket接受才出队；拒收保留队首、后续不越过，容量/过期/跨会话/取消有原因和计数。普通KWS唤醒提前完成交接，命中帧先缓存再回调。
- 新增逐帧元数据与`*_frames.jsonl`：raw/proc使用同一采集坐标，WS本地接受另写`uplink.wav`；pre/handoff不再混入实时proc。WebSocket接受仍不冒充云端逐字节ACK。
- 安静模式进入即取消不允许的上行补发；会话中开启隐私立即结束；数字注入隔离时proc只含注入源。

### 实测证据

- 36条真实原始录音×8变体=288输出，均由同一Kotlin生产算法回放；旧策略实际硬截断2,823采样、新增近满幅2,825，安全策略两项均0。31条有非空Silero人声掩码，空掩码不计入人声中位数。
- 低音量13条：安全策略相对旧策略人声中位差0dB；1条因峰值保护下降2.2754dB，SenseVoice/Paraformer文本变化0/1；人工听感仍NOT TESTED。非对称策略人声增益相对安全策略中位再降6.7671dB，未部署为默认。
- 7组历史偏移：统一符号后均得到外部相同数值；6组峰置信足够，s943峰间隔0.0092标不可靠。偏移不解释为网络RTT或PCM缺失。
- 直接JDK/JUnit 54/54、Python 10/10；Phase10.6数字/flush、vivo smoke、speaker、household、memory、persona均PASS。
- vivo故障注入8场景PASS：正常/拒收重连/ready均64,000字节逐字节一致；溢出260帧全部守恒且恢复为连续后缀；安静/隐私0旧帧补发；旧注入线程跨会话隔离通过；natural_mic raw/proc均80,640字节、126帧连续、109个WS接受事件唯一关联，clip_pct=0。AGC平均143µs、最大467µs/20ms帧。
- 闹钟首轮6/7为既有E99硬编码Desktop恢复与当前`desktop_mode=false`不符；测试改为读取初始配置后复测7/7 PASS。物理首轮9/14、最终11/14：最终`halou_duoduo`负例误唤醒及`close_bi`零候选仍FAIL，NCC拒绝分支NOT TESTED；`close_bie`和自身复述防误关闭恢复PASS。两轮报告独立保留，不调整门限掩盖波动。
- AGC配置实测：`asymmetric`启动生效、可回滚`legacy_safe`，生产配置拒绝不安全`legacy`。最终回读`LOCAL_LISTENING`、wake=true、privacy/quiet=false、natural_mic、stable、playing=false。

### 当前边界与交付状态

- 生产保持`natural_mic + stable + legacy_safe`；最新版已部署vivo并恢复正常唤醒监听。origin/main及github/main已同步并直接核验远程哈希。
- 真人1米唤醒率、有效讲话检测、首句完整率、20轮重复率、真人CER、点击声/自然度和真实云端逐字节接收均**NOT TESTED**；Mock/离线回放不替代这些指标。
- 完整报告、CSV、图表和试听音频仅保存在仓库外`22-手机宠物-data/voice-analysis/run/phase107/`；审查ZIP使用89文件白名单，断链/禁带/CRC检查通过，仅保存在仓库外，不提交Git。

## 2026-12-30 Phase 10.6.1 真实听觉问题深度诊断

基线：`3955718`。复用Phase 10.6真实音频、双ASR及事件缓存；未改生产音频配置/APK、未更换正式模型、未新增付费API、未上传资料包、未提交Git。保留用户既有`.trae/rules/project_rules.md`修改。

| 任务 | 完成条件 | 状态 |
|---|---|---|
| 数据关联与去重 | 明确27/52/188/36等集合重叠、来源、可用字段和缺失证据 | 完成；交集1/18/19，重复候选154条，排除测试/纯语气词64条 |
| 增益链路与36对复核 | 代码/参数来源、对齐、人声/噪声/SNR/削波、逐条文本和频谱 | 完成；36张逐对图及全字段CSV，估计对齐不冒充严格共同时间戳 |
| 27条云端分歧 | raw/proc/上传证据、双ASR、转录/回复、模型配置、上下文和A-H分类 | 完成；H20/F5/A1/G1，exact 9、多轮18，未宣称27条云端错误 |
| 188条未接受候选 | 每条事件链及三个修复的历史覆盖 | 完成；66已有回答、97 Desktop无云端证据、6 stay_quiet、19未知；修复直接证实0 |
| 重复讲话案例 | 文本相似度+时间轴+上下文，区分故障、正常重复和纠正 | 完成；50条优先审查候选不等于50次故障，4条有音频典型案例 |
| 分电平离线实验 | 多增益/限幅/降噪，候选改进/退化及人声完整性 | 完成；34原始×10变体=340条，双模型各340次错误0；低16/正常16/高2 |
| 试听标注页 | 优先20条、多版本同步、原音量/等响度、分类标注和导出 | 完成；独立Chrome冷加载Range/seek实测PASS |
| 独立审查ZIP | 离线可读试听、录音/图表/源码/CSV/报告、脱敏、≤100MB、SHA256 | 完成；33案例、272个ZIP条目、CRC/断链/隐私扫描PASS |

### 核心证据与结论边界

- 27.4089dB是3242个变更配对的**全文件RMS中位数**，其中3177个Desktop片段为27.5029dB；不是正式会话人声统一增幅。36对精确样本全文件RMS增幅中位17.9215dB，人声区估计逐帧增益中位2.5092dB；raw/proc静音中位93.3869%/75.6976%。
- 36对均无严格共同逐帧时间戳；同源SNR估计下降21、上升9，8对削波增加（全量20对）。不能据此统一宣称AGC改善或破坏，需逐条试听。
- 正式链是20ms动态AGC（24×/7000、0.25平滑、播放冻结、PCM16硬饱和）；Desktop为独立VOICE_RECOGNITION 40×/9000链。代码只查询系统AGC能力，未创建/启用；硬件/OriginOS隐式AGC仍缺证据。
- 三修复历史解释：startup疑似23、stay_quiet相关10、visual tail无法判定、直接证实0；不可相加为已修复漏听次数。原始拾音部分可用但不稳定，千问Realtime是否主要瓶颈尚未证实。
- DeepFilterNet在低电平实验中出现严重电平/内容丢失候选；固定增益和各AGC方案的候选改进与退化并存。无人工参考文本，所有“改进/退化”均非准确率结论，不修改正式配置。

### 交付与验证

- ZIP：仓库外 `22-手机宠物-data/voice-analysis/Duoduo_Phase10.6.1_Review.zip`；80,707,014 bytes（76.968MiB）；SHA256 `5310c63c3df3b37e72897e613ad1d2e6747589a5549c8ef063c3f412e37dfcca`。
- 典型录音33个去重案例：10分歧、10预处理、10未接受、4重复/纠错、5成功对照（类别允许重叠）；优先试听20条。不足类别不虚构，成功对照也需人工确认。
- 资料包含5份报告、逐条CSV、36对及典型案例频谱、关键源码、无损raw/proc/存在的uplink、静态试听页和Range服务器；隐私扫描本机绝对路径0、疑似密钥0，资源断链0，ZIP CRC PASS。
- Python `10/10` PASS。浏览器前三种旧同步方案冷加载失败后，通过CDP确认过早seek及服务器无Range两个条件；最终seekable检查+Range服务器实测：切换前1.286s，冷切后2.5秒为3.702s，连续播放、`seeking=false`；Range返回206。
- 试听启动：资料包内`python 06_试听页面/serve.py`，访问`http://127.0.0.1:8766/06_试听页面/`；也可直接打开静态index.html。原音量与EBU R128 LUFS等响度分离，标注仅localStorage/显式导出。

### 仍需用户/真人确认（NOT TESTED）

优先20条参考文本及听不到/听错/截断分类；约1米正常音量连续20次交流、第一次/第二次讲话内容与音量；真人CER、语义正确率、被迫重复率、距离唤醒、长时误唤醒与温升；后续Debug分电平增益/软限幅真机A/B。GPU本地ASR辅助审计价值已证实，替代正式Realtime尚未验证。

## 2026-12-30 Phase 10.6 听觉系统专项优化与GPU本地语音分析平台

基线：`c766a9c`。保留用户既有 `.trae/rules/project_rules.md` 未提交修改；真实音频、转录、模型权重及私人报告仅保存到仓库外 `22-手机宠物-data/voice-analysis/run/`。

| 任务 | 状态 | 实测结果 |
|---|---|---|
| 资产与环境盘点 | 完成 | 19,549条文件记录、10,214个唯一内容；真实独立原始录音3,247条/177.20分钟；Silero估计有效人声25.74分钟 |
| GPU分析平台 | 完成 | `setup.ps1`实跑PASS；SenseVoiceSmall与Paraformer各6,532个唯一结果、错误0；真实CUDA推理、缓存、重试和断点续跑可用 |
| 全量质量与识别对照 | 完成 | 3,244对真实raw/proc；质量分析19,546成功/3个空测试音频失败；6,514行多模型对照及100条专项回归候选 |
| 音频链路审查 | 完成 | `docs/VOICE_AUDIO_CHAIN_PHASE106.md`覆盖采集、AGC、KWS交接、WebSocket、Realtime、播放与诊断，并区分实测和证据边界 |
| A/B与代码修复 | 完成 | 100条×8变体及5条物理TTS对照；无可靠统一增益收益，正式配置保持`natural_mic + stable`；仅落地确定性时序/生命周期/诊断修复 |
| 分轮诊断 | 完成 | Debug显式完整诊断、四类PCM、统一session/turn时间轴、容量/保留期和一键严格导出；日常`diag off` |
| 本地评测页 | 完成 | 127.0.0.1试听、筛选、多模型文本和人工标注；浏览器及HTTP测试PASS，未以伪标注阻塞交付 |
| vivo部署与受控验收 | 完成 | 18/18 Android、9/9 Python、vivo Mock 33.8秒、物理KWS 7/7、数字PCM与flush回归PASS；恢复正常监听和原配置 |
| 真人验收 | NOT TESTED | 真人CER/语义、1米20轮、距离唤醒、首句完整、重复率、8小时误唤醒及长时温升均需真人/长期使用验证 |

### 数据口径与听觉结论

- 62个精确raw按来源分栏：36个真实单轮raw/proc、15个`audio_inject`单轮raw/proc、11个真实recent精确raw；真实且带云端转录的raw/proc对照36个。多轮拼接会话不冒充单轮，人工参考文本为0，不统计真人CER。
- “听不到”的已证实代码风险：采集启动首帧竞态、视觉音量尾窗额外阻塞上行、首轮`stay_quiet`误停新讲话；均已修复。历史另筛出188条未接受但含Silero/本地清晰内容候选，只是复核线索，不等于188次真人漏检。
- “听错”的线索：raw整体电平偏低；proc中位RMS增加27.4089dB、活跃帧中位增益17.9753dB，20对削波增加；52条精确轮次/独立segment双模型文本显著变化，27条本地一致而云端不同候选。无人工真值时不宣称云端错误率或本地纠错率。
- 上传证据：本轮数字注入源PCM在proc中逐字节完整，独立segment的proc缩短超过100ms为0；但历史proc只表示尝试提交、新proc只表示本地WebSocket队列接受，均不证明云端逐字节接收。
- A/B未支持盲改生产音频参数：固定2×的中位原文本距离最小但无真值；DeepFilterNet直接处理低电平raw出现78/100近静音幻觉候选，不采用。物理TTS原音/2×的SenseVoice CER均0.05，4×升至0.15；AGC只改善Paraformer（0.25→0.15）。

### 修复、GPU与设备证据

- Android：启动前初始化回调/上行缓冲；播放尾窗按AudioTrack播放头并用代次处理flush；拒收帧不再计入sent/proc；无usage挂起按seq判断；重复done保留create失败重试与续答边界；PCM16削波统计修正；采集队列改AtomicInteger。
- GPU：RTX 3060 Ti 8GB、PyTorch 2.6.0+cu124。累计非缓存吞吐SenseVoice 78.1034×、Paraformer 23.2935×实时；32条人声基准和显存详见外部`gpu_benchmark.json`。Whisper large-v3-turbo下载受阻，**NOT TESTED**且未纳入结果。
- 真机：`s1155`数字PCM完整；`s1157`在flush后完成第二个两轮Mock会话，raw/proc/assistant/played全部严格导出，playing状态清除。最终`LOCAL_LISTENING`、KWS已加载、`natural_mic/stable`、`audio_test=false`、`inject_only=false`、half-duplex开启；当前显示的上次provider为Mock，无活动云端会话。
- 完整外部报告：`PHASE106_REPORT.md`；资产/质量/配对/对照CSV、100条回归集、波形频谱、A/B、物理TTS、GPU日志和试听标注页均保存在仓库外。新增付费API调用0，手机正式对话不依赖PC/GPU。


## 2026-12-30 Phase 10.5 历史真实录音全量回放与声纹优化

基线：`f4227a6`。原始数据与交付报告保存在仓库外 `22-手机宠物-data/voice_p0/20261230_073502`；真实音频、声纹、数据库及私人正文均未进入 Git。

- **资产口径**：聊天库标记real用户消息946条/230会话；Capture可关联真实对话244轮/81会话。当前补拉+旧归档恢复全部会话raw/proc；62个唯一精确turn，另有13个无法映射的recent精确音频。真实独立segment 3179条（raw+proc 6358文件），四分钟录音26段均归为同一原始录音组。旧“303轮”为滚动观察记录，不是唯一对话；旧62空结果为46有观察未回快照+16无观察。
- **正式回放工具**：`tools/p0_voice.py` 新增 inventory、replay-prepare/preprocess、speaker-replay/report、speaker-dump；复用正式SpeakerEngine模型、动态阈值、最短时长、质量和身份决策，独立实例禁观察/recent/学习/DB/记忆副作用。保留probe作底层分析；支持替代库、Top-K、20ms VAD/归一化、2s前缀、12s上限和全覆盖分块、密文指纹及监听状态恢复。
- **全量真实结果**：合并7224条真实文件/流式块，0读取/模型ERROR；6406条达到正式门槛的输入全部有模型结果（100%），818条UNKNOWN_SHORT。总体推理P50/P95=79/456ms。MATCH262仅为无标签分布，未冒充准确率。
- **对照实验**：开发身份组与最终留出按原始录音组隔离。A–F及采集模拟均2/7，Top-2为1/7；预处理后自然MATCH分布未升。按冻结规则保留当前原始音频+max1，不降阈值、不改生产预处理。A原始/B当前留出均3/6，合并既有跨链路均5/13；陌生人/回放0/13误接受，当前库另一成员误认0。男主人真实自然对话>=90% **未达到可验证状态**，可靠自然标签不足。
- **根因证据**：录音器组内正式回放4/4，但严格跨链路仍5/13；自然锚点改善同采集域分布而非跨场景泛化。raw/proc 3179对中proc分数中位+0.0309，3对改变判定；设备soft_agc=true、AEC/NS=false。精确自然样本相似度双簇，支持采集域/模板覆盖问题，不支持简单降阈值。
- **Code Review修复**：工具结果WebSocket发送成功后才完成并合并续答，覆盖失败/取消/旧连接/重复done；空PCM新turnId与EMPTY_PCM；不可变session/generation/turn/captureKey绑定；SELF_INTRO终态；提交时数据保护快照；DB成功才消费pending；回写原session和dataClass；消息insert失败不伪装成功。
- **自动学习**：core保护、来源分离沿用；AES-GCM候选独立暂存，24h过期，跨session二次确认且候选相似度达到正式阈值才入库；重复/低质量/自播放/受保护任务拒绝，确认前备份并滚动审计。长期真人学习收益NOT TESTED。
- **验证**：直接JUnit 28/28 PASS；arm64编译/部署PASS。vivo综合Mock、speaker、household、memory、persona回归PASS；破坏性步骤按规则仅WSA沙盒，本轮SKIP。最终LOCAL_LISTENING、KWS开、持续桌面关、natural_mic/stable、half_duplex=false，男女向量与元数据和任务前完全一致。
- **交付**：仓库外 `analysis/Phase10.5_Report.md` 与 `analysis/delivery/`（资产统计、7224条CSV、失败分类、14行实验对照、raw/proc及质量分组、相似度图、最终留出结果、校验清单）。Gradle测试入口仍有既有中文路径初始化ClassNotFound，已用相同编译产物直接JUnit验证，未冒充Gradle PASS。

## 2026-12-30 语音交互全链路 P0 专项（本轮）

基线：`3cd2d70`；现场在安装/重启前保存于仓库外 `22-手机宠物-data/voice_p0/20261229_233807`。真实录音、声纹、数据库与导出报告均未放入 Git。

### 根因与修复

1. **唤醒后主线程被关闭词模型准备阻塞**：stable 每次唤醒在 `VoiceSession` 调 `wake.prepareShared`，配置切换会 stop/join/release/load，实测完整准备 **713ms**（模型加载 680ms），且会提前停止 handoff。现改为会话 ready、麦克风交接后后台准备；正常 KWS 路径不再做最长 300ms 首帧等待。拒绝词不再占用正式唤醒冷却。
2. **真正听到声音晚于首帧写入约 1 秒**：旧 AudioTrack 请求 1 秒缓冲，vivo 的 `T15 首次写入 → T16 播放头推进` 为 **983/1005/1012ms**。改为最小 200ms 流式缓冲后，同链路两轮为 **105/114ms**（另一次首轮 93ms），L3 回归通过。T16 是首次观察到播放头推进，不等同人工听音验收。
3. **response 弹窗是真实重复创建**：完整 72 小时 115 个真实轮次中有 **6 次** `Cannot create response while another response is in progress.`。现统一 `ResponseLifecycle`：活动/在途/多工具时合并排队，`response.done` 后续答；按服务端 response_id 拒绝迟到 done、过滤旧 socket；取消时清排队并禁止旧工具重新触发回答；3 秒内不重复 cancel。保留完整 error/status/source/callId 诊断，未隐藏弹窗。
4. **男主人声纹学习死锁**：旧自动学习即使已 MATCH，仍要求 `similarity >= threshold+0.05`，真实 0.56–0.61 样本无法进入。现保持识别阈值 **0.56** 不变，高质量 MATCH 可学习；UNKNOWN 只在可信自我介绍锚定窗口按独立门控学习，低质量/测试数据仍拒绝。
5. **声纹空结果不是单一原因**：72 小时 62 个空结果中，**46 轮引擎有结果但采集快照为空，16 轮无引擎观察记录**。已增加按原 turnKey 的迟到/早到双向回写、短语音明确结果、异常兜底回调、空 PCM 跳过原因；旧结果不会应用到新会话。

### 男主人新录音与离线算法证据

- 原录音 `man_1229.m4a`：**242.681s / 7,757,842 bytes**，SHA-256 `084e105fa91e9eb3b135521a24bd82c422346c91206769e72677e9e3d420a1`；手机原文件未修改。
- 16k 单声道 PCM16 + Android Silero VAD：26 段 3–8 秒不重叠片段，25 段声学质量合格；**18 reference / 4 validation / 4 guard**，按连续时间 70/30，边界两侧各 8 秒隔离。CAM++ 192 维，设备批量推理单段 P50 78ms。
- 原库 max：新录音独立验证 **0/4**；增加 4 个参考代表段后的 max：**4/4**，13 条陌生人/回放均 **0 误接受**。Top2、加权、多中心没有带来独立集收益，故不增加运行时算法复杂度。历史跨链路男主人仍为 **5/13**，不能宣称日常 90%。
- 真实近期 15 条 PCM（无可靠身份标签，仅分布分析）：新增录音器样本没有提升；一条真实 0.605 高置信样本模拟学习并排除自身后，`MATCH` 分布 **1/15 → 9/15**。独立负样本仍 0 误接受。
- 最终设备库：男主人 **8 core + 3 natural + 1 learn = 12**；女主人 **7 段（含隔离 2 段）不变**。备份 `vp_backup_1798567560382.json`，失败可恢复。最终 APK 的 Android `probeSegments` 实测：独立新录音 **4/4**，负样本 **0/13 误接受**。

### 诊断与前后实测

- 所有新 CaptureStore 事件同时记录墙钟、`event_mono_ms` 与 `recorded_mono_ms`；覆盖 T0–T16、response 来源/id/cancel 原因/tool callId、声纹提交/结果/回写。T0/T1/T5 等无法直接测量处明确标估算或系统接受，不冒充实测。
- 最终唤醒入口 Mock：主线程反馈 **20ms**、下一帧回调 **77ms**、90ms 本地确认音系统接受；此前另一轮为 27/96ms。真实唤醒词声学成功率与真人连续讲话漏音 **NOT TESTED**。
- 最终播放头指标见上；真实云端 T11→T16 单调样本当前为 **0**，不得用 Mock 的固定事件流冒充云端 P50/P95。
- `tools/p0_voice.py` 支持现场、索引、录音、VAD、特征、算法评估、备份导入与设备验证；`report` 支持最近 24/72h、指定故障前后窗口、错误前 30s/后 15s、真实/Mock/注入分类、声纹覆盖及延迟分位数。现场 SQLite 旧页损坏时优先从完整归档索引进内存视图。

### 验证、配置、费用与未达标项

- 编译：arm64-v8a Debug PASS，APK **97,106KB（约 94MB）**。
- JVM：**11 项** ResponseLifecycle/SpeakerLearningPolicy 测试 PASS。Gradle worker 在本项目中文路径下有 ClassNotFound 问题，测试类由 Gradle 编译后使用同一 JDK 直接运行，非伪造测试。
- vivo：最终 L3 `smoke + speaker + household` **PASS**；声纹清空/注册、留言写入等破坏性步骤按真实数据保护规则 **SKIP**。Android 声纹独立正负样本 PASS。
- 已恢复：`LOCAL_LISTENING / wake_listening=true / natural_mic / stable / vad_silence=600 / follow-up=15s / model=auto / soft_agc=true`，无注入、无 Mock 会话。电量 100%，采样 CPU 25%，传感器 `max_temp_c=71.6`（不是体表温度）；初始高内存现场保留，未声称本轮已降低内存。
- 本轮新增付费 API 费用 **0 元**；未调用真实云端计费测试。
- **NOT TESTED / 未达标**：真人唤醒成功率、唤醒词结束至命中 ≤300ms、真人连续说话漏音与确认音回采、真实云端 response 弹窗是否完全消失、真实云端热/冷会话 P50/P95、真人日常男主人识别率 ≥90% 与跨成员误认、真实轮次声纹覆盖率接近 100%、长时功耗/温度。需要后续正常使用数据或真人验收，不能用本轮 Mock/离线数据代替。

排查命令（路径按当次现场替换）：

```bash
python tools/p0_voice.py index <scene> --target vivo
python tools/p0_voice.py report <scene> --hours 24 --vp <vp_dir>
python tools/p0_voice.py report <scene> --around-ms <wall_ms> --window-minutes 15 --include-text --vp <vp_dir>
python tools/p0_voice.py evaluate <dataset> --enrolled <emb_dump.json> --recent <vp_dir> --scene <scene>
python tools/p0_voice.py speaker-verify <dataset> --target vivo
```

## 2026-12-29 项目长期授权规则

- 已在 `.trae/rules/project_rules.md` 增加仅限本项目的长期授权：项目脚本/工具/Skills/DevExec MCP、ADB 设备操作、APK 构建部署与自动化测试、项目相关设备及服务、可恢复的临时测试配置、Git 提交及双仓库同步。
- 授权范围内失败可自主分析、修复和重试；真实家庭数据删除、清库/恢复出厂、超预算付费、项目外设备操作及重大不可逆操作仍需单独确认。保留禁止 force push 及既有安全约束。
- 已核查 TRAE 官方权限文档：可在“设置 > 权限审批”配置模式，并在用户级 `~/.trae-cn/permission/global.json` 配置命令与 MCP 规则；未查到项目级权限白名单文件。本次未修改全局权限配置。
- 仅规则与进度文档变更，无代码改动，编译和设备测试不适用。

## 2026-12-29 声音识别变慢只读排查

- 未改业务代码、未发起新云端/付费调用；读取 vivo 当前配置、唤醒统计及既有 capture 数据（导出 1000 轮，其中真实 75 轮）拆分唤醒、转录、声纹、建连和首音耗时。
- **唤醒变慢的确定变化**：Phase 9.9 将 41 种口语唤醒（含短「朵朵」）收紧为仅「你好朵朵 / 朵朵你好」，旧说法不再命中；必须听完整四音节短语才回调，体感会更慢或需要重说。当前本地 KWS 每 100ms 帧推理 avg=13.77ms、P95=49ms、max=103ms，6715 帧/671.6s 跟得上实时，未发现本地推理或采集积压。
- **最终转录有轻度尾延迟**：有效样本中，speech_stopped→最终转录的中位数 12-28 为 340ms（n=24）、12-29 为 473ms（n=9）；今天 20:23 左右 3 轮为 1.208/1.374/1.448s。相同时段 speech_stopped→首音中位数仍约 13ms（12-28 为 12ms），且多轮 response_created 早于最终转录，说明回答未被最终 ASR 收尾阻塞。当前仍使用 qwen-audio-3.1-realtime-flash，近期未改 QwenOmniProvider/ASR 配置；云端 ASR 与网络波动的具体占比 INCONCLUSIVE，未盲目调参。
- 声纹推理近期真实轮约 205–453ms，处于既有正常范围；最近真实唤醒会话云端 ready=643ms，未见建连异常。BoopFace 增加 CPU 占用，但 KWS 帧率与推理分位未支持其为本次主因。未重新做真人定向复测（NOT TESTED）。

## 2026-12-29 Phase 10.4 动态瞳孔

- 基于 bot + 201 冰透蓝 + 3D + 125%，仅在本地 `index.html` 包装层加入 SVG 瞳孔；官方 `src/` 无修改。深虹膜保留，内部为近黑圆形瞳孔和左上方柔和白色高光。
- 瞳孔插入官方眼组及运行时 3D 眼片，同步原眼睛 clip-path、眼睑 mask 和透明度；眨眼/眯眼/睡眠及特殊合并表情使用原轮廓裁剪或隐藏。说话状态跟随官方 `InputBase` 的眼形和音量变化，避免被语音眼片覆盖。
- 双眼协调平滑移动，含随机小注视和微运动；触摸看向触点，聆听正视、思考向上。支持试验命令 `boop pupil size 40|55|70`、`highlight on|off`、`gaze auto|center|left|right|up`。
- 真机同一 NEUTRAL 正视对比：`artifacts/phase1_5/phase10_pupil/pupil_sizes.png`、`pupil_sizes_close.png`；六组有无高光全屏及近景：`pupil_highlights.png`、`pupil_highlights_close.png`。
- 根据体验反馈保留高光，并将原先固定的左上高光改为小幅度、缓慢漂移，双眼带少量相位差；不闪烁、不改变瞳孔尺寸。补充验证 `artifacts/phase10/pupil_highlight_drift.mp4`（9.69 秒）及 `pupil_highlight_drift_frames.png`。
- 动态录屏 `artifacts/phase10/pupil_demo.mp4`：45.48 秒、2400x1080、52.13fps，解码 PASS；含自然观察、触摸转头、开心、聆听、思考、说话、睡眠/唤醒。关键帧 `pupil_demo_frames.png`，说话段瞳孔已核验可见；完全睡眠裁剪图 `pupil_sleep_closed.png`。
- 当前采用 **55% + 有高光 + 高光缓慢漂移**；其他造型、皮肤、尺寸和业务功能不变。瞳孔尺寸与高光参数仍可通过调试命令调整，相关实现与真机验证代码随本轮提交。

## 2026-12-29 Phase 10.3 BoopFace 最终视觉与状态映射

- 最终默认并持久化 **bot + 201 冰透蓝 + 3D + 125%（放大25%）**；只使用官方 size，未修改眼睛参数或上游源码，常驻提示继续隐藏。
- 状态映射：CONNECTING=`affirm` 轻微点头；LISTENING=`observe` 双眼观察；THINKING=`think` 双眼与视线移动；SPEAKING 保留 `startSpeaking()` 和原音量联动；NONE/IDLE 回自然眨眼和视线移动。
- 官方 `input(true)` 已真机试用，但其公开实现会把双眼移向中央形成单光标，因此未采用。每个语音视觉状态先 `setVoiceLevel(0) + reset()`；一次性 `play/input` 不再阻塞命令队列，下一状态可立即打断，避免动作叠加和残留。
- 最终录屏 `artifacts/phase10/boop_201.mp4`：45.41 秒、2400x1080、29.71fps，解码 PASS；含待机、转头、开心、CONNECTING、LISTENING、THINKING、SPEAKING、睡眠/唤醒。`boop_201_frames.png` 全部关键帧保持双眼，无中央合并光标、无其他应用画面、无天线/头部裁剪。
- 快速连续切换 CONNECTING→LISTENING→THINKING→SPEAKING→NONE 后，`artifacts/phase10/boop_201_rapid_reset.png` 恢复完整双眼待机。Mock 会话完成 2 轮，日志含 `SESSION_STOP`、`AUDIO_RELEASED`、`MEMORY_SKIP mock_or_test`；未调用付费语音。
- 增量编译、安装、启动 PASS；最终设备保留上述选中配置。真机截图/视频仅本地留存，不入 Git。

## 2026-12-29 Phase 10.2 bot 等比例尺寸试验（未提交）

- 本轮基准采用 **bot + 201 冰透蓝 + 3D**；仅通过官方 `size` 做当前、+15%、+25%、+35% 四档等比例缩放。未拉伸组件，未修改官方眼睛参数或上游源码，常驻提示保持隐藏。
- 201/701/1001 各四档横屏真机截图：`artifacts/phase1_5/phase10_scale/scale_201_compare.png`、`scale_701_compare.png`、`scale_1001_compare.png`；总矩阵 `scale_matrix.png`。201 四档拖动/转头中截图 `scale_201_turn_check.png`，逐图检查天线与头部均未裁剪；未对四档分别录制完整转头视频。
- 纯黑 3D 核验图 `bot_black_3d_check.png` 明确为宽扁 bot；排除天线后图像轮廓约 **1.609:1**，与官方 1.61 几何预设一致，详见 `bot_black_check.json`。
- 201 当前尺寸动态录屏 `artifacts/phase10/boop_201.mp4`：40.61 秒、2400x1080、29.03fps，解码 PASS；包含待机、真实触摸拖动转头/回正、开心、聆听、思考、说话、睡眠与唤醒。关键帧 `artifacts/phase10/boop_201_frames.png`。
- 尺寸参数仅用于本轮试验，范围限制 1.0~1.35；结束后恢复 **bot + 201 + 3D + 当前尺寸**，等待用户确认最终比例。未创建 Git 提交。

## 2026-12-29 Phase 10.1 BoopFace 比例试验（未提交）

- 官方 `bot` 预设几何宽 200、高 124，宽高比约 **1.61:1**，满足 1.5~1.8 目标；直接使用官方头部、天线和眼部布局，没有横向拉伸组件，也没有修改上游源码。
- 官方公开参数不支持独立设置眼睛缩放与眼距：`bot` 的 `eyeS=1 / eyeY=-5` 是内置预设，`setHeadShape()` 对外选项仅花朵瓣数和多边形边数。本轮未实现眼睛缩小 10%~20% 或眼距增加 20%~30%，等待是否允许做本地包装层扩展。
- vivo 已增量编译部署 PASS。固定 `NEUTRAL`、关闭 idle gaze 后正对采集，六款皮肤各有 3D/2D：`artifacts/phase1_5/phase10_bot/bot_3d_compare.png`、`bot_2d_compare.png`、`bot_3d_2d_compare.png`。12 张原图同目录；异步材质已等待稳定，逐图核对无旧皮肤残留。
- 常驻唤醒/状态文字默认 GONE，仅语音 ERROR、隐私模式、热限制保留提示；普通画面无文字重叠已由全部对照截图确认。真实异常分支未在本轮模拟。
- 新增 `boop gaze on|off` 仅用于对照采集；采集结束恢复 original、纯黑、3D、idle gaze 开启及原电源设置，恢复图 `artifacts/phase1_5/phase10_bot/restored_idle.png`。等待用户选择最终造型/皮肤，未创建 Git 提交。

## 2026-12-29 Phase 10.0 BoopFace D 方案

**实现与复用**
- 直接打包官方 BoopFace v0.10.3，上游提交 `e365ad8f71093030ad7e365664ce2e6a57855aa4`；MIT，Copyright (c) 2026 CX ART Lab。`boopface.js`、`src/`、`LICENSE` 与上游逐文件无差异，许可随 APK 保留。
- 新增 `BoopFaceView`：Android WebView 通过 `https://boopface.local/` 拦截映射 APK assets，其他主机 403，禁止 file/content access；本地包装页只承载官方组件，无网页控件、无云端 AI、无额外麦克风采集。
- D 为默认视觉，设置页可切换 A/B/C/D、官方皮肤编号、头部造型及 3D/2D；D 使用横屏纯黑、冰蓝眼、94% 短边尺寸，保留左下角长按设置、空白点击/双击和官方角色手势。
- `EyeEngine` 只增加 VisualListener 事件出口；映射待机/连接/聆听/思考/说话/错误及 16 种情绪、睡眠/唤醒，复用原 `setVoiceLevel` 音量并按约 33ms 合流。VoiceSession、记忆、声纹、唤醒和业务状态机未改。

**vivo 真机证据（最终 APK 已部署）**
- 最终增量构建、安装、启动 PASS；`boop status`：`ready=true active=true view=3d skin=0 shape=original`。默认首屏与五状态：`artifacts/phase1_5/phase10/final_idle.png`、`artifacts/phase1_5/phase10_awake/voice_LISTENING.png`、`voice_THINKING.png`、`voice_SPEAKING.png`、`sleep.png`；语音状态对比 `voice_states_compare.png`。
- 连续录屏 `artifacts/phase10/boop.mp4`：48.50 秒、2400x1080、平均 26.53fps，解码 PASS；含表情、Mock 会话、聆听/思考/说话、睡眠/唤醒、皮肤切换；九帧摘要 `artifacts/phase10/boop_frames.png`。
- 九组官方皮肤/造型对比 `artifacts/phase1_5/phase10_skins/boop_looks_compare.png`：纯色、201、301、701、1001、2301、cloud、cat、bot，3D 材质实际可见。
- A→D、B、C→D 均真机切换成功；左下角长按设置页截图 `artifacts/phase10/settings.png`。双击日志断言修复后，在隐私保护下定向实测 `TAP_EMPTY → DOUBLE_TAP` PASS，随后恢复隐私设置。
- 飞行模式冷启动 `artifacts/phase10/offline.png` 画面正常；logcat 记录 `ready=true active=true view=3d`，飞行模式下 Mock 会话完成 2 轮并到 FOLLOW_UP。辅助脚本因应用换 PID 后一次状态日志读取超时使汇总 `ok=false`，不是组件加载失败；飞行模式与 Wi-Fi 已恢复。
- 完整 Mock 冒烟的语音事件链 PASS：LISTENING/THINKING/SPEAKING、流式音频、用户/模型转录、SQLite、SESSION_STOP/AUDIO_RELEASED 均通过。两轮总冒烟仅当时 `DOUBLE_TAP` 日志断言 FAIL；阈值修复后仅做了上述定向 PASS，**最终整套冒烟未重跑**。

**性能与 APK**
- 连续表情压力样本实际窗口 60.7 秒：PSS 391.0MB，进程 CPU 均值/峰值 75.0%（脚本单核口径），温度 23.0→23.0°C；`gfxinfo` 1181 帧，janky 56（4.74%），p50/p90/p95/p99=9/12/15/29ms。原生引擎帧统计 n=0 是 D 下原画布暂停的预期行为，不代表 WebView 无帧。原始结果 `artifacts/phase10/perf.json`。
- 最终 arm64 APK 99,436,811 bytes（94.8MiB）；相对本轮开始现有 APK 记录 99,431,250 bytes 为 +5,561 bytes（该差值未重新干净构建基线，仅作记录对比）。APK 内 BoopFace 64 项，未压缩 1,066,690 bytes、ZIP 压缩 348,801 bytes，许可已核验。

**边界 / NOT TESTED**
- 不宣称 60fps 或无掉帧；长时间内存泄漏、功耗和发热趋势本轮未测。官方拖拽/抚摸手势未单独录屏验收。JVM `testDebugUnitTest` 构建成功但为 NO-SOURCE（无实际单测用例）。
- 手势排障中一次空白点击启动了非 Mock Realtime，已立即 `voice stop`；后续手势验证使用隐私保护，语音回归均使用 Mock。真机截图、视频和指标含设备信息，仅本地留存，不入 Git。

## 2026-12-28 Phase 9.8.1 Review 收尾（只读排查 + 零付费回归；基线 9b4e691）

## 2026-12-28 Phase 9.8.1 Review 收尾（只读排查 + 零付费回归；基线 9b4e691）

**一、54 条待归属真实库只读排查（未猜测身份、未批量改历史归属）**
- 54 条 pending 全部有来源（57 条来源链：55 条来源消息 speaker 空、2 条为 owner_male）。
- 时间分布：12-24 9 条、12-25 12 条、12-28 33 条；全部 ACTIVE 记忆 66 条中 owner_male 4（6.1%）、owner_female 0、owner_pending 54（81.8%）、12-22 遗留无来源 8（12.1%）。
- 按声纹首次命中（12-24 21:05 首条 messages.speaker）切分：之前 13 条活跃记忆 0 条有 owner；之后 53 条中仅 4 条 owner_male（7.5%）、49 条待归属。12-25 22:03 核心声纹最后更新后新增的 33 条（12-28）全部待归属（0% 归属）。
- 最近 24h（至 12-28 23:07）：真实用户消息 59 条，仅 1 条带 speaker（owner_female，来自 08:48 SELF_INTRO，1.7%），58 条为空（98.3%）；全量 899 条仅 42 条带 speaker（4.7%：owner_male 32、owner_female 10）。
- 最近 24h 采集库真实用户轮次 55 轮：UNKNOWN_LOW 19（34.5%）、无 speaker 结果落盘 35（63.6%）、SELF_INTRO owner_female 1（1.8%）、**MATCH 0**；平均相似度 0.36。全时段 capture 命中 22 轮（最后一次 MATCH 12-25 22:11），其中 19 轮在聊天库对应消息 speaker 正确写入，3 轮会话提前结束无对应消息；聊天库 42 条带 speaker 消息中 10 条在 capture 启用前（s219 等）。
- 链路核查：messages.speaker → MemoryDecisionWriter.bindOwner → memories.owner 对 4 条已归属记忆一致（source speaker=owner_male）；未知/多源保守转 pending 不猜测。迟到回填：12-24 会话 219 历史 2 条（`38c72d0b`、`88f3c972`）message.speaker 与 turn_state.owner 已为 owner_male，但 memories 仍 owner_pending=1、memory_sources.speaker 仍空 → 历史回填不完整；近 24h 无迟到 MATCH 样本（0 命中）无法验证当前回填路径。
- 根因区分：**历史遗留**为 12-24/25 共 21 条 pending 与 2 条迟到回填不完整；**当前仍在发生**为声纹识别上游无 MATCH（近 24h 0 MATCH、35 轮无结果落盘，12-28 新增 33 条全部待归属），不是 owner 链路串人；按规则保留原状待核实。

**二、memoryTest 彻底隔离（代码 + 零费用回归 11/11 PASS）**
- CaptureStore：`memoryTestMode` 改为只读属性（实时校验 `DeskPetDb.isSandbox`），新增 `setMemoryTestMode(ctx,on)` 开启前强制沙盒校验、`clearMemoryTestMode()`。
- DebugReceiver：`voice memorytest on` 非沙盒直接 `requires_sandbox` 拒绝；`voice memorytest status` 返回 memory_test/sandbox/effective；`mem sandbox off` 自动清除 memoryTestMode；`mem sandbox clear` 非沙盒拒绝（保护真实偏好游标）。
- 写入端：`ChatStore.captureClass()` 再次校验 `memoryTestMode && isSandbox`，异常退出/异步任务不会把测试消息按 real 写入真实库。
- 回归：`tools/phase98/p981_memtest_isolation.py` 11/11 PASS（含非沙盒 clear 拒绝且真实游标 `1798464875578/3550` 不变）；`p98_verify.py` 18/18 PASS。

**三、统一预算账本（零新增付费调用）**
- 根因：`budget_94.json` 仅记录显式 `budget.reserve/commit` 的脚本（p943/p952/p953/p956/p965）；Realtime 调试入口（`voice start`+inject，如 p981 跨会话/试点）只在 capture 留会话累计估算，未入账；设备 `usage_records` 仅记 tokens 无 CNY；导致多账本遗漏且轮次累计值不可逐轮相加。
- 修复：`budget.py` 增加幂等 `ref` 与批量 `import_calls`，补齐 qwen-plus/qwen-max 价目；新增 `tools/phase98/budget_sync.py`（零 API）：Realtime 会话按最后/最大累计 `cost_est_cny` 入账（已有手工覆盖 62 会话跳过，已有 ref 去重），非 Realtime 调用按设备 usage_records tokens 折算入账；`p981_cross_session.py` 结束自动同步。重复 dry-run 新增 0，幂等通过。
- 同步结果：账本 246→1427 笔，总花费估算 **¥9.177219**（上限 ¥3，余额 **-¥6.177219**）；本轮新增 Realtime 127 会话 ¥4.648508（自动化/注入类约 ¥1.906，真实家庭会话约 ¥2.743）+ 非 Realtime 1054 次 ¥3.051458（qwen-flash 0.7310、qwen-plus 2.3204、qwen-max 0.000038）；历史手工账本仅覆盖部分脚本且 p952/p965 为人工估值，实际统一口径以设备 capture/usage 为准；`reserve()` 现会因超限阻止后续付费调用。本轮未发起任何新增付费 API 调用。

## 2026-12-28 Phase 9.8.1（基线 8de2fe7；vivo 真机；真实 Realtime + qwen-flash 隔离沙盒验收）

**一、P0-1 污染溯源**
- 牛肉面记忆 `f34673f8` 确认属于 **B. 自动化语音测试**：来源消息全部来自 `p952_realtime_inject.py` 场景 B 的逐字台词（会话 750/768/775/803，采集库均 `audio_inject`；12-27 19:30~22:31）；实时对话模型 `qwen-audio-3.1-realtime-flash`，整理模型 `qwen-flash`。
- 同源排查：小明/小张（场景 E 会话 753/784）、数字 72（场景 D）、算术链（场景 A 会话 749/764/766 等）、杭州/高铁/女朋友（场景 C 会话 751/770/771/781/782/809）、奶糖/书房抽屉/床头柜/鞋柜（试点会话 946-951）均为自动化测试或测试派生；真实家庭会话（941/943-945/952/953 等）与真实常州行程、英语偏好保留。

**二、P0 修复（代码已部署）**
- 整理窗口资格统一：`between` 转录只取真实有效用户消息（见 MEMORY_ARCHITECTURE §9）；PendingRecall/ContextBuilder 排除测试/旁聊/控制；重复处理防重入。500 条上限经核验未截断有效 batch。
- 过度推断：提示词新增助手建议≠用户事实、一次性≠长期偏好、可能≠已决定；本地校验新增 `PREFERENCE_EVIDENCE`（单次经历/单次行程不得写长期偏好）、`PLACE_EVIDENCE`（地名/交通细节必须有用户原文证据）、整理转录**不再喂助手回复**（从根上杜绝助手建议写成用户计划）、助手来源拒绝。
- 家庭共享：物品位置/家庭计划 `shared=true` 家庭全员（含 UNKNOWN）可召回；私人消息/凭据隔离保持；C 场景男主人→女主人/UNKNOWN 实测通过。
- VoiceSession 竞态：`PendingMemTurn` 按 `(sessionId, turnId)` 队列，出队即终态；`stop` 主线程不再 discard 与后台 flush 竞争；每轮仅一个终态；旁聊同步清除 CaptureStore 文本/raw/proc 音频。
- 后台调度：`MemoryConsolidator.ensureScheduler(10min)` 常驻定时调用者；闲置判定走 `DevClock`（生产 offset=0）；A-pre 实测断连后等待约 4 分钟由后台调度器完成整理（未手动调用 `mem consolidate`）。
- 沙盒隔离加固：`ChatStore` 改为每次动态 `DeskPetDb.get()`（修复切换沙盒后缓存旧 helper 导致测试消息误写真实库）；`clearSandbox` 会话 id 从 90000 起防采集撞号；`mem sandbox clear` 非沙盒模式直接拒绝（修复误清真实偏好游标）。

**三、P0-3 真实库污染清理（备份先行，可回滚）**
- 发现本轮试点误写真实库测试会话 6 个/24 条消息/2 条记忆；旧自动化测试 384 个非 real 会话（1047 条消息）+ p952/p965 误判 real 的 19 个会话（39 条消息，805/876-897）+ 21 条测试主动消息。
- 清理：测试消息共 1107 条、测试来源记忆 40 条记录（其中 9 条 ACTIVE 本轮逻辑隔离，31 条历史已 DELETED/SUPERSEDED 记录清残留来源/向量/版本）；派生清理 memory_events 31、inferences 9、entities 1/aliases 2/relations 3、persona_diary 4、persona_traits 3、agent_goals 2、agent_actions 107、agent_state 8 keys、prefs tombstone_terms 120→[]、recent_changes、focus_items、decision_log、info 缓存 12 条、temp_members 3 条。
- 清理后：真实库 messages 2745→1638；ACTIVE 记忆 66（测试来源 0、测试文本 0、无效来源 0，legacy 无来源存量 8）；测试会话 0；备份目录 `tools/output/p981/cleanup_backup_* / cleanup2_backup_* / prefs_backup_*`（含清理 SQL）。恢复脚本误操作被修正并恢复真实游标/偏好（`p98_verify` 游标一致 rowid=3550）。

**四、P0-8 真实跨会话验收（独立沙盒 `deskpet_mem6_sandbox.db`，真实 Realtime + 真实 qwen-flash，零真实库写入）**
- 独立沙盒每场景清空、会话关闭重建；每轮 `real_db_counts` 前后完全一致（messages/sessions/memories/sources/profiles/turn_state）。
- consolidated 6 场景（A/B/C/D/E/G）+ F clock + A reboot + A pre：全部 PASS；`p98_verify.py` 最终 **18/18 PASS**。
- 关键问答：A 鞋柜第二层；B 纠正后回答书房抽屉且不提鞋柜；C 女主人与 UNKNOWN 均回答床头柜；D 奶糖→遗忘后再问“没查到”；E 周末杭州/高铁/酒店未定组合正确且不编造车次；F 隔日回答杭州计划；G 不推断长期口味、不把助手建议当晚上计划。
- 证据：`tools/output/p981/evidence_final.json` 及各 `evidence_*.json`、`sandbox_*.db`（每场景原始消息/记忆/整理决策/召回上下文哈希/费用）。

**五、预算与遗留**
- `tools/phase94/budget.py`：账本累计已用 ¥1.477253、余 ¥1.522747；本轮 voice 调试真实调用未接入账本，证据文件 48 轮估算 ¥1.3688，加首轮失败试点与整理调用约 ¥0.15，按 3 元上限实际余额已接近 0，**已停止付费调用**。
- 遗留/NOT TESTED：最终 `PLACE_EVIDENCE` 正则微调（修复 E 合法记忆被误拒）仅做本地确定性用例校验（合法/编造 6 例全部符合预期），因预算上限未再付费复跑真实 E2E；其余真机回归（音频/声纹/唤醒策略不变）；真实库存量 8 条无来源历史记忆保留标记待核实。

## 2026-12-28 Phase 9.8（基线 0e34727；真机验证；补处理约55批真实模型调用）

**一、P0 真机基线诊断（只读，数据在 deskpet_chat.db；主 deskpet.db 已空）**
- 消息 2648 条（用户 1507）；记忆 121 条（ACTIVE 67）；turn_state 707 条。
- **积压根因实锤**：430 条 WAIT_CLOUD 被旧纯 ts 游标 `consolidated_until_ts` 永久跳过；旧 `recent(400)` 扫描窗口使更早的 1114 条消息永远进不了整理队列；同时间戳消息会随 `>` 比较遗漏。
- **云端整理链路实锤全断**：5 处 legacy `text-generation/generation` 端点调用（整理/决策补推理/语义重排/每日反思/智能体思考）真机实测全链路失败，全部迁移到已验证的 OpenAI 兼容端点（compatibleChat）。
- 测试污染：640 条历史 audio_test 消息（旧版本 data_class 默认 real）经 isNoise 正确排除，未入整理。

**二、P0 修复（代码）**
- **整理游标重写**（MemoryConsolidator）：全表 `(ts,rowid)` 复合游标分页（不再 recent(400) 窗口）；WAIT_CLOUD 滞留消息自动回队；启动时游标一致性自检修复（实机 334→3306 修复）；仅写入完成后推进、同 ts 不遗漏、并发锁防重入、最老积压闲置 30 分钟触发、模型调用 2 次退避重试；`backfill()` 历史补处理（不动共享游标、整循环持锁防并发重复提取）。
- **有效交流判定**（VoiceSession）：语义门控会话**所有轮次**延迟记忆处理（原仅首轮，第 2 轮起旁聊仍进记忆）；被 stay_quiet 判旁聊→删除正文+AMBIENT 终态；安静控制指令→CONTROL 终态不进整理/画像/时间线；会话结束补冲刷待处理记忆。
- **跨会话连续**（ContextBuilder）：PendingRecall 纳入 WAIT_CLOUD 滞留消息（"刚说过的话断连后不丢"）。
- **当前轮召回时序**：partial 700ms 预取已存在；memory_recall 埋点新增 tag/response_active/since_turn_start_ms 实证本轮是否用上召回。
- **端点迁移**：上述 5 处 + DebugReceiver 慢命令队列补 `mem consolidate backfill`（原主线程 NetworkOnMainThreadException）。
- **防重复提取**：批次窗口内已 WRITTEN/INFERRED 的消息在转录中打"已保存"标记。

**三、历史积压补处理（§七，授权执行）**
- 备份：tools/output/p98/backup_20261228_171407/（deskpet_chat.db + deskpet_memory.xml）。
- 执行 53 批×12 条=636 条消息（596 有效候选含批次重叠），全部终态可追踪；WAIT_CLOUD 有效滞留清零。
- 结果：长期记忆 ACTIVE 67→103（+36）；向量索引自动全覆盖（81）；**修正清理 14 条双处理产生的改写重复**（牛肉面/清淡簇 15→3，forgetCascade/软删+向量清理）。
- 费用：今日 LLM 141 次 ¥0.279（补处理约 55 次 ≈¥0.11），日限额 ¥0.5 内。
- 终验 tools/phase98/p98_verify.py 7/7 PASS（游标一致、待归属 74 条全有来源、无 SUPERSEDED 冲突、向量无 DELETED 残留、测试文本零入记忆）。

**四、声纹与记忆解耦确认（无需改码）**
- 写入侧 MemoryDecisionWriter.bindOwner：UNKNOWN→owner=""+owner_pending=1 正常保存（不丢、不强套）；共享记忆全员可召回；身份维度与归属维度已分离（MemoryScopeContext）。
- 召回侧 SqliteRepositories：search/listActive 全走 ACTIVE 过滤；listHistory 仅历史查询；SUPERSEDED 不从普通召回返回；向量检索池不含 DELETED/SUPERSEDED（历史模式除外）；遗忘级联含画像/关系/向量/墓碑。

**五、遗留/NOT TESTED**
- 真机真人 Realtime 跨会话问答（需用户实测）；纠正/遗忘端到端场景建议真人各验一轮。
- 新记忆含少量低置信内容（直播噪声来源），未做无依据删除。
- 遗留草稿/调参脚本在 tools/output/p98/（不入库）。

## 2026-12-28 Phase 9.7（基线 cde9cef；真机验证；声纹全部本地零付费）

**一、真实状态诊断结论（真机数据，排除 Mock/注入/回放）**
- 注册库 15 段（男8/女7），CAM++ dim=192，线上 threshold=0.56 margin=0.04 minSpeechMs=1200。
- LOO 15/15、无近重复（≥0.985）；M5/M6 弱子簇；**F1/F2 与 F3~F7 仅 0.10~0.23、与 M3/M4 交叉 0.43~0.48**，确认为异常归属段（占名额且有跨组误匹配风险）。
- 最近 303 轮真人自然对话（男主人，s826/s827/s829）：302 UNKNOWN_LOW + 1 MATCH(0.562)；male_max 日常 0.43~0.53 vs 12-25 近场配合测试 0.59~0.87 → **主因是近场注册与日常远场的域差距**，非电平（rms 相关 0.309）、非链路（三链路差 0.05~0.15）。
- autoLearn 门槛 sim≥threshold+0.05=0.61 日常永不达标 → 死锁（库永远是近场注册、日常永远低分、学习永不发生）。
- 时序：匹配轮中身份确认早于首答 60%，迟到最多 559ms；capture 时序戳在 smart_turn_v2 竞态下被 beginTurn 清空（response_started_at 恒 0、first_audio_at 丢失）。

**二、核心声纹保护与渐进学习（已实现并部署）**
- `SpeakerProfileStore`：段级 src 标记（core=人工注册/learn/boot=自我介绍/anchor=声明锚定，旧段默认 core）、ts/ref 审计字段；每成员上限 8→12；**裁剪只淘汰最旧非 core 段，全 core 满员拒绝追加**；quar 逻辑隔离标记（识别/学习默认跳过，原始密文保留）；`backupBlobs()/restoreBlobs()` 密文备份到 files/vp/backup/（可回退）。
- `SpeakerEngine`：enroll→core、autoLearn→learn、自助绑定→boot；新增 **声明锚定学习 markAnchor**：自我介绍绑定成功（或已注册成员再说「我是XX/叫我XX」re-anchor）后 15 分钟窗口内，该成员 sim≥0.55、margin≥0.08、speech≥2.5s、质量合格、非播报期间，可追加 anchor 段（每窗口限 2），逐步把日常远场样本补进库；普通自动学习保持原高门槛不降（防漂移）。
- 安全红线不变：Mock/评测/注入/回放数据禁入学习库；质量不合格/播报回声/电视声不学。

**三、F1/F2 隔离验证（备份+逻辑隔离，未删原始数据）**
- 密文备份 vp_backup_1798434919302.json（15 段）→ 隔离 female idx0/1。
- 隔离后：dump 13 段，**LOO 13/13 正确 0 误识 0 拒识**；女组 own_min 0.543、跨组 max 0.266，结构干净。
- 关键发现：此前两轮日常语音 top 0.352/0.486 实际来自 F1/F2 对男声的交叉匹配；隔离后 probe 降至 0.17/0.26 → **F1/F2 污染男主人识别的问题确认并消除**。
- 音箱 TTS 女声回放（S12A 录音）female_max 0.255~0.323（原 vc 链路曾达 0.566 临阈）→ 误接受风险随隔离消除。

**四、真实场景 probe 测试（本地推理零费用，测试数据不入学习库）**
- 男主人独立真实录音 14 条：5 MATCH（清晰短句/弱/强/音量梯度 0.62~0.72），9 UNKNOWN_LOW（0.25~0.44，问句/连续短句/名字呼叫）→ 日常识别仍受域差距限制，待 anchor 学习逐步改善。
- 陌生人 TTS 11 条（B/C/D/E/smoke）：max 0.31，**0 误接受**；音箱回放录音 2 条：female_max max 0.32，拒识。
- 女主人独立授权样本为素材缺口（如实记录，未要求重新注册）；双人交替/快速切换真人验证缺口同。

**五、时序修复**
- captureBeginTurn 不再清空 response/first_audio/audio_done/speech 时间戳（竞态下先到戳被抹掉的根因）；改由 captureFinishTurn 落盘后统一重置。
- SpeakerTurn 增加 identified_at（推理完成墙钟），jsonl 与 capture speaker 块同步输出，后续可精确统计「身份确认早于首答」比例。

**六、回归与证据**
- p960 安静指令分类 56/56 PASS；p965 物理验收 9/9 PASS（真实 HTTP 拉流、事件驱动、音量≤50 且恢复 orig=70、结束安静清除）；smoke 语音链路全 PASS（双击手势 FAIL 为已知本机 logcat 空问题，非本轮改动）。
- 证据：tools/output/p97/（seginfo_before/after、backup_result、emb_dump_before/quarantined、analyze_quarantined.txt、probe_results.json、scenario_probe.json）、tools/output/p96/p965_physical.json。
- 未测项（NOT TESTED）：anchor 学习端到端（需真人自然「我是XX」+ 后续对话触发）；capture 新时序戳待下一轮真实会话数据验证；女主人日常识别（无独立样本）。

**七、附带实锤修复：安静模式称呼词恢复不建会话（C4 根因）**
- 真机 logcat 证据：安静 KWS 命中后 `WAKE_LOOP_FAIL CalledFromWrongThreadException`（`exitQuietMode` 触达 UI 视图，但回调跑在 KWS 采集线程）→ 异常被引擎循环吞掉 → 安静已退出却永不建会话，应用停留在 IDLE 变聋。
- 修复：`handleQuietWake` 整体切主线程执行；恢复路径确定性化——先 `wake.drainPending()` 取回称呼词后问句音频，再 `stopWakeOnly()`（join 线程释放麦）+ `stopDesktopOnly()`，最后走 fromWake 会话由 onReady 统一「补发缓冲+新麦接管」；移除依赖 `wake.running` 的交接分支。新增 `WakeWordEngine.pendingSizeMs()` 诊断。
- 验证：p965 物理验收 9/9 PASS（C4 称呼词恢复 0.2s 退出安静、5.1s 回答「八」、首次尝试即命中）；trace 留存 tools/output/p96/p965_c4_trace.txt。

更新时间：2026-12-25（声纹离线诊断与双人识别校准：15段余弦矩阵/留一法、链路审查、阈值0.56、自然采集与低置信暂存）

## 2026-12-25 声纹离线诊断与双人识别策略校准（依据现有 15 段实测，离线为主）

**一、现有声纹离线分析（15 段：男8/女7，向量未归一化，cosine 采用归一化）**
- 男-男组内：n=28 mean 0.516 median 0.569 range 0.280~0.706；女-女组内：n=21 mean 0.427 median 0.543 range 0.097~0.803；男-女跨组：n=112 mean 0.219 median 0.185 max 0.536。
- 结构：M1~M6 自洽一簇(0.52~0.71)；M7/M8 偏弱(与 M1~M6 0.30~0.50，M7-M8 0.582)；F3~F7 强一簇(0.54~0.80)；F1/F2 与 F3~F7 仅 0.10~0.23，却与 M1~M6 达 0.42~0.54，且与静音/噪声参考近似 0.39~0.57 → 疑似噪声/错误归属段（未删除原始数据）。
- 留一法（LOO，快照 15 段，仅 max 策略即逐段取最高分）：Top1 15/15；mean_center 13/15；topk(k2/k3) 13/15；weighted_p2 15/15。阈值 0.60 时 M7/M8(0.582) 被拒 → 13 正确+2 拒识；阈值 0.56 → 15/15 正确、0 误识、0 拒识（own_min 0.582 与 cross_max 0.536 中间）。
- 冷启动（每人仅前 2 段作参考，测其余 11 段）：Top1 9/11；阈值 0.17 下 8 正确 + 3 拒识 + 0 误识。

**二、音频链路与 0.364 低相似度排查**
- 注册/验证：同为 `VOICE_RECOGNITION` 16k 单声道 PCM16、无增益、无 AEC/NS；`PcmLoader` 16k 直通、降混/重采样正确；AES-GCM 存取与字节序一致；`extract()` 以 /32768 归一化输入、cosine 正确归一化 → 计算链无错。
- 发现并修复 `testIdentify` speechMs 减半（`size/32` → `size/16`，仅影响 min_speech 门限）。
- 链路差异：真实交互为 `VOICE_COMMUNICATION` + 自适应软件增益（上限 24×，target 7000）+ 云端 VAD 分段；注册链路无增益。离线增益实验（×1~×21、RMS 归一 -36~-20dB、峰值 0.5FS、裁剪/不裁剪）：相似度变化 ≤0.04 → 纯幅度不是 0.364 的原因。
- 0.364 结论（待进一步验证）：vp_verify1 与全部 15 段均低（0.17~0.39，male_max 0.355=旧M7），且非静音 embedding；而自然对话 6 轮对 owner_male 0.59~0.87 → 库和管线对自然说话的本人有效；该朗读录音属 -46dBFS 极低电平+朗读式短语音导致特征漂移（非阈值/计算错误）。

**三、策略与阈值（已落地）**
- 保持“每成员取各段最大余弦 + threshold/margin 双条件 + 保留 UNKNOWN”；新增每成员分数输出 `SpeakerTurn.scores{owner_male, owner_female}`（toJson `scores`）。
- 校准默认阈值 0.60→0.56（`DevConfig` spec 与 `SpeakerEngine.reloadTuning`），运行时 `speaker params t=0.56` 已生效（margin 0.04 保持）。
- 前后对比：阈值 0.60 → LOO 13 正确 + 2 拒识；0.56 → 15/15 正确 0 误识 0 拒识；自然聊天 6/6 MATCH(0.59~0.87)，低质量轮正确拒识。

**四、自然采集改造（已实现，Debug 真机验证）**
- 复用云端 VAD 起止 + turn PCM 采集；新增 `SpeakerEngine.assessQuality`（20ms 帧、噪声底/有效语音/SNR/削波）门控 autoLearn（质量不合格不学）。
- 低置信/每轮统计暂存：`files/vp/speaker_turns.jsonl`（decision/similarity/scores/质量/耗时，滚动 300 行）；近期有效样本：`files/vp/recent/turn_*.wav`（滚动 24 条，配置 `speaker_keep_samples`）。
- autoLearn 增加实时回复播报期间禁学（`VoiceSession.isAssistantSpeaking()`），避免回音学入。
- 新增 Debug 排查命令：`speaker dump`（向量导出分析）、`speaker probe <wav>`（逐段相似度）。

**五、验收数据（自然聊天 2026-12-25 21:51~21:53，约 2 分钟）**
- 6 个自然轮次全部 `MATCH owner_male`：0.738/0.868/0.663/0.592/0.699/0.599（female 0.276~0.354，margin 0.287~0.514），infer 270~333ms；质量均 ok（有效语音 4.48~6.08s，rms -22~-18.6dBFS）；1 条低质量短噪声轮（0.549, q_ok=false）未学习；轮2 触发 autoLearn 追加 1 段（8 段上限滚动，最旧段被替换）。
- 未提交/未推送（按约定需用户明确要求）。本地改动：`SpeakerEngine.kt`、`HouseholdModels.kt`、`DevConfig.kt`、`VoiceSession.kt`、`DebugReceiver.kt`、`docs/PROGRESS.md`。

## 2026-12-25 Phase 8 Code Review 收尾（定向修复，未跑大规模付费评测）
- `accept_xiaoai.py`：全部测试改用独立终端 `accept-xiaomi` + 独立 Token（XiaoGPT 真实请求覆盖 api_key），不再触碰正式终端 `xiaomi-lx06`；测试结束移除 Token。提醒清理同时校验本次 nonce + task_id；记忆按 trace 返回的精确 `memory_id` 清理。回归 14/14 PASS，`xiaomi-lx06` 历史为空；测试数据清零。
- 待归属记忆：`Memory`/`ProfileFact` 增加 `ownerPending`，`ContextBuilder` 将共享/已确认与“待归属线索（归属未知）”分块展示；验证待归属内容仅在 pending 块命中。
- `UnifiedChatService.resolveOwner`：当前消息明确身份声明优先于 30 分钟缓存与默认身份；连续切换验证 owner_male→owner_female→owner_male 即时生效，小爱未声明仍共享。
- `accept_p8.py` 联网验收：必须 `job.state=DONE + sources>=1 + summary_len>=10 + 无 error + 终端收到“查到啦”有效内容`；TTS accepted 与 playback confirmed 分开统计（播放完成 `unknown_unverified`）。定向回归 DONE/sources=5/summary_len=124、手机未播放、桥 TTS accepted、token 未改写、5 分钟认证错误 0。
- `xiaogpt_guard.py`：状态文件 + token 指纹，重启/暂停/恢复/外部恢复对账一致；移除自动重启容器路径（不主动触发登录/验证码）；离线自测 5 场景 PASS；fnOS 已更新并重启，单实例运行、无陈旧状态。

更新时间：2026-12-25（Phase 8 日常体验优化：小爱单实例/验证码冷却、上下文连续性、deep_think、记忆准确性、跨终端修复；验收 11/11 + 14/14）

## 2026-12-25 Phase 8 日常体验优化（vivo 真机 + fnOS；真实音箱语音触发/听感待集中验收）

**P0 小爱网络与验证码（根因 + 修复）**
- 根因：同一账号多个 XiaoGPT 实例同时轮询（`xiaogpt-s12a` 无 token 持续报错 → `_retry → MiAccount.login → OTP SMS`）；`MiAccount.login` 失败会删除 `.mi.token`；TTS Bridge 独立 `MiAccount` 遇 401 会自动登录/删 token 且不重载主容器刷新的 token。
- 修复：`tools/xiaoai/xiaogpt_guard.py` 停用旧实例并禁用自启（仅保留 `xiaogpt-l15a` duoduo.json）；认证失败/OTP 日志立即 `docker pause` 冷却，token 更新后自动恢复；`tts_bridge.py` 改只读账号（禁止登录、禁止写/删 token）、每请求重载 token、worker 超时+容器重启自恢复；`probe_xiaomi.py` 只读验证 device_list 与 conversation HTTP 200。账号设备仍为 S12A/L15A/LX05（无 LX06）。

**P0 上下文连续性（根因 + 修复）**
- 根因：真机 `owner_pending=1` 的待归属记忆（“女朋友叫蓝英晓”）在身份已确认时被 `ownerClause` 隐藏；语音转录多数 `speaker=''`，已确认身份时历史/未整理消息又被过滤；历史块仅 ~500 字/8 条；异步刷新未绑定身份且可能旧结果覆盖。
- 修复：`SqliteRepositories` 已知身份可读家庭共享/待归属 memory/profile；`ContextBuilder` 已知身份历史与 PendingRecall 包含本人+未归属消息、历史块 ~850 字/16 条优先保留最新回答、未整理消息独立预留预算（最多 8 条）；跨终端话题仅在明确跨终端语义+关键词重叠时注入（不串话）；`UnifiedChatService` 文本消息累计 4 条触发异步整理（仅 real 数据）；`VoiceSession` 刷新绑定身份+序号防覆盖；采集 `recalled_memory_ids/context_hash/identity/feedback`。

**P0 回答智力 / P1 记忆准确性 / P1 跨终端**
- 新增 `deep_think` 工具（复杂问题调用 qwen-plus 辅助，350 字内，简单问题不调用）；同题对比：fast 代理 ~4.1s/¥0.0006，增强 ~10.2s/¥0.0011，deep_think ~6~7s。
- `MemoryPrompts` 契约新增长期偏好/单次决定/假设区分、只更新实际改变项、未否定条件保留；`MemoryDecisionWriter` 禁止不同类别覆盖旧 PREFERENCE（改新增并保留旧值）。
- 偏好工具读 `MemoryScopeContext.currentOwner`；`latest` 任务按终端/会话作用域；小爱异步搜索结果路由回小爱 TTS+终端对话（绝不手机播报）；工具级幂等 + 模型漏调提醒/查询工具时一次纠正重试；验收脚本按唯一 nonce/精确 ID 清理。

**验收**
- `tools/phase8/accept_p8.py`：**11/11 PASS**（A 连续追问/B 重启接续/C 条件继承/D 即时记忆/E 人物关系/F 跨终端三项/G 模型对比/H 小爱稳定性/I 记忆偏好保护）；`tools/xiaoai/accept_xiaoai.py`：**14/14 PASS**；结果 JSON 本地留存不入 Git。
- 延迟：终端对话 1.0~3.0s（复杂规划 8~16s，含 deep_think 场景 ~6s）；XiaoGPT 真实请求 1.4~2.0s；主动播报接受 ~0.9~1.4s。
- `dev.py smoke`：Mock 语音事件链/流式/转录/SQLite PASS；双击手势仍因本机 logcat 输出为空导致断言失败（非语音链路）。
- APK：97,100 KB（与 Phase 7 基线持平，无新增依赖）。测试终端/Token/任务/记忆已清理，真实数据保留。

更新时间：2026-12-25（小爱音箱接入：统一文本对话 + 局域网 OpenAI 兼容接口 + XiaoGPT 配置切换 + 主动播报适配）

## 2026-12-25 小爱音箱接入（vivo 真机 + fnOS XiaoGPT 实测；14/14 自动验收 PASS；真人听感/实说待集中验收）

**环境实测（只读探测，未输出账号/密码/Cookie/Key/Token）**
- fnOS 现有 XiaoGPT 镜像 `71dce8d010f2`，较新版本（republic 模型库 + miservice 3.0.1，支持 `api_base/api_format/stream/mute_xiaoai/keyword/tts`，无 `--keyword` CLI 只有配置文件 keyword）。
- 现有容器 `xiaogpt-l15a`（L15A）、`xiaogpt-s12a`（S12A），配置 `deepseek.json`（`deepseek:deepseek-flash`, `api_format=chat`, `stream=true`, `mute_xiaoai=true`）；账号设备列表实测为 **S12A / L15A / LX05，未发现 LX06**（需与用户确认实际型号/目标音箱）。
- 配置变更前均已备份 `deepseek.json.bak-20261225`；新增 `duoduo.json`（`openai:duoduo`、`api_base=http://192.168.31.253:18790/v1`、`api_format=chat`、`stream=true`、`mute_xiaoai=true`、`prompt=""`、`keyword=["朵朵"]`、`tts=mi`）；`xiaogpt-l15a` 已切换到 `duoduo.json`，原容器保留为 `xiaogpt-l15a-deepseek`（停止状态可回退）。

**手机端实现（复用现有记忆/人格/工具/模型网关/统计/采集，不引入框架/新数据库）**
- `core/chat/TerminalRegistry.kt`：Bearer Token→终端映射（默认 `xiaomi-lx06`，家庭共享，Token 持久化且不写日志）、端口/开关/主动播报桥地址、最近连接终端统计。
- `core/chat/UnifiedChatService.kt`：统一文本对话入口（文本/终端ID/类型/会话ID/身份/时间戳/请求ID）；复用 `VoiceStore.systemPrompt`、`TimeProvider`、`PersonaEngine`、`ContextBuilder`、`MemoryManager/MemoryDecisionEngine`、`ToolRegistry/ToolExecutor`、`LlmGateway.compatibleChat`（新增 OpenAI 兼容 + tools/tool_calls）、`RuntimeStats`、`CaptureStore` 快照；按 `term:<id>` 独立短期会话，长期记忆/人格/任务共享；身份默认家庭共享、不继承桌宠声纹说话人，支持“我是XX”花名册声明与身份不明拒绝家庭留言；`save_memory` 共享强制 + 显式“记住…”漏调工具时确定性补调同一写入入口；请求 `request_id`/请求体摘要幂等去重。
- `core/chat/LocalOpenAiServer.kt`：纯 `ServerSocket` 轻量 HTTP（默认 `0.0.0.0:18790`，仅局域网）；`GET /health`、`GET /v1/models`、`POST /v1/chat/completions`（非流式 + SSE chunked）；Bearer Token 识别终端；不触碰 VoiceSession/音频。
- 设置页新增“小爱音箱接入”面板：服务开关、IP/端口、运行状态、访问密钥展示/复制/重置、最近连接终端、主动播报桥地址；`CoreBootstrap` 按配置自启动，App 重启后恢复。
- `core/tts/XiaomiSpeaker.kt` + 工具 `xiaomi_speak`：调用 fnOS 轻量桥 `POST /say`；回执分级 `ACCEPTED / playing=unknown / done=unknown`，不伪造完成；`dedupe_key/文本` TTL 30 分钟防重复播报。
- 上下文隔离修复：`PendingRecall.recent` 增加按会话过滤，避免小爱/其他终端短期对话串入桌宠或其他终端；`ContextBuilder` 保留当天并行修复的身份未确认近期对话注入逻辑；`ChatStore` 统计排除 `text:terminal` 会话。

**fnOS 侧轻量适配（独立于朵朵核心，不改上游源码）**
- `tools/xiaoai/tts_bridge.py`：宿主 Python 标准库 HTTP 桥（端口 18791），复用 XiaoGPT 容器内 miservice 与 token，worker 带 12s 超时；`GET /health`、`POST /say`、`POST /reload`；当前以 `xiaogpt-l15a` 容器 + L15A 设备运行（`http://192.168.31.161:18791`）。
- 实测：L15A 设备接受播报（`ACCEPTED`，约 0.6~0.8s）且去重生效；LX05 设备 MiNA 返回 `ubus code 101`；S12A/LX05 TTS 未通；小米 token 易失效（worker 使用容器有效 token 可恢复，失效时会触发登录 OTP 失败，避免重复自动重试）。

**验收（`tools/xiaoai/accept_xiaoai.py`，结果 `tools/xiaoai/results/accept_xiaoai.json`）**
- 14/14 PASS：fnOS 访问手机 health、health/models、非流式、SSE、XiaoGPT 真实 Chatbot（读取容器 `/config/duoduo.json`）、天气/时间、 小爱→桌宠共享记忆、桌宠→小爱共享记忆、小爱创建提醒+桌宠查询修改（另以空任务列表复测创建→查询→顺延 10 分钟→取消）、两终端短期隔离、不触发手机播放、主动播报+去重、强制停止重启恢复、语音状态正常。
- 延迟：非流式 1.2~1.5s、SSE 1.6~1.8s、XiaoGPT 真实请求 1.35s、天气 4.7s（含工具）、时间 0.9s；主动播报接受 0.8s。
- 回归：`dev.py smoke` 中 Mock 语音事件链/流式音频/转录入库/SQLite 全部 PASS；仅“双击手势”FAIL（本机 logcat 输出为空导致断言看不到 `DOUBLE_TAP`，非语音链路问题）。
- 测试数据已清理（软删除测试记忆、取消测试提醒、清理测试终端会话，保留长期真实数据）；Token/账号/密码未写入文档或提交。

**尚未解决**
- 账号下未发现 LX06（实际为 S12A/L15A/LX05）；需用户确认目标音箱型号；`xiaogpt-l15a` 当前按 L15A 切换，LX06 容器待确认设备后新建。
- 真实音箱听感、现场说“小爱同学 朵朵…”以及 TTS 播放完成回执（MiNA 仅能确认 accepted，无法确认播放完成）留待集中实测。
- 小米 token 刷新/失效需人工处理（OTP 验证码无法在容器内交互输入）；现有 s12a 容器 token 丢失后需重新注入有效 token 或重新登录。
- 自动记忆整理（MemoryConsolidator）仍由语音会话结束触发，文本终端仅做 `processUserMessage` 标记与工具即时保存；后续可接文本触发批量整理。

更新时间：2026-12-25（修复跨会话对话上下文注入：最近对话记录被身份过滤/预算截断）

## 2026-12-25 语音上下文注入修复（vivo 真机；语音真人复核 NOT TESTED）

- 排查：文本终端 `UnifiedChatService` 显式带同终端最近 10 条 history；语音同一 WebSocket 连接内由云端保留上下文；跨连接/新会话依赖 `ContextBuilder.buildForSession` 注入。真机 capture 快照中所有语音 session 的 system_prompt 均为 `hist=False`（无“最近对话记录”）：① `recentHistoryScoped` 在说话人身份未确认时直接返回空；② 历史块排在最后被 `take(budgetChars)` 截掉（语义门控预算 1000，实测 1078 chars 已无历史）。
- 修复：`ContextBuilder` 身份未确认时只注入未归属/未知说话人（`speaker IS NULL/''/unknown`）的近期对话，不注入已确认成员的私人历史；最近对话记录按预算单独预留（≤500 chars、预算 40%，从最新向前保留）；核心画像去重与各块限长，时间线按整行截断；`VoiceSession` 上下文预算 门控 1000→1600、普通 1800→2000、身份刷新 1500→1800。
- 验证：`python tools/dev.py build && deploy` 后真机 `mem ctx` 返回 `chars=1067 has_history=True`，含最近对话 8 条（未归属身份下）；文本终端 history 逻辑不变。
- 备注：真机多数语音消息 speaker 为空（成员声纹名异常/识别率低），已确认身份时仍未归属消息不会注入；是否允许已确认成员看到未归属近期对话需确认；建议重录声纹。临时构建规避 Kotlin daemon AccessDenied 使用 `kotlin.compiler.execution.strategy=in-process`，已恢复 `gradle.properties`。

更新时间：2026-12-24（Phase 7.10～7.13：真实数据采集、单次朵朵唤醒、对话智力评估、远场拾音）

## 2026-12-24 Phase 7.10～7.13（详见 docs/PHASE7_TODO.md 后半部分）

**7.10 真实交互数据采集（PASS）**
- 新增 `core/capture/CaptureStore.kt`：独立 SQLite `deskpet_capture.db`（会话/轮次/事件/提示词快照/标记）+ 外部私有目录 WAV（raw 增益前 / proc 处理后 / assistant 24k / 语音片段）+ 按天 JSONL 导出索引；异步单线程写入（实测 0.32~0.38ms/帧，0 错误）；默认保留 30 天、上限 20GB，超限优先删已导出→最旧，支持 `capture state/on/off/prune/retention/maxgb/export/mark/markexported/snapshot` 与设置页采集开关。
- 语音片段：DesktopListener 环形预录 + VAD 捕获 `triggered/rejected_short/kws_wake/weak_voice/noise_only`（raw+proc 双路），不存长静音；对话每轮记录模型/音色/提示词哈希快照/上下文/工具调用(脱敏)/声纹分数/门控/记忆结果/耗时/Token/费用/错误/打断/播放字节；修复背景旁聊污染：语义门控静默的首轮不写记忆且删除正式聊天转录（`ambient_discarded`）。
- PC 工具 `tools/phase7/capture_tool.py`：增量导出（索引大小增量、音频按文件大小+manifest sha1 去重、.part 校验 RIFF 后原子替换、失败列表、成功后 markexported）、list/show/play/mark/snapshot/stats；归档默认仓库外 `D:\Codex\22-手机宠物-data\capture_archive`（不入 Git）。实测增量导出 49 文件 10.8MB、refs=70、failed=[]；设备 11 场/7 轮/20 片段/≈11MB。
- 分类：real/auto_test/mock/audio_inject/debug/eval_real；工具 `mark_feedback` + 调试/PC 标记；验收 `accept_p7b.py` 20/20 PASS。

**7.11 单次“朵朵”自然唤醒（PASS 逻辑/离线；真机远场真人待测）**
- WakeWordEngine 新增共享麦克风模式 `prepareShared/feedShared/releaseShared`；DesktopListener 以 100ms 帧喂入增益后音频，与 VAD 并行；KWS 命中优先于语义门控（gate_armed=false），环形缓冲交接首句；冷却+会话期停喂保证重复呼叫只触发一次；播放/会话时停止本地监听避免自唤醒。
- 单次“朵朵”阈值 #0.58→#0.48（召回优先），KWS 参数/词表可调试调整；提示词新增被叫名字回应规则（单叫“嗯？我在呀”后聆听；带问题直接回答不重复应答）。
- 真机共享路径离线验证：kws_duoduo.wav → 朵朵；kws_weather.wav → 朵朵；`voice kws wake mock` 进入会话且 gate=false；TTS 衰减 -18dB 仍命中，强噪声(-12dB+10dB SNR)下多字变体命中、单字偶漏。

**7.12 对话智力评估与模型优化（PASS 评估+简单方案落地）**
- 实际输入审查：提示词强制1~3句 + 人格简短 + 门控安静偏好导致回答短浅；auto 轮换造成模型差异；当前句记忆检索晚于回答开始（改为识别预览 700ms 提前刷新+偏好/计划常驻）。默认模型配置 v2.1 提示词快照可还原。
- 模型探测：qwen-flash/qwen-plus/qwen-max 可用，qwen-turbo 404；qwen-audio-3.1-realtime-plus 握手成功；qwen-audio-3.1-live 非当前实时协议路径（不接入）。
- 20题四方案评测（文本、同背景资料，全部 20/20 成功）：A(flash+旧提示词) avg 780ms/877 out tok/¥0.0021；B(flash+新提示词) 2276ms/4398/¥0.0079；D(plus+新提示词) 7534ms/6319/¥0.0194；E(plus+后台专家口吻) 7175ms/6008/¥0.0194。B 相比 A 明显更有判断/结构/背景结合；D/E 更深但慢 3.3 倍且编造具体票价/天气风险 → 采用简单方案：新提示词 v2.1（含禁编造具体数据/禁星号井号emoji）+ 默认固定 `qwen-audio-3.1-realtime-flash`（质量优先，保留手动切换），不新增双模型架构/Live 委派。

**7.13 远场拾音与自然发音（PASS 离线优化；真人距离验收待做）**
- 根因定位：Desktop RMS 门限 0.22 过严 → 0.12；Desktop/AudioEngine AGC 对持续底噪也放大导致噪声底抬高 → 改为仅放大显著高于原始噪声底(max(45,floor×2.2))的帧；上传 natural 增益上限 8→24/目标 7000，新增 farfield 实验 profile；默认桌面 VAD 0.08→0.06、确认 300→250ms（旧默认自动迁移）。
- 离线衰减/加噪回放（真机同一套代码）：修复前 -12dB+10dB SNR 全 0 检出，修复后 chat_work 6 窗/ask_time 1/kws_duoduo 1/chat_breakfast 5 检出；纯静音/软噪声/室内噪声 0 误触发；KWS att-18 命中；分层诊断字段（VAD/拒绝/弱人声/KWS/触发/门控）与采集片段可用于后续真实录音参数优化。

**真人最小清单**：见 docs/PHASE7_TODO.md 7.10–7.13 末尾（距离 0.3~3m 唤醒与首句、只叫朵朵/连续指令、新提示词体感、差评标记、采集开关/归档确认）。

## 2026-12-24 Phase 7：运行观测 + 无唤醒词语义门控 + 记忆主动运用 + 智能体闭环 + 自然语言管理（vivo 真机，详见 docs/PHASE7_TODO.md）

## 2026-12-24 Phase 7：运行观测 + 无唤醒词语义门控 + 记忆主动运用 + 智能体闭环 + 自然语言管理（vivo 真机，详见 docs/PHASE7_TODO.md）

**7.0 运行观测（PASS）**
- 新增 `RuntimeStats`（独立 `deskpet_stats.db`，1h/24h/7d，real/mock/debug/auto 来源，8 天保留，单写线程）与埋点：语音触发/短噪拦截/会话冷热/首帧/实际播放起止/打断/声纹/UNKNOWN/切换/keep_quiet/疑似误触发/用量费用/记忆写改检索整理/工具/智能体/主动关怀/模型调用/错误/5 分钟 PSS 资源采样；新增 `StatsActivity` 简洁统计页（设置页入口）与调试 `stats export|1h|24h|7d|sample|reset|open`。截图 `artifacts/p7_stats.png`；24h 快照 812 事件、各来源齐全。

**7.1 无唤醒词自然交流（PASS，真人多场景待复核）**
- 默认迁移为「本地 VAD + Realtime 语义门控」：`stay_quiet` 工具置顶 + 强化提示（默认安静/仅叫名字、明确提问求助、连续对话三情形回答/陈述句保持安静）；`onStayQuiet` → 立即取消、停播、丢弃音频、无对话自动结束；保留称呼词门控为回退。
- 真实模型：`p7_s07.wav` 工作分工陈述 → stay_quiet 无回答；`p7_time.wav` “现在几点了” → 正常回答；`accept7_real.json` 7.9 PASS。
- 发现旁聊持续触发费用约 ¥0.01/场 → 门控上下文收紧 + 连续 3 次旁聊保持安静临时切回本地称呼词门控 10 分钟（叫朵朵仍可唤醒）自适应降级；`suspected_false_trigger/missed_response/ambient_fallback` 统计。

**7.2 速度与自然度（有限样本 PASS / 打断与长测 PARTIAL）**
- 真实注入样本：句末→首帧 P50 642ms/P95 792ms；句末→实际播放 P50 658ms/P95 805ms；握手 0.37s；新增 `AudioEngine.onPlayEnd/writtenBytes` 与 `turn_playback` 区分首帧/写入/实际播完；Omni 尾部静音默认 800→600ms；多音源互斥（会话开始时停 TTS、TTS 在会话/闹钟期间拒绝播报）。

**7.3 双人家庭（本地链路 PASS / 真实双人语音 NOT TESTED）**
- 身份 A→B 切换注入「说话人切换」指令并重建当前成员作用域上下文（Mock 实测 switch_note=true、persona 刷新、ctx 刷新）；unknown 清空提示并不注入私人记忆；未知身份拒绝留言查询。

**7.4 记忆主动运用（PASS/部分抽检）**
- ContextBuilder 常驻「用户长期偏好」块 + 长期记忆主动运用提示；用户每句最终转录后台用当前句检索并刷新云端指令（节流 2.5s，本地不调模型）。
- 沙盒真实 Flash：4 条旅游消息 → 4 偏好 + 1 计划 + 事件；普通提问上下文已含全部偏好；默认关闭本地 0.6B 重复候选推理（`local_default_off_v1`，`mem model on` 保留能力）。

**7.5 任务可靠性（工具链 PASS / 锁屏 PARTIAL）**
- `update_task/cancel_task` 支持 `task_id=latest` + 新增 `shift_minutes` 顺延/提前；accept7 实测创建→再晚十分钟→改明天八点（同一 task_id）→取消并移出列表。
- vivo 锁屏实测：setAlarmClock 精确调度，锁屏下 19:11:19 到期直到唤醒后 19:13:05 才触发（延迟 106s）；加 doze 白名单后仍延迟 39s → OriginOS 后台冻结；新增设置入口引导开启 vivo 后台高耗电/自启动（应用层触发/响铃/停止链路正常）。

**7.6 自主智能体（真实模型沙盒 PASS）**
- WorldState 跨成员读取事件/计划/近 6h 新记忆与最近用户聊天，新增 `new_chat`/`goal_stale` 触发、`goals_need_review`；AgentBrain 支持 `goal.supersedes`、QUERY_INFO/SPEAK 回写目标进度；ActionExecutor 查询结果写回进度+15 分钟复查、CREATE_GOAL 自动中止被替代旧计划。
- 真实模型：4 条旅游消息 → CREATE_GOAL(4 步) → 时间推进 → QUERY_INFO 查天气并更新计划 → 改去香港 SUPERSEDE/建新计划 → 取消后两次 ABANDON_GOAL 清空 goals。

**7.7 人格与情绪连续性（PASS/真人观感待验）**
- 分成员 `style_by_speaker`（打断/啰嗦/详细/别问/玩笑反馈按成员累积）+ 个人 `UserPreferences` 覆盖；实测个人称呼设置生效于 persona prompt；模型切换音色自动匹配、提示词身份一致。

**7.8 自然语言管理（PASS）**
- 新增 `UserPreferences`（个人/家庭作用域 + 历史撤销）与工具 `manage_preferences / schedule_chat / explain_reminder / get_pending_items`；家庭音量作用于播放增益与 TTS；`proactive_paused_until` 令主动决策 silent(user_paused)；`explain_reminder` 只记非 silent 决策；accept7 实测全部通过。

**7.9 综合验收**
- `tools/phase7/accept7.py`：零费用 26/26 PASS（`results/accept7_mock.json`）；`--real` 27/27 PASS（`results/accept7_real.json`）。
- 真实数据保护：测试写入真实库的 1 条测试记忆（遗忘级联+墓碑防复活）与测试转录已清理；沙盒数据已清；测试提醒已取消；DevClock/偏好/桌面模式已恢复。
- 遗留/需用户配合：见 PHASE7_TODO.md 末尾「真人集中最小清单」与 7.5.3 vivo 后台高耗电/自启动授权。

## 2026-12-24 Phase 6.5：可靠记忆 + 双人身份 + 本地模型独立运行（vivo 真机，详见 docs/PHASE6_TODO.md）

**P0 确定性缺陷与一致性（6.5.1，PASS）**
- MemoryRules 取消语义正则直接改删记忆：`processUserMessage` 仅敏感拒绝+`model_required`；移除“说错了/记错了”自动遗忘；疑问句守卫；`saveExplicit` 拒绝疑问/忘掉语句并解析画像/偏好/关系/位置；Realtime 工具提示明确“询问/质疑只检索不保存”，纠正先 search_memory 并澄清。
- VoiceSession：只有 `turnId > lastAppliedSpeakerTurnId` 才 applyIdentity + household.onSpeakerTurn，过期声纹只回填历史消息 speaker/待归属（真实音频待真人）。
- resolveQuery 重写为关系链解析：锚点（本人或先于关系词提到的人）、起点/终点/方向（含对称/互逆反向）、ACTIVE/ENDED 时间、当前成员可见范围、历史标记仅作用于紧邻关系跳；支持自己/配偶/朋友/朋友配偶、前女友/前妻历史、老婆以前属性、不混合同类型其他实体。
- 一致性：DB v11（merge 记录记忆/关系/推论方向与新增别名）；每条写决策单 SQLite 事务+提交后副作用（索引/缓存/最近变更）；forget 原子级联（memories/profiles/relations/versions/sync_outbox）+ 墓碑/缓存；updateMemory 事务；合并迁移动态引用/别名/推论并结束自环/重复关系、回滚精确还原；`consistencyReport` 12 项检查；8 线程并发写同一单值谓词最终仅 1 ACTIVE。
- 证据：verify65_651 46/46 PASS。

**即时/持续记忆与身份关系（6.5.2/6.5.3，PASS）**
- `ContextBuilder` 新增待整理原始消息临时回忆块（真实原始消息依据、身份作用域、墓碑/删除/敏感过滤、与已确认冲突以当前事实为准、不落长期事实、不增加逐句云调用）；消息最终转录即时持久化；工具即时保存并更新画像；已工具保存来源标注避免重复提取；已遗忘来源不再参与整理/临时回忆；显式纠正后同主体旧未确认推论 DISMISSED。
- 临时成员档案（SpeakerProfileStore.tempMembers）+ `SpeakerEngine.noteSelfIntro` 自然姓名绑定/空白槽位首段声纹；未知身份画像按来源记忆隔离不覆盖；待归属身份不能改写/删除他人来源暂存事实；声纹迟到 claim 按来源归属并联动临时档案、回填消息 speaker、把 self:shared 改写为该成员稳定 self 实体；未知 identity 不再写无来源画像数组。
- 证据：verify65_652_653 27/27 PASS（单条姓名未整理跨会话/重启真实回答；女友姓名/物品位置/计划；工具即时保存/疑问拒绝；整理不重复；模型失败保留待处理并恢复；双未知说话人临时档案/迟到归属隔离/双人偏好隔离/家庭共享）。

**本地 0.6B 脱离 ADB 独立运行（6.5.4，PASS）**
- 安装 NDK 26.1.10909125 + CMake 3.22.1；构建 llama.cpp b13665 精简 JNI：KleidiAI ON + armv8.2-a+dotprod、静态链接、单个 strip 后 7.25MB `libllama_jni.so` 入 jniLibs；模型 396MB 独立外部目录，不入 APK（APK 94MB）；不再执行 /data/local/tmp。
- `LocalLlama.kt` 提供加载/复用/释放/超时取消/串行队列/错误恢复；LocalModelInference 优先 JNI(source=jni)，HTTP 仅显式回退；App 按需异步加载；MemoryInferenceResult 增加 source；debug `mem local ...`。
- 证据：verify65_654 23/23 PASS（停 ADB llama-server + 强杀重开后独立加载 GGUF、真实中文提取 source=jni、释放重载、坏路径恢复、取消恢复、后台推理期间声纹/Sherpa 可响应、再次重开独立推理；资源 VmRSS≈1.44GB）。

**推理性能（6.5.5，PARTIAL：大幅优化，目标受设备负载影响未稳定达标）**
- 同源 12 条：A 基线暖 P50 7.826/P95 10.292s → D 最终（固定前缀 KV 复用命中 ~552/568 + memory list 闭合即停）**P50 3.525/P95 5.923s**（轻载暖样本 1.96~3.20s，P50≈2.5s）；prompt 2850→214ms，输出 tokens 142→72。4 线程最佳（6/8 线程慢 2-3 倍）；应用内耗时：load≈0.8s、prompt 暖≈0.2s、gen≈1.8-5.5s、解析+写入百毫秒级、history≈250ms。
- 评估未采用：提示词精简约束（召回下降已回退）、GBNF 紧凑语法（0.6B 输出空列表，默认关闭）、批量（实时逐轮到达收益低）、空闲释放（丢 KV 缓存+下次加载/前缀重建，保留显式 release）；30 条 JNI 评测：结构 100%、召回 92.9%、用例通过 80%、禁止项 0%，本地仅作未确认候选。

**模型协作收益与默认路由（6.5.6，PASS）**
- 16 条真实对比：A Flash 直接（召回 78.6%/精确 91.7%/通过 81.25%/空误写 0/17 calls/¥0.0131/P50 2.83s）；B 本地候选→Flash 审核（78.6%/84.6%/81.25%/0/16 calls/¥0.0134）；C 混合本地直写（85.7%/83.3%/81.25%/**空误写 25%**/5 calls/¥0.0041/schema 93.75%）。结论：不采用本地直写确认事实；默认云端 Flash 权威决策 + 本地 0.6B 异步候选辅助；Realtime 工具已保存的消息跳过本地重复理解；微型分类器评估为不必要（成本极低、风险更高）。

**历史一致性与生产验收（6.5.7/6.5.8，PASS）**
- `MemoryAudit.kt`：只读审计 7 类明确证据问题、VACUUM INTO 备份、dry-run、事务应用+undo 回滚；verify65_657 9/9 PASS；真实库先备份后只读审计+模拟修复：0 问题，未改真实记忆。
- `accept65.py` 总入口 8/8 步骤 PASS（verify65_651 46/46、verify65_652_653 27/27、verify65_654 23/23、verify65_657 9/9、L1 声纹/留言/记忆/人格只读回归全 PASS）；覆盖 A-K 自动化可测项；真人最小测试集合（声纹乱序/双人交替拾音、语音对话中并发体验、原语音/闹钟/动画目视）单列 NOT TESTED。

## 2026-12-24 Phase 6.4：模型驱动记忆理解与推论（vivo 真机，真实云端 Flash，详见 docs/PHASE6_TODO.md）

**Review 12 项修复（全部落地，PASS）**
- R1 UUID/自增 ID：messages 查询统一按 uuid；R2 声纹迟到：VoiceSession 只按轮次递增应用身份 + 决策逐条按来源消息 speaker 绑定（未知→待归属、混合→共享）；R3 整理进度移到全部写入完成后推进；R4 删除全表清 PENDING，改为按候选 id 精确结案；R5 applyDecisions 返回逐决策结果并映射每消息状态；R6 owner_pending 分离待归属/家庭共享；R7 更新事实后画像/向量索引/搜索缓存同步；R8 FORGET 按身份作用域（mayModify）；R9 日志仅计数/哈希/长度；R10 普通陈述不再正则直写，仅明确记住/忘掉/纠正即时；R11 新增真实模型验收 accept64.py；R12 J9 本地推理与云端整理真并发（时间重叠实测）。

**Phase 6.4 实现**
- DB v10：memory_entities/aliases/relations/inferences/versions/entity_merges；memories 增主体/谓词/客体/证据类型/生效失效时间/取代链。
- 决策 v2：ADD/UPDATE/MERGE/LINK/SUPERSEDE/RESOLVE/FORGET/SKIP/PENDING；固定 18 条原则（assets 与 tools 同步）+ 数据契约；来源/真实 ID 校验、关系证据校验、画像短值校验、INFERRED/UNCONFIRMED 只存推论。
- 检索：当前/历史关系（前女友/前妻）、别名实体、一跳关联、历史有效窗口；非历史查询限定目标人物避免串人；ContextBuilder 注入人物关系与未确认推测。
- 本地 0.6B：LocalModelServerManager 健康/启动/复用/释放/状态与失败冷却；受 SELinux 限制应用内执行 /data/local/tmp 二进制失败（error=13），预编译合集 >250MB 且无 NDK，本阶段仍由独立 llama-server 提供推理并自动降级云端；评测枚举修正后离线重评分：结构化 100%、用例通过 81%、召回 98.9%、精确率 77.63%、主体判断 100%。
- 自主思考：ReflectionEngine/AgentBrain 提示词区分事实/推测/行动，questions/suggestions 独立存储（真实反思未对真实库执行，NOT TESTED）。

**验收（真实模型集成，隔离沙盒）**
- 全量多轮：首轮 53/61 → 修复后 60/61（E employer 被画像短值校验误拦，修复后 E 5/5）→ r4 59/61（A-F/H/I/J/K 全过，J 含真并发 10/10；仅 G3/G4 因模型用 FACT/issue 分类未建事件，程序补齐事件类谓词识别后 G 6/6 PASS）；最终代码 A-J+K 均有真实模型全流程通过证据（全量运行 + 定点复跑，无决策注入）。
- R10 专项：普通陈述 say 不写记忆（model_required=true, 0 条）；显式“记住”直存；实体合并/恢复程序验证通过（合并→1 实体+merge 记录，restore→2 实体）。
- 未覆盖/真人项：真实声纹迟到音频、Realtime 语音端到端、应用内自动拉起 llama-server（BLOCKED/SELinux error=13）、真实库反思（NOT TESTED）。
- 费用：当日约 200+ 次调用估算 ≈¥0.2（限额 ¥0.5/日）；APK 80MB，增量构建 60~115s，部署 12~17s。

## 2026-12-24 Phase 6：智能记忆系统重构（vivo 真机实测，详见 docs/PHASE6_TODO.md）

**6.0 根因与确定性修复**
- 姓名未记住主因（真机 DB/日志/代码证据）：声纹未注册→`identityKnown=false`，`processUserMessage`/`saveExplicit` 直接跳过写入、`ContextBuilder` 返回空；后台线程读全局 owner 竞态；会话结束/整理器按最后说话人批量归属；核心画像未常驻；旧 NAME 无提问守卫。
- 修复：按轮次 scoped owner + 未知身份待归属写入与声纹迟到回填 + 核心画像常驻上下文 + 按消息 speaker 归属 + 偏好纠正不误删第三人称 + 提问守卫（未新增语义正则）；修复声纹回填时同名画像冲突（软删旧画像、归档旧事实）。

**6.1 本地模型验证（llama.cpp b13665，vivo 真机）**
- 选型：MemOperator-0.6B Q4_K_M（396,704,928B，378MiB）+ 官方 A.1 中文提示词；Qwen3-0.6B 决策提示词与自写压缩提示词均否决。
- 200 条固定中文评测：召回 98.9%（达标≥95%）、精确率 77.6%、结构成功 65%、否定/疑问/闲聊空产出清洁率 26.5%、更新删除通过率 16.7%、热延迟 P50 6.96s / P95 10.50s；30 条调参集：召回 96.4%/精确 73.5%/P95 9.45s。
- 性能：加载 1.40s；RSS 1.15→1.27GB、VmHWM 1.29GB（超 1GB）；llama-bench pp512 196 t/s(4t)/136.6(2t)、tg64 46 t/s(4t)/33.5(2t)；2 线程子集 P50 7.78s/P95 11.74s；CPU 温度 34.8→50°C。结论：不达实时/内存目标，按降级策略仅作异步候选抽取，决策交云端 Flash。

**6.2/6.3 重构实现**
- 新增 `MemoryDecisionSystem.kt`：统一推理接口（本地 llama-server HTTP / 云端 LlmGateway `memory_decide`）、低优先级队列+超时取消+统计、健康检查主线程安全、模型独立目录 `/sdcard/Android/data/com.deskpet.eyes/files/models/model.gguf`（覆盖安装不重传）、只记录计数/耗时的可观测状态；DB v9 增加 `memory_turn_state/memory_candidates/memory_decisions`；`MemoryManager.applyDecisions` 统一写入入口（程序绑定归属、ADD/UPDATE/MERGE/FORGET/SKIP/RESOLVE/PENDING、墓碑/敏感/幂等/版本、事件时间线同步、偏好主体隔离）；整理器改用统一 decisions 并参考本地候选；重启恢复与身份迟到回填；日志不再输出记忆正文；6.3 历史恢复仅提供只读 dry-run（0 条可安全恢复）。
- 隔离验收：Debug 沙盒 DB + prefs 备份恢复，正式入口 vivo E2E **29/29 PASS**（A-J 全部），真实 DB 升级 v9 且无测试数据污染；沙盒运行前后真实 prefs 清理验证通过。

**性能与交付**
- APK 80.2MB（82,166KB，模型未打包）；增量构建 124~138s、部署 12.1~13.0s；应用 PSS 353MB（基线 379MB）；本轮评测未产生付费 API 费用（全本地）。

**未完成/必须真人验证**
- 云端 Flash 真实 decisions 链路未做付费实测（NOT_TESTED，仅代码/解析/模拟验证）；真人语音对话下本地模型并发（打断/声纹/动画）与真机长稳需真人验证（NOT_TESTED）；本地 llama-server 由 ADB 启动（无内嵌模型管理 UI，符合 6.2.1 第一版）；6.3.5 实际历史恢复未执行；WSA 未运行。


## 2026-12-23 Phase 5.7：源码 Review 修复与真实链路验证（vivo 实测）

**P0 修复（10 项，全部 PASS）**
1. 记忆正式接入：ContextBuilder/ToolExecutor 统一走 MemorySearch2（日常纯本地，显式回忆才允许云端重排），旧算法保留为回退；latestPerSeries 改 owner+series 聚合。
2. 智能体防自触发：世界指纹剔除 last_action/canSpeak/时间；无真实信息变化或到期目标只做本地检查。虚拟时钟 +2h 走正常调度路径验证 90s 零模型调用。
3. AgentRuntime 可重启：stop() 保留线程池，start() 安全重建，与 Activity 解耦。
4. 播报真实回执：ProactiveManager 新增一次性 speechEndListener；智能体播报状态机 SUBMITTED→PLAYED/INTERRUPTED/FAILED。
5. 模型兜底：qwen-turbo 实测 404 移除，兜底链 flash→plus（plus 实测 665ms 可用）；ModelCatalog 预留 SiliconFlow。
6. APK 96.5→80.2MB（移除未启用 BGE 资源）。
7. 声纹自动学习 + 冷启动：高置信 MATCH 自动补段（多重防护），「我是XX」自助绑定首段声纹；DevConfig 新增两个开关。
8. 测试严格化：missing=0/必须命中/running=true/无 skipped 才算 PASS。

**实测证据**
- memory2 5/5 + agent 6/6 + speaker 2/2 PASS（严格断言，9.0s/6.5s/1.8s）。
- 虚拟时钟验证：clock +120min → 90s 正常调度 → THINK 零新增（PASS），clock reset 恢复。
- 兜底链：turbo 404→flash 成功（fallback=true）；plus 直连成功。
- 预算：今日 26 次调用 ¥0.0092（限额 0.5 元）。
- 构建：跨 12 文件 Kotlin 修改 221–249s；部署 12.8s。

**遗留（需真人/WSA）**
- 双人交替、双向留言、打断拾音、冷启动自助绑定、声纹自动学习效果：NOT TESTED【需真人】。
- 场景 A/B/C/D 完整闭环：机制就位，需真人多轮对话产生真实数据。
- WSA 破坏性套件、24h 稳定性：BLOCKED/NOT TESTED。

## 2026-12-23 Phase 5.4/5.5/5.6：持续记忆、自主运行、人格成长（vivo 实测）

**新增模块**
1. **统一文本模型网关**（`core/ai/LlmGateway.kt`）：任务→模型目录（运行时覆盖）、统一超时/降级、用量入 `usage_records`、日预算（默认 0.5 元）与超限拒绝。实时语音链路未改动。
2. **DB v7**：`memory_vectors / memory_events / memory_event_links / agent_goals / agent_actions / agent_state / persona_diary / persona_traits`，全部 IF NOT EXISTS。
3. **记忆 2.0**：本地向量（`LocalEmbedder`，512 维字符 n-gram 哈希）+ 混合召回（关键词/向量/时间/人物/重要度/事件关联，低置信才云端重排）+ 增量索引与后台回填；事件时间线（同系列保留历史、取最新为当前状态、已解决不再追问）；记忆整理一次调用同时产出 facts/events/traits/focus/profile。
4. **自主智能体**（`core/agent/`）：AgentRuntime 45s 本地检查 + 20min 周期思考（世界指纹不变不调用模型）、WorldState、GoalManager（用户委托/自主目标）、ActionExecutor（安静/查询/整理/备话题/跟进/说话/计划增删改/延后/反思）、ReflectionEngine。
5. **人格成长**：`persona_traits` 防抖学习（≥2 次证据才进提示词，冲突先降置信度）；每日反思真实调用 `qwen-plus` 生成日记；新增 `DiaryActivity`（设置页入口）。
6. **调试与自动化**：`llm / agent / mem2 / event / diary / clock` 命令；`phase5_tests.py` 新增 `memory2`、`agent` 只读套件与 `--allow-model`。

**实测证据（vivo 10AD141NKB0011G）**
- build PASS（arm64 96.5MB）；deploy PASS（13.1s，覆盖安装保留数据）；DB v7 升级成功（历史记忆 8 条可见）。
- `memory2` 5/5 PASS：向量 8/8 建立、单条 <1ms；混合召回 retrieval=hybrid；事件/日记/时钟可读。
- `agent` 6/6 PASS：运行时 running=true、世界状态可构建、目标可增删（测试目标已取消）、网关有 Key、反思状态可读、`agent tick` 真实模型调用 PASS。
- 自主运行真实数据：今日 10 次真实调用，估算 ¥0.0043（qwen-flash/plus），经历 THINK→KEEP_QUIET 决策；达到每小时 6 次上限后 `hour_cap` 正确阻塞（验收 I 的费用/频率防线生效）。
- `diary gen`：qwen-plus 1675 tokens，生成 297 字当日日记。
- `speaker` 2/2 PASS（ORT 库恢复后声纹引擎正常）。

**问题与结论**
- **BGE(ONNX) BLOCKED**：主工程 `jniLibs/libonnxruntime.so`（sherpa 配套）与 `onnxruntime-android` Java JNI 无法共存——用 AAR 库时 `libsherpa-onnx-jni.so` 报 `cannot locate symbol OrtGetApiBase` 并崩溃；用 jniLibs 库时 ORT Java 报同一符号缺失。已尝试 1.28.0 / 1.15.1 + 显式 `System.loadLibrary("onnxruntime")`，均失败（4 次实测）。当前改用零依赖本地向量，BGE 模型资源保留在 assets，等 5.DEV.8（模型独立管理/独立进程）方案再启用。
- WSA 不在线，破坏性套件与完整回归 BLOCKED。

## 2026-12-23 Phase 5.2.1：Code Review 十项修复（vivo 构建+部署+只读回归 PASS）

1. **UNKNOWN 不再继承上一人身份**：`HouseholdManager.onSpeakerTurn` 每轮都覆盖 currentSpeaker（含 UNKNOWN），并清空私密留言征询；新增 `identityFresh()` 10 分钟时效，工具层取身份统一走它。
2. **转录/声纹按 turnId 精确绑定**：`attributeSpeaker` 只用当前 turnId 匹配，异步未返回时挂起 uuid（60s 超时丢弃），不再用「最近 30 秒最后一个结果」。
3. **投递时机与待投递队列**：回答真实播完进入 FOLLOW_UP 后 `onConversationWindow()` 自动重试暂缓留言；投递前逐条复核接收人/状态/时间窗/过期。
4. **真实播放回执**：会话内按 `responseSeq > 注入时序号` 绑定本次回答，轮询 AudioTrack 播放结束才算 DELIVERED（20s 超时失败回退）；空闲 TTS 走 `idleDone`，`stopSpeech` 标记 interrupted 不得判成功；`onDeliveryPlaybackDone` 只接受显式 messageId。
5. **测试改为状态机驱动**：`household sink on` 让 READY→DELIVERING→DELIVERED 走生产状态机（不出声），测试不再手动设 DELIVERING；新增「未知声音不继承身份」「非本人不能撤回」断言。
6. **真实数据保护**：破坏性套件仍仅 WSA + `--allow-destructive`；vivo 只读套件 PASS。
7. **归属校验与日志脱敏**：list/update/cancel/status/reply 全部校验当前身份与数据归属（仅本人可改/撤回，仅收发双方可查，仅原接收人可回复）；投递日志只记条数与长度。
8. **留言管理界面与周期提醒**：家庭成员页新增留言列表/状态/撤回（仅本人可点）；`leave_message.repeat_minutes` 支持周期投递并在播放完成后生成下一次；DB v6 加 `repeat_ms`。
9. **记忆与画像隔离**：DB v6 为 memories/user_profiles 加 owner；读取=个人+共享，写入=当前身份（未知身份拒绝个人写入）；身份变化时重建人格/记忆/家庭提示词；历史只取本人发言及其回答，共享摘要暂不注入；新增分身份熟悉度。
10. **声纹实时调试面板**：Debug 构建家庭成员页每 1.5s 刷新当前说话人、相似度/次高/分差、语音长度、推理耗时、判定依据与最近 10 轮记录；正式版隐藏。

验证：
- `dev.py build` PASS（105.4s）；`dev.py deploy` PASS（12.7s，安装后自动拉起应用，避免广播无人接收）。
- vivo 只读：speaker PASS（引擎加载/成员名单）、household PASS（状态机/列表/成员）、memory PASS、persona PASS。
- DB v6 在 vivo 实测升级成功：memories/user_profiles 新增 owner，household_messages 新增 repeat_ms，schema_migrations 1–6，历史数据保留。
- 冒烟 8/9 PASS；「双击手势」FAIL 为历史已知 WSA/触摸注入限制（本轮未改手势代码）。
- NOT_TESTED：WSA 不在线，破坏性状态机套件（sink 自动投递/撤回授权）未执行；真人双人交替、真实音频播放回执、周期提醒真机场景待真人。

## 2026-12-23 Phase 5.DEV：开发效率与真机自动化（P0，vivo 实测）

- **真机优先**：`tools/dev.py` 默认 vivo / 仅 arm64-v8a；自动识别设备、掉线重连（reconnect + 重启 adb server），不自动切换设备。vivo arm64 已覆盖安装，数据保留。
- **统一入口**：`status / build / deploy / quick / test / smoke / regression / logs / config / perf`；整合已有 build.py/deploy.py/run_tests.py/phase5_tests.py，不重复造轮子。
- **增量构建**：Gradle Daemon + Build Cache + Configuration Cache + 并行 + 离线 + 单 ABI；源码摘要未变直接跳过编译。实测：配置变更后 106s，无修改 34s（36/37 任务 up-to-date，配置缓存复用），跳过仅 0s。
- **增量部署**：源码摘要 + APK SHA1 + 设备安装记录三重校验；同 APK 已装跳过；实装 12.6s（73.9MB，自动确认 vivo 安装弹窗）。
- **运行时调参**：新增 `core/dev/DevConfig`（白名单 16 项、范围校验、get/set/reset/export/import、即时生效）。声纹阈值/分差/最短语音、打断门限/确认/回声、VAD、连续交流、主动间隔、播放增益、模型名；仅 Debug 构建通过 `DebugReceiver` 暴露。vivo 实测 threshold 0.62 热更新生效并复位。
- **声纹参数持久化**：SpeakerEngine 阈值改为 deskpet_devconfig 持久化，重启保留；播放增益接入 AudioEngine 下一帧生效。
- **测试隔离**：vivo 默认只读；`--allow-destructive` 仅 `--target wsa` 生效。实测 vivo speaker 1.7s / household 7.4s 只读 PASS，破坏性步骤输出 SKIP。
- **测试提速**：ensure_app 先探测前台避免固定 6s；留言套件用状态轮询替代 logcat 轮询（vivo 全量 logcat -d 实测 9s）。
- **调试回执链**：新增 `household deliver <id>`（生产状态机 READY→DELIVERING）与 `household playbackdone <ok> <id>`（按 messageId 精确回执），移除测试直接改库状态与无差别批量标记。
- 基准原始数据：`tools/output/perf_last.json`、`tools/output/raw/dev_logs_*.log`。
- NOT TESTED：冷构建、单 Kotlin 文件改动构建耗时、常驻调试服务、模型资源独立更新、WSA 破坏性套件复跑。

## 2026-12-23 Phase 5.2：可靠性修复八项（WSA 验证通过，真机 NOT TESTED）

按交付清单逐项复核后修复（均已确认真实存在于源码，非重复开发）：

1. **PersonaEngine 多实例状态覆盖**：改为进程内单例 `PersonaEngine.get()`，VoiceSession/MainActivity/SettingsActivity/MemoryActivity/DebugReceiver 五处调用点统一（此前各持一份内存状态，写回互相覆盖）。
2. **MemoryConsolidator 分批遗漏**：批次 40→12 条用户消息；转录构建改为「用户消息全量保留（每条≤160字），超预算只丢弃最早的朵朵回复」，不再 3000 字符截断导致前半段漏整理却推进进度。
3. **记忆检索范围**：`listActive` 300→1000，覆盖智能检索、偏好替换、相似记忆合并三处，长期使用后旧记忆仍可召回。
4. **禁止记忆模式**：ContextBuilder 在 memory 关闭时直接不注入画像/记忆/历史；`setMemoryAllowed(true)` 记录开启时间戳，关闭期间产生的消息不进入整理队列。
5. **日志脱敏**：ToolExecutor 只记 ok/耗时/长度/错误码；MemoryConsolidator、MemoryRules、QwenOmniProvider、ProactiveManager、VoiceSession 中打印用户/记忆正文的日志统一改为长度或计数。
6. **停播 vs 结束会话关键词重叠**：新增 `stopHandled` 互斥标志，「别说了/闭嘴/安静一下」等只停播，不再同一句又触发结束会话。
7. **PCM 削波统计**：`captureSamples += n` → `n/2`（16 位采样按样本计），此前削波率被低估一半；打断阈值已在 P4.11.1 改为 raw 电平口径。
8. **改闹钟失败补偿**：update 前保存旧提醒；事务失败按旧信息重建并重新调度；调度失败重试一次，仍失败则保留 pending 行由 rescheduleAll 兜底，不再静默丢任务。

测试基建加固（本轮暴露并修复的真实工具缺陷）：
- 部分 WSA 上应用写外部 `last_result.json` 静默失败 → DebugReceiver 同时写内部存储，脚本支持 `run-as` 读取。
- 脚本用设备时钟与本机时间比较判断新结果，时钟漂移后永远超时 → 改为「文件内容变化」判定。
- 轮询循环内调用 `logcat -d`（单次可达数秒）吃光等待窗口 → 移出循环，仅作最后兜底并校验结果结构。
- 冒烟 SQLite 检查只看最后一条会话，被「启动即连的空会话」误判 → 新增 `db list`，改为「最近会话中存在 messages≥2」。

验证：
- Phase5 功能套件：声纹 5/5 + 留言 10/10 = 15/15 PASS（含 P5.2 修复后重跑）。
- 标准冒烟：增量编译/安装/启动/截图/Mock 会话事件链/会话结束释放/SQLite/结束截图/停止 = 8/9 PASS；**双击手势 FAIL 为 WSA 无前台窗口时触摸注入被 InputDispatcher 拒绝的历史已知限制**（P4 阶段已记录，非本轮引入）。
- NOT TESTED：真人语音打断回归、真机削波率、任务调度异常注入、真实模型记忆整理抽样。


## 2026-12-23 Phase 5 启动：5.0 双人声纹识别 + 5.1 家庭留言（WSA 验证通过，真机 NOT TESTED）

完整任务清单：[docs/PHASE5_TODO.md](PHASE5_TODO.md)。

- **P5.0 双人声纹识别**：复用 P4.12 评测的 CAM++ 模型（27MB/192 维，入 app assets），新建 `core/household` 包：SpeakerEngine（sherpa SpeakerEmbeddingExtractor 封装、单线程异步提取、不阻塞 Realtime 上行）+ SpeakerProfileStore（AndroidKeyStore AES-GCM 加密声纹存 SQLite BLOB，不留录音、不上传）+ HouseholdModels（OWNER_MALE/OWNER_FEMALE/UNKNOWN，代词/称呼解析）。VoiceSession 每轮 speechStopped 触发异步识别（turnId 绑定轮次防串轮），转录归属异步回填 messages.speaker 列；短语音/分差不足/未注册一律 UNKNOWN。新增 HouseholdActivity（姓名/昵称/称呼/声纹注册/重录/删除/测试识别），设置页入口。
- **P5.1 家庭留言**：HouseholdManager（状态机 PENDING→WAITING_TIME→READY→DELIVERING→DELIVERED→ACKNOWLEDGED/CANCELLED/EXPIRED + 回执表）+ 7 个 Function Calling 工具（leave_message/reply_message/list_messages/update_message/cancel_message/get_message_status/acknowledge_message）+ 家庭花名册与当前说话人注入系统提示词。投递：接收人声纹确认后主动检查（不打断进行中回答，会话内 injectNotice 或空闲 TTS），失败回退 READY 重试、打断即回退、重启恢复卡住消息、10 分钟去重、私密留言先征询确认。
- **DB v4/v5 迁移**：messages.speaker 列 + household_voiceprints/household_messages/household_receipts 表；幂等加列不删旧数据。
- **验证（WSA）**：tools/phase5_tests.py 声纹 5/5（加载/注册 3 段/同人=owner_male/未注册=UNKNOWN/参数可调）+ 留言 10/10（创建/去重/列表/触发/投递机制/DELIVERED/回执/确认/撤回/定时=WAITING_TIME）。冒烟回归：Mock 会话事件链、资源释放 PASS；「双击手势」FAIL 为历史已知 WSA 触摸注入限制；DB 经文件通道复核正常。DB_MSG/TURN_SPEAKER 日志链路完整。
- **NOT TESTED（需真人）**：双真人声纹注册与交替识别准确率、电视/外放/重叠语音、真实留言场景、vivo 真机部署（arm64 APK 已构建 75.4MB 未安装）、会话内真实模型解析收件人。
- 新增调试命令：speaker state/params/feed/enroll/reset、household state/members/roster/create/create2/list/set/checkdue/playbackdone/ack/cancel/status。


## 2026-12-23 Phase 4.12 手机本地 AI 能力 Benchmark（预研完成，未集成正式工程）

完整报告：[docs/PHASE4_12_BENCHMARK.md](PHASE4_12_BENCHMARK.md)。设备 iQOO Neo7 竞速版（V2232A，Android 16/API36，8 核，11GB RAM），所有性能结论来自 vivo 真机 CPU；bench 为独立工程 `bench/`（包名 `com.deskpet.bench.sherpa` / `.ort`，无 INTERNET 权限，模型存设备 `files/bench/models`，不污染正式应用/用户数据）。

- **环境探测**：无 `android.hardware.neuralnetworks` 特性，Android 16 无 NNAPI Java API；ORT providers=[CPU,NNAPI,XNNPACK,WEBGPU]，`addNnapi()` 实测与 CPU 同速（p50 4ms）判定为 CPU 回退，无 NPU 加速。复用现有 sherpa-onnx 2.0.4 / ORT 1.28.2（libonnxruntime.so 21.22MB、libsherpa jni 6.64MB）。
- **评估1 记忆检索**：bge-small-zh-v1.5 int8（22.9MB）单条嵌入 P50 2ms；100/1000/10000 记忆 R@1 .791/.756/.733（加检索指令 .802/.779/.744），R@3 .954/.895/.884，MRR .873/.825/.800，全面优于关键词（R@3 .849/.802/.802）；但时间变化查询旧记忆陷阱 top1 达 75–83%，无答案阈值难兼顾；qwen-flash 重排 R@1 .861、320ms、100 条约 ¥0.00225。结论 B（本地召回+时间过滤+低置信云端兜底）。
- **评估2 意图识别**：100 条 10 类测试集；规则 acc .83 / 0.045ms，关键词 .71，线性分类器（348KB） .81，bge 原型 .77，qwen-flash .86 / 335ms / ¥0.00223。否定句拒识全部偏弱（规则/云端 .33）。结论：规则为主+否定拦截+线性兜底（A），复杂/低置信交云端（D）。
- **评估3 结束判断**：228 条回放；能量 VAD 800ms 完整检出 .644/抢答 .698；Silero VAD .364/.260（0.188ms/窗）；Smart Turn v3.2 int8（8.28MB）完整 .955/抢答 .760/acc .654，朴素特征 122ms+推理 31ms=153ms 过慢。结论 B（影子模式+增量特征优化，不替换现网 VAD）。
- **评估4 本地 ASR**：14M zipformer int8（24.1MB）与 small-CTC-zh int8（25.1MB，2025-04）。8k TTS 78 条 CER 分别为 .395 / .304，RTF .028 / .029，首字 23 / 18ms；16k Huihui 14 条命令 CER 14M .107、**CTC .010（12/14 完全正确）**。2 线程最优，4 线程反而变慢。真人语音 NOT TESTED。结论 CTC 用于离线短指令（A），通用本地 ASR 待真人验证（B）。
- **评估5 离线指令**：飞行模式下（`airplane_mode_on=1`）完成 ASR→规则意图→本地工具执行→VITS 中文 TTS 全链路；16k 合成语音 CTC 成功率 92.9%（13/14，唯一失败为“我喜欢喝什么”规则缺口），链路均值 277ms；8k TTS 仅 20%（音质主导）。TTS 目录 203.6MB（`rule.far` 172MB 可裁，`model.onnx` 29MB）。KWS：Huihui 正例 3/4 命中、20 负例 0 误触，加载 560ms，解码 ~7ms/块。
- **评估6 声纹**：campplus zh_en 27MB/192 维，加载 794ms，57/74ms；同人 min .686、异人 max .628（TTS 说话人，th .63 FAR/FRR/EER=0 偏乐观）；仅便利性（B），不作认证，真人/电视/回放 NOT TESTED。
- **评估7 情绪**：文本规则 .933（0.005ms）、bge 原型 .983、qwen-flash 1.0（316ms）；声学特征（pitch/rms）P50 78ms，在 24 条合成 3 类韵律上规则 1.0，真实情绪 NOT TESTED。结论保留文本规则（A），不引入额外情绪模型（C）。
- **并发与资源**：sherpa ASR+VAD+声纹+TTS 并发 CPU 591%（5.9 核），加 KWS 后 686%（6.9 核），ASR RTF 由 .029 退化至 .068；ort bge(4t)+Smart Turn(1t) 503%，Smart Turn 31→71ms；主线程帧率均保持 59–60fps（P95 16ms）。新增模型 63MB（不含 TTS）/267MB（含 TTS）；设备测试时充电中，耗电趋势 NOT TESTED。
- **成本结论**：当前使用量级下直接云端费用节省预计 <1 元/月；主要收益为离线可用、隐私与延迟。本阶段云端对照总支出约 ¥0.0053。
- **未完成/NOT TESTED**：真人语音 ASR/声纹/情绪、真实耗电与长时温升、冷/热启动区分、GPU/NPU 加速、WSA 功能验证、正式应用集成后的实时语音/音频/帧率影响、ASR+bge/ASR+Smart Turn 同进程并发、Smart Turn 设备与 Python 参考的 0.02–0.08 概率差异复核。
- 工具与数据：`tools/phase412_*.py`、`bench/`、`artifacts/phase4_12/`（结果、汇总 JSON、模型清单）；正式工程与用户数据未改动；设备飞行模式已恢复关闭。

## 2026-12-23 下班问候场景评估 + 云台控制实测（待用户确认）

### 云台实测（ONVIF 2020，WS-Security）

- `GetDeviceInformation`：TP-Link **TL-IPC48AW-PLUS**，固件 `1.0.3 Build 260119 Rel.38255n`，HardwareId 5.0；官网规格：800 万 4K（3840×2160）、水平+垂直云台、内置麦克风+扬声器、双向语音。
- Profile：`profile_1` / `profile_2`；PTZ Node 支持 Relative/Continuous/Absolute PanTilt（-1..1）、Speed 0..1、Zoom 范围 0（无光学变焦）。
- **RelativeMove 实测可用**：x 从 `-0.404266` 移到 `-0.454125`（请求 +0.05 使坐标减小，方向需实测标定），随后请求 -0.05 精确复位到 `(-0.404266, 0.725523)`，diff=(0,0)。
- `AbsoluteMove` 返回 400 `ter:InvalidArgVal`（实际不支持）；`GetPresets` 返回 8 个默认预置位（均 x=-1,y=0）；`GetSnapshotUri` 返回 500 `ActionNotSupported`。
- 结论：**程序可通过 ONVIF 相对/持续移动控制云台**；门口位置可由用户在 TP-LINK物联 App 手动对准后读取 PTZ 坐标保存，程序用相对移动复现；原鱼缸位置 `(-0.404266, 0.725523)` 已记录并已复位。

### 下班问候场景评估

- 时间窗：工作日 17:00–20:00 本地定时（可配置）。
- 触发：优先门口 ROI 人形检测；开门声作为可选预触发/辅助确认（摄像头音频 PCMA 8kHz，需录 5~10 次正/负样本离线验证，单靠声音易误报）。
- 身份：本地人脸检测+特征比对，注册男主/女主各 3~5 张门口视角照片；识别不到时降级为通用问候，不猜测身份。
- 播报：摄像头喇叭 `MULTITRANS`（已验证），预生成固定问候/提醒音频（G.711 μ-law 16k）；播报期间麦克风静音且 RTSP 会话被抢占，播报后需重连拉流。
- 资源：单 Docker 容器（VAAPI 解码 + ONNX Runtime + opencv + ffmpeg），限制内存 ~1GB、CPU 1~2 核；不装宿主机依赖、不改现有容器；本阶段不引入 PC/VLM。
- 风险：镜头视野/逆光/夜间/人脸角度、App 智能追踪可能抢占云台、多 RTSP 客户端冲突、PTZ 噪声、对讲抢占拉流。
- 下一步：用户用 App 将摄像头对准门口 → 读取并保存门口 PTZ 坐标并确认画面；录制开门声样本与两张注册人脸；确认后再在 fnos 部署最小容器。

## 2026-12-23 家庭视觉感知分级架构规划（待确认）

定案：**fnos 作为 24×7 硬解 + 高频轻量感知节点；PC（RTX 3060 Ti 8GB）作为低频 VLM 语义理解节点；手机作为事件接收与交互终端**。

### 分层流水线

| 层级 | 运行位置 | 频率 | 职责 |
|---|---|---|---|
| L0 采集解码 | fnos（Docker + ffmpeg VAAPI `/dev/dri`） | 持续 | 拉 `stream1` H265 2K 主码流 + PCMA 8k 音频；VAAPI 解码；抽样 2fps 送检测，保留最近帧环形缓冲供抓拍 |
| L1 轻量感知 | fnos（ONNX Runtime CPU，INT8） | 高频（1~2fps 或事件触发） | 帧差运动、人/宠物/包裹检测（YOLO-nano 类）、区域/停留规则；音频能量/突变/持续异常声检测 |
| L2 事件引擎 | fnos（规则状态机 + SQLite） | 持续 | 人来/人走/停留/夜间异常/包裹出现/异常响声等结构化事件；冷却、去重、免打扰、抓拍留存（本地 3~7 天） |
| L3 VLM 语义理解 | PC（RTX 3060 Ti，本地 VLM，LAN API） | 低频（事件升级/主动询问/每日摘要） | 对 1~3 张关键帧做开放语义理解（门口是否有包裹、老人是否摔倒、画面在做什么），返回结构化标注；限流、PC 离线则跳过或排队 |
| L4 交互 | vivo 手机 DeskPet | 事件驱动 | 通过局域网接收事件，走现有 ProactiveManager 决定表情/语音/通知；不承担视频分析 |

### 关键原则

1. **VLM 不进关键路径**：基础事件（有人/有动静/响声）由 fnos 本地闭环完成，PC 关机不影响基本看护。
2. **事件驱动而非持续推流**：只把事件关键帧送 PC，不送连续视频；PC 调用设上限（如每小时 ≤10 次）并去重。
3. **半双工协调**：摄像头对讲 `MULTITRANS` 会抢占 RTSP 会话，fnos 拉流器需检测断流并自动重连，对讲期间暂停检测。
4. **音频限制**：摄像头只有 PCMA 8kHz，可可靠做响度突变/持续异常声告警，精细声类识别（玻璃碎/哭声）精度有限，不夸大。
5. **隐私与安全**：RTSP 凭据放 fnos 本地配置不入 git；抓拍仅存本地、设保留期与隐私遮罩；默认不上传云端；PC API 仅 LAN + Token。

### 分阶段交付（无时间承诺）

- **P1 fnos 感知 MVP**：Docker 容器（VAAPI 解码 + 2fps + 运动/人形检测 + 抓拍 + SQLite + 本地 HTTP/WS），实测 CPU/内存/延迟。
- **P2 事件规则 + 手机接入**：人来/离开/停留/夜间/包裹/异常声；DeskPet 局域网事件客户端 + 主动提醒；隐私留存策略。
- **P3 PC VLM 低频升级**：PC 本地 VLM 服务（Ollama/llama.cpp + 薄封装），fnos 队列/限流/健康检查/离线降级；实测显存与耗时。
- **P4 可选增强**：人脸身份、更好音频源/声类模型、用户明确授权后的云端 VL 兜底。

### 待用户拍板

1. PC 是否允许长期开机/局域网待机（或需 Wake-on-LAN）？
2. 是否允许在 PC 离线时用云端 VL 兜底（付费+图片出本机，默认关闭）？
3. 是否需要人脸身份识别（熟人/陌生人区分），还是只做“有没有人”？

### 感知能力边界（2026-12-23 讨论结论，待实拍校准）

- **fnos 本地可靠**：画面运动、有人/没人/几人、进入/离开/停留时长/区域、猫狗等常见宠物、COCO 常见物体（包裹/背包/行李箱）出现消失、突然或持续大声/夜间异响、人脸“有没有/是否正对”。
- **需要 PC VLM 低频理解**：场景语义（门口有快递盒、小孩写作业、老人躺地疑似摔倒）、动作与物体属性、异常复核、自然语言问答、每日摘要。
- **默认做不到/很难**：身份识别（需注册人脸+额外模型，侧脸/遮挡/夜间显著下降）、细粒度动作、玻璃碎/哭声等精细声类（摄像头仅 8k 音频）、声音方向定位、情绪/健康判断。
- **主要误报源**：电视画面里的人、窗帘/光影、宠物、红外切换、云台转动；靠区域屏蔽+停留阈值+冷却+关键事件 VLM 复核压制。
- 以上为技术预估，实际召回率/误报率需用真实画面（白天/夜晚/逆光）实测校准。

## 2026-12-22 家庭 TP-Link 摄像头接入可行性调研（三项能力实测通过，待接入方案设计）

目标：评估用家里 TP-Link 摄像头的画面、麦克风、扬声器作为朵朵家庭感知终端。

设备：**TL-IPC48AW-PLUS 5.0**，`192.168.31.22`，MAC `60-A3-E3-D4-C1-AC`，Web 端口 80，本地账户 `admin`（密码不入库，仅本机临时使用）。

### 只读探测证据（未改动摄像头设置）

- 本机 WLAN `192.168.31.93/24`，网关 `192.168.31.1`。
- 开放端口：`80`（Web 管理页 title=IPC）、`554`（RTSP）、`2020`（ONVIF）。
- RTSP `OPTIONS` → `Public: OPTIONS, DESCRIBE, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER, MULTITRANS`；未认证 `DESCRIBE` 返回 `401`，`WWW-Authenticate: Basic/Digest realm="TP-LINK IP-Camera"`；Digest 认证后 `200`。
- ONVIF `2020/onvif/device_service`：`GetSystemDateAndTime` 免认证可通；`GetDeviceInformation` 返回 `ter:NotAuthorized`。
- WS-Discovery（UDP 3702）：`name/TP-IPC`、`Profile/Streaming`（仅 Profile S）、`location/ShenZhen`、XAddr `http://192.168.31.22:2020/onvif/device_service`。

### RTSP SDP（Digest 认证后实测）

- `/stream1` 主码流：`H265/90000`（track1）+ `PCMA/8000`（track2）+ `application/TP-LINK`（track3），`b=AS:4096`。
- `/stream2` 子码流：`H264/90000`（profile-level-id=64001E, packetization-mode=1）+ `PCMA/8000`（track2）+ 私有 track3。
- 结论：**画面用 stream2（H264，手机端硬解最省电）**；音频为 G.711 A-law 8kHz 单声道。

### 实测结果（本机脚本，TCP 交织 RTP）

| 能力 | 结论 | 实测证据 |
|---|---|---|
| 摄像头画面 | **PASS** | `stream2` TCP 交织拉流 6s：视频包 328 个 / 320,551 字节，NAL 类型 `{7:SPS 3, 8:PPS 3, 28:FU-A 321, 1:非IDR 1}`，码流正常无断流 |
| 麦克风拾音 | **PASS（可用但偏安静）** | 同一次拉流：音频包 93 个 / 47,616 字节 → 5.95s PCMA 解码为 16bit PCM，RMS≈10、峰值 136（房间安静时电平很低，接入时需软件增益/AGC） |
| 扬声器播报 | **PASS（用户听觉确认）** | `MULTITRANS rtsp://IP:554/multitrans` 未认证返回 401 + Digest 挑战，认证后 `200 OK` 并返回 `Session`；随后发 JSON `{"type":"request","seq":1,"params":{"method":"do","talk":{"mode":"half_duplex","channel":1}}}` 返回 `error_code:0`；再以 RTSP 交织帧 `0x24 + chid(0x00) + len + G.711 μ-law` 推流，**用户确认摄像头喇叭出声** |

### 接入要点（已验证可复用的技术事实）

1. 取流：`rtsp://admin:<pass>@192.168.31.22:554/stream2`（H264+PCMA），TCP 交织模式可穿透 NAT；纯 Python 实现 Digest 即可拉流，不依赖 ffmpeg。
2. 对讲：私有 `MULTITRANS` 扩展，流程 = Digest 认证 → 200 返回 Session → JSON talk 命令（`half_duplex`/`full_duplex`，`channel`）→ 交织帧推 G.711 μ-law；**不需要** ONVIF 双向音频 Profile。
3. 半双工限制：talk 会话期间摄像头麦克风被静音，无法回采自身喇叭声音；且 talk 会话会抢占 RTSP 会话（实测并发拉流时音频包为 0），接入时必须做「说/听」互斥调度。
4. 编码：喇叭路径用 μ-law，麦克风路径用 A-law，两端需分别转换；建议手机端统一转 PCM16 后按需编码。
5. 本机（Windows 开发机）无 ffmpeg/ffprobe/opencv/PyAV，脚本均为纯 Python 实现。

### 下一步（待用户确认后开工）

1. 设计 DeskPet 接入方案：手机直连 RTSP vs `xiaoqi-core` 服务器中转；触发方式（人多/有声音/定时）；半双工互斥调度；AGC 增益；带宽与功耗预算。
2. 明确隐私边界：摄像头类别数据默认本地处理，不上传云端；对讲音频不入库。
3. 先做只读「看+听」最小闭环，再开「说」。

### 附：NAS/服务器 H265 解码能力实测（2026-12-22）

样本：ffmpeg 生成 `1280x720@30 3s` 与 `2560x1440@25 3s` H265（libx265），测试后已清理远端样本。

| 机器 | 硬件 | H265 软解（2K 3s） | 硬件解码 | 结论 |
|---|---|---|---|---|
| `ander@xubuntu` | i5-6200U / HD Graphics 520 / AMD R5 M315 | 1609ms（≈1.9x 实时） | **VAAPI 可用**：2K 489ms（≈6x 实时），720p 230ms；QSV 失败（MFX session -9，驱动配置问题） | 可解 H265，建议 VAAPI 硬解；软解 2K 勉强实时 |
| `ander@fnos` | Intel N100 / UHD Graphics（Alder Lake-N） | 317ms（≈9.5x 实时），720p 153ms（≈19.6x） | **已授予 video/render 组权限**：VAAPI 2K 117ms（≈25.6x）、720p 66ms（≈45x）；QSV 2K 166ms（≈18x）、720p 67ms；vainfo 支持 HEVC Main/Main10 VLD | **硬解可用且最优**（约软解 2.7 倍，CPU 占用大幅降低） |

四台设备（PC / fnos / xubuntu / vivo）完整硬件能力表与 fnos 图像识别能力评估见 `docs/HARDWARE_INVENTORY.md`（2026-12-23）。

- 2026-12-23 追加 vivo 真机 H265 硬解实测：Debug 版新增 `decodebench <文件名>` 命令（MediaExtractor + MediaCodec，仅 Debug 源码），arm64 包重新编译安装；`c2.qti.hevc.decoder`（hardware=true）2K 3s=361ms（≈8.3x）、720p 3s=207ms（≈14.5x），首帧 41~45ms；测试样本已从手机删除。


## 2026-12-22 Phase 4.7～4.10（智能记忆升级 / 人格成长 / 主动关怀 / 异步查询 / 分架构打包）

参考开源设计思想（只吸收算法与机制，不移植代码、不引入大型依赖）：
- OpenClaw：人格/用户画像分离、事件触发型记忆；
- Letta：分层记忆（短期状态 vs 长期事实）+ 后台记忆整理；
- Mem0：自动抽取 → 去重合并 → 关联检索；
- Alice Engine：动态情绪维度 + 指数衰减 + 交互驱动的性格缓慢成长；
- 念起：候选话题 → 重要性/相关性/新颖度/打扰成本打分 → 冷却与免打扰；
- Qwen Audio Agent：前台语音与后台任务并行；
- Home Assistant：主动询问 → 等待确认 → 再执行动作。

### 交付内容

| 能力 | 实现 | 状态 |
|---|---|---|
| 人格与情绪连续性（P4.7） | `core/persona/PersonaEngine`：愉悦/活跃/好奇/关切四维（0..1），事件推高、按半衰期指数衰减回基线；熟悉度/交互次数长期成长；回答长度、幽默、追问习惯随反馈调整；`promptSuffix()` 注入语气与称呼（实测 186 字符）；待机每 25s 低强度刷新表情基线 | WSA PASS；真机表情延续性需肉眼确认 |
| 人格状态持久化/重置 | SharedPreferences JSON，重启/换模型保持连续；设置页开关 + 记忆页显示四项指标与「重置人格成长与情绪」 | WSA PASS |
| 智能长期记忆（P4.7） | 规则抽取扩为：人物关系、物品位置、项目进展、临时状态（2h 过期）、习惯、计划、经历；会话结束异步用 `qwen-flash` 整理（每会话一次、10 分钟限频、≥4 条用户消息才跑、敏感信息与墓碑词过滤、最多 8 条）；同类事实自动合并（同物品只留一条位置）；关联检索 = 关键词命中 + 共享关键词一跳；`ContextBuilder` 注入「用户当前状态 / 长期记忆 / 还在进行的事」 | WSA PASS；真实整理调用未在回归中执行（付费） |
| 记忆管理界面 | 记忆页新增「整理记忆」手动触发；人格四维与主动关怀状态展示；原有查看/编辑/删除保留 | WSA PASS |
| 主动关怀（P4.8） | `core/proactive/ProactiveManager`：候选 = 异步结果 / 临近提醒 / 天气 / 没聊完的话题 / 时段问候 / 深夜关心；打分 = 0.35×重要性 + 0.30×相关性 + 0.20×新颖度 + 0.15×(1−打扰成本)；三级表达（安静 / 仅表情 / 语音）；免打扰时段、最小间隔（默认 45 分钟）、每日上限（默认 6）、用户刚说话/会话中/闹钟响铃/连续未回应时静默；同一候选当天不重复 | WSA PASS；语音播报依赖系统 TTS（WSA 无 TTS 引擎，自动退化为表情互动，不记账不写记忆） |
| 条件提醒 | 工具 `create_conditional_reminder(trigger, message)`：本地关键词命中即提醒（如「出门」→ 拿快递），命中后一次性失效 | WSA PASS |
| 主动提问与简短确认 | 主动语音提出可执行建议时保存 pending offer；用户回「好啊/可以」→ 本地直接创建提醒并注入结果说明，模型只做简短确认；「不用了/算了」→ 取消并降低追问倾向 | WSA 逻辑 PASS；真机 TTS 待验收 |
| 异步任务与搜索加速（P4.9） | `core/tasks/AsyncTaskCenter`：2 线程后台池，工具毫秒级返回「正在查询」，完成后会话内注入 / 空闲语音播报 / 留队列下次投递；相同请求去重、可取消、结果回写 TTL 缓存；统计 `first_feedback_ms`（ack）与 `answer_ms`（真正答案） | WSA PASS（真实查询 6808ms 后台完成，ack 即时） |
| 普通对话零额外串行调用 | 人格、记忆抽取、主动决策全部本地规则；唯一新增模型调用是会话结束后的异步整理，且限频 | 已核查 |
| 分架构打包（P4.10） | `-Pabi=arm64-v8a / x86_64`；`build.py --target vivo|wsa` 自动选 ABI；`deploy.py` 按 ABI 选包；通用包仅在 `-Pabi=universal`（默认）时产出 | vivo arm64 49.0MB、WSA x86_64 53.9MB 均安装成功 |

### 实测数据

| 项目 | 结果 |
|---|---|
| 联网搜索首字反馈（异步 ack） | 工具立即返回，`first_feedback_ms=0`（毫秒级，不再阻塞对话） |
| 真实联网查询耗时（手机端 qwen-plus） | 5748ms 模型 + 检索、端到端 6808ms（后台完成，用户可继续聊） |
| 三方案对比（PC 同网络，同一问题） | qwen-plus+turbo 2168ms / 5425+46 tokens；qwen-flash+turbo **1080ms** / 5426+31；qwen-plus+standard 1607ms / 1687+39；qwen-turbo 该端点 404 不可用 |
| 默认模型调整 | 联网查询默认改为 `qwen-flash`（约为 plus 一半耗时、更低单价），设置页可切回 plus |
| 单次联网查询估算费用 | flash ≈0.0009 元；plus ≈0.0044 元；均已含搜索上下文 token |
| 人格提示词增量 | 186 字符/轮会话（一次性注入，非每轮） |
| 回归 | WSA 26/26 PASS（`artifacts/phase4_7/regression_20261222_165851.json`），全程零付费（未触发真实搜索/未跑整理模型） |
| vivo 真机关键项 | arm64-v8a 安装成功、1.3/4；`selftest` 全项通过（legacy_sessions=90 / legacy_messages=575，升级后数据保留）；persona 事件/提示词/待机 tick 正常；人物关系、物品位置、临时状态、关联检索正常；条件提醒创建与命中正常；**系统 TTS 主动播报成功**（首次调用时引擎尚在初始化，自动重试后 `PROACTIVE_SPEAK_DONE`，约 2.8s 播完；WSA 无 TTS 自动退化为表情互动）；异步查询后台完成（`ASYNC_DONE`，敏感查询本地拒绝，零费用）。证据：`artifacts/phase4_7/vivo_sanity_latest.json`、`vivo_checks.json` |

> vivo 上逐个调试命令读取 logcat 约 5~8 秒/次，完整 26 项自动回归在真机上约需 8~10 分钟；回归脚本已改为先 `logcat -c` 再执行，避免全量缓冲拖慢。

### 遗留 / 未验证

1. vivo 系统 TTS 已确认可用（首次初始化失败后自动重试成功）；WSA 无 TTS 引擎，主动语音会自动退化为表情互动，属环境限制。
2. 主动关怀的体温式长期效果（是否打扰过度）需日常使用 1～2 天调整 `proactiveDailyMax / 最小间隔`。
3. 会话结束后的记忆整理真实调用未跑（付费项，建议用户手动点「整理记忆」一次核对费用）。
4. 主动提议 + 语音回复的完整链路（TTS 播报 → 用户口述「好啊」→ 本地创建提醒）逻辑已通，真人口述验收待做。
5. 全双工/AEC 仍暂缓。

## 2026-12-22 Phase 4.11 语音交互、智能记忆及综合体验优化（v1.4 / code 5）

### 语音打断（P0）

根因（代码证据）：原默认 `baseline` 配置 `forceHalfDuplex=true`，播放期间 `AudioEngine` 采集循环不上行，云端 VAD 永远收不到用户声音；打断后未丢弃迟到音频，`onResponseDone` 仍把被打断回答当正常轮次进入 FOLLOW_UP；`silence_duration_ms=600` 偏短易抢答。

实现：
- 新增 `natural` 自然打断（默认，旧 `baseline` 配置一次性迁移）：`halfDuplex=false`，播放期间持续采集上行；`AudioEngine` 本地双讲检测（回声基线自适应、250ms 稳定期、确认 100ms、阈值 0.12 满量程、回声门限 max(echo×1.7, echo+900)、冷却 900ms）→ `VoiceSession.performBarge("local")`；同时保留服务端 VAD 触发（`source=server`）。
- `performBarge`：`audio.suppressOutput()`（pause/flush/clear、outputMuted、epoch++，日志 `PLAYBACK_INTERRUPTED stop_ms=.. epoch=..`）+ `cancelResponse()` + `interruptedResponse=true` + 回到 LISTENING；迟到音频帧在 `AudioEngine.play()` 被丢弃并计入 `stale_dropped`；被打断回答不计数、不进 FOLLOW_UP。
- “停一下/等一下/别说了”指令：`isStopCommand()` 在播放/回答中只停当前播放并取消当前回答（`muteNextResponseOnce`），不结束会话；非播放时保留原结束语逻辑。
- 回退：`interrupt mode stable` / 设置页「稳定模式」强制半双工 + 关闭本地打断，保留原基线配置。
- 防抢答：`vadSilenceMs` 默认 800（可调 400..2000）；本地打断阈值/确认时长/回声系数可在设置页或调试命令调整。

验证（`tools/phase411_regression.py`，F1–F11）：WSA 56/56 PASS（`artifacts/phase4_11/regression_wsa_20261223_011053.json`）；vivo 最新构建 56/56 PASS（`artifacts/phase4_11/regression_vivo_20261223_011558.json`）。实测：`ECHO mode=natural halfDuplex=false aec=false ns=false localBargeIn=true`；`PLAYBACK_INTERRUPTED stop_ms=4~135`、`stale_dropped` 递增、`TURN_BARGE source=local`、`RESPONSE_INTERRUPTED_DONE state=LISTENING`；`barge_stop` vivo n=78 avg 6ms / p95 10ms / max 12ms（Mock 调试触发）；停一下 `STOP_COMMAND_MUTE_RESPONSE` 通过；稳定模式 `ECHO mode=stable halfDuplex=true` 通过。**真人语音打断效果、真实回声场景停播延迟、AEC/NS/AGC 方案 B/C/E 对比未做（需真人配合，NOT TESTED）**。

### 智能长期记忆（P0）

- 整理：`MemoryConsolidator` 按 `consolidated_until_ts` 跨会话/重启累计未整理用户消息，≥4 条才调 `qwen-flash`，成功才推进进度、失败不推进；不逐句调模型；保留规则即时抽取与墓碑防复活；`mem testadd` 验证跨会话累积；`consolidated_until_ts` 重启保留（H2 PASS）。
- 检索：`MemoryManager.searchSmart()` = 本地同义词/口语扩展 + 二元组 + 类型加权 → 弱命中且显式检索时用 `qwen-flash` 对候选重排（5 分钟缓存，usage 记 `semantic:<model>`）；ContextBuilder 只走本地检索，不逐句调用模型、不上传全部历史、不引入向量库。
- 审计：`recordChange` + 记忆页「最近记忆变更」显示新增/修改/恢复/遗忘/覆盖。
- 修复：墓碑词改为“强词匹配”（≥3 字或非通用词、过滤跨词边界碎片与通用词），避免遗忘“充电器位置”后因共有“放在/抽屉/喜欢”等误拦无关新记忆；`MemoryConsolidator` 拒绝日志 `MEM_FACT_REJECT reason=..`；`recentChanges` 限制返回条数避免调试日志超长。

实测（WSA，真实付费）：4 条用户消息 → `qwen-flash` 整理 `facts=4`，新内容创建成功、重复内容判重不重复保存；token 约 261/67~270/113；耗时 3.0~6.0s（含网络）；二次整理 `no_pending` 不重复；遗忘后规则再抽取 `blocked_tombstone`、整理再抽取 `kept=0`、检索无命中（不复活）。语义检索测试集 10 条：recall@3 legacy 0.8 / local 1.0 / semantic 1.0；top1 legacy 0.8 / local 1.0 / semantic 1.0；本地检索 2~46ms，语义重排 0.9~2.3s（6~8 次调用，约 822 tokens/次）。证据：`artifacts/phase4_11/paid_checks_*.json`、`consolidate_verify_wsa_*.json`。

### 人格、情绪与主动关怀（P0）

- `PersonaEngine` 新增即时事件：`USER_SPEAK_START/USER_HAPPY/USER_TIRED/USER_CONFUSED/TASK_DONE`；`VoiceSession.reactToUserEvent` 映射即时表情（表扬→害羞、玩笑→俏皮、开心→高兴、疲惫/难过/抱怨→关切、疑惑→好奇）；工具成功/失败驱动 `TASK_DONE`/`TOOL_FAIL`。每 25s 低强度刷新保留。
- 主动关怀 A/B/C 分类：`isUserInitiated(kind)=ASYNC_RESULT||TASK_DUE` 不占 C 类额度/冷却/免打扰；C 类按最近 14 次回应动态调整意愿（0.6~1.3）、最小间隔与每日上限；10 分钟无回应记 ignored；提议 TTL 10 分钟，支持接受/拒绝/延后/已存在/话题切换/过期；`shouldTrigger` 过滤否定/假设/历史引用/转述/疑问句（D4.1–D4.5、D5/D6、D8–D11 全部 PASS）。
- 验证：B1–B6 情绪事件/提示词/待机基线/成长字段/事件分类 PASS；H1 重启后熟悉度与情绪保留 PASS；WSA/vivo 回归全过。**切换不同实时模型后人格称呼一致性、真人肉眼表情连贯性未验证（NOT TESTED）**。

### 异步任务与联网查询（P1）

- 保留 2 线程池、取消（`ASYNC_DISCARD_CANCELLED`/`ASYNC_CANCELLED_DONE` 丢弃迟到结果且不统计）、去重、不抢话（`userSpeaking` 时不投递）、结果不计 C 类额度；回归 E1–E4 PASS。
- 真实搜索（WSA）：`2026年元旦放假安排` 2832ms / 5 来源；`上海今天黄金价格` 3285ms / 5 来源；PC 同请求对比：qwen-flash 1611ms/7 源、3598ms/9 源；qwen-plus 5069ms/10 源、5219ms/9 源；两者均带引用，flash 更快更省；准确度观察：flash 元旦“1月1日至3日放假调休”与官方安排一致，plus 称“仅1天不调休”存疑（来源中 flash 含低质站点、plus 权威站点更多）。实时语音模型原生搜索+工具调用组合未实测（当前方案为实时语音+独立文本搜索模型，NOT TESTED）。

### 真实延迟与费用统计（P1）

- 新增 `LatencyRegistry`（SharedPreferences `deskpet_metrics`，每 key ≤80 样本）：`turn_first_audio / turn_play_start / turn_done / barge_stop / time_query / weather_cold / weather_cache / search_ack / search_answer / mem_local / mem_semantic / mem_consolidate`。`onPlayStart` 由 AudioEngine 真实首帧写入时刻触发，修正 `first_feedback_ms=0` 只代表工具返回的问题。
- vivo 当前统计（含大量 Mock/调试样本，非真人）：`turn_first_audio` n=80 avg 687ms p50 782 p95 799 max 799（Mock 固定模拟延迟）；`turn_play_start` n=80 avg 844 p50 878 p95 889 max 892；`barge_stop` n=78 avg 6ms p95 10ms max 12ms；`mem_local` n=80 avg 12ms p50 4 p95 30 max 45；`time_query/weather_cold/weather_cache/search_ack/mem_semantic/mem_consolidate` n=0（回归未覆盖）。WSA 真实付费测试：整理 3.0~6.0s、语义重排 0.9~2.3s、真实搜索 2.8~3.3s。**真人普通聊天/打断/时间/天气/搜索语音反馈的真实延迟样本不足（NOT TESTED，需真人验收采集）**。
- 用量核查：vivo `usage_records` 已记录 `consolidate:qwen-flash`（5 次 1756 tokens）、`qwen-audio-3.1-realtime-flash`（35 次 120759）、`qwen3.8-omni-flash-realtime`（253 次 593663）、`search:qwen-flash`（1 次 5757）；语义检索记 `semantic:<model>`；**音频 Token 未单列、联网搜索工具费未单列**（仅 token 记录），费用均为估算（ESTIMATE），真实账单以阿里云控制台为准。本轮 WSA 真实付费测试估算合计约 0.01~0.02 元（整理 6 次 + 语义重排 8 次 + 真实搜索 6 次），未做付费压测。

### 闹钟与长期运行可靠性（P1）

- 修复：`LocalTaskManager.schedule` 改用 `setAlarmClock`（用户可见闹钟级调度，降低 OEM 后台冻结影响）；`MainActivity.onPause` 切后台前 `rescheduleAll()` 重申待触发提醒。
- vivo 实测（`tools/phase411_alarm_checks.py`，`artifacts/phase4_11/alarm_checks_vivo_*.json`）：后台触发 PASS、进程被杀后触发 PASS、断网（关 WiFi/数据后恢复）PASS、周期任务自动排下一次 PASS、主动 TTS PASS。**锁屏闹钟 PARTIAL**：一次通过；多次实测发现创建后立即熄屏时 OriginOS 会把闹钟广播延迟到亮屏/回前台才触发（日志 `TASK_FIRED` 与亮屏同时发生），创建后停留约 2.5s 再切后台/熄屏更稳定；建议在 vivo「电池→后台耗电管理/自启动」允许 DeskPet 后台运行。**手机重启后任务恢复未测（需提前通知用户，NOT TESTED）**；长会话 60s 刷新、跨天日期更新、麦克风/WebSocket 异常恢复、长时资源增长未单独长测（PARTIAL/NOT TESTED）。当前 vivo 资源：PSS 267MB / RSS 430MB / 线程 66（单次采样，未做长时间对比）。

### 回归与产物

- WSA 最新构建 56/56 PASS（`artifacts/phase4_11/regression_wsa_20261223_011053.json`）；vivo 最新构建 56/56 PASS（`artifacts/phase4_11/regression_vivo_20261223_011558.json`，含原 26 项，持续 logcat 采集，全程约 3~4 分钟）。真机回归脚本对只读/幂等调试命令增加超时重发，避免 vivo 日志延迟造成误报。
- APK：vivo arm64-v8a `app-arm64-v8a-debug.apk` 50,325.9 KB（约 49.1MB）；WSA x86_64 `app-x86_64-debug.apk` 55,008 KB（约 53.7MB）；未生成通用包；无新增第三方依赖（新增代码均在既有 Kotlin/OkHttp/SQLite 内）。
- 调试新增命令：`interrupt stats|mode|threshold|confirm|echo`、`latency`、`voice barge|bargedelay|stopcmd|mockbarge|mockstopcmd`、`mem searchlegacy|searchlocal|search2|recent|testadd|consolidate pending|reset|semantic on/off`、`proactive shouldtrigger|offerclear|setoffer`、`persona classify`。
- 新增脚本：`tools/phase411_regression.py`、`tools/phase411_paid_checks.py`、`tools/phase411_consolidate_verify.py`、`tools/phase411_search_bench.py`、`tools/phase411_alarm_checks.py`、`tools/phase411_collect_stats.py`、`tools/phase411_cancel_task.py`。
- 遗留：真人语音打断/回声对比、锁屏闹钟稳定性（需系统白名单）、重启恢复、真实延迟长样本、音频 Token/搜索工具费单列。

## 2026-12-22 口语唤醒词与关闭词丰富（v1.2 调整）

### 改动内容

- 唤醒词：`WakeWordEngine.DEFAULT_KEYWORDS_PINYIN` 扩展为 41 条口语词（`DESKTOP_KEYWORDS_PINYIN` 复用），覆盖：朵朵（`#0.58` 单关键词阈值）、朵朵变调、小朵、你好朵朵、你好呀朵朵、嗨/嘿/喂朵朵、喂你好朵朵、哈喽/哈啰/哈罗/嗨喽朵朵（英文 hello 音译）、早上好/下午好/晚上好朵朵及倒序、朵朵在吗/在不在/在干嘛/在哪儿、朵朵听得到吗/你能听到吗、朵朵醒醒/起床/起床啦/过来/快醒醒/快出来/帮我/听我说/理理我/陪我/抱抱/叫我/宝贝/你好/你好呀、亲爱的朵朵。「朵朵朵朵/小朵朵/朵朵乖」由基础词句中匹配覆盖，不再单列（避免近音误触发与 arm64 活跃路径干扰）。
- 引擎配置：`maxActivePaths=64`；`assets/kws/keywords.txt` 改为单条长词占位（`朵朵你好呀`），原因：sherpa-onnx 要求 `keywordsFile` 非空且 `createStream(keywords)` 会追加到文件词表，全量文件会导致词表重复叠加。
- 关闭/结束词：`VoiceSession.isEndPhrase` 重构为“归一化（去标点/称呼/句末语气词）+ 短词整句精确 + 长短语句中包含”两层；新增告别、退下/休息、安静/别说话、忙/不打扰、英文告别等口语说法，避免「帮我停一下闹钟/好了帮我查天气/可以了吗/明天见客户」等误结束。
- UI/文档：`MainActivity`、`SettingsActivity` 唤醒说明与词表提示更新；`docs/WAKE_WORD.md` 更新；调试新增 `wake words`、`wake kwsraw`（Base64 关键词调参）；无新增依赖，APK 体积不变（104.2 MiB）。

### 验证证据

| 项 | WSA（emulator-5558） | vivo（10AD141NKB0011G） |
|---|---|---|
| 词表加载 | `wake words count=41 desktop_same=true`，`wake_loaded=true` | `wake words count=41`，`wake_loaded=true` |
| 唤醒正例（TTS WAV） | 41 条显式词 + 朵朵朵朵/小朵朵/朵朵乖 + 6 条自然句 + 5 条上下文 + 英文 hello+朵朵（无间隔/100ms）全部命中 | 关键用例：英文 hello+朵朵→小朵、Hello朵朵→朵朵、小朵朵→小朵、哈喽朵朵→哈罗朵朵、朵朵在吗→朵朵、朵朵今天天气怎么样→朵朵，全部命中 |
| 唤醒负例（TTS WAV） | 14 条中 13 条拒绝（多多关照/云朵很多/一朵花/躲起来/夺目/许多东西/很多很多/花朵/躲躲藏藏/这件事很多/云朵/今天天气怎么样/法国/女儿/你好小七/小爱同学/早安/hello 单独）；仅「多多益善」误命中「朵朵」 | 多多关照/云朵很多/今天天气怎么样/hello 单独均拒绝；「多多益善」仍误命中 |
| 结束语 | 120 正例 + 34 反例全过 | 54 正例 + 27 反例全过 |
| 推理耗时 | `KWS_FILE elapsed_ms` 约 80–180ms/条（音频 1.4–2.1s） | 未取 logcat（vivo 日志受限），功能通过 |
| 标准冒烟 `run_tests.py --smoke --target wsa` | FAIL（预存脚本问题：仍按旧“双击空白”断言 `DOUBLE_TAP`，当前 `EyeView` 已改为单击空白触发且 `lastTapAt` 未赋值，双击分支不可达；非本次改动引入）。Mock 链路已单独验证：`voice mock` → `FOLLOW_UP`、`turns=2` → `voice stop` 恢复 `LOCAL_LISTENING` PASS | 未运行（沿用 WSA 标准入口） |
| 真人远场口述唤醒 | NOT TESTED | NOT TESTED（TTS 音源验证通过，需用户真机口述确认） |

### 已知限制

1. 当前 KWS 模型为中文 WenetSpeech，英文 hello 通过中文音译路径与「朵朵」句中匹配覆盖，不直接支持任意英文唤醒词；后续可评估 `sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20`。
2. 近音词「多多益善」仍可能误触发「朵朵」（桌面常驻模式存在极低概率误唤醒）；已将「多多关照/云朵很多/一朵花/躲起来」等常见近音词通过 `#0.58` 阈值拒绝，后续可继续评估二次确认或更高阈值。
3. 未修改 `xiaoqi-core` 服务器工程；未清空 vivo 用户数据；本次未新增付费 API 调用。

## 2026-12-22 Phase 4.6 手机独立运行版（核心实用功能）

### 交付版本与体积

- `versionCode 3 / versionName 1.2`，`app/build/outputs/apk/debug/app-debug.apk`（通用包 104.2 MiB）。
- 分架构包（`-PabiSplit=true` 评估产物，位于 `dist/phase4_6/`）：`DeskPet-1.2-arm64-v8a.apk` 48.74 MB、`DeskPet-1.2-x86_64.apk` 53.60 MB、`DeskPet-1.2-universal.apk` 104.20 MB。
- 本阶段未新增任何 Gradle 依赖 / SDK / 数据库 / so；APK 主体为 4 个 ABI 的 onnxruntime（21.2–24.4 MB/架构）、face_detector（5.1–9.2 MB）、sherpa-onnx（6.6–7.2 MB）、KWS 模型（4.56 MB）与 dex（11.93 MB）。分包后 vivo 专用包约减半。
- 已部署：vivo（10AD141NKB0011G）与 WSA（emulator-5558）均为 1.2 最终构建；vivo 原有设置与数据保留（数据库 v2→v3 幂等加列迁移成功）。

### 本地独立架构（不依赖服务器/电脑/ADB）

- `core/assistant/`：`TimeProvider`（纯 Kotlin 时间/日期/相对时间/春节等）、`LocationProvider`（原生 LocationManager + Geocoder，仅大致位置权限，只输出城市/区县）、`WeatherProvider`（Open-Meteo 真实数据 + 本地常用城市坐标兜底 + 15 分钟缓存）、`InformationProvider`（现有百炼 Key + `qwen-plus` + `enable_search`，有来源才返回，敏感词拒绝）。
- `core/tasks/LocalTaskManager`：SQLite tasks/reminders（DB v3 新增 `task_type`）+ AlarmManager 精确调度；支持闹钟/倒计时/提醒/周期（daily/weekdays/weekends/weekly/monthly/interval）、查询/修改/取消/贪睡/停止、触发去重、周期下一轮、重启/时间变化重排。
- `core/tools/ToolRegistry` + `ToolExecutor`：15 个本地工具 Schema 与执行端（get_datetime、calculate_date、get_location、get_weather、search_information、create_task、list_tasks、update_task、cancel_task、snooze_task、stop_alarm、save_memory、search_memory、update_memory、forget_memory），保留 set_emotion/play_action。**已移除对 serverConfigured/Connected/Paired 的依赖**，启动/前台不再自动连接服务器（保留 ServerClient 协议、Outbox 与旧备用计划逻辑）。
- `voice/ModelRouter` + `VoiceModels`：auto 优先按本机 90 天用量估算选择仍有免费额度的模型并轮换，耗尽时按单价选低成本付费模型，保留手动指定；`VoiceSettings.toolsEnabled` 默认 true 并一次性迁移。百炼无公开可靠剩余额度接口，本机仅做估算，不冒充真实余额。
- `core/memory/`：打通 ChatStore 与 `repos.messages`（消息 uuid 作为来源引用）；偏好纠正（同领域新偏好替换旧偏好并软删除/墓碑）、遗忘/删除一致、墓碑阻止历史/摘要/批处理复活、`search_memory` 语义补充（喜欢/偏好类查询纳入偏好记忆）、摘要生成本地过滤墓碑内容。
- 权限：Manifest 新增 `ACCESS_COARSE_LOCATION`、`POST_NOTIFICATIONS`、`RECEIVE_BOOT_COMPLETED`、`SCHEDULE_EXACT_ALARM`、`USE_FULL_SCREEN_INTENT`；`AlarmReceiver` 支持本地任务去重/周期调度/通知与拉起；新增 `BootReceiver`。

### 功能验收状态

| 功能 | 执行位置 | 开发状态 | 自动测试 | 真机测试 | 实测耗时 |
|---|---|---|---|---|---|
| 时间/日期/星期/时区/计算/倒计时 | 手机本地 | PASS | PASS（WSA 工具） | PASS（vivo 工具 + 真实语音 get_datetime） | vivo 0.09ms；WSA 8.45ms |
| 长会话 60s 时间上下文刷新 | 手机本地+云端 | PARTIAL | NOT TESTED | NOT TESTED | - |
| 位置感知（大致位置→城市/区县/缓存/默认城市） | 手机本地 | PASS | PASS（WSA 降级） | PASS（vivo 网络定位 上海市/浦东新区，Geocoder 可用） | vivo 刷新 1.1s；缓存命中 <1ms |
| 天气查询（Open-Meteo 真实数据/带伞/穿衣/追问） | 手机本地+公网 | PASS | PASS（WSA 真实接口+缓存） | PASS（vivo 真实接口 + 语音“明天需要带伞吗”正确引用工具数据） | 首次 ~2.0s；缓存 1.97ms |
| 实时信息查询（公开信息/来源/拒绝敏感） | 手机本地+百炼文本 | PASS | PASS（WSA 真实 qwen-plus 4 次，来源/缓存/敏感拒绝） | NOT TESTED（未在 vivo 发起付费搜索） | 7.5–10.2s/次 |
| 模型原生联网搜索 + 工具同时启用 | 云端 | PARTIAL | NOT TESTED | NOT TESTED | 已记录 response.done 搜索字段，本阶段未开启原生搜索，优先 Function Calling + 本地 search_information |
| 本地 Function Calling 完整链路 | 手机本地执行 + 云端理解 | PASS | PASS（15 工具绑定；WSA/vivo 真实语音工具调用） | PASS（vivo 语音 get_datetime/get_weather） | 工具执行 7ms（时间）~3.3s（记忆写） |
| 闹钟/倒计时/提醒/周期/查询/修改/取消/贪睡/停止 | 手机本地 | PASS | PASS（WSA 全部操作 + 周期下次 + 去重 + 贪睡） | PASS（vivo 10s 定时精确触发 tts_ready=true/tone_active=true/停止成功） | vivo 创建 8.1ms / 取消 3.3ms |
| 断网触发本地闹钟 | 手机本地 | PASS | PASS（WSA 关闭 wifi/data 后定时触发并停止） | NOT TESTED | - |
| 重启/时间变化恢复调度 | 手机本地 | PARTIAL | PASS（`rescheduleAll` 调试命令 rescheduled=1） | NOT TESTED（未真实重启 vivo） | - |
| 长期记忆保存/检索/纠正/遗忘/去重/跨会话 | 手机本地 | PASS | PASS（WSA 工具 + 真实语音四会话：记住→新会话回忆→忘掉→新会话不再恢复） | NOT TESTED（保留 vivo 真实数据，未写入测试记忆） | vivo 检索 0.21ms；WSA 搜索 15ms |
| 动态模型选择与费用策略 | 手机本地决策 + 云端调用 | PASS | PASS（auto 在 audio-3.1-flash 与 omni-3.8-flash 间轮换，真实会话验证） | PASS（两模型均完成真实工具调用） | - |
| 响应速度（本地目标） | 手机本地 | PASS | PASS（vivo `perf` 实测：时间 0.09ms / 记忆 0.21ms / 任务 8.1ms / 天气缓存 1.97ms） | PASS | 见左 |
| APK 分架构评估 | 构建 | PASS | PASS（arm64 48.74MB / x86_64 53.60MB / 通用 104.20MB） | PASS（vivo/WSA 均已安装通用最终包） | - |

### 真实用量与费用估算（本机记录，非账户余额）

- 本阶段真实 Realtime 调用：WSA `qwen-audio-3.1-realtime-flash` 34,331 tokens / `qwen3.8-omni-flash-realtime` 61,519 tokens；vivo `qwen-audio-3.1-realtime-flash` 9,027 tokens（历史累计 omni 383,016 tokens）。均在各自 100 万免费额度估算内，**估算付费 0 元**。
- 信息查询 `search:qwen-plus` 4 次，共 25,555 tokens（入 24,506 / 出 1,049），按 qwen-plus 单价估算约 **¥0.0217**。
- 未做任何付费压测；Mock 回归不计费。余额/额度以百炼控制台为准。

### 已知问题与后续

1. 信息查询单次延迟 7.5–10.2s（联网检索本身耗时）；后续可评估更低延迟模型/策略或模型原生搜索（需实测 session 字段与工具共存）。
2. 位置缓存过期后重新定位约 1.1s；已限制仅按需定位，不在每轮聊天前定位。
3. 真机未实测：设备重启后闹钟恢复、真实长时间会话 60s 时间刷新、vivo 上真实搜索、vivo 记忆写入（为避免污染用户数据，记忆全链路在 WSA 测试）。
4. vivo 日常安装需系统授权：大致位置、通知、闹钟和提醒（精确闹钟）、后台高耗电允许；本阶段已通过 adb 授权并验证。
5. `xiaoqi-core` 服务器工程未修改、未部署新服务、未配对；仅保留代码与协议。

## 2026-12-22 开发进度审计（只读检查 + 验证，无大规模改动）

### 实际状态核查（源码 + Git + 设备 + 远端服务 + 测试）

- 独立服务器工程 `xiaoqi-core/` 存在；本机 `pytest -q` → **36 passed in 10.61s**（复跑）。
- xubuntu 远端：systemd user `xiaoqi-core.service` **active**（linger=yes），`127.0.0.1:8787/healthz` 正常；uptime≈21.5h，ticks=385157，errors=0，fire_count=0；provider=`MockSearchProvider`，`qwen_configured=false`，`devices_online=0`；`.env` 仅监听 127.0.0.1，未填百炼 Key。
- vivo（10AD141NKB0011G）：versionCode 2 / versionName 1.1，lastUpdateTime=2026-12-22 07:42，为当前最新构建（HEAD 00450ce）。`voice state`：LOCAL_LISTENING、desktop_mode=true、desktop_require_name=true、model=qwen-audio-3.1-realtime-flash（configured=auto）、**tools_enabled=false**；`server status`：**configured=false / connected=false（未配置服务器）**、default_city 为空；`mem list` 为空。
- WSA（emulator-5558）：versionCode 2 / 1.1，lastUpdateTime=2026-12-21 22:15，**落后于最新构建**（缺改名朵朵与 KWS 音源修复）；已配对旧设备记录但 connected=false（本机服务器未运行），缓存 12 工具，tools_enabled=false。
- 本机 8787 未运行；本机 `xiaoqi-core/data/xiaoqi.db` 为开发测试数据。
- 工具层示例链路（临时脚本，FakeClock 2026-12-22 09:00，Mock 搜索，未付费）：get_datetime、calculate_date 倒计时 46 天、天气 today/tomorrow/umbrella（provider=mock）、新闻 search_information（mock，二次 cached=true）、create_task（提醒 +10min / 闹钟 12-23 07:00）、list_tasks、cancel_task、save_memory/search_memory、敏感信息拒绝 全部 ok；`/admin/usage` totals=0（Mock 不计费）。
- 审计期间未发起任何付费模型调用；未重装 vivo APK；未重启/修改远端服务；仅通过只读调试命令读取状态（过程中打开过设置页，已切回 MainActivity，状态恢复 LOCAL_LISTENING）。

### 关键结论

1. **端到端语音工具链当前未打通**：vivo 未配对服务器且 tools_enabled=false → 语音无法调用时间/天气/闹钟/记忆/搜索工具，模型只能凭自身知识回答；服务器侧工具本身可用（36 测试 + 工具层审计通过）。
2. **真实联网未启用**：远端无百炼 Key，天气/新闻/金价/汇率仅 Mock；真实 QwenSearchProvider 代码已实现但未验证。
3. **服务器网络不可达真机**：xubuntu 仅监听 127.0.0.1，vivo 无法局域网直连。
4. **语音打断不可用**：当前 aec=false / half_duplex，历史上 barge-in 仍 BLOCKED。
5. **时间/节假日短板**：系统提示词未注入当前时间、长会话无自动刷新；无节假日/调休数据源，"距离春节多少天"依赖模型自行给出日期。
6. **真机未验收项**：vivo 闹钟响铃/TTS/贪睡/锁屏后台备用计划、真实 Function Calling、真实搜索、Web 管理页浏览器验收均 NOT TESTED。

### 下一步建议顺序

1. 最小闭环接通：xubuntu 监听局域网（受控防火墙）+ vivo 配对 + 开启 toolsEnabled → 真实语音验证时间/闹钟/记忆工具链（付费调用需用户授权）。
2. 远端填百炼 Key，验证真实天气/搜索来源、耗时与费用。
3. vivo 真机验证闹钟响铃/TTS/贪睡/锁屏后台；必要时补前台 Service 与精确闹钟权限。
4. 补时间注入/节假日数据；再评估语音打断与 AEC。
5. 最后做小爱音箱 DeviceAdapter 接入。

## 当前阶段：Phase 4.1～4.5 小七家庭智能助手核心服务（已交付，待真机/真实云端集中验证）

### 交付内容

| 模块 | 状态 | 位置/说明 |
|---|---|---|
| 独立服务器工程 xiaoqi-core | PASS（本地 + xubuntu 部署） | `xiaoqi-core/`：Python 3.13 + FastAPI + Pydantic v2 + SQLite WAL + 自研 DB 驱动调度循环(0.2s tick) + WebSocket + systemd user service |
| 设备配对/认证/心跳/能力上报/在线状态 | PASS | 一次性 8 位配对码 → 独立 `device_id` + `device_token`（DB 只存 sha256，绝不复用百炼 Key）；REST Bearer + X-Device-Id；WS 同 header；跨家庭越权 403/404 |
| WebSocket 自动重连/消息去重/回执/断线状态同步 | PASS | 单设备发送、设备组广播、ack 幂等、重复投递保护、重连补发 pending notification + `state.sync` + `active_preplans` |
| 统一工具与时间感知（12 工具） | PASS（Mock 搜索） | get_datetime/calculate_date/create_task/update_task/cancel_task/list_tasks/snooze_task/stop_alarm/get_weather/search_information/search_memory/save_memory；Schema 紧凑；时间确定性计算；默认 Asia/Shanghai |
| 中心化任务与调度系统 | PASS | ALARM/TIMER/REMINDER/RECURRING；预留 CONDITION/EVENT/AUTOMATION；task/trigger/delivery/preplan 四层数据；幂等键；周期任务确认不取消后续；本地备用计划共享 trigger_id 去重；修改/取消清理旧备用计划并记录未送达 |
| 天气与公开信息查询 | PASS（Mock 链路；真实百炼搜索 NOT TESTED） | SearchProvider 抽象；QwenSearchProvider 按官方 DashScope 文本生成+enable_search/search_options 实现；TTL 天气600s/新闻300s/行情60s/稳定86400s；单飞合并、过期缓存降级、无来源拒绝编造、网页内容视为不可信数据；未授权付费调用 |
| 个人关键信息查询 | PASS（本地同步 + 服务器检索） | MemoryProvider 协议 + SqliteMemoryProvider（中文 bigram 检索、敏感信息拒绝、墓碑不复活、幂等同步）；个人问题不默认走公网搜索 |
| Android 桌宠接入 | PASS（WSA 编译/配对/连接/工具/闹钟/贪睡/任务页/设置页逻辑；真机 NOT TESTED） | 新增 server/ServerSettings、ServerClient、AlarmController、AlarmReceiver、TaskActivity；修改 MainActivity/SettingsActivity/ToolExecutor/QwenOmniProvider/VoiceSession/DebugReceiver/Manifest |
| Web 管理页面 | PASS（接口 + 静态页；浏览器手工验收 NOT TESTED） | `/admin`：token 登录；设备/能力/服务器状态/任务/触发/投递/工具耗时/用量/备用计划/广播/清缓存；5s 自动刷新 |
| 模拟设备客户端 | PASS | `xiaoqi-core/simulated_devices.py`：deskpet_01 / phone_01 / speaker_01 同时在线，自动配对/回执/确认/贪睡 |
| 自动化测试套件 | PASS 36 项 | `xiaoqi-core/tests/`：可控 FakeClock、3 模拟设备、Mock 搜索；覆盖 22 项验收场景中服务器可测项 |
| 文档 | PASS | PROGRESS/ARCHITECTURE/API_CONTRACT/DEVICE_PROTOCOL/TASK_SYSTEM/DEPLOYMENT/TEST_REPORT_PHASE4/PERFORMANCE_REPORT/COST_REPORT/KNOWN_ISSUES/DECISIONS |

### 实测验证证据（2026-12-21）

1. **服务器自动化测试**：本机 `xiaoqi-core/.venv` 运行 `pytest -q` → `36 passed in 11.10s`；xubuntu 远端同样 `36 passed`（部署时）。
2. **xubuntu 真实服务**：systemd user unit `xiaoqi-core.service` 运行于 `127.0.0.1:8787`；`/healthz` 正常；三模拟设备 WS 端到端（管理端创建 all_devices 闹钟 → 三设备收到通知并自动 ack）PASS。远端 `.env` 中 `XIAOQI_QWEN_API_KEY` 为空（安全层拒绝从 secrets.properties 提取写入），当前自动回落 MockSearchProvider；填写方式见 DEPLOYMENT.md。
3. **WSA（emulator-5558，Android 14）真实链路**：
   - 安装 APK、启动 MainActivity、Debug 配对：`server pair http://127.0.0.1:8787 <一次性码> deskpet-wsa study` → 返回 device_id；`server status` 显示 `connected:true`，缓存 12 个工具。
   - 工具转发：`tool get_datetime {}` 返回服务器时间；`server city Shanghai` 后 `tool get_weather {}` 返回 Mock 天气（含来源/时间/缓存 TTL，`mock:true`）；`tool save_memory` → `tool search_memory` 命中；`tool search_information` 返回 Mock 来源。
   - 任务与闹钟：`tool create_task {"title":"WSA Tool Alarm","task_type":"ALARM","in_seconds":15,...}` → 服务器保存；提前 15s 设备收到 `alarm.preplan`；到点本地备用计划先响铃（`ALARM_RING source=local_backup`），随后服务器通知到达被去重（`ALARM_DEDUP reason=ringing`）；停止后 `ACK_SEND status=acknowledged sent=true`；服务器 trigger 状态 `acknowledged`、delivery `acked`、task `completed`。
   - 贪睡：`WSA Snooze Test 2` 响铃后 `server alarm snooze 2` → 原 trigger `snoozed`，服务器新建贪睡任务（parent_task_id 指向原任务、metadata.snooze_of/snooze_minutes、trigger_time=+2min），随后通过 `server cancel` 取消，preplan `invalidated`。
   - 离线/失败分支：一次 WSA adb reverse 断开期间创建立即触发任务，服务器返回 `warning: target_offline`，到点投递记录为 `offline` 且未标记成功（随后设备重连补发并最终 ack，delivery attempts=1）。说明：adb reverse 仅为本机 WSA 调试链路，断开是 adb daemon 重启导致的环境现象。
   - 本地响铃叠层：截图 `tools/output/wsa_alarm_overlay.png` 显示标题、内容、停止/稍后 5 分钟/语音控制按钮；`ALARM_VOICE_SUPPRESS on/off` 日志证明响铃期间抑制本地监听。
   - Phase 3/P4.0 回归：`selftest` 19 项检查全部 true；`voice mock` 手动链路 turns=2，日志包含 `AUDIO_IN`/`MOCK_ROUND 1 done`/`STATE LISTENING/THINKING/SPEAKING`/`DB_MSG role=user/assistant`/`SESSION_STOP`/`AUDIO_RELEASED`。
4. **WSA 标准冒烟 `python tools/run_tests.py --smoke --target wsa`**：编译/安装/启动/截图/SQLite/结束截图/停止 PASS；双击手势与随后的 Mock 会话 FAIL。根因证据：`InputDispatcher: Not sending touch gesture ... NO_INPUT_CHANNEL`、`mCurrentFocus=null`（WSA 无 Windows 前台窗口，触摸注入未送达，非代码崩溃/异常）；冒烟脚本在双击失败后发送 BACK 使 MainActivity 结束，导致后续 `voice_not_ready`。手动无触摸路径验证 Mock 会话完整通过（见上）。**WSA 冒烟结果如实记为 FAIL（环境项），不伪造 PASS。**
5. **vivo 真机**：本阶段未安装/未验证（规则：WSA 优先，vivo 最后集中验证且禁止自动安装），标 **NOT TESTED**。
6. **真实百炼搜索 / 真实 Qwen Realtime Function Calling**：未授权付费调用，标 **NOT TESTED**；协议与代码路径已按官方文档实现并保留。

### 已知限制（详见 KNOWN_ISSUES.md）
- 远端服务器 `.env` 未填百炼 Key，真实联网搜索需用户手动填写并重启服务；当前为 Mock 模式。
- Android 服务器连接随 MainActivity 生命周期，无常驻前台 Service；App 被系统杀死后依赖本地备用计划（AlarmManager + Handler）响铃，锁屏/后台省电策略下是否可靠需 vivo 真机验证。
- TTS 播报尽力而为（依赖系统 TTS 引擎中文语音包）；响铃本地备用计划未申请精确闹钟权限，Android 12+ 可能被延迟。
- 无节假日/调休数据：仅支持周一至周五，不混同法定工作日。
- ESCALATION/PRIMARY_PHONE/CONDITION/EVENT/AUTOMATION 仅预留，未完整实现。
- 真实天气/新闻来源与费用未验证；当前搜索结果均标记 `provider:"mock"` 且不计用量。

### P4.0 成本守卫：本地二次确认（2026-12-21 追加）

背景：vivo 桌宠在 DESKTOP 免唤醒模式下，环境噪声（关门/咳嗽/键盘）也会触发整轮云会话。本地统计今日 19 次会话、约 ¥0.714，
其中多数为 `follow_up_timeout` 的 1 轮误触发；每轮都会重发完整系统提示词（约 1k 输入 token），是主要浪费点。

改动（不重构音频链路，仅在本地 VAD 后加一道确认）：
- `DesktopListener`：两段式判决——开口（80ms）后要求累计人声达到 `confirmVoicedMs`（默认 400ms）才回调上云；
  确认窗口内静音超过 240ms（短促噪声）直接本地丢弃并计入 `rejects`；环形缓冲同步扩展到覆盖确认窗口，首句仍不丢字。
- `VoiceSettings.desktopConfirmMs`（默认 400，0~2000 可调）+ 设置页字段 + 调试命令 `voice desktop confirm <ms>`；统计输出 `confirm_ms/rejects`。
- `detectOffline` 增加同一套确认状态机，便于无麦克风环境验证（WSA）。

验证（WSA emulator-5558，离线样本喂入，零费用）：
- `ask1.wav`（真实语音）：`confirmed=2, confirm_first_ms=100` → 正常上云。
- `blip80ms.wav`（80ms 短促噪声）：`confirmed=0, rejected=1` → 本地拦下，不建立会话、不计费。
- 参数生效：`voice desktop state` 返回 `confirm_ms:400, rejects:0`。
- NOT TESTED：vivo 真机（未安装，需用户确认）、真实环境噪声下的漏检率与首帧延迟回归（确认窗口理论增加约 320ms 开端延迟，可按需下调到 250ms）。

### P4.0 多模型目录与免费额度自动轮换（2026-12-21 追加）

调研（详见 `docs/refs/realtime-ai/qwen-realtime-models.md`）：百炼 Realtime 对话模型分为两个协议家族：
- **Qwen-Audio-Realtime**：`qwen-audio-3.1-realtime-flash`（1.5/6/4.5/12 元每百万 Token，北京 100 万免费 Token/90 天，默认音色 `longanqian_v3.1`，支持 smart_turn_v2/工具/搜索）、`qwen-audio-3.1-realtime-plus`（5/40/40/150，100 万免费 Token，用完后贵）、`qwen-audio-3.0-realtime-flash`（6/12，免费额度未标注）。
- **Qwen3.8/3.5-Omni Realtime**：`qwen3.8-omni-flash-realtime`（1.5/6/4.5/12，北京 100 万免费 Token，默认音色 Tina，已验证可用）、`qwen3.5-omni-flash-realtime`（27/107，较贵）。
- 另有 TTS/ASR 专用模型（非对话）与 `qwen-audio-3.1-live`（WebRTC/Offer SDP 协议，按秒计费，当前 App 不支持）。

实现：
- 新增 `VoiceModels.kt` 模型目录（家族/默认音色/单价/免费额度/smart_turn_v2/轮换标记）。
- 默认模型改为 `auto`：每次新会话在 `qwen-audio-3.1-realtime-flash` 与 `qwen3.8-omni-flash-realtime` 间轮换（两者均有 100 万免费 Token、同价）；设置页可固定任意预设模型或自定义 ID。
- `QwenOmniProvider` 按模型家族自动生成 `session.update`：Audio 家族用扁平 `input_audio_format/output_audio_format`、`voice=longanqian_v3.1`、3.1 带 `input_audio_transcription{language:zh}`/`output_audio{language:zh}`、`turn_detection=smart_turn_v2`、省略 `tool_choice`；Omni 家族保持原嵌套结构/Tina/`tool_choice:auto`。
- 自动纠正不兼容音色（Tina ↔ longanqian_v3.1）；费用估算按模型单价；旧默认模型一次性迁移为 `auto`；调试命令 `voice models` / `voice model <auto|id>`。

验证：
- Python 最小握手（不发音频）：`qwen-audio-3.1-realtime-flash` 返回 `session.updated`（voice=longanqian_v3.1，turn=smart_turn_v2，带 tools）。
- vivo 真机 App 实际连接：`SESSION_UPDATE model=qwen-audio-3.1-realtime-flash family=AUDIO_REALTIME voice=longanqian_v3.1 turn=smart_turn_v2 tools=false` → `WS_OPEN` → `STATE LISTENING`，无 `SERVER_ERROR`；停止后恢复 `voice model auto`。
- WSA：`voice models` / `voice model auto` 正常；`voice mock` 回归通过（turns=2）。
- **NOT TESTED**：真实说话一轮的音质/延迟/工具调用、smart_turn_v2 实际体验、各模型剩余免费额度（需看百炼控制台）、`qwen-audio-3.1-live`。

### 下一步
1. 用户在 xubuntu `.env` 填入百炼 Key（或本机）后，发起少量真实付费验证：Qwen Realtime Function Calling 端到端、联网搜索/天气真实来源与耗时/费用。
2. vivo 真机集中验证（需用户确认安装）：配对/局域网连接、真实语音工具调用（创建闹钟/天气/记忆）、响铃/TTS/语音停止/稍后提醒/触摸停止、锁屏与后台备用闹钟、普通聊天首帧延迟回归。
3. 下一阶段：小爱音箱接入（通过 DeviceAdapter 适配层，不改核心调度与业务系统）。

### P4.0 称呼词门控 + 会话上限 + 语义结束（2026-12-21 追加）

背景：今日账单分析（`sessions`/`usage_records`：20 次会话、28.1 万 token、估算 ¥0.714）显示 93.3% 费用来自 2 次长会话——#71（19:14，99 轮，¥0.587，开头是“小爱同学”，之后全是电视/环境声）与 #67（09:10，22 轮，¥0.079，电视剧台词）。真正的漏洞不是“有没有人说话”，而是“说话是不是对桌宠说的”，且连续对话窗口会被环境声无限续命。

改动：
- 本地称呼词门控（默认开）：DESKTOP 模式不再用纯能量 VAD 直接建连，改由本地 sherpa-onnx KWS 监听「小七 / 小七小七 / 你好小七 / 小溪」（`WakeWordEngine.DESKTOP_KEYWORDS_PINYIN`），命中才上云；电视/视频/旁人说话不命中、不上传、不计费。参数 `desktopRequireName`（设置页 + `voice desktop name on|off`），关闭时回落到原“任意人声”模式。
- 会话上限：`maxTurnsPerSession`（默认 12 轮）、`maxSessionSec`（默认 120s），超限自动 `stop("max_turns"/"max_duration")` 并恢复本地监听；命令 `voice max turns <n>` / `voice max sec <n>`（0=不限）。
- 语义结束：`END_PHRASES` 扩到 18 条（含「结束对话/闭嘴/别说了/不用了/安静/走开/别吵/不想聊了/我走了/停一下」），判定由“整句精确等于”改为“等于或包含”，适配 ASR 前后缀；命中后 1.2s 结束会话。
- 拾音灵敏度（针对用户反馈“说了多次话没反应”）：`DesktopListener` 增益目标 6000→9000、上限 12×→40×、起始门限 150→60；KWS 增益目标 6000→9000、上限 8×→24×；默认门限 0.10→0.08、二次确认 400→300ms（仅迁移旧默认值，自定义值不动）。

验证（vivo 10AD141NKB0011G，lastUpdateTime=2026-12-21 23:00:32）：
- `DESKTOP_NAME_LISTENING threshold=0.25 score=1.5 keywords=x iǎo q ī @小七/...` → `WAKE_READY`；`voice state` 返回 `desktop_require_name:true, wake_listening:true, desktop_listening:true, max_turns:12, max_session_sec:120`，`state=LOCAL_LISTENING`。
- 语义结束判定（`voice endphrase`，零费用）：`结束对话`→true、`你给我闭嘴`→true、`好了，先这样吧`→true、`小七几点了`→false、`帮我查一下天气`→false。
- NOT TESTED：真人隔房间叫“小七”的唤醒率/误唤醒率、电视播放时的实际拦截率、12 轮/120s 上限的真实断流体验、“闭嘴”后模型是否仍先回一句（当前为回答后再断开）。需真人实测，不用日志替代。

### 改名：小七 → 朵朵（2026-12-22）

- 唤醒/称呼词改为 `朵朵`（`d uǒ d uǒ`）、`朵朵朵朵`、`你好朵朵`；已核对现用 KWS 词表包含 `d`/`uǒ`，无需重训模型。
- 默认人格提示词、界面文案（主界面状态、设置/任务/统计/记忆页标题）、上下文拼接前缀、设备默认名、Mock 会话文本统一替换。
- 已保存的人设提示词做一次性迁移（`VoiceStore.migrateAssistantName`，含“小七”即替换为“朵朵”）。
- 验证（vivo，lastUpdateTime=2026-12-22 00:19）：`DESKTOP_NAME_LISTENING keywords=d uǒ d uǒ @朵朵/d uǒ d uǒ d uǒ d uǒ @朵朵朵朵/n ǐ h ǎo d uǒ d uǒ @你好朵朵` → `WAKE_READY`；`voice state` 为 `LOCAL_LISTENING`、门控开启；`deskpet_voice.xml` 的 `prompt` 已变为“你叫朵朵…”。
- NOT TESTED：真人叫“朵朵/你好朵朵”的唤醒率与误唤醒率（需真机实测）。

### 修复：改名后叫“朵朵”无反应（2026-12-22）

现象：用户多次叫“朵朵几点了”“你好朵朵”均无回应。证据：`wake test stats` 显示 KWS 运行 26194s / 261947 帧，`raw_peak_avg=0`、`raw_peak_max=8645`、99% 以上帧 peak<120，`hits=0`——KWS 的 AudioRecord 几乎收不到任何声音。

根因：`WakeWordEngine` 仍使用 `MediaRecorder.AudioSource.VOICE_COMMUNICATION`，vivo 上该音源被系统压成全零；而 `DesktopListener` 早已改为 `VOICE_RECOGNITION` 并注明“VOICE_COMMUNICATION 在真机被大幅压低”。

修复：`WakeWordEngine.loop()` 改用 `VOICE_RECOGNITION`；软件增益范围对齐 DesktopListener（peak 60..6000 映射到 9000、上限 24→40、起音系数 0.6/回落 0.2）。

验证（vivo，安装后 07:42）：
- 修复后 `wake test stats`：`raw_peak_avg=34~58`、`raw_peak_max=242~568`、`gain_avg=11~19`、`kws_infer avg=11.69ms`，不再全零。
- 实测命中：`WAKE_DETECTED keyword=你好朵朵 raw_peak=7 gain=16.97` → `SESSION_START model=qwen-audio-3.1-realtime-flash` → `WS_OPEN` → `SESSION_UPDATE` → 3 轮会话后 `follow_up_timeout` 正常回到 `LOCAL_LISTENING`。
- NOT TESTED：真人说“朵朵，几点了”整句的端到端响应、远场/电视环境下的误唤醒率；需用户实测反馈。

### 本地判断算力实测与安装自动化（2026-12-21 追加）

- vivo 本地 KWS 持续监听实测（`wake test stats`，运行 1534s / 15338 帧）：推理 avg=12.98ms、p95=45ms、max=79ms（每 100ms 一帧），约占单核 13%；模型资源共约 4.9MB（encoder 4.67MB + decoder 177KB + joiner 64KB int8），App 进程总 PSS 约 275MB（含 UI/摄像头，非 KWS 单独占用）。CPU 占用低，适合手机端常驻；功耗/发热未单独测量（NOT TESTED）。
- 结论：VAD + 称呼词门控继续放手机本地；fnOS 只承担已有规划中的记忆/任务/服务器，不用于实时音频门控（否则需手机 24h 推流 PCM，增加网络/延迟/隐私风险）。若以后要做更重的语义判断，可在 fnOS 跑小 ASR/LLM，但仅对本地 VAD 切出的短片段按需送 LAN，不常驻推流。
- `tools/deploy.py` 增加 vivo 安装弹窗自动确认：安装时轮询 `PackageInterceptActivity`，用 uiautomator 找“继续安装/仍然安装/安装”按钮并 adb tap，无需人工点击。实测 `python tools/deploy.py -s 10AD141NKB0011G` 输出“已自动点击 vivo 安装确认「继续安装」(540,2246) / PASS（自动确认弹窗 1 次）”，安装后重启动桌宠状态 `LOCAL_LISTENING`、称呼词监听正常。

---

## 历史阶段：Phase 4.0 无唤醒词持续对话（DESKTOP 模式）

### 真机首轮实测（vivo 10AD141NKB0011G，2026-12-21 08:36，真实云端）

| 项目 | 结果 | 证据（logcat） |
|---|---|---|
| 真机拾音电平问题定位 | PASS | 原始峰值仅 510/32767（VOICE_RECOGNITION 被系统压低），门限 3276 永不命中 → 为 DesktopListener 增加与 AudioEngine 一致的软件增益（目标 6000、上限 12×、上升 0.5/下降 0.15） |
| 开口检测 | PASS | 说话帧 raw=261→gain=11.8→out=4095；`DESKTOP_SPEECH_ON peak=3741 raw=313 gain=12.0 noise=842 preroll_ms=800 latency_ms=80` |
| 开口→会话就绪 | PASS | 55.148 触发 → 55.481 WS_OPEN → 55.627 SESSION_READY（0.46s）→ 55.751 `PREBUFFER bytes=40960 ms=1280`（800 预录 + 480 交接）→ 55.912 LISTENING |
| 首轮识别与回复 | PASS | 56.260 SRV_SPEECH_START → 56.686 STOP → 56.895 ASR len=7 → 57.282 首帧音频；`TURN_LAT first_audio_ms=596`、`TURN_DONE turn_ms=664` |
| 连续对话（无需再唤醒） | PASS | 57.348 FOLLOW_UP → 59.780 再次 SRV_SPEECH_START 自动进入第二轮，`TURN_LAT first_audio_ms=624`，turns=2 |
| 静默自动结束 + 恢复监听 | PASS | 08:37:32 `SESSION_STOP reason=follow_up_timeout turns=2` → `SUMMARY_SAVED` → `STATE LOCAL_LISTENING` → `DESKTOP_LISTENING` + `DESKTOP_MIC_START`；之后 23.8s 监听 0 误触发（raw 峰值 6~31） |
| 端到端体验延迟 | 约 2.1s（触发→首帧音频，含用户句长约 0.5s + 握手 0.46s + 服务端 VAD/ASR/首包）；句末→首帧 596ms | 达到「热会话 ~1s / 冷会话 ~2s」目标范围 |
| 2m/3m 远场、键盘/音乐误触发、连续多轮稳定性 | NOT TESTED | 待用户后续实测 |

### WSA 验证（已完成）

| 任务 | 状态 | 证据 |
|---|---|---|
| 轻量本地 VAD（20ms 帧能量 + 自适应噪声底 + 4 帧确认 + 开口前 800ms 预录） | PASS（离线喂音） | `voice desktop feed ask1.wav`：first_trigger_ms=220、est_onset_ms=140、peak=22308、triggers=6；`ask3.wav`：200/120/29580；纯静音 `silence2s.wav`：triggers=0（无假触发） |
| 开口即连接（含预录首包补发，首句不丢字） | PASS（Mock） | `voice desktop trigger` → `CONNECTING` → `FOLLOW_UP`（turns=2，uplink 5200ms），日志 `DESKTOP_SPEECH_ON` + `PREBUFFER` |
| 连接期间继续缓冲（握手 ~1.8s 内用户继续说也不丢） | PASS（Mock） | `DESKTOP_HOLD_FOR_HANDOFF` → `PREBUFFER bytes=65536 ms=2048`（上限 2s） |
| 静默后自动恢复监听 | PASS | `voice stop` 后 3s：`state=LOCAL_LISTENING`、`desktop_listening=true`，日志 `DESKTOP_MIC_START` |
| 保留原有唤醒模式、可随时切换 | PASS | `voice desktop off` → `wake_listening=true`、`desktop_listening=false`；`voice desktop on` 反向 |
| 隐私模式优先级 | PASS | `wake privacy on` → `state=PRIVACY`、`desktop_listening=false`；`off` → 恢复 `LOCAL_LISTENING` + 监听 |
| 常驻监听无假触发（WSA 虚拟麦克风近静音） | PASS | 8.1s / 405 帧、peak=8、triggers=0 |
| 设置页开关 + VAD 门限 + 底部状态文案 | PASS（静态） | SettingsActivity 新增「无唤醒词模式」开关与门限输入；IDLE/LOCAL_LISTENING 文案改为「直接说话就行，我在听」 |
| 真机麦克风灵敏度与误触发标定、首轮真实云端延迟 | PASS（首轮） | 见上方「真机首轮实测」；远场/噪声场景待补测 |

### 本轮新增/修改代码
- 新增 `voice/DesktopListener.kt`：本地 VAD（VOICE_RECOGNITION 音源、峰值+RMS 双门限、噪声底自适应、软件增益 AGC_TARGET=6000/AGC_MAX=12、800ms 环形预录、交接缓冲 3s、离线 `detectOffline` 独立判决状态、stats 暴露 raw_peak/gain）
- `voice/VoiceSession.kt`：DESKTOP 监听生命周期（start/stop/退避重试）、开口接管会话、`pendingPreroll` + 交接缓冲首包补发、会话结束自动恢复监听、隐私/后台/设置变更联动、`desktopModeActive/statsJson/detectFile/applyParams/debugTrigger`
- `voice/VoiceSettings.kt`：`desktopMode / desktopVadThreshold / desktopPrerollMs` 持久化
- `SettingsActivity`：无唤醒词开关 + 开口门限；`MainActivity`：桌面模式状态文案
- `debug/DebugReceiver.kt`：`voice desktop on|off|vad <x>|state|feed <path>|trigger`；`tools/eyes.py`：`voice` 支持多词子命令
- 默认值：门限 0.10（≈3276 峰值）、预录 800ms、确认 4 帧（本地检测延迟 ≈80ms）

### 已知限制
1. 远场（2m/3m）灵敏度、键盘/音乐误触发率、连续多轮稳定性尚未实测。
2. 真机原始电平很低（说话峰值 ~300，噪声 ~10），依赖软件增益 12×；若噪声环境 raw>150 会被放大，噪声底自适应会抬高门限，需实测确认不误触发。
3. 会话建立期间改为「继续采集 + 交接缓冲」，就绪后一次性补发（上限 2s）；若握手异常慢仍可能截断最早的部分。
4. 云端会话未做「热连接池」，每次开口都重新握手（本次实测 0.46s），属 P4.1 优化项。
5. DESKTOP 模式与唤醒词模式互斥（麦克风独占），开启无唤醒词模式时 KWS 暂停；摄像头可保持关闭。

### 下一步
1. 用户实测确认：是否听清回复、2m 左右说话是否命中、键盘/音乐是否误触发；按结果调 `voice desktop vad <0.06~0.2>`。
2. 进入 P4.1：打断延迟与热会话（连接预热/复用）。
3. 顺手修「关闭长期记忆后历史注入仍生效」的 bug（P4.2 前）。

## 历史阶段：Phase 3.10 真机问题修复、参数标定及长期稳定性优化（自动化完成，真人集中清单待执行）

### 本轮已完成（vivo 真机，v1.1 / versionCode 2）

| 任务 | 状态 | 证据 |
|---|---|---|
| `wake test stop` 空统计修复（stop 前冻结快照） | PASS | `wake --selftest` 全 PASS，`artifacts/phase3_10/wake_20261220_200611.json` |
| 摄像头真实状态机（CameraX cameraState + watchdog + 5 次退避重试 + 锁屏/后台/抢占恢复） | PASS | `artifacts/phase3_10/recovery_20261220_185458.json`（后台/锁屏解锁/系统相机占用返回/休眠唤醒/断网恢复/3 轮音频循环全 PASS） |
| `size` 定义确认为 max(w,h)/frameWidth；阈值 0.15/0.12/3 帧 + 迟滞/EMA/速度 | PASS | `artifacts/phase3_10/logic_20261220_183605.json`；6 距离真人标定待批次一 |
| 动态人脸检测频率（11/8/7/3/1/0.4fps）+ 视线解耦 | PASS | `camera fps_policy` 映射；vivo 实测 arrive ~21fps、detect 0.4~0.95fps、640×480 |
| 全双工本地声学对照（baseline/exp_duplex_vc/exp_aec/exp_mic × 3 音量 + AEC 隔离 + 双讲） | PASS（本地） | `artifacts/phase3_10/audio_duplex_184823.json`；VC 源回采近静音、MIC 源回声 -46dB、系统 AEC 仅 ±1.5dB；真人云端待批次三 |
| 记忆本地流水线（保存→提取→DB→检索→注入→重启持久→纠正→遗忘→禁记忆→不污染） | PASS | `artifacts/phase3_10/memory_20261220_183418.json`（10 项 PASS） |
| Function Calling 工具执行/去重/单轮配额/延迟日志 + 开关回退 | PASS（本地） | `tool set_emotion/play_action` 实测；真实模型语义/延迟待批次三 |
| 功耗自动测试 A–G（60s/场景，关闭叠层与录屏，零付费） | PASS（有限制） | `artifacts/phase3_10/power_*.json`；电流/按应用 CPU/流量/WakeLock 标 UNKNOWN；摄像头硬件流为主要 CPU 开销 |
| 30 分钟稳定性（摄像头+唤醒测试+每 3 分钟 Mock 会话循环） | PASS | `artifacts/phase3_10/stability_30.0min_205237.json`：1800s/53 采样，无崩溃/ANR，PSS 390283→360679KB，fd 210→213，camera processed 99→797，wake frames 376→1461，KWS avg 12.47ms，温度 22.3→23.8°C；AUDIO_IN/RELEASED 因 logcat 轮转记 0，测试后补测 mock 1 轮配对=1/1 |
| 集中真人测试清单 | 已产出 | `docs/PHASE3_10_HUMAN_CHECKLIST.md`（摄像头标定 / 唤醒批量 / 真实云端全双工+记忆+FC+H 功耗/充电耳机） |
| 阶段报告 | 已产出 | `docs/PHASE3_10_REPORT.md` |

### 本轮新增/修改代码
- 摄像头：`PresenceController`（真实状态机/重试/标定/诊断/feed）、`PresenceTracker`（迟滞+确认+EMA+运动）、`CameraFpsPolicy`（动态帧率）、`GazeController`（目标平滑）；`VoiceSettings/SettingsActivity` near 参数持久化；`MainActivity` 生命周期改绑
- 唤醒：`WakeWordEngine`（冻结快照/expected/mark/延迟新口径/推理耗时/原始峰值直方图）、`VoiceSession`（测试快照/麦克风重试）
- 音频：`DuplexProbe`（真实 WAV 回采/AEC 隔离/双讲/20ms 时间线）、Debug `audio duplex`；`QwenOmniProvider` Function Calling 去重/配额/耗时日志；`ContextBuilder` 禁止编造规则
- 工具：`tools/phase3_10_tests.py`（wake/logic/calib/duplex/memory/recovery/stability）、`tools/power_probe.py` 重写（A–H 场景+屏幕硬化+解析修复）、`real_device_validation.py` 适配
- 版本：`app/build.gradle` versionCode 2 / versionName 1.1（保留数据库与密钥，未引入新依赖/WebRTC APM）

### 已知限制/后续优化
1. 摄像头推理降到 0.4fps 后整机 CPU 仍 ~45%（E 场景），主因是 CameraX 硬件流 ~21fps 持续回调；下一阶段可评估硬件采集帧率控制或长时无人解绑相机。
2. 休眠时保留摄像头低帧率用于「有人靠近唤醒」，硬件流未断开（功耗权衡，见报告第 6 节）。
3. 真机 6 距离标定、唤醒批量、真实云端全双工/记忆/FC、拔线放电与耳机切换需真人执行（集中清单）。

## 历史阶段：Phase 3.9 vivo 真机综合验收（自动化部分 PASS，真人项待测）

### 本轮已完成（真机实测）

| 任务 | 状态 | 证据 |
|---|---|---|
| 真机覆盖升级（保留数据，未卸载/未清数据） | PASS | `lastUpdateTime=16:41`，`firstInstallTime` 不变 |
| DB v2 无损迁移 + 旧聊天记录保留 | PASS | `DB_UPGRADE old=1 new=2`、备份 36864 字节、`usage` 汇总 13 场 68 轮 |
| API Key 与配置重启恢复 | PASS | `voice cfg`：secure_store、116 字符、baseline、threshold 0.25、tools 关闭 |
| B3 面部 / arm64 原生库 / 摄像头 / 麦克风 / 音频播放 | PASS | 截图 + `CAMERA_STARTED` + `audio diag`/`tone` 回采 |
| 集中式唤醒测试模式（连续统计、不进云端、零费用） | PASS | `wake test start/stats/stop`：命中分布/延迟/原始峰值/增益/削波 |
| 摄像头 Debug 诊断叠层（默认隐藏） | PASS | `artifacts/phase39/camera_overlay.png`：CAM/faces/fps/det/present/gaze + 十字 |
| 音频 5 套配置真机对照（含声学回环） | PASS | `artifacts/phase39/audio_profiles_*.json`；MIC 回采 21k vs 通话音源 1.9k |
| 记忆真机本地验证（写入/检索/画像/遗忘/不复活/禁止记忆） | PASS | 10 项 PASS，测试后 `mem list` 为空 |
| 费用拆分与估算（音频/文本 Token + 今日/历史/每分钟） | PASS | `usage` 新字段；官方价格已核实 |
| 统一真机验收工具 | PASS | `tools/real_device_validation.py --wake/--camera/--audio/--memory/--power/--stability` |
| 真人唤醒 4 距离 / 人脸检测 / 真实对话 / AEC 对比 / 功耗 8 场景 | NOT TESTED | 见 `docs/REAL_DEVICE_TEST_FLOW.md` |

### 本轮新增/修改代码

- 唤醒：`WakeWordEngine` 增加诊断统计与测试模式（命中分布、延迟、原始峰值、增益、削波）；`VoiceSession.startWakeTest/stopWakeTest`；命令 `wake test *`、`wake params`
- 音频：`AudioEngine.diagnosticsJson/platformFxJson/peakHold`；`AudioProfile` 新增 `exp_duplex_vc` 与 `fallbackHalfDuplex`；命令 `audio diag/fx/profiles/peak`
- 摄像头：`PresenceController` 诊断字段（人脸框/频率/耗时/画面尺寸/注视目标）；新增 `PresenceOverlayView`；命令 `camera diag`、`camera debug on|off`
- 记忆：`forget` 同步移除派生画像；`MemoryManager` 纠错/画像回滚保持一致
- 费用：`VoiceSession` 解析音频/文本 Token 明细并估算费用；`ChatStore.usageSummaryJson` 输出拆分/今日/每分钟；命令 `usage`
- 调试通道：所有命令结果同时写入应用外部目录 `last_result.json`，自动化读取更稳定
- 工具：新增 `tools/real_device_validation.py`

### 真人阶段进展（2026-12-20 17:30~17:40，用户暂停测试）

- 唤醒真人实测 PASS（部分距离）：125.6s 命中 13 次（你好小七 8 / 小七小七 5），延迟 avg 330ms、p50 332ms、max 538ms，raw_peak_max 13507，增益 avg 1.76x，削波 0.00%，阈值 0.25 / 得分 1.5；数据 `artifacts/phase39/wake_session_20261220_173220.json`
- 摄像头真机人脸 PASS（局部）：22s/17 帧，`faces=1 present=true`，det 15~32ms；x -0.92~0.29、y -0.76~0.81、size 0.068~0.176 随移动变化；离开 1.4s 后 present=false、回来 1.2s 后 present=true；叠层截图 `artifacts/phase39/camera_overlay_live.png`，轨迹 `artifacts/phase39/camera_track.jsonl`
- 用户结论：坐着能唤醒聊天即可，剩余真人项（休眠/真实对话/AEC/功耗/稳定性）暂停
- 发现 4 个待修问题（本轮未修）：
  1. `wake test stop` 返回空统计（重启监听时重置了统计；报告在 `WAKE_TEST_STOP` 日志）
  2. 锁屏恢复后摄像头未重绑（CameraX 报 `ERROR_CAMERA_DEVICE/DISABLED`，`onResume` 时 `running=true` 直接返回）
  3. 有人时人脸检测 ~32~38fps 偏高，建议限到 ~10~12fps
  4. 靠近 near 阈值 0.45 过严（30cm 时 size≈0.18 不触发），建议调到 0.25~0.3

### 下一步

1. 修复上述 3 个问题后重新部署（需用户在手机确认安装）。
2. 用户准备好后继续：真实云端对话（记忆注入/情绪 6 句/AEC 对比/延迟费用）、休眠、30 分钟稳定性与功耗对照。

## 历史阶段：Phase 3 平台底座（WSA 30/30 PASS）

### 已完成（WSA 实测证据）

| 任务 | 状态 | 证据 |
|---|---|---|
| P3.0 架构整理：统一领域模型/DB v2 无损迁移/Repository/设备身份/事件总线/同步契约 | PASS | `selftest`：`db_version_2=true`、19 张表、旧 sessions/messages 保留、墓碑/画像/事件去重/同步幂等冲突全 true；`DB_UPGRADE` 日志；迁移备份 `deskpet_chat.db.v1.bak` |
| P3.1 本地离线唤醒（sherpa-onnx KWS 中文 3.3M int8） | PASS（模型推理/衔接流程） | 官方测试 wav 命中「法国/女儿/见面会」；TTS 合成「小七小七」「你好小七」均命中；`WAKE_PREBUFFER 1400ms` 首句衔接；真机真人唤醒 NOT TESTED |
| P3.2 持续对话状态机（唤醒→连接→听说→FOLLOW_UP 30s→自动断开→恢复监听；退避重连；鉴权不重试） | PASS（Mock） | `voice wake mock`：完整状态序列 + `FOLLOWUP_TIMEOUT` + 恢复 `WAKE_LISTENING` |
| P3.3 跨会话上下文恢复（画像/记忆/摘要/最近对话，预算 1800 字，排除当前连接） | PASS（注入逻辑） | `CTX_BUILD conv=... profile=2 memories=3 history=... chars=164`；真实云端效果 NOT TESTED |
| P3.4 长期记忆与画像（本地规则抽取/去重/遗忘/墓碑防复活/敏感拒绝/纠错/摘要/保留期/禁止记忆/导出/管理界面） | PASS（WSA） | 回归 10 项全 PASS；`mem export has_key=false`；`artifacts/phase3/memory_ui.png` 截图正常 |
| P3.5 摄像头环境感知（CameraX+ML Kit 本地人脸检测、存在跟踪、眼神跟随、隐私开关） | PARTIAL（逻辑 PASS / 真机 NOT TESTED） | `presence feed` 验证进入/滤波/离开；WSA 无摄像头；真机需授权验收 |
| P3.6 自动休眠与低功耗（ACTIVE/COMPANION/IDLE/SLEEP/PRIVACY/THERMAL_LIMIT、模拟黑屏、唤醒恢复、温度监听） | PASS（逻辑）/ 真机功耗 NOT TESTED | 31s 困倦、61s SLEEP+blackout、唤醒恢复；`power_probe.py` WSA 相对采样 15s（CPU ~20-25%，PSS ~107MB，仅参考） |
| P3.7 音频实验配置 + 打断/重连 + 本地情绪/动作/记忆工具接口 | PASS（配置与参数校验）/ 真机音频对比 NOT TESTED | `audio profile baseline|exp_aec|exp_mic|exp_low_gain`；工具合法/非法校验全 PASS；云端 Function Calling 评估支持但默认关闭、未做付费验证 |
| P3.8 自动化回归 + 文档 + 契约 | PASS | `tools/phase3_regression.py` 30 PASS / 0 FAIL / 0 SKIP；`docs/TEST_REPORT_PHASE3.md`、`REAL_DEVICE_CHECKLIST.md`、`contracts/openapi.yaml`、`contracts/events/events.json` 等 |

### Phase 3 新增代码/资源

- `core/domain/Models.kt`、`core/data/DeskPetDb.kt`、`core/data/Repositories.kt`、`core/data/SqliteRepositories.kt`、`core/device/DeviceIdentity.kt`、`core/conversation/ConversationManager.kt`
- `core/event/EventBus.kt`、`core/sync/SyncContracts.kt`、`core/selftest/CoreSelfTest.kt`、`core/CoreBootstrap.kt`
- `core/memory/MemoryRules.kt`（MemoryManager/规则抽取/摘要/导出）、`core/memory/ContextBuilder.kt`、`core/tools/ToolExecutor.kt`
- `platform/wakeword/WakeWordEngine.kt` + `assets/kws/`（3 个 int8 onnx、tokens、keywords）+ `jniLibs/{arm64-v8a,x86_64}` + `libs/sherpa-onnx-classes.jar`
- `platform/camera/PresenceTracker.kt`、`PresenceController.kt`；`platform/power/PowerModeManager.kt`
- `voice/AudioProfile.kt`、`MemoryActivity.kt`；`VoiceSession` 重写为完整状态机（唤醒/连续交流/重连/上下文/记忆收尾）
- 调试命令：`selftest`、`device`、`events`、`conv [new]`、`mem ...`、`wake ...`、`presence ...`、`power ...`、`audio ...`、`tool ...`、`memui`、`voice followup <sec>`、`voice wake mock`
- 脚本：`tools/phase3_regression.py`、`tools/power_probe.py`

### 下一步（需用户确认/真机）

1. 用户确认后集中部署 vivo：按 `docs/REAL_DEVICE_CHECKLIST.md` 验收真实唤醒、摄像头、AEC 对比、跨会话记忆、功耗与稳定性。
2. 真实云端会话（付费，由用户主动发起）：验证跨会话上下文/长期记忆注入效果与真实 Function Calling 延迟。
3. NAS 阶段：按 `contracts/openapi.yaml` 实现服务端，接入 `SyncOutbox` 与多设备。

## 历史阶段：Phase 2.1 真实云端语音接入（WSA PASS / vivo 阻塞中）

### 已完成（有实测证据）

| 任务 | 状态 | 证据 |
|---|---|---|
| API Key 内置（不发聊天窗口、不入 git/日志） | 完成 | `secrets.properties`（gitignore）→ Gradle `buildConfigField` → `SecureStore` 兜底 |
| 协议核对（session.update / 事件 / 音频格式 / turn_detection） | 完成 | 官方文档核对记录 `docs/refs/realtime-ai/qwen-omni-realtime.md` |
| 真实握手 | PASS | `WS_OPEN → SESSION_CREATED → SESSION_READY`，通用域名可用，模型 `qwen3.8-omni-flash-realtime` |
| 真实单轮对话 | PASS（WSA） | 注入「你好，你叫什么名字？」→ 回答「你好呀，我叫小七。」，字幕落库 |
| 连续多轮 + 上下文 | PASS（WSA） | 「我叫阿明」→「我刚才说我叫什么名字？」→「你刚才说你叫阿明，我当然记得啦。」 |
| 延迟统计（实测） | 完成 | 连接 1402ms；说完→首包 avg 554 / p50 461 / max 647ms；整轮 1057ms（N=2） |
| Token 用量（服务端 usage） | 完成 | 2 轮 input 1702 / output 110 / total 1812 |
| 本地使用统计页 | 完成（WSA 截图验证） | 长按左下角 → 设置 → 使用统计；费用固定 UNKNOWN，不编造单价 |
| 口型按播放进度驱动 | 完成（实现层面） | `AudioEngine.updateLevel()` 在播放线程 `track.write()` 之后计算，非按收包时间 |
| 真机 vivo 会话建立 | PASS | 11:13:53 连接成功、`aec=true ns=true`、LISTENING |
| **vivo 真机拾音 → 服务端 VAD** | **FAIL** | 上行 25640ms、`down=0`、无任何 `SRV_SPEECH_START`；已加 `MIC_PEAK` 诊断待定位 |
| 打断（barge-in） | BLOCKED（WSA 无 AEC 自动半双工；vivo 待拾音修复后测） | `TURN_BARGE` 尚无样本 |

### 新增工具与调试命令

- `tools/voice_test.py run --wav <wav> [--turns N] [--fresh]`：一键跑真实单轮/多轮（推送 WAV → 启动 → 注入 → 读 SQLite）
- `voice stats`（延迟分位数 + token）、`voice chat`（最近消息）、`usage`（打开使用统计页）、`MIC_PEAK`：每秒采集峰值，0=硬件静音
- 注入期间暂停真实麦上传，避免两路 PCM 交织导致 VAD 提前截断（曾导致 ASR 只识别 3 字）

## 当前阶段：Phase 1.6 B 方案极简动态面部表情系统（WSA 已验证，待视觉验收）

已确定 **B 方案为 DeskPet 主视觉**；A / C 实现与切换能力保留（`char a|b|c`），后续资源集中 B。全部图形程序化实时生成，无预制图片 / GIF / 序列帧。

| 任务 | 状态 | 证据 |
|---|---|---|
| 瞳孔 B1/B2/B3（负空间瞳孔 + 高光，眼形裁剪，视线驱动，情绪缩放） | 完成 | `compare_pupils.png` |
| 嘴巴 9 种口型（小嘴/微笑/大笑/W/O/委屈/撅嘴/抿嘴/打哈欠/说话） | 完成 | `compare_mouths.png` |
| 鼻子（三角/椭圆/曲线，按需出现）+ 脸颊 + 眉毛（单边上扬/内压） | 完成 | `compare_extras.png` |
| 辅助元素：泪滴/汗滴/爱心/星星/睡眠泡泡（同一时刻最多一个） | 完成 | `compare_extras.png` |
| 16 种情绪组合 + 强度控制 + 进入/保持/退出过渡 | 完成 | `compare_emotions.png` |
| 语音口型联动：能量包络快起慢落、打断立即回落 | 完成 | `face_voice.mp4` |
| 调参面板：26 滑块 + 角色/瞳孔/嘴型/鼻子/辅助元素按钮 + JSON 预设 | 完成 | `tools/eyes_gui.py` |
| 物料：60s 待机 / 情绪 / 口型 / 触摸视频 + 优化前后对比（图 + 视频） | 完成 | `artifacts/phase1_6/` |
| 语音链路回归 | 完成 | `run_tests.py --smoke --target wsa --no-build` → PASS 9/9 |
| **vivo 真机验收** | **NOT TESTED**（本阶段按要求不安装） | 待视觉验收后集中部署 |

推荐默认参数：`artifacts/phase1_6/recommended_defaults.json`（B3 灵动瞳孔 + 冰蓝 + 柔光）。

## 上一阶段：Phase 1.5b 三种角色方向探索（已完成，B 被选定）


## Agent 执行效率优化（2026-12-20，Rules 已配置）

- 在 `.trae/rules/project_rules.md` 追加「执行效率规范」（规则 31~37）：内置工具优先、批量并行、减少无效操作、上下文精简、自主执行、沟通效率、质量红线。
- 只读验证任务（目录结构 + 定位 3 文件 + 搜索 setEmotion + 实现与调用关系）：Shell 调用 0 次，内置工具调用 6 次（2 Glob/Grep + 2 Grep + 1 Grep + 1 Read），并行批次 3 次，文件重复读取 0 次（`fun setEmotion` 重复搜索 1 次）；验证结论：`DebugCommands`/`EyeEngine` 内部多路径 → `EyeEngine.setEmotion` → `ExpressionController.setEmotion`。
- 遗留瓶颈：Agent 外层 Shell 仍固定启动 PowerShell 5.1（单次约 9~13s），Rules 只能减少 Shell 调用次数，无法改变 Shell 类型或复用会话。

## 上一阶段（Phase 1.5b）：三种角色方向探索（已完成，B 被选定）

补充需求要求不再局限于两只眼睛，探索三条独立视觉方向，全部由代码实时生成（无预制图片 / GIF / 精灵图 / 序列帧）。

| 任务 | 状态 | 证据 |
|---|---|---|
| 方案A 极简眼睛（沿用 D 主视觉，姿态映射为表情） | 完成 | `artifacts/phase1_5b/a_*.png`、`char_a.mp4` |
| 方案B 极简完整面部（眼 + 小嘴 + 眉毛 + 必要时耳朵 + 腮线） | 完成 | `b_*.png`、`char_b.mp4` |
| 方案C 极简全身小狗（大头小身体 / 耳尾分层 / 短四肢 / 黑色负空间五官） | 完成 | `c_*.png`、`char_c.mp4` |
| 角色骨架：20 通道参数 + 每通道弹簧阻尼 + 耳朵惯性 + 尾巴摆动 + 呼吸 | 完成 | `engine/character/PetRig.kt` |
| 19 种姿态/动作 + 语音六状态驱动姿态 | 完成 | `char a|b|c`、`pose`、`action` 调试命令；三段演示视频 |
| 角色待机保持 24FPS、睡眠保留轮廓不整屏熄灭 | 完成（WSA 相对验证） | `state.fps`、`c_sleep.png` |
| 三角色横向对比图 + 并排对比视频 | 完成 | `comparison_styles.png`、`comparison.mp4` |
| 语音链路回归 | 完成 | `run_tests.py --smoke --target wsa --no-build` → PASS 9/9 |
| **vivo 真机验收** | **NOT TESTED**（按要求本阶段不安装） | 等用户选定方向后集中部署 |

详细视觉记录与三轮迭代过程见 `docs/VISUAL_REVIEW.md` 的「Phase 1.5b 补充」章节。

## 上一阶段：Phase 1.5 视觉表现与生命感专项优化（WSA 已验证，待真机主观验收）

详细记录见 `docs/VISUAL_REVIEW.md`，性能对比见 `artifacts/phase1_5/PERF_REPORT.md`。

| 任务 | 状态 | 证据 |
|---|---|---|
| 现状评估（三套造型/八表情/待机与触摸视频/性能基线） | 完成 | `artifacts/phase1_5/r2/geometry.json`、`docs/VISUAL_REVIEW.md` §1 |
| 新增主视觉 D（贝塞尔参数化眼睑 + 非对称曲率 + 局部形变） | 完成，WSA 双分辨率验证 | 800×360：眼宽 14.75%屏宽 / 眼高 38.06%屏高 / 中心距 31.5% / 垂直 48.89%；2400×1080：14.79 / 38.06 / 31.5 / 49.35 |
| 四套颜色预设 + 三种渲染模式（纯色/渐变/柔光） | 完成 | `r2/colors_compare.png`、`r2/modes_compare.png` |
| 眨眼系统重做（5 类 + 眼睑形变 + 60s 记录） | 完成并修复漏眨 | 60s 实测 19 次、平均间隔 3.19s、无密集连眨（`blink_60s.json`） |
| 视线意图序列 + 9 种带冷却小动作 | 完成 | `idle.mp4`、`r2` 截图与 `state.intent/micro` |
| 表情扩到 14 种并提高辨识度 | 完成 | `r2/emotions_compare.png` |
| 触摸增强（连点/长按递进/拖动跟手/快划/久无互动） | 完成，双击语音与设置入口不受影响 | logcat `TOUCH_EYE count=1/2`、`LONG_PRESS`、`LONG_PRESS_HOLD`、`SWIPE` |
| 语音六状态视觉联动（Mock 验证） | 完成（并修复 `voice_state` 调试命令被误路由的 bug） | `r2/voice_states_compare.png`、`voice.mp4` |
| `eyes_gui.py` 调参面板升级 | 完成（语法/导入检查通过，未做人工点击验证） | 造型/颜色/模式/眼睑曲率/渐变/柔光/眨眼/小动作/14 情绪/语音模拟/JSON |
| 性能优化（停帧、唤醒、Path/Shader 复用） | 完成（WSA 相对验证） | 连续表情 CPU 48.0%→24.3%、帧数 509→800；静态停帧 46→7 |
| 交付物（对比图/4 段视频/visual_review.mp4/APK/参数 JSON） | 完成 | `artifacts/phase1_5/` |
| **vivo 真机视觉与性能验收** | **NOT TESTED**（按要求本阶段不安装） | 需用户主观验收后再集中部署 |

### Phase 1.5 关键修复（真实 bug，非调参）

1. **眨眼只有 3 次/30s**：`tick(dt)` 把 dt 钳到 60ms 后累加，停帧唤醒间隔数秒时引擎时钟几乎不前进；
   同时注视/语音专注期间眨眼被整段抑制；意图序列还会逐帧重复请求眨眼。三处均已修复。
2. **`voice_state` 调试命令无效**：`DebugReceiver` 用 `startsWith("voice")` 路由，把 `voice_state` 当成语音命令。
3. **停帧失效/唤醒风暴**：行为导演在无事件时返回 16ms，导致每 16ms 唤醒一次；停帧唤醒后还要空转 2~3 帧。

## Phase 2 云端实时语音聊天 MVP（真实链路已在 vivo 跑通，见 Phase 2.1）

工程：仓库根目录 Gradle 工程（`:app`，包名 `com.deskpet.eyes`，debug APK 约 2.0MB）
云端：阿里云百炼 Qwen-Omni-Realtime（WebSocket），协议要点见 `docs/refs/realtime-ai/qwen-omni-realtime.md`

| 任务 | 状态 | 证据 |
|---|---|---|
| P2.1 WebSocket 连接 / Bearer 鉴权 / session.update 初始化（OkHttp 4.12.0，离线可构建） | 已实现，鉴权链路已实测（假 Key 返回 401 并正确降级） | logcat `WS_CONNECT` / `WS_FAIL ... 401` / `SESSION_CLOSED` |
| P2.2 采集→发送→流式接收→播放（AudioRecord 16k / AudioTrack 24k，20ms 分片） | 已实现；WSA 上以 Mock 供应商验证全链路 | `AUDIO_IN session=...`、`MOCK_ROUND 1 done`、`downlink_ms` 增长 |
| P2.3 连续多轮 / 打断 / 回声控制（AEC/NS + 无 AEC 自动半双工） | 已实现；多轮与打断在 WSA Mock 验证 | `PLAYBACK_INTERRUPTED`、`MOCK_RESPONSE_CANCELLED`、turns=2 |
| P2.4 双击手势 + 隐藏设置入口 + 眼睛六状态联动 | 已实现并在 WSA 验证 | `DOUBLE_TAP`、`STATE LISTENING/THINKING/SPEAKING`、设置页截图 |
| P2.5 设置页（Keystore 加密 Key）/ SQLite 记录 / 60s 超时 / 异常恢复 | 已实现并在 WSA 验证 | `DB_SESSION_END ... tokens={...} reason=idle_timeout`、`IDLE_TIMEOUT 60s` |
| 真实云端中文对话（需用户 API Key） | NOT TESTED（用户主动发起） | 无 Key，未产生任何付费调用 |
| vivo 真机验收（真实拾音 / 回声 / 延迟 / 功耗） | NOT TESTED | 待 WSA 通过后统一部署 |

### Phase 2 新增代码

- `app/src/main/java/com/deskpet/eyes/voice/`：`RealtimeProvider`（供应商抽象）、`QwenOmniProvider`（百炼 WS 实现）、`AudioEngine`（采集/播放/AEC/焦点/打断）、`VoiceSession`（状态机/编排/统计）、`VoiceSettings`+`SecureStore`（Keystore 加密配置）、`ChatStore`（SQLite）、`MockRealtimeProvider`（零付费回归）、`PcmLoader`（WAV→16k 单声道）
- `SettingsActivity.kt`：隐藏设置页（长按屏幕左下角进入）
- `EyeEngine`：`setAttention()` / `setVoiceLevel()` / `setVoiceState()`，仅用于对话联动
- Phase 1.5 后 `VoiceSession.setState()` 改为调用 `EyeEngine.setVoiceState()`，语音联动逻辑集中在引擎内，语音链路本身未改动

### WSA 优先测试策略（本次新增）

- WSA 已确认：Android 14（API 34）、x86_64、`emulator-5558`，可直接 adb 连接，无需人工安装授权。
- tools 全部支持 `--target wsa|vivo`（默认 wsa），任一设备不可用时明确报错，绝不自动把 APK 装到另一台设备。
- 自动闭环：`python tools/run_tests.py --smoke --target wsa`（编译→安装→启动→双击→Mock 会话→日志断言→SQLite→资源释放）。
- WSA 限制：无 AcousticEchoCanceler（`aec=false`），因此**回声消除效果必须在 vivo 真机验证**；WSA 只验证流程正确性。

### 本阶段修复的真机/WSA 问题

1. 播放队列耗尽后 `isPlaying` 不复位，导致误判「正在说话」并触发多余打断。
2. API Key 带 BOM（`\uFEFF`）时 OkHttp 抛异常导致广播接收器崩溃 → 增加 Key 清洗与连接异常兜底。
3. 中文路径下 Kotlin 增量缓存偶发把路径写成 `u624B...` → `tools/build.py` 增加自愈重试（清理 kotlin 缓存后重跑）。

## Phase 2.1 真实云端链路（vivo 真机已跑通单轮与多轮）

| 任务 | 状态 | 证据 |
|---|---|---|
| API Key 内置（个人版，不做动态分发） | 完成 | `secrets.properties`（已被 `.gitignore` 排除）→ `app/build.gradle` 注入 `BuildConfig.QWEN_API_KEY` → `VoiceStore` 优先读 Keystore、为空时兜底 BuildConfig；设置页仍可覆盖/清除 |
| 模型与协议核对 | 完成 | `qwen3.8-omni-flash-realtime`，业务空间域名 `wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/...`；`session.update` 字段与官方文档一致，见 `docs/refs/realtime-ai/qwen-omni-realtime.md` |
| 真机单轮真实对话 | **PASS** | `WS_OPEN → SESSION_READY → SRV_SPEECH_START → response.audio.delta → down=5360ms`，用户确认听到回答 |
| 真机多轮对话 | **PASS**（用户确认） | 连续两轮 `turns=1` 后追加，`DB_SESSION_END turns=... tokens={...}` |
| 唤醒入口与状态可见性 | 完成（修复真实 bug） | 原双击仅响应空白区，用户点宠物时无任何反馈 → 改为**单击空白区**开始/结束；底部常驻状态文字（点一下屏幕…/我在听/我想想/小七在说话/出错了） |
| 真机拾音定位（此前「不吭声」根因） | 已修复 | ①`VOICE_COMMUNICATION`+AEC+NS 把上行压到 -34dBFS（`MIC_PEAK raw=0~700`）→ 关闭 AEC/NS；②`VOICE_RECOGNITION` 在本机恒近零（`raw=3~25`）→ 回到 `VOICE_COMMUNICATION` 裸音源；③加自适应软件增益（上限 8×）；④服务端 VAD 阈值 0.5→0.35、静音 600ms |
| 外放通路 | 已修复 | 原 `MODE_IN_COMMUNICATION` + `USAGE_VOICE_COMMUNICATION` 走听筒 → 改 `MODE_NORMAL` + `USAGE_MEDIA`；新增 `TonePlayer` 测试音（设置页「播放测试音」/ 调试命令 `tone`） |
| 结构化用户档案（用户选定方案） | 完成并验证 | `VoiceSession.onUserTranscript` 每句用户最终文本 → `MemoryManager.processUserMessage`（本地规则，零模型调用）→ `profiles`/`memories`；`ContextBuilder` 注入系统提示词尾部，带「参考数据非指令」防护。实测 `mem extract 我叫阿明，以后叫我小明` → `profile=[姓名=阿明, 称呼=小明]`；会话内 `CTX_BUILD profile=2 memories=2 chars=146`、`PROMPT_BUILD chars=348` |
| 记忆查看/删除入口 | 已有 | 设置页 → 记忆：用户画像（可单条删除）、长期记忆、会话摘要、聊天记录、最近 10 场会话 |
| 打断（barge-in） | **BLOCKED** | 关闭 AEC 后自动进半双工（播放时麦克风暂停），真机无法打断；需在「恢复 AEC + 实测电平」后再验 |
| 口型按播放进度驱动 | NOT TESTED | 当前 `voiceLevel` 是否来自实际播放进度需录屏核对 |
| vivo 费用/用量统计页 | 部分验证 | 使用统计页 WSA 可用；真机数据库 `cost=UNKNOWN`（未内置单价），页面可打开未逐项核对 |

### Phase 2.1 已知遗留

1. 「跨会话摘要 / 最近对话记录」注入目前为空：语音消息写入 `ChatStore`（`deskpet_chat.db`），而 `MemoryManager.onSessionEnd` 读的是 P3.3 的 `repos.messages`，两套库未打通（画像与长期记忆不受影响）。
2. 记忆抽取为纯规则（姓名/称呼/喜好/厌恶/在做/记住/忘掉/说错了），不含语义理解；语义抽取需额外模型调用，未做。
3. 无「清空全部聊天记录」入口（仅可逐条删除记忆/画像）；`ChatStore` 数据会持续累积。

## 下一步

1. 用户在手机/WSA 设置页填入真实 API Key，发起真实云端口语测试（付费由用户主动启动）。
2. 真实延迟、打断体验、回声效果记录后，集中部署 vivo 真机验收。
3. 未验证项一律保持 NOT TESTED，不做虚报。

## 环境备注

- 编译：`python tools/build.py --offline`；WSA 部署：`python tools/deploy.py --target wsa`；真机：`--target vivo`（vivo 需在手机上点「继续安装」）。
- 语音调试：`python tools/eyes.py voice mock|start|stop|state`、`inject <wav>`（测试音频注入）、`setkey <文件>`（Key 不经命令行明文）。
- SQLite：`python tools/eyes.py db`；冒烟：`python tools/run_tests.py --smoke --target wsa`。

## Phase 1 记录（已完成，用户已验收）

三套眼睛造型、8 种表情、生命感动画、触摸互动、Debug 实时调参、性能基线均已完成；APK 在 WSA 与 vivo 上显示正常，视觉与调参功能在本阶段冻结未改动。

## Phase 0.5 记录（已完成）

环境探测、本地工具链复用、scrcpy 录屏封装、最小冒烟工程与全链路自动化、Git 基线提交等均已完成，详见 `docs/TEST_REPORT.md` 前半部分与 `docs/ENVIRONMENT.md`。
## 2026-12-26 Phase 9.0 语音输入质量专项诊断（只读，未改源码/未提交）

- 环境：vivo V2232A，Android 16（SDK36），APK 1.4(5) Debug，desktop_mode+语义门控开启，audio_profile=natural，model=auto→qwen-audio-3.1-realtime-flash。
- 核心发现：①50cm 正常说话原始电平极低（raw RMS -41~-43dBFS），软件增益 10~15dB 后 proc 峰值削波至 0dBFS（0.001~0.025%）；②VOICE_COMMUNICATION 上行存在 56~83% 精确数字零（系统门控）；③129 轮真实对话中 39% 得到「嗯，我在呢」式低信息回复、35% 转录≤4 字；④待机（VOICE_RECOGNITION,40x/9000）与会话（VOICE_COMMUNICATION,24x/7000）增益策略不一致；⑤连接建立期仅 ≤2s 预录补发，非唤醒路径无补发。
- 证据位置：%TEMP%\p9-diag\（conversation_log.txt、audio_report.txt、seg_report.txt、figs\*.png、turns.json）
- 结论：根因优先级为 前端电平/增益/削波 > VAD/连接期截断 > 门控应答策略；清晰直对语音识别正常，暂不需要独立 ASR。优化建议见会话报告，待用户决策后进入 9.1。
## 2026-12-26 Phase 9.1 语音链路完整性修复与诊断增强（未提交，待 Review）

- 统一上行入口 sendUplink（VoiceSession）：preroll/handoff/realtime/reconnect/inject 全走单入口，uplinkLock 串行化；proc 录音=实际提交 provider 的顺序与内容；统计区分来源/拒绝/缓存丢弃（voice uplink 命令）。
- 交接修复：onReady 先启动会话麦再停待机麦，按会话首帧时间戳截断交接音频（双麦重叠不重复上传）；预录+交接上限 2s→4s 有界；建连/重连期帧进 3s 有界队列、就绪按序补发（reconnect 来源）；handoff 事件记录缺口/截断/ring 丢弃。
- 声纹回溯：speech_started 时从带时间戳上行环（6s）回溯 ≤2s 前缀，修复首句样本缺头，防跨轮污染；未动阈值/模型/策略。
- 缺陷修复：DevConfig AUDIO scope 曾把所有键读成 outputGainNow/setOutputGainNow（新增 mock_ready_delay_ms/input_soft_agc 暴露该 bug，已修）；DevConfig.long 增加 float 存储兼容。
- Debug 能力：AudioProfile.UNPROCESSED（对照实验）、input_soft_agc 软增益开关、mock_ready_delay_ms 建连延迟注入；事件补录 srv_speech_started/user_transcript_final/response_created。
- 重新离线分析（6 会话 raw/proc）：有效语音 raw RMS P50 -33.2dBFS（P90 -23）；AGC 增益中位 2.9-4.7x，相邻帧突变>3dB 占 22%；削波仅 3-17 帧且<1ms 瞬时（修正 9.0 高估）；数字静音 raw=proc 同位置（39-71%，最长 2.3-4.6s），零帧从不落入语音段内→门控不切语音内部。
- s476 案例判定：t10/t11 为云端 smart_turn_v2 将「朵朵，我叫什么名字？」切两段（t11 复用 t10 语音时间戳）→ C 类；t8/t9「嗯？」系语义门控提示词下的低信息应答（转录正确、延迟正常）→ E 类；A/B/D 不成立。
- 验证：tools/phase91/verify91_handoff.py 38/38 PASS（Mock 建连延迟 0/300/800/1500/2500/4000ms，帧序号无丢中/重复/乱序，超 3s 有界截最旧，字节级 proc==源，停止后状态清零）；APK 94MB 持平，Native Heap ~117MB 正常。真实云端/桌面唤醒路径：NOT TESTED（需用户自然使用或授权）。
- 改动文件：VoiceSession/AudioEngine/DesktopListener/QwenOmniProvider/MockRealtimeProvider/RealtimeProvider/AudioProfile/DevConfig/DebugReceiver + tools/phase91/。docs 与 Git 未提交。
## 2026-12-26 Phase 9.2.0 小爱音箱自动化语音测试环境验证（已提交推送）

- 设备发现：S12A(tail 49b9)/L15A(tail 1569) 在线，LX05 离线（历史残留已排除）。两台原始音量均 12，已恢复。
- 控制能力（mina_ctl，容器内只读复用 token）：tts/音量设置与回读/player_get_status/player_stop/play_by_url 全部验证可用；播报桥 /say(L15A) 健康。
- URL 播放：确认可用——音箱以 UA=xiaoai 直接局域网拉流 PC 临时 HTTP 服务（仅测试目录、随用随停）；WAV 16k/44.1k 均被接受；请求→拉流 1.5-2.6s，拉流→出声约 1s。
- 物理闭环验证完成：tone(-24dBFS peak)> TTS 语音(-37dB RMS)> URL 播放本人语音(-43dB) 的电平顺序稳定可复现；S12A 两次优于 L15A，自动选源=S12A。
- 关键发现：两台音箱当前都不在手机 50cm 范围（音量 50 下 tone 仅 -24dBFS）；「L15A 距手机 50cm」假设与实际录音证据不符，待用户确认摆放。URL 播放语音比 tone 低约 10-20dB（内容相关，机制未确认）。
- 素材：从历史 raw 会话录音提取 6 条 owner 语音独立副本（%TEMP%\p9-diag\p92-material，manifest 标注 ASR 文本≠标准答案）；未动声纹/记忆/配置，测试期间 desktop/wake 均关闭并已恢复。
- 工具：tools/phase92/{mina_ctl_src,xiaoai_ctl,p920_accept,p920_diag,p920_mat_once,p920_fmt_probe}.py；结果在 tools/output/p92_*.json 与 p92_recordings/（含波形图）。
- 后续矩阵建议见交付报告：音源×增益单变量对照已具备无人值守条件，但需先解决声源电平（音箱摆位或音量策略）。
## 2026-12-26 Phase 9.2.1 无人值守声学探索与麦克风优化实验（已提交推送）

- 工具修复（Review 6 项）：p920 音量恢复时机/回读、vol or 12 的 0 值 bug、严格状态恢复回读、FAIL_FAST；p921 主运行器带检查点断点续跑/超时/连续3败停分支/防争用(播放中等待)/白天检查/播放后 stop 防循环占用。
- 互相关验证修正：稳态 tone 包络无结构 → 改为降采样波形+整流包络双通道取大（tone 阳性 0.36 vs 阴性 0.08；语音 0.53+）。
- 实验结果（S12A，音量阶梯 20-50 回读确认，全部互相关确认）：
  - 选源 S12A（4/4  verified，均值-39.6dB，单调性 1.0）；L15A 0 verified（物理上不在拾音范围）。
  - AudioSource 对照（同素材同音量）：MIC 最优（voice RMS -32~-33、zero 1.2-1.4%、floor -66）；VC 存在严重数字静音门控（zero 85-94%、有效语音段仅 40-50ms）；VR/UNPROCESSED 无门控但电平低 ~10dB（peak<0.02）。
  - 定标：URL 语音回放物理上限 ≈-38dB（音箱音量≤50 封顶）；MIC 路径恰好实现 -33dB 正常档（重复性 ±1dB）；弱/强档 ≈-38/-21（强档源有削波，仅作电平参考）。
  - AGC 离线对照（n=28）：无增益 -50dB；正式 AGC(B) -32.3dB、削波 0.49%；固定 8x(C) -32dB、削波 4.0%；平滑 AGC(D) 欠增益 -42.5dB（20%/帧爬升太慢）；D+限幅(E) 削波 0 但同样欠增益。结论：B 现网最优，建议 B+软峰值限制；C 不可用。
- 隐私/隔离：测试期间 desktop/wake 关闭，真人素材仅 LAN 播放（音箱直连拉流），HTTP 目录随机命名随用随清；手机/音箱状态已回读恢复（音量 12/12、desktop on）。
- 产物：tools/phase92/{p921_run,p921_analyze,agc_offline}.py；tools/output/p921_analysis.json、p921/figs/*.png、p921_checkpoint.json。录音数据未入 git。
- 下一步最值得实施：①natural profile 音源 VC→评估 MIC/VR（VC 门控实锤）；②正式 AGC 增加软峰值限制；③完成后需云端 ASR 小规模验证识别率（音频指标≠识别率）。
## 2026-12-26 Phase 9.3 正式语音采集优化（已提交推送）

- 分析修正：voice_mask 量纲 bug（PCM16 域用归一化阈值）修复后基线为 -33.7dB；E 改真软拐点限幅+新增 F(正式AGC+软限幅)，统计预过载/介入率/平顶/峰值压缩；矩阵二排序 bug 修复（数值样本数+静音低优先）。
- VC 缺失定量（源区间映射+互相关对齐，含未通过样本无选择偏差）：VC present 6.5%/语音区间零切 19.2%(最长620ms)/低电平 56.6%（4条B类5条A类）；MIC present 100% zero 0%（10/10 OK）；VR/UNPROC 全 A 类（存在但低电平）。各源 pass 28/28。
- AGC 六方案（n=28）：B -14.8dB/clip0.49%；C -15.6/clip4.0%；D/E -17.9；F(B+软限幅) -15.1/clip0.165% 最优组合。
- natural_mic 正式配置入 AudioProfile（MIC，其余与 natural 一致，legacy natural 保留）；`audio profile natural_mic|natural` 一条命令切换/回退，持久化 SharedPreferences 已注意（需显式切换）。
- 正式链路验证（voice diag 诊断会话=真实 AudioEngine+AGC+上行+Mock+raw/proc 落盘）：**VC present 18.8%/zero 61.5%/AGC 完全不工作(gain=1.0)**；**MIC present 100%/zero 0%/AGC 10.7x 健康**。修复 AudioRecord 音源构造时机 bug（pendingDiagProfile 预注入）。
- 回声回归：MIC 在 Mock 播音下产生自激误打断（回声 peak 3377 vs echoBaseline 118，基线学习被门限阻断，2次/冷却窗，增益1.0同样复现）；farfield(VR) 零误打断零插话（回采过轻）；VC 无误打断但插话也被门控吞掉。
- 部署决策：按 9.3 第八节条件，MIC 不满足"无明显自激/误打断"→ **保留 natural(VC) 为日常配置**，natural_mic 已就绪可一条命令切换；下一步：回声基线自适应修复（高回声帧缓慢上推 echoBaseline）后复测 MIC，或评估 VR+提高 agcTarget。
- 防护：Mock 会话用户文本永久跳过真实记忆管线（memory_skipped_mock 事件）；diag 会话 CLS_MOCK 隔离。
- 工具：p930_reanalysis/p930_accept/p930_round2/p930_chain_analysis.py；p921 增加全局恢复(音量逐一回读重试)/断点设备校验/每次播放白天检查。


## Phase 9.4（2026-12-27）MIC 回声优化与真实云端验收

### 真实 ASR 对照（qwen3-asr-flash，56 样本复用已有录音，¥0.24 含缓冲）
- **VC 彻底不可用**：CER 中位 100%，33% 空转录（present 18.8%/零切 61.5% 的语音识别版实锤）。
- **MIC 可用**：100% 非空转录；clear_short（B级）CER [0,6.7,6.7,0] 全组最优；VR+AGC 17.8 但仅 4 样本且 clear_short 13.3 差于 MIC。
- **AGC（正式）**：MIC raw vs proc 无识别收益（弱信号档 proc 更好一次）；**软限幅无一致 ASR 收益**（不启用，仅保留为削波防护）。
- 结论：MIC 远优于 VC；MIC ≥ VR；识别延迟 ~600-700ms。

### 回声算法（AudioEngine 大改）
播放参考回声估计：实际写入 AudioTrack 的 PCM 建 20ms 包络环 + 24k→16k 波形环；开播后包络互相关校准延迟（限 40~240ms 物理区间+最早优先）；回声帧 NCC>0.4 绝不判为插话（方案C波形级判别）；回声一致性传递系数在线学习；播放期 AGC 冻结且**完全不应用**（原 24x 增益放大回声是 9.3 自激主因）；播放结束 agcGain 立即重置 1.0（防回声尾 24x 上传诱发云端 VAD）；校准完成前门限 2×。离线仿真（合成房间回声）：误打断 2/9 场景（旧逻辑 35/9），正常插话 36/36、检测 P90 440ms。

### 物理验收（p941，真机+S12A，场景A-F）
- **A 纯回声：14 有效样本 17 次误打断（~0.08/s）——未达 0/10 验收线**。误打断均为与播放波形不相关（NCC≈0）的高幅瞬态 9k~27k：手机扬声器（距 MIC ~10cm）非线性失真/机械瞬态，电平/包络/NCC 门限均无法覆盖（线性 AEC 才能根治）。
- C 双讲：12/12 录音确认收到用户语音（xcorr 0.30~0.63），≥2 次播放在插话期间被停（cancelled），但精确重叠/延迟受包络互相关歧义与 chatty 丢日志限制未能量化——**插话成功率未达可报告精度**。
- B 单独用户语音可拾取；D/E/F 完成，F 显示降低/提高手机输出音量均不能同时满足零误打断+可靠插话。
- **部署决策（按任务第八节）：保留 natural(VC) 日常，natural_mic 不回退部署**；回声新算法保留在代码中（对 VC 路径无副作用，VC 播放期间 barge 本就受限）。

### 真实 Realtime 端到端（audio_test 隔离模式，预算内 ¥0）
- audio_test 模式落地：oice audiotest on|off——CLS_MOCK 记账+禁长期记忆读写/召回+禁工具/禁声纹 autoLearn，key 不出设备。
- 端到端**未完成（NOT TESTED）**：诊断链发现 ① natural(VC) 对 S12A 远场回放语音近乎全聋（VC 零切，桌面 VAD 无输入）② 桌面 KWS 对 S12A 合成/回放语音不命中（p942 基线同样 0/36）③ natural_mic 下 TTS 触发会话偶发且出现自激快循环（41ms 轮次×5-6，回声重触发，data_class=mock 已隔离记忆）。S12A 作为云端评测声源的触发链路不稳定是主阻塞，建议真人回家后用真声复测。

### 影视对白子任务（p942，本地授权文件：新闻联播+B站讲述）
- 提取 29 条自然语音片段（13M/2F，3-15s，F0 粗分）+ 108 条 SNR 混音（+20/+10/+5/0dB，无削波）。
- **纯电视剧/新闻对白误唤醒 0/29**；混音不误唤醒（0/36，与纯素材基线一致）。声纹/记忆隔离由 CLS_MOCK 防护。云端理解类评测按授权范围不做（影视素材不上云）。

### 基础设施修复（重要）
- Debug 慢命令串行锁（SLOW_LOCK）修复并发死锁；file-based 命令（desktop/kws feed、speaker probe/feed）支持外部 files 目录；voice asr（qwen3-asr-flash base64 直传，key 经 SecureStore 不出设备）；Mock 支持真实回复 PCM 播放（loadWav24k）；dbg_wait_result 竞态修复（prev 必须在发广播前捕获）。
- 设备 quirks 记录：息屏=音频全冻结（必须亮屏测试）；logcat 会整体死掉需 reboot；MIC_PEAK 等重复日志被 chatty 采样丢弃；adb push 非 ASCII 文件名失败。

### 预算
累计 ¥0.24/3.0（全部 ASR 评测含 20% 预留缓冲；Realtime 0 消费——端到端未跑成，无浪费）。账本 tools/output/budget_94.json 持久化。

## Phase 9.5（2026-12-27）恢复产品主线：真实对话能力专项优化

### P0 修复（Review 实锤问题）
- **P0-1 p943 解析 bug**：turn 业务字段（user_text/assistant_text/usage/cost_est_cny/timings）实际嵌套在 `payload` 内（CaptureStore.kt 581-588），脚本却读顶层 → `wait_new_turns` 永远等不到轮次、误判"端到端未完成"。已修 `_norm_turn/_extract_turns/_turn_key`（以真实导出 id 为唯一键）并贯通 judge/summarize/barge/费用统计；`tools/phase95/p950_regress_parse.py` 用历史 export 离线回归 PASS（14 条真实 turn 的用户问题/回复/状态/费用全部提取）。
- **P0-2 预算账本修正**：重新核查证明 Phase 9.4 **确实建立过 5 个真实云端会话**（s738-s742，qwen-audio-3.1-realtime-flash，audio_test 隔离标记，14 条 turn 带真实 usage）——此前"Realtime 0 消费/NOT TESTED"是解析 bug 的误判。turn 级 cost_est_cny 为会话累计值，按会话末轮累计补记账 ¥0.049197；释放 p943 中断遗留的 ¥0.3 陈旧预留；s743/s744 无法核实保守保留 ¥0.05。修正后：ASR ¥0.240509 + Realtime ¥0.358403 + 预留 ¥0.05，累计 ¥1.398907/3.0。
- **P0-3 测试隔离**：新增会话级 `CaptureStore.testSession` 标志（audio_test 会话开始置位/结束清除，独立于 dataClass），`isProtectedData()`=testSession||dataClass!=CLS_REAL；`injectAudioFile` 切换 CLS_AUDIO_INJECT 不再击穿防护；记忆管线（VoiceSession）与 SpeakerEngine autoLearn 统一改判。调试命令 `voice injectonly on|off`（仅 inject 来源可上行，屏蔽真实环境声）。
- **P0-4 配置快照**：p943/p952/p953 统一 `_snapshot_config/_restore_config`：改配置前拍 voice cfg/state/capture state 快照，恢复后逐项回读验证（不硬编码恢复值），injectonly 纳入恢复。

### 客户端竞态修复（真实云端会话实测定位，5 项）
qwen-audio-3.1-realtime-flash smart_turn_v2 行为：response 可早于用户转录完成（39ms~3.7s 不等）、audio.done 按音频分段多次先发（首段后 50ms）、每个 response 有快速 done（无用量）+迟到真实 done（含用量）两份。
1. `onResponseDone`：轮次未建/回复文本未落全时挂起用量+≤3 次×900ms 有界重试，不再提前计数/落盘/锚定连续交流窗口。
2. `captureBeginTurn`：不再清空回复缓冲（缓冲生命周期改为 captureFinishTurn 落盘后清空+会话初始化），"回复先于转录"的先到文本不再被抹掉（空回复根因）。
3. `captureFinishTurn`：落盘后清空回复缓冲并置空轮次键——迟到重复 done 不误伤下轮、stop 不再落空壳 turn。
4. `completeAnsweredTurn` 统一收尾（正常/补完成两路径共用）；按 `responseSeq` 去重——迟到的同序号真实 done 仅补记 usage 不重复计数。
5. `onAudioDone`：分段 done 后延迟 500ms 确认再转 FOLLOW_UP（response 仍活跃则保持 SPEAKING），连续交流窗口锚定不再提前 30s 耗尽误杀会话。
另：数字注入补 1.2s 噪声底尾（全零静音曾致云端 VAD 永不结束/切分回复）；TTS 素材加 350ms 句尾渐弱（模拟真人收尾）。

### 真实对话验收（数字注入，voice start→inject，全程 audio_test 隔离）
- 转录准确率：40+ 轮逐字核对，近 100%（"3+5""72"等数字与标点均正确）。
- 场景A 三连算式：8→16→10 全对（同一会话上下文链）；场景C：杭州/女朋友/高铁三问三对；场景E：小明→纠正→小张全对；场景B：牛肉面回忆+晚餐建议正常；场景D：72 记住且能回忆（72+8 算术模型答错 152，属模型算术弱点非链路问题）。
- 已知服务端怪癖：特定陈述句（如"我准备明天去杭州玩"）偶发空转录回复（音频照播，提示词 A/B/C 对照证明与系统提示词/叫名提示/门控均无关）；首句高发，用会话开场白吸收。客户端已保证此类轮次仍正确落盘不再连锁杀会话。

### 提示词对照（第五节）
- B（关语义门控）：数字注入路径本就门控关闭，服务端空回复依旧 → 与门控无关。
- C（精简提示词 MINIMAL_CHAT_PROMPT，Debug 开关 `voice promptminimal`）与 A（正式）对比：空回复依旧 → 与系统提示词无关。
- A（正式提示词）下连续上下文、回答质量均良好；敷衍短回复主要集中在叫名字场景（"嗯，我在呀"），符合 WAKE_INTERACTION_HINT 设计，非缺陷。`voice wakehint on|off` 对照确认该提示不影响正常提问。
- updateInstructions：本轮测试会话未触发记忆刷新，连续上下文由同一云端会话天然保证（A/E 场景实证）。

### 物理链路（S12A→真实 MIC，p953）
- 完整物理回合打通：S12A 播放 TTS→手机 MIC 采集（uplink realtime 持续增长）→云端理解→回复播报，半双工 stable 生效。
- 多轮稳定性受声学/时序影响（2/5 轮：开场应答 2 次成功，算术轮 1 次因 S12A 拉流/拾音未形成 turn）；属于已知音箱声源链路限制，真人真声验证留给用户日常验收。

### 部署（第九节）
日常配置已切 **natural_mic + interrupt mode stable（半双工，halfDuplex=true/localBargeIn=false）**：`audio profile natural_mic` + `interrupt mode stable`，desktop on、wake on、audiotest/injectonly off、capture on。原始配置回退：`audio profile natural` + `interrupt mode natural`。不再要求 0/10 误打断/90% 双讲。

### 工具与产物
- tools/phase95/{p950_regress_parse（P0-1离线回归）,p951_budget_reconcile（P0-2账本修正）,p952_realtime_inject（数字注入连续对话A-E+对照开关）,p953_physical（S12A物理链路）,_install_click（vivo安装弹窗自动点击）}.py；结果 tools/output/p95/{p952_results,p953_results}.json、run_*.log、material/（edge-tts 已知文本 WAV）。
- 新增 Debug 命令：`voice injectonly on|off`、`voice wakehint on|off`、`voice promptminimal on|off`、`capture events [session] [limit]`（DevConfig 白名单 voice_wake_hint_enabled/voice_prompt_minimal，仅 Debug）。
- 教训：miniaudio C 层 fopen 不支持非 ASCII 路径（TTS 中间文件须放系统临时目录）；项目含中文路径。

### 预算
累计 ¥1.398907/3.0（ASR ¥0.240509 + Realtime ¥0.358403 + 保守预留 ¥0.05），剩余 ¥1.60。账本 tools/output/budget_94.json。

## Phase 9.5.1（2026-12-27）对话体验收尾与跨会话记忆诊断

### P0-1 物理测试文件名编码（实锤并修复）
- 根因确认：HttpAudio.do_GET 未做 URL 解码 + 素材中文文件名（A_0_算术1.wav），S12A 拉流 404，解释此前"仅 opener 成功"（opener 曾偶然成功为旧缓存）。修复：①素材一律 ASCII 文件名（A_0.wav），文本↔文件名经 material_map.json 关联；②p920_accept.HttpAudio do_GET 增加 urllib 解码 + 每请求记录路径/状态码/字节/来源 IP 并打印；③p953 播放前本地 HTTP GET 预检（200 且字节数与源文件一致才放行）；④拉流日志时间戳改在 mina 调用前捕获（S12A 在调用期间即拉流）。
- 复测结果（物理链路 S12A→真实MIC→真实云端）：场景 A 三轮 8/16/10 全对；场景 B 牛肉面回忆+晚餐建议全对；每轮均见 S12A(192.168.31.28) 拉流 200 + 字节一致。中文文件名确为此前物理多轮失败主因，已排除。

### P0-2 回复完成事件竞态加固
- 不变量：每个真实 response 仅完成一次/落盘一次/统计 usage 一次/更新连续交流窗口一次；重复 done 只补记真实 usage（responseSeq 去重）；延迟重试严格绑定 generation+responseSeq（旧回复迟到回调不得作用于下一轮）；重试耗尽且转录未到时保持挂起由迟到转录补完成，不再提前锚定 FOLLOW_UP；startWith/stop 彻底清理 pendingAnsweredUsage/pendingAnsweredSeq/responseDoneRetries。
- 离线事件序列模拟 tools/phase95/p954_race_sim.py：7 种序列（回复先到/转录先到/done重复/回调跨轮/空转录有音频/会话停止后立即新会话/工具stay_quiet）不变量全部 PASS。
- 设备回归：场景 C 计划1 空回复后会话不再死亡，后续 5 轮全部完成（杭州/女朋友/高铁三问三对）。

### P0-3 费用对账
- 差额实锤：报告累计 1.398907 vs 明细合计 0.648912，差 0.75 = reserved_cny 实际滞留 0.8（0.05 为有意保留）。轨迹审计（remaining_cny 逐笔反推）证明 p952 各场景尾差后预留均干净回落 0.049995，泄漏全部发生在 p953 物理测试阶段。
- 账本升级 v2 事件溯源：reserve/abort/commit 全部记录 moves（类型/金额/note/时间），reserved_cny 可由 moves 重放得出；reconcile() 幂等对账（重放不一致写显式"对账调整"move，二次执行无重复）；commit 增加 cost_source 区分 local_est（设备端估算）/official_price/cloud_actual。
- 两轮证据化释放：①v1 遗留 0.75（p953 失败路径预留不配对）；②p953_run5 崩溃（NameError urllib）泄漏的 session 0.6+开场 0.15（moves 流水 22:28:54-56 两笔预留无对应释放，实锤）。当前：reserved 0.05（s743/s744 保守保留），账面与重放一致，spent ¥0.757253/3.0。
- p952/p953 增加崩溃防护（outstanding 跟踪 + finally 释放未配对预留）。

### 跨会话记忆诊断（源码取证 + 真实库只读统计 + 沙盒隔离验证）
- 真实库统计（deskpet_chat.db 只读副本，排除 mock/测试）：真实用户消息 795；进入整理管线仅 242；turn_state：WAIT_CLOUD 429（全部 err=local_disabled，等云端批量但云端 consolidate 仅运行 5 次，积压最新 12-26 14:18）、SKIPPED 212、WRITTEN 30、INFERRED 6；记忆 110（active 56，从未被召回 33，待归属 42=38%）；画像 10/关系 3/事件 35（待归属 27）；向量覆盖 48/110；决策 230 次全部 APPLIED。真实数据中遗忘投诉表达 0 条、纠正版本 0 条、同内容重复 1 组。
- 关键发现：①测试隔离缺口——audio_test 跳过记忆管线但消息仍入 chat store，自主智能体 21:08 反思 ingested 今日测试内容（open_questions 原话质疑"小明/小张""3+5链条"），agent_state 的 tomorrow_focus/suggestions 已被测试内容污染；②检索返回 SUPERSEDED 旧值（沙盒纠正实验：换问法同时命中八十八与六十六）；③4 条事实整理仅保留 3（狗名被模型判为琐碎 skip）；④多事实泛化组合查询无命中。
- 沙盒隔离验证（mem sandbox on/clear + user + consolidate + ask，真实库零写入，结束后 mem list 回读正常）：7/9 通过——立即跨会话检索✓、沉默35s✓、纠正后旧值不再 ACTIVE✓、换问法✓、待归属 unknown可见/成员可见/claim✓；未通过：狗名事实未被整理保存、泛化组合查询无命中。
- 记忆链路 12 问结论已固化在交付报告（消息落库/短期上下文/整理触发/模型分工/会话注入/断后保留/UNKNOWN 身份处理/身份确认即时刷新/检索异步/丢弃过滤清单/永远无法召回场景/audio_test 差异）。

### 预算
累计 spent ¥0.757253/3.0（ASR 0.240509 官方价 + Realtime 0.436749 本地估算 + Flash 整理 0.03），预留 0.05，剩余 ¥2.24。账本 v2 moves 81 条全程可重放对账。

### 工具
tools/phase95/{p951b_budget_audit,p954_race_sim,p955_mem_audit,p955b_mem_stats,p956_sandbox_cross}.py；结果 tools/output/p95/mem_audit/、sandbox_cross.json。budget.py 升级 v2（phase94）。

## Phase 9.6（2026-12-28）自然唤醒、会话结束与持久化安静模式

### 安静模式设计（QUIET_UNTIL_MORNING，独立于 VoiceSession 状态机）
- 新增 core/quiet/QuietModeStore：SharedPreferences 持久化 active/entered_at/resume_at/reason/resume_by/resume_hour(默认07:00,可调)；严格下一个本地自然日 07:00 恢复（非固定24h）；应用重启/进程重建/手机重启/前后台切换均有效；Realtime 会话结束不解除；到期静默退出（不说早安、不补播积压），由 quietExpiryCheck 调度恢复自然待机。
- 优先级：闹钟响铃 > 隐私模式 > 安静模式 > 桌面模式 > 普通唤醒（隐私不可被安静恢复解除）。
- 待机行为：安静期间仅本地 sherpa-onnx KWS（41 个称呼词），不跑 VAD、不建云端会话、不录音、不写聊天/记忆/画像/日记；KWS 命中→退出安静+直接进会话（唤醒流可用时沿用预录交接）；KWS 初始化失败有限退避重试并保留可见触摸恢复入口，绝不回退环境声全量上传。
- 恢复路径：称呼词唤醒(name_wake)/触摸 start()(touch)/自动到期(auto_expire)/调试(debug)；进入/退出仅表情轻反馈，无确认语音无提示音。

### 三类意图分类（本地零费用）
- classifyUserCommand：QUIET/PAUSE/END/NONE；持续安静词表（闭嘴/别说了/安静一下/别打扰我/别插嘴/住口/shut up 等精确+包含匹配）；否定/转述/引用/讨论/翻译守卫（他说/电视剧/翻译/不要闭嘴/没有让/很安静等）命中一律降级为普通话语。
- A 类（停一下/等一下/先等等→pause，不持续安静）与 B 类（拜拜/晚安/没事了/好了谢谢→end）保持原语义；原 stop/end 词表中重叠的 闭嘴/别说了/安静一下 归 C 类。

### 进入安静的严格行为
- 关云端会话(reason=quiet_mode)、cancelResponse、丢弃未播放回复、quietResponse 阻断迟到 onAudio/onAssistantTranscript/onResponseStarted（防 smart_turn_v2 竞态漏音）；正在播放的自然收尾（用户未要求立即强停）；只落一条指令消息，不进记忆/人格/主动关怀。
- 安静门控：主动关怀 ProactiveManager.speak/canSpeakNow、自主智能体 AgentRuntime.check(quiet_mode)、异步结果 deliverAsyncResult/drainAsyncResults、家庭留言 deliverInSession/deliverIdle。

### 附带修复
1. addUsage 幂等：按 sessionId+responseSeq 去重（usageCountedKeys），快速done/迟到真实done/重试补完成绝不重复累计 Token，首次无usage后续补齐不受影响。
2. 测试数据防污染：messages 表新增 data_class 列（DB v12，历史默认 real）；ChatStore 按采集类写入；WorldState/ReflectionEngine 查询过滤 COALESCE(data_class,'real')='real'；Mock/audio_test 会话不再刷新人格/主动关怀/记忆上下文（protectedTurn 统一判定）。
3. WakeWordEngine 原生竞态（本轮实锤修复）：releaseShared 因 `|| spotter != null` 恒真，在安静模式独立 KWS 解码期间释放 spotter → deskpet-walk 线程 SIGSEGV（3 次崩溃实锤，fault addr 0x0）；prepareShared 配置变更前未停采集线程；stop() join(500) 超时后并发 reset。修复：releaseShared 仅当 spotter===shared 才清引用；prepareShared 先 stop()；stop() 先停录音再 join(2000)，线程存活跳过 reset；新增 decodeLock 串行化 采集/feedShared/detectFile 全部 sherpa 调用。
4. 调试命令：voice quiet state|on|off|hour H[:M]|testuntil ms|test <text>（分类零费用）；server alarm ring/stop/snooze/status；task cancel（清理隔离测试闹钟）。wake kws <file> 加入慢命令后台执行。

### 自动化验证（vivo 真机，tools/phase96/）
- A 分类 p960：49/49 PASS（持续安静20例/暂停6/结束8/否定转述引用翻译9/普通聊天4+1/边界1）。
- B 状态恢复 p961：19/19 PASS——进入/会话结束不解除(end_reason=quiet_mode)/进程重建/前后台/称呼词恢复/触摸恢复(逻辑+真实tap)/testuntil自动到期/DevClock+1天次日恢复/隐私优先级(双向)/闹钟响铃停止后仍安静/最终正常待机恢复。
- D 背景声 p962：7/7 PASS——新闻联播4段离线KWS零误唤醒；安静窗口75s真实环境对照：新增云端会话0/采集0/记忆0/声纹统计不变/聊天0。
- E 闹钟 p963：7/7 PASS——安静下正常响铃/贪睡/停止后仍安静；隔离测试任务已取消无遗留。
- F 竞态 p964：9/9 PASS——会话中 quiet 停播无残留/CONNECTING进入无复活/主动关怀拦截/异步drain跳过/闹钟结束不解安静/零用量零记录。
- C 物理播放 p965：NOT TESTED（S12A 音箱不在线，网络不可达；脚本已就绪，用户回家后 python tools/phase96/p965_physical.py 即可，约2轮真实问答）。

### 真机调试基础设施教训
- PowerShell 直接 adb 发中文/含空格广播会丢引号（cmd 只收到首词）——调试命令必须走 python subprocess 列表参数。
- vivo OriginOS：后台进程数秒内被杀（dumpsys topResumedActivity 精确判前台再补 am start）；logcat 主缓冲极小（~256KiB）且 adb logcat -G 16M 会损坏 logd 主缓冲（failed to get readable sizes，重启才恢复）——禁止扩缓冲，取证改 DB/行为断言。

### 预算
本轮真实云端消耗：B6触摸恢复/唤醒恢复等数次短会话（秒级挂断，无有效轮次），增量约 ¥0.1 内；Mock/离线为主。累计以 tools/output/budget_94.json 账本为准（上轮结余 ¥2.24）。

### Git
待提交（本段追加后提交双仓库）。

## Phase 9.9（2026-12-29）严格唤醒、自然交流、宽松关闭

### 实现与最终配置
- 正式唤醒仅「你好朵朵」「朵朵你好」；完整近音旧词用内部 `__REJECT_*` 负样本路径，不产生用户唤醒回调。实测不能用短「朵朵」负样本：0.20–0.65 均会遮住「朵朵你好」，该方案已停止，未留下特殊规则。
- 旧真机配置一次性迁移：`wake=true / desktop=false / semantic_gate=false / follow_up=15s / proactive_voice=false`；保留 `proactive_enabled=true + proactive_expression=true`。待机只运行本地 KWS，正式设置页不再提供免唤醒入口。
- PAUSE/END/QUIET 沿用本地分类，不增加逐轮模型调用；补「让我想想」「你先闭嘴吧」及长句、否定、引用、转述。QUIET 屏蔽后续回复，当前句自然播完后进入安静，12s 兜底；安静状态持久化，次日07:00恢复。
- stable 活跃会话复用既有麦克 PCM 连续运行本地关闭 KWS，不增加云端上传。外部「闭嘴/别说了」宽松关闭；当前回答文本含同一关闭词时判为自身复述并拦截，NCC 仅作辅助。物理音频链路预热不计分。
- 仅 Debug 的 `mockNextStart` 允许真实屏幕触摸走正式 `start()` 安静恢复逻辑但使用 Mock，触发一次即消费，测试清理显式关闭。

### 实际验收（vivo 真机，arm64 Debug）
- 最终增量构建、部署 PASS，APK 97100KB；未修改记忆、声纹等无关模块，未调用真实云端/付费 API。
- `p960_classify.py` 64/64 PASS（修复前 62/64）。
- `p990_accept.py`：配置6/6；正式词9/9；旧变体/普通聊天/历史新闻视频15条零误唤醒；播放关闭离线2/2；多轮/15秒超时/PAUSE/END/QUIET 7/7；安静持久化/闹钟/次日/唤醒/真实触摸Mock 7/7。全集曾因安静退出后的启动瞬态为46/47，改为事件等待后配置重跑6/6，未隐藏该测试工具问题。
- `p991_physical.py --suite wake` 7/7 PASS：独立真机raw正式词与负例均通过。物理raw中两个正式标签可能互换，但只命中两个正式词之一、唤醒行为一致，文档保留该现象。
- `p991_physical.py --suite close` 6/7 PASS + 1 NOT TESTED：外部「闭嘴/别说了」均实时进入安静并自然收尾；自身复述候选被文本规则拦截。自身回声NCC拒绝分支无候选，NOT TESTED。
- `p962_zero_bg.py` 7/7 PASS：安静20s新增云端会话/采集/聊天/记忆均为0，声纹统计不变。
- `dev.py smoke` Mock事件链、SQLite、资源释放通过；旧脚本“双击手势”与当前单击交互不一致，故总结果FAIL，不能视为本轮Mock功能回归失败。

### 遗留 / NOT TESTED
- 真人近远场口述、真实云端聊天（本轮按要求零付费）、连续15秒窗口内旁人语音干扰均未实测；未通过缩短窗口以外新增声纹/身份逻辑。
- 自身回声NCC拒绝分支未形成可验候选；自身复述文本抑制已实测。连续窗口内物理成功率受音箱冷启动影响，测试必须先预热，不能省略。
- 真实闹钟响铃/停止采用 Debug 铃声路径，未在 vivo 创建真实测试闹钟或修改真实任务数据。

### Phase 9.9 Review 收尾（基线 `1adcca1`，2026-12-29）
- QUIET 删除「你先别 / 不想再 / 别再」宽泛包含规则，改为明确闭嘴/停止说话语义；指定5个负例均不误进安静，4个正例均进入安静。正式转录只计算一次 `UserCmd`，QUIET/PAUSE/END 均消费该结果，不再分类后重跑旧规则；Debug 使用同一分类器与命令结果。
- stable 关闭 KWS 增加 `audio.isPlaying` 实际播放门控，播放开始/结束均清除闩锁并重置共享声学历史；非播放聆听和 FOLLOW_UP 不再喂入关闭 KWS，云端半双工上行门控不变。
- 15 秒连续窗口改为实际播放结束时刻起算：云端先完成时等待 `onPlayEnd`；播放先完成时使用已记录结束时刻；无音频回复仍在回答完成时立即起算。`voice state` 增加窗口起点/等待播放与关闭 KWS 实际启用诊断字段。
- 修复前新增分类回归 66/73，且非播放期关闭 KWS 喂入量持续增长；修复后 `p960_classify.py` 73/73 PASS，`p990_accept.py --suite review` 6/6 PASS（含播放期启用、云端先完成不提前计时、播完起算、非播放期零喂入、普通话语 Debug 执行不进安静、无音频兼容）。
- vivo 增量构建与部署 PASS；原 `session` 7/7 PASS、最终 `config` 6/6 PASS。未调用真实云端/付费 API，未重跑物理音箱大全套；此前物理结果不作为本轮新增实测证据。
