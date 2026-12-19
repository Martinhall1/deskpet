"""截图：adb exec-out screencap 保存 PNG。默认保存到 tools/output/。"""
import argparse
import subprocess
import sys
from datetime import datetime
from pathlib import Path

from common import OUTPUT_DIR, add_target_arg, require_target


def main():
    p = argparse.ArgumentParser(description="设备截图")
    p.add_argument("-o", "--output", default=str(OUTPUT_DIR / "screenshot.png"), help="输出 PNG 路径")
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    add_target_arg(p)
    args = p.parse_args()

    adb, serial = require_target(args.target, args.serial)
    out_path = Path(args.output)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    with open(out_path, "wb") as f:
        r = subprocess.run([adb, "-s", serial, "exec-out", "screencap", "-p"],
                           stdout=f, stderr=subprocess.PIPE, timeout=30)
    size = out_path.stat().st_size
    if r.returncode == 0 and size > 1000:
        print(f"PASS：{out_path} ({size // 1024} KB)")
        sys.exit(0)
    print(f"FAIL：截图失败 exit={r.returncode} size={size} err={r.stderr.decode(errors='replace')[:200]}")
    sys.exit(4)


if __name__ == "__main__":
    main()
