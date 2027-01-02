# 朵朵开发系统 · 多 Agent 协作附录 V1.0

2027-01-02 定稿 · 适用仓库 Martinhall1/deskpet · 参照基线 0a2600effcffe563edb64089c431a23fb2456ffa

## 1. 每次开工

从仓库根目录 AGENTS.md 进入。依次读 docs/AI_PROJECT_RULES.md、本文、.trae/rules/project_rules.md、docs/PROJECT_CONTEXT.md、docs/DEVELOPMENT_WORKFLOW.md、docs/PROGRESS.md 最新相关记录、docs/architecture 下的 MODULES、DEPENDENCIES、MIGRATION_PLAN、FEATURE_MATRIX、REFACTOR_PROGRESS 文档、模块历史报告和实际任务契约。遇见旧任务要求开发者直推 main，由独立合并者承接发布。保留原有红测、进度更新、隐私和预算约束。

优先目标是日常语音对话自然、记忆可靠。拆分的价值通过独立验证能力、行为一致和用户结果衡量。先查现有代码，按实际依赖逐步抽离。无独立需求不建空工程。

## 2. 首次启用与在途任务

1. 由当前记忆开发者在安全检查点记录分支、HEAD、git status、已改和未跟踪文件、最近 attempt、设备状态和待验证项。检查是否有运行中的测试。禁止自动清库、重置、切走脏目录、复制私有数据或覆盖用户本地规则。
2. 已有独立任务分支与 Worktree 可登记后续用。否则保留原目录，由原负责人在核对文件后将属于任务的改动保存到专用分支或受控补丁，在新 Worktree 核对差异。未核对完成不得删除原现场。旧证据保留，基线变化后重验。修复遗忘与迁移模块分开记录和提交。
3. 首次由独立 Merge Agent 在干净集成目录复核文档分支，检查最新 main、origin 和 github 的实际关系。尚无 develop 时可从已确认的稳定提交建立临时集成分支。禁止假定两个远端相同。先完成规则接入，再分派依赖新入口的任务。合入前可在新窗口直接提供这两份文档。
4. 登记任务 ID、负责人、基线 SHA、分支、Worktree、写入目录、共享文件、依赖和资源。分配前核对 git worktree list。以下是 Git Bash 示例，要求已在本地确认基线，目标目录和分支均未占用。

```bash
git status --short --branch
git worktree list
BASE=$(git rev-parse --verify '0a2600effcffe563edb64089c431a23fb2456ffa^{commit}') &&
git worktree add -b refactor/memory/R3-1 ../deskpet-R3-1 "$BASE"
```

示例仅用于复现 R2 基线。正式新任务替换为已登记的最新集成 SHA。新建目录不自动带入原目录未提交改动。

## 3. 并行开发边界

R2 时根工程实际独立 Gradle 模块为 app、modules/audio。下表按目标职责分工，具体路径由每次契约对照实际源码确认。

| 责任范围 | 优先独立验证 | 集成时验证 |
|---|---|---|
| memory | JVM 纯文字、模拟时钟、隔离库、合成事实 | Android 同源、数据库 v12、身份和上下文 |
| audio、wakeword、speech | PCM 回放、时序和事件注入 | 真机声学、首句、播放和打断 |
| conversation、personality、identity | 多轮事件、人格约束、身份边界 | 真实云端与跨成员隔离 |
| face、display | 固定状态渲染与截图 | BoopFace 真机显示、功耗 |
| tools、scheduler、autonomy | 假时钟、工具替身、权限矩阵 | 闹钟、安静和隐私优先级 |
| model、storage、platform、diagnostics 及 app | 接口契约、迁移副本、脱敏日志 | 组装、兼容、权限与恢复 |

每个模块逐步补齐独立入口、依赖替身、固定样本、预期结果、失败示例和最小复验命令。共用业务逻辑只有一个正式来源。多人同时涉及 VoiceSession、根构建、库升级、公共接口或全局进度时，指定唯一写入者串行处理。每个任务交进度条目，合并者负责将其落实到 docs/PROGRESS.md 并复查。设备、ADB、端口、数据目录和费用不随 Worktree 自动隔离。

## 4. 当前机器门禁

沿用 task_contracts/、tools/task_gate.py 和 tools/dev.py。以下按阶段分别执行，将 ID 和 N 换为真实契约与未使用的尝试编号。核对当前门禁状态后才执行下一条。红测检查约定的失败，环境报错不算复现。

```bash
python tools/dev.py gate start <ID> --attempt <N>
python tools/dev.py gate red <ID> --attempt <N>
python tools/dev.py gate local <ID> --attempt <N>
python tools/dev.py gate physical <ID> --attempt <N>
python tools/dev.py gate final <ID> --attempt <N>
python tools/dev.py gate verdict <ID> --attempt <N>
```

尖括号为占位符，不能原样粘贴。physical 和 final 仅在契约定义相应命令时执行。verdict 只读。阻塞或失败仍保存原始输出和报告。禁止伪造 PASS、重用 attempt 或自行改阈值。相关操作按现有指南携带 --task 和 --attempt。真实设备操作前核对独占、目标包、测试数据源、恢复步骤和授权。条件不满足则停在该层。

| 控制项 | V1.0 记录状态 |
|---|---|
| 契约、红测、状态跃迁、重复 attempt、声明路径指纹、只读判定 | 基线已有工具，本次只核对文档和命令 |
| 全分支越界检查、Worktree 身份、共享资源锁、报告完整性 | 接入时逐项试验，未证实强制执行前由独立复核人检查 |
| 受保护分支、隔离凭据、可信 CI、双远端发布 | 此次未配置。开发身份禁止直接合入或推送 main 和公共集成分支 |

验收强制能力时，至少故意越界改文件、缺报告、复用旧证据、制造目标回退、尝试以开发身份更新受保护的测试分支。须逐项验证被拒绝并保留原因。不要在正式 main 上试写。

## 5. R3 首个任务示例

**开发 Agent 可复制指令**

> 按仓库 AGENTS.md 和两份 V1.0 规则执行 R3.1。先接续已有记忆工作，核对真实调用关系并建立契约和红测。目标为正式记忆核心能在 PC 独立验证，Android 和 PC 复用同一实现。只迁移契约批准的逻辑及必要适配，禁止顺带修算法、调提示词、修改音频或整拆 VoiceSession。默认合成家庭、隔离数据库、Mock 模型、零费用。保存报告和回退点，只交付任务分支。

- R3.1 验证独立编译、依赖方向和迁移前后结果。R3.2 增加正式 Kotlin 核心的文字入口。R3.3 用固定真值覆盖原计划 20 类场景和 1、7、30、90 天。R3.4 按现有授权及总账用合成对话验真实文字模型。各阶段按序独立验收。
- 复现“忘了”时逐条核对原始输入、身份、提取、跳过原因、写入 ID、整理替代、召回候选、最终上下文和回答。检查旧历史是否覆盖纠正或重新引入已忘内容。已有缺陷另立任务，保留失败样本。
- 测试不得接入真实家庭库、声纹、录音或日常监听实例。无法证明隔离时阻止写入。vivo 数据兼容仅做获准只读检查。Mock 语音回归须有隔离环境。禁止清除正式应用数据、覆盖日常安装或中断用户对话来换取测试结果。
- R2 历史记录为 JVM 67/68，AudioTiming 有一项既有失败，WF-1 至 WF-6 待解。对照最新基线复查具体失败，不能给同名测试永久豁免。独立 JVM、集成回归、构建、设备、真实模型和真人体验分列。

**Merge Agent 可复制指令**

> 在独立干净目录核对任务契约、基线、候选、全部差异和报告。用可信门禁对最新集成候选复验。逐项给出进步、不回退和隔离证据。必需项未测或证据过期则退回或阻塞。仅在发布授权内更新稳定分支和双远端，复核目标 SHA，禁止强推。提交合并报告并更新经验索引。

## 6. 交付与本次记录

沿用既有证据目录。新增脱敏报告推荐放 docs/reports/<任务ID>/attempt-<N>/，按通用模板记录失败尝试、命令、指标、原始证据、未测项、经验与回退。合并者汇总到 docs/knowledge/INDEX.md 或现有等效索引。下一位 Agent 在契约中注明沿用或排除旧结论的理由。

本次任务为 docs/governance/ai-rules-v1，范围仅限两份规则与仓库入口。改进为明确开发与合并权限、可复用任务模板、在途工作迁移及门禁状态。采用 GitHub 文档分支直接写入，未运行本地 Worktree、项目任务门禁、构建、设备或云端模型测试。独立合并验收待执行。合入前可弃用此分支，合入后经审查撤销对应文档提交。未改变业务代码或设备数据。
