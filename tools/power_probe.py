"""功耗与运行指标采样（Phase 3.10 增强版）。

用法：
  python tools/power_probe.py --target vivo --scenario full --duration 300 --interval 5
  python tools/power_probe.py --target vivo --scenario wake_camera --duration 180
  python tools/power_probe.py --target vivo --manual --duration 120          # 不自动切场景（H 实时聊天）
  python tools/power_probe.py --target wsa --duration 30 --interval 2

自动场景（均零付费，不连接云端模型）：
  A baseline      原始手机待机基线（force-stop APP，固定亮度，屏幕常亮）
  B black_stop    APP 纯黑停帧（模拟黑屏/休眠，无动画无相机无麦克风）
  C animation     仅面部动画（无唤醒、无相机）
  D wake          仅本地语音唤醒（KWS 连续推理，测试模式不进云端）
  E camera        仅摄像头检测（无唤醒）
  F wake_camera   唤醒 + 摄像头
  G full          完整日常陪伴（唤醒 + 摄像头 + 自动休眠策略）
  H chat          实时聊天（需人工发起真实/或 Mock 会话；--manual 或 --scenario chat）

每轮采样：CPU 整机/APP、PSS、电池温度/电压/电流、电量、WakeLock、网络字节、渲染帧率、
摄像头采集/处理/推理帧率、KWS 推理耗时；无法准确测量的项目输出 null 并列入 UNKNOWN。
采样期间关闭摄像头诊断叠层与录屏；自动控制亮度与常亮，结束后恢复。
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
from common import require_target  # noqa: E402

PKG = "com.deskpet.eyes"
RESULT_REMOTE = "/sdcard/Android/data/com.deskpet.eyes/files/last_result.json"


def sh(adb, serial, cmd, timeout=15):
    try:
        r = subprocess.run([adb, "-s", serial, "shell", cmd], capture_output=True, text=True,
                           timeout=timeout, errors="replace")
        return r.stdout or ""
    except Exception:
        return ""


class Debug:
    """通过 last_result.json 文件通道发送 Debug 命令（避免 logcat 并发错行）。"""

    def __init__(self, adb, serial):
        self.adb = adb
        self.serial = serial

    def send(self, cmd, wait=1.5):
        sh(self.adb, self.serial, f"rm -f {RESULT_REMOTE}")
        remote = f"am broadcast -a com.deskpet.eyes.CMD -p {PKG} --es cmd '{cmd}'"
        try:
            sh(self.adb, self.serial, remote, timeout=20)
        except Exception:
            return {"ok": False, "error": "broadcast_failed"}
        deadline = time.time() + max(wait, 0.8) + 4.0
        while time.time() < deadline:
            time.sleep(0.25)
            txt = sh(self.adb, self.serial, f"cat {RESULT_REMOTE}", timeout=8).strip()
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
            return inner or {}
        return {"ok": False, "error": "timeout"}


def parse_battery(txt):
    """解析 dumpsys battery；vivo 字段与 AOSP 有差异，全部使用行首锚定避免误匹配
    （如 Max charging voltage / board temp status）。"""
    out = {}
    m = re.search(r"^\s*level:\s*(\d+)", txt, re.M)
    if m:
        out["level"] = int(m.group(1))
    m = re.search(r"^\s*temperature:\s*(-?\d+)", txt, re.M)
    if m:
        out["temp_c"] = round(int(m.group(1)) / 10.0, 1)
    m = re.search(r"^\s*voltage:\s*(\d+)", txt, re.M)
    if m:
        v = int(m.group(1))
        if v > 100000:  # 部分机型返回 µV
            v = v / 1000.0
        out["voltage_mv"] = v
    m = re.search(r"^\s*Charge counter:\s*(\d+)", txt, re.M)
    if m:
        out["charge_counter_ua_h"] = int(m.group(1))
    m = re.search(r"^\s*status:\s*(\d+)", txt, re.M)
    if m:
        out["status"] = int(m.group(1))
    m = re.search(r"^\s*plugged:\s*(\d+)", txt, re.M)
    if m:
        out["plugged"] = int(m.group(1))
    else:
        plugged = 0
        if re.search(r"^\s*AC powered:\s*true", txt, re.M | re.I):
            plugged |= 1
        if re.search(r"^\s*USB powered:\s*true", txt, re.M | re.I):
            plugged |= 2
        if re.search(r"^\s*Wireless powered:\s*true", txt, re.M | re.I):
            plugged |= 4
        out["plugged"] = plugged
    m = re.search(r"^\s*current now:\s*(-?\d+)", txt, re.M | re.I)
    if m:
        out["current_ma_sys"] = int(m.group(1)) / 1000.0
    return out


def read_current(adb, serial):
    """优先读 power_supply 节点（µA→mA），失败再尝试 dumpsys battery。返回 (mA, source)。"""
    for node in ("/sys/class/power_supply/battery/current_now",
                 "/sys/class/power_supply/Battery/current_now"):
        raw = sh(adb, serial, f"cat {node}").strip()
        if re.fullmatch(r"-?\d+", raw or ""):
            try:
                v = int(raw) / 1000.0
                return round(v, 1), node
            except Exception:
                pass
    return None, None


def cpu_total(adb, serial):
    out = sh(adb, serial, "cat /proc/stat | head -1")
    m = re.match(r"cpu\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)", out or "")
    if not m:
        return None
    vals = [int(x) for x in m.groups()]
    idle = vals[3] + vals[4]
    return sum(vals), idle


def app_cpu_pct(adb, serial, pkg):
    out = sh(adb, serial, "dumpsys cpuinfo")
    for line in (out or "").splitlines():
        if pkg in line:
            m = re.search(r"^\s*([\d.]+)%\s+\d+/" + re.escape(pkg), line)
            if m:
                return float(m.group(1))
    return None


def net_total(adb, serial):
    out = sh(adb, serial, "cat /proc/net/dev")
    total = 0
    for line in (out or "").splitlines():
        if ":" in line:
            parts = line.split(":", 1)[1].split()
            if len(parts) >= 9:
                try:
                    total += int(parts[0]) + int(parts[8])
                except Exception:
                    pass
    return total


def app_mem_pss(adb, serial, pkg):
    out = sh(adb, serial, f"dumpsys meminfo {pkg}")
    m = re.search(r"TOTAL PSS:\s*(\d+)", out) or re.search(r"TOTAL\s+(\d+)", out)
    return int(m.group(1)) if m else None


def gfx_frames(adb, serial, pkg):
    out = sh(adb, serial, f"dumpsys gfxinfo {pkg}")
    m = re.search(r"Total frames rendered:\s*(\d+)", out)
    return int(m.group(1)) if m else None


def wake_locks(adb, serial, pkg):
    out = sh(adb, serial, "dumpsys power | grep -i -E 'wake lock|mWakefulness'")
    lines = [l.strip() for l in (out or "").splitlines() if l.strip()]
    app_lines = [l for l in lines if pkg in l]
    wakefulness = next((l for l in lines if "mWakefulness" in l), "")
    return len(app_lines), (wakefulness + " | " + " ; ".join(app_lines))[:300]


def read_screen_settings(adb, serial):
    def get(cmd):
        return sh(adb, serial, cmd).strip()
    return {
        "brightness": get("settings get system screen_brightness"),
        "mode": get("settings get system screen_brightness_mode"),
        "timeout": get("settings get system screen_off_timeout"),
        "stayon": get("settings get global stay_on_while_plugged_in"),
    }


def harden_screen(adb, serial, brightness=64):
    """固定亮度、延长灭屏、保持常亮（仅测试期间），返回原始值用于恢复。"""
    orig = read_screen_settings(adb, serial)
    sh(adb, serial, f"settings put system screen_brightness_mode 0")
    sh(adb, serial, f"settings put system screen_brightness {brightness}")
    sh(adb, serial, "settings put system screen_off_timeout 1800000")
    sh(adb, serial, "settings put global stay_on_while_plugged_in 7")
    sh(adb, serial, "svc power stayon true")
    sh(adb, serial, "input keyevent KEYCODE_WAKEUP")
    time.sleep(0.5)
    sh(adb, serial, "wm dismiss-keyguard")
    return orig


def restore_screen(adb, serial, orig):
    if not orig:
        return
    try:
        if orig.get("mode") not in ("", "null", "None"):
            sh(adb, serial, f"settings put system screen_brightness_mode {orig['mode']}")
        if orig.get("brightness") not in ("", "null", "None"):
            sh(adb, serial, f"settings put system screen_brightness {orig['brightness']}")
        if orig.get("timeout") not in ("", "null", "None"):
            sh(adb, serial, f"settings put system screen_off_timeout {orig['timeout']}")
        if orig.get("stayon") not in ("", "null", "None"):
            sh(adb, serial, f"settings put global stay_on_while_plugged_in {orig['stayon']}")
        else:
            sh(adb, serial, "settings delete global stay_on_while_plugged_in")
        sh(adb, serial, "svc power stayon false")
    except Exception:
        pass


def setup_scenario(db, adb, serial, scenario):
    """根据场景切换 APP 状态（全部零付费）。返回清理动作描述。"""
    s = scenario.lower()
    if s in ("a", "baseline"):
        sh(adb, serial, f"am force-stop {PKG}")
        time.sleep(1.0)
        return "baseline"
    # 下面是需要 APP 前台的场景：先确保前台、关闭诊断叠层、从休眠状态唤醒
    sh(adb, serial, f"am start -n {PKG}/.MainActivity")
    time.sleep(2.5)
    db.send("camera debug off", 0.8)
    db.send("voice stop", 0.8)
    db.send("power wake", 0.8)
    if s in ("b", "black_stop"):
        db.send("wake off", 1.0)
        db.send("presence off", 1.2)
        db.send("power toggle on", 1.0)
        db.send("power config 1 2", 1.0)
        db.send("camera debug off", 0.8)
        db.send("power idle 8000", 1.2)
        time.sleep(1.0)
        return "black_stop"
    if s in ("c", "animation"):
        db.send("wake off", 1.0)
        db.send("presence off", 1.2)
        db.send("power toggle off", 1.0)
        db.send("power wake", 1.0)
        return "animation"
    if s in ("d", "wake", "wake_only"):
        db.send("presence off", 1.2)
        db.send("power toggle off", 1.0)
        db.send("wake test start 0 power_d low", 1.2)
        return "wake"
    if s in ("e", "camera", "camera_only"):
        db.send("wake off", 1.0)
        db.send("power toggle off", 1.0)
        db.send("presence on", 1.5)
        return "camera"
    if s in ("f", "wake_camera"):
        db.send("power toggle off", 1.0)
        db.send("presence on", 1.5)
        db.send("wake test start 0 power_f low", 1.2)
        return "wake_camera"
    if s in ("g", "full"):
        db.send("power toggle on", 1.0)
        db.send("power config 30 60", 1.0)
        db.send("presence on", 1.5)
        db.send("wake test start 0 power_g low", 1.2)
        return "full"
    if s in ("h", "chat", "manual"):
        return "manual_chat"
    return "manual"


def cleanup_scenario(db, scenario):
    s = scenario.lower()
    if s in ("a", "baseline"):
        return
    db.send("wake test stop", 1.2)
    db.send("presence off", 1.2)
    db.send("power toggle on", 1.0)
    db.send("power wake", 1.0)
    db.send("power config 30 60", 1.0)
    db.send("camera debug off", 0.8)


def collect_diag(db, scenario):
    s = scenario.lower()
    diag = {}
    if s in ("b", "black_stop", "c", "animation", "d", "wake", "wake_only", "e", "camera",
             "camera_only", "f", "wake_camera", "g", "full", "h", "chat", "manual"):
        try:
            d = db.send("camera diag", 0.8).get("diag") or {}
            diag["camera"] = {
                "status": d.get("status"), "state": d.get("camera_state"), "open": d.get("camera_open"),
                "present": d.get("present"), "moving": d.get("moving"),
                "detect_fps": d.get("detect_fps"), "target_fps": d.get("target_fps"),
                "arrive_fps": d.get("arrive_fps"), "process_fps": d.get("process_fps"),
                "arrived": d.get("arrived"), "processed": d.get("processed"), "dropped": d.get("dropped"),
                "frame": d.get("frame"), "detect_ms": d.get("detect_ms"),
            }
            w = db.send("wake test stats", 0.8).get("stats") or {}
            diag["wake"] = {
                "running": w.get("running"), "frames": w.get("frames"), "hits": w.get("hits"),
                "kws_avg_ms": (w.get("kws_infer") or {}).get("avg_ms"),
                "kws_max_ms": (w.get("kws_infer") or {}).get("max_ms"),
            }
        except Exception:
            pass
    return diag


def main():
    ap = argparse.ArgumentParser(description="DeskPet 功耗/运行指标采样（Phase 3.10）")
    ap.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    ap.add_argument("--serial", default=None)
    ap.add_argument("--duration", type=int, default=60)
    ap.add_argument("--interval", type=int, default=5)
    ap.add_argument("--package", default=PKG)
    ap.add_argument("--scenario", default="manual",
                    help="A/B/C/D/E/F/G/H 或 baseline/black_stop/animation/wake/camera/wake_camera/full/chat/manual")
    ap.add_argument("--manual", action="store_true", help="不自动切换场景（用于 H 实时聊天）")
    ap.add_argument("--no-screen-control", action="store_true", help="不修改亮度/常亮设置")
    ap.add_argument("--brightness", type=int, default=64)
    ap.add_argument("--output", default=None)
    args = ap.parse_args()
    adb, serial = require_target(args.target, args.serial)
    db = Debug(adb, serial)

    scenario = "manual" if args.manual else args.scenario
    orig_screen = None
    if not args.no_screen_control and args.target == "vivo":
        orig_screen = harden_screen(adb, serial, args.brightness)
    if not args.manual:
        mode = setup_scenario(db, adb, serial, scenario)
        if mode == "manual_chat":
            st = db.send("voice state", 1.0).get("session") or {}
            if not st.get("state") or st.get("state") in ("IDLE", "LOCAL_LISTENING", "PRIVACY", "SLEEPING"):
                print("NOT_ACTIVE：当前没有进行中的语音会话；H 场景请先由用户主动发起真实/Mock 会话，或加 --manual 在会话中采样")
                restore_screen(adb, serial, orig_screen)
                sys.exit(3)
        time.sleep(1.5)

    samples = []
    t0 = time.time()
    prev_cpu = cpu_total(adb, serial)
    prev_net = net_total(adb, serial)
    prev_frames = gfx_frames(adb, serial, args.package)
    prev_wake_frames = None
    prev_t = t0
    while time.time() - t0 < args.duration:
        time.sleep(args.interval)
        now = time.time()
        dt = max(now - prev_t, 0.1)
        bat = parse_battery(sh(adb, serial, "dumpsys battery"))
        cur_ma, cur_src = read_current(adb, serial)
        cpu = cpu_total(adb, serial)
        cpu_pct = None
        if cpu and prev_cpu and (cpu[0] - prev_cpu[0]) > 0:
            dtotal = cpu[0] - prev_cpu[0]
            didle = cpu[1] - prev_cpu[1]
            cpu_pct = round((1 - didle / dtotal) * 100, 1)
        net = net_total(adb, serial)
        net_delta = None
        if net is not None and prev_net is not None:
            d = net - prev_net
            # 过滤网卡计数重置/回绕造成的异常大跳变（>100MB/采样周期）
            if 0 <= d <= 100 * 1024 * 1024:
                net_delta = d
        frames = gfx_frames(adb, serial, args.package)
        fps = None
        if frames is not None and prev_frames is not None and frames >= prev_frames:
            fps = round((frames - prev_frames) / dt, 1)
        wl, wl_raw = wake_locks(adb, serial, args.package)
        diag = collect_diag(db, scenario)
        wake_frames = ((diag.get("wake") or {}).get("frames"))
        kws_rate = None
        if isinstance(wake_frames, (int, float)) and prev_wake_frames is not None and wake_frames >= prev_wake_frames:
            kws_rate = round((wake_frames - prev_wake_frames) / dt, 2)
        if isinstance(wake_frames, (int, float)):
            prev_wake_frames = wake_frames
        sample = {
            "t": round(now - t0, 1),
            "battery": bat,
            "current_ma": cur_ma,
            "current_source": cur_src,
            "cpu_pct": cpu_pct,
            "app_cpu_pct": app_cpu_pct(adb, serial, args.package),
            "pss_kb": app_mem_pss(adb, serial, args.package),
            "net_bytes_delta": net_delta,
            "fps": fps,
            "wake_lock_lines": wl,
            "wake_lock_raw": wl_raw,
            "diag": diag,
            "kws_frames_per_sec": kws_rate,
        }
        samples.append(sample)
        print(json.dumps(sample, ensure_ascii=False))
        prev_cpu, prev_net, prev_frames, prev_t = cpu, net, frames, now

    if not args.manual:
        cleanup_scenario(db, scenario)
    restore_screen(adb, serial, orig_screen)

    def vals(getter):
        out = []
        for s in samples:
            try:
                v = getter(s)
            except Exception:
                v = None
            if isinstance(v, (int, float)):
                out.append(v)
        return out

    def avg(v):
        return round(sum(v) / len(v), 2) if v else None

    levels = vals(lambda s: s["battery"].get("level"))
    temps = vals(lambda s: s["battery"].get("temp_c"))
    volts = vals(lambda s: s["battery"].get("voltage_mv"))
    curs = vals(lambda s: s["current_ma"])
    cpu_v = vals(lambda s: s["cpu_pct"])
    app_cpu_v = vals(lambda s: s["app_cpu_pct"])
    pss_v = vals(lambda s: s["pss_kb"])
    net_v = vals(lambda s: s["net_bytes_delta"])
    fps_v = vals(lambda s: s["fps"])
    cam_fps_v = vals(lambda s: (s["diag"].get("camera") or {}).get("detect_fps"))
    cam_arr_v = vals(lambda s: (s["diag"].get("camera") or {}).get("arrive_fps"))
    cam_proc_v = vals(lambda s: (s["diag"].get("camera") or {}).get("process_fps"))
    kws_ms_v = vals(lambda s: (s["diag"].get("wake") or {}).get("kws_avg_ms"))
    kws_rate_v = vals(lambda s: s.get("kws_frames_per_sec"))
    unknown = []
    if not curs:
        unknown.append("battery_current_ma")
    if not app_cpu_v:
        unknown.append("app_cpu_pct")
    if not net_v:
        unknown.append("network_bytes")
    unknown.append("app_network_bytes(仅整机,无按应用统计)")
    if scenario.lower() in ("e", "camera", "camera_only", "f", "wake_camera", "g", "full"):
        if not cam_fps_v:
            unknown.append("camera_detect_fps")
    summary = {
        "target": args.target, "serial": serial, "package": args.package,
        "scenario": scenario, "paid_api_called": False,
        "duration_s": args.duration, "interval_s": args.interval, "samples": len(samples),
        "screen_controlled": orig_screen is not None,
        "battery_plugged": samples[-1]["battery"].get("plugged") if samples else None,
        "battery_status": samples[-1]["battery"].get("status") if samples else None,
        "battery_level_start": levels[0] if levels else None,
        "battery_level_end": levels[-1] if levels else None,
        "battery_drain_pct": (levels[0] - levels[-1]) if len(levels) >= 2 else None,
        "battery_temp_c_avg": avg(temps), "battery_temp_c_max": max(temps) if temps else None,
        "battery_temp_c_start": temps[0] if temps else None,
        "voltage_mv_avg": avg(volts),
        "current_ma_avg": avg(curs), "current_ma_max": max(curs) if curs else None,
        "current_source": samples[0].get("current_source") if samples else None,
        "cpu_pct_avg": avg(cpu_v), "cpu_pct_max": max(cpu_v) if cpu_v else None,
        "app_cpu_pct_avg": avg(app_cpu_v), "app_cpu_pct_max": max(app_cpu_v) if app_cpu_v else None,
        "pss_kb_start": pss_v[0] if pss_v else None, "pss_kb_end": pss_v[-1] if pss_v else None,
        "pss_kb_avg": avg(pss_v), "pss_growth_kb": (pss_v[-1] - pss_v[0]) if len(pss_v) >= 2 else None,
        "net_bytes_per_min": round(sum(net_v) * 60.0 / args.duration, 1) if net_v else None,
        "net_scope": "device_wide(所有网卡,含系统流量)",
        "fps_avg": avg(fps_v),
        "camera_detect_fps_avg": avg(cam_fps_v),
        "camera_arrive_fps_avg": avg(cam_arr_v),
        "camera_process_fps_avg": avg(cam_proc_v),
        "kws_infer_ms_avg": avg(kws_ms_v),
        "kws_frames_per_sec_avg": avg(kws_rate_v),
        "wake_lock_lines_avg": avg(vals(lambda s: s["wake_lock_lines"])),
        "unknown_fields": unknown,
        "note": "电量/温度需结合屏幕亮度与充电状态解释；WSA 数据仅作相对参考；NULL/UNKNOWN 表示本机无法准确测量",
    }
    report = {"summary": summary, "samples": samples}
    if args.output:
        out = Path(args.output)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print("报告:", out)
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
