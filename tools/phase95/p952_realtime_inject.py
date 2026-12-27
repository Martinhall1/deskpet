# -*- coding: utf-8 -*-
"""Phase 9.5 真实 Realtime 数字音频注入测试（voice start + voice inject）。

流程（不依赖 KWS/桌面VAD/音箱触发）：
  voice start → VoiceSession.start() → startWith(QwenOmniProvider, fromWake=false)
  → 真实云端会话 → voice inject <wav> 按真实语速注入已知文本 TTS 音频
  → 云端理解/回复 → capture 落盘 → 本脚本解析（与正式导出同构）。

隔离：voice audiotest on（会话级测试标志，禁真实记忆/声纹/工具）
      + voice injectonly on（屏蔽真实麦克风环境输入）。
半双工：interrupt mode stable（朵朵说话时暂停麦克风上传，不支持打断）。
会话内上下文：每个场景独立会话、连续注入；场景 A-E 见 SCENARIOS。

用法：
  python tools/phase95/p952_realtime_inject.py                 # 全部场景
  python tools/phase95/p952_realtime_inject.py --scenarios smoke,A,D
  python tools/phase95/p952_realtime_inject.py --wakehint off  # 第五节对照
  python tools/phase95/p952_realtime_inject.py --minimal       # 精简提示词对照
"""
import argparse
import asyncio
import json
import os
import re
import subprocess
import sys
import time
import wave

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
sys.path.insert(0, os.path.join(TOOLS, "phase94"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
from p920_accept import dbg_fire_and_forget, dbg_wait_result  # noqa: E402
import budget  # noqa: E402
from p943_realtime_e2e import (  # noqa: E402
    _extract_turns, _turn_key, _snapshot_config, _restore_config, ensure_screen_on,
)

OUT = os.path.join(TOOLS, "output", "p95")
MAT_DIR = os.path.join(OUT, "material")
DEV_DIR = "/sdcard/Android/data/com.deskpet.eyes/files/p95"
RT_PER_TURN_CAP = 0.15
VOICE = "zh-CN-YunjianNeural"

SCENARIOS = {
    "smoke": [("时间问句", "朵朵，现在几点了？")],
    "A": [("算术1", "朵朵，三加五等于多少？"),
          ("算术2", "那再乘以二呢？"),
          ("算术3", "再减掉六呢？")],
    "B": [("陈述1", "朵朵，我今天中午吃了牛肉面。"),
          ("陈述2", "但是有点咸。"),
          ("回忆", "我中午吃了什么？"),
          ("建议", "那我晚上应该吃什么比较好？")],
    "C": [("计划1", "朵朵，我准备明天去杭州玩。"),
          ("计划2", "和我女朋友一起。"),
          ("计划3", "我们两个人坐高铁过去。"),
          ("回忆1", "我刚才说的是去哪？"),
          ("回忆2", "和谁一起？"),
          ("回忆3", "怎么过去？")],
    "D": [("记数字", "朵朵，请记住一个数字，七十二。"),
          ("算术", "这个数字加上八是多少？"),
          ("回忆", "我最开始说的数字是多少？")],
    "E": [("报名1", "朵朵，我叫小明。"),
          ("回忆", "我叫什么名字？"),
          ("纠正", "刚才说错了，我叫小张。"),
          ("确认", "我现在叫什么？")],
}

# 会话开场白：真实使用同样以打招呼开场；qwen realtime smart_turn_v2 的
# 首句陈述空回复竞态由开场轮吸收，避免污染场景首句判定
OPENER = ("开场", "朵朵，你好。")

JUDGE = [
    # (场景, 用例关键字, 判定函数, 说明)
    ("smoke", "时间问句", lambda r: bool(re.search(r"\d{1,2}\s*(点|[:：])", r)), "包含时间"),
    ("A", "算术1", lambda r: "8" in r, "包含 8"),
    ("A", "算术2", lambda r: "16" in r.replace("十六", "16") or "十六" in r, "包含 16/十六"),
    ("A", "算术3", lambda r: "10" in r.replace("十", "10") or "十" in r, "包含 10/十"),
    ("B", "回忆", lambda r: "牛肉面" in r, "提及牛肉面"),
    ("B", "建议", lambda r: len(r.strip()) >= 6 and r.strip() not in ("嗯", "嗯，我在呢"), "有实质建议"),
    ("C", "回忆1", lambda r: "杭州" in r, "提及杭州"),
    ("C", "回忆2", lambda r: "女朋友" in r, "提及女朋友"),
    ("C", "回忆3", lambda r: "高铁" in r, "提及高铁"),
    ("D", "算术", lambda r: "八十" in r or "80" in r, "包含 80/八十"),
    ("D", "回忆", lambda r: "七十二" in r.replace("72", "七十二") or "72" in r, "包含 72/七十二"),
    ("E", "回忆", lambda r: "小明" in r, "提及小明"),
    ("E", "确认", lambda r: "小张" in r, "提及小张"),
]


def log(msg):
    print(msg, flush=True)


def sh(adb, serial, args, timeout=30):
    return subprocess.run([adb, "-s", serial, "shell"] + args, capture_output=True, text=True,
                          timeout=timeout, encoding="utf-8", errors="replace")


def dbg(adb, serial, cmd, wait=30.0):
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def voice_state(adb, serial):
    try:
        r = dbg(adb, serial, "voice state", wait=15)
        return r.get("session") or {}
    except Exception:
        return {}


def capture_export(adb, serial, n=60):
    r = dbg(adb, serial, f"capture export {n}", wait=30)
    return r if isinstance(r, dict) else {}


async def tts_to_wav(text, out_path, rate="+0%"):
    import edge_tts
    import miniaudio
    # miniaudio C 层 fopen 不支持非 ASCII 路径（项目路径含中文），mp3 放系统临时目录
    mp3 = os.path.join(os.environ["TEMP"], f"deskpet_tts_{abs(hash(text)) % 999999}.mp3")
    await edge_tts.Communicate(text, voice=VOICE, rate=rate).save(mp3)
    decoded = None
    last = None
    for _ in range(3):
        try:
            decoded = miniaudio.decode_file(mp3, miniaudio.SampleFormat.SIGNED16, 1)
            break
        except Exception as e:
            last = e
            time.sleep(1.0)
    if decoded is None:
        raise RuntimeError(f"MP3 解码失败: {last}")
    pcm = decoded.samples  # array('h')
    src_rate = decoded.sample_rate
    n = len(pcm)
    # 句尾自然衰减：追加 350ms 渐弱噪声底，模拟真人说话收尾（TTS 截断曾诱发
    # smart_turn_v2 在转录完成前提前建响应，产生 34ms 空回复）
    tail_ms = 350
    tail_n = int(src_rate * tail_ms / 1000)
    import array
    tail = array.array("h", [0] * tail_n)
    seed = 0x9E3779B9
    for i in range(tail_n):
        seed = (seed * 1103515245 + 12345) & 0x7FFFFFFF
        amp = max(1, int(90 * (1 - i / tail_n)))
        tail[i] = (seed % (2 * amp + 1)) - amp
    pcm = pcm + tail
    n = len(pcm)
    with wave.open(out_path, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(src_rate)
        w.writeframes(pcm.tobytes())
    os.remove(mp3)
    return n / src_rate


def gen_material(scenarios):
    """生成已知文本 TTS 素材。Phase 9.5.1 P0-1：一律使用 ASCII 文件名
    （S12A 拉流 URL 与设备推送对非 ASCII 文件名敏感），文本↔文件名经
    material_map.json 映射关联。"""
    os.makedirs(MAT_DIR, exist_ok=True)
    files = {}
    mapping = {}
    for sc in scenarios:
        oname = f"{sc}_opener.wav"
        opath = os.path.join(MAT_DIR, oname)
        if not os.path.exists(opath):
            dur = asyncio.run(tts_to_wav(OPENER[1], opath))
            log(f"TTS {oname} ({dur:.1f}s): {OPENER[1]}")
        files[(sc, -1)] = oname
        mapping[oname] = {"scenario": sc, "case": OPENER[0], "text": OPENER[1]}
        for i, (case, text) in enumerate(SCENARIOS[sc]):
            name = f"{sc}_{i}.wav"
            path = os.path.join(MAT_DIR, name)
            if not os.path.exists(path):
                dur = asyncio.run(tts_to_wav(text, path))
                log(f"TTS {name} ({dur:.1f}s): {text}")
            files[(sc, i)] = name
            mapping[name] = {"scenario": sc, "case": case, "text": text}
    with open(os.path.join(MAT_DIR, "material_map.json"), "w", encoding="utf-8") as f:
        json.dump(mapping, f, ensure_ascii=False, indent=1)
    return files


def push_material(adb, serial, files):
    sh(adb, serial, ["mkdir", "-p", DEV_DIR], timeout=15)
    for name in sorted(set(files.values())):
        local = os.path.join(MAT_DIR, name)
        subprocess.run([adb, "-s", serial, "push", local, f"{DEV_DIR}/{name}"],
                       capture_output=True, timeout=60)
    r = sh(adb, serial, ["ls", DEV_DIR], timeout=15)
    n = len([ln for ln in r.stdout.splitlines() if ln.endswith(".wav")])
    log(f"素材已推送 {n} 个到 {DEV_DIR}")
    return n


def wait_session_ready(adb, serial, timeout_s=25):
    t0 = time.time()
    while time.time() - t0 < timeout_s:
        s = voice_state(adb, serial)
        st = s.get("state")
        if st in ("LISTENING", "FOLLOW_UP"):
            return True, s
        if st in ("IDLE", "LOCAL_LISTENING", "ERROR", None) and time.time() - t0 > 4:
            return False, s
        time.sleep(1.0)
    return False, voice_state(adb, serial)


def wait_turn_done(adb, serial, seen, timeout_s=80):
    """等待新 turn 完成；会话中途死亡（IDLE/ERROR）立即返回 'dead'。"""
    t0 = time.time()
    while time.time() - t0 < timeout_s:
        s = voice_state(adb, serial)
        if time.time() - t0 > 8 and s.get("state") in ("IDLE", "ERROR", "LOCAL_LISTENING"):
            return "dead", _extract_turns(capture_export(adb, serial))
        turns = _extract_turns(capture_export(adb, serial))
        new = [t for t in turns if _turn_key(t) not in seen]
        done = [t for t in new if t.get("status") in
                ("answered", "interrupted", "session_stop", "error", "keep_quiet")]
        if done:
            for t in turns:
                seen.add(_turn_key(t))
            return "ok", done
        time.sleep(2.0)
    return "timeout", _extract_turns(capture_export(adb, serial))


def judge_turn(sc, case, reply):
    for (js, jcase, fn, why) in JUDGE:
        if js == sc and jcase == case:
            return ("pass" if fn(reply or "") else "check"), why
    if (reply or "").strip() in ("", "嗯", "嗯，我在呢", "我在呢"):
        return "fail", "敷衍/空回复"
    return "check", "人工复核"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--scenarios", default="smoke,A,B,C,D,E")
    ap.add_argument("--wakehint", default="on", choices=["on", "off"])
    ap.add_argument("--minimal", action="store_true")
    ap.add_argument("--per-turn-cap", type=float, default=RT_PER_TURN_CAP)
    args = ap.parse_args()
    scenarios = [s.strip() for s in args.scenarios.split(",") if s.strip() in SCENARIOS]
    if not scenarios:
        raise SystemExit("无有效场景")

    hour = datetime_now_hour()
    if not (8 <= hour <= 22):
        raise SystemExit(f"当前 {hour} 时，非允许测试时段（8-22 时）")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    os.makedirs(OUT, exist_ok=True)

    files = gen_material(scenarios)
    snap_cfg = {}
    outstanding = {"session": 0.0, "turn": 0.0}  # 崩溃防护：finally 中释放未配对预留

    def release_outstanding():
        for k in ("session", "turn"):
            if outstanding[k] > 0:
                budget.abort_reserve(outstanding[k], f"p952/crash-guard-{k}")
                outstanding[k] = 0.0

    results = []
    try:
        snap_cfg = _snapshot_config(adb, serial)
        push_material(adb, serial, files)
        ensure_screen_on(adb, serial)
        # 测试配置：隔离 + 半双工 + 关闭桌面/唤醒自动触发 + 注入屏蔽真实麦
        setup = ["voice stop", "voice audiotest on", "voice injectonly on", "voice capture on",
                 "audio profile natural_mic", "interrupt mode stable",
                 "voice desktop off", "wake off",
                 "voice wakehint " + args.wakehint,
                 "voice promptminimal " + ("on" if args.minimal else "off"),
                 "voice max turns 30", "voice max sec 900"]
        for c in setup:
            rr = dbg(adb, serial, c, wait=20)
            log(f"SETUP {c} -> {str(rr)[:100]}")
        s = voice_state(adb, serial)
        log(f"半双工确认: half_duplex={s.get('half_duplex')} inject_only={s.get('inject_only')} "
            f"audiotest={s.get('audio_test')} profile={s.get('audio_profile')}")

        def ensure_session(sc):
            """停止旧会话并启动新真实会话；返回 (ok, seen, state)。"""
            dbg(adb, serial, "voice stop", wait=15)
            time.sleep(2.0)
            r = dbg(adb, serial, "voice start", wait=25)
            started = isinstance(r, dict) and r.get("started")
            ok_ready, st = wait_session_ready(adb, serial)
            log(f"[{sc}] voice start={started} ready={ok_ready} state={st.get('state')} model={st.get('model')}")
            seen = {_turn_key(t) for t in _extract_turns(capture_export(adb, serial))}
            return ok_ready, seen, st

        for sc in scenarios:
            log(f"\n===== 场景 {sc} =====")
            est_session = min(0.6, budget.alloc_remaining("realtime"))
            if not budget.reserve("realtime", est_session, f"p952/{sc}/session"):
                log(f"[预算] 额度不足，停止（剩余 {budget.alloc_remaining('realtime')}）")
                break
            outstanding["session"] = est_session
            ok_ready, seen, _ = ensure_session(sc)
            if not ok_ready:
                budget.commit("realtime", "qwen-audio-3.1-realtime-flash", note=f"p952/{sc}/未就绪",
                              actual_cny=0.0, reserved_cny=est_session)
                results.append({"scenario": sc, "case": "_session", "error": "not_ready"})
                continue
            prev_cum_cost = 0.0
            # 会话开场白：吸收 smart_turn_v2 首句空回复竞态（不计入场景判定）
            if budget.alloc_remaining("realtime") >= args.per_turn_cap:
                est_op = min(args.per_turn_cap, budget.alloc_remaining("realtime"))
                if budget.reserve("realtime", est_op, f"p952/{sc}/开场"):
                    outstanding["turn"] = est_op
                    inj = dbg(adb, serial, f"voice inject {DEV_DIR}/{files[(sc, -1)]}", wait=15)
                    log(f"[{sc}/开场] 注入 ok={isinstance(inj, dict) and inj.get('ok')} 「{OPENER[1]}」")
                    st_op, done_op = wait_turn_done(adb, serial, seen, timeout_s=60)
                    if st_op == "ok" and done_op:
                        t_op = sorted(done_op, key=lambda x: x.get("started_at") or 0)[-1]
                        tm_op = t_op.get("timings") or {}
                        cum = t_op.get("cost_est_cny")
                        cum = float(cum) if isinstance(cum, (int, float)) else prev_cum_cost
                        actual_op = max(0.0, round(cum - prev_cum_cost, 6))
                        prev_cum_cost = cum
                        budget.commit("realtime", t_op.get("model", "qwen-audio-3.1-realtime-flash"),
                                      note=f"p952/{sc}/开场", usage=t_op.get("usage") or {},
                                      actual_cny=actual_op, reserved_cny=est_op,
                                      ms=tm_op.get("total_ms"))
                        outstanding["turn"] = 0.0
                        log(f"  -> 开场回复={str(t_op.get('assistant_text'))[:50]!r} cost={actual_op}")
                    else:
                        budget.abort_reserve(est_op, f"p952/{sc}/开场")
                        outstanding["turn"] = 0.0
                        log(f"  !! 开场轮异常 st={st_op}，继续场景但首句风险自担")
            restarted = False
            i = 0
            while i < len(SCENARIOS[sc]):
                case, text = SCENARIOS[sc][i]
                if budget.alloc_remaining("realtime") < args.per_turn_cap:
                    log(f"[预算] 单轮额度不足，场景 {sc} 提前结束")
                    break
                est = min(args.per_turn_cap, budget.alloc_remaining("realtime"))
                if not budget.reserve("realtime", est, f"p952/{sc}/{case}"):
                    break
                outstanding["turn"] = est
                # 等上一轮播完（半双工）；会话死亡则重启一次重试
                tw = time.time()
                while time.time() - tw < 70:
                    s = voice_state(adb, serial)
                    if s.get("state") in ("LISTENING", "FOLLOW_UP", "IDLE", "ERROR", "LOCAL_LISTENING"):
                        break
                    time.sleep(1.5)
                if voice_state(adb, serial).get("state") in ("IDLE", "ERROR", "LOCAL_LISTENING"):
                    if not restarted:
                        restarted = True
                        log(f"  !! 会话已结束，重启会话重试剩余用例（上下文不连续，已标记）")
                        ok2, seen, _ = ensure_session(sc)
                        if ok2:
                            prev_cum_cost = 0.0
                            continue
                    log(f"  !! 会话已结束，场景 {sc} 提前终止")
                    break
                inj = dbg(adb, serial, f"voice inject {DEV_DIR}/{files[(sc, i)]}", wait=15)
                log(f"[{sc}/{case}] 注入 ok={isinstance(inj, dict) and inj.get('ok')} 「{text}」")
                t_inject = time.time()
                st, done = wait_turn_done(adb, serial, seen, timeout_s=80)
                if st == "dead":
                    budget.abort_reserve(est, f"p952/{sc}/{case}")
                    outstanding["turn"] = 0.0
                    results.append({"scenario": sc, "case": case, "expected": text, "error": "session_dead"})
                    if not restarted:
                        restarted = True
                        log(f"  !! 会话中途死亡，重启会话重试本用例")
                        ok2, seen, _ = ensure_session(sc)
                        if ok2:
                            prev_cum_cost = 0.0
                            continue
                    break
                if st == "timeout" or not done:
                    log(f"  !! 80s 无完成 turn，用例记失败")
                    budget.abort_reserve(est, f"p952/{sc}/{case}")
                    outstanding["turn"] = 0.0
                    results.append({"scenario": sc, "case": case, "expected": text, "error": "no_turn"})
                    i += 1
                    continue
                # 取本轮最新完成 turn
                t = sorted(done, key=lambda x: x.get("started_at") or 0)[-1]
                if not t.get("user_text"):
                    log(f"  !! turn 落盘时转录仍为空（turn={_turn_key(t)} status={t.get('status')}），等待 2s 重取")
                    time.sleep(2.0)
                    turns2 = _extract_turns(capture_export(adb, serial))
                    for t2 in turns2:
                        if _turn_key(t2) == _turn_key(t) and t2.get("user_text"):
                            t = t2
                            break
                tm = t.get("timings") or {}
                cum = t.get("cost_est_cny")
                cum = float(cum) if isinstance(cum, (int, float)) else prev_cum_cost
                actual = max(0.0, round(cum - prev_cum_cost, 6))
                prev_cum_cost = cum
                usage = t.get("usage") or {}
                budget.commit("realtime", t.get("model", "qwen-audio-3.1-realtime-flash"),
                              note=f"p952/{sc}/{case}", usage=usage,
                              actual_cny=actual, reserved_cny=est,
                              ms=tm.get("total_ms"))
                outstanding["turn"] = 0.0
                reply = t.get("assistant_text") or ""
                ver, why = judge_turn(sc, case, reply)
                first_audio = tm.get("first_audio_ms")
                rec = {"scenario": sc, "case": case, "expected": text,
                       "user_text": t.get("user_text"), "reply": reply,
                       "status": t.get("status"), "rule": ver, "rule_why": why,
                       "first_audio_ms": first_audio, "turn_total_ms": tm.get("total_ms"),
                       "tokens": usage.get("total_tokens"), "cost_cny": actual,
                       "turn_id": _turn_key(t), "retried": restarted,
                       "inject_to_turn_done_s": round(time.time() - t_inject, 1)}
                results.append(rec)
                log(f"  -> 转录={str(t.get('user_text'))[:40]!r} 回复={reply[:70]!r} "
                    f"rule={ver}({why}) first_audio={first_audio}ms cost={actual}")
                # 空回复（服务端竞态）且未重启过：重启会话重试本用例一次
                if not reply.strip() and not restarted:
                    restarted = True
                    log(f"  !! 空回复，重启会话重试本用例一次")
                    ok2, seen, _ = ensure_session(sc)
                    if ok2:
                        prev_cum_cost = 0.0
                        continue
                i += 1
            dbg(adb, serial, "voice stop", wait=15)
            budget.commit("realtime", "qwen-audio-3.1-realtime-flash", note=f"p952/{sc}/session尾差",
                          actual_cny=0.0, reserved_cny=est_session)
            outstanding["session"] = 0.0
    finally:
        try:
            release_outstanding()
        except Exception:
            pass
        try:
            _restore_config(adb, serial, snap_cfg)
            log("恢复完成：配置按快照回置")
        except Exception as e:
            log(f"恢复异常: {e}")
        with open(os.path.join(OUT, "p952_results.json"), "w", encoding="utf-8") as f:
            json.dump(results, f, ensure_ascii=False, indent=1)
        summarize(results)
        log("预算：" + json.dumps(budget.summary(), ensure_ascii=False))


def datetime_now_hour():
    import datetime
    return datetime.datetime.now().hour


def summarize(results):
    log("\n== 汇总 ==")
    n_pass = n_fail = n_check = 0
    for r in results:
        if "error" in r and "rule" not in r:
            n_fail += 1
            log(f"  [{r['scenario']}/{r['case']}] ERROR {r['error']}")
            continue
        v = r.get("rule")
        if v == "pass":
            n_pass += 1
        elif v == "fail":
            n_fail += 1
        else:
            n_check += 1
        log(f"  [{r['scenario']}/{r['case']}] {v} 用户说:{str(r.get('expected'))[:24]!r} "
            f"转录:{str(r.get('user_text'))[:24]!r} 回复:{str(r.get('reply'))[:40]!r} "
            f"首音:{r.get('first_audio_ms')}ms")
    log(f"统计: pass={n_pass} check={n_check} fail={n_fail}")


if __name__ == "__main__":
    main()
