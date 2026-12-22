"""测试入口（本地单元测试 / WSA 或真机冒烟）。

用法:
  python tools/run_tests.py --smoke [--target wsa|vivo] [--no-build] [--skip-install]
      DeskPet 语音冒烟：编译→安装→启动→双击手势→Mock 会话（零付费）→日志断言→SQLite→停止
  python tools/run_tests.py [--project 路径]
      默认：运行 Gradle 单元测试 testDebugUnitTest

退出码: 0 全部 PASS / 2 无设备 / 3 无工程 / 4 任一步骤 FAIL
"""
import argparse
import json
import subprocess
import sys
import time
from pathlib import Path

from common import android_env, adb_shell, require_target, save_raw

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
PY = sys.executable
PKG = "com.deskpet.eyes"
VOICE_TAGS = ["DeskPetVoice", "DeskPetDebug", "DeskPetEyes"]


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


def logs(adb, serial):
    _, out, _ = adb_shell(adb, serial, ["logcat", "-d", "-s"] + VOICE_TAGS, timeout=60)
    return out or ""


def debug_cmd(adb, serial, cmd, wait=3.0, clear=False):
    """通过 Debug 广播通道发命令，返回结果 JSON。"""
    if clear:
        adb_shell(adb, serial, ["logcat", "-c"], timeout=30)
    before = len(logs(adb, serial).splitlines())
    remote = f"am broadcast -a com.deskpet.eyes.CMD -p {PKG} --es cmd '{cmd}'"
    adb_shell(adb, serial, [remote], timeout=30)
    deadline = time.time() + wait
    while time.time() < deadline:
        lines = logs(adb, serial).splitlines()
        fresh = [l for l in lines[before:] if "DBG " in l]
        if fresh:
            payload = fresh[-1].split("DBG ", 1)[1].strip()
            try:
                return json.loads(payload)
            except json.JSONDecodeError:
                return {"ok": False, "raw": payload}
        time.sleep(0.2)
    return {"ok": False, "error": "timeout"}


def wait_top(adb, serial, needle, timeout=10.0):
    """等待指定 Activity 成为前台，返回是否成功。"""
    deadline = time.time() + timeout
    while time.time() < deadline:
        _, out, _ = adb_shell(adb, serial, ["dumpsys activity activities"], timeout=30)
        if needle in (out or ""):
            return True
        time.sleep(0.5)
    return False


def smoke(args):
    results = []
    adb, serial = require_target(args.target, args.serial)

    if not args.no_build:
        ok, _ = run_step("build", ["tools/build.py", "--offline", "--target", args.target] + (["--project", args.project] if args.project else []), timeout=1200)
        results.append(("增量编译", ok))
        if not ok:
            return results

    if not args.skip_install:
        ok, _ = run_step("install", ["tools/deploy.py", "--target", args.target] + (["-s", serial] if args.serial else []), timeout=400, tail=2)
        results.append(("安装 APK", ok))
        if not ok:
            return results

    # 免弹窗授权（WSA / 真机都适用；失败不影响后续，仅提示）
    adb_shell(adb, serial, ["pm", "grant", PKG, "android.permission.RECORD_AUDIO"], timeout=30)

    ok, _ = run_step("launch", ["tools/launch.py", "--package", PKG, "--activity", ".MainActivity",
                                "--target", args.target] + (["-s", serial] if args.serial else []), timeout=90)
    results.append(("启动 APP", ok))
    if not ok:
        return results
    time.sleep(3.5)

    shot1 = str(TOOLS / "output" / "smoke_idle.png")
    ok, _ = run_step("screenshot", ["tools/screenshot.py", "-o", shot1, "--target", args.target] +
                     (["-s", serial] if args.serial else []), timeout=90)
    # WSA 首次绘制可能晚于应用启动：黑屏/过小的截图重拍一次再判定
    if Path(shot1).stat().st_size < 5000:
        time.sleep(2.5)
        ok, _ = run_step("screenshot-retry", ["tools/screenshot.py", "-o", shot1, "--target", args.target] +
                         (["-s", serial] if args.serial else []), timeout=90)
    results.append(("待机截图", ok))

    # 双击手势（两次点击需在同一条 shell 命令里，保证间隔 < 280ms）
    adb_shell(adb, serial, ["am", "start", "-n", f"{PKG}/.MainActivity"], timeout=30)
    ready = wait_top(adb, serial, f"{PKG}/.MainActivity")
    print(f"  MainActivity 在前台: {ready}")
    time.sleep(1.2)
    double_tap = False
    for attempt in range(2):
        adb_shell(adb, serial, ["logcat", "-c"], timeout=30)
        adb_shell(adb, serial, ["input tap 60 60; input tap 60 60"], timeout=25)
        time.sleep(1.5)
        double_tap = "DOUBLE_TAP" in logs(adb, serial)
        if double_tap:
            break
        print(f"  双击未生效，重试第 {attempt + 1} 次")
    print(f"\n--- 双击手势 : {'PASS' if double_tap else 'FAIL'} ---")
    results.append(("双击手势", double_tap))

    # 关闭可能弹出的设置页（没有 Key 时双击会进设置），再回到眼睛界面
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_BACK"], timeout=20)
    time.sleep(1.0)
    adb_shell(adb, serial, ["am", "start", "-n", f"{PKG}/.MainActivity"], timeout=30)
    time.sleep(1.2)

    # Mock 会话（本地事件流，零付费）
    adb_shell(adb, serial, ["logcat", "-c"], timeout=30)
    mock = debug_cmd(adb, serial, "voice mock", wait=4.0)
    print(f"  voice mock -> {mock}")
    time.sleep(args.mock_seconds)
    session = debug_cmd(adb, serial, "voice", wait=3.0)
    print(f"  voice state -> {session}")

    # 结束会话并检查资源释放 + SQLite
    stop = debug_cmd(adb, serial, "voice stop", wait=3.0)
    print(f"  voice stop -> {stop}")
    time.sleep(0.6)

    _, raw_logs, _ = adb_shell(adb, serial, ["logcat", "-d", "-s", "DeskPetVoice"], timeout=60)
    raw_logs = raw_logs or ""
    checks = {
        "AUDIO_IN(录音初始化)": "AUDIO_IN session=" in raw_logs,
        "LISTENING": "STATE LISTENING" in raw_logs,
        "THINKING": "STATE THINKING" in raw_logs,
        "SPEAKING": "STATE SPEAKING" in raw_logs,
        "流式音频写入": "MOCK_ROUND 1 done" in raw_logs,
        "用户转录入库": "DB_MSG role=user" in raw_logs,
        "模型转录入库": "DB_MSG role=assistant" in raw_logs,
        "会话指标(轮数>0)": (session.get("session", {}).get("turns") or 0) > 0,
    }
    for name, passed in checks.items():
        print(f"  {'PASS' if passed else 'FAIL'}  {name}")
    results.append(("Mock 会话事件链", all(checks.values())))

    released = "SESSION_STOP" in raw_logs and "AUDIO_RELEASED" in raw_logs
    results.append(("会话结束与资源释放", released))

    db = debug_cmd(adb, serial, "db", wait=3.0)
    last = db.get("last") or {}
    db_ok = isinstance(last, dict) and (last.get("messages") or 0) >= 2
    print(f"  SQLite 最近会话 -> {last}")
    results.append(("SQLite 聊天记录", db_ok))

    shot2 = str(TOOLS / "output" / "smoke_after.png")
    ok, _ = run_step("screenshot2", ["tools/screenshot.py", "-o", shot2, "--target", args.target] +
                     (["-s", serial] if args.serial else []), timeout=90)
    results.append(("结束截图", ok))

    ok, _ = run_step("stop", ["tools/launch.py", "--package", PKG, "--stop",
                              "--target", args.target] + (["-s", serial] if args.serial else []), timeout=60, tail=1)
    results.append(("停止 APP", ok))
    return results


def main():
    p = argparse.ArgumentParser(description="测试入口")
    p.add_argument("--smoke", action="store_true", help="端到端冒烟测试（默认 WSA）")
    p.add_argument("-s", "--serial", help="ADB 设备序列号（优先于 --target）")
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa", help="目标设备：wsa（默认）/ vivo")
    p.add_argument("--project", help="Gradle 工程目录（默认自动选择）")
    p.add_argument("--no-build", action="store_true", help="跳过编译步骤")
    p.add_argument("--skip-install", action="store_true", help="跳过安装步骤")
    p.add_argument("--mock-seconds", type=int, default=7, help="Mock 会话观察时长")
    args = p.parse_args()

    if args.smoke:
        t0 = time.time()
        results = smoke(args)
        print(f"\n===== 冒烟测试汇总（{time.time()-t0:.1f}s, target={args.target}）=====")
        for name, ok in results:
            print(f"  {'PASS' if ok else 'FAIL'}  {name}")
        all_ok = all(ok for _, ok in results) and len(results) >= 5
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
