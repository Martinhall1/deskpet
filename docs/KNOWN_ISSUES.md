# 已知问题

格式：编号 | 现象 | 已验证的排除项 | 当前假设 | 状态

## ISS-001 | vivo USB 连接间歇性掉线

- 现象：探测/测试过程中偶发 device → offline → device，持续数秒后重连；冒烟测试曾因设备掉线导致后续步骤失败。
- 已验证排除：非授权问题（已授权）；非脚本逻辑（掉线时脚本正确报"不在线"）；并发运行两个冒烟测试时更易触发（已避免）。
- 假设：USB 线材/接口接触不良，或 vivo USB 节能策略。
- 处置：脚本内置设备在线检查；测试串行执行，不同时跑多个真机任务；建议换线/换 USB 口；可尝试开启「停用 adb 授权超时功能」。
- 状态：open（环境因素，不影响脚本正确性）

## ISS-002 | WSA 模拟器（emulator-5558）间歇出现

- 现象：设备列表周期性多出一台模拟器，导致不带 -s 的脚本报多设备错误。
- 处置：对真机操作一律传 `-s <序列号>`；冒烟脚本已要求序列号。无行动项。
- 状态：open（不影响主线）

## ISS-003 | 历史遗留：npm 通过 Python subprocess 报 WinError 2

- 已修复：check_environment 改调用 `npm.cmd` 后正常返回版本。状态：resolved。

## ISS-004 | vivo adb screenrecord INVALID_LAYER_STACK（已解决）

- 现象：`adb shell screenrecord` 报 `ERROR: INVALID_LAYER_STACK`，0 字节文件。
- 根因补充：除系统限制外，**屏幕熄灭（mState=OFF）时 scrcpy 同样无视频帧**（Recording stopped before headers were processed）；点亮并解锁屏幕后正常。
- 解决方案：安装官方 scrcpy 5.1（`%USERPROFILE%\.scrcpy\scrcpy-win64-v5.1`），`tools/record_screen.py` 默认走 scrcpy：`--no-audio --no-playback --no-control --record --time-limit`，并自动做 ffmpeg 解码校验。实测 10s 视频 2400x1080 h264 ~59.6fps，456KB，解码 PASS，关键帧可提取。
- 注意：录屏前手机必须亮屏且已解锁（脚本会检查 mState=ON，否则明确提示）。
- 状态：resolved

## ISS-005 | Context7 免费公共额度耗尽

- 现象：MCP 握手成功，`resolve-library-id` 返回 `Monthly quota exceeded. Create a free API key at https://context7.com/dashboard for more requests.`；另本机 Node 不自动读系统代理，需在 mcp.json 中配置 `HTTP_PROXY/HTTPS_PROXY=http://127.0.0.1:7897` 与 `NODE_USE_ENV_PROXY=1`。
- 未验证：免费 API Key 配置后的调用（需用户注册免费 key，非付费）。
- 备用：已用 WebFetch 查 Android 官方文档完成三项资料沉淀（docs/refs/android/）。
- 状态：open（待用户提供免费 CONTEXT7_API_KEY 或等待额度重置）

## ISS-006 | TRAE 未加载项目级 MCP

- 现象：TRAE 日志仅启动插件 MCP，没有 context7/mobile-mcp；原因是 TRAE 项目级 MCP 默认关闭。
- 解决路径：设置 → MCP → 打开「项目级 MCP」开关（见 TRAE 官方文档 ide_add-mcp-servers）。
- 状态：open（需用户在 TRAE UI 手动开启；已用独立 MCP 客户端验证两个 server 真实可用）

## ISS-007 | Gradle 构建耗时约 4.5 分钟（即使增量）

- 现象：首次构建 252.7s，修改代码后增量构建 266.9s；任务层面 11 executed / 22 up-to-date，已跳过大部分任务；Gradle daemon 每次为新进程。
- 已验证排除：中文路径（overridePathCheck 后已成功）；离线依赖缺失（离线构建 PASS）。
- 假设：沙箱环境致 daemon 单次生命周期/杀软扫描/磁盘较慢。
- 影响：不影响正确性，影响迭代速度；后续可尝试 `--no-daemon` 对比或排查 daemon 被回收原因。
- 状态：open（性能观察项）

## ISS-008 | vivo 安装 APK 需手动确认「超级守护」

- 现象：vivo OriginOS 6 对未知来源 APK 安装弹出 `PackageInterceptActivity`（超级守护），adb install 会阻塞等待用户点击“授权本次安装/继续安装”，最长 300s 超时。
- 处置：冒烟脚本提供 `--skip-install`；实机重装时由用户在手机点授权。不自动修改安全策略。
- 状态：open（系统策略，属预期手动步骤）

## ISS-002 | Kotlin 增量编译偶发「source file or directory not found」

- 现象：编译报 `error: source file or directory not found: D:\Codex\22-u624Bu673Au5BA0u7269\...`，中文路径被写成 uXXXX 转义。
- 已验证排除：源码文件确实存在；不是磁盘权限问题；`gradle.properties` 已设 `-Dfile.encoding=UTF-8`。
- 假设：Kotlin 增量缓存/守护进程编码错乱（切换终端或守护进程重启后出现）。
- 处置：`tools/build.py` 已内置自愈——检测到该错误时停守护进程、清理 `app/build/kotlin` 与 `.gradle/kotlin` 后自动重试一次；并补 `kotlin.daemon.jvmargs=-Dfile.encoding=UTF-8`。
- 状态：已缓解（重试后稳定 PASS）

## ISS-003 | WSA 不支持系统 AcousticEchoCanceler

- 现象：WSA 上 `AUDIO_IN ... aec=false ns=false`，扬声器播放的声音会被麦克风重采。
- 已验证排除：不是代码未申请（`AcousticEchoCanceler.isAvailable()` 在 WSA 返回 false）。
- 处置：无 AEC 时自动退化为半双工（机器人说话时暂停上传麦克风），保证不自问自答；真实回声消除效果必须在 vivo 真机验证。
- 状态：open（平台限制，WSA 结果不代表真机结果）

## ISS-004 | WSA 偶发「System UI isn't responding」

- 现象：WSA 系统界面弹 ANR 对话框，截图被遮挡。
- 处置：`adb shell input tap` 点「Wait」即可继续；与 DeskPet 自身无关。
- 状态：open（WSA 环境噪声）

## ISS-009 | WSA 无前台窗口时触摸注入失败（NO_INPUT_CHANNEL）

- 现象：`run_tests.py --smoke --target wsa` 双击手势未送达；logcat `InputDispatcher: Not sending touch gesture ... NO_INPUT_CHANNEL`，`dumpsys window` `mCurrentFocus=null`；随后脚本 BACK 使 MainActivity 结束，导致后续 Mock 会话 `voice_not_ready`。
- 已验证排除：同一 APK 手动启动后界面正常渲染；无触摸路径 `voice mock` 完整通过（turns=2、日志断言全命中、无崩溃）；`selftest` 19 项全 true。
- 假设：WSA 进程以无窗口/最小化方式运行，Activity 无输入通道；非应用代码问题。
- 处置：WSA 上以 Debug 命令（`voice mock`/`server ...`/`tool ...`）验证逻辑；触摸与冒烟回归在带窗口的 WSA 或 vivo 真机执行。可尝试在 Windows 前台打开 WSA 窗口后重跑。
- 状态：open（环境限制；真机待验证）

## ISS-010 | xubuntu 远端 `.env` 未填百炼 Key（当前 Mock 模式）

- 现象：安全层拒绝从本机 `secrets.properties` 提取 `qwen.apiKey` 写入远端 `.env`（未绕过）；远端 `XIAOQI_QWEN_API_KEY` 为空，`/healthz` 显示 `provider:"MockSearchProvider", qwen_configured:false`。
- 影响：真实联网搜索/天气不可用；Mock 链路与调度/记忆/设备功能不受影响。
- 处置：由用户在远端 `.env` 手动填写 Key 后 `systemctl --user restart xiaoqi-core`（见 DEPLOYMENT.md §4.2）；首次真实查询会产生少量百炼费用，需用户主动发起。
- 状态：open（待用户操作）

## ISS-011 | Android 服务器连接与闹钟依赖 Activity 生命周期，无常驻前台 Service

- 现象：`ServerClient` 随 MainActivity 创建/销毁；App 被系统杀死或长时间后台后 WS 断开；后台/锁屏闹钟依赖 `AlarmReceiver` + AlarmManager + Handler 本地备用计划。
- 已知限制：Android 12+ 未申请精确闹钟权限时 AlarmManager 可能延迟；Android 10+ 后台启动 Activity 受限，锁屏时可能无法显示叠层/初始化 TTS；ToneGenerator 在广播接收器/后台进程中的可靠性依赖系统。
- 处置/后续：vivo 真机实测锁屏/后台/省电策略；必要时增加前台 Service 与精确闹钟权限申请（需用户确认）。
- 状态：open（未真机验证）

## ISS-012 | TTS 中文播报依赖系统 TTS 引擎

- 现象：`AlarmController` 用系统 `TextToSpeech` 尽力播报标题/内容；WSA/部分旧设备可能缺少中文语音包或 TTS 引擎。
- 证据：日志 `ALARM_TTS_READY ready=...`；响铃本地提示音（ToneGenerator）不依赖 TTS。
- 处置：TTS 失败仅记录日志，铃声与叠层/触摸停止仍可用；真机确认中文播报效果。
- 状态：open（真机待验证）

## ISS-013 | 无节假日/调休数据，周一到周五不等同法定工作日

- 现象：`repeat_rule=weekdays` 仅按周一至周五计算；无可靠节假日与调休数据源，不混用。
- 处置：系统提示词与文档明确说明；节假日/限行等由联网查询工具按需检索（真实来源未验证）。
- 状态：open（设计约束）

## ISS-014 | 真实百炼搜索与 Realtime Function Calling 未做付费验证

- 现象：本轮所有测试使用 MockSearchProvider 与 `voice mock`，未授权付费调用；`QwenSearchProvider` 按 2026-12-17 官方文档实现（DashScope 原生文本生成接口 + `enable_search` + `search_options`），真实响应字段/耗时/费用未实测。
- 处置：用户授权后在远端/本机填 Key，发起少量真实查询与 1~2 轮真实语音工具调用，记录 `/admin/usage`、`/admin/tool-calls` 与百炼账单核对。
- 状态：open（NOT TESTED）

## ISS-015 | 预留能力未完整实现

- `CONDITION` / `EVENT` / `AUTOMATION` 任务类型返回 `unsupported_task_type`；`ESCALATION` 当前按 current+回退近似；`PRIMARY_PHONE` 缺少设备标记接口；多用户/多家庭/多房间仅数据边界与 API 校验，无管理 UI；Web 管理页未做真实浏览器交互验收（仅 API + 静态页测试）；小爱音箱 DeviceAdapter 仅接口预留。
- 状态：open（后续阶段）

## ISS-016 | WSA 调试链路依赖 adb reverse，沙箱重启 adb daemon 会中断

- 现象：本沙箱每次新 Shell 调用会重启 adb daemon，`adb reverse tcp:8787` 失效，导致 WS 断开/工具超时；同进程内先 reverse 再操作可恢复。
- 影响：仅本机 WSA 调试；真实局域网部署不依赖 reverse。
- 状态：open（环境限制）

## ISS-017 | 服务器不可达时工具调用不自动重试

- 现象：`ServerClient.executeTool` 在 15s 超时/连接失败时返回 `{ok:false,error:"server_unreachable"}` 给模型，不自动重试（避免重复创建任务；幂等键在服务器侧，但客户端不冒险重放）。
- 处置：模型可依据错误如实告知或稍后重试；`ServerClient` WS 自动重连；离线 ack 进入队列重连补发。
- 状态：open（设计选择，可后续加只读工具自动重试）
