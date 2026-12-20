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
- 未实现/未测试：NAS 注册、心跳、跨设备指令、局域网发现（明确 NOT TESTED）。
