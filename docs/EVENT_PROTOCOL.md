# 事件协议（Phase 3）

代码位置：`core/event/EventBus.kt`、`core/domain/Models.kt#PetEvent`；示例见 `contracts/events/`。

## 1. 统一事件结构

```json
{
  "event_id": "uuid",
  "event_type": "voice.wake_detected",
  "source_device_id": "uuid",
  "target_device_id": "",
  "user_id": "local-user",
  "assistant_id": "xiaoqi",
  "timestamp": 1797740000000,
  "payload": {},
  "schema_version": 2,
  "correlation_id": ""
}
```

## 2. 事件类型（当前已产生）

| 类型 | 触发 | 典型 payload |
|---|---|---|
| `device.online` / `device.offline` | 启动初始化 / 退出 | role, name |
| `device.mode_changed` | 低功耗模式切换 | mode(SLEEP/IDLE...), reason |
| `user.arrived` / `user.left` | 摄像头本地检测到人物进入/离开 | x, y, size |
| `voice.wake_detected` | 本地唤醒词命中 | keyword |
| `voice.speech_started` / `voice.speech_ended` | 云端 VAD | — |
| `conversation.started` / `conversation.ended` | 会话开始/结束 | conversation, from_wake / reason, turns |
| `message.created` | 转录落库 | role |
| `memory.created` / `memory.updated` / `memory.deleted` | 记忆增改删/纠错 | id, type/reason |
| `emotion.changed` | 工具或外部设置表情 | emotion, intensity |
| `device.state_changed` | 预留：设备状态变化 | state |

预留类型（契约已定义，当前未产生）：`task.created`、`task.completed`、`reminder.triggered`。

## 3. 传输与约束

- 手机端 `EventBus` 为进程内轻量总线：按 `event_id` 去重，保留最近 60 条内存历史，通过 `persistSink` 写入 `events` 表。
- **禁止高频数据走事件总线**：原始 PCM、视频帧、动画帧直接走各自回调，避免序列化/持久化开销。
- 未来多设备/NAS：批量上报（如每 5 秒或满 50 条），按 `event_id` 幂等；敏感事件（`user.arrived/left`）默认 `LOCAL_ONLY`，同步需用户授权。
- 版本演进：只增字段，不改已有字段语义；新增必填字段必须提升 `schema_version`。

## 4. 跨设备方向（预留）

- `target_device_id` 为空表示广播/本地事件；非空表示定向指令（如手机 App 让桌宠显示表情）。
- 指令类事件需在 NAS 侧校验设备归属与用户权限；手机端只接受已注册 household 内设备的指令。
