# 本地离线语音唤醒（Phase 3.1）

代码：`platform/wakeword/WakeWordEngine.kt`、`voice/VoiceSession.kt`、资源 `assets/kws/`、原生库 `jniLibs/{arm64-v8a,x86_64}`、`libs/sherpa-onnx-classes.jar`

## 1. 方案

- 引擎：sherpa-onnx v2.0.4 KeywordSpotter（JNI），完全本地推理，无需网络、无费用。
- 模型：`sherpa-onnx-kws-zipformer-wenetspeech-3.3M-2024-01-01` int8（encoder/decoder/joiner + tokens）。
- **Phase 9.9 正式环境仅两个唤醒词：「你好朵朵」「朵朵你好」**，统一在 `WakeWordEngine.OFFICIAL_WAKE_KEYWORDS_PINYIN`。
- 单独的「朵朵」「小朵」「Hello朵朵」「哈喽朵朵」「你好呀朵朵」等旧说法不再触发回答、上传云端或记录聊天。
- 对「哈喽/哈啰/哈罗/嗨喽朵朵」「你好呀朵朵」使用完整短语的本地负样本路径（内部 `__REJECT_*` 标签），解决与「你好朵朵」的近音误判；负样本不含单独「朵朵」，不会抢先屏蔽「朵朵你好」，也不会进入用户可见词表。
- 资源 `assets/kws/keywords.txt` 仅保留一条长词占位：sherpa-onnx 要求 `keywordsFile` 非空，且 `createStream(keywordsPinyin)` 会把传入词表追加到文件词表后面。生效词表以 `WakeWordEngine.DEFAULT_KEYWORDS_PINYIN` 为准。
- 活跃路径：保留既有 `maxActivePaths=64`，不为词表缩减额外改变解码行为。
- 采集：16kHz 单声道 PCM16，100ms 一帧；支持自然语速、变调、合理停顿及唤醒词后直接携带问题。
- 阈值/得分：默认 `keywordsThreshold=0.25`、`keywordsScore=1.5`；负样本路径使用独立 `#0.20`。实测单纯提高阈值或 score 不能兼顾正词召回与近音拒绝，因此不采用全局高阈值。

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

## 4.1 历史：Phase 9.9 前口语唤醒词 / 结束语丰富验证（2026-12-22）

- 词表：`wake words` 返回 `count=41`，`desktop_same=true`；全部 token 均通过 `assets/kws/tokens.txt` 校验。
- WSA TTS WAV 回归（79 条）：41 条唤醒词、由基础词覆盖的「朵朵朵朵/小朵朵/朵朵乖」、6 条自然句（朵朵今天天气怎么样/现在几点了/我回来了/你在干什么/明天会下雨吗/帮我定个闹钟）、5 条上下文句、英文 hello + 朵朵（Zira「hello」拼接 Huihui「朵朵」，含无间隔/100ms 间隔）全部命中；14 条负例中 13 条拒绝（今天天气怎么样/法国/女儿/你好小七/小爱同学/早安/多多关照/云朵很多/一朵花/躲起来/夺目/许多东西/很多很多/花朵/躲躲藏藏/这件事很多/云朵等），仅「多多益善」仍误命中「朵朵」。
- vivo 真机（10AD141NKB0011G，arm64）：`wake_loaded=true`；关键 TTS 检测：英文 hello + 朵朵→小朵、Hello朵朵→朵朵、小朵朵→小朵、哈喽朵朵→哈罗朵朵、朵朵在吗→朵朵、朵朵今天天气怎么样→朵朵；「多多关照/云朵很多/今天天气怎么样/hello 单独」均拒绝；「多多益善」仍误命中。
- 推理耗时：WSA 日志 `KWS_FILE ... elapsed_ms` 约 80–180ms/条（音频 1.4–2.1s，远快于实时）。
- 真人远场口述 41 个唤醒词：NOT TESTED（需用户在 vivo 上实际口述确认；TTS 音源回归已通过）。

## 5. 自定义唤醒词

- 支持在 `WakeWordEngine.keywordsPinyin` 替换拼音关键词（格式：声母/韵母空格分隔，多词用 `/` 分隔，`@` 后为显示文本，可选 `#阈值`）。
- 调试命令 `wake kwsraw <相对 files 路径> <关键词串 Base64(UTF-8)>` 可在不重编译的情况下验证自定义词表/阈值；`wake kws <路径> [test|desk|<score>]` 用当前默认/桌面词表检测 WAV；`playback close detect <路径>` 用 stable 关闭口令词表检测。
- 注意 `assets/kws/keywords.txt` 必须保留至少一条合法关键词（当前为长词占位），传入 `createStream` 的关键词会追加到文件词表之后。
- 当前设置页提供开关、阈值、得分；自定义中文词转拼音尚未提供图形化配置，可通过代码/后续配置项扩展。英文 hello 当前由中文音译（哈喽/哈啰/哈罗/嗨喽）与「朵朵」句中匹配覆盖；后续可评估 `sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20` 原生中英模型。

## 6. 结束语 / 关闭词

代码：`VoiceSession.isEndPhrase`（`END_PHRASES_EXACT` + `END_PHRASES_CONTAINS`）。

- 归一化：trim、转小写（英文）、去首尾中英文标点；剥离句首/句尾称呼（朵朵/小朵朵/小朵/朵儿）与句末语气词（吧/啦/呀/啊/哦/哈/嘛/咯/喽/呢）后再匹配，因此「朵朵，安静」「好了朵朵」「朵朵你先停一下」「晚安啦」都能识别。
- 短词/易误触发词仅整句精确匹配：`停/停下/停止/停一下/够了/可以了/行了/好了/挂了/睡/休息/退下/安静/安静点/安静一点/明天见/回头见/下次聊/改天聊/再会/回见/好梦/先挂了/一边去/bye/stop/quiet` 等；避免「帮我停一下闹钟」「好了帮我查天气」「可以了吗」「银行了」「明天见客户」「安静的音乐」误结束。
- 长短语/明确语义允许句中包含：`拜拜/再见/晚安/不聊了/不想聊了/结束聊天/结束对话/先这样/没事了/退下吧/闭嘴/别说了/不用了/走开/别吵/我走了`，以及新增的 `结束吧/就这样吧/我要走了/先走了/早点休息/跪安吧/休息吧/你先休息/你可以休息了/休息一下/先忙吧/先忙去吧/去忙吧/你忙吧/你忙你的/你可以走了/不打扰你/不打扰了/别说话/别讲话/不要说话/不要说了/别念了/住口/安静一下/安静一会/安静会儿/别烦我` 和英文 `bye bye/bye-bye/byebye/goodbye/good-bye/good night/goodnight/see you/shut up`。
- 验证：WSA 120 正例 + 34 反例全过；vivo 54 正例 + 27 反例全过（`voice endphrase` 调试命令）。

## 7. Phase 9.9 严格唤醒与宽松关闭（2026-12-29）

- 正式词只有「你好朵朵」「朵朵你好」；完整近音旧词使用内部负样本路径，不进入用户词表。待机强制本地 KWS，旧 DESKTOP/语义门控配置一次性迁移关闭，15 秒连续交流，非必要主动语音关闭但保留后台思考与表情。
- PAUSE/END/QUIET 仍由本地 `classifyUserCommand` 分类，不增加逐轮模型调用。新增「让我想想」「你先闭嘴吧」及长句/否定/引用回归；`tools/phase96/p960_classify.py` 64/64 PASS。
- QUIET 立即屏蔽新回答，但允许当前已排队句子自然播完后进入安静，12 秒兜底；闹钟、次日 07:00 恢复、持久化、两个正式词和真实触摸恢复均保留。
- stable 活跃会话复用同一麦克风 PCM 连续运行本地关闭 KWS，不新增云端上行。外部「闭嘴/别说了」直接关闭；当前回答文本包含同一关闭词时判为自身复述并拒绝候选。NCC 仅作辅助，不作为外部人声的严格门限。
- 离线/Mock：正式词 9/9；旧变体/聊天/历史新闻视频 15 条零误唤醒；连续交流、15 秒超时、PAUSE/END/QUIET 7/7；安静/闹钟/次日/真实触摸 Mock 7/7；安静零后台 7/7。
- 物理播放：小爱音箱预热后，独立真机raw正式词/负例 7/7；stable 播放期两个关闭口令均进入安静，自身复述文本拒绝有证据。自身回声 NCC 拒绝分支无候选，NOT TESTED。
- 真机最终配置：`wake=true / desktop=false / follow_up=15s / natural_mic / stable / proactive_voice=false / proactive_enabled=true / proactive_expression=true / quiet=false`。真人近远场、真实云端对话、连续窗口内旁人语音干扰仍为 NOT TESTED。
- 复现：`python tools/phase99/p990_accept.py --suite all`；`python tools/phase99/p991_physical.py --suite wake`；`python tools/phase99/p991_physical.py --suite close`。物理脚本先预热音箱和一条音频链路，不计分，结束后恢复音量与配置。
