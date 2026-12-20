# NAS 服务 API 规划（fnOS，Phase 3 契约，未实现）

机器可读契约：`contracts/openapi.yaml`。本文件说明设计意图与分期。

## 1. 部署形态

- 运行在家庭 fnOS NAS 的独立容器/服务（建议本地端口 + 反向代理 TLS）。
- 仅局域网/私有网络访问；公网暴露需额外网关鉴权（不在本阶段）。
- 存储：SQLite/PostgreSQL + 本地文件备份；不存储原始音频/摄像头画面/API Key 明文。

## 2. 认证与权限

- `POST /api/v1/auth/token`：设备码/用户名密码换取短期 access token + refresh token。
- 请求头：`Authorization: Bearer <token>`、`X-Device-Id: <uuid>`。
- 角色：owner / member / guest；`household_id` 隔离数据；记忆按 `visibility` 过滤。
- 所有写操作校验设备属于该 household；越权返回 403。

## 3. 资源与端点（v1 草案）

| 领域 | 端点 |
|---|---|
| 健康 | `GET /healthz` |
| 设备 | `POST /devices/register`、`POST /devices/{id}/heartbeat`、`GET /devices`、`GET /devices/{id}/capabilities` |
| 对话 | `GET/POST /conversations`、`GET /conversations/{id}/messages`、`POST /conversations/{id}/summaries` |
| 记忆 | `GET/POST /memories`、`GET/PATCH/DELETE /memories/{id}`、`GET /memories/search?q=`、`POST /memories/{id}/confirm` |
| 画像 | `GET /profile`、`PUT /profile/{key}`、`DELETE /profile/{key}` |
| 同步 | `POST /sync/push`、`GET /sync/pull?cursor=&limit=` |
| 事件 | `POST /events/batch`（按 event_id 幂等） |
| 任务/提醒 | `GET/POST /tasks`、`PATCH /tasks/{id}`、`GET/POST /reminders` |
| 导出/删除 | `GET /export`（JSON，不含密钥）、`DELETE /users/me/data`（全量清除） |

## 4. 同步端点语义

- `POST /sync/push`：body `{device_id, records:[SyncRecord]}`；返回 `{accepted, rejected, conflicts, server_cursor}`；幂等键 `entityType+entityId+version`。
- `GET /sync/pull?cursor=<server_seq>&limit=200`：返回 `{records, cursor, has_more}`；墓碑记录同样返回。
- 冲突策略：version 高者胜；墓碑不可复活；同版本不同内容服务端保留先到并标记 conflict 供客户端人工处理。
- 错误：`409` 冲突、`422` 字段校验失败、`429` 限流（返回 `Retry-After`）。

## 5. 分期

| 阶段 | 内容 | 状态 |
|---|---|---|
| P3 | 契约、数据模型、Fake 同步语义验证 | 完成（契约文档 + selftest） |
| P4 | NAS 服务最小实现（设备注册、记忆 CRUD、同步 push/pull、鉴权） | 未开始 |
| P5 | 手机 App 接入、家庭共享、局域网发现、备份恢复 | 未开始 |

## 6. 安全要求

- TLS 必须；token 存 Android Keystore/EncryptedSharedPreferences（沿用 SecureStore 思路）。
- 服务端日志脱敏（不打印 token、记忆全文）。
- 导出接口需二次确认；全量删除需 owner 权限并写审计事件。
