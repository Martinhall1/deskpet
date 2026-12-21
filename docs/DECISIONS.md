# 关键决策记录

格式：日期 | 决策 | 理由 | 状态

## 2026-12-19（Phase 0）

1. **技能自建精简版，不全量安装开源技能** | 调研 anthropics/skills（Apache 2.0）、obra/superpowers、vercel-labs/skills（MIT）、trae-community/trae-skills 后，无现成技能覆盖 ADB 控制/功耗分析/实时语音接入；复用其 SKILL.md 标准（agentskills.io 格式）自建 10 个精简技能 | 已执行
2. **MCP 只启用 Context7 + Mobile MCP** | GitHub MCP 需要额外 token 且本项目 git 本地操作即可；Playwright MCP 与 browser 插件能力重叠。两者配置片段存于 TOOL_REGISTRY.md 按需启用 | 已执行
3. **工具脚本 Python 标准库实现，零第三方依赖** | 本机 Python 3.13 可用，避免 pip 网络依赖；截图缩放用 System.Drawing | 已执行
4. **目标设备确定为 iQOO Neo7 竞速版（Android 16 / OriginOS 6）** | ADB 实测确认 | 已确认

## 2026-12-19（Phase 0.5）

5. **复用本机已有 Android 工具链，不新下载安装** | 深度探测发现历史病历夹工程（Capacitor）与历史原生工程 19-llm-apk 使用的工具链在 `%LOCALAPPDATA%\Temp\android-build`：Temurin JDK 17.0.21.1+2、SDK 34、Build Tools 34.0.0、cmdline-tools、Gradle 8.2.1（wrapper dist + 缓存 AGP 8.2.1 / Kotlin 1.9.22）。为避免 Temp 被清理且不改动旧工程，原样复制到用户级稳定目录（`%USERPROFILE%\.jdks\temurin-17`、`%LOCALAPPDATA%\Android\Sdk`）并设置用户级 JAVA_HOME / ANDROID_HOME / ANDROID_SDK_ROOT。未安装 Android Studio / NDK / 独立 Gradle。 | 已执行
6. **最小测试工程采用 AGP 8.2.1 + Kotlin 1.9.22 + compileSdk 34，零第三方依赖，`--offline` 构建** | 与 Gradle 缓存完全匹配，离线可编译；仅 framework Activity + 自定义 View + Choreographer | 已执行（构建 PASS）
7. **中文路径通过 `android.overridePathCheck=true` 解决** | 项目根目录含中文，AGP 8.2.1 默认拒绝；开启后离线构建成功。无需移动工程或建 junction | 已验证
8. **录屏方案改为官方 scrcpy 5.1** | vivo OriginOS 6 的 `adb shell screenrecord` 受限于 INVALID_LAYER_STACK；scrcpy 通过 MediaCodec 采集可用。安装官方 win64 zip 到 `%USERPROFILE%\.scrcpy`，通过 `ADB` 环境变量复用现有 adb 避免版本冲突。`tools/record_screen.py` 默认 scrcpy，失败回退 adb。要求手机亮屏解锁（熄屏时无视频帧）。 | 已执行（10s 录制 + 解码 + 关键帧 PASS）
9. **图片解码/关键帧依赖 imageio-ffmpeg（自带 ffmpeg）** | 本机无 ffmpeg/PIL；`pip install imageio-ffmpeg` 提供 ffmpeg 9.0.2，用于 `record_screen.py` 自动解码校验和关键帧提取 | 已执行
10. **MCP 结论：两个 server 真实可用，但 TRAE 内调用受配置开关与额度限制** | 独立 MCP stdio 客户端实测：mobile-mcp 1.0.23 全部设备/UI 操作 PASS；context7 4.9.15 握手 PASS 但公共额度耗尽（Monthly quota exceeded），且本机 Node 需显式代理（127.0.0.1:7897）。TRAE 项目级 MCP 需在 设置→MCP 打开「项目级 MCP」开关；已在 mcp.json 补充 env 超时/代理配置。 | 进行中（ISS-005/006）
11. **Mobile MCP 与 ADB 脚本分工** | 脚本负责确定性、可重复、低开销的构建/安装/启动/截图/录屏/日志/指标/点击，适合自动化流水线与 CI；Mobile MCP 适合需要语义化 UI 元素树（按文本/引用定位控件）、跨设备探索、快速交互验证的场景。两者互补：冒烟测试用脚本做稳定链路，UI 结构异常/元素定位用 Mobile MCP。 | 已确认
12. **低成本策略落地** | 更新 Rules 与 cost-aware-development：不默认子代理、不自动切换模型（TRAE 不支持，需用户手动选）、默认增量编译不 clean、日志摘要 ≤100 行且原始日志留存、截图/录屏按需、文档增量更新、优先复用已有资产。 | 已执行
13. **记录策略** | Token/费用无接口可得，标 UNKNOWN，不编造；记录工具调用次数、编译次数、MCP 调用次数、子代理次数、重复失败次数、耗时。 | 已执行

## 2026-12-20（Phase 3）

14. **本地优先 + 云端最小化架构** | 聊天/记忆/画像先写本机 SQLite；云端实时模型只做实时语音；NAS 负责长期存储与多设备同步。符合用户「用户数据默认全部保存在本地」偏好 | 已执行（文档 + 契约 + 本地实现）
15. **数据库 v2 无损迁移而非重建** | 保留 v1 sessions/messages 与自增 id，幂等 ALTER 加 uuid/同步列并生成随机 uuid；迁移前备份 .v1.bak；selftest 验证旧数据保留 | 已执行（WSA PASS）
16. **离线唤醒选 sherpa-onnx KWS 中文 int8** | 完全本地推理、无费用、模型 3.3M 体积可控、支持自定义拼音关键词；只打包 arm64-v8a 与 x86_64 原生库 | 已执行（TTS 音频推理 PASS；真机待验收）
17. **唤醒前不缓存音频，唤醒后仅缓存最多 3 秒** | 兼顾隐私（不上传唤醒前环境声）与首句不截断；会话就绪前停唤醒引擎再启 AudioEngine，避免双 AudioRecord 抢占 | 已执行（WSA 验证 WAKE_PREBUFFER）
18. **记忆默认本地规则抽取，外部模型抽取默认关闭** | 不增加费用与隐私面；只保存明确表达，不把猜测当事实；墓碑防止已删除记忆复活 | 已执行（回归 PASS）
19. **云端 Function Calling 默认关闭** | 官方文档确认实时模型支持 tools，但会引入额外首包延迟且需付费验证；先提供本地 ToolExecutor 与白名单校验，开关可一键开启 | 已执行（评估完成，未付费验证）
20. **摄像头默认关闭、本地检测不保存不上传** | 满足隐私要求；WSA 无摄像头，逻辑用 `presence feed` 验证，真机再验收 | 已执行（逻辑 PASS）
21. **自动休眠采用应用级模拟黑屏** | 不修改系统设置、不 Root；睡眠时隐藏画面+停帧+断开云端+降低感知频率，唤醒词/触摸/人物进入恢复 | 已执行（WSA 逻辑 PASS；真机功耗待测）

## 2026-12-21（Phase 4.1～4.5）

22. **独立服务器工程 xiaoqi-core（Python + FastAPI + Pydantic v2 + SQLite WAL）** | 用户指定技术栈；零额外基础设施（不引入 Redis/Kafka/微服务/Docker/APScheduler，使用自研 DB 驱动 0.2s tick 调度循环）；独立启动/测试/部署/迁移，可脱离桌宠运行 | 已执行（本机 36 passed；xubuntu systemd 部署 + e2e）
23. **保留手机直连 Qwen Realtime 语音链路，不重构音频** | 保护 P4.0 真机已验证的免唤醒/连续对话/30s 静默断开/参数；服务器仅提供业务工具；普通闲聊不新增串行意图分类模型 | 已执行（Android 语音链路仅加闹钟抑制/工具提示后缀/统计）
24. **Realtime 采用 Function Calling，不启用 enable_search** | 官方文档明确 session.tools 与 enable_search 不可同时启用；联网由服务器工具调用支持搜索的百炼文本模型；工具精简为 12 个紧凑 Schema，不暴露内部 API | 已执行（Mock 链路验证；真实付费调用未授权未测）
25. **设备独立凭证，绝不复用百炼 API Key** | 管理端生成一次性 8 位配对码（TTL 600s）→ 设备换取 `device_id` + 随机 `device_token`（DB 仅存 sha256）；REST/WS 使用 Bearer + X-Device-Id；Android token 存 SecureStore 独立 alias；默认仅监听 127.0.0.1/受控局域网 | 已执行（WSA 配对/连接 PASS）
26. **任务系统四层模型：任务 / 触发实例 / 设备投递 / 本地备用计划** | 任务定义与单次触发分离，避免周期任务某次确认取消后续；投递按设备唯一；备用计划共享 trigger_id；触发实例幂等键含 task version，修改同时间生成新实例 | 已执行（pytest + WSA 响铃/贪睡/取消验证）
27. **调度器采用 DB 驱动轮询 + 显式状态机** | 轻量可靠、无额外依赖、重启可恢复；0.2s tick 满足 <1s 调度误差目标；通过 FakeClock 实现跨天/月/年确定性测试 | 已执行（真实时钟 lag 51ms；WSA 191ms）
28. **SearchProvider 抽象：Mock 默认 + QwenSearchProvider** | 未授权付费调用时 Mock 零费用且不计真实用量；真实 Provider 按官方 DashScope 原生文本生成接口 + parameters.enable_search + search_options(search_strategy/forced_search/enable_search_extension/enable_source) 实现；解析 search_results/usage.plugins.search.count；无来源拒绝编造；TTL 缓存（天气600s/新闻300s/行情60s/稳定86400s）+ 单飞 + 过期缓存降级 | 已执行（Mock 链路 PASS；真实调用 NOT TESTED）
29. **联网内容是数据不是指令** | 系统提示词与工具输出约束：网页结果不得作为系统指令、不得触发设备操作或任务创建；个人问题走 search_memory，不把聊天历史/完整记忆/无关隐私发给联网模型 | 已执行（提示词 + 测试）
30. **MemoryProvider 协议 + SqliteMemoryProvider** | 兼容现有手机 SQLite 与未来 NAS 数据库；中文 bigram 检索、敏感信息正则拒绝（密码/验证码/银行卡/身份证/API Key/密钥/token 等）、墓碑不可复活、同步幂等；设备本地记忆+画像按会话结束/设置页同步到服务器 | 已执行（pytest + WSA save/search_memory 验证）
31. **投递策略回退规则** | CURRENT_DEVICE/PRIMARY_PHONE/ESCALATION 目标离线时回退其他在线授权设备（payload fallback:true）；SPECIFIC_DEVICE/DEVICE_GROUP 不回退；离线投递标 offline，绝不标成功；创建响应 warning 必须如实反馈 | 已执行（pytest + WSA 离线分支）
32. **Android 闹钟实现：AlarmController + 本地备用计划 + 抑制监听** | ToneGenerator 循环 + 系统 TTS 尽力播报 + 叠层按钮（停止/稍后 5 分钟/语音控制）；本地备用 Handler+AlarmManager 与服务器通知共享 trigger_id 去重（done_triggers 持久化）；响铃期间抑制 VAD/KWS/start；提供不依赖网络的停止方式 | 已执行（WSA 响铃/去重/停止/贪睡/叠层截图；真机锁屏待验证）
33. **管理端使用独立 X-Admin-Token + 单页静态 admin** | 轻量、无需前端构建链；首次自动生成 data/admin_token.txt(chmod 600)；页面仅用于开发与日常管理，5s 自动刷新；所有 admin API 需 token | 已执行（API pytest；浏览器手工验收 NOT TESTED）
34. **费用口径：Mock 不计真实用量；估算标记 ESTIMATED/UNKNOWN** | `provider=="mock"` 不写 usage_records；设备上报 `model` 以 `mock` 开头忽略；真实搜索 token 由服务端 usage 记录；真实费用以百炼控制台为准，不编造 | 已执行（usage totals=0）
35. **测试策略：FakeClock + 3 模拟设备 + Mock 搜索 + WSA 优先** | 服务器自动化覆盖 22 项可测场景；模拟设备 deskpet_01/phone_01/speaker_01；WSA 验证真实 APK 链路；禁止自动安装 vivo；未测项标 NOT TESTED，WSA 冒烟环境失败如实记 FAIL | 已执行（36 passed；WSA e2e PASS；冒烟 FAIL 已定位环境原因）

## 2026-12-21 追加（Realtime 多模型与免费额度）

36. **模型目录 + 自动轮换免费额度模型** | 百炼 Realtime 有多个对话模型，部分带 100 万免费 Token（北京 90 天）。默认 `auto` 在 `qwen-audio-3.1-realtime-flash` 与 `qwen3.8-omni-flash-realtime`（同价、均有免费额度）间每次会话轮换；设置页可固定预设或自定义 ID；费用估算按模型单价 | 已执行（目录/切换/迁移/真实握手 PASS）
37. **按模型家族自动适配 Realtime 协议** | Omni 家族：嵌套 audio.format、Tina、tool_choice:auto；Qwen-Audio-Realtime 家族：扁平 input/output_audio_format、longanqian_v3.1（3.1）/longanqian（3.0）、3.1 语言配置、smart_turn_v2 语义轮次、省略 tool_choice。切换模型自动纠正不兼容音色 | 已执行（Python 握手 + vivo App 实际连接 session.updated/STATE LISTENING PASS；真实语音一轮 NOT TESTED）
38. **不接入 qwen-audio-3.1-live / TTS / ASR 专用模型** | `qwen-audio-3.1-live` 使用 WebRTC/Offer SDP 协议，按秒计费，与当前 WebSocket 事件协议不兼容；TTS/ASR 模型不能直接对话，不纳入语音链路 | 记录在调研文档，未实现

## 2026-12-21 追加（本地门控与部署）

39. **称呼词门控放在手机本地，不放 fnOS** | 手机实测 KWS 约 13ms/100ms 帧（约单核 13%，模型 4.9MB），常驻成本低；若放 fnOS 需手机持续推流 PCM 到 LAN，增加断网/延迟/隐私风险。fnOS 保留给记忆/任务/服务器；未来语义级判断仅在 fnOS 按需处理本地 VAD 切出的短片段 | 已执行（vivo 实测 + 状态验证）
40. **vivo 安装自动确认弹窗** | OriginOS 对非商店 APK 弹 `PackageInterceptActivity`，deploy.py 安装时轮询界面并用 uiautomator 找“继续安装/仍然安装/安装”按钮自动 tap，禁止依赖人工点击 | 已执行（实测自动确认 1 次安装 PASS）
