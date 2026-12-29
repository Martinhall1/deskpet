"""Phase 1.5 视觉截图与对比图生成（WSA 优先，全部经 adb 远程调参，无需重编译）。

子命令：
  styles       A/B/C/D 四套造型横向对比
  colors       D 造型四套颜色对比
  modes        D 造型 纯色 / 极轻渐变 / 渐变+柔光 对比
  emotions     14 种表情对比
  single       单张截图（--cmd 指定调试命令）
  all          以上全部

用法:
  python tools/visual_capture.py styles --round r1
  python tools/visual_capture.py all --round r1

输出：artifacts/phase1_5/<round>/*.png 与对比图
退出码：0 成功 / 2 设备不可用 / 4 采集失败
"""
import argparse
import json
import subprocess
import sys
import time
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
sys.path.insert(0, str(TOOLS))

import eyes  # noqa: E402
from common import require_target, run  # noqa: E402

STYLES = [("A", "A 圆润竖向"), ("B", "B 柔和圆角"), ("C", "C 眼睑曲线"), ("D", "D 主视觉")]
COLORS = [("ice_blue", "Ice Blue #83E8FF"), ("cyan", "Cyan #63E6F4"),
          ("mint", "Mint #8EF5D2"), ("warm_white", "Warm White #FFF1D6")]
MODES = [("solid", "纯色"), ("gradient", "极轻渐变"), ("glow", "渐变+柔光")]
EMOTIONS = ["neutral", "happy", "curious", "confused", "surprised", "sad", "sleepy",
            "excited", "shy", "concerned", "angry", "playful", "relaxed", "sleeping"]
VOICE = [("CONNECTING", "连接中"), ("LISTENING", "聆听"), ("THINKING", "思考"),
         ("SPEAKING", "说话"), ("ERROR", "出错")]


def shot(out, target, serial=None):
    adb, dev = require_target(target, serial)
    out.parent.mkdir(parents=True, exist_ok=True)
    with open(out, "wb") as f:
        r = subprocess.run([adb, "-s", dev, "exec-out", "screencap", "-p"],
                           stdout=f, stderr=subprocess.PIPE, timeout=40)
    if r.returncode != 0 or out.stat().st_size < 1000:
        raise RuntimeError(f"截图失败 {out}")
    return out


def cmd(line, serial=None, wait=0.35):
    return eyes.send(line, serial, wait=wait)


def grid(images, out, cols, labels=None, title=None, cell_w=560):
    """把截图拼成带标签的对比图（等比缩放，黑底）。"""
    from PIL import Image, ImageDraw, ImageFont
    imgs = [Image.open(p).convert("RGB") for p in images]
    rows = (len(imgs) + cols - 1) // cols
    scale = cell_w / imgs[0].width
    cell_h = int(imgs[0].height * scale)
    pad = 10
    label_h = 34
    title_h = 46 if title else 0
    width = cols * cell_w + (cols + 1) * pad
    height = rows * (cell_h + label_h) + (rows + 1) * pad + title_h
    canvas = Image.new("RGB", (width, height), (8, 10, 14))
    draw = ImageDraw.Draw(canvas)
    font = _font(20)
    small = _font(15)
    big = _font(24)
    if title:
        draw.text((pad, 12), title, fill=(220, 240, 255), font=big)
    for i, (im, lab) in enumerate(zip(imgs, labels or [""] * len(imgs))):
        r, c = divmod(i, cols)
        x = pad + c * (cell_w + pad)
        y = pad + title_h + r * (cell_h + label_h + pad)
        canvas.paste(im.resize((cell_w, cell_h), Image.LANCZOS), (x, y))
        draw.rectangle([x, y, x + cell_w - 1, y + cell_h - 1], outline=(40, 46, 56))
        if lab:
            draw.text((x + 6, y + cell_h + 5), lab, fill=(150, 220, 235), font=small)
    canvas.save(out)
    return out


def _font(size):
    from PIL import ImageFont
    for path in ("C:/Windows/Fonts/msyh.ttc", "C:/Windows/Fonts/simhei.ttf",
                 "C:/Windows/Fonts/arial.ttf"):
        try:
            return ImageFont.truetype(path, size)
        except Exception:
            continue
    return ImageFont.load_default()


def prepare(target, serial):
    """截图前统一状态：唤醒、复位、关闭随机待机（避免抓在半眨眼/漂移中）。"""
    cmd("wake", serial)
    time.sleep(0.3)
    cmd("reset", serial)
    time.sleep(0.5)
    cmd("cfg idle 0", serial)
    cmd("cfg anim_speed 3", serial)   # 加速进入稳定姿态
    time.sleep(0.6)


def restore(target, serial):
    cmd("cfg idle 1", serial)
    cmd("cfg anim_speed 1", serial)
    cmd("reset", serial)


def capture_styles(outdir, target, serial, tag=""):
    shots = []
    for sid, label in STYLES:
        cmd(f"style {sid}", serial)
        time.sleep(0.7)
        p = shot(outdir / f"style_{sid}{tag}.png", target, serial)
        shots.append((p, f"{label}  eye={_state_val('eye_w', serial)}x{_state_val('eye_h', serial)}"))
    return grid([p for p, _ in shots], outdir / "styles_compare.png", cols=2,
                labels=[l for _, l in shots], title="A/B/C/D 造型对比（WSA 800x360）")


def _state_val(key, serial):
    r = cmd("state", serial)
    return r.get(key)


def capture_colors(outdir, target, serial, tag=""):
    cmd("style D", serial)
    time.sleep(0.5)
    shots = []
    for cid, label in COLORS:
        cmd(f"color {cid}", serial)
        time.sleep(0.5)
        p = shot(outdir / f"d_color_{cid}{tag}.png", target, serial)
        shots.append((p, label))
    return grid([p for p, _ in shots], outdir / "colors_compare.png", cols=2,
                labels=[l for _, l in shots], title="D 造型四套颜色预设")


def capture_modes(outdir, target, serial, tag=""):
    cmd("style D", serial)
    cmd("color ice_blue", serial)
    time.sleep(0.5)
    shots = []
    for mid, label in MODES:
        cmd(f"render {mid}", serial)
        time.sleep(0.5)
        p = shot(outdir / f"d_mode_{mid}{tag}.png", target, serial)
        shots.append((p, label))
    return grid([p for p, _ in shots], outdir / "modes_compare.png", cols=3,
                labels=[l for _, l in shots], title="D 造型渲染模式对比")


def capture_emotions(outdir, target, serial, tag=""):
    cmd("style D", serial)
    cmd("color ice_blue", serial)
    cmd("render glow", serial)
    time.sleep(0.4)
    shots = []
    for e in EMOTIONS:
        cmd(f"emotion {e} 1.0 0", serial)
        time.sleep(0.9)
        p = shot(outdir / f"emo_{e}{tag}.png", target, serial)
        shots.append((p, e))
    cmd("emotion neutral 1.0 0", serial)
    return grid([p for p, _ in shots], outdir / "emotions_compare.png", cols=5,
                labels=[l for _, l in shots], title="D 造型 14 种表情对比")


def capture_voice(outdir, target, serial, tag=""):
    cmd("style D", serial)
    cmd("emotion neutral 1.0 0", serial)
    time.sleep(0.4)
    shots = []
    for st, label in VOICE:
        cmd(f"voice_state {st}", serial)
        # ERROR 是 1.6s 的短暂疑惑，必须尽早截图
        time.sleep(0.55 if st == "ERROR" else 1.4)
        p = shot(outdir / f"voice_{st}{tag}.png", target, serial)
        shots.append((p, f"{label} {st}"))
    cmd("voice_state NONE", serial)
    return grid([p for p, _ in shots], outdir / "voice_states_compare.png", cols=3,
                labels=[l for _, l in shots], title="语音六状态视觉联动（Mock 验证）")


def capture_boop(outdir, target, serial):
    looks = [
        (0, "original", "纯色原版"), (201, "original", "201 冰透蓝"),
        (301, "original", "301 软糖蓝"), (701, "original", "701 海洋渐变"),
        (1001, "original", "1001 黑曜石"), (2301, "original", "2301 镜光黑"),
        (0, "cloud", "云朵造型"), (0, "cat", "猫咪造型"), (301, "bot", "软糖蓝 + 机器人"),
    ]
    cmd("wake", serial)
    shots = []
    for skin, shape, label in looks:
        cmd(f"boop skin {skin}", serial, wait=0.8)
        cmd(f"boop shape {shape}", serial, wait=0.8)
        time.sleep(1.6)
        p = shot(outdir / f"boop_{skin}_{shape}.png", target, serial)
        shots.append((p, label))
    result = grid([p for p, _ in shots], outdir / "boop_looks_compare.png", cols=3,
                  labels=[label for _, label in shots], title="BoopFace 官方皮肤与造型（vivo 真机）")
    cmd("boop skin 0", serial)
    cmd("boop shape original", serial)
    return result


def main():
    p = argparse.ArgumentParser(description="视觉截图")
    p.add_argument("what", choices=["styles", "colors", "modes", "emotions", "voice", "boop", "single", "all"])
    p.add_argument("--round", default="r1", help="输出子目录名（迭代轮次）")
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    p.add_argument("-s", "--serial")
    p.add_argument("--cmd", help="single 模式：先执行的调试命令")
    p.add_argument("--name", default="shot", help="single 模式：输出文件名")
    args = p.parse_args()

    eyes._TARGET["value"] = args.target
    outdir = ROOT / "artifacts" / "phase1_5" / args.round
    outdir.mkdir(parents=True, exist_ok=True)
    made = []

    try:
        if args.what == "single":
            if args.cmd:
                cmd(args.cmd, args.serial)
                time.sleep(0.8)
            made.append(shot(outdir / f"{args.name}.png", args.target, args.serial))
        else:
            prepare(args.target, args.serial)
            if args.what in ("styles", "all"):
                made.append(capture_styles(outdir, args.target, args.serial))
            if args.what in ("colors", "all"):
                made.append(capture_colors(outdir, args.target, args.serial))
            if args.what in ("modes", "all"):
                made.append(capture_modes(outdir, args.target, args.serial))
            if args.what in ("emotions", "all"):
                made.append(capture_emotions(outdir, args.target, args.serial))
            if args.what in ("voice", "all"):
                made.append(capture_voice(outdir, args.target, args.serial))
            if args.what == "boop":
                made.append(capture_boop(outdir, args.target, args.serial))
            restore(args.target, args.serial)
    except Exception as e:
        print(f"FAIL：{e}")
        sys.exit(4)

    for m in made:
        print(f"PASS：{m}")
    print(json.dumps({"round": args.round, "files": [str(m) for m in made]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
