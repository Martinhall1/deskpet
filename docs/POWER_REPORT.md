# 功耗与性能实测报告（Phase 3.6）

更新时间：2026-12-20

> 原则：只记录真实采样数据；vivo 真机各场景尚未采集，保持 NOT TESTED，不填估算值。

## 1. WSA 相对参考（不作为真机功耗结论）

命令：`python tools/power_probe.py --target wsa --duration 15 --interval 3 --output artifacts/phase3/power_wsa_relative.json`
环境：WSA Android 14 x86_64（桌面虚拟化，电池为模拟值 100%/25℃，无真实功耗意义）。

| 指标 | 实测 |
|---|---|
| 整机 CPU 占用 | 20.4% ~ 25.1%（平均约 22%） |
| APP PSS 内存 | 107.5 ~ 108.1 MB（平均约 107.7MB） |
| 网络字节（15s） | 0（待机本地监听，无云端连接） |
| FPS（dumpsys gfxinfo） | 0（WSA 上该指标不可用/静止停帧） |
| 电池温度 | 25.0℃（模拟值，无参考意义） |

结论仅用于确认采样脚本可用、待机无网络流量、内存稳定无明显增长。

## 2. vivo 真机场景（Phase 3.9：脚本与场景入口已就绪）

采集命令（每个场景独立 ≥10 分钟，人工切换场景；正式采集期间不录屏、不调付费 API）：

```
python tools/real_device_validation.py --target vivo --power --power-scenario blackout --power-seconds 600
python tools/real_device_validation.py --target vivo --power --power-scenario animation --power-seconds 600
python tools/real_device_validation.py --target vivo --power --power-scenario wake --power-seconds 600
python tools/real_device_validation.py --target vivo --power --power-scenario camera --power-seconds 600
python tools/real_device_validation.py --target vivo --power --power-scenario camera_wake --power-seconds 600
python tools/real_device_validation.py --target vivo --stability --hours 0.5   # 30 分钟
python tools/real_device_validation.py --target vivo --stability --hours 2
python tools/real_device_validation.py --target vivo --stability --hours 8
```

场景与限制：
- A（系统原始待机）：需退出 APP 后采基线，本脚本只采 APP 运行态，需人工记录手机自带电量统计。
- H（实时语音会话）：仅在用户主动发起真实会话时采集，会产生费用。
- USB 供电下看不到掉电速率，只能比较 CPU/PSS/温度/网络/WakeLock；电量结论需拔线测试。
- 屏幕亮度、充电状态、环境温度需固定，否则数据不可横向比较。

| 场景 | 状态 | CPU avg | PSS avg | 温度 avg/max | 电量变化 | 网络字节 | FPS | WakeLock |
|---|---|---|---|---|---|---|---|---|
| A 系统原始待机 | NOT TESTED（需退出 APP 后人工采集） | — | — | — | — | — | — | — |
| B 纯黑停帧（SLEEP） | NOT TESTED | — | — | — | — | — | — | — |
| C 仅面部动画 | NOT TESTED | — | — | — | — | — | — | — |
| D 仅本地唤醒 | NOT TESTED | — | — | — | — | — | — | — |
| E 仅摄像头检测 | NOT TESTED | — | — | — | — | — | — | — |
| F 摄像头 + 语音唤醒 | NOT TESTED | — | — | — | — | — | — | — |
| G 完整日常陪伴 | NOT TESTED | — | — | — | — | — | — | — |
| H 实时语音对话 | NOT TESTED | — | — | — | — | — | — | — |

真机功能级实测（非功耗）：SLEEP 进入/黑屏/唤醒逻辑 PASS；摄像头无人时 1.2fps、单帧 25~35ms；唤醒常驻可正常加载模型。

## 3. 待确认问题

- vivo 上 `dumpsys gfxinfo` 的 `Total frames rendered` 是否可用（若不可用需改用 SurfaceFlinger/GPU 统计或录屏帧率分析）。
- vivo 真机 SLEEP 模拟黑屏后 CPU 是否能明显下降（取决于本地唤醒推理占用与系统调度）。
- 摄像头 1.2fps 降频与唤醒常驻的实际功耗占比，用于决定是否进一步降低唤醒推理频率。
