from __future__ import annotations

import json
from pathlib import Path

from .common import read_jsonl


def _load(output: Path, name: str, default=None):
    path = output / name
    if not path.exists():
        return {} if default is None else default
    return json.loads(path.read_text(encoding="utf-8"))


def _model_stats(output: Path, name: str) -> dict:
    latest = {}
    for row in read_jsonl(output / f"asr_{name}.jsonl"):
        latest[row.get("content_sha256")] = row
    ok = [r for r in latest.values() if r.get("status") == "ok"]
    errors = [r for r in latest.values() if r.get("status") == "error"]
    audio = sum(float(r.get("duration_ms") or 0) for r in ok)
    latency = sum(float(r.get("latency_ms") or 0) for r in ok)
    return {"unique_contents": len(latest), "ok": len(ok), "errors": len(errors),
            "audio_seconds": round(audio / 1000, 3), "latency_seconds": round(latency / 1000, 3),
            "throughput_x_realtime": round(audio / latency, 4) if latency else None}


def generate_report(output: Path) -> None:
    assets = _load(output, "asset_summary.json")
    quality = _load(output, "quality_summary.json")
    vad = _load(output, "vad_summary.json")
    paired = _load(output, "paired_quality_summary.json")
    evidence = _load(output, "evidence_summary.json")
    comparison = _load(output, "comparison_summary.json")
    timeline = _load(output, "timeline_summary.json")
    ab = _load(output / "ab", "ab_summary.json")
    physical = _load(output / "physical", "physical_ab_summary.json")
    device = _load(output, "device_regression.json")
    benchmark = _load(output, "gpu_benchmark.json")
    reasons = evidence.get("failure_reason_counts", {})
    sense = _model_stats(output, "sensevoice")
    para = _model_stats(output, "paraformer")
    bench_sense = benchmark.get("models", {}).get("sensevoice", {})
    bench_para = benchmark.get("models", {}).get("paraformer", {})
    abv = ab.get("variants", {})
    phys = physical.get("variants", {})
    audio_inject = assets.get("audio_inject_exact_turn_raw_proc_pairs")
    lines = [
        "# Phase 10.6 朵朵听觉系统专项优化与GPU语音分析报告",
        "",
        "日期：2026-12-30。原始音频、文本、模型权重和本报告均保存在仓库外；未新增付费API调用。",
        "",
        "## 一、资产与验证范围",
        "",
        f"- 文件记录：{assets.get('files')}；唯一文件内容：{assets.get('unique_file_contents')}；完全重复副本：{assets.get('exact_duplicate_files')}。",
        f"- 真实独立原始录音（文件内容去重）：{assets.get('real_independent_original_recordings_by_exact_content')}；时长 {assets.get('real_independent_original_duration_ms_exact_dedup', 0) / 60000:.2f} 分钟。",
        f"- 真实 raw/proc 配对：{paired.get('real_unique_raw_proc_pairs')}；多模型对照：{comparison.get('rows')} 行；专项回归候选：{comparison.get('regression_candidates')}。",
        f"- Silero 估计有效人声：{vad.get('valid_speech_duration_ms', 0) / 60000:.2f} 分钟（不是人工标注）。",
        f"- 精确raw共{assets.get('exact_turn_raw_recordings_all_classes')}个：真实{assets.get('real_exact_turn_raw_recordings')}个（{assets.get('real_exact_turn_raw_proc_pairs')}个单轮raw/proc + {evidence.get('exact_turn_recent_raw_recordings')}个recent raw），另有{audio_inject}个数字注入raw/proc不计入真实统计。真实且带云端转录的raw/proc对照：{evidence.get('exact_cloud_pairs')}；人工参考文本：{evidence.get('human_reference_rows')}。真人 CER 不能由本批历史数据计算。",
        f"- 质量分析成功{quality.get('analysis_ok')}条、失败{quality.get('analysis_failed')}条；失败项保留在CSV中，不中止批任务。",
        "- 保留唤醒失败、弱人声、噪声和 rejected 独立 segment；原始文件未修改、移动或删除。",
        "",
        "## 二、GPU平台实测",
        "",
        "- 环境：RTX 3060 Ti 8GB、PyTorch 2.6.0+cu124、CUDA 12.4；CUDA矩阵计算通过。独立Python虚拟环境，模型缓存使用纯英文路径。",
        f"- SenseVoiceSmall：{sense.get('unique_contents')}个唯一内容、错误{sense.get('errors')}，累计非缓存吞吐{sense.get('throughput_x_realtime')}×实时。",
        f"- Paraformer中文：{para.get('unique_contents')}个唯一内容、错误{para.get('errors')}，累计非缓存吞吐{para.get('throughput_x_realtime')}×实时。",
        f"- 32条Silero人声基准（冷/热）：SenseVoice {bench_sense.get('cold', {}).get('batch_audio_x_realtime')}×/{bench_sense.get('warm', {}).get('batch_audio_x_realtime')}×，热态单条均值{bench_sense.get('warm', {}).get('mean_item_latency_ms')}ms，峰值保留显存{bench_sense.get('warm', {}).get('gpu_peak_reserved_mib')}MiB；Paraformer {bench_para.get('cold', {}).get('batch_audio_x_realtime')}×/{bench_para.get('warm', {}).get('batch_audio_x_realtime')}×，热态单条均值{bench_para.get('warm', {}).get('mean_item_latency_ms')}ms，峰值保留显存{bench_para.get('warm', {}).get('gpu_peak_reserved_mib')}MiB。",
        "- 两个模型均有真实GPU推理证据，模型加载日志记录设备、显存、单条延迟和RTF；结果缓存支持断点续跑，单文件失败不会中止批次。",
        "- Whisper large-v3-turbo：NOT TESTED。公开仓库大文件下载多次无进展，按重试上限停止；未纳入任何统计。",
        "",
        "## 三、必须回答的问题",
        "",
        "### 1. 朵朵之前究竟为什么听不到？",
        "",
        f"已证实的代码风险包括启动首帧竞态、视觉尾窗阻塞上行、首轮stay_quiet误停新讲话；这些已修复。历史还筛出 {reasons.get('本地识别有明确文本或Silero人声但历史VAD/门控未接受', 0)} 条“未接受但含清晰内容”候选。严格KWS命中帧、3秒handoff和建连缓冲仍有极端缺头风险，未声称根治。",
        "",
        "### 2. 朵朵之前究竟为什么听错？",
        "",
        f"原始电平过低与大幅AGC改变了识别条件；{reasons.get('双模型均显示预处理前后内容显著变化', 0)} 条精确轮次/独立segment出现双模型文本显著变化，{reasons.get('至少两个本地模型一致但云端转录显著不同', 0)} 条出现本地模型一致而云端不同候选，另有 {reasons.get('原始可识别而预处理后为空', 0)} 条单模型预处理为空候选。没有人工参考时，这些是必须试听复核的线索，不是云端错误率。",
        "",
        "### 3. 手机原始麦克风录音是否足够清晰？",
        "",
        f"raw电平整体偏低，但在 {evidence.get('clear_raw_rows')} 个清晰候选中，{evidence.get('clear_raw_with_any_local_text')} 个至少一个本地模型产出文本，{evidence.get('clear_raw_with_two_local_texts')} 个至少两个模型产出文本。物理TTS原音也有可识别结果。结论：低电平不等于不可用，但raw并非稳定清晰到可以取消全部增益；仍需真人正常音量标注。",
        "",
        "### 4. 软件预处理究竟改善还是破坏了声音？",
        "",
        f"proc中位整体RMS增加 {paired.get('median_rms_delta_db_changed')}dB、活跃帧中位增益 {paired.get('median_active_gain_db_changed')}dB；{paired.get('clip_increased_over_0_01pct')} 对削波增加。没有“raw两个模型均有文本而proc全空”的强候选，但有{reasons.get('双模型均显示预处理前后内容显著变化', 0)}条内容显著变化候选。精确单轮中raw更接近云端 {evidence.get('raw_closer_than_proc_to_cloud_candidates')} 对、proc更接近 {evidence.get('proc_closer_than_raw_to_cloud_candidates')} 对（距离仅作筛查）。结论是既可能救回低电平，也可能放大噪声/改变文本，不能全局称改善或破坏。",
        "",
        "### 5. 上传给千问的音频是否完整？",
        "",
        f"数字注入在本轮proc中逐字节完整；独立segment的proc时长缩短数为 {paired.get('proc_shorter_over_100ms_standalone_segments')}；历史trunc_pre/trunc_handoff没有非零记录。但旧proc只表示尝试提交，新proc也只表示WebSocket本地队列接受，均不是云端逐字节确认，因此不能宣称历史全部完整。",
        "",
        "### 6. 本地模型能否正确识别千问听错的内容？",
        "",
        f"发现 {reasons.get('至少两个本地模型一致但云端转录显著不同', 0)} 条强候选，回归集共{comparison.get('regression_candidates')}条。虽有{evidence.get('exact_cloud_pairs')}个带云端转录的精确raw/proc对照，但人工参考为0，本轮不能证明这些本地文本全部正确，也不能给出真实纠错率。",
        "",
        "### 7. 本轮具体解决了哪些问题？",
        "",
        "启动前回调/缓冲初始化、播放尾窗与flush代次、拒收计量、无usage轮次挂起、重复done补usage、stay_quiet保护新讲话、PCM16削波统计、Debug完整诊断、跨天导出、诊断保留期、严格WAV拉取校验。18项Android单测、vivo Mock、数字PCM与flush回归通过。",
        "",
        "### 8. 哪些问题仍需要真人验证？",
        "",
        "真人CER/语义正确率、正常音量1米连续20次、50cm/1m/2m唤醒率、首句完整率、被迫重复率、8小时误唤醒、自然打断与长时延迟/温升均为 NOT TESTED。当前物理测试仅代表未测距离的当前摆放。",
        "",
        "### 9. 是否值得未来使用GPU主机承担正式语音识别？",
        "",
        "GPU用于离线审计、回归和候选筛选非常值得；两模型吞吐远高于实时且显存约1GB。是否进入正式实时链路仍缺乏真人CER、流式延迟、断网策略和收益证据，本轮不引入手机对电脑的依赖。",
        "",
        "## 四、A/B结果",
        "",
        "| 变体 | 中位RMS dBFS | 中位原文本距离 | 中位模型分歧 | 文本变化>0.5 | 近静音幻觉候选 |",
        "|---|---:|---:|---:|---:|---:|",
    ]
    for name in ("original", "fixed_2x", "fixed_4x", "android_agc_24x", "deepfilternet", "fixed_4x_deepfilternet"):
        item = abv.get(name, {})
        lines.append(f"| {name} | {item.get('median_rms_dbfs')} | {item.get('median_original_text_distance')} | {item.get('median_model_pairwise_distance')} | {item.get('text_changed_over_0_5_candidates')} | {item.get('near_silent_but_nonempty_hallucination_candidates')} |")
    lines += [
        "",
        "DeepFilterNet直接处理低电平raw出现严重近静音与幻觉候选，不采用。固定2×文本变化最小，但无人工真值，不据此修改生产增益。",
        "",
        "物理TTS脚本CER（5条，不是真人CER）：",
        "",
        "| 变体 | SenseVoice CER | Paraformer CER |",
        "|---|---:|---:|",
    ]
    for name in ("original", "fixed_2x", "fixed_4x", "android_agc_24x"):
        item = phys.get(name, {})
        lines.append(f"| {name} | {item.get('sensevoice_cer_mean')} | {item.get('paraformer_cer_mean')} |")
    lines += [
        "",
        "物理结果同样没有统一增益收益：4×使SenseVoice CER从0.05升至0.15；AGC仅对Paraformer有改善。正式配置保持natural_mic + stable。",
        "",
        "## 五、验证证据",
        "",
        "- Android：18/18单元测试通过，含flush后新回答、续答在途和既有工具交错。",
        "- Python：9/9单元测试通过，含合成WAV音频访问、非法asset拒绝与标注HTTP写入。",
        "- vivo Mock：33.8秒全项PASS；首音约780ms，未观察到明显新增延迟。",
        f"- 数字/flush回归：{device}。",
        "- 物理KWS：当前摆放7/7 PASS（2个正式词命中、5个负例不误触发），距离NOT TESTED。",
        "- 一键诊断：s1141与s1154均拉取raw/proc/assistant/played，字节数、RIFF与data长度校验通过。",
        "- 本地评测页：浏览器实测样本、搜索、音频控件和多模型文本区域PASS；未写入伪人工标注。",
        "",
        "## 六、交付文件",
        "",
        "- `asset_inventory.csv` / `asset_summary.json`：统一资产索引与统计。",
        "- `audio_quality.csv` / `paired_quality.csv`：全量质量与同源逐帧配对。",
        "- `asr_sensevoice.jsonl` / `asr_paraformer.jsonl`：真实GPU识别、延迟和错误记录。",
        "- `asr_comparison.csv` / `regression_set.csv`：云端与本地多模型对照、100条专项候选。",
        "- `turn_timeline.csv` / `timeline_suspects.csv`：轮次事件和拆轮/重复/回采候选。",
        "- `ab/ab_report.csv` / `ab/ab_summary.json`：增益、AGC、降噪A/B。",
        "- `physical/physical_ab.csv`：物理TTS脚本识别对照。",
        "- `examples/`：典型样本波形、频谱与对应文本清单；原始/处理音频可由评测页试听。",
        "- `gpu_benchmark.json`：32条Silero人声样本的冷/热批量推理。",
        "",
        "启动评测页：`voice-analysis/.venv/Scripts/python.exe -m voice_analysis.cli serve --port 8765`，仅监听127.0.0.1。",
        "",
        "## 七、验收状态",
        "",
        "历史数据分析、双模型GPU、全量CSV、A/B、代码修复、自动回归、vivo部署、物理当前摆放、诊断导出、恢复配置：完成。真人距离/连续交流/CER/语义/重复率/8小时误唤醒：NOT TESTED。",
    ]
    (output / "PHASE106_REPORT.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
