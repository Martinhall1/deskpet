# -*- coding: utf-8 -*-
"""Phase 4.12 音频评测结果分析：ASR CER/延迟、VAD/SmartTurn 指标、声纹 FAR/FRR、声学特征。"""
import glob
import json
import math
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
A = os.path.join(ROOT, "artifacts", "phase4_12", "audio")
R = os.path.join(ROOT, "artifacts", "phase4_12", "results")


def latest(pattern):
    fs = sorted(glob.glob(os.path.join(R, pattern)), key=os.path.getmtime)
    return json.load(open(fs[-1], encoding="utf-8")) if fs else None


PUNCT = re.compile(r"[\s，。、？！,.?!；;：:\"'“”‘’（）()《》【】\-—…·]")


def norm_text(s):
    s = PUNCT.sub("", s or "")
    # 统一数字：中文数字与阿拉伯数字不做等价转换，仅保留字符
    return s.lower()


def edit_distance(a, b):
    n, m = len(a), len(b)
    if n == 0:
        return m
    prev = list(range(m + 1))
    for i in range(1, n + 1):
        cur = [i] + [0] * m
        for j in range(1, m + 1):
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (0 if a[i - 1] == b[j - 1] else 1))
        prev = cur
    return prev[m]


def pct(vals, p):
    if not vals:
        return 0
    s = sorted(vals)
    return s[min(len(s) - 1, int((len(s) - 1) * p))]


def eval_asr():
    refs = json.load(open(os.path.join(A, "asr_refs.json"), encoding="utf-8"))
    out = {}
    for th in (1, 2, 4):
        d = latest(f"sherpa_asr_t{th}*.json")
        if not d:
            continue
        r = d["result"]
        by_cond = {}
        total_err = total_len = 0
        rtf_all = []
        first_char = []
        final_lat = []
        for x in r["results"]:
            f = x["id"] + ".wav"
            meta = refs.get(f, {})
            cond = meta.get("cond", "?")
            ref = norm_text(meta.get("text", ""))
            hyp = norm_text(x["text"])
            c = by_cond.setdefault(cond, {"n": 0, "err": 0, "len": 0, "rtf": [], "first": [], "final": []})
            c["n"] += 1
            c["rtf"].append(x["rtf"])
            c["final"].append(x["final_latency_ms"])
            if x["first_char_audio_ms"] >= 0:
                c["first"].append(x["first_char_wall_ms"])
                first_char.append(x["first_char_wall_ms"])
            if ref:
                e = edit_distance(ref, hyp)
                c["err"] += e
                c["len"] += len(ref)
                total_err += e
                total_len += len(ref)
            rtf_all.append(x["rtf"])
            final_lat.append(x["final_latency_ms"])
        conds = {}
        for cond, c in by_cond.items():
            conds[cond] = {
                "n": c["n"],
                "cer": round(c["err"] / c["len"], 4) if c["len"] else None,
                "rtf_mean": round(sum(c["rtf"]) / len(c["rtf"]), 4),
                "rtf_p95": round(pct(c["rtf"], 0.95), 4),
                "first_char_ms_p50": pct(c["first"], 0.5),
                "final_latency_ms_p50": pct(c["final"], 0.5),
            }
        out[str(th)] = {
            "load_ms": r["load_ms"], "threads": r["threads"], "chunk_ms": r["chunk_ms"],
            "cer_overall": round(total_err / total_len, 4) if total_len else None,
            "rtf_mean": round(sum(rtf_all) / len(rtf_all), 4),
            "rtf_p95": round(pct(rtf_all, 0.95), 4),
            "first_char_ms_p50": pct(first_char, 0.5),
            "first_char_ms_p95": pct(first_char, 0.95),
            "final_latency_ms_p50": pct(final_lat, 0.5),
            "final_latency_ms_p95": pct(final_lat, 0.95),
            "conditions": conds,
            "mem_after_pss_kb": d.get("mem_after", {}).get("pss_kb"),
        }
    return out


def load_turn_meta():
    meta = json.load(open(os.path.join(A, "turn_meta.json"), encoding="utf-8"))
    return {m["file"].replace(".wav", ""): m for m in meta}


def eval_vad_method(results, meta, method):
    """results: {id: {'trailing_ms':..., 'decisions':{th:bool}}}；返回各阈值指标。"""
    thresholds = None
    for v in results.values():
        thresholds = sorted(int(k) for k in v["decisions"].keys())
        break
    out = {}
    for th in thresholds:
        # 在 clip 结束时：VAD 判定为结束(静音>=th) 且 gold=0 -> 抢答；gold=1 且静音>=th -> 及时正确结束；
        # gold=1 但静音<th -> 延迟到 th 才结束（不抢答，延迟=th）
        fp = fn = tp = tn = 0
        for cid, m in meta.items():
            v = results.get(cid)
            if not v:
                continue
            dec = bool(v["decisions"].get(str(th), False))
            if m["eot"] == 1:
                if dec:
                    tp += 1
                else:
                    fn += 1  # 尚未结束（将延迟到 th，仍算未抢答）
            else:
                if dec:
                    fp += 1  # 抢答
                else:
                    tn += 1
        n_complete = tp + fn
        n_incomplete = fp + tn
        out[str(th)] = {
            "complete_detect_rate": round(tp / max(1, n_complete), 4),
            "incomplete_false_end_rate": round(fp / max(1, n_incomplete), 4),
            "accuracy": round((tp + tn) / max(1, n_complete + n_incomplete), 4),
            "eot_latency_ms": th,
            "n_complete": n_complete, "n_incomplete": n_incomplete,
        }
    return out


def eval_turn():
    meta = load_turn_meta()
    out = {}
    # energy VAD
    d = latest("sherpa_turn_vad_energy_full*.json")
    if d:
        res = {}
        ms = []
        for x in d["result"]["results"]:
            res[x["id"]] = {"trailing_ms": x["trailing_silence_ms"], "decisions": x["decisions"]}
            ms.append(x["trailing_silence_ms"])
        out["energy_vad"] = eval_vad_method(res, meta, "energy")
        # 按类型细分（800ms 阈值）
        out["energy_vad_by_type"] = breakdown(res, meta, "800")
    # silero VAD
    d = latest("sherpa_vad_full*.json")
    if d:
        res = {}
        infer_ms = []
        per_win = []
        for x in d["result"]["results"]:
            res[x["id"]] = {"trailing_ms": x["trailing_silence_ms"], "decisions": x["decisions"]}
            infer_ms.append(x["infer_ms"])
            per_win.append(x["ms_per_window"])
        out["silero_vad"] = eval_vad_method(res, meta, "silero")
        out["silero_vad"]["infer_ms_p50"] = pct(infer_ms, 0.5)
        out["silero_vad"]["ms_per_window_mean"] = round(sum(per_win) / len(per_win), 4)
        out["silero_vad_by_type"] = breakdown(res, meta, "800")
    # smart-turn
    d = latest("ort_turn_smart_full*.json")
    if d:
        r = d["result"]
        res = {}
        for x in r["results"]:
            res[x["id"]] = {"prob": x["prob"], "pred": x["pred"]}
        metrics = {}
        for cid, m in meta.items():
            x = res.get(cid)
            if not x:
                continue
            key = (m["type"], m["eot"])
            metrics.setdefault(key, {"n": 0, "correct": 0, "probs": []})
            metrics[key]["n"] += 1
            metrics[key]["probs"].append(x["prob"])
            if x["pred"] == m["eot"]:
                metrics[key]["correct"] += 1
        tp = sum(1 for cid, m in meta.items() if cid in res and m["eot"] == 1 and res[cid]["pred"] == 1)
        fn = sum(1 for cid, m in meta.items() if cid in res and m["eot"] == 1 and res[cid]["pred"] == 0)
        fp = sum(1 for cid, m in meta.items() if cid in res and m["eot"] == 0 and res[cid]["pred"] == 1)
        tn = sum(1 for cid, m in meta.items() if cid in res and m["eot"] == 0 and res[cid]["pred"] == 0)
        out["smart_turn"] = {
            "load_ms": r["load_ms"],
            "feature_ms_p50": r["feature"]["p50_ms"], "feature_ms_p95": r["feature"]["p95_ms"],
            "infer_ms_p50": r["infer"]["p50_ms"], "infer_ms_p95": r["infer"]["p95_ms"],
            "complete_detect_rate": round(tp / max(1, tp + fn), 4),
            "incomplete_false_end_rate": round(fp / max(1, fp + tn), 4),
            "accuracy": round((tp + tn) / max(1, tp + fn + fp + tn), 4),
            "by_type": {f"{k[0]}_eot{k[1]}": {"n": v["n"], "acc": round(v["correct"] / v["n"], 3),
                                               "prob_mean": round(sum(v["probs"]) / v["n"], 3)}
                        for k, v in sorted(metrics.items())},
        }
    return out


def breakdown(res, meta, th):
    out = {}
    for cid, m in meta.items():
        v = res.get(cid)
        if not v:
            continue
        key = f"{m['type']}_eot{m['eot']}" + (f"_noise{m['noise']}" if m.get("noise") else "")
        o = out.setdefault(key, {"n": 0, "detect": 0})
        o["n"] += 1
        if bool(v["decisions"].get(th, False)):
            o["detect"] += 1
    return {k: {"n": v["n"], "detect_rate": round(v["detect"] / v["n"], 3)} for k, v in sorted(out.items())}


def cosine(a, b):
    dot = sum(x * y for x, y in zip(a, b))
    na = math.sqrt(sum(x * x for x in a))
    nb = math.sqrt(sum(y * y for y in b))
    return dot / (na * nb + 1e-12)


def eval_speaker():
    d = latest("sherpa_speaker_full*.json")
    if not d:
        return None
    meta = json.load(open(os.path.join(A, "speaker_meta.json"), encoding="utf-8"))
    emb = {}
    ms = []
    for x in d["result"]["results"]:
        emb[x["id"]] = x["embedding"]
        ms.append(x["ms"])
    # 注册：spk0 的 a/b/c clean 取平均（或逐条），测试：其余同人 vs 其他人
    enroll_ids = [m["file"].replace(".wav", "") for m in meta if m["speaker"] == "tts0" and m["cond"] == "clean" and m["file"].split("_")[-1][0] in "abc"]
    enroll_emb = [emb[i] for i in enroll_ids if i in emb]
    # 归一化平均
    dim = len(enroll_emb[0])
    mean = [sum(e[j] for e in enroll_emb) / len(enroll_emb) for j in range(dim)]
    same, diff = [], []
    for m in meta:
        cid = m["file"].replace(".wav", "")
        if cid not in emb or cid in enroll_ids:
            continue
        s = cosine(mean, emb[cid])
        if m["speaker"] == "tts0":
            same.append((s, cid, m["cond"]))
        else:
            diff.append((s, cid, m["cond"], m["speaker"]))
    # 阈值扫描
    best = None
    for th_i in range(0, 101):
        th = th_i / 100.0
        frr = sum(1 for s, _, _ in same if s < th) / max(1, len(same))
        far = sum(1 for s, _, _, _ in diff if s >= th) / max(1, len(diff))
        if best is None or abs(frr - far) < abs(best["frr"] - best["far"]):
            best = {"th": th, "far": round(far, 4), "frr": round(frr, 4), "eer": round((far + frr) / 2, 4)}
    return {
        "dim": d["result"]["dim"],
        "load_ms": d["result"]["load_ms"],
        "ms_p50": pct(ms, 0.5), "ms_p95": pct(ms, 0.95),
        "enroll_utts": len(enroll_ids),
        "same_n": len(same), "diff_n": len(diff),
        "same_score_min": round(min(s for s, _, _ in same), 4),
        "same_score_mean": round(sum(s for s, _, _ in same) / len(same), 4),
        "diff_score_max": round(max(s for s, _, _, _ in diff), 4),
        "diff_score_mean": round(sum(s for s, _, _, _ in diff) / len(diff), 4),
        "eer": best,
        "same_by_cond": group_scores(same),
        "diff_by_cond": group_scores([(s, c, cond) for s, c, cond, _ in diff]),
        "mem_after_pss_kb": d.get("mem_after", {}).get("pss_kb"),
    }


def group_scores(items):
    g = {}
    for s, cid, cond in items:
        g.setdefault(cond, []).append(s)
    return {k: {"n": len(v), "mean": round(sum(v) / len(v), 4), "min": round(min(v), 4), "max": round(max(v), 4)}
            for k, v in sorted(g.items())}


def eval_acoustic():
    d = latest("sherpa_acoustic_full*.json")
    if not d:
        return None
    r = d["result"]
    meta = {m["file"].replace(".wav", ""): m for m in json.load(open(os.path.join(A, "emotion_meta.json"), encoding="utf-8"))}
    rows = {}
    for x in r["results"]:
        m = meta.get(x["id"], {})
        key = m.get("cond", "?")
        rows.setdefault(key, []).append(x)
    out = {"ms_p50": r["ms_p50"], "ms_max": r["ms_max"], "ms_mean": r["ms_mean"]}
    for cond, xs in rows.items():
        out[cond] = {
            "n": len(xs),
            "rms_db_mean": round(sum(x["rms_db_mean"] for x in xs) / len(xs), 1),
            "pitch_mean_hz": round(sum(x["pitch_mean_hz"] for x in xs) / len(xs), 1),
            "pitch_std_hz": round(sum(x["pitch_std_hz"] for x in xs) / len(xs), 1),
            "syllable_rate": round(sum(x["syllable_rate_per_s"] for x in xs) / len(xs), 2),
            "voiced_ratio": round(sum(x["voiced_ratio"] for x in xs) / len(xs), 2),
        }
    return out


def main():
    summary = {
        "asr": eval_asr(),
        "turn": eval_turn(),
        "speaker": eval_speaker(),
        "acoustic": eval_acoustic(),
    }
    p = os.path.join(ROOT, "artifacts", "phase4_12", "summary_audio.json")
    json.dump(summary, open(p, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
    print(json.dumps(summary, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
