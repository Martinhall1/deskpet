"""眨眼行为验证：重置引擎 → 等待 N 秒 → 读取眨眼记录并输出统计。

用法:
  python tools/blink_test.py --seconds 60 [--label after] [--out artifacts/phase1_5/blink_60s_after.json]

统计口径：眨眼次数、各类型分布、平均/最小/最大间隔、平均时长、异常短间隔（<250ms）计数。
退出码：0 正常 / 2 设备不可用 / 4 采集失败
"""
import argparse
import json
import statistics
import sys
import time
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS))

import eyes  # noqa: E402


def main():
    p = argparse.ArgumentParser(description="眨眼行为验证")
    p.add_argument("--seconds", type=int, default=60)
    p.add_argument("--label", default="")
    p.add_argument("--out", default="")
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    p.add_argument("-s", "--serial")
    args = p.parse_args()

    eyes._TARGET["value"] = args.target
    r = eyes.send("reset", args.serial)
    if not r.get("ok"):
        print(f"FAIL：reset 失败 {r}")
        sys.exit(4)
    print(f"已重置引擎，采集 {args.seconds}s 自然待机眨眼 …")
    time.sleep(args.seconds)

    res = eyes.send(f"blinklog {args.seconds * 1000 + 2000} 60", args.serial)
    if not res.get("ok"):
        print(f"FAIL：blinklog 解析失败 {str(res)[:300]}")
        sys.exit(4)
    b = res["blink"]
    events = b.get("events", [])
    times = [e["t_ms"] for e in events]
    intervals = [times[i + 1] - times[i] for i in range(len(times) - 1)]
    durs = [e["dur_ms"] for e in events]
    per_min = b["count"] * 60.0 / args.seconds if args.seconds else 0

    summary = {
        "label": args.label,
        "device_seconds": args.seconds,
        "count": b["count"],
        "per_minute": round(per_min, 2),
        "types": b.get("types", {}),
        "avg_duration_ms": b.get("avg_duration_ms"),
        "duration_ms_min_max": [min(durs), max(durs)] if durs else None,
        "interval_ms_avg": round(statistics.mean(intervals), 1) if intervals else None,
        "interval_ms_stdev": round(statistics.pstdev(intervals), 1) if len(intervals) > 1 else None,
        "interval_ms_min_max": [min(intervals), max(intervals)] if intervals else None,
        "burst_lt_250ms": sum(1 for x in intervals if x < 250),
    }
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    if args.out:
        out = Path(args.out)
        out.parent.mkdir(parents=True, exist_ok=True)
        out.write_text(json.dumps({"summary": summary, "raw": b}, ensure_ascii=False, indent=2),
                       encoding="utf-8")
        print(f"已写入 {out}")
    # 判定：正常待机应 >= 6 次/分钟，且不应出现刷屏式密集眨眼
    ok = b["count"] >= args.seconds / 10 and summary["burst_lt_250ms"] <= 3
    print("PASS" if ok else "FAIL：眨眼频率或间隔异常")
    sys.exit(0 if ok else 4)


if __name__ == "__main__":
    main()
