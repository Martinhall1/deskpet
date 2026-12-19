---
name: realtime-ai-integration
description: 云端实时语音 AI 接入的技术方案与决策。设计语音聊天、流式音频、VAD、回声消除、对话打断、情绪事件、会话管理功能时使用。本阶段只做方案与调研沉淀，未经用户确认不调用付费 API。
---

# 实时语音 AI 接入

## 状态与边界

- 当前阶段：仅技术调研与方案设计，参考资料见 `docs/refs/realtime-ai/`。
- 硬性约束：未经用户确认不得调用付费 API；API Key 不入 git。

## 候选方案对比要点（调研时逐项核对）

- **Gemini Live API**（Google）：原生双向音频流、VAD 内置、支持打断、情绪/活动事件回调。
- **OpenAI Realtime API**（WebRTC 或 WebSocket）：低延迟语音对话、音频流式输入输出、会话工具调用。
- 对比维度：延迟、音频格式要求（PCM 采样率/位深）、每分钟成本、打断机制、中文支持质量、Android SDK 成熟度、断线重连。

## 关键技术点

- **流式音频**：Android 端 AudioRecord 采集 PCM → 分块（约 100ms）上行；下行 AudioTrack 播放。注意采样率与 API 要求一致（通常 16kHz 单声道输入 / 24kHz 输出）。
- **VAD**：优先用 API 服务端 VAD；本地 VAD（如 silero）作为弱网降级方案再评估。
- **回声消除**：外放时扬声器声回入麦克风造成循环。优先方案：听筒播放 / 有线耳机；软件方案用 Android AcousticEchoCanceler（AudioRecord 构建时开启）。
- **对话打断**：依赖服务端 VAD 检测用户说话 → 停止下行播放（AudioTrack pause+flush）→ 清空播放队列。
- **会话生命周期**：连接建立 → keepalive → 断线重连（指数退避）→ 上下文与本地记忆的拼接策略。
- **功耗**：长连接 + 持续采集的功耗显著高于间歇模式，接入后必须跑 android-power-optimization 技能建基线。

## 工作方式

调研产出写入 docs/refs/realtime-ai/，决策写入 docs/DECISIONS.md。不重复调研已沉淀的结论。

## Qwen-Omni-Realtime 结论（2026-12 抓取，详见 docs/refs/realtime-ai/qwen-omni-realtime.md）

- 模型：`qwen3.5-omni-flash-realtime`（默认）/ `qwen3.8-omni-flash-realtime`（需业务空间域名 `wss://{WorkspaceId}.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime`）。
- 旧模型可用 `wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=...`；鉴权 `Authorization: Bearer <KEY>`。
- 音频：输入 PCM16/16k 单声道（`input_audio_buffer.append` + Base64）；输出 PCM16/24k（`response.audio.delta`）。
- `session.update` 配置 `audio.input/output.format`、`input_audio_transcription`、`turn_detection=server_vad`。
- 打断：客户端本地清空播放队列 + `response.cancel`（无活动 response 时会回 error，要容错）。
- 实现：`app/src/main/java/com/deskpet/eyes/voice/`；供应商抽象 `RealtimeProvider` 便于后续接 Gemini Live / OpenAI Realtime。
