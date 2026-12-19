"""Phase 1.5b：三种角色方向（A 极简眼睛 / B 极简面部 / C 极简小狗）的截图与对比物料。

子命令：
  capture   采集三方案 × 四状态（自然待机 / 开心 / 聆听 / 睡眠）截图
  build     生成横向对比图 + 并排对比视频（需要三个角色演示视频已存在）
  all       capture + build

用法：
  python tools/char_compare.py capture --target wsa
  python tools/char_compare.py build
  python tools/char_compare.py all --target wsa

输出：artifacts/phase1_5b/*.png 与 comparison.mp4
退出码：0 成功 / 2 设备不可用 / 4 采集或合成失败
"""
import argparse
import subprocess
import sys
import time
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
sys.path.insert(0, str(TOOLS))

import eyes  # noqa: E402
import visual_capture  # noqa: E402
from common import require_target  # noqa: E402

OUT_DIR = ROOT / "artifacts" / "phase1_5b"
KINDS = [("a", "A 极简眼睛"), ("b", "B 极简面部"), ("c", "C 极简小狗")]
STATES = ["idle", "happy", "listen", "sleep"]


def shot(out, target, serial=None):
    adb, dev = require_target(target, serial)
    out.parent.mkdir(parents=True, exist_ok=True)
    with open(out, "wb") as f:
        r = subprocess.run([adb, "-s", dev, "exec-out", "screencap", "-p"],
                           stdout=f, stderr=subprocess.PIPE, timeout=40)
    if r.returncode != 0 or out.stat().st_size < 1000:
        raise RuntimeError(f"截图失败 {out}")
    return out


def capture(target, serial, out_dir):
    eyes._TARGET["value"] = target
    adb, dev = require_target(target, serial)
    subprocess.run([adb, "-s", dev, "shell", "am", "start", "-n", "com.deskpet.eyes/.MainActivity"],
                   capture_output=True, text=True, timeout=60)
    time.sleep(2.0)
    res = eyes.send("state", serial, wait=1.0)
    if "character" not in res:
        print(f"FAIL：应用未就绪 {res}")
        sys.exit(4)
    for kind, _label in KINDS:
        eyes.send("wake", serial, wait=0.4)
        eyes.send(f"char {kind}", serial, wait=0.8)
        eyes.send("pose sit", serial, wait=0.5)
        time.sleep(1.6)
        shot(out_dir / f"{kind}_idle.png", target, serial)

        eyes.send("action hop 1100", serial, wait=0.4)
        time.sleep(0.15)
        shot(out_dir / f"{kind}_happy.png", target, serial)
        time.sleep(1.2)

        eyes.send("pose listen", serial, wait=0.5)
        time.sleep(1.5)
        shot(out_dir / f"{kind}_listen.png", target, serial)

        eyes.send("sleep", serial, wait=0.4)
        if kind == "a":
            # A 方案睡眠 2.6s 后整屏渐黑（省电），截图取「困倦闭眼」的可视状态
            eyes.send("emotion sleepy 1.0", serial, wait=0.4)
            time.sleep(1.0)
        else:
            time.sleep(3.6)
        shot(out_dir / f"{kind}_sleep.png", target, serial)
        eyes.send("wake", serial, wait=0.4)


def build(out_dir):
    imgs, labels = [], []
    for state in STATES:
        for kind, label in KINDS:
            p = out_dir / f"{kind}_{state}.png"
            if not p.exists():
                print(f"FAIL：缺少截图 {p}")
                return 4
            imgs.append(p)
            labels.append(f"{label} · {state}")
    grid = out_dir / "comparison_styles.png"
    visual_capture.grid(imgs, grid, cols=3, labels=labels,
                        title="DeskPet Phase 1.5b 三种视觉方向对比（列：A/B/C，行：待机/开心/聆听/睡眠）")
    print(f"PASS：{grid}")

    import imageio_ffmpeg
    ff = imageio_ffmpeg.get_ffmpeg_exe()
    videos = [out_dir / f"char_{k}.mp4" for k, _ in KINDS]
    if not all(v.exists() for v in videos):
        print("SKIP：三个角色演示视频未齐，暂不合成并排对比视频")
        return 0
    out = out_dir / "comparison.mp4"
    cmd = [ff, "-y"]
    for v in videos:
        cmd += ["-i", str(v)]
    cmd += [
        "-filter_complex",
        "[0:v]scale=640:288,fps=30[v0];[1:v]scale=640:288,fps=30[v1];"
        "[2:v]scale=640:288,fps=30[v2];[v0][v1][v2]hstack=inputs=3[v]",
        "-map", "[v]", "-c:v", "libx264", "-pix_fmt", "yuv420p",
        "-movflags", "+faststart", str(out),
    ]
    r = subprocess.run(cmd, capture_output=True, text=True, errors="replace", timeout=600)
    if r.returncode != 0 or not out.exists():
        print(f"FAIL：对比视频合成失败 {r.stderr[-300:]}")
        return 4
    print(f"PASS：{out} ({out.stat().st_size // 1024} KB)")
    return 0


def main():
    p = argparse.ArgumentParser(description="三角色方向截图与对比物料")
    p.add_argument("cmd", choices=["capture", "build", "all"])
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    p.add_argument("-s", "--serial")
    p.add_argument("--out-dir", default=str(OUT_DIR))
    args = p.parse_args()

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    if args.cmd in ("capture", "all"):
        capture(args.target, args.serial, out_dir)
    if args.cmd in ("build", "all"):
        sys.exit(build(out_dir))


if __name__ == "__main__":
    main()
