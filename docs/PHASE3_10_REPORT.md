# Phase 3.10 报告：真机问题修复、参数标定及长期稳定性优化

- 日期：2026-12-20
- 设备：vivo V2232A（Android 14 / targetSdk 34，设备序列号已脱敏）；WSA 作为辅助（本轮部分时段离线）
- 版本：**v1.1（versionCode 2）**，Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
- 原则：未测项明确标注 `NOT TESTED` / `UNKNOWN`；自动化测试全部零付费（唤醒测试模式 / Mock 会话 / 本地声学探针，不连接云端模型）；真人测试集中为一份清单（`docs/PHASE3_10_HUMAN_CHECKLIST.md`）。
- 本阶段未引入 WebRTC APM 等新依赖；保留原有数据库与密钥。

---

## 1. 已知 Bug 修复情况

| 问题 | 根因 | 修复 | 真机验证 |
|---|---|---|---|
| `wake test stop` 返回空统计 | 停止测试后会重启正常监听，`WakeWordEngine.start()` 清空统计；`stop` 前未冻结快照 | ①`WakeWordEngine.stop()` 先冻结 `frozenStats` 再置 `running=false`，`start()` 才清空；②`VoiceSession.stopWakeTest()/onBackground()` 在停止后读取冻结快照并缓存，`wakeTestStatsJson()` 在非测试态返回快照；③自动停止路径同样保存 | **PASS**：v1.1 真机 `wake --selftest`：`duration=2.8s frames=27 expected=2`，stop 后返回完整统计且恢复 `LOCAL_LISTENING`；报告 `artifacts/phase3_10/wake_20261220_200611.json` |
| 摄像头锁屏恢复后未重新绑定 | 旧实现以 `running` 布尔判断，锁屏/异常关闭后仍为 true 导致 `start()` 直接返回；未监听真实 CameraState，无错误重试 | `PresenceController` 重写为真实状态机：①监听 `CameraInfo.cameraState`（OPEN/CLOSED + 错误码，区分 camera_in_use / disabled / fatal 等）；②`MainActivity.onResume` 先 `onForeground()` 强制释放并重建绑定；③`onPause→onBackground()` 只解绑释放，保留开关；④注册 `SCREEN_ON/OFF/USER_PRESENT` 广播处理锁屏/解锁；⑤2s 看门狗校验权限/绑定状态；⑥异常关闭/被占用/绑定失败走**有限 5 次指数退避**（0.5s→8s）重试，成功后重置，休眠/回到前台/解锁重置重试计数；⑦运行中权限被回收→`no_permission`，重新授予后自动恢复 | **PASS**：`recovery` 报告 `artifacts/phase3_10/recovery_20261220_185458.json`：后台恢复（rebind 16、processed 增加）、锁屏解锁（rebind 17、processed 增加）、系统相机占用后返回（rebind 19、状态 running/OPEN、持续采集）均通过 |
| near 靠近阈值失效 | 确认 `size = max(faceBox.width, faceBox.height) / frameWidth`（画面未旋转宽度，640×480 时即人脸框长边/640，**不是面积比例也不是短边比例**）。30cm 实测约 0.18，旧阈值 0.45 / 0.25~0.3 均高于 0.18，因此 30cm 永远无法触发 | 阈值改为可配置（`VoiceStore` 持久化）+ 迟到带迟滞：默认 `nearEnter=0.15 / nearExit=0.12 / confirmFrames=3`（30cm≈0.18 进入，50cm≈0.11 不进入）；EMA 时间归一化滤波 + 连续帧确认；远距离（size<0.055）弱化注视幅度；近距触发 `STARTLE`（轻微后缩）+ `CURIOUS` 情绪 | **PASS**：逻辑自检 `artifacts/phase3_10/logic_20261220_183605.json`：size=0.18 连续帧→present+near；0.13 迟滞带保持 near；0.10 连续帧退出；单帧 0.50 尖峰不误触发；moving 检测生效；无脸离开事件正确。真实 6 距离阈值待真人批次标定（工具已就绪） |
| 有人时摄像头检测频率过高（旧实现约 30~38fps 持续推理） | `analyze()` 每帧都送 ML Kit，无动态降频 | 新增 `CameraFpsPolicy` + 帧门控：快速移动 11fps / 语音聊天 8fps / 在场近期动作 7fps / 静止 3fps / 无人待机 1fps / 长时间无人（≥60s）0.4fps / 休眠热限再降；只跳过 ML Kit 推理，硬件采集帧率单独统计；视线动画与相机解耦（`GazeController` 90ms 目标平滑 + 时间步长弹簧，低帧率下仍连续跟随） | **PASS**：v1.1 真机 `camera diag`：分辨率 640×480，硬件到达 ~31fps，无人待机目标 1fps、实际处理/推理 ~0.95fps；长时间无人目标 0.4fps、实际 ~0.38fps；`camera fps_policy` 纯函数验证 11/8/7/3/1/0.4 与低功耗档全部正确 |
| 摄像头/音频/唤醒/休眠资源冲突检查 | - | 审计结论：①唤醒 KWS 与云端会话麦克风互斥交接（handoff），3 轮 Mock 会话 `AUDIO_IN`/`AUDIO_RELEASED` 各 3 次、fd 212→216、KWS 读帧恢复；②休眠时停云端会话、保留唤醒 KWS、摄像头降为 0.4~1fps（硬件流仍运行以支持「有人靠近唤醒」，为有意保留的功能与功耗权衡，见第 6 节）；③低功耗/热限只压低 ML Kit 频率不影响语音；④未发现 AudioRecord 竞争、AudioTrack 泄漏或状态死锁 | **PASS**（恢复测试 + 30 分钟稳定性见第 7 节） |
| 停止使用 uiautomator 自动点击 vivo 安装确认弹窗 | - | 本项目工具/脚本中无任何 uiautomator 自动点击逻辑；本轮所有 vivo 覆盖安装均由用户在手机手动确认，脚本仅 `adb install -r` 等待结果 | **PASS**（本轮 3 次安装均由人工确认完成，最终 v1.1 安装成功） |

### 附加修复（本阶段发现）
- **Qwen Function Calling 工具重复/循环调用防护**：同一 `call_id` 可能同时触发 `function_call_arguments.done` 与 `output_item.done` → 新增 `handledCallIds` 去重；移除重复的 `response.created` 分支；工具配额改为「新一轮用户说话（`speech_started`）或距上次调用 >15s」才重置，单轮最多 2 次，避免 `response.create` 触发自循环与多余费用；记录 `TOOL_CALL exec_ms` 与 `TOOL_OUTPUT total_ms`。
- **记忆上下文注入防编造规则**：`ContextBuilder` 参考数据区新增「没有提到的事实就说不记得/不知道，不要编造」。
- **Debug 接口增强**：`wake test start [expected] [distance] [env]`、`wake test mark`、`presence thresholds`、`camera calib start/stop`、`audio duplex start/result`、`mem ctx`、`camera fps_policy`、`presence feed`。

---

## 2. 真机参数测试结果

### 2.1 摄像头（vivo 真机）
- 输入分辨率：**640×480**（`ImageAnalysis` 目标分辨率）；硬件采集到达帧率 **20~31fps**（随画面/场景波动）；空闲无人时 ML Kit 推理 **~0.4~1.0fps**，实测处理/推理耗时约 **15~32ms/次**（旧数据）。
- 动态帧率策略实测（`artifacts/phase3_10/camera_*.json`）：无人待机 1fps（人离开 <60s 内）与 0.4fps（>60s）已实测；在场/移动/聊天档位通过 `camera fps_policy` 映射验证（真人标定时可进一步实测）。
- `size` 定义：`max(face_w, face_h) / frame_width`（人脸框长边占画面未旋转宽度比例）。
- 现有真机数据：30cm 约 **0.18**（Phase 3.9 轨迹与日志 `PRESENCE_NEAR size=0.180` 一致）；15cm/50cm/1m/2m/3m 待集中标定（`calib` 工具就绪，v1.1 已实测采样链路：5.6s 5 帧、检测成功率统计正常，无人时 0 检出）。
- 近距阈值默认：`nearEnter=0.15 / nearExit=0.12 / confirmFrames=3`（未完成 6 距离标定前按 30cm≈0.18 与 50cm 估计值给出；标定后脚本自动按 30cm P5 与 50cm P95 计算并写入）。

### 2.2 唤醒集中统计（v1.1 自动自检 + Phase 3.9 已有真人数据）
- KWS 推理耗时（100ms 帧循环，1 线程）：**avg 10.4~11.5ms，p95 40~43ms，max 42~47ms**（vivo 真机，`wake --selftest` / recovery）。
- 延迟口径修正：旧口径可被句中短暂停顿/高能量帧重置起点，出现 29ms 这类不可信值；新口径为「**连续静音 ≥800ms 后的第一帧峰值 ≥900 作为声学起点 → 模型命中**」，并单列界面响应耗时（命中回调投递主线程），`<50ms` 或 `>5000ms` 记为未知不参与分位数；日志打印 `latency_ms=onset→hit`。
- 分数分布：sherpa-onnx `KeywordSpotterResult` 仅暴露 keyword/tokens/timestamps，**不暴露路径分数 → `score_distribution: UNKNOWN`**（不伪造）；现有阈值仍保留 0.25 / score 1.5。
- 批量统计能力：`wake test start <expected> <distance> <env>` + `wake test mark` 支持命中/漏唤醒/误唤醒/延迟分布/麦克风电平直方图/增益/削波/KWS 耗时/按距离与环境分段；真人批量数据待批次二采集（当前 Phase 3.9 真机：125.6s 命中 13 次，延迟 avg 330ms / p50 332ms / max 538ms，raw_peak_max 13507，削波 0%）。

### 2.3 全双工本地声学对照（真实中文语音 `ask1.wav/ask2.wav`，零云端调用）
数据：`artifacts/phase3_10/audio_duplex_184823.json`（4 配置 × 3 音量 + AEC 隔离 12 组 + 双讲 4 组，共 28 组；同一外放媒体路由/软件增益 1x，系统媒体音量固定 12 档，播放增益 0.4/0.7/1.0）。

| 配置 | 音源 | 播放期回采回声(avg / 人声频段) | 相对底噪 | 播放期静音帧占比 | VAD 代理误触发比例 |
|---|---|---|---|---|---|
| baseline (AEC/NS off) | VOICE_COMMUNICATION(7) | -92.8~-99.2 dB / -95.5~-100.6 dB | -10.9~+4.6 dB | 0.78~0.97 | 0.02~0.20 |
| exp_duplex_vc (AEC/NS off) | VOICE_COMMUNICATION(7) | -92.1~-94.2 dB / -96.0~-100.3 dB | -8.8~+0.5 dB | 0.66~0.81 | 0.12~0.20 |
| exp_aec (AEC+NS on) | VOICE_COMMUNICATION(7) | -95.8~-98.3 dB / -98.6~-100.1 dB | -6.6~-0.2 dB | 0.82~0.94 | 0.05~0.09 |
| exp_mic (AEC+NS on) | MIC(1) | **-45.8~-47.8 dB / -49.9~-51.9 dB** | **+24.8~+26.6 dB** | **0.0** | **0.62~0.73** |

- **关键发现**：vivo 对 `VOICE_COMMUNICATION` 音源在媒体外放期间回采接近数字静音（silence_ratio 0.66~0.98，底噪也被压到 -84~-97dB），回声与双讲能量均无法测到；`MIC` 音源能真实回采到 -46dB 外放回声。
- **AEC 单独对比（同 MIC 音源/NS 关闭/同音量）**：人声频段回声 off→on：v0.4 `-51.5→-50.1dB`、v0.7 `-50.0→-50.4dB`、v1.0 `-50.5→-49.9dB`，**系统 AcousticEchoCanceler 在本机几乎无实际抑制效果（±1.5dB 内，部分音量反而更高）**；VAD 代理误触发 0.62~0.72 不降反升。VC 音源隔离对比同样全部接近数字静音（0.78~0.98）。
- **双讲（混合语音）**：exp_mic 独白 -45.6dB → 双讲 -36.9dB（**+8.7dB，用户声段能量未被抑制**）；三个 VC 配置静音占比 0.73~0.81，双讲段无能量增量（但注意：本地双讲是用外放播放“用户语音”，与回声同路径，系统将其作为回声抑制属于合理行为；真实近场人声能否穿过 VC 音源的强抑制必须在真人会话中确认）。
- **结论**：不要仅凭 600Hz 测试音判断；真实语音下本机 MIC 音源系统 AEC 基本无效、VC 音源在回放时几乎静音（可天然防自问自答，但可能同时导致无法打断）。因此**默认建议保持稳定半双工 baseline**；全双工优先实测 `exp_duplex_vc`，若真人确认无法打断则改测 `exp_mic` 并关注回声误触发；本轮不引入 WebRTC APM 依赖，`baseline` 可随时回退。

### 2.4 长期记忆本地流水线（自动，零费用）
`artifacts/phase3_10/memory_20261220_183418.json`（v1.1 复测同结果）：
①Mock 会话 user message 保存 PASS；②规则提取 `created` PASS；③DB 存储 PASS；④检索命中 PASS；⑤上下文注入（含 `长期记忆`/防指令注入/禁止编造规则，token 命中）PASS；⑥APP 强制重启后 DB 检索仍命中 PASS；⑦「刚才说错了」信息纠正删除上一条 PASS；⑧主动 `forget` + 墓碑阻止复活（`blocked_tombstone`）PASS；⑨禁止记忆模式 `memory_disabled` PASS；⑩测试标记清理后不污染真实记忆（before=0 after=0）PASS。
真人项（跨会话正确回答、真实纠正、主动遗忘、不存在信息拒绝编造）→ `NOT TESTED`，见清单批次三 B。

### 2.5 Function Calling 本地验证
- 开关与回退：设置页「Function Calling 实验开关」+ Debug `voice tools on|off`（下一次会话生效）；默认关闭。本地开关切换经 `voice state` 验证 `tools_enabled` 生效。
- 工具执行：`tool set_emotion {"emotion":"happy","intensity":0.7,"duration_ms":1200}` → `ok=true`；`tool play_action {"action":"hop","duration_ms":600}` → `ok=true action=HOP`；非法情绪 → `invalid_emotion` 拒绝。
- 重复调用修复：`call_id` 去重 + 单轮配额（见第 1 节附加修复）；打断后表情恢复依赖 `setVoiceState(LISTENING)→NEUTRAL` 原有逻辑。
- 真实模型语义正确性、首包延迟变化、是否重复回答/增加费用 → `NOT TESTED`（清单批次三 C）。

---

## 3. 推荐音频配置

- **日常默认：`baseline`（稳定半双工）**——Phase 2.1 已验证稳定，且在本地声学测试中未发现额外依赖问题。
- **全双工候选 1：`exp_duplex_vc`**（VOICE_COMMUNICATION 裸音源、不额外开 AEC/NS、不强制半双工）——最接近稳定配置；回声被系统压到近静音，但需真人确认说话时能否打断（若播放期间完全拾不到人声将无法打断）。
- **全双工候选 2：`exp_mic`**（MIC 音源 + AEC/NS）——能拾到人声与双讲（+8.7dB），但实测外放回声 -46dB（底噪 +25dB）且系统 AEC 仅 ±1.5dB，VAD 代理误触发 62%~73%，容易自问自答/回声触发；仅在真人确认回声误触发可控时考虑。
- **暂不推荐**：额外引入 WebRTC APM（本轮未做，硬件方案证据不足；保持稳定半双工可随时回退）。
- 建议会话参数保持不变：服务端 VAD 0.35、静音 600ms、`followUpSec=30`、增益上限 8x（baseline）。

## 4. 推荐唤醒参数

- 保持现有默认：**阈值 0.25，得分 1.5，双唤醒词「小七小七 / 你好小七」**（Phase 3.9 真人 125.6s 命中 13 次、平均延迟 330ms、削波 0%，暂不需要调整）。
- 延迟统计统一采用新口径：声学起点（800ms 静音间隔后峰值≥900）→ 模型命中；UI 响应单列；`<50ms/>5000ms` 记为未知。
- 唤醒分数分布：受模型 API 限制标记 `UNKNOWN`；如后续确需分数，需要替换/改造 KWS 模型接口后再评估。
- 批量测试（安静 30cm/1m/2m/3m + 键盘/音乐/电视/聊天背景 1m）完成后，如某距离漏唤醒明显，优先用该批次数据统一调整阈值/得分（当前不预调）。

## 5. 推荐摄像头参数

- `size` 定义固定为 `max(face_w, face_h) / frame_width`，640×480 输入。
- 默认阈值：`near_enter=0.15`，`near_exit=0.12`，`confirm_frames=3`，`far_threshold=0.055`，滤波 alpha≈0.3（时间归一化），运动判定速度阈值 0.22/s。
- 标定后以 30cm P5 与 50cm P95 自动计算：`enter=(P5_30+P95_50)/2`、`exit=max(0.8*enter, P95_50*1.02)`；若两距离分布重叠则脚本会提示并保留合理保守值。
- 动态帧率：移动 11fps / 聊天 8fps / 在场近期动作 7fps / 静止 3fps / 无人 1fps / 长时无人 0.4fps；休眠/热限 ≤1fps（无语音时）。仅降低推理频率，硬件流仍约 20~30fps。
- 重试：最多 5 次指数退避（0.5/1/2/4/8s），成功或回到前台/解锁/屏幕亮起时重置。

## 6. 真实功耗与温升

> 数据采集中，完成后回填（场景 A–H，vivo 真机，屏幕固定亮度 64、常亮、关闭诊断叠层与录屏、零付费；`power_probe.py`）。无法准确测量项（电池瞬时电流、按应用网络流量）标记 UNKNOWN。

执行：`tools/power_probe.py --target vivo --scenario <A~G> --duration 60 --interval 5`（每场景 60s、5s 采样；自动关闭摄像头诊断叠层与录屏；屏幕亮度固定 64 并常亮；应用保持前台，A 场景为应用无运行/无动画的整机基线；全程零付费，未启动云端会话）。证据：`artifacts/phase3_10/power_*.json`、`power_*.log`。

| 场景 | 整机 CPU avg/max | PSS avg（start→end） | 电池温度 avg/max | 电压 avg | 渲染 fps | 摄像头 到达/检测 fps | KWS 推理 avg / 帧率 | 整机流量 KB/min |
|---|---|---|---|---|---|---|---|---|
| A 待机基线（前台无业务） | 8.1% / 15.3% | 无（应用未驻留，UNKNOWN） | 23.2 / 23.3°C | 4328.1 mV | - | - | - | 181 |
| B APP 纯黑停帧 | 7.8% / 13.1% | 143.5 MB（143.9→142.9） | 23.0 / 23.1°C | 4325.4 mV | 0 | 0 / 0 | 0 / 0 | 205 |
| C 仅面部动画 | 15.1% / 18.8% | 224.1 MB（204.0→312.3） | 22.7 / 22.7°C | 4328.0 mV | 23.45 | 0 / 0 | 0 / 0 | 282 |
| D 仅语音唤醒 | 19.0% / 23.8% | 268.6 MB（314.2→331.3） | 22.4 / 22.5°C | 4329.3 mV | 27.3 | 0 / 0 | 21.17ms / 10.01fps | 214 |
| E 仅摄像头检测 | 45.3% / 48.8% | 344.3 MB（322.4→351.2） | 22.3 / 22.3°C | 4322.0 mV | 26.3 | 21.0 / 0.40 | - | 304 |
| F 唤醒 + 摄像头 | 45.9% / 48.2% | 314.8 MB（305.6→349.3） | 22.3 / 22.3°C | 4327.3 mV | 23.6 | 20.4 / 0.39 | 11.60ms / 9.97fps | 356 |
| G 完整日常陪伴（动画+唤醒+摄像头+自动休眠策略） | 47.2% / 49.3% | 289.3 MB（362.9→226.7，末尾进入休眠/黑屏后下降） | 22.4 / 22.4°C | 4326.3 mV | 26.8 | 20.4 / 0.39 | 11.86ms / 10.05fps | 336 |
| H 实时聊天 | **NOT TESTED**（需真人发起，零付费限制下自动场景不启动云端；命令见清单） | | | | | | | |

**关键结论与限制（如实说明）**
1. **算法降频 ≠ 摄像头功耗下降**：E 场景 ML Kit 推理已降到 0.4fps，但 CameraX 硬件流仍以 ~21fps 到达并在回调中拷贝/关闭，整机 CPU 45.3% 比仅动画 C（15.1%）高出约 30 个百分点；F 加唤醒仅 +0.6%，G 约 47.2%。说明当前摄像头主要开销在**传感器采集/CameraX 管线**，不是 ML Kit 推理；要真正省电需在后续阶段降低硬件采集帧率或长时无人时解绑相机（本轮未改硬件步进，避免破坏接近唤醒与新增风险）。
2. **唤醒开销**：D 相比 C 增加约 4 个百分点 CPU（KWS ~10 帧/秒、单次推理 10~21ms，不同场景波动）；与摄像头相比属较小项。
3. **无法准确测量项（标记 UNKNOWN）**：
   - 电池瞬时电流：vivo 拒绝 `/sys/class/power_supply/battery/current_now`（Permission denied），`dumpsys battery` 无 current 字段 → `battery_current_ma=UNKNOWN`；
   - 按应用 CPU：`dumpsys cpuinfo` 在本机未列出 com.deskpet.eyes 行（仅整机 CPU 可用）→ `app_cpu_pct=UNKNOWN`；
   - 按应用网络流量：仅 `/proc/net/dev` 整机口径（并已过滤网卡计数回绕跳变）→ `app_network_bytes=UNKNOWN`；
   - WakeLock 明细：vivo `dumpsys power` 未匹配到 WakeLock 行，**不能视为 0** → 标 `UNKNOWN`；
   - 屏幕关闭纯待机（A 场景的屏幕关闭版）未测：自动化需保持屏幕常亮以保证可控制；A 为「屏幕亮、应用无业务」同条件基线；真实息屏待机功耗需用户拔线观察（列入清单批次三 E）。
4. **电量/温度条件**：测试期间设备经 USB 连接主机，电量 100%、状态 FULL/充电（plugged=2），电压 4322~4329mV；电池温度全程 22.3~23.3°C（环境温度较低、未发生放电负载温升），因此 60s 场景的温度差无统计意义；长时 30 分钟温度曲线见第 7 节。真实放电电流与温升需拔掉 USB 观察（无法远程自动完成）。
5. 流量为整机所有网卡合计（含系统/其他应用），反映量级而非应用自身；G 场景网络略高来自系统/WiFi 与调试通道采样，未连接云端模型。

## 7. 长时间稳定性报告

> 30 分钟稳定性采集中，完成后回填（零付费：摄像头 + 唤醒测试模式 + 每 3 分钟 Mock 会话资源循环）。

执行：`python tools/phase3_10_tests.py --target vivo stability --minutes 30 --cycle 180`（vivo 真机实测 1800s，共 53 次采样，每 30s 一次；场景＝面部动画全程 + 摄像头常开 + 唤醒测试模式持续监听 + 每 3 分钟一次「停唤醒→voice mock 5s→voice stop→恢复唤醒测试」音频资源循环，共 8 轮；全程零付费，仅本地 Mock 会话与本地 KWS；屏幕固定亮度 64 并常亮；测试前后恢复设置与开关）。证据：`artifacts/phase3_10/stability_30.0min_205237.json`、`stability_20261220_205237.json`。

| 检查项 | 结果 | 实测数据 |
|---|---|---|
| 进程存活 | **PASS** | 1800s 内 53/53 次采样进程存活，无重启 |
| 崩溃 / ANR | **PASS** | logcat 无 `FATAL EXCEPTION`、无 `ANR in com.deskpet.eyes` |
| 内存增长 | **PASS** | 测试前 390283 KB → 结束 360679 KB（**-29604 KB / -28.9 MB**，无增长）；采样范围 296182~517657 KB，呈锯齿波动（GC/临时分配），无单调上升趋势 |
| 文件描述符 | **PASS** | 210 → 213（+3，范围内 207~216，无持续增长） |
| 摄像头冻结 | **PASS** | `camera_open=True` 全程；processed 99 → 797 单调增长（~0.39fps 长时无人档）；重试 0 次；无异常重绑 |
| 唤醒失效 | **PASS** | `wake.running=True` 全程；frames 376 → 1461 增长；每轮 Mock 循环后自动恢复监听并继续累计；KWS 推理 avg 12.47ms（11.96~12.93ms）稳定 |
| 音频资源泄漏 | **PASS（脚本 WARN 为日志轮转测量假象）** | 脚本结束时统计 `AUDIO_IN/RELEASED=0` 并报 WARN；原因是 30 分钟 logcat 缓冲区已轮转掉早先 8 轮 Mock 会话日志。测试结束后立即补做 1 轮 `voice mock → voice stop` 验证：`AUDIO_IN=1 / AUDIO_RELEASED=1`，唤醒监听与摄像头恢复正常；结合每轮后唤醒/摄像头持续运行，无资源泄漏迹象 |
| 温度 | 记录 | 电池温度 22.3°C → 23.8°C（30 分钟 +1.5°C；仍为 USB 满电状态，环境较凉，温升很小） |
| 异常退出/其他 | **PASS** | 测试后设备自动恢复：`power toggle on`、`presence on`、`wake on`、`audio profile baseline`、`tools off`、`power config 30 60`、屏幕设置还原 |

**说明**：测试期间设备保持 USB 连接（100% 满电），无法测得真实放电电流，因此本测试证明的是「长时间运行不崩溃/不泄漏/传感器与唤醒不冻结」，放电续航与发热仍需用户拔线体验（已列入真人清单批次三 E）。

## 8. 仍需你操作的集中测试清单

见 [`docs/PHASE3_10_HUMAN_CHECKLIST.md`](PHASE3_10_HUMAN_CHECKLIST.md)。共 3 个连续批次：
1. 摄像头 6 距离标定（`python tools/phase3_10_tests.py --target vivo calib --seconds 10 --apply`，约 2 分钟）；
2. 唤醒能力集中批次（安静 30cm/1m/2m/3m + 键盘/音乐/电视/聊天背景 1m，约 4–6 分钟）；
3. 真实云端连续对话（全双工打断对比 → 10 项长期记忆 → Function Calling 开关对照 → H 场景聊天功耗 → 充电/耳机切换观察，约 8–10 分钟）。

## 9. 最新 APK 和 Git 版本

- **APK**：`app/build/outputs/apk/debug/app-debug.apk`（Debug，versionCode **2** / versionName **1.1**，含 arm64 原生库；已通过 `tools/deploy.py --target vivo` 覆盖安装到 vivo 并保留原数据库/密钥；安装确认由用户手动完成）。
- **Git**：本地提交 `feat(phase3.10): ...`（见 `git log -1`），并打本地标签 **`v1.1`**；未执行远程 push（如无要求保持本地）。
- 构建命令：`python tools/build.py --offline`；部署：`python tools/deploy.py --target vivo`（需手动确认系统安装弹窗）。
- 回退：音频配置切回 `baseline` 即可恢复稳定半双工；Function Calling 设置页关闭即可；摄像头/唤醒开关与阈值均在设置页可调。
