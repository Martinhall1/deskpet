# 百炼 Realtime 语音模型调研与适配（2026-12-21）

用途：记录 `qwen-audio-3.1-realtime-flash` 等可调用模型、免费额度、价格、协议差异，以及 DeskPet 的适配实现。
来源为阿里云百炼官方文档（2026-12-15～17 更新）；价格/免费额度以百炼控制台实际账单为准。

## 1. 可用的实时语音对话模型

| 模型 ID | 家族/协议 | 默认音色 | 价格（元/百万 Token，北京原价） | 免费额度（官方文档） | 说明 |
|---|---|---|---|---|---|
| `qwen-audio-3.1-realtime-flash` | Qwen-Audio-Realtime（WS/WebRTC/AOQ） | `longanqian_v3.1` | 文本入 1.5 / 音频入 6 / 文本出 4.5 / 音频出 12 | **100 万 Token**（华北2 北京，90 天） | 双工语音，支持 Function Calling、联网搜索、smart_turn_v2；上下文 262k；60 RPM / 100k TPM |
| `qwen-audio-3.1-realtime-plus` | Qwen-Audio-Realtime | `longanqian_v3.1` | 文本入 5 / 音频入 40 / 文本出 40 / 音频出 150 | **100 万 Token**（北京，90 天） | 效果更好，但免费额度用完后单价高 |
| `qwen-audio-3.0-realtime-flash` | Qwen-Audio-Realtime | `longanqian` | 文本入 1.5 / 音频入 6 / 文本出 4.5 / 音频出 12 | 文档未标注 | 旧版 3.0，上下文 65k |
| `qwen-audio-3.0-realtime-plus` | Qwen-Audio-Realtime | `longanqian` | 见控制台 | 文档未标注 | 旧版 Plus |
| `qwen3.8-omni-flash-realtime` | Qwen3.8-Omni Realtime（WS/WebRTC/AOQ） | `Tina` | 文本入 1.5 / 音频入 6 / 文本出 4.5 / 音频出 12 | **100 万 Token**（北京，90 天） | 全模态（音频/文本/视频），支持工具与联网搜索；60 RPM / 2M TPM |
| `qwen3.5-omni-flash-realtime` | Qwen3.5-Omni Realtime | `Tina` | 文本入 3.3 / 音频入 27 / 文本出 20 / 音频出 107 | 文档未标注 | 旧版全模态，较贵 |
| `qwen3.5-omni-plus-realtime` | Qwen3.5-Omni Realtime | `Tina` | 见控制台（更高） | 见控制台 | 旧版 Plus |

其他可调用但**不是对话模型**（未纳入语音对话）：
- 实时 TTS：`qwen-audio-3.1-tts-flash` / `qwen-audio-3.1-tts-plus` / `qwen-audio-3.0-tts-*`（仅语音合成，不能对话；文档标注免费额度如 100 万 Token / 1 万字符，视模型与地域）。
- 实时 ASR：`qwen-audio-3.1-asr-flash-message` / `qwen-audio-3.1-asr-flash-streaming` / `qwen-audio-3.0-asr-flash-streaming` / `Fun-ASR-Realtime`（仅识别）。
- `qwen-audio-3.1-live`：实时语音模型，但采用 WebRTC/Offer SDP 接入（控制 WebSocket 提交 Offer），与当前 Realtime WebSocket 事件协议不同；按秒计费（约 0.00333 元/秒），官方文档标注 36,000 秒（10 小时）免费额度（地域以控制台为准）。**当前 App 不支持该协议**，未纳入模型列表。

## 2. 两个对话家族的协议差异（已在 App 中适配）

| 项目 | Omni Realtime（qwen3.8-omni-flash-realtime 等） | Qwen-Audio-Realtime（qwen-audio-3.1-realtime-flash 等） |
|---|---|---|
| WebSocket 地址 | `wss://{workspace}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=...`（无 workspace 时可用 `wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=...`） | 同上 |
| 音频格式字段 | 嵌套 `audio.input.format{type:pcm,sample_rate}` / `audio.output.format` + `audio.output.voice` | 扁平 `input_audio_format:"pcm"` / `output_audio_format:"pcm"` + 顶层 `voice` |
| 默认音色 | `Tina` | 3.1 为 `longanqian_v3.1`，3.0 为 `longanqian` |
| 输入转写 | `input_audio_transcription:{model:"qwen3-asr-flash-realtime"}` | 3.1：`input_audio_transcription:{language:"zh"}`（可加 `output_audio:{language:"zh"}`）；3.0 不传该字段 |
| 轮次检测 | `turn_detection:{type:"server_vad",threshold,silence_duration_ms:600}` | 3.1 支持 `smart_turn_v2`（语义轮次，过滤无意义声音/旁人插话，推荐）；3.0 也支持 `smart_turn`/`smart_turn_v2`；VAD 阈值范围 [-1,1] |
| Function Calling | `tools` + `tool_choice:"auto"` | `tools` 相同格式；官方客户端事件页未列出 `tool_choice`，App 对 Audio 家族省略 `tool_choice` |
| 联网搜索 | 支持（本 App 不使用 Realtime enable_search，改由服务器工具查询） | 支持 `enable_search` 且可与 Function Calling 同时启用（本 App 仍由服务器工具查询，不额外开启） |
| 事件协议 | `session.update` / `input_audio_buffer.append` / `response.audio.delta` / `response.output_item.done(function_call)` / `response.done` 等 | 事件名与时序基本一致；App 现有事件处理无需改动即可兼容 |
| 语音打断 | 支持 | 支持 |

## 3. DeskPet 更新内容（2026-12-21）

- 新增 `VoiceModels.kt` 模型目录：集中维护模型 ID、家族、默认音色、单价、免费额度说明、是否支持 smart_turn_v2/语言配置、是否参与自动轮换。
- 默认模型改为 `auto`：**每次新会话在两个 100 万免费 Token 的低价模型间轮换**（`qwen-audio-3.1-realtime-flash` ↔ `qwen3.8-omni-flash-realtime`），避免一直消耗同一个模型的免费额度；也可在设置页固定任一模型或填自定义模型 ID。
- `QwenOmniProvider` 按模型家族自动生成对应 `session.update`（扁平/嵌套音频字段、音色、转写、smart_turn_v2、tools/tool_choice）。
- 切换模型时自动纠正不兼容音色（如旧默认 `Tina` 切到 Audio 家族会自动用 `longanqian_v3.1`；切回 Omni 自动用 `Tina`）。
- 费用估算按所选模型单价计算（Plus/旧版 Omni 不再误用 Flash 价格）。
- 设置页：模型下拉（自动轮换 / 预设 / 自定义 ID）+ 音色提示；旧版默认模型一次性迁移为 `auto`。
- 调试命令：`voice models` 查看目录/免费额度；`voice model auto` 或 `voice model <id>` 切换；`voice state` 显示 `model` 与 `configured_model`。

## 4. 验证结果（如实记录）

- 官方协议核对：WebSocket 接入、客户端事件、服务端事件、模型页与价格页（2026-12-21）。
- Python 最小握手（本机 Key，不发音频）：`qwen-audio-3.1-realtime-flash` → `session.updated`，`voice=longanqian_v3.1`，`turn_detection=smart_turn_v2`，带 `tools` 无报错。
- vivo 真机 App 实际连接：`SESSION_UPDATE model=qwen-audio-3.1-realtime-flash family=AUDIO_REALTIME voice=longanqian_v3.1 turn=smart_turn_v2 tools=false` → `WS_OPEN` → `STATE LISTENING`（`session.updated` 已生效），无 `SERVER_ERROR`；随后正常 `voice stop`。`voice model auto` 已恢复，当前 `configured_model=auto`。
- WSA：`voice models` / `voice model auto` 正常；`voice mock` 回归通过（turns=2，日志事件链完整）。
- **NOT TESTED**：真实说话一轮的端到端音质/延迟/工具调用（只做了握手，未发送音频）；`qwen-audio-3.1-realtime-flash` 的 smart_turn_v2 实际打断体验；各模型剩余免费额度（需登录百炼控制台查看）；`qwen-audio-3.1-live`（协议不支持）。

## 5. 官方来源

- Realtime API 概述：https://help.aliyun.com/zh/model-studio/realtime-api-overview
- qwen-audio-3.1-realtime-flash 模型页：https://help.aliyun.com/zh/model-studio/qwen-audio-3-1-realtime-flash
- Qwen-Audio-Realtime 用户指南：https://help.aliyun.com/zh/model-studio/qwen-audio-realtime-user-guides
- Qwen-Audio-Realtime WebSocket 接入：https://help.aliyun.com/zh/model-studio/audio-realtime-websocket-access
- Qwen-Audio-Realtime 客户端事件：https://help.aliyun.com/zh/model-studio/fun-audiochat-client-events
- Qwen-Audio-Realtime 服务端事件：https://help.aliyun.com/zh/model-studio/qwen-audio-realtime-server-events
- qwen3.8-omni-flash-realtime 模型页：https://help.aliyun.com/zh/model-studio/qwen3-8-omni-flash-realtime
- qwen3.5-omni-flash-realtime 模型页：https://help.aliyun.com/zh/model-studio/qwen3-5-omni-flash-realtime
- qwen-audio-3.0-realtime-flash 模型页：https://help.aliyun.com/zh/model-studio/qwen-audio-3-0-realtime-flash
- 模型调用价格（含免费额度）：https://help.aliyun.com/zh/model-studio/model-pricing
- 百炼控制台模型价格（Qwen-Audio-Realtime 免费额度仅北京）：https://docs.bailian.console.aliyun.com/zh/model-studio/model-pricing
