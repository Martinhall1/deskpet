# 开发环境

更新时间：2026-12-19（Phase 0.5 实测）

> 路径约定：`%USERPROFILE%` = Windows 用户目录，`%LOCALAPPDATA%` = 用户本地 AppData，均避免在仓库中写死本地绝对路径。

## 主机环境

| 项目 | 值 |
|---|---|
| 操作系统 | Windows 11（内核 10.0.26300） |
| Git | 2.48.1.windows.1 |
| Python | 3.13.2 |
| Node.js / npm | 24.13.0 / 11.8.0 |
| ADB | 1.0.41 / 35.0.2-12147458（WSA platform-tools，已在 PATH） |
| PowerShell | 7.7.0（终端另可用 PowerShell 5） |
| 系统代理 | `127.0.0.1:7897`（仅 context7 MCP 需要代理访问外网，见 .trae/mcp.json） |

## Android 工具链（复用历史工程已有环境，未新下载 JDK/SDK）

来源：本机历史 Capacitor 工程（病历夹）与历史原生工程 19-llm-apk 实际使用同一套环境。

| 组件 | 版本 | 当前使用路径 | 说明 |
|---|---|---|---|
| JDK | Temurin 17.0.21.1+2 | `%USERPROFILE%\.jdks\temurin-17` | 从 `%LOCALAPPDATA%\Temp\android-build\jdk\jdk-17.0.21.1+2` 原样复制（原目录保留）；已设置用户级 `JAVA_HOME` |
| Android SDK | 34 | `%LOCALAPPDATA%\Android\Sdk` | 复制自 Temp 下已有 SDK：`platforms/android-34`、`build-tools/34.0.0`、`cmdline-tools/latest`、`platform-tools`、`licenses`；已设置用户级 `ANDROID_HOME` / `ANDROID_SDK_ROOT` |
| Gradle | 8.2.1 | `%USERPROFILE%\.gradle\wrapper\dists\gradle-8.2.1-all`（已缓存） | 项目使用自带 Gradle Wrapper，不单独装 Gradle |
| AGP | 8.2.1 | Gradle 缓存 `modules-2` 已有 | 与旧工程一致，离线可用 |
| Kotlin | 1.9.22 | Gradle 缓存 `modules-2` 已有 | 与旧工程一致，离线可用 |
| scrcpy | 5.1 (win64) | `%USERPROFILE%\.scrcpy\scrcpy-win64-v5.1` | 官方发布 zip，录制时 `ADB` 环境变量指向现有 adb，避免冲突 |
| ffmpeg | 9.0.2（imageio-ffmpeg 自带） | Python 包 `imageio-ffmpeg` | 仅用于视频解码校验与关键帧提取 |
| Android Studio | 未安装 | — | 本机探测未发现安装目录/最近工程记录；不影响命令行构建 |
| Android NDK | 26.1.10909125 | `%LOCALAPPDATA%\Android\Sdk\ndk\26.1.10909125` | Phase 6.5.4 用 sdkmanager 安装，用于交叉编译 `libllama_jni.so`（arm64-v8a） |
| CMake | 3.22.1 | `%LOCALAPPDATA%\Android\Sdk\cmake\3.22.1` | 同上，sdkmanager 安装；Gradle 主构建仍不依赖原生任务 |

未安装/未使用：Android Studio、独立安装的 Gradle（均不需要）。模拟器仅 WSA/已有 emulator，不作为主目标。

### Phase 6.5.4 Llama JNI 原生构建

- 源码：llama.cpp tag `b13665`（浅克隆到 `%TEMP%\deskpet_llama_b13665`，ASCII 路径避免 unity 生成源码中文路径 include 失败）
- 构建：`python tools/phase6/build_llama_jni.py [--clean]`（NDK 26.1 + CMake/Ninja，`GGML_CPU_KLEIDIAI=ON`、`GGML_CPU_ARM_ARCH=armv8.2-a+dotprod`、静态链接 llama/ggml，`llvm-strip --strip-unneeded`）
- 产物：`app/src/main/jniLibs/arm64-v8a/libllama_jni.so`（约 7.25MB）；模型文件独立存放应用外部私有目录，不入 APK

## 用户级环境变量（已写入用户环境，未改系统级）

- `JAVA_HOME=%USERPROFILE%\.jdks\temurin-17`
- `ANDROID_HOME=%LOCALAPPDATA%\Android\Sdk`
- `ANDROID_SDK_ROOT=%LOCALAPPDATA%\Android\Sdk`

当前已打开的终端/进程不会自动继承新变量：`tools/common.py` 的 `android_env()` 会读取 Windows 用户级变量或回退默认路径，脚本无需重启终端即可工作。

## 最小验证工程（android-smoke）

- 位置：`android-smoke/`，包名 `com.deskpet.smoke`，minSdk 24 / compileSdk 34 / targetSdk 34
- 依赖：仅 Android framework + Kotlin stdlib（无第三方库），支持 `--offline` 构建
- 关键配置：`gradle.properties` 中 `android.overridePathCheck=true`（项目路径含中文，AGP 默认拒绝）；`local.properties` 的 `sdk.dir` 指向本地 SDK（已 gitignore）
- 已知：本机增量构建首次/再次耗时均约 4.5 分钟（任务层面 11 executed / 22 up-to-date），原因待查（ISS-007）

## TRAE 能力（实测确认）

- Skills：项目级 `.trae/skills/<name>/SKILL.md` 可被 Skill 工具实际发现并加载（6 个核心技能已验证）。
- Rules：`.trae/rules/project_rules.md` 生效。
- MCP：项目级 `.trae/mcp.json` 已配置；**须在 TRAE 设置 → MCP → 打开「项目级 MCP」开关**后才会自动加载。当前 TRAE 会话工具列表未出现 context7/mobile-mcp（已通过独立 MCP 客户端实测两个 server 可用）。
- Subagent：内置 Explore / general-purpose 等，不支持自定义角色；角色分工用 Skills + 手动模型切换。
- 模型切换：由用户在对话界面手动选择，不支持自动切换；不虚构自动路由。

## 构建链复用结论

- 优先复用已有且兼容的 JDK 17 + SDK 34 + Gradle 8.2.1 + AGP 8.2.1 + Kotlin 1.9.22 组合，未升级、未重复安装。
- 不要卸载/改动 `%LOCALAPPDATA%\Temp\android-build` 与两个历史工程目录；新工程只引用副本或用户级缓存。
