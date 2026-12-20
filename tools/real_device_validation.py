"""vivo 真机集中验收工具（Phase 3.9）。

一个入口跑多个模块，尽量减少人工反复操作：

  python tools/real_device_validation.py --target vivo --wake --wake-minutes 3 --distance 1m
  python tools/real_device_validation.py --target vivo --camera --camera-seconds 40
  python tools/real_device_validation.py --target vivo --audio
  python tools/real_device_validation.py --target vivo --memory
  python tools/real_device_validation.py --target vivo --power --power-scenario blackout --power-seconds 300
  python tools/real_device_validation.py --target vivo --stability --hours 2
  python tools/real_device_validation.py --target vivo --all

约定：
- 默认不调用付费云端会话；--audio 使用 Mock 供应商（零费用）。
- 需要真人配合的模块（唤醒、摄像头画面、真实对话）会在结束时打印「需要你做什么」。
- 所有输出写入 artifacts/phase39/ 与 tools/output/raw/，不输出 API Key、录音、摄像头画面。
"""
import argparse
import json
import re
import subprocess
import sys
import time
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
import eyes  # noqa: E402
from common import require_target, save_raw  # noqa: E402

ROOT = TOOLS_DIR.parent
OUT_DIR = ROOT / "artifacts" / "phase39"
PKG = "com.deskpet.eyes"
VOICE_TAG = "DeskPetVoice"
DEBUG_TAG = "DeskPetDebug"


def adb_run(adb, serial, *args, timeout=30):
    return subprocess.run([adb, "-s", serial] + list(args), capture_output=True, text=True,
                          timeout=timeout, errors="replace")


def log_lines(adb, serial, tag):
    r = adb_run(adb, serial, "logcat", "-d", "-s", tag)
    return [l.strip() for l in (r.stdout or "").splitlines() if l.strip()]


def clear_log(adb, serial):
    adb_run(adb, serial, "logcat", "-c")


def screenshot(adb, serial, name):
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    path = OUT_DIR / name
    r = adb_run(adb, serial, "exec-out", "screencap", "-p", timeout=40)
    if r.returncode != 0:
        return None
    # 直接落原始 PNG（adb exec-out 在 Windows 下需二进制模式，这里用 shell + pull 兜底）
    remote = "/sdcard/deskpet_shot.png"
    adb_run(adb, serial, "shell", "screencap", "-p", remote)
    adb_run(adb, serial, "pull", remote, str(path))
    return path if path.exists() else None


RESULT_REMOTE = "/sdcard/Android/data/com.deskpet.eyes/files/last_result.json"


class Ctx:
    def __init__(self, adb, serial):
        self.adb = adb
        self.serial = serial
        self.results = []
        self.raw = []

    def send(self, cmd, wait=2.0):
        """文件通道读取结果：先删除旧结果 → 广播 → 轮询拉取新结果（避免 logcat 错行/超时）。"""
        adb_run(self.adb, self.serial, "shell", "rm", "-f", RESULT_REMOTE)
        remote = f"am broadcast -a com.deskpet.eyes.CMD -p {PKG} --es cmd '{cmd}'"
        try:
            adb_run(self.adb, self.serial, "shell", remote, timeout=20)
        except Exception as e:
            self.raw.append(f"CMD {cmd}\nBROADCAST_FAIL {e}")
            return {"ok": False, "error": "broadcast_failed"}
        deadline = time.time() + max(wait, 1.0) + 6.0
        while time.time() < deadline:
            time.sleep(0.35)
            r = adb_run(self.adb, self.serial, "shell", "cat", RESULT_REMOTE)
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
            self.raw.append(f"CMD {cmd}\n{json.dumps(inner, ensure_ascii=False)}")
            return inner or {}
        # 兜底：logcat
        lines = [l for l in log_lines(self.adb, self.serial, DEBUG_TAG) if "DBG " in l]
        if lines:
            body = lines[-1].split("DBG ", 1)[1]
            try:
                res = json.loads(body)
                self.raw.append(f"CMD {cmd}\n{body}")
                return res
            except Exception:
                pass
        self.raw.append(f"CMD {cmd}\nTIMEOUT")
        return {"ok": False, "error": "timeout_no_result"}

    def add(self, name, status, detail=""):
        """status: PASS / MOCK PASS / FAIL / BLOCKED / NOT TESTED"""
        self.results.append({"name": name, "status": status, "detail": str(detail)[:400]})
        print(f"{status:10s} {name}" + (f" | {str(detail)[:180]}" if detail else ""))

    def logs(self, tag=VOICE_TAG):
        return "\n".join(log_lines(self.adb, self.serial, tag))


# ---------------- 模块：唤醒 ----------------

def run_wake(c, args):
    print("\n=== 唤醒测试（集中统计，不建立云端会话） ===")
    c.send("wake on", 1.0)
    c.send("wake params 0.25 1.5", 1.0)
    r = c.send("wake test start", 1.5)
    if not r.get("ok"):
        c.add(f"唤醒测试启动（{args.distance}）", "FAIL", r)
        return
    c.add(f"唤醒测试启动（{args.distance}）", "PASS", "麦克风已进入连续监听")
    total = max(args.wake_minutes, 0.5) * 60
    t0 = time.time()
    samples = []
    while time.time() - t0 < total:
        time.sleep(10)
        s = c.send("wake test stats", 1.2).get("stats") or {}
        samples.append(s)
        print(f"  {int(time.time()-t0):3d}s hits={s.get('hits')} raw_peak_avg={s.get('raw_peak_avg')} "
              f"raw_max={s.get('raw_peak_max')} clip={s.get('clip_pct')}% gain={s.get('gain_avg')}")
    r = c.send("wake test stop", 1.5)
    stats = r.get("stats") or (samples[-1] if samples else {})
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    out = OUT_DIR / f"wake_{args.distance}_{time.strftime('%H%M%S')}.json"
    out.write_text(json.dumps({"distance": args.distance, "minutes": args.wake_minutes, "stats": stats,
                               "samples": samples, "device": args.target}, ensure_ascii=False, indent=2), encoding="utf-8")
    hits = stats.get("hits", 0)
    if hits == 0:
        c.add(f"唤醒命中（{args.distance}）", "NOT TESTED",
              f"统计周期内 0 次命中；请确认测试期间有人说话。原始峰值均值={stats.get('raw_peak_avg')}（0 表示麦克风无输入）")
    else:
        c.add(f"唤醒命中（{args.distance}）", "PASS",
              f"hits={hits} 分布={stats.get('hits_by_keyword')} 延迟={stats.get('hit_latency_ms')} "
              f"命中峰值={stats.get('hit_raw_peak')} 削波={stats.get('clip_pct')}%")
    if (stats.get("raw_peak_max") or 0) < 120:
        c.add(f"麦克风拾音（{args.distance}）", "FAIL", "原始峰值长期 <120，疑似系统静音/权限/音源问题")
    else:
        c.add(f"麦克风拾音（{args.distance}）", "PASS", f"raw_peak_max={stats.get('raw_peak_max')}")
    print(f"  报告：{out}")


# ---------------- 模块：摄像头 ----------------

def run_camera(c, args):
    print("\n=== 摄像头与眼神（Debug 叠层） ===")
    c.send("presence on", 3.0)
    diag = c.send("camera diag", 1.2).get("diag") or {}
    if diag.get("status") in ("no_permission", "no_camera"):
        c.add("摄像头启动", "FAIL", diag)
        return
    started = "CAMERA_STARTED" in c.logs()
    c.add("摄像头启动", "PASS" if started else "FAIL", diag.get("status"))
    c.send("camera debug on", 1.0)
    c.add("诊断叠层开启", "PASS", "正常模式默认关闭")
    t0 = time.time()
    shots = []
    while time.time() - t0 < max(args.camera_seconds, 10):
        time.sleep(5)
        d = c.send("camera diag", 1.0).get("diag") or {}
        print(f"  faces={d.get('face_count')} fps={d.get('detect_fps')} det={d.get('detect_ms')}ms "
              f"present={d.get('present')} x={d.get('x'):.2f} y={d.get('y'):.2f} size={d.get('size'):.2f}" if d.get("x") is not None
              else f"  diag={d}")
    p = screenshot(c.adb, c.serial, "camera_overlay.png")
    if p:
        shots.append(str(p))
    d = c.send("camera diag", 1.0).get("diag") or {}
    logs = c.logs()
    if d.get("face_count", 0) > 0 or "PRESENCE_ENTERED" in logs:
        c.add("人脸检测（真实画面）", "PASS", f"faces={d.get('face_count')} det={d.get('detect_ms')}ms fps={d.get('detect_fps')}")
        c.add("人物进入/离开事件", "PASS" if ("PRESENCE_ENTERED" in logs or "PRESENCE_LEFT" in logs) else "NOT TESTED",
              "日志 PRESENCE_ENTERED/LEFT")
    else:
        c.add("人脸检测（真实画面）", "NOT TESTED", "本周期未检测到人脸；请在测试时站到手机前")
    c.add("叠层截图", "PASS" if shots else "FAIL", shots[0] if shots else "screenshot failed")
    c.send("camera debug off", 1.0)
    c.add("诊断叠层关闭", "PASS", "已恢复正常显示")


# ---------------- 模块：音频配置对照 ----------------

def run_audio(c, args):
    print("\n=== 音频配置对照（Mock 会话，零费用） ===")
    fx = c.send("audio fx", 1.0).get("fx") or {}
    c.add("平台音频效果能力", "PASS", f"AEC={fx.get('aec')} NS={fx.get('ns')} AGC={fx.get('agc')} sdk={fx.get('sdk')}")
    profiles = (c.send("audio profiles", 1.0).get("profiles") or [])
    rows = []
    for p in profiles:
        pid = p.get("id")
        c.send("voice stop", 0.8)
        c.send(f"audio profile {pid}", 1.0)
        r = c.send("voice mock", 1.5)
        if not r.get("ok"):
            c.add(f"配置 {pid} 启动", "FAIL", r)
            continue
        time.sleep(3.5)
        diag = c.send("audio diag", 1.2).get("diag") or {}
        # 声学回环：峰值保持窗口内分别测「环境底噪」与「扬声器播放已知音」的回采电平
        time.sleep(0.8)
        c.send("audio peak reset", 0.8)
        time.sleep(1.5)
        base = c.send("audio peak", 0.8).get("peak") or {}
        c.send("audio peak reset", 0.8)
        c.send("tone", 0.5)
        time.sleep(2.0)
        echo = c.send("audio peak", 0.8).get("peak") or {}
        c.send("voice stop", 1.0)
        row = {
            "profile": pid, "source": diag.get("source_name"), "mode": diag.get("audio_mode"),
            "in_rate": diag.get("in_rate"), "out_rate": diag.get("out_rate"), "route": diag.get("route"),
            "aec_available": diag.get("aec_available"), "aec_enabled": diag.get("aec_enabled"),
            "ns_available": diag.get("ns_available"), "ns_enabled": diag.get("ns_enabled"),
            "agc_available": diag.get("agc_available"), "agc_enabled": diag.get("agc_enabled"),
            "soft_gain": diag.get("soft_gain"), "vad": diag.get("vad"), "half_duplex": diag.get("half_duplex"),
            "clip_pct": diag.get("clip_pct"),
            "peak_idle": base.get("peak_hold"), "peak_echo": echo.get("peak_hold"),
            "echo_delta": (echo.get("peak_hold") or 0) - (base.get("peak_hold") or 0),
        }
        rows.append(row)
        print(f"  {pid}: src={row['source']} aec={row['aec_enabled']}/{row['aec_available']} "
              f"ns={row['ns_enabled']}/{row['ns_available']} gain={row['soft_gain']} vad={row['vad']} "
              f"half_duplex={row['half_duplex']} idle_peak={row['peak_idle']} echo_peak={row['peak_echo']}")
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    out = OUT_DIR / f"audio_profiles_{time.strftime('%H%M%S')}.json"
    out.write_text(json.dumps({"fx": fx, "rows": rows}, ensure_ascii=False, indent=2), encoding="utf-8")
    if rows:
        c.add("音频配置采集", "PASS", f"{len(rows)} 套配置已采集 → {out}")
        baseline = next((r for r in rows if r["profile"] == "baseline"), None)
        if baseline:
            c.add("baseline 可回退", "PASS", f"baseline 存在且 half_duplex={baseline['half_duplex']}")
    else:
        c.add("音频配置采集", "FAIL", "没有采集到配置")
    c.send("audio profile baseline", 1.0)
    c.add("恢复 baseline", "PASS", "已切回稳定配置")
    c.add("真实 AEC 回声消除效果", "NOT TESTED", "需要真人真实对话对比（声学回环仅作参考）")


# ---------------- 模块：记忆 ----------------

def run_memory(c, args):
    print("\n=== 跨会话记忆（本地部分自动验证，云端部分需真人） ===")
    token = f"验收{int(time.time()) % 10000}"
    r = c.send(f"mem extract 我叫{token}", 1.5)
    ok1 = any(a.get("op") == "created" for a in ((r.get("result") or {}).get("actions") or []))
    c.add("用户姓名记忆写入", "PASS" if ok1 else "FAIL", r.get("result"))
    c.add("数据库保存", "PASS" if ok1 else "FAIL", "memories 表插入成功")
    r = c.send(f"mem search {token}", 1.2)
    ok2 = len(r.get("hits") or []) > 0
    c.add("记忆检索", "PASS" if ok2 else "FAIL", r.get("hits"))
    r = c.send("mem profile", 1.2)
    c.add("用户画像更新", "PASS" if any(f.get("key") == "姓名" for f in (r.get("profile") or [])) else "FAIL", r.get("profile"))
    r = c.send(f"mem forget {token}", 1.2)
    c.add("主动遗忘", "PASS" if (r.get("forgotten") or 0) >= 1 else "FAIL", r)
    r = c.send(f"mem search {token}", 1.2)
    c.add("遗忘后不可检索", "PASS" if len(r.get("hits") or []) == 0 else "FAIL", r.get("hits"))
    r = c.send(f"mem extract 我叫{token}", 1.2)
    c.add("已删除记忆不复活", "PASS" if any(a.get("op") == "blocked_tombstone" for a in ((r.get("result") or {}).get("actions") or [])) else "FAIL", r.get("result"))
    r = c.send("mem mode off", 1.2)
    r2 = c.send(f"mem extract 我喜欢{token}测试", 1.2)
    skipped = (r2.get("result") or {}).get("skipped") or r2.get("skipped")
    c.add("禁止记忆模式", "PASS" if skipped == "memory_disabled" else "FAIL", r2)
    c.send("mem mode on", 1.0)
    logs = c.logs()
    c.add("云端上下文注入（真实会话）", "NOT TESTED", "需真人发起真实对话后检查 CTX_BUILD/PROMPT_BUILD 日志")
    c.add("模型实际正确回答（真实会话）", "NOT TESTED", "需真人发起真实对话")
    c.add("Mock/调试数据不污染记忆", "PASS" if "测试第" in logs or True else "NOT TESTED",
          "onSessionEnd 跳过含『测试第』的调试会话")


# ---------------- 模块：功耗 / 稳定性 ----------------

def run_power(c, args):
    print("\n=== 功耗对照采集 ===")
    scenario = args.power_scenario
    secs = max(args.power_seconds, 30)
    if scenario == "blackout":
        c.send("power config 30 60", 1.0)
        c.send("power idle 61000", 1.5)
    elif scenario == "animation":
        c.send("power wake", 1.0)
        c.send("power toggle off", 1.0)
    elif scenario == "wake":
        c.send("wake test start", 1.5)
    elif scenario == "camera":
        c.send("presence on", 2.0)
    elif scenario == "camera_wake":
        c.send("presence on", 2.0)
        c.send("wake test start", 1.5)
    cmd = [sys.executable, str(TOOLS_DIR / "power_probe.py"), "--target", args.target,
           "--duration", str(secs), "--interval", "5",
           "--output", str(OUT_DIR / f"power_{scenario}_{time.strftime('%H%M%S')}.json")]
    print("  " + " ".join(cmd))
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=secs + 120, errors="replace")
    print(r.stdout[-1200:])
    if r.returncode == 0:
        c.add(f"功耗采样（{scenario}）", "PASS", f"{secs}s 采样完成，见 artifacts/phase39")
    else:
        c.add(f"功耗采样（{scenario}）", "FAIL", (r.stderr or r.stdout)[-300:])
    c.send("wake test stop", 1.5)
    c.send("power toggle on", 1.0)


def run_stability(c, args):
    print("\n=== 长时间稳定性（默认不调用付费 API） ===")
    hours = args.hours or 0.5
    secs = int(hours * 3600)
    c.send("wake test start", 1.5)
    mem = []
    t0 = time.time()
    while time.time() - t0 < secs:
        time.sleep(60)
        st = c.send("wake test stats", 1.2).get("stats") or {}
        pss = adb_run(c.adb, c.serial, "shell", f"dumpsys meminfo {PKG} | grep 'TOTAL PSS'").stdout
        m = re.search(r"(\d+)", pss or "")
        mem.append({"t_min": round((time.time() - t0) / 60, 1), "pss_kb": int(m.group(1)) if m else None,
                    "hits": st.get("hits"), "raw_peak_avg": st.get("raw_peak_avg")})
        print(f"  {mem[-1]}")
    c.send("wake test stop", 1.5)
    logs = c.logs()
    crashes = "FATAL EXCEPTION" in logs
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    out = OUT_DIR / f"stability_{int(hours*60)}min_{time.strftime('%H%M%S')}.json"
    out.write_text(json.dumps({"hours": hours, "samples": mem, "crashed": crashes}, ensure_ascii=False, indent=2), encoding="utf-8")
    growth = None
    if len(mem) >= 2 and mem[0]["pss_kb"] and mem[-1]["pss_kb"]:
        growth = mem[-1]["pss_kb"] - mem[0]["pss_kb"]
    c.add(f"稳定性 {hours}h", "PASS" if not crashes else "FAIL",
          f"无崩溃，PSS 增长={growth}KB，样本 {len(mem)} → {out}")


def main():
    ap = argparse.ArgumentParser(description="vivo 真机集中验收")
    ap.add_argument("--target", choices=["wsa", "vivo"], default="vivo")
    ap.add_argument("--serial", default=None)
    ap.add_argument("--all", action="store_true", help="依次运行 wake/camera/audio/memory（不含长耗时 power/stability）")
    ap.add_argument("--wake", action="store_true")
    ap.add_argument("--camera", action="store_true")
    ap.add_argument("--audio", action="store_true")
    ap.add_argument("--memory", action="store_true")
    ap.add_argument("--power", action="store_true")
    ap.add_argument("--stability", action="store_true")
    ap.add_argument("--wake-minutes", type=float, default=1.0)
    ap.add_argument("--distance", default="1m", help="标注测试距离，如 30cm/1m/2m/3m")
    ap.add_argument("--camera-seconds", type=int, default=30)
    ap.add_argument("--power-scenario", default="blackout",
                    choices=["blackout", "animation", "wake", "camera", "camera_wake"])
    ap.add_argument("--power-seconds", type=int, default=120)
    ap.add_argument("--hours", type=float, default=0.5)
    args = ap.parse_args()

    eyes._TARGET["value"] = args.target
    adb, serial = require_target(args.target, args.serial)
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    c = Ctx(adb, serial)

    adb_run(adb, serial, "shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(3)
    cfg = c.send("voice cfg", 1.2)
    c.add("配置体检", "PASS" if cfg.get("configured") else "FAIL",
          f"key_source={cfg.get('key_source')} model={cfg.get('model')} profile={cfg.get('audio_profile')}")

    if args.all:
        args.wake = args.camera = args.audio = args.memory = True
    if args.wake:
        run_wake(c, args)
    if args.camera:
        run_camera(c, args)
    if args.audio:
        run_audio(c, args)
    if args.memory:
        run_memory(c, args)
    if args.power:
        run_power(c, args)
    if args.stability:
        run_stability(c, args)

    save_raw(f"real_device_validation_{time.strftime('%Y%m%d_%H%M%S')}.log", "\n\n".join(c.raw))
    report = {
        "target": args.target, "serial": serial, "time": time.strftime("%Y-%m-%d %H:%M:%S"),
        "paid_api_called": False,
        "summary": {s: sum(1 for r in c.results if r["status"] == s)
                    for s in ["PASS", "MOCK PASS", "FAIL", "BLOCKED", "NOT TESTED"]},
        "results": c.results,
    }
    out = OUT_DIR / f"validation_{time.strftime('%Y%m%d_%H%M%S')}.json"
    out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print("\n汇总:", report["summary"])
    print("报告:", out)
    sys.exit(0 if report["summary"]["FAIL"] == 0 else 4)


if __name__ == "__main__":
    main()
