"""编译 Android 工程（默认增量 assembleDebug）。

用法: python tools/build.py [--release] [--offline] [--project 路径]
退出码: 0 成功 / 3 无工程 / 4 构建失败 / 124 超时
原始 Gradle 输出保存到 tools/output/raw/build_*.log，终端只打印摘要。

已内置一次自愈：中文路径下 Kotlin 增量缓存偶发把路径写成 u624B 这类转义，
表现为 "source file or directory not found"，此时清理增量缓存后自动重试一次。
"""
import argparse
import shutil
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

from common import android_env, save_raw

PROJECT_ROOT = Path(__file__).resolve().parent.parent
RETRY_MARK = "source file or directory not found"


def _gradle(root, cmd, timeout):
    try:
        r = subprocess.run(cmd, cwd=root, capture_output=True, text=True,
                           timeout=timeout, errors="replace", env=android_env())
        return r.returncode, (r.stdout or "") + (r.stderr or "")
    except subprocess.TimeoutExpired as e:
        return 124, (e.stdout or "") + (e.stderr or "")


def main():
    p = argparse.ArgumentParser(description="编译 Android 工程（默认增量）")
    p.add_argument("--release", action="store_true", help="构建 release 变体")
    p.add_argument("--offline", action="store_true", help="Gradle 离线模式（优先用本地缓存）")
    p.add_argument("--project", default=None, help="Gradle 工程根目录（默认根目录，无则用 android-smoke）")
    p.add_argument("--target", choices=["wsa", "vivo", "auto"], default="vivo",
                   help="按目标设备选择 ABI：vivo→arm64-v8a（默认，真机优先），wsa→x86_64，auto→通用包")
    p.add_argument("--abi", default=None, help="显式指定 ABI：arm64-v8a / x86_64 / universal")
    p.add_argument("--timeout", type=int, default=900)
    args = p.parse_args()

    abi = (args.abi or "").strip()
    if not abi:
        abi = {"wsa": "x86_64", "vivo": "arm64-v8a"}.get(args.target, "universal")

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
    if abi and abi != "universal":
        cmd.append(f"-Pabi={abi}")
    t0 = time.time()
    print(f"增量编译: {task}{' --offline' if args.offline else ''} abi={abi or 'universal'}")
    code, out = _gradle(root, cmd, args.timeout)

    if code != 0 and RETRY_MARK in out:
        print("检测到 Kotlin 增量缓存路径编码异常，清理守护进程与增量缓存后重试一次...")
        _gradle(root, [str(gradlew), "--stop"], 120)
        # 清理 Kotlin 编译守护进程（Gradle --stop 不一定结束它，文件锁会导致删除失败）
        try:
            subprocess.run(
                ["powershell", "-NoProfile", "-Command",
                 "Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | "
                 "Where-Object { $_.CommandLine -match 'KotlinCompileDaemon|kotlin-daemon' } | "
                 "ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }"],
                capture_output=True, timeout=30,
            )
        except Exception:
            pass
        cache_roots = [
            root / "app" / "build" / "kotlin",
            root / "modules" / "audio" / "build" / "kotlin",
            root / ".gradle" / "kotlin",
        ]
        for _ in range(5):
            for cache_root in cache_roots:
                shutil.rmtree(cache_root, ignore_errors=True)
            if not any(cache_root.exists() for cache_root in cache_roots):
                break
            time.sleep(1.0)
        # 自愈重试强制关闭 Kotlin 增量编译，避免残留缓存再次触发路径编码问题
        cmd = cmd + ["-Pkotlin.incremental=false"]
        t0 = time.time()
        code, out = _gradle(root, cmd, args.timeout)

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
