"""DeskPet 开发工具公共模块：命令执行、ADB 调用、输出与退出码约定。

退出码：0 成功；1 参数/环境错误；2 目标未找到（设备/文件）；3 依赖缺失；4 执行超时或失败。
"""
import argparse
import json
import shutil
import subprocess
import sys
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
OUTPUT_DIR = TOOLS_DIR / "output"
RAW_DIR = OUTPUT_DIR / "raw"

for d in (OUTPUT_DIR, RAW_DIR):
    d.mkdir(parents=True, exist_ok=True)


def eprint(*args):
    print(*args, file=sys.stderr)


def out_json(data):
    print(json.dumps(data, ensure_ascii=False, indent=2, default=str))


def run(cmd, timeout=60, capture=True, cwd=None, env=None):
    """执行本地命令，返回 (code, stdout, stderr)。超时返回码 124。"""
    try:
        p = subprocess.run(
            cmd, capture_output=capture, text=True,
            timeout=timeout, cwd=cwd, errors="replace", env=env,
        )
        return p.returncode, p.stdout or "", p.stderr or ""
    except FileNotFoundError:
        return 127, "", f"command not found: {cmd[0]}"
    except subprocess.TimeoutExpired:
        return 124, "", f"timeout after {timeout}s: {' '.join(cmd)}"


def _user_env(name):
    """读取 Windows 用户级环境变量（当前进程可能尚未继承新设置的值）。"""
    try:
        import winreg
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment") as k:
            val, _ = winreg.QueryValueEx(k, name)
            return val
    except Exception:
        return None


def android_env(extra=None):
    """返回补齐 JAVA_HOME / ANDROID_HOME 的命令环境；不修改系统级配置。"""
    import os
    env = dict(os.environ)
    defaults = {
        "JAVA_HOME": Path.home() / ".jdks" / "temurin-17",
        "ANDROID_HOME": Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk",
    }
    for key, fallback in defaults.items():
        if not env.get(key):
            env[key] = _user_env(key) or str(fallback)
    env.setdefault("ANDROID_SDK_ROOT", env["ANDROID_HOME"])
    if extra:
        env.update(extra)
    return env


def find_adb():
    adb = shutil.which("adb")
    if not adb:
        eprint("错误：未找到 adb，请确认 platform-tools 在 PATH 中")
        sys.exit(3)
    return adb


def list_devices(adb):
    code, out, _ = run([adb, "devices"])
    devices = []
    for line in out.splitlines()[1:]:
        line = line.strip()
        if line and "\t" in line:
            serial, state = line.split("\t", 1)
            devices.append((serial, state.strip()))
    return devices, out


def require_device(serial=None):
    """返回可用的 adb 与设备序列号。无设备或离线时退出码 2。"""
    adb = find_adb()
    devices, _ = list_devices(adb)
    if serial:
        for s, st in devices:
            if s == serial and st == "device":
                return adb, s
        eprint(f"错误：设备 {serial} 不在线（当前: {devices}）")
        sys.exit(2)
    online = [s for s, st in devices if st == "device"]
    if not online:
        eprint("错误：无在线 Android 设备。请检查 USB 连接和手机上的 USB 调试授权。")
        sys.exit(2)
    if len(online) > 1:
        eprint(f"错误：检测到多台设备 {online}，请用 -s <序列号> 指定。")
        sys.exit(2)
    return adb, online[0]


def adb_shell(adb, serial, args, timeout=30):
    return run([adb, "-s", serial, "shell"] + args, timeout=timeout)


def save_raw(name, content):
    """原始详细日志保存到 tools/output/raw/，返回路径。"""
    path = RAW_DIR / name
    path.write_text(content, encoding="utf-8", errors="replace")
    return path


def add_device_arg(parser):
    parser.add_argument("-s", "--serial", help="ADB 设备序列号（多设备时必填）")


def add_json_arg(parser):
    parser.add_argument("--json", action="store_true", help="输出结构化 JSON")


def parse_args(desc):
    p = argparse.ArgumentParser(description=desc)
    return p
