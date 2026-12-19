# 项目进度

更新时间：2026-12-19（Phase 1 完成，等待主观验收）

## 当前阶段：Phase 1 动态眼睛与生命感引擎（已交付，待用户体验验收）

工程：仓库根目录 Gradle 工程（`:app`，包名 `com.deskpet.eyes`，debug APK 820KB）

| 任务 | 状态 | 证据 |
|---|---|---|
| 正式工程骨架（复用 android-smoke 的 Gradle 8.2.1 / AGP 8.2.1 / Kotlin 1.9.22 / JDK 17 / SDK 34，离线构建） | done | `tools/build.py --offline` PASS |
| 参数化眼睛渲染（EyeConfig/EyeLayout/EyeGeometry/EyeRenderer，超椭圆 + 杏仁形两套几何，96 点解析采样，零逐帧对象分配） | done | `app/src/main/java/com/deskpet/eyes/engine/` |
| 三套造型 A/B/C 运行时切换（同一 APK） | done | `artifacts/phase1/styles_compare.png` |
| 八种表情（进入/保持/退出 + 强度 + 时长 + 平滑过渡） | done | `artifacts/phase1/emotions_compare_{A,B,C}.png` |
| 生命感：自然眨眼 / 自然观察 / 微动作 / 触摸反馈 | done | `artifacts/phase1/idle_30s.mp4`、`touch_interaction.mp4` |
| 行为与情绪分离（EyeEngine 对外 7 个接口：setEmotion/lookAt/blink/wink/setBehavior/sleep/wakeUp） | done | `EyeEngine.kt` |
| Debug-only 实时调参通道（adb 广播 + logcat 回传，release 不含） | done | `app/src/debug/`、`tools/eyes.py` |
| 电脑端调参：命令行 + JSON 导入导出 + Tkinter 面板 | done | `tools/eyes.py`、`tools/eyes_gui.py` |
| 低功耗调度（Choreographer，60/24FPS + 静止停帧 + OLED 漂移） | done | `AnimationEngine.kt`、`artifacts/phase1/PERF_REPORT.md` |
| 真机验证：截图、8 表情、触摸、眨眼、视线、睡眠唤醒、运行时调参 | done | `docs/TEST_REPORT.md` Phase 1 章节 |
| 性能基线四场景（静态黑屏/静态眼睛/自然待机/连续表情） | done | `artifacts/phase1/perf.json`、`PERF_REPORT.md` |
| 视觉产物（3 造型对比 + 单造型截图 + 8 表情对比 + 3 段视频） | done | `artifacts/phase1/`（视频不入 git） |

### 本阶段修复的真机问题

1. 启动 NPE（decorView 未创建就取 insetsController）。
2. 横屏挖孔安全区导致画面右移 87px。
3. 三套造型差异过小 → 引入杏仁形几何。
4. 造型高度未归一化（超出 14%）。
5. 表情过激（happy/sleepy 几乎闭成线）。
6. 睡眠渐黑不彻底（停帧后计时不推进）。

## 下一步（等待用户）

1. 用户主观验收三套造型与动画（选定主视觉、提出观感意见）。
2. 若需调整：优先用 `python tools/eyes.py` / `tools/eyes_gui.py` 实时调参，确认后再落回代码。
3. 验收通过后方进入 Phase 2（实时语音），当前不启动。

## 环境备注

- 构建：`python tools/build.py --offline`；安装：`python tools/deploy.py`（vivo 超级守护会拦 adb 安装，需手机端点「继续安装/授权本次安装」）。
- 调试：`python tools/eyes.py style C`、`emotion happy --intensity 0.8`、`look --x 0.5 --y -0.2`、`sleep/wake`、`config eye_width 320`、`export/import`。
- 性能：`python tools/perf_phase1.py --seconds 25`。

## Phase 0.5 记录（已完成）

环境探测（非 PATH 判定）、本地工具链复用、scrcpy 录屏封装、最小冒烟工程与全链路自动化、Git 基线提交等均已完成，详见 `docs/TEST_REPORT.md` 前半部分与 `docs/ENVIRONMENT.md`。
