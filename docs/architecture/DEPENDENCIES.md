# DeskPet 依赖现状与约束

更新时间：2027-01-02
当前阶段：R2 已完成（实际双模块依赖已验证），R3 待开工

## 1. 当前构建依赖图

```text
DeskPet 根 Gradle 工程
├── :app
│   ├── implementation → :modules:audio
│   ├── Kotlin/Android 标准运行库
│   ├── OkHttp 4.12.0
│   ├── CameraX 1.3.4 + ML Kit Face Detection 16.1.7
│   ├── sherpa-onnx-classes.jar
│   ├── jniLibs: sherpa-onnx + ONNX Runtime（arm64-v8a/x86_64）
│   ├── jniLibs: llama_jni（仅 arm64-v8a）
│   └── JUnit 4.13.2（test）
└── :modules:audio（Kotlin JVM 1.9.22 / Java 17）
    ├── Kotlin/Java 标准库
    └── JUnit 4.13.2（test）；无 app/Android 依赖

独立工程：android-smoke、bench、xiaoqi-core、voice-analysis
开发/验收工具：tools/（通过文件路径、ADB、广播和构建产物与 app 协作）
```

`:app → :modules:audio` 已由独立编译和 app 构建验证，构建器可以阻止 audio 反向依赖 app。app 内其余包间循环仍不能靠单一模块自动阻止；下述逻辑依赖是源码关系，不表示对应能力已经完成 Gradle 独立化。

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
4. **Android 与纯逻辑已完成首轮分离**：4 个无 Android 依赖的 PCM 实现已迁至 modules/audio；`AudioEngine` 与 `AudioRecord/AudioTrack` 仍留 app，R5 再界定设备音频模块。
5. **数据与资源隐式依赖**：记忆逻辑不仅是 `core/memory` 文件，还依赖主数据库、Context、SharedPreferences、模型服务和 assets；不能只移动目录宣称独立。
6. **测试与运行时不是同一边界**：JVM 测试现分布于 app 与 modules/audio，仍无 androidTest 源集；独立 JVM 或本地全绿不能证明真实声学或云端行为。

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
- 既有起音、cancelled、播放/追问故障不能因模块迁移自动改判。R2 attempt 4 已取得 PHYSICAL_PASS，但全套 JVM 仍有同一既有 AudioTimingTest 失败；WF-1～WF-6 不改判。
- R2 实测依赖：app 复用 modules/audio，模块独立 classpath 不含 app/Android；4 个生产文件无 Android import，9 个迁移文件内容哈希不变。工具编译、AGC 回放与 vivo 8 场景证据见 `REFACTOR_PROGRESS.md`。

## 7. R1 目标依赖规范（已冻结）

### 7.1 允许方向

```text
                         app（组装、Android 入口、跨模块编排）
                          │
          ┌───────────────┼──────────────────────┐
          ▼               ▼                      ▼
   12 个业务模块      foundation 适配层       Debug/资源宿主
          │               │
          └──── 只依赖必要端口/值对象 ───────────┘
                          ▼
             Android / 模型 / SQLite / 网络等外部能力

业务模块默认互不依赖；需要协同时由 app 注入端口实现。
foundation 不得依赖业务模块或 app；业务模块不得依赖 app。
```

首批实际 Gradle 图固定为：

```text
:app ──implementation──> :modules:audio
:modules:audio ──> Kotlin/Java 标准库 + JUnit(test)
```

### 7.2 跨业务能力白名单

| 调用方 | 被调用能力 | 首选方式 |
|---|---|---|
| conversation | memory / identity / personality / tools | 由 conversation 定义实际需要的窄端口，app 适配注入；不直接创建对方实现 |
| wakeword / speech | audio | 只复用帧值对象/缓冲等稳定类型；设备线程所有权仍明确 |
| display | face / personality | 订阅只读呈现状态，不反向调用 VoiceSession |
| autonomy | scheduler / tools / conversation | 输出动作意图，由 app 或明确端口执行，不持有 Activity/View |
| memory | foundation/model / foundation/storage | 依赖端口和正式适配，不在核心逻辑直接构造 Android/HTTP 单例 |
| 所有模块 | foundation/diagnostics | 只记录结构化事件/指标，诊断不得反向控制业务 |

白名单描述允许的能力关系，不要求立即新增 Gradle 依赖。每阶段以真实源码决定采用值对象、回调还是窄端口；能由 app 组装就不增加横向依赖。

### 7.3 接口与可见性

1. 只在模块消费边界、Android/模型/数据库外部能力或独立测试替身确有需要时定义接口；禁止为每个类配一个接口。
2. 默认 `internal`；跨 Gradle 模块确有调用才提升 `public`，公开值对象优先于暴露可变实现。
3. 不以“模块化”为由引入 Dagger/Hilt、Room、事件总线或新的协程框架；使用构造参数和现有协程/线程模型。
4. 首批保持包名/FQCN 和二进制调用形式，只改变文件所有权；后续包名调整必须单独评估 Debug、反射、JNI 与脚本兼容性。
5. 实时音频线程不得因依赖注入增加锁、分配、I/O 或额外拷贝；现有 FIFO 锁、取消和坐标语义必须原样保留。
6. 禁止 `foundation -> modules`、`modules -> app`、兄弟模块循环依赖，以及通过 `EngineHolder` 等单例绕开方向。

### 7.4 无环与归属检查

- R2 的验收脚本检查四个生产文件只在新模块存在、app 旧路径不再存在，并实际编译/运行两侧测试。
- 后续每新增一个 Gradle 模块，必须在阶段契约记录直接依赖，并用 `gradlew <module>:dependencies` 与编译验证实际图；必要时增加确定性静态导入检查。
- 单模块内的包依赖不能靠 Gradle 自动发现，迁移清单必须审查构造调用、单例和回调反向访问。
- 若目标关系需要成环，优先把共享值对象下沉到实际所有者或由 app 编排，不创建“common 垃圾桶”模块。
