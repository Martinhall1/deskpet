# -*- coding: utf-8 -*-
"""Phase 9.5 第六节：真实物理对话验证（S12A 播放已知文本 TTS → vivo 真实麦克风采集）。

与数字注入（p952）的区别：音频走真实物理链路（音箱→空气→手机MIC），
半双工 stable 在物理模式下验证（朵朵播报时暂停麦克风上传，防回声自激）。
其余隔离/预算/快照恢复与 p952 一致。

用法：python tools/phase95/p953_physical.py --scenarios smoke,A,B
"""
import argparse
import json
import os
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
sys.path.insert(0, os.path.join(TOOLS, "phase94"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
from p920_accept import dbg_fire_and_forget, dbg_wait_result, lan_ip  # noqa: E402
import budget  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
from p943_realtime_e2e import (  # noqa: E402
    _extract_turns, _turn_key, _snapshot_config, _restore_config, ensure_screen_on, HttpAudio,
)
from p952_realtime_inject import (  # noqa: E402
    OUT, MAT_DIR, SCENARIOS, OPENER, judge_turn, voice_state, capture_export, wait_session_ready,
    wait_turn_done, log, RT_PER_TURN_CAP,
)

S12A = "49b9"


def dbg(adb, serial, cmd, wait=30.0):
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--scenarios", default="smoke,A,B")
    args = ap.parse_args()
    scenarios = [s.strip() for s in args.scenarios.split(",") if s.strip() in SCENARIOS]
    if not scenarios:
        raise SystemExit("无有效场景")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT, exist_ok=True)
    results = []
    snap_cfg = {}
    http = HttpAudio(MAT_DIR, port=18798)
    http.start()
    try:
        snap_cfg = _snapshot_config(adb, serial)
        ensure_screen_on(adb, serial)
        r0 = xc.mina("list")
        devs = (r0.get("devices") or []) if isinstance(r0, dict) else []
        vol0 = None
        for d in devs:
            if str(d.get("did_tail", "")).endswith(S12A):
                vol0 = d.get("volume")
        log(f"S12A 在线={any(str(d.get('did_tail','')).endswith(S12A) and d.get('presence')=='online' for d in devs)} 原音量={vol0}")
        xc.mina("volume", did_tail=S12A, volume=70)
        setup = ["voice stop", "voice audiotest on", "voice injectonly off", "voice capture on",
                 "audio profile natural_mic", "interrupt mode stable",
                 "voice desktop off", "wake off",
                 "voice max turns 30", "voice max sec 900"]
        for c in setup:
            rr = dbg(adb, serial, c, wait=20)
            log(f"SETUP {c} -> {str(rr)[:90]}")
        s = voice_state(adb, serial)
        log(f"物理模式确认: profile={s.get('audio_profile')} half_duplex={s.get('half_duplex')} "
            f"desktop={s.get('desktop_mode')} (inject_only 未开，真实麦克风采集)")

        for sc in scenarios:
            log(f"\n===== 场景 {sc}（物理链路）=====")
            dbg(adb, serial, "voice stop", wait=15)
            time.sleep(2.0)
            est_session = min(0.6, budget.alloc_remaining("realtime"))
            if not budget.reserve("realtime", est_session, f"p953/{sc}/session"):
                log(f"[预算] 额度不足，停止")
                break
            r = dbg(adb, serial, "voice start", wait=25)
            ok_ready, st = wait_session_ready(adb, serial)
            log(f"[{sc}] voice start={isinstance(r, dict) and r.get('started')} ready={ok_ready} state={st.get('state')}")
            if not ok_ready:
                budget.commit("realtime", "qwen-audio-3.1-realtime-flash", note=f"p953/{sc}/未就绪",
                              actual_cny=0.0, reserved_cny=est_session)
                results.append({"scenario": sc, "case": "_session", "error": "not_ready", "mode": "physical"})
                continue
            seen = {_turn_key(t) for t in _extract_turns(capture_export(adb, serial))}
            prev_cum = 0.0
            seq = [-1] + list(range(len(SCENARIOS[sc])))
            for i in seq:
                case, text = OPENER if i < 0 else SCENARIOS[sc][i]
                tag = f"{sc}/开场" if i < 0 else f"{sc}/{case}"
                if budget.alloc_remaining("realtime") < RT_PER_TURN_CAP:
                    break
                est = min(RT_PER_TURN_CAP, budget.alloc_remaining("realtime"))
                if not budget.reserve("realtime", est, f"p953/{tag}"):
                    break
                # 等上一轮播完，防回声自激（半双工：播报时麦克风已暂停上传）
                tw = time.time()
                while time.time() - tw < 70:
                    s = voice_state(adb, serial)
                    if s.get("state") in ("LISTENING", "FOLLOW_UP", "IDLE", "ERROR", "LOCAL_LISTENING"):
                        break
                    time.sleep(1.5)
                if voice_state(adb, serial).get("state") in ("IDLE", "ERROR", "LOCAL_LISTENING"):
                    log(f"  !! 会话已结束，场景 {sc} 提前终止")
                    budget.abort_reserve(est)
                    results.append({"scenario": sc, "case": case, "expected": text,
                                    "error": "session_dead", "mode": "physical"})
                    break
                fname = f"{sc}_opener.wav" if i < 0 else f"{sc}_{i}_{case}.wav"
                import urllib.parse
                u = f"http://{lan_ip()}:{http.port}/" + urllib.parse.quote(fname)
                pr = xc.mina("play_url", did_tail=S12A, url=u)
                log(f"[{tag}] S12A 播放 ok={pr.get('ok')} 「{text}」")
                st, done = wait_turn_done(adb, serial, seen, timeout_s=80)
                if st != "ok" or not done:
                    log(f"  !! 无完成 turn st={st}")
                    budget.abort_reserve(est)
                    results.append({"scenario": sc, "case": case, "expected": text,
                                    "error": st, "mode": "physical"})
                    continue
                t = sorted(done, key=lambda x: x.get("started_at") or 0)[-1]
                tm = t.get("timings") or {}
                cum = t.get("cost_est_cny")
                cum = float(cum) if isinstance(cum, (int, float)) else prev_cum
                actual = max(0.0, round(cum - prev_cum, 6))
                prev_cum = cum
                usage = t.get("usage") or {}
                budget.commit("realtime", t.get("model", "qwen-audio-3.1-realtime-flash"),
                              note=f"p953/{tag}", usage=usage, actual_cny=actual,
                              reserved_cny=est, ms=tm.get("total_ms"))
                reply = t.get("assistant_text") or ""
                rec = {"scenario": sc, "case": case, "expected": text, "mode": "physical",
                       "user_text": t.get("user_text"), "reply": reply, "status": t.get("status"),
                       "first_audio_ms": tm.get("first_audio_ms"), "cost_cny": actual,
                       "turn_id": _turn_key(t)}
                if i >= 0:
                    ver, why = judge_turn(sc, case, reply)
                    rec["rule"], rec["rule_why"] = ver, why
                    log(f"  -> 转录={str(t.get('user_text'))[:40]!r} 回复={reply[:60]!r} rule={ver}({why}) cost={actual}")
                else:
                    log(f"  -> 开场回复={reply[:50]!r} cost={actual}")
                results.append(rec)
            dbg(adb, serial, "voice stop", wait=15)
            budget.commit("realtime", "qwen-audio-3.1-realtime-flash", note=f"p953/{sc}/session尾差",
                          actual_cny=0.0, reserved_cny=est_session)
    finally:
        http.stop()
        try:
            _restore_config(adb, serial, snap_cfg)
            log("恢复完成：配置按快照回置")
        except Exception as e:
            log(f"恢复异常: {e}")
        with open(os.path.join(OUT, "p953_results.json"), "w", encoding="utf-8") as f:
            json.dump(results, f, ensure_ascii=False, indent=1)
        n_ok = sum(1 for r in results if r.get("reply"))
        log(f"\n== 物理链路汇总 == turns_with_reply={n_ok}/{len(results)}")
        for r in results:
            log(f"  [{r['scenario']}/{r.get('case')}] {r.get('rule', '-')} 转录={str(r.get('user_text'))[:22]!r} "
                f"回复={str(r.get('reply'))[:40]!r} {r.get('error', '')}")
        log("预算：" + json.dumps(budget.summary(), ensure_ascii=False))


if __name__ == "__main__":
    main()
