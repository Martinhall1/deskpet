# Phase 3.9 vivo 真机验收报告

日期：2026-12-20　设备：vivo `10AD141NKB0011G`（Android 16 / SDK 36，arm64-v8a）
基线提交：`0804ebd`、`4d3fa5b`（Phase 3 历史基线，未修改）
付费 API：本轮 **未自动调用**（全部 Mock / 本地推理 / 本地工具 / 声学回环）。

状态定义：`PASS` 真机实测通过｜`MOCK PASS` 仅 Mock/本地逻辑通过｜`FAIL` 实测失败｜`BLOCKED` 环境不可测｜`NOT TESTED` 未执行（需真人或付费会话）

## 1. 部署与启动检查（真机实测）

| 项 | 状态 | 证据 |
|---|---|---|
| APK 覆盖升级（保留数据） | PASS | `lastUpdateTime=2026-12-20 16:41`，`firstInstallTime` 未变；未卸载、未清数据 |
| 数据库 v2 无损迁移 | PASS | 日志 `DB_UPGRADE old=1 new=2`、`DB_MIGRATED v2 backup=true backup_bytes=36864` |
| 旧聊天记录保留 | PASS | `db` 返回历史会话（id=33，累计 13 场 68 轮 messages=3 等），`usage` 汇总 sessions=13 turns=68 |
| 已有 API Key 可用 | PASS（配置） | `voice cfg`：`key_source=secure_store`、`key_len=116`、model=`qwen3.8-omni-flash-realtime`、region=beijing；真实连通需真人发起付费会话 |
| B3 面部显示 | PASS | 截图 `artifacts/phase3/vivo_face_b3_awake.png`（冰蓝虹膜+负空间瞳孔） |
| 本地唤醒模型加载 | PASS | `WAKE_MODEL_LOADED` → `WAKE_READY`（arm64） |
| arm64 原生库加载 | PASS | jniLibs arm64-v8a（sherpa-onnx/onnxruntime）加载成功 |
| 摄像头初始化 | PASS | `CAMERA_STARTED front`，`camera diag` 显示 `frames 640x480`、检测 25~35ms、fps≈1.2（低功耗档） |
| 麦克风初始化 | PASS | `audio diag`：`session_id` 非 0，`raw_peak` 随环境变化 |
| 音频播放 | PASS | `tone` 回采峰值 1.5k~2k（VOICE_COMMUNICATION）/ 21k（MIC） |
| 设置页与配置 | PASS | 设置新增：唤醒开关/隐私模式/阈值/得分/摄像头/Function Calling 开关；`voice cfg` 重启后保持 threshold=0.25, score=1.5, profile=baseline, follow_up=30 |
| 权限状态 | PASS | RECORD_AUDIO 已授予；CAMERA 由本轮 `pm grant` 授予（此前未授予） |
| APP 重启后恢复 | PASS | `force-stop` 后重启：Key/设置/DB 会话/记忆均保留，唤醒重新监听 |

需要用户操作才能开启的项：**摄像头**（设置页勾选「摄像头环境感知」并允许相机权限；本轮已用 adb 授权）、**隐私模式**（设置页勾选关闭麦克风）。

## 2. 唤醒（P3.9 §4）

| 项 | 状态 | 证据/说明 |
|---|---|---|
| 集中式唤醒测试模式 | PASS | `wake test start/stats/stop/reset`：连续统计命中次数、分布、延迟、原始峰值、增益、削波比例，命中不进入云端会话（零费用） |
| 模型推理正确性 | PASS（合成音频） | WSA：TTS「小七小七」「你好小七」均命中；真机模型加载正常 |
| 真人唤醒（室内，阈值 0.25 / 得分 1.5） | PASS（部分距离） | 2026-12-20 17:30 实测 125.6s：命中 13 次（你好小七 8、小七小七 5），延迟 avg 330ms / p50 332ms / max 538ms，raw_peak_avg 956 / max 13507，gain_avg 1.76，削波 0.00%；数据见 `artifacts/phase39/wake_session_20261220_173220.json`。各距离命中率未逐轮记录，30cm~1m 稳定，2m/3m 待补测 |
| 误唤醒、不同噪声环境 | NOT TESTED | 未做长时间静默/噪声误触发统计 |
| 唤醒后首句完整性 | NOT TESTED（真机真人） | WSA Mock：`WAKE_PREBUFFER bytes=44800 ms=1400` 补发唤醒后缓存；真机待真人会话验证 |
| 唤醒延迟（声学起点→命中） | PASS | 真机 13 次命中：avg 330ms、p50 332ms、min 29ms、max 538ms（`WAKE_TEST_HIT` 日志） |
| 麦克风电平/增益/削波诊断 | PASS | 真人说话 raw_peak_max=13507（≈-8dBFS）、削波 0.00%、增益平均 1.76x；静音环境 raw_peak_max≈24，无输入时不放大底噪 |
| 测试模式停止后返回统计 | FAIL（已定位） | `wake test stop` 重启正常监听后引擎重置统计，命令返回空统计；完整报告在 `WAKE_TEST_STOP` 日志中。待修：停止前先取 stats |

## 3. 摄像头与眼神（§5）

| 项 | 状态 | 证据 |
|---|---|---|
| 前置摄像头启动 | PASS | `CAMERA_STARTED front`，`camera diag` 持续输出 |
| 检测频率/耗时/画面尺寸 | PASS | fps≈1.2（LOW_PWR，无人时降频）、det=25~35ms、640x480 |
| Debug 诊断叠层 | PASS | `camera debug on` → 截图 `artifacts/phase39/camera_overlay.png`：左上角 CAM/faces/fps/det/present/gaze + 中心十字 + 人脸框（无脸时无框）；默认关闭 |
| 人脸检测（真机真实画面） | PASS（局部） | 真人入镜 22s/17 帧：`faces=1 present=true`，det 15~32ms，fps 23~36；数据 `artifacts/phase39/camera_track.jsonl`；多人/低光/完整上下远近未测完 |
| 左右/上下/远近移动 | PASS（轨迹） | x -0.92~+0.29、y -0.76~+0.81、size 0.068~0.176 均随真人移动变化 |
| 离开与重新进入 | PASS | t≈10.35s `faces=0` → 约 1.4s 后 `present=false`（1500ms 容错）；t≈14.4s `faces=1` → 约 1.2s 后 `present=true`（600ms 稳定） |
| 靠近触发 near | FAIL（阈值过严，待调） | near 阈值 0.45，真人约 30cm 时 size 仅 ~0.18，始终 `near=false`；建议调到 0.25~0.3 |
| 锁屏恢复后摄像头未重绑 | FAIL（已定位，待修） | 锁屏时系统报 `ERROR_CAMERA_DEVICE / ERROR_CAMERA_DISABLED`，CameraX 关闭相机；解锁后 `onResume` 调 `start()` 因 `running=true` 直接返回，诊断值冻结。修复方向：前台恢复时强制 `stop()+start()` 或监听相机错误自动重绑 |
| 有人时检测帧率 | FAIL（待优化） | 有人时约 32~38fps、det 15~32ms，功耗偏高；建议正常模式限制到 ~10~12fps，LOW_PWR 800ms 不变 |
| 镜像与坐标映射 | PASS（初步） | 归一化镜像换算；真人左右移动时 x 符号变化符合预期（-0.92 → +0.29） |
| 自动困倦/黑屏/唤醒 | PASS | `power idle 31000` → 困倦；`61000` → SLEEP+blackout；`power wake` 恢复；截图中可见「小七有点困了…」 |
| 不保存/不上传画面 | PASS | 代码仅内存帧分析；未产生任何截图/录像文件（截图由调试工具显式发起） |

## 4. 跨会话记忆（§6）

| 项 | 状态 | 证据 |
|---|---|---|
| 数据库保存 | PASS | `mem extract 我叫验收5099` → `created`，`memories` 插入成功 |
| 记忆提取（本地规则） | PASS | 姓名/喜好/项目/显式记忆/纠错/敏感拒绝全部通过（WSA 30 项回归 + 真机 10 项） |
| 记忆检索 | PASS | `mem search` 命中 |
| 画像更新 | PASS | `mem profile` → `姓名=验收5099` |
| 主动遗忘 + 不复活 | PASS | `forgotten=2`，再提取同句返回 `blocked_tombstone`；遗忘同时移除派生画像 |
| 禁止记忆模式 | PASS | `mem mode off` → 提取返回 `memory_disabled` |
| 已删除信息不重新出现 | PASS | 墓碑过滤（检索/注入/重新抽取三层） |
| 云端上下文注入 | NOT TESTED | 需真人真实会话；日志已输出 `CTX_BUILD ... profile=N memories=N history=N chars=N`（仅数量与长度，不落隐私全文） |
| 模型实际正确回答 | NOT TESTED | 同上 |
| Mock/调试数据不污染真实记忆 | PASS | `onSessionEnd` 跳过含「测试第/本地测试语音」的会话；测试后 `mem list` 为空 |

## 5. 全双工与 AEC 对照（§7）

真机实测（Mock 会话 + 600Hz 已知音声学回环，峰值保持窗口 1.5s；原始数据 `artifacts/phase39/audio_profiles_*.json`）：

| 配置 | AudioSource | AEC | NS | 软增益上限 | VAD | 半双工 | 环境峰值 | 回采峰值 |
|---|---|---|---|---|---|---|---|---|
| baseline | VOICE_COMMUNICATION | 关 | 关 | 8x | 0.35 | 是 | 0~38 | 1538~1966 |
| exp_aec | VOICE_COMMUNICATION | 开 | 开 | 4x | 0.35 | 否 | 1 | 1635~2322 |
| exp_mic | MIC | 开 | 开 | 2x | 0.5 | 否 | 201~318 | 21443~24313 |
| exp_low_gain | VOICE_COMMUNICATION | 关 | 关 | 4x | 0.4 | 是 | 8~92 | 1718~1868 |
| exp_duplex_vc | VOICE_COMMUNICATION | 关 | 关 | 8x | 0.35 | 否（实验） | 0 | 1905 |

结论：
1. 平台 AEC/NS 可用，AGC 不可用（`audio fx`：AEC=true NS=true AGC=false sdk=36）。
2. `MIC` 音源回采峰值是通话音源的 10 倍以上（≈-12dBFS 回声），**不具备全双工条件**，仅保留为对照。
3. `VOICE_COMMUNICATION` 自带回声抑制：即使不显式开 AEC，回采也仅 ~1.9k（约 -24dBFS），明显低于 MIC。
4. 「AEC enabled」不代表消除效果达标，仍需真人真实对话判定；`exp_aec` 与 `exp_duplex_vc` 作为候选，需与 baseline 真机对比（TURN_LAT/TURN_BARGE/自问自答）。
5. baseline 保持不变且随时可回退（`audio profile baseline`，设置页下拉）。

| 项 | 状态 |
|---|---|
| 4+1 套配置枚举、路由、采样率、AEC/NS/AGC、增益、VAD 对照 | PASS |
| 系统 AEC 真实消除效果（真人对话） | NOT TESTED |
| 打断后旧音频立即停止 | MOCK PASS（`audio.interruptPlayback()` + `TURN_BARGE stop_ms`），真机需真人 |
| 机器人播放自己语音是否触发 VAD / 自循环 | NOT TESTED（新增 `barge_while_playing` 计数辅助判断） |
| WebRTC APM 引入评估 | BLOCKED（结论：先完成真机 AEC 对比；WebRTC APM 需打包 so、增加 ~1MB、需 AEC 参考信号与设备延迟校准，收益未知，暂不引入） |

## 6. 情绪 Function Calling（§8）

| 项 | 状态 |
|---|---|
| 代码实现（`tools` 注入 session.update，处理 `response.function_call_arguments.done`/`output_item.done`，回传 `function_call_output` + `response.create`，单轮最多 2 次） | PASS（静态实现） |
| 本地工具白名单与参数校验（set_emotion/play_action） | PASS（真机 `tool` 命令：合法通过、非法情绪/越界坐标/未知动作全部拒绝） |
| 开关与降级（默认关闭；`voice tools on/off`、设置页复选框；关闭时表情仍由语音状态机驱动） | PASS |
| 真实对话语气/表情/口型协调（6 句测试） | NOT TESTED（需真人 + 付费会话） |

## 7. 功耗与稳定性（§9）

| 项 | 状态 |
|---|---|
| `power_probe.py` 采样（CPU/PSS/温度/网络/FPS/WakeLock） | PASS（WSA 15s 相对采样；真机脚本已就绪） |
| 真机 A~H 场景对照 | NOT TESTED（需长时间人工切换场景；屏幕亮度/充电状态需控制） |
| 30 分钟稳定性 | NOT TESTED（`--stability --hours 0.5` 一键执行，默认不调付费 API） |
| 2h / 8h 入口 | PASS（`--hours 2` / `--hours 8`） |
| 正式功耗测试不持续录屏 | PASS（脚本不录屏） |

## 8. 费用与延迟（§10）

| 项 | 状态 |
|---|---|
| 官方价格核实 | PASS（2026-12-17 页面：音频入 ¥6/M、出 ¥12/M；文本入 ¥1.5/M、出 ¥4.5/M，华北2） |
| usage 音频/文本拆分与费用估算 | PASS（新会话写入 `in_audio/in_text/out_audio/out_text/cost_est_cny`；历史 13 场无拆分，按全额音频粗估 ≈¥0.45） |
| 单次/今日/历史/每分钟费用 | PASS（`usage` 与使用统计页） |
| 真实账单核对 | NOT TESTED（以百炼控制台为准，可能有免费额度与折扣） |
| 延迟分项（VAD/首包/缓存/体验/打断） | MOCK PASS（`TURN_LAT first_audio_ms`、`TURN_DONE turn_ms`、`TURN_BARGE stop_ms`、`stats` 的 p50/p95），真机真实会话待测 |

## 9. 遗留与风险

1. vivo 安装每轮触发「安全守护」确认，已用 uiautomator 定位自动点「继续安装」，偶发被系统拒绝需重试。
2. 摄像头默认关闭，且本轮通过 adb 授权；用户手动开启后需确认相机预览无异常（当前不显示预览，仅本地分析）。
3. APK 108MB（Debug，双 ABI + ML Kit + CameraX + sherpa）；Release 需按 ABI 拆分。
4. 真机摄像头在 SLEEP 下 1.2fps；真人靠近后升频与眼神跟随效果待验收。
5. 情绪 Function Calling 协议为按官方文档实现，**未做付费真实调用验证**，开启前建议先跑一轮真实会话确认无重复回答。
