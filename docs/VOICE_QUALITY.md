# 语音质量、音频实验配置与情绪工具接口（Phase 3.7）

代码：`voice/AudioProfile.kt`、`voice/AudioEngine.kt`、`voice/QwenOmniProvider.kt`、`core/tools/ToolExecutor.kt`、`SettingsActivity.kt`

## 1. 音频实验配置（独立可切换，不覆盖基线）

| id | 名称 | 音源 | AEC | NS | 增益上限 | VAD 阈值 | 半双工 | 说明 |
|---|---|---|---|---|---|---|---|---|
| `baseline` | 稳定基线（半双工） | VOICE_COMMUNICATION | 关 | 关 | 8x | 0.35 | 强制是 | Phase 2.1 vivo 实测跑通的配置 |
| `exp_aec` | 系统 AEC+NS 全双工 | VOICE_COMMUNICATION | 开 | 开 | 4x | 0.35 | 否（无 AEC 时自动退化） | 尝试自然打断/全双工 |
| `exp_mic` | MIC 音源 + AEC | MIC | 开 | 开 | 2x | 0.5 | 否（同上） | 裸音源，降低增益防削波 |
| `exp_low_gain` | 低增益半双工 | VOICE_COMMUNICATION | 关 | 关 | 4x | 0.4 | 是 | 检查 8x 增益是否放大底噪/误触发 |

- 设置页「音频实验配置」下拉切换，或调试命令 `audio profile <id>`；重新开始会话后生效。
- 每次开始会话日志记录：`AUDIO_IN profile=... aec=... ns=... source=... agcMax=...`、`ECHO halfDuplex=...`、`MIC_PEAK raw=... gain=... out=... profile=...`。
- 只有所有实验配置都在真机验证优于基线后才考虑修改默认值；**默认保持 baseline 不变**。

## 2. 打断（barge-in）优化

- 云端 `speech_started` 到来时：立即 `audio.interruptPlayback()`、`provider.cancelResponse()`，记录 `TURN_BARGE stop_ms`，并进入 LISTENING。
- 半双工配置下播放期间暂停上传麦克风（基线行为）；实验全双工配置下由 AEC 抑制回声。
- 连续交流窗口（FOLLOW_UP）内说话无需重新唤醒；用户结束语（拜拜/再见/晚安/不聊了/结束聊天/先这样/没事了）在回答播放结束后自动断开。
- 网络断线：指数退避重连（800/1600/3200ms，最多 3 次），重连不重发音频；401/403/未授权不重试。

## 3. 验证记录（WSA，2026-12-20）

| 项 | 结果 | 证据 |
|---|---|---|
| 配置切换与日志生效 | PASS | `audio profile exp_aec` → `audio state` 返回 profile；切回 baseline 后会话日志 `ECHO halfDuplex=true aec=false ns=false profile=baseline` |
| 唤醒→会话→连续交流→超时 | PASS | Mock 会话：`WAKE_PREBUFFER` → LISTENING/THINKING/SPEAKING/FOLLOW_UP → `FOLLOWUP_TIMEOUT` → 恢复本地监听 |
| 真实云端延迟/首包/打断/回声对比 | NOT TESTED（需 vivo 真机 + 用户主动发起付费会话） | 见 REAL_DEVICE_CHECKLIST.md |
| 工具参数校验 | PASS | `set_emotion` 合法通过/`evil` 拒绝；`look_at` 越界拒绝；`play_action` 合法通过/`fly` 拒绝；`remember/recall` 通过 |
| 云端实时模型 Function Calling | 评估完成，默认关闭（`toolsEnabled=false`） | 官方文档确认实时模型支持 tools/function calling；未做真实付费调用验证，不虚报 |

## 4. 情绪/动作工具接口（本地执行端）

- 工具白名单：`set_emotion(emotion, intensity 0..1, duration_ms 0..10000)`、`look_at(x,y ∈ [-1,1])`、`play_action(action ∈ PetPose, duration_ms 100..3000)`、`remember/recall/memory.search/memory.forget`、`device.list`。
- 参数非法直接返回结构化错误（`invalid_emotion`、`coordinate_out_of_range`、`invalid_action` 等），不写入内部状态。
- 表情工具发出 `emotion.changed` 事件；表情仍由语音状态机与本地规则驱动，不受工具开关影响。
- 云端 Function Calling 接入策略：会话 `session.update` 增加 `tools` 字段、接收 `response.function_call_arguments.done` 后执行并回传 `function_call_output` + `response.create`；由于会引入额外首包延迟且需要真实付费会话验证，默认关闭，待真机/用户确认后再启用与测延迟。
