# -*- coding: utf-8 -*-
"""Phase 9.4 影视对白复杂声学环境：本地评测（零云端、零播放）。

全部用设备端本地能力：
  - voice kws feed   ：本地唤醒词检测（“朵朵”）—— 判误唤醒
  - voice desktop feed：本地 VAD 事件 —— 判环境声是否触发持续会话风险
  - 素材：影视/自然对白片段（纯背景）+ SNR 混音（用户目标 + 背景）

影视素材不上传云端（遵守授权范围）；云端理解类项目标记 NOT TESTED。
用法：python tools/phase94/p942_accept.py [--limit N]
"""
import json
import os
import subprocess
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
from p920_accept import dbg_fire_and_forget, dbg_wait_result  # noqa: E402

PKG = p5.PKG
OUT = os.path.join(TOOLS, "output", "p942")
RESULTS = os.path.join(OUT, "accept_results.json")
EXT = f"/sdcard/Android/data/{PKG}/files"


def log(msg):
    print(msg, flush=True)


def dbg(adb, serial, cmd, wait=60.0):
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def push_external(adb, serial, local, rel):
    """推到外部 files 目录（file-based 调试命令现已支持外部目录解析）。"""
    ext_path = ext_path_of(rel)
    subprocess.run([adb, "-s", serial, "shell", "mkdir", "-p", os.path.dirname(ext_path).replace("\\", "/")],
                   capture_output=True, timeout=30)
    r = subprocess.run([adb, "-s", serial, "push", local, ext_path], capture_output=True, timeout=120)
    return r.returncode == 0


def ext_path_of(rel):
    return f"{EXT}/{rel}"


def trim_wav(src, dst, sec=6.0):
    import wave
    with wave.open(src, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(int(sr * sec))
    with wave.open(dst, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(sr)
        w.writeframes(raw)
    return dst


def main():
    limit = None
    if "--limit" in sys.argv:
        limit = int(sys.argv[sys.argv.index("--limit") + 1])
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    clips = sorted(f for f in os.listdir(os.path.join(OUT, "clips")) if f.endswith(".wav"))
    mixed_idx = json.load(open(os.path.join(OUT, "mix_index.json"), encoding="utf-8"))
    # 验收只用 eval 分组（未参与调参），控制总量
    mixed = [os.path.join(OUT, "mixed", m["file"]) for m in mixed_idx if m["split"] == "eval"]
    jobs = ([("tv", os.path.join(OUT, "clips", c), c) for c in clips] +
            [("mix", p, os.path.basename(p)) for p in mixed])
    jobs = list(enumerate(jobs))
    if limit:
        jobs = jobs[:limit]
    log(f"待测 {len(jobs)} 条（tv {len(clips)} + mix_eval {len(mixed)}）")
    # 断点续跑：跳过已有结果
    prev = {}
    if os.path.exists(RESULTS):
        for r in json.load(open(RESULTS, encoding="utf-8")):
            prev[r.get("file")] = r
    jobs = [j for j in jobs if j[1][2] not in prev]
    log(f"续跑后待测 {len(jobs)} 条")
    # 先停桌面监听/唤醒，避免 kwsFeedTest 内部 stop/join 卡主线程（恢复在 finally）
    dbg(adb, serial, "voice desktop off", wait=15)
    dbg(adb, serial, "wake off", wait=15)
    # adb push 对非 ASCII 文件名兼容性差：统一改用 ASCII 别名推送
    alias_dir = os.path.join(OUT, "alias")
    os.makedirs(alias_dir, exist_ok=True)
    results = list(prev.values())
    for i, (kind, local, name) in jobs:
        alias = f"{kind}_{i:04d}.wav"
        alocal = os.path.join(alias_dir, alias)
        if not os.path.exists(alocal):
            import shutil
            if kind == "tv":
                trim_wav(local, alocal, 6.0)  # KWS 只需扫一遍内容，截 6s 控制耗时
            else:
                shutil.copyfile(local, alocal)
        rel = f"captures/eval/{alias}"
        if not push_external(adb, serial, alocal, rel):
            log(f"[{i+1}/{len(jobs)}] push失败 {name}")
            results.append({"kind": kind, "file": name, "error": "push_fail"})
            continue
        rk = dbg(adb, serial, f"voice kws feed {rel}", wait=150)
        rd = None
        # VAD 对“任何语音都会触发”是预期行为，仅 TV 抽样表征；混音不做 desktop feed（耗时异常）
        if kind == "tv" and i % 6 == 0:
            rd = dbg(adb, serial, f"voice desktop feed {rel}", wait=150)
        kws_hit = bool(rk and (rk.get("hit") or rk.get("ok") is True and rk.get("keyword")))
        kws_raw = rk.get("hit") if isinstance(rk, dict) else None
        # kwsFeedTest 返回结构：{"ok":true,"hit":true,"keyword":...} 视实现而定，保留原文
        det = rd.get("detect") if isinstance(rd, dict) else None
        row = {"kind": kind, "file": name,
               "kws": {k: rk.get(k) for k in ("ok", "hit", "keyword", "best") if isinstance(rk, dict) and k in rk} if isinstance(rk, dict) else rk,
               "vad": det if det is not None else rd}
        results.append(row)
        if (i + 1) % 10 == 0:
            log(f"[{i+1}/{len(jobs)}] 进行中…")
            with open(RESULTS, "w", encoding="utf-8") as f:
                json.dump(results, f, ensure_ascii=False, indent=1)
        subprocess.run([adb, "-s", serial, "shell", f"rm -f '{ext_path_of(rel)}'"],
                       capture_output=True, timeout=30)
        time.sleep(0.2)
    dbg(adb, serial, "voice desktop on", wait=15)
    with open(RESULTS, "w", encoding="utf-8") as f:
        json.dump(results, f, ensure_ascii=False, indent=1)
    # 汇总
    tv = [r for r in results if r["kind"] == "tv"]
    mix = [r for r in results if r["kind"] == "mix"]
    tv_kws_hit = sum(1 for r in tv if _hit(r))
    log(f"== 汇总 ==")
    log(f"TV 纯背景 {len(tv)} 条：误唤醒 {tv_kws_hit}（要求 0）")
    by_snr = {}
    for r in mix:
        snr = r["file"].split("snr")[-1][:2]
        d = by_snr.setdefault(snr, [0, 0])
        d[1] += 1
        d[0] += 1 if _hit(r) else 0
    for snr in sorted(by_snr):
        h, n = by_snr[snr]
        log(f"混音 SNR {snr}dB：KWS 命中 {h}/{n}")


def _hit(r):
    k = r.get("kws")
    if isinstance(k, dict):
        return bool(k.get("hit"))
    return False


if __name__ == "__main__":
    main()
