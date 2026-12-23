"""DeskPet 开发工具公共模块：命令执行、ADB 调用、输出与退出码约定。

退出码：0 成功；1 参数/环境错误；2 目标未找到（设备/文件）；3 依赖缺失；4 执行超时或失败。
"""
import argparse
import json
import shutil
import subprocess
import sys
import time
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


# ---------------- 双设备（WSA / vivo）目标解析 ----------------

# WSA 通过 emulator 传输注册到本机 adb；也兼容经典的 127.0.0.1:58526 连接方式
WSA_PREFIXES = ("emulator-", "127.0.0.1:", "localhost:")
WSA_ADB_ADDR = "127.0.0.1:58526"


def is_wsa_serial(serial):
    return serial.startswith(WSA_PREFIXES)


def _poll_device(adb, predicate, timeout):
    """轮询等待满足 predicate 的设备上线，返回 (devices, 命中的序列号列表)。"""
    deadline = time.time() + timeout
    devices = []
    while time.time() < deadline:
        devices, _ = list_devices(adb)
        hits = [s for s, st in devices if st == "device" and predicate(s)]
        if hits:
            return devices, hits
        time.sleep(0.5)
    devices, _ = list_devices(adb)
    return devices, [s for s, st in devices if st == "device" and predicate(s)]


def require_target(target=None, serial=None):
    """按 target 解析设备，返回 (adb, serial)。

    target: wsa（默认）| vivo；显式 -s 序列号优先。
    规则：默认只在 WSA 上开发测试；WSA 不可用时直接报错，
    绝不自动把 APK 装到 vivo 真机。
    """
    adb = find_adb()
    # adb server 可能因环境重启而退出，这里统一拉起并等待设备重新注册
    run([adb, "start-server"], timeout=30)
    devices = _poll_device(adb, lambda s: True, 8.0)[0]

    if serial:
        for s, st in devices:
            if s == serial and st == "device":
                return adb, s
        # 指定的可能是 WSA 默认地址，尝试主动连接一次
        if serial == WSA_ADB_ADDR:
            run([adb, "connect", WSA_ADB_ADDR], timeout=10)
            devices, hits = _poll_device(adb, lambda x: x == serial, 5.0)
            if hits:
                return adb, hits[0]
        eprint(f"错误：设备 {serial} 不在线（当前: {[(s, st) for s, st in devices]}）")
        sys.exit(2)

    name = (target or "wsa").lower()
    if name == "wsa":
        # WSA 常以 TCP 方式接入（127.0.0.1:58526）。adb server 重启后该连接会丢失，
        # 因此每次解析 WSA 都先主动 connect 一次，再轮询（避免拿到已失效的 emulator-xxxx）。
        run([adb, "connect", WSA_ADB_ADDR], timeout=10)
        _, hits = _poll_device(adb, is_wsa_serial, 6.0)
        if not hits:
            run([adb, "connect", WSA_ADB_ADDR], timeout=10)
            _, hits = _poll_device(adb, is_wsa_serial, 5.0)
        if not hits:
            eprint("错误：WSA 不可用（未发现 emulator-/127.0.0.1 设备）。")
            eprint("  请在 Windows「WSA 设置 → 开发人员」中开启开发人员模式并保持 WSA 运行。")
            eprint("  如确需真机测试，请显式指定 --target vivo。")
            sys.exit(2)
        # 同一 WSA 可能同时暴露 emulator-xxxx 与 127.0.0.1:58526；其中一个可能已失效，
        # 逐个用 shell echo 探活，取第一个真正可用的，避免装到失效通道上。
        alive = []
        for s in hits:
            code, out, _ = run([adb, "-s", s, "shell", "echo", "ok"], timeout=15)
            if code == 0 and "ok" in (out or ""):
                alive.append(s)
        if not alive:
            eprint(f"错误：WSA 设备存在但无响应 {hits}")
            sys.exit(2)
        # 优先本地 emulator 通道（比 TCP 连接更稳定）
        alive.sort(key=lambda s: 0 if s.startswith("emulator-") else 1)
        if len(alive) > 1:
            eprint(f"提示：检测到多个可用 WSA 设备 {alive}，使用 {alive[0]}")
        return adb, alive[0]

    if name == "vivo":
        _, hits = _poll_device(adb, lambda s: not is_wsa_serial(s), 3.0)
        if not hits:
            eprint("错误：未找到 vivo 真机（无可用 USB 设备）。")
            sys.exit(2)
        return adb, hits[0]

    eprint(f"错误：未知 target {name}（可选：wsa / vivo）")
    sys.exit(1)


def adb_shell(adb, serial, args, timeout=30):
    return run([adb, "-s", serial, "shell"] + args, timeout=timeout)


def save_raw(name, content):
    """原始详细日志保存到 tools/output/raw/，返回路径。"""
    path = RAW_DIR / name
    path.write_text(content, encoding="utf-8", errors="replace")
    return path


def add_device_arg(parser):
    parser.add_argument("-s", "--serial", help="ADB 设备序列号（多设备时必填，优先级高于 --target）")


def add_target_arg(parser, default="wsa"):
    parser.add_argument(
        "--target", choices=["wsa", "vivo"], default=default,
        help="目标设备：wsa（默认，开发测试）/ vivo（真机验收）",
    )


def add_json_arg(parser):
    parser.add_argument("--json", action="store_true", help="输出结构化 JSON")


def parse_args(desc):
    p = argparse.ArgumentParser(description=desc)
    return p
