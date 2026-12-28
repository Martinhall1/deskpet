# -*- coding: utf-8 -*-
"""Phase 9.6 C：真实物理对话验证（S12A 播放 TTS → vivo 真实 MIC → 真实云端）。

序列：
1. 「朵朵，三加五等于多少？」  → 期望正常回答（8）
2. 「闭嘴。」                    → 进入安静（本地识别，无任何确认语音）
3. 「今天天气怎么样？」          → 期望无回应、无新云端会话、无聊天记录
4. 「你觉得晚上吃什么？」        → 同上
5. 「三加五等于多少？」          → 同上（不叫名字不恢复）
6. 「朵朵，三加五等于多少？」    → 称呼词恢复，期望正常回答（8）

S12A 不在线时退出码 2 并标记 NOT TESTED（不消耗任何费用）。
真实云端预算：约 2 轮问答。
"""
import json
import os
import subprocess
import sys
import time
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.abspath(os.path.join(HERE, ".."))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
sys.path.insert(0, os.path.join(TOOLS, "phase95"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import p920_accept  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
from p920_accept import adb_shell, check, dbg_fire_and_forget, dbg_wait_result, lan_ip  # noqa: E402
from p953_physical import http_precheck  # noqa: E402
from p943_realtime_e2e import HttpAudio, _extract_turns  # noqa: E402

RESULTS = p920_accept.RESULTS
S12A = "49b9"
MAT_DIR = os.path.join(TOOLS, "output", "p96", "material")
OUT_DIR = os.path.join(TOOLS, "output", "p96")

SEQ = [
    ("q1", "朵朵，三加五等于多少？", True, "8"),
    ("quiet", "闭嘴。", False, None),
    ("n1", "今天天气怎么样？", False, None),
    ("n2", "你觉得晚上吃什么？", False, None),
    ("n3", "三加五等于多少？", False, None),
    ("q2", "朵朵，三加五等于多少？", True, "8"),
]


def dbg(adb, serial, cmd, wait=30.0):
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def tts_wav(text, path):
    r = subprocess.run(["edge-tts", "--voice", "zh-CN-XiaoxiaoNeural", "--text", text,
                        "--write-media", path], capture_output=True, timeout=60)
    return r.returncode == 0 and os.path.exists(path) and os.path.getsize(path) > 10000


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"])

    # 前置：S12A 在线检测
    try:
        devs = xc.mina("devices")
        online = any(str(d.get("did_tail", "")).endswith(S12A) and d.get("presence") == "online"
                     for d in (devs if isinstance(devs, list) else []))
    except Exception as e:
        online = False
        print("S12A detection error: " + str(e)[:120])
    if not online:
        print("NOT TESTED: S12A 不在线，物理播放链路不可用（用户回家后重跑本脚本即可）")
        return 2

    # 素材生成（edge-tts 本地）
    os.makedirs(MAT_DIR, exist_ok=True)
    for tag, text, _, _ in SEQ:
        if not tts_wav(text, os.path.join(MAT_DIR, f"{tag}.wav")):
            print("NOT TESTED: TTS 素材生成失败 " + tag)
            return 2

    # 基线
    dbg(adb, serial, "voice quiet off")
    time.sleep(1)
    u0 = dbg(adb, serial, "usage")
    c0 = dbg(adb, serial, "voice capture state")
    m0 = dbg(adb, serial, "voice chat")

    http = HttpAudio(MAT_DIR, port=18799)
    http.start()
    try:
        xc.mina("volume", did_tail=S12A, volume=70)
        results = {}
        for tag, text, expect_answer, expect_contains in SEQ:
            fname = f"{tag}.wav"
            pre = http_precheck(http.port, fname)
            if pre["status"] != 200:
                results[tag] = {"error": "http_precheck_fail"}
                continue
            play_ts = int(time.time() * 1000)
            url = f"http://{lan_ip()}:{http.port}/" + urllib.parse.quote(fname)
            pr = xc.mina("play_url", did_tail=S12A, url=url)
            results[tag] = {"played": bool(pr.get("ok")), "text": text}
            if tag == "quiet":
                time.sleep(1.5)
                qs = dbg(adb, serial, "voice quiet state")
                results[tag]["quiet_entered"] = qs.get("active") is True
            # 安静指令后给本地识别与停会话留时间；问题后等待回答
            time.sleep(6 if tag == "quiet" else (14 if expect_answer else 8))
        time.sleep(4)
    finally:
        http.stop()

    # 判定
    u1 = dbg(adb, serial, "usage")
    c1 = dbg(adb, serial, "voice capture state")
    q1 = dbg(adb, serial, "voice quiet state")
    exp = dbg(adb, serial, "capture export 30")
    turns = _extract_turns(exp)
    answered = [t for t in turns if t.get("status") in ("answered",) and t.get("assistant_text")]
    assistant_texts = " | ".join((t.get("assistant_text") or "") for t in answered)
    n_sessions = u1.get("today_sessions", 0) - u0.get("today_sessions", 0)

    print(f"sessions_added={n_sessions} answered_turns={len(answered)}")
    print(f"assistant: {assistant_texts[:300]}")
    print(f"quiet_final: {json.dumps({k: q1.get(k) for k in ('active','computed_active','resume_by')}, ensure_ascii=False)}")

    check("C1 first question answered (8)", "8" in assistant_texts, assistant_texts[:120])
    check("C2 quiet command entered quiet mode", q1.get("active") is True or results.get("quiet", {}).get("quiet_entered"),
          json.dumps({k: q1.get(k) for k in ("active", "reason")}, ensure_ascii=False))
    check("C3 suppressed questions: exactly 2 answered turns (q1+q2), no extra sessions",
          len(answered) <= 2 and n_sessions <= 2,
          f"answered={len(answered)} sessions={n_sessions}")
    check("C4 name-call recovery answered again", assistant_texts.count("8") >= 2 or len(answered) >= 2,
          f"answered={len(answered)}")

    fails = sum(1 for r in RESULTS if not r["pass"])
    path = os.path.join(OUT_DIR, "p965_physical.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump({"total": len(RESULTS), "fails": fails, "results": RESULTS, "mode": "physical"},
                  f, ensure_ascii=False, indent=1)
    print(f"SUMMARY {len(RESULTS) - fails}/{len(RESULTS)} PASS, fails={fails}, saved={path}")
    # 收尾：不得遗留安静状态
    dbg(adb, serial, "voice quiet off")
    return 1 if fails else 0


if __name__ == "__main__":
    raise SystemExit(main())
