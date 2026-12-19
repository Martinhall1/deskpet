# 项目上下文

更新时间：2026-12-19

## 目标

DeskPet：运行在旧安卓手机（iQOO Neo7 竞速版）上的桌面 AI 陪伴机器人。核心能力：动态眼睛、实时云端语音聊天、情绪互动、本地视觉感知、长期记忆、低功耗常驻运行。

## 当前阶段

**Phase 1：动态眼睛与生命感引擎（已交付，等待用户主观验收）**。正式工程位于仓库根目录（`:app`，`com.deskpet.eyes`），
包含参数化眼睛渲染、三套造型、八种表情、待机生命感、触摸互动、Debug 实时调参与性能基线。
验收通过前不启动 Phase 2。

## 约束

- 不 Root、不解锁 Bootloader、不改系统分区。
- 未经用户确认不调用付费 API；API Key 不入 git。
- 用户数据本地保存，云端仅限版本管理。
- 成本优先：确定性任务脚本化，简单任务用低成本模型。

## 新会话快速上手

1. 读本文档 + docs/PROGRESS.md（当前进度与下一步）。
2. 需要设备信息读 docs/DEVICE_PROFILE.md；工具用法读 docs/TOOL_REGISTRY.md。
3. 按任务加载对应技能（.trae/skills/）。

## 后续阶段（规划，未经用户确认不启动）

- Phase 1：DeskPet 正式工程骨架（复用 android-smoke 的 Gradle 配置基线）+ 动态眼睛原型（自定义 View + Choreographer）
- Phase 2：实时语音接入（先调研 Gemini Live vs OpenAI Realtime，见 docs/refs/realtime-ai/）
- Phase 3：视觉感知 + 长期记忆
- Phase 4：功耗优化与常驻运行

## 待用户手动事项（Phase 0.5 遗留）

1. TRAE：设置 → MCP → 打开「项目级 MCP」开关，使 context7 / mobile-mcp 在 TRAE 内可用。
2. 可选：注册 Context7 免费 API Key 解决公共额度耗尽（ISS-005）。
3. 真机重装 APK 时需在 vivo「超级守护」弹窗点授权（ISS-008）。
