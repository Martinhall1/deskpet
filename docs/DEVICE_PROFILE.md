# 设备档案：iQOO Neo7 竞速版

更新时间：2026-12-19（数据来源：`tools/output/vivo_profile.json` + 真机 dumpsys）

## 基本信息（ADB 实测）

| 项目 | 值 |
|---|---|
| 型号 | V2232A / PD2232B（市场名：iQOO Neo7 竞速版） |
| 序列号 | 已脱敏，不入库（本地探测结果在 tools/output/，已 gitignore） |
| Android | 16（SDK 36），OriginOS 6 / Funtouch 16.0 |
| 安全补丁 | 2026-09-01 |
| 系统 | PD2232B_A_16.3.15.10.W10 |
| SoC | SM8475（平台代号 taro） |
| ABI | arm64-v8a |
| CPU | 8 核 |
| RAM | 11331 MB 总量 / 5861 MB 可用（实测） |
| 屏幕 | 1080x2400，480dpi，FHD 20:9（支持高刷新率，`ro.vivo.user_refresh_rate_setting=true`） |
| 存储 | data 分区 143G 可用 / 已用 78G（36%） |
| 摄像头 | 5 个 camera device，3 个对 API1 可见（ID 0/1/4） |
| 电池（采样时） | 44%（14:31 采样）/ Li-poly / USB 充电中 / 电池温度 26.7°C |
| 特性数 | 122 features |

## 公开规格（来源：vivo 官网 www.vivo.com.cn/vivo/param/iqooneo7js）

- CPU：第一代骁龙8+ 4nm，3.2GHz×1 + 2.75GHz×3 + 2.0GHz×4，GPU Adreno 730
- 电池：等效 5000mAh（双电芯 2500mAh×2 @7.78V），120W 有线闪充
- 屏幕：6.78 英寸 E5 AMOLED
- 独立显示芯片 Pro+（对 DeskPet 无直接用途）

## 开发相关注意

- OriginOS 6 自带激进后台管控（vivo daemon / vperf），前台服务保活和常驻通知需真机实测。
- 「停用 adb 授权超时功能」开关当前为关闭状态：默认 7 天不连接会自动撤销 adb 授权，建议在开发者选项中开启该开关。
- USB 连接存在间歇性掉线（本次探测中出现多次 device offline→online），使用时脚本均需先确认设备在线；怀疑与线材/供电有关，待观察。
- 高刷屏（可能 120Hz）对功耗影响大，UI 动画策略需实测帧率后定。
- 音频：未实测回声消除能力；外放场景需在真机上验证 AcousticEchoCanceler 效果。

## 能力报告（工作流测试产出，2026-12-19）

- **摄像头**：3 个公开 API1 设备（ID 0/1/4）。CameraX 能力集（分辨率、帧率、功能组合）需在工程建立后通过 `Camera2CameraInfo` / StreamConfigurationMap 实测枚举，当前不可测量。
- **渲染**：骁龙8+ + Adreno 730 足以支撑 60fps 动态眼睛；实际帧率需真机测量（高刷策略未知）。
- **音频回声**：外放场景回声消除未验证（见 docs/refs/realtime-ai/README.md），建议 Phase 2 语音接入前先真机验证 AcousticEchoCanceler。

## 无法测量/未确认项

- 屏幕实际最大刷新率（wm 未暴露，需设置界面或 /sys 节点确认）→ 不可测量（当前方式）
- 精确电池电流 mA（dumpsys battery 未提供 current_now）→ 不可测量
- 摄像头具体传感器型号与能力集 → 待 CameraX 探测（工程建立后）

## WSA（Windows Subsystem for Android）— 开发测试主设备

- 版本：WSA 2407.40000.4.0；Android 14（API 34）；x86_64；显示 360x800 @160dpi（应用强制横屏后 800x360）。
- 连接：进程 `WsaClient`/`vmmemWSA` 运行时，adb 中自动出现 `emulator-5558`（若未出现可试 `adb connect 127.0.0.1:58526`）。
- 能力：网络正常（可校验证书与 401）；麦克风可用（AudioRecord 正常初始化）；音频播放可用；无 AcousticEchoCanceler / NoiseSuppressor。
- 用途：功能开发、自动化回归、截图验证；**不能代替 vivo 验证回声消除、真实拾音、功耗与温度**。
