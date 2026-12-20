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

## 2. vivo 真机场景（待用户确认后采集）

采集命令（每个场景独立采集 ≥10 分钟，人工切换场景，不调用付费 API 除非用户主动发起会话）：

```
python tools/power_probe.py --target vivo --duration 600 --interval 5 --output artifacts/phase3/power_vivo_<场景>.json
```

| 场景 | 状态 | CPU avg | PSS avg | 温度 avg/max | 电量变化 | 网络字节 | FPS | WakeLock |
|---|---|---|---|---|---|---|---|---|
| 原始待机基线 | NOT TESTED | — | — | — | — | — | — | — |
| 模拟黑屏静态（SLEEP） | NOT TESTED | — | — | — | — | — | — | — |
| 仅面部动画 | NOT TESTED | — | — | — | — | — | — | — |
| 仅本地唤醒 | NOT TESTED | — | — | — | — | — | — | — |
| 仅摄像头感知 | NOT TESTED | — | — | — | — | — | — | — |
| 摄像头 + 本地唤醒 | NOT TESTED | — | — | — | — | — | — | — |
| 实时语音会话（用户发起） | NOT TESTED | — | — | — | — | — | — | — |

## 3. 待确认问题

- vivo 上 `dumpsys gfxinfo` 的 `Total frames rendered` 是否可用（若不可用需改用 SurfaceFlinger/GPU 统计或录屏帧率分析）。
- vivo 真机 SLEEP 模拟黑屏后 CPU 是否能明显下降（取决于本地唤醒推理占用与系统调度）。
- 摄像头 1.2fps 降频与唤醒常驻的实际功耗占比，用于决定是否进一步降低唤醒推理频率。
