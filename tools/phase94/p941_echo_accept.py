# -*- coding: utf-8 -*-
"""Phase 9.4 回声与插话自动化验收（真机 + S12A，无人值守）。

场景：
  A 纯回声：手机单独播报真实回复（Mock 播真实语音 PCM），S12A 安静 → 误打断必须为 0
  B S12A 单独播用户语音，手机安静 → 验证可拾取（xcorr），无打断义务
  C 双讲打断：手机播报中 S12A 播用户语音 → 打断成功率/停播延迟
  D 播报结束后立即说话 → 无串扰
  E 轻声插话：C 的 S12A 音量 25 版本（单独报告）
  F 不同手机输出音量（output_gain 0.7/1.5）重复 A/C

判定证据（非 sleep/HTTP accepted）：
  - 实际出声：logcat MIC_PEAK playing=true 首行 + 离线 xcorr（回复/用户源 vs 录音）
  - 真实重叠：xcorr 用户语音起点在播放窗口内
  - 打断延迟：BARGE_LOCAL/TURN_BARGE logcat 时间戳 - 用户语音实际起点

断点续跑：tools/output/p941/state.json；仅白天运行；S12A 音量快照+恢复。
用法：python tools/phase94/p941_echo_accept.py [material|a|b|c|d|e|f|all]
"""
import datetime
import json
import os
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
from p920_accept import HttpAudio, lan_ip, dbg_fire_and_forget, dbg_wait_result  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402

PKG = p5.PKG
SR = 16000
OUT = os.path.join(TOOLS, "output", "p941")
MATERIAL = os.path.join(os.environ["TEMP"], "p9-diag", "p92-material")
REPLY_TEXTS = [
    "好的，我已经知道了，你还想聊点什么吗？",
    "让我想想啊，这个问题还挺有意思的。",
    "嗯，我记住啦，等会儿再提醒你看看。",
]
USER_MAT = ["mat_question_s476t8.wav", "mat_clear_short_s463t9.wav",
            "mat_name_call_s476t10.wav", "mat_ask_s481t3.wav"]
A_REPS = 12   # 场景A重复次数（3 回复 × 4）
C_REPS = 12   # 场景C重复次数
STATE = os.path.join(OUT, "state.json")
RESULTS = os.path.join(OUT, "results.json")
CAP_REMOTE = f"/sdcard/Android/data/{PKG}/files/captures/audio"


def ensure_screen_on(adb, serial):
    """vivo RECORD_AUDIO 为 foreground op：息屏后麦克风给数字零，必须保持亮屏。"""
    sh(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"], timeout=15)
    time.sleep(0.6)
    sh(adb, serial, ["input", "swipe", "540", "1800", "540", "900"], timeout=15)
    time.sleep(0.6)


def log(msg):
    print(msg, flush=True)


# ---------------- 基础设施 ----------------

def sh(adb, serial, args, timeout=30):
    return subprocess.run([adb, "-s", serial, "shell"] + args, capture_output=True, text=True,
                          timeout=timeout, encoding="utf-8", errors="replace")


def dbg(adb, serial, cmd, wait=90.0):
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def logcat_dump(adb, serial):
    r = sh(adb, serial, ["logcat", "-d", "-b", "main", "-v", "threadtime"], timeout=90)
    return r.stdout or ""


def logcat_clear(adb, serial):
    sh(adb, serial, ["logcat", "-c", "-b", "main"], timeout=15)


def parse_log_ts(line):
    """'12-27 14:03:22.123  ...' → epoch ms（本地当年）。"""
    try:
        parts = line.split()
        md, hms = parts[0], parts[1]
        mon, day = md.split("-")
        now = datetime.datetime.now()
        dt = datetime.datetime(now.year, int(mon), int(day), *map(int, hms.split(":")),
                               int(hms.split(".")[1]) * 1000)
        ts = int(dt.timestamp() * 1000)
        # 跨年边界：解析出的时间若在未来 1 天以上，视为去年
        if ts - int(time.time() * 1000) > 86400000:
            dt = dt.replace(year=now.year - 1)
            ts = int(dt.timestamp() * 1000)
        return ts
    except Exception:
        return None


def list_caps(adb, serial):
    r = sh(adb, serial, ["ls", CAP_REMOTE], timeout=30)
    dates = [l.strip() for l in r.stdout.splitlines() if l.strip() and " " not in l.strip()]
    files = set()
    for d in dates:
        rr = sh(adb, serial, ["ls", f"{CAP_REMOTE}/{d}"], timeout=30)
        for f in rr.stdout.splitlines():
            f = f.strip()
            if f.endswith(".wav"):
                files.add((d, f))
    return files


def pull_new_caps(adb, serial, before, local_dir):
    os.makedirs(local_dir, exist_ok=True)
    out = []
    for (d, f) in list_caps(adb, serial) - before:
        loc = os.path.join(local_dir, f"{d}_{f}")
        if not os.path.exists(loc):
            subprocess.run([adb, "-s", serial, "pull", f"{CAP_REMOTE}/{d}/{f}", loc],
                           capture_output=True, timeout=120)
        if os.path.exists(loc):
            out.append(loc)
    return out


def xcorr_lag_ms(src_path, rec_path, max_lag_ms=12000):
    """src 内容在录音中的 (滞后 ms, 归一化相关)。负滞后=录音含前导内容。
    复用 p921.xcorr_verify（1kHz 降采样波形 + 整流包络双通道取大，corr>0.3 确认）。"""
    import p921_run as pr
    corr, lag_samples = pr.xcorr_verify(src_path, rec_path)
    if corr is None:
        return None, 0.0
    return int(lag_samples * 1000 // SR), float(corr)


def rms_norm_wav(src, dst, target_peak=29000.0):
    """峰值目标归一化 + 真软限幅。以峰值定增益（非 RMS），确保不硬削波——
    硬削波会被扬声器/麦克风非线性放大为与播放波形不相关的高幅瞬态（NCC≈0 的假回声）。"""
    import numpy as np
    import agc_offline
    with wave.open(src, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2").astype(np.float64)
    peak = np.max(np.abs(x)) + 1e-9
    g = min(4.0, target_peak / peak)
    y, lst = agc_offline.soft_limiter(x * g)
    y = np.clip(np.round(y), -32768, 32767)
    with wave.open(dst, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(sr)
        w.writeframes(y.astype("<i2").tobytes())
    return g, lst, int(np.max(np.abs(y)))


def load_state():
    if os.path.exists(STATE):
        return json.load(open(STATE, encoding="utf-8"))
    return {"done": [], "results": []}


def save_state(st):
    os.makedirs(OUT, exist_ok=True)
    json.dump(st, open(STATE, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    json.dump(st["results"], open(RESULTS, "w", encoding="utf-8"), ensure_ascii=False, indent=1)


# ---------------- 素材：S12A TTS → 手机 MIC 录制 → 作为手机播报文件 ----------------

def make_reply_material(adb, serial):
    reply_dir = os.path.join(OUT, "replies")
    os.makedirs(reply_dir, exist_ok=True)
    files = []
    for i, text in enumerate(REPLY_TEXTS):
        dst = os.path.join(reply_dir, f"reply{i}.wav")
        if os.path.exists(dst):
            files.append(dst)
            continue
        log(f"[素材] S12A TTS 录制回复 {i}: {text}")
        before = list_caps(adb, serial)
        r = dbg(adb, serial, "voice diag natural_mic 15000 silent")
        if not r or not r.get("ok"):
            log(f"[素材] diag 启动失败: {r}")
            return None
        time.sleep(1.5)
        rs = xc.mina("tts", did_tail="49b9", text=text)
        if not rs.get("ok", False):
            log(f"[素材] S12A TTS 失败: {rs}")
            return None
        time.sleep(12.5)
        news = pull_new_caps(adb, serial, before, os.path.join(OUT, "caps"))
        proc = [p for p in news if p.endswith("_proc.wav")]
        raw = [p for p in news if p.endswith("_raw.wav")]
        src = (raw or proc)
        if not src:
            log("[素材] 未找到新录音")
            return None
        g, lst, out_peak = rms_norm_wav(src[0], dst)
        log(f"[素材] reply{i} 完成（增益 {g:.2f}，输出峰值 {out_peak}，限幅 {lst.get('peak_compress_db')}dB）")
        files.append(dst)
    # 上传到设备
    remote_dir = f"/sdcard/Android/data/{PKG}/files/captures/eval"
    sh(adb, serial, ["mkdir", "-p", remote_dir], timeout=15)
    for i, f in enumerate(files):
        subprocess.run([adb, "-s", serial, "push", f, f"{remote_dir}/reply{i}.wav"],
                       capture_output=True, timeout=120)
    return files


# ---------------- 场景执行 ----------------

def run_diag_playback(adb, serial, reply_idx, extra_ms=6000):
    """启动 diag + 真实回复播放，返回 (diag_ok, reply_dur_ms)。"""
    rp = os.path.join(OUT, "replies", f"reply{reply_idx}.wav")
    with wave.open(rp, "rb") as w:
        dur = int(w.getnframes() / w.getframerate() * 1000)
    ms = min(90000, dur + extra_ms)
    r = dbg(adb, serial, f"voice diag natural_mic {ms} file captures/eval/reply{reply_idx}.wav", wait=20)
    ok = bool(r and r.get("ok"))
    if not ok or not r.get("reply_bytes"):
        log(f"[diag] 启动/注入失败: {r}")
        return False, dur, None
    return True, dur, r


def find_playback_window(lines):
    """从 logcat 行提取 playing=true 的 [start_ts, end_ts]（用 MIC_PEAK playing 标志）。"""
    start = end = None
    for ln in lines:
        if "MIC_PEAK" in ln and "playing=true" in ln:
            ts = parse_log_ts(ln)
            if ts is None:
                continue
            if start is None:
                start = ts
            end = ts
    if start is not None:
        end = (end or start) + 1000  # 最后一行到 1s 后近似播放结束
    return start, end


def scenario_a(adb, serial, rep):
    """纯回声：手机播报，S12A 安静。有效性用录音 xcorr 判定（logcat MIC_PEAK 会被
    vivo chatty 采样丢弃，不可靠）。"""
    key = f"a{rep}"
    logcat_clear(adb, serial)
    before = list_caps(adb, serial)
    ok, dur, _ = run_diag_playback(adb, serial, rep % 3)
    if not ok:
        return {"key": key, "valid": False, "reason": "diag_fail"}
    wait_ms = 2 * dur + 12000  # Mock 两轮，每轮完整播一遍回复
    time.sleep(wait_ms / 1000)
    lines = logcat_dump(adb, serial).splitlines()
    barges = [ln for ln in lines if "BARGE_LOCAL" in ln]
    echos = [ln for ln in lines if "ECHO_CAL" in ln]
    news = pull_new_caps(adb, serial, before, os.path.join(OUT, "caps"))
    proc = sorted([p for p in news if p.endswith("_proc.wav")])
    xcorr = None
    if proc:
        lag, corr = xcorr_lag_ms(os.path.join(OUT, "replies", f"reply{rep % 3}.wav"), proc[-1])
        xcorr = {"lag_ms": lag, "corr": round(corr, 3)}
    playback_confirmed = bool(xcorr and xcorr["corr"] > 0.15)
    rec = {"key": key, "valid": playback_confirmed, "playback_ms": dur,
           "spurious_barge": len(barges), "barge_lines": barges[:5],
           "echo_cal": echos[:2], "xcorr": xcorr}
    log(f"[A{rep}] playback={'OK' if playback_confirmed else 'NO'} xcorr={xcorr} 误打断={len(barges)}")
    return rec


def play_user_voice(http, adb, serial, mat, vol=40):
    """S12A 播放用户语音素材，返回 (request_ms, http_hits_before)。"""
    xc.mina("volume", did_tail="49b9", volume=vol)
    time.sleep(0.8)
    url = f"http://{lan_ip()}:18799/{mat}"
    hits0 = len(http.hits)
    req_ms = int(time.time() * 1000)
    r = xc.mina("play_url", did_tail="49b9", url=url)
    return req_ms, hits0, r


def scenario_c(adb, serial, http, rep, vol=40, gain=None, tag="c"):
    """双讲打断。gain 非空时先调手机 output_gain。"""
    key = f"{tag}{rep}"
    if gain is not None:
        dbg(adb, serial, f"devconfig set output_gain {gain}", wait=10)
        time.sleep(0.3)
    logcat_clear(adb, serial)
    before = list_caps(adb, serial)
    reply_idx = rep % 3
    mat = USER_MAT[rep % len(USER_MAT)]
    t0 = time.time()
    ok, dur, _ = run_diag_playback(adb, serial, reply_idx)
    if not ok:
        return {"key": key, "valid": False, "reason": "diag_fail"}
    # Mock 时序：连接~0.4s + 首轮模拟事件~2s → 首轮音频约 3~4s 后开始（7.5s），
    # 第二轮 +1.5s 间隙接续。固定 4.5s 触发 S12A，用户语音落在两轮播报重叠窗内。
    # 不轮询 logcat（MIC_PEAK 被 chatty 丢弃，不可靠）。
    time.sleep(4.5)
    req_ms, hits0, pr = play_user_voice(http, adb, serial, mat, vol)
    log(f"[{key}] diag+4.5s 触发 S12A {mat} vol={vol} gain={gain}: ok={pr.get('ok')}")
    time.sleep(dur / 1000 + 10)
    lines = logcat_dump(adb, serial).splitlines()
    _, pend = find_playback_window(lines)
    barges = [(parse_log_ts(ln), ln) for ln in lines if "BARGE_LOCAL" in ln]
    barges = [b for b in barges if b[0]]
    turns = [(parse_log_ts(ln), ln) for ln in lines if "TURN_BARGE" in ln]
    turns = [t for t in turns if t[0]]
    cancelled = any("MOCK_RESPONSE_CANCELLED" in ln for ln in lines)
    # 时间锚：SESSION_START（每会话唯一，不会被 chatty 丢弃）；录音起点约在其后 250ms
    anchor_ts = anchor_rec_ms = None
    for ln in lines:
        if "SESSION_START" in ln:
            anchor_ts = parse_log_ts(ln)
            anchor_rec_ms = 250
            break
    if anchor_ts is None:
        for ln in lines:
            if "MIC_PEAK" in ln:
                anchor_ts = parse_log_ts(ln)
                anchor_rec_ms = 1000
                break
    # 拉录音做离线对齐
    news = pull_new_caps(adb, serial, before, os.path.join(OUT, "caps"))
    proc = sorted([p for p in news if p.endswith("_proc.wav")])
    rec = {"key": key, "mat": mat, "vol": vol, "gain": gain,
           "barge_log": [b[1] for b in barges], "turn_barge_log": [t[1] for t in turns],
           "cancelled": cancelled}
    if not proc:
        rec.update(valid=False, reason="no_recording")
        return rec
    lag_user, corr_user = xcorr_lag_ms(os.path.join(MATERIAL, mat), proc[-1])
    lag_reply, corr_reply = xcorr_lag_ms(os.path.join(OUT, "replies", f"reply{reply_idx}.wav"), proc[-1])
    rec["xcorr"] = {"user_lag_ms": lag_user, "user_corr": round(corr_user, 3),
                    "reply_lag_ms": lag_reply, "reply_corr": round(corr_reply, 3)}
    # 判定：用户语音起点真实落在手机播报窗口内（真实重叠）；打断时间由 logcat 锚点映射到录音时间线
    valid_overlap = False
    latency_ms = None
    if (lag_reply is not None and corr_reply > 0.15 and
            lag_user is not None and corr_user > 0.15 and anchor_ts):
        lag_reply = max(0, lag_reply)
        lag_user = max(0, lag_user)
        rec_play_end = lag_reply + dur
        user_end = lag_user + 3000
        valid_overlap = lag_user < rec_play_end and user_end > lag_reply
        if valid_overlap and barges:
            barge_rec_ms = anchor_rec_ms + (barges[0][0] - anchor_ts)
            latency_ms = max(0, barge_rec_ms - lag_user)
            rec["stop_ms"] = _extract_stop_ms(turns[0][1]) if turns else None
            if rec["stop_ms"] is not None:
                rec["latency_total_ms"] = latency_ms + rec["stop_ms"]
    rec["valid_overlap"] = valid_overlap
    rec["latency_ms"] = latency_ms
    rec["barge_success"] = bool(valid_overlap and (turns or cancelled))
    rec["valid"] = valid_overlap
    log(f"[{key}] overlap={valid_overlap} barge={len(barges)} success={rec['barge_success']} "
        f"latency={latency_ms} xcorr_u={rec['xcorr']['user_corr']}")
    return rec


def _extract_stop_ms(turn_line):
    import re
    m = re.search(r"stop_ms=(\d+)", turn_line or "")
    return int(m.group(1)) if m else None


def scenario_bde(adb, serial, http, which):
    logcat_clear(adb, serial)
    before = list_caps(adb, serial)
    if which == "b":
        r = dbg(adb, serial, "voice diag natural_mic 14000 silent")
        if not r or not r.get("ok"):
            return {"key": "b", "valid": False, "reason": "diag_fail"}
        time.sleep(1.5)
        req_ms, _, _ = play_user_voice(http, adb, serial, "mat_clear_short_s463t9.wav", 40)
        time.sleep(12)
        news = pull_new_caps(adb, serial, before, os.path.join(OUT, "caps"))
        proc = [p for p in news if p.endswith("_proc.wav")]
        rec = {"key": "b", "valid": bool(proc)}
        if proc:
            lag, corr = xcorr_lag_ms(os.path.join(MATERIAL, "mat_clear_short_s463t9.wav"), proc[-1])
            rec["xcorr"] = {"lag_ms": lag, "corr": round(corr, 3)}
            rec["heard"] = corr > 0.15
        lines = logcat_dump(adb, serial).splitlines()
        rec["barge"] = sum(1 for ln in lines if "BARGE_LOCAL" in ln)
        log(f"[B] heard={rec.get('heard')} barge={rec['barge']}")
        return rec
    if which == "d":
        ok, dur, _ = run_diag_playback(adb, serial, 0)
        if not ok:
            return {"key": "d", "valid": False, "reason": "diag_fail"}
        # 等 Mock 两轮全部播完（MOCK_SCRIPT_FINISHED），再让用户说话
        t0 = time.time()
        finished = False
        while time.time() - t0 < (2 * dur / 1000 + 25):
            lines = logcat_dump(adb, serial).splitlines()
            if any("MOCK_SCRIPT_FINISHED" in ln for ln in lines):
                finished = True
                break
            time.sleep(1.0)
        if not finished:
            return {"key": "d", "valid": False, "reason": "mock_not_finished"}
        time.sleep(1.5)
        req_ms, _, _ = play_user_voice(http, adb, serial, "mat_question_s476t8.wav", 40)
        time.sleep(10)
        news = pull_new_caps(adb, serial, before, os.path.join(OUT, "caps"))
        proc = [p for p in news if p.endswith("_proc.wav")]
        rec = {"key": "d", "valid": bool(proc)}
        if proc:
            lag, corr = xcorr_lag_ms(os.path.join(MATERIAL, "mat_question_s476t8.wav"), proc[-1])
            rec["xcorr"] = {"lag_ms": lag, "corr": round(corr, 3)}
            rec["heard"] = corr > 0.15
        lines = logcat_dump(adb, serial).splitlines()
        rec["barge_during"] = sum(1 for ln in lines if "BARGE_LOCAL" in ln)
        log(f"[D] heard={rec.get('heard')} barge={rec['barge_during']}")
        return rec
    return {}


# ---------------- 主流程 ----------------

def main():
    phases = sys.argv[1:] or ["all"]
    hour = datetime.datetime.now().hour
    if not (8 <= hour <= 21):
        raise SystemExit(f"当前 {hour} 时，非允许测试时段（8-21 时）")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT, exist_ok=True)
    st = load_state()

    snap_vol = None
    http = HttpAudio(MATERIAL, port=18799)
    http.start()
    try:
        # 隔离 + 快照
        r0 = xc.mina("list")
        for d in (r0.get("devices") or []):
            if str(d.get("presence")).lower() == "online" and d.get("did_tail") == "49b9":
                snap_vol = d.get("volume")
        p5.debug_cmd(adb, serial, "voice stop", wait=8)
        p5.debug_cmd(adb, serial, "voice desktop off", wait=8)
        p5.debug_cmd(adb, serial, "wake off", wait=8)
        log(f"快照：S12A 原音量={snap_vol}")
        ensure_screen_on(adb, serial)

        def done(k):
            return k in st["done"]

        def finish(k, rec):
            st["done"].append(k)
            st["results"] = [r for r in st["results"] if r.get("key") != k]
            st["results"].append(rec)
            save_state(st)
            ensure_screen_on(adb, serial)

        if "material" in phases or "all" in phases:
            if not done("material"):
                files = make_reply_material(adb, serial)
                if files:
                    finish("material", {"key": "material", "replies": len(files)})
                else:
                    raise SystemExit("素材生成失败，终止")

        replies_ready = done("material")

        if "a" in phases or "all" in phases:
            for rep in range(A_REPS):
                k = f"a{rep}"
                if done(k):
                    continue
                finish(k, scenario_a(adb, serial, rep))

        if "b" in phases or "all" in phases:
            if not done("b"):
                finish("b", scenario_bde(adb, serial, http, "b"))

        if replies_ready and ("c" in phases or "all" in phases):
            for rep in range(C_REPS):
                k = f"c{rep}"
                if done(k):
                    continue
                finish(k, scenario_c(adb, serial, http, rep))

        if replies_ready and ("d" in phases or "all" in phases):
            if not done("d"):
                finish("d", scenario_bde(adb, serial, http, "d"))

        if replies_ready and ("e" in phases or "all" in phases):
            for rep in range(4):
                k = f"e{rep}"
                if done(k):
                    continue
                finish(k, scenario_c(adb, serial, http, rep, vol=25, tag="e"))

        if replies_ready and ("f" in phases or "all" in phases):
            for gain in (0.7, 1.5):
                for rep in range(2):
                    k = f"f{gain}_{rep}"
                    if done(k):
                        continue
                    finish(k, scenario_c(adb, serial, http, rep, gain=gain, tag=f"f{gain}_"))
                ka = f"fa{gain}"
                if not done(ka):
                    logcat_clear(adb, serial)
                    dbg(adb, serial, f"devconfig set output_gain {gain}", wait=10)
                    finish(ka, scenario_a(adb, serial, int(gain * 10) % 3))
            dbg(adb, serial, "devconfig set output_gain 1.0", wait=10)

        # 汇总
        summarize(st)
    finally:
        http.stop()
        # 恢复
        try:
            if snap_vol is not None:
                xc.mina("volume", did_tail="49b9", volume=int(snap_vol))
            dbg(adb, serial, "devconfig set output_gain 1.0", wait=10)
            p5.debug_cmd(adb, serial, "voice desktop on", wait=8)
            p5.debug_cmd(adb, serial, "wake on", wait=8)
            log("恢复：S12A 音量/output_gain/desktop/wake 已回置")
        except Exception as e:
            log(f"恢复异常: {e}")


def summarize(st):
    rs = st["results"]
    a = [r for r in rs if r.get("key", "").startswith("a") and r.get("valid")]
    c = [r for r in rs if r.get("key", "").startswith("c") and r.get("valid")]
    e = [r for r in rs if r.get("key", "").startswith("e") and r.get("valid")]
    f = [r for r in rs if r.get("key", "").startswith("f") and r.get("valid")]

    def pct(ok, n):
        return f"{sum(ok)}/{n} ({sum(ok) / max(1, n) * 100:.0f}%)" if n else "n/a"

    def p90(lat):
        lat = sorted(x for x in lat if x is not None)
        return lat[min(len(lat) - 1, int(len(lat) * 0.9))] if lat else None

    summary = {
        "A_纯回声": {"有效样本": len(a), "误打断总数": sum(r.get("spurious_barge", 0) for r in a)},
        "C_双讲打断": {"有效重叠样本": len(c), "成功率": pct([r.get("barge_success") for r in c], len(c)),
                    "检测延迟P90_ms": p90([r.get("latency_ms") for r in c]),
                    "总停播P90_ms": p90([r.get("latency_total_ms") for r in c])},
        "E_轻声": {"有效样本": len(e), "成功率": pct([r.get("barge_success") for r in e], len(e)),
                 "延迟P90_ms": p90([r.get("latency_ms") for r in e])},
        "F_多音量": {"有效样本": len(f), "误打断": sum(len(r.get("barge_log", [])) for r in f
                                                  if not r.get("barge_success"))},
    }
    log("== 验收汇总 ==")
    log(json.dumps(summary, ensure_ascii=False, indent=1))
    st["summary"] = summary
    save_state(st)


if __name__ == "__main__":
    main()
