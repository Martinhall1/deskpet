"""场景录屏 + 关键帧提取（WSA 优先）。

场景：
  idle      60s 自然待机（眨眼 / 视线意图 / 小动作）
  emotions  30s 逐一展示 14 种表情
  touch     30s 触摸互动（轻点 / 连点 / 长按 / 拖动 / 快划）
  voice     30s 模拟语音会话（Mock 供应商，六状态联动）

用法:
  python tools/record_scene.py idle --target wsa
  python tools/record_scene.py voice --target wsa

输出：artifacts/phase1_5/<scene>.mp4 与 artifacts/phase1_5/<scene>_frames.png
退出码：0 成功 / 2 设备不可用 / 4 失败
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
from common import require_target  # noqa: E402

REMOTE = "/sdcard/deskpet_scene.mp4"
PKG = "com.deskpet.eyes"


def sh(adb, dev, *args, timeout=60):
    return subprocess.run([adb, "-s", dev, "shell"] + list(args),
                          capture_output=True, text=True, timeout=timeout, errors="replace")


def scene_idle(serial, dur):
    eyes.send("wake", serial)
    time.sleep(0.4)
    eyes.send("reset", serial)
    time.sleep(0.4)
    eyes.send("cfg idle 1", serial)
    deadline = time.time() + dur
    while time.time() < deadline:
        time.sleep(0.5)


def scene_emotions(serial, dur):
    emotions = ["neutral", "happy", "curious", "confused", "surprised", "sad", "sleepy",
                "excited", "shy", "concerned", "angry", "playful", "relaxed", "sleeping"]
    eyes.send("wake", serial)
    time.sleep(0.4)
    eyes.send("reset", serial)
    time.sleep(0.4)
    per = max(1.2, (dur - 2.0) / len(emotions))
    for e in emotions:
        eyes.send(f"emotion {e} 1.0 0", serial, wait=0.4)
        time.sleep(per - 0.4)
    eyes.send("emotion neutral 1.0 0", serial, wait=0.3)


def scene_touch(serial, dur, adb, dev):
    """真实触摸事件走 input tap/swipe，确保走的是线上手势链路。"""
    eyes.send("wake", serial)
    time.sleep(0.4)
    eyes.send("reset", serial)
    time.sleep(0.6)

    def tap(x, y, wait=0.6):
        sh(adb, dev, "input", "tap", str(x), str(y))
        time.sleep(wait)

    def swipe(x1, y1, x2, y2, ms, wait=0.8):
        sh(adb, dev, "input", "swipe", str(x1), str(y1), str(x2), str(y2), str(ms))
        time.sleep(wait)

    # 800x360 横屏下的眼睛中心
    lx, rx, ey = 274, 526, 176
    tap(lx, ey, 1.0)                 # 轻点左眼 → 单眼眨
    tap(lx, ey, 0.25)                # 连续轻点 → 好奇
    tap(lx, ey, 1.6)
    swipe(lx, ey, lx, ey, 1200, 1.6)  # 长按 → 开心 → 放松
    swipe(700, 90, 240, 280, 900, 1.0)  # 拖动 → 眼睛跟手
    swipe(200, 260, 640, 110, 900, 0.9)  # 反向拖动
    swipe(620, 180, 790, 175, 110, 1.2)  # 快速划过 → 注视方向
    tap(400, 40, 1.2)                # 轻点空白 → 看过去
    time.sleep(max(0.0, dur - 12.0))


def scene_voice(serial, dur):
    eyes.send("wake", serial)
    time.sleep(0.4)
    eyes.send("reset", serial)
    time.sleep(0.5)
    # 1) 真实事件流：Mock 供应商驱动 CONNECTING → LISTENING → THINKING → SPEAKING（零付费）
    eyes.send("voice mock", serial, wait=1.0)
    time.sleep(7.0)
    eyes.send("voice stop", serial, wait=1.0)
    time.sleep(0.6)
    # 2) 逐状态定格，便于逐帧核对视觉差异
    for st in ("CONNECTING", "LISTENING", "THINKING", "SPEAKING", "ERROR"):
        eyes.send(f"voice_state {st}", serial, wait=0.5)
        time.sleep(2.4)
    eyes.send("voice_state NONE", serial, wait=0.4)
    time.sleep(max(0.0, dur - 23.0))


def scene_boop(adb, dev, dur):
    """BoopFace 连续演示：表情、零付费 Mock 会话、语音状态、睡眠唤醒与皮肤。"""
    def send(command):
        sh(adb, dev, f"am broadcast -a com.deskpet.eyes.CMD -p {PKG} --es cmd '{command}'", timeout=10)

    steps = [
        ("wake", 0.8), ("voice_state NONE", 0.8),
        ("boop skin 0", 0.5), ("boop shape original", 0.8),
        ("emotion happy 1.0 0", 3.0), ("emotion curious 1.0 0", 3.0),
        ("emotion sad 1.0 0", 3.0), ("emotion neutral 1.0 0", 0.8),
        ("voice mock", 12.0), ("voice stop", 1.0),
        ("voice_state LISTENING", 2.5), ("voice_state THINKING", 2.5),
        ("voice_state SPEAKING", 3.0), ("voice_state NONE", 1.0),
        ("sleep", 4.0), ("wake", 2.0),
        ("boop skin 201", 3.0), ("boop skin 301", 3.0),
        ("boop skin 0", 0.8),
    ]
    t0 = time.time()
    for command, hold in steps:
        send(command)
        time.sleep(hold)
    time.sleep(max(0.0, dur - (time.time() - t0)))
    send("voice_state NONE")


def scene_boop_201(adb, dev, dur):
    """bot + 201 冰透蓝 3D：转头、表情、语音视觉状态与睡眠，不启动云端会话。"""
    def send(command):
        sh(adb, dev, f"am broadcast -a com.deskpet.eyes.CMD -p {PKG} --es cmd '{command}'", timeout=10)

    t0 = time.time()
    send("power toggle off")
    try:
        for command in ["wake", "voice_state NONE", "boop scale 1.25", "boop view 3d",
                        "boop shape bot", "boop skin 201", "boop gaze on", "emotion neutral 1.0 0",
                        "boop pupil size 55", "boop pupil highlight on", "boop pupil gaze auto"]:
            send(command)
            time.sleep(0.25)
        time.sleep(2.0)
        # 真实触摸拖动官方角色，验证转头/回正；起止点均位于角色内，不触发空白语音开关。
        sh(adb, dev, "input swipe 1200 540 1500 540 1600")
        time.sleep(1.2)
        sh(adb, dev, "input swipe 1500 540 1050 540 1600")
        time.sleep(1.2)
        for command, hold in [
            ("emotion happy 1.0 0", 3.5), ("emotion neutral 1.0 0", 0.8),
            ("voice_state CONNECTING", 2.0),
            ("voice_state LISTENING", 4.0), ("voice_state THINKING", 5.2),
            ("voice_state SPEAKING", 5.0), ("voice_state NONE", 0.8),
            ("sleep", 5.0), ("wake", 2.0), ("emotion neutral 1.0 0", 0.8),
        ]:
            send(command)
            time.sleep(hold)
        time.sleep(max(0.0, dur - (time.time() - t0) - 1.0))
    finally:
        for command in ["voice_state NONE", "boop scale 1.25", "boop view 3d", "boop shape bot",
                        "boop skin 201", "boop gaze on", "boop pupil gaze auto", "power toggle on", "power wake"]:
            send(command)
            time.sleep(0.2)


def make_char_scene(kind):
    """角色演示：待机 → 歪头 → 跳一下 → 摇尾 → 抬爪 → 竖耳聆听 → 趴下 → 打哈欠 → 睡。"""
    def fn(serial, dur):
        eyes.send("wake", serial, wait=0.4)
        eyes.send(f"char {kind}", serial, wait=0.9)
        eyes.send("pose sit", serial, wait=0.5)
        steps = [
            ("pose sit", 1.6),
            ("pose tilt", 2.0),
            ("action hop 1200", 1.8),
            ("pose wag", 1.8),
            ("pose paw", 2.0),
            ("pose listen", 2.0),
            ("pose lie", 2.0),
            ("action yawn 1800", 1.9),
            # A 方案睡眠会整屏渐黑，用「蜷缩」保持画面可看
            ("pose curl" if kind == "a" else "sleep", 2.4),
        ]
        t0 = time.time()
        for cmd, wait in steps:
            eyes.send(cmd, serial, wait=0.45)
            time.sleep(max(0.0, wait - 0.45))
        time.sleep(max(0.0, dur - (time.time() - t0) - 0.8))
        eyes.send("wake", serial, wait=0.3)
    return fn


def scene_face_lip(serial, dur):
    """说话口型演示：合成能量包络驱动嘴形（不调用云端）。"""
    eyes.send("lipdemo 16000", serial, wait=0.6)
    time.sleep(max(0.0, dur - 1.2))


def face_switch(serial):
    """切到 B 方案（Phase 1.6 主视觉）。"""
    eyes.send("wake", serial, wait=0.3)
    eyes.send("char b", serial, wait=0.7)
    eyes.send("pose sit", serial, wait=0.4)


def with_face(fn):
    def run(*args):
        face_switch(args[0])
        return fn(*args)
    return run


SCENES = {
    "idle": (60, scene_idle),
    "emotions": (30, scene_emotions),
    "touch": (30, scene_touch),
    "voice": (30, scene_voice),
    "boop": (48, scene_boop),
    "boop_201": (45, scene_boop_201),
    "pupil_demo": (45, scene_boop_201),
    "char_a": (22, make_char_scene("a")),
    "char_b": (22, make_char_scene("b")),
    "char_c": (22, make_char_scene("c")),
    "face_idle": (60, with_face(scene_idle)),
    "face_emotions": (30, with_face(scene_emotions)),
    "face_touch": (30, with_face(scene_touch)),
    "face_voice": (30, with_face(scene_face_lip)),
}


def extract_frames(video, out_png, count=6, cols=3):
    import imageio_ffmpeg
    from PIL import Image, ImageDraw, ImageFont
    ff = imageio_ffmpeg.get_ffmpeg_exe()
    tmp = ROOT / "tools" / "output" / "frames"
    tmp.mkdir(parents=True, exist_ok=True)
    for old in tmp.glob("f_*.png"):
        old.unlink()
    # 均匀抽取 count 帧
    r = subprocess.run([ff, "-hide_banner", "-i", str(video)], capture_output=True, text=True,
                       errors="replace")
    dur = 1.0
    for line in r.stderr.splitlines():
        if "Duration" in line:
            try:
                hh, mm, ss = line.split("Duration:")[1].split(",")[0].strip().split(":")
                dur = int(hh) * 3600 + int(mm) * 60 + float(ss)
            except Exception:
                pass
    secs = [dur * (i + 0.5) / count for i in range(count)]
    for i, s in enumerate(secs):
        subprocess.run([ff, "-y", "-ss", f"{s:.2f}", "-i", str(video), "-frames:v", "1",
                        str(tmp / f"f_{i:02d}.png")], capture_output=True)
    files = sorted(tmp.glob("f_*.png"))
    if not files:
        return None
    imgs = [Image.open(f).convert("RGB") for f in files]
    w, h = imgs[0].size
    cell_w = 480
    cell_h = int(h * cell_w / w)
    rows = (len(imgs) + cols - 1) // cols
    canvas = Image.new("RGB", (cols * cell_w + (cols + 1) * 8, rows * (cell_h + 26) + 8),
                       (8, 10, 14))
    draw = ImageDraw.Draw(canvas)
    try:
        font = ImageFont.truetype("C:/Windows/Fonts/msyh.ttc", 15)
    except Exception:
        font = ImageFont.load_default()
    for i, im in enumerate(imgs):
        r_, c_ = divmod(i, cols)
        x = 8 + c_ * (cell_w + 8)
        y = 8 + r_ * (cell_h + 26)
        canvas.paste(im.resize((cell_w, cell_h), Image.LANCZOS), (x, y))
        draw.text((x + 4, y + cell_h + 4), f"{secs[i]:.1f}s", fill=(150, 220, 235), font=font)
    canvas.save(out_png)
    return out_png


def main():
    p = argparse.ArgumentParser(description="场景录屏")
    p.add_argument("scene", choices=list(SCENES.keys()))
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    p.add_argument("-s", "--serial")
    p.add_argument("--out-dir", default=str(ROOT / "artifacts" / "phase1_5"))
    p.add_argument("--frames", type=int, default=6)
    args = p.parse_args()

    eyes._TARGET["value"] = args.target
    adb, dev = require_target(args.target, args.serial)
    dur, fn = SCENES[args.scene]
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    out_mp4 = out_dir / f"{args.scene}.mp4"

    sh(adb, dev, "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(2.0)
    print(f"开始录制 {args.scene}（{dur}s）…")
    if args.target == "vivo":
        # OriginOS 的 screenrecord 会报 INVALID_LAYER_STACK，复用已验证的 scrcpy 录制入口。
        if out_mp4.exists():
            out_mp4.unlink()
        rec = subprocess.Popen([
            sys.executable, str(TOOLS / "record_screen.py"), "-s", dev,
            "-d", str(dur), "-o", str(out_mp4), "--method", "scrcpy",
        ])
    else:
        sh(adb, dev, "rm", "-f", REMOTE)
        rec = subprocess.Popen([adb, "-s", dev, "shell", "screenrecord",
                                "--time-limit", str(dur), REMOTE],
                               stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(1.0)
    try:
        # 场景动作（touch 需要 adb 句柄，直接注入真实触摸事件）
        if args.scene in ("boop", "boop_201", "pupil_demo"):
            fn(adb, dev, dur)
        elif args.scene == "touch":
            scene_touch(args.serial, dur, adb, dev)
        elif args.scene == "face_touch":
            face_switch(args.serial)
            scene_touch(args.serial, dur, adb, dev)
        else:
            fn(args.serial, dur)
    except Exception as e:
        print(f"场景执行异常: {e}")
    try:
        rec.wait(timeout=dur + 90)
    except subprocess.TimeoutExpired:
        rec.kill()
    if args.target != "vivo":
        r = subprocess.run([adb, "-s", dev, "pull", REMOTE, str(out_mp4)],
                           capture_output=True, text=True, errors="replace", timeout=180)
        sh(adb, dev, "rm", "-f", REMOTE)
    if not out_mp4.exists() or out_mp4.stat().st_size < 20_000:
        detail = "" if args.target == "vivo" else f"{r.stdout[-200:]} {r.stderr[-200:]}"
        print(f"FAIL：录制文件异常 {detail}")
        sys.exit(4)
    print(f"PASS：{out_mp4} ({out_mp4.stat().st_size // 1024} KB)")
    grid = extract_frames(out_mp4, out_dir / f"{args.scene}_frames.png", count=args.frames)
    if grid:
        print(f"PASS：关键帧 {grid}")


if __name__ == "__main__":
    main()
