"""Phase 9.9：严格唤醒、连续交流、自然关闭与安静模式的零云端验收。"""
import argparse
from array import array
import json
from pathlib import Path
import subprocess
import sys
import time
import wave

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
TOOLS = ROOT / "tools"
sys.path.insert(0, str(TOOLS))
sys.path.insert(0, str(TOOLS / "phase92"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

OUT = TOOLS / "output" / "p99"
MAT = OUT / "material"
DEV_DIR = "/sdcard/Android/data/com.deskpet.eyes/files/p99"
RESULTS = []
POSITIVE = {
    "nihao_normal": ("你好朵朵", 0, "你好朵朵"),
    "nihao_slow": ("你好朵朵", -2, "你好朵朵"),
    "nihao_fast": ("你好朵朵", 2, "你好朵朵"),
    "nihao_pause": ("你好，朵朵", 0, "你好朵朵"),
    "nihao_question": ("你好朵朵，今天天气怎么样", 0, "你好朵朵"),
    "duoduo_normal": ("朵朵你好", 0, "朵朵你好"),
    "duoduo_slow": ("朵朵你好", -2, "朵朵你好"),
    "duoduo_fast": ("朵朵你好", 2, "朵朵你好"),
    "duoduo_question": ("朵朵你好，现在几点了", 0, "朵朵你好"),
}
NEGATIVE = {
    "single_duoduo": ("朵朵", 0),
    "xiaoduo": ("小朵", 0),
    "hello_duoduo": ("Hello朵朵", 0),
    "halou_duoduo": ("哈喽朵朵", 0),
    "hi_duoduo": ("嗨朵朵", 0),
    "hey_duoduo": ("嘿朵朵", 0),
    "wei_duoduo": ("喂朵朵", 0),
    "nihao_ya_duoduo": ("你好呀朵朵", 0),
    "xiao_duoduoduo": ("小朵朵", 0),
    "ordinary_chat": ("我们明天早上一起去吃早餐吧", 0),
}
CLOSE = {"close_bi": ("闭嘴", 0), "close_bie": ("别说了", 0)}
NEWS = [
    "_新闻联播_20250322_19_00_000.wav",
    "_新闻联播_20250322_19_00_004.wav",
    "_新闻联播_20250322_19_00_008.wav",
    "假如我生活在前苏联_我能玩什么电子游戏__哔哩哔_000.wav",
    "花三个月调研了200位up主的收入_他们明年还会_004.wav",
]


def check(name, ok, detail=""):
    row = {"name": name, "pass": bool(ok), "detail": str(detail)}
    RESULTS.append(row)
    print(("PASS " if ok else "FAIL ") + name + (" | " + str(detail) if detail else ""))
    return ok


def dbg(adb, serial, cmd, wait=20):
    return p5.debug_cmd(adb, serial, cmd, wait)


def state(adb, serial):
    return dbg(adb, serial, "voice state", 12).get("session", {})


def wait_state(adb, serial, predicate, timeout=30, interval=0.25):
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        last = state(adb, serial)
        if predicate(last):
            return last
        time.sleep(interval)
    return last


def ensure_16k(path):
    with wave.open(str(path), "rb") as src:
        rate = src.getframerate()
        channels = src.getnchannels()
        width = src.getsampwidth()
        frames = src.readframes(src.getnframes())
    if rate == 16000 and channels == 1 and width == 2:
        return path
    if channels != 1 or width != 2:
        raise ValueError(f"不支持的测试音频格式: {path} channels={channels} width={width}")
    samples = array("h")
    samples.frombytes(frames)
    count = max(1, int(len(samples) * 16000 / rate))
    converted = array("h", [0]) * count
    for i in range(count):
        pos = i * rate / 16000
        left = int(pos)
        right = min(left + 1, len(samples) - 1)
        fraction = pos - left
        converted[i] = int(samples[left] * (1 - fraction) + samples[right] * fraction)
    tmp = path.with_suffix(".16k.wav")
    with wave.open(str(tmp), "wb") as dst:
        dst.setnchannels(1)
        dst.setsampwidth(2)
        dst.setframerate(16000)
        dst.writeframes(converted.tobytes())
    tmp.replace(path)
    return path


def synth(name, text, rate):
    MAT.mkdir(parents=True, exist_ok=True)
    out = MAT / f"{name}.wav"
    if out.exists() and out.stat().st_size > 1000:
        return ensure_16k(out)
    txt = MAT / f"{name}.txt"
    txt.write_text(text, encoding="utf-8-sig")
    subprocess.run([
        "powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File",
        str(TOOLS / "phase412_huihui_tts.ps1"), "-TextFile", str(txt),
        "-OutFile", str(out), "-Rate", str(rate),
    ], check=True, capture_output=True, timeout=45)
    # 统一为 16k，离线 KWS 与 Mock 回复播放使用同一份材料。
    return ensure_16k(out)


def push(adb, serial, src, name):
    dst = f"{DEV_DIR}/{name}"
    r = subprocess.run([adb, "-s", serial, "push", str(src), dst], capture_output=True, timeout=120)
    if r.returncode != 0:
        raise RuntimeError(f"adb push failed: {name}: {r.stderr.decode('utf-8', 'ignore')[-200:]}")
    return dst


def config_suite(adb, serial):
    p5.ensure_app(adb, serial)
    dbg(adb, serial, "voice quiet off")
    cfg = dbg(adb, serial, "voice cfg", 30)
    words = dbg(adb, serial, "wake words", 15)
    st = wait_state(adb, serial, lambda x: x.get("wake_listening") is True and
                    x.get("desktop_listening") is False, 15)
    expected = {"你好朵朵", "朵朵你好"}
    check("C1 正式唤醒词仅两个", set(words.get("keywords", [])) == expected and words.get("count") == 2,
          words.get("keywords"))
    check("C2 严格本地KWS待机", cfg.get("wake", {}).get("enabled") is True and
          st.get("wake_listening") is True and st.get("desktop_listening") is False,
          f"wake={st.get('wake_listening')} desktop={st.get('desktop_listening')}")
    check("C3 旧免唤醒与语义门控关闭", cfg.get("desktop_mode") is False and
          cfg.get("desktop_semantic_gate") is False, f"desktop={cfg.get('desktop_mode')}")
    check("C4 连续交流窗口15秒", cfg.get("follow_up") == 15 and st.get("follow_up_sec") == 15,
          cfg.get("follow_up"))
    check("C5 非必要主动语音关闭、思考表情保留", cfg.get("proactive_voice") is False and
          cfg.get("proactive_expression") is True and cfg.get("proactive_enabled") is True,
          f"voice={cfg.get('proactive_voice')} expression={cfg.get('proactive_expression')}")
    check("C6 stable + natural_mic 保持", st.get("interrupt_mode") == "stable" and
          st.get("audio_profile") == "natural_mic", f"{st.get('audio_profile')}/{st.get('interrupt_mode')}")


def kws_suite(adb, serial):
    dbg(adb, serial, "voice quiet off")
    subprocess.run([adb, "-s", serial, "shell", "mkdir", "-p", DEV_DIR], check=True, capture_output=True, timeout=15)
    hits = 0
    for name, (text, rate, expected) in POSITIVE.items():
        dev = push(adb, serial, synth(name, text, rate), f"{name}.wav")
        r = dbg(adb, serial, f"wake kws {dev}", 90)
        kw = r.get("keyword", "")
        hits += 1 if kw else 0
        check(f"W+ {name} ({text})", kw == expected, f"hit={kw!r}")
    check("W+ 两个正式词及语速/停顿/携带问题召回", hits == len(POSITIVE), f"{hits}/{len(POSITIVE)}")
    false_hits = []
    for name, (text, rate) in NEGATIVE.items():
        dev = push(adb, serial, synth(name, text, rate), f"{name}.wav")
        r = dbg(adb, serial, f"wake kws {dev}", 90)
        kw = r.get("keyword", "")
        if kw:
            false_hits.append(name)
        check(f"W- {name} 不误唤醒 ({text})", not kw, f"hit={kw!r}")
    for i, name in enumerate(NEWS):
        src = TOOLS / "output" / "p942" / "clips" / name
        if not src.exists():
            check(f"W- 历史影视/新闻素材存在 {name}", False, str(src))
            continue
        dev = push(adb, serial, src, f"news_{i}.wav")
        r = dbg(adb, serial, f"wake kws {dev}", 90)
        kw = r.get("keyword", "")
        if kw:
            false_hits.append(name)
        check(f"W- 历史影视/新闻 {i} 不误唤醒", not kw, f"{name} hit={kw!r}")
    check("W- 旧词/聊天/影视新闻误唤醒率", not false_hits,
          f"0/{len(NEGATIVE) + len(NEWS)}" if not false_hits else str(false_hits))
    for name, (text, rate) in CLOSE.items():
        dev = push(adb, serial, synth(name, text, rate), f"{name}.wav")
        r = dbg(adb, serial, f"playback close detect {dev}", 90)
        check(f"P0 本地播放关闭词可检测 {text}", bool(r.get("keyword")), r.get("keyword", ""))


def session_suite(adb, serial):
    dbg(adb, serial, "voice quiet off")
    dbg(adb, serial, "voice stop")
    dbg(adb, serial, "voice followup 15")
    r = dbg(adb, serial, "voice mock", 20)
    check("S1 Mock会话启动", r.get("started") is True, r)
    active_seen = False
    deadline = time.time() + 35
    st = {}
    while time.time() < deadline:
        st = state(adb, serial)
        active_seen = active_seen or (st.get("playing") is True and st.get("playback_close_active") is True)
        if st.get("state") == "FOLLOW_UP" and st.get("turns", 0) >= 2:
            break
        time.sleep(0.25)
    check("S2 无需重复唤醒完成多轮交流", st.get("turns", 0) >= 2, f"turns={st.get('turns')}")
    check("S3 stable关闭KWS仅在实际播放期启用", active_seen, f"active={active_seen}")
    st = wait_state(adb, serial, lambda x: not x.get("state", "").startswith(("CONNECT", "LISTEN", "THINK", "SPEAK", "FOLLOW")), 25)
    check("S4 15秒窗口超时恢复严格待机", st.get("state") in ("IDLE", "LOCAL_LISTENING") and
          st.get("wake_listening") is True and st.get("desktop_listening") is False,
          f"state={st.get('state')} wake={st.get('wake_listening')}")

    dbg(adb, serial, "voice mock", 20)
    wait_state(adb, serial, lambda x: x.get("playing") is True, 12)
    r = dbg(adb, serial, "voice usercmd 让我想想", 15)
    check("S5 PAUSE暂停当前回答不结束会话", r.get("cmd") == "pause" and not r.get("quiet"), r)
    r = dbg(adb, serial, "voice usercmd 好了谢谢", 15)
    st = wait_state(adb, serial, lambda x: x.get("state") in ("IDLE", "LOCAL_LISTENING"), 8)
    check("S6 END自然结束恢复待机", r.get("cmd") == "end" and st.get("state") in ("IDLE", "LOCAL_LISTENING"),
          f"cmd={r.get('cmd')} state={st.get('state')}")

    dbg(adb, serial, "voice mock", 20)
    wait_state(adb, serial, lambda x: x.get("state") in ("LISTENING", "SPEAKING", "FOLLOW_UP"), 10)
    r = dbg(adb, serial, "voice usercmd 你先闭嘴吧", 15)
    st = wait_state(adb, serial, lambda x: x.get("quiet_mode") is True and x.get("quiet_listening") is True, 12)
    check("S7 QUIET进入持续安静且无语音确认", r.get("cmd") == "quiet" and st.get("quiet_mode") is True and
          st.get("quiet_listening") is True, f"state={st.get('state')} quiet={st.get('quiet_mode')}")


def review_suite(adb, serial):
    """Phase 9.9 Review：只验证播放期KWS门控与连续窗口实际起点。"""
    dbg(adb, serial, "voice quiet off")
    dbg(adb, serial, "voice stop")
    dbg(adb, serial, "voice followup 15")
    reply = synth(
        "review_followup",
        "这是一段用于检查连续交流窗口起点的本地测试回复，需要等实际声音全部播放完成以后，十五秒计时才能开始。",
        0,
    )
    push(adb, serial, reply, reply.name)
    r = dbg(adb, serial, f"voice diag natural_mic 35000 file p99/{reply.name}", 20)
    st = wait_state(adb, serial, lambda x: x.get("playing") is True and
                    x.get("playback_close_fed_ms", 0) >= 500, 12)
    check("R1 实际播放期关闭KWS启用", r.get("ok") is True and
          st.get("playback_close_ready") is True and st.get("playback_close_active") is True,
          f"playing={st.get('playing')} active={st.get('playback_close_active')} fed={st.get('playback_close_fed_ms')}")
    st = wait_state(adb, serial, lambda x: x.get("state") == "FOLLOW_UP" and
                    x.get("turns", 0) >= 1 and x.get("playing") is True, 20)
    check("R2 云端完成但音频未播完时窗口尚未计时", st.get("follow_up_awaiting_playback") is True and
          st.get("follow_up_start", -1) == 0,
          f"start={st.get('follow_up_start')} waiting={st.get('follow_up_awaiting_playback')}")
    st = wait_state(adb, serial, lambda x: x.get("state") == "FOLLOW_UP" and
                    x.get("turns", 0) >= 1 and x.get("playing") is False, 20)
    check("R3 实际播放完成后开始15秒窗口", st.get("follow_up_start", 0) > 0 and
          st.get("follow_up_awaiting_playback") is False and 0 <= st.get("follow_up_age_ms", 99999) < 2000,
          f"start={st.get('follow_up_start')} age={st.get('follow_up_age_ms')}")
    fed = st.get("playback_close_fed_ms", 0)
    time.sleep(1.0)
    st = state(adb, serial)
    check("R4 非播放期关闭KWS停用且不遗留声学状态", st.get("playback_close_active") is False and
          st.get("playback_close_fed_ms", 0) == fed,
          f"fed_before={fed} fed_after={st.get('playback_close_fed_ms')} active={st.get('playback_close_active')}")
    r = dbg(adb, serial, "voice usercmd 我不想再吃牛肉面了", 15)
    check("R5 Debug执行复用分类结果且普通话语不进入安静", r.get("cmd") == "none" and not r.get("quiet"), r)
    dbg(adb, serial, "voice stop")
    wait_state(adb, serial, lambda x: x.get("state") in ("IDLE", "LOCAL_LISTENING"), 8)

    dbg(adb, serial, "voice diag natural_mic 12000 silent", 20)
    st = wait_state(adb, serial, lambda x: x.get("state") == "FOLLOW_UP" and x.get("turns", 0) >= 1, 15)
    check("R6 无音频回复在回答完成时立即开始窗口", st.get("follow_up_start", 0) > 0 and
          st.get("follow_up_awaiting_playback") is False and st.get("playing") is False,
          f"start={st.get('follow_up_start')} waiting={st.get('follow_up_awaiting_playback')}")


def quiet_suite(adb, serial):
    if not state(adb, serial).get("quiet_mode"):
        dbg(adb, serial, "voice quiet on")
    st = wait_state(adb, serial, lambda x: x.get("quiet_listening") is True, 15)
    check("Q1 安静模式仅本地KWS", st.get("quiet_mode") is True and st.get("quiet_listening") is True and
          not st.get("playing"), st.get("state"))
    subprocess.run([adb, "-s", serial, "shell", "am", "force-stop", p5.PKG], check=True, capture_output=True, timeout=15)
    subprocess.run([adb, "-s", serial, "shell", "am", "start", "-n", f"{p5.PKG}/.MainActivity"],
                   check=True, capture_output=True, timeout=30)
    st = wait_state(adb, serial, lambda x: x.get("quiet_mode") is True and x.get("quiet_listening") is True, 20)
    check("Q2 进程重启后安静状态持久化", st.get("quiet_mode") is True and st.get("quiet_listening") is True,
          st.get("state"))
    dbg(adb, serial, "server alarm ring")
    st = wait_state(adb, serial, lambda x: x.get("alarm_ringing") is True, 8)
    check("Q3 安静中闹钟仍可响铃", st.get("alarm_ringing") is True, st.get("alarm_ringing"))
    dbg(adb, serial, "server alarm stop")
    st = wait_state(adb, serial, lambda x: x.get("alarm_ringing") is False, 8)
    check("Q4 停止响铃后恢复安静KWS", st.get("alarm_ringing") is False and st.get("quiet_mode") is True,
          st.get("alarm_ringing"))
    dbg(adb, serial, "clock day 1")
    st = wait_state(adb, serial, lambda x: x.get("quiet_mode") is False and x.get("wake_listening") is True, 20)
    check("Q5 次日7点自动恢复严格待机", st.get("quiet_mode") is False and st.get("wake_listening") is True,
          st.get("state"))
    dbg(adb, serial, "clock reset")

    dbg(adb, serial, "voice quiet on")
    wait_state(adb, serial, lambda x: x.get("quiet_listening") is True, 12)
    r = dbg(adb, serial, "voice kws wake mock", 20)
    st = wait_state(adb, serial, lambda x: x.get("quiet_mode") is False and
                    x.get("state") in ("CONNECTING", "LISTENING", "SPEAKING", "FOLLOW_UP"), 15)
    check("Q6 正式唤醒路径可退出安静并进入Mock交流", r.get("ok") is True and st.get("quiet_mode") is False,
          f"state={st.get('state')} quiet={st.get('quiet_mode')}")

    dbg(adb, serial, "voice stop")
    wait_state(adb, serial, lambda x: x.get("state") in ("IDLE", "LOCAL_LISTENING"), 8)
    dbg(adb, serial, "voice quiet on")
    wait_state(adb, serial, lambda x: x.get("quiet_listening") is True, 12)
    dbg(adb, serial, "voice mocknext on")
    size = subprocess.run([adb, "-s", serial, "shell", "wm", "size"], capture_output=True, timeout=15)
    wh = size.stdout.decode("utf-8", "ignore").strip().split(":")[-1].strip().split("x")
    w, h = (int(wh[0]), int(wh[1])) if len(wh) == 2 else (1080, 2400)
    for delay in (0.5, 0.3):
        subprocess.run([adb, "-s", serial, "shell", "input", "keyevent", "KEYCODE_WAKEUP"],
                       capture_output=True, timeout=10)
        time.sleep(delay)
        subprocess.run([adb, "-s", serial, "shell", "input", "tap", str(int(w * 0.5)), str(int(h * 0.12))],
                       capture_output=True, timeout=10)
        time.sleep(0.5)
    st = wait_state(adb, serial, lambda x: x.get("quiet_mode") is False and
                    x.get("model") == "mock-provider", 15)
    check("Q7 真实屏幕触摸退出安静且仅启动Mock", st.get("quiet_mode") is False and
          st.get("model") == "mock-provider", f"state={st.get('state')} model={st.get('model')}")


def cleanup(adb, serial):
    for cmd in ("clock reset", "server alarm stop", "voice mocknext off", "voice stop", "voice quiet off",
                "voice followup 15", "interrupt mode stable"):
        try:
            dbg(adb, serial, cmd, 10)
        except Exception:
            pass
    subprocess.run([adb, "-s", serial, "shell", "rm", "-rf", DEV_DIR], capture_output=True, timeout=15)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--suite", choices=["all", "config", "kws", "session", "review", "quiet"], default="all")
    args = ap.parse_args()
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    OUT.mkdir(parents=True, exist_ok=True)
    try:
        if args.suite in ("all", "config"):
            config_suite(adb, serial)
        if args.suite in ("all", "kws"):
            kws_suite(adb, serial)
        if args.suite in ("all", "session"):
            session_suite(adb, serial)
        if args.suite in ("all", "review"):
            review_suite(adb, serial)
        if args.suite in ("all", "quiet"):
            quiet_suite(adb, serial)
    finally:
        cleanup(adb, serial)
    fails = sum(1 for r in RESULTS if not r["pass"])
    path = OUT / f"p990_{args.suite}.json"
    path.write_text(json.dumps({"total": len(RESULTS), "fails": fails, "results": RESULTS,
                                "evidence": "vivo真机 + 本地SAPI/历史新闻视频素材 + Mock；无真实云端调用；真人/物理音箱另测"},
                               ensure_ascii=False, indent=1), encoding="utf-8")
    print(f"SUMMARY {len(RESULTS) - fails}/{len(RESULTS)} PASS, fails={fails}, saved={path}")
    return 1 if fails else 0


if __name__ == "__main__":
    raise SystemExit(main())
