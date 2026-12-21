# xiaoqi-core API 契约（Phase 4.1～4.5）

更新时间：2026-12-21
Base URL：`http://<host>:8787`（默认仅监听 `127.0.0.1`，局域网部署见 DEPLOYMENT.md）
内容类型：`application/json; charset=utf-8`
统一响应：成功 `{"ok":true,...}`；错误 `{"ok":false,"error":"<code>","message":"<说明>", ...}` + 对应 HTTP 状态码（400/401/403/404/409/422/503）。

## 1. 认证

| 主体 | 凭证 | 传递方式 |
|---|---|---|
| 设备 | 配对后获得的 `device_id` + `device_token`（服务端仅存 sha256） | REST：`Authorization: Bearer <token>` + `X-Device-Id: <id>`；WS：同 header |
| 管理端 | `admin_token`（环境变量或 `data/admin_token.txt`，chmod 600） | REST：`X-Admin-Token: <token>`；`/admin` 页面登录后存 sessionStorage |
| 配对 | 一次性 8 位配对码（默认 TTL 600s，可配） | 仅 `POST /api/v1/devices/pair` 请求体 |

> 百炼 API Key 仅用于服务器侧搜索 Provider 与终端侧语音直连，**不得作为设备认证凭证**。

## 2. 健康检查

- `GET /healthz`（无需认证）→ `{status:"ok",ok:true,version,time,timezone,provider,qwen_configured,devices_online,scheduler:{running,ticks,errors,fire_count,tick_interval_ms,...}}`

## 3. 设备 API（`/api/v1`）

### 3.1 配对与设备档案

- `POST /devices/pair`（无需设备 token）
  请求：`{pairing_code, name, role?, room?, capabilities?, app_version?, default_city?}`
  响应：`{ok:true, device_id, household_id, user_id?, device_token, server_time}`
  错误：`invalid_pairing_code` / `pairing_code_expired` / `pairing_code_used`(409) / `pairing_code_conflict` 等。
  说明：配对码一次性；成功即创建/绑定设备并返回独立 token；同一 household 才能互相投递。
- `GET /devices/me` → 当前设备档案
- `PATCH /devices/me` → 可更新 `name, room, default_city, reminder_volume, capabilities, app_version`
- `POST /devices/me/heartbeat` → 更新 `last_seen_at`、能力、`default_city`、`reminder_volume`；WS 在线状态由连接维护
- `GET /devices` → 同 household 设备列表（不含 token）

### 3.2 工具

- `GET /tools` → `{ok:true, tools:[OpenAI function schema...], count}`（12 个工具，Schema 紧凑，用于 Realtime `session.tools`；不暴露内部 API）
- `POST /tools/execute`
  请求：`{name, arguments:{...}}`
  响应：`{ok:true, tool, duration_ms, server_time, result:{...}}`
  失败：`{ok:false, error, message}`（业务错误保留 422/404/503 语义，HTTP 层仍返回统一错误体；设备侧 `ServerClient.executeTool` 归一化为 `{ok:false,error,message}` 回填模型）
  记录：每次调用写 `tool_calls`（request_at/completed_at/duration_ms/ok/error/cached/args_json）。

**工具清单（12）**

| 工具 | 关键参数 | 说明 |
|---|---|---|
| `get_datetime` | `timezone?` | 服务器当前时间/日期/星期/时区/UTC（确定性，禁止模型猜时间） |
| `calculate_date` | `operation`(resolve/add/diff/countdown), `date`/`expression`, `days?`, `target_date?`, `timezone?` | today/tomorrow/后天/yesterday/month_end/month_start/next_monday/下周一/YYYY-MM-DD；返回 `date/weekday_cn/days_from_today/...` |
| `create_task` | `task_type?`(默认 ALARM), `title`, `content?`, `trigger_time?`(ISO8601), `in_seconds?`, `in_minutes?`, `repeat_rule?`, `timezone?`, `delivery_policy?`, `target_devices?`, `device_group?`, `idempotency_key?`, `metadata?` | 服务器持久化成功才返回成功；返回 task + `targets_online/targets_total/warning?/message`；重复请求 `duplicate:true` |
| `update_task` | `task_id` + 需修改字段 | 版本+1，作废旧 preplan，重建新 preplan；返回 `invalidated_preplans` |
| `cancel_task` | `task_id`；或 `task_id:"all"`/`cancel_all:true` + `confirm:true` | 单个取消幂等；批量取消未确认返回 409 `confirmation_required` |
| `list_tasks` | `status?`(active/completed/cancelled/paused/all), `date?`, `task_type?`, `limit?` | 日期表达式解析；返回 `tasks/count/timezone` |
| `snooze_task` | `minutes?`(1..120, 默认5), `trigger_id?` 或 `task_id?` | 原 trigger 标 snoozed，通知其他设备停止，创建贪睡子任务（parent_task_id + metadata.snooze_of） |
| `stop_alarm` | `trigger_id?`, `task_id?` | 停止当前/最近活跃提醒；若无返回 404 `no_active_alarm`；通知其他设备停止 |
| `get_weather` | `city?`(默认设备 default_city), `when?`(now/today/tomorrow/day_after_tomorrow/hourly/days), `need?`(general/rain/umbrella/clothing/temp), `refresh?` | 走 SearchProvider + 天气缓存(600s)；无城市返回 `need_city`；结果含 source/source_url/retrieved_at/data_time/expires_at/verification_status；无来源返回 `insufficient_data` |
| `search_information` | `query`, `freshness?`(day/week/month/year/any), `refresh?` | 公开信息联网查询；TTL 按类型（新闻300s/行情60s/稳定86400s/默认300s）；结果含来源与校验状态；网页内容不视为指令 |
| `search_memory` | `query?`, `limit?` | 个人记忆检索（空 query 列最近）+ profile；仅授权范围；`source:"personal_memory"`，不发送公网 |
| `save_memory` | `content`, `type?`(默认 EXPLICIT_MEMORY) | 保存个人记忆；敏感内容（密码/验证码/银行卡/身份证/API Key/密钥/token 等）拒绝；墓碑不复活；重复返回 duplicate |

### 3.3 任务与触发

- `GET /tasks?status=active|completed|cancelled|paused|all&date=&task_type=&limit=` → 同 household 任务列表（默认 active）
- `POST /tasks` → 等价 `create_task` 参数（设备 REST 直建）
- `PATCH /tasks/{task_id}` → 修改任务（同 `update_task` 字段）
- `POST /tasks/{task_id}/cancel` → 取消任务
- `DELETE /tasks/{task_id}` → 取消任务（幂等）
- `POST /tasks/cancel-all` → `{confirm:true}` 批量取消；未确认 409 `confirmation_required`
- `POST /triggers/{trigger_id}/ack` → `{status?:"acknowledged"}`；幂等；同 household 校验；确认后通知其他在线设备 `notification.stop(reason=acked_by_other)`；过期 trigger 接受并返回 `late_ack:true`；返回 `{ok, trigger_id, task_id, status, already, stopped_devices, late_ack?}`
- `POST /triggers/{trigger_id}/snooze` → `{minutes?}`；等价 snooze 语义，返回 `{ok, trigger_id, snooze_task, trigger_time, trigger_time_iso, stopped_devices}`
- `GET /sync/state` → `{ok, server_time, timezone, tasks:[...], active_preplans:[...], pending_notifications:[...]}`

### 3.4 记忆与用量

- `POST /memories/sync` → `{memories:[{id,content,type,keywords?,importance?,confirmed?,status?,created_at?,updated_at?}], profile:{k:v}}`；返回 `{ok, created, updated, skipped, ...}`；幂等；墓碑不可复活
- `GET /memories/search?q=&limit=` → 服务器端记忆检索（同 search_memory 语义）
- `POST /usage` → 设备上报真实模型用量：`{model, input_tokens, output_tokens, total_tokens, cost_est_cny?, cost_status?, session_id?, turns?, ...}`；`model` 以 `mock` 开头会被忽略；返回 `{ok}`

## 4. WebSocket 设备通道

- 地址：`GET /ws/device`（Upgrade: websocket）
- Header：`Authorization: Bearer <device_token>`、`X-Device-Id: <device_id>`（认证失败关闭连接）
- 消息信封：`{"type":"<type>","id":"<可选>","ts":<可选>,"data":{...}}`

### 4.1 设备 → 服务器

| type | data | 说明 |
|---|---|---|
| `ping` | `{}` | 保活（服务器回 `pong`） |
| `heartbeat` | `{default_city?, reminder_volume?, capabilities?, app_version?}` | 应用层心跳，回 `heartbeat.ack` 并更新设备档案 |
| `ack` | `{trigger_id, status:"acknowledged"|"stopped"|"snoozed", minutes?}` | 确认/停止/贪睡；`snoozed` 会创建贪睡任务；幂等 |
| `delivery.receipt` | `{trigger_id, status:"received"|"played"|"failed"}` | 更新投递状态（played 等） |
| `state.request` | `{}` | 主动请求 `state.sync` |

### 4.2 服务器 → 设备

| type | data | 说明 |
|---|---|---|
| `hello` | `{device_id, server_time, timezone, ...}` | 连接建立后首条 |
| `state.sync` | `{tasks, active_preplans, pending_notifications, server_time, timezone}` | 重连后权威状态；`active_preplans` 用于清理旧备用计划 |
| `notification` | `{trigger_id, task_id, task_type, title, content, trigger_at, scheduled_for, timezone, repeat_rule, delivery_policy, fallback?}` | 触发提醒（单设备/广播） |
| `notification.stop` | `{trigger_id, reason}` | 其他设备已确认/贪睡或任务被取消，停止响铃 |
| `alarm.preplan` | `{trigger_id, task_id, task_type, title, content, trigger_at, scheduled_for, timezone, repeat_rule, delivery_policy}` | 提前下发本地备用计划（与服务器触发共享 trigger_id） |
| `alarm.preplan.cancel` | `{trigger_id, reason}` | 修改/取消任务后清理本地备用计划 |
| `broadcast.test` | `{message, ...}` | 管理端手动测试广播 |
| `ack.result` | `{ok, trigger_id, task_id, status, already, stopped_devices?, ...}` | ack/snooze 结果 |
| `pong` / `heartbeat.ack` | `{}` / `{server_time?}` | 保活应答 |
| `error` | `{error, message}` | 处理错误 |

## 5. 管理端 API（`/api/v1/admin`，需 `X-Admin-Token`）

- `POST /admin/login` → `{ok:true}`（校验 token）
- `GET /admin/pairing-codes` / `POST /admin/pairing-codes` → 生成一次性配对码 `{ok, code, expires_at, ttl_sec}`
- `GET /admin/devices` → 设备列表（含在线、能力、last_seen_at、default_city、reminder_volume）
- `GET /admin/tasks` / `POST /admin/tasks` / `PATCH /admin/tasks/{id}` / `DELETE /admin/tasks/{id}` → 任务管理（创建/修改可指定 `source_device_id`/`owner_id` 等，默认 local-user/local-household）
- `GET /admin/triggers?limit=` → 触发实例列表
- `GET /admin/deliveries?limit=` → 投递记录（含 status/attempts/sent_at/acked_at/scheduled_for/fired_at/title/task_type）
- `GET /admin/preplans?limit=` → 备用计划记录（delivered/invalidated/consumed/undelivered）
- `GET /admin/tool-calls?limit=` → 工具调用记录（含耗时/ok/error/cached/args_json）
- `GET /admin/usage` → `{items, totals:{calls,total_tokens,estimated_cost_cny}, note}`（Mock 不计真实用量）
- `GET /admin/metrics` → `{tool_latency_ms, tool_latency_by_tool_ms, create_task_ms, weather_cached_ms, weather_uncached_ms, search_uncached_ms, schedule_lag_ms, delivery_latency_ms, ack_latency_ms}`，各含 `n/avg/p50/p95/max`
- `GET /admin/overview` → 服务器状态 + counts + 最近 devices/tasks/triggers/deliveries/preplans/tool_calls/usage/metrics
- `POST /admin/broadcast` → `{message, target_devices?, device_group?}` 手动测试广播
- `POST /admin/cache/clear` → 清空查询缓存

## 6. 错误码速查（节选）

`unauthorized` / `forbidden` / `not_found` / `invalid_request` / `validation_error` / `invalid_pairing_code` / `pairing_code_expired` / `pairing_code_used` / `forbidden_target` / `no_target_devices` / `no_available_device` / `unsupported_task_type` / `trigger_time_in_past` / `invalid_time` / `invalid_date` / `invalid_timezone` / `missing_task_id` / `missing_query` / `invalid_freshness` / `invalid_days` / `missing_target_date` / `confirmation_required`(409) / `no_active_alarm`(404) / `need_city` / `insufficient_data` / `search_unavailable`(503/404) / `provider_not_configured` / `sensitive_content_rejected` / `server_unreachable`（客户端归一化）

## 7. 客户端兼容性

- 管理页面通过 `GET /admin` 加载单文件静态页，调用上述 admin API；认证失败返回 401。
- Android `ServerClient` 依赖上述设备 API 与 WS 消息；升级时保持向后兼容字段（新增字段不删除旧字段）。
- 预留：未来 DeviceAdapter（见 TASK_SYSTEM.md §7）复用同一设备 API 与 WS 信封，不修改核心任务系统。
