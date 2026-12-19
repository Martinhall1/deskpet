"""启动或停止应用：--package 指定包名，--stop 停止，--activity 指定入口 Activity。"""
import argparse
import sys

from common import add_target_arg, adb_shell, require_target


def main():
    p = argparse.ArgumentParser(description="启动/停止 Android 应用")
    p.add_argument("--package", required=True, help="应用包名")
    p.add_argument("--activity", help="入口 Activity（默认用 monkey 启动）")
    p.add_argument("--stop", action="store_true", help="停止应用")
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    add_target_arg(p)
    args = p.parse_args()

    adb, serial = require_target(args.target, args.serial)
    if args.stop:
        code, out, err = adb_shell(adb, serial, ["am", "force-stop", args.package])
        print("已停止" if code == 0 else f"FAIL: {err}")
        sys.exit(0 if code == 0 else 4)
    if args.activity:
        cmd = ["am", "start", "-n", f"{args.package}/{args.activity}"]
    else:
        cmd = ["monkey", "-p", args.package, "-c", "android.intent.category.LAUNCHER", "1"]
    code, out, err = adb_shell(adb, serial, cmd, timeout=30)
    ok = code == 0 and "Error" not in (out + err)
    print(out.strip() + err.strip())
    print("PASS：应用已启动" if ok else "FAIL：启动失败（检查包名/应用是否已安装）")
    sys.exit(0 if ok else 4)


if __name__ == "__main__":
    main()
