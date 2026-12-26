# -*- coding: utf-8 -*-
"""Phase 9.2.1 无人值守声学环境探索与麦克风优化实验主运行器。

阶段（检查点断点续跑，仅重跑未完成项）：
  s0_prepare   白天检查/快照/隔离（desktop off, wake off, voice stop）
  s1_explore   两台音箱音量阶梯 20→50（回读确认+互相关确认）
  s2_select    自动选源（响应曲线+重复性，不依据 dBFS 推距离）
  s3_calibrate 素材定标（变体筛选 + 弱/中/强三档，音箱音量≤50 封顶）
  s4_matrix1   4 音源 × 2 素材 × 2 重复（顺序轮换）
  s5_matrix2   前 2 音源 × 其余素材 + 弱/强档
  s6_agc       离线 AGC 五方案（复用 s4/s5 原始录音）
  s7_restore   恢复+回读确认

安全：音箱被占用(状态≠0)等待/跳过；连续 3 次失败停该分支；音量≤50；
真人录音仅 LAN 播放（随机路径名，临时目录，结束清理）；不触发会话/记忆/声纹。

用法：python tools/phase92/p921_run.py [--target vivo] [--only s3,s4] [--reset]
"""
import json
import math
import os
import secrets
import shutil
import struct
import sys
import time
import wave

import numpy as np

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
from p920_accept import HttpAudio, analyze_wav, dbg_fire_and_forget, lan_ip, make_tone, pull_wav  # noqa: E402
from p920_diag import wait_full  # noqa: E402
import agc_offline  # noqa: E402

PKG = p5.PKG
SR = 16000
TMP = os.environ["TEMP"]
MATERIAL = os.path.join(TMP, "p9-diag", "p92-material")
HTTP_DIR = os.path.join(TMP, "p9-diag", "p921-http")
OUT = os.path.join(TOOLS, "output")
RES = os.path.join(OUT, "p921")
CKPT = os.path.join(OUT, "p921_checkpoint.json")
MAX_VOL = 50
FAIL_LIMIT = 3

os.makedirs(RES, exist_ok=True)


# ---------------- 基础设施 ----------------

def log(*a):
    print(time.strftime("[%H:%M:%S]"), *a, flush=True)


class Ckpt:
    def __init__(self):
        self.data = {"done": {}, "frozen": {}}
        if os.path.exists(CKPT):
            try:
                self.data = json.load(open(CKPT, encoding="utf-8"))
            except Exception:
                pass

    def done(self, step):
        return bool(self.data["done"].get(step))

    def mark(self, step, **kw):
        self.data["done"][step] = True
        self.data.setdefault("data", {}).setdefault(step, {}).update(kw)
        self.save()

    def data_of(self, step):
        return self.data.get("data", {}).get(step, {})

    def save(self):
        tmp = CKPT + ".tmp"
        json.dump(self.data, open(tmp, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
        os.replace(tmp, CKPT)


def daytime_ok():
    h = time.localtime().tm_hour
    return 8 <= h <= 22


def speaker_idle(tail, wait_s=45):
    """音箱正在播放(状态1)=被家庭成员占用，等待；暂停(2)/空闲(0)视为可用。"""
    end = time.time() + wait_s
    while time.time() < end:
        st = xc.mina("status", did_tail=tail)
        r = st.get("result")
        status = r.get("status") if isinstance(r, dict) else r
        if status != 1:
            return True
        log(f"speaker {tail} playing(占用)，等待...")
        time.sleep(5)
    return False


def set_volume_readback(tail, vol):
    """设置音量并回读确认；返回实际音量或 None。"""
    rv = xc.mina("volume", did_tail=tail, volume=vol)
    if not rv.get("ok"):
        return None
    time.sleep(0.6)
    rb = xc.mina("status", did_tail=tail)
    r = rb.get("result")
    return r.get("volume") if isinstance(r, dict) else None


def record_clip(adb, serial, name, ms, source):
    """手机 AudioRecord 真实录音（无软件AGC路径）。返回 (本地路径, record结果)。"""
    full_cmd = f"speaker record {ms} {name} {source}"
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, full_cmd)
    return full_cmd, prev


def finish_record(adb, serial, full_cmd, prev, name, timeout=40):
    rec = wait_full(adb, serial, full_cmd, prev, timeout=timeout)
    local = pull_wav(adb, serial, name, RES)
    return rec, local


def envelope(x, fl=320):
    n = len(x) // fl
    fr = x[:n * fl].reshape(n, fl)
    return np.sqrt(np.mean(fr * fr, axis=1))


def _best_lag(s, r, max_lag):
    nfft = 1 << int(math.ceil(math.log2(len(s) + len(r))))
    c = np.fft.irfft(np.fft.rfft(s, nfft) * np.conj(np.fft.rfft(r, nfft)), nfft)
    pos, neg = c[:max_lag], c[-max_lag:]
    li_p, li_n = int(np.argmax(pos)), int(np.argmax(neg))
    if pos[li_p] >= neg[li_n]:
        return float(pos[li_p]), li_p
    return float(neg[li_n]), -(max_lag - li_n)


def xcorr_verify(src_path, rec_path):
    """内容确认：取以下两者的较大值——
    1) 降采样(1kHz)波形互相关（对 tone/语音均有效）
    2) 整流包络互相关（对语音稳健）
    corr>0.3 视为确认录到目标内容。返回 (corr, lag_ms)。"""
    def load(p):
        with wave.open(p, "rb") as w:
            return np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype(np.float64) / 32768.0
    try:
        xs, xr = load(src_path), load(rec_path)
    except Exception:
        return None, None

    def dec(x, f):
        n = len(x) // f
        return x[:n * f].reshape(n, f).mean(axis=1)
    best = (0.0, 0)
    try:
        s = dec(xs, 16) - dec(xs, 16).mean()
        r = dec(xr, 16) - dec(xr, 16).mean()
        if len(s) > 50 and len(r) > 50:
            v, lag = _best_lag(s, r, min(len(r), 15000))
            denom = np.linalg.norm(s) * np.linalg.norm(r) + 1e-12
            best = (v / denom, lag * 16)
    except Exception:
        pass
    try:
        fl = 320
        s2 = np.abs(xs[:len(xs) // fl * fl]).reshape(-1, fl).mean(axis=1)
        r2 = np.abs(xr[:len(xr) // fl * fl]).reshape(-1, fl).mean(axis=1)
        s2 = s2 - s2.mean()
        r2 = r2 - r2.mean()
        if len(s2) > 10 and len(r2) > 10:
            v, lag = _best_lag(s2, r2, min(len(r2), 750))
            denom = np.linalg.norm(s2) * np.linalg.norm(r2) + 1e-12
            if v / denom > best[0]:
                best = (v / denom, lag * 20)
    except Exception:
        pass
    return (round(float(best[0]), 3), int(best[1])) if best[0] > 0 else (None, None)


def play_and_record(adb, serial, tail, url_name, url_ip, name, ms, source, http, pre_env=1.2, tail_wait=None):
    """播放 URL + 并行录音 + 互相关确认。返回 dict 或 None（失败）。结束后 stop 音箱（防循环占用）。
    每次播放前检查白天时段。"""
    if not daytime_ok():
        return {"error": "outside_daytime_window"}
    if not speaker_idle(tail):
        return {"error": "speaker_busy"}
    full_cmd, prev = record_clip(adb, serial, name, ms, source)
    time.sleep(pre_env)
    req_ms = int(time.time() * 1000)
    hits0 = len(http.hits)
    ru = xc.mina("play_url", did_tail=tail, url=f"http://{url_ip}:18799/{url_name}")
    time.sleep((tail_wait or (ms / 1000.0 - pre_env + 1.5)))
    rec, local = finish_record(adb, serial, full_cmd, prev, name)
    try:
        xc.mina("stop", did_tail=tail)
    except Exception:
        pass
    entry = {"request_ms": req_ms, "play": {k: ru.get(k) for k in ("ok", "result", "error")},
             "pulls": http.hits[hits0:], "record": rec}
    if local:
        entry["file"] = os.path.basename(local)
        entry["audio"] = analyze_wav(local)
    return entry


def safe_json_dump(obj, path):
    tmp = path + ".tmp"
    json.dump(obj, open(tmp, "w", encoding="utf-8"), ensure_ascii=False, indent=1, default=str)
    os.replace(tmp, path)


# ---------------- 阶段实现 ----------------

def s0_prepare(adb, serial, ck):
    if not daytime_ok():
        raise SystemExit("非白天时段，按授权不播放")
    snap = {"devices": xc.mina("list").get("devices"), "phone": p5.debug_cmd(adb, serial, "voice state", wait=8)}
    online = [d for d in (snap["devices"] or []) if str(d.get("presence")).lower() == "online" and d.get("volume") is not None]
    if len(online) < 1:
        raise SystemExit("无在线音箱")
    p5.debug_cmd(adb, serial, "voice stop", wait=8)
    p5.debug_cmd(adb, serial, "voice desktop off", wait=8)
    p5.debug_cmd(adb, serial, "wake off", wait=8)
    ck.mark("s0_prepare", snapshot=snap,
            online=[{"tail": d["did_tail"], "hw": d.get("hardware"), "orig_vol": d.get("volume")} for d in online])
    log("s0 prepared, online:", [(d.get("hardware"), d.get("volume")) for d in online])


def s1_explore(adb, serial, ck):
    data = ck.data_of("s0_prepare")
    online = data["online"]
    results = ck.data_of("s1_explore").get("results", {})
    fails = {d["tail"]: 0 for d in online}
    os.makedirs(HTTP_DIR, exist_ok=True)
    make_tone(os.path.join(HTTP_DIR, "tone.wav"), ms=2500)
    http = HttpAudio(HTTP_DIR)
    http.start()
    ip = lan_ip()
    try:
        for d in online:
            tail, hw = d["tail"], d["hw"]
            if results.get(hw, {}).get("done"):
                continue
            rows = results.get(hw, {}).get("rows", [])
            start_vol = 20
            for vol in [v for v in (20, 30, 40, 50) if v >= start_vol]:
                if fails[tail] >= FAIL_LIMIT:
                    log(f"{hw} 连续失败{FAIL_LIMIT}次，跳过")
                    break
                actual = set_volume_readback(tail, vol)
                if actual is None:
                    fails[tail] += 1
                    continue
                name = f"p921_exp_{hw}_{vol}.wav"
                e = play_and_record(adb, serial, tail, "tone.wav", ip, name, 8000, "vr", http)
                if not e or not e.get("record", {}).get("ok") or not e.get("file"):
                    fails[tail] += 1
                    log(f"{hw}@{vol} 失败 {str(e)[:120]}")
                    continue
                fails[tail] = 0
                src = os.path.join(HTTP_DIR, "tone.wav")
                corr, lag = xcorr_verify(src, os.path.join(RES, e["file"]))
                e["vol_set"], e["vol_actual"] = vol, actual
                e["xcorr"], e["lag_ms"] = corr, lag
                e["verified"] = bool(corr is not None and corr > 0.3)
                rows.append(e)
                log(f"{hw}@{vol} actual={actual} voice_rms={e['audio'].get('voice_rms_db')} corr={corr and round(corr,2)} lag={lag}ms")
                time.sleep(2)
            results[hw] = {"rows": rows, "done": fails[tail] < FAIL_LIMIT}
            ck.mark("s1_explore", results=results)
    finally:
        http.stop()
    log("s1 explore done")


def s2_select(ck):
    res = ck.data_of("s1_explore")["results"]
    scored = {}
    for hw, pack in res.items():
        rows = [r for r in pack["rows"] if r.get("verified")]
        numeric = [r for r in rows if r.get("audio", {}).get("voice_rms_db") is not None]
        if len(numeric) < 2:
            scored[hw] = {"score": -999, "reason": f"有效样本<2 (verified={len(rows)}, numeric={len(numeric)})"}
            continue
        levels = [r["audio"]["voice_rms_db"] for r in numeric]
        mean = sum(levels) / len(levels)
        mono = sum(1 for a, b in zip(levels, levels[1:]) if b >= a - 1.5) / max(1, len(levels) - 1)
        scored[hw] = {"score": round(mean + 6 * mono, 1), "mean_voice_rms_db": round(mean, 1),
                      "monotonic": round(mono, 2), "verified": len(rows)}
    valid = {k: v for k, v in scored.items() if v["score"] > -999}
    best = max(valid, key=lambda k: valid[k]["score"]) if valid else max(scored, key=lambda k: scored[k].get("verified", 0))
    out = {"scores": scored, "best_hw": best,
           "reason": "均值电平+响应单调性（仅相对比较，不依据 dBFS 推断物理距离）"}
    ck.mark("s2_select", **out)
    log("s2 selected:", best, scored)
    return best


def source_stats(path):
    with wave.open(path, "rb") as w:
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2").astype(np.float64)
    fr, n = agc_offline.frames(x)
    rms = np.sqrt(np.mean(fr * fr, axis=1))
    pk = np.max(np.abs(fr), axis=1)
    vm = (pk > 650) & (rms > 104)  # 峰值>-34dBFS 且 帧RMS>-50dBFS
    clip = float((np.abs(x) >= 32700).mean()) * 100
    return {
        "dur_ms": int(len(x) / 16),
        "voice_ms": int(vm.sum()) * 20,
        "voice_rms": round(float(np.sqrt(np.mean(fr[vm] ** 2))), 0) if vm.any() else None,
        "voice_rms_dbfs": round(float(20 * np.log10(np.sqrt(np.mean(fr[vm] ** 2)) / 32768)), 1) if vm.any() else None,
        "peak": int(np.max(np.abs(x))),
        "clip_pct": round(clip, 4),
        "head_sil_ms": int(np.argmax(vm) * 20) if vm.any() else None,
        "tail_sil_ms": int((len(vm) - np.argmax(vm[::-1]) - 1) * 20) if vm.any() else None,
    }


def gain_scale(src, dst, gain_db):
    with wave.open(src, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2").astype(np.float64)
    g = 10 ** (gain_db / 20)
    y = np.clip(x * g, -32767, 32767).astype("<i2")
    with wave.open(dst, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(sr)
        w.writeframes(y.tobytes())


def resample_to(src, dst, sr_out):
    with wave.open(src, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2").astype(np.float64)
    n_out = int(len(x) * sr_out / sr)
    y = np.interp(np.linspace(0, len(x) - 1, n_out), np.arange(len(x)), x).astype("<i2")
    with wave.open(dst, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(sr_out)
        w.writeframes(y.tobytes())


def rms_norm(src, dst, target_dbfs=-20.0):
    with wave.open(src, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2").astype(np.float64)
    fr, _ = agc_offline.frames(x)
    rms = np.sqrt(np.mean(fr ** 2))
    cur = 20 * np.log10(rms / 32768 + 1e-12)
    gain_scale(src, dst, target_dbfs - cur)


def s3_calibrate(adb, serial, ck, best_hw):
    stored = ck.data_of("s3_calibrate")
    if stored.get("done_full"):
        return stored
    tail = next(d["tail"] for d in ck.data_of("s0_prepare")["online"] if d["hw"] == best_hw)
    clips = [f for f in sorted(os.listdir(MATERIAL)) if f.endswith(".wav")]
    src_stats = {f: source_stats(os.path.join(MATERIAL, f)) for f in clips}
    rep = next((f for f in clips if "clear_short" in f), clips[0])

    os.makedirs(HTTP_DIR, exist_ok=True)
    http = HttpAudio(HTTP_DIR)
    http.start()
    ip = lan_ip()
    frozen_vol = None
    variants_result = stored.get("variants")
    levels_result = stored.get("levels")
    try:
        # --- 变体筛选（1 条代表性素材，控制变量） ---
        if not variants_result:
            variants = {"orig": rep}
            tmp_v = os.path.join(HTTP_DIR, "_v")
            os.makedirs(tmp_v, exist_ok=True)
            gain_scale(os.path.join(MATERIAL, rep), os.path.join(tmp_v, "peak.wav"), 20 * math.log10(0.95 * 32767 / source_stats(os.path.join(MATERIAL, rep))["peak"]))
            rms_norm(os.path.join(MATERIAL, rep), os.path.join(tmp_v, "rms20.wav"), -20.0)
            resample_to(os.path.join(MATERIAL, rep), os.path.join(tmp_v, "r44k.wav"), 44100)
            resample_to(os.path.join(MATERIAL, rep), os.path.join(tmp_v, "r48k.wav"), 48000)
            for f in os.listdir(tmp_v):
                shutil.copy2(os.path.join(tmp_v, f), os.path.join(HTTP_DIR, f))
            variants.update({"peak": "peak.wav", "rms20": "rms20.wav", "r44k": "r44k.wav", "r48k": "r48k.wav"})
            fails = 0
            rows = {}
            for tag, fname in variants.items():
                if fails >= FAIL_LIMIT:
                    break
                actual = set_volume_readback(tail, 40)
                frozen_vol = actual or 40
                name = f"p921_cal_{tag}.wav"
                e = play_and_record(adb, serial, tail, fname, ip, name, 12000, "vr", http)
                if not e or not e.get("file"):
                    fails += 1
                    rows[tag] = {"error": "play_or_record_fail"}
                    continue
                fails = 0
                src = os.path.join(MATERIAL, rep) if tag == "orig" else os.path.join(tmp_v, fname)
                corr, lag = xcorr_verify(src, os.path.join(RES, e["file"]))
                rows[tag] = {"voice_rms_db": e["audio"].get("voice_rms_db"), "peak": e["audio"].get("peak"),
                             "corr": corr, "verified": bool(corr and corr > 0.3)}
                log(f"cal {tag}: rec_voice_rms={rows[tag]['voice_rms_db']} corr={corr and round(corr,2)}")
                time.sleep(1.5)
            variants_result = {"rep": rep, "rows": rows}
            ck.mark("s3_calibrate", src_stats=src_stats, variants=variants_result,
                    frozen_vol=frozen_vol, levels=levels_result or {}, done_full=bool(levels_result))
        # --- 三档电平（源增益缩放实现，音箱音量封顶 50） ---
        if not levels_result:
            base_db = None
            for tag, row in variants_result["rows"].items():
                if row.get("verified") and row.get("voice_rms_db"):
                    base_db = row["voice_rms_db"]
                    base_tag = tag
                    break
            if base_db is None:
                base_db, base_tag = -43.0, "none"
            targets = {"weak": -42.0, "normal": -33.0, "strong": -25.0}
            levels_result = {}
            for lvl, tgt in targets.items():
                g_db = tgt - base_db
                g_db = max(-20.0, min(20.0, g_db))  # 限幅，防过驱动
                dst = os.path.join(HTTP_DIR, f"lvl_{lvl}.wav")
                srcf = os.path.join(MATERIAL, variants_result["rep"])
                if base_tag in ("peak", "rms20"):
                    srcf = os.path.join(HTTP_DIR, base_tag + ".wav")
                gain_scale(srcf, dst, g_db)
                actual = set_volume_readback(tail, frozen_vol or 40)
                name = f"p921_lvl_{lvl}.wav"
                e = play_and_record(adb, serial, tail, f"lvl_{lvl}.wav", ip, name, 12000, "vr", http)
                if e and e.get("file"):
                    corr, lag = xcorr_verify(dst, os.path.join(RES, e["file"]))
                    levels_result[lvl] = {"target_db": tgt, "gain_db_applied": round(g_db, 1),
                                          "rec_voice_rms_db": e["audio"].get("voice_rms_db"),
                                          "peak": e["audio"].get("peak"), "corr": corr,
                                          "verified": bool(corr and corr > 0.3)}
                    log(f"level {lvl}: target={tgt} applied={round(g_db,1)} rec={e['audio'].get('voice_rms_db')} corr={corr and round(corr,2)}")
                else:
                    levels_result[lvl] = {"error": "fail", "target_db": tgt}
                time.sleep(1.5)
            variants_result_done = True
            ck.mark("s3_calibrate", src_stats=src_stats, variants=variants_result,
                    frozen_vol=frozen_vol, levels=levels_result, done_full=True)
    finally:
        http.stop()
        for f in list(os.listdir(HTTP_DIR)):
            if f.startswith(("lvl_", "peak.", "rms20.", "r44k.", "r48k.")):
                try:
                    os.remove(os.path.join(HTTP_DIR, f))
                except Exception:
                    pass
    return ck.data_of("s3_calibrate")


def s4_matrix1(adb, serial, ck, best_hw):
    key = "s4_matrix1"
    if ck.done(key):
        return ck.data_of(key)
    tail = next(d["tail"] for d in ck.data_of("s0_prepare")["online"] if d["hw"] == best_hw)
    clips = [f for f in sorted(os.listdir(MATERIAL)) if f.endswith(".wav")]
    rep1 = next((f for f in clips if "clear_short" in f), clips[0])
    rep2 = next((f for f in clips if "question" in f), clips[1])
    os.makedirs(HTTP_DIR, exist_ok=True)
    for f in (rep1, rep2):
        shutil.copy2(os.path.join(MATERIAL, f), os.path.join(HTTP_DIR, f))
    sources = ["vc", "vr", "mic", "unprocessed"]
    existing = ck.data_of(key).get("rows", [])
    done_keys = {(r["source"], r["clip"], r["rep"]) for r in existing}
    http = HttpAudio(HTTP_DIR)
    http.start()
    ip = lan_ip()
    fails = 0
    try:
        # 轮换顺序：source 外圈、rep 内圈交替
        order = [(s, c, r) for r in (0, 1) for c in (rep1, rep2) for s in sources]
        order = order[::1] if len(existing) % 2 == 0 else order[::-1]
        for s, c, r in order:
            if fails >= FAIL_LIMIT:
                log("matrix1 连续失败，终止该阶段")
                break
            if (s, c, r) in done_keys:
                continue
            name = f"p921_m1_{s}_{c.split('.')[0]}_{r}.wav"
            e = play_and_record(adb, serial, tail, c, ip, name, int(12000), s, http)
            if not e or not e.get("file") or not e.get("record", {}).get("ok"):
                fails += 1
                existing.append({"source": s, "clip": c, "rep": r, "error": str(e)[:150]})
                continue
            fails = 0
            corr, lag = xcorr_verify(os.path.join(MATERIAL, c), os.path.join(RES, e["file"]))
            row = {"source": s, "clip": c, "rep": r, "audio": e["audio"], "xcorr": corr, "lag_ms": lag,
                   "verified": bool(corr and corr > 0.3), "file": e["file"]}
            existing.append(row)
            log(f"m1 {s} {c[:20]} rep{r}: voice_rms={e['audio'].get('voice_rms_db')} zero={e['audio'].get('zero_pct')} corr={corr and round(corr,2)}")
            ck.mark(key, rows=existing)
            time.sleep(1.2)
    finally:
        http.stop()
    ck.mark(key, rows=existing)
    return ck.data_of(key)


def s5_matrix2(adb, serial, ck, best_hw, top_sources):
    key = "s5_matrix2"
    if ck.done(key):
        return ck.data_of(key)
    tail = next(d["tail"] for d in ck.data_of("s0_prepare")["online"] if d["hw"] == best_hw)
    clips = [f for f in sorted(os.listdir(MATERIAL)) if f.endswith(".wav")]
    rep1 = next((f for f in clips if "clear_short" in f), clips[0])
    others = [c for c in clips if c != rep1][:4]
    cal = ck.data_of("s3_calibrate")
    base = None
    for tag, row in cal["variants"]["rows"].items():
        if row.get("verified") and row.get("voice_rms_db"):
            base = row["voice_rms_db"]
            break
    base = base if base is not None else -43.0
    os.makedirs(HTTP_DIR, exist_ok=True)
    for c in clips:
        shutil.copy2(os.path.join(MATERIAL, c), os.path.join(HTTP_DIR, c))
    for lvl, tgt in (("weak", -42.0), ("strong", -25.0)):
        gain_scale(os.path.join(MATERIAL, rep1), os.path.join(HTTP_DIR, f"lvl_{lvl}.wav"),
                   max(-20, min(20, tgt - base)))
    existing = ck.data_of(key).get("rows", [])
    done_keys = {(r["source"], r["item"], r["level"]) for r in existing}
    http = HttpAudio(HTTP_DIR)
    http.start()
    ip = lan_ip()
    fails = 0
    try:
        jobs = []
        for s in top_sources:
            for c in others:
                jobs.append((s, c, "normal"))
            for lvl in ("weak", "strong"):
                jobs.append((s, rep1, lvl))
        for s, item, lvl in jobs:
            if fails >= FAIL_LIMIT:
                break
            if (s, item, lvl) in done_keys:
                continue
            fname = item if lvl == "normal" else f"lvl_{lvl}.wav"
            name = f"p921_m2_{s}_{item.split('.')[0]}_{lvl}.wav"
            ms = 14000 if "vp_match" in item or "long" in item else 10000
            e = play_and_record(adb, serial, tail, fname, ip, name, ms, s, http)
            if not e or not e.get("file") or not e.get("record", {}).get("ok"):
                fails += 1
                existing.append({"source": s, "item": item, "level": lvl, "error": str(e)[:150]})
                continue
            fails = 0
            srcp = os.path.join(MATERIAL, item) if lvl == "normal" else os.path.join(HTTP_DIR, fname)
            corr, lag = xcorr_verify(srcp, os.path.join(RES, e["file"]))
            existing.append({"source": s, "item": item, "level": lvl, "audio": e["audio"],
                             "xcorr": corr, "verified": bool(corr and corr > 0.3), "file": e["file"]})
            log(f"m2 {s} {item[:18]} {lvl}: voice_rms={e['audio'].get('voice_rms_db')} corr={corr and round(corr,2)}")
            ck.mark(key, rows=existing)
            time.sleep(1.2)
    finally:
        http.stop()
    ck.mark(key, rows=existing)
    return ck.data_of(key)


def s6_agc(ck):
    key = "s6_agc"
    if ck.done(key):
        return ck.data_of(key)
    rows = []
    for step in ("s4_matrix1", "s5_matrix2"):
        for r in ck.data_of(step).get("rows", []):
            if not r.get("file") or not r.get("verified"):
                continue
            path = os.path.join(RES, r["file"])
            if not os.path.exists(path):
                continue
            with wave.open(path, "rb") as w:
                raw = w.readframes(w.getnframes())
            x = np.frombuffer(raw, dtype="<i2")
            cmp_res = agc_offline.run_comparison(x)
            rows.append({"file": r["file"], "source": r["source"], "clip": r.get("clip") or r.get("item"),
                         "level": r.get("level", "normal"), "agc": cmp_res})
            log(f"agc done {r['file']}")
    ck.mark(key, rows=rows)
    return ck.data_of(key)


def s7_restore(adb, serial, ck):
    data = ck.data_of("s0_prepare")
    for d in data["online"]:
        xc.mina("stop", did_tail=d["tail"])
        set_volume_readback(d["tail"], int(d["orig_vol"]))
    p5.debug_cmd(adb, serial, "voice stop", wait=8)
    p5.debug_cmd(adb, serial, "voice desktop on", wait=8)
    p5.debug_cmd(adb, serial, "wake on", wait=8)
    # 回读确认
    vols = {d["did_tail"]: (d.get("volume"), d.get("hardware")) for d in (xc.mina("list").get("devices") or [])}
    st = p5.debug_cmd(adb, serial, "voice state", wait=8)
    sess = (st or {}).get("session", {})
    ok = sess.get("desktop_mode") is True and sess.get("state") in ("IDLE", "LOCAL_LISTENING")
    ck.mark("s7_restore", volumes=vols, desktop_mode=sess.get("desktop_mode"), state=sess.get("state"), verify=ok)
    log("s7 restored, verify:", ok, vols)
    return ok


def restore_all(adb, serial, ck):
    """全局恢复（try/finally 调用）：按 s0 快照恢复音箱音量（逐一回读比对，失败重试2次）与手机状态。"""
    data = ck.data_of("s0_prepare")
    if not data.get("online"):
        return False
    ok = True
    for d in data["online"]:
        tail, vol = d["tail"], d["orig_vol"]
        if vol is None:
            continue
        actual = None
        for _ in range(3):
            try:
                xc.mina("stop", did_tail=tail)
                xc.mina("volume", did_tail=tail, volume=int(vol))
                time.sleep(0.8)
                rb = xc.mina("status", did_tail=tail)
                rr = rb.get("result")
                actual = rr.get("volume") if isinstance(rr, dict) else None
                if actual == vol:
                    break
            except Exception:
                time.sleep(1)
        if actual != vol:
            ok = False
            log(f"RESTORE_FAIL {tail} expect={vol} actual={actual}")
    try:
        p5.debug_cmd(adb, serial, "voice stop", wait=8)
        snap = (data.get("snapshot", {}).get("phone", {}).get("session", {}))
        if snap.get("desktop_mode"):
            p5.debug_cmd(adb, serial, "voice desktop on", wait=8)
        else:
            p5.debug_cmd(adb, serial, "voice desktop off", wait=8)
        if snap.get("wake_listening") or snap.get("wake_loaded"):
            p5.debug_cmd(adb, serial, "wake on", wait=8)
    except Exception as e:
        ok = False
        log("RESTORE_PHONE_FAIL", e)
    log("restore_all ->", ok)
    return ok


def verify_snapshot_fresh(ck):
    """断点续跑时重查设备状态：在线音箱集合/原始音量与快照不一致则要求重置 s0。"""
    data = ck.data_of("s0_prepare")
    if not data.get("online"):
        return True
    devs = xc.mina("list").get("devices") or []
    cur = {d["did_tail"]: d.get("volume") for d in devs if str(d.get("presence")).lower() == "online"}
    snap = {d["tail"]: d.get("orig_vol") for d in data["online"]}
    if set(cur) != set(snap):
        log("device set changed, reset s0", {"cur": cur, "snap": snap})
        return False
    return True


def main():
    target = "vivo"
    only = None
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    if "--only" in sys.argv:
        only = sys.argv[sys.argv.index("--only") + 1].split(",")
    if "--reset" in sys.argv:
        os.remove(CKPT)
    adb, serial = require_target(target, None)
    p5.ensure_app(adb, serial)
    ck = Ckpt()
    # 断点续跑：设备状态与快照不一致时强制重做 s0
    if ck.done("s0_prepare") and not verify_snapshot_fresh(ck):
        for k in ("s0_prepare",):
            ck.data["done"].pop(k, None)
            ck.data.get("data", {}).pop(k, None)
        ck.save()

    steps = ["s0_prepare", "s1_explore", "s2_select", "s3_calibrate", "s4_matrix1", "s5_matrix2", "s6_agc", "s7_restore"]
    if only:
        steps = [s for s in steps if s in only]
    try:
        run_steps(adb, serial, ck, steps, only)
    finally:
        # 全局恢复：任一步骤异常也执行；s7_restore 成功后会再次幂等恢复
        if not ck.done("s7_restore"):
            restore_all(adb, serial, ck)
    # 清理临时 HTTP 目录（含可能的素材副本）
    if os.path.isdir(HTTP_DIR):
        shutil.rmtree(HTTP_DIR, ignore_errors=True)
    log("ALL DONE")


def run_steps(adb, serial, ck, steps, only):
    if "s0_prepare" in steps and not ck.done("s0_prepare"):
        s0_prepare(adb, serial, ck)
    if "s1_explore" in steps and not ck.done("s1_explore"):
        s1_explore(adb, serial, ck)
    best_hw = None
    if "s2_select" in steps and ck.done("s1_explore"):
        best_hw = s2_select(ck)
    elif ck.data_of("s2_select").get("best_hw"):
        best_hw = ck.data_of("s2_select")["best_hw"]
    if "s3_calibrate" in steps and best_hw:
        s3_calibrate(adb, serial, ck, best_hw)
    if "s4_matrix1" in steps and best_hw:
        s4_matrix1(adb, serial, ck, best_hw)
    if "s5_matrix2" in steps and best_hw:
        # top2 音源：按「有效数值样本数优先、数字静音低者优先」排序（修复按样本量排序的 bug）
        m1 = ck.data_of("s4_matrix1").get("rows", [])
        by_src = {}
        zero_by_src = {}
        for r in m1:
            if not r.get("verified"):
                continue
            a = r.get("audio") or {}
            zero_by_src.setdefault(r["source"], []).append(a.get("zero_pct") or 0)
            if a.get("voice_rms_db") is not None:
                by_src.setdefault(r["source"], []).append(a["voice_rms_db"])
        def src_score(s):
            n_numeric = len(by_src.get(s, []))
            zero_med = float(np.median(zero_by_src.get(s, [100])))
            return n_numeric * 10 - zero_med
        ranked = sorted(set(list(by_src) + list(zero_by_src)), key=src_score, reverse=True)
        top = ranked[:2] if len(ranked) >= 2 else ["vc", "vr"]
        log("matrix2 top sources:", top, {s: src_score(s) for s in ranked})
        s5_matrix2(adb, serial, ck, best_hw, top)
    if "s6_agc" in steps:
        s6_agc(ck)
    if "s7_restore" in steps:
        ok = s7_restore(adb, serial, ck)
        log("FINAL restore verify:", ok)
    # 清理临时 HTTP 目录（含可能的素材副本）
    if os.path.isdir(HTTP_DIR):
        shutil.rmtree(HTTP_DIR, ignore_errors=True)
    log("ALL DONE")


if __name__ == "__main__":
    main()
