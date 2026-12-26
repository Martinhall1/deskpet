# -*- coding: utf-8 -*-
"""Phase 9.3 补充轮：farfield(VR) 链路+回声测试；MIC 在 output_gain=1.0 下的误打断率定征。
为部署决策（VC vs VR vs MIC）补齐数据。"""
import json
import os
import shutil
import subprocess
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
from p920_accept import HttpAudio, lan_ip  # noqa: E402
from p930_accept import newest_session_wavs, logcat_count, check, TAIL, CLIPS  # noqa: E402
from p930_chain_analysis import analyze_chain  # noqa: E402

PKG = p5.PKG
TMP = os.environ["TEMP"]
MATERIAL = os.path.join(TMP, "p9-diag", "p92-material")
HTTP_DIR = os.path.join(TMP, "p9-diag", "p930-http2")
OUT = os.path.join(TOOLS, "output")
RES = os.path.join(OUT, "p930_r2")


def main():
    target = "vivo"
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    adb, serial = require_target(target, None)
    p5.ensure_app(adb, serial)
    os.makedirs(RES, exist_ok=True)
    os.makedirs(HTTP_DIR, exist_ok=True)
    for c in CLIPS:
        shutil.copy2(os.path.join(MATERIAL, c), os.path.join(HTTP_DIR, c))
    http = HttpAudio(HTTP_DIR, port=18798)
    http.start()
    ip = lan_ip()

    p5.debug_cmd(adb, serial, "voice stop", wait=8)
    p5.debug_cmd(adb, serial, "voice desktop off", wait=8)
    p5.debug_cmd(adb, serial, "wake off", wait=8)

    report = {"chain": {}, "echo": {}}
    try:
        # --- farfield(VR) 链路（2 clips × 2 reps） ---
        rows = []
        for c in CLIPS[:2]:
            for rep in (0, 1):
                r = p5.debug_cmd(adb, serial, "voice diag farfield 20000 silent", wait=10)
                if not r.get("ok"):
                    rows.append({"clip": c, "rep": rep, "error": "diag_fail"})
                    continue
                time.sleep(1.2)
                xc.mina("play_url", did_tail=TAIL, url=f"http://{ip}:18798/{c}")
                time.sleep(20.5)
                xc.mina("stop", did_tail=TAIL)
                time.sleep(1.0)
                raw_l, proc_l = newest_session_wavs(adb, serial)
                # 拷贝到 r2 目录避免与上轮混淆
                import shutil as _s
                dst = {}
                for kind, lp in (("raw", raw_l), ("proc", proc_l)):
                    if lp:
                        d2 = os.path.join(RES, "ff_" + os.path.basename(lp))
                        _s.copy2(lp, d2)
                        dst[kind] = os.path.basename(d2)
                rows.append({"clip": c, "rep": rep, **dst})
                print(f"  ff-chain {c[:18]} rep{rep}: {dst}", flush=True)
                time.sleep(1.5)
        report["chain"]["farfield"] = rows

        # --- farfield 回声测试（正常播放增益 1.0） ---
        rb0 = p5.debug_cmd(adb, serial, "devconfig get barge_in_threshold", wait=8)
        orig_thr = (rb0 or {}).get("value")
        p5.debug_cmd(adb, serial, "devconfig set barge_in_threshold 0.015", wait=8)
        xc.mina("volume", did_tail=TAIL, volume=70)
        try:
            for prof in ("farfield", "natural_mic"):
                subprocess.run([adb, "-s", serial, "shell", "logcat -c"], capture_output=True, timeout=30)
                b0 = logcat_count(adb, serial, "BARGE_LOCAL")
                r = p5.debug_cmd(adb, serial, f"voice diag {prof} 18000", wait=10)
                time.sleep(2.0)
                q0 = len(logcat_count(adb, serial, "BARGE_LOCAL"))
                time.sleep(4.5)
                q1 = len(logcat_count(adb, serial, "BARGE_LOCAL"))
                spurious = q1 - q0
                xc.mina("play_url", did_tail=TAIL, url=f"http://{ip}:18798/mat_question_s476t8.wav")
                time.sleep(3.0)
                b1 = logcat_count(adb, serial, "BARGE_LOCAL")
                triggered = len(b1) - len(b0) - spurious
                xc.mina("stop", did_tail=TAIL)
                time.sleep(8.0)
                report["echo"][prof] = {
                    "spurious_quiet": spurious,
                    "user_barge": triggered,
                    "barge_lines": [l.strip()[:150] for l in b1[-5:]],
                }
                print(f"  echo2 {prof}: spurious={spurious} user_barge={triggered}", flush=True)
                time.sleep(1.5)
        finally:
            if orig_thr is not None:
                p5.debug_cmd(adb, serial, f"devconfig set barge_in_threshold {orig_thr}", wait=8)

        analysis = analyze_chain(RES, MATERIAL, {"farfield": rows})
        report["analysis"] = analysis
        print("ANALYSIS2 " + json.dumps(analysis, ensure_ascii=False)[:600], flush=True)
    finally:
        xc.mina("stop", did_tail=TAIL)
        xc.mina("volume", did_tail=TAIL, volume=12)
        p5.debug_cmd(adb, serial, "voice stop", wait=8)
        p5.debug_cmd(adb, serial, "voice desktop on", wait=8)
        p5.debug_cmd(adb, serial, "wake on", wait=8)
        http.stop()
        shutil.rmtree(HTTP_DIR, ignore_errors=True)
    with open(os.path.join(OUT, "p930_round2.json"), "w", encoding="utf-8") as f:
        json.dump(report, f, ensure_ascii=False, indent=1)
    passed = sum(1 for r in p930_accept.RESULTS if r["pass"])
    print(f"==== ROUND2 done ({passed} checks passed so far) ====")


import p930_accept  # noqa: E402

if __name__ == "__main__":
    main()
