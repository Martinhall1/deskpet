# -*- coding: utf-8 -*-
"""Phase 9.4 影视对白子任务：扫描本地/NAS 已授权媒体（只读列表，不复制内容）。

用法：python tools/phase94/p942_media_scan.py
输出：tools/output/p942/media_files.json
"""
import json
import os

CANDS = ["D:\\", "E:\\", "F:\\", "G:\\",
         "\\\\fnos\\media", "\\\\fnos\\影视", "\\\\fnos\\video",
         "\\\\192.168.31.161\\media", "\\\\192.168.31.161\\video", "\\\\192.168.31.161"]
EXT = (".mkv", ".mp4", ".ts", ".avi", ".rmvb", ".m4v", ".flv", ".wmv")
SUB_EXT = (".srt", ".ass", ".vtt")
TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
OUT = os.path.join(TOOLS, "output", "p942")


def main():
    hits = []
    subs = []
    for c in CANDS:
        if not os.path.exists(c):
            continue
        n0 = len(hits)
        for root, dirs, files in os.walk(c):
            depth = root[len(c):].count(os.sep)
            if depth > 3:
                dirs[:] = []
                continue
            # 跳过系统/隐藏目录
            dirs[:] = [d for d in dirs if not d.startswith((".", "$", "System Volume"))]
            for f in files:
                fl = f.lower()
                if fl.endswith(EXT):
                    hits.append(os.path.join(root, f))
                elif fl.endswith(SUB_EXT):
                    subs.append(os.path.join(root, f))
            if len(hits) - n0 > 80:
                break
    os.makedirs(OUT, exist_ok=True)
    with open(os.path.join(OUT, "media_files.json"), "w", encoding="utf-8") as fp:
        json.dump({"video": hits, "subtitle": subs}, fp, ensure_ascii=False, indent=1)
    print(f"视频 {len(hits)}，字幕 {len(subs)}")
    for h in hits[:40]:
        print("V", h)
    for s in subs[:20]:
        print("S", s)


if __name__ == "__main__":
    main()
