# 统一数据模型（Phase 3）

代码位置：`app/src/main/java/com/deskpet/eyes/core/domain/Models.kt`、`core/data/DeskPetDb.kt`、`core/data/Repositories.kt`

## 1. 通用约定

- 主键：全局 UUID 字符串（`Ids.newId()`），跨设备同步不冲突。
- 时间：UTC 毫秒（`System.currentTimeMillis()`），展示时按设备时区格式化。
- 同步字段：`version`（每次修改 +1）、`deleted_at`（软删除墓碑）、`schema_version=2`。
- 旧表 `sessions` / `messages` 保留自增 `id` 兼容既有查询，同时新增 `uuid`、`conversation_id`、`device_id` 等列。
- 数据库：`deskpet_chat.db`，`user_version=2`；迁移前备份为 `deskpet_chat.db.v1.bak`。

## 2. 实体

| 实体 | 表 | 关键字段 | 说明 |
|---|---|---|---|
| User | users | id, name | 本地默认 `local-user`，为多用户/家庭预留 |
| Household | households | id, name | 本地默认 `local-household` |
| HouseholdMember | household_members | household_id, user_id, member_role | 家庭成员与权限 |
| AssistantProfile | assistant_profiles | id, name, persona, style_json | 角色「小七」配置 |
| Device | devices | id, role, name, capabilities(JSON) | 设备身份（随机 UUID，不采集硬件敏感标识） |
| Conversation | conversations | id, user_id, assistant_id, title, status | 话题：跨多次连接持续存在，可手动新建 |
| Session | sessions | id(自增), uuid, conversation_id, device_id, model, turns, tokens, end_reason | 一次模型连接 |
| Message | messages | id(自增), uuid, session_id, conversation_id, role, text, ts | 文字转录，不保存录音 |
| Memory | memories | id, type, content, keywords, importance, confidence, confirmed, status, visibility, expires_at | 长期记忆，删除为墓碑 |
| MemorySource | memory_sources | memory_id, source_type, source_ref, excerpt | 记忆来源追溯（消息 uuid） |
| ConversationSummary | conversation_summaries | conversation_id, summary, keywords, covered_until_message_id | 会话摘要，供跨会话恢复 |
| ProfileFact | user_profiles | user_id, key, value, confidence, source_memory_id | 用户画像（键值），可回滚 |
| Event | events | id, event_type, source_device_id, target_device_id, timestamp, payload, schema_version, correlation_id | 业务事件日志/同步源 |
| Task | tasks | id, title, detail, status, due_at | 待办任务 |
| Reminder | reminders | id, task_id, message, trigger_at, repeat_rule, status | 提醒 |
| ToolDefinition | tool_definitions | name, description, params_schema, permission, timeout_ms, confirm_policy, enabled | 工具注册表 |
| UsageRecord | usage_records | session_id, conversation_id, model, input/output/total tokens, cost_status | 真实用量记录（Mock 不计） |
| SyncOutbox | sync_outbox | entity_type, entity_id, op, payload, version, synced_at | 本地变更待同步队列 |

## 3. 记忆类型与可见性

- `MemoryType`：`BASIC_INFO / PREFERENCE / HABIT / INTEREST / RELATIONSHIP / PROJECT / EVENT / GOAL / EXPLICIT_MEMORY`
- `MemoryScope`：`LOCAL_ONLY`（默认）/ `USER_SHARED` / `HOUSEHOLD_SHARED`（NAS 同步时用于权限过滤）
- `MemoryStatus`：`ACTIVE / ARCHIVED / DELETED`
- 删除语义：`DELETED` 行保留为墓碑，`findByContent` 可查到墓碑 → 旧消息再次抽取时被阻止复活；`search/listActive` 过滤墓碑、过期、未确认。

## 4. v1 → v2 迁移（无损）

1. 迁移前复制数据库文件为 `deskpet_chat.db.v1.bak`（只备份一次）。
2. `sessions`/`messages` 使用 `ALTER TABLE ADD COLUMN` 幂等加列；旧行用 SQLite `randomblob(16)` 生成 uuid。
3. 新建全部 v2 表与索引；`schema_migrations` 记录 v1、v2。
4. 自检命令 `selftest` 验证：`PRAGMA user_version=2`、全部表存在、旧 sessions/messages 计数保留、记忆生命周期、画像、事件去重、同步契约。

## 5. Repository 接口

`MemoryRepository / ProfileRepository / ConversationRepository / MessageRepository / DeviceRepository / EventRepository / UsageRepository / TaskRepository / ReminderRepository / ToolRepository`

当前唯一实现：`SqliteRepositories`（SQLite）。未来接 NAS 时新增 `Remote/Cached/Sync` 实现，上层调用方不感知存储位置。
