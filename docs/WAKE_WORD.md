# 本地离线语音唤醒（Phase 3.1）

代码：`platform/wakeword/WakeWordEngine.kt`、`voice/VoiceSession.kt`、资源 `assets/kws/`、原生库 `jniLibs/{arm64-v8a,x86_64}`、`libs/sherpa-onnx-classes.jar`

## 1. 方案

- 引擎：sherpa-onnx v2.0.4 KeywordSpotter（JNI），完全本地推理，无需网络、无费用。
- 模型：`sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01` int8（encoder/decoder/joiner + tokens）。
- 默认唤醒词：`朵朵朵朵`（`d uǒ d uǒ d uǒ d uǒ`）、`你好朵朵`（`n ǐ h ǎo d uǒ d uǒ`），定义于 `assets/kws/keywords.txt` 与 `WakeWordEngine.DEFAULT_KEYWORDS_PINYIN`。
- DESKTOP 称呼词门控：`朵朵`（`d uǒ d uǒ`）、`朵朵朵朵`、`你好朵朵`，定义于 `WakeWordEngine.DESKTOP_KEYWORDS_PINYIN`；只有命中称呼才建立云端会话。
- 采集：16kHz 单声道 PCM16，100ms 一帧，`VOICE_COMMUNICATION` 音源 + 与聊天一致的软件增益（上限 8x，适配远场小音量）。
- 阈值/得分：默认 `keywordsThreshold=0.25`、`keywordsScore=1.5`，可在设置页调整。

## 2. 与云端会话的衔接

1. 待机：仅本地唤醒引擎运行，不连接云端，不缓存唤醒前音频。
2. 命中唤醒词：进入 `WAKE_DETECTED`，引擎进入 handoff 模式，**只缓存唤醒之后**的 PCM（上限 3 秒）。
3. 云端会话就绪（`onReady`）：先停本地唤醒引擎（释放麦克风），取出缓存 PCM 按 20ms 分片补发，再开启正常上传 → 避免「唤醒后立刻说话」首句被截断。
4. 回答结束进入 `FOLLOW_UP`（默认 30s）连续交流窗口，期间无需重复唤醒；窗口内说话或打断直接继续。
5. 连续交流超时 / 60s 无有效交互 / 用户结束 / 网络失败 / 离开前台 → 断开云端，回到本地唤醒监听。

## 3. 生命周期与降级

- 回到前台且开启唤醒、未进隐私模式、有麦克风权限 → 启动监听；离开前台/隐私模式 → 立即停止。
- 麦克风权限缺失、模型加载失败、采集失败 → 记录 `WAKE_ERROR`，状态回到 IDLE，触摸启动仍可用（不阻塞聊天）。
- 引擎异常退出：不影响主界面与手动对话；重启 APP 或切换设置后恢复。
- 连续重复唤醒：1.5s 冷却；会话期间唤醒引擎停止，不会用自己的声音唤醒自己。

## 4. 验证记录（WSA，2026-12-20）

| 项 | 结果 | 证据 |
|---|---|---|
| 模型加载 + JNI | PASS | `WAKE_MODEL_LOADED`、`WAKE_READY`（WSA x86_64） |
| 模型推理（sherpa 官方测试 wav） | PASS | `KWS_FILE 3.wav keyword=法国`、`4.wav keyword=女儿`、`6.wav keyword=见面会` |
| 「小七小七」「你好小七」推理 | PASS | Windows 中文 TTS 合成 16k 单声道 WAV 喂同一模型，分别命中 `小七小七`、`你好小七` |
| 唤醒→会话→缓存衔接→连续交流→超时→恢复监听 | PASS | `voice wake mock`：`WAKE_HANDOFF` → `WAKE_PREBUFFER bytes=44800 ms=1400` → `FOLLOW_UP` → `FOLLOWUP_TIMEOUT` → `WAKE_LISTENING` |
| 真实麦克风真人说唤醒词 | NOT TESTED（WSA 无真实远场拾音；需 vivo 真机验收） | 见 REAL_DEVICE_CHECKLIST.md |

## 5. 自定义唤醒词

- 支持在 `WakeWordEngine.keywordsPinyin` 替换拼音关键词（格式：声母/韵母空格分隔，多词用 `/` 分隔，`@` 后为显示文本）。
- 当前设置页提供开关、阈值、得分；自定义中文词转拼音尚未提供图形化配置，可通过代码/后续配置项扩展。
