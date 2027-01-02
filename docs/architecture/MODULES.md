# DeskPet 模块现状与目标职责

更新时间：2027-01-02
当前阶段：R2 已完成（PHYSICAL_PASS），R3 待开工

> 本文同时保存“当前真实结构”和后续 R1 冻结的目标结构。当前事实不能被目标目录替代；迁移状态以 `REFACTOR_PROGRESS.md` 为准。

## 1. 基线与统计口径

- Git 基线：`0e409557c7d9f1be3e69055e57de6fd2b3e57bb7`，分支 `main`。
- 根 Gradle 工程只有 `:app` 一个模块；`android-smoke`、`bench` 是独立 Gradle 工程，`xiaoqi-core`、`voice-analysis` 是独立 Python 工程。
- 行数为对应源码文件 `splitlines()` 的物理行数，不代表复杂度或验收完成度；排除构建产物、缓存和依赖环境。
- 上述文件与行数是 R0 原始基线。R2 已完成首轮真实迁移与验证，当前结构以第 2～3 节为准；测试边界见 `REFACTOR_PROGRESS.md`。

## 2. 当前真实工程单元

| 工程单元 | 构建关系 | 语言/源码规模 | 当前职责 |
|---|---|---:|---|
| `app` | 根 Gradle 模块，依赖 `:modules:audio` | Kotlin main 117 文件 / 48,989 行；debug 3 / 4,143；test 8 / 720 | Android 应用、其余端侧业务能力与 8 个 JVM 测试类 |
| `modules/audio` | 根工程 Kotlin JVM 模块 | Kotlin main 4 / 593；test 5 / 636 | 4 个纯音频核心实现、4 个 JVM 测试类及 AGC 回放 CLI |
| `android-smoke` | 独立 Gradle 工程 | Kotlin 1 / 185 | 独立 Android 冒烟工具，不属于根工程 |
| `bench` | 独立 Gradle 工程 | Kotlin 16 / 2,781 | 基准/分析工具，不属于根工程 |
| `xiaoqi-core` | Python 包 + 测试 + 模拟设备脚本 | Python 25 / 5,738（包 18 / 4,162，测试 6 / 1,445，模拟脚本 1 / 131） | 家庭服务器、设备、任务、工具、记忆和 WebSocket |
| `voice-analysis` | 独立 Python 工程 | `src` 下 Python 24 / 4,456 | GPU 本地音频回放与分析 |

因此，当前是 **1 个 Android app + 1 个纯 Kotlin 音频模块 + 4 个独立卫星工程**，并非已经有 16 个 Android 模块。`tools/` 是开发与验收工具集，不计为业务模块。

## 3. `app` 当前源码分布

| 位置 | Kotlin 文件 | 行数 | 主要内容 |
|---|---:|---:|---|
| `com.deskpet.eyes` 根包 | 11 | 3,390 | Activity、`EyeView`、`BoopFaceView`、`EngineHolder` |
| `core` | 62 | 26,491 | 数据、记忆、人格、家庭、工具、任务、主动行为、采集、统计、AI 网关 |
| `engine` | 17 | 5,051 | 眼睛/表情引擎、状态与动画控制 |
| `voice` | 16 | 10,011 | Android 音频、Realtime、桌面监听、语音会话与计时；4 个纯算法已迁至 modules/audio |
| `platform` | 6 | 2,532 | KWS、摄像头存在感知、功耗模式 |
| `server` | 5 | 1,514 | 服务器客户端、闹钟与开机恢复 |
| **app main 合计** | **117** | **48,989** | 与 modules/audio main 合计仍为 121 / 49,582 |

`VoiceSession.kt` 为 5,293 行。它的构造参数只有 `Context` 与 `EyeEngine`，但内部直接构造音频、数据库、记忆、唤醒、Desktop、家庭等组件，并在初始化中修改全局采集、异步任务和家庭回调；`MainActivity` 是生产环境唯一构造入口。文件行数只是表象，真实问题是所有权和反向依赖未分离。

## 4. 当前构建与运行固定事实

- AGP 8.2.1、Kotlin Android 1.9.22、Gradle 8.2.1、JDK/JVM Target 17、compile/target SDK 34、minSdk 24。
- `applicationId=com.deskpet.eyes`，versionCode 5，versionName 1.4；包名、广播 Action 和数据库升级必须保持兼容。
- 外部依赖：OkHttp 4.12.0、CameraX 1.3.4、ML Kit Face Detection 16.1.7、`app/libs/sherpa-onnx-classes.jar`、JUnit 4.13.2；`modules/audio` 使用 Kotlin JVM 1.9.22、Java/Kotlin 17，无 Android 依赖。
- 默认 ABI 策略由 `-Pabi` 控制；日常真机只构建 arm64-v8a。没有 Room，也没有 `androidTest` 源集。
- `app/src/main/res` 未发现项目资源文件；Manifest 使用 Android 系统主题，界面主要由 Kotlin 与 WebView 资产构成。

## 5. 资源、原生库与数据归属现状

| 类型 | 当前位置 | R0 结论 |
|---|---|---|
| BoopFace | `app/src/main/assets/boopface/` | HTML/JS/SVG 运行时与皮肤整体留 app，R6 再迁移；不得破坏 3D、201 冰透蓝和 125% 方案 |
| KWS | `app/src/main/assets/kws/` | 关键词、tokens、encoder/decoder/joiner 模型留 app，R5 处理 |
| 声纹 | `app/src/main/assets/speaker/campplus_zh_en.onnx` | 留 app，R5 处理，禁止提交真实声纹 |
| 记忆提示词 | `app/src/main/assets/memory_manager_system_zh.txt` | 当前由 app 打包；R3 需明确资源所有者，不能复制出第二套提示词 |
| sherpa/ORT | `app/src/main/jniLibs/{arm64-v8a,x86_64}/` | KWS、声纹相关原生库；ABI 与打包 `pickFirsts` 必须保留 |
| llama | `app/src/main/jniLibs/arm64-v8a/libllama_jni.so`、`app/src/main/cpp/` | 仅 arm64 预编译库；CMake 源保留，当前 app Gradle 未配置 externalNativeBuild |
| 主数据库 | `DeskPetDb.kt`，`deskpet_chat.db`，schema v12 | 真实记忆、人格、家庭等数据不得随包迁移重建或清空 |
| 采集数据库 | `CaptureStore.kt`，`deskpet_capture.db`，v1 | 保留原始证据与会话关联 |
| 统计数据库 | `RuntimeStats.kt`，`deskpet_stats.db`，v1 | 与主库独立，保持名称和升级行为 |

## 6. R0 识别的模块候选

以下是依据现有代码形成的候选，不代表已建 Gradle 模块：

- 纯 JVM 音频核心：`SoftwareAgc`、`OrderedUplinkBuffer`、`WakeHandoffBuffer`、`AudioFrameMetadata`；R2 已原样迁至 `modules/audio` 并完成独立及真机回归。
- Android 音频设备层：`AudioEngine`、播放/采集、系统音频服务和设备能力。
- Realtime 会话：`VoiceSession`、Provider、路由、响应生命周期；R4 前不做大拆。
- 记忆：`core/memory` 14 文件 / 9,133 行，以及主数据库、模型网关和提示词资源的实际依赖。
- 视觉：`engine` + 根包视图 + BoopFace 资产。
- 平台与业务：`platform`、`core/household`、`core/tools`、`core/tasks`、`core/agent`、`core/proactive`、`server`。

## 7. R1 目标模块职责（已冻结）

### 7.1 业务模块

| 唯一目录 | 职责 | 明确不负责 | 独立验收重点 |
|---|---|---|---|
| `modules/audio` | PCM 值对象、AGC、帧缓冲、音频计时；R5 再界定 Android 采集/播放适配 | 唤醒决策、Realtime 会话、记忆 | 纯 JVM 算法/并发测试；设备音频单独 L2 |
| `modules/wakeword` | KWS 关键词、唤醒/关闭判定、模型与会话交接 | 通用 PCM 算法、对话状态 | 关键词/负例 JVM；sherpa 真机唤醒矩阵 |
| `modules/speech` | 声纹 embedding、说话人轮次协调与识别 | 家庭成员资料权威存储、通用对话 | 隔离声纹样本测试；真机拾音与 CampPlus 验证 |
| `modules/conversation` | 文字/Realtime 会话、Provider、轮次/取消/追问、对话历史应用逻辑 | 原始音频设备、记忆内部策略、UI | 文字与 Mock Realtime 独立测试；端到端语音回归 |
| `modules/memory` | 提取、整理、检索、纠正、遗忘、审计与上下文组装 | 通用数据库连接、模型 HTTP 实现、语音输入 | 同一正式逻辑的纯文字入口 + 隔离 DB + Mock/授权真实模型 |
| `modules/identity` | 家庭成员、身份资料、声纹档案与学习归属策略 | 声纹信号处理、人格生成 | 隔离资料库测试；真实家庭数据只读兼容 |
| `modules/personality` | 人格状态、成长、情绪/表达策略 | 3D 渲染、记忆存储、主动调度 | 确定性状态测试；人格数据升级兼容 |
| `modules/face` | 眼睛/表情状态、动画与动作语义 | Android 视图/WebView 宿主、会话调度 | 纯状态/动画轨迹测试；视觉效果由 display 验收 |
| `modules/display` | `EyeView`、BoopFace/WebView 与覆盖层渲染适配 | 表情业务决策、摄像头识别 | 截图/录屏与 JS bridge 真机回归 |
| `modules/tools` | 工具注册/执行、天气/搜索/时间/定位等信息能力 | 调度触发、会话轮次、模型连接所有权 | Mock 工具契约、隐私分流、失败/超时与预算测试 |
| `modules/scheduler` | 本地/服务器任务、提醒、闹钟、备用计划与恢复 | 自主行为决策、通用工具实现 | 假时钟、幂等、离线/重连、重启恢复与真机响铃 |
| `modules/autonomy` | Agent、世界状态、反思、主动行为与动作意图 | 底层任务触发、UI、原始记忆策略 | 固定世界状态/时钟下的决策与动作边界测试 |

### 7.2 基础模块与应用入口

| 目录 | 唯一职责 | 边界 |
|---|---|---|
| `foundation/model` | 文本/向量/本地 llama 等通用模型端口与适配、模型配置 | 不拥有对话轮次或记忆业务策略；Realtime Provider 归 conversation |
| `foundation/storage` | SQLite/Repository、偏好与文件存储适配、schema 升级基础设施 | 不解释记忆、人格或家庭业务规则 |
| `foundation/platform` | Android 系统服务、时钟、权限、网络、功耗、摄像头及服务器传输适配 | 不包含语音轮次和业务决策 |
| `foundation/diagnostics` | Capture、事件、运行/延迟统计、诊断协议 | 不反向控制业务；不得让诊断开关改变算法语义 |
| `app` | Manifest、Activity、权限、Debug 入口、依赖组装和跨模块编排 | 不保留第二套业务算法，不作为业务模块的实现依赖 |

### 7.3 目录与 Gradle 模块的决策

- 以上是 **16 个能力目录 + app**，不是立即创建 16 个 Gradle 模块的命令。
- R2 已建立且仅建立 `:modules:audio` 一个 Kotlin JVM 模块。其余目录在对应阶段有真实迁移文件和独立验收需求时才创建，当前不建空目录。
- Android 音频适配在 R5 根据 `AudioEngine` 实际依赖决定留在 app、并入 Android library，或增加有明确必要的 Android 子模块；不得预先扩大模块数。
- 一个能力只有一个权威实现。测试入口、Mock 和真实适配复用同一业务核心，不建立“app 版 / 模块版 / 测试版”三套实现。
