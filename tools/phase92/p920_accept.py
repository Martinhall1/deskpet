# -*- coding: utf-8 -*-
"""Phase 9.2.0 小爱音箱自动化语音测试环境验证（vivo 真机 + fnOS XiaoGPT + 两台小爱）。

流程：
1. 快照：桥健康、设备清单/音量、手机语音状态
2. 隔离：voice stop / voice desktop off / wake off（防触发真实会话/记忆/声纹）
3. 每台音箱（L15A/S12A，逐台）：适中音量 → 3 条 TTS 真实播报 → 手机 AudioRecord(VOICE_RECOGNITION) 录制
   → 恢复音量
4. URL 播放能力：PC 临时 HTTP 服务（专用测试目录、局域网）→ play_by_url 拉流验证 → 手机录音
5. LAN 内播放 2 条用户本人语音素材（仅局域网，不上传任何云端）
6. 离线音频分析 + 自动选择测试声源音箱
7. finally 恢复手机/音箱原始状态

用法：python tools/phase92/p920_accept.py [--target vivo] [--skip-url] [--skip-material]
"""
import base64
import json
import os
import struct
import subprocess
import sys
import threading
import time
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402

PKG = p5.PKG
SR = 16000
TMP = os.environ["TEMP"]
MATERIAL = os.path.join(TMP, "p9-diag", "p92-material")
HTTP_DIR = os.path.join(TMP, "p9-diag", "p92-http")
OUT_DIR = os.path.join(TOOLS, "output")
RESULTS = []
SENTENCES = [
    "你好，现在正在进行语音测试。",
    "我今天中午吃了一碗牛肉面。",
    "明天下午三点二十五分天气怎么样？",
]
TEST_VOLUME = 40


def check(name, cond, detail=""):
    RESULTS.append({"name": name, "pass": bool(cond), "detail": str(detail)[:400]})
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else " | " + str(detail)[:300]), flush=True)
    if not cond and os.environ.get("P92_FAIL_FAST") == "1":
        raise SystemExit("FAIL_FAST: " + name)
    return bool(cond)


def vol_or_default(v, default=12):
    """原始音量可能为 0/None，不能用 `or` 回退（0 会被误判）。"""
    return default if v is None else int(v)


def adb_shell(adb, serial, args, timeout=30):
    r = subprocess.run([adb, "-s", serial, "shell"] + args, capture_output=True, text=True,
                       timeout=timeout, encoding="utf-8", errors="replace")
    return r


def dbg_fire_and_forget(adb, serial, cmd):
    """发广播不等待结果（录音需并行触发声源）。"""
    subprocess.run([adb, "-s", serial, "shell",
                    f"am broadcast -a com.deskpet.eyes.CMD -p {PKG} --es cmd '{cmd}'"],
                   capture_output=True, timeout=30)


def full_cmd_record(name, ms=12000, source="vr"):
    return f"speaker record {ms} {name} {source}"


def dbg_wait_result(adb, serial, cmd, timeout=30.0, prev=None):
    """等待命令结果。prev 必须为「发送广播前」读取的 last_result 内容——
    若读取时机在广播之后，快命令（<2s）的结果可能被当作 prev 而永远等不到变化（竞态超时）。"""
    if prev is None:
        prev = p5._read_result(adb, serial)
    deadline = time.time() + timeout
    while time.time() < deadline:
        out = p5._read_result(adb, serial)
        if out.startswith("{") and out != prev:
            try:
                wrap = json.loads(out)
                if wrap.get("cmd") == cmd:
                    res = wrap.get("result")
                    return json.loads(res) if isinstance(res, str) else res
            except Exception:
                pass
        time.sleep(0.3)
    return {"ok": False, "error": "timeout", "cmd": cmd}


def pull_wav(adb, serial, name, local_dir):
    os.makedirs(local_dir, exist_ok=True)
    remote = f"/sdcard/Android/data/{PKG}/files/vp/{name}"
    local = os.path.join(local_dir, name)
    r = subprocess.run([adb, "-s", serial, "pull", remote, local], capture_output=True, timeout=120)
    return local if os.path.exists(local) else None


# ---------------- 音频分析（离线，numpy 可选退化） ----------------

def analyze_wav(path, request_ts=None):
    import math
    try:
        import numpy as np
    except Exception:
        return {"error": "numpy_missing"}
    with wave.open(path, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0
    n = len(x)
    fl = sr // 50
    nf = n // fl
    fr = x[:nf * fl].reshape(nf, fl)
    rms = np.sqrt(np.mean(fr * fr, axis=1))
    db = 20 * np.log10(rms + 1e-12)
    nz = db[db > -100]
    floor_db = float(np.percentile(nz, 10)) if len(nz) else -100.0
    voiced = (np.max(np.abs(fr), axis=1) > 0.02) & (db > -50)
    vframes = int(voiced.sum())
    voice_ms = vframes * 20
    clip = float(np.mean(np.abs(x) > 0.999)) * 100
    zero = float(np.mean(rms == 0)) * 100
    return {
        "dur_ms": int(n / sr * 1000),
        "voice_ms": voice_ms,
        "floor_db": round(floor_db, 1),
        "voice_rms_db": round(float(20 * math.log10(np.sqrt(np.mean(fr[voiced] ** 2)) + 1e-12)), 1) if vframes else None,
        "peak": round(float(np.max(np.abs(x))), 4),
        "clip_pct": round(clip, 4),
        "zero_pct": round(zero, 1),
    }


def analyze_wav_delay(path, request_ms, pre_env_ms=300):
    """request_ms=发起播报请求时的 epoch ms；返回 请求→首个有效声 延迟 ms。"""
    import math
    import numpy as np
    with wave.open(path, "rb") as w:
        sr = w.getframerate()
        raw = w.readframes(w.getnframes())
    x = np.frombuffer(raw, dtype="<i2").astype(np.float64) / 32768.0
    fl = sr // 50
    nf = len(x) // fl
    fr = x[:nf * fl].reshape(nf, fl)
    rms = np.sqrt(np.mean(fr * fr, axis=1))
    voiced = (np.max(np.abs(fr), axis=1) > 0.02) & (20 * np.log10(rms + 1e-12) > -50)
    onsets = [i * 20 for i in range(nf) if voiced[i]]
    if not onsets:
        return None
    # 首个持续起音（连续≥3帧），跳过前 pre_env_ms 的零星噪声
    onset = None
    for i in range(nf):
        if i * 20 < pre_env_ms:
            continue
        if voiced[i] and i + 2 < nf and voiced[i + 1] and voiced[i + 2]:
            onset = i * 20
            break
    return onset


# ---------------- 临时 HTTP 音频服务（仅测试目录、LAN） ----------------

class HttpAudio:
    def __init__(self, directory, port=18799):
        self.directory = directory
        self.port = port
        self.hits = []
        self.server = None
        outer = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                return

            def do_GET(self):  # noqa: N802
                import urllib.parse
                # Phase 9.5.1 P0-1：URL 解码（S12A 拉流路径此前未解码，中文文件名 404）
                name = os.path.basename(urllib.parse.unquote(self.path.split("?")[0]))
                path = os.path.join(outer.directory, name)
                if not os.path.isfile(path):
                    outer.hits.append({"ts": int(time.time() * 1000), "file": name,
                                       "status": 404, "bytes": 0,
                                       "ua": (self.headers.get("User-Agent") or "")[:80],
                                       "peer": self.client_address[0]})
                    print(f"[HttpAudio] 404 {name}", flush=True)
                    self.send_response(404); self.end_headers(); return
                outer.hits.append({"ts": int(time.time() * 1000), "file": name,
                                   "status": 200, "bytes": os.path.getsize(path),
                                   "ua": (self.headers.get("User-Agent") or "")[:80],
                                   "peer": self.client_address[0]})
                print(f"[HttpAudio] 200 {name} {os.path.getsize(path)}B", flush=True)
                with open(path, "rb") as f:
                    data = f.read()
                self.send_response(200)
                self.send_header("Content-Type", "audio/wav")
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)

        self.server = ThreadingHTTPServer(("0.0.0.0", port), H)

    def start(self):
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def stop(self):
        try:
            self.server.shutdown(); self.server.server_close()
        except Exception:
            pass


def lan_ip():
    import socket
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("192.168.31.161", 80))
        return s.getsockname()[0]
    finally:
        s.close()


def make_tone(path, ms=4000):
    import math
    with wave.open(path, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(SR)
        frames = bytearray()
        for i in range(SR * ms // 1000):
            t = i / SR
            v = 0.5 * math.sin(2 * math.pi * (440 + 220 * math.sin(2 * math.pi * 2 * t)) * t)
            frames += struct.pack("<h", int(v * 32000))
        w.writeframes(bytes(frames))


# ---------------- 主流程 ----------------

def main():
    target = "vivo"
    skip_url = "--skip-url" in sys.argv
    skip_material = "--skip-material" in sys.argv
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    adb, serial = require_target(target, None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT_DIR, exist_ok=True)
    rec_dir = os.path.join(OUT_DIR, "p92_recordings")
    os.makedirs(rec_dir, exist_ok=True)

    # ---------- 1. 快照 ----------
    snap = {"bridge": xc.bridge_health(), "devices": None, "phone": {}}
    r = xc.mina("list")
    snap["devices"] = r.get("devices") if r.get("ok") else {"error": r.get("error")}
    st = p5.debug_cmd(adb, serial, "voice state", wait=8)
    snap["phone"]["state"] = st
    print("SNAPSHOT " + json.dumps(snap, ensure_ascii=False)[:600], flush=True)

    online = [d for d in (snap["devices"] or []) if str(d.get("presence")).lower() == "online" and d.get("volume") is not None]
    check("A0 两台在线音箱发现", len(online) == 2, snap["devices"])
    orig_volume = {d["did_tail"]: d.get("volume") for d in online}

    restored = {"phone": False, "volume": set()}
    try:
        # ---------- 2. 隔离（防污染：不触发真实会话/记忆/声纹） ----------
        p5.debug_cmd(adb, serial, "voice stop", wait=8)
        r1 = p5.debug_cmd(adb, serial, "voice desktop off", wait=8)
        r2 = p5.debug_cmd(adb, serial, "wake off", wait=8)
        check("A1 会话暂停+桌面监听关闭+唤醒关闭", (r1 or {}).get("ok", True) and (r2 or {}).get("ok", True),
              {"desktop": r1, "wake": r2})

        # ---------- 3. 两台音箱 TTS 播报 + 手机录音 ----------
        tts_report = {}
        for ddev in online:
            tail = ddev["did_tail"]
            hw = ddev.get("hardware", tail)
            rv = xc.mina("volume", did_tail=tail, volume=TEST_VOLUME)
            check(f"B-{hw} 设置音量{TEST_VOLUME}", rv.get("ok", False), rv)
            entries = []
            for i, sentence in enumerate(SENTENCES):
                name = f"p92_{hw}_{i}.wav"
                full_cmd = full_cmd_record(name)
                dbg_fire_and_forget(adb, serial, full_cmd)
                time.sleep(1.2)  # 先录 1s+ 环境音
                req_ms = int(time.time() * 1000)
                if hw == "L15A" and i == 0:
                    rs = xc.bridge_say(sentence)  # 同时验证播报桥 /say 路径
                    path_note = "bridge"
                else:
                    rs = xc.mina("tts", did_tail=tail, text=sentence)
                    path_note = "mina_ctl"
                time.sleep(12.5)  # 等录音完成
                rec = dbg_wait_result(adb, serial, full_cmd, timeout=20)
                local = pull_wav(adb, serial, name, rec_dir)
                entry = {"sentence": sentence, "say": {k: rs.get(k) for k in ("ok", "result", "error", "ms")},
                         "record": {k: rec.get(k) for k in ("ok", "rms_dbfs", "peak", "captured_ms")},
                         "path": path_note}
                if local:
                    a = analyze_wav(local)
                    a["delay_ms"] = analyze_wav_delay(local, req_ms)
                    entry["audio"] = a
                    entry["file"] = local
                entries.append(entry)
                print(f"  B-{hw}[{i}] {json.dumps(entry, ensure_ascii=False)[:320]}", flush=True)
                time.sleep(2.5)  # 间隔，避免高频
            rv2 = xc.mina("volume", did_tail=tail, volume=vol_or_default(orig_volume.get(tail)))
            restored["volume"].add(tail)
            check(f"B-{hw} 恢复音量{orig_volume.get(tail)}", rv2.get("ok", False), rv2)
            tts_report[hw] = entries

        # ---------- 4. URL 播放能力 ----------
        url_report = {}
        if not skip_url:
            os.makedirs(HTTP_DIR, exist_ok=True)
            tone = os.path.join(HTTP_DIR, "p92_tone.wav")
            make_tone(tone)
            http = HttpAudio(HTTP_DIR)
            http.start()
            try:
                ip = lan_ip()
                for ddev in online:
                    tail = ddev["did_tail"]; hw = ddev.get("hardware", tail)
                    # Review-1 修复：URL 播放前显式恢复测试音量（TTS 阶段后音量已被还原）
                    xc.mina("volume", did_tail=tail, volume=TEST_VOLUME)
                    time.sleep(0.4)
                    name = f"p92_url_{hw}.wav"
                    full_cmd = full_cmd_record(name, ms=10000)
                    dbg_fire_and_forget(adb, serial, full_cmd)
                    time.sleep(1.2)
                    req_ms = int(time.time() * 1000)
                    hits_before = len(http.hits)
                    ru = xc.mina("play_url", did_tail=tail, url=f"http://{ip}:18799/p92_tone.wav")
                    time.sleep(10.5)
                    rec = dbg_wait_result(adb, serial, full_cmd, timeout=20)
                    local = pull_wav(adb, serial, name, rec_dir)
                    pulled = http.hits[hits_before:]
                    entry = {"play_url": {k: ru.get(k) for k in ("ok", "result", "error", "ms")},
                             "http_pulls": pulled, "record": {k: rec.get(k) for k in ("ok", "rms_dbfs", "peak")}}
                    if local:
                        a = analyze_wav(local)
                        a["delay_ms"] = analyze_wav_delay(local, req_ms)
                        entry["audio"] = a
                    url_report[hw] = entry
                    print(f"  URL-{hw} {json.dumps(entry, ensure_ascii=False)[:320]}", flush=True)
                    xc.mina("stop", did_tail=tail)
                    time.sleep(2)
            finally:
                http.stop()

        # ---------- 5. 本人素材 LAN 播放（最佳音箱） ----------
        material_report = []
        if not skip_material and os.path.isdir(MATERIAL):
            # 选源：TTS 录音中 voice_rms 较高且 delay 稳定者
            best_hw = None
            best_score = -1e9
            for hw, entries in tts_report.items():
                vals = [e.get("audio", {}).get("voice_rms_db") or -99 for e in entries]
                if vals:
                    score = sum(vals) / len(vals)
                    if score > best_score:
                        best_score, best_hw = score, hw
            tail = next(d["did_tail"] for d in online if d.get("hardware") == best_hw)
            os.makedirs(HTTP_DIR, exist_ok=True)
            files = [f for f in sorted(os.listdir(MATERIAL)) if f.endswith(".wav")][:2]
            http = HttpAudio(HTTP_DIR)
            http.start()
            try:
                import shutil
                for f in files:
                    shutil.copy2(os.path.join(MATERIAL, f), os.path.join(HTTP_DIR, f))
                ip = lan_ip()
                for f in files:
                    name = f"p92_mat_{f}"
                    full_cmd = full_cmd_record(name)
                    dbg_fire_and_forget(adb, serial, full_cmd)
                    time.sleep(1.2)
                    ru = xc.mina("play_url", did_tail=tail, url=f"http://{ip}:18799/{f}")
                    time.sleep(12.5)
                    rec = dbg_wait_result(adb, serial, full_cmd, timeout=20)
                    local = pull_wav(adb, serial, name, rec_dir)
                    entry = {"material": f, "play_url": {k: ru.get(k) for k in ("ok", "result", "error")},
                             "record": {k: rec.get(k) for k in ("ok", "rms_dbfs", "peak")}}
                    if local:
                        entry["audio"] = analyze_wav(local)
                    material_report.append(entry)
                    print(f"  MAT {json.dumps(entry, ensure_ascii=False)[:300]}", flush=True)
                    time.sleep(2)
            finally:
                http.stop()

        # ---------- 6. 汇总分析 ----------
        summary = {"tts": tts_report, "url": url_report, "material": material_report}
        io_path = os.path.join(OUT_DIR, "p92_report.json")
        with open(io_path, "w", encoding="utf-8") as fp:
            json.dump({"snapshot": snap, **summary}, fp, ensure_ascii=False, indent=1)
        print("REPORT " + io_path, flush=True)

    finally:
        # ---------- 7. 恢复（回读实际状态，不只信命令返回值） ----------
        try:
            for tail, vol in orig_volume.items():
                if tail not in restored["volume"]:
                    xc.mina("volume", did_tail=tail, volume=vol_or_default(vol))
            p5.debug_cmd(adb, serial, "voice stop", wait=8)
            p5.debug_cmd(adb, serial, "voice desktop on", wait=8)
            p5.debug_cmd(adb, serial, "wake on", wait=8)
            restored["phone"] = True
        finally:
            vols = {d["did_tail"]: d.get("volume") for d in
                    ((xc.mina("list").get("devices")) or [])}
            st2 = p5.debug_cmd(adb, serial, "voice state", wait=8)
            sess2 = (st2 or {}).get("session", {})
            ok = (sess2.get("desktop_mode") is True) and (sess2.get("state") in ("IDLE", "LOCAL_LISTENING"))
            print("RESTORED " + json.dumps({"phone": restored["phone"], "desktop_mode": sess2.get("desktop_mode"),
                                            "state": sess2.get("state"), "volumes": vols, "verify": ok},
                                           ensure_ascii=False)[:400], flush=True)

    passed = sum(1 for r in RESULTS if r["pass"])
    print(f"\n==== P9.2.0 RESULT {passed}/{len(RESULTS)} PASS ====")
    with open(os.path.join(OUT_DIR, "p92_checks.json"), "w", encoding="utf-8") as fp:
        json.dump(RESULTS, fp, ensure_ascii=False, indent=1)
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
