# Phase 4 测试报告（4.1～4.5）

更新时间：2026-12-21
范围：xiaoqi-core 服务器、Android 桌宠接入、Web 管理页、模拟设备、天气/信息/记忆查询、任务调度。
原则：仅记录实际执行结果；未执行项标 **NOT TESTED**；Mock/模拟设备结果不等同真实云端/真实音箱；WSA 通过不等同 vivo 真机通过。

## 1. 测试环境

- 本机：Windows + Python 3.13（`xiaoqi-core/.venv`）+ 本地 uvicorn `127.0.0.1:8787`（`XIAOQI_PROVIDER_MODE=mock`，admin token 本机 data 文件）
- 远端：xubuntu（SSH 别名 `xubuntu`，用户 `ander`），`/home/ander/xiaoqi-core`，systemd user service，`127.0.0.1:8787`，Mock 模式（未填百炼 Key）
- Android：WSA `emulator-5558`（Android 14），Debug APK `app-debug.apk`（106558 KB），`adb reverse tcp:8787 tcp:8787`
- 可控时钟：`FakeClock`（起点 2026-12-21 09:00 周一，Asia/Shanghai）；真实时钟仅用于延迟测试
- 真实百炼付费调用：**未执行**（未获授权）；真实 vivo 真机：**未安装/未执行**

## 2. 自动化测试汇总

| 套件 | 命令 | 结果 |
|---|---|---|
| xiaoqi-core 全部测试（本机） | `.venv\Scripts\python.exe -m pytest -q` | **36 passed in 11.10s** |
| xiaoqi-core 全部测试（xubuntu） | `.venv/bin/python -m pytest -q` | **36 passed**（部署验证时） |
| 性能测试单独输出 | `pytest -q tests/test_performance_api.py -s` | **5 passed in 1.69s**（数值见 PERFORMANCE_REPORT.md） |
| WSA 标准冒烟 | `python tools/run_tests.py --smoke --target wsa` | 编译/安装/启动/截图/SQLite/结束截图/停止 PASS；双击手势 + 随后的 Mock 会话 FAIL（环境原因，见 §4） |
| Phase 3 核心自检（WSA） | Debug `selftest` | 19 项检查全部 `true` |
| P4.0 Mock 会话（WSA 手动） | Debug `voice mock` → `voice state` → `voice stop` | turns=2；AUDIO_IN / MOCK_ROUND 1 done / LISTENING / THINKING / SPEAKING / DB_MSG user+assistant / SESSION_STOP / AUDIO_RELEASED 全部命中 |

## 3. 22 项验收场景逐项结果

| # | 验收项 | 服务器自动化（pytest） | WSA 设备实测（2026-12-21） | vivo 真机 |
|---|---|---|---|---|
| 1 | 创建一次性闹钟 | PASS：`test_one_time_alarm_create_fire_ack` | PASS：`tool create_task {"title":"WSA Tool Alarm","task_type":"ALARM","in_seconds":15,...}` → 到点响铃 → 停止 → trigger `acknowledged` / delivery `acked` / task `completed` | NOT TESTED |
| 2 | 创建倒计时 | PASS：`test_one_time_alarm_create_fire_ack`（TIMER）+ `in_minutes/in_seconds` | PASS：`in_seconds` 闹钟链路（Timer 同路径，未单独用 TIMER 类型在 WSA 跑） | NOT TESTED |
| 3 | 创建周期任务 | PASS：`test_recurring_ack_does_not_cancel_future`、`test_cross_day_month_year_recurrence`、`test_recurring_creation_with_past_base_rolls_to_next` | 未单独在 WSA 跑（服务器测试覆盖 daily/weekdays/weekly/monthly/interval 与跨天/月/年） | NOT TESTED |
| 4 | 修改任务 | PASS：`test_update_task_invalidates_old_preplan`、`test_update_offline_device_preplan_records_undelivered` | 未单独在 WSA 跑（API/工具路径由 pytest 覆盖） | NOT TESTED |
| 5 | 取消任务 | PASS：`test_cancel_task_and_bulk_confirm` | PASS：`server cancel <task_id>` → `status:"cancelled"`、`invalidated_preplans:1`（贪睡子任务） | NOT TESTED |
| 6 | 贪睡功能 | PASS：`test_snooze_stops_others_and_reschedules` | PASS：`WSA Snooze Test 2` 响铃 → `server alarm snooze 2` → 原 trigger `snoozed`，新建子任务（parent_task_id + metadata.snooze_of/snooze_minutes，+2min），随后取消成功 | NOT TESTED |
| 7 | 多设备广播 | PASS：`test_timer_broadcast_and_ack_stops_other_devices`、`test_admin_broadcast_and_delivery_receipt`、模拟 3 设备 | 未在 WSA 同时跑多设备（xubuntu 真实 e2e：deskpet_01/phone_01/speaker_01 同时收到 all_devices 闹钟并自动 ack，PASS） | NOT TESTED |
| 8 | 单设备确认后其他设备停止 | PASS：`test_timer_broadcast_and_ack_stops_other_devices`（其他设备收到 `notification.stop`、delivery stopped） | 单设备 WSA 无法验证多端停止；xubuntu 3 模拟设备 e2e 已覆盖 | NOT TESTED |
| 9 | 创建任务后关闭创建端 | PASS：`test_creator_offline_still_schedules_with_fallback` | PASS（离线分支）：WSA WS 断开期间创建任务 → `targets_online:[]`、`warning:target_offline`；到点 delivery `offline` 未标成功；重连后补发并 ack | NOT TESTED |
| 10 | 服务重启后继续调度 | PASS：`test_service_restart_persists_and_continues`（独立容器重启后继续触发） | 未在 WSA 跑（xubuntu systemd restart 未做专门任务断言；pytest 已覆盖） | NOT TESTED |
| 11 | 设备断网重连 | PASS：`test_ws_heartbeat_capabilities_and_reconnect`、`test_offline_device_gets_pending_on_reconnect_and_expired` | PASS（被动验证）：WSA adb reverse 失效导致 WS 断开 → 自动重连成功（`SERVER_WS_OPEN`）→ `state.sync`；离线期间任务重连后补发并最终 ack | NOT TESTED |
| 12 | 消息重复投递 | PASS：`test_idempotent_create_and_duplicate_dispatch_protection`、重复 ack 幂等 | PASS：本地备用计划先响铃，随后服务器通知到达 `ALARM_DEDUP reason=ringing`，未二次响铃；`ACK` 重复幂等 | NOT TESTED |
| 13 | 过期消息处理 | PASS：`test_expired_trigger_not_delivered`、`test_offline_device_gets_pending_on_reconnect_and_expired`（超期标 expired，迟到 ack `late_ack:true`） | 未在 WSA 单独跑（需等待 600s 有效期，服务器测试用 FakeClock 覆盖） | NOT TESTED |
| 14 | 跨天/跨月/跨年 | PASS：`test_cross_day_month_year_recurrence`、`test_calculate_date_operations` | 不适用（服务器逻辑） | NOT TESTED |
| 15 | 服务暂时不可用 | PASS：`test_weather_need_city_and_stale_cache_degradation`（Provider 失败用过期缓存标 stale_cache）；客户端 `server_unreachable` 归一化 | PASS（被动验证）：WSA 一次工具调用遇服务器超时返回 `{"ok":false,"error":"server_unreachable","message":"SocketTimeoutException"}`，未崩溃；重连后恢复 | NOT TESTED |
| 16 | 天气查询及上下文追问 | PASS：`test_weather_query_context_cache_and_refresh`（today/tomorrow/后天/分时/降雨/带伞/穿衣/北京/上海/默认城市） | PASS（Mock）：`server city Shanghai` → `tool get_weather {}` 返回 today 天气含温度/降雨/穿衣/来源/时间/expires_at；Mock 数据非真实天气 | NOT TESTED（真实数据） |
| 17 | 查询缓存命中 | PASS：`test_weather_query_context_cache_and_refresh`、`test_search_information_cache_ttls_and_privacy`、`test_cached_weather_latency_p95` | 未在 WSA 连续两次调用核对 cached=true（服务器测试覆盖；admin metrics weather_cached_ms n=0 因 WSA 仅调用一次未缓存命中） | NOT TESTED |
| 18 | 个人记忆检索 | PASS：`test_memory_sync_search_save_sensitive_tombstone`、`test_search_provider_usage_recorded_and_realtime_usage` | PASS：`tool save_memory {"content":"我喜欢喝拿铁咖啡","type":"PREFERENCE"}` → `tool search_memory {"query":"拿铁"}` 命中 1 条并返回 profile；`source:"personal_memory"` | NOT TESTED |
| 19 | 模型错误工具参数 | PASS：`test_invalid_tool_arguments_are_structured_errors`、`test_unsupported_types_and_invalid_args`（缺参数/非法日期/过去时间/不支持类型等返回结构化错误） | PASS（调试通道）：错误 JSON 参数返回 `bad_json_args`；`tool stop_alarm {}` 无活跃闹钟返回 `no_active_alarm` | NOT TESTED（真实模型） |
| 20 | 设备越权访问拒绝 | PASS：`test_auth_and_cross_household_denied`、`test_pairing_flow_and_invalid_codes`（无效/过期/复用配对码、跨家庭读写/WS/ack 拒绝） | 未在 WSA 单独跑（需第二家庭设备；pytest 已覆盖） | NOT TESTED |
| 21 | 普通聊天速度回归 | 代码层：普通聊天不新增串行意图分类；工具后缀仅在 tools 开启时追加；Realtime 语音链路未重构 | 手动 Mock 会话 turns=2 正常；真实云端首帧延迟未测（本轮无付费调用） | NOT TESTED（真实云端） |
| 22 | 原有 Phase 3 和 P4.0 功能回归 | — | PASS（核心自检 + Mock 会话手动链路）；`run_tests.py --smoke` 因 WSA 无窗口焦点导致触摸注入失败（见 §4），冒烟整体记为 FAIL | NOT TESTED |

## 4. WSA 标准冒烟 FAIL 的根因与证据（如实记录）

命令：`python tools/run_tests.py --smoke --target wsa`（2026-12-21 10:02～10:04）
结果摘要：增量编译 PASS / 安装 PASS / 启动 PASS / 待机截图 PASS / **双击手势 FAIL** / **Mock 会话事件链 FAIL** / **会话结束与资源释放 FAIL** / SQLite PASS / 结束截图 PASS / 停止 PASS → `RESULT: FAIL`。

根因证据：
- `adb -s emulator-5558 shell "input touchscreen tap ..."` 时系统日志：`W InputDispatcher: Not sending touch gesture to ... MainActivity because it has config NO_INPUT_CHANNEL`；`dumpsys window` 显示 `mCurrentFocus=null`（WSA 进程无 Windows 前台窗口，触摸事件未送达）。
- 冒烟脚本在双击失败后发送 `KEYCODE_BACK`，因未弹出设置页，BACK 使 MainActivity 结束（`EngineHolder.voice=null`），随后 `voice mock` 虽在旧实例启动但随 Activity 销毁而失效，导致 `voice state` 返回 `voice_not_ready`。
- 排除代码回归：同一 APK 手动启动 MainActivity 后，无触摸路径执行 `voice mock` → 8s 后 `voice state` 返回 `state:"FOLLOW_UP", turns:2, uplink_ms:3660, downlink_ms:960`；`voice stop` 后日志包含 `AUDIO_IN`、`MOCK_ROUND 1 done`、`STATE LISTENING/THINKING/SPEAKING`、`DB_MSG role=user/assistant`、`SESSION_STOP reason=debug connectMs=7495 turns=2`、`AUDIO_RELEASED`；`db` 最近会话 turns=2、messages=4。应用无崩溃日志（`logcat -b crash` 为空）。
- 结论：冒烟失败为 WSA 无窗口焦点/触摸注入环境限制 + 冒烟脚本 BACK 步骤耦合，非本阶段代码功能回归；仍需在 vivo 真机或带前台窗口的 WSA 上重跑冒烟确认触摸链路。

## 5. WSA 端到端实测时间线（节选，logcat `DeskPetVoice`）

- 配对：`server pair http://127.0.0.1:8787 <code> deskpet-wsa study` → `{"ok":true,"device_id":"b58e66f7-...","household_id":"local-household"}`；随后 `server status`：`connected:true`，tools 12 个。
- 工具：`SERVER_TOOL name=get_datetime ok=true total_ms=...`；`get_weather` `ok=true`（Mock）；`create_task` `ok=true`；`search_memory` 命中；`stop_alarm` 无活跃闹钟时结构化失败。
- 闹钟：09:55:44.416 `create_task` 成功（in_seconds=15）→ 09:55:44.526 `ALARM_PREPLAN trigger=efd3ac7a...` → 09:55:59.220 `ALARM_VOICE_SUPPRESS on` → 09:55:59.601 `ALARM_RING source=local_backup` → 09:55:59.762 `ALARM_DEDUP reason=ringing` → 停止 → `ACK_SEND status=acknowledged sent=true` → `SERVER_ACK_RESULT already=false status=acknowledged`。
- 服务器记录：trigger `fired_at=1797818159092`，`scheduled_for=1797818158901`（调度/投递延迟 191ms）；delivery `status=acked, attempts=1`；preplan `status=consumed`。
- 贪睡：`fa42d8dd-...` → `status=snoozed, snoozed_count=1`；新建 `c7c00922-...`（active，trigger_time=+2min，parent_task_id/metadata 正确）；取消后 `status=cancelled`、`version=2`、preplan `invalidated`。
- 离线分支：`6748249d-...` 创建时 `targets_online:[]`、`warning:"target_offline"`；触发时 delivery `offline`、attempts=0；设备重连后投递成功并 ack（`status=acked, attempts=1`）。
- 离线恢复/自动重连：`SERVER_WS_FAIL Socket closed` → `SERVER_WS_CLOSED` → 1s 内 `SERVER_WS_OPEN` + `ALARM_PREPLAN_SYNC active=0` + `SERVER_TOOLS count=12`。

## 5.1 联调发现并修复的问题

| 问题 | 证据 | 修复 | 回归 |
|---|---|---|---|
| `PATCH /api/v1/devices/me` 上报 `capabilities` 时 500：`sqlite3.OperationalError: no such column: capabilities` | 本地服务器日志（WSA `ServerClient.patchMeAsync` 连接后触发） | `devices.update_self` 将 `capabilities` 映射到实际列 `capabilities_json`；其余字段按原名更新 | 在 `test_ws_devices.py` 增加回归断言（capabilities/app_version/reminder_volume）；全套 pytest 仍为 36 项全通过 |
| Debug 同步网络命令在广播主线程抛 `NetworkOnMainThreadException` | WSA `server pair` 首次返回 `server_unreachable / NetworkOnMainThreadException` | `ServerClient` 增加 `offMain` 包装（主线程调用同步网络方法时转工作线程等待） | WSA 配对/工具/任务命令全部 PASS |

## 6. 未测试项（NOT TESTED）与限制

1. **vivo 真机全部项**：未安装 APK（规则禁止自动装 vivo）；触摸停止、语音控制、TTS 播报、锁屏/后台备用闹钟、OriginOS 省电、真实局域网延迟、真实云端 Function Calling、P4.0 真机回归均 NOT TESTED。
2. **真实百炼付费调用**：QwenSearchProvider 真实联网搜索/天气、Realtime Function Calling 端到端、真实费用与耗时均 NOT TESTED（代码按官方文档实现；Mock 测试全通过）。
3. **小爱音箱接入**：本阶段仅预留 DeviceAdapter，未实现/未测试。
4. **多用户/多家庭 UI**：权限边界有 pytest 覆盖，无管理 UI。
5. **Web 管理页浏览器交互**：静态页与 admin API 测试通过，但未做真实浏览器点击验收（NOT TESTED）。
6. **WSA 冒烟**：整体 FAIL（环境触摸注入 + 脚本 BACK 耦合）；核心 Mock 链路手动 PASS。

## 7. 复现命令

```powershell
# 服务器测试
cd xiaoqi-core; .venv\Scripts\python.exe -m pytest -q
# 本地服务器 + 模拟三设备
$env:XIAOQI_PROVIDER_MODE="mock"; .venv\Scripts\python.exe -m xiaoqi_core
.venv\Scripts\python.exe simulated_devices.py --url http://127.0.0.1:8787 --admin-token <token> --duration 60 --ack ack
# Android 构建/WSA 安装
python tools/build.py
python tools/deploy.py --target wsa
python tools/run_tests.py --smoke --target wsa   # 当前 WSA 无窗口焦点，预期触摸步骤 FAIL（见 §4）
```
