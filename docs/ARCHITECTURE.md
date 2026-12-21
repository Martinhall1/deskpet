# 技术架构

更新时间：2026-12-21（Phase 4.1～4.5：核心服务迁移至独立服务器 xiaoqi-core）

## 1. 总体定位

私人家庭智能助手「朵朵」采用 **终端 + 中心服务器** 架构：

- **终端（Android 桌宠，第一个终端）**：音频采集/播放、本地 VAD、唤醒词、动态表情、视觉感知、用户交互、执行服务器下发的提醒/备用计划、必要的离线缓存与容灾。
- **中心服务器（xiaoqi-core）**：用户/家庭/设备管理、统一任务与调度、消息广播、联网信息查询、长期记忆、统一工具调用、自动化、未来多设备协调。**可脱离桌宠独立运行**（桌宠关机仍正常调度任务；触发时不依赖云端模型在线）。
- **未来终端**：小爱音箱、主力手机 App、NAS、电脑客户端、Home Assistant、其他智能硬件；通过统一 DeviceAdapter 适配层接入，不改核心调度与业务系统。

```
┌──────────────────────────── 终端层 ────────────────────────────┐
│ Android 桌宠 DeskPet (Kotlin)                                  │
│  EyeEngine/EyeView · VoiceSession · QwenOmniProvider(Realtime) │
│  ToolExecutor(本地工具 + 服务器工具转发)                        │
│  ServerClient(配对/WS 自动重连/心跳/工具/记忆/用量)              │
│  AlarmController(ToneGenerator + TTS + 本地备用计划 + 抑制监听)  │
│  SettingsActivity · TaskActivity · DebugReceiver(debug)        │
└───────────────┬───────────────────────────────┬────────────────┘
                │ 语音直连百炼 Qwen Realtime     │ REST + WebSocket
                │ (保留 P4.0 免唤醒链路不变)      │ (设备独立 token)
┌───────────────▼───────────────────────────────▼────────────────┐
│ 中心服务器 xiaoqi-core (Python 3.13 / FastAPI / SQLite WAL)      │
│  api.py(REST) · ws.py(/ws/device) · security · devices          │
│  tasks.py(任务/触发实例/投递/备用计划) · scheduler.py(0.2s tick) │
│  tools.py(12 工具 + 缓存/单飞/降级) · providers.py(SearchProvider)│
│  memory.py(MemoryProvider/Sqlite) · notifications.py(WS Hub)     │
│  admin/index.html(Web 管理页)                                    │
└───────────────┬────────────────────────────────────────────────┘
                │ 按需调用（仅服务器侧，不暴露给模型）
┌───────────────▼────────────────────────────────────────────────┐
│ 百炼 DashScope：文本模型 + enable_search（天气/公开信息）        │
│ （Mock 模式零费用；真实调用需用户授权）                           │
└────────────────────────────────────────────────────────────────┘
```

## 2. 关键边界与原则

1. **保留 P4.0 语音链路**：手机仍直连 Qwen Realtime；本阶段不重构音频/VAD/唤醒/桌面模式。新增服务器只承载业务工具与调度。
2. **普通聊天零额外串行开销**：不为意图分类新增模型调用；工具由 Realtime 模型按需 Function Calling 触发。
3. **Realtime 不使用 enable_search**：官方文档明确 `session.tools` 与 `enable_search` 不可同时启用；联网查询由服务器在 `get_weather` / `search_information` 工具内调用支持搜索的百炼文本模型。
4. **认证隔离**：设备使用配对码换取独立 `device_token`（DB 只存 sha256）；百炼 API Key 只保存在终端 SecureStore（语音）与服务器 `.env`（搜索），绝不作设备凭证；默认仅监听 127.0.0.1 或受控局域网。
5. **数据权威在服务器**：任务、触发实例、投递状态、备用计划、记忆同步、工具调用与用量均落 SQLite（WAL）。
6. **隐私分流**：个人问题走 `search_memory`（本地/服务器记忆，不发公网）；公开问题才走 `search_information`；网页内容视为不可信数据，禁止触发设备/任务。

## 3. 服务器模块（xiaoqi-core/xiaoqi_core/）

| 模块 | 职责 |
|---|---|
| `config.py` | 环境变量/.env 加载、默认值、Qwen 端点推导、本地 secrets 文件可选读取 |
| `clock.py` | `Clock` / `FakeClock` 注入，支持跨天/跨月/跨年与确定性调度测试 |
| `db.py` | SQLite WAL、RLock、显式事务；表：users/households/household_members/devices/pairing_codes/tasks/trigger_instances/notification_deliveries/preplans/tool_calls/usage_records/memories/profile_facts/cache_entries/audit_log/meta |
| `security.py` | token 生成/hash/校验、常量时间比较、一次性配对码 |
| `devices.py` | 配对、认证、能力上报、心跳、在线状态、家庭边界校验 |
| `notifications.py` | WebSocket 连接 Hub（新连接替换旧连接）、信封 `{type,id,ts,data}` |
| `scheduler.py` | 轻量 DB 驱动调度循环（默认 200ms tick，可配），统计 tick/errors/fire_count |
| `tasks.py` | 任务 CRUD、目标解析、幂等、触发实例、投递、ack/snooze/stop、备用计划、重连同步、测试广播 |
| `tools.py` | 12 工具定义与执行、工具调用记录、缓存/单飞/降级、用量统计 |
| `providers.py` | `SearchProvider` 协议；MockSearchProvider；QwenSearchProvider（DashScope 原生文本生成 + enable_search/search_options） |
| `memory.py` | `MemoryProvider` 协议；SqliteMemoryProvider（bigram 检索、敏感拒绝、墓碑、幂等同步、画像） |
| `api.py` | 设备 REST + 管理 REST + 指标聚合 |
| `ws.py` | `/ws/device` 连接、消息分发、ack/回执/状态同步 |
| `main.py` | 容器组装、FastAPI 生命周期、异常处理、`/healthz`、`/admin` |
| `admin/index.html` | 暗色轻量管理页面（token 登录 + 5s 刷新） |

## 4. Android 桌宠新增模块

| 文件 | 职责 |
|---|---|
| `server/ServerSettings.kt` | 服务器地址/设备名/房间/默认城市/默认提醒设备/音量/联网开关/服务器工具开关；`ServerStore` 持久化，device_token 使用 `SecureStore` 独立 alias 加密 |
| `server/ServerClient.kt` | 单例：配对、OkHttp WebSocket 自动重连（1s→2s→4s→8s→15s 退避）、15s 应用心跳、manifest 缓存、工具转发、记忆同步、实时用量上报、ack 队列（离线补发）、任务拉取/取消、连接状态 |
| `server/AlarmController.kt` | 实现 ServerClient.Listener；响铃（ToneGenerator 循环 + TextToSpeech 播报 + 表情）、停止/稍后 5 分钟/语音控制、备用计划持久化与 Handler+AlarmManager 本地触发、done_triggers 去重、响铃期间通知 VoiceSession 抑制 VAD/唤醒 |
| `server/AlarmReceiver.kt` | 本地备用闹钟广播：前台直接响铃，后台保存 pending 并尝试拉起 MainActivity |
| `TaskActivity.kt` | 任务列表（类型/状态/下次时间/策略/周期/内容）与取消确认 |
| `MainActivity.kt` | 创建 AlarmController 与 ServerClient；闹钟叠层（标题/内容/停止/稍后 5 分钟/语音控制）；生命周期接线；`local_alarm` intent 处理 |
| `SettingsActivity.kt` | 新增服务器设置区：地址、设备名、房间、默认城市、默认提醒设备、提醒音量、联网查询开关、服务器工具开关、配对码、状态、配对/断开/任务管理/同步记忆 |
| `ToolExecutor.kt` | 12 个服务器工具名转发到 `ServerClient.executeTool`，本地工具保持原逻辑 |
| `QwenOmniProvider.kt` | `extraTools` 注入 `session.tools`（仅启用 tools 时）、`MAX_TOOL_CALLS_PER_TURN=3`、工具耗时回调 |
| `VoiceSession.kt` | 闹钟期间抑制本地监听/启动；`onAlarmStarted/onAlarmFinished`；工具提示后缀（仅在 tools 开启时）；`latTool` 统计；会话结束上报真实用量 + 同步记忆；stateJson 增加 `alarm_ringing` |
| `DebugReceiver.kt` | `server ...` 调试命令（status/connect/disconnect/reconnect/pair/tools/fetch-tools/tasks/cancel/sync/state/city/volume/websearch/alarm ring|stop|snooze|status/ui/settings） |
| `AndroidManifest.xml` | `usesCleartextTraffic=true`（局域网 HTTP）；TaskActivity；AlarmReceiver(exported=false) |

## 5. 调度与可靠性设计摘要

- **任务/触发/投递三层分离**：`tasks`（定义与状态）→ `trigger_instances`（每次触发，唯一键 `task_id:scheduled_for:v{version}`）→ `notification_deliveries`（每设备，`UNIQUE(trigger_id, device_id)`）。
- **幂等**：创建任务 `idempotency_key UNIQUE`（未传时由 device+action+canonical args 派生）；重复 ack/snooze 幂等；重复投递检测到已 dispatched/acked 实例则跳过并推进任务。
- **周期任务**：ack 仅确认本次实例；下一次由 `next_trigger_at` 继续生成；单次任务触发后 completed。
- **备用计划**：下一次触发在 `preplan_lead_sec`（默认 24h）内即下发 `alarm.preplan`（共享 trigger_id）；修改/取消发 `alarm.preplan.cancel`，在线标 invalidated、离线标 undelivered；设备端 `done_triggers` + `active` 去重，确保服务器通知与本地计划只响一次；重连 `state.sync` 以服务器 active_preplans 为准清理本地多余备份。
- **过期策略**：闹钟超过 `alarm_grace_sec`(600s) / 提醒超过 `reminder_grace_sec`(3600s) 标 expired 不投递；过期后设备迟到 ack 返回 `late_ack:true` 并记录。
- **离线/回退**：CURRENT_DEVICE / PRIMARY_PHONE / ESCALATION 目标离线时回退其他在线授权设备（payload `fallback:true`）；SPECIFIC_DEVICE / DEVICE_GROUP 不回退；设备离线投递标 `offline`，绝不标记成功。
- **状态同步**：设备连接后 `hello` → 补发未过期 pending notification → `state.sync`（tasks/active_preplans/pending_notifications）。

## 6. 历史说明

Phase 0～4.0 的终端侧详细实现见 `docs/PROGRESS.md` 历史阶段、`docs/PLATFORM_ARCHITECTURE.md`、`docs/EVENT_PROTOCOL.md`、`docs/SYNC_DESIGN.md`、`docs/MEMORY_ARCHITECTURE.md`。本阶段未改动音频链路、唤醒/VAD、摄像头与本地记忆核心逻辑。
