# 成本报告

更新时间：2026-12-21（Phase 4.1～4.5 增量；Phase 0.5 原文保留在下方）

## Phase 4.1～4.5 成本与用量（2026-12-21）

### 真实付费调用

| 项目 | 结果 |
|---|---|
| 百炼真实联网搜索 / 天气 | **0 次**（未授权付费调用；本机与远端均为 MockSearchProvider） |
| 百炼真实 Realtime 语音 | **0 次**（本阶段未发起真实语音会话；WSA 使用 `voice mock` 零费用） |
| 真实设备语音调用 | 0 次（vivo 未安装/未测试） |
| 服务器 `/api/v1/admin/usage` | `calls: 0, total_tokens: 0, estimated_cost_cny: 0.0`（Mock 调用不记真实用量；设备未上报真实模型用量） |
| 真实费用 | **UNKNOWN**（无付费调用，无账单数据；不编造） |

### 模型单价与免费额度（2026-12-21 核对官方文档）

| 模型 | 价格（元/百万 Token） | 免费额度（北京，90天） | 是否参与自动轮换 |
|---|---|---|---|
| qwen-audio-3.1-realtime-flash | 文本入1.5/音频入6/文本出4.5/音频出12 | 100 万 Token | 是 |
| qwen3.8-omni-flash-realtime | 文本入1.5/音频入6/文本出4.5/音频出12 | 100 万 Token | 是 |
| qwen-audio-3.1-realtime-plus | 文本入5/音频入40/文本出40/音频出150 | 100 万 Token | 否（用完后很贵） |
| qwen-audio-3.0-realtime-flash | 文本入1.5/音频入6/文本出4.5/音频出12 | 未标注 | 否 |
| qwen3.5-omni-flash-realtime | 文本入3.3/音频入27/文本出20/音频出107 | 未标注 | 否 |

- 默认 `auto` 在两项 Flash 模型间轮换，分散消耗各自免费额度；免费额度按模型分别计算，实际剩余以百炼控制台为准（未查询，UNKNOWN）。
- 2026-12-21 新增真实握手调用：`qwen-audio-3.1-realtime-flash` 会话握手 2 次（Python 1 次 + vivo App 1 次），仅发送系统指令文本、未发送音频；消耗极小、在免费额度内，控制台账单未核对（UNKNOWN）。
- 详细调研见 `docs/refs/realtime-ai/qwen-realtime-models.md`。

### 费用记录机制（已实现，待真实调用后生效）

- 服务器 `usage_records`：记录真实搜索 Provider 的 `model/input_tokens/output_tokens/total_tokens/search_count/latency_ms/cost_est_cny/cost_status`；`provider=="mock"` 不写入用量表。
- Android `VoiceSession.stop()`：会话结束若 `tokenSeen && total>0 && model` 非 `mock*`，异步 `POST /api/v1/usage` 上报 `input/output/total_tokens`、`cost_est_cny`（按 Phase 3 已核实价格估算：输入音频 ¥6/M、输出音频 ¥12/M、输入文本 ¥1.5/M、输出文本 ¥4.5/M，`cost_status:"ESTIMATED"`，真实账单以百炼控制台为准）；`model` 以 `mock` 开头（Mock 会话）不上报。
- 搜索模型单价未在代码中硬编码为确定值（按实际业务空间/模型计费，标记 `ESTIMATED`/`UNKNOWN`）；启用真实 Key 后由 `/admin/usage` 汇总 `estimated_cost_cny`，需与百炼控制台账单核对。
- 费用优化：普通闲聊不额外联网；个人记忆问题走 `search_memory` 不走公网；查询缓存（天气 600s/新闻 300s/行情 60s/稳定 86400s/默认 300s）+ 单飞合并 + `refresh` 显式刷新；工具 Schema 紧凑（`test_tool_manifest_is_compact` 断言长度上限）以降低 Realtime 上下文 Token。

### 本阶段开发执行指标（可观测部分）

| 指标 | 值 |
|---|---|
| 服务器自动化测试 | 本机 `pytest -q` 36 passed（11.10s）；xubuntu 36 passed；性能子集 5 passed（1.69s） |
| Android 编译 | 4 次：失败 1 次（Kotlin 编译错误 2 处，56.3s）；修复后成功 73.0s；off-screen 修复后成功 84.4s；冒烟内离线增量 43.4s（均 `assembleDebug`） |
| WSA 安装 | 3 次（Debug APK ~106MB，显式 `-s emulator-5558`；从未自动安装 vivo） |
| WSA 端到端验证 | 1 轮完整链路：配对/连接/工具转发/创建任务/响铃/停止/贪睡/取消/离线补发/记忆/搜索/本地叠层截图 |
| 子代理调用 | 0（遵守普通任务不启用子代理） |
| MCP 调用 | 0（DevExec 未使用；本阶段用本地 shell + adb + ssh） |
| 截图/视觉读取 | 2 次（WSA 待机界面、闹钟叠层） |
| 已知无效/失败操作 | WSA 冒烟双击/会话 FAIL（环境触摸注入，见 TEST_REPORT_PHASE4.md §4）；一次工具调用因 adb reverse 失效超时（已恢复并作为离线分支证据）；PowerShell 原生参数引号问题导致调试 JSON 参数被吞（改用临时 Python 脚本传参后正常） |
| Token 消耗（开发对话） | UNKNOWN（无接口统计，不编造） |

---

## Phase 0.5 成本报告（原文保留）

更新时间：2026-12-19（Phase 0.5）

## 数据可得性

无 Token 统计接口：Token 消耗与费用 **UNKNOWN**（不编造）。以下为可得辅助指标。

## Phase 0.5 实际执行指标

| 指标 | 值 |
|---|---|
| 阶段耗时 | 约 2.5 小时（含用户操作等待与设备阻塞时间） |
| 工具调用次数（主会话 Shell/读写/搜索/Web） | 约 100 次 |
| 编译次数 | 5 次（中文路径失败 1 次；首编 252.7s；慢增量 266.9s；冒烟内增量 25.9s、16.0s） |
| 编译成功率 | 4/5（失败为路径检查，非代码问题；修复后全部成功） |
| MCP 调用次数 | Context7：4 次调用（resolve ×3 + schema resolve ×1，全部 quota 错误）+ 工具列表；Mobile MCP：工具列表 + 13 次工具调用（全部成功）；握手测试 6 次左右 |
| 子代理调用次数 | 0（遵守普通任务不启用子代理） |
| 重复失败次数 | 3 类：① AGP 中文路径失败 1 次；② 并发冒烟导致文件占用/掉线 1 次（已修复容错并串行）；③ scrcpy 录制时偶发设备掉线 2 次（串行后/回退后通过，ISS-001） |
| 截图/视觉读取次数 | 5 次（vivo v1、v1 点击后、v2 修改后、scrcpy 关键帧、冒烟录屏关键帧） |
| Token 消耗 / 费用 | UNKNOWN |

## 成本控制落实（Phase 0.5）

- 复用已有工具链，零新下载 JDK/SDK/Gradle（仅下载 11MB scrcpy + 30MB imageio-ffmpeg）。
- 依赖全部走本地 Gradle 缓存离线构建，不联网拉取。
- 只读关键文件，更新已有文档而非新建重复文档。
- 日志先过滤再查看（collect_logs 摘要最近 N 条）。
- 未启用子代理；串行执行真机测试避免重复操作。
- 跳过重复查询已有资料：Context7 三项资料改用官方文档抓取后沉淀到 docs/refs/android/，后续直接查阅。
