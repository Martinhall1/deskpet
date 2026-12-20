"""Phase 1.6：B 方案面部表情系统的对比物料采集。

子命令：
  capture    采集 B1/B2/B3 瞳孔、嘴型、鼻子/脸颊/眉毛/辅助元素、16 种情绪截图并合成对比图
  defaults   导出推荐默认参数 JSON
  compare    生成「优化前（Phase 1.5b）vs 优化后（Phase 1.6）」对比图
  all        依次执行 capture + defaults + compare

用法：
  python tools/face_capture.py all --target wsa

输出目录：artifacts/phase1_6/
退出码：0 成功 / 2 设备不可用 / 4 采集或合成失败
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
import visual_capture  # noqa: E402
from common import require_target  # noqa: E402

OUT = ROOT / "artifacts" / "phase1_6"
PREV = ROOT / "artifacts" / "phase1_5b"

EMOTIONS = [
    "neutral", "happy", "excited", "curious", "confused", "surprised",
    "sad", "sleepy", "sleeping", "shy", "concerned", "angry",
    "playful", "relaxed", "touched", "doting",
]

# (命令, 文件后缀, 标签)
MOUTHS = [
    ("soft", "0", "自然小嘴"),
    ("smile", "0", "微笑"),
    ("grin", "0.55", "开心大笑"),
    ("w", "0.05", "W 形嘴"),
    ("o", "0.75", "惊讶 O 形"),
    ("frown", "0", "委屈下弯"),
    ("pout", "0.05", "撅嘴"),
    ("press", "0", "抿嘴"),
    ("yawn", "0.85", "打哈欠"),
]

AUXES = ["tear", "sweat", "heart", "star", "bubble"]


def adb_shot(out, target, serial):
    adb, dev = require_target(target, serial)
    out.parent.mkdir(parents=True, exist_ok=True)
    with open(out, "wb") as f:
        r = subprocess.run([adb, "-s", dev, "exec-out", "screencap", "-p"],
                           stdout=f, stderr=subprocess.PIPE, timeout=40)
    if r.returncode != 0 or out.stat().st_size < 1000:
        raise RuntimeError(f"截图失败 {out}")


def send(cmd, serial, wait=0.45):
    return eyes.send(cmd, serial, wait=wait)


def ready(target, serial):
    eyes._TARGET["value"] = target
    adb, dev = require_target(target, serial)
    subprocess.run([adb, "-s", dev, "shell", "am", "start", "-n", "com.deskpet.eyes/.MainActivity"],
                   capture_output=True, text=True, timeout=60)
    time.sleep(2.0)
    st = send("state", serial, wait=1.0)
    if "character" not in st:
        print(f"FAIL：应用未就绪 {st}")
        sys.exit(4)
    send("wake", serial)
    send("char b", serial, wait=0.7)
    send("pose sit", serial, wait=0.4)


def reset_cfg(serial):
    send("cfg mouth_override auto", serial)
    send("cfg mouth_open -1", serial)
    send("cfg aux_override none", serial)
    send("cfg nose_show 1", serial)
    send("cfg cheek_show 1", serial)
    send("cfg brow_show 1", serial)
    send("cfg aux_show 1", serial)
    send("cfg pupil_mode lively", serial)
    send("emotion neutral", serial)


def capture(target, serial, out):
    ready(target, serial)

    # 1) B1 / B2 / B3 瞳孔
    imgs, labels = [], []
    for mode, label in [("none", "B1 无瞳孔"), ("negative", "B2 负空间瞳孔"), ("lively", "B3 灵动瞳孔")]:
        send(f"cfg pupil_mode {mode}", serial)
        time.sleep(1.1)
        p = out / f"pupil_{mode}.png"
        adb_shot(p, target, serial)
        imgs.append(p)
        labels.append(label)
    send("cfg pupil_mode lively", serial)
    visual_capture.grid(imgs, out / "compare_pupils.png", cols=3, labels=labels,
                        title="Phase 1.6 瞳孔三方案（B1 / B2 / B3）")
    print(f"PASS：{out / 'compare_pupils.png'}")

    # 2) 嘴型
    imgs, labels = [], []
    for shape, opn, label in MOUTHS:
        send(f"mouth {shape}", serial)
        send(f"cfg mouth_open {opn}", serial)
        time.sleep(1.0)
        p = out / f"mouth_{shape}.png"
        adb_shot(p, target, serial)
        imgs.append(p)
        labels.append(label)
    reset_cfg(serial)
    visual_capture.grid(imgs, out / "compare_mouths.png", cols=3, labels=labels,
                        title="Phase 1.6 嘴型系统（全部实时 Bezier 参数化生成）")
    print(f"PASS：{out / 'compare_mouths.png'}")

    # 3) 鼻子 / 脸颊 / 眉毛 / 辅助元素 有无对比
    imgs, labels = [], []

    def shot(tag, label, pre=(), wait=1.1):
        for c in pre:
            send(c, serial)
        time.sleep(wait)
        p = out / f"extra_{tag}.png"
        adb_shot(p, target, serial)
        imgs.append(p)
        labels.append(label)

    reset_cfg(serial)
    shot("plain", "仅眼睛+小嘴", ())
    shot("nose_tri", "鼻子·圆角三角", ("emotion curious", "cfg nose_shape tri", "cfg brow_show 0"))
    shot("nose_oval", "鼻子·小椭圆", ("cfg nose_shape oval",))
    shot("nose_curve", "鼻子·短曲线", ("cfg nose_shape curve",))
    shot("cheek", "脸颊（害羞）", ("cfg nose_shape tri", "cfg brow_show 1", "emotion shy"))
    shot("brow", "眉毛（生气）", ("emotion angry",))
    for a in AUXES:
        shot(f"aux_{a}", f"辅助元素·{a}", ("emotion neutral", f"cfg aux_override {a}"))
    reset_cfg(serial)
    visual_capture.grid(imgs, out / "compare_extras.png", cols=4, labels=labels,
                        title="Phase 1.6 鼻子 / 脸颊 / 眉毛 / 辅助元素（按需出现）")
    print(f"PASS：{out / 'compare_extras.png'}")

    # 4) 16 种情绪
    reset_cfg(serial)
    imgs, labels = [], []
    for emo in EMOTIONS:
        send(f"emotion {emo} --intensity 1.0", serial)
        time.sleep(1.15)
        p = out / f"emo_{emo}.png"
        adb_shot(p, target, serial)
        imgs.append(p)
        labels.append(emo)
    send("emotion neutral", serial)
    visual_capture.grid(imgs, out / "compare_emotions.png", cols=4, labels=labels,
                        title="Phase 1.6 十六种情绪组合（强度 1.0）")
    print(f"PASS：{out / 'compare_emotions.png'}")


def defaults(target, serial, out):
    ready(target, serial)
    send("cfg pupil_mode lively", serial)
    send("emotion neutral", serial)
    time.sleep(0.8)
    res = send("export", serial, wait=1.5)
    cfg = res.get("config")
    if not cfg:
        print(f"FAIL：导出失败 {res}")
        sys.exit(4)
    p = out / "recommended_defaults.json"
    p.write_text(json.dumps({"config": cfg}, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"PASS：{p}")


def compare(out):
    """优化前（Phase 1.5b 的 B 方案）vs 优化后（Phase 1.6）。"""
    pairs = [("b_idle.png", "emo_neutral.png", "待机"),
             ("b_happy.png", "emo_happy.png", "开心"),
             ("b_listen.png", "emo_curious.png", "好奇/聆听"),
             ("b_sleep.png", "emo_sleeping.png", "睡眠")]
    imgs, labels = [], []
    for before, after, label in pairs:
        pb, pa = PREV / before, out / after
        if pb.exists():
            imgs.append(pb)
            labels.append(f"优化前·{label}")
        if pa.exists():
            imgs.append(pa)
            labels.append(f"优化后·{label}")
    if not imgs:
        print("SKIP：缺少对比素材")
        return 0
    visual_capture.grid(imgs, out / "compare_before_after.png", cols=4, labels=labels,
                        title="B 方案优化前后对比（左：Phase 1.5b，右：Phase 1.6）")
    print(f"PASS：{out / 'compare_before_after.png'}")
    return 0


def video(out):
    """优化前后对比视频：Phase 1.5b 的 B 演示 与 Phase 1.6 情绪演示并排。"""
    import imageio_ffmpeg
    ff = imageio_ffmpeg.get_ffmpeg_exe()
    old = PREV / "char_b.mp4"
    new = out / "face_emotions.mp4"
    if not (old.exists() and new.exists()):
        print("SKIP：缺少视频素材，先录制 face_emotions")
        return 0
    dst = out / "compare_before_after.mp4"
    cmd = [ff, "-y", "-i", str(old), "-i", str(new), "-filter_complex",
           "[0:v]scale=800:360,fps=30[a];[1:v]scale=800:360,fps=30[b];"
           "[a][b]hstack=inputs=2:shortest=1[v]",
           "-map", "[v]", "-c:v", "libx264", "-pix_fmt", "yuv420p",
           "-movflags", "+faststart", str(dst)]
    r = subprocess.run(cmd, capture_output=True, text=True, errors="replace", timeout=600)
    if r.returncode != 0 or not dst.exists():
        print(f"FAIL：对比视频合成失败 {r.stderr[-300:]}")
        return 4
    print(f"PASS：{dst}")
    return 0


def main():
    p = argparse.ArgumentParser(description="Phase 1.6 面部表情物料")
    p.add_argument("cmd", choices=["capture", "defaults", "compare", "video", "all"])
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    p.add_argument("-s", "--serial")
    p.add_argument("--out-dir", default=str(OUT))
    args = p.parse_args()

    out = Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    if args.cmd in ("capture", "all"):
        capture(args.target, args.serial, out)
    if args.cmd in ("defaults", "all"):
        defaults(args.target, args.serial, out)
    if args.cmd in ("compare", "all"):
        compare(out)
    if args.cmd in ("video", "all"):
        video(out)


if __name__ == "__main__":
    main()
