# DeskPet 模块现状与目标职责

更新时间：2027-01-01
当前阶段：R0（真实工程盘点）

> 本文同时保存“当前真实结构”和后续 R1 冻结的目标结构。当前事实不能被目标目录替代；迁移状态以 `REFACTOR_PROGRESS.md` 为准。

## 1. 基线与统计口径

- Git 基线：`0e409557c7d9f1be3e69055e57de6fd2b3e57bb7`，分支 `main`。
- 根 Gradle 工程只有 `:app` 一个模块；`android-smoke`、`bench` 是独立 Gradle 工程，`xiaoqi-core`、`voice-analysis` 是独立 Python 工程。
- 行数为对应源码文件 `splitlines()` 的物理行数，不代表复杂度或验收完成度；排除构建产物、缓存和依赖环境。
- 本阶段只完成静态盘点。基线 APK 编译、JVM、设备和云端测试在本轮尚未执行，均为 **NOT_TESTED**，历史结果只作背景。

## 2. 当前真实工程单元

| 工程单元 | 构建关系 | 语言/源码规模 | 当前职责 |
|---|---|---:|---|
| `app` | 根工程唯一 Gradle 模块 | Kotlin main 121 文件 / 49,582 行；debug 3 / 4,143；test 13 / 1,356 | Android 应用、全部端侧业务能力、12 个 JVM 测试类及 1 个 AGC 回放 CLI |
| `android-smoke` | 独立 Gradle 工程 | Kotlin 1 / 185 | 独立 Android 冒烟工具，不属于根工程 |
| `bench` | 独立 Gradle 工程 | Kotlin 16 / 2,781 | 基准/分析工具，不属于根工程 |
| `xiaoqi-core` | Python 包 + 测试 + 模拟设备脚本 | Python 25 / 5,738（包 18 / 4,162，测试 6 / 1,445，模拟脚本 1 / 131） | 家庭服务器、设备、任务、工具、记忆和 WebSocket |
| `voice-analysis` | 独立 Python 工程 | `src` 下 Python 24 / 4,456 | GPU 本地音频回放与分析 |

因此，当前不是“已经有 16 个 Android 模块”，而是 **1 个 Android 应用模块 + 4 个独立卫星工程**。`tools/` 是开发与验收工具集，不计为业务模块。

## 3. `app` 当前源码分布

| 位置 | Kotlin 文件 | 行数 | 主要内容 |
|---|---:|---:|---|
| `com.deskpet.eyes` 根包 | 11 | 3,390 | Activity、`EyeView`、`BoopFaceView`、`EngineHolder` |
| `core` | 62 | 26,491 | 数据、记忆、人格、家庭、工具、任务、主动行为、采集、统计、AI 网关 |
| `engine` | 17 | 5,051 | 眼睛/表情引擎、状态与动画控制 |
| `voice` | 20 | 10,604 | 音频、Realtime、桌面监听、语音会话及音频核心算法 |
| `platform` | 6 | 2,532 | KWS、摄像头存在感知、功耗模式 |
| `server` | 5 | 1,514 | 服务器客户端、闹钟与开机恢复 |
| **合计** | **121** | **49,582** | |

`VoiceSession.kt` 为 5,293 行。它的构造参数只有 `Context` 与 `EyeEngine`，但内部直接构造音频、数据库、记忆、唤醒、Desktop、家庭等组件，并在初始化中修改全局采集、异步任务和家庭回调；`MainActivity` 是生产环境唯一构造入口。文件行数只是表象，真实问题是所有权和反向依赖未分离。

## 4. 当前构建与运行固定事实

- AGP 8.2.1、Kotlin Android 1.9.22、Gradle 8.2.1、JDK/JVM Target 17、compile/target SDK 34、minSdk 24。
- `applicationId=com.deskpet.eyes`，versionCode 5，versionName 1.4；包名、广播 Action 和数据库升级必须保持兼容。
- 外部依赖：OkHttp 4.12.0、CameraX 1.3.4、ML Kit Face Detection 16.1.7、`app/libs/sherpa-onnx-classes.jar`、JUnit 4.13.2。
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

- 纯 JVM 音频核心：`SoftwareAgc`、`OrderedUplinkBuffer`、`WakeHandoffBuffer`、`AudioFrameMetadata`。
- Android 音频设备层：`AudioEngine`、播放/采集、系统音频服务和设备能力。
- Realtime 会话：`VoiceSession`、Provider、路由、响应生命周期；R4 前不做大拆。
- 记忆：`core/memory` 14 文件 / 9,133 行，以及主数据库、模型网关和提示词资源的实际依赖。
- 视觉：`engine` + 根包视图 + BoopFace 资产。
- 平台与业务：`platform`、`core/household`、`core/tools`、`core/tasks`、`core/agent`、`core/proactive`、`server`。

## 7. 目标模块职责（R1 待冻结）

R1 将在这里补充 12 个业务目录、4 个基础目录与 app 的职责、允许依赖和独立验收方式。目标目录不等于必须创建 16 个 Gradle 模块；只有独立编译、独立测试或依赖隔离能带来实际收益时才建立模块。
