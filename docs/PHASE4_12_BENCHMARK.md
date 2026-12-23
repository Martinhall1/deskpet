# Phase 4.12：Android 手机本地 AI 能力 Benchmark

日期：2026-12-23  
设备：iQOO Neo7 竞速版（vivo V2232A，骁龙 8+ Gen1，12GB RAM，Android 16 / SDK 36，OriginOS）  
定位：**技术预研与真实性能评估**，不修改正式应用 `com.deskpet.eyes`，不清除用户数据，不将候选模型集成进正式版本。  
原则：所有性能结论以 **vivo 真机** 为准；未实测项目明确标注 **NOT TESTED**。

---

## 0. 结论速览

| 能力 | 结论 | 推荐级别 |
|---|---|---|
| 中文语义向量记忆检索（bge-small-zh-v1.5 int8） | 本地召回 R@3 88–95%，单条嵌入 1–2ms，但“时间变化/旧记忆”陷阱命中率 75–83%，无答案区分需阈值 | **B：本地优先 + 云端兜底**（必须先加时间有效性过滤 + 置信度阈值） |
| 本地意图识别 | 纯规则 0.83 准确率、0.045ms/条，已接近云端 0.86（335ms），否定句是共同短板 | **A：简单意图立即本地化（规则 + 否定拦截 + 线性模型兜底）；复杂/歧义交云端（B/D）** |
| 本地说话结束判断 | Smart Turn 完整句检出 95.5%，但对截断未完成句仍有 76% 抢答；朴素特征提取 122ms 过慢 | **B：先影子模式 + 增量特征优化，不替换现网 VAD** |
| 本地中文流式 ASR | CTC 小模型 25MB：16k 清晰语音 CER 1.0%，8k 低质 TTS CER 30.4%；RTF 0.029、首字 18ms | **A：离线短指令；B：通用本地 ASR（需真人语音实测）** |
| 离线常用指令 | 飞行模式下全链路可跑通：16k 合成语音指令成功率 92.9%（13/14），链路均耗时 264–282ms | **A：本地工具执行；TTS 本地合成因 204MB 存储列为 B** |
| 声纹识别 | 同人/异人分数间隔明显（0.686 vs 0.628），但仅 TTS 说话人样本，无真人/电视/回放测试 | **B：仅便利性与个性化，不作敏感操作认证** |
| 本地情绪识别 | 文本规则 93.3%、bge 原型 98.3%、云端 100%；声学特征 3 类模拟情绪规则 100%（合成数据） | **A：保留文本规则；C：不引入额外情绪模型；声学融合待真人标注数据** |

**最推荐本地组合**：现有 KWS（4.8MB）+ Silero VAD v5（2.2MB）+ 中文流式 CTC ASR（25.1MB）+ 规则/线性意图（0.35MB）+ bge-small-zh-v1.5（22.9MB，带时间过滤/阈值）+ Smart Turn v3.2（8.3MB，影子阶段）；离线中文 TTS（203.6MB，可选/可裁剪）。合计新增模型约 **63MB（不含 TTS）/ 267MB（含 TTS）**。

---

## 一、设备与环境探测（真机实测）

来源：`artifacts/phase4_12/results/ort_probe_*.json`、`sherpa_probe_*.json`（bench 任务 `probe`）。

| 项目 | 实测结果 |
|---|---|
| 机型 / 系统 | vivo V2232A，Android 16（SDK 36），OriginOS |
| ABI | arm64-v8a、armeabi-v7a、armeabi（bench 仅构建 arm64-v8a） |
| CPU | 8 核：4×2.016GHz（小核）+ 3×2.7456GHz（大核）+ 1×3.1872GHz（超大核） |
| 内存 | 总 11271MB（约 11.0GiB），可用约 5524MB；low_memory=false；memClass 256MB / large 512MB |
| 显示 | 120Hz |
| GPU / 计算特性 | `android.hardware.vulkan.compute=true`、vulkan.level/version=true；`android.hardware.gpu=false`、`opencl=false` |
| NPU / NNAPI | **`android.hardware.neuralnetworks=false`**；反射 `android.neuralnetworks.NeuralNetworks` → `ClassNotFoundException`（Android 16 无此 Java API / 设备无 NNAPI 服务） |
| ORT Providers | `["CPU","NNAPI","XNNPACK","WEBGPU"]`；`SessionOptions.addNnapi()` 可创建；**实测 NNAPI 运行与 CPU 无差异（p50 4ms/P95 4ms，内存还高 2.6MB）→ 判定为 CPU 回退，不计为 NPU 加速** |
| 推理引擎版本 | sherpa-onnx **2.0.4**，ONNX Runtime **1.28.2**（正式工程自带） |
| 现有原生库 | `libsherpa-onnx-jni.so` 6.64MB，`libonnxruntime.so` 21.22MB（arm64-v8a）；`sherpa-onnx-classes.jar` 已含 OnlineRecognizer / OfflineTts / SpeakerEmbeddingExtractor / Vad / KeywordSpotter |
| 现有模型 | 正式应用 assets 仅 KWS（zipformer 中文，约 4.79MB，唤醒词“朵朵”多词表）；无本地 ASR/TTS/向量/声纹模型 |
| 电池/温度 | 测试全程充电中（level=100，charging），电池温度 19.3–23.7°C；峰值热区探针 43.8°C |

**结论**：该机可用推理后端只有 CPU（含 XNNPACK）；GPU/NPU 无可用加速证据，所有延迟均为 CPU 结果。优先复用现有 sherpa-onnx 与 libonnxruntime.so，不新增 native 运行时。

---

## 二、独立 Benchmark 工程与自动化

- 工程：`bench/`（独立 Gradle 工程，AGP 8.2.1 / Kotlin 1.9.22 / JDK17），两个 flavor：
  - `sherpa`（`com.deskpet.bench.sherpa`）：复用 `app/libs/sherpa-onnx-classes.jar` 与 `app/src/main/jniLibs`；
  - `ort`（`com.deskpet.bench.ort`）：`onnxruntime-android:1.28.0`。
- 与正式应用隔离：不同包名、不同数据目录、无 INTERNET 权限（离线验证天然可信）、不改正式工程代码/数据。
- 模型独立存储：不打包 APK，放在设备内部 `files/bench/models/`；通过 `SherpaFile.createFromFile` 反射调用 JNI 私有 `newFromFile`（正式 JNI 只暴露 AssetManager 构造）。
- 自动化：`tools/phase412_bench.py` 支持 `install / push / run <flavor> <task> <spec> / pushfile / pullfile / metrics`；结果与进度写 `files/bench/result_<task>.json` / `progress_<task>.json`，自动拉回 `artifacts/phase4_12/results/` 并附带电池温度前后快照。
- 稳定性处理：vivo OriginOS 会冻结后台进程（前台服务 + wake lock 也会 `isFrozen=true`），因此任务在可见 `BenchActivity` 中执行；Android 16 FUSE 下外部目录不可写，模型/规格经 `/data/local/tmp` + `run-as` 拷入内部目录。
- 任务清单：`probe / keyword_search / text_intent / acoustic / turn_vad_energy / embed / turn_smart / asr / tts / speaker / vad / offline_cmd / kws / concurrency`。

---

## 三、七项能力评估

### 1. 中文语义向量与记忆检索

模型：`Xenova/bge-small-zh-v1.5` `model_quantized.onnx`（22.9MB，MIT 许可，SHA256 见 `bench/models/MANIFEST.json`），CLS pooling + L2 归一化；BERT WordPiece 分词在 Kotlin 实现；设备端 ORT CPU。

测试集：`tools/phase412_embed_dataset.py` 生成 100 条中文查询（86 条有答案，14 条无答案/错误前提）+ 100/1000/10000 条记忆（前 100 条含金标与 12 条旧记忆陷阱 `t001..t012`，其余为 12 类干扰模板）。类别覆盖：vague 12、synonym 12、person 12、place 13、item 13、event 12、temporal 12、false_premise 8、unanswerable 6。

**设备性能（threads=4, batch=8）**

| 指标 | 实测 |
|---|---|
| 模型加载 | 73–103ms |
| 单条嵌入推理 | P50 2ms / P95 2–7ms（mean 2.04–3.69ms，100 次预热 10 次） |
| 100 条查询嵌入 | P50 1–2ms / P95 1–3ms（mean 1.05–2.52ms） |
| 10000 条预计算 | 15.8–19.4s（1.58–1.94ms/条），分词 0.77s |
| 检索点积 @100 / @1000 / @10000 | P50 0ms / 0–1ms / 6–17ms；P95 0 / 1 / 6–73ms（受调度波动） |
| 内存 / 温度 | 加载后 PSS 约 58MB（timing 测试增量 +52–53MB）；19.6→19.8°C（+0.2°C） |
| 线程扩展（单条嵌入 mean） | 1 线程 5.4ms；**2 线程 3.04ms（最优）**；4 线程 3.83ms（线程开销反超） |
| NNAPI 实测 | 4 线程 NNAPI 3.85ms（与 CPU 4t 3.83ms 相同，PSS +2.6MB）→ 无加速 |

**准确率对比（R@1 / R@3 / MRR，@100 / @1000 / @10000）**

| 方案 | R@1 | R@3 | MRR | 旧记忆陷阱 top1 | 延迟 |
|---|---|---|---|---|---|
| 现有关键词检索（`MemoryRules.searchSmart` 移植） | .791/.744/.744 | .849/.802/.802 | .823/.782/.777 | 33.3% | 0.69 / 4.53 / 41.29ms |
| bge-small-zh 无指令 | .791/.756/.733 | .954/.895/.884 | .873/.825/.800 | 83.3% | 1–2ms 嵌入 + 点积 |
| bge-small-zh + 检索指令 | **.802/.779/.744** | **.954/.919/.884** | **.875/.844/.809** | 83.3%/75%/75% | 同上 |
| 云端 qwen-flash 重排（关键词 top5 候选） | **.861** | .861（top1 即唯一） | .861 | **0%** | P50 320ms / P95 425ms |

- 云端重排候选召回@5 = 88.4%，无答案拒识率 100%；100 条查询消耗 14,011 输入 + 100 输出 token，估算 ¥0.00225（约 ¥0.0000225/次）。
- 无答案/错误前提的阈值权衡（bge 加指令）：th=0.55 → 错误召回 21.4%、漏答 18.6%；th=0.60 → 错误召回 0%、漏答 38.4%。阈值无法同时兼顾。
- 分类别（bge 加指令 @10k）：person 1.0、place .923、event .917、item .769、synonym .75、vague .667、**temporal R@1 .167 / R@3 .833**（旧记忆陷阱干扰严重）。
- 分词/预计算细节：文档向量写为 float32 LE bin，应用启动可离线复用；10000 条冷启动预计算约 16–19s，可在后台低优先级完成。

**结论**：本地 bge 检索在 R@3/MRR 与延迟上明显优于关键词；但**不能单独处理时间变化（旧偏好/旧号码）与无答案判定**，必须叠加时间戳/有效性过滤、低置信阈值与云端重排兜底 → **B（本地优先、云端兜底）**。若仅做“候选召回”，可直接本地化（A 级子能力）。

### 2. 本地意图识别

测试集：`tools/phase412_intent_dataset.py` 手工构造 100 条（10 类：time/weather/alarm/reminder/memory/stop_playback/volume/chitchat/complex/unknown；含 3 条明确否定句、6 条歧义/信息不足、10 条复合指令）。训练集 277 条去重模板语料（仅用于线性分类器）。

| 方案 | 准确率 | 未知拒识率 | 否定句拒识 | 歧义拒识 | 误执行(unknown→动作) | 过度动作 | 单条耗时 |
|---|---|---|---|---|---|---|---|
| 纯规则（`TextIntent.ruleClassify`） | **0.830** | **0.778** | 0.333 | **1.00** | 2/9 | 3 | **0.045ms** |
| 关键词打分 | 0.710 | 0.778 | 0.333 | 1.00 | 2/9 | 9 | 0.155ms |
| 线性分类器（字符 1/2-gram 哈希 4096 维 softmax，348KB） | 0.810 | 0.556 | 0.000 | 0.833 | 4/9 | 5 | 0.083ms |
| bge 向量原型（75 原型，阈值 0.5） | 0.770 | 0.556 | 0.333 | 0.667 | 3/9 | 6 | 嵌入 P50 1ms/P95 2ms（加载 108ms） |
| 云端 qwen-flash | **0.860** | 0.556 | 0.333 | 0.667 | 3/9 | 8 | P50 335ms / P95 759ms |

- 云端：100 条消耗 12,473 输入 + 238 输出 token，估算 ¥0.00223；**complex 类仅 0.2**（把复合指令拆成单一意图），否定句拒识与本地一样只有 0.33。
- 设备端 `text_intent` 任务总耗时：规则 4.45ms、关键词 15.46ms、线性 8.33ms（100 条合计）。
- 线性模型在否定句上完全失效（训练语料中否定样本仅 15 条且模板单一），必须保留规则否定拦截。

**结论**：**规则为主 + 线性分类器低置信兜底 + 否定/歧义拦截**，覆盖简单意图（time/weather/alarm/reminder/memory/stop/volume）可达 A 级本地化；complex/低置信交云端兜底（B）。独立 bge 意图模型准确率低于规则且已有检索模型可复用，收益有限（C）。

### 3. 本地说话结束判断（离线回放，不替换现网链路）

数据：`tools/phase412_audio_dataset.py` 生成 228 条（complete 112、hesitant 16、think_prefix 4、incomplete 截断 96，含 15dB 噪声变体；0.3–2s 尾部静音/截断）。能量 VAD 移植自 `DesktopListener.kt`（AGC/噪声底/4 帧确认）。

| 方案 | 完整句检出率 | 未完成句抢答率 | 准确率 | 延迟/耗时 |
|---|---|---|---|---|
| 能量 VAD，固定 800ms（现网阈值） | 0.644 | 0.698 | 0.500 | 800ms 固定 |
| 能量 VAD，300/500/900/1200ms | .992/.902/.485/.455 | 1.00/.896/.427/.438 | — | 阈值越低抢答越高 |
| Silero VAD v5，固定 800ms | 0.364 | **0.260** | 0.522 | 0.188ms/32ms 窗（单条音频合计 P50 33ms）；300/500/1200ms 检出 .780/.561/.121，抢答 .667/.563/.052 |
| Smart Turn v3.2 int8，阈值 0.5 | **0.955** | 0.760 | **0.654** | 特征 122ms + 推理 31ms = 约 153ms/次；加载 218ms；模型 8.28MB |

- Smart Turn 分类别：complete 0.946（prob 均值 0.894）、hesitant 1.000（0.920）、think_prefix 1.000（0.922）、incomplete 仅 0.240（prob 均值 0.695）→ 对“截断未说完”的合成样本仍有 76% 误判结束；真实人类未完成句的韵律可能更明显，需真人录音验证（NOT TESTED）。
- 预处理已核对：设备端 80×800 log-mel 与 transformers `WhisperFeatureExtractor(chunk_length=8)` 数值误差 ≤1.2e-7（周期 Hann + 前置补零 128000 样本）；设备 ONNX 输出与 Python 参考存在小差异（0.817 vs 0.839 等），来源未最终消除，标注为待复核。
- 并发时（与 bge 4 线程同跑）Smart Turn 1 线程推理均值 70.9ms，说明多模型下延迟会翻倍。

**结论**：Smart Turn 对完整句/犹豫句明显优于固定 VAD，但 153ms 端到端决策延迟无法用于实时打断；需改为**增量 mel 特征（仅算新增 100ms 帧）+ 线程隔离**，目标 <35ms，并先影子模式采集真人数据校准阈值 → **B（暂不替换现网）**。Silero VAD 误结束低但漏检高，适合作为 VAD+KWS 门控而非唯一结束判断（B/C）。

### 4. 本地中文流式语音识别

模型（均为 sherpa-onnx 官方发布，Apache-2.0 仓库资产，SHA256 记录于 MANIFEST/下载脚本）：
- `sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23` int8（24.13MB）
- `sherpa-onnx-streaming-zipformer-small-ctc-zh-int8-2025-04-01`（25.12MB，zipformer2_ctc）

数据：78 条 8k 设备 VITS TTS 命令/句子（含 far/fast/noise10dB/noise15dB 变体）+ 14 条 16k Windows Huihui 中文语音命令。流式 100ms 分块，末尾补 500–700ms 静音（否则不出句末词）。

| 模型/线程 | 8k TTS 78 条 CER | 16k Huihui 14 条 CER | RTF mean/P95 | 首字延迟 P50 | 加载 | PSS |
|---|---|---|---|---|---|---|
| zipformer-zh-14M int8，1 线程 | .3928 | .1068（9/14 完全正确） | .0259/.0304 | 22ms | 591ms | ~29MB（进程观测） |
| zipformer-zh-14M int8，2 线程 | .3958 | — | .0277/.0319 | 23ms | 681ms | — |
| zipformer-zh-14M int8，4 线程 | .3936 | — | **.0603**/.0947（更慢） | 45ms | 650ms | — |
| **small-ctc-zh int8，2 线程** | **.3043** | **.0097（12/14 完全正确）** | **.0294**/.0344 | **18ms** | 1153ms | ~29MB |

- 14M 分条件 CER：clean_tts .422、far_gain0.22 .408、fast1.25x .367、noise10 .388、noise15 .327 → **对音频质量/带宽极其敏感**；8k VITS 的发音与频带是主要误差源，不是模型完全不可用。
- 4 线程反而比 2 线程慢一倍（小模型线程调度开销）；2 线程为最优。
- 真实麦克风/远场/真人语速：**NOT TESTED**（未使用设备麦克风采集真人授权录音）。

**结论**：**A（离线短指令）**：CTC 小模型 25MB、RTF 0.029、首字 18ms，在 16k 清晰语音上 CER 1.0%，完全满足离线命令；**B（通用本地识别）**：需补真人语音/噪声/距离实测后再决定是否替代云端实时语音识别。14M 模型被 CTC 取代（C）。

### 5. 离线常用指令（断网验证）

链路：`离线 ASR → 规则/关键词意图 → 本地工具执行器（模拟时间/闹钟/提醒/记忆保存查询/停止/音量/倒计时）→ 本地 VITS 中文 TTS`，响应 wav 写入设备 `resp_*.wav`（20 个文件 1.0MB，已核对非空）。  
断网证据：设备飞行模式开启（`airplane_mode_on=1`）下执行；bench APK 未声明 INTERNET 权限；全程无网络访问。

| 数据 | 模型 | 指令成功率 | 链路均耗时 | 说明 |
|---|---|---|---|---|
| 8k 设备 TTS 20 条（含噪声/快/远场） | 14M | 20.0%（4/20） | 270.6ms（ASR 71ms + 意图 ~0.05ms + TTS 198ms） | ASR CER 39% 主导失败 |
| 8k 设备 TTS 20 条 | CTC | 20.0%（4/20） | 282.4ms（ASR 80ms + TTS 201ms） | 同上 |
| 16k Huihui 14 条 | 14M | 85.7%（12/14） | 263.6ms | 2 条失败为 ASR 误识 + 意图规则 |
| 16k Huihui 14 条 | **CTC** | **92.9%（13/14）** | 276.7ms（ASR 77ms + TTS 198ms） | 唯一失败：“我喜欢喝什么”→ 规则正则未覆盖“喜欢喝什么” |

- 加载：ASR 约 1.2s；TTS VITS 3.3–3.8s（203.6MB，其中 `rule.far` 172MB，`model.onnx` 仅 29MB）。TTS 推理 42 句均值 229.7ms（P50 223 / P95 403ms），音频时长均 4.55s，RTF 0.052，输出 8kHz。
- 工具执行语义局限：记忆查询返回最近存储条目（未按问题类型检索），生日问题会答出“无糖豆浆”；这是 bench 模拟执行器，不代表正式记忆检索。
- KWS（现有模型 4.79MB）：16k Huihui 唤醒词正例 4 条命中 3 条（“朵朵/你好朵朵/朵朵你好呀”，TP 3/4），20 条负例零误触发（FP 0/20）；加载 560ms，解码 p95 约 7–10ms/100ms 块，命中延迟 800–1200ms。设备 8k TTS 说“朵朵你好呀”因合成发音不清（ASR 听成“好嘞/萝卜你跑”）导致 0/5，属于 TTS 音质问题而非 KWS 失效。正式应用使用 41 个唤醒词变体，本测试仅用“朵朵”单词，覆盖有限。

**结论**：**本地工具执行（A）** 可以完全不依赖云端，短指令全链路 0.28s、断网可用；**完整离线语音交互（B）** 依赖本地 TTS（203.6MB，可裁剪 `rule.far` 到约 32MB 但数字/英文归一化能力下降，需实测）。天气、复合指令在离线模式下明确返回“需联网”，不伪装成功。

### 6. 声纹识别

模型：`3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx`（26.97MB，192 维，sherpa-onnx 官方发布资产）。数据：50 条（同人 11 条含 quiet/loud/noise10/noise15/playback 变体；异人 36 条来自不同 TTS 说话人）。

| 指标 | 实测 |
|---|---|
| 加载 / 推理 | 794ms；P50 57ms / P95 74ms（mean ~68ms） |
| 同人分数 | min 0.686（noise10）；clean 0.90、loud 0.939、quiet 0.939、playback 0.79、noise15 0.772 |
| 异人分数 | max 0.628（clean）；noise10 0.237、noise15 0.272、playback 0.254、quiet 0.385 |
| 阈值 0.63 | FAR=0、FRR=0、EER=0（**仅 TTS 合成说话人，结果偏乐观**） |

**结论**：**B**。本地开销可控（27MB、~60ms/条），可做“主人问候/记忆归属提示”等便利性能力；但真人、电视、录音回放、远距离等真实攻击场景 **NOT TESTED**，禁止作为敏感操作唯一身份认证。

### 7. 本地情绪识别

数据：文本 60 条（6 类 ×10：happy/sad/angry/anxious/tired/neutral）；音频 24 条（8 句相同文本分别合成 neutral / excited_sim / tired_sim 三种韵律）。声学特征：25ms 帧 RMS dB、自相关基频、能量峰语速、停顿，P50 78ms/P95 133ms（每条约 2–7s 音频）。

| 方案 | 准确率 | 延迟/开销 | 备注 |
|---|---|---|---|
| 文本规则（沿用 PersonaEngine 关键词思路） | 0.933 | 0.005ms/条 | 0 模型、0 内存；angry 0.8、anxious 0.9、tired 0.9，其余 1.0 |
| bge 原型向量（48 原型，th=0.45） | 0.983 | 查询嵌入 P50 2ms/P95 5ms（加载 80ms） | 仅比规则 +5%，需复用 bge 模型与原型维护 |
| 云端 qwen-flash | 1.000 | P50 316ms / P95 509ms；4,668 in + 90 out token，¥0.00084/60 条 | 需联网 |
| 声学特征规则（pitch/rms，3 类） | 1.000（24 条） | 特征 P50 78ms；温度 22.4→23.1°C（+0.7°C） | **合成韵律**，阈值按类均值设定；真实情绪准确率 NOT TESTED |
| 文本+声学融合 | 0.958 | 同上 | 纯文本对同一文本的 3 种情绪上限 1/3，声学补足韵律；融合规则仍粗糙 |

**结论**：**A** 保留文本规则（几乎零成本、93%）；**C** 不为 +5% 引入 bge 情绪原型或独立情绪模型（增加复杂度与维护成本）；声学特征作为“研究候选”，待真人标注数据验证是否真的改善表情/交互体验，再决定是否进入 B。

---

## 四、统一性能评测

### 4.1 统一 Benchmark 对比表（真机 CPU；模型文件外置，不打包 APK）

| 任务 | 模型 | 大小 | 内存（PSS 观测） | 延迟（P50/P95 或均值） | 准确率 | CPU（线程/占用） | 温升 | 云端对比 | 推荐程度 |
|---|---|---|---|---|---|---|---|---|---|
| 记忆检索召回 | bge-small-zh-v1.5 int8 | 22.9MB | 加载后约 58MB（增量 +52MB） | 嵌入 2ms/2ms；点积@10k 6–17ms P50、P95 最高 73ms | R@1 .744–.802；R@3 .884–.954；MRR .800–.875 | 4 线程（2 线程单条最优 3.04ms） | +0.2°C | qwen-flash 重排 R@1 .861，320ms，¥0.0000225/次 | **B**（加时间过滤+阈值；低置信走云端） |
| 记忆检索基线 | 现有关键词（0 模型） | 0 | 极小 | 0.69 / 4.53 / 41.29ms @100/1k/10k | R@1 .744；R@3 .802 | 1 线程 | 0 | 本地免费 | 保留为快速路径（A 基线） |
| 意图识别 | 纯规则 | 0 | 极小 | 0.045ms | 0.830；拒识 .778；歧义 1.0 | 1 线程 | 0 | qwen-flash 0.86 / 335ms / ¥0.0000223/次 | **A** |
| 意图识别 | 线性分类器 | 0.35MB | 极小 | 0.083ms | 0.810；否定 0 | 1 线程 | 0 | 同上 | **B**（低置信兜底） |
| 意图识别 | bge 原型 | 复用 22.9MB | 复用 | 1–2ms | 0.770 | 4 线程 | ~0 | 同上 | **C** |
| 意图识别 | 云端 qwen-flash | 云端 | — | 335ms / 759ms | 0.860；complex 0.2 | — | — | — | **D**（仅复杂/低置信） |
| 结束判断 | 能量 VAD（现网 800ms） | 0 | 极小 | 800ms 固定 | 完整 .644 / 抢答 .698 / acc .500 | 1 线程 | 0 | 云端 smart_turn_v2 可用 | **C**（保留打断，不作唯一结束） |
| 结束判断 | Silero VAD v5 | 2.21MB | 小 | 0.188ms/32ms 窗；单条 P50 33ms | 完整 .364 / 抢答 .260 / acc .522 | 1 线程 | +0.8°C（长回放） | 同上 | **B/C**（门控用，不作结束判断） |
| 结束判断 | Smart Turn v3.2 int8 | 8.28MB | 加载后约 42MB（含进程） | 推理 31/37ms；特征 122/124ms（朴素 DFT） | 完整 .955 / 抢答 .760 / acc .654 | 1–2 线程 | +0.7°C | 云端 smart_turn_v2 | **B**（影子模式，先优化增量特征） |
| 中文流式 ASR | zipformer-zh-14M int8 | 24.13MB | ~29MB | 加载 681ms；RTF .028；首字 23ms | 8k TTS CER .395；16k Huihui CER .107 | 2 线程（4 线程更慢） | 0°C | 云端实时 ASR | **C**（被 CTC 取代） |
| 中文流式 ASR | small-ctc-zh int8 | 25.12MB | ~29MB | 加载 1153ms；RTF .029；首字 18ms | 8k TTS CER .304；16k Huihui CER .010 | 2 线程 | 0°C | 云端实时 ASR | **A（离线指令）/ B（通用）** |
| 离线指令链路 | CTC + 规则 + 本地执行 + VITS TTS | 25.1 + 203.6MB（rule.far 172MB 可裁） | 多模型加载后约 102MB | 链路均值 264–282ms（ASR 70–80ms + TTS 191–201ms） | 16k 合成语音 92.9%（13/14）；8k TTS 20% | 2–4 线程 | +0.1°C | 云端实时会话（离线不可用） | **A（工具执行）/ B（离线语音回复）** |
| 语音唤醒 | 现有 KWS zipformer | 4.79MB | 约 91MB（含进程） | 加载 560ms；解码 p95 7–10ms/块；命中 800–1200ms | 正例 3/4；负例误触 0/20 | 1 线程 | 0°C | 无（本地专属） | **A**（已集成） |
| 声纹 | campplus zh_en | 26.97MB | 未隔离（共享进程） | 加载 794ms；57/74ms | 同人 min .686 vs 异人 max .628；TTS 集 FAR/FRR 0 | 2 线程 | 0°C | 无 | **B**（仅便利性） |
| 文本情绪 | 规则 | 0 | 极小 | 0.005ms | 0.933 | 1 线程 | 0 | qwen-flash 1.0 / 316ms | **A** |
| 文本情绪 | bge 原型 | 复用 22.9MB | 复用 | 2ms | 0.983 | 4 线程 | 0°C | 同上 | **C** |
| 声学情绪 | 自研特征规则 | 0 | 极小 | P50 78ms/条 | 1.0（24 条合成 3 类）；真实 NOT TESTED | 1 线程 | +0.7°C | 无 | **C（研究）** |

补充：新增运行库 ≈ 0（复用正式工程已有 `libonnxruntime.so` 21.22MB + `libsherpa-onnx-jni.so` 6.64MB）；bench 两个 flavor APK 分别为 28.45MB（ort）与 28.83MB（sherpa），说明 ORT Java API 不额外引入大型 native；若正式工程采用 ORT Java API，仅增加少量 Java 绑定，仍需验证与现有 libonnxruntime 版本共存（NOT TESTED）。模型文件不入 APK，APK 增量按 0 计，新增存储为模型体积。

### 4.2 多模型并发（20s 压测，主线程 Choreographer 帧间隔）

| 组合 | CPU 占用 | 各模型吞吐/延迟变化 | 主线程帧率 | 内存 | 温度 |
|---|---|---|---|---|---|
| sherpa：ASR + Silero VAD + 声纹 + TTS | 591%（5.9 核） | ASR RTF .048（单跑 .029）；VAD 0.56ms/窗（单跑 0.188）；声纹 169ms（单跑 57ms）；TTS 406ms（单跑 230ms） | 59.2fps，P95 16ms，>25ms 掉帧 1 | 加载后 PSS 101.8MB，HWM 731MB | 22.9→22.8°C |
| sherpa：上述 + KWS | 686%（6.9 核） | ASR RTF .068；VAD 0.50ms/窗；声纹 168ms；TTS 347ms；KWS 6.72ms/块（20s 命中 148 次） | 59.8fps，P95 16ms，掉帧 0 | PSS 28.8MB（进程复用基线），HWM 771MB | 20.2→20.3°C |
| ort：bge（4 线程）+ Smart Turn（1 线程） | 503%（5.0 核） | bge 均值 3.90ms（单跑 3.83ms，几乎无退化）；Smart Turn 均值 70.9ms（单跑 31ms，1 线程下变慢） | 60.1fps，P95 16ms，掉帧 0 | PSS 29.3MB，HWM 350MB | 22.8→23.3°C（+0.5°C） |

- **结论**：全部模型同时跑会占满约 7 个核心（8 核机器），虽然本次主线程动画保持 60fps（P95 16ms），但 ASR/声纹/TTS 延迟明显劣化；正式集成必须做线程配额与错峰（ASR 2 + VAD 1 + KWS 1 + bge 2 + Smart Turn 1 ≤ 7 核），并避免常驻加载全部模型（TTS 按需加载）。
- 未实测组合：ASR + 语义向量、ASR + Smart Turn（两个 flavor 的 native 库未合并到同一进程）、正式应用“语音对话 + 动态表情 + 后台记忆检索”完整链路（不改正式工程）→ **NOT TESTED**；以本表 CPU/帧率数据作为容量上限参考。
- WSA：本阶段未执行（正式 jniLibs 仅 arm64-v8a，无 x86_64 sherpa native）；所有性能与准确率结论均来自 vivo 真机，WSA 功能验证标记 **NOT TESTED**。

---

## 五、成本收益分析（基于实测，不夸大）

### 5.1 三类任务占比（按典型使用频率估算，假设值需用线上日志校准）

| 类别 | 说明 | 估算占比（假设） | 可节省的云端部分 |
|---|---|---|---|
| A. 本地完全离线执行 | 短指令：时间/闹钟/提醒/倒计时/停止/音量/记忆保存与查询（本地 ASR + 规则意图 + 本地执行 + 本地 TTS） | 约 30–40% 的语音轮次 | 整轮云端 Realtime 输入/输出 token（仅当用户处于离线或选择离线模式时） |
| B. 本地处理但仍用云端语音 | 记忆检索 bge 召回、意图预判、Smart Turn 结束判断：云端实时语音会话仍在 | 其余语音轮次的 50–70% | 仅节省记忆重排等子调用（qwen-flash 约 140 token/次）；**不节省整轮实时语音费用**；意图本地化不直接省钱（P4.0 已记录每轮仍会重发约 1k 输入 token 系统提示） |
| C. 必须云端 | 开放聊天、复合指令、实时天气/搜索、记忆整理、长文本理解 | 约 40–60% 轮次 | 0 |

### 5.2 费用估算（公开单价近似值，非账户账单）

- qwen-flash 对照调用（本阶段全部云端测试）：意图 100 条 12,473+238 token ≈ ¥0.00223；情绪 60 条 4,668+90 token ≈ ¥0.00084；记忆重排 100 条 14,011+100 token ≈ ¥0.00225；**合计约 ¥0.0053**，无压力测试、无付费批量调用。
- 若离线短指令替代云端 Realtime 轮次（按 qwen-audio-3.1-realtime-flash 公开价 1.5/6/4.5/12 元/百万 token 粗估，每轮 3s 输入音频 + ~1k 文本 + 2s 输出音频，单轮约 0.001–0.002 元）：
  - 每天 10 次离线短指令 → 节省约 **0.01–0.02 元/天 ≈ 0.3–0.6 元/月**；
  - 本地记忆重排替代云端重排（5 次/天）→ 700 token/天 ≈ **0.0001 元/天（可忽略）**；
  - 本地 Smart Turn/意图若减少 20% 的误触发/空转轮次（P4.0 记录每次 `follow_up_timeout` 约 1k 输入 token）→ 约 **0.006 元/天 ≈ 0.18 元/月**。
- **结论**：在当前使用量级下，本地化的主要收益是**离线可用性、隐私（音频/记忆不出设备）、延迟（意图 0.05ms vs 335ms、记忆检索 2ms vs 320ms、离线链路 0.28s vs 云端 1–2s）与减少误触发轮次**，直接费用节省预计每月 **< 1 元**；不应以“省钱”作为引入大模型的理由。

### 5.3 额外资源代价

- 存储（全部候选）：bge 22.9 + Smart Turn 8.3 + CTC ASR 25.1 + 声纹 27.0 + Silero 2.2 + KWS 4.8 + VITS TTS 203.6（或裁剪 `rule.far` 后约 32MB）≈ **294MB（含完整 TTS）/ 122MB（裁剪 TTS）**。
- 内存：加载全部模型并发时 PSS 约 102MB（sherpa 四模型）+ 29MB（ort 两模型），HWM 最高 771MB；单独 bge 增量约 52MB，单模型 ASR/CTC 约 29MB。
- CPU：满载并发 5.9–6.9 核；建议常驻只保留 KWS+VAD（≈1–2 核），bge/ASR/TTS 按需加载并设线程上限。
- 耗电：设备全程充电，无法测真实耗电趋势 → **NOT TESTED**；仅记录电池温度变化 ≤ +0.8°C（短时任务）。
- 等待时间：离线短指令 0.28s；bge 检索 2ms + 点积 6–17ms；Smart Turn 153ms（优化目标 <35ms）；云端对照 320–759ms。

---

## 六、最终输出（6 项）

### 1. 最推荐的本地模型组合

- **常驻轻量层**：现有 KWS（4.8MB，已有）+ Silero VAD v5（2.2MB，替代/补充能量 VAD 门控）+ 规则意图（0 模型）+ 线性意图兜底（0.35MB）。
- **按需本地层**：中文流式 small-CTC ASR（25.1MB）+ 本地工具执行器 + 本地 VITS TTS（203.6MB，仅离线语音回复时按需加载；可先裁剪 `rule.far` 评估）。
- **本地优先 + 云端兜底层**：bge-small-zh-v1.5 int8（22.9MB，记忆召回；叠加时间有效性/旧记忆过滤、置信度阈值，低置信交 qwen-flash 重排）。
- **影子验证层**：Smart Turn v3.2 int8（8.3MB，优化增量特征后影子模式采集真人数据）。
- 声纹 campplus（27MB）与声学情绪特征作为可选研究项，不进入主链路。

### 2. 按实际使用频率估算的本地化比例

- 按“语音轮次”估算（假设值，需线上日志校准）：**完全离线可完成约 30–40%**（短指令/记忆保存查询/停止/音量/时间）；**本地预处理但仍用云端语音约 30–40%**（记忆召回/意图预判/结束判断）；**必须云端约 30–40%**（开放对话/复杂指令/实时信息/记忆整理）。
- 若仅按“调用云端 qwen-flash 的检索重排”统计：本地 bge 可覆盖 **约 70–80%** 的重排请求（高置信直接返回），剩余 20–30% 低置信/时间冲突交云端。

### 3. 预计节省的模型调用费用

- 直接云端费用节省：**约 0.3–0.8 元/月**（按每天 10 次离线短指令 + 减少 20% 误触发轮次估算，单价取公开价近似值）。
- 本阶段对照测试实际支出约 **¥0.0053**（100+60+100 条 qwen-flash 调用）。
- 主要价值不在费用：离线可用、隐私、延迟（毫秒级本地 vs 数百毫秒云端）。

### 4. 手机资源占用变化（若全部集成）

- 存储：+294MB（含完整 TTS）/ +122MB（裁剪 TTS）；不含 TTS 约 +88MB（bge+Smart Turn+CTC+声纹+Silero+KWS）。
- 内存：常驻 KWS+VAD 约 <10MB 增量；按需加载 bge/CTC/TTS 并发时 PSS 约 +100–130MB，HWM 最高约 770MB（bench 观测）。
- CPU：常驻 1–2 核；全并发最高 6.9 核（8 核机器会挤占动画/音频线程）；需线程配额与错峰。
- 温度/耗电：短任务电池温度 +0–0.8°C；**真实耗电/长时温升 NOT TESTED**（测试时设备充电中）。

### 5. 正式集成的开发顺序

1. **记忆检索本地化（收益最高、风险最低）**：引入 bge-small-zh int8（22.9MB，外置或首次启动下载校验），加时间有效性/旧记忆过滤与置信度阈值；低置信/时间冲突调用 qwen-flash 重排；离线可降级为关键词 + 本地向量。
2. **离线短指令链路**：接入 small-CTC ASR（25.1MB）+ 规则/线性意图 + 现有工具执行器；先支持时间/闹钟/提醒/倒计时/停止/音量/记忆保存查询；补规则缺口（如“喜欢喝什么”）；TTS 先用系统/云端或裁剪版 VITS，按存储评估。
3. **资源与线程治理**：KWS/VAD 常驻，ASR/bge/TTS 按需加载；线程配额 ASR 2 + VAD 1 + KWS 1 + bge 2 + Turn 1 ≤ 7 核；实测正式应用动画/音频采集/实时语音。
4. **Smart Turn 影子模式**：优化增量 mel 特征（目标 <35ms/次），在正式语音链路旁路记录决策与真人结束点，校准阈值后再灰度替换 800ms 固定 VAD。
5. **情绪**：保留文本规则，采集真人标注语音验证声学特征后再决定是否加入表情联动；不引入独立情绪模型。
6. **声纹**：仅做个性化问候/记忆归属提示，明确不作为敏感操作认证。

### 6. 尚未实测与需要真人参与的项目（全部标注 NOT TESTED）

- **真人语音 ASR**（不同距离/语速/噪声/外放扬声器/数字时间地名）：NOT TESTED（当前仅 8k 设备 VITS、16k Huihui 合成语音；8k TTS 与 16k 结果差异巨大，必须真人实测）。
- **真实环境声纹**：其他真人说话人、电视声、录音回放攻击、不同距离/音量下的 FAR/FRR/EER：NOT TESTED（当前仅 TTS 说话人）。
- **真实情绪识别准确率**：无标注真人情绪语音；声学特征仅合成韵律 3 类：NOT TESTED。
- **耗电趋势与长时温升**：设备全程充电，无法测耗电：NOT TESTED；温度仅短时电池温度 ±0.8°C。
- **冷启动/热启动**：仅测单次进程内模型加载耗时，未区分首次冷启动（page cache 未命中）与热启动：部分 NOT TESTED。
- **硬件加速**：设备无 NPU/NNAPI 服务与 Java API，ORT NNAPI 实测无加速证据；Vulkan/WebGPU 未测：NOT TESTED/不可用。
- **正式应用集成影响**：实时语音、音频采集、动画帧率、已有用户数据兼容性：仅 bench 模拟，正式集成后需重测：NOT TESTED。
- **WSA 功能验证**：未执行（无 x86_64 sherpa native）：NOT TESTED。
- **KWS 全词表**：仅测“朵朵”单词，正式应用 41 变体未纳入：部分 NOT TESTED。
- **Smart Turn 数值对齐**：设备 ONNX 与 Python 参考存在 0.02–0.08 概率差异，mel 特征已核对误差 ≤1.2e-7，差异来源待复核。
- **复合指令与多模型**：ASR+bge、ASR+Smart Turn 同进程并发未测（native 库未合并）；以 sherpa/ort 两组并发数据作容量参考。

---

## 七、证据与复现

- 原始结果：`artifacts/phase4_12/results/*.json`（每个结果含 `_meta`：设备、spec、tag、电池温度前后快照）。
- 汇总数据：`artifacts/phase4_12/summary_embed.json`、`summary_intent.json`、`summary_audio.json`、`summary_offline.json`、`summary_emotion.json`、`report_data.json`。
- 测试数据：`artifacts/phase4_12/{embed,intent,emotion,audio}/`；模型清单与 SHA256：`bench/models/MANIFEST.json`。
- 自动化脚本：`tools/phase412_*.py`（bench 驱动、数据生成、评测、报告汇总）；bench 源码：`bench/app/src/{main,sherpa,ort}/java/com/deskpet/bench/`。
- 正式工程未被修改；bench 包独立安装（`com.deskpet.bench.sherpa` / `com.deskpet.bench.ort`），模型不进入正式 APK；测试结束已恢复设备飞行模式为关闭。
