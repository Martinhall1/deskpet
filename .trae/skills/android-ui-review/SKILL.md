---
name: android-ui-review
description: 检查手机界面布局、颜色、动画流畅度和交互效果。实现 UI 相关功能后、或用户反馈显示异常时使用。通过 tools/screenshot.py 截图和 tools/record_screen.py 录屏采集实际画面，逐帧核对。静态截图不能判断动画流畅度。
---

# UI 检查与动画审查

## 采集

- 静态检查：`python tools/screenshot.py -o tools/output/ui_check.png`（多分辨率/多状态各截一张）
- 动态检查：`python tools/record_screen.py -d 5 -o tools/output/ui_check.mp4`
- 必要时拉取 View 层级：`adb shell uiautomator dump` + `adb pull`，检查控件边界与重叠

## 检查清单

- **布局**：元素是否越界、遮挡、错位；边距比例是否协调；适配目标分辨率（见 docs/DEVICE_PROFILE.md）。
- **颜色**：对比度可读、暗色模式下无异常底色、状态色一致。
- **动画**：
  - 必须看录屏，不能只凭一张截图判断流畅度。
  - 检查帧率是否稳定（跳帧）、动画结束状态是否正确、循环动画是否内存泄漏（长时间录屏后 `collect_metrics.py` 对比内存）。
  - 低帧率时先查主线程阻塞：`collect_logs.py --filter Choreographer`（Skipped frames 日志）。
- **交互**：点击区域大小是否易触达、连续快速点击是否崩溃、返回键/后台切换后状态是否正确。
- **异常状态**：权限拒绝、无网络、摄像头被占用时的 UI 表现。

## 输出

检查结果写入 docs/TEST_REPORT.md，附截图路径；发现的问题记入 docs/KNOWN_ISSUES.md。截图里的真实画面为准，不以代码"应该正确"为准。
