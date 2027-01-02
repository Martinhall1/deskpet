# 工具注册表：Skills / MCP / 脚本索引

## Skills（.trae/skills/，TRAE Skill 工具实测可加载）

| 技能 | 用途 | Phase 0.5 触发验证 |
|---|---|---|
| task-planner | 任务拆解/进度管理 | 已通过 Skill 工具加载（本阶段任务规划使用） |
| cost-aware-development | 降低成本决策（已更新子代理/模型/增量编译/日志/代理规则） | 已加载，本阶段按规则执行 |
| find-skills | 技能发现与安全评估 | 已发现（未触发安装） |
| systematic-debugging | 证据驱动调试（已更新：同一方案连续失败 3 次切换方案，不等于整个任务停止） | 已加载，录屏/设备排障使用 |
| android-development | Android 开发要点（已补充非 PATH 环境探测纪律） | 已加载，工程创建/构建使用 |
| adb-device-control | ADB 日常操作 | 已加载，部署/截图/点击/日志/指标使用 |
| test-driven-development | 验证与回归策略 | 已通过 Skill 工具加载；任务门禁先红测后实现 |
| android-ui-review | UI/动画检查 | 已发现（本次用截图+录屏关键帧人工核对） |
| android-power-optimization | 功耗性能分析 | 已加载，collect_metrics 使用 |
| realtime-ai-integration | 实时语音方案 | 已发现（本阶段未涉及） |

## MCP

| MCP | server 版本 | 实际调用验证 | TRAE 内调用状态 |
|---|---|---|---|
| context7 | npm `@upstash/context7-mcp` 4.9.15 | 握手 PASS；`resolve-library-id` 返回 `Monthly quota exceeded`（需免费 API Key，见 https://context7.com/dashboard）| BLOCKED（需打开项目级 MCP 开关 + 免费 key） |
| mobile-mcp | npm `@mobilenext/mobile-mcp` 1.0.23 | 全部实测 PASS：列设备、屏幕尺寸/方向、启动/关闭 APP、UI 元素、截图、点击、滑动 | BLOCKED（需打开项目级 MCP 开关） |

- 配置文件：`.trae/mcp.json`（context7 带本机代理 `127.0.0.1:7897` 环境变量；换机时按实际代理修改）。
- TRAE 启用路径：IDE 窗口 → 设置 → MCP → 打开「项目级 MCP」开关 → 重启/重载后自动加载 `mcp.json`。
- Context7 备用方案：官方文档 WebFetch（本次 CameraX/Choreographer/AudioRecord 结论已写入 docs/refs/android/）。
- 按需候选（未启用）：github-mcp（`@modelcontextprotocol/server-github`，需 token 不入库）、playwright-mcp（与内置 browser 重叠）。

## 本地脚本（tools/）

| 脚本 | 命令 | 用途 | Phase 0.5 状态 |
|---|---|---|---|
| common.py | （模块） | adb 调用/超时/退出码/android_env（读用户级 env 回退默认） | PASS |
| check_environment.py | `python tools/check_environment.py [--json] [--roots 目录]` | 深度探测：PATH、JDK 多位置、SDK、Gradle 缓存、旧工程配置 | PASS |
| probe_device.py | `python tools/probe_device.py [-s 序列号] [--json]` | 设备全量信息采集 | PASS |
| build.py | `python tools/build.py [--offline] [--release] [--project 路径]` | 默认增量 assembleDebug，原始日志存 raw | PASS（离线，中文路径需 overridePathCheck） |
| deploy.py | `python tools/deploy.py [apk路径] [-s 序列号]` | 安装 APK（自动找 android-smoke 输出） | PASS（vivo 首次重装需手机点授权） |
| launch.py | `python tools/launch.py --package <pkg> [--activity .MainActivity] [--stop] [-s]` | 启动/停止应用 | PASS（vivo） |
| screenshot.py | `python tools/screenshot.py [-o 路径] [-s]` | 截图 | PASS（vivo 57-60KB） |
| record_screen.py | `python tools/record_screen.py [-d 秒] [-o 路径] [--method auto\|scrcpy\|adb] [-s]` | scrcpy 优先（含解码校验），回退 adb screenrecord；熄屏报错提示 | PASS（vivo scrcpy 10s/5s） |
| collect_logs.py | `python tools/collect_logs.py [--filter 词] [--tail N] [--duration 秒] [--clear] [-s]` | 日志摘要（≤tail 条，默认 40，最近优先） | PASS |
| collect_metrics.py | `python tools/collect_metrics.py [--duration 秒] [--interval 秒] [--json] [-s]` | 电池/温度/CPU/WakeLock 快照 | PASS |
| run_tests.py | `python tools/run_tests.py --smoke [-s 序列号] [--no-build] [--skip-install] [--skip-record] [--record-seconds N]` | 真机全链路冒烟：环境→编译→安装→启动→截图→点击验证→录屏→日志→性能→停止 | PASS（`--no-build --skip-install`）；含编译/安装路径已分别验证 |
| doctor.py | `python tools/doctor.py` | 环境总检 23 项（含非 PATH JDK/SDK/Gradle/scrcpy） | PASS |
| char_compare.py | `python tools/char_compare.py {capture\|build\|all} --target wsa` | 三种角色方向（A/B/C）四状态截图采集 + 横向对比图 + 并排对比视频 | PASS（WSA 800×360） |
| face_capture.py | `python tools/face_capture.py {capture\|defaults\|compare\|video\|all} --target wsa` | Phase 1.6 物料：瞳孔/嘴型/五官/情绪对比图 + 推荐参数 + 前后对比 | PASS（WSA） |
| phase3_regression.py | `python tools/phase3_regression.py --target wsa` | Phase 3 自动化回归（架构自检/唤醒/状态机/上下文/记忆/存在/休眠/工具），零付费 | PASS（WSA 30/30） |
| power_probe.py | `python tools/power_probe.py --target wsa\|vivo --duration 600 --interval 5 --output ...` | 功耗与运行指标采样（电量/温度/CPU/PSS/网络/FPS/WakeLock） | PASS（WSA 15s 相对采样）；真机待采 |

## Phase 10.8 真实物理云端会话

| 工具/入口 | 命令 | 用途 | 验证状态 |
|---|---|---|---|
| `tools/phase108/p108_cloud_physical.py` | `python tools/phase108/p108_cloud_physical.py [--run-name 目录 --reserve-id ID] prepare` / `check` / `restore` | 保存原配置并暂停唤醒；零云端校验单轮/60s/固定模型音色/真实 MIC/重连 0；收尾恢复 | vivo 两次 prepare/check 均云端调用 0，restore 回读通过 |
| 同一驱动的零云端 preflight | `python tools/phase108/p108_cloud_physical.py preflight [--config all\|c1\|c2\|c3]` | 默认三配置，仅配置/分项回读/finally 恢复；无 reserve/run 锁/prepare/speaker/素材/会话导出/真实会话 | vivo c1/c2/c3 全 PASS，三提示词 actual/expected 全匹配；恢复全 PASS；真实矩阵见 R3 行 |
| 同一驱动的物理会话 | 同参数 + `run` | 小爱 WAV→空气→vivo MIC→KWS→真实 WS→AudioTrack；各证据目录独立原子单次锁、预算结算、五路 PCM/logcat | `cloud_physical` 原始严格单轮 FAIL；`cloud_physical_fix1` 修复后 1 会话/1 轮 PASS。两个目录均禁止重跑 |
| 同一驱动的离线分析 | `... analyze` / `rootcause` / `verify` | T0~T15、双 ASR/CER、帧级根因、修复前后同口径轮次/漏帧对照、usage 官方价 | 根因 11 帧即时漏传；修复后 0 漏帧/1 轮；问题段双 ASR=unknown |
| 固定 VAD 矩阵（每轮一次性） | `python tools/phase108/p108_cloud_physical.py [--matrix-attempt r1\|r2\|r3] matrix` | 同一 3 配置×2 源，每条 reserve=0.30 元；轮次仅切换独立证据目录/前缀，prep/check失败立即停止，进网失败不重跑 | R1 六条预留 ID 错误；R2 前三条 fixed_prompt=false 后停止、第四条仅预留后收尾、c3 未规划。两轮均 0 云端会话/0 元新增结算；R3 见下行 |
| 矩阵离线分析/汇总 | `voice-analysis/.venv/Scripts/python.exe tools/phase108/p108_cloud_physical.py [--matrix-attempt r1\|r2\|r3] matrix-analyze` / `matrix-summary` | 批量 T0~T15、双 GPU ASR、逐案例/配置/模型成本与失败；无 diagnostic 明确 NOT TESTED；勿用缺 torch 的系统 Python | R3 六条分析完成，5/6严格PASS；本轮结算0.305576元；KWS双模型完成，用户段unknown；Python 20/20 |
| c2_a证据分析/受限复测 | `voice-analysis/.venv/Scripts/python.exe tools/phase108/p108_cloud_physical.py c2-evidence`；`python ... c2-followup --stage default [--stage silence --silence-ms N]` | 对实际uplink做逐帧/T0-T15/双GPU ASR/Silero VAD；default仅一次，silence须默认仍零轮次、双ASR确认完整上行且无本地提前停止；每次调用最多一条、两条/0.60元硬停止 | 原c2_a归本地门控截断；default完整上行并回答但额外自我语音轮次，严格false；第二条被禁止，本轮n=1/0.30元，不推荐server_vad调参；Python 22/22 |
| 矩阵外部停止收尾 | `... --matrix-attempt r2 matrix-finalize-stop` | 仅对无 run 锁的 active 预留 abort，写入重复预备失败停止证据 | R2 第四条预留已 abort，reserved=0；设备 restore 回读通过 |
| Debug 单次会话配置 | `voice reconnect <0..6>` / `voice voice <id>` / `voice vad auto\|server_vad\|smart_turn_v2` / `voice promptminimal on\|off` / `voice promptfixed on\|off` / `voice wakehint on\|off` / `capture kwsinput on\|off` / `capture kwsinput state` | 下次会话重连上限、音色、受控 VAD、固定提示词及默认关闭的一次性 KWS 实际输入采集（最长 12s）；提示词写入返回真实 set 结果和 enabled 回读 | 已部署 vivo；三配置 preflight 逐项回读 PASS；3.7s KWS WAV 实测 PASS；R3 真实 VAD 对照 5/6 严格 PASS |
| 证据目录 | `tools/output/p108/cloud_physical{,_fix1}/`、`tools/output/p108/vad_matrix{,_r2,_r3}/` | 前两者含 run_result、五路 PCM、KWS 输入、diagnostic/frames/logcat/analysis；矩阵目录含单次锁、matrix_state 与 results/summary | 修复前保守 0.60 元；修复后实际 0.001695 元；R1/R2 进网前停止；R3 六条真实会话5/6严格PASS，本轮结算0.305576元，实际播放头仍unknown |
| 连续交流素材与零云端预检 | `python tools/phase108/p108_conversation.py prepare` / `preflight --scenario all` | 生成5场景21段 manifest；D 300/600/1000/1500ms 精确插入零采样；逐场景配置/素材/HTTP/恢复预检 | Python 33/33；21段均≤6s；五场景 preflight 全 PASS，cloud/real/physical/reserve=0 |
| 连续交流单次真实物理会话 | `python tools/phase108/p108_conversation.py run --scenario bc\|d\|e\|f\|h` | 每场景一把原子锁、reserve=0.70、失败不重试；真实 MIC，禁止数字注入；`restore --scenario ...` 恢复，`collect-kws` 只补拉无云端会话的KWS证据 | 3云端会话、6/21物理请求，整体 FAIL；B/C、D600~1500、F短句未测；E quiet=0/1，H误插话=1/1；G NOT TESTED |
| 连续交流离线双 ASR/时序/费用分析 | `voice-analysis/.venv/Scripts/python.exe tools/phase108/p108_conversation.py analyze --device cuda` | raw/KWS 源WAV相关定位、可靠用户段双 GPU ASR、逐轮T0~T15分组、VAD可测/unknown、usage成本；哈希缓存避免重复模型推理 | 4个可靠用户段+4个整KWS窗；D0/E1分段unknown；新增结算0.702531元；汇总 `tools/output/p108/conversation/analysis/summary.json` |
| 连续交流驱动纯状态核心 | `tools/phase108/p108_driver_core.py` | campaign内计划ID一次性claim、独立回复时长/done边界、瞬态与恢复相位、固定容差、补偿计划与模拟时钟 | Python 53/53；无真实云端/物理播放/预算新增 |
| 连续交流驱动假设备全模拟 | `python tools/phase108/p108_driver_offline.py --mode simulate` | FakeVoice/FakeSpeaker覆盖B/C/D/F18计划ID、重复运行、去重、累计downlink与失败分支 | 两次18/18、唯一请求18、重复HTTP=0、累计126000ms而单回复超限=0；证据 `tools/output/p108/conversation_driver_offline/sim_summary.json` |
| D额外轮次离线归因 | `voice-analysis/.venv/Scripts/python.exe tools/phase108/p108_driver_offline.py --mode d` | 使用D保存raw/uplink/played、T0/T7/T8/T9/T11及源文本做短窗相关和时序归因 | 自身回声优先但非排他；raw/uplink短窗NCC=0.521279/0.517172；证据 `conversation_fix_validation/d/analysis/extra_turn_attribution.json` |

## Phase 5.DEV 新增（真机优先开发基础设施）

| 入口 | 命令 | 用途 | 状态 |
|---|---|---|---|
| dev.py | `python tools/dev.py status`；`python tools/dev.py --task ID --attempt N build\|deploy\|quick [--force]` | 默认 vivo/arm64；源码摘要+APK SHA1+安装记录三重校验；受保护操作要求有效任务门禁 | 既有设备链 PASS；新任务门禁见下一行 |
| dev.py gate / task_gate.py | `python tools/dev.py gate start\|red\|local\|physical\|final\|verdict ID --attempt N` | 契约校验、命令执行证据、状态跃迁、指纹失效、独立 verdict；真实 B/C `cmd_run` 拒绝无门禁直连 | PASS（16 项对抗单测）；WF-1 当前 DEFINED/NOT_TESTED，真实功能未测 |
| dev.py test | `python tools/dev.py test speaker\|household\|memory\|persona\|smoke` | L1 模块测试：vivo 默认只读，破坏性步骤仅 `--target wsa --allow-destructive` | PASS（vivo 只读 4 套） |
| dev.py regression | `python tools/dev.py regression` | L3：smoke + speaker + household | PARTIAL（vivo 下自动只读；完整破坏性套件待 WSA） |
| dev.py logs | `python tools/dev.py logs [--follow] [--crash] [--lines N]` | 增量/崩溃日志摘要，原始日志落 raw | PASS（-t 截断 5.2s） |
| dev.py config | `python tools/dev.py config list\|get\|set\|reset\|export\|import` | 运行时调参（DevConfig 白名单 16 项，Debug 专用） | PASS（vivo 热更新声纹阈值实测） |
| dev.py perf | `python tools/dev.py perf` | ADB/日志/构建/安装耗时采样（avg/P50/P95） | PASS（样本见 tools/output/perf_last.json） |
| p0_voice.py | `scene/inspect/report/index/inventory/media/prepare/embed/evaluate/vp/speaker-dump/speaker-import/speaker-verify` | 语音P0现场、录音VAD与CAM++评估、备份导入、真实资产/segment盘点、只读声纹密文指纹对照；真实数据默认仓库外 | PASS（vivo、离线独立集、Android probe） |
| p0_voice.py 正式回放 | `replay-prepare / replay-preprocess / speaker-replay / replay-report` | 复用正式SpeakerEngine模型、动态阈值/最短时长/质量与身份决策；替代库、Top-K、20ms VAD/归一化/2s前缀/12s上限与全覆盖分块；逐条CSV/失败分类/质量图；密文指纹与业务快照校验，`--pause-listening`恢复原状态 | PASS（6358真实segment零读取错误，合格语音推理覆盖100%；小批量声纹/DB/recent零变化） |
| phase5_tests.py | `python tools/phase5_tests.py speaker\|household\|all --target vivo\|wsa [--allow-destructive]` | P5.0/P5.1 功能验证；vivo 只读，WSA 破坏性需显式授权 | PASS（vivo 只读；WSA 待复跑） |
| 家庭调试命令 | `household sink on\|off` / `checkdue male\|female\|unknown` / `status <id> [male\|female]` / `cancel <id> [male\|female]` | sink=状态机自动投递（不出声）；unknown=模拟未知声音；status/cancel 可指定身份 | PASS（vivo 只读命令）；sink 破坏性套件 NOT TESTED（WSA 不在线） |
| 声纹调试面板 | Debug 版 → 设置 → 家庭成员 | 当前说话人/相似度/次高/分差/语音长度/推理耗时/判定/最近10轮（1.5s 刷新） | PASS（Debug 构建可见，正式版隐藏） |

## Phase 4 新增（xiaoqi-core，独立于 tools/）

| 入口 | 命令 | 用途 | 状态 |
|---|---|---|---|
| 服务器启动 | `cd xiaoqi-core && .venv\Scripts\python.exe -m xiaoqi_core` | 启动 FastAPI 服务（默认 127.0.0.1:8787；`.env` 配置） | PASS（本机 + xubuntu systemd） |
| 自动化测试 | `cd xiaoqi-core && .venv\Scripts\python.exe -m pytest -q` | 36 项服务器测试（FakeClock、3 模拟设备、Mock 搜索） | PASS（36 passed） |
| 模拟设备客户端 | `.venv\Scripts\python.exe simulated_devices.py --url http://127.0.0.1:8787 --admin-token <token> --duration 60 --ack ack` | 同时模拟 deskpet_01 / phone_01 / speaker_01（自动配对/回执/确认/贪睡） | PASS（本地 + xubuntu e2e） |
| 管理页 | 浏览器打开 `http://<host>:8787/admin` | 设备/任务/触发/投递/工具耗时/用量/广播/清缓存（X-Admin-Token 登录） | API PASS；浏览器手工验收 NOT TESTED |
| Android 调试 | `adb -s emulator-5558 shell "am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd 'server status'"` | server/tool/alarm 调试命令（见 DEPLOYMENT.md §5.4） | PASS（WSA；注意 PowerShell 引号与 adb reverse） |

约定：退出码 0 成功 / 1 检查失败 / 2 设备或文件不存在 / 3 依赖缺失或阻塞 / 4 执行失败。原始日志在 tools/output/raw/（已 gitignore）。所有设备脚本支持 `-s <序列号>`。

## Phase 6.5 新增（真机 JNI 本地 0.6B / 可靠记忆 / 身份 / 审计）

| 脚本 | 用途 | 状态 |
|---|---|---|
| tools/phase6/build_llama_jni.py | 交叉编译精简 `libllama_jni.so`（NDK 26.1 + CMake 3.22.1；llama.cpp b13665；KleidiAI；自动 strip）并复制到 jniLibs | PASS（7.25MB） |
| tools/phase6/verify65_651.py | 6.5.1 语义正则不再直接改删记忆 / resolveQuery 关系过滤 / 一致性（含并发、合并回滚）验证 | PASS 46/46 |
| tools/phase6/verify65_652_653.py | 6.5.2 即时记忆（未整理跨会话/重启真实回答、缓存失败恢复）与 6.5.3 双人身份/临时成员/归属隔离 | PASS 27/27 |
| tools/phase6/verify65_654.py | 6.5.4 脱离 ADB 独立运行验证（停 llama-server、JNI 加载/真实提取/释放重载/异常恢复/取消/共存） | PASS 23/23 |
| tools/phase6/perf65.py | 6.5.5 同源样本性能对比（前缀 KV 复用/early-stop 开关）与资源记录 | PASS（见 results/perf65_jni.json） |
| tools/phase6/eval65_jni.py | 用应用内 JNI 运行 cases 评测（不付费），输出兼容 rescore 的结果 | PASS（jni30.json） |
| tools/phase6/eval65_collab.py | 6.5.6 协作策略 A/B/C 对比（真实 Flash + JNI + 沙盒） | PASS（results/collab65.json） |
| tools/phase6/verify65_657.py | 6.5.7 历史审计/备份/模拟修复/应用/回滚闭环（沙盒注入错误数据） | PASS 9/9 |
| tools/phase6/accept65.py | 6.5.8 正式业务路径验收总入口（沙盒/真实模型/JNI/L1 回归） | PASS（见 results/accept65_summary.json） |

## Phase 7 新增（运行观测 / 语义门控 / 自然语言管理 / 智能体闭环）

| 脚本/入口 | 用途 | 状态 |
|---|---|---|
| tools/phase7/accept7.py | Phase 7 综合验收：默认零费用 26 项（统计/门控本地/任务连续改取消/偏好/预约/解释/待办/人格/身份切换）；`--real` 追加真实模型语义门控旁聊测试；结果写 results/accept7_*.json | PASS（mock 26/26，real 27/27） |
| tools/phase7/dbg7.py | 调试命令发送助手（支持 @sleep=秒，完整输出不截断） | PASS |
| tools/phase7/summarize_stats.py | 解析 dbg7 输出并打印 1h/24h/7d 关键指标摘要 | PASS |
| 应用内运行统计 | 设置 → 运行统计（1小时/24小时/7天，来源区分与疑似项标注）；adb `stats export / stats 1h|24h|7d / stats sample / stats reset / stats open` | PASS（截图 artifacts/p7_stats.png） |
| 语音调试新增 | `voice desktop gate on|off`、`voice stayquiet [reason]`、`voice identity male|female|unknown` | PASS |
| 偏好调试 | `prefs list / set <key> <value> [scope] / reset <key> [scope] / clear_chats / clear_pause`；业务工具 `manage_preferences / schedule_chat / explain_reminder / get_pending_items` | PASS |
| 测试清理调试 | `msg del <文本片段>`（仅 Debug，清理测试注入转录；本轮已用于清理并恢复） | PASS |

## Phase 7.10～7.13 新增（采集 / 唤醒 / 评测 / 远场）

| 脚本/入口 | 用途 | 状态 |
|---|---|---|
| tools/phase7/capture_tool.py | 采集数据 PC 工具：export（增量/去重/校验/markexported）、list、show、play、mark、snapshot、stats；归档默认 D:\Codex\22-手机宠物-data\capture_archive（仓库外） | PASS（49 文件/10.8MB，failed=0） |
| tools/phase7/farfield_sim.py | TTS 音频衰减(-6~-24dB)/加噪/AGC 近似，真机回放对比 VAD 参数与 KWS 召回；结果 results/farfield_sim.json | PASS（修复后 SNR10 噪声可检出） |
| tools/phase7/eval7_run.py | 对话智力评测运行器：probe 模型可用性、run A/B/D/E、report 典型对比；结果 results/eval7_*.json | PASS（A/B/D/E 各20题） |
| tools/phase7/accept_p7b.py | 7.10～7.13 零费用验收（采集/快照/标记/开关、KWS 共享路径与优先级、远场参数与噪声/衰减检测、默认模型） | PASS 20/20 |
| 采集调试命令 | `capture state|on|off|export [n]|mark <label>|markexported <ids>|prune|retention <d>|maxgb <g>|snapshot <hash>`；`voice capture on|off|state` | PASS |
| 唤醒调试命令 | `voice desktop kws on|off|threshold|score`、`voice kws feed <wav>`、`voice kws wake mock|real`、`voice desktop sim <wav> [threshold] [confirm] [rmsRatio]` | PASS |
| 评测调试命令 | `llm probe <model>`、`eval7 run <A|B|D|E> [model] [limit]`（结果写外部文件 eval7_*.json） | PASS |
| 采集存储 | 设备外部私有目录 `Android/data/com.deskpet.eyes/files/captures/{audio/YYYY-MM-DD,index/YYYY-MM-DD.jsonl}`；DB `deskpet_capture.db`；默认30天/20GB | PASS（平均写 0.32~0.38ms/帧） |

## 2026-12-25 小爱接入新增

| 脚本/入口 | 用途 | 状态 |
|---|---|---|
| tools/xiaoai/tts_bridge.py | fnOS 轻量小爱 TTS 播报桥（`GET /health`、`POST /say`、`POST /reload`，复用 XiaoGPT 容器 miservice 与 token；不修改上游源码） | PASS（L15A 设备 ACCEPTED；LX05 ubus 101；需注意 token/OTP） |
| tools/xiaoai/accept_xiaoai.py | 小爱接入自动化验收（14 项：health/models/非流式/SSE/XiaoGPT 真实请求/天气时间/双向共享记忆/提醒查询修改/短期隔离/不手机播放/主动播报去重/重启恢复/语音状态；附测试数据清理） | PASS 14/14，结果 tools/xiaoai/results/accept_xiaoai.json |
| 手机局域网服务 | `GET /health`、`GET /v1/models`、`POST /v1/chat/completions`（SSE），默认 `0.0.0.0:18790`，仅局域网；Bearer Token→终端（默认 `xiaomi-lx06`，家庭共享） | PASS（PC/fnOS/容器实测） |
| 调试命令（仅 Debug） | `lan state|on|off|start|stop|port <p>|model <m>|token|tokens|token add <id> <type> <name>|token reset <id>|recall <owner> <q>|bridge <url>`；`terminal chat <id> <text>|history <id>|trace|clear <id>`；`xiaomi say <text>|state` | PASS |
| 设置页面板 | 小爱音箱接入：服务开关、IP/端口、运行状态、访问密钥展示/复制/重置、最近连接终端、主动播报桥地址 | PASS（打开/返回无崩溃） |
| fnOS 部署 | 备份 `deepseek.json.bak-20261225`；新增 `duoduo.json`；`xiaogpt-l15a` 已切换（旧容器 `xiaogpt-l15a-deepseek` 保留可回退） | PASS（Chatbot 真实请求 1.35s） |

## Phase 8 新增（日常体验优化）

| 脚本/入口 | 用途 | 状态 |
|---|---|---|
| tools/xiaoai/xiaogpt_guard.py | 单实例守卫 + 认证失败冷却（检测 Auth/OTP 日志自动 pause；token 更新自动恢复；停用旧容器） | PASS（s12a 已停用；无新增认证失败） |
| tools/xiaoai/probe_xiaomi.py | 只读探测小米 token/device_list/会话轮询（禁止登录/写 token，不回显完整 deviceID） | PASS（conversation HTTP 200） |
| tools/xiaoai/tts_bridge.py（升级） | 只读复用 token（不登录/不删 token）、每请求重载、超时、容器重启自动恢复 | PASS（H 项 token 文件未改写、say ACCEPTED） |
| tools/phase8/accept_p8.py | Phase 8 自动化验收 A-I（连续追问/重启接续/条件继承/即时记忆/人物关系/跨终端/模型对比/稳定性/记忆保护），唯一 nonce 精确清理 | PASS 11/11（结果本地 tools/phase8/results） |
| 调试命令（仅 Debug） | `p8 ctx <owner\|-> <query> [expect]`、`p8 llm <model> <question>`、`p8 applydec <target> <cat> <value>`；`lan token remove <id>` | PASS |
| 业务工具新增 | `deep_think`（复杂问题调用 qwen-plus 辅助，简单问题不调用） | PASS（~6s / 343 字） |
| 采集新增 | `terminal_turn`/`memory_recall`/`terminal_async_result`/`user_feedback_signal`；`X-Data-Class` 区分 real/auto_test/debug | PASS |

## Phase 9.9 新增（严格唤醒与宽松关闭）

| 脚本 | 用途 | 状态 |
|---|---|---|
| `python tools/phase99/p990_accept.py --suite all` | 严格配置、正式词/旧词/聊天/历史新闻视频离线 KWS、15 秒连续交流、PAUSE/END/QUIET、安静持久化/闹钟/次日/真实触摸 Mock 恢复 | 基线各项通过；Review 后仅复跑 config 6/6、session 7/7、review 6/6 |
| `python tools/phase99/p990_accept.py --suite review` | Review 定向回归：实际播放期 KWS 门控、播放结束起算 15 秒、无音频回复、普通话语 Debug 执行 | 6/6 PASS（vivo Mock） |
| `python tools/phase96/p960_classify.py` | 本地三类命令分类；含 Review 指定 5 个反例与 4 个正例 | 73/73 PASS |
| `python tools/phase99/p991_physical.py --suite wake` | 小爱物理播放，独立真机 raw + 全新 KWS 实例检测正式词与负例 | 7/7 PASS |
| `python tools/phase99/p991_physical.py --suite close` | stable 播放中外部关闭口令、自然收尾、自身复述文本抑制；先预热音箱和一条音频链路 | 6/7 PASS + NCC 分支 NOT TESTED |

物理脚本结束后恢复原音量、关闭测试会话并恢复严格待机，不建立真实云端会话。

## Phase 10.6 听觉分析与诊断（2026-12-30）

| 工具/入口 | 用途 | 验证状态 |
|---|---|---|
| `voice-analysis/setup.ps1` | 幂等创建/更新独立Python 3.10环境、CUDA 12.4 PyTorch及项目依赖，并执行GPU自检 | 实跑PASS，依赖已满足、CUDA矩阵计算PASS |
| `voice-analysis/.venv/Scripts/python.exe -m voice_analysis.cli env` | 检查GPU/CUDA、Python与语音依赖 | RTX 3060 Ti + CUDA 12.4 PASS |
| 同一CLI `inventory` | 全量音频索引、内容去重、真实/测试分类、云端文本配对；默认输出仓库外 `22-手机宠物-data/voice-analysis/run` | PASS；原始文件只读 |
| 同一CLI `quality` / `paired-quality` / `vad` | 全量信号质量、raw/proc逐帧增益与截断、Silero有效人声估计 | PASS，支持缓存与断点续跑 |
| 同一CLI `asr --models sensevoice,paraformer` | 真实raw/proc双模型GPU识别；默认仅真实数据，`--include-test`才纳入测试 | 两模型全量0错误；约1GB显存 |
| 同一CLI `benchmark --items 32` | Silero确认人声批次的冷/热GPU批量性能、RTF和显存 | PASS；排除缓存命中 |
| 同一CLI `compare` / `evidence` / `timeline` | 多模型与云端对照、去重证据、拆轮/提前回答/回采/重复候选 | PASS；无人工参考不统计真实CER |
| 同一CLI `experiment --deep-filter` + `ab-report` | 固定增益、当前/实验AGC、平滑限幅、DeepFilterNet A/B | 100条×8变体完成；不自动选择生产参数 |
| 同一CLI `physical-eval` | 已知TTS脚本的物理播放识别CER，与真人CER分开 | 5脚本×6变体完成 |
| 同一CLI `plots` / `serve` / `report` | 波形频谱、127.0.0.1试听标注页、生成仓库外完整报告 | 浏览器与合成HTTP标注测试PASS |
| `python tools/p106_audio_regression.py` | vivo数字PCM完整上传、播放中flush后第二次Mock、四类音频严格导出；自动恢复配置 | PASS，零云端费用 |
| `python tools/phase7/capture_tool.py diag on|off` | Debug显式完整诊断开关（含实际AudioTrack PCM） | PASS；日常保持off |
| `python tools/phase7/capture_tool.py latest` | 导出最近已结束会话的轮次、事件和raw/proc/assistant/played，校验adb、字节数、RIFF/data | PASS（s1141、s1154、s1155、s1157） |
| `docs/VOICE_AUDIO_CHAIN_PHASE106.md` | 麦克风至云端完整代码审查、已修复与未根治边界 | 已完成 |

模型缓存默认在纯英文用户目录；真实音频、识别正文、标注、模型权重、私人报告与A/B产物均不提交Git。Whisper large-v3-turbo下载受阻，当前为可选后端 **NOT TESTED**，不计入双模型结论。

## Phase 10.6.1 深度诊断与独立审查（2026-12-30）

| 工具/入口 | 用途 | 验证状态 |
|---|---|---|
| 同一CLI `deep-review` | 逐条关联36对raw/proc、27条模型分歧、52条预处理变化、188条未接受候选及重复/纠错事件链 | PASS；输出`phase1061/` CSV/JSON，缺证据字段保留未知 |
| 同一CLI `deep-experiment --deep-filter` | 低/正常/高电平的原始、生产AGC、cap4/8、固定2/4/8、软限幅及DeepFilterNet双模型对照 | PASS；34条原始×10变体=340条，SenseVoice/Paraformer各340次、错误0；高档仅2条，不推广统计 |
| 同一CLI `deep-plots` | 36对逐条波形/时频谱/Welch功率谱及音量、增益、削波、SNR、分歧与失败时间轴图 | PASS；36张逐对图+分布图 |
| 同一CLI `deep-package` | 生成33案例/优先20条独立ZIP；无损音频、报告、CSV、图表、源码、静态标注页；路径/密钥/断链/CRC/大小/SHA256校验 | PASS；资料仅仓库外，不上传、不提交Git |
| ZIP内`06_试听页面/serve.py` | 仅127.0.0.1的静态Range服务器，支持冷加载音频seek | Range 206实测PASS；独立Chrome冷切换1.286s→2.5秒后3.702s，连续播放、seeking=false |
| `voice-analysis/.venv/Scripts/python.exe -m pytest -q` | 语音分析、AGC未限幅输出接软限幅及既有Web回归 | 10/10 PASS |

试听页原始振幅与EBU R128 LUFS等响度对照分离；标注仅localStorage及用户显式导出，不向外部网络发送。前三次旧方案冷加载验证失败后，已根据CDP证据改为seekable检查+Range服务器，不以未通过版本冒充完成。

## Phase 10.7 AGC与上行可靠性（2026-12-30）

| 工具/入口 | 用途 | 验证状态 |
|---|---|---|
| `python tools/run_jvm_tests.py` | Gradle编译后直接JDK/JUnit，绕过中文路径worker类加载问题；覆盖AGC极值、交接FIFO、拒收/乱序/跨会话/并发flush/flush中取消 | 54/54 PASS；不把编译成功当测试通过 |
| `voice-analysis/.venv/Scripts/python.exe tools/p107_agc_replay.py` | 36条真实原始PCM×8变体；共用生产Kotlin SoftwareAgc，逐帧CSV、双ASR、低音量分组、图表与本地试听 | 288输出，双模型各288结果；无人工真值不统计真人CER |
| `python tools/p107_device_regression.py` | vivo Mock正常/拒收重连/ready延迟/容量+超时/安静/隐私/旧注入线程隔离及natural_mic精确帧关联 | 8场景PASS；零付费，异常输入实际注入 |
| `python tools/p107_timeline_audit.py` | 7组历史raw/proc的20ms包络互相关及交接事件复核 | 6组高置信复现；s943数值相同但峰间隔不足，标不可靠 |
| `voice uplinkreject <0..3>` / `voice uplinkhold on|off` / `voice uplinkresume` | 仅Debug：WebSocket拒收、ready/flush保持与恢复故障注入 | vivo PASS；Release无DebugReceiver入口 |
| `python tools/dev.py config set input_agc_mode <legacy_safe\|asymmetric\|asymmetric_soft\|bypass>` | AGC新旧策略切换与回滚；legacy仅限离线复现 | vivo切换/回滚PASS，legacy拒收；`python tools/p107_device_regression.py --config-only` |
| `python tools/p107_review_package.py --commit <hash>` | 白名单生成仓库外Duoduo_Phase10.7_Review.zip，路径/禁带类型/断链/CRC/SHA256校验 | PASS；89文件，断链0，CRC正常，仅本地保存 |

`proc.wav`为实时处理帧（数字注入隔离时仅注入源）；`uplink.wav`仅记录WebSocket本地接受PCM；完整Debug诊断新增`*_frames.jsonl`。pre/handoff不再混入实时proc，历史长度差和互相关偏移不得解释为网络RTT或真实丢帧。

### V2.0 R2 路径与验证更新（2027-01-02）

- `run_jvm_tests.py` 现同时编译、发现并运行 app 与 modules/audio 测试；独立模块验收使用无 app/Android 的直接 JDK classpath，23/23 PASS。两模块合计 68 项仍只有既有 AudioTimingTest `total=480 remaining=300` 失败，不计为全量 PASS。
- 4 个生产实现和 5 个测试/CLI 已原样迁至 `modules/audio`；`p107_agc_replay.py` 与 `p107_review_package.py` 使用新路径。R2 AGC 8 个 WAV 逐字节一致、帧数据仅排除 process_ns 后一致；R2 attempt 4 vivo Mock 8/8 PASS，详见 `docs/architecture/REFACTOR_PROGRESS.md`。
