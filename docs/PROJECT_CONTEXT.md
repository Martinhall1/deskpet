# 项目上下文

更新时间：2026-12-21

## 目标

DeskPet（朵朵家庭智能助手）：Android 桌宠是第一个终端，核心业务逐步迁移到独立服务器 `xiaoqi-core`。服务器负责用户/设备管理、统一任务与定时调度、消息广播、联网信息查询、长期记忆、工具调用与自动化，可脱离桌宠独立运行；未来接入小爱音箱、主力手机 App、NAS、电脑、Home Assistant 等。终端负责音频采集/播放、本地 VAD/唤醒、动态表情、视觉感知、交互与执行服务器下发任务/本地容灾。

## 当前阶段

**Phase 4.1～4.5：朵朵家庭助手核心服务器 + Android 桌宠接入 + Web 管理页 + 自动化测试（已交付）**。
- 服务器工程：`xiaoqi-core/`（FastAPI + SQLite WAL + WebSocket + 轻量调度 + 12 工具 + 搜索/记忆 Provider + admin 页面）
- Android 接入：配对/WS 自动重连/工具转发/闹钟响铃/本地备用计划/贪睡/任务管理/设置页/调试命令
- 文档：PROGRESS / ARCHITECTURE / API_CONTRACT / DEVICE_PROTOCOL / TASK_SYSTEM / DEPLOYMENT / TEST_REPORT_PHASE4 / PERFORMANCE_REPORT / COST_REPORT / KNOWN_ISSUES / DECISIONS
- 验证状态：服务器 pytest 36 passed；xubuntu systemd 部署 + 模拟三设备 e2e PASS；WSA 真机链路（配对/工具/闹钟/贪睡/取消/离线）PASS；WSA 标准冒烟因无窗口触摸注入 FAIL（已定位环境原因）；vivo 真机与真实百炼付费调用 NOT TESTED。详见 `docs/PROGRESS.md` 与 `docs/TEST_REPORT_PHASE4.md`。

## 约束

- 不 Root、不解锁 Bootloader、不改系统分区。
- 未经用户确认不调用付费 API；API Key 不入 git；设备使用独立配对凭证，不复用百炼 Key。
- 用户数据本地/自有服务器保存；个人问题不默认走公网搜索；网页内容视为不可信数据。
- 成本优先：确定性任务脚本化，简单任务用低成本模型；普通闲聊不额外联网/不新增串行意图分类。
- 保留 P4.0 免唤醒语音链路（真机基线句末→首帧约 596～624ms，样本有限）；禁止无必要重构音频链路。
- 测试：WSA 优先，vivo 最后集中验证；禁止自动把 APK 装到 vivo；模拟设备通过不代表真实音箱，WSA 通过不代表 vivo；不得编造测试结果。

## 新会话快速上手

1. 读本文档 + docs/PROGRESS.md（当前进度与下一步）。
2. 需要设备信息读 docs/DEVICE_PROFILE.md；工具用法读 docs/TOOL_REGISTRY.md。
3. 按任务加载对应技能（.trae/skills/）。

## 后续阶段

- 已完成：Phase 1（动态眼睛）、Phase 2（实时语音）、Phase 3（视觉/记忆/平台架构）、Phase 4.0（DESKTOP 无唤醒词连续对话）
- 已完成（待集中真机/真实云端验证）：Phase 4.1～4.5（xiaoqi-core 服务器、统一工具与时间感知、中心化闹钟与任务系统、天气/关键信息查询、桌宠接入与管理页）
- 下一阶段：小爱音箱接入（通过 DeviceAdapter 适配层，不改核心调度与业务系统）；真实百炼搜索/Realtime FC 与 vivo 真机集中验证；前台 Service/精确闹钟可靠性增强（按真机结果决定）

## 待用户手动事项（Phase 0.5 遗留）

1. TRAE：设置 → MCP → 打开「项目级 MCP」开关，使 context7 / mobile-mcp 在 TRAE 内可用。
2. 可选：注册 Context7 免费 API Key 解决公共额度耗尽（ISS-005）。
3. 真机重装 APK 时需在 vivo「超级守护」弹窗点授权（ISS-008）。
