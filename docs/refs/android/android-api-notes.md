# Android API 调研笔记（Phase 0.5）

来源：Context7 公共额度耗尽（ISS-005），改用 Android 官方文档 WebFetch；仅记录与 DeskPet 直接相关的要点，避免重复查询。

## CameraX ImageAnalysis

来源：https://developer.android.com/media/camera/camerax/analyze

- `ImageAnalysis.Analyzer` 回调在指定 `Executor` 上运行（推荐单线程执行器或后台线程池，不要主线程）。
- 用 `ImageAnalysis.Builder().setTargetResolution(Size)` / `setBackpressureStrategy(STRATEGY_KEEP_ONLY_LATEST)` 控制分辨率与背压；分析器必须调用 `image.close()` 释放，否则后续帧被阻塞。
- `ImageProxy` 常用 `image.planes[0].buffer`（YUV_420_888），转换 RGB 时注意 `rowStride` / `pixelStride` 差异；Android 版本兼容以 `ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888` 为默认。
- 绑定 `ProcessCameraProvider.bindToLifecycle(lifecycleOwner, selector, analysis)`；释放用 `unbindAll()` 或解绑用例。
- 旧/异形机型实际支持分辨率需真机枚举验证（见 DEVICE_PROFILE 能力报告）。

## Choreographer（逐帧动画）

来源：https://developer.android.com/reference/android/view/Choreographer

- `Choreographer.getInstance().postFrameCallback(FrameCallback)` 在下一个 vsync 回调 `doFrame(long frameTimeNanos)`；用于自绘动画/帧率统计，避免固定 sleep 循环。
- `frameTimeNanos` 与上一帧差值计算帧时间；移除回调用 `removeFrameCallback`（onDetachedFromWindow 时释放，防泄漏）。
- 回调执行在 UI 线程，`invalidate()` 触发重绘；避免在 `doFrame` 里做重 IO/分配。
- 本项目冒烟工程实测：完整绘制 + 统计在 vivo 上稳定约 60fps（偶发首帧 97.9 为统计窗口初始化伪值，忽略第一秒）。

## AudioRecord（流式录音）

来源：https://developer.android.com/reference/android/media/AudioRecord

- 需要 `Manifest.permission.RECORD_AUDIO` 运行时权限；缺权限时构造返回 `STATE_UNINITIALIZED` 或 Builder 抛 `UnsupportedOperationException`。
- 缓冲区大小用 `AudioRecord.getMinBufferSize(sampleRate, channelMask, encoding)` 计算；读数据用 `read(byte[]/short[]/ByteBuffer, size)` 按块轮询（块大小 < 总缓冲）。
- 推荐 Builder：`AudioFormat`（如 16kHz/单声道/PCM16）→ `AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION 或 MIC/UNPROCESSED).setAudioFormat().setBufferSizeInBytes().build()`；音频源选择会影响回声消除/AGC，需真机验证。
- `startRecording()` 后用线程循环读；结束 `stop()` + `release()`（必须在生命周期释放）。
- 回声消除在 `AudioRecord` 构建后通过 `AudioEffect`/`AcousticEchoCanceler.isAvailable()` 评估；当前未在 vivo 真机验证，标记 NOT TESTED。
