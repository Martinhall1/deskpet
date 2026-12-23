# 硬件能力清单

更新时间：2026-12-23（数据来源：本机 CIM/nvidia-smi、SSH 实测 `xubuntu` / `fnos`、`docs/DEVICE_PROFILE.md`；未特别标注的均为实测）

## 四台设备总览

| 设备 | 角色 | CPU | 核心/线程 | 内存 | 存储 | GPU / 加速 | 系统 | H265 解码实测 |
|---|---|---|---|---|---|---|---|---|
| **PC（ANDER）** | 开发机 / 最强算力 | Intel i5-12400F（2.5GHz 基准） | 6C / 12T | 15.8 GB | D: 1863 GB（812.8 GB 可用） | **NVIDIA RTX 3060 Ti 8GB**（驱动 610.88，采样时占用 1703 MiB） | Windows 11 Pro 10.0.26300 | GPU 有 NVDEC（HEVC 8/10bit），**未实测**（本机无 ffmpeg） |
| **fnos（NAS）** | 24h 常开 / 家庭服务与媒体 | Intel N100（Alder Lake-N） | 4C / 4T | 7.5 GiB（可用 4.0 GiB） | 系统 63G（11G 可用）；数据卷 `/vol1` 886G（374G 可用）、`/vol2` 111G（100G 可用）、`/fs` 997G（473G 可用） | Intel UHD Graphics（Alder Lake-N）；**VAAPI/QSV 硬解已启用**（`ander` 已加入 video/render 组，iHD 驱动 25.4.4）；Docker 28.5.2 | Debian 12 (bookworm)，内核 6.18.18-trim | 软解 2K 3s = 317ms（≈9.5x）；**VAAPI 2K = 117ms（≈25.6x）、720p = 66ms（≈45x）**；QSV 2K = 166ms（≈18x）、720p = 67ms（≈45x） |
| **xubuntu（Ubuntu 主机）** | 测试 / 备用 Linux 主机 | Intel i5-6200U @2.30GHz（Skylake） | 2C / 4T | 3.6 GiB（可用 1.6 GiB） | 458G（405G 可用） | Intel HD Graphics 520 + AMD Radeon R5 M315；**VAAPI 可用** | Ubuntu 25.10，内核 6.17.0-5 | 软解 2K 3s = 1609ms（≈1.9x）；**VAAPI 2K 3s = 489ms（≈6x）**，720p 230ms；QSV 失败（MFX session -9） |
| **vivo 手机** | DeskPet 终端 | 高通骁龙 8+ Gen1（SM8475） | 8 核 | 11331 MB（采样可用 5861 MB） | data 143G 可用（采样） | Adreno 730；硬件 HEVC 解码（`c2.qti.hevc.decoder`） | Android 16 / OriginOS 6 | 硬解 2K 3s = 361ms（≈8.3x 实时，首帧 44.5ms）；720p 3s = 207ms（≈14.5x，首帧 41.3ms）；DeskPet 实际用 stream2 H264 |

> 摄像头（感知外设）：TP-Link **TL-IPC48AW-PLUS 5.0**，`192.168.31.22`，主码流 H265 / 子码流 H264 + G.711A 音频，详见 `docs/PROGRESS.md` 2026-12-22 摄像头调研。

## 补充说明

### PC（ANDER）

- WMI `AdapterRAM` 显示 4GB 是 32 位字段上限，`nvidia-smi` 实测 **8192 MiB**，以 8192 MiB 为准。
- 本机未安装 ffmpeg/ffprobe/OpenCV/PyAV（2026-12-22 检查）。
- RTX 3060 Ti 支持 HEVC 8/10bit 硬解与 NVENC 编码；如要在 PC 上做视频分析/本地 VLM，它是四台设备里算力最强的。

### fnos（NAS）

- 系统 Python 3.11.2，已装 `numpy 2.4.4`、`pillow 12.2.0`；**未装** `onnxruntime` / `opencv` / `torch`。
- Docker 可用，已运行 1Panel、Home Assistant、Audiobookshelf、Memos、思源、xiaogpt、msgpush 等容器；**无** ollama/推理容器（仅有一个 `ghcr.io/fmaclen/hollama` 镜像）。
- 硬件解码权限已解决：`ander` 已加入 `video(44)`、`render(105)` 组，`/dev/dri/renderD128` 可读；`vainfo` 显示 iHD 驱动 25.4.4，支持 `VAProfileHEVCMain/Main10` 的 `VAEntrypointVLD`（解码）与 `EncSlice`（编码）。
- 硬件解码实测（2026-12-23，2K 3s / 720p 3s H265）：VAAPI 2K `rtime=0.117s`（≈25.6x 实时，CPU utime+stime≈93ms）、720p 66ms（≈45x）；QSV 2K `rtime=0.166s`（≈18x）、720p 67ms。硬解比软解（317ms）再快约 2.7 倍，且大幅降低 CPU 占用。
- CPU 指令集：`avx2`、`avx_vnni`（无 AVX-512），适合小参数量化模型 CPU 推理。

### xubuntu

- ffmpeg 支持 `vdpau cuda vaapi qsv drm opencl vulkan`；已装 `i965_drv_video.so` / `iHD_drv_video.so`。
- 硬件解码走 VAAPI：`ffmpeg -hwaccel vaapi -hwaccel_device /dev/dri/renderD128 -hwaccel_output_format vaapi -c:v hevc -i in.mp4 -f null -` 实测可用。
- 内存仅 3.6 GiB（可用 1.6 GiB），不适合跑大模型，适合做轻量拉流/转码/测试。

### vivo 手机

- 详见 `docs/DEVICE_PROFILE.md`（iQOO Neo7 竞速版 / V2232A，1080×2400 480dpi，arm64-v8a，5 个摄像头设备 / 3 个对 API1 可见）。
- H265 硬解实测（2026-12-23，Debug 命令 `decodebench <文件名>`，MediaExtractor + MediaCodec，样本与 PC/服务器同源）：`c2.qti.hevc.decoder`，`hardware=true`；2K 3s 75 帧耗时 361.3ms（≈8.3x 实时），720p 3s 90 帧耗时 207.2ms（≈14.5x 实时），首帧约 41~45ms。
- 注意：手机端测的是 MediaCodec 输出 ByteBuffer 的路径，与服务器 ffmpeg `-f null` 统计口径略有差异；结论是手机硬解 2K 实时无压力，但绝对吞吐不如 fnos VAAPI（N100 硬解 117ms）。
- 无系统级 AEC 数据以外的功耗/温度待真机实测项。

## fnos 图像内容识别（解读）能力评估

前提：解码已实测通过（H265 软解 2K ≈9.5x 实时）。**解码 ≠ 识别**，识别需要视觉模型推理；fnos 没有可用的 GPU/NPU 加速（iGPU 仅编解码单元且当前无权限），只能走 CPU 或 Docker 容器。

| 识别层级 | fnos 本地可行性 | 依据 / 条件 | 状态 |
|---|---|---|---|
| 运动/画面变化检测 | **可行** | OpenCV 帧差/背景建模，CPU 占用很低 | 未实测（需在容器装 opencv） |
| 人形/宠物/物体检测、简单分类 | **可行（低频）** | YOLO-nano / MobileNet 类 ONNX 模型，N100 4 核 + AVX-VNNI 可跑 1~5 fps；需容器内装 onnxruntime（当前未装） | 未实测（预估，需装依赖后基准） |
| 人脸检测/识别 | **可行（低频，注意隐私）** | 轻量人脸检测模型 CPU 可跑；人脸特征比对需额外模型库 | 未实测 |
| 开放场景描述 / 复杂问答（VLM） | **不现实（不推荐本地）** | 可用内存仅约 4GB（已跑多容器），无 GPU；3B 级 VLM 量化后 CPU 生成预计数十秒~分钟级/张 | 未实测（预估不可用于实时） |
| 云端视觉大模型 | **可行** | 调百炼 `qwen-vl` 系列，按事件抓帧上传，秒级返回；有费用且图片出本机，需用户确认 | 未实测 |

### 建议分工

1. **fnos**：24×7 拉流 + 解码 + 轻量本地检测（运动/人形），只在命中事件时抓一帧。
2. **需要“看懂内容”时**：按需调用云端 VL（隐私可接受、按量付费），或发给常开的 PC（RTX 3060 Ti 8GB）跑本地 VLM。
3. **手机**：只做终端交互，不承担视频分析。
