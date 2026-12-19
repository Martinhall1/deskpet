---
name: android-power-optimization
description: Android 设备功耗与性能分析。涉及耗电快、发热、内存增长、后台耗电、息屏功耗时使用。方法：先建基线，再改，再对比。测不到的数据必须标注不可测量，禁止编造数值。
---

# 功耗与性能分析

## 基线优先

优化前必须先建基线并记录到 docs/TEST_REPORT.md，否则无法证明优化效果：

```
python tools/collect_metrics.py --json --duration 300   # 长周期采样
python tools/probe_device.py --json                      # 设备状态快照
```

基线条件要固定：相同亮度、相同网络、相同前台应用、明确电源状态（亮屏/息屏）。

## 观测点

| 维度 | 数据源 |
|---|---|
| 电池/温度 | `dumpsys battery`、`dumpsys thermalservice`（collect_metrics.py 已封装） |
| CPU | `dumpsys cpuinfo`、`top -n 1` |
| 内存 | `dumpsys meminfo <pkg>`（关注 PSS TOTAL 趋势，多次采样看泄漏） |
| WakeLock | `dumpsys power` |
| 网络 | `dumpsys netstats`（周期性轮询是最常见耗电源） |
| 电量曲线 | `dumpsys battery --charge` / unplug 后按时间采样电量百分比 |
| 帧率/GPU | `dumpsys gfxinfo <pkg>` |

## 约束

- 只采只读数据。长时间采样的间隔和总时长要明确，不无限运行。
- 无法测量的指标（如无法读取的电池电流 mA）直接写"不可测量"，禁止编造。
- vivo 系统的后台管控（ice/fusion 省电框架）行为可能与原生不同，结论以真机实测为准。
- 对比结论必须包含：基线值 → 优化后值 → 采样条件。条件不一致的对比无效。
