# 测试报告（Phase 0.5 真实能力验收）

时间：2026-12-19 下午。目标设备：iQOO Neo7 竞速版（V2232A，Android 16 / OriginOS 6）。

## 一、最终验收表

| 功能 | 实际执行操作 | 测试结果 | 证据 | 遗留问题 |
|---|---|---|---|---|
| Skills 实际触发 | 用 TRAE Skill 工具依次加载 task-planner、adb-device-control、systematic-debugging、android-development、cost-aware-development、android-power-optimization | **PASS** | 每次返回 `Skill Path: <项目根>/.trae/skills/<name>` 与正文；按技能流程执行了任务拆解/环境探测/脚本调用 | test-driven-development、android-ui-review、find-skills、realtime-ai-integration 仅确认可发现，未在真实任务中单独触发；无技能冲突 |
| Context7 实际调用 | 独立 MCP 客户端握手 + `resolve-library-id` 3 项（CameraX ImageAnalysis / Choreographer / AudioRecord）+ 1 次 schema 调用 | **FAIL**（可连接，额度受限） | 握手 PASS（4.9.15, 2024-11-05）；工具返回 `Monthly quota exceeded. Create a free API key...`；TRAE 内因项目级 MCP 开关未开未加载 | 需用户打开 TRAE 设置→MCP→项目级 MCP 开关；可选注册免费 API Key（ISS-005/006） |
| Mobile MCP 实际调用 | mobile-mcp 1.0.23：列设备、屏幕尺寸/方向、启动/关闭 DeskPetSmoke、UI 元素列表、截图、点击按钮、左滑 | **PASS**（独立客户端） / **BLOCKED**（TRAE 内） | 设备列表含 V2232A Android 16；屏幕 2400x1080 landscape；点击前按钮 `TOGGLE clicks=1 PAUSED` → 点击后 `TOGGLE clicks=2 RUNNING`；截图保存 `tools/output/raw/mobile_mcp_screenshot.png`；terminate 后前台变为 com.android.settings | TRAE 内调用待打开项目级 MCP 开关后验证 |
| JDK | `java -version` / `javac -version`；用户级 JAVA_HOME 指向副本 | **PASS** | Temurin 17.0.21.1+2，`%USERPROFILE%\.jdks\temurin-17`（复制自已验证历史环境，原目录未动） | 无 |
| Android SDK | check_environment 探测；platforms/build-tools/cmdline-tools 列表 | **PASS** | SDK 34：`platforms/android-34`、`build-tools/34.0.0`、`cmdline-tools/latest`、`platform-tools`、`licenses`；路径 `%LOCALAPPDATA%\Android\Sdk` | 未安装 SDK 36（无需，复用既有 34 组合） |
| Gradle | `gradlew assembleDebug --offline` 经 tools/build.py 调用 | **PASS** | Gradle 8.2.1 wrapper（缓存 dist）、AGP 8.2.1、Kotlin 1.9.22；首编 252.7s（离线成功，781KB APK） | 曾有一次 266.9s 慢增量；后续冒烟内增量 25.9s/16.0s（ISS-007） |
| APK 编译 | `python tools/build.py --offline --project android-smoke` | **PASS** | `app/build/outputs/apk/debug/app-debug.apk` 781KB | 中文路径需 `android.overridePathCheck=true`（已配置） |
| APK 自动安装 | `python tools/deploy.py -s <序列号>` | **PASS** | `Success / PASS：已安装到设备`（含版本 1.1 覆盖安装） | vivo「超级守护」需在手机点授权，重装非全自动（ISS-008） |
| APP 自动启动 | `python tools/launch.py --package com.deskpet.smoke --activity .MainActivity` | **PASS** | `PASS：应用已启动`；uiautomator 显示 MainActivity 前台 | 无 |
| 自动截图 | `python tools/screenshot.py` | **PASS** | smoke_v1.png（58KB）、smoke_v1_clicked.png、smoke_v2.png（60KB）、smoke_screen.png；视觉确认：横屏全屏黑底、移动圆、状态/FPS/按钮 | 无 |
| 自动 UI 操作 | adb input tap 按钮中心 + uiautomator dump 前后比对；Mobile MCP 点击/滑动 | **PASS** | 点击 (1243,960)：`TOGGLE clicks=0 RUNNING` → `TOGGLE clicks=1 PAUSED`；日志 `CLICK clicks=1 running=false fps=60.0` | 无 |
| 自动录屏 | `python tools/record_screen.py -d 10`（scrcpy）；冒烟 `-d 5` | **PASS**（scrcpy 与 adb 回退均验证通过） | scrcpy: `scrcpy_10s.mp4` 457KB、`record_v2.mp4` 452KB、`smoke_record.mp4` 435KB，ffmpeg 解码 PASS，2400x1080 h264 59.2-59.6fps，10.49s；关键帧 1s/5s/9s 提取（~130KB），关键帧视觉确认画面正常；adb screenrecord 回退 199KB 也成功 | 录屏要求手机亮屏且解锁；偶发 USB 掉线需重试（ISS-001） |
| 日志过滤 | `python tools/collect_logs.py --filter DeskPetSmoke --tail 6` | **PASS** | 摘要输出 `STATUS running=... fps=60.0 clicks=... x=.. y=..`、`CLICK`、`APP_START version=1.1 build=2`；原始日志存 `tools/output/raw/logcat_*.log` | 无 |
| 性能采集 | `python tools/collect_metrics.py -s <序列号>` | **PASS** | `battery=41% temp=73.9°C wakelocks=0 cpu=21% TOTAL...`；冒烟中再次采集成功 | 温度取 thermalservice 最大值（含 CPU 传感器），非机身表面温度；精确电流不可测 |
| 增量编译 | 修改 MainActivity.kt（圆变 MAGENTA、BUILD 2、versionName 1.1）后再次 build | **PASS** | 增量日志 `11 executed, 22 up-to-date`；APK 重新生成；冒烟内增量 25.9s/16.0s | 一次异常慢增量 266.9s（ISS-007） |
| 重装与修改验证 | deploy → launch → screenshot → 日志 | **PASS** | v2 截图显示紫色圆、`BUILD: 2`、FPS 60.0；日志 `APP_START version=1.1 build=2` | 重装需 vivo 弹窗手动授权 |
| Git 版本管理 | `git init` + 敏感信息扫描 + 基线提交 | **PASS** | 见下节与 git log；`.gitignore` 排除 tools/output、构建产物、local.properties、密钥 | 仅本地提交，未上传远端 |
| 自动化冒烟测试 | `python tools/run_tests.py --smoke -s <序列号> --skip-install --record-seconds 5`（含编译） | **PASS** | 47.1s 全 9 项 PASS（环境探测/增量编译/启动/截图/点击/录屏/日志/性能/停止）；`--no-build --skip-install` 路径 27.0s 也 PASS | 不带 `--skip-install` 时安装步骤含 vivo 手动授权，已在单独运行中验证安装 PASS |
| 成本控制策略 | 更新 Rules 15-24 条 + cost-aware-development Skill + systematic-debugging Skill | **PASS** | 见 ../.trae/rules/project_rules.md、../.trae/skills/cost-aware-development/SKILL.md | 无 |

## 二、最小测试工程

- 位置：`android-smoke/`；包名 `com.deskpet.smoke`；横屏全屏（manifest landscape + 隐藏系统栏），黑色背景，自定义 `SmokeView` 用 Choreographer 驱动移动圆（v1 青色 → v2 紫色），Button `TOGGLE` 点击切换 RUNNING/PAUSED 并累加 clicks，左上角绘制状态/FPS/点击次数/圆坐标/BUILD 编号。
- 实测帧率：vivo 真机稳定 ~60fps（首秒窗口伪值 97.9 忽略）。
- 修改验证：`BUILD: 1 → BUILD: 2`、`Color.CYAN → Color.MAGENTA`、versionName `1.0 → 1.1`，增量编译+覆盖安装后截图与日志均确认生效。

## 三、MCP 与 ADB 脚本功能差异结论

| 能力 | ADB 脚本 | Mobile MCP | 选用建议 |
|---|---|---|---|
| 环境检查/构建/安装/启动/停止 | 完整封装、离线可跑、退出码清晰 | 可启动/终止/安装，但依赖 MCP 会话与网络包启动 | 自动化流水线用脚本 |
| 截图 | `screencap` 原始分辨率、快 | 提供缩放尺寸截图（base64） | 脚本为主；需语义化快速预览可用 MCP |
| UI 元素定位 | 需自己 `uiautomator dump` 解析 XML | 直接返回元素 ref/文本/坐标，可按文本点击 | **优先 Mobile MCP**（复杂界面/文本定位） |
| 点击/滑动 | `input tap/swipe` 坐标 | 支持坐标、元素 ref、方向滑动、批量命令 | 简单固定坐标用脚本；不确定布局用 MCP |
| 日志 | 批量 logcat + 摘要过滤 | 可拉实时设备日志（JSON） | 脚本（更可控的长日志处理） |
| 录屏 | scrcpy 稳定输出 mp4 + ffmpeg 校验 | 提供 start/stop screen recording（未在本阶段验证） | 脚本（已验证） |
| 跨设备/探索 | 需手写命令 | 设备列表、方向、应用列表、崩溃报告等语义化工具 | 探索性任务用 MCP |

## 四、失败与修复记录

1. AGP 拒绝中文路径 → 日志定位 `Your project path contains non-ASCII characters` → `gradle.properties` 加 `android.overridePathCheck=true` 后离线构建 PASS。
2. vivo 锁屏/熄屏导致截图全黑、scrcpy 无帧 → 解锁亮屏后正常；`record_screen.py` 增加 `mState=ON` 检查与提示。
3. vivo adb screenrecord 早先 INVALID_LAYER_STACK → 改用 scrcpy 方案；后续亮屏时 adb 回退也成功（记录在 ISS-004）。
4. 并发运行两个冒烟测试导致录屏文件被占用（PermissionError）与设备掉线 → 修复 `record_screen.py` 输出文件占用时改用时间戳新文件名；测试改为串行。
5. Context7 公共额度耗尽 + Node 不走系统代理 → 加代理 env 后握手与请求可发出但被额度拒绝；改用官方文档 WebFetch 并沉淀 docs/refs/android/。
6. vivo 安装确认（超级守护）阻塞 adb install → 用户手动授权后成功；冒烟增加 `--skip-install`。

---

# 测试报告（Phase 1 动态眼睛与生命感引擎）

更新时间：2026-12-19　工程：仓库根目录 Gradle 工程（`:app`，`com.deskpet.eyes`）

## 一、验收表

| 项目 | 结果 | 证据 |
|---|---|---|
| 离线编译（AGP 8.2.1 / Kotlin 1.9.22 / JDK 17 / SDK 34） | PASS | `tools/build.py --offline` 增量 225~284s，APK 820KB |
| 真机安装与启动 | PASS | `tools/deploy.py`、`tools/launch.py`；logcat `APP_START` |
| 全屏横屏、纯黑、无系统栏/挖孔黑边 | PASS | `VIEWPORT 2400x1080`（修复前 2313x1080） |
| 三套造型运行时切换（同一 APK） | PASS | `artifacts/phase1/styles_compare.png` + `shots/style_{A,B,C}.png` |
| 八种表情 + 进入/保持/退出过渡 | PASS | `artifacts/phase1/emotions_compare_{A,B,C}.png`；`emotion happy 1.0 2000` 3.8s 后自动回 neutral |
| 自然眨眼（2.5~7s 随机、连眨、左右眼时差） | PASS | 30s 待机视频抽帧统计闭合帧 → 约 3 次眨眼；logcat `BLINK #n` |
| 自然观察（随机方向 + 1~5s 停留 + 弹簧过冲） | PASS | 待机视频关键帧视线/形态变化；`look` 指令位移可测 |
| 微动作（尺寸/眼睑/视线/亮度，非持续抖动） | PASS | 待机视频；`microActive()` 控制停帧 |
| 触摸：左眼/右眼独立反馈、空白区看过去、长按开心 | PASS | `touch_interaction.mp4`；logcat `TOUCH_EYE 0/1`、`LONG_PRESS` |
| 睡眠（闭眼→渐黑→纯黑→停帧）与唤醒 | PASS | 亮度采样：0.24s 闭眼、约 2s 全黑；唤醒后恢复 |
| 运行时调参（不改 APK） | PASS | `cfg eye_width 320` → `eye_w=320`；`cfg eye_spacing 620`；`cfg color #FFB86B` |
| 参数 JSON 导出/导入 | PASS | `tools/eyes.py export/import`，导入后 style=B、spacing=700 |
| 电脑端调参面板（Tkinter） | PASS（冒烟） | `python tools/eyes_gui.py` 启动 6s 无异常；滑块/按钮逻辑未逐项人工点验 → 细项 NOT TESTED |
| 低功耗调度（60FPS 活跃 / 24FPS 待机 / 静止停帧） | PASS | 见 `artifacts/phase1/PERF_REPORT.md`；连续表情掉帧 5.6% |
| 视觉产物（3 造型对比、单造型截图、8 表情对比、3 段视频） | PASS | `artifacts/phase1/` |
| Release 包不含调试入口 | PASS（设计保证） | 接收器与命令解析仅存在于 `app/src/debug/`，release 不合并 |

## 二、真机验证发现并修复的问题

1. **启动崩溃**：`onCreate` 中 `window.insetsController` 在 decorView 创建前调用 → NPE。改为 `setContentView` 之后调用，并加 `onWindowFocusChanged` 兜底。
2. **画面整体右移 87px**：横屏挖孔安全区导致窗口 2313×1080。设置 `layoutInDisplayCutoutMode=ALWAYS` 后 `VIEWPORT 2400x1080`。
3. **三套造型差异过小**：初版三套都是椭圆。改为「超椭圆（oval）+ 杏仁形（almond）」两套几何：A 竖向圆润、B 圆角矩形（squareness 3.9）、C 横向杏仁（tips 收尖、上缘强弧线）。
4. **造型高度超出设定值 14%**：眼睑拱起未归一化，已按 `1/(1+dome)` 归一化。
5. **表情过激**：初版 happy/sleepy 几乎闭成一条线。按“剩余高度”重新标定（happy≈45%、sad≈70%、sleepy≈48%），并加入眼睑收拢导致的视觉中心下移补偿。
6. **睡眠渐黑不彻底**：停帧后 `nowMs` 不再推进，导致 `sleepStartedAt + 2600ms` 永不满足。改为睡眠期间持续推进帧（闭眼 24FPS、渐黑 60FPS、全黑后停帧）。

## 三、未验证 / 待用户主观验收

- 三套造型的主视觉选择：**NOT TESTED（需用户主观验收）**。
- 动画“自然度/可爱度”的主观评价：**NOT TESTED**。
- Tkinter 面板逐控件交互：**NOT TESTED**（仅冒烟启动）。
- 120Hz 高刷、长时间温升：见性能报告“未测量”。
