"""环境总检：环境工具链 + ADB 连接 + 设备快速探测，输出 PASS/FAIL/BLOCKED 汇总表。"""
import sys
from datetime import datetime

from common import find_adb, list_devices, adb_shell


def check_env():
    import shutil
    from pathlib import Path
    from common import android_env
    env = android_env()
    rows = []
    for tool in ("git", "python", "node", "npm", "adb"):
        rows.append(("env:" + tool, "PASS" if shutil.which(tool) else "FAIL"))
    java_exe = Path(env.get("JAVA_HOME", "")) / "bin" / "java.exe"
    rows.append(("env:jdk17(非PATH探测)", "PASS" if java_exe.exists() else "FAIL"))
    sdk = Path(env.get("ANDROID_HOME", ""))
    rows.append(("env:android-sdk", "PASS" if (sdk / "platforms").is_dir() else "FAIL"))
    rows.append(("env:build-tools", "PASS" if (sdk / "build-tools").is_dir() else "FAIL"))
    dists = Path.home() / ".gradle" / "wrapper" / "dists"
    has_gradle = dists.is_dir() and any(p.is_dir() and p.name != "CACHEDIR.TAG" for p in dists.iterdir())
    rows.append(("env:gradle-wrapper-cache", "PASS" if has_gradle else "FAIL"))
    scrcpy = Path.home() / ".scrcpy"
    has_scrcpy = scrcpy.is_dir() and any(scrcpy.glob("scrcpy-win64-*/scrcpy.exe")) or bool(shutil.which("scrcpy"))
    rows.append(("env:scrcpy", "PASS" if has_scrcpy else "BLOCKED"))
    return rows


def check_device():
    rows = []
    try:
        adb = find_adb()
    except SystemExit:
        return [("adb:available", "FAIL")]
    devices, _ = list_devices(adb)
    online = [s for s, st in devices if st == "device"]
    rows.append(("adb:devices", "PASS" if online else "BLOCKED(无在线设备)"))
    if not online:
        return rows
    serial = online[0]
    code, out, _ = adb_shell(adb, serial, ["getprop", "ro.product.model"])
    rows.append((f"device:{serial}", "PASS" if code == 0 else "FAIL"))
    code, out, _ = adb_shell(adb, serial, ["echo", "ping"])
    rows.append(("device:shell", "PASS" if "ping" in out else "FAIL"))
    return rows


def check_scripts():
    import importlib
    from pathlib import Path
    tools = Path(__file__).parent
    rows = []
    for name in ("check_environment", "probe_device", "build", "deploy", "launch",
                 "screenshot", "record_screen", "collect_logs", "collect_metrics", "run_tests"):
        ok = (tools / f"{name}.py").exists()
        try:
            importlib.import_module(name)
            rows.append((f"script:{name}", "PASS" if ok else "MISSING"))
        except Exception as e:
            rows.append((f"script:{name}", f"FAIL({e.__class__.__name__})"))
    return rows


def main():
    print(f"DeskPet 环境总检 {datetime.now():%Y-%m-%d %H:%M}\n" + "=" * 50)
    all_rows = check_env() + check_device() + check_scripts()
    for name, status in all_rows:
        print(f"  {status:<20s} {name}")
    fail = [n for n, s in all_rows if s.startswith("FAIL")]
    print("=" * 50)
    print(f"总计 {len(all_rows)} 项，FAIL {len(fail)} 项")
    if fail:
        print("失败项: " + ", ".join(fail))
        sys.exit(1)
    sys.exit(0)


if __name__ == "__main__":
    main()
