# 自动休眠与低功耗（Phase 3.6）

代码：`platform/power/PowerModeManager.kt`、`MainActivity.kt`、`EyeView.onInteraction`、`VoiceSettings`（`powerEnabled/drowsySec/sleepSec/thermalLimitC`）

## 1. 运行模式

| 模式 | 条件 | 行为 |
|---|---|---|
| ACTIVE | 云端会话进行中（唤醒/连接/听/想/说/连续交流） | 正常显示与实时音频；重置无人计时 |
| COMPANION | 摄像头检测到人，无对话 | 本地唤醒待命；摄像头低频；显示注视 |
| IDLE | 无人/无交流 | 默认；30s 后困倦（打哈欠 + 困倦表情），60s 后进入 SLEEP |
| SLEEP | 超过 `sleepSec`（默认 60s）无人物且无交互 | 模拟黑屏（隐藏画面、停止动画帧、`EyeView.onPause`），断开云端会话，摄像头降频，仅保留本地唤醒 |
| PRIVACY | 设置隐私模式 | 麦克风关闭（语音与唤醒不可用），界面提示隐私模式 |
| THERMAL_LIMIT | 电池温度 ≥ `thermalLimitC`（默认 43℃，回落到 40℃ 以下退出） | 摄像头降频、降低刷新，提示休息 |

- 未开启摄像头时：以「最后交互时间」作为无人计时基准（仍会自动困倦/睡眠）。
- 时间参数可配置（`VoiceSettings.drowsySec/sleepSec`，调试命令 `power config <drowsy> <sleep>`）。

## 2. 唤醒与恢复

- 检测到人（`user.arrived`）、唤醒词（`WAKE_DETECTED`）、任意触摸（`EyeView.onInteraction`）、开始会话都会立即唤醒：恢复画面、`engine.wakeUp()`、重置计时。
- 会话进行中不会进入睡眠；会话空闲超时/连续交流超时断开后按无人计时重新计算。
- 睡眠是应用级模拟黑屏，不修改系统息屏时间、不关闭系统显示（真机长期功耗收益需实测）。

## 3. 验证记录（WSA，2026-12-20）

| 项 | 结果 | 证据 |
|---|---|---|
| 30s 困倦 | PASS | `power idle 31000` → `drowsy=true`，`POWER_DROWSY` 日志 |
| 60s 睡眠 + 模拟黑屏 | PASS | `power idle 61000` → `mode=SLEEP, sleeping=true, blackout=true`，`POWER_SLEEP enter` |
| 唤醒恢复 | PASS | `power wake` → `sleeping=false, blackout=false, mode=IDLE`，`POWER_WAKE` 日志 |
| 温度读取 | PASS（WSA 模拟电池 25℃） | `battery_temp:25`；未触发高温 |
| 各模式真实功耗/温度/续航（CPU/内存/FPS/电池/网络/WakeLock） | NOT TESTED / BLOCKED（需 vivo 真机长时间采集） | 见 REAL_DEVICE_CHECKLIST.md 与测试报告 |

## 4. 真机功耗测试方案（待执行）

对比场景（每场景 ≥10 分钟，记录 CPU、内存、FPS、电池温度、电流/电量变化、网络流量、WakeLock）：

1. 系统待机原始基线（APP 前台模拟黑屏前）
2. 应用模拟黑屏静态（SLEEP）
3. 仅面部动画（COMPANION/IDLE）
4. 仅本地唤醒（关闭动画/摄像头，前台黑屏）
5. 仅摄像头感知
6. 摄像头 + 本地唤醒
7. 实时语音会话（需用户主动发起，真实 API 计费）

使用 `tools/collect_metrics.py --target vivo`（需扩展 target 参数）或 `tools/power_probe.py`（待新增）采集，报告写入 `docs/POWER_REPORT.md`（真实数据前不得填数值）。
