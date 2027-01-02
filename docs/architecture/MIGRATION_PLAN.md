# DeskPet V2.0 模块化迁移计划

更新时间：2027-01-02
当前阶段：R2 已完成（PHYSICAL_PASS），R3 待建立独立契约

## 1. 基线冻结

- 源码基线：`0e409557c7d9f1be3e69055e57de6fd2b3e57bb7`。
- 保留当前 `applicationId`、包名/FQCN（首批）、Manifest 协议、数据库名/schema、模型资产、音频算法和开发证据。
- 本轮不拆 `VoiceSession`，不修改记忆识别策略、Realtime/VAD/KWS/AGC 算法，不修复 WF-1～WF-6，不调用真实付费云端。
- R0 当时仅静态盘点、构建测试为 NOT_TESTED；R2 已按门禁取得迁移前行为基线并完成迁移后独立、全量、AGC 与 vivo Mock 验证，未覆盖场景仍为 NOT_TESTED。
- 未找到用户提到的 `deskpet-audio-core.patch`，因此没有可参考或可应用的补丁，也不会从其他位置盲目恢复。

## 2. 阶段路线与准入/退出

| 阶段 | 目标 | 主要退出条件 | 当前状态 |
|---|---|---|---|
| R0 | 全量盘点、功能地图、依赖与基线冻结 | 五份架构文档反映真实源码；保护项、路径和未测项明确；独立提交 | 完成，提交 `8759746` |
| R1 | 模块职责、目录、接口与依赖规范 | 每项能力唯一所有者；目标依赖无环；R2～R8 清单、验收和回退可执行；独立提交 | 完成，提交 `d17119d` |
| R2 | 首批低耦合纯 Kotlin 拆分 | 独立模块编译与单测、app 全量 JVM、AGC 回放、构建及必要 vivo Mock 回归通过；gate verdict 有证据；独立提交 | **完成，attempt 4 PHYSICAL_PASS；回滚点 `d17119d`** |
| R3 | 记忆系统独立化 | 正式记忆逻辑可通过纯文字在隔离数据库上独立测试；支持提取、整理、检索、纠正、遗忘；不动语音/UI；真实数据只读保护 | pending |
| R4 | 对话系统独立化 | 文字与 Realtime 音频共用明确会话端口；模型可适配；现有端到端语音不回退 | pending |
| R5 | 音频、唤醒、声纹和语音链路独立化 | Android 设备边界与纯算法分离；KWS/声纹/统一时间轴/AGC/FIFO 真机回归 | pending |
| R6 | 人格、情绪、BoopFace 与显示独立化 | 状态输入与渲染输出明确；201 冰透蓝、125%、3D 与动画真机视觉回归 | pending |
| R7 | 工具、提醒、任务与自主行为独立化 | 工具、调度、提醒和自主行为可独立测试；幂等/预算/隐私/恢复不回退 | pending |
| R8 | 全量集成与 V2.0 验收 | 全量构建、JVM/Python、vivo 物理、必要真实云端及最终场景按既有标准验收 | pending |

每个阶段必须单独记录：状态、模块职责、允许修改范围、迁移文件、实际依赖、验收命令、原始证据、Git 提交和回退方式。任何 FAIL/BLOCKED/NOT_TESTED 均保留，不能通过重跑或文档改写消除。

## 3. R2 首批实际迁移与范围约束（已完成）

### 生产文件（内容保持不变，只改变物理所有权）

1. `modules/audio/src/main/java/com/deskpet/eyes/voice/SoftwareAgc.kt`（225 行）
2. `modules/audio/src/main/java/com/deskpet/eyes/voice/OrderedUplinkBuffer.kt`（269 行）
3. `modules/audio/src/main/java/com/deskpet/eyes/voice/WakeHandoffBuffer.kt`（76 行）
4. `modules/audio/src/main/java/com/deskpet/eyes/voice/AudioFrameMetadata.kt`（23 行）

### 必须同步的测试与 CLI

- `SoftwareAgcTest.kt`、`OrderedUplinkBufferTest.kt`、`WakeHandoffBufferTest.kt`、`AgcReplayCliTest.kt`、`AgcReplayCli.kt`。
- 预计 23 项既有测试（8 + 11 + 3 + 1），实际数量以 JUnit 输出为准。
- `AgcReplayCli` 调用 `SoftwareAgc.readSample` 的 internal 可见性，因此必须与生产实现放入同一 Kotlin 模块，不能只做文件复制或改成另一套算法。
- `AudioTiming`、`ResponseLifecycle` 有 app 内 internal 使用，首批排除，避免把会话并发问题混入低耦合迁移。

### 实际构建方案（已落地）

只新增 `modules/audio` 一个 Kotlin JVM 模块，保持原包名 `com.deskpet.eyes.voice` 与 public API；`:app` 依赖该模块。Android `AudioEngine` 暂留 app，R5 再决定 Android 音频库边界。不新增另外 15 个 Gradle 模块。

## 4. 路径与兼容维护清单

迁移前后必须逐项核对：

- `settings.gradle`、根 `build.gradle`、`app/build.gradle` 与 Java/Kotlin 17 配置。
- `tools/run_jvm_tests.py`：两模块编译、测试发现和直接 JDK 执行 classpath。
- `tools/dev.py`：`SOURCE_ROOTS`、源码摘要、构建/部署任务上下文。
- `tools/p107_agc_replay.py`：生产算法路径和 CLI 运行 classpath。
- `tools/p107_review_package.py`：迁移后审查白名单；历史证据只读保留。
- `tools/build.py`：增量输入与缓存自愈是否需要识别新模块，按实际代码最小修改。
- 包名、广播、Manifest、assets、jniLibs、数据库及 Debug 命令保持兼容。

## 5. 门禁与验证顺序

1. 新建独立 R2 契约，明确唯一假设、允许改动、固定配置、验收命令、证据目录、恢复与零云端预算。
2. `gate start` 后先执行带任务上下文的迁移前构建和原 JVM 测试。
3. 新增架构验收驱动：先运行真实既有行为测试，再检查四个实现的独立模块所有权。迁移前行为应通过，但所有权检查必须以预定 `R2_AUDIO_CORE_OWNERSHIP_MISSING` 非零退出，形成有效红测；缺依赖/编译错误不算红测。
4. `gate red` 保存原始输出后才迁移；红测后不修改验收定义或固定配置。
5. 迁移后 `gate local`：同一验收转绿，并运行独立模块测试、app 全量 JVM、AGC 回放、Python/门禁相关回归及差异检查。
6. 构建、部署、设备测试统一通过 `dev.py --task ... --attempt ...` 或 gate 注入上下文。真机优先 vivo + Mock，云端预算 0。
7. `gate physical` 仅执行契约固定的零云端真机命令；随后 `gate verdict`。任何源码、配置或验收指纹变化都需重新评估失效状态。

**R2 实际结果**：attempt 1 因构建/worker 环境问题 BLOCKED，attempt 2 因把 process_ns 纳入 CSV 哈希比较而 FAIL；attempt 3 的模块与 AGC 验收通过后发现门禁自测环境污染。attempt 4 仅修复该测试隔离，最终 local 16/16 门禁自测、独立 23/23、app 构建通过，AGC 8 个 WAV 逐字节一致及 2,112 行帧字段一致（仅排除 process_ns），vivo Mock 8/8 场景 PASS，verdict=PHYSICAL_PASS/PASS。全套 68 项 JVM 仍只有迁移前已存在的 AudioTimingTest `total=480 remaining=300` 失败，未计入 R2 通过项。物理门两次环境/前提失败亦保留：沙箱写权限与 reconnect_max=0；临时设为 3 后回归通过并恢复原值 0。详见 `REFACTOR_PROGRESS.md` 和各 attempt 原始输出。

## 6. 回退策略

- R0/R1 是文档提交，可分别用对应提交的父提交恢复文档，不影响生产。
- R2 以迁移前 Git 提交为代码回滚点；回退应恢复根/app Gradle、四个生产文件、五个测试/CLI 和工具路径，不触碰 `task_contracts`、`.dev/task_gate`、`tools/output/task_gate` 历史证据。
- 不使用 force push，不覆盖远端历史，不删除真实数据库、声纹、录音或模型资产。
- 若 R2 引入行为差异，先保留证据并回退最小迁移改动；WF 原故障不得借回退或重构标记为已修复。

## 7. R1 逐阶段迁移清单与允许范围

### R2：只证明纯 Kotlin 所有权迁移可行

- 允许：第 3 节四个生产文件、五个测试/CLI、`:modules:audio` 构建文件、根/settings/app Gradle 及已列兼容工具。
- 禁止：`VoiceSession`、`AudioEngine`、`AudioTiming`、`ResponseLifecycle`、记忆/模型策略、assets/JNI/DB、WF 契约与证据。
- 验收：有效架构红测 → 同测试转绿 → 独立/全量 JVM → AGC 回放 → app 构建 → vivo Mock 固定物理回归 → verdict。
- 回退：恢复 R2 前代码提交；保留新契约和原始证据。

### R3：记忆独立化

- 调查/迁移候选：`core/memory` 14 文件、`core/data` 的记忆表与 Repository、`LlmGateway`/本地模型适配、`memory_manager_system_zh.txt`、VoiceSession 的记忆调用点。
- 允许范围：仅为记忆所需的 model/storage/platform 端口与适配、纯文字测试入口和隔离数据库；不得顺带迁移整个会话。
- 验收：正式逻辑的文字提取、整理、检索、纠正、遗忘端到端；Mock 默认零费用，真实模型按独立预算；原数据库升级只读兼容；语音相关既有 JVM/设备回归。
- 回退：恢复原 app 记忆实现与资源路径，隔离测试库随测试环境删除，不触碰真实数据库。

### R4：对话独立化

- 候选：VoiceSession 会话职责、RealtimeProvider/Qwen/Mock、VoiceModels/Settings/ModelRouter、DesktopListener、ResponseLifecycle、ChatStore。
- 允许范围：文字输入与 Realtime 音频输入端口、会话状态/工具/记忆端口和 Provider 适配；音频设备实现仍按 R5 边界处理。
- 验收：文字会话独立、Mock Realtime 事件/取消/乱序、现有 Realtime 端到端与 WF 新 attempt；不得把旧语音故障计为重构回归。
- 回退：恢复 app 原会话组装和 Provider 路径，保留新增独立测试证据。

### R5：音频/唤醒/声纹

- 候选：AudioEngine、AudioTiming/Profile、DuplexProbe、TonePlayer、WakeWordEngine、SpeakerEngine/轮次协调、身份资料边界、KWS/CampPlus assets 和 sherpa/ORT JNI。
- 允许范围：Android 设备适配与纯算法边界、ABI/资源所有权；冻结算法参数和识别策略，除非另有故障任务。
- 验收：JVM + PCM 回放 + vivo KWS/声纹/播放隔离/关闭词/统一时间轴，WSA 不替代真机专属结论。
- 回退：恢复 app 音频资源与 JNI 路径，保留数据库和声纹不变。

### R6：人格/表情/显示

- 候选：core/persona、engine、EyeView/BoopFaceView/PresenceOverlayView、BoopFace assets 与 VoiceSession 状态接线。
- 验收：人格状态/成长测试、表情轨迹、WebView bridge、截图/录屏、201 冰透蓝/125%/3D 和动画真机检查。
- 回退：恢复原视图与 assets 相对路径，人格数据库不降级清写。

### R7：工具/调度/自主行为

- 候选：core/tools、core/assistant、core/tasks、core/agent、core/proactive、server 闹钟与 ServerClient 业务协议。
- 验收：Mock 工具、隐私分流、预算、假时钟、任务幂等、离线/重连/重启、响铃抑制、主动动作边界和 vivo 物理提醒。
- 回退：恢复原 ServerClient/任务接线；不得删除服务器或本地真实任务数据。

### R8：集成验收

- 对全部模块执行编译、依赖无环、全量 JVM/Python、资源/ABI/DB 升级检查及 vivo 物理回归。
- 真实云端只在既有授权和预算内另建 campaign；最终 A～H、20 轮、记忆一致性、模型对比与唤醒矩阵按冻结分母验收。
- 回退以各阶段提交为边界，R8 不通过时不得把此前局部 PASS 外推为 V2.0 完成。

## 8. R3 具体执行预案（R2 收尾按实际结果再冻结契约）

1. **建立调用地图**：从 `VoiceSession`、`MemoryDecisionSystem`、`MemoryConsolidator`、`ContextBuilder` 和 `MemoryActivity` 记录公开入口、Android/DB/模型依赖与写操作；不先改策略。
2. **定义最小端口**：只抽实际使用的记忆文本命令/查询、存储、模型、时钟和 ID 能力；业务数据类保持唯一，接口数量由调用点决定。
3. **先建文字红测**：在不启动麦克风、扬声器、Realtime 和 UI 的入口中，用隔离 DB + Mock 模型覆盖提取→整理→检索→纠正→遗忘，证明迁移前缺少独立所有权或独立入口，而不是用编译错误当红测。
4. **迁移权威实现**：优先纯 Kotlin 决策/规则，再接 storage/model 适配；app 与文字入口注入不同外部适配但调用同一正式记忆核心。
5. **数据兼容**：复制或构造临时测试库，固定 schema/迁移测试；vivo 真实库只读，破坏性写入仅限 WSA 且 `--allow-destructive`，但 R3 默认不需要。
6. **分级验收**：JVM/隔离集成 → app 全量回归 → vivo 只读兼容与语音 Mock → 用户授权后进行最小真实模型文字测试，记录模型、prompt 摘要、结果与费用。
7. **完成条件**：文字入口不加载语音/UI 即可运行正式逻辑；没有第二套算法；既有记忆数据库、提示词、纠正/遗忘和人格关联不回退；独立提交和回退点完整。
