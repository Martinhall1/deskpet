"""安装 APK 到目标设备（默认 WSA）：指定 APK 路径或自动查找默认输出目录。"""
import argparse
import sys
from pathlib import Path

from common import add_target_arg, require_target

DEFAULT_DIRS = ["app/build/outputs/apk/debug", "app/build/outputs/apk/release"]
PROJECT_ROOT = Path(__file__).resolve().parent.parent
PROJECT_ROOTS = [PROJECT_ROOT, PROJECT_ROOT / "android-smoke"]


def find_apk(path):
    if path:
        p = Path(path)
        if not p.exists():
            print(f"错误：APK 不存在 {p}")
            sys.exit(2)
        return p
    for root in PROJECT_ROOTS:
        for d in DEFAULT_DIRS:
            p = root / d
            apks = sorted(p.glob("*.apk"))
            if apks:
                return apks[-1]
    print("BLOCKED：未指定 APK 且未找到构建产物（尚未构建或尚无工程）")
    sys.exit(3)


def main():
    p = argparse.ArgumentParser(description="安装 APK")
    p.add_argument("apk", nargs="?", help="APK 路径（默认自动查找构建输出）")
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    add_target_arg(p)
    p.add_argument("--no-reinstall", action="store_true", help="不使用 -r 覆盖安装")
    args = p.parse_args()

    apk = find_apk(args.apk)
    adb, serial = require_target(args.target, args.serial)
    cmd = ["adb", "-s", serial, "install"] + ([] if args.no_reinstall else ["-r"]) + [str(apk)]
    import subprocess
    r = subprocess.run(cmd, capture_output=True, text=True, timeout=300, errors="replace")
    out = (r.stdout or "") + (r.stderr or "")
    print(out.strip())
    if "Success" in out:
        print(f"PASS：已安装到设备 {serial}")
        sys.exit(0)
    print("FAIL：安装失败（若提示版本冲突，先卸载旧版本或检查签名）")
    sys.exit(4)


if __name__ == "__main__":
    main()
