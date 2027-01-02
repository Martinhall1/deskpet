# DeskPet 功能归属矩阵

更新时间：2027-01-02
当前阶段：R2 已完成（PHYSICAL_PASS），R3 待开工

> “保护”表示迁移不得回退，不表示所有能力均已重新验收。R2 已覆盖表中特别注明的音频核心、AGC 回放与 vivo Mock；真实云端、记忆、声纹、人格、视觉、功耗等未覆盖项仍为 **NOT_TESTED**。WF-1～WF-6 原故障仍由原任务线管理。

## 1. 端侧功能与真实源码归属

| 能力 | 当前主要源码/资源 | 当前耦合或依赖 | 重构保护要求 |
|---|---|---|---|
| 应用入口与生命周期 | `MainActivity.kt`、`SettingsActivity.kt`、Manifest | 直接组装会话、视觉、闹钟、服务器 | applicationId、组件名、权限、生命周期兼容 |
| 语音总协调 | `voice/VoiceSession.kt` | 直接持有音频、记忆、家庭、工具、数据库等 | R2 不拆；后续按阶段抽离，不改变状态语义 |
| 音频采集与播放 | `voice/AudioEngine.kt` | Android 音频 API、会话回调、采集证据 | 保留 raw/proc/uplink 时间轴、起音/尾窗及 Phase 10.7 行为 |
| legacy_safe AGC | `modules/audio/.../SoftwareAgc.kt` | 被 app `AudioEngine` 与同模块 AGC 回放 CLI 共用 | 原算法、原地 PCM、峰值保护和 `legacy_safe` 默认值不变；R2 已回归 |
| 有序上行与隔离 | `modules/audio/.../OrderedUplinkBuffer.kt` | app 音频线程与会话代次/取消语义 | FIFO、跨会话隔离、有界队列、锁与取消行为不变；R2 已回归 |
| 唤醒交接 | `modules/audio/.../WakeHandoffBuffer.kt` | KWS 与上行之间的帧交接 | 保留帧边界、容量和顺序；R2 独立测试通过 |
| 音频帧元数据 | `modules/audio/.../AudioFrameMetadata.kt` | app raw/proc/uplink 坐标和复用 | 保留时间戳/坐标及对象复用语义，不增加实时线程分配 |
| 音频计时与响应生命周期 | `voice/AudioTiming.kt`、`ResponseLifecycle.kt` | app 内其他类使用 internal 成员 | 首批不迁移；WF-1～3 修复线独立管理 |
| Realtime 云端 | `RealtimeProvider.kt`、`QwenOmniProvider.kt`、`VoiceModels.kt`、`VoiceSettings.kt`、`ModelRouter.kt` | OkHttp WebSocket、工具、会话状态 | 保留手机直连和现有模型配置；未经预算授权不调用 |
| Mock 会话 | `MockRealtimeProvider.kt` | 固定事件序列，调试与设备回归使用 | 保留零云端回归入口，不冒充真实云端验收 |
| 桌面连续监听 | `DesktopListener.kt`、`DuplexProbe.kt`、`TonePlayer.kt`、`AudioProfile.kt` | 与 VoiceSession/AudioEngine 状态交错 | 不改变 stable/natural、播放期关闭与追问语义 |
| KWS 唤醒/关闭词 | `platform/wakeword/WakeWordEngine.kt`、`assets/kws/` | sherpa/ORT JNI、模型资产、音频帧 | 保留关键词、模型、阈值和手机本地运行 |
| 声纹与家庭成员 | `core/household/`、`SpeakerProfileStore.kt`、`assets/speaker/` | 数据库、CampPlus、会话回调 | 真实声纹和家庭成员数据只读保护，不在 vivo 清写测试 |
| 安静与隐私模式 | `core/quiet/QuietModeStore.kt`、VoiceSession/设置接线 | 全局监听与播放状态 | 保留安静/隐私行为和 Debug 状态字段 |
| 长期记忆与对话历史 | `core/memory/`（14 文件 / 9,133 行）、`voice/ChatStore.kt`、`core/data/` | 主库 v12、文本模型、向量、本地 llama、assets prompt | 不改识别策略；保留真实数据库和纠正/遗忘/审计语义 |
| 人格与成长 | `core/persona/PersonaEngine.kt`、`PersonaGrowth.kt` | 记忆、偏好与会话 | 保留稳定人格和已有数据 |
| 主动行为与世界状态 | `core/agent/`、`core/proactive/` | 任务、记忆、动作与会话 | R7 前不改调度/主动行为策略 |
| 工具调用 | `core/tools/`、`QwenOmniProvider.kt` | Realtime Function Calling、ServerClient、本地服务 | 保留天气、搜索、提醒等工具和每轮限制 |
| 信息/天气/定位/时间 | `core/assistant/` | 公网 API、Android 定位、设置 | 保留隐私分流、降级与已有授权边界 |
| 本地与服务器任务 | `core/tasks/`、`server/AlarmController.kt`、`AlarmReceiver.kt`、`BootReceiver.kt` | AlarmManager、TTS、服务器同步、会话抑制 | 保留幂等、备用计划、重启恢复和响铃期间监听抑制 |
| 服务器接入 | `server/ServerClient.kt`、`ServerSettings.kt` | REST/WS、配对 token、任务与记忆同步 | 保留独立 token、重连和离线补发；手机独立运行不依赖服务器 |
| xiaoqi-core 服务 | `xiaoqi-core/xiaoqi_core/` | FastAPI、SQLite、WS、DashScope 搜索 | 作为独立工程保留，不复制进 Android 模块 |
| 使用与延迟统计 | `core/metrics/`、`StatsActivity.kt`、`UsageActivity.kt` | 独立 stats DB、会话事件 | 保留数据库与指标，不以日志文案替代原始证据 |
| 原始采集与回放 | `core/capture/`、`tools/`、`voice-analysis/` | SQLite、PCM 文件、GPU ASR 分析 | 保留 raw/proc/uplink/assistant/played 和事件关联 |
| 动态眼睛与表情 | `engine/`、`EyeView.kt` | EngineHolder、会话状态回调 | R6 前不改变动画/状态行为 |
| BoopFace | `BoopFaceView.kt`、`assets/boopface/` | WebView JS bridge、资产 URL | 保留 3D、201 冰透蓝、125% 视觉方案和资源路径 |
| 摄像头存在感知 | `platform/camera/` | CameraX、ML Kit、功耗策略 | 不保存/上传画面，不改变可选权限行为 |
| 功耗模式 | `platform/power/PowerModeManager.kt` | Android 系统服务与运行状态 | R2 不涉及；后续必须真机测功耗/温度，禁止编造 |
| 本地 OpenAI 服务 | `core/chat/` | 本地端口、终端注册、统一聊天服务 | 保留既有接口，不新建重复聊天实现 |
| 调试与配置 | `app/src/debug/`、`core/dev/` | DebugReceiver、广播、白名单配置 | 仅 Debug 开放，保持 tools 命令兼容 |

## 2. 测试与开发能力归属

| 能力 | 当前位置 | R0 事实 |
|---|---|---|
| JVM 单元测试 | `app/src/test` + `modules/audio/src/test` | 合计 13 个 Kotlin 文件：12 个测试类 + `AgcReplayCli`；无 androidTest；独立模块 23/23，全套 68 项中同一既有 AudioTiming 失败保留 |
| AGC 生产算法回放 | `modules/audio/.../AgcReplayCli.kt`、`tools/p107_agc_replay.py` | CLI 与 `SoftwareAgc` 同模块以复用 internal 入口；8 个 WAV 逐字节一致，帧数据仅排除 process_ns 后一致 |
| Phase 10.7 审查包 | `tools/p107_review_package.py` | 包含首批候选文件固定路径，迁移时同步新路径 |
| 统一开发入口 | `tools/dev.py` | build/deploy/test/smoke/regression/config/gate；真机优先、显式 target |
| 任务契约与 verdict | `task_contracts/`、`tools/task_gate.py` | 生产/测试/构建修改前必须 start；红测、local、physical、verdict 分级 |
| 语音分析 | `voice-analysis/` | GPU 本地分析平台独立保留，本轮未运行 |
| Android 冒烟/基准 | `android-smoke/`、`bench/` | 独立工程，不纳入根 Gradle 模块数 |

## 3. 已验收成果与本轮验证的边界

- Phase 10.7 legacy_safe AGC、FIFO/跨会话、统一时间轴等是 **必须保护的历史成果**，不是 R0 新 PASS。
- 当前最新 Phase 10.8 真实 B/C 为 FAIL；WF-1 为 DEFINED / NOT_TESTED，WF-2～WF-6 未完成。重构不得将这些状态写成 PASS。
- R2 的实际结论仅限：四个纯 Kotlin 实现可独立编译/测试，app 复用同一实现，相关 JVM/回放和必要 vivo Mock 回归无新增差异；attempt 4=PHYSICAL_PASS/PASS。
- 真实记忆、声纹、人格、数据库升级、BoopFace 全视觉、功耗、真实云端和 WF 语音故障不在 R2 验收覆盖内，未测项必须保留。

## 4. R1 目标归属表（已冻结）

下表是目标归属；仅 modules/audio 的 R2 部分已移动，其余均表示后续目的地。每阶段开工前仍需按真实 import/构造调用复核，并在契约中列出精确 diff。

| 目标 | 当前来源（主要项） | 计划阶段 |
|---|---|---|
| `modules/audio` | `SoftwareAgc`、`OrderedUplinkBuffer`、`WakeHandoffBuffer`、`AudioFrameMetadata`；后续 `AudioEngine`、`AudioTiming`、`AudioProfile`、`DuplexProbe`、`TonePlayer` | R2 / R5 |
| `modules/wakeword` | `platform/wakeword/WakeWordEngine.kt`、`assets/kws/`；唤醒交接缓冲仍归 audio | R5 |
| `modules/speech` | `SpeakerEngine`、`SpeakerTurnCoordinator`、`PendingSpeakerBackfill` 及 CampPlus 推理适配 | R5 |
| `modules/conversation` | `VoiceSession` 的会话职责、Realtime/Qwen/Mock Provider、`VoiceModels`、`VoiceSettings`、`ModelRouter`、`DesktopListener`、`ResponseLifecycle`、`ChatStore` | R4（R2 不动） |
| `modules/memory` | `core/memory` 中决策、整理、检索、纠正/遗忘、审计、实体/事件/向量业务逻辑与上下文构建 | R3 |
| `modules/identity` | `HouseholdModels`、`HouseholdManager`、`SpeakerProfileStore`、`SpeakerLearningPolicy` 与身份归属规则 | R5，R3 仅明确所需端口 |
| `modules/personality` | `core/persona/PersonaEngine.kt`、`PersonaGrowth.kt` | R6 |
| `modules/face` | `engine/` 的表情/眼睛状态与动画语义 | R6 |
| `modules/display` | `EyeView.kt`、`BoopFaceView.kt`、`PresenceOverlayView.kt`、`assets/boopface/` | R6 |
| `modules/tools` | `core/tools/`、`core/assistant/` 的工具与信息能力 | R7 |
| `modules/scheduler` | `core/tasks/`、`AlarmController`、`AlarmReceiver`、`BootReceiver` 与服务器任务协同 | R7 |
| `modules/autonomy` | `core/agent/`、`core/proactive/` | R7 |
| `foundation/model` | `LlmGateway`、`LocalLlama`、`LocalEmbedder`、`LocalModelServer` 等通用模型适配；Realtime 不下沉 | R3 起按需 |
| `foundation/storage` | `core/data/`、`core/prefs/` 与业务存储适配；schema/DAO 的业务归属须逐表确认 | R3 起按需 |
| `foundation/platform` | `platform/power`、`platform/camera`、`core/dev/DevClock`、系统与服务器传输适配 | R5～R7 按需 |
| `foundation/diagnostics` | `core/capture/`、`core/metrics/`、诊断配置与事件协议 | 各阶段只抽实际依赖，R8 完成归属 |
| `app` | Activity、Manifest、设置/管理页面、DebugReceiver、`EngineHolder` 的最终替代组装、权限与资源宿主 | 全程保留并收敛 |

### 4.1 需要逐文件再判定的边界

- `LocalLlama` / `LocalEmbedder` / `LocalModelServer` 的通用模型适配归 foundation/model，记忆决策对它们的业务使用归 memory；不能只按当前包名整体搬移后留下反向依赖。
- `DeskPetDb` 当前承载多业务表，R3 先抽记忆所需存储端口和隔离实现，不能为了目录整齐一次拆完 v12 全库。
- `VoiceSession` 最终只保留会话协调，音频、记忆、家庭、人格、工具、任务和主动行为按表迁出；R4 不一次完成 R5～R7 的搬迁。
- `ServerClient` 同时涉及传输、工具和任务，R7 按实际协议拆分；传输适配可入 foundation/platform，业务解释留在 tools/scheduler。
- `core/capture` 与声纹 backfill、会话事件存在关联，移动前必须保留原始证据格式与工具读取兼容性。
