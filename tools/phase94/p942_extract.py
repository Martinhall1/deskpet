# -*- coding: utf-8 -*-
"""Phase 9.4 影视/自然语音测试素材提取（仅本地已授权文件，FFmpeg 只读提取）。

来源（用户本机已存在文件）：
  - 《新闻联播》ts：男女主播交替对白（避开片头配乐，用 silencedetect 选纯语音段）
  - B 站 spoken 视频：单人自然讲述语音
输出 16kHz mono PCM16 wav + 轻量索引（类别/时长/性别估计/能量）。
素材仅本地评测，不入 Git，不上传云端。

用法：python tools/phase94/p942_extract.py
"""
import json
import os
import re
import subprocess
import wave

FFMPEG = r"C:\Program Files\EaseUS\EaseUS Data Recovery Wizard\VideoFileRepairer\ffmpeg.exe"
TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(TOOLS, "output", "p942")
SEG_DIR = os.path.join(OUT, "clips")

SOURCES = [
    {"path": r"D:\admin\Downloads\《新闻联播》 20250322 19_00.ts", "kind": "news_dialogue", "note": "男女主播交替"},
    {"path": r"D:\admin\Downloads\花三个月调研了200位up主的收入，他们明年还会继续当up主吗？【阿Test正经比比】.mp4", "kind": "single_speech", "note": "单人男声讲述"},
    {"path": r"D:\admin\Downloads\当一个激进的中年男性，试着理解自己和世界的关联_哔哩哔哩_bilibili.mp4", "kind": "single_speech", "note": "单人男声讲述"},
    {"path": r"D:\admin\Downloads\假如我生活在前苏联，我能玩什么电子游戏？_哔哩哔哩_bilibili.mp4", "kind": "single_speech", "note": "单人男声讲述"},
]
TARGET_MIN_S = 3.0
TARGET_MAX_S = 15.0
MIN_SEG_S = 2.5


def ff(args, timeout=300):
    r = subprocess.run([FFMPEG, "-y", "-hide_banner"] + args, capture_output=True, text=True,
                       timeout=timeout, encoding="utf-8", errors="replace")
    return r


def detect_speech_segments(src, min_sil_db=-35.0, min_sil_s=0.7):
    """silencedetect 反推语音段（start/end）；无结果时放宽重试。"""
    for db, ds in ((min_sil_db, min_sil_s), (-40.0, 0.5), (-45.0, 0.35)):
        segs = _detect(src, db, ds)
        if segs:
            return segs
    return []


def _detect(src, min_sil_db, min_sil_s):
    r = ff(["-i", src, "-af", f"silencedetect=n={min_sil_db}dB:d={min_sil_s}", "-f", "null", "-"])
    txt = (r.stderr or "") + (r.stdout or "")
    sil_starts = [float(x) for x in re.findall(r"silence_start: ([\d.]+)", txt)]
    sil_ends = [float(x) for x in re.findall(r"silence_end: ([\d.]+)", txt)]
    # 语音段 = 相邻静音间隔
    segs = []
    prev_end = 0.0
    for ss in sil_starts:
        if ss - prev_end >= MIN_SEG_S:
            segs.append((prev_end, ss))
        prev_end = ss
    for i, se in enumerate(sil_ends):
        nxt = sil_starts[i + 1] if i + 1 < len(sil_starts) else None
        if nxt is not None and nxt - se >= MIN_SEG_S:
            segs.append((se, nxt))
            prev_end = nxt
    return segs


def extract_wav(src, start_s, dur_s, dst):
    r = ff(["-ss", f"{start_s:.2f}", "-t", f"{dur_s:.2f}", "-i", src,
            "-vn", "-ac", "1", "-ar", "16000", "-acodec", "pcm_s16le", dst])
    return os.path.exists(dst) and os.path.getsize(dst) > 1000


def clip_features(path):
    """时长/RMS/峰值/简单基音估计（自相关，110-280Hz）→ 性别粗分。"""
    import numpy as np
    with wave.open(path, "rb") as w:
        sr = w.getframerate()
        x = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype(np.float64) / 32768.0
    if len(x) < sr:
        return {}
    rms = float(np.sqrt(np.mean(x * x)))
    peak = float(np.max(np.abs(x)))
    # 基音：40ms 窗、10ms 步，自相关 110-280Hz
    win, hop = int(0.04 * sr), int(0.01 * sr)
    f0s = []
    for i in range(0, len(x) - win, hop):
        seg = x[i:i + win] * np.hanning(win)
        if np.sqrt(np.mean(seg * seg)) < 0.01:
            continue
        ac = np.correlate(seg, seg, "full")[win - 1:]
        lo, hi = int(sr / 280), int(sr / 110)
        if hi >= len(ac):
            continue
        k = lo + int(np.argmax(ac[lo:hi]))
        if ac[k] > 0.3 * ac[0]:
            f0s.append(sr / k)
    f0_med = float(np.median(f0s)) if f0s else 0.0
    gender = "F" if f0_med > 190 else ("M" if f0_med > 0 else "?")
    return {"dur_s": round(len(x) / sr, 1), "rms": round(rms, 4), "peak": round(peak, 3),
            "f0_med": round(f0_med, 0), "gender": gender}


def main():
    os.makedirs(SEG_DIR, exist_ok=True)
    index = []
    for src in SOURCES:
        p = src["path"]
        if not os.path.exists(p):
            print(f"SKIP 不存在: {p}")
            continue
        segs = detect_speech_segments(p)
        print(f"{os.path.basename(p)}: 语音段 {len(segs)}")
        base = re.sub(r"[^\w\u4e00-\u9fff]+", "_", os.path.splitext(os.path.basename(p))[0])[:24]
        picked = 0
        for i, (s0, s1) in enumerate(segs):
            dur = s1 - s0
            if dur < TARGET_MIN_S:
                continue
            if dur > TARGET_MAX_S:
                dur = TARGET_MAX_S  # 长讲述段截取前 15s
            if picked >= 15:  # 每源最多 15 段
                break
            dst = os.path.join(SEG_DIR, f"{base}_{i:03d}.wav")
            if not extract_wav(p, s0, dur, dst):
                continue
            feat = clip_features(dst)
            if not feat or feat.get("rms", 0) < 0.005:
                os.remove(dst)
                continue
            feat.update({"file": os.path.basename(dst), "src": os.path.basename(p),
                         "kind": src["kind"], "note": src["note"],
                         "t0_s": round(s0, 1), "t1_s": round(s1, 1)})
            index.append(feat)
            picked += 1
    with open(os.path.join(OUT, "clip_index.json"), "w", encoding="utf-8") as f:
        json.dump(index, f, ensure_ascii=False, indent=1)
    print(f"提取 {len(index)} 段 → {SEG_DIR}")
    for it in index:
        print(f"  {it['file']} {it['dur_s']}s {it['gender']} f0={it['f0_med']} rms={it['rms']} {it['kind']}")


if __name__ == "__main__":
    main()
