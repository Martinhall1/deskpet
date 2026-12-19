"""设备探测：通过只读 ADB 命令采集手机硬件与系统能力，生成结构化摘要。

原始输出保存到 tools/output/raw/device_raw_*.txt；摘要打印并可选 --json 输出。
"""
import json
import sys
from datetime import datetime

from common import adb_shell, require_device, save_raw, add_device_arg, add_json_arg, out_json, eprint

GETPROP_KEYS = [
    "ro.product.model", "ro.product.brand", "ro.product.manufacturer",
    "ro.build.version.release", "ro.build.version.sdk", "ro.build.version.incremental",
    "ro.board.platform", "ro.hardware", "ro.product.cpu.abi", "ro.product.cpu.abilist",
    "ro.build.version.security_patch", "ro.vos.flavor", "ro.vivo.os.version",
    "persist.sys.timezone",
]


def parse_meminfo(text):
    total = available = None
    for line in text.splitlines():
        if line.startswith("MemTotal"):
            total = int(line.split()[1]) // 1024
        elif line.startswith("MemAvailable"):
            available = int(line.split()[1]) // 1024
    return {"total_mb": total, "available_mb": available}


def parse_battery(text):
    d = {}
    for line in text.splitlines():
        s = line.strip()
        if ":" in s and s and not s.startswith("Time"):
            k, v = s.split(":", 1)
            d[k.strip()] = v.strip()
    return d


def extract_temp(text):
    import re
    temps = []
    for m in re.finditer(r"mValue=([\d.]+),\s*mType=\d+,\s*mName=([\w\s]+),", text):
        try:
            temps.append((m.group(2).strip(), float(m.group(1))))
        except ValueError:
            pass
    return temps


def main():
    import argparse
    p = argparse.ArgumentParser(description="采集 Android 设备信息（只读）")
    add_device_arg(p)
    add_json_arg(p)
    args = p.parse_args()

    adb, serial = require_device(args.serial)
    raw_sections = {}
    result = {"serial": serial, "probed_at": datetime.now().isoformat(timespec="seconds")}

    def shell(key, cmd, timeout=30):
        code, out, err = adb_shell(adb, serial, cmd, timeout=timeout)
        raw_sections[key] = f"exit={code}\n{out}{err}"
        return code, out, err

    # 1. 基础属性
    code, out, _ = shell("getprop", ["getprop"])
    props = {}
    for line in out.splitlines():
        if ": [" in line:
            k, v = line.split(": [", 1)
            props[k.strip().strip("[]")] = v.rstrip("]")
    result["model"] = props.get("ro.product.model")
    result["android_version"] = props.get("ro.build.version.release")
    result["sdk"] = props.get("ro.build.version.sdk")
    result["soc"] = props.get("ro.board.platform") or props.get("ro.hardware")
    result["abi"] = props.get("ro.product.cpu.abi")
    result["security_patch"] = props.get("ro.build.version.security_patch")
    result["vivo_os"] = {k: v for k, v in props.items()
                         if k.startswith("ro.vos") or k.startswith("ro.vivo")}

    # 2. 内存 / 屏幕 / 电池 / 温度
    _, out, _ = shell("meminfo", ["cat", "/proc/meminfo"])
    result["memory"] = parse_meminfo(out)
    _, out, _ = shell("wm_size", ["wm", "size"])
    result["screen_size"] = out.strip().replace("Physical size: ", "")
    _, out, _ = shell("wm_density", ["wm", "density"])
    result["screen_density"] = out.strip().replace("Physical density: ", "")
    _, out, _ = shell("battery", ["dumpsys", "battery"])
    b = parse_battery(out)
    result["battery"] = {k: b.get(k) for k in ("level", "status", "health", "temperature", "technology", "voltage") if k in b}
    _, out, _ = shell("thermal", ["dumpsys", "thermalservice"])
    temps = extract_temp(out)
    result["temperatures_c"] = sorted({f"{n}={t}" for n, t in temps}, reverse=True)[:8]

    # 3. 存储
    _, out, _ = shell("storage", ["df", "-h", "/data"])
    lines = [l for l in out.splitlines() if l.startswith("/")]
    result["storage_data"] = lines[0].split()[-4:] if lines else None

    # 4. 摄像头与电源摘要（只保留关键行）
    _, out, _ = shell("camera", ["dumpsys", "media.camera"])
    cams = [l.strip() for l in out.splitlines()
            if l.strip().startswith(("Camera ", "Device "))][:10]
    result["cameras"] = cams
    _, out, _ = shell("power", ["dumpsys", "power"])
    display_state = [l.strip() for l in out.splitlines() if "mWakefulness=" in l or "Display Power" in l]
    result["power_state"] = display_state[:3]
    _, out, _ = shell("features", ["pm", "list", "features"])
    result["features_count"] = len([l for l in out.splitlines() if "feature:" in l])

    # CPU 架构核数
    _, out, _ = shell("cpuinfo", ["cat", "/proc/cpuinfo"])
    result["cpu_cores"] = len([l for l in out.splitlines() if l.startswith("processor")])

    raw_path = save_raw(f"device_raw_{datetime.now():%Y%m%d_%H%M%S}.txt",
                        "\n\n".join(f"===== {k} =====\n{v}" for k, v in raw_sections.items()))

    if args.json:
        out_json(result)
    else:
        for k, v in result.items():
            print(f"{k}: {v}")
    eprint(f"原始数据已保存: {raw_path}")
    sys.exit(0)


if __name__ == "__main__":
    main()
