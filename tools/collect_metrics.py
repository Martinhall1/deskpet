"""性能指标采集：电池、温度、CPU、内存、WakeLock。支持 --duration 周期采样输出趋势摘要。"""
import argparse
import statistics
import sys
import time
from datetime import datetime

from common import add_target_arg, adb_shell, add_device_arg, add_json_arg, out_json, require_target, save_raw


def snapshot(adb, serial):
    d = {"time": datetime.now().strftime("%H:%M:%S")}
    _, out, _ = adb_shell(adb, serial, ["dumpsys", "battery"])
    for line in out.splitlines():
        if line.startswith(("  level:", "  status:", "  temperature:", "  current now:")):
            k, v = line.strip().split(":", 1)
            d[k.strip().replace(" ", "_")] = v.strip()
    _, out, _ = adb_shell(adb, serial, ["dumpsys", "thermalservice"], timeout=45)
    import re
    temps = [float(m.group(1)) for m in re.finditer(r"mValue=([\d.]+),", out)]
    d["max_temp_c"] = max(temps) if temps else None
    _, out, _ = adb_shell(adb, serial, ["dumpsys", "cpuinfo"], timeout=45)
    d["cpu_load_line"] = next((l.strip() for l in out.splitlines() if "TOTAL" in l), None)
    _, out, _ = adb_shell(adb, serial, ["dumpsys", "power"])
    d["wakelocks"] = sum(1 for l in out.splitlines() if "PARTIAL_WAKE_LOCK" in l)
    return d


def main():
    p = argparse.ArgumentParser(description="采集设备性能指标（只读）")
    add_device_arg(p)
    add_target_arg(p)
    add_json_arg(p)
    p.add_argument("--duration", type=int, help="采样总秒数（默认单次快照）")
    p.add_argument("--interval", type=int, default=10, help="采样间隔秒数")
    args = p.parse_args()

    adb, serial = require_target(args.target, args.serial)
    samples = []
    end = time.time() + args.duration if args.duration else 0
    while True:
        samples.append(snapshot(adb, serial))
        s = samples[-1]
        print(f"[{s['time']}] battery={s.get('level')}% temp={s.get('max_temp_c')}°C "
              f"wakelocks={s.get('wakelocks')} cpu={s.get('cpu_load_line')}")
        if not end or time.time() >= end:
            break
        time.sleep(args.interval)

    if args.duration and len(samples) > 1:
        battery_delta = int(samples[0].get("level", 0) or 0) - int(samples[-1].get("level", 0) or 0)
        temps = [s["max_temp_c"] for s in samples if s.get("max_temp_c")]
        print(f"\n摘要: 电量变化 {battery_delta:+d}% / 温度均值 {statistics.mean(temps) if temps else '不可测量'}°C")

    if args.json:
        out_json(samples)
    save_raw(f"metrics_{datetime.now():%Y%m%d_%H%M%S}.json", str(samples))


if __name__ == "__main__":
    main()
