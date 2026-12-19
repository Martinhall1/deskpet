"""截图几何/颜色量化分析（不依赖模型视觉能力，给客观数字）。

用途：Phase 1.5 视觉迭代中验证「眼睛宽度/高度/间距/垂直中心/颜色/亮度」是否符合设计比例，
以及对比度、边缘平滑度（锯齿粗检）。所有比例都换算成屏幕百分比。

用法:
  python tools/analyze_shot.py shot.png [shot2.png ...] [--json out.json]

输出字段（单只/双眼）：
  screen             截图分辨率
  eye_w_pct_w        单眼宽度占屏宽 %
  eye_h_pct_h        单眼高度占屏高 %
  center_dist_pct_w  双眼中心距占屏宽 %
  center_y_pct_h     眼睛垂直中心占屏高 %
  gap_pct_w          两眼间隙占屏宽 %
  rgb_mean           非黑像素平均色
  luma_mean          非黑像素平均亮度(0-255)
  edge_softness      边缘过渡带平均像素数（越大越柔和）
"""
import argparse
import json
import sys
from pathlib import Path

try:
    from PIL import Image
except ImportError:
    print("FAIL：缺少 Pillow，请先 pip install pillow")
    sys.exit(3)

THRESHOLD = 24  # 认为「亮起」的像素亮度阈值（0-255）


def luma(p):
    return 0.299 * p[0] + 0.587 * p[1] + 0.114 * p[2]


def analyze(path):
    img = Image.open(path).convert("RGB")
    w, h = img.size
    px = img.load()
    cols = [0] * w
    rows = [0] * h
    total = 0
    sum_r = sum_g = sum_b = 0
    sum_l = 0
    for y in range(h):
        for x in range(w):
            p = px[x, y]
            l = luma(p)
            if l >= THRESHOLD:
                cols[x] += 1
                rows[y] += 1
                total += 1
                sum_r += p[0]
                sum_g += p[1]
                sum_b += p[2]
                sum_l += l

    if total == 0:
        return {"file": Path(path).name, "screen": f"{w}x{h}", "empty": True}

    # 按列投影切出两只眼睛（中间的 0 列作为分界）
    runs = []
    start = -1
    for x in range(w):
        if cols[x] > 0 and start < 0:
            start = x
        elif cols[x] == 0 and start >= 0:
            if x - start > w * 0.01:
                runs.append((start, x - 1))
            start = -1
    if start >= 0:
        runs.append((start, w - 1))
    # 合并被列空隙切碎的部分（眼睑闭合时中间可能断开）
    merged = []
    for r in runs:
        if merged and r[0] - merged[-1][1] < w * 0.02:
            merged[-1] = (merged[-1][0], r[1])
        else:
            merged.append(list(r))
            merged[-1] = tuple(merged[-1])
    merged = [tuple(m) for m in merged]

    eyes = []
    for (x0, x1) in merged:
        y_min, y_max = h, -1
        for y in range(h):
            for x in range(x0, x1 + 1):
                if luma(px[x, y]) >= THRESHOLD:
                    if y < y_min:
                        y_min = y
                    if y > y_max:
                        y_max = y
                    break
            if y_max >= 0:
                for yy in range(h - 1, -1, -1):
                    hit = False
                    for x in range(x0, x1 + 1):
                        if luma(px[x, yy]) >= THRESHOLD:
                            hit = True
                            break
                    if hit:
                        y_max = yy
                        break
                break
        if y_max < 0:
            continue
        eyes.append((x0, x1, y_min, y_max))

    result = {
        "file": Path(path).name,
        "screen": f"{w}x{h}",
        "eyes_found": len(eyes),
        "pixels": total,
        "rgb_mean": [round(sum_r / total), round(sum_g / total), round(sum_b / total)],
        "luma_mean": round(sum_l / total, 1),
    }
    if len(eyes) == 2:
        (ax0, ax1, ay0, ay1), (bx0, bx1, by0, by1) = eyes
        ew = ((ax1 - ax0 + 1) + (bx1 - bx0 + 1)) / 2.0
        eh = ((ay1 - ay0 + 1) + (by1 - by0 + 1)) / 2.0
        cdist = ((bx0 + bx1) / 2.0) - ((ax0 + ax1) / 2.0)
        cy = ((ay0 + ay1) / 2.0 + (by0 + by1) / 2.0) / 2.0
        result.update({
            "eye_px": [round(ew, 1), round(eh, 1)],
            "eye_w_pct_w": round(ew / w * 100, 2),
            "eye_h_pct_h": round(eh / h * 100, 2),
            "center_dist_pct_w": round(cdist / w * 100, 2),
            "center_y_pct_h": round(cy / h * 100, 2),
            "gap_pct_w": round((cdist - ew) / w * 100, 2),
            "aspect_h_over_w": round(eh / ew, 3),
        })
    elif len(eyes) == 1:
        x0, x1, y0, y1 = eyes[0]
        result.update({
            "eye_px": [x1 - x0 + 1, y1 - y0 + 1],
            "eye_w_pct_w": round((x1 - x0 + 1) / w * 100, 2),
            "eye_h_pct_h": round((y1 - y0 + 1) / h * 100, 2),
            "center_y_pct_h": round((y0 + y1) / 2.0 / h * 100, 2),
        })
    result["edge_softness"] = _edge_softness(img)
    return result


def _edge_softness(img):
    """水平扫描线穿过眼睛右边缘，统计从亮(<10%)到暗的过渡像素数。"""
    w, h = img.size
    px = img.load()
    samples = []
    for y in range(int(h * 0.3), int(h * 0.7), max(1, h // 40)):
        row = [luma(px[x, y]) for x in range(w)]
        peak = max(row)
        if peak < THRESHOLD * 2:
            continue
        # 从最亮点向右找下降到 15% 的过渡宽度
        i = row.index(peak)
        j = i
        while j < w and row[j] > peak * 0.15:
            j += 1
        samples.append(j - i)
    return round(sum(samples) / len(samples), 1) if samples else None


def main():
    p = argparse.ArgumentParser(description="截图几何/颜色量化分析")
    p.add_argument("files", nargs="+")
    p.add_argument("--json", help="把结果写入 JSON 文件")
    args = p.parse_args()
    results = []
    for f in args.files:
        path = Path(f)
        if not path.exists():
            print(f"FAIL：文件不存在 {path}")
            continue
        r = analyze(path)
        results.append(r)
        if r.get("empty"):
            print(f"{r['file']}: 全黑")
            continue
        print(f"{r['file']}  {r['screen']}  eyes={r.get('eyes_found')}")
        if "eye_w_pct_w" in r:
            print(f"  眼宽 {r['eye_w_pct_w']}%屏宽  眼高 {r['eye_h_pct_h']}%屏高  "
                  f"高宽比 {r.get('aspect_h_over_w')}")
            print(f"  中心距 {r.get('center_dist_pct_w')}%屏宽  间隙 {r.get('gap_pct_w')}%  "
                  f"垂直中心 {r['center_y_pct_h']}%屏高")
        print(f"  平均色 #{r['rgb_mean'][0]:02X}{r['rgb_mean'][1]:02X}{r['rgb_mean'][2]:02X}  "
              f"亮度 {r['luma_mean']}  边缘过渡 {r.get('edge_softness')}px")
    if args.json:
        out = Path(args.json)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"已写入 {out}")


if __name__ == "__main__":
    main()
