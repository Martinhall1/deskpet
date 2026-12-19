"""日志收集：logcat 转储或限时采集，原始日志本地保存，输出过滤后的关键错误摘要。"""
import argparse
import subprocess
import sys
from collections import Counter
from datetime import datetime

from common import add_target_arg, adb_shell, require_target, save_raw


def filter_summary(lines, pattern=None, tail=40):
    """统计级别分布，并返回摘要行（最多 tail 条，取最近出现的）。
    带 pattern 时只返回匹配 pattern 的行；否则返回 E/F 级别行。格式: MM-DD HH:MM:SS.mmm E/Tag(...)"""
    import re
    lv_re = re.compile(r"\s([VDIWEF])/")
    levels = Counter()
    matched = []
    for line in lines:
        m = lv_re.search(line[:60])
        if m:
            levels[m.group(1)] += 1
        if pattern:
            if pattern.lower() in line.lower():
                matched.append(line)
        elif m and m.group(1) in "EF":
            matched.append(line)
    return levels, matched[-tail:]


def main():
    p = argparse.ArgumentParser(description="收集 logcat 日志")
    p.add_argument("--duration", type=int, help="实时采集秒数（默认一次性转储）")
    p.add_argument("--filter", help="只保留包含该关键词的行（摘要部分）")
    p.add_argument("--tail", type=int, default=40, help="摘要最多输出条数（最近 N 条，默认 40）")
    p.add_argument("--clear", action="store_true", help="先清空日志缓冲区")
    p.add_argument("-s", "--serial", help="ADB 设备序列号")
    add_target_arg(p)
    args = p.parse_args()

    adb, serial = require_target(args.target, args.serial)
    if args.clear:
        adb_shell(adb, serial, ["logcat", "-c"])

    if args.duration:
        print(f"采集 logcat {args.duration} 秒...")
        proc = subprocess.Popen([adb, "-s", serial, "logcat", "-v", "time"],
                                stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, errors="replace")
        try:
            out, _ = proc.communicate(timeout=args.duration)
        except subprocess.TimeoutExpired:
            proc.kill()
            out, _ = proc.communicate()
    else:
        code, out, _ = adb_shell(adb, serial, ["logcat", "-d", "-v", "time"], timeout=60)

    lines = [l for l in out.splitlines() if l.strip()]
    raw_path = save_raw(f"logcat_{datetime.now():%Y%m%d_%H%M%S}.log", out)

    levels, errors = filter_summary(lines, args.filter, args.tail)
    print(f"共 {len(lines)} 行，级别分布: {dict(levels)}")
    if errors:
        print(f"摘要（最近 {len(errors)} 条{'，过滤: ' + args.filter if args.filter else '，E/F 级'}）:")
        for e in errors:
            print(f"  {e[:220]}")
    else:
        print("无匹配行。")
    print(f"原始日志: {raw_path}")


if __name__ == "__main__":
    main()
