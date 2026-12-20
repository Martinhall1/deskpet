"""功耗与运行指标采样（Phase 3.6 真机测试脚本）。

用法：
  python tools/power_probe.py --target vivo --duration 600 --interval 5 --output artifacts/phase3/power_vivo.json
  python tools/power_probe.py --target wsa --duration 30 --interval 2

采集：电池电量/温度/电压、整机 CPU 占用、APP PSS 内存、WakeLock、网络字节、APP 渲染帧数（FPS 估算）。
注意：真机各场景（待机/模拟黑屏/仅动画/仅唤醒/仅摄像头/摄像头+唤醒/实时会话）需分别采集并人工切换场景；
本脚本只负责采样与汇总，不会自动切换场景，也不调用付费 API。
"""
import argparse
import json
import re
import sys
import time
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
from common import require_target  # noqa: E402


def sh(adb, serial, cmd, timeout=15):
    import subprocess
    try:
        r = subprocess.run([adb, "-s", serial, "shell", cmd], capture_output=True, text=True,
                           timeout=timeout, errors="replace")
        return r.stdout or ""
    except Exception:
        return ""


def parse_battery(txt):
    out = {}
    for key, pat in (("level", r"level:\s*(\d+)"), ("temp_c", r"temperature:\s*(-?\d+)"),
                     ("voltage_mv", r"voltage:\s*(\d+)"), ("charge_counter", r"Charge counter:\s*(\d+)")):
        m = re.search(pat, txt)
        if m:
            v = int(m.group(1))
            out[key] = v / 10.0 if key == "temp_c" else v
    return out


def cpu_total():
    txt = ""
    try:
        txt = Path("/proc/stat").read_text() if sys.platform.startswith("linux") else ""
    except Exception:
        pass
    return txt


def cpu_from_adb(adb, serial):
    out = sh(adb, serial, "cat /proc/stat | head -1")
    m = re.match(r"cpu\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)\s+(\d+)", out or "")
    if not m:
        return None
    vals = [int(x) for x in m.groups()]
    idle = vals[3] + vals[4]
    return sum(vals), idle


def net_total(adb, serial):
    out = sh(adb, serial, "cat /proc/net/dev")
    total = 0
    for line in (out or "").splitlines():
        if ":" in line:
            parts = line.split(":", 1)[1].split()
            if len(parts) >= 9:
                total += int(parts[0]) + int(parts[8])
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
    return len([l for l in (out or "").splitlines() if pkg in l or "mWakefulness" in l]), (out or "").strip()[:300]


def main():
    ap = argparse.ArgumentParser(description="DeskPet 功耗/运行指标采样")
    ap.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    ap.add_argument("--serial", default=None)
    ap.add_argument("--duration", type=int, default=60)
    ap.add_argument("--interval", type=int, default=5)
    ap.add_argument("--package", default="com.deskpet.eyes")
    ap.add_argument("--output", default=None)
    args = ap.parse_args()
    adb, serial = require_target(args.target, args.serial)

    samples = []
    t0 = time.time()
    prev_cpu = cpu_from_adb(adb, serial)
    prev_net = net_total(adb, serial)
    prev_frames = gfx_frames(adb, serial, args.package)
    prev_t = t0
    while time.time() - t0 < args.duration:
        time.sleep(args.interval)
        now = time.time()
        dt = max(now - prev_t, 0.1)
        bat = parse_battery(sh(adb, serial, "dumpsys battery"))
        cpu = cpu_from_adb(adb, serial)
        cpu_pct = None
        if cpu and prev_cpu and (cpu[0] - prev_cpu[0]) > 0:
            dtotal = cpu[0] - prev_cpu[0]
            didle = cpu[1] - prev_cpu[1]
            cpu_pct = round((1 - didle / dtotal) * 100, 1)
        net = net_total(adb, serial)
        frames = gfx_frames(adb, serial, args.package)
        fps = None
        if frames is not None and prev_frames is not None and frames >= prev_frames:
            fps = round((frames - prev_frames) / dt, 1)
        wl, wl_raw = wake_locks(adb, serial, args.package)
        sample = {
            "t": round(now - t0, 1),
            "battery": bat,
            "cpu_pct": cpu_pct,
            "pss_kb": app_mem_pss(adb, serial, args.package),
            "net_bytes_delta": (net - prev_net) if net >= prev_net else None,
            "fps": fps,
            "wake_lock_lines": wl,
            "wake_lock_raw": wl_raw,
        }
        samples.append(sample)
        print(json.dumps(sample, ensure_ascii=False))
        prev_cpu, prev_net, prev_frames, prev_t = cpu, net, frames, now

    def avg(key):
        vals = [s[key] for s in samples if isinstance(s.get(key), (int, float))]
        return round(sum(vals) / len(vals), 2) if vals else None

    levels = [s["battery"].get("level") for s in samples if "level" in s["battery"]]
    temps = [s["battery"].get("temp_c") for s in samples if "temp_c" in s["battery"]]
    nets = [s["net_bytes_delta"] for s in samples if isinstance(s.get("net_bytes_delta"), (int, float))]
    fpsv = [s["fps"] for s in samples if isinstance(s.get("fps"), (int, float))]
    summary = {
        "target": args.target, "serial": serial, "package": args.package,
        "duration_s": args.duration, "interval_s": args.interval, "samples": len(samples),
        "battery_level_start": levels[0] if levels else None,
        "battery_level_end": levels[-1] if levels else None,
        "battery_temp_c_avg": round(sum(temps) / len(temps), 2) if temps else None,
        "battery_temp_c_max": max(temps) if temps else None,
        "cpu_pct_avg": avg("cpu_pct"),
        "pss_kb_avg": avg("pss_kb"),
        "net_bytes_total": sum(nets) if nets else None,
        "fps_avg": round(sum(fpsv) / len(fpsv), 2) if fpsv else None,
        "note": "功耗解释需结合场景与屏幕状态；vivo 真机数据才可作为结论，WSA 仅作相对参考",
    }
    report = {"summary": summary, "samples": samples}
    if args.output:
        out = Path(args.output)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
        print("报告:", out)
    else:
        print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
