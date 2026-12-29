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
from common import find_adb, require_target, run  # noqa: E402

STYLES = [("A", "A 圆润竖向"), ("B", "B 柔和圆角"), ("C", "C 眼睑曲线"), ("D", "D 主视觉")]
COLORS = [("ice_blue", "Ice Blue #83E8FF"), ("cyan", "Cyan #63E6F4"),
          ("mint", "Mint #8EF5D2"), ("warm_white", "Warm White #FFF1D6")]
MODES = [("solid", "纯色"), ("gradient", "极轻渐变"), ("glow", "渐变+柔光")]
EMOTIONS = ["neutral", "happy", "curious", "confused", "surprised", "sad", "sleepy",
            "excited", "shy", "concerned", "angry", "playful", "relaxed", "sleeping"]
VOICE = [("CONNECTING", "连接中"), ("LISTENING", "聆听"), ("THINKING", "思考"),
         ("SPEAKING", "说话"), ("ERROR", "出错")]


def shot(out, target, serial=None):
    adb, dev = (find_adb(), serial) if serial else require_target(target)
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


def capture_boop_bot(outdir, target, serial):
    """bot 固定正视/NEUTRAL：六款皮肤的 3D、2D 与逐皮肤对照。"""
    adb, dev = require_target(target, serial)
    looks = [(0, "纯黑"), (201, "冰透蓝"), (301, "软糖蓝"),
             (701, "海洋渐变"), (1001, "黑曜石"), (2301, "镜光黑")]

    def send(line):
        remote = f"am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd '{line}'"
        r = subprocess.run([adb, "-s", dev, "shell", remote], capture_output=True, timeout=15)
        if r.returncode != 0:
            raise RuntimeError(f"命令失败 {line}")

    groups = {"3d": [], "2d": []}
    send("power toggle off")
    try:
        for line in ["wake", "voice_state NONE", "emotion neutral 1.0 0",
                     "boop shape bot", "boop gaze off"]:
            send(line)
            time.sleep(0.35)
        for view in ("3d", "2d"):
            for skin, label in looks:
                # 先在当前视图清除上一款皮肤，再切视图，避免 3D 材质层残留进 2D 对照。
                send("boop skin 0")
                time.sleep(0.5)
                send(f"boop view {view}")
                time.sleep(0.6)
                send(f"boop skin {skin}")
                time.sleep(2.0)
                # 官方皮肤/3D 图层异步构建；每款都重置到 NEUTRAL 并等待正视稳定。
                send("emotion neutral 1.0 0")
                send("boop gaze off")
                time.sleep(3.0)
                path = shot(outdir / f"bot_{view}_{skin}.png", target, dev)
                groups[view].append((path, f"{view} · {label}"))
    finally:
        for line in ["boop gaze on", "boop view 3d", "boop skin 0",
                     "boop shape original", "power toggle on", "power wake"]:
            send(line)
            time.sleep(0.25)

    results = [
        grid([p for p, _ in groups["3d"]], outdir / "bot_3d_compare.png", cols=2,
             labels=[label for _, label in groups["3d"]], title="BoopFace bot · 3D · NEUTRAL 正视"),
        grid([p for p, _ in groups["2d"]], outdir / "bot_2d_compare.png", cols=2,
             labels=[label for _, label in groups["2d"]], title="BoopFace bot · 2D · NEUTRAL 正视"),
    ]
    paired, labels = [], []
    for index in range(len(looks)):
        for view in ("3d", "2d"):
            path, label = groups[view][index]
            paired.append(path)
            labels.append(label)
    results.append(grid(paired, outdir / "bot_3d_2d_compare.png", cols=2, labels=labels,
                        title="BoopFace bot · 同皮肤 3D / 2D 对照"))
    return results


def capture_boop_scale(outdir, target, serial):
    """bot 3D 四档等比例尺寸；201 额外截取拖动转头中的边界。"""
    adb, dev = require_target(target, serial)
    looks = [(201, "201 冰透蓝"), (701, "701 海洋渐变"), (1001, "1001 黑曜石")]
    scales = [(1.0, "当前"), (1.15, "+15%"), (1.25, "+25%"), (1.35, "+35%")]

    def send(line):
        remote = f"am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd '{line}'"
        r = subprocess.run([adb, "-s", dev, "shell", remote], capture_output=True, timeout=15)
        if r.returncode != 0:
            raise RuntimeError(f"命令失败 {line}")

    groups = {skin: [] for skin, _ in looks}
    turns = []
    send("power toggle off")
    try:
        for line in ["wake", "voice_state NONE", "boop view 3d", "boop shape bot",
                     "boop scale 1.0", "boop skin 0", "emotion neutral 1.0 0", "boop gaze off"]:
            send(line)
            time.sleep(0.35)
        time.sleep(3.0)
        black = shot(outdir / "bot_black_3d_check.png", target, dev)

        for skin, skin_label in looks:
            for scale, scale_label in scales:
                for line in ["boop skin 0", f"boop scale {scale}", "boop view 3d", f"boop skin {skin}"]:
                    send(line)
                    time.sleep(0.5)
                time.sleep(2.0)
                send("emotion neutral 1.0 0")
                send("boop gaze off")
                time.sleep(3.0)
                path = shot(outdir / f"bot_3d_{skin}_scale_{int(scale * 100)}.png", target, dev)
                groups[skin].append((path, f"{skin_label} · {scale_label}"))
                if skin == 201:
                    gesture = subprocess.Popen([adb, "-s", dev, "shell", "input", "swipe",
                                                "1200", "540", "1500", "540", "1800"])
                    time.sleep(0.8)
                    turn = shot(outdir / f"bot_201_turn_{int(scale * 100)}.png", target, dev)
                    gesture.wait(timeout=10)
                    turns.append((turn, f"201 转头中 · {scale_label}"))
                    send("emotion neutral 1.0 0")
                    time.sleep(1.0)
    finally:
        for line in ["boop scale 1.25", "boop gaze on", "boop view 3d", "boop shape bot",
                     "boop skin 201", "emotion neutral 1.0 0", "power toggle on", "power wake"]:
            send(line)
            time.sleep(0.3)

    results = [black]
    for skin, label in looks:
        results.append(grid([p for p, _ in groups[skin]], outdir / f"scale_{skin}_compare.png", cols=2,
                            labels=[text for _, text in groups[skin]], title=f"BoopFace bot 3D · {label} · 等比例尺寸"))
    paired, labels = [], []
    for skin, skin_label in looks:
        for (path, _), (_, scale_label) in zip(groups[skin], scales):
            paired.append(path)
            labels.append(f"{skin_label} · {scale_label}")
    results.append(grid(paired, outdir / "scale_matrix.png", cols=4, labels=labels,
                        title="BoopFace bot 3D · 201 / 701 / 1001 · 当前 / +15% / +25% / +35%"))
    results.append(grid([p for p, _ in turns], outdir / "scale_201_turn_check.png", cols=2,
                        labels=[label for _, label in turns], title="BoopFace bot 201 · 转头/拖动中的天线与边界检查"))
    return results


def capture_pupil(outdir, target, serial):
    """55% 基准的瞳孔三尺寸及高光开关，全屏原图 + 眼部近景。"""
    from PIL import Image
    adb, dev = require_target(target, serial)

    def send(line):
        remote = f"am broadcast -a com.deskpet.eyes.CMD -p com.deskpet.eyes --es cmd '{line}'"
        r = subprocess.run([adb, "-s", dev, "shell", remote], capture_output=True, timeout=15)
        if r.returncode != 0:
            raise RuntimeError(f"命令失败 {line}")

    shots = {}
    send("power toggle off")
    try:
        for line in ["wake", "voice_state NONE", "boop view 3d", "boop shape bot", "boop skin 201",
                     "boop scale 1.25", "boop gaze off", "boop pupil gaze center", "emotion neutral 1.0 0"]:
            send(line)
            time.sleep(0.35)
        for size in (40, 55, 70):
            for enabled in (False, True):
                send(f"boop pupil size {size}")
                send(f"boop pupil highlight {'on' if enabled else 'off'}")
                send("boop pupil gaze center")
                time.sleep(1.6)
                tag = f"{size}_{'on' if enabled else 'off'}"
                full = shot(outdir / f"pupil_{tag}.png", target, dev)
                im = Image.open(full)
                w, h = im.size
                close = outdir / f"pupil_{tag}_close.png"
                im.crop((int(w * .28), int(h * .20), int(w * .72), int(h * .82))).save(close)
                shots[(size, enabled)] = (full, close)
    finally:
        for line in ["boop pupil size 55", "boop pupil highlight on", "boop pupil gaze auto",
                     "boop gaze on", "boop view 3d", "boop shape bot", "boop skin 201", "boop scale 1.25",
                     "power toggle on", "power wake"]:
            send(line)
            time.sleep(0.25)

    size_labels = [f"{size}% · 有高光" for size in (40, 55, 70)]
    sizes_full = grid([shots[(s, True)][0] for s in (40, 55, 70)], outdir / "pupil_sizes.png", cols=3,
                      labels=size_labels, title="动态瞳孔 · 40% / 55% / 70% · 同一正视表情")
    sizes_close = grid([shots[(s, True)][1] for s in (40, 55, 70)], outdir / "pupil_sizes_close.png", cols=3,
                       labels=size_labels, title="动态瞳孔尺寸 · 眼部近景")
    paired_full, paired_close, labels = [], [], []
    for size in (40, 55, 70):
        for enabled in (False, True):
            paired_full.append(shots[(size, enabled)][0]); paired_close.append(shots[(size, enabled)][1])
            labels.append(f"{size}% · {'有高光' if enabled else '无高光'}")
    highlights_full = grid(paired_full, outdir / "pupil_highlights.png", cols=2, labels=labels,
                           title="动态瞳孔 · 有无高光 · 全屏真机截图")
    highlights_close = grid(paired_close, outdir / "pupil_highlights_close.png", cols=2, labels=labels,
                            title="动态瞳孔 · 有无高光 · 眼部近景")
    return [sizes_full, sizes_close, highlights_full, highlights_close]


def main():
    p = argparse.ArgumentParser(description="视觉截图")
    p.add_argument("what", choices=["styles", "colors", "modes", "emotions", "voice", "boop", "boop_bot", "boop_scale", "pupil", "single", "all"])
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
            if args.what not in ("boop_bot", "boop_scale", "pupil"):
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
            if args.what == "boop_bot":
                made.extend(capture_boop_bot(outdir, args.target, args.serial))
            if args.what == "boop_scale":
                made.extend(capture_boop_scale(outdir, args.target, args.serial))
            if args.what == "pupil":
                made.extend(capture_pupil(outdir, args.target, args.serial))
            if args.what not in ("boop_bot", "boop_scale", "pupil"):
                restore(args.target, args.serial)
    except Exception as e:
        print(f"FAIL：{e}")
        sys.exit(4)

    for m in made:
        print(f"PASS：{m}")
    print(json.dumps({"round": args.round, "files": [str(m) for m in made]}, ensure_ascii=False))


if __name__ == "__main__":
    main()
