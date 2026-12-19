# 阿里云百炼 Qwen-Omni-Realtime 协议要点（Phase 2 实现依据）

抓取时间：2026-12-19，来源为阿里云官方帮助中心（`help.aliyun.com/zh/model-studio/...`）。
本文件只记录实现需要的结论，不复制整篇文档。

## 1. 模型

| 模型 | 说明 | 默认音色 |
|---|---|---|
| `qwen3.8-omni-flash-realtime` | 最新 Flash 实时多模态（低成本线） | `Tina` |
| `qwen3.5-omni-flash-realtime` / `qwen3.5-omni-plus-realtime` | 上一代实时多模态 | `Tina` |
| `qwen3-omni-flash-realtime-2025-09-15` | 历史型号（旧域名可用） | `Cherry` |

本阶段默认：`qwen3.5-omni-flash-realtime`（可在设置里改）。

## 2. 接入地址与鉴权

- 新模型必须用业务空间专属域名：
  - 北京：`wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=<model>`
  - 新加坡：`wss://{WorkspaceId}.ap-southeast-1.maas.aliyuncs.com/api-ws/v1/realtime?model=<model>`
- 旧型号仍可用通用域名（无需 WorkspaceId）：
  - 北京：`wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=<model>`
  - 新加坡：`wss://dashscope-intl.aliyuncs.com/api-ws/v1/realtime?model=<model>`
- 鉴权：WebSocket 握手头 `Authorization: Bearer <API_KEY>`；可选 `user-agent` 标识客户端。
- 官方明确：长期 API Key 不应放进移动端 App，应放服务端；个人 Debug 版允许本地保存，正式版需临时凭证。

## 3. 音频格式

- 输入：PCM（裸流、单声道、16 bit、s16le），默认 16000 Hz；`qwen3.8-omni-flash-realtime` 多通道也只能 PCM/16k。
- 输出：PCM 单声道 16 bit；默认 24000 Hz（可选 8000/16000/24000/48000）。
- WebSocket 发送：`input_audio_buffer.append`，`audio` 字段为 Base64 编码的 PCM 片段。
- 输出音频：`response.audio.delta`，`delta` 为 Base64 PCM，边收边播。

## 4. 会话配置（session.update）

收到 `session.created` 后发 `session.update`，等到 `session.updated` 再开始送音频：

```json
{"type":"session.update","session":{
  "modalities":["text","audio"],
  "voice":"Tina",
  "instructions":"<系统提示词>",
  "audio":{
    "input":{"format":{"type":"pcm","sample_rate":16000}},
    "output":{"format":{"type":"pcm","sample_rate":24000},"voice":"Tina"}
  },
  "input_audio_transcription":{"model":"qwen3-asr-flash-realtime"},
  "turn_detection":{"type":"server_vad","threshold":0.5,"silence_duration_ms":800}
}}
```

- `turn_detection` 为 `server_vad` 时服务端自动判停、自动提交，客户端无需 `input_audio_buffer.commit`。
- `turn_detection: null` 为 Manual 模式（按下说话），本阶段不用。
- `silence_duration_ms` 取值 200~6000，默认 800，越小反应越快。
- `input_audio_transcription.model` 固定 `qwen3-asr-flash-realtime`，开启后才有用户侧文字转录。
- `session.audio.output.voice` 优先于顶层 `session.voice`。

## 5. 关键服务端事件

| 事件 | 用途 |
|---|---|
| `session.created` / `session.updated` | 连接建立 / 配置生效（此后才开始送音频） |
| `input_audio_buffer.speech_started` | 用户开口（可用于打断本地播放） |
| `input_audio_buffer.speech_stopped` / `committed` | 用户说完，服务端自动提交 |
| `conversation.item.input_audio_transcription.delta` | 用户语音实时预览（`text` + `stash`） |
| `conversation.item.input_audio_transcription.completed` | 用户这句话的最终转录 |
| `response.created` | 模型开始回答（THINKING → SPEAKING） |
| `response.audio.delta` | Base64 PCM 音频增量 |
| `response.audio.done` | 音频生成结束（被打断/取消时也会发） |
| `response.audio_transcript.delta` / `.done` | 模型回答文字增量 / 最终文本 |
| `response.done` | 整轮结束，含 usage（Token 用量） |
| `error` | 错误（含 code / message / param） |

客户端可主动发 `response.cancel` 取消进行中的回答（无回答时会返回 `error`，需容错）。

## 6. 音色（中文）

- 默认 `Tina`（Qwen3.5/3.8）、`Cherry`（Qwen3-Omni 系列）。
- 其余中文音色如 `Serena`（温柔小姐姐）等，见官网「音色列表」；设置页提供自由填写，便于换音色。

## 7. 计费与用量

- `response.done` 的 `response.usage` 返回 Token 用量；官方文档未在本页给出音频单价。
- 因此本地只统计 Token 与音频时长，预估费用在未配置单价时标记 `UNKNOWN`。

## 8. 与 OpenAI Realtime 的差异（Provider 抽象注意事项）

- 事件名基本沿用 OpenAI Realtime 风格（`response.audio.delta`、`session.update`），便于以后接 Gemini Live / OpenAI Realtime。
- 域名/鉴权与音频格式配置字段（`session.audio.*`）是百炼特有。
- 百炼额外支持 `semantic_vad`、MCP、联网搜索，本阶段不使用。

## 9. 未验证项

- `qwen3.8-omni-flash-realtime` 的业务空间域名在多 Workspace 账号下的表现未实测（无 API Key）。
- 旧型号 `qwen3-omni-flash-realtime-2025-09-15` 是否接受本文的嵌套 `audio.format` 字段未实测 → 当前实现按新型号协议发送，旧型号标记 NOT TESTED。
