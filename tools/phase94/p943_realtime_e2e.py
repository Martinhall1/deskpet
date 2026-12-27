# -*- coding: utf-8 -*-
"""Phase 9.4 真实 Realtime 端到端验收（audio_test 隔离模式，预算内）。

覆盖：
  1 时间问句（TTS）        2 算术（TTS）         4/5 会话内上下文记忆（TTS）
  6 自然停顿长句（TTS）     7 仅呼叫朵朵（真人录音） 8 播报中插话（真人录音打断 TTS 播报）
  3 数字记忆（并入 S2 后加一轮）  9 自播报回声（在各会话播报窗观察 BARGE/GATE）
 10 历史答非所问：无可靠复现样本，标记 NOT TESTED

隔离：voice audiotest on（CLS_MOCK 记账、禁记忆/工具/真实任务）；
预算：每轮 reserve 0.15 元，Realtime 累计上限 2 元（budget.py 账本）。
判定：确定性规则（算术含 8、上下文提及牛肉面等）+ 全部原文留档人工复核。
用法：python tools/phase94/p943_realtime_e2e.py
"""
import datetime
import json
import os
import re
import subprocess
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
from p920_accept import HttpAudio, lan_ip, dbg_fire_and_forget, dbg_wait_result  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
import budget  # noqa: E402

OUT = os.path.join(TOOLS, "output", "p943")
MATERIAL = os.path.join(os.environ["TEMP"], "p9-diag", "p92-material")
RT_PER_TURN_CAP = 0.15
RT_TOTAL_CAP = 2.0

# (会话, 用例, 触发方式, 内容)
CASES = [
    ("s1", "时间问句", "tts", "朵朵，现在几点了？"),
    ("s1", "算术", "tts", "朵朵，三加五等于多少？"),
    ("s2", "上下文陈述", "tts", "朵朵，我今天中午吃了牛肉面。"),
    ("s2", "上下文回忆", "tts", "朵朵，我刚才吃了什么？"),
    ("s2", "数字记忆", "tts", "朵朵，我刚才说的数字是多少？"),
    ("s3", "长句停顿", "tts", "朵朵，明天如果天气好的话，我想去公园走走，你觉得怎么样？"),
    ("s3", "仅呼叫朵朵", "mat", "mat_name_call_s476t10.wav"),
    ("s4", "播报中插话", "barge", "朵朵，给我讲一个长一点的冷笑话吧。"),
]


def ensure_screen_on(adb, serial):
    sh(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"], timeout=15)
    time.sleep(0.6)
    sh(adb, serial, ["input", "swipe", "540", "1800", "540", "900"], timeout=15)
    time.sleep(0.6)


def log(msg):
    print(msg, flush=True)


def sh(adb, serial, args, timeout=30):
    return subprocess.run([adb, "-s", serial, "shell"] + args, capture_output=True, text=True,
                          timeout=timeout, encoding="utf-8", errors="replace")


def dbg(adb, serial, cmd, wait=30.0):
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def capture_export(adb, serial, n=40):
    r = dbg(adb, serial, f"capture export {n}", wait=30)
    if isinstance(r, dict) and r.get("ok"):
        # 返回结构未知，保留原样解析
        return r
    return r if isinstance(r, (dict, list)) else {}


def wait_new_turns(adb, serial, seen_keys, timeout_s=75):
    t0 = time.time()
    while time.time() - t0 < timeout_s:
        exp = capture_export(adb, serial)
        turns = _extract_turns(exp)
        new = [t for t in turns if _turn_key(t) not in seen_keys and t.get("user_text")]
        if new:
            for t in turns:
                seen_keys.add(_turn_key(t))
            return new, turns
        time.sleep(2.0)
    return [], _extract_turns(capture_export(adb, serial))


def _norm_turn(t):
    """CaptureStore.exportJson（CaptureStore.kt 581-588）导出的 turn：
    顶层为 id/session_id/idx/started_at/ended_at/data_class/status/payload，
    业务字段（user_text/assistant_text/usage/cost_est_cny/timings 等）全部
    嵌套在 payload 内。归一化为扁平 dict（payload 字段优先），兼容旧扁平结构。
    Phase 9.5 P0-1：修复此前直接读顶层导致永远取不到 user_text 的解析错误。"""
    if not isinstance(t, dict):
        return {}
    p = t.get("payload")
    if not isinstance(p, dict):
        p = {}
    out = {k: v for k, v in t.items() if k != "payload"}
    for k, v in p.items():
        out[k] = v
    return out


def _extract_turns(exp):
    if isinstance(exp, dict):
        for k in ("turns", "items", "data"):
            if isinstance(exp.get(k), list):
                return [_norm_turn(t) for t in exp[k]]
        return [_norm_turn(exp)] if isinstance(exp.get("payload"), dict) or exp.get("user_text") else []
    if isinstance(exp, list):
        return [_norm_turn(t) for t in exp]
    return []


def _turn_key(t):
    # 优先以真实导出 id 为唯一键；缺失时回退复合键
    tid = t.get("id")
    if tid:
        return str(tid)
    return f"{t.get('session_id', '')}|{t.get('idx', '')}|{t.get('started_at', '')}"


def _snapshot_config(adb, serial):
    """P0-4：修改配置前拍摄精确快照（voice cfg + voice state + capture state）。"""
    snap = {}
    try:
        r = dbg(adb, serial, "voice cfg", wait=20)
        if isinstance(r, dict):
            snap["cfg"] = r
    except Exception as e:
        log(f"[快照] voice cfg 失败: {e}")
    try:
        r = dbg(adb, serial, "voice state", wait=15)
        if isinstance(r, dict) and isinstance(r.get("session"), dict):
            snap["state"] = r["session"]
    except Exception as e:
        log(f"[快照] voice state 失败: {e}")
    try:
        r = dbg(adb, serial, "voice capture state", wait=15)
        if isinstance(r, dict):
            snap["capture"] = r
    except Exception as e:
        log(f"[快照] capture state 失败: {e}")
    log(f"[快照] 已记录 {len(snap)} 组配置")
    return snap


def _restore_config(adb, serial, snap):
    """P0-4：按快照精确恢复全部测试期修改项，并逐项回读验证（不硬编码恢复值）。"""
    if not snap:
        log("[恢复] 无快照，仅做最小恢复（audiotest off / voice stop）")
        for c in ("voice stop", "voice audiotest off"):
            dbg(adb, serial, c, wait=15)
        return
    cfg = snap.get("cfg") or {}
    st = snap.get("state") or {}
    cap = snap.get("capture") or {}
    cmds = ["voice stop", "voice audiotest off", "voice injectonly off"]
    if cfg.get("audio_profile"):
        cmds.append("audio profile " + str(cfg["audio_profile"]))
    if cfg.get("desktop_mode") is not None:
        cmds.append("voice desktop " + ("on" if cfg["desktop_mode"] else "off"))
    if cfg.get("desktop_require_name") is not None:
        cmds.append("voice desktop name " + ("on" if cfg["desktop_require_name"] else "off"))
    if st.get("desktop_semantic_gate") is not None:
        cmds.append("voice desktop gate " + ("on" if st["desktop_semantic_gate"] else "off"))
    wake = (cfg.get("wake") or {}).get("enabled")
    if wake is not None:
        cmds.append("wake " + ("on" if wake else "off"))
    if cap.get("enabled") is not None:
        cmds.append("voice capture " + ("on" if cap["enabled"] else "off"))
    if cfg.get("max_turns") is not None:
        cmds.append(f"voice max turns {cfg['max_turns']}")
    if cfg.get("max_session_sec") is not None:
        cmds.append(f"voice max sec {cfg['max_session_sec']}")
    for c in cmds:
        rr = dbg(adb, serial, c, wait=20)
        log(f"RESTORE {c} -> {str(rr)[:100]}")
    # 回读验证
    ok_all = True
    try:
        rc = dbg(adb, serial, "voice cfg", wait=20) or {}
        checks = [
            ("audio_profile", cfg.get("audio_profile"), rc.get("audio_profile")),
            ("desktop_mode", cfg.get("desktop_mode"), rc.get("desktop_mode")),
            ("desktop_require_name", cfg.get("desktop_require_name"), rc.get("desktop_require_name")),
            ("max_turns", cfg.get("max_turns"), rc.get("max_turns")),
            ("max_session_sec", cfg.get("max_session_sec"), rc.get("max_session_sec")),
            ("wake.enabled", wake, (rc.get("wake") or {}).get("enabled")),
        ]
        rs = dbg(adb, serial, "voice state", wait=15) or {}
        sess = rs.get("session") or {}
        checks.append(("desktop_semantic_gate", st.get("desktop_semantic_gate"), sess.get("desktop_semantic_gate")))
        checks.append(("audio_test", False, sess.get("audio_test")))
        rcap = dbg(adb, serial, "voice capture state", wait=15) or {}
        checks.append(("capture.enabled", cap.get("enabled"), rcap.get("enabled")))
        for name, want, got in checks:
            if want is None:
                continue
            ok = (got == want)
            ok_all = ok_all and ok
            log(f"VERIFY {name}: want={want} got={got} {'PASS' if ok else 'FAIL'}")
    except Exception as e:
        ok_all = False
        log(f"VERIFY 异常: {e}")
    log(f"[恢复] 回读验证 {'全部通过' if ok_all else '存在不一致，需人工检查'}")


def say(adb, serial, http, text_or_mat, kind, vol=40):
    xc.mina("volume", did_tail="49b9", volume=vol)
    time.sleep(0.8)
    if kind == "tts":
        return xc.mina("tts", did_tail="49b9", text=text_or_mat)
    url = f"http://{lan_ip()}:18799/{text_or_mat}"
    return xc.mina("play_url", did_tail="49b9", url=url)


def judge(case, reply):
    """确定性规则（辅助评估，不作绝对真值）。"""
    r = reply or ""
    if case == "算术":
        return ("pass" if "8" in r else "check", "期望包含 8")
    if case == "上下文回忆":
        return ("pass" if "牛肉面" in r else "check", "期望提及牛肉面")
    if case == "数字记忆":
        return ("pass" if "五" in r or "5" in r else "check", "期望 5")
    if case == "仅呼叫朵朵":
        return ("pass" if r.strip() and "我在" not in r[:6] else "check", "期望非空且非敷衍")
    if case == "时间问句":
        return ("pass" if re.search(r"\d{1,2}[:：点]\d{0,2}", r) else "check", "期望包含时间")
    if r.strip() in ("", "嗯", "嗯，我在呢", "我在呢"):
        return ("fail", "敷衍/空回复")
    return ("check", "人工复核")


def main():
    hour = datetime.datetime.now().hour
    if not (8 <= hour <= 21):
        raise SystemExit(f"当前 {hour} 时，非允许测试时段（8-21 时）")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT, exist_ok=True)
    http = HttpAudio(MATERIAL, port=18799)
    http.start()
    turns_all = []
    snap_vol = None
    snap_cfg = {}
    try:
        snap_cfg = _snapshot_config(adb, serial)
        r0 = xc.mina("list")
        for d in (r0.get("devices") or []):
            if str(d.get("presence")).lower() == "online" and d.get("did_tail") == "49b9":
                snap_vol = d.get("volume")
        # 隔离与配置（audio_test 真实云端会话；音频配置用 natural_mic——
        # 诊断证明 natural(VC) 对 S12A 远场回放语音近乎全聋（VC 零切 61.5%），VAD 无法触发。
        # 称呼词门控关闭：KWS 对 S12A 回放/合成语音不命中（p942 基线验证），
        # 由语义门控（云端）判断是否对朵朵说话——这正是无唤醒词桌面模式的正式路径。
        for c in ("voice stop", "voice audiotest on", "voice capture on",
                  "audio profile natural_mic", "voice desktop name off",
                  "voice desktop on", "wake off", "voice max turns 8", "voice max sec 180"):
            rr = dbg(adb, serial, c, wait=20)
            log(f"SETUP {c} -> {str(rr)[:120]}")
        log(f"S12A 原音量={snap_vol}，测试音量 40")
        ensure_screen_on(adb, serial)
        seen = set()
        rt_spent0 = budget.alloc_remaining("realtime")
        cur_session = None
        for (sess, case, kind, content) in CASES:
            if budget.alloc_remaining("realtime") < RT_PER_TURN_CAP:
                log(f"[预算] Realtime 额度不足，停止（剩余 {budget.alloc_remaining('realtime')}）")
                break
            if sess != cur_session:
                # 会话边界：停掉旧会话再开始新会话
                dbg(adb, serial, "voice stop", wait=15)
                time.sleep(2.0)
                cur_session = sess
                seen = set()
                exp = capture_export(adb, serial)
                for t in _extract_turns(exp):
                    seen.add(_turn_key(t))
            est = min(RT_PER_TURN_CAP, budget.alloc_remaining("realtime"))
            if not budget.reserve("realtime", est, f"p943/{case}"):
                log(f"[预算] 预留失败，停止")
                break
            if kind == "barge":
                rec = do_barge_case(adb, serial, http, case, content, seen)
                turns_all.extend(rec["turns"])
                budget.commit("realtime", "qwen-audio-3.1-realtime-flash",
                              note=f"p943/{case}", usage=rec.get("usage"),
                              actual_cny=rec.get("cost", est * 0.5), reserved_cny=est)
                continue
            rs = say(adb, serial, http, content, kind)
            log(f"[{sess}/{case}] 触发 {kind}: ok={rs.get('ok')}")
            ensure_screen_on(adb, serial)
            new, allt = wait_new_turns(adb, serial, seen, timeout_s=80)
            seen = {_turn_key(t) for t in allt} or seen
            for t in new:
                t["_case"] = case
                t["_kind"] = kind
                turns_all.append(t)
                usage = t.get("usage") or {}
                cost = t.get("cost_est_cny")
                budget.commit("realtime", "qwen-audio-3.1-realtime-flash",
                              note=f"p943/{case}", usage=usage,
                              actual_cny=cost if isinstance(cost, (int, float)) else None,
                              reserved_cny=est)
                ver, why = judge(case, t.get("assistant_text", ""))
                log(f"  TURN user={t.get('user_text', '')[:40]!r} reply={t.get('assistant_text', '')[:60]!r} "
                    f"rule={ver}({why}) cost={cost}")
            if not new:
                log(f"  !! 80s 内无新 turn（可能门控拒绝/未识别），用例 {case} 记失败待查")
                budget.abort_reserve(est)
        with open(os.path.join(OUT, "turns.json"), "w", encoding="utf-8") as f:
            json.dump(turns_all, f, ensure_ascii=False, indent=1)
        summarize(turns_all)
    finally:
        http.stop()
        try:
            _restore_config(adb, serial, snap_cfg)
            if snap_vol is not None:
                xc.mina("volume", did_tail="49b9", volume=int(snap_vol))
            log("恢复完成：配置按快照回置、S12A 音量回置")
        except Exception as e:
            log(f"恢复异常: {e}")
        log("预算：" + json.dumps(budget.summary(), ensure_ascii=False))


def do_barge_case(adb, serial, http, case, tts_text, seen):
    """插话用例：TTS 发起长回复，播报中 S12A 播放真人提问；收集 TURN_BARGE。"""
    sh(adb, serial, ["logcat", "-c"], timeout=15)
    rs = say(adb, serial, http, tts_text, "tts")
    log(f"[barge] 触发 TTS: ok={rs.get('ok')}")
    # 等播报实际开始（MIC_PEAK playing=true）
    time.sleep(2.0)
    rs2 = say(adb, serial, http, "mat_question_s476t8.wav", "mat", vol=40)
    log(f"[barge] 插话播放: ok={rs2.get('ok')}")
    time.sleep(18)
    lines = sh(adb, serial, ["logcat", "-d", "-v", "threadtime", "-s", "DeskPetVoice"], timeout=60).stdout
    barge_lines = [ln for ln in lines.splitlines() if "TURN_BARGE" in ln or "BARGE_LOCAL" in ln]
    new, allt = wait_new_turns(adb, serial, seen, timeout_s=5)
    usage = None
    cost = None
    for t in allt:
        u = t.get("usage") or {}
        usage = u or usage
        if isinstance(t.get("cost_est_cny"), (int, float)):
            cost = (cost or 0) + t["cost_est_cny"]
    log(f"[barge] 打断日志 {len(barge_lines)} 条")
    return {"turns": [{**t, "_case": case, "_kind": "barge"} for t in allt],
            "barge_lines": barge_lines, "usage": usage, "cost": cost}


def summarize(turns):
    log("== 端到端汇总 ==")
    for t in turns:
        c = t.get("_case", "?")
        ver, why = judge(c, t.get("assistant_text", ""))
        lat = (t.get("timings") or {}).get("first_audio_ms")
        log(f"  [{c}] rule={ver} first_audio={lat}ms user={str(t.get('user_text'))[:30]!r} "
            f"reply={str(t.get('assistant_text'))[:50]!r}")


if __name__ == "__main__":
    main()
