# -*- coding: utf-8 -*-
"""Phase 9.4 真实 ASR 对照实验（复用已有录音，不重新播放）。

配置组：
  A vc_raw        VC 原始录音（p930 chain raw + p921 m2 vc）
  B vc_proc       VC 正式AGC后（p930 chain proc，真实 AudioEngine 产出）
  C mic_raw       MIC 原始录音（p930 chain raw + p921 m2 mic）
  D mic_proc      MIC 正式AGC后（p930 chain proc）
  E mic_soft      MIC raw → 离线复现正式AGC + 真软限幅（agc_offline F组）
  F vr_agc        VR 原始（p921 m1）→ 离线复现正式AGC
  G unproc_agc    UNPROCESSED 原始（p921 m1）→ 离线复现正式AGC

标准答案分级（见 manifest text_expected）：
  A/B级：clear_short / question / name_call / list_chat（历史会话转录，较可靠）
  C级  ：ask_s481t3（expected 与 asr 不一致，仅算相对转录一致性）

调用：设备端 Debug 命令 voice asr <相对路径>（key 不出设备），费用记入 budget.py 账本。
输出：tools/output/p94/asr_eval.json
"""
import json
import os
import re
import subprocess
import sys
import time
import wave

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
from p920_accept import dbg_fire_and_forget, dbg_wait_result  # noqa: E402
import agc_offline  # noqa: E402
import budget  # noqa: E402

PKG = p5.PKG
SR = 16000
OUT = os.path.join(TOOLS, "output", "p94")
WAV_DIR = os.path.join(OUT, "eval_wav")
P921 = os.path.join(TOOLS, "output", "p921")
ASR_MODEL = "qwen3-asr-flash"

REFS = {
    "clear_short": ("朵朵，我跟你说，我们今天去看了包包。", "AB"),
    "question": ("我问你，我叫什么名字？", "AB"),
    "name_call": ("朵朵。", "AB"),
    "list_chat": ("不要。", "AB"),
    "ask": ("你怎么不问问我今天玩了什么呀？", "C"),
}
CHAIN_CLIPS = [("clear_short", "s577", "s578"), ("question", "s579", "s580"), ("name_call", "s581", "s582")]
# chain 文件号：natural(VC) s577-582，natural_mic s583-588，顺序同 CHAIN_CLIPS
M2_CLIPS = ["ask_s481t3", "clear_short_s463t9_strong", "clear_short_s463t9_weak",
            "question_s476t8", "name_call_s476t10", "list_chat_s498t12"]
M2_TAG = {"ask_s481t3": "ask", "clear_short_s463t9_strong": "clear_short",
          "clear_short_s463t9_weak": "clear_short", "question_s476t8": "question",
          "name_call_s476t10": "name_call", "list_chat_s498t12": "list_chat"}
M1_CLIPS = ["question_s476t8", "clear_short_s463t9"]


def log(msg):
    print(msg, flush=True)


def norm(s):
    return re.sub(r"[^0-9a-zA-Z一-鿿]", "", s or "").lower()


def cer(ref, hyp):
    r, h = norm(ref), norm(hyp)
    if not r:
        return None
    m, n = len(r), len(h)
    dp = list(range(n + 1))
    for i in range(1, m + 1):
        prev, dp[0] = dp[0], i
        for j in range(1, n + 1):
            cur = dp[j]
            dp[j] = min(dp[j] + 1, dp[j - 1] + 1, prev + (0 if r[i - 1] == h[j - 1] else 1))
            prev = cur
    return round(dp[n] / m * 100, 1)


def keywords(ref, hyp):
    ref_n, hyp_n = norm(ref), norm(hyp)
    digits = [c for c in ref_n if c.isdigit()]
    return {
        "digits_total": len(digits),
        "digits_hit": sum(1 for c in digits if c in hyp_n),
    }


def head_tail(ref, hyp):
    r, h = norm(ref), norm(hyp)
    if not r or not h:
        return {"head_ok": None, "tail_ok": None}
    return {
        "head_ok": h.startswith(r[:1]) or r[:2] in h[:8],
        "tail_ok": h.endswith(r[-1:]) or r[-2:] in h[-8:],
    }


def read_wav(path):
    with wave.open(path, "rb") as w:
        return np_from(w.readframes(w.getnframes()))


def np_from(raw):
    import numpy as np
    return np.frombuffer(raw, dtype="<i2").astype(np.float64)


def write_wav(path, x):
    import numpy as np
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with wave.open(path, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
        w.writeframes(np.clip(np.round(x), -32768, 32767).astype("<i2").tobytes())


def pull_chain(adb, serial):
    """从设备拉取 p930 chain 录音 s577-s590 raw/proc 到本地（遍历全部日期目录）。"""
    base_remote = f"/sdcard/Android/data/{PKG}/files/captures/audio"
    r = adb_shell(adb, serial, ["ls", base_remote], timeout=30)
    dates = [l.strip() for l in r.stdout.splitlines() if l.strip() and " " not in l.strip()]
    if not dates:
        raise SystemExit("captures/audio 下无日期目录")
    local = os.path.join(OUT, "chain")
    os.makedirs(local, exist_ok=True)
    want = [f"s{n}_{k}.wav" for n in range(577, 591) for k in ("raw", "proc")]
    pulled = {}
    for name in want:
        loc = os.path.join(local, name)
        if not os.path.exists(loc):
            for d in sorted(dates, reverse=True):
                remote = f"{base_remote}/{d}/{name}"
                rr = subprocess.run([adb, "-s", serial, "pull", remote, loc], capture_output=True, timeout=120)
                if os.path.exists(loc):
                    break
        if os.path.exists(loc):
            pulled[name] = loc
    log(f"chain 录音：目标 {len(want)}，拉到 {len(pulled)}")
    return pulled


def adb_shell(adb, serial, args, timeout=30):
    return subprocess.run([adb, "-s", serial, "shell"] + args, capture_output=True, text=True,
                          timeout=timeout, encoding="utf-8", errors="replace")


def build_samples(chain):
    """返回 [{variant, tag, grade, ref, path, note}]，path 为待上传的本地 wav。"""
    import numpy as np
    samples = []

    def add(variant, tag, src_path, note, proc=None):
        ref, grade = REFS[tag]
        x, _ = load_i16(src_path)
        if proc == "engine_soft":
            y, _, _ = agc_offline.agc_engine_soft(x)
        elif proc == "engine":
            y, _ = agc_offline.agc_engine(x)
        else:
            y = x
        name = f"{variant}__{note}.wav"
        loc = os.path.join(WAV_DIR, name)
        write_wav(loc, y)
        samples.append({"variant": variant, "tag": tag, "grade": grade, "ref": ref,
                        "path": loc, "name": name, "note": note})

    # chain：VC s577-582 / MIC s583-588，每组 3 clip × 2 rep
    for idx, (tag, s_a, s_b) in enumerate(CHAIN_CLIPS):
        for src, variant_raw, base in (("vc", "A_vc_raw", 577), ("mic", "C_mic_raw", 583)):
            for rep in (0, 1):
                n = base + idx * 2 + rep
                raw = chain.get(f"s{n}_raw.wav")
                pro = chain.get(f"s{n}_proc.wav")
                if raw:
                    add(variant_raw, tag, raw, f"chain_{src}_{tag}_r{rep}")
                    if src == "mic":
                        add("E_mic_soft", tag, raw, f"chain_mic_{tag}_r{rep}", proc="engine_soft")
                if pro and src == "vc":
                    add("B_vc_proc", tag, pro, f"chain_vc_{tag}_r{rep}")
                if pro and src == "mic":
                    add("D_mic_proc", tag, pro, f"chain_mic_{tag}_r{rep}")
    # m2：vc/mic 各 6 条（strong/weak 档无 _normal 后缀）
    for clip in M2_CLIPS:
        tag = M2_TAG[clip]
        suffix = "" if ("strong" in clip or "weak" in clip) else "_normal"
        for src, variant in (("vc", "A_vc_raw"), ("mic", "C_mic_raw")):
            p = os.path.join(P921, f"p921_m2_{src}_mat_{clip}{suffix}.wav")
            if os.path.exists(p):
                add(variant, tag, p, f"m2_{src}_{clip}")
                if src == "mic":
                    add("E_mic_soft", tag, p, f"m2_mic_{clip}", proc="engine_soft")
    # m1：vr/unproc × 2 clips × 2 reps → 离线正式 AGC
    for src, variant in (("vr", "F_vr_agc"), ("unprocessed", "G_unproc_agc")):
        for clip in M1_CLIPS:
            tag = "question" if clip.startswith("question") else "clear_short"
            for rep in (0, 1):
                p = os.path.join(P921, f"p921_m1_{src}_mat_{clip}_{rep}.wav")
                if os.path.exists(p):
                    add(variant, tag, p, f"m1_{src}_{clip}_r{rep}", proc="engine")
    return samples


def load_i16(path):
    with wave.open(path, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    return np_from(raw), sr


def push_and_transcribe(adb, serial, samples):
    remote_dir = f"/sdcard/Android/data/{PKG}/files/captures/eval"
    adb_shell(adb, serial, ["mkdir", "-p", remote_dir], timeout=30)
    results = []
    for i, s in enumerate(samples):
        with wave.open(s["path"], "rb") as w:
            dur = w.getnframes() / w.getframerate()
        rel = f"captures/eval/{s['name']}"
        est = budget.estimate("asr", ASR_MODEL, audio_sec=dur)
        if not budget.reserve("asr", est, s["name"]):
            log(f"[预算不足] 停止：{s['name']} est={est}")
            break
        r = subprocess.run([adb, "-s", serial, "push", s["path"], f"{remote_dir}/{s['name']}"],
                           capture_output=True, timeout=120)
        if r.returncode != 0:
            budget.abort_reserve(est)
            log(f"[push失败] {s['name']}: {r.stderr.decode(errors='replace')[:120]}")
            continue
        cmd = f"voice asr {rel}"
        dbg_fire_and_forget(adb, serial, cmd)
        res = dbg_wait_result(adb, serial, cmd, timeout=90.0)
        if not res or res.get("error") == "timeout":
            budget.abort_reserve(est)
            log(f"[超时] {s['name']}")
            results.append({**{k: s[k] for k in ("variant", "tag", "grade", "ref", "note")},
                            "ok": False, "error": "timeout"})
            continue
        ok = bool(res.get("ok"))
        usage = res.get("usage") or {}
        budget.commit("asr", ASR_MODEL, note=f"{s['variant']}/{s['note']}", audio_sec=dur,
                      usage=usage, actual_cny=res.get("est_cny"), ms=res.get("ms"),
                      reserved_cny=est)
        text = res.get("text", "")
        row = {**{k: s[k] for k in ("variant", "tag", "grade", "ref", "note")},
               "ok": ok, "text": text, "ms": res.get("ms"),
               "cer": cer(s["ref"], text) if s["grade"] == "AB" else None,
               **keywords(s["ref"], text), **head_tail(s["ref"], text)}
        results.append(row)
        st = "OK " if ok else "ERR"
        log(f"[{i+1}/{len(samples)}] {st} {s['variant']:<12} {s['note']:<28} "
            f"cer={row['cer']} text={text[:40]!r}")
        time.sleep(0.4)
    return results


def aggregate(results):
    by = {}
    for r in results:
        v = by.setdefault(r["variant"], {"n": 0, "ok": 0, "empty": 0, "cers": [],
                                         "head": [], "tail": [], "d_hit": 0, "d_tot": 0, "ms": []})
        v["n"] += 1
        if r.get("ok"):
            v["ok"] += 1
        t = (r.get("text") or "").strip()
        if not t:
            v["empty"] += 1
        if r.get("cer") is not None:
            v["cers"].append(r["cer"])
        if r.get("head_ok") is not None:
            v["head"].append(bool(r["head_ok"]))
            v["tail"].append(bool(r["tail_ok"]))
        v["d_hit"] += r.get("digits_hit", 0)
        v["d_tot"] += r.get("digits_total", 0)
        if r.get("ms"):
            v["ms"].append(r["ms"])
    out = {}
    for k, v in by.items():
        out[k] = {
            "n": v["n"], "asr_ok_rate": round(v["ok"] / max(1, v["n"]) * 100, 1),
            "empty_rate": round(v["empty"] / max(1, v["n"]) * 100, 1),
            "cer_med": round(float(np_median(v["cers"])), 1) if v["cers"] else None,
            "head_keep_rate": round(sum(v["head"]) / max(1, len(v["head"])) * 100, 1) if v["head"] else None,
            "tail_keep_rate": round(sum(v["tail"]) / max(1, len(v["tail"])) * 100, 1) if v["tail"] else None,
            "digits_hit": f"{v['d_hit']}/{v['d_tot']}",
            "asr_ms_med": int(np_median(v["ms"])) if v["ms"] else None,
        }
    return out


def np_median(a):
    import numpy as np
    return float(np.median(a)) if a else 0.0


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT, exist_ok=True)
    chain = pull_chain(adb, serial)
    samples = build_samples(chain)
    log(f"样本总数：{len(samples)}")
    results = push_and_transcribe(adb, serial, samples)
    agg = aggregate(results)
    report = {"model": ASR_MODEL, "budget": budget.summary(), "aggregate": agg, "samples": results}
    with open(os.path.join(OUT, "asr_eval.json"), "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=1)
    log("== 汇总 ==")
    log(json.dumps(agg, ensure_ascii=False, indent=1))
    log("预算：" + json.dumps(budget.summary(), ensure_ascii=False))


if __name__ == "__main__":
    main()
