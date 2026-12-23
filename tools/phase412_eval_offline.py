# -*- coding: utf-8 -*-
"""评估5 汇总：离线指令链路（ASR -> 规则意图 -> 本地工具 -> 中文 TTS），并输出 ASR 结果对比。"""
import glob
import json
import os
import re

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
R = os.path.join(ROOT, "artifacts", "phase4_12", "results")
A = os.path.join(ROOT, "artifacts", "phase4_12", "audio")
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


def asr_eval(pat, conds):
    fs = sorted(glob.glob(os.path.join(R, pat)), key=os.path.getmtime)
    if not fs:
        return None
    d = json.load(open(fs[-1], encoding="utf-8"))
    r = d["result"]
    err = ln = 0
    rtf = []
    fc = []
    by = {}
    for x in r["results"]:
        c = conds.get(x["id"], "clean_tts")
        ref = norm(x.get("ref", ""))
        if ref:
            e = ed(ref, norm(x["text"]))
            err += e
            ln += len(ref)
            b = by.setdefault(c, [0, 0])
            b[0] += e
            b[1] += len(ref)
        rtf.append(x["rtf"])
        if x["first_char_audio_ms"] >= 0:
            fc.append(x["first_char_wall_ms"])
    return {
        "file": os.path.basename(fs[-1]), "cer": round(err / max(1, ln), 4),
        "rtf_mean": round(sum(rtf) / len(rtf), 4),
        "first_char_ms_p50": sorted(fc)[len(fc) // 2] if fc else -1,
        "load_ms": r["load_ms"],
        "by_cond": {k: (v[1], round(v[0] / max(1, v[1]), 3)) for k, v in by.items()},
    }


def main():
    refs = json.load(open(os.path.join(A, "asr_refs.json"), encoding="utf-8"))
    conds = {k.replace(".wav", ""): v["cond"] for k, v in refs.items()}
    out = {"offline": [], "asr": {}}
    for f in sorted(glob.glob(os.path.join(R, "sherpa_offline_cmd_*")), key=os.path.getmtime):
        d = json.load(open(f, encoding="utf-8"))
        if not d.get("ok"):
            continue
        r = d["result"]
        res = r["results"]
        n = r["n"]
        corr = r["correct"]
        # 若 ASR 文本与参考不同，可区分是识别错还是意图/槽位错
        entry = {
            "file": os.path.basename(f), "n": n, "correct": corr, "acc": round(corr / max(1, n), 3),
            "asr_load_ms": r["asr_load_ms"], "tts_load_ms": r["tts_load_ms"],
            "chain_ms_mean": round(sum(x["chain_ms"] for x in res) / n, 1),
            "asr_ms_mean": round(sum(x["asr_ms"] for x in res) / n, 1),
            "intent_ms_mean": round(sum(x["intent_ms"] for x in res) / n, 3),
            "tts_ms_mean": round(sum(x["tts_ms"] for x in res) / n, 1),
            "tts_audio_ms_mean": round(sum(x["tts_audio_ms"] for x in res) / n, 1),
            "fails": [{"id": x["id"], "text": x["text"], "action": x["action"], "gold": x["gold_action"],
                       "gold_slot": x["gold_slot"]} for x in res if not x["ok"]],
            "asr_exact": sum(1 for x in res if x["text"]),
        }
        out["offline"].append(entry)
        print(entry["file"], "n", n, "acc", entry["acc"], "chain", entry["chain_ms_mean"],
              "asr", entry["asr_ms_mean"], "tts", entry["tts_ms_mean"], "fails", len(entry["fails"]))

    # 16k Huihui 子集 ASR（把 offline hh 结果的 ASR 文本与 refs 比对）
    hh_refs = json.load(open(os.path.join(A, "asr16_refs.json"), encoding="utf-8"))
    hh_map = {k.replace("hh_", "").replace(".wav", ""): v["text"] for k, v in hh_refs.items()}
    for f in sorted(glob.glob(os.path.join(R, "sherpa_offline_cmd_airhh_*")), key=os.path.getmtime):
        d = json.load(open(f, encoding="utf-8"))
        if not d.get("ok"):
            continue
        res = d["result"]["results"]
        err = ln = 0
        exact = 0
        for x in res:
            ref = norm(hh_map.get(x["id"], ""))
            if ref:
                e = ed(ref, norm(x["text"]))
                err += e
                ln += len(ref)
                if e == 0:
                    exact += 1
        print("HH ASR", os.path.basename(f), "CER", round(err / max(1, ln), 4), "exact", exact, "/", len(res))

    for name, pat in [("14m_t1", "sherpa_asr_t1_*"), ("14m_t2", "sherpa_asr_t2_*"),
                      ("14m_t4", "sherpa_asr_t4_*"), ("ctc_t2", "sherpa_asr_ctc_t2_*")]:
        # 兼容 t1b/t2b/t4b
        pat2 = pat.replace("_t1_", "_t1b_").replace("_t2_", "_t2b_").replace("_t4_", "_t4b_")
        cand = sorted(glob.glob(os.path.join(R, pat2)) + glob.glob(os.path.join(R, pat)), key=os.path.getmtime)
        if cand:
            d = json.load(open(cand[-1], encoding="utf-8"))
            r = d["result"]
            err = ln = 0
            rtf = []
            fc = []
            for x in r["results"]:
                ref = norm(x.get("ref", ""))
                if ref:
                    err += ed(ref, norm(x["text"]))
                    ln += len(ref)
                rtf.append(x["rtf"])
                if x["first_char_audio_ms"] >= 0:
                    fc.append(x["first_char_wall_ms"])
            out["asr"][name] = {
                "file": os.path.basename(cand[-1]), "cer": round(err / max(1, ln), 4),
                "rtf_mean": round(sum(rtf) / len(rtf), 4),
                "rtf_p95": round(sorted(rtf)[int(len(rtf) * 0.95)], 4),
                "first_char_ms_p50": sorted(fc)[len(fc) // 2] if fc else -1,
                "load_ms": r["load_ms"],
                "pss_kb": d.get("mem_after", {}).get("pss_kb"),
            }
    json.dump(out, open(os.path.join(ROOT, "artifacts", "phase4_12", "summary_offline.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=1)
    print("asr", json.dumps(out["asr"], ensure_ascii=False, indent=0))


if __name__ == "__main__":
    main()
