# DeskPet V2.0 重构进度与续接入口

更新时间：2027-01-02

> 新窗口先读本文件，再按当前阶段读取 `MODULES.md`、`DEPENDENCIES.md`、`FEATURE_MATRIX.md`、`MIGRATION_PLAN.md`。项目级约束仍以 `.trae/rules/project_rules.md`、`docs/PROJECT_CONTEXT.md`、`docs/DEVELOPMENT_WORKFLOW.md` 和 `docs/PROGRESS.md` 最新段为准。

## 1. 当前状态

| 阶段 | 状态 | 代码/证据边界 | Git/回滚 |
|---|---|---|---|
| R0 | 完成 | 已盘点源码、构建、资源、JNI、数据库、测试工具和固定路径 | 提交 `8759746`；原始基线 `0e40955` |
| R1 | 完成 | 已冻结 16 个能力目录 + app 的职责、依赖规范与 R2～R8 清单 | 提交 `d17119d` |
| R2 | **完成，PHYSICAL_PASS** | 只新增 `:modules:audio`；4 个生产实现 + 5 个测试/CLI 原样迁移；attempt 4 verdict=PASS | 回滚点 `d17119d`；R2 阶段提交以 `git log` 中本次提交为准 |
| R3 | 下一阶段，未开工 | 记忆纯文字入口、隔离 DB、正式逻辑复用；不得提前改识别策略 | 必须新建独立契约和 attempt 1 |
| R4～R8 | pending | 不得提前大规模拆分 VoiceSession 或其他模块 | 按 `MIGRATION_PLAN.md` 逐阶段建立契约 |

## 2. 当前真实结构与代码规模

根 Gradle 工程现有 **2 个模块**，另有 android-smoke、bench、xiaoqi-core、voice-analysis 四个独立卫星工程；tools 不计为业务模块。

| 源码集 | Kotlin 文件 | 物理行数 | 当前所有权 |
|---|---:|---:|---|
| app main | 117 | 48,989 | Android 入口及其余端侧业务 |
| app debug | 3 | 4,143 | DebugReceiver 等调试入口 |
| app test | 8 | 720 | 留在 app 的 8 个 JVM 测试类 |
| modules/audio main | 4 | 593 | SoftwareAgc、OrderedUplinkBuffer、WakeHandoffBuffer、AudioFrameMetadata |
| modules/audio test | 5 | 636 | 4 个测试类 + AgcReplayCli |

迁移前后 main 合计 121 文件 / 49,582 行、test 合计 13 文件 / 1,356 行，代码总量和内容未变，只改变所有权。`VoiceSession.kt` 仍为 5,293 行；本轮没有拆分它，也没有把模块化完成度外推到其他能力。

## 3. R2 实际迁移与构建关系

### 原样迁移的 9 个文件

- main：`SoftwareAgc.kt`、`OrderedUplinkBuffer.kt`、`WakeHandoffBuffer.kt`、`AudioFrameMetadata.kt`。
- test/CLI：`SoftwareAgcTest.kt`、`OrderedUplinkBufferTest.kt`、`WakeHandoffBufferTest.kt`、`AgcReplayCliTest.kt`、`AgcReplayCli.kt`。
- 所有文件从 app 对应 source set 移至 modules/audio 对应 source set；包名、FQCN、public/internal 可见性和 SHA-256 内容保持不变，无重复实现。

### 同步维护的构建与工具

- settings/root/app Gradle：注册 Kotlin JVM 1.9.22 模块，app 以 `implementation project(':modules:audio')` 复用。
- `tools/run_jvm_tests.py`：两模块编译、测试发现和 classpath；模块独立验收只用 module main/test + JUnit/Hamcrest/Kotlin stdlib，不带 app/Android。
- `tools/dev.py`：源码摘要纳入 modules，同时排除模块 build 产物。
- `tools/p107_agc_replay.py`、`tools/p107_review_package.py`：运行时 classpath 与审查白名单改用新路径。
- `tools/build.py`：缓存自愈同时清理 app 与 modules/audio 的 Kotlin 增量缓存。
- `tools/test_task_gate.py`：仅修复门禁自测的环境隔离，不修改授权逻辑。

实际 Gradle 依赖为 `:app → :modules:audio → Kotlin/Java 标准库 + JUnit(test)`，没有 `modules/audio → app`、Android 或兄弟模块依赖，也没有新增接口、DI 框架或实时线程开销。

## 4. 门禁与回归证据（保留全部失败）

1. **attempt 1 = BLOCKED(3)**：依次遇到离线 JVM plugin marker 缺失、中文路径 Kotlin 增量缓存、Gradle test worker ClassNotFoundException；不能作为功能 PASS。
2. **attempt 2 = FAIL(2)**：独立 module-only 直接 JDK JUnit 23/23 与 app 编译已通过，但原始 frames CSV 哈希比较 FAIL。进一步逐字段证明 8/8 WAV 完全逐字节一致，8 组各 264 行 CSV 唯一差异均为非确定性 `process_ns`，其他字段一致；旧结果不修改。
3. **attempt 3 = FAIL(1)**：有效红测 exit 20；迁移后独立 23/23、AGC 新比较和 app 复用通过，但嵌套 gate 环境使 `test_task_gate.py` 的无任务构建拒绝测试进入编译路径。该失败证明测试隔离问题，不改生产授权逻辑。
4. **attempt 4 = PHYSICAL_PASS / PASS**：先在相同嵌套环境复现上述测试失败，再只给该测试清除外部环境。local 中门禁自测 **16/16**、模块独立 **23/23**、app arm64-v8a assembleDebug PASS；最终 `python tools/dev.py gate verdict R2-AUDIO-CORE --attempt 4` 返回 PHYSICAL_PASS/PASS。

### 全套 JVM 的既有失败

- 两模块测试发现共 12 类、68 项；**67 项通过、1 项既有 AudioTimingTest 失败**，错误仍为 `IllegalArgumentException: total=480 remaining=300`。
- 该失败在迁移前红测与迁移后完全一致，不计为 R2 通过项，也不借重构修复；WF 故障线保持独立。

### AGC 回放与 vivo Mock

- 同一真实输入、8 个变体：**8/8 WAV 与 attempt 1 app 基线逐字节一致**；8 组 frames CSV 在且仅在排除 `process_ns` 后逐字段一致，共比较 **2,112 行**。ASR=NOT_TESTED，未调用真实云端。
- vivo 物理回归最终 **8/8 场景 PASS**：正常 FIFO、拒收重连、ready 延迟、容量/超时、安静取消、隐私/跨会话、旧注入线程隔离、natural_mic 统一时间轴。legacy_safe、clip=0、帧序列/坐标关联均保持。
- 物理门也保留两次失败：历史数据目录沙箱写权限不足；设备既有 `reconnect_max=0` 不满足拒收重连前提。定位后将重连临时设为 3 并完成回归，随后已恢复原值 0；未把环境/前置配置问题记为产品行为差异。

原始输出位于 `tools/output/task_gate/R2-AUDIO-CORE/attempt-{1,2,3,4}/`；最终物理摘要位于历史数据目录 `voice-analysis/run/phase107/device/device_regression.json`。

## 5. 行为差异、保护项与未验证范围

- 9 个迁移文件内容哈希不变；applicationId、Manifest、数据库、assets、JNI、Realtime、VoiceSession、AudioEngine、AudioTiming、ResponseLifecycle 均未修改。
- 未观察到 app 业务行为差异。工具层只增加模块路径兼容和测试环境隔离；`process_ns` 不再被错误当作确定性 PCM 行为字段。
- 未修改 WF-1～WF-6，未使用真实付费云端，费用为 0；未清写真实记忆、声纹或家庭数据。
- **NOT_TESTED**：真实云端对话、记忆/人格策略与数据库升级、声纹、BoopFace 全视觉、功耗/温度、WSA、完整 ASR 矩阵，以及 R3～R8 模块能力。局部 PASS 不能外推为这些场景通过。
- 未找到 `deskpet-audio-core.patch`，本轮没有应用任何试点补丁。

## 6. 下一步：R3 记忆模块独立化

1. **先建新契约**：明确唯一目标为“不启动语音/UI，纯文字调用同一正式记忆逻辑”，固定隔离 DB、Mock 默认零费用、真实数据只读、验收与恢复；完成 gate start/red 后才改代码。
2. **建立真实调用地图**：从 VoiceSession、MemoryDecisionSystem、MemoryConsolidator、ContextBuilder、MemoryActivity 记录公开入口、Context/DB/模型/prompt 依赖和写操作，不以 `core/memory` 文件移动代替依赖拆分。
3. **定义最小端口**：只抽实际需要的记忆文本命令/查询、存储、模型、时钟和 ID；业务数据类保持唯一，接口数量由调用点决定，不引入重型框架。
4. **文字红测先行**：隔离 DB + Mock 模型覆盖提取→整理→检索→纠正→遗忘；证明迁移前缺少独立入口/所有权，不能用编译错误冒充行为红测。
5. **迁移权威实现**：app 与文字入口注入不同外部适配但复用同一正式核心；记忆提示词只有一份，禁止第二套算法或复制数据库充当正式数据。
6. **分级验收**：独立 JVM/隔离集成 → app 全量 JVM → 构建与 vivo 只读兼容/Mock 语音回归；真实模型文字测试只在用户授权预算内单独执行并记录 prompt 摘要、结果与费用。
7. **完成与回滚**：确认纠正/遗忘、人格关联和主库 v12 升级不回退，独立提交并记录回滚点；任何未测真实云端、声纹或设备场景继续标 NOT_TESTED。

## 7. 新窗口执行提示

- 先核对 `git status`、HEAD、本文件和 R2 attempt 4 verdict，不重复全仓探索，不修改 attempt 1～4 契约、验收脚本或原始证据。
- R2 的最终 PASS 只绑定其指纹；若生产、固定配置或验收再次变化，必须新建任务 attempt，不能沿用旧 PASS。
- 所有构建/设备操作走 `python tools/dev.py --task <ID> --attempt <N> ...`；默认 vivo、arm64-v8a、Mock、云端预算 0。
- 每次任务结束同步更新本文件和 `docs/PROGRESS.md`，写明真实命令、证据、未测项和 Git 回滚点。
