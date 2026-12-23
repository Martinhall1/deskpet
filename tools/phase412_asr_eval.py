# -*- coding: utf-8 -*-
"""ASR 结果分析：python tools/phase412_asr_eval.py <result_glob> [show_n]"""
import glob
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
R = os.path.join(ROOT, "artifacts", "phase4_12", "results")
PUNCT = re.compile(r"[\s，。、？！,.?!；;：:\"'“”‘’（）()《》【】\-—…·]")


def norm(s):
    return PUNCT.sub("", s or "").lower()


def ed(a, b):
    n, m = len(a), len(b)
    prev = list(range(m + 1))
    for i in range(1, n + 1):
        cur = [i] + [0] * m
        for j in range(1, m + 1):
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (a[i - 1] != b[j - 1]))
        prev = cur
    return prev[m]


def main():
    pat = sys.argv[1]
    show_n = int(sys.argv[2]) if len(sys.argv) > 2 else 6
    fs = sorted(glob.glob(os.path.join(R, pat)), key=os.path.getmtime)
    if not fs:
        print("no result for", pat)
        return
    d = json.load(open(fs[-1], encoding="utf-8"))
    print("file", os.path.basename(fs[-1]), "ok", d.get("ok"), d.get("error"))
    r = d["result"]
    err = ln = 0
    cond = {}
    rtf = []
    fc = []
    for x in r["results"]:
        ref = norm(x.get("ref", ""))
        hyp = norm(x["text"])
        if ref:
            e = ed(ref, hyp)
            err += e
            ln += len(ref)
            c = cond.setdefault(x.get("cond", "?"), [0, 0, 0])
            c[0] += e
            c[1] += len(ref)
            c[2] += 1
        rtf.append(x["rtf"])
        if x["first_char_audio_ms"] >= 0:
            fc.append(x["first_char_wall_ms"])
    print("CER", round(err / max(1, ln), 4), "RTF mean", round(sum(rtf) / len(rtf), 4),
          "p95", round(sorted(rtf)[int(len(rtf) * 0.95)], 4),
          "firstchar p50", sorted(fc)[len(fc) // 2] if fc else -1,
          "load_ms", r["load_ms"], "pss_kb", d.get("mem_after", {}).get("pss_kb"))
    print("conds", {k: (v[2], round(v[0] / max(1, v[1]), 3)) for k, v in cond.items()})
    for x in r["results"][:show_n]:
        print(" ", x["id"], "|", x.get("ref", "")[:26], "|", x["text"][:34])


if __name__ == "__main__":
    main()
