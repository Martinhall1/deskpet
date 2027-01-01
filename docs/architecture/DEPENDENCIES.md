# DeskPet 依赖现状与约束

更新时间：2027-01-01
当前阶段：R0（实际依赖盘点）

## 1. 当前构建依赖图

```text
DeskPet 根 Gradle 工程
└── :app（唯一模块）
    ├── Kotlin/Android 标准运行库
    ├── OkHttp 4.12.0
    ├── CameraX 1.3.4 + ML Kit Face Detection 16.1.7
    ├── sherpa-onnx-classes.jar
    ├── jniLibs: sherpa-onnx + ONNX Runtime（arm64-v8a/x86_64）
    ├── jniLibs: llama_jni（仅 arm64-v8a）
    └── JUnit 4.13.2（test）

独立工程：android-smoke、bench、xiaoqi-core、voice-analysis
开发/验收工具：tools/（通过文件路径、ADB、广播和构建产物与 app 协作）
```

当前单一 Gradle 模块无法由构建器阻止包间循环或 app 反向依赖。下述逻辑依赖是源码关系，不是已经完成的 Gradle 边界。

## 2. 端侧主要运行依赖

```text
MainActivity
├── EyeEngine / EyeView / BoopFaceView
├── VoiceSession（生产唯一构造点）
├── ServerClient / AlarmController
└── Android 生命周期、权限与调试入口

VoiceSession
├── AudioEngine ── SoftwareAgc / OrderedUplinkBuffer
│                 └ WakeHandoffBuffer / AudioFrameMetadata / AudioTiming
├── RealtimeProvider ── QwenOmniProvider / MockRealtimeProvider
├── WakeWordEngine / DesktopListener
├── ChatStore / DeskPetDb
├── MemoryDecisionSystem / MemoryConsolidator / ContextBuilder
├── PersonaEngine / HouseholdManager / Speaker 相关组件
├── ToolExecutor / LocalTaskManager / ProactiveManager
└── CaptureStore / RuntimeStats / AsyncTaskCenter 等全局状态

EyeEngine 与若干部件
└── EngineHolder.voice（对 VoiceSession 的反向访问）

MemoryDecisionSystem 及记忆组件
├── DeskPetDb / SqliteRepositories
├── LlmGateway / LocalLlama / LocalEmbedder / LocalModelServer
├── assets/memory_manager_system_zh.txt
└── SharedPreferences / Context / Android 文件存储

ToolExecutor
├── InformationProvider / WeatherProvider / LocationProvider / TimeProvider
├── ServerClient（服务器工具转发）
└── VoiceSession / Android 服务相关接线
```

## 3. 已确认的高耦合点

1. **会话上帝类**：`VoiceSession.kt` 5,293 行，直接创建并协调多种业务组件，无法只加载记忆或模型适配层进行纯文字独立验收。
2. **单例反向依赖**：`EngineHolder.voice` 让视觉及其他组件可反向访问会话；R2 不修改，但后续必须改为明确事件/状态接口，禁止业务模块依赖 app 实现。
3. **全局可变状态**：`CaptureStore`、`AsyncTaskCenter`、家庭与 Speaker 回调由会话初始化接线；模块独立测试必须能隔离这些副作用。
4. **Android 与纯逻辑混合**：纯 Kotlin PCM 算法与 Android `AudioRecord/AudioTrack` 同在 `voice` 包；首批只抽离无 Android 依赖的算法，不迁移设备音频引擎。
5. **数据与资源隐式依赖**：记忆逻辑不仅是 `core/memory` 文件，还依赖主数据库、Context、SharedPreferences、模型服务和 assets；不能只移动目录宣称独立。
6. **测试与运行时不是同一边界**：当前 JVM 测试位于 app，无设备集成测试源集；JVM 全绿不能证明真实声学或云端行为。

## 4. 原生、ABI 与资源约束

- sherpa 与 ONNX Runtime 同时存在时，`app/build.gradle` 的 `packaging.jniLibs.pickFirsts` 负责去重，迁移时必须保留。
- `libllama_jni.so` 只有 arm64-v8a，WSA/x86_64 不具备同等本地 llama 能力；不能由 JVM 测试外推。
- BoopFace 是 WebView 加载的本地 HTML/JS 组合，不是单纯 Kotlin 视图；资源 URL、JS bridge 和资产相对路径必须一起维护。
- KWS、CampPlus 模型与 keywords/tokens 是运行资产，不应复制到多个模块形成多份真相。
- `applicationId`、Manifest 组件名、广播 Action、数据库文件名和 schema 升级路径属于兼容协议，不属于可随意调整的内部包名。

## 5. 开发工具与固定路径依赖

| 工具/机制 | 当前依赖 | 迁移要求 |
|---|---|---|
| `tools/run_jvm_tests.py` | app main/test 编译输出与测试发现路径 | 新模块加入后同时发现并运行两侧测试，classpath 不丢 app 既有测试 |
| `tools/dev.py` | `SOURCE_ROOTS` 用于源码摘要和增量构建 | 纳入 `modules`；不能因路径变化错误跳过或覆盖构建 |
| `tools/p107_agc_replay.py` | `AgcReplayCli` runtime classpath、`SoftwareAgc.kt` 记录路径 | 路径迁移与生产算法保持一致，回放仍调用同一正式实现 |
| `tools/p107_review_package.py` | 四个生产文件及五个测试/CLI 文件的允许清单 | 同步新路径，保留历史审查证据，不改写旧报告 |
| `tools/build.py` 及任务指纹 | app 源码/构建配置摘要 | 新模块构建输入必须纳入；先小范围验证增量与缓存自愈 |
| 任务门禁 | 契约 `allowed_changes`、测试与固定配置指纹 | 新任务使用新 attempt；旧 WF 契约、证据和状态不覆盖 |

源码内未将开发机的 `D:\Codex\...` 作为 Android 运行路径使用。网络 URL、应用私有数据库名和 WebView 资产 URL 是运行协议，不能与开发工具的文件系统路径混为一谈。

## 6. 历史故障与重构依赖隔离

- WF-1 attempt 1 固定了 app Gradle、`VoiceSession`、`AudioTiming` 等文件，当前为 `DEFINED / NOT_TESTED`，红测尚未记录。
- R2 修改根/app Gradle 后，旧 WF-1 attempt 的固定配置指纹可能失效。这是预期的任务边界变化，不能改写旧契约或宣称 WF 新结果；后续 WF 修复必须建立新 attempt。
- 既有起音、cancelled、播放/追问故障不能因模块迁移自动改判。R2 只证明同一代码的新所有权及既有行为不变。

## 7. 目标依赖规则（R1 待冻结）

R1 将明确业务模块、foundation 与 app 的允许方向、禁止项、可见性原则和循环依赖检查方式。任何目标箭头都必须能映射到实际源码或明确的新端口，不以目录图代替解耦。
