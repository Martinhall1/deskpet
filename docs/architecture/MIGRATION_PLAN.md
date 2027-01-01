# DeskPet V2.0 模块化迁移计划

更新时间：2027-01-01
当前阶段：R0 完成静态盘点，R1/R2 待执行

## 1. 基线冻结

- 源码基线：`0e409557c7d9f1be3e69055e57de6fd2b3e57bb7`。
- 保留当前 `applicationId`、包名/FQCN（首批）、Manifest 协议、数据库名/schema、模型资产、音频算法和开发证据。
- 本轮不拆 `VoiceSession`，不修改记忆识别策略、Realtime/VAD/KWS/AGC 算法，不修复 WF-1～WF-6，不调用真实付费云端。
- R0 基线构建和测试尚未运行，状态 **NOT_TESTED**；R2 契约启动后先取得迁移前构建与行为基线，再允许迁移。
- 未找到用户提到的 `deskpet-audio-core.patch`，因此没有可参考或可应用的补丁，也不会从其他位置盲目恢复。

## 2. 阶段路线与准入/退出

| 阶段 | 目标 | 主要退出条件 | 当前状态 |
|---|---|---|---|
| R0 | 全量盘点、功能地图、依赖与基线冻结 | 五份架构文档反映真实源码；保护项、路径和未测项明确；独立提交 | 静态盘点完成，待提交 |
| R1 | 模块职责、目录、接口与依赖规范 | 每项能力唯一所有者；目标依赖无环；R2～R8 清单、验收和回退可执行；独立提交 | pending |
| R2 | 首批低耦合纯 Kotlin 拆分 | 独立模块编译与单测、app 全量 JVM、AGC 回放、构建及必要 vivo Mock 回归通过；gate verdict 有证据；独立提交 | pending |
| R3 | 记忆系统独立化 | 正式记忆逻辑可通过纯文字在隔离数据库上独立测试；支持提取、整理、检索、纠正、遗忘；不动语音/UI；真实数据只读保护 | pending |
| R4 | 对话系统独立化 | 文字与 Realtime 音频共用明确会话端口；模型可适配；现有端到端语音不回退 | pending |
| R5 | 音频、唤醒、声纹和语音链路独立化 | Android 设备边界与纯算法分离；KWS/声纹/统一时间轴/AGC/FIFO 真机回归 | pending |
| R6 | 人格、情绪、BoopFace 与显示独立化 | 状态输入与渲染输出明确；201 冰透蓝、125%、3D 与动画真机视觉回归 | pending |
| R7 | 工具、提醒、任务与自主行为独立化 | 工具、调度、提醒和自主行为可独立测试；幂等/预算/隐私/恢复不回退 | pending |
| R8 | 全量集成与 V2.0 验收 | 全量构建、JVM/Python、vivo 物理、必要真实云端及最终场景按既有标准验收 | pending |

每个阶段必须单独记录：状态、模块职责、允许修改范围、迁移文件、实际依赖、验收命令、原始证据、Git 提交和回退方式。任何 FAIL/BLOCKED/NOT_TESTED 均保留，不能通过重跑或文档改写消除。

## 3. R2 首批候选与范围约束

### 生产文件（内容保持不变，只改变物理所有权）

1. `app/src/main/java/com/deskpet/eyes/voice/SoftwareAgc.kt`（225 行）
2. `app/src/main/java/com/deskpet/eyes/voice/OrderedUplinkBuffer.kt`（269 行）
3. `app/src/main/java/com/deskpet/eyes/voice/WakeHandoffBuffer.kt`（76 行）
4. `app/src/main/java/com/deskpet/eyes/voice/AudioFrameMetadata.kt`（23 行）

### 必须同步的测试与 CLI

- `SoftwareAgcTest.kt`、`OrderedUplinkBufferTest.kt`、`WakeHandoffBufferTest.kt`、`AgcReplayCliTest.kt`、`AgcReplayCli.kt`。
- 预计 23 项既有测试（8 + 11 + 3 + 1），实际数量以 JUnit 输出为准。
- `AgcReplayCli` 调用 `SoftwareAgc.readSample` 的 internal 可见性，因此必须与生产实现放入同一 Kotlin 模块，不能只做文件复制或改成另一套算法。
- `AudioTiming`、`ResponseLifecycle` 有 app 内 internal 使用，首批排除，避免把会话并发问题混入低耦合迁移。

### 初步构建方案（R1 决策后生效）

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

## 6. 回退策略

- R0/R1 是文档提交，可分别用对应提交的父提交恢复文档，不影响生产。
- R2 以迁移前 Git 提交为代码回滚点；回退应恢复根/app Gradle、四个生产文件、五个测试/CLI 和工具路径，不触碰 `task_contracts`、`.dev/task_gate`、`tools/output/task_gate` 历史证据。
- 不使用 force push，不覆盖远端历史，不删除真实数据库、声纹、录音或模型资产。
- 若 R2 引入行为差异，先保留证据并回退最小迁移改动；WF 原故障不得借回退或重构标记为已修复。

## 7. R3 初步约束（详细执行清单在 R2 收尾冻结）

- 从 `core/memory` 的真实调用链出发，不另写“测试专用记忆算法”。
- 用端口隔离 Android Context、数据库、时钟、模型网关和 ID 生成；接口只覆盖实际外部能力，不为每个类建接口。
- 纯文字入口直接调用正式提取/整理/检索/纠正/遗忘逻辑，隔离临时数据库，默认 Mock 模型；真实模型测试单独授权和记录费用。
- 保持 `deskpet_chat.db` v12 升级路径与真实数据兼容；不在 vivo 清空、覆盖或写入测试记忆。
- R3 的模型、存储和会话边界必须等待 R2 实际结果，不提前大规模移动文件。
