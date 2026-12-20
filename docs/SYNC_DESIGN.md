# 数据同步与冲突设计（Phase 3）

代码位置：`core/sync/SyncContracts.kt`（接口 + `FakeRemoteRepository` 语义验证）、`sync_outbox` 表。

## 1. 目标

- 手机桌宠本地优先，断网可完整使用；联网后与 NAS 增量同步。
- 多设备（桌宠 / 手机 App / 未来音箱等）共享用户画像、长期记忆、会话摘要、任务与提醒。
- 任何同步都不能让已删除的隐私记忆复活，也不能用旧设备覆盖新版本。

## 2. 协议语义

| 语义 | 规则 |
|---|---|
| 实体主键 | 全局 UUID，设备离线创建也不冲突 |
| 版本 | `version` 单调递增（本地每次更新 +1）；以服务端 `server_seq` 作为全局顺序 |
| 幂等推送 | 相同 `entityType + entityId + version + payload + deleted` 重复推送只返回 rejected，不重复写 |
| 冲突 | 同实体 `version` 高者胜；同版本不同内容以服务端先到为准并返回 conflict |
| 删除 | 墓碑 `deleted=true` + `deleted_at`；墓碑优先，任何旧版本（version 更低）不得复活 |
| 增量拉取 | `pull(cursor, limit)` 返回 `serverSeq > cursor` 的记录与下一页游标 |
| Outbox | 本地业务写入与 `sync_outbox` 插入在同一 SQLite 事务（`SqliteRepositories.inTx`） |
| 推送游标 | 客户端记录 `last_pull_cursor` 与 outbox 发送状态，失败重试幂等 |

## 3. 已实现与验证

- `FakeRemoteRepository` 实现上述 push/pull 语义；`selftest` 自动断言：
  - 首次推送 accepted=1；重复推送 accepted=0/rejected=1；
  - 高版本更新 accepted；旧版本冲突；
  - 墓碑删除 accepted；旧版本尝试复活被拒绝且服务端保持 deleted；
  - 增量游标返回正确。
- 本地 `memories` 增/改/删在同一事务写 `sync_outbox`。

## 4. 尚未实现（明确标注）

- 真实 NAS HTTP/WebSocket 同步客户端：NOT TESTED / 未实现。
- 鉴权刷新、压缩、批量分片、局域网发现：契约已预留（见 NAS_API.md），待 NAS 阶段实现。
- 图片/录音同步：设计上不同步原始音视频；仅同步文字记忆与摘要。

## 5. 隐私策略

- `visibility=LOCAL_ONLY` 的记忆默认不上传；只有用户开启同步并明确选择共享范围（`USER_SHARED`/`HOUSEHOLD_SHARED`）才进入 outbox 推送。
- 导出/同步数据不包含 API Key、设备硬件标识、原始录音、摄像头画面。
- 用户删除记忆后墓碑也会同步，确保其他设备同样删除。
