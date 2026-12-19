---
name: adb-device-control
description: 通过 ADB 控制安卓设备的日常操作。需要安装 APK、启动/停止应用、截图、模拟点击、抓日志、查 CPU/内存/电池温度、检查权限时使用。所有操作优先调用 tools/ 下封装脚本，不手敲原始 adb 命令。只执行只读或明确授权的操作。
---

# ADB 设备控制

## 优先使用脚本（tools/ 目录）

| 操作 | 脚本 |
|---|---|
| 设备探测/信息采集 | `python tools/probe_device.py [--json]` |
| 截图 | `python tools/screenshot.py [-o out.png]` |
| 录屏 | `python tools/record_screen.py [-d 秒] [-o out.mp4]` |
| 日志收集 | `python tools/collect_logs.py [--filter 关键词] [--duration 秒]` |
| CPU/内存/电池/温度 | `python tools/collect_metrics.py [--json]` |
| 安装 APK | `python tools/deploy.py <apk路径>` |
| 启动/停止应用 | `python tools/launch.py --package <pkg> [--stop]` |
| 全部环境自检 | `python tools/doctor.py` |

多设备时所有脚本支持 `-s <序列号>` 指定设备。

## 脚本不覆盖时的原始命令

- UI 操作：`adb shell input tap/swipe/text/keyevent`（需先截图确认坐标）
- 包信息：`adb shell pm list packages -f | findstr <关键词>`、`adb shell dumpsys package <pkg>`
- 文件传输：`adb pull/push`
- 端口转发：`adb forward tcp:<本地> tcp:<设备>`

## 纪律

- 只执行只读命令或用户明确要求的写操作；不卸载系统应用、不修改系统设置。
- 长命令（logcat、screenrecord）必须带超时和结束条件，不无限挂起。
- 每次连接设备后先跑 `tools/probe_device.py` 确认设备在线和状态。
- 设备序列号等敏感信息不写入 git 提交和文档。
