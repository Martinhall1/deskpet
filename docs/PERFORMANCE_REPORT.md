# Phase 4 性能报告（工程目标 vs 实测）

更新时间：2026-12-21
说明：以下均为**实测样本**（来源：pytest 输出、本地服务器 `/api/v1/admin/metrics`、WSA logcat）。Mock 搜索与 WSA 环回/`adb reverse` 结果不等同真实云端或局域网真机；样本量小，不构成统计保证。未测量项明确标 **NOT TESTED / UNKNOWN**，不把工程目标当结果。

## 1. 工程目标与实测对照

| 指标 | 工程目标 | 实测结果 | 样本 | 结论 |
|---|---|---|---|---|
| 普通聊天额外处理开销 | P95 < 100ms | 未做真实云端端到端测量；代码上普通闲聊不新增串行模型/网络调用，仅 tools 开启时在系统提示词追加约 180 字工具说明，工具仅在模型主动调用时执行 | — | **NOT TESTED（真实云端）**；P4.0 链路未改动 |
| 局域网工具调用 | P95 < 200ms | 服务器侧工具执行 p95=4ms（n=9，max=116ms 为首次 get_datetime 冷启动/调度抖动）；WSA 设备端 `ServerClient.executeTool` 总耗时（含 HTTP 经 adb reverse）：get_weather 47ms、create_task 81ms/128ms、stop_alarm 73ms；失败超时 15038ms 为当时 reverse 断开 | n=9（服务器），3~4（WSA） | 服务器侧 PASS；真实局域网 **NOT TESTED** |
| 服务器创建任务 | P95 < 100ms | `test_create_task_latency_p95`：server p50=0ms、p95=0ms、max=1ms（n=30）；HTTP wall p95=3.01ms（TestClient）；WSA admin `create_task_ms` n=3 avg=1.67ms、p50=1、p95=1、max=4 | n=30 + n=3 | PASS（本地/WSA 环回）；真机局域网 NOT TESTED |
| 服务器调度误差 | P95 < 1s | 真实时钟测试：`in_seconds=1` 创建→收到通知 lag=51ms（schedule n=1 avg/p50/p95/max=50~51ms）；WSA admin `schedule_lag_ms` n=3 avg=130ms、p50=164ms、p95=164ms、max=191ms | n=1 + n=3 | PASS（样本小） |
| 在线局域网设备投递延迟 | P95 < 500ms | 真实时钟测试：delivery lag=50ms（n=1）；WSA admin `delivery_latency_ms` n=3：p50=191ms、p95=191ms、max=95834ms；max 为离线设备重连后补发（sent_at - scheduled_for 包含离线等待），非在线延迟 | n=1 + n=3 | 在线样本 191ms < 500ms；真机局域网 NOT TESTED |
| 缓存天气查询 | P95 < 200ms | `test_cached_weather_latency_p95`：server p50=0ms、p95=0ms、max=0ms（n=20）；HTTP wall p95=3.01ms；WSA 仅调用 1 次未命中缓存（uncached server_ms=2ms） | n=20 | PASS（本地）；WSA 缓存命中未测 |
| 非缓存联网查询 | 尽量 < 3s | Mock 搜索：search_uncached p50=0ms（n=1）；weather_uncached server p50=2ms（n=1）；**真实百炼搜索未调用** | n=1（Mock） | Mock 链路 PASS；真实搜索 **NOT TESTED / UNKNOWN** |

## 2. 分项实测数据

### 2.1 本地 pytest 性能测试输出（2026-12-21）

```
create_task server p50=0ms p95=0ms max=1ms n=30; wall p95=3.01ms
weather cached server p50=0ms p95=0ms max=0ms n=20; wall p95=3.01ms
real clock: expected->received lag=51ms; metrics schedule={'n': 1, 'avg': 50.0, 'p50': 50, 'p95': 50, 'max': 50} delivery={'n': 1, 'avg': 50.0, 'p50': 50, 'p95': 50, 'max': 50}
5 passed, 1 warning in 1.69s
```

### 2.2 WSA 本地服务器 admin metrics 快照（2026-12-21 约 10:09，含 WSA 端到端操作）

```json
{
  "tool_latency_ms": {"n": 9, "avg": 14.11, "p50": 1, "p95": 4, "max": 116},
  "tool_latency_by_tool_ms": {
    "create_task": {"n": 3, "avg": 1.67, "p50": 1, "p95": 1, "max": 4},
    "get_datetime": {"n": 1, "avg": 116.0, "p50": 116, "p95": 116, "max": 116},
    "get_weather": {"n": 1, "avg": 2.0, "p50": 2, "p95": 2, "max": 2},
    "save_memory": {"n": 1, "avg": 1.0, "p50": 1, "p95": 1, "max": 1},
    "search_information": {"n": 1, "avg": 0.0, "p50": 0, "p95": 0, "max": 0},
    "search_memory": {"n": 1, "avg": 2.0, "p50": 2, "p95": 2, "max": 2},
    "stop_alarm": {"n": 1, "avg": 1.0, "p50": 1, "p95": 1, "max": 1}
  },
  "create_task_ms": {"n": 3, "avg": 1.67, "p50": 1, "p95": 1, "max": 4},
  "weather_cached_ms": {"n": 0, "avg": null, "p50": null, "p95": null, "max": null},
  "weather_uncached_ms": {"n": 1, "avg": 2.0, "p50": 2, "p95": 2, "max": 2},
  "search_uncached_ms": {"n": 1, "avg": 0.0, "p50": 0, "p95": 0, "max": 0},
  "schedule_lag_ms": {"n": 3, "avg": 130.0, "p50": 164, "p95": 164, "max": 191},
  "delivery_latency_ms": {"n": 3, "avg": 32020.0, "p50": 191, "p95": 191, "max": 95834},
  "ack_latency_ms": {"n": 3, "avg": 44515.33, "p50": 11579, "p95": 11579, "max": 112799}
}
```

说明：
- `get_datetime` 116ms 为首次工具调用（含首次 DB/工具路径冷启动及调度 tick 竞争），后续同机调用均为 0~4ms；样本 n=1，不足以判定为常态。
- `delivery_latency_ms.max=95834ms` 为离线期间触发、重连后补发的任务（等待时间计入 `sent_at - scheduled_for`），不是在线投递延迟；在线两次为 191ms。
- `ack_latency_ms` 反映的是测试脚本/用户从响铃到确认的间隔（例如自动脚本等待 `server alarm stop` 触发），不是系统处理延迟。
- 调度器健康：`/healthz` 显示 ticks 持续增长、errors=0、tick_ms_avg≈0；WSA 运行约 25 分钟无调度错误。

### 2.3 WSA 设备端实测（logcat）

- `SERVER_TOOL name=get_weather ok=true total_ms=47 server_ms=2`（设备 HTTP 总耗时含 adb reverse）
- `SERVER_TOOL name=create_task ok=true total_ms=81 server_ms=4`
- `SERVER_TOOL name=create_task ok=true total_ms=128 server_ms=0`
- `SERVER_TOOL name=stop_alarm ok=false total_ms=73 server_ms=1`（无活跃闹钟的结构化失败）
- `ALARM_PREPLAN trigger=... at=1797818158901` 收到时间 09:55:44.526（提前约 14.4s）
- 本地备用计划响铃 09:55:59.220；服务器通知 `ALARM_DEDUP` 09:55:59.762；无二次响铃
- 服务器 trigger `scheduled_for=1797818158901`、`fired_at=1797818159092` → 191ms（含调度 tick ≤200ms + 投递）

## 3. 用户体感全链路时间戳（要求项）现状

要求记录：用户说话结束 → 模型工具请求 → 手机收到工具请求 → 服务器收到请求 → 工具执行完成 → 结果回填模型 → 首帧音频到达 → 实际开始播放，并统计 P50/P95/max/n。

| 环节 | 现状 |
|---|---|
| 用户说话结束 | 手机端 `tSpeechStopped`（VoiceSession，用于 `latFirstAudio/latPlay/latTurn`），已有本地统计；未与服务器工具时间戳串联 |
| 模型工具请求 | `QwenOmniProvider` 收到 function call 时开始计时（`TOOL_CALL`/`TOOL_OUTPUT` 日志、`onToolExec` 回调） |
| 手机收到工具请求 | 同上（`callAt`）；`ToolExecutor` 记录本地/服务器工具分支 |
| 服务器收到请求 | `tool_calls.request_at`（服务器时钟）与 `completed_at/duration_ms` 已落库；`/admin/tool-calls` 可查 |
| 工具执行完成 | `tool_calls.completed_at/duration_ms` + `SERVER_TOOL total_ms/server_ms` 日志 |
| 结果回填模型 | `QwenOmniProvider` 记录 `TOOL_OUTPUT total_ms`（回填耗时） |
| 首帧音频到达 | `VoiceSession` `latFirstAudio`（P50/P95/max/n 通过 `statsJson` 输出） |
| 实际开始播放 | `latPlay`（P50/P95/max/n 通过 `statsJson` 输出） |
| 工具耗时统计 | `VoiceSession.latTool` 纳入 `statsJson` 的 `"tool"` 字段；服务器 `/admin/metrics` 按工具统计 |

**限制（如实说明）**：本轮未实现跨端统一 trace_id 串联的完整链路采样，因此「用户说完→工具请求→服务器→回填→首帧→播放」的端到端联合分位数 **NOT TESTED**；已有分段指标可在真实付费语音验证时补齐。真实云端首帧延迟沿用 P4.0 真机基线（句末→首帧约 596～624ms，样本有限），本阶段未改动音频链路，也未在真实云端重新测量。

## 4. 慢查询交互

- 设计：联网查询较慢时使用思考表情（VoiceSession THINKING 状态/表情）作为反馈，避免频繁播报“正在查询”；系统提示词要求直接调用工具后自然回复。
- 实测：Mock 查询瞬时完成，未触发慢查询分支；真实百炼搜索耗时与交互 **NOT TESTED**。

## 5. 结论

- 服务器本地/WSA 环回下，创建任务、缓存天气、调度与在线投递均满足工程目标（样本量小，真实局域网/真机待验证）。
- 真实云端普通聊天开销、真实百炼搜索耗时、跨端完整体感链路分位数、vivo 真机延迟均 **NOT TESTED**；后续在用户授权的少量真实调用与真机集中验证中补齐并更新本报告。
