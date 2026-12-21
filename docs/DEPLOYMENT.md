# xiaoqi-core 部署与迁移说明

更新时间：2026-12-21
适用版本：`xiaoqi-core 0.1.0`（Phase 4.1～4.5）

## 1. 环境要求

- Python 3.11+（已验证 3.13）
- 依赖：见 `xiaoqi-core/requirements.txt`（fastapi、uvicorn、pydantic v2、tzdata、httpx、websockets、pytest）
- 存储：SQLite（stdlib sqlite3，WAL 模式）；无需 Redis/Kafka/Docker
- 网络：默认仅监听 `127.0.0.1:8787`；局域网使用需显式改 `XIAOQI_HOST` 并限制在受控网络/防火墙内，**不要直接暴露公网**

## 2. 本地开发与测试（Windows / Linux 通用）

```powershell
cd xiaoqi-core
python -m venv .venv
.venv\Scripts\python.exe -m pip install -r requirements.txt
# Mock 模式（零费用，测试/开发默认）
$env:XIAOQI_PROVIDER_MODE="mock"
.venv\Scripts\python.exe -m pytest -q          # 36 项自动化测试
.venv\Scripts\python.exe -m xiaoqi_core         # 启动服务，默认 http://127.0.0.1:8787
```

- 健康检查：`GET http://127.0.0.1:8787/healthz`
- 管理页：浏览器打开 `http://127.0.0.1:8787/admin`，输入 admin token（见 §3）
- 首次启动若未配置 `XIAOQI_ADMIN_TOKEN`，自动生成 `data/admin_token.txt`（chmod 600）；请妥善保管，不提交 git
- 数据默认位于 `xiaoqi-core/data/xiaoqi.db`（gitignored）

### 2.1 模拟设备客户端

```powershell
# 终端 A：启动服务器（Mock 模式，需先取得 admin token）
$env:XIAOQI_PROVIDER_MODE="mock"; .venv\Scripts\python.exe -m xiaoqi_core
# 终端 B：同时模拟 deskpet_01 / phone_01 / speaker_01
.venv\Scripts\python.exe simulated_devices.py --url http://127.0.0.1:8787 --admin-token <token> --duration 60 --ack ack
```
- `--ack ack|snooze|none` 控制收到通知后的自动行为；`--duration` 秒后自动退出。
- 脚本会为每台模拟设备单独申请一次性配对码并完成配对/WS 连接；日志打印连接、通知、回执与 ack 结果。

## 3. 配置项（环境变量 / `.env`）

复制 `.env.example` 为 `.env`（chmod 600），常用项：

| 变量 | 默认 | 说明 |
|---|---|---|
| `XIAOQI_HOST` | `127.0.0.1` | 监听地址；局域网部署改为服务器 LAN IP 或 `0.0.0.0`（务必配合防火墙） |
| `XIAOQI_PORT` | `8787` | 端口 |
| `XIAOQI_DATA_DIR` | `./data` | 数据目录（DB、admin_token.txt） |
| `XIAOQI_DB_PATH` | `<data>/xiaoqi.db` | SQLite 路径 |
| `XIAOQI_TIMEZONE` | `Asia/Shanghai` | 默认时区 |
| `XIAOQI_ADMIN_TOKEN` | 空 | 空则自动生成到 `<data>/admin_token.txt` |
| `XIAOQI_PROVIDER_MODE` | `auto` | `auto`/`qwen`/`mock`；无 Key 时 auto 回落 Mock |
| `XIAOQI_QWEN_API_KEY` | 空 | 百炼 API Key（仅服务器搜索用；也可用 `DASHSCOPE_API_KEY`） |
| `XIAOQI_QWEN_WORKSPACE` | 空 | 业务空间 ID（如 `ws-xxx`，用于工作空间域名） |
| `XIAOQI_QWEN_REGION` | `beijing` | `beijing` 或 `singapore` |
| `XIAOQI_QWEN_SEARCH_MODEL` | `qwen-plus` | 支持 `enable_search` 的百炼文本模型（按业务空间实际支持选择） |
| `XIAOQI_QWEN_BASE_URL` | 空 | 可选，覆盖端点（默认按 workspace/region 推导） |
| `XIAOQI_SCHEDULER_TICK_SEC` | `0.2` | 调度 tick 间隔 |
| `XIAOQI_PREPLAN_LEAD_SEC` | `86400` | 提前下发本地备用计划窗口 |
| `XIAOQI_ALARM_GRACE_SEC` | `600` | 闹钟过期阈值 |
| `XIAOQI_REMINDER_GRACE_SEC` | `3600` | 提醒过期阈值 |
| `XIAOQI_WEATHER_CACHE_TTL_SEC` 等 | 600/300/60/86400/300 | 天气/新闻/行情/稳定资料/默认缓存 TTL |
| `XIAOQI_SECRETS_FILE` | 空 | 本地开发可选读取 `qwen.apiKey`（不推荐生产使用） |

> 安全：`.env`、`data/`、`*.db`、`.venv/` 均在 `.gitignore`；不要把真实 Key、admin token、device token 提交 git 或发到聊天记录。
> 设备认证使用配对码换取的独立 `device_token`，与百炼 API Key 完全隔离。

## 4. xubuntu 部署（当前已验证环境）

远端：SSH 别名 `xubuntu`（用户 `ander`），代码目录 `/home/ander/xiaoqi-core`。

### 4.1 首次部署

```bash
# 本机打包上传（排除 .venv/data/__pycache__）
tar --exclude=.venv --exclude=data --exclude=__pycache__ --exclude=.pytest_cache -czf xiaoqi-core.tgz -C xiaoqi-core .
scp xiaoqi-core.tgz xubuntu:/home/ander/
ssh xubuntu 'cd /home/ander && rm -rf xiaoqi-core && mkdir xiaoqi-core && tar -xzf xiaoqi-core.tgz -C xiaoqi-core'
ssh xubuntu 'cd /home/ander/xiaoqi-core && python3 -m venv .venv && .venv/bin/pip install -r requirements.txt'
# 创建 .env（参考 .env.example），填写 XIAOQI_ADMIN_TOKEN（或让服务自动生成）与 XIAOQI_QWEN_API_KEY
ssh xubuntu 'chmod 600 /home/ander/xiaoqi-core/.env'
```

systemd user service（`~/.config/systemd/user/xiaoqi-core.service`，已创建并启用）：

```ini
[Unit]
Description=XiaoQi Core Home Assistant Server
After=network-online.target

[Service]
Type=simple
WorkingDirectory=/home/ander/xiaoqi-core
EnvironmentFile=/home/ander/xiaoqi-core/.env
ExecStart=/home/ander/xiaoqi-core/.venv/bin/python -m xiaoqi_core
Restart=always
RestartSec=3

[Install]
WantedBy=default.target
```

```bash
ssh xubuntu 'systemctl --user daemon-reload && systemctl --user enable --now xiaoqi-core'
ssh xubuntu 'systemctl --user status xiaoqi-core --no-pager'
ssh xubuntu 'curl -s http://127.0.0.1:8787/healthz'
# 用户级服务需在用户退出后保持运行（如未开启 linger）：
ssh xubuntu 'sudo loginctl enable-linger ander'   # 需要 sudo 时由用户执行
```

### 4.2 当前远端状态（2026-12-21）

- 服务已运行于 `127.0.0.1:8787`，`/healthz` 正常；systemd user unit 已 enable --now。
- 远端 `pytest -q`：36 passed（部署验证时）。
- 远端 `.env` 中 `XIAOQI_QWEN_API_KEY` **为空**（安全层拒绝从本机 `secrets.properties` 提取 Key 写入远端；未绕过）。因此当前 `XIAOQI_PROVIDER_MODE=auto` 自动回落 MockSearchProvider（healthz 显示 `provider:"MockSearchProvider", qwen_configured:false`）。
- **启用真实联网搜索（需用户手动操作）**：
  ```bash
  ssh xubuntu
  nano /home/ander/xiaoqi-core/.env     # 填写 XIAOQI_QWEN_API_KEY=sk-...（及可选 workspace/model）
  systemctl --user restart xiaoqi-core
  curl -s http://127.0.0.1:8787/healthz # 确认 qwen_configured:true 且 provider 为 QwenSearchProvider
  ```
  启用后首次真实查询会产生少量百炼文本模型费用，建议由用户主动发起并核对控制台账单。
- 远端 DB 中保留了 e2e 验证产生的测试设备/任务；正式使用前可停服备份后清理 `data/`（admin token 会重新生成）：
  ```bash
  systemctl --user stop xiaoqi-core
  mv data data.bak.$(date +%Y%m%d%H%M%S)
  systemctl --user start xiaoqi-core
  cat data/admin_token.txt
  ```

### 4.3 局域网接入（Android 真机/其他终端）

1. 远端 `.env` 设置 `XIAOQI_HOST=0.0.0.0`（或局域网 IP），重启服务。
2. 防火墙仅允许受控局域网访问 8787（例如 `ufw allow from 192.168.1.0/24 to any port 8787 proto tcp`）；**不要做公网端口映射**。
3. 手机与服务器同一 Wi-Fi，设置页服务器地址填 `http://<服务器局域网IP>:8787`，用管理页生成的一次性配对码配对。
4. 如需跨网络访问，建议通过 WireGuard/Tailscale 等私密隧道，不要裸露 HTTP 到公网。

## 5. Android 端接入与调试

### 5.1 构建与安装（WSA 优先）

```powershell
python tools/build.py                    # 增量 assembleDebug
python tools/deploy.py --target wsa      # 显式安装到 WSA（禁止自动装 vivo）
python tools/launch.py --package com.deskpet.eyes --activity .MainActivity --target wsa
```

### 5.2 WSA 本机调试（adb reverse）

WSA 与服务器同机时：

```powershell
adb -s emulator-5558 reverse tcp:8787 tcp:8787
```
- 注意：本沙箱环境中每次新 Shell 会重启 adb daemon，reverse 会失效；自动化脚本需在同一进程/同一命令中先执行 `adb reverse` 再操作。
- 正式局域网真机不需要 reverse，直接填服务器 LAN 地址。

### 5.3 设置页配对

桌宠界面左下角长按 → 设置页「家庭助手服务器」区域：
1. 服务器地址（如 `http://192.168.1.10:8787` 或 WSA 调试 `http://127.0.0.1:8787`）
2. 设备名称、所属房间、默认城市、默认提醒设备、提醒音量、联网查询开关、服务器工具开关
3. 填写管理页生成的一次性配对码 → 点击「配对并连接」→ 状态显示「已连接」及工具数
4. 点击「任务管理」查看/取消任务；「保存」会持久化并触发重连/心跳/记忆同步

### 5.4 调试命令（Debug 版）

```powershell
# 经 tools/eyes.py 的通用发送函数或 adb 广播
adb -s emulator-5558 shell "am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd 'server status'"
```
支持：`server [status|connect|disconnect|reconnect]`、`server pair <url> <code> [name] [room]`、`server tools|fetch-tools`、`server tasks|cancel <task_id>|sync|state`、`server city <城市>`、`server volume <0-100>`、`server websearch on|off`、`server alarm status|ring [title]|stop|snooze [min]`、`server ui`、`server settings`；结果写入 logcat `DBG` 与 `Android/data/com.deskpet.eyes/files/last_result.json`。
> PowerShell 直接传含双引号 JSON 的广播命令易被参数解析吞掉引号；批量验证可用 Python `subprocess` 列表参数或 `tools/eyes.py` 的 `send()` 封装。

## 6. 数据备份、迁移与升级

- **备份**：停服或使用 SQLite 在线备份（`sqlite3 data/xiaoqi.db ".backup data/backup.db"`）；同时备份 `.env` 与 `data/admin_token.txt`（妥善保管）。
- **迁移**：整个 `xiaoqi-core/`（代码 + `.env` + `data/`）复制到新主机 → 新建 `.venv` 安装 requirements → 安装 systemd unit（路径按新目录调整）→ 启动并检查 `/healthz` 与 `/admin`。
- **升级**：
  ```bash
  # 上传新代码（保留远端 .env 与 data/）
  tar --exclude=.venv --exclude=data --exclude=__pycache__ -czf xiaoqi-core.tgz -C xiaoqi-core .
  scp xiaoqi-core.tgz xubuntu:/home/ander/
  ssh xubuntu 'cd /home/ander && tar -xzf xiaoqi-core.tgz -C xiaoqi-core && cd xiaoqi-core && .venv/bin/pip install -r requirements.txt && systemctl --user restart xiaoqi-core'
  ```
  DB schema 由 `db.py` 幂等初始化（新增表/列需在升级前备份；本阶段无破坏性迁移）。
- **回滚**：保留上一版 tar 包与 DB 备份；停止服务 → 还原代码与 DB → 启动。
- **清空测试数据**：见 §4.2；注意清空后设备需重新配对。

## 7. 故障排查

| 现象 | 排查 |
|---|---|
| 设备 `server status` 显示连接失败 | 检查服务器地址/端口、服务是否运行、防火墙、WSA reverse 是否失效；查看 `last_error` 与 `logcat -s DeskPetVoice` |
| 配对失败 `invalid_pairing_code`/`pairing_code_used` | 配对码一次性且 TTL 600s；重新在管理页生成 |
| 管理页 401 | admin token 错误；查看远端 `data/admin_token.txt` 或 `.env` |
| 搜索返回 `provider:"mock"` | `.env` 未填 `XIAOQI_QWEN_API_KEY` 或 `XIAOQI_PROVIDER_MODE=mock`；按 §4.2 启用 |
| 闹钟响铃但无 TTS 播报 | 系统 TTS 引擎/中文语音包缺失或初始化失败；日志 `ALARM_TTS_READY ready=false`；铃声仍可用 |
| 手机锁屏/后台闹钟不响或延迟 | 本地备用计划依赖 Handler/AlarmManager（未申请精确闹钟权限）；需真机确认电池白名单/自启动；当前 App 无前台常驻 Service（见 KNOWN_ISSUES） |
| WSA 触摸注入无效 | `InputDispatcher ... NO_INPUT_CHANNEL`、`mCurrentFocus=null`：WSA 无前台窗口；使用 Debug 命令验证逻辑，真机验证触摸 |
| 服务重启后未触发任务 | 检查 `/admin/triggers` 与 `/healthz.scheduler`；确认任务 `status=active` 且 `next_trigger_at` 已到 |

## 8. 安全清单（部署时核对）

- [ ] `.env`、`data/`、`*.db`、`.venv/` 未入 git
- [ ] `XIAOQI_HOST` 非 `0.0.0.0` 或已配置受控局域网防火墙，未映射公网
- [ ] `.env`、`admin_token.txt` 权限 600
- [ ] 设备使用配对码换取的独立 token，百炼 Key 未下发到设备
- [ ] 管理页仅在内网访问；不共享 admin token
- [ ] 定期备份 DB 与 `.env`（加密保管）
