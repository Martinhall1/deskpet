"""DeskPet 眼睛实时调试客户端（仅 Debug 版 APK 可用）。

通过 adb 广播把命令发给手机上的 Debug 版 DeskPet，结果从 logcat 读取，
因此调整眼睛参数不需要重新编译安装。

用法示例：
  python tools/eyes.py style A
  python tools/eyes.py emotion happy --intensity 0.8 --duration 3000
  python tools/eyes.py look --x 0.5 --y -0.2
  python tools/eyes.py blink
  python tools/eyes.py wink --side left
  python tools/eyes.py sleep / wake
  python tools/eyes.py config eye_width 320
  python tools/eyes.py config eye_spacing 480
  python tools/eyes.py state
  python tools/eyes.py export artifacts/phase1/params.json
  python tools/eyes.py import artifacts/phase1/params.json
  python tools/eyes.py reset

退出码: 0 成功 / 2 无设备或引擎未就绪 / 4 执行失败
"""
import argparse
import base64
import json
import subprocess
import sys
import time
from pathlib import Path

from common import require_device

ACTION = "com.deskpet.eyes.CMD"
PKG = "com.deskpet.eyes"
TAG = "DeskPetDebug"


def _adb(adb, serial, *args, timeout=25):
    return subprocess.run([adb, "-s", serial] + list(args),
                          capture_output=True, text=True, timeout=timeout, errors="replace")


def _log_lines(adb, serial, tag):
    r = _adb(adb, serial, "logcat", "-d", "-s", tag)
    return [l.strip() for l in (r.stdout or "").splitlines() if l.strip()]


def send(cmd, serial=None, wait=2.5):
    """发送一条调试命令，返回解析后的 JSON 结果（dict）。"""
    adb, serial = require_device(serial)
    before = len(_log_lines(adb, serial, TAG))
    # adb shell 只接受整串命令，这里手动加单引号，避免 # / 空格被远端 shell 拆掉
    remote = f"am broadcast -a {ACTION} -p {PKG} --es cmd '{cmd}'"
    r = _adb(adb, serial, "shell", remote)
    if r.returncode != 0:
        raise RuntimeError(f"广播失败: {(r.stderr or r.stdout or '').strip()[:200]}")
    deadline = time.time() + wait
    while time.time() < deadline:
        lines = _log_lines(adb, serial, TAG)
        fresh = [l for l in lines[before:] if "DBG " in l]
        if fresh:
            payload = fresh[-1].split("DBG ", 1)[1].strip()
            try:
                return json.loads(payload)
            except json.JSONDecodeError:
                return {"ok": False, "raw": payload}
        time.sleep(0.15)
    return {"ok": False, "error": "timeout_no_result"}


def main():
    p = argparse.ArgumentParser(description="DeskPet 眼睛实时调试（Debug 版）")
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    p.add_argument("--json", action="store_true", help="输出原始 JSON")

    sub = p.add_subparsers(dest="cmd", required=True)

    sp = sub.add_parser("style", help="切换基础造型 A/B/C")
    sp.add_argument("style", nargs="?", choices=["A", "B", "C", "a", "b", "c"])

    sp = sub.add_parser("emotion", help="设置表情")
    sp.add_argument("emotion")
    sp.add_argument("--intensity", type=float, default=1.0)
    sp.add_argument("--duration", type=int, default=0, help="保持毫秒数，0 表示一直保持")

    sp = sub.add_parser("look", help="看向归一化坐标 (-1..1)")
    sp.add_argument("--x", type=float, required=True)
    sp.add_argument("--y", type=float, required=True)

    sub.add_parser("blink", help="触发眨眼")

    sp = sub.add_parser("wink", help="单眼眨眼")
    sp.add_argument("--side", choices=["left", "right"], default="left")

    sub.add_parser("sleep", help="进入睡眠")
    sub.add_parser("wake", help="唤醒")
    sub.add_parser("reset", help="恢复默认参数与状态")
    sub.add_parser("state", help="读取实时状态")

    sp = sub.add_parser("config", help="修改单个参数")
    sp.add_argument("key")
    sp.add_argument("value")

    sp = sub.add_parser("export", help="导出参数 JSON")
    sp.add_argument("file")

    sp = sub.add_parser("import", help="导入参数 JSON")
    sp.add_argument("file")

    sp = sub.add_parser("tap", help="模拟屏幕点击（px）")
    sp.add_argument("--x", type=float, required=True)
    sp.add_argument("--y", type=float, required=True)

    args = p.parse_args()

    if args.cmd == "style":
        command = f"style {args.style}" if args.style else "style"
    elif args.cmd == "emotion":
        command = f"emotion {args.emotion} {args.intensity:.2f} {args.duration}"
    elif args.cmd == "look":
        command = f"look {args.x:.4f} {args.y:.4f}"
    elif args.cmd == "blink":
        command = "blink"
    elif args.cmd == "wink":
        command = f"wink {args.side}"
    elif args.cmd == "sleep":
        command = "sleep"
    elif args.cmd == "wake":
        command = "wake"
    elif args.cmd == "reset":
        command = "reset"
    elif args.cmd == "state":
        command = "state"
    elif args.cmd == "config":
        command = f"cfg {args.key} {args.value}"
    elif args.cmd == "export":
        command = "export"
    elif args.cmd == "import":
        path = Path(args.file)
        if not path.exists():
            print(f"错误：文件不存在 {path}")
            sys.exit(2)
        payload = base64.b64encode(path.read_bytes()).decode("ascii")
        command = f"import {payload}"
    elif args.cmd == "tap":
        command = f"tap {args.x:.0f} {args.y:.0f}"
    else:
        print("未知命令")
        sys.exit(1)

    result = send(command, args.serial)

    if args.cmd == "export" and result.get("ok"):
        path = Path(args.file)
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(json.dumps(result.get("config", {}), ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"PASS：参数已导出到 {path}")
        sys.exit(0)

    if args.cmd == "state":
        if args.json:
            print(json.dumps(result, ensure_ascii=False, indent=2))
        elif "error" in result:
            print(f"FAIL  {result.get('error')}")
        else:
            print(
                f"style={result.get('style')} emotion={result.get('emotion')} "
                f"behavior={result.get('behavior')} fps={result.get('fps')} "
                f"eye={result.get('eye_w')}x{result.get('eye_h')} spacing={result.get('spacing')} "
                f"lid={result.get('lid_top')}/{result.get('lid_bot')} "
                f"gaze={result.get('gaze_x')},{result.get('gaze_y')} blink_count={result.get('blink_count')}"
            )
        sys.exit(0 if "error" not in result else 4)

    if args.json:
        print(json.dumps(result, ensure_ascii=False, indent=2))
    else:
        if result.get("ok"):
            print(
                f"PASS  style={result.get('style')} emotion={result.get('emotion')} "
                f"behavior={result.get('behavior')} fps={result.get('fps')} "
                f"eye={result.get('eye_w')}x{result.get('eye_h')} spacing={result.get('spacing')}"
            )
        else:
            print(f"FAIL  {json.dumps(result, ensure_ascii=False)}")

    sys.exit(0 if result.get("ok") else 4)


if __name__ == "__main__":
    main()
