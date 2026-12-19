"""DeskPet Phase 1 性能基线测试（与录屏分开进行，避免 scrcpy 编码开销干扰）。

用法: python tools/perf_phase1.py [-s 序列号] [--seconds 30] [--out artifacts/phase1/perf.json]

四个场景：
  1. 静态黑屏     —— sleep 后画面纯黑、动画停止
  2. 静态眼睛     —— 关闭待机动画，画面静止（帧回调停止）
  3. 自然待机     —— 默认生命感动画
  4. 连续表情动画 —— 每 2.5s 切换一次表情
每个场景采集：CPU 占用、PSS 内存、渲染帧数/掉帧、帧时间分位、电池温度。
"""
import argparse
import json
import re
import subprocess
import sys
import time
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
sys.path.insert(0, str(TOOLS))

import eyes  # noqa: E402
from common import adb_shell, add_target_arg, require_target  # noqa: E402

PKG = "com.deskpet.eyes"


def dump(adb, serial, args, timeout=60):
    return adb_shell(adb, serial, args, timeout=timeout)[1]


def cpu_percent(adb, serial):
    """用 /proc/<pid>/stat 的 utime+stime 差分计算 CPU 占用（跨设备稳定，不依赖 cpuinfo 格式）。"""
    try:
        pid = adb_shell(adb, serial, ["pidof", PKG])[1].strip().split()[0]
        if not pid:
            return None
        def jiffies():
            stat = adb_shell(adb, serial, ["cat", f"/proc/{pid}/stat"])[1]
            # 跳过 comm（可能带空格），取 utime(14) / stime(15)
            parts = stat[stat.rfind(")") + 2:].split()
            return int(parts[11]) + int(parts[12])
        a = jiffies()
        t0 = time.time()
        time.sleep(2.0)
        b = jiffies()
        dt = time.time() - t0
        hz = 100.0  # Android/Linux 用户态 CONFIG_HZ 常用 100
        return round((b - a) / hz / dt * 100.0, 1)
    except Exception:
        return None


def mem_total_mb(adb, serial):
    out = dump(adb, serial, ["dumpsys", "meminfo", PKG])
    m = re.search(r"TOTAL(?:\s+PSS)?[:\s]+(\d+)", out)
    if m:
        return round(int(m.group(1)) / 1024.0, 1)
    m = re.search(r"TOTAL\s+(\d+)", out)
    return round(int(m.group(1)) / 1024.0, 1) if m else None


def battery_temp(adb, serial):
    out = dump(adb, serial, ["dumpsys", "battery"])
    m = re.search(r"temperature:\s*(\d+)", out)
    return round(int(m.group(1)) / 10.0, 1) if m else None


def gfx(adb, serial):
    out = dump(adb, serial, ["dumpsys", "gfxinfo", PKG], timeout=90)
    data = {}
    for key, pattern in (
        ("total_frames", r"Total frames rendered:\s*(\d+)"),
        ("janky_frames", r"Janky frames[^:]*:\s*(\d+)"),
        ("janky_percent", r"Janky frames[^:]*:\s*\d+\s*\(([\d.]+)%\)"),
        ("p50_ms", r"50th percentile:\s*(\d+)"),
        ("p90_ms", r"90th percentile:\s*(\d+)"),
        ("p95_ms", r"95th percentile:\s*(\d+)"),
        ("p99_ms", r"99th percentile:\s*(\d+)"),
        ("gpu_p50_ms", r"50th gpu percentile:\s*(\d+)"),
    ):
        m = re.search(pattern, out)
        if m:
            data[key] = float(m.group(1))
    return data


SCENARIOS = ["静态黑屏", "静态眼睛", "自然待机", "连续表情动画", "语音状态切换"]


def prepare(adb, serial, scene):
    try:
        if scene == "静态黑屏":
            eyes.send("wake", serial)
            time.sleep(0.6)
            eyes.send("reset", serial)
            time.sleep(0.6)
            eyes.send("sleep", serial)
            time.sleep(4.5)          # 等闭眼 + 渐黑完成
        elif scene == "静态眼睛":
            eyes.send("wake", serial)
            time.sleep(0.5)
            eyes.send("reset", serial)
            time.sleep(0.5)
            eyes.send("cfg idle 0", serial)
            time.sleep(2.0)
        elif scene == "自然待机":
            eyes.send("wake", serial)
            time.sleep(0.5)
            eyes.send("reset", serial)
            time.sleep(2.0)
        elif scene == "语音状态切换":
            eyes.send("wake", serial)
            time.sleep(0.5)
            eyes.send("reset", serial)
            time.sleep(1.0)
        else:
            eyes.send("wake", serial)
            time.sleep(0.5)
            eyes.send("reset", serial)
            time.sleep(1.0)
    except Exception as e:
        print(f"  ! 场景准备异常: {e}")


def main():
    p = argparse.ArgumentParser(description="DeskPet 眼睛性能基线")
    p.add_argument("-s", "--serial")
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    p.add_argument("--seconds", type=int, default=30)
    p.add_argument("--only", default="", help="只跑指定场景序号，逗号分隔，如 1,2,3,4")
    p.add_argument("--out", default=str(ROOT / "artifacts" / "phase1" / "perf.json"))
    args = p.parse_args()

    eyes._TARGET["value"] = args.target
    adb, serial = require_target(args.target, args.serial)
    results = []

    only = {int(x) for x in args.only.split(",") if x.strip().isdigit()}
    for i, scene in enumerate(SCENARIOS):
        if only and (i + 1) not in only:
            continue
        print(f"\n=== 场景 {i + 1}: {scene}（{args.seconds}s）===")
        prepare(adb, serial, scene)
        time.sleep(0.5)
        # 只清空帧耗时环形缓冲（不能 reset：那会把睡眠/待机场景一并唤醒）
        try:
            eyes.send("frames", serial)
        except Exception:
            pass
        time.sleep(0.3)
        adb_shell(adb, serial, ["dumpsys", "gfxinfo", PKG, "reset"], timeout=60)
        temp_before = battery_temp(adb, serial)
        cpu_samples = []
        t0 = time.time()
        while time.time() - t0 < args.seconds:
            if scene == "连续表情动画":
                for emo in ("happy", "curious", "surprised", "sad", "sleepy", "confused"):
                    if time.time() - t0 >= args.seconds:
                        break
                    try:
                        eyes.send(f"emotion {emo} 1.0 1200", serial, wait=1.0)
                    except Exception:
                        pass
                    time.sleep(0.9)
            elif scene == "语音状态切换":
                for st in ("CONNECTING", "LISTENING", "THINKING", "SPEAKING", "ERROR", "NONE"):
                    if time.time() - t0 >= args.seconds:
                        break
                    try:
                        eyes.send(f"voice_state {st}", serial, wait=1.0)
                    except Exception:
                        pass
                    time.sleep(1.0)
            c = cpu_percent(adb, serial)
            if c is not None:
                cpu_samples.append(c)
            time.sleep(4.0)
        frames = gfx(adb, serial)
        st = eyes.send("state", serial)
        row = {
            "scenario": scene,
            "seconds": round(time.time() - t0, 1),
            "cpu_percent_avg": round(sum(cpu_samples) / len(cpu_samples), 1) if cpu_samples else None,
            "cpu_percent_max": max(cpu_samples) if cpu_samples else None,
            "pss_mb": mem_total_mb(adb, serial),
            "temp_c_before": temp_before,
            "temp_c_after": battery_temp(adb, serial),
            "engine_frames": st.get("frames") if isinstance(st, dict) else None,
            **frames,
        }
        results.append(row)
        print(f"  CPU 均值 {row['cpu_percent_avg']}% / 峰值 {row['cpu_percent_max']}%  "
              f"PSS {row['pss_mb']}MB  温度 {row['temp_c_before']}→{row['temp_c_after']}°C")
        print(f"  帧数 {row.get('total_frames')}  掉帧 {row.get('janky_frames')} "
              f"({row.get('janky_percent')}%)  帧时间 p50 {row.get('p50_ms')}ms "
              f"p90 {row.get('p90_ms')}ms p95 {row.get('p95_ms')}ms p99 {row.get('p99_ms')}ms")
        print(f"  引擎帧耗时 {row.get('engine_frames')}")

    # 收尾：恢复正常待机
    try:
        eyes.send("wake", serial)
        eyes.send("reset", serial)
    except Exception:
        pass

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n结果已保存: {out}")


if __name__ == "__main__":
    main()
