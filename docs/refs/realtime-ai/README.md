# 实时语音 AI 技术资料索引

状态：Phase 0 仅索引，Phase 2 决策前逐项调研并回填。未经用户确认不调用付费 API。

## 候选方案

| 方案 | 关键资料 | 待核实项 |
|---|---|---|
| Gemini Live API | https://ai.google.dev/edge/live-guide | 音频格式要求、打断事件、定价、Android SDK/HTTP+WS 细节、免费额度 |
| OpenAI Realtime API | https://platform.openai.com/docs/guides/realtime | WebRTC vs WebSocket 接入、音频格式、定价、工具调用 |

## 关键技术点（调研时回填结论）

- [ ] 流式音频：16kHz PCM16 单声道上行 / 24kHz 下行（以官方文档为准）
- [ ] VAD：服务端 VAD 参数（threshold、prefix/silence padding）
- [ ] 回声消除：Android AcousticEchoCanceler 对 AudioRecord 的启用方式与真机效果
- [ ] 打断：barge-in 事件 → AudioTrack pause+flush → 上下文截断
- [ ] 情绪事件：Gemini Live 的 activity/emotion 信号 vs OpenAI 的音频分析
- [ ] 会话生命周期：token 鉴权（避免把 API Key 打进 APK）、重连策略、上下文与本地记忆拼接
- [ ] 成本测算：按每分钟音频成本估算日常使用月费用

## 决策记录

（Phase 2 调研完成后写入 docs/DECISIONS.md，本文档只放资料与结论索引）
