"""Phase 1.5 交付物合成：优化前后对比图、参数预设 JSON、visual_review.mp4。

用法:
  python tools/make_report_assets.py [--round r2]

产出（artifacts/phase1_5/）：
  before_after_compare.png   优化前后并排对比
  params_preset.json         完整参数预设（默认推荐值 + 四色预设）
  visual_review.mp4          待机 / 情绪 / 触摸 / 语音 四段拼接
"""
import argparse
import json
import subprocess
import sys
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
sys.path.insert(0, str(TOOLS))

ART = ROOT / "artifacts" / "phase1_5"
PAIRS = [
    ("before_A_800x360.png", "优化前 · A 造型（默认）", "after_D_800x360.png", "优化后 · D 主视觉"),
    ("before_happy_800x360.png", "优化前 · 开心", "after_happy_800x360.png", "优化后 · 开心"),
]


def grid_pairs(out):
    from PIL import Image, ImageDraw, ImageFont

    def font(sz):
        for p in ("C:/Windows/Fonts/msyh.ttc", "C:/Windows/Fonts/simhei.ttf"):
            try:
                return ImageFont.truetype(p, sz)
            except Exception:
                pass
        return ImageFont.load_default()

    rows = []
    for lp, ll, rp, rl in PAIRS:
        l, r = ART / lp, ART / rp
        if l.exists() and r.exists():
            rows.append((l, ll, r, rl))
    if not rows:
        return None
    cell_w = 620
    im0 = Image.open(rows[0][0])
    cell_h = int(im0.height * cell_w / im0.width)
    pad, head, label_h = 12, 44, 28
    width = 2 * cell_w + 3 * pad
    height = head + len(rows) * (cell_h + label_h + pad) + pad
    canvas = Image.new("RGB", (width, height), (8, 10, 14))
    d = ImageDraw.Draw(canvas)
    d.text((pad, 10), "DeskPet 视觉优化前后对比（WSA 800×360，同一设备同一分辨率）",
           fill=(225, 240, 255), font=font(24))
    for i, (l, ll, r, rl) in enumerate(rows):
        y = head + i * (cell_h + label_h + pad)
        for c, (img_path, label) in enumerate(((l, ll), (r, rl))):
            x = pad + c * (cell_w + pad)
            im = Image.open(img_path).convert("RGB").resize((cell_w, cell_h), Image.LANCZOS)
            canvas.paste(im, (x, y))
            d.rectangle([x, y, x + cell_w - 1, y + cell_h - 1], outline=(40, 46, 56))
            d.text((x + 6, y + cell_h + 4), label, fill=(150, 220, 235), font=font(18))
    canvas.save(out)
    return out


def write_preset(out):
    preset = {
        "name": "deskpet_d_default",
        "note": "Phase 1.5 推荐参数（WSA 800x360 与 2400x1080 双分辨率验证）",
        "style": "D",
        "render_mode": "glow",
        "color_preset": "ice_blue",
        "color": "#83E8FF",
        "gradient": 0.42,
        "glow": 0.40,
        "brightness": 1.0,
        "lid_curve": 1.0,
        "lid_asym": 1.0,
        "curvature": 1.0,
        "gaze_scale": 1.0,
        "anim_speed": 1.0,
        "behavior_rate": 1.0,
        "blink_min": 2.6,
        "blink_max": 6.4,
        "idle": True,
        "oled_drift": True,
        "geometry": {
            "eye_w_pct_screen_w": "13~16（默认 14.5）",
            "eye_h_pct_screen_h": "32~43（默认 37.5）",
            "center_dist_pct_screen_w": "29~35（默认 31.5）",
            "center_y_pct_screen_h": "48~50（默认 49）",
            "measured_800x360": {"eye_w_pct_w": 14.75, "eye_h_pct_h": 38.06,
                                 "center_dist_pct_w": 31.5, "center_y_pct_h": 48.89},
            "measured_2400x1080": {"eye_w_pct_w": 14.79, "eye_h_pct_h": 38.06,
                                   "center_dist_pct_w": 31.5, "center_y_pct_h": 49.35},
        },
        "color_presets": {
            "ice_blue": "#83E8FF",
            "cyan": "#63E6F4",
            "mint": "#8EF5D2",
            "warm_white": "#FFF1D6",
        },
        "night_low_brightness": {"brightness": 0.35, "render_mode": "gradient", "glow": 0.0},
        "blink_types": ["normal", "slow", "double", "half", "wink"],
        "emotions": ["neutral", "happy", "curious", "confused", "surprised", "sad", "sleepy",
                     "sleeping", "excited", "shy", "concerned", "angry", "playful", "relaxed"],
        "micro_actions": ["idea", "bored", "glance", "cross", "one_big", "struggle",
                          "doze_wake", "focus_user", "relax_blink"],
        "intents": ["observe_left", "observe_right", "observe_around", "notice", "think", "daze"],
    }
    out.write_text(json.dumps(preset, ensure_ascii=False, indent=2), encoding="utf-8")
    return out


def build_video(out, clips, title=True):
    import imageio_ffmpeg
    ff = imageio_ffmpeg.get_ffmpeg_exe()
    parts = [ART / c for c in clips if (ART / c).exists()]
    if not parts:
        return None
    inputs = []
    if title:
        card = ROOT / "tools" / "output" / "title.mp4"
        _title_card(ff, card)
        if card.exists():
            inputs.append(card)
    inputs.extend(parts)
    # 用 concat 滤镜（而不是 concat demuxer）：screenrecord 片段是可变帧率且带额外数据流，
    # demuxer 拼接会把时长算错（实测 149s 被拼成 888s）。
    args = [ff, "-y"]
    for p in inputs:
        args += ["-i", str(p)]
    n = len(inputs)
    chain = "".join(f"[{i}:v]" for i in range(n))
    args += ["-filter_complex", f"{chain}concat=n={n}:v=1:a=0,fps=30,scale=800:360[v]",
             "-map", "[v]", "-c:v", "libx264", "-preset", "veryfast", "-crf", "23",
             "-pix_fmt", "yuv420p", str(out)]
    subprocess.run(args, capture_output=True)
    return out if out.exists() else None


def _title_card(ff, out):
    from PIL import Image, ImageDraw, ImageFont
    img = Image.new("RGB", (800, 360), (5, 6, 8))
    d = ImageDraw.Draw(img)
    try:
        big = ImageFont.truetype("C:/Windows/Fonts/msyh.ttc", 40)
        small = ImageFont.truetype("C:/Windows/Fonts/msyh.ttc", 22)
    except Exception:
        big = small = ImageFont.load_default()
    d.text((60, 110), "DeskPet Phase 1.5", fill=(131, 232, 255), font=big)
    d.text((60, 180), "视觉表现与生命感专项优化 · 视觉回顾", fill=(200, 220, 235), font=small)
    d.text((60, 220), "待机 60s / 情绪 30s / 触摸 30s / 语音状态 30s", fill=(120, 150, 170), font=small)
    tmp = ROOT / "tools" / "output" / "title.png"
    tmp.parent.mkdir(parents=True, exist_ok=True)
    img.save(tmp)
    subprocess.run([ff, "-y", "-loop", "1", "-i", str(tmp), "-t", "2.5", "-r", "30",
                    "-c:v", "libx264", "-pix_fmt", "yuv420p", str(out)], capture_output=True)


def main():
    p = argparse.ArgumentParser(description="Phase 1.5 交付物合成")
    p.add_argument("--round", default="r2")
    args = p.parse_args()

    made = []
    g = grid_pairs(ART / "before_after_compare.png")
    if g:
        made.append(g)
    made.append(write_preset(ART / "params_preset.json"))
    v = build_video(ART / "visual_review.mp4",
                    ["idle.mp4", "emotions.mp4", "touch.mp4", "voice.mp4"])
    if v:
        made.append(v)
    for m in made:
        print(f"PASS：{m}")
    if not v:
        print("FAIL：visual_review.mp4 未生成")


if __name__ == "__main__":
    main()
