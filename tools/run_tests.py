"""测试入口。

用法:
  python tools/run_tests.py --smoke [-s 序列号] [--record-seconds 5] [--skip-record] [--no-build]
     全链路真机冒烟：环境检查→增量编译→安装→启动→截图→点击按钮并验证状态变化→录屏→日志→性能→停止
  python tools/run_tests.py [--project 路径]
     默认：运行 Gradle 单元测试 testDebugUnitTest

退出码: 0 全部 PASS / 2 无设备 / 3 无工程 / 4 任一步骤 FAIL
"""
import argparse
import re
import subprocess
import sys
import time
from pathlib import Path

from common import android_env, adb_shell, find_adb, require_device, save_raw

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
PY = sys.executable


def run_step(name, args, timeout=900, tail=3):
    t0 = time.time()
    try:
        r = subprocess.run([PY] + args, cwd=ROOT, capture_output=True, text=True,
                           timeout=timeout, errors="replace", env=android_env())
        out = (r.stdout or "") + (r.stderr or "")
        ok = r.returncode == 0
    except subprocess.TimeoutExpired:
        ok, out = False, f"timeout {timeout}s"
    lines = [l for l in out.splitlines() if l.strip()]
    print(f"\n--- {name} : {'PASS' if ok else 'FAIL'} ({time.time()-t0:.1f}s) ---")
    for l in lines[-tail:]:
        print("  " + l[:220])
    save_raw(f"smoke_{name.replace(' ', '_')}_{time.strftime('%Y%m%d_%H%M%S')}.log", out)
    return ok, out


def ui_button(adb, serial):
    """返回 (按钮文本, 中心x, 中心y)。"""
    adb_shell(adb, serial, ["uiautomator", "dump", "/sdcard/deskpet_ui.xml"], timeout=30)
    _, xml, _ = adb_shell(adb, serial, ["cat", "/sdcard/deskpet_ui.xml"], timeout=30)
    for m in re.finditer(r'text="([^"]*TOGGLE[^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml):
        text, x1, y1, x2, y2 = m.group(1), *map(int, m.groups()[1:])
        return text, (x1 + x2) // 2, (y1 + y2) // 2
    return None, 0, 0


def smoke(args):
    results = []
    adb, serial = require_device(args.serial)
    pkg = "com.deskpet.smoke"

    ok, _ = run_step("env-check", ["tools/check_environment.py"], timeout=120, tail=2)
    results.append(("环境探测", ok))
    if not ok:
        return results

    if not args.no_build:
        ok, _ = run_step("build", ["tools/build.py", "--offline"] + (["--project", args.project] if args.project else []), timeout=900)
        results.append(("增量编译", ok))
        if not ok:
            return results

    if not args.skip_install:
        ok, _ = run_step("install", ["tools/deploy.py", "-s", serial], timeout=360, tail=2)
        results.append(("安装 APK", ok))
        if not ok:
            return results

    ok, _ = run_step("launch", ["tools/launch.py", "--package", pkg, "--activity", ".MainActivity", "-s", serial], timeout=60)
    results.append(("启动 APP", ok))
    if not ok:
        return results
    time.sleep(2.5)

    shot = str(TOOLS / "output" / "smoke_screen.png")
    ok, _ = run_step("screenshot", ["tools/screenshot.py", "-o", shot, "-s", serial], timeout=60)
    results.append(("自动截图", ok))

    # UI 操作：点击按钮并验证状态变化
    before, cx, cy = ui_button(adb, serial)
    if not before:
        print("\n--- UI 点击 : FAIL（未找到 TOGGLE 按钮）---")
        results.append(("自动UI操作", False))
    else:
        adb_shell(adb, serial, ["input", "tap", str(cx), str(cy)], timeout=20)
        time.sleep(1.2)
        after, _, _ = ui_button(adb, serial)
        changed = bool(after) and after != before and before.split()[1] != after.split()[1]
        print(f"\n--- UI 点击 : {'PASS' if changed else 'FAIL'} ---")
        print(f"  点击 ({cx},{cy}) 前: {before}")
        print(f"  点击后: {after}")
        results.append(("自动UI操作", changed))

    if not args.skip_record:
        ok, _ = run_step("record", ["tools/record_screen.py", "-d", str(args.record_seconds),
                                    "-o", str(TOOLS / "output" / "smoke_record.mp4"), "-s", serial], timeout=args.record_seconds + 60, tail=3)
        results.append(("自动录屏", ok))

    ok, _ = run_step("logs", ["tools/collect_logs.py", "-s", serial, "--filter", "DeskPetSmoke", "--tail", "6"], timeout=90, tail=8)
    results.append(("日志过滤", ok and True))

    ok, _ = run_step("metrics", ["tools/collect_metrics.py", "-s", serial], timeout=60, tail=2)
    results.append(("性能采集", ok))

    ok, _ = run_step("stop", ["tools/launch.py", "--package", pkg, "--stop", "-s", serial], timeout=60, tail=1)
    results.append(("停止 APP", ok))
    return results


def main():
    p = argparse.ArgumentParser(description="测试入口")
    p.add_argument("--smoke", action="store_true", help="真机全链路冒烟测试")
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    p.add_argument("--project", help="Gradle 工程目录（默认自动选择）")
    p.add_argument("--no-build", action="store_true", help="跳过编译步骤")
    p.add_argument("--skip-install", action="store_true", help="跳过安装步骤（已装同版本时可免 vivo 安装授权弹窗）")
    p.add_argument("--skip-record", action="store_true", help="跳过录屏步骤")
    p.add_argument("--record-seconds", type=int, default=5)
    args = p.parse_args()

    if args.smoke:
        t0 = time.time()
        results = smoke(args)
        print(f"\n===== 冒烟测试汇总（{time.time()-t0:.1f}s）=====")
        for name, ok in results:
            print(f"  {'PASS' if ok else 'FAIL'}  {name}")
        all_ok = all(ok for _, ok in results) and len(results) >= 7
        print("RESULT:", "PASS" if all_ok else "FAIL")
        sys.exit(0 if all_ok else 4)

    # 默认：单元测试
    root = Path(args.project) if args.project else ROOT
    if not (root / "gradlew.bat").exists() and (ROOT / "android-smoke" / "gradlew.bat").exists():
        root = ROOT / "android-smoke"
    gradlew = root / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    if not gradlew.exists():
        print("BLOCKED：未找到 gradlew")
        sys.exit(3)
    print(f"运行单元测试: testDebugUnitTest（{root}）")
    r = subprocess.run([str(gradlew), "testDebugUnitTest", "--offline", "--console=plain"],
                       cwd=root, timeout=900, env=android_env())
    print("PASS：单元测试通过" if r.returncode == 0 else "FAIL：单元测试失败")
    sys.exit(0 if r.returncode == 0 else 4)


if __name__ == "__main__":
    main()
