# Phase 10.6 麦克风至云端音频链路审查

日期：2026-12-30。范围仅覆盖采集、预处理、上行、Realtime 轮次、播放与诊断；不涉及 BoopFace、声纹算法和长期记忆业务。

## 当前正式配置

- vivo 真机：`natural_mic + stable`，`AudioSource=MIC`，系统 AEC/NS 关闭，软件 AGC 上限 24×、目标 7000，stable 会话使用半双工。
- 输入：PCM16 / 16kHz / 单声道；输出：PCM16 / 24kHz / 单声道。
- 保留千问 Realtime 端到端对话，不依赖 PC、NAS、GPU 主机或新增付费 API。
- 离线 GPU 仅用于历史分析、回归和未来方案评估，不在正式语音链路中。

## 链路与证据边界

| 阶段 | 主要代码 | 审查结论与证据 |
|---|---|---|
| AudioRecord 与启动 | `AudioEngine.kt`、`VoiceSession.kt:3258-3275` | 非唤醒启动原先先开采集线程、后装回调和重置上行，存在首帧竞态。现先初始化回调/缓冲，再以 `bufferInitially=true` 启动。 |
| 麦克风 raw | `AudioEngine.kt:622` | raw 是 AudioRecord 输出、软件 AGC 前的 PCM，不等于硬件未经系统处理的原始声。削波统计原先按有符号 Byte 与 32700 比较，永远为 0；现按小端 PCM16 每两字节统计。 |
| 软件 AGC | `AudioEngine.kt`、`AudioProfile.kt:96-103` | 3,244 对真实同源样本中，proc 中位整体 RMS 增量 27.41dB、活跃帧中位增益 17.98dB；20 对削波增加。首帧峰值作为噪声底时，平稳轻声可能不触发增益，离线已复刻并加入实验组，未据此盲改生产参数。 |
| 唤醒交接 | `WakeWordEngine.kt:572-664`、`VoiceSession.kt` | 严格 KWS 命中帧不进入 pending；handoff 只保留 3 秒，超出会删除最早音频。这是仍保留的首句缺头风险，未声称已根治。 |
| 建连与重连缓冲 | `VoiceSession.kt:603-650` | 缓冲有界；历史 `trunc_pre/trunc_handoff` 未见非零记录。proc 在旧版本表示“尝试提交”，新版本只记录 WebSocket 本地队列接受的 PCM；拒绝帧进入 rejected，不再伪计入 sent/proc。 |
| WebSocket 发送 | `QwenOmniProvider.kt` | `sendAudio=false` 仍可能发生，当前没有可靠的云端逐字节接收确认，也没有实现完整的拒收重排队机制。历史上传完整性不能仅由 proc 长度证明。 |
| server_vad / 连续对话 | `VoiceSession.kt:1873` | 首轮 stay_quiet 的 500ms 停止原先未检查新讲话，可结束紧接着的第二轮；现增加 `!userSpeaking` 保护。历史离线筛出 185 条“未接受但 Silero/本地模型有清晰内容”候选，需人工复核，不能直接当作 185 次真实漏检。 |
| response 生命周期 | `ResponseLifecycle.kt:58-76`、`QwenOmniProvider.kt:579-585`、`VoiceSession.kt` | 重复 done 原先被丢弃；无 usage 的 pending 用 null 同时表示“无挂起”，可能让迟到转录无法收尾。现以 seq 判断挂起，并以 `metadataOnly` 只补 usage，保留工具续答在途与 create 失败重试边界。 |
| 播放与半双工 | `AudioEngine.kt:664-681` | 旧逻辑以视觉音量衰减决定 `isPlaying`，最坏在可听播放后额外阻塞上行约 2 秒。现按 AudioTrack 播放头；播放代次写入量在 flush 时清零，避免打断后永久挡住上行。 |
| 实际播放诊断 | `AudioEngine.kt:695-709`、`CaptureStore.kt:645` | assistant.wav 是云端接收 PCM；played.wav 是实际被 AudioTrack 接受的 PCM，二者不再混用。played 仍不能证明扬声器物理出声。 |
| 完整诊断导出 | `CaptureStore.kt:789`、`tools/phase7/capture_tool.py` | 仅导出已结束会话；保存实际音频相对路径和存储根，避免跨天漏拉；诊断正文只留最新一份并随会话进入保留/容量回收；PC 校验 adb 返回码、文件大小、RIFF 头和 data 长度。 |

## 本轮落地修复

1. 录音启动前初始化输入回调和上行缓冲，覆盖非唤醒及 onReady 交接。
2. 播放尾窗改用真实播放头；新增播放代次计数并处理 flush 竞态。
3. WebSocket 拒收帧不再计入 sent/proc，保留 rejected 诊断。
4. 无 usage 的 answered 挂起按 responseSeq 判断；重复 done 通过 metadataOnly 补 usage。
5. stay_quiet 自动停止保护正在开始的下一段讲话。
6. PCM16 削波统计修正。
7. Debug 显式完整诊断、实际 AudioTrack PCM、跨天路径、保留期及一键严格导出。

## 尚未根治 / 不得虚报

- 严格 KWS 命中帧、3 秒 handoff 和 3 秒建连缓冲仍可能在极端时序下丢首句；需要受控延迟和真人连续讲话验证。
- WebSocket 拒收后的完整重排队、退避和连接状态协同仍需单独设计，本轮只修正计量与证据，未声称不再丢帧。
- 历史没有可靠的逐轮人工参考文本。62个精确raw中，36个真实单轮raw/proc、15个audio_inject单轮raw/proc（不计入真实统计）、11个真实recent精确raw（无proc）；其余多轮会话不能硬配到单轮。真人 CER、语义准确率和被迫重复率仍为 NOT TESTED。
- 离线模型一致不等于正确，模型分歧不等于某个模型必错；近静音也可能产生幽灵文本。
- 当前不修改生产增益、VAD、降噪或 Realtime 模型配置：100 条 A/B 和 5 条物理 TTS 未给出一致、可靠的统一收益。
