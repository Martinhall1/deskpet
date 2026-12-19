"""真机录屏（官方 scrcpy 优先，失败回退 adb screenrecord）。

背景：vivo OriginOS 6 上 adb shell screenrecord 报 INVALID_LAYER_STACK（0 字节），
官方 scrcpy 通过 MediaCodec + Surface 采集可用（需屏幕点亮并解锁，熄屏时无视频帧）。

用法: python tools/record_screen.py [-d 秒] [-o 输出.mp4] [-s 序列号]
退出码: 0 成功 / 2 无设备 / 3 依赖缺失 / 4 执行失败
"""
import argparse
import os
import shutil
import subprocess
import sys
import time
from pathlib import Path

from common import OUTPUT_DIR, adb_shell, find_adb, require_device

DEVICE_TMP = "/sdcard/deskpet_record.mp4"
SCRCPY_DEFAULT_DIR = Path.home() / ".scrcpy"


def find_scrcpy():
    env = os.environ.get("SCRCPY")
    if env and Path(env).exists():
        return env
    w = shutil.which("scrcpy")
    if w:
        return w
    if SCRCPY_DEFAULT_DIR.is_dir():
        exes = sorted(SCRCPY_DEFAULT_DIR.glob("scrcpy-win64-*/scrcpy.exe"))
        if exes:
            return str(exes[-1])
    return None


def display_state(adb, serial):
    _, out, _ = adb_shell(adb, serial, ["dumpsys", "display"], timeout=30)
    for line in out.splitlines():
        s = line.strip()
        if s.startswith("mState="):
            return s.split("=", 1)[1].strip()
    return "UNKNOWN"


def verify_video(path):
    """用 imageio-ffmpeg 自带的 ffmpeg 解码验证（可选，未安装则跳过）。返回摘要字符串。"""
    try:
        import imageio_ffmpeg
        ff = imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return None
    r = subprocess.run([ff, "-hide_banner", "-i", str(path)], capture_output=True, text=True,
                       errors="replace", timeout=60)
    info = [l.strip() for l in r.stderr.splitlines() if "Duration" in l or "Video:" in l]
    d = subprocess.run([ff, "-v", "error", "-i", str(path), "-f", "null", "-"],
                       capture_output=True, text=True, errors="replace", timeout=120)
    return {"decode_ok": d.returncode == 0, "info": [x[:160] for x in info[:2]]}


def record_with_scrcpy(scrcpy, adb, serial, duration, out_path):
    env = dict(os.environ)
    env["ADB"] = adb  # 复用已有 adb，避免版本冲突
    cmd = [scrcpy, "-s", serial, "--no-audio", "--no-playback", "--no-control",
           f"--record={out_path}", f"--time-limit={duration}"]
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=duration + 30,
                           errors="replace", env=env)
    except subprocess.TimeoutExpired:
        return False, "scrcpy 超时"
    ok = r.returncode == 0 and out_path.exists() and out_path.stat().st_size > 10_000
    return ok, (r.stderr or r.stdout or "").strip()[-300:]


def record_with_adb(adb, serial, duration, out_path):
    adb_shell(adb, serial, ["rm", "-f", DEVICE_TMP])
    subprocess.run([adb, "-s", serial, "shell", "screenrecord", "--time-limit", str(duration), DEVICE_TMP],
                   timeout=duration + 20, capture_output=True)
    r = subprocess.run([adb, "-s", serial, "pull", DEVICE_TMP, str(out_path)],
                       capture_output=True, text=True, timeout=60, errors="replace")
    adb_shell(adb, serial, ["rm", "-f", DEVICE_TMP])
    ok = r.returncode == 0 and out_path.exists() and out_path.stat().st_size > 10_000
    return ok, (r.stdout or r.stderr or "").strip()[-200:]


def main():
    p = argparse.ArgumentParser(description="设备录屏（scrcpy 优先，回退 adb screenrecord）")
    p.add_argument("-d", "--duration", type=int, default=10, help="录制秒数（1-180，默认 10）")
    p.add_argument("-o", "--output", default=str(OUTPUT_DIR / "screen_record.mp4"))
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    p.add_argument("--method", choices=["auto", "scrcpy", "adb"], default="auto")
    args = p.parse_args()
    args.duration = max(1, min(args.duration, 180))

    adb, serial = require_device(args.serial)
    out_path = Path(args.output)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    if out_path.exists():
        try:
            out_path.unlink()
        except OSError:
            # 旧文件被占用时（如并发录制/残留句柄）改用带时间戳的新文件名，不中断录制
            out_path = out_path.with_name(f"{out_path.stem}_{time.strftime('%H%M%S')}{out_path.suffix}")
            print(f"提示：原输出文件被占用，改写 {out_path.name}")

    state = display_state(adb, serial)
    if state != "ON":
        print(f"FAIL：屏幕未点亮（mState={state}），scrcpy 采集不到画面。请点亮并解锁手机后重试。")
        sys.exit(4)

    scrcpy = find_scrcpy() if args.method in ("auto", "scrcpy") else None
    errors = []
    if scrcpy:
        print(f"使用 scrcpy 录制 {args.duration}s ...")
        ok, msg = record_with_scrcpy(scrcpy, adb, serial, args.duration, out_path)
        if ok:
            v = verify_video(out_path)
            print(f"PASS：{out_path} ({out_path.stat().st_size // 1024} KB)")
            if v:
                print(f"解码验证: {'PASS' if v['decode_ok'] else 'FAIL'}  {v['info'][0] if v['info'] else ''}")
                if len(v["info"]) > 1:
                    print(f"  {v['info'][1]}")
            sys.exit(0)
        errors.append(f"scrcpy: {msg}")
        if args.method == "scrcpy":
            print("FAIL：" + errors[-1])
            sys.exit(4)

    if args.method in ("auto", "adb"):
        print(f"使用 adb screenrecord 录制 {args.duration}s ...")
        ok, msg = record_with_adb(adb, serial, args.duration, out_path)
        if ok:
            print(f"PASS：{out_path} ({out_path.stat().st_size // 1024} KB)")
            sys.exit(0)
        errors.append(f"adb screenrecord: {msg}")

    print("FAIL：录屏失败")
    for e in errors:
        print("  " + e[:250])
    sys.exit(4)


if __name__ == "__main__":
    main()
