# 本地离线语音唤醒（Phase 3.1）

代码：`platform/wakeword/WakeWordEngine.kt`、`voice/VoiceSession.kt`、资源 `assets/kws/`、原生库 `jniLibs/{arm64-v8a,x86_64}`、`libs/sherpa-onnx-classes.jar`

## 1. 方案

- 引擎：sherpa-onnx v2.0.4 KeywordSpotter（JNI），完全本地推理，无需网络、无费用。
- 模型：`sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01` int8（encoder/decoder/joiner + tokens）。
- 口语唤醒词表：41 条，统一在 `WakeWordEngine.DEFAULT_KEYWORDS_PINYIN`，`DESKTOP_KEYWORDS_PINYIN` 复用同一份；DESKTOP 称呼词门控与普通离线唤醒都覆盖同一批口语说法，只有命中称呼才建立云端会话。
  - 基础词「朵朵」带 `#0.58` 单关键词阈值（其余完整短语走全局 `keywordsThreshold=0.25`）；KWS 可在句中匹配，因此任意含「朵朵」的说法（如「哈喽朵朵今天天气怎么样」「朵朵帮我查一下天气」）都能命中。
  - 覆盖：朵朵、朵朵变调（`d uó d uǒ`，三声连读）、小朵、你好朵朵、你好呀朵朵、嗨朵朵、嘿朵朵、喂朵朵、喂你好朵朵、哈喽/哈啰/哈罗/嗨喽朵朵（英文 hello 音译）、早上好/下午好/晚上好朵朵、朵朵早上好/下午好/晚上好、朵朵在吗/在不在/在干嘛/在哪儿、朵朵听得到吗/朵朵你能听到吗、朵朵醒醒/起床/起床啦/过来/快醒醒/快出来/帮我/听我说/理理我/陪我/抱抱/叫我/宝贝/你好/你好呀、亲爱的朵朵。
  - 「朵朵朵朵」「小朵朵」「朵朵乖」等不单列关键词，由「朵朵/小朵」句中匹配覆盖；实测单列会与「多多关照/云朵很多」等近音词误触发，并在 arm64 真机上干扰英文 hello 前缀场景。
- 资源 `assets/kws/keywords.txt` 仅保留一条长词占位（`朵朵你好呀`）：sherpa-onnx 要求 `keywordsFile` 非空，且 `createStream(keywordsPinyin)` 会把传入词表**追加**到文件词表后面；若文件放全量词表会重复叠加并干扰活跃路径。生效词表以 `WakeWordEngine.DEFAULT_KEYWORDS_PINYIN` 为准。
- 活跃路径：`maxActivePaths=64`（适配 41 个变体词，避免不同起始音节与短词互相竞争被剪枝）。
- 采集：16kHz 单声道 PCM16，100ms 一帧，`VOICE_COMMUNICATION` 音源 + 与聊天一致的软件增益（上限 8x，适配远场小音量）。
- 阈值/得分：默认 `keywordsThreshold=0.25`、`keywordsScore=1.5`，可在设置页调整（单关键词 `#0.58` 优先于全局阈值）。

## 2. 与云端会话的衔接

1. 待机：仅本地唤醒引擎运行，不连接云端，不缓存唤醒前音频。
2. 命中唤醒词：进入 `WAKE_DETECTED`，引擎进入 handoff 模式，**只缓存唤醒之后**的 PCM（上限 3 秒）。
3. 云端会话就绪（`onReady`）：先停本地唤醒引擎（释放麦克风），取出缓存 PCM 按 20ms 分片补发，再开启正常上传 → 避免「唤醒后立刻说话」首句被截断。
4. 回答结束进入 `FOLLOW_UP`（默认 30s）连续交流窗口，期间无需重复唤醒；窗口内说话或打断直接继续。
5. 连续交流超时 / 60s 无有效交互 / 用户结束 / 网络失败 / 离开前台 → 断开云端，回到本地唤醒监听。

## 3. 生命周期与降级

- 回到前台且开启唤醒、未进隐私模式、有麦克风权限 → 启动监听；离开前台/隐私模式 → 立即停止。
- 麦克风权限缺失、模型加载失败、采集失败 → 记录 `WAKE_ERROR`，状态回到 IDLE，触摸启动仍可用（不阻塞聊天）。
- 引擎异常退出：不影响主界面与手动对话；重启 APP 或切换设置后恢复。
- 连续重复唤醒：1.5s 冷却；会话期间唤醒引擎停止，不会用自己的声音唤醒自己。

## 4. 验证记录（WSA，2026-12-20）

| 项 | 结果 | 证据 |
|---|---|---|
| 模型加载 + JNI | PASS | `WAKE_MODEL_LOADED`、`WAKE_READY`（WSA x86_64） |
| 模型推理（sherpa 官方测试 wav） | PASS | `KWS_FILE 3.wav keyword=法国`、`4.wav keyword=女儿`、`6.wav keyword=见面会` |
| 「小七小七」「你好小七」推理 | PASS | Windows 中文 TTS 合成 16k 单声道 WAV 喂同一模型，分别命中 `小七小七`、`你好小七` |
| 唤醒→会话→缓存衔接→连续交流→超时→恢复监听 | PASS | `voice wake mock`：`WAKE_HANDOFF` → `WAKE_PREBUFFER bytes=44800 ms=1400` → `FOLLOW_UP` → `FOLLOWUP_TIMEOUT` → `WAKE_LISTENING` |
| 真实麦克风真人说唤醒词 | NOT TESTED（WSA 无真实远场拾音；需 vivo 真机验收） | 见 REAL_DEVICE_CHECKLIST.md |

## 4.1 口语唤醒词 / 结束语丰富验证（2026-12-22）

- 词表：`wake words` 返回 `count=41`，`desktop_same=true`；全部 token 均通过 `assets/kws/tokens.txt` 校验。
- WSA TTS WAV 回归（79 条）：41 条唤醒词、由基础词覆盖的「朵朵朵朵/小朵朵/朵朵乖」、6 条自然句（朵朵今天天气怎么样/现在几点了/我回来了/你在干什么/明天会下雨吗/帮我定个闹钟）、5 条上下文句、英文 hello + 朵朵（Zira「hello」拼接 Huihui「朵朵」，含无间隔/100ms 间隔）全部命中；14 条负例中 13 条拒绝（今天天气怎么样/法国/女儿/你好小七/小爱同学/早安/多多关照/云朵很多/一朵花/躲起来/夺目/许多东西/很多很多/花朵/躲躲藏藏/这件事很多/云朵等），仅「多多益善」仍误命中「朵朵」。
- vivo 真机（10AD141NKB0011G，arm64）：`wake_loaded=true`；关键 TTS 检测：英文 hello + 朵朵→小朵、Hello朵朵→朵朵、小朵朵→小朵、哈喽朵朵→哈罗朵朵、朵朵在吗→朵朵、朵朵今天天气怎么样→朵朵；「多多关照/云朵很多/今天天气怎么样/hello 单独」均拒绝；「多多益善」仍误命中。
- 推理耗时：WSA 日志 `KWS_FILE ... elapsed_ms` 约 80–180ms/条（音频 1.4–2.1s，远快于实时）。
- 真人远场口述 41 个唤醒词：NOT TESTED（需用户在 vivo 上实际口述确认；TTS 音源回归已通过）。

## 5. 自定义唤醒词

- 支持在 `WakeWordEngine.keywordsPinyin` 替换拼音关键词（格式：声母/韵母空格分隔，多词用 `/` 分隔，`@` 后为显示文本，可选 `#阈值`）。
- 调试命令 `wake kwsraw <相对 files 路径> <关键词串 Base64(UTF-8)>` 可在不重编译的情况下验证自定义词表/阈值；`wake kws <路径> [test|desk]` 用当前默认/桌面词表检测 WAV。
- 注意 `assets/kws/keywords.txt` 必须保留至少一条合法关键词（当前为长词占位），传入 `createStream` 的关键词会追加到文件词表之后。
- 当前设置页提供开关、阈值、得分；自定义中文词转拼音尚未提供图形化配置，可通过代码/后续配置项扩展。英文 hello 当前由中文音译（哈喽/哈啰/哈罗/嗨喽）与「朵朵」句中匹配覆盖；后续可评估 `sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20` 原生中英模型。

## 6. 结束语 / 关闭词

代码：`VoiceSession.isEndPhrase`（`END_PHRASES_EXACT` + `END_PHRASES_CONTAINS`）。

- 归一化：trim、转小写（英文）、去首尾中英文标点；剥离句首/句尾称呼（朵朵/小朵朵/小朵/朵儿）与句末语气词（吧/啦/呀/啊/哦/哈/嘛/咯/喽/呢）后再匹配，因此「朵朵，安静」「好了朵朵」「朵朵你先停一下」「晚安啦」都能识别。
- 短词/易误触发词仅整句精确匹配：`停/停下/停止/停一下/够了/可以了/行了/好了/挂了/睡/休息/退下/安静/安静点/安静一点/明天见/回头见/下次聊/改天聊/再会/回见/好梦/先挂了/一边去/bye/stop/quiet` 等；避免「帮我停一下闹钟」「好了帮我查天气」「可以了吗」「银行了」「明天见客户」「安静的音乐」误结束。
- 长短语/明确语义允许句中包含：`拜拜/再见/晚安/不聊了/不想聊了/结束聊天/结束对话/先这样/没事了/退下吧/闭嘴/别说了/不用了/走开/别吵/我走了`，以及新增的 `结束吧/就这样吧/我要走了/先走了/早点休息/跪安吧/休息吧/你先休息/你可以休息了/休息一下/先忙吧/先忙去吧/去忙吧/你忙吧/你忙你的/你可以走了/不打扰你/不打扰了/别说话/别讲话/不要说话/不要说了/别念了/住口/安静一下/安静一会/安静会儿/别烦我` 和英文 `bye bye/bye-bye/byebye/goodbye/good-bye/good night/goodnight/see you/shut up`。
- 验证：WSA 120 正例 + 34 反例全过；vivo 54 正例 + 27 反例全过（`voice endphrase` 调试命令）。
