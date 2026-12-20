# Phase 3 测试报告（WSA 自动化 + 真机待验收项）

日期：2026-12-20　设备：WSA `emulator-5558`（Android 14 / x86_64）；vivo 真机在线但本轮未部署（遵守 WSA 优先与禁止自动装 vivo 规则）
付费 API：本轮 **未调用**（全部 Mock / 本地推理 / 本地工具）。

## 1. 自动化回归结果

命令：`python tools/phase3_regression.py --target wsa`
报告：`artifacts/phase3/regression_20261220_134714.json`
结果：**PASS=30 FAIL=0 SKIP=0**

| 阶段 | 覆盖点 | 结果 |
|---|---|---|
| P3.0 | selftest：DB v2 迁移、旧数据保留（sessions/messages 计数）、全部表、记忆生命周期、墓碑、画像、事件去重、同步幂等/冲突/墓碑不可复活/游标 | PASS |
| P3.1 | KWS 模型加载；官方测试 wav（法国/女儿/见面会）；TTS 合成「小七小七」「你好小七」命中 | PASS |
| P3.2 | 唤醒模拟→WAKE_DETECTED→CONNECTING→LISTENING→SPEAKING→FOLLOW_UP→8s 超时断开→恢复 LOCAL_LISTENING；`WAKE_PREBUFFER 1400ms` 首句衔接 | PASS |
| P3.3 | `CTX_BUILD` / `PROMPT_BUILD` 日志：画像=2、记忆=3、历史注入 164 字 | PASS |
| P3.4 | 抽取/检索/去重/遗忘/不复活/敏感拒绝/显式记忆/纠错/导出无密钥 | PASS |
| P3.5 | 人物进入（600ms 稳定+低通滤波）/离开（1500ms 容错） | PASS（逻辑） |
| P3.6 | 31s 困倦、61s SLEEP+模拟黑屏、唤醒恢复 | PASS（逻辑） |
| P3.7 | 音频配置切换与 baseline 日志；工具合法/非法参数校验；remember/recall | PASS |

补充人工检查：
- 管理界面截图：`artifacts/phase3/memory_ui.png`（WSA 800×360，深色布局正常，无重叠/遮挡）。
- 回归结束后已将 WSA 音频配置恢复 `baseline`、连续交流窗口恢复 30s、唤醒恢复开启。

## 2. 未验证 / 需真机项（明确 NOT TESTED / BLOCKED）

| 项 | 状态 | 原因 / 验收方式 |
|---|---|---|
| vivo 真机真实麦克风说「小七小七/你好小七」唤醒率、误唤醒、功耗 | NOT TESTED | WSA 无真实远场拾音；按 REAL_DEVICE_CHECKLIST.md 真人测试 |
| vivo 真机摄像头真实人脸检测、眼神跟随观感 | NOT TESTED | WSA 无摄像头；需真机授权相机 |
| 真机系统 AEC 全双工、打断、回声对比（exp_aec/exp_mic） | NOT TESTED | 需真机 + 用户主动发起付费会话 |
| 真实云端跨会话上下文/长期记忆注入效果（重启后、隔天继续） | NOT TESTED（需付费真实会话） | 本地注入逻辑已由 Mock 与日志验证 |
| 云端实时模型 Function Calling 延迟与稳定性 | NOT TESTED（默认关闭） | 文档评估支持；开启需真实付费验证 |
| 各场景真实功耗/温度/续航 | BLOCKED / NOT TESTED | 需真机长时间采集；见 POWER_MANAGEMENT.md 测试方案 |
| vivo 真机 APK 部署验收 | 未执行 | 遵守规则：阶段完成且用户确认后再集中部署 vivo |

## 3. 已知问题与风险

1. APK 体积增大到约 108MB（Debug，含 arm64/x86_64 sherpa 原生库 + ML Kit + CameraX）；Release 可考虑按 ABI 拆分/裁剪，未做优化。
2. 首次加入 CameraX/ML Kit 依赖需要一次联网构建；之后 `--offline` 可增量构建（依赖已缓存）。
3. WSA 回归后 `wakeEnabled` 等设置会改变，脚本已恢复唤醒开启；若在真机跑回归需注意 `wake kws` 路径与权限。
4. `presence feed` 验证的是跟踪逻辑；真实相机旋转/镜像/多脸选择仍需真机确认。
5. 本地规则记忆抽取只覆盖明确表达；复杂隐含偏好不做猜测（符合「不把模型猜测当事实」）。
6. 模拟黑屏是应用层隐藏画面并停帧，不是系统息屏；真实省电幅度以真机实测为准。
