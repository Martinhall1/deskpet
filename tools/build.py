"""编译 Android 工程（默认增量 assembleDebug）。

用法: python tools/build.py [--release] [--offline] [--project 路径]
退出码: 0 成功 / 3 无工程 / 4 构建失败 / 124 超时
原始 Gradle 输出保存到 tools/output/raw/build_*.log，终端只打印摘要。
"""
import argparse
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

from common import android_env, save_raw

PROJECT_ROOT = Path(__file__).resolve().parent.parent


def main():
    p = argparse.ArgumentParser(description="编译 Android 工程（默认增量）")
    p.add_argument("--release", action="store_true", help="构建 release 变体")
    p.add_argument("--offline", action="store_true", help="Gradle 离线模式（优先用本地缓存）")
    p.add_argument("--project", default=None, help="Gradle 工程根目录（默认根目录，无则用 android-smoke）")
    p.add_argument("--timeout", type=int, default=900)
    args = p.parse_args()

    root = Path(args.project) if args.project else PROJECT_ROOT
    if not args.project and not (root / ("gradlew.bat" if sys.platform == "win32" else "gradlew")).exists():
        smoke = PROJECT_ROOT / "android-smoke"
        if smoke.exists():
            root = smoke
    gradlew = root / ("gradlew.bat" if sys.platform == "win32" else "gradlew")
    if not gradlew.exists():
        print(f"BLOCKED：未找到 gradlew（{root}）")
        sys.exit(3)

    task = "assembleRelease" if args.release else "assembleDebug"
    cmd = [str(gradlew), task, "--console=plain"]
    if args.offline:
        cmd.append("--offline")
    t0 = time.time()
    print(f"增量编译: {task}{' --offline' if args.offline else ''}")
    try:
        r = subprocess.run(cmd, cwd=root, capture_output=True, text=True,
                           timeout=args.timeout, errors="replace", env=android_env())
        out = (r.stdout or "") + (r.stderr or "")
        code = r.returncode
    except subprocess.TimeoutExpired as e:
        out = (e.stdout or "") + (e.stderr or "")
        code = 124

    raw = save_raw(f"build_{datetime.now():%Y%m%d_%H%M%S}.log", out)
    dur = time.time() - t0
    if code == 0:
        apks = sorted((root / "app" / "build" / "outputs" / "apk").rglob("*.apk"))
        print(f"PASS：{task} 成功，用时 {dur:.1f}s")
        for a in apks:
            print(f"  APK: {a} ({a.stat().st_size // 1024} KB)")
        sys.exit(0)

    lines = [l for l in out.splitlines() if l.strip()]
    errs = [l for l in lines if "error:" in l.lower() or "FAILED" in l or "What went wrong" in l]
    print(f"FAIL：{task} 失败（exit={code}, {dur:.1f}s）")
    for l in (errs or lines[-8:])[:12]:
        print("  " + l[:300])
    print(f"原始日志: {raw}")
    sys.exit(code if code == 124 else 4)


if __name__ == "__main__":
    main()
