# -*- coding: utf-8 -*-
"""Phase 9.3 编排：AudioEngine 正式链路验证 + MIC 回声/打断回归（Mock 诊断会话，零云端）。

A. 链路验证：voice diag <profile> → S12A 播放真人录音 → AudioEngine(AGC+上行) → Mock → raw/proc 落盘 → 离线对比
B. 回声/打断：diag 会话(Mock 自动播音) → 无讲话窗口统计误打断 → S12A 插话验证本地双讲检测 → logcat BARGE_LOCAL(echo基线)
C. 部署：全部通过后 audio profile natural_mic 并回读确认；提供回退命令

用法：python tools/phase92/p930_accept.py [--target vivo] [--skip-chain] [--skip-echo]
"""
import json
import os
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

PKG = p5.PKG
TMP = os.environ["TEMP"]
MATERIAL = os.path.join(TMP, "p9-diag", "p92-material")
HTTP_DIR = os.path.join(TMP, "p9-diag", "p930-http")
OUT = os.path.join(TOOLS, "output")
RES = os.path.join(OUT, "p930")
TAIL = "49b9"  # S12A
PROFILES = ["natural", "natural_mic"]
CLIPS = ["mat_clear_short_s463t9.wav", "mat_question_s476t8.wav", "mat_name_call_s476t10.wav"]
RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append({"name": name, "pass": bool(cond), "detail": str(detail)[:400]})
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else " | " + str(detail)[:300]), flush=True)
    return bool(cond)


def newest_session_wavs(adb, serial):
    day = time.strftime("%Y-%m-%d")
    base = f"/sdcard/Android/data/{PKG}/files/captures/audio/{day}"
    r = subprocess.run([adb, "-s", serial, "shell", f"ls -t {base}/*_raw.wav 2>/dev/null | head -1"],
                       capture_output=True, text=True, timeout=30)
    raw_remote = (r.stdout or "").strip()
    if not raw_remote:
        return None, None
    sid = os.path.basename(raw_remote).replace("_raw.wav", "")
    os.makedirs(RES, exist_ok=True)
    raw_l = os.path.join(RES, f"{sid}_raw.wav")
    proc_l = os.path.join(RES, f"{sid}_proc.wav")
    subprocess.run([adb, "-s", serial, "pull", raw_remote, raw_l], capture_output=True, timeout=120)
    subprocess.run([adb, "-s", serial, "pull", f"{base}/{sid}_proc.wav", proc_l], capture_output=True, timeout=120)
    return (raw_l if os.path.exists(raw_l) else None), (proc_l if os.path.exists(proc_l) else None)


def logcat_count(adb, serial, pattern, since_s=60):
    r = subprocess.run([adb, "-s", serial, "shell", f"logcat -d -t {since_s * 1000}"],
                       capture_output=True, text=True, timeout=60, encoding="utf-8", errors="replace")
    lines = [l for l in (r.stdout or "").splitlines() if pattern in l]
    return lines


def main():
    target = "vivo"
    skip_chain = "--skip-chain" in sys.argv
    skip_echo = "--skip-echo" in sys.argv
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    adb, serial = require_target(target, None)
    p5.ensure_app(adb, serial)
    os.makedirs(RES, exist_ok=True)

    snap_vol = {d["did_tail"]: d.get("volume") for d in (xc.mina("list").get("devices") or []) if d.get("volume") is not None}
    st0 = p5.debug_cmd(adb, serial, "voice state", wait=8)
    orig_profile = ((st0 or {}).get("session", {}) or {}).get("audio_profile")

    # 隔离
    p5.debug_cmd(adb, serial, "voice stop", wait=8)
    p5.debug_cmd(adb, serial, "voice desktop off", wait=8)
    p5.debug_cmd(adb, serial, "wake off", wait=8)
    xc.mina("volume", did_tail=TAIL, volume=50)

    os.makedirs(HTTP_DIR, exist_ok=True)
    import shutil
    for c in CLIPS:
        shutil.copy2(os.path.join(MATERIAL, c), os.path.join(HTTP_DIR, c))
    http = HttpAudio(HTTP_DIR)
    http.start()
    ip = lan_ip()

    chain_report = {}
    echo_report = {}
    try:
        # ---------- A. AudioEngine 正式链路验证 ----------
        if not skip_chain:
            for prof in PROFILES:
                rows = []
                for c in CLIPS:
                    for rep in (0, 1):
                        r = p5.debug_cmd(adb, serial, f"voice diag {prof} 20000 silent", wait=10)
                        if not r.get("ok"):
                            rows.append({"clip": c, "rep": rep, "error": "diag_start_fail"})
                            continue
                        time.sleep(1.2)  # 等会话 ready + AudioEngine 启动
                        req_ms = int(time.time() * 1000)
                        xc.mina("play_url", did_tail=TAIL, url=f"http://{ip}:18799/{c}")
                        time.sleep(20.5)  # 等 diag 定时停止（覆盖 请求→出声 ~6.5s 延迟）
                        xc.mina("stop", did_tail=TAIL)
                        time.sleep(1.0)
                        raw_l, proc_l = newest_session_wavs(adb, serial)
                        rows.append({"clip": c, "rep": rep, "request_ms": req_ms,
                                     "raw": os.path.basename(raw_l) if raw_l else None,
                                     "proc": os.path.basename(proc_l) if proc_l else None})
                        print(f"  chain {prof} {c[:20]} rep{rep}: raw={bool(raw_l)} proc={bool(proc_l)}", flush=True)
                        time.sleep(1.5)
                chain_report[prof] = rows

        # ---------- B. 回声/打断回归 ----------
        if not skip_echo:
            # 远场声源电平低于默认打断门限：临时下调 barge_in_threshold、S12A 提升音量、手机播放增益减半降低回声
            rb0 = p5.debug_cmd(adb, serial, "devconfig get barge_in_threshold", wait=8)
            orig_thr = (rb0 or {}).get("value")
            rg0 = p5.debug_cmd(adb, serial, "devconfig get output_gain", wait=8)
            orig_gain = (rg0 or {}).get("value")
            p5.debug_cmd(adb, serial, "devconfig set barge_in_threshold 0.015", wait=8)
            p5.debug_cmd(adb, serial, "devconfig set output_gain 0.5", wait=8)
            xc.mina("volume", did_tail=TAIL, volume=70)
            time.sleep(0.5)
            try:
                for prof in PROFILES:
                    subprocess.run([adb, "-s", serial, "shell", "logcat -c"], capture_output=True, timeout=30)
                    barge_before = logcat_count(adb, serial, "BARGE_LOCAL")
                    r = p5.debug_cmd(adb, serial, f"voice diag {prof} 18000", wait=10)
                    time.sleep(2.0)
                    # 无讲话窗口 T+2~T+7：Mock 播音中，不应有真人插话打断
                    quiet_win_barge0 = len(logcat_count(adb, serial, "BARGE_LOCAL"))
                    time.sleep(4.5)
                    quiet_win_barge1 = len(logcat_count(adb, serial, "BARGE_LOCAL"))
                    spurious = quiet_win_barge1 - quiet_win_barge0
                    # T+8：S12A 播放真人语音 → 应触发本地双讲打断（停播）
                    xc.mina("play_url", did_tail=TAIL, url=f"http://{ip}:18799/mat_question_s476t8.wav")
                    time.sleep(3.0)
                    barge_after = logcat_count(adb, serial, "BARGE_LOCAL")
                    triggered = len(barge_after) - len(barge_before) - spurious
                    xc.mina("stop", did_tail=TAIL)
                    time.sleep(8.0)  # 等 diag 停止
                    raw_l, proc_l = newest_session_wavs(adb, serial)
                    st = p5.debug_cmd(adb, serial, "voice state", wait=8)
                    echo_report[prof] = {
                        "spurious_barge_quiet_window": spurious,
                        "barge_total": len(barge_after) - len(barge_before),
                        "user_speech_barge_triggered": triggered,
                        "barge_lines": [l.strip()[:160] for l in barge_after[-6:]],
                        "session_wav": os.path.basename(proc_l) if proc_l else None,
                        "post_state": ((st or {}).get("session", {}) or {}).get("state"),
                    }
                    print(f"  echo {prof}: spurious={spurious} triggered={triggered}", flush=True)
                    check(f"E-{prof} 无讲话无误打断", spurious == 0, spurious)
                    check(f"E-{prof} 真人插话触发打断", triggered >= 1, echo_report[prof]["barge_lines"])
                    time.sleep(2)
            finally:
                if orig_thr is not None:
                    p5.debug_cmd(adb, serial, f"devconfig set barge_in_threshold {orig_thr}", wait=8)
                if orig_gain is not None:
                    p5.debug_cmd(adb, serial, f"devconfig set output_gain {orig_gain}", wait=8)
                xc.mina("volume", did_tail=TAIL, volume=50)

        # ---------- C. 离线分析（链路完整性） ----------
        from p930_chain_analysis import analyze_chain
        analysis = analyze_chain(os.path.join(RES), MATERIAL, chain_report)
        with open(os.path.join(OUT, "p930_chain.json"), "w", encoding="utf-8") as f:
            json.dump({"chain_files": chain_report, "echo": echo_report, "analysis": analysis},
                      f, ensure_ascii=False, indent=1)
        print("ANALYSIS " + json.dumps(analysis, ensure_ascii=False)[:800], flush=True)

        # ---------- D. 部署决策 ----------
        ok_deploy = analysis.get("mic_better", False)
        for prof in PROFILES:
            ok_deploy = ok_deploy and not echo_report.get(prof, {}).get("spurious_barge_quiet_window")
        if ok_deploy:
            rv = p5.debug_cmd(adb, serial, "audio profile natural_mic", wait=8)
            check("D0 切换 natural_mic", (rv or {}).get("ok", False), rv)
            st2 = p5.debug_cmd(adb, serial, "voice state", wait=8)
            cur = ((st2 or {}).get("session", {}) or {}).get("audio_profile")
            check("D1 回读生效 natural_mic", cur == "natural_mic", cur)
            echo_report["deployed"] = cur
        else:
            echo_report["deployed"] = f"kept {orig_profile} (条件不满足)"
            print("DEPLOY: 条件不满足，保留原配置", analysis.get("reason", ""))
    finally:
        # 恢复
        xc.mina("stop", did_tail=TAIL)
        for tail, vol in snap_vol.items():
            for attempt in range(3):
                actual = None
                rv = xc.mina("volume", did_tail=tail, volume=int(vol))
                time.sleep(0.8)
                rb = xc.mina("status", did_tail=tail)
                rr = rb.get("result")
                actual = rr.get("volume") if isinstance(rr, dict) else None
                if actual == vol:
                    break
            check(f"R-音量恢复 {tail}={vol}", actual == vol, {"read": actual, "set": rv.get("ok")})
        p5.debug_cmd(adb, serial, "voice stop", wait=8)
        p5.debug_cmd(adb, serial, "voice desktop on", wait=8)
        p5.debug_cmd(adb, serial, "wake on", wait=8)
        http.stop()
        try:
            import shutil as _sh
            _sh.rmtree(HTTP_DIR, ignore_errors=True)
        except Exception:
            pass

    passed = sum(1 for r in RESULTS if r["pass"])
    print(f"\n==== P9.3 RESULT {passed}/{len(RESULTS)} PASS ====")
    with open(os.path.join(OUT, "p930_checks.json"), "w", encoding="utf-8") as f:
        json.dump(RESULTS, f, ensure_ascii=False, indent=1)
    return 0 if passed == len(RESULTS) else 1


if __name__ == "__main__":
    sys.exit(main())
