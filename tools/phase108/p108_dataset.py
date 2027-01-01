#!/usr/bin/env python3
"""Phase 10.8 中文已知文本 WAV 素材与本地 GPU 双模型 ASR 对照。"""
from __future__ import annotations

import argparse
import array
import csv
import hashlib
import json
import math
import re
import statistics
import subprocess
import sys
import tempfile
import wave
from collections import Counter, defaultdict
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
TOOLS = ROOT / "tools"
DEFAULT_OUTPUT = TOOLS / "output" / "p108" / "dataset"
TTS_SCRIPT = TOOLS / "phase412_huihui_tts.ps1"
VOICE_ANALYSIS = ROOT / "voice-analysis"
SR = 16000
TARGET_PEAK = 12000
MIN_SAMPLES = 100
MODEL_NAMES = ("sensevoice", "paraformer")
REQUIRED_DAILY = {"identity", "capability", "emotion", "weather", "food", "hobby", "plan"}
REQUIRED_TEXTS = {
    "你好朵朵", "朵朵你好", "你是谁", "对", "不对", "好的", "不要", "为什么", "然后呢",
    "再说一遍", "你确定吗", "我不是这个意思", "闭嘴", "别说了", "不要说话了", "停一下",
    "等一下", "先这样吧", "安静一点",
}
REQUIRED_SUBCATEGORIES = {
    "repeat_twice", "wake_immediate", "wake_pause", "time", "date", "amount", "number_combo",
    "place", "person", "homophone", "combined", "tv_news", "music_voice", "household_overlap",
    "near_pronunciation", "no_wake_ordinary", "quoted_close", "neutral_assistant",
}
FORBIDDEN_TEXT = (
    "记住我", "提醒我", "闹钟", "修改我的", "删除我的", "手机号", "身份证", "密码",
    "打开空调", "关闭空调", "音量调到", "个人资料",
)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(1024 * 1024):
            digest.update(chunk)
    return digest.hexdigest()


def write_json(path: Path, value: object) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding="utf-8")


def read_jsonl(path: Path) -> list[dict]:
    if not path.exists():
        return []
    rows = []
    with path.open("r", encoding="utf-8") as handle:
        for line in handle:
            try:
                rows.append(json.loads(line))
            except json.JSONDecodeError:
                continue
    return rows


def write_jsonl(path: Path, rows: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False) + "\n")


def write_csv(path: Path, rows: list[dict], fieldnames: list[str] | None = None) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    if fieldnames is None:
        fieldnames = list(dict.fromkeys(key for row in rows for key in row))
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fieldnames, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)


def case(case_id: str, text: str, category: str, subcategory: str, *, keywords: list[str] | None = None,
         entities: list | None = None, positive: bool = True, target: str = "asr", rate: int = 0) -> dict:
    return {
        "id": case_id, "reference_text": text, "category": category, "subcategory": subcategory,
        "keywords": keywords or [], "entities": entities or [], "is_positive": positive, "target": target,
        "tts_rate": rate, "kind": "sapi",
    }


def make_cases() -> list[dict]:
    rows = [
        case("wake_nihao_normal", "你好朵朵", "wake", "exact", keywords=["你好朵朵"], target="wake_word"),
        case("wake_duoduo_normal", "朵朵你好", "wake", "exact", keywords=["朵朵你好"], target="wake_word"),
        case("wake_nihao_slow", "你好朵朵", "wake", "rate_slow", keywords=["你好朵朵"], target="wake_word", rate=-2),
        case("wake_nihao_fast", "你好朵朵", "wake", "rate_fast", keywords=["你好朵朵"], target="wake_word", rate=2),
        case("wake_duoduo_slow", "朵朵你好", "wake", "rate_slow", keywords=["朵朵你好"], target="wake_word", rate=-2),
        case("wake_duoduo_fast", "朵朵你好", "wake", "rate_fast", keywords=["朵朵你好"], target="wake_word", rate=2),
        case("wake_nihao_twice", "你好朵朵，你好朵朵", "wake", "repeat_twice", keywords=["你好朵朵"], target="wake_word"),
        case("wake_duoduo_twice", "朵朵你好，朵朵你好", "wake", "repeat_twice", keywords=["朵朵你好"], target="wake_word"),
        case("wake_nihao_question", "你好朵朵今天天气怎么样", "wake", "immediate_question", keywords=["你好朵朵"], target="wake_word"),
        case("wake_duoduo_question", "朵朵你好现在几点了", "wake", "immediate_question", keywords=["朵朵你好"], target="wake_word"),
    ]
    daily = {
        "identity": [("你是谁", ["你是谁"]), ("你叫什么名字", ["名字"])],
        "capability": [("你会做什么", ["做什么"]), ("你能陪我聊天吗", ["聊天"])],
        "emotion": [("你今天开心吗", ["开心"]), ("我现在有点难过", ["难过"])],
        "weather": [("今天天气怎么样", ["天气"]), ("明天会不会下雨", ["下雨"])],
        "food": [("晚饭吃什么比较好", ["晚饭"]), ("你喜欢什么水果", ["水果"])],
        "hobby": [("你喜欢听音乐吗", ["音乐"]), ("周末看什么电影比较好", ["电影"])],
        "plan": [("我们明天去公园散步吧", ["公园"]), ("今天下午一起读一本书吧", ["读一本书"])],
    }
    for subcategory, texts in daily.items():
        for index, (text, keywords) in enumerate(texts, 1):
            rows.append(case(f"daily_{subcategory}_{index:02d}", text, "daily", subcategory, keywords=keywords))
    feedback = ["对", "不对", "好的", "不要", "为什么", "然后呢", "再说一遍", "你确定吗", "我不是这个意思", "我明白了", "请接着往下说"]
    for index, text in enumerate(feedback, 1):
        rows.append(case(f"feedback_{index:02d}", text, "feedback", "short_reply", keywords=[text], target="dialogue_feedback"))
    linguistic = [
        ("time_01", "现在几点了", "time", ["几点"], []),
        ("time_02", "上午八点零五分见面", "time", [], ["八点零五分"]),
        ("time_03", "十八点四十二分出发", "time", [], [["十八点四十二分", "18点42分"]]),
        ("date_01", "今天是二零二六年十二月三十一日", "date", [], [["二零二六年十二月三十一日", "2026年12月31日"]]),
        ("date_02", "二零二七年一月二日再去", "date", [], [["二零二七年一月二日", "2027年1月2日"]]),
        ("amount_01", "这本书三十二块五", "amount", [], [["三十二块五", "32块5"]]),
        ("amount_02", "一共一百零三元六角", "amount", [], [["一百零三元六角", "103元6角"]]),
        ("number_01", "第三组有二零四八个样本", "number_combo", [], ["第三组", ["二零四八", "2048"]]),
        ("number_02", "编号零二七乘以十八等于四百八十六", "number_combo", [], ["零二七", "十八", "四百八十六"]),
        ("place_01", "杭州西湖边的风很柔和", "place", [], ["杭州西湖"]),
        ("place_02", "从南京路到外滩要走多久", "place", [], ["南京路", "外滩"]),
        ("person_01", "林晓和陈宇在讨论绘本", "person", [], ["林晓", "陈宇"]),
        ("person_02", "周宁说沈悦喜欢画画", "person", [], ["周宁", "沈悦"]),
        ("homophone_01", "我想买一双新的筷子，不是快速的快", "homophone", ["筷子", "快速的快"], []),
        ("homophone_02", "公式里的幂次要写清楚，不是秘密的密", "homophone", ["幂次", "秘密的密"], []),
        ("combined_01", "二零二六年十月一日，林晓在杭州支付了一百二十元", "combined", [], ["二零二六年十月一日", "林晓", "杭州", "一百二十元"]),
        ("combined_02", "十八点三十分，陈宇从南京路出发", "combined", [], ["十八点三十分", "陈宇", "南京路"]),
    ]
    for suffix, text, subcategory, keywords, entities in linguistic:
        normalized_entities = []
        for entity in entities:
            aliases = entity if isinstance(entity, list) else [entity]
            normalized_entities.append({"label": aliases[0], "aliases": aliases})
        # 每个条目的 aliases 同义写法共享；相邻实体仍分别计分。
        if len(entities) > 1 and suffix.startswith("combined"):
            normalized_entities = [{"label": x, "aliases": [x]} for x in entities]
        rows.append(case(f"ling_{suffix}", text, "linguistic", subcategory, keywords=keywords, entities=normalized_entities))
    # 为数字/日期组合补充常见阿拉伯数字别名，不改变参考文本。
    aliases = {
        "二零二六年十月一日": ["二零二六年十月一日", "2026年10月1日"],
        "一百二十元": ["一百二十元", "120元"], "十八点三十分": ["十八点三十分", "18点30分"],
        "二零四八": ["二零四八", "2048"], "零二七": ["零二七", "027"],
        "十八": ["十八", "18"], "四百八十六": ["四百八十六", "486"],
        "八点零五分": ["八点零五分", "8点05分", "8点5分"],
        "三十二块五": ["三十二块五", "32块5", "32.5块", "32.5元"],
    }
    for row in rows:
        for entity in row["entities"]:
            extra = aliases.get(entity["label"])
            if extra:
                entity["aliases"] = extra
    closes = ["闭嘴", "别说了", "不要说话了", "停一下", "等一下", "先这样吧", "安静一点"]
    for index, text in enumerate(closes, 1):
        rows.append(case(f"close_{index:02d}", text, "close", "stop_command", keywords=[text], target="close_command"))
    household = [
        "今天晚饭做了青菜和豆腐", "阳台上的绿萝长出了新叶", "周末一起去公园走走吧",
        "客厅窗户外的雨刚停", "饭后我们一起看会儿书", "厨房里烧水壶已经关了",
    ]
    for index, text in enumerate(household, 1):
        rows.append(case(f"household_{index:02d}", text, "household_chat", "ordinary", positive=False, target="wake_word"))
    news = [
        "下面播报今天的城市新闻，公园新增了一条步行道", "新闻最后提醒，夜间气温会有所下降",
        "电视访谈中，两位嘉宾讨论了阅读的乐趣", "今日财经新闻提到，图书市场推出公益活动",
    ]
    for index, text in enumerate(news, 1):
        rows.append(case(f"tv_news_{index:02d}", text, "background", "tv_news", positive=False, target="wake_word"))
    near = ["哈喽朵朵", "嗨朵朵", "你好呀朵朵", "小朵朵", "你好多多", "你好朵"]
    for index, text in enumerate(near, 1):
        rows.append(case(f"negative_near_{index:02d}", text, "negative", "near_pronunciation", positive=False, target="wake_word"))
    ordinary = [
        "我们明天早上一起去吃早餐吧", "刚才那段话说得很有道理", "窗外的树叶被风吹动了",
        "这本书的结局很温暖", "今晚一起听一首轻音乐吧",
    ]
    for index, text in enumerate(ordinary, 1):
        rows.append(case(f"negative_ordinary_{index:02d}", text, "negative", "no_wake_ordinary", positive=False, target="wake_word"))
    return rows


GAIN_VARIANTS = {
    "wake_nihao_normal": (-12, -6, 6), "wake_duoduo_normal": (-12, -6, 6),
    "wake_nihao_twice": (-6, 6), "daily_identity_01": (-6, 6), "daily_weather_01": (-6, 6),
    "ling_time_02": (-6, 6), "close_01": (-12, 6), "close_02": (-12, 6),
}
IMPORTS = [
    ("self_playback_quoted_close", "p108_self_close.wav", "p108_self_close.txt", "quoted_close"),
    ("self_playback_quoted_late", "self_close_late.wav", "self_close_late.txt", "quoted_close"),
    ("self_playback_neutral", "self_neutral.wav", "self_neutral.txt", "neutral_assistant"),
]
PAUSE_COMPOSITES = [
    ("wake_nihao_immediate", "wake_nihao_normal", "daily_weather_01", 0),
    ("wake_nihao_pause800", "wake_nihao_normal", "daily_weather_01", 800),
    ("wake_duoduo_immediate", "wake_duoduo_normal", "ling_time_01", 0),
    ("wake_duoduo_pause800", "wake_duoduo_normal", "ling_time_01", 800),
]
MIXES = [
    ("background_music_wake", "wake_nihao_question", None, "music", -20, False),
    ("background_music_household", "household_01", None, "music", -20, False),
    ("background_music_food", "daily_food_01", None, "music", -20, False),
    ("background_household_overlap_01", "household_03", "household_04", "speech", -18, False),
    ("background_household_overlap_02", "household_05", "household_06", "speech", -18, False),
    ("background_tv_wake", "wake_duoduo_question", "tv_news_01", "speech", -18, False),
    ("background_tv_household", "household_02", "tv_news_02", "speech", -18, False),
]


def definition_signature(row: dict) -> str:
    return hashlib.sha256(json.dumps(row, ensure_ascii=False, sort_keys=True).encode("utf-8")).hexdigest()


def validate_case_definitions(rows: list[dict]) -> None:
    if len(rows) < MIN_SAMPLES:
        raise ValueError(f"素材不足{MIN_SAMPLES}条: {len(rows)}")
    ids = [row.get("id", "") for row in rows]
    if len(set(ids)) != len(ids) or any(not value for value in ids):
        raise ValueError("素材id为空或不唯一")
    missing = [row["id"] for row in rows if not str(row.get("reference_text", "")).strip()]
    if missing:
        raise ValueError(f"缺少参考文本: {missing[:5]}")
    texts = {row["reference_text"] for row in rows}
    if not REQUIRED_TEXTS <= texts:
        raise ValueError(f"缺少指定语句: {sorted(REQUIRED_TEXTS - texts)}")
    daily = {row["subcategory"] for row in rows if row["category"] == "daily"}
    if daily != REQUIRED_DAILY:
        raise ValueError(f"日常交流七类不完整: {sorted(daily)}")
    subcategories = {row["subcategory"] for row in rows}
    if not REQUIRED_SUBCATEGORIES <= subcategories:
        raise ValueError(f"缺少指定子类: {sorted(REQUIRED_SUBCATEGORIES - subcategories)}")
    if not any(row["is_positive"] for row in rows) or all(row["is_positive"] for row in rows):
        raise ValueError("正/负样本必须同时存在")
    for row in rows:
        bad = [word for word in FORBIDDEN_TEXT if word in row["reference_text"]]
        if bad:
            raise ValueError(f"{row['id']}含禁止测试语义: {bad}")


def expanded_definitions() -> tuple[list[dict], list[dict], list[dict], list[dict]]:
    base = make_cases()
    by_id = {row["id"]: row for row in base}
    imports = []
    for case_id, wav_name, txt_name, subcategory in IMPORTS:
        source = TOOLS / "output" / "p99" / "material" / wav_name
        text_source = source.with_name(txt_name)
        text = text_source.read_text(encoding="utf-8-sig").strip()
        imports.append({
            "id": case_id, "reference_text": text, "source_tts_text": text, "category": "self_playback",
            "subcategory": subcategory, "keywords": [], "entities": [], "is_positive": False,
            "target": "self_playback_close", "kind": "import", "source_path": str(source.relative_to(ROOT)),
            "text_source_path": str(text_source.relative_to(ROOT)),
        })
    gains = []
    for source_id, values in GAIN_VARIANTS.items():
        for gain_db in values:
            source = by_id[source_id]
            suffix = f"{gain_db:+d}dB".replace("+", "plus").replace("-", "minus")
            gains.append({**source, "id": f"{source_id}_gain_{suffix}", "kind": "gain",
                          "derived_from": source_id, "gain_db": gain_db})
    composites = []
    for case_id, first, second, pause_ms in PAUSE_COMPOSITES:
        a, b = by_id[first], by_id[second]
        composites.append({
            "id": case_id, "reference_text": a["reference_text"] + b["reference_text"],
            "source_tts_text": [a["reference_text"], b["reference_text"]], "category": "wake",
            "subcategory": "wake_pause" if pause_ms else "wake_immediate", "keywords": a["keywords"],
            "entities": b["entities"], "is_positive": True, "target": "wake_word", "kind": "concat",
            "parts": [first, second], "pause_ms": pause_ms,
        })
    for case_id, foreground, background, mix_kind, background_gain, _ in MIXES:
        fg = by_id[foreground]
        bg = by_id[background] if background else None
        composites.append({
            "id": case_id, "reference_text": fg["reference_text"], "source_tts_text": fg["reference_text"],
            "background_tts_texts": [bg["reference_text"]] if bg else [], "category": "background",
            "subcategory": "music_voice" if mix_kind == "music" else ("household_overlap" if foreground.startswith("household") and background and background.startswith("household") else "tv_news"),
            "keywords": fg["keywords"], "entities": fg["entities"], "is_positive": fg["target"] == "wake_word" and fg["is_positive"],
            "target": fg["target"], "kind": "mix", "foreground": foreground, "background": background,
            "mix_kind": mix_kind, "background_gain_db": background_gain, "reference_scope": "foreground_only",
        })
    all_rows = base + imports + gains + composites
    validate_case_definitions(all_rows)
    return base, imports, gains, composites


def read_wav(path: Path) -> tuple[array.array, int]:
    with wave.open(str(path), "rb") as handle:
        channels, width, rate, frames = handle.getnchannels(), handle.getsampwidth(), handle.getframerate(), handle.getnframes()
        raw = handle.readframes(frames)
    if channels != 1 or width != 2:
        raise ValueError(f"仅支持单声道PCM16: {path}")
    samples = array.array("h")
    samples.frombytes(raw)
    if sys.byteorder != "little":
        samples.byteswap()
    if rate != SR:
        count = max(1, round(len(samples) * SR / rate))
        converted = array.array("h")
        for index in range(count):
            position = index * rate / SR
            left = min(int(position), len(samples) - 1)
            right = min(left + 1, len(samples) - 1)
            fraction = position - int(position)
            converted.append(round(samples[left] * (1 - fraction) + samples[right] * fraction))
        samples = converted
    return samples, rate


def write_wav(path: Path, samples: array.array | list[int]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    values = samples if isinstance(samples, array.array) else array.array("h", samples)
    if sys.byteorder != "little":
        values = array.array("h", values)
        values.byteswap()
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(SR)
        handle.writeframes(values.tobytes())


def normalize(samples: array.array) -> tuple[array.array, float]:
    peak = max(abs(value) for value in samples)
    if peak <= 0:
        raise ValueError("TTS输出为静音")
    factor = TARGET_PEAK / peak
    return array.array("h", [max(-32768, min(32767, round(value * factor))) for value in samples]), 20 * math.log10(factor)


def scale(samples: array.array, gain_db: float) -> array.array:
    factor = 10 ** (gain_db / 20)
    return array.array("h", [max(-32768, min(32767, round(value * factor))) for value in samples])


def wav_metadata(path: Path) -> dict:
    with wave.open(str(path), "rb") as handle:
        frames, rate = handle.getnframes(), handle.getframerate()
        channels, width = handle.getnchannels(), handle.getsampwidth()
        raw = handle.readframes(frames)
    if channels != 1 or width != 2 or rate != SR or frames <= 0 or len(raw) != frames * 2:
        raise ValueError(f"WAV格式或解码失败: {path}")
    samples = array.array("h")
    samples.frombytes(raw)
    if sys.byteorder != "little":
        samples.byteswap()
    peak = max(abs(value) for value in samples)
    if peak <= 0:
        raise ValueError(f"WAV为静音: {path}")
    return {
        "sample_rate": rate, "channels": channels, "pcm_bits": 16, "frames": frames,
        "duration_ms": round(frames * 1000 / rate, 3), "peak": peak,
        "rms": round(math.sqrt(sum(value * value for value in samples) / len(samples)), 3),
        "bytes": path.stat().st_size, "sha256": sha256_file(path),
    }


def valid_cached(row: dict | None, definition: dict, output: Path) -> bool:
    if not row or row.get("definition_sha256") != definition_signature(definition):
        return False
    path = output / row.get("file", "")
    try:
        return path.is_file() and wav_metadata(path)["sha256"] == row["sha256"]
    except (OSError, ValueError, wave.Error):
        return False


def synth(definition: dict, path: Path) -> dict:
    with tempfile.TemporaryDirectory(prefix="p108_sapi_") as temporary:
        temp = Path(temporary)
        text_file = temp / "text.txt"
        raw_wav = temp / "raw.wav"
        text_file.write_text(definition["reference_text"], encoding="utf-8-sig")
        result = subprocess.run([
            "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", str(TTS_SCRIPT),
            "-TextFile", str(text_file), "-OutFile", str(raw_wav), "-Rate", str(definition["tts_rate"]),
        ], capture_output=True, timeout=60)
        if result.returncode != 0 or not raw_wav.is_file():
            raise RuntimeError(f"离线TTS失败 {definition['id']}: {result.stderr.decode('utf-8', 'replace')[-300:]}")
        samples, source_rate = read_wav(raw_wav)
    normalized, normalization_db = normalize(samples)
    write_wav(path, normalized)
    return {
        "source": "tts", "source_type": "local_sapi", "source_tts_text": definition["reference_text"],
        "voice": "Microsoft Huihui Desktop", "tts_rate": definition["tts_rate"], "gain_db": 0,
        "normalization_gain_db": round(normalization_db, 6), "tts_source_sample_rate": source_rate,
        "generator": "tools/phase412_huihui_tts.ps1", "composition": [],
    }


def component(sample: dict, kind: str, start_ms: float, end_ms: float, gain_db: float = 0) -> dict:
    return {
        "kind": kind, "sample_id": sample["id"], "text": sample["reference_text"],
        "source_sha256": sample["sha256"], "source_start_ms": 0, "start_ms": round(start_ms, 3),
        "end_ms": round(end_ms, 3), "gain_db": gain_db,
    }


def music_samples(length: int) -> array.array:
    output = array.array("h")
    chords = ((261.63, 329.63, 392.0), (220.0, 277.18, 329.63), (196.0, 246.94, 293.66), (174.61, 220.0, 261.63))
    for index in range(length):
        seconds = index / SR
        chord = chords[int(seconds // 2) % len(chords)]
        beat = seconds % 2
        envelope = min(1.0, beat * 8, (2 - beat) * 4)
        value = sum(math.sin(2 * math.pi * frequency * seconds) for frequency in chord) / 3
        beat_tone = math.sin(2 * math.pi * 110 * seconds) * math.exp(-8 * (seconds % 0.5))
        output.append(round(5000 * envelope * (0.75 * value + 0.25 * beat_tone)))
    return output


def build_dataset(output: Path) -> dict:
    base_defs, import_defs, gain_defs, composite_defs = expanded_definitions()
    output.mkdir(parents=True, exist_ok=True)
    manifest_path = output / "manifest.json"
    previous = {}
    if manifest_path.exists():
        previous = {row["id"]: row for row in json.loads(manifest_path.read_text(encoding="utf-8")).get("samples", [])}
    rows: dict[str, dict] = {}
    generated = reused = 0
    for definition in base_defs:
        path = output / "wavs" / f"{definition['id']}.wav"
        if valid_cached(previous.get(definition["id"]), definition, output):
            row = previous[definition["id"]]
            reused += 1
        else:
            row = {**definition, **synth(definition, path)}
            generated += 1
        row.update(file=str(path.relative_to(output)), **wav_metadata(path))
        row["definition_sha256"] = definition_signature(definition)
        rows[row["id"]] = row
    for definition in import_defs:
        source = ROOT / definition["source_path"]
        text_source = ROOT / definition["text_source_path"]
        if not source.is_file() or not text_source.is_file():
            raise FileNotFoundError(f"既有TTS缓存缺失: {source}")
        samples, source_rate = read_wav(source)
        normalized, normalization_db = normalize(samples)
        path = output / "wavs" / f"{definition['id']}.wav"
        write_wav(path, normalized)
        row = {
            **definition, "source": "tts", "source_type": "existing_tts_cache", "voice": "unknown_existing_cache",
            "tts_rate": None, "gain_db": 0, "normalization_gain_db": round(normalization_db, 6),
            "tts_source_sample_rate": source_rate, "source_sha256": sha256_file(source),
            "text_source_sha256": sha256_file(text_source), "composition": [], "file": str(path.relative_to(output)),
        }
        row.update(wav_metadata(path))
        row["definition_sha256"] = definition_signature(definition)
        rows[row["id"]] = row
    for definition in gain_defs:
        source = rows[definition["derived_from"]]
        samples, _ = read_wav(output / source["file"])
        transformed = scale(samples, definition["gain_db"])
        path = output / "wavs" / f"{definition['id']}.wav"
        write_wav(path, transformed)
        row = {
            **definition, "source": "tts", "source_type": source["source_type"] + "_gain",
            "source_tts_text": source["source_tts_text"], "voice": source["voice"], "tts_rate": source["tts_rate"],
            "normalization_gain_db": source["normalization_gain_db"], "composition": [], "file": str(path.relative_to(output)),
        }
        row.update(wav_metadata(path))
        row["definition_sha256"] = definition_signature(definition)
        rows[row["id"]] = row
    for definition in composite_defs:
        path = output / "wavs" / f"{definition['id']}.wav"
        composition = []
        if definition["kind"] == "concat":
            first, second = rows[definition["parts"][0]], rows[definition["parts"][1]]
            a, _ = read_wav(output / first["file"])
            b, _ = read_wav(output / second["file"])
            silence = array.array("h", [0]) * round(SR * definition["pause_ms"] / 1000)
            result = a + silence + b
            first_end = len(a) * 1000 / SR
            second_start = first_end + definition["pause_ms"]
            composition = [component(first, "foreground_tts", 0, first_end)]
            if silence:
                composition.append({"kind": "silence", "start_ms": round(first_end, 3),
                                    "end_ms": round(second_start, 3), "duration_ms": definition["pause_ms"]})
            composition.append(component(second, "foreground_tts", second_start, second_start + len(b) * 1000 / SR))
        else:
            foreground = rows[definition["foreground"]]
            fg, _ = read_wav(output / foreground["file"])
            length = len(fg)
            result = array.array("h", fg)
            composition = [component(foreground, "foreground_tts", 0, length * 1000 / SR)]
            if definition["mix_kind"] == "music":
                background = music_samples(length)
                composition.append({
                    "kind": "procedural_music", "start_ms": 0, "end_ms": round(length * 1000 / SR, 3),
                    "gain_db": definition["background_gain_db"], "generator": "deterministic_sine_chords",
                    "chords_hz": [[261.63, 329.63, 392.0], [220.0, 277.18, 329.63], [196.0, 246.94, 293.66], [174.61, 220.0, 261.63]],
                    "reference_scope": "non_speech_background",
                })
            else:
                background_row = rows[definition["background"]]
                background, _ = read_wav(output / background_row["file"])
                start = round(SR * 0.2)
                available = max(0, length - start)
                background = background[:available]
                background_frames = len(background)
                padded = array.array("h", [0]) * start + background
                padded += array.array("h", [0]) * (length - len(padded))
                background = padded
                composition.append(component(background_row, "background_tts", 200, 200 + background_frames * 1000 / SR,
                                             definition["background_gain_db"]))
                composition[-1]["reference_scope"] = "background_not_in_reference"
            gain = 10 ** (definition["background_gain_db"] / 20)
            for index in range(min(length, len(background))):
                result[index] = max(-32768, min(32767, round(result[index] + background[index] * gain)))
        write_wav(path, result)
        row = {
            **definition, "source": "tts", "source_type": "local_sapi_composite", "voice": "Microsoft Huihui Desktop",
            "tts_rate": 0, "gain_db": 0, "composition": composition, "file": str(path.relative_to(output)),
        }
        row.update(wav_metadata(path))
        row["definition_sha256"] = definition_signature(definition)
        rows[row["id"]] = row
    samples = [rows[key] for key in sorted(rows)]
    counts = {
        "total": len(samples), "positive": sum(row["is_positive"] for row in samples),
        "negative": sum(not row["is_positive"] for row in samples),
        "by_category": dict(sorted(Counter(row["category"] for row in samples).items())),
        "by_subcategory": dict(sorted(Counter(row["subcategory"] for row in samples).items())),
        "by_source": dict(sorted(Counter(row["source"] for row in samples).items())),
        "by_source_type": dict(sorted(Counter(row["source_type"] for row in samples).items())),
        "physical_recordings": 0,
    }
    manifest = {
        "schema_version": 1, "minimum_samples": MIN_SAMPLES, "counts": counts,
        "polarity_definition": "is_positive按target判定：精确唤醒/关闭口令或有效ASR语句为正；相近发音、无唤醒词讲话、背景及自身复述为负。",
        "reference_policy": "参考文本仅来自源TTS文本或拼接文本；混合背景单独记录，不把双模型一致识别当真值。",
        "physical_recording_count": 0, "samples": samples,
    }
    write_json(manifest_path, manifest)
    csv_rows = []
    for row in samples:
        csv_rows.append({**row, "keywords": json.dumps(row["keywords"], ensure_ascii=False),
                         "entities": json.dumps(row["entities"], ensure_ascii=False),
                         "composition": json.dumps(row["composition"], ensure_ascii=False),
                         "source_tts_text": json.dumps(row["source_tts_text"], ensure_ascii=False) if isinstance(row["source_tts_text"], list) else row["source_tts_text"],
                         "background_tts_texts": json.dumps(row.get("background_tts_texts", []), ensure_ascii=False)})
    write_csv(output / "manifest.csv", csv_rows)
    return validate_dataset(output)


def validate_dataset(output: Path) -> dict:
    manifest_path = output / "manifest.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    samples = manifest.get("samples", [])
    definitions = [{key: value for key, value in row.items() if key not in {
        "file", "sample_rate", "channels", "pcm_bits", "frames", "duration_ms", "peak", "rms", "bytes", "sha256",
    }} for row in samples]
    validate_case_definitions(samples)
    ids = set()
    total_audio_ms = total_bytes = 0
    for row in samples:
        if row["id"] in ids:
            raise ValueError(f"重复id: {row['id']}")
        ids.add(row["id"])
        path = output / row["file"]
        if path.resolve().parent != (output / "wavs").resolve():
            raise ValueError(f"音频路径越界: {row['file']}")
        actual = wav_metadata(path)
        for key, value in actual.items():
            if key == "duration_ms":
                if abs(value - row[key]) > 0.001:
                    raise ValueError(f"时长不符: {row['id']}")
            elif row.get(key) != value:
                raise ValueError(f"音频元数据不符 {row['id']}.{key}")
        if not row.get("source") or row.get("gain_db") is None:
            raise ValueError(f"来源或增益缺失: {row['id']}")
        source_text = row.get("source_tts_text")
        if isinstance(source_text, list):
            if "".join(source_text) != row["reference_text"]:
                raise ValueError(f"拼接文本与参考文本不一致: {row['id']}")
        elif source_text != row["reference_text"]:
            raise ValueError(f"源TTS文本与参考文本不一致: {row['id']}")
        for item in row.get("composition", []):
            if item["start_ms"] < 0 or item["end_ms"] < item["start_ms"] or item["end_ms"] > row["duration_ms"] + 0.002:
                raise ValueError(f"组成时间越界: {row['id']}")
        total_audio_ms += row["duration_ms"]
        total_bytes += row["bytes"]
    counts = {
        "total": len(samples), "positive": sum(row["is_positive"] for row in samples),
        "negative": sum(not row["is_positive"] for row in samples),
        "by_category": dict(sorted(Counter(row["category"] for row in samples).items())),
        "by_subcategory": dict(sorted(Counter(row["subcategory"] for row in samples).items())),
        "by_source": dict(sorted(Counter(row["source"] for row in samples).items())),
        "by_source_type": dict(sorted(Counter(row["source_type"] for row in samples).items())),
        "physical_recordings": 0,
    }
    if counts != manifest["counts"]:
        raise ValueError("manifest统计与实际样本不一致")
    report = {
        "status": "PASS", "samples": len(samples), "unique_ids": len(ids), "reference_texts": len(samples),
        "decodable_pcm16_wav": len(samples), "sha256_verified": len(samples), "audio_seconds": round(total_audio_ms / 1000, 3),
        "audio_bytes": total_bytes, "physical_recording_count": 0, **counts,
    }
    write_json(output / "validation.json", report)
    return report


def normalize_text(text: str) -> str:
    return re.sub(r"[\s，。！？、；：,.!?;:'\"“”‘’（）()\[\]【】<>《》…—_~`|-]+", "", text or "").lower()


def entity_correct(entity: dict, transcript: str) -> bool:
    normalized = normalize_text(transcript)
    return any(normalize_text(alias) in normalized for alias in entity.get("aliases", [entity.get("label", "")]))


def metrics(sample: dict, transcript: str) -> dict:
    sys.path.insert(0, str(VOICE_ANALYSIS / "src"))
    from voice_analysis.text import cer
    keywords = sample.get("keywords", [])
    entities = sample.get("entities", [])
    keyword_correct = sum(normalize_text(keyword) in normalize_text(transcript) for keyword in keywords)
    correct_entities = sum(entity_correct(entity, transcript) for entity in entities)
    return {
        "cer": cer(sample["reference_text"], transcript),
        "exact_match": normalize_text(sample["reference_text"]) == normalize_text(transcript),
        "keyword_total": len(keywords), "keyword_correct": keyword_correct,
        "keyword_accuracy": round(keyword_correct / len(keywords), 6) if keywords else None,
        "entity_total": len(entities), "entity_correct": correct_entities,
        "entity_accuracy": round(correct_entities / len(entities), 6) if entities else None,
    }


def percentile(values: list[float], fraction: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    position = (len(ordered) - 1) * fraction
    low, high = int(position), min(int(position) + 1, len(ordered) - 1)
    return round(ordered[low] + (ordered[high] - ordered[low]) * (position - low), 3)


def aggregate_rows(samples: list[dict], rows: list[dict], keys: tuple[str, ...]) -> list[dict]:
    groups = defaultdict(list)
    sample_by_id = {row["id"]: row for row in samples}
    for row in rows:
        sample = sample_by_id[row["sample_id"]]
        groups[tuple(sample[key] for key in keys) + (row["model"],)].append(row)
    output = []
    for group, items in sorted(groups.items()):
        ok = [row for row in items if row["status"] == "ok"]
        latencies = [row["latency_ms"] for row in ok]
        keyword_total = sum(row["keyword_total"] for row in ok)
        entity_total = sum(row["entity_total"] for row in ok)
        audio_ms = sum(sample_by_id[row["sample_id"]]["duration_ms"] for row in ok)
        output.append({
            **{key: value for key, value in zip(keys + ("model",), group)},
            "sample_denominator": len(items), "tested": len(ok), "errors": sum(row["status"] == "error" for row in items),
            "mean_cer": round(statistics.fmean(row["cer"] for row in ok), 6) if ok else None,
            "exact_match_rate": round(sum(row["exact_match"] for row in ok) / len(ok), 6) if ok else None,
            "keyword_correct": sum(row["keyword_correct"] for row in ok), "keyword_total": keyword_total,
            "keyword_accuracy": round(sum(row["keyword_correct"] for row in ok) / keyword_total, 6) if keyword_total else None,
            "entity_correct": sum(row["entity_correct"] for row in ok), "entity_total": entity_total,
            "entity_accuracy": round(sum(row["entity_correct"] for row in ok) / entity_total, 6) if entity_total else None,
            "latency_ms_mean": round(statistics.fmean(latencies), 3) if latencies else None,
            "latency_ms_p50": percentile(latencies, 0.5), "latency_ms_p95": percentile(latencies, 0.95),
            "audio_x_realtime": round(audio_ms / sum(latencies), 4) if latencies and sum(latencies) else None,
        })
    return output


def run_asr(output: Path, model_names: list[str], device: str, retry_errors: bool = False) -> dict:
    validation = validate_dataset(output)
    sys.path.insert(0, str(VOICE_ANALYSIS / "src"))
    from voice_analysis.asr import MODELS, create_backend
    manifest = json.loads((output / "manifest.json").read_text(encoding="utf-8"))
    samples = manifest["samples"]
    destination = output / "asr"
    destination.mkdir(parents=True, exist_ok=True)
    all_results = []
    model_status = {}
    for name in model_names:
        result_path = destination / f"{name}.jsonl"
        cached = {}
        for row in read_jsonl(result_path):
            if row.get("sample_id") and (row.get("status") == "ok" or retry_errors is False):
                cached[row["sample_id"]] = row
        current = []
        pending = []
        model_version = MODELS[name]
        for sample in samples:
            old = cached.get(sample["id"])
            if old and old.get("sha256") == sample["sha256"] and old.get("model_version") == model_version and old.get("device") == device:
                old["reference_text"] = sample["reference_text"]
                if old.get("status") == "ok":
                    old.update(metrics(sample, old.get("transcript", "")))
                current.append(old)
            else:
                pending.append(sample)
        backend = None
        init_error = None
        if pending:
            try:
                backend = create_backend(name, device)
            except Exception as exc:
                init_error = f"{type(exc).__name__}: {exc}"[:1000]
        if backend is not None:
            try:
                gpu_name = backend.torch.cuda.get_device_name(0) if device.startswith("cuda") else "cpu"
                for index, sample in enumerate(pending, 1):
                    row = {
                        "sample_id": sample["id"], "sha256": sample["sha256"], "reference_text": sample["reference_text"],
                        "model": name, "model_version": model_version, "device": device, "gpu_name": gpu_name,
                        "duration_ms": sample["duration_ms"], "status": "ok",
                    }
                    try:
                        result = backend.transcribe(output / sample["file"], sample["duration_ms"])
                        row.update(transcript=result["text"], latency_ms=result["latency_ms"], rtf=result["rtf"],
                                   gpu_peak_allocated_mib=result.get("gpu_peak_allocated_mib"), **metrics(sample, result["text"]))
                    except Exception as exc:
                        row.update(status="error", error=f"{type(exc).__name__}: {exc}"[:1000], transcript="",
                                   latency_ms=None, rtf=None, cer=None, exact_match=False, keyword_total=len(sample["keywords"]),
                                   keyword_correct=0, keyword_accuracy=None, entity_total=len(sample["entities"]),
                                   entity_correct=0, entity_accuracy=None)
                    current.append(row)
                    print(json.dumps({"event": "p108_asr", "model": name, "done": index, "pending": len(pending),
                                      "sample_id": sample["id"], "status": row["status"]}, ensure_ascii=False), flush=True)
            finally:
                backend.close()
        elif init_error:
            for sample in pending:
                current.append({
                    "sample_id": sample["id"], "sha256": sample["sha256"], "reference_text": sample["reference_text"],
                    "model": name, "model_version": model_version, "device": device, "status": "not_tested",
                    "error": init_error, "transcript": "", "latency_ms": None, "cer": None,
                })
        by_id = {row["sample_id"]: row for row in current}
        current = [by_id[sample["id"]] for sample in samples if sample["id"] in by_id]
        write_jsonl(result_path, current)
        all_results.extend(current)
        ok = sum(row["status"] == "ok" for row in current)
        model_status[name] = {
            "status": "PASS" if ok == len(samples) else ("NOT TESTED" if ok == 0 else "PARTIAL"),
            "sample_denominator": len(samples), "tested": ok,
            "errors": sum(row["status"] == "error" for row in current),
            "not_tested": sum(row["status"] == "not_tested" for row in current),
            "model_version": model_version, "device": device,
            "gpu_name": next((row.get("gpu_name") for row in current if row.get("gpu_name")), None),
            "init_error": init_error,
        }
    indexed = {(row["sample_id"], row["model"]): row for row in all_results}
    agreement = {}
    for sample in samples:
        a = indexed.get((sample["id"], "sensevoice"))
        b = indexed.get((sample["id"], "paraformer"))
        if a and b and a["status"] == b["status"] == "ok":
            agreement[sample["id"]] = normalize_text(a["transcript"]) == normalize_text(b["transcript"])
    csv_rows = []
    for row in sorted(all_results, key=lambda item: (item["sample_id"], item["model"])):
        sample = next(item for item in samples if item["id"] == row["sample_id"])
        csv_rows.append({
            "sample_id": row["sample_id"], "category": sample["category"], "subcategory": sample["subcategory"],
            "source": sample["source"], "source_type": sample["source_type"], "reference_text": row["reference_text"],
            **{key: row.get(key) for key in ("model", "model_version", "device", "gpu_name", "status", "transcript", "latency_ms", "rtf", "cer", "exact_match", "keyword_correct", "keyword_total", "keyword_accuracy", "entity_correct", "entity_total", "entity_accuracy", "error")},
            "dual_model_agreement": agreement.get(row["sample_id"]),
        })
    write_csv(destination / "results.csv", csv_rows)
    groups = (aggregate_rows(samples, all_results, ("source",)) + aggregate_rows(samples, all_results, ("source_type",))
              + aggregate_rows(samples, all_results, ("category",)) + aggregate_rows(samples, all_results, ("source", "category")))
    for row in groups:
        row["group_type"] = ("source_category" if "source" in row and "category" in row else
                             "source" if "source" in row else "source_type" if "source_type" in row else "category")
    write_csv(destination / "aggregate.csv", groups)
    failed = [row for row in csv_rows if row["status"] != "ok" or (row.get("cer") is not None and row["cer"] > 0)]
    failed.sort(key=lambda row: (row["status"] == "ok", -(row.get("cer") or 0), row["sample_id"], row["model"]))
    write_json(destination / "failures.json", failed)
    agreement_denominator = len(agreement)
    summary = {
        "evaluation_scope": "本地GPU ASR，不是云端结果；参考文本来自manifest，双模型一致仅是一致性指标。",
        "cer_policy": "去除标点与空白后的逐字CER；中文数字与阿拉伯数字ITN差异仍计CER，数字/专名另按aliases计正确率。",
        "keyword_policy": "按manifest关键词条目是否出现计分，不统计同一条目出现次数；背景混合仅以foreground为ASR参考。",
        "sample_denominator": len(samples), "physical_recording_count": 0,
        "dataset_validation": validation["status"], "models": model_status,
        "dual_model_agreement": {
            "denominator": agreement_denominator, "agree": sum(agreement.values()),
            "rate": round(sum(agreement.values()) / agreement_denominator, 6) if agreement_denominator else None,
            "note": "不作为标准答案或准确率",
        },
        "by_source": aggregate_rows(samples, all_results, ("source",)),
        "by_source_type": aggregate_rows(samples, all_results, ("source_type",)),
        "by_category": aggregate_rows(samples, all_results, ("category",)),
        "by_source_and_category": aggregate_rows(samples, all_results, ("source", "category")),
        "failure_rows": len(failed),
        "failure_breakdown": {
            "execution_errors": sum(row["status"] != "ok" for row in csv_rows),
            "cer_nonzero_rows": sum(row.get("cer") is not None and row["cer"] > 0 for row in csv_rows),
            "keyword_miss_rows": sum(row["status"] == "ok" and row.get("keyword_total", 0) > row.get("keyword_correct", 0) for row in csv_rows),
            "entity_miss_rows": sum(row["status"] == "ok" and row.get("entity_total", 0) > row.get("entity_correct", 0) for row in csv_rows),
            "note": "cer_nonzero包含数字ITN差异；须结合逐条transcript及专名指标判断。",
        },
    }
    write_json(destination / "aggregate.json", summary)
    return summary


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=["build", "validate", "asr"])
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument("--models", default=",".join(MODEL_NAMES))
    parser.add_argument("--device", default="cuda:0")
    parser.add_argument("--retry-errors", action="store_true")
    args = parser.parse_args()
    output = args.output.resolve()
    if args.command == "build":
        report = build_dataset(output)
    elif args.command == "validate":
        report = validate_dataset(output)
    else:
        names = [name.strip() for name in args.models.split(",") if name.strip()]
        if not names or any(name not in MODEL_NAMES for name in names):
            parser.error("models仅支持sensevoice,paraformer")
        report = run_asr(output, names, args.device, args.retry_errors)
    print(json.dumps(report, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
