# 中心化闹钟与任务系统（TASK_SYSTEM）

更新时间：2026-12-21
实现位置：`xiaoqi-core/xiaoqi_core/tasks.py`、`scheduler.py`、`timeutil.py`、`api.py`、`ws.py`；终端 `app/src/main/java/com/deskpet/eyes/server/AlarmController.kt`。

## 1. 目标与定位

服务器是任务的**权威数据源与调度中心**：

- 服务重启任务不丢失；创建设备离线不影响调度；触发不依赖云端模型在线。
- 终端（桌宠）负责本地响铃、显示、TTS 播报、用户交互与回执；服务器负责状态、去重、广播、确认收敛与备用计划管理。
- 当前实现个人使用模式（默认 `local-user` / `local-household`），数据模型已预留多用户、多家庭、多房间（`users/households/household_members/devices.room`）。

## 2. 数据模型

### 2.1 任务 `tasks`

| 字段 | 说明 |
|---|---|
| `id` (task_id) | UUID |
| `owner_id` | 用户 ID（默认 `local-user`） |
| `household_id` | 家庭 ID（权限边界） |
| `source_device_id` | 创建任务的设备 |
| `target_devices` | JSON 数组，目标设备 ID 列表 |
| `task_type` | `ALARM` / `TIMER` / `REMINDER` / `RECURRING`；预留 `CONDITION` / `EVENT` / `AUTOMATION`（当前返回 `unsupported_task_type` 422） |
| `title` / `content` | 标题与提醒内容 |
| `trigger_time` | 首次触发时间（ms epoch） |
| `timezone` | 默认 `Asia/Shanghai`，可配 |
| `repeat_rule` | JSON；见 §4 |
| `delivery_policy` | 见 §5 |
| `status` | `active` / `completed` / `cancelled` / `paused` |
| `created_at` / `updated_at` | ms epoch |
| `next_trigger_at` | 下次触发时间；完成后为 null |
| `last_trigger_at` | 最近一次触发时间 |
| `version` | 每次修改 +1（用于触发实例与备用计划键隔离） |
| `idempotency_key` | UNIQUE；未传时由 device + action + canonical args 派生 sha256 |
| `parent_task_id` | 贪睡子任务指向原任务 |
| `metadata` | JSON（如 `snooze_of`、`snooze_minutes`） |

### 2.2 触发实例 `trigger_instances`

每次触发一行，唯一键 `idempotency_key = f"{task_id}:{scheduled_for}:v{task_version}"`（版本纳入键：修改任务同时间也会生成新实例，旧实例标 cancelled）。

字段：`id`(trigger_id)、`task_id`、`scheduled_for`、`fired_at`、`status`（`scheduled` / `dispatched` / `acknowledged` / `stopped` / `snoozed` / `expired` / `cancelled`）、`idempotency_key`、`payload_json`、`acked_at`、`acked_by_device_id`、`snoozed_count`、`created_at/updated_at`。

### 2.3 设备投递 `notification_deliveries`

每设备每触发一行，`UNIQUE(trigger_id, device_id)`。
字段：`id`、`trigger_id`、`task_id`、`device_id`、`channel`(ws)、`status`（`pending` / `offline` / `sent` / `received` / `played` / `acked` / `stopped` / `failed` / `undelivered` / `expired`）、`attempts`、`sent_at`、`acked_at`、`expires_at`、`last_error`、`created_at/updated_at`。

### 2.4 本地备用计划 `preplans`

字段：`id`、`task_id`、`trigger_id`、`device_id`、`trigger_at`、`status`（`scheduled` / `delivered` / `consumed` / `invalidated` / `undelivered`）、`delivered_at`、`invalidated_at`、`created_at/updated_at`。

> 三层分离的意义：周期任务的某次确认只影响本次 trigger/delivery，不会取消后续任务；贪睡只改变当前 trigger 并生成子任务；修改/取消任务可精确清理旧版本备用计划并记录未送达。

## 3. 状态机

```
任务:   active ──触发(单次)──▶ completed
          │  ├─update─▶ active(version+1, next 重算)
          │  ├─cancel─▶ cancelled
          │  └─pause(预留)
触发:   scheduled ──到点──▶ dispatched ──ack──▶ acknowledged
                           │  ├─ack(snooze)──▶ snoozed（原 trigger 终止，新建贪睡子任务）
                           │  ├─stop/其他设备确认──▶ stopped
                           │  ├─取消任务──▶ cancelled
                           │  └─超过有效期──▶ expired
投递:   pending ─▶ sent ─▶ received ─▶ played ─▶ acked
                  ├─离线─▶ offline ─(重连补发)─▶ sent
                  ├─其他设备 ack/任务取消──▶ stopped
                  └─过期─▶ expired / undelivered
```

## 4. 重复规则 `repeat_rule`

支持（`timeutil.normalize_repeat_rule`）：

- `{"freq":"daily"}` / `"daily"`：每天
- `{"freq":"weekdays"}` / `"weekdays"`：周一至周五（**不等同法定工作日**；无可靠节假日/调休数据时不混用）
- `{"freq":"weekends"}`：周六日
- `{"freq":"weekly","days":[1,3,5]}` / `"weekly:mon,wed"`：每周指定星期（1=周一…7=周日）
- `{"freq":"monthly","day":15}` / `"monthly:15"`：每月指定日（月末按当月天数收敛）
- `{"freq":"interval","seconds":600}` / `"interval:600"`：固定间隔

任务类型 `RECURRING` 默认要求 repeat_rule；周期任务触发并 ack 后计算 `next_trigger_at`，若在 `preplan_lead_sec`（默认 24h）内则立即为下一次生成备用计划。支持跨天、跨月、跨年（FakeClock 测试覆盖）。

## 5. 提醒策略 `delivery_policy`

| 策略 | 行为 | 状态 |
|---|---|---|
| `CURRENT_DEVICE` | 投递到 `source_device_id`；离线时回退到其他在线授权设备（payload `fallback:true`） | 已实现 |
| `SPECIFIC_DEVICE` | 投递到指定设备；离线不回退 | 已实现 |
| `DEVICE_GROUP` | 投递到设备组（按 `room` 或显式组规则解析同家庭设备）；离线不回退 | 已实现 |
| `ALL_DEVICES` | 广播到同家庭全部授权设备 | 已实现 |
| `PRIMARY_PHONE` | 优先 `is_primary_phone` 设备；离线回退其他在线设备 | 预留（回退逻辑已具备，设备标记接口待补） |
| `ESCALATION` | 按设备优先级逐级升级（如桌宠→手机→音箱） | 预留（当前按 current 语义+回退） |

策略别名兼容：`current/current_device/当前设备`、`all/all_devices/全部设备`、`primary/primary_phone`、`specific/specific_device`、`group/device_group`、`escalation`。

目标解析校验：跨家庭 `forbidden_target`；无目标 `no_target_devices`；全部离线时 `no_available_device`（`CURRENT_DEVICE` 等回退策略除外）。创建响应返回 `targets_online/targets_total/warning`（如 `target_offline`）与 `message`，模型必须如实转述，不得谎称已送达。

## 6. 自然语言到工具/任务映射

系统提示词（仅在 tools 开启时追加）要求模型：涉及时间/日期/闹钟/提醒/倒计时/周期/天气/公开信息/个人记忆必须调用工具；时间先用 `get_datetime`/`calculate_date` 确定性计算，不猜；歧义（如“明天早上”未给时间、“那个闹钟”不明确）主动询问；只有工具明确成功才能说已设置好。

| 用户表达 | 典型工具调用 |
|---|---|
| “明天早上七点叫我起床” | `get_datetime` → `calculate_date(tomorrow)` → `create_task(ALARM, title=起床, trigger_time=明天07:00, delivery_policy=CURRENT_DEVICE)` |
| “十分钟以后叫我” | `create_task(TIMER/ALARM, in_minutes=10)` |
| “下午三点提醒我开会” | `create_task(REMINDER, trigger_time=今天15:00, title=开会)` |
| “每天晚上十一点提醒我睡觉” | `create_task(RECURRING/REMINDER, trigger_time=今天23:00, repeat_rule=daily)` |
| “每周一到周五上午九点提醒我打卡” | `create_task(RECURRING, trigger_time=下一个工作日09:00, repeat_rule=weekdays)` |
| “把刚才那个闹钟推迟十分钟” | `list_tasks(active)` 定位 → `update_task(task_id, trigger_time=+10min)`（歧义则询问） |
| “取消明天的闹钟” | `list_tasks(date=tomorrow, task_type=ALARM)` → `cancel_task(task_id)`；多个匹配时询问 |
| “我今天还有什么事情” | `list_tasks(date=today)`（含提醒/周期/闹钟） |
| “最近有什么提醒” | `list_tasks(status=active, limit=N)` |
| “再睡五分钟” | `snooze_task(minutes=5)` |
| “我知道了” / “停止响铃” | `stop_alarm` 或 `ack`（响铃叠层期间通过“语音控制”让出麦克风后由模型调用） |
| 取消全部闹钟 | `cancel_task(task_id="all", confirm=true)`；**未确认返回 409 confirmation_required**，模型必须先向用户确认 |

## 7. 可靠性要求与实现对应

| 要求 | 实现 |
|---|---|
| 1. 服务重启后任务不丢失 | SQLite WAL 持久化；启动时调度器扫描 `active` 且 `next_trigger_at` 到期任务；FakeClock 测试重启恢复 |
| 2. 创建设备离线不影响调度 | 服务器独立调度；目标离线记录 delivery=offline 并等待重连补发；创建返回 `warning:target_offline` |
| 3. 重复请求不重复建任务 | `tasks.idempotency_key UNIQUE`；工具未传时按 device+action+canonical args 派生；重复返回 `duplicate:true` |
| 4. 重复触发事件不重复响铃 | `trigger_instances.idempotency_key` 唯一；`dispatch_due` 发现已 dispatched/acked 实例跳过投递并推进任务；设备端 `done_triggers`+`active` 去重 |
| 5. 任一设备确认后其他在线设备停止 | `ack_trigger` 向同 trigger 其他设备发 `notification.stop`，delivery 标 stopped，返回 `stopped_devices` |
| 6. 离线设备恢复同步最新状态 | WS 连接后补发未过期 pending notification + `state.sync`（tasks/active_preplans/pending） |
| 7. 过期提醒按类型/有效期决定补发 | 闹钟 `alarm_grace_sec=600`，提醒 `reminder_grace_sec=3600`；超期标 expired 不投递；过期后迟到 ack 返回 `late_ack:true` 记录 |
| 8. 重要闹钟提前下发本地备用计划 | 下一次触发在 `preplan_lead_sec`(默认 24h) 内即 `_ensure_trigger` 生成 scheduled 实例并发送 `alarm.preplan` |
| 9. 备用计划与服务器共享触发实例并去重 | 共享 `trigger_id`；设备端触发后仍收到服务器 notification 时按 active/done 去重（WSA 日志 `ALARM_RING source=local_backup` + `ALARM_DEDUP reason=ringing`） |
| 10. 修改/取消清理旧备用计划并记录未送达 | `update_task`/`cancel_task` 调用 `invalidate_preplans`：在线发 `alarm.preplan.cancel` 标 invalidated；离线标 undelivered；触发时标 consumed |
| 11. 不依赖云端模型触发时在线 | 调度与投递在服务器；响铃在终端本地 ToneGenerator/TTS；工具仅创建/修改时使用模型 |
| 12. 设备未收到不能标成功 | delivery 仅在线发送成功才标 sent；离线标 offline；未 ack 不标 acknowledged；创建响应 warning 必须如实反馈 |

其他：只有服务器持久化并接受任务后才返回 `ok:true`（语音回复“已设置好了”由提示词约束）；高风险批量取消需 `confirm:true`；`ack/snooze` 同家庭校验。

## 8. 调度器

- `scheduler.py`：独立异步循环，默认每 `XIAOQI_SCHEDULER_TICK_SEC=0.2s` 调用 `tasks.dispatch_due(now)`；记录 `running/ticks/errors/last_fired/fire_count/tick_ms_avg/tick_ms_max`。
- 未使用 APScheduler（自研轻量 DB 驱动方案，零额外依赖）；可选替换为 APScheduler 不影响任务模型。
- 真实时钟测试：`in_seconds=1` 创建 → 触发/投递延迟实测 51ms（本机 pytest 样本 n=1）；WSA 端到端实测 191ms（n=1，含 adb reverse）。
- 指标：`schedule_lag_ms = fired_at - scheduled_for`；`delivery_latency_ms = sent_at - scheduled_for`；`ack_latency_ms = acked_at - fired_at`（`/admin/metrics` 输出 n/avg/p50/p95/max）。

## 9. 终端执行与语音停止

- Android `AlarmController`：收到 notification/preplan → 保存并调度；响铃时 `session.onAlarmStarted()` 抑制本地 VAD/KWS/启动；`ToneGenerator` 循环 + 系统 TTS 播报标题/内容；显示闹钟叠层（停止 / 稍后 5 分钟 / 语音控制）。
- 不依赖网络/云端的停止方式：触摸“停止”按钮、屏幕空白点击（主界面提示）或叠层按钮；均直接停止本地铃声并回传 ack。
- 语音停止：点击“语音控制”静音并调用 `session.start()`（若语音不可用则自动恢复响铃并提示）；模型调用 `stop_alarm` 或 `snooze_task`，服务器返回后 `ServerClient` 通知 `AlarmController.onAlarmStoppedByTool()` 停止本地响铃（或由服务器 ack 流程触发 `notification.stop`）。
- 回声防护：响铃期间 `alarmRinging=true` 阻止 `handleWake`/`handleDesktopSpeech`/`start`/`startMock`；`refreshWakeState` 停止监听；停止后恢复监听。

## 10. DeviceAdapter 接口（下一阶段小爱音箱预留）

核心任务系统只依赖设备能力与通知/停止/回执语义，不直接依赖具体协议。适配层接口（Kotlin 侧与 Python 服务端适配器保持同名语义）：

```kotlin
interface DeviceAdapter {
    fun register(deviceInfo: DeviceInfo): RegistrationResult
    fun getCapabilities(): DeviceCapabilities
    fun getStatus(): DeviceStatus                 // online / last_seen / room / firmware
    fun sendNotification(notification: NotificationPayload): DeliveryResult
    fun playAudio(urlOrId: String, volume: Int?): DeliveryResult
    fun speak(text: String, volume: Int?): DeliveryResult
    fun stop(triggerId: String?): DeliveryResult
    fun acknowledge(triggerId: String, status: AckStatus, minutes: Int? = null): DeliveryResult
}
```

约束：

- 不假设所有音箱都能获取麦克风、拦截语音、停止播放或返回执行结果；`getCapabilities()` 如实声明（如 `microphone=false, stop=false, ack=false`），服务器按能力降级（例如无 ack 设备仅投递并记录 sent，不期待确认）。
- 外部协议适配器（如小爱云/局域网接口）只负责把 `sendNotification/playAudio/speak/stop` 映射为外部调用，并把外部回调映射为 `acknowledge/delivery.receipt`；不修改 `tasks.py` 调度逻辑与任务表结构。
- 服务端 `notifications.py` 的 WS Hub 与未来 HTTP/Webhook 适配器共用同一 `notification/stop/ack` 语义；多设备广播、单设备确认其他停止对适配器透明。
- 预留 `CONDITION/EVENT/AUTOMATION` 任务类型与 `ESCALATION` 策略，后续在适配层就绪后启用。
