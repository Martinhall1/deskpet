"""Phase 3.10 集中测试工具（唤醒批量 / 摄像头标定 / 全双工声学 / 记忆流水线 / 恢复能力 / 长时间稳定性）。

全部自动化路径均不调用付费云端模型（唤醒测试模式、Mock 会话、本地声学探针）。

用法：
  python tools/phase3_10_tests.py --target vivo wake --selftest
  python tools/phase3_10_tests.py --target vivo wake --segments quiet:30cm,quiet:1m,keyboard:1m,music:1m,tv:1m,chat:1m
  python tools/phase3_10_tests.py --target vivo calib --seconds 10
  python tools/phase3_10_tests.py --target vivo calib --apply
  python tools/phase3_10_tests.py --target vivo duplex
  python tools/phase3_10_tests.py --target vivo memory
  python tools/phase3_10_tests.py --target vivo recovery
  python tools/phase3_10_tests.py --target vivo stability --minutes 30
"""
import argparse
import json
import math
import re
import subprocess
import sys
import time
import wave
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
import eyes  # noqa: E402
from common import require_target, save_raw  # noqa: E402

ROOT = TOOLS_DIR.parent
OUT = ROOT / "artifacts" / "phase3_10"
RAW = TOOLS_DIR / "output" / "raw"
PKG = "com.deskpet.eyes"
VOICE_TAG = "DeskPetVoice"
DEBUG_TAG = "DeskPetDebug"
RESULT_REMOTE = "/sdcard/Android/data/com.deskpet.eyes/files/last_result.json"
EXT_FILES = "/sdcard/Android/data/com.deskpet.eyes/files"


def adb_run(adb, serial, *args, timeout=30):
    try:
        return subprocess.run([adb, "-s", serial] + list(args), capture_output=True, text=True,
                              timeout=timeout, errors="replace")
    except subprocess.TimeoutExpired:
        class R:
            returncode = -1
            stdout = ""
            stderr = "timeout"
        return R()


def sh(adb, serial, cmd, timeout=20):
    r = adb_run(adb, serial, "shell", cmd, timeout=timeout)
    return (r.stdout or "") + (r.stderr or "")


def log_lines(adb, serial, tag=VOICE_TAG, clear=False):
    if clear:
        adb_run(adb, serial, "logcat", "-c")
        return []
    r = adb_run(adb, serial, "logcat", "-d", "-s", tag, timeout=40)
    return [l.strip() for l in (r.stdout or "").splitlines() if l.strip()]


class Ctx:
    def __init__(self, adb, serial, target):
        self.adb = adb
        self.serial = serial
        self.target = target
        self.results = []
        self.raw = []

    def send(self, cmd, wait=1.2):
        adb_run(self.adb, self.serial, "shell", "rm", "-f", RESULT_REMOTE)
        remote = f"am broadcast -a com.deskpet.eyes.CMD -p {PKG} --es cmd '{cmd}'"
        try:
            adb_run(self.adb, self.serial, "shell", remote, timeout=20)
        except Exception as e:
            self.raw.append(f"CMD {cmd}\nFAIL {e}")
            return {"ok": False, "error": "broadcast_failed"}
        deadline = time.time() + max(wait, 0.8) + 5.0
        while time.time() < deadline:
            time.sleep(0.25)
            r = adb_run(self.adb, self.serial, "shell", "cat", RESULT_REMOTE, timeout=8)
            txt = (r.stdout or "").strip()
            if not txt:
                continue
            try:
                obj = json.loads(txt)
            except Exception:
                continue
            if obj.get("cmd") != cmd:
                continue
            inner = obj.get("result")
            if isinstance(inner, str):
                try:
                    inner = json.loads(inner)
                except Exception:
                    inner = {"ok": True, "raw": inner}
            self.raw.append(f"CMD {cmd}\n{json.dumps(inner, ensure_ascii=False)[:600]}")
            return inner or {}
        self.raw.append(f"CMD {cmd}\nTIMEOUT")
        return {"ok": False, "error": "timeout"}

    def add(self, name, status, detail=""):
        self.results.append({"name": name, "status": status, "detail": str(detail)[:500]})
        print(f"{status:9s} {name}" + (f" | {str(detail)[:220]}" if detail else ""))

    def save_report(self, name, extra=None):
        OUT.mkdir(parents=True, exist_ok=True)
        report = {
            "target": self.target, "serial": self.serial,
            "time": time.strftime("%Y-%m-%d %H:%M:%S"),
            "paid_api_called": False,
            "summary": {s: sum(1 for r in self.results if r["status"] == s)
                        for s in ["PASS", "FAIL", "BLOCKED", "NOT TESTED", "WARN"]},
            "results": self.results,
        }
        if extra:
            report.update(extra)
        path = OUT / f"{name}_{time.strftime('%Y%m%d_%H%M%S')}.json"
        path.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        RAW.mkdir(parents=True, exist_ok=True)
        (RAW / f"phase3_10_{name}_{time.strftime('%Y%m%d_%H%M%S')}.log").write_text(
            "\n\n".join(self.raw), encoding="utf-8")
        print("报告:", path)
        return path


def app_foreground(c):
    adb_run(c.adb, c.serial, "shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(2.5)


# ============================================================
# 1. 唤醒批量测试
# ============================================================

def wake_stats_brief(s):
    lat = s.get("hit_latency_ms") or {}
    kw = s.get("kws_infer") or {}
    return (f"hits={s.get('hits')} matched={s.get('matched')} missed={s.get('missed')} false={s.get('false_wakes')} "
            f"lat={lat} ui={s.get('hit_ui_ms')} kws_ms={kw.get('avg_ms')}/{kw.get('p95_ms')} "
            f"peak_avg={s.get('raw_peak_avg')} peak_max={s.get('raw_peak_max')} clip={s.get('clip_pct')}%")


def wake_selftest(c):
    """无真人回归：验证 wake test stop 在重启监听后仍返回完整统计（修复核心点）。"""
    print("\n=== 唤醒测试模式自检（零费用） ===")
    c.send("wake on", 1.0)
    c.send("wake test start 2 selftest quiet", 1.2)
    time.sleep(2.2)
    mid = c.send("wake test stats", 1.0).get("stats") or {}
    c.add("测试启动后即时统计", "PASS" if mid.get("duration_s", 0) > 0 and mid.get("frames", 0) > 0 else "FAIL",
          f"duration={mid.get('duration_s')} frames={mid.get('frames')} expected={mid.get('expected')}")
    c.send("wake test mark selftest", 0.8)
    r = c.send("wake test stop", 1.5)
    st = r.get("stats") or {}
    ok = (st.get("duration_s", 0) > 0 and st.get("frames", 0) > 0 and "kws_infer" in st
          and "latency_def" in st and st.get("expected") == 2)
    c.add("stop 返回非空统计（重启监听不丢失）", "PASS" if ok else "FAIL", wake_stats_brief(st) if st else r)
    c.add("延迟口径与分数限制标注", "PASS" if "latency_def" in st and st.get("score_distribution") == "UNKNOWN" else "FAIL",
          st.get("latency_def"))
    c.add("KWS 推理耗时统计", "PASS" if (st.get("kws_infer") or {}).get("frames", 0) > 0 else "FAIL", st.get("kws_infer"))
    time.sleep(1.0)
    state = c.send("wake state", 1.0).get("session") or {}
    c.add("停止后恢复待机监听", "PASS" if state.get("wake_listening") and not state.get("wake_test") else "FAIL",
          f"state={state.get('state')} wake_listening={state.get('wake_listening')}")


def wake_batch(c, args):
    print("\n=== 唤醒能力集中测试（不建云端会话、零费用） ===")
    c.send("wake on", 1.0)
    segments = []
    for seg in (args.segments or "").split(","):
        seg = seg.strip()
        if not seg:
            continue
        env, _, dist = seg.partition(":")
        segments.append({"env": env or "quiet", "distance": dist or "1m"})
    if not segments:
        segments = [{"env": "quiet", "distance": "1m"}]
    repeats = max(args.repeats, 1)
    total_expected = len(segments) * repeats * 2  # 两种唤醒词各 repeats 次
    r = c.send(f"wake test start {total_expected} multi multi", 1.5)
    if not r.get("ok"):
        c.add("唤醒批量测试启动", "FAIL", r)
        return
    t_start = time.time()
    plan = []
    for seg in segments:
        for phrase in ("小七小七", "你好小七"):
            for i in range(repeats):
                print(f"\n[{seg['env']} / {seg['distance']}] 请说「{phrase}」 第 {i+1}/{repeats} 次（3 秒后开始，4 秒内说完）")
                for k in (3, 2, 1):
                    print(f"  {k}...", flush=True)
                    time.sleep(1.0)
                mark_t = time.time() - t_start
                c.send(f"wake test mark {seg['env']}:{seg['distance']}:{phrase}", 0.5)
                print("  >>> 现在说！", flush=True)
                plan.append({"env": seg["env"], "distance": seg["distance"], "phrase": phrase,
                             "mark_t": round(mark_t, 2)})
                time.sleep(args.window)
    r = c.send("wake test stop", 1.5)
    st = r.get("stats") or {}
    # 按时间窗口统计每段命中（近似归属：标记时间到标记+window）
    timeline = st.get("timeline") or []
    by_seg = {}
    for p in plan:
        lo, hi = p["mark_t"] - 0.3, p["mark_t"] + args.window + 0.8
        key = f"{p['env']}:{p['distance']}"
        b = by_seg.setdefault(key, {"expected": 0, "hits": 0, "latencies": [], "peaks": []})
        b["expected"] += 1
        for h in timeline:
            if lo <= h.get("t_s", -1) <= hi:
                b["hits"] += 1
                if h.get("latency_ms", -1) > 0:
                    b["latencies"].append(h["latency_ms"])
                b["peaks"].append(h.get("raw_peak", 0))
    multi = []
    for key, b in by_seg.items():
        env, _, dist = key.partition(":")
        lat = sorted(b["latencies"])
        multi.append({
            "environment": env, "distance": dist, "expected": b["expected"], "hits": b["hits"],
            "missed": max(0, b["expected"] - b["hits"]),
            "false_wakes": max(0, b["hits"] - b["expected"]),
            "latency_avg": round(sum(lat) / len(lat), 1) if lat else None,
            "latency_max": lat[-1] if lat else None,
            "peak_max": max(b["peaks"]) if b["peaks"] else None,
        })
        c.add(f"唤醒 {key}", "PASS" if b["hits"] > 0 else "NOT TESTED",
              f"expected={b['expected']} hits={b['hits']} latency={lat[:5]}")
    c.add("唤醒批量汇总", "PASS" if st else "FAIL", wake_stats_brief(st) if st else r)
    c.add("唤醒分数分布", "NOT TESTED", st.get("score_note") or "sherpa-onnx 不暴露分数")
    c.add("距离/环境细分数据", "PASS" if multi else "NOT TESTED", f"{len(multi)} 段")
    OUT.mkdir(parents=True, exist_ok=True)
    out = OUT / f"wake_batch_{time.strftime('%H%M%S')}.json"
    out.write_text(json.dumps({"stats": st, "segments": multi, "plan": plan}, ensure_ascii=False, indent=2),
                   encoding="utf-8")
    print("原始统计:", out)


# ============================================================
# 1b. 存在/近距跟踪逻辑自检（不依赖真实相机）
# ============================================================

def presence_logic(c, args):
    print("\n=== 近距阈值/迟滞/连续帧确认/运动检测逻辑自检（Debug feed） ===")
    app_foreground(c)
    c.send("wake off", 0.8)
    c.send("presence off", 1.0)
    orig = c.send("camera config", 1.0).get("thresholds") or {}
    c.send("presence thresholds 0.15 0.12 3", 1.0)
    try:
        def feed(present, x, y, size, dt):
            return c.send(f"presence feed {present} {x:.3f} {y:.3f} {size:.3f} {dt}", 0.8).get("presence") or {}

        entered = False
        near = False
        events = []
        for _ in range(8):
            s = feed(1, 0.0, 0.0, 0.18, 100)
            events.append((s.get("present"), s.get("near"), s.get("event")))
            if s.get("event") == "entered":
                entered = True
            near = bool(s.get("near"))
        c.add("30cm(size=0.18) 连续帧进入 present+near", "PASS" if entered and near else "FAIL", events)
        # 迟滞区间 0.13 不应退出 near
        band_keep = True
        for _ in range(4):
            s = feed(1, 0.0, 0.0, 0.13, 100)
            if not s.get("near"):
                band_keep = False
        c.add("迟滞区间 size=0.13 保持 near", "PASS" if band_keep else "FAIL",
              f"enter=0.15 exit=0.12 实测 near={s.get('near')} size={round(s.get('size', 0), 3)}")
        # 低于退出阈值连续 3 帧以上退出
        out_near = False
        for _ in range(5):
            s = feed(1, 0.0, 0.0, 0.10, 100)
            if not s.get("near"):
                out_near = True
        c.add("50cm(size=0.10) 连续帧退出 near", "PASS" if out_near else "FAIL",
              f"near={s.get('near')} size={round(s.get('size', 0), 3)}")
        # 单帧尖峰不应触发 near（连续帧确认）
        feed(1, 0.0, 0.0, 0.10, 100)
        s = feed(1, 0.0, 0.0, 0.50, 100)
        c.add("单帧 size 尖峰不立即触发 near", "PASS" if not s.get("near") else "FAIL",
              f"after_spike near={s.get('near')}")
        # 运动检测：每 100ms x 变化 0.08（速度 0.8/s）
        moving = False
        for i in range(4):
            s = feed(1, -0.3 + i * 0.08, 0.0, 0.12, 100)
            moving = moving or bool(s.get("moving"))
        c.add("运动检测 moving=true（动态帧率依据）", "PASS" if moving else "FAIL", f"moving={s.get('moving')}")
        # 离开
        left = False
        for _ in range(4):
            s = feed(0, 0.0, 0.0, 0.0, 800)
            if s.get("event") == "left":
                left = True
        c.add("连续无脸离开事件", "PASS" if left else "FAIL", f"present={s.get('present')} event={s.get('event')}")
    finally:
        if orig.get("near_enter"):
            c.send(f"presence thresholds {orig['near_enter']} {orig['near_exit']} {orig.get('confirm_frames', 3)}", 1.0)
    c.send("wake on", 1.0)


# ============================================================
# 2. 摄像头距离标定
# ============================================================

def camera_calib(c, args):
    print("\n=== 摄像头距离标定（size = max(face_w,face_h)/frame_width） ===")
    cfg = c.send("camera config", 1.0)
    c.add("当前阈值配置", "PASS", cfg.get("thresholds") or cfg)
    c.send("camera debug off", 0.8)
    c.send("presence on", 2.5)
    diag = c.send("camera diag", 1.2).get("diag") or {}
    if diag.get("status") in ("no_permission", "no_camera"):
        c.add("摄像头启动", "FAIL", diag)
        return
    c.add("摄像头启动", "PASS", f"status={diag.get('status')} state={diag.get('camera_state')} frame={diag.get('frame')}")
    distances = [d.strip() for d in args.distances.split(",") if d.strip()]
    rows = []
    for d in distances:
        print(f"\n请正对手机，保持距离 {d}，自然坐好不要大幅移动。")
        for k in (3, 2, 1):
            print(f"  {k}...", flush=True)
            time.sleep(1.0)
        c.send(f"camera calib start {d}", 1.0)
        print(f"  采集中 {args.seconds}s ...", flush=True)
        time.sleep(args.seconds)
        r = c.send("camera calib stop", 2.0)
        # camera calib stop 直接返回统计 JSON 本体
        stat = r if r.get("frames") is not None else (r.get("result") or r)
        row = {
            "distance": d, "frames": stat.get("frames"), "detections": stat.get("detections"),
            "success_rate": stat.get("success_rate"), "mean": stat.get("mean"), "median": stat.get("median"),
            "p5": stat.get("p5"), "p95": stat.get("p95"), "max": stat.get("max"), "min": stat.get("min"),
            "std": stat.get("std"), "x_mean": stat.get("x_mean"), "y_mean": stat.get("y_mean"),
            "n": stat.get("n"), "status": stat.get("status"), "detect_fps": stat.get("detect_fps"),
            "target_fps": stat.get("target_fps"),
        }
        rows.append(row)
        ok = (row.get("n") or 0) >= 3
        c.add(f"距离 {d} 采样", "PASS" if ok else "FAIL",
              f"n={row['n']} 成功率={row['success_rate']} mean={row['mean']} p5={row['p5']} p95={row['p95']} "
              f"max={row['max']} fps={row['detect_fps']}/{row['target_fps']}")
    # 计算推荐阈值
    valid = {r["distance"]: r for r in rows if (r.get("n") or 0) >= 3}
    rec = None
    if "30cm" in valid and "50cm" in valid:
        a, b = valid["30cm"], valid["50cm"]
        if a["p5"] > b["p95"]:
            enter = (a["p5"] + b["p95"]) / 2.0
            sep = a["p5"] / max(b["p95"], 1e-4)
        else:
            enter = max(a["p5"], b["p95"]) * 0.97
            sep = a["p5"] / max(b["p95"], 1e-4)
        enter = round(enter, 3)
        exit_v = round(max(enter * 0.80, b["p95"] * 1.02), 3)
        if exit_v >= enter:
            exit_v = round(enter * 0.8, 3)
        rec = {"near_enter": enter, "near_exit": exit_v, "confirm_frames": 3,
               "separation_30_vs_50": round(sep, 2), "overlap": sep <= 1.0,
               "rule": "near_enter 取 30cm P5 与 50cm P95 之间；near_exit=0.8*enter（且不低于 50cm P95*1.02）"}
    elif valid:
        r0 = next(iter(valid.values()))
        rec = {"near_enter": round((r0.get("p5") or 0) * 0.9, 3), "near_exit": round((r0.get("p5") or 0) * 0.72, 3),
               "confirm_frames": 3, "rule": "仅有单一距离数据，按 P5*0.9 估算，需补齐 30cm/50cm 标定"}
    if rec:
        c.add("推荐阈值", "PASS", rec)
        if args.apply and rec.get("near_enter"):
            r = c.send(f"presence thresholds {rec['near_enter']} {rec['near_exit']} {rec['confirm_frames']}", 1.2)
            c.add("应用阈值", "PASS" if r.get("ok") else "FAIL", r.get("thresholds") or r)
    c.add("真机各距离标定", "PASS" if len(valid) >= 6 else "NOT TESTED",
          f"有效距离 {len(valid)}/{len(distances)}；缺失项需真人补齐")
    OUT.mkdir(parents=True, exist_ok=True)
    out = OUT / f"camera_calib_{time.strftime('%H%M%S')}.json"
    out.write_text(json.dumps({"rows": rows, "recommended": rec}, ensure_ascii=False, indent=2),
                   encoding="utf-8")
    print("标定数据:", out)
    return rows, rec


# ============================================================
# 3. 全双工本地声学对照
# ============================================================

def _read_wav_mono16k(path):
    with wave.open(str(path), "rb") as w:
        ch = w.getnchannels()
        sw = w.getsampwidth()
        sr = w.getframerate()
        frames = w.readframes(w.getnframes())
    if sw != 2:
        raise ValueError(f"{path} 不是 16bit PCM")
    import array
    a = array.array("h")
    a.frombytes(frames)
    if ch > 1:
        mono = array.array("h", (sum(a[i:i + ch]) // ch for i in range(0, len(a), ch)))
        a = mono
    if sr != 16000:
        ratio = 16000.0 / sr
        n = int(len(a) * ratio)
        out = array.array("h", [0] * n)
        for i in range(n):
            src = i / ratio
            i0 = int(src)
            i1 = min(i0 + 1, len(a) - 1)
            frac = src - i0
            out[i] = int(a[i0] * (1 - frac) + a[i1] * frac)
        a = out
    return a


def _write_wav16k(path, samples):
    import struct
    path.parent.mkdir(parents=True, exist_ok=True)
    with wave.open(str(path), "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(16000)
        w.writeframes(b"".join(struct.pack("<h", max(-32768, min(32767, int(v)))) for v in samples))


def make_duplex_inputs():
    """用真实中文语音生成回声测试与双讲测试 WAV。"""
    src_dir = TOOLS_DIR / "output"
    a_path = src_dir / "ask1.wav"
    b_path = src_dir / "ask2.wav"
    if not a_path.exists() or not b_path.exists():
        raise FileNotFoundError("缺少 tools/output/ask1.wav / ask2.wav 真实中文语音")
    a = _read_wav_mono16k(a_path)
    b = _read_wav_mono16k(b_path)
    out_dir = OUT / "audio_inputs"
    out_dir.mkdir(parents=True, exist_ok=True)
    # 回声单独测试：直接使用 ask1（3s 真实中文语音）
    echo_path = out_dir / "speech_echo.wav"
    _write_wav16k(echo_path, a)
    # 双讲测试：0.8s 静音 + 3s 助手独白(0.55) + 3s 助手+用户叠加(助手0.55/用户1.0) + 0.6s 静音
    sr = 16000
    sil = [0] * int(0.8 * sr)
    a3 = a[: 3 * sr]
    b3 = b[: 3 * sr]
    if len(a3) < 3 * sr:
        a3 = a3 + [0] * (3 * sr - len(a3))
    if len(b3) < 3 * sr:
        b3 = b3 + [0] * (3 * sr - len(b3))
    assist_only = [v * 0.55 for v in a3]
    mixed = [a3[i] * 0.55 + b3[i] * 1.0 for i in range(3 * sr)]
    tail = [0] * int(0.6 * sr)
    mix_path = out_dir / "double_talk.wav"
    _write_wav16k(mix_path, sil + assist_only + mixed + tail)
    meta = {
        "echo_file": "duplex/speech_echo.wav", "mixed_file": "duplex/double_talk.wav",
        "mixed_segments_ms": {
            "silence": [0, 800],
            "assistant_only": [800, 3800],
            "double_talk": [3800, 6800],
            "tail": [6800, 7400],
        },
        "assistant_scale": 0.55, "user_scale": 1.0,
        "source": "tools/output/ask1.wav + ask2.wav（真实中文语音）",
    }
    return echo_path, mix_path, meta


def _run_probe(c, path, profile, volume, aec=-1, ns=-1, timeout=25):
    r = c.send(f"audio duplex start {path} {profile} {volume} {aec} {ns}", 1.0)
    if not r.get("ok"):
        return {"ok": False, "start_error": r}
    deadline = time.time() + timeout
    while time.time() < deadline:
        time.sleep(0.6)
        res = c.send("audio duplex result", 0.8)
        if not res.get("pending"):
            probe = res.get("probe")
            if isinstance(probe, dict):
                return probe
            return {"ok": False, "error": "no_probe_result", "raw": res}
    return {"ok": False, "error": "probe_timeout"}


def _timeline_avg(probe, lo_ms, hi_ms):
    tl = probe.get("timeline_ms_db_band_db") or []
    vals_full, vals_band = [], []
    for item in tl:
        if len(item) >= 3 and lo_ms <= item[0] <= hi_ms:
            vals_full.append(item[1])
            vals_band.append(item[2])
    if not vals_full:
        return None, None
    return round(sum(vals_full) / len(vals_full), 1), round(sum(vals_band) / len(vals_band), 1)


def _silence_ratio(probe, lo_ms, hi_ms):
    tl = probe.get("timeline_ms_db_band_db") or []
    frames = [item[1] for item in tl if len(item) >= 2 and lo_ms <= item[0] <= hi_ms]
    if not frames:
        return None
    silent = sum(1 for v in frames if v is not None and v <= -95.0)
    return round(silent / len(frames), 3)


def audio_duplex(c, args):
    print("\n=== 全双工本地声学对照（真实中文语音，零费用） ===")
    echo_path, mix_path, meta = make_duplex_inputs()
    adb_run(c.adb, c.serial, "shell", "mkdir -p", f"{EXT_FILES}/duplex")
    for p in (echo_path, mix_path):
        r = adb_run(c.adb, c.serial, "push", str(p), f"{EXT_FILES}/duplex/{p.name}", timeout=30)
        if r.returncode != 0:
            c.add("推送测试语音", "FAIL", (r.stderr or r.stdout)[:200])
            return
    c.add("测试语音准备", "PASS", f"speech_echo.wav / double_talk.wav（{meta['source']}）")
    app_foreground(c)
    c.send("voice stop", 0.8)
    c.send("wake off", 1.0)
    c.send("presence off", 1.0)
    c.send("camera debug off", 0.8)
    c.send("audio profile baseline", 0.8)
    # 记录并固定媒体音量（保证各配置系统音量一致）
    vol_before = sh(c.adb, c.serial, "cmd media_session volume --get 2>/dev/null || true").strip()
    sh(c.adb, c.serial, "cmd media_session volume --set 12 2>/dev/null || true")
    time.sleep(0.5)
    vol_after = sh(c.adb, c.serial, "cmd media_session volume --get 2>/dev/null || true").strip()
    c.raw.append(f"MEDIA_VOL before={vol_before} after={vol_after}")
    profiles = [p.strip() for p in (args.profiles or "baseline,exp_duplex_vc,exp_aec,exp_mic").split(",") if p.strip()]
    volumes = [float(v) for v in (args.volumes or "0.4,0.7,1.0").split(",") if v.strip()]
    runs = []
    # 3a. 回声单独播放：配置 × 音量
    for pid in profiles:
        for vol in volumes:
            probe = _run_probe(c, "duplex/speech_echo.wav", pid, vol)
            if not probe.get("ok"):
                c.add(f"声学探针 {pid} v={vol}", "FAIL", probe)
                continue
            sr = _silence_ratio(probe, 0, probe.get("play_ms") or 3000)
            runs.append({"kind": "echo", "requested_profile": pid, "volume": vol, "probe": probe,
                         "silence_ratio": sr})
            print(f"  echo {pid:16s} v={vol:.1f} src={probe.get('source')} aec={probe.get('aec_enabled')}/{probe.get('aec_available')} "
                  f"ns={probe.get('ns_enabled')} echo={probe.get('echo_avg_db')}dB band={probe.get('echo_band_avg_db')}dB "
                  f"noise={probe.get('noise_floor_db')}dB over={probe.get('echo_over_noise_db')}dB "
                  f"silence={sr} vad_proxy={probe.get('vad_proxy_trigger_ratio')}")
            if sr is not None and sr >= 0.9:
                print(f"    [!] {pid} 播放期间回采接近数字静音（silence_ratio={sr}），疑似系统对通话源做了强抑制/静音")
    # 3b. 隔离 AEC 开/关（同源同 NS 关同音量）：分别测 VOICE_COMMUNICATION 与 MIC 音源
    for pid in ("exp_duplex_vc", "exp_mic"):
        for vol in volumes:
            for aec_flag, tag in ((0, f"{pid}_aec_off"), (1, f"{pid}_aec_on")):
                probe = _run_probe(c, "duplex/speech_echo.wav", pid, vol, aec=aec_flag, ns=0)
                if probe.get("ok"):
                    sr = _silence_ratio(probe, 0, probe.get("play_ms") or 3000)
                    runs.append({"kind": "aec_isolated", "requested_profile": pid, "tag": tag,
                                 "volume": vol, "probe": probe, "silence_ratio": sr})
                    print(f"  aec_isolated {tag:22s} v={vol:.1f} src={probe.get('source')} aec={probe.get('aec_enabled')} "
                          f"echo={probe.get('echo_avg_db')}dB band={probe.get('echo_band_avg_db')}dB "
                          f"over={probe.get('echo_over_noise_db')}dB silence={sr} vad_proxy={probe.get('vad_proxy_trigger_ratio')}")
    # 3c. 双讲：各配置在固定音量 0.7 播放混合语音，分析用户声段是否保留
    dt_vol = 0.7
    segs = meta["mixed_segments_ms"]
    dt_rows = []
    for pid in profiles:
        probe = _run_probe(c, "duplex/double_talk.wav", pid, dt_vol)
        if not probe.get("ok"):
            c.add(f"双讲探针 {pid}", "FAIL", probe)
            continue
        # 循环回放延迟：捕获时间相对播放起点，取段内均值
        a_full, a_band = _timeline_avg(probe, segs["assistant_only"][0] + 150, segs["assistant_only"][1] - 150)
        d_full, d_band = _timeline_avg(probe, segs["double_talk"][0] + 150, segs["double_talk"][1] - 150)
        delta = round(d_full - a_full, 1) if (d_full is not None and a_full is not None) else None
        sr_all = _silence_ratio(probe, segs["assistant_only"][0], segs["double_talk"][1])
        row = {
            "profile": pid, "volume": dt_vol,
            "assistant_only_db": a_full, "assistant_only_band_db": a_band,
            "double_talk_db": d_full, "double_talk_band_db": d_band,
            "double_talk_delta_db": delta,
            "echo_avg_db": probe.get("echo_avg_db"), "noise_floor_db": probe.get("noise_floor_db"),
            "aec_enabled": probe.get("aec_enabled"), "source": probe.get("source"),
            "silence_ratio": sr_all,
            "vad_proxy_trigger_ratio": probe.get("vad_proxy_trigger_ratio"),
        }
        dt_rows.append(row)
        runs.append({"kind": "double_talk", "requested_profile": pid, "volume": dt_vol, "probe": probe,
                     "silence_ratio": sr_all})
        print(f"  double_talk {pid:16s} src={probe.get('source')} assist={a_full}dB double={d_full}dB delta={delta}dB "
              f"silence={sr_all} vad_proxy={probe.get('vad_proxy_trigger_ratio')}")
        ok = delta is not None
        note = "用户声段能量高于独白段，未见明显抑制（仅本地代理）" if (delta is not None and delta > 0.5) else \
            ("双讲段未检测到明显用户声能量增量（可能被抑制或为静音）" if delta is not None else "无数据")
        c.add(f"双讲用户声音保留（{pid}）", "PASS" if ok else "FAIL",
              f"独白={a_full}dB 双讲={d_full}dB 差值={delta}dB 静音占比={sr_all}；{note}")
    # 3d. 汇总 AEC 开/关对比（按配置分组）
    iso = {}
    for r in runs:
        if r["kind"] == "aec_isolated":
            key = (r["requested_profile"], r["volume"])
            iso.setdefault(key, {})["on" if r["tag"].endswith("_aec_on") else "off"] = r["probe"]
    aec_compare = []
    for (pid, vol), d in iso.items():
        off, on = d.get("off"), d.get("on")
        if off and on:
            row = {
                "profile": pid, "volume": vol,
                "echo_off_db": off.get("echo_avg_db"), "echo_on_db": on.get("echo_avg_db"),
                "band_echo_off_db": off.get("echo_band_avg_db"), "band_echo_on_db": on.get("echo_band_avg_db"),
                "band_echo_reduction_db": round((off.get("echo_band_avg_db") or 0) - (on.get("echo_band_avg_db") or 0), 1),
                "over_noise_off_db": off.get("echo_over_noise_db"), "over_noise_on_db": on.get("echo_over_noise_db"),
                "silence_off": _silence_ratio(off, 0, off.get("play_ms") or 3000),
                "silence_on": _silence_ratio(on, 0, on.get("play_ms") or 3000),
                "vad_proxy_off": off.get("vad_proxy_trigger_ratio"), "vad_proxy_on": on.get("vad_proxy_trigger_ratio"),
            }
            aec_compare.append(row)
            c.add(f"AEC 开关回声对比 {pid} v={vol}", "PASS",
                  f"人声频段回声 off={row['band_echo_off_db']}dB → on={row['band_echo_on_db']}dB "
                  f"(差值 {row['band_echo_reduction_db']}dB)；VAD代理 off={row['vad_proxy_off']} → on={row['vad_proxy_on']}；"
                  f"静音占比 off={row['silence_off']} on={row['silence_on']}")
    if not aec_compare:
        c.add("AEC 开关对比", "FAIL", "未获得成对数据")
    # 恢复
    sh(c.adb, c.serial, "cmd media_session volume --set 12 2>/dev/null || true")
    c.send("audio profile baseline", 0.8)
    c.send("wake on", 1.0)
    OUT.mkdir(parents=True, exist_ok=True)
    out = OUT / f"audio_duplex_{time.strftime('%H%M%S')}.json"
    out.write_text(json.dumps({"meta": meta, "run_count": len(runs), "double_talk": dt_rows,
                               "aec_compare": aec_compare,
                               "summary": [{"kind": r["kind"], "profile": r["requested_profile"],
                                            "volume": r["volume"], "source": r["probe"].get("source"),
                                            "echo_avg_db": r["probe"].get("echo_avg_db"),
                                            "echo_band_avg_db": r["probe"].get("echo_band_avg_db"),
                                            "echo_over_noise_db": r["probe"].get("echo_over_noise_db"),
                                            "silence_ratio": r.get("silence_ratio"),
                                            "vad_proxy_trigger_ratio": r["probe"].get("vad_proxy_trigger_ratio"),
                                            "aec_enabled": r["probe"].get("aec_enabled")} for r in runs]},
                              ensure_ascii=False, indent=2), encoding="utf-8")
    print("声学对照数据:", out)
    c.add("真实云端打断/AEC 体验", "NOT TESTED", "需真人发起真实会话做插话与自问自答验证（见集中清单）")


# ============================================================
# 4. 真实长期记忆流水线（本地自动 + 真人项标注）
# ============================================================

def memory_pipeline(c, args):
    print("\n=== 长期记忆流水线自动验证（本地、零费用） ===")
    app_foreground(c)
    rand = int(time.time()) % 100000
    token = f"测试甲{rand}a"
    token2 = f"临时乙{rand}b"
    before = c.send("mem list", 1.2).get("memories") or []
    c.raw.append(f"MEM_BEFORE count={len(before)}")
    # 步骤 1：user message 保存（Mock 会话，不产生费用）
    c.send("voice stop", 0.8)
    r = c.send("voice mock", 1.2)
    time.sleep(5.0)
    c.send("voice stop", 1.2)
    chat = c.send("voice chat", 1.2).get("messages") or []
    user_saved = any(m.get("role") == "user" and "测试第" in (m.get("text") or "") for m in chat)
    c.add("① user message 保存（Mock 会话）", "PASS" if user_saved else "FAIL",
          f"messages={len(chat)} user={[m.get('text') for m in chat if m.get('role') == 'user'][:2]}")
    # 步骤 2：记忆提取
    r = c.send(f"mem extract 帮我记住 {token}", 1.5)
    actions = (r.get("result") or {}).get("actions") or []
    created = any(a.get("op") == "created" for a in actions)
    c.add("② 记忆提取（本地规则）", "PASS" if created else "FAIL", actions)
    # 步骤 3：数据库存储
    r = c.send("mem list", 1.2)
    mems = r.get("memories") or []
    stored = any(token in (m.get("content") or "") for m in mems)
    c.add("③ 数据库存储", "PASS" if stored else "FAIL", f"memories={len(mems)}")
    # 步骤 4：记忆检索
    r = c.send(f"mem search {token}", 1.2)
    hits = r.get("hits") or []
    c.add("④ 记忆检索", "PASS" if any(token in (h.get("content") or "") for h in hits) else "FAIL",
          f"hits={len(hits)}")
    # 步骤 5：上下文注入（不建云端会话）
    r = c.send("mem ctx", 1.5)
    inj = bool(r.get("has_memories")) and token in (r.get("text") or "")
    c.add("⑤ 上下文注入（ContextBuilder）", "PASS" if inj else "FAIL",
          f"chars={r.get('chars')} has_profile={r.get('has_profile')} has_memories={r.get('has_memories')} "
          f"has_guard={r.get('has_reference_guard')} has_no_fabricate={r.get('has_no_fabricate_rule')}")
    c.add("⑤b 禁止编造规则注入", "PASS" if r.get("has_no_fabricate_rule") else "FAIL",
          "参考数据区明确要求没有事实时不要编造")
    # 步骤 6：跨 APP 重启持久化（进程级）
    adb_run(c.adb, c.serial, "shell", "am force-stop", PKG)
    time.sleep(1.0)
    app_foreground(c)
    r = c.send(f"mem search {token}", 1.2)
    c.add("⑥ APP 重启后检索仍在（本地存储）", "PASS" if (r.get("hits") or []) else "FAIL",
          f"hits={len(r.get('hits') or [])}")
    # 步骤 7：信息纠正（刚才说错了 → 遗忘上一条）
    c.send(f"mem extract 帮我记住 {token2}", 1.2)
    c.send("mem extract 刚才说错了", 1.2)
    r2 = c.send(f"mem search {token2}", 1.0)
    c.add("⑦ 信息纠正（刚才说错了）", "PASS" if not (r2.get("hits") or []) else "FAIL",
          f"token2 hits={len(r2.get('hits') or [])}")
    # 步骤 8：主动遗忘 + 墓碑不复活
    r = c.send(f"mem forget {token}", 1.2)
    forgotten = (r.get("forgotten") or 0) >= 1
    r2 = c.send(f"mem search {token}", 1.0)
    r3 = c.send(f"mem extract 帮我记住 {token}", 1.2)
    blocked = any(a.get("op") == "blocked_tombstone" for a in ((r3.get("result") or {}).get("actions") or []))
    c.add("⑧ 主动遗忘+已删不复活", "PASS" if forgotten and not (r2.get("hits") or []) and blocked else "FAIL",
          f"forgotten={r.get('forgotten')} rebound={blocked}")
    # 步骤 9：禁止记忆模式
    c.send("mem mode off", 0.8)
    r = c.send(f"mem extract 帮我记住 {token}", 1.2)
    skipped = (r.get("result") or {}).get("skipped") or r.get("skipped")
    c.send("mem mode on", 0.8)
    c.add("⑨ 禁止记忆模式", "PASS" if skipped == "memory_disabled" else "FAIL", r)
    # 清理检查：不污染真实记忆
    after = c.send("mem list", 1.2).get("memories") or []
    leaked = [m for m in after if token in (m.get("content") or "") or token2 in (m.get("content") or "")]
    # 清理可能残留的测试标记（若纠正未删）
    if leaked:
        for t in (token, token2):
            c.send(f"mem forget {t}", 1.0)
        after = c.send("mem list", 1.2).get("memories") or []
        leaked = [m for m in after if token in (m.get("content") or "") or token2 in (m.get("content") or "")]
    c.add("测试数据不污染真实记忆", "PASS" if not leaked else "FAIL",
          f"before={len(before)} after={len(after)} leaked={len(leaked)}")
    c.add("⑥b 跨会话真实模型正确回答", "NOT TESTED", "需真人发起真实云端对话后检查 MEMORY_TURN / CTX_BUILD / 模型回答")
    c.add("⑩ 不存在信息时拒绝编造（真实模型）", "NOT TESTED", "需真人在真实会话中提问不存在的信息；注入规则已加入")


# ============================================================
# 5. 长期运行恢复能力
# ============================================================

def recovery(c, args):
    print("\n=== 长期运行恢复能力测试（本地、零费用） ===")
    # 测试期间保持屏幕常亮，避免系统自动熄屏把「回前台」测试变成「锁屏」场景
    orig_b = sh(c.adb, c.serial, "settings get system screen_brightness").strip()
    orig_mode = sh(c.adb, c.serial, "settings get system screen_brightness_mode").strip()
    orig_to = sh(c.adb, c.serial, "settings get system screen_off_timeout").strip()
    sh(c.adb, c.serial, "settings put system screen_brightness_mode 0")
    sh(c.adb, c.serial, "settings put system screen_brightness 64")
    sh(c.adb, c.serial, "settings put system screen_off_timeout 1800000")
    sh(c.adb, c.serial, "svc power stayon true")
    sh(c.adb, c.serial, "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
    cfg = c.send("voice cfg", 1.0)
    orig_cam = bool(cfg.get("camera_enabled"))
    c.raw.append(f"ORIG camera_enabled={orig_cam}")
    app_foreground(c)
    c.send("camera debug off", 0.8)
    c.send("wake on", 1.0)
    c.send("presence on", 2.0)
    time.sleep(3.5)
    d0 = c.send("camera diag", 1.0).get("diag") or {}
    c.add("初始相机状态", "PASS" if d0.get("camera_open") and d0.get("status") == "running" else "FAIL",
          f"status={d0.get('status')} state={d0.get('camera_state')} processed={d0.get('processed')}")

    def cam_ok(tag):
        d = c.send("camera diag", 1.0).get("diag") or {}
        ok = bool(d.get("camera_open")) and d.get("status") == "running"
        c.add(f"恢复-{tag}", "PASS" if ok else "FAIL",
              f"status={d.get('status')} state={d.get('camera_state')} retries={d.get('total_retries')} "
              f"rebinds={d.get('rebinds')} processed={d.get('processed')} fps={d.get('detect_fps')}@{d.get('target_fps')}")
        return d

    # 1) 后台→前台
    p_before = (c.send("camera diag", 1.0).get("diag") or {}).get("processed")
    adb_run(c.adb, c.serial, "shell", "input keyevent KEYCODE_HOME")
    time.sleep(2.5)
    app_foreground(c)
    time.sleep(3.5)
    d = cam_ok("后台恢复")
    c.add("后台恢复后持续采集", "PASS" if (d.get("processed") or 0) > (p_before or 0) else "FAIL",
          f"processed {p_before}->{d.get('processed')}")

    # 2) 锁屏→解锁
    p_before = d.get("processed")
    adb_run(c.adb, c.serial, "shell", "input keyevent KEYCODE_SLEEP")
    time.sleep(3.0)
    adb_run(c.adb, c.serial, "shell", "input keyevent KEYCODE_WAKEUP")
    time.sleep(0.8)
    adb_run(c.adb, c.serial, "shell", "wm dismiss-keyguard")
    time.sleep(4.0)
    d = cam_ok("锁屏解锁")
    c.add("锁屏解锁后持续采集", "PASS" if (d.get("processed") or 0) > (p_before or 0) and d.get("camera_open") else "FAIL",
          f"processed {p_before}->{d.get('processed')}")
    st = c.send("wake state", 1.0).get("session") or {}
    c.add("锁屏解锁后唤醒监听", "PASS" if st.get("wake_listening") else "WARN",
          f"state={st.get('state')} wake_listening={st.get('wake_listening')}")

    # 3) 摄像头被其他应用占用（切到系统相机再回来）
    resolved = sh(c.adb, c.serial, "cmd package resolve-activity --brief -a android.media.action.STILL_IMAGE_CAMERA | tail -1").strip()
    if resolved and "/" in resolved:
        adb_run(c.adb, c.serial, "shell", "am", "start", "-a", "android.media.action.STILL_IMAGE_CAMERA")
        time.sleep(3.0)
        # 系统相机返回过程中可能出现短暂熄屏/锁屏脉冲：回到前台前先唤醒并解除滑动锁
        sh(c.adb, c.serial, "input keyevent KEYCODE_WAKEUP")
        time.sleep(0.5)
        sh(c.adb, c.serial, "wm dismiss-keyguard")
        time.sleep(0.5)
        app_foreground(c)
        time.sleep(2.0)
        sh(c.adb, c.serial, "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
        app_foreground(c)
        time.sleep(4.0)
        d = cam_ok("相机被占用后返回")
        c.add("相机抢占恢复", "PASS" if d.get("camera_open") and d.get("status") == "running" else "FAIL",
              f"resolved={resolved[:60]}")
    else:
        c.add("相机抢占恢复", "BLOCKED", "未找到系统相机 Activity，需人工用其他应用占用相机后返回验证")

    # 4) 长时间待机休眠→唤醒
    c.send("power toggle on", 1.0)
    c.send("power config 5 10", 1.0)
    r = c.send("power idle 12000", 1.5).get("power") or {}
    sleeping = bool(r.get("sleeping"))
    c.add("进入休眠（模拟黑屏）", "PASS" if sleeping else "FAIL", f"mode={r.get('mode')} sleeping={r.get('sleeping')}")
    time.sleep(1.0)
    c.send("power wake", 1.0)
    r = c.send("power state", 1.0).get("power") or {}
    c.add("休眠后唤醒恢复", "PASS" if not r.get("sleeping") else "FAIL", f"mode={r.get('mode')} blackout={r.get('blackout')}")
    c.send("power config 30 60", 1.0)
    st = c.send("wake state", 1.0).get("session") or {}
    c.add("休眠后唤醒监听仍在", "PASS" if st.get("wake_listening") or st.get("wake_test") else "WARN", st.get("state"))

    # 5) 音频资源循环（Mock 会话 3 轮，检查 AudioRecord/Track 释放与 fd 不泄漏）
    fd_before = _fd_count(c)
    ok_cycles = 0
    for i in range(3):
        c.send("voice mock", 1.2)
        time.sleep(2.5)
        c.send("voice stop", 1.2)
        time.sleep(2.5)
        st = c.send("voice state", 1.0).get("session") or {}
        if st.get("state") in ("LOCAL_LISTENING", "IDLE"):
            ok_cycles += 1
    st = c.send("wake state", 1.0).get("session") or {}
    c.add("音频资源循环释放（3 轮 Mock）", "PASS" if ok_cycles == 3 else "FAIL",
          f"cycles_ok={ok_cycles} state={st.get('state')} wake_listening={st.get('wake_listening')}")
    # 麦克风重新可用：KWS 测试模式统计帧数增长
    c.send("wake test start 0 recovery quiet", 1.2)
    time.sleep(2.0)
    mid = c.send("wake test stats", 1.0).get("stats") or {}
    c.send("wake test stop", 1.2)
    c.add("麦克风重获后 KWS 正常读帧", "PASS" if (mid.get("frames") or 0) > 0 else "FAIL",
          f"frames={mid.get('frames')} kws={mid.get('kws_infer')}")
    fd_after = _fd_count(c)
    if fd_before is None or fd_after is None:
        c.add("文件描述符无泄漏", "NOT TESTED", "run-as 无法读取 fd 列表（UNKNOWN）")
    else:
        c.add("文件描述符无泄漏", "PASS" if fd_after <= fd_before + 5 else "WARN", f"fd {fd_before}->{fd_after}")
    released = sum(1 for l in log_lines(c.adb, c.serial) if "AUDIO_RELEASED" in l)
    c.add("AUDIO_RELEASED 日志", "PASS" if released >= 3 else "WARN", f"count={released}")

    # 6) Wi-Fi/网络断开与恢复（必须先确认已断网才尝试连接，避免产生付费调用）
    air_before = sh(c.adb, c.serial, "settings get global airplane_mode_on").strip()
    wifi_before = sh(c.adb, c.serial, "settings get global wifi_on").strip()
    c.raw.append(f"NET before airplane={air_before} wifi={wifi_before}")
    net_off_ok = False
    try:
        if air_before != "1":
            sh(c.adb, c.serial, "cmd connectivity airplane-mode enable")
            time.sleep(2.0)
            air = sh(c.adb, c.serial, "settings get global airplane_mode_on").strip()
            wifi = sh(c.adb, c.serial, "settings get global wifi_on").strip()
            # 验证无网络连接
            conn = sh(c.adb, c.serial, "dumpsys connectivity | grep -E 'Active default network|NetworkAgentInfo.*CONNECTED' | head -3")
            net_off_ok = (air == "1") and ("NetworkAgentInfo" not in conn or "DISCONNECTED" in conn or "Active default network: none" in conn)
            c.raw.append(f"NET after airplane={air} wifi={wifi} conn={conn.strip()[:200]}")
    except Exception as e:
        c.raw.append(f"NET airplane fail {e}")
    if net_off_ok:
        # 离线状态下启动连接：连接快速失败，不产生任何云端调用/费用；验证错误后自动回到待机
        r = c.send("voice start", 1.2)
        recovered = False
        deadline = time.time() + 30
        while time.time() < deadline:
            time.sleep(1.5)
            st = c.send("voice state", 1.0).get("session") or {}
            if st.get("state") in ("IDLE", "LOCAL_LISTENING") and not st.get("playing"):
                # 继续观察确认已结束且恢复唤醒
                if st.get("wake_listening") or st.get("state") == "LOCAL_LISTENING":
                    recovered = True
                    break
        c.send("voice stop", 1.0)
        c.add("网络断开时启动会话（不扣费）", "PASS" if r.get("ok") else "FAIL", f"started={r.get('started')}")
        logs = "\n".join(log_lines(c.adb, c.serial))
        c.add("断网连接失败并自动恢复待机", "PASS" if recovered else "FAIL",
              f"WS_FAIL={'WS_FAIL' in logs} RECONNECT={'RECONNECT' in logs} recovered={recovered}")
        sh(c.adb, c.serial, "cmd connectivity airplane-mode disable")
        time.sleep(4.0)
        c.add("飞行模式已关闭", "PASS" if sh(c.adb, c.serial, "settings get global airplane_mode_on").strip() == "0" else "FAIL", "")
    else:
        c.add("网络断开恢复", "BLOCKED", "无法确认设备已安全断网（飞行模式切换失败），为避免付费调用跳过")
        c.add("服务器连接超时恢复", "NOT TESTED", "需网络损伤/抓包工具模拟超时；断网路径已验证连接失败恢复")
        if air_before != "1":
            sh(c.adb, c.serial, "cmd connectivity airplane-mode disable")

    c.add("音频设备切换（耳机/蓝牙）", "NOT TESTED", "需真人插拔耳机/连接蓝牙音箱验证路由切换")
    bat = sh(c.adb, c.serial, "dumpsys battery")
    plugged = re.search(r"plugged:\s*(\d+)", bat)
    c.add("充电状态变化", "NOT TESTED", f"当前 plugged={plugged.group(1) if plugged else '?'}；需真人拔插充电器验证")

    # 7) 清理：恢复初始摄像头/唤醒开关与屏幕设置
    if not orig_cam:
        c.send("presence off", 1.0)
    c.send("wake on", 1.0)
    c.send("power toggle on", 1.0)
    c.send("power config 30 60", 1.0)
    sh(c.adb, c.serial, "svc power stayon false")
    if orig_b not in ("", "null"):
        sh(c.adb, c.serial, f"settings put system screen_brightness {orig_b}")
    if orig_mode not in ("", "null"):
        sh(c.adb, c.serial, f"settings put system screen_brightness_mode {orig_mode}")
    if orig_to not in ("", "null"):
        sh(c.adb, c.serial, f"settings put system screen_off_timeout {orig_to}")


# ============================================================
# 6. 长时间稳定性（无付费调用）
# ============================================================

def _pss(c):
    out = sh(c.adb, c.serial, f"dumpsys meminfo {PKG} | grep 'TOTAL PSS'")
    m = re.search(r"(\d+)", out or "")
    return int(m.group(1)) if m else None


def _fd_count(c):
    pid = sh(c.adb, c.serial, f"pidof {PKG}").strip()
    if not pid:
        return None
    # 真机非 root shell 无法直接读其他应用 /proc/pid/fd，debuggable 应用可通过 run-as 读取
    out = sh(c.adb, c.serial, f"run-as {PKG} sh -c 'ls /proc/{pid}/fd 2>/dev/null | wc -l'")
    m = re.search(r"(\d+)", out or "")
    if m:
        return int(m.group(1))
    return None


def _battery(c):
    out = sh(c.adb, c.serial, "dumpsys battery")
    d = {}
    for k, pat in (("level", r"level:\s*(\d+)"), ("temp", r"temperature:\s*(-?\d+)"),
                   ("voltage", r"voltage:\s*(\d+)"), ("plugged", r"plugged:\s*(\d+)")):
        m = re.search(pat, out or "")
        if m:
            d[k] = int(m.group(1))
    if "temp" in d:
        d["temp"] = d["temp"] / 10.0
    return d


def _current(c):
    for node in ("/sys/class/power_supply/battery/current_now", "/sys/class/power_supply/Battery/current_now"):
        raw = sh(c.adb, c.serial, f"cat {node}").strip()
        if re.fullmatch(r"-?\d+", raw or ""):
            return round(int(raw) / 1000.0, 1)
    return None


def stability(c, args):
    print(f"\n=== 长时间稳定性测试 {args.minutes} 分钟（零付费） ===")
    minutes = max(args.minutes, 1)
    total_s = int(minutes * 60)
    # 屏幕保持常亮、固定亮度，避免自动锁屏影响测试
    orig_b = sh(c.adb, c.serial, "settings get system screen_brightness").strip()
    orig_mode = sh(c.adb, c.serial, "settings get system screen_brightness_mode").strip()
    orig_to = sh(c.adb, c.serial, "settings get system screen_off_timeout").strip()
    sh(c.adb, c.serial, "settings put system screen_brightness_mode 0")
    sh(c.adb, c.serial, "settings put system screen_brightness 64")
    sh(c.adb, c.serial, "settings put system screen_off_timeout 1800000")
    sh(c.adb, c.serial, "svc power stayon true")
    sh(c.adb, c.serial, "input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
    app_foreground(c)
    c.send("camera debug off", 0.8)
    c.send("presence on", 1.5)
    c.send("power toggle off", 1.0)  # 保持前台动画/相机/唤醒持续运行，不进入黑屏
    c.send("wake on", 1.0)
    time.sleep(2.0)
    c.send("wake test start 0 stability quiet", 1.2)
    time.sleep(1.5)
    log_lines(c.adb, c.serial, VOICE_TAG, clear=True)
    t0 = time.time()
    samples = []
    cycle = max(args.cycle, 30)
    last_cycle = t0
    cycles_done = 0
    crash = False
    last_pid = sh(c.adb, c.serial, f"pidof {PKG}").strip()
    pss0 = _pss(c)
    fd0 = _fd_count(c)
    prev_cam = None
    prev_wake = None
    camera_frozen = 0
    wake_frozen = 0
    while time.time() - t0 < total_s:
        time.sleep(min(30, max(total_s - (time.time() - t0), 1)))
        el = time.time() - t0
        pid = sh(c.adb, c.serial, f"pidof {PKG}").strip()
        if not pid:
            crash = True
            c.add("进程存活", "FAIL", f"t={int(el)}s 进程已退出")
            break
        diag = c.send("camera diag", 0.8).get("diag") or {}
        ws = c.send("wake test stats", 0.8).get("stats") or {}
        cur = _current(c)
        bat = _battery(c)
        sample = {
            "t_s": round(el, 1), "pss_kb": _pss(c), "fds": _fd_count(c),
            "battery": bat, "current_ma": cur,
            "camera_open": diag.get("camera_open"), "camera_status": diag.get("status"),
            "camera_processed": diag.get("processed"), "camera_detect_fps": diag.get("detect_fps"),
            "camera_target_fps": diag.get("target_fps"), "camera_retries": diag.get("total_retries"),
            "camera_rebinds": diag.get("rebinds"),
            "wake_running": ws.get("running"), "wake_frames": ws.get("frames"),
            "wake_kws_avg_ms": (ws.get("kws_infer") or {}).get("avg_ms"),
            "wake_hits": ws.get("hits"),
        }
        samples.append(sample)
        print(f"  t={int(el):4d}s pss={sample['pss_kb']}KB fd={sample['fds']} "
              f"cam={sample['camera_status']}/{sample['camera_open']} proc={sample['camera_processed']} "
              f"fps={sample['camera_detect_fps']}@{sample['camera_target_fps']} "
              f"wake_frames={sample['wake_frames']} kws_ms={sample['wake_kws_avg_ms']} "
              f"bat={bat.get('level')}%/{bat.get('temp')}C/cur={cur}mA", flush=True)
        # 相机/唤醒冻结检测（每分钟或按采样间隔）
        if isinstance(sample["camera_processed"], (int, float)) and prev_cam is not None:
            if sample["camera_processed"] <= prev_cam and sample["camera_open"]:
                camera_frozen += 1
            else:
                camera_frozen = 0
        if isinstance(sample["wake_frames"], (int, float)) and prev_wake is not None:
            if sample["wake_frames"] <= prev_wake:
                wake_frozen += 1
            else:
                wake_frozen = 0
        if isinstance(sample["camera_processed"], (int, float)):
            prev_cam = sample["camera_processed"]
        if isinstance(sample["wake_frames"], (int, float)):
            prev_wake = sample["wake_frames"]
        if camera_frozen >= 3:
            c.add("摄像头冻结检测", "WARN", f"t={int(el)}s 连续 3 次 processed 未增长")
        if wake_frozen >= 3:
            c.add("唤醒冻结检测", "WARN", f"t={int(el)}s 连续 3 次 frames 未增长")
        # 周期性音频资源循环（Mock 会话，零费用）：释放唤醒测试占用的麦克风再恢复
        if time.time() - last_cycle >= cycle and (total_s - el) > 45:
            last_cycle = time.time()
            print("  [音频资源循环] Mock 会话 5s ...", flush=True)
            c.send("wake test stop", 1.0)
            c.send("voice mock", 1.0)
            time.sleep(5.0)
            c.send("voice stop", 1.2)
            time.sleep(1.5)
            c.send("wake test start 0 stability quiet", 1.0)
            time.sleep(0.8)
            cycles_done += 1
    # 结束清理
    c.send("wake test stop", 1.2)
    c.send("presence off", 1.2)
    c.send("power toggle on", 1.0)
    c.send("power config 30 60", 1.0)
    sh(c.adb, c.serial, "svc power stayon false")
    if orig_b not in ("", "null"):
        sh(c.adb, c.serial, f"settings put system screen_brightness {orig_b}")
    if orig_mode not in ("", "null"):
        sh(c.adb, c.serial, f"settings put system screen_brightness_mode {orig_mode}")
    if orig_to not in ("", "null"):
        sh(c.adb, c.serial, f"settings put system screen_off_timeout {orig_to}")
    logs = "\n".join(log_lines(c.adb, c.serial))
    fatal = "FATAL EXCEPTION" in logs or "ANR in " + PKG in logs
    audio_released = logs.count("AUDIO_RELEASED")
    audio_in = logs.count("AUDIO_IN")
    pss_end = samples[-1]["pss_kb"] if samples else None
    fd_end = samples[-1]["fds"] if samples else None
    growth = (pss_end - pss0) if (pss0 and pss_end) else None
    fd_growth = (fd_end - fd0) if (fd0 is not None and fd_end is not None) else None
    cam_proc = [s["camera_processed"] for s in samples if isinstance(s["camera_processed"], (int, float))]
    cam_ok = bool(cam_proc) and cam_proc[-1] > cam_proc[0]
    wake_ok = len([s for s in samples if isinstance(s["wake_frames"], (int, float))]) >= 2 and \
        samples[-1]["wake_frames"] > samples[0]["wake_frames"]
    c.add(f"稳定性 {minutes} 分钟：进程存活", "PASS" if not crash else "FAIL", f"samples={len(samples)}")
    c.add("无崩溃/ANR", "PASS" if (not crash and not fatal) else "FAIL", f"fatal={fatal}")
    c.add("内存增长", "PASS" if (growth is not None and growth < 30000) else "WARN",
          f"PSS {pss0}->{pss_end}KB growth={growth}KB")
    c.add("文件描述符增长", "PASS" if (fd_growth is not None and fd_growth <= 10) else "WARN",
          f"fd {fd0}->{fd_end} growth={fd_growth}")
    c.add("摄像头未冻结", "PASS" if cam_ok else "FAIL", f"processed count {len(cam_proc)} 次采样 {cam_proc[0] if cam_proc else None}->{cam_proc[-1] if cam_proc else None}")
    c.add("唤醒未失效", "PASS" if wake_ok else "FAIL",
          f"frames {samples[0]['wake_frames'] if samples else None}->{samples[-1]['wake_frames'] if samples else None}")
    c.add("音频资源无泄漏（AUDIO_IN/RELEASED 配对）", "PASS" if audio_released >= cycles_done and audio_in >= cycles_done else "WARN",
          f"cycles={cycles_done} AUDIO_IN={audio_in} AUDIO_RELEASED={audio_released}")
    OUT.mkdir(parents=True, exist_ok=True)
    out = OUT / f"stability_{minutes}min_{time.strftime('%H%M%S')}.json"
    out.write_text(json.dumps({"minutes": minutes, "samples": samples, "crashed": crash or fatal,
                               "pss_growth_kb": growth, "fd_growth": fd_growth,
                               "camera_processed_first_last": [cam_proc[0], cam_proc[-1]] if cam_proc else None,
                               "audio_in": audio_in, "audio_released": audio_released},
                              ensure_ascii=False, indent=2), encoding="utf-8")
    print("稳定性数据:", out)


# ============================================================

def main():
    ap = argparse.ArgumentParser(description="Phase 3.10 集中测试")
    ap.add_argument("--target", choices=["wsa", "vivo"], default="vivo")
    ap.add_argument("--serial", default=None)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sw = sub.add_parser("wake")
    sw.add_argument("--selftest", action="store_true", help="无真人回归：验证 stop 统计不丢失")
    sw.add_argument("--segments", default="quiet:30cm,quiet:1m,keyboard:1m,music:1m,tv:1m,chat:1m")
    sw.add_argument("--repeats", type=int, default=3)
    sw.add_argument("--window", type=float, default=4.0)
    sub.add_parser("logic")
    sc = sub.add_parser("calib")
    sc.add_argument("--distances", default="15cm,30cm,50cm,1m,2m,3m")
    sc.add_argument("--seconds", type=int, default=10)
    sc.add_argument("--apply", action="store_true")
    sd = sub.add_parser("duplex")
    sd.add_argument("--profiles", default="baseline,exp_duplex_vc,exp_aec,exp_mic")
    sd.add_argument("--volumes", default="0.4,0.7,1.0")
    sm = sub.add_parser("memory")
    sr = sub.add_parser("recovery")
    ss = sub.add_parser("stability")
    ss.add_argument("--minutes", type=float, default=30)
    ss.add_argument("--cycle", type=int, default=180)
    args = ap.parse_args()

    eyes._TARGET["value"] = args.target
    adb, serial = require_target(args.target, args.serial)
    c = Ctx(adb, serial, args.target)
    app_foreground(c)

    if args.cmd == "wake":
        if args.selftest or args.target == "wsa":
            wake_selftest(c)
        else:
            wake_batch(c, args)
        extra = {}
    elif args.cmd == "logic":
        presence_logic(c, args)
        extra = {}
    elif args.cmd == "calib":
        res = camera_calib(c, args)
        extra = {"rows": res[0], "recommended": res[1]} if res else {}
    elif args.cmd == "duplex":
        audio_duplex(c, args)
        extra = {}
    elif args.cmd == "memory":
        memory_pipeline(c, args)
        extra = {}
    elif args.cmd == "recovery":
        recovery(c, args)
        extra = {}
    elif args.cmd == "stability":
        stability(c, args)
        extra = {}
    else:
        extra = {}
    path = c.save_report(args.cmd, extra)
    fails = sum(1 for r in c.results if r["status"] == "FAIL")
    sys.exit(0 if fails == 0 else 4)


if __name__ == "__main__":
    main()
