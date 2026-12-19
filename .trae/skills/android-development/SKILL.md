---
name: android-development
description: Android 原生开发（Kotlin）。涉及 Activity/Service/生命周期、权限、CameraX、音频录制播放、协程与线程管理、Gradle 构建配置、不同 Android 版本兼容性时使用。技术细节优先查官方文档（可用 Context7 MCP），不凭记忆写 API。
---

# Android 开发要点

## 目标设备约束

- 目标：旧 vivo 手机（具体型号见 docs/DEVICE_PROFILE.md），不 Root、不解锁 Bootloader、不改系统分区。
- 兼容性以 minSdk = 设备实际 Android 版本为准，代码中用 `Build.VERSION` 判断做版本分支。

## 高频陷阱清单

- **生命周期**：Service/协程/CameraX 必须在对应生命周期节点释放（onDestroy/onStop）；前台服务需声明 foregroundServiceType 并申请对应权限。
- **权限**：Android 6.0+ 运行时权限（CAMERA、RECORD_AUDIO）；Android 10+ 后台位置限制；Android 13+ POST_NOTIFICATIONS 需单独申请。vivo 的 permissioncontroller 有自有行为，权限被拒需实测确认。
- **CameraX**：绑定用 `ProcessCameraProvider.unbindAll()` 释放；旧机型上 ImageAnalysis 分辨率降级要实测，不要假设支持所有 size。
- **音频**：AudioRecord/AudioTrack 用完必须 release；WebRTC/流式播放注意 AudioAttributes 用途标记，影响系统音频路由与功耗。
- **线程**：主线程禁止网络和磁盘 IO；协程作用域绑定 lifecycle，避免 GlobalScope 泄漏。
- **功耗**：WakeLock 用完立即 release；高帧率 UI 动画注意帧率上限（旧机型 60fps 电池有限）；网络轮询改推送/长连接。

## 工作方式

- API 用法不确定时用 Context7 MCP 查 Android 官方文档，或查 developer.android.com，不猜。
- 每次修改后必须走 tools/build.py 编译 + tools/deploy.py 部署到设备实测，编译通过不等于功能正常。
- Gradle/AGP 版本与 JDK 版本强相关（AGP 8.x 需 JDK 17），升级前查兼容矩阵。

## 环境探测纪律（重要）

- **禁止仅凭 PATH 和环境变量判断软件未安装**。本机历史工具链可能在非标准目录（如旧工程的 local.properties、`%LOCALAPPDATA%\Temp\android-build`、`~/.jdks`、`~/.gradle/wrapper/dists`）。
- 判断环境状态一律先运行 `python tools/check_environment.py`，或手工检查以下位置：
  - JDK：`JAVA_HOME`、`~/.jdks`、Android Studio `jbr` 目录、旧工程 local.properties 指向的目录
  - SDK：`ANDROID_HOME`、`ANDROID_SDK_ROOT`、`%LOCALAPPDATA%\Android\Sdk`、旧工程 local.properties 中的 `sdk.dir`
  - Gradle：`~/.gradle/wrapper/dists`、`~/.gradle/caches/modules-2/files-2.1`（AGP/Kotlin 缓存版本）
  - 历史工程：扫描常见开发目录中的 `gradlew` / `local.properties`
- 优先复用已有且互相兼容的 JDK + SDK + Gradle + AGP + Kotlin 组合（当前项目基线：JDK 17 / SDK 34 / Gradle 8.2.1 / AGP 8.2.1 / Kotlin 1.9.22，详见 docs/ENVIRONMENT.md），缺失依赖优先利用 Gradle 缓存离线构建，不盲目升级或重复安装。
- 注意区分 Windows 宿主机与 WSL/隔离环境，路径和工具可能不同。

## WSA 优先验证（本项目）

- 修改后先在 WSA 跑通：`python tools/build.py --offline` → `python tools/deploy.py --target wsa` → `python tools/run_tests.py --smoke --target wsa --skip-install`。
- WSA 是 x86_64 / API 34：编译产物必须同时兼容 arm64（真机）与 x86_64（WSA）；新增依赖优先选纯 Java/Kotlin（如 OkHttp）而不是含 native so 的库，否则 WSA 会缺 ABI。
- 音频/麦克风相关代码在 WSA 只能验证流程，不能验证回声与音质；AEC/NS 能力用 `AUDIO_IN ... aec=` 日志判断。
- 中文路径工程：Kotlin 增量缓存偶发编码错乱，`tools/build.py` 已内置自愈重试。
