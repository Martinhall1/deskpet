"""安装 APK 到目标设备（默认 WSA）：指定 APK 路径或自动查找默认输出目录。"""
import argparse
import re
import subprocess
import sys
import time
from pathlib import Path

from common import add_target_arg, require_target

DEFAULT_DIRS = ["app/build/outputs/apk/debug", "app/build/outputs/apk/release"]
PROJECT_ROOT = Path(__file__).resolve().parent.parent
PROJECT_ROOTS = [PROJECT_ROOT, PROJECT_ROOT / "android-smoke"]


def find_apk(path, target=None):
    if path:
        p = Path(path)
        if not p.exists():
            print(f"错误：APK 不存在 {p}")
            sys.exit(2)
        return p
    abi = {"wsa": "x86_64", "vivo": "arm64-v8a"}.get((target or "").lower())
    for root in PROJECT_ROOTS:
        for d in DEFAULT_DIRS:
            p = root / d
            apks = sorted(p.glob("*.apk"))
            if not apks:
                continue
            # 分架构包优先：文件名带目标 ABI；没有再回落到通用包
            if abi:
                matched = [a for a in apks if abi in a.name]
                if matched:
                    return matched[-1]
            return apks[-1]
    print("BLOCKED：未指定 APK 且未找到构建产物（尚未构建或尚无工程）")
    sys.exit(3)


def main():
    p = argparse.ArgumentParser(description="安装 APK")
    p.add_argument("apk", nargs="?", help="APK 路径（默认自动查找构建输出）")
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    add_target_arg(p, default="vivo")
    p.add_argument("--no-reinstall", action="store_true", help="不使用 -r 覆盖安装")
    args = p.parse_args()

    apk = find_apk(args.apk, args.target)
    adb, serial = require_target(args.target, args.serial)
    cmd = ["adb", "-s", serial, "install"] + ([] if args.no_reinstall else ["-r"]) + [str(apk)]

    def confirm_vivo_install_dialog():
        """vivo/OriginOS 对非应用商店 APK 会弹 PackageInterceptActivity，自动点“继续安装”。"""
        act = subprocess.run(
            ["adb", "-s", serial, "shell", "dumpsys", "activity", "activities"],
            capture_output=True, text=True, timeout=15, errors="replace",
        ).stdout
        if "PackageInterceptActivity" not in act:
            return False
        for _ in range(3):
            subprocess.run(
                ["adb", "-s", serial, "shell", "uiautomator", "dump", "/sdcard/ui.xml"],
                capture_output=True, text=True, timeout=15, errors="replace",
            )
            xml = subprocess.run(
                ["adb", "-s", serial, "shell", "cat", "/sdcard/ui.xml"],
                capture_output=True, text=True, timeout=15, errors="replace",
            ).stdout
            for label in ("继续安装", "仍然安装", "安装"):
                m = re.search(r'text="' + label + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
                if m:
                    x = (int(m.group(1)) + int(m.group(3))) // 2
                    y = (int(m.group(2)) + int(m.group(4))) // 2
                    subprocess.run(
                        ["adb", "-s", serial, "shell", "input", "tap", str(x), str(y)],
                        capture_output=True, text=True, timeout=15, errors="replace",
                    )
                    print(f"已自动点击 vivo 安装确认「{label}」({x},{y})")
                    return True
            time.sleep(1)
        return False

    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
    clicked = 0
    deadline = time.time() + 300
    while proc.poll() is None and time.time() < deadline:
        if confirm_vivo_install_dialog():
            clicked += 1
        time.sleep(2)
    if proc.poll() is None:
        proc.kill()
        print("FAIL：安装超时（300s）")
        sys.exit(4)
    out = proc.stdout.read() if proc.stdout else ""
    print(out.strip())
    if "Success" in out:
        print(f"PASS：已安装到设备 {serial}" + (f"（自动确认弹窗 {clicked} 次）" if clicked else ""))
        sys.exit(0)
    print("FAIL：安装失败（若提示版本冲突，先卸载旧版本或检查签名）")
    sys.exit(4)


if __name__ == "__main__":
    main()
