# DeskPet V2.0 重构进度与续接入口

更新时间：2027-01-01

> 新窗口先读本文件，再按当前阶段读取 `MODULES.md`、`DEPENDENCIES.md`、`FEATURE_MATRIX.md`、`MIGRATION_PLAN.md`。项目级约束仍以 `.trae/rules/project_rules.md`、`docs/PROJECT_CONTEXT.md`、`docs/DEVELOPMENT_WORKFLOW.md` 和 `docs/PROGRESS.md` 最新段为准。

## 1. 当前状态

| 阶段 | 状态 | 代码/证据边界 | Git/回滚 |
|---|---|---|---|
| R0 | 静态盘点完成，待独立提交 | 已盘点源码、构建、资源、JNI、数据库、测试工具和固定路径；基线编译/测试 NOT_TESTED | 基线 `0e409557c7d9f1be3e69055e57de6fd2b3e57bb7` |
| R1 | pending | 待冻结目标职责、依赖规范与阶段清单 | 待独立提交 |
| R2 | pending | 未建立契约、未红测、未迁移、未编译/测试 | 待建立 |
| R3～R8 | pending | 不得提前大规模拆分 | 待建立 |

## 2. R0 实际结论

1. 根工程只有 `:app`，不是多模块 Android 工程；另有 android-smoke、bench、xiaoqi-core、voice-analysis 四个独立卫星工程。
2. app main 为 121 个 Kotlin 文件 / 49,582 行；debug 3 / 4,143；test 13 / 1,356。`VoiceSession.kt` 5,293 行，主要问题是直接构造和全局接线，而非单纯文件过长。
3. 四个首批候选均为 public、JVM-only、现有 app 测试覆盖的音频核心实现；算法与包名可保持不变。测试 CLI 的 internal 依赖决定了其必须与 `SoftwareAgc` 同模块。
4. 资源、原生库和数据库仍有明确 app/Android 依赖，首批不迁移；R3 记忆独立化必须处理 Context、主库、模型和 prompt 的真实依赖，不能只移动 `core/memory`。
5. 未找到 `deskpet-audio-core.patch`。没有应用任何补丁，没有修改生产、测试或构建配置，没有操作设备或真实云端。

## 3. 与 WF 故障线的隔离

- WF-1 attempt 1 当前 `DEFINED / NOT_TESTED`，WF-2～WF-6 未完成；最新真实 B/C 仍为 FAIL。
- V2.0 使用独立任务 ID 和证据目录。R2 不改 `VoiceSession`、`AudioEngine`、`AudioTiming`、`ResponseLifecycle` 或语音算法。
- 根/app Gradle 变化可能使旧 WF-1 固定配置指纹失效；旧契约和证据不修改，后续 WF 修复使用新 attempt。
- 模块所有权变化不等于故障修复，局部 JVM PASS 不能外推为真实语音、记忆或云端 PASS。

## 4. 下一步（R1）

1. 冻结 12 个业务目录、4 个 foundation 目录与 app 的唯一职责，明确哪些是目录边界、哪些才建立 Gradle 模块。
2. 补充目标依赖方向、禁止规则、接口可见性和无环检查；禁止业务模块依赖 app。
3. 将 R2～R8 的迁移文件清单、允许修改范围、验收命令、证据和回退写入迁移计划。
4. 审查文档 diff 后独立提交 R1，再为 R2 建立任务契约和有效红测。

## 5. 新窗口执行提示

- 不重复全仓探索；先核对 `git status`、HEAD 和本文件最新状态，再读取当前任务契约。
- 任何生产、测试驱动或构建配置修改前必须完成对应 `gate start`；文档只读调查和文档更新不冒充代码验证。
- 所有构建/设备操作走 `python tools/dev.py --task <ID> --attempt <N> ...`；默认 vivo、arm64-v8a、Mock、云端预算 0。
- 每次任务结束同步更新本文件和 `docs/PROGRESS.md`，写明真实命令、证据、未测项和 Git 回滚点。
