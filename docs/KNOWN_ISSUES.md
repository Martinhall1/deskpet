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
