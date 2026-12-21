# 多设备协议规划（Phase 3 契约，未实现）

## 1. 设备身份

- 首次启动生成随机 UUID `device_id`，持久化本机；不采集硬件敏感标识。
- 注册信息：`{device_id, role, name, capabilities, protocol_version, firmware/app_version}`。
- 角色 `DeviceRole`：`desktop_pet / mobile_app / smart_speaker / desktop_computer / web_client / robot / iot_device`。

## 2. 能力描述（capabilities JSON）

当前手机桌宠上报示例：

```json
{
  "microphone": true, "speaker": true, "camera": true, "display": true,
  "expression": true, "touch": true, "motion": true,
  "local_wakeup": true, "local_inference": false, "notification": true
}
```

能力用于 NAS/其他设备决定能否下发某类任务（如无屏幕设备不派发表情任务）。

## 3. 设备发现与注册

- 阶段 1（当前）：本机 SQLite `devices` 表登记；启动时 upsert。
- 阶段 2（NAS）：`POST /api/v1/devices/register` 注册，`POST /devices/{id}/heartbeat` 上报在线/电量/温度/模式；NAS 维护设备列表与最后在线时间。
- 阶段 3：局域网 mDNS/广播发现（仅同一 household，需用户授权）。

## 4. 指令与事件路由

- 事件结构见 EVENT_PROTOCOL.md；`target_device_id` 非空表示定向。
- 权限：设备只能接收同一 household 内 owner/member 的指令；跨 household 拒绝。
- 典型指令：
  - `device.expression`：{emotion, intensity, duration_ms}（白名单校验）
  - `device.speak`：{text}（需确认策略；避免深夜播报）
  - `home.control` / `robot.control`：需用户确认与权限分级
- 所有设备指令必须幂等（携带 `event_id` / `correlation_id`），接收端去重。

## 5. 离线与冲突

- 设备离线时指令进入 NAS 队列，设备上线心跳后按序下发（过期指令可丢弃，附 TTL）。
- 多设备同时修改同一记忆遵循 SYNC_DESIGN.md 的版本/墓碑规则。

## 6. 当前状态

- 已实现：本机设备身份、能力上报、设备表登记、`device.list` 本地工具、`device` 调试命令。
- Phase 4（2026-12-21）已实现：xiaoqi-core 设备配对/认证/心跳/WS 指令与回执（见下）。
- 未实现/未测试：NAS 注册（服务器已可替代）、mDNS 发现、小爱音箱适配（明确 NOT TESTED）。

---

## 7. Phase 4 已实现协议：xiaoqi-core 设备接入（2026-12-21）

### 7.1 配对与凭证

1. 管理端 `POST /api/v1/admin/pairing-codes` 生成一次性 8 位配对码（默认 TTL 600s，使用即失效）。
2. 设备 `POST /api/v1/devices/pair`：
   ```json
   {"pairing_code":"AB12CD34","name":"桌宠小七","role":"desktop_pet","room":"书房",
    "capabilities":{"microphone":true,"speaker":true,"display":true,"expression":true,"touch":true,
                    "play_audio":true,"speak":true,"ack":true,"stop":true,"local_backup":true,"volume":true},
    "app_version":"p4-1.0","default_city":"上海"}
   ```
   响应返回 `device_id`、`device_token`（随机、仅此一次明文返回）、`household_id`。
3. 服务器 DB 只保存 `sha256(device_token)`；设备端 Android 用 `SecureStore`（AndroidKeyStore AES/GCM）以独立 alias `server_device_token` 保存，**绝不复用百炼 API Key**。
4. 之后 REST 使用 `Authorization: Bearer <device_token>` + `X-Device-Id: <device_id>`；WS 握手使用相同 header。
5. 权限边界：设备归属 `household_id`；读取/修改/取消/ack 非本家庭任务返回 403/404；广播仅同家庭在线设备。

### 7.2 在线状态与心跳

- WS 连接建立即标记在线，断开标记离线；同一设备新连接替换旧连接。
- 应用层：设备每 15s 发送 `ping` 与 `heartbeat`（携带 `default_city/reminder_volume/capabilities/app_version`）；服务器回 `pong`/`heartbeat.ack`。
- REST `POST /devices/me/heartbeat` 作为补充（连接建立时触发）。
- 设备状态字段：`online, last_seen_at, capabilities, room, default_city, reminder_volume, app_version, is_primary_phone`。

### 7.3 WebSocket 通道（`/ws/device`）

信封：`{"type": "...", "id": "...", "ts": 1700000000000, "data": {...}}`

连接建立顺序：服务器 `hello` → 补发未过期 pending `notification`（若有）→ `state.sync`（tasks / active_preplans / pending_notifications）。

设备 → 服务器：
- `ping` / `heartbeat` / `state.request`
- `ack {trigger_id, status:"acknowledged"|"stopped"|"snoozed", minutes?}`
- `delivery.receipt {trigger_id, status:"received"|"played"|"failed"}`

服务器 → 设备：
- `notification`（闹钟/提醒触发，含 `trigger_id/task_id/task_type/title/content/trigger_at/scheduled_for/delivery_policy/fallback?`）
- `notification.stop {trigger_id, reason}`（其他设备已确认/贪睡、任务被取消、语音停止等）
- `alarm.preplan` / `alarm.preplan.cancel`（本地备用计划下发与清理，共享 `trigger_id`）
- `broadcast.test`（管理端测试广播）
- `ack.result` / `error`

### 7.4 投递与确认语义（设备侧必须遵守）

1. 收到 `notification` 或本地备用计划触发时，以 `trigger_id` 去重（Android `AlarmController` 使用 `active` + 持久化 `done_triggers` 最近 120 条）。
2. 响铃期间回传 `delivery.receipt {status:"played"}`；停止/触摸确认回传 `ack {status:"acknowledged"}`；稍后提醒回传 `ack {status:"snoozed", minutes}`（由服务器创建贪睡子任务）。
3. 任意授权设备 ack 后，服务器向其他在线设备发 `notification.stop`，设备停止本地响铃；已停止的 trigger 后续重复通知不再响铃。
4. 设备离线时服务器不标记成功（delivery `offline`），重连后补发未过期通知；超过有效期（闹钟 600s / 提醒 3600s）标 `expired`，迟到 ack 记录为 `late_ack`。
5. 修改/取消任务时服务器发 `alarm.preplan.cancel`；设备重连后以 `state.sync.active_preplans` 为权威集合清理本地旧备份。
6. 本地备用计划：设备在 `alarm.preplan.trigger_at` 用 Handler（前台）+ AlarmManager（后台/锁屏尝试）触发；触发后仍会收到服务器通知并被去重，确保只响一次。

### 7.5 设备能力字段（Android 桌宠上报）

```json
{
  "microphone": true, "speaker": true, "display": true, "expression": true, "touch": true,
  "play_audio": true, "speak": true, "ack": true, "stop": true, "local_backup": true, "volume": true
}
```
服务器不假设所有终端具备麦克风/停止播放/返回执行结果；无能力字段的设备按缺失处理。

### 7.6 未来音箱适配预留（DeviceAdapter）

下一阶段小爱音箱等设备通过 `DeviceAdapter` 适配层接入（见 TASK_SYSTEM.md §7）：`register()/get_capabilities()/get_status()/send_notification()/play_audio()/speak()/stop()/acknowledge()`。适配器可将外部协议（如小米云/局域网接口）映射到本协议的通知/停止/回执语义；能力不足时（如无法获取麦克风、无法拦截语音、无法返回执行结果）在 capabilities 中如实声明，核心任务系统据此降级投递策略，不修改调度器与任务数据模型。

