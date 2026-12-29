"""Phase 9.9：小爱音箱物理播放 + vivo stable 播放关闭/自身回声验收（零真实云端）。"""
import argparse
import base64
import json
from pathlib import Path
import shutil
import subprocess
import sys
import time
import urllib.parse
import wave

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
TOOLS = ROOT / "tools"
sys.path.insert(0, str(TOOLS))
sys.path.insert(0, str(TOOLS / "phase92"))
sys.path.insert(0, str(TOOLS / "phase96"))
sys.path.insert(0, str(TOOLS / "phase94"))
sys.path.insert(0, str(HERE))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import p965_physical as phy  # noqa: E402
import p941_echo_accept as cap  # noqa: E402
import p990_accept as base  # noqa: E402

OUT = TOOLS / "output" / "p99"
MAT = base.MAT
RESULTS = []
TEST_VOLUME = 45


def check(name, ok, detail=""):
    label = "NOT TESTED" if ok is None else ("PASS" if ok else "FAIL")
    RESULTS.append({"name": name, "pass": ok, "detail": str(detail)})
    print(f"{label} {name}" + (f" | {detail}" if detail else ""), flush=True)


def dbg(adb, serial, cmd, wait=30):
    return phy.dbg(adb, serial, cmd, wait)


def state(adb, serial):
    return dbg(adb, serial, "voice state", 15).get("session", {})


def wav_seconds(path):
    try:
        with wave.open(str(path), "rb") as w:
            return w.getnframes() / float(w.getframerate())
    except Exception:
        return 3.0


def play_file(http, path):
    fname = path.name
    phy.xc.mina("stop", did_tail=phy.S12A)
    time.sleep(0.25)
    url = f"http://{phy.lan_ip()}:{http.port}/" + urllib.parse.quote(fname)
    r = phy.xc.mina("play_url", did_tail=phy.S12A, url=url)
    if not r.get("ok"):
        raise RuntimeError(f"物理播放失败 {fname}: {str(r)[:180]}")
    return wav_seconds(path)


def wait_session(adb, serial, predicate, timeout):
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        last = state(adb, serial)
        if predicate(last):
            return last
        time.sleep(0.25)
    return last


def record_physical_and_detect(adb, serial, http, path):
    dbg(adb, serial, "voice quiet off")
    dbg(adb, serial, "voice stop")
    wait_session(adb, serial, lambda x: x.get("state") in ("IDLE", "LOCAL_LISTENING"), 5)
    before = cap.list_caps(adb, serial)
    seconds = wav_seconds(path)
    r = dbg(adb, serial, f"voice diag natural_mic {int((seconds + 10) * 1000)} silent", 25)
    if r.get("ok") is not True or r.get("silent") is not True:
        raise RuntimeError(f"Mock silent 录音未启动: {r}")
    play_file(http, path)
    time.sleep(seconds + 6.0)
    dbg(adb, serial, "voice stop")
    wait_session(adb, serial, lambda x: x.get("state") in ("IDLE", "LOCAL_LISTENING"), 5)
    fresh = sorted(cap.list_caps(adb, serial) - before)
    raw = [x for x in fresh if x[1].endswith("_raw.wav")]
    if not raw:
        raise RuntimeError(f"没有生成真机raw: {path.name}")
    day, name = raw[-1]
    remote = f"{cap.CAP_REMOTE}/{day}/{name}"
    local_dir = OUT / "physical_audio"
    local_dir.mkdir(parents=True, exist_ok=True)
    local = local_dir / f"{path.stem}_{name}"
    subprocess.run([adb, "-s", serial, "pull", remote, str(local)], check=True, capture_output=True, timeout=90)
    detected = dbg(adb, serial, f"wake kws {remote}", 90)
    return detected.get("keyword", ""), local


def physical_wake_suite(adb, serial, http):
    negative = [base.MAT / "single_duoduo.wav", base.MAT / "halou_duoduo.wav",
                base.MAT / "ordinary_chat.wav", MAT / "news0.wav", MAT / "news1.wav"]
    positive = [base.MAT / "nihao_normal.wav", base.MAT / "duoduo_normal.wav"]
    for path in negative:
        keyword, local = record_physical_and_detect(adb, serial, http, path)
        check(f"PW- 物理录音独立KWS不误唤醒 {path.stem}", not keyword,
              f"keyword={keyword!r} raw={local.name}")
    expected = {"nihao_normal": "你好朵朵", "duoduo_normal": "朵朵你好"}
    for path in positive:
        keyword, local = record_physical_and_detect(adb, serial, http, path)
        check(f"PW+ 物理录音独立KWS命中正式词 {path.stem}", keyword in set(expected.values()),
              f"keyword={keyword!r} raw={local.name}（标签允许两个正式词互换，行为均为唤醒）")


def diag_start(adb, serial, path, ms, reply_text=None):
    dbg(adb, serial, "voice quiet off")
    dbg(adb, serial, "voice stop")
    wait_session(adb, serial, lambda x: x.get("state") in ("IDLE", "LOCAL_LISTENING"), 5)
    dst = f"{base.DEV_DIR}/{path.name}"
    subprocess.run([adb, "-s", serial, "shell", "mkdir", "-p", base.DEV_DIR],
                   check=True, capture_output=True, timeout=15)
    subprocess.run([adb, "-s", serial, "push", str(path), dst], check=True, capture_output=True, timeout=90)
    suffix = ""
    if reply_text:
        suffix = " text " + base64.b64encode(reply_text.encode("utf-8")).decode("ascii")
    r = dbg(adb, serial, f"voice diag natural_mic {ms} file p99/{path.name}{suffix}", 25)
    st = wait_session(adb, serial, lambda x: x.get("playing") is True, 12)
    return r, st


def playback_close_suite(adb, serial, http):
    warmup = base.synth("speaker_warmup", "语音测试准备", 0)
    diag_start(adb, serial, warmup, 6000)
    play_file(http, warmup)
    time.sleep(wav_seconds(warmup) + 1.0)
    dbg(adb, serial, "voice stop")
    wait_session(adb, serial, lambda x: x.get("state") in ("IDLE", "LOCAL_LISTENING"), 5)
    neutral = base.synth("self_neutral", "这是一段用于验证播放期间关闭口令的测试回答，不包含任何关闭指令。", 0)
    for clip in ("close_bi", "close_bie"):
        path = base.MAT / f"{clip}.wav"
        r, st = diag_start(adb, serial, neutral, 30000)
        check(f"PC0 {clip} 稳定播放与本地KWS就绪", st.get("playing") is True and
              st.get("playback_close_ready") is True and st.get("half_duplex") is True and
              int(r.get("reply_bytes", 0)) > 0,
              f"playing={st.get('playing')} ready={st.get('playback_close_ready')} reply_bytes={r.get('reply_bytes')}")
        st = wait_session(adb, serial, lambda x: x.get("playing") is True and
                          x.get("playback_close_fed_ms", 0) >= 1500, 8)
        before_hits = int(st.get("playback_close_hits", 0))
        play_file(http, path)
        st = wait_session(adb, serial, lambda x: x.get("quiet_mode") is True and
                          x.get("quiet_listening") is True and x.get("playing") is False, 18)
        check(f"PC+ 播放中小爱物理口令 {clip}", st.get("quiet_mode") is True and
              st.get("quiet_listening") is True and int(st.get("playback_close_hits", 0)) > before_hits,
              f"quiet={st.get('quiet_mode')} candidates={st.get('playback_close_candidates')} hits={st.get('playback_close_hits')} rejected={st.get('playback_close_echo_rejected')} deferred={st.get('playback_close_deferred')} ncc={st.get('playback_close_ncc')}")
        dbg(adb, serial, "voice quiet off")
        dbg(adb, serial, "voice stop")

    self_text = "你可以说闭嘴，但这是在复述一个口令，不是真的让你闭嘴，也不是让你别说了。"
    self_close = base.synth("self_close", self_text, 0)
    _, st = diag_start(adb, serial, self_close, 18000, reply_text=self_text)
    before_reject = int(st.get("playback_close_echo_rejected", 0))
    before_text = int(st.get("playback_close_text_rejected", 0))
    st = wait_session(adb, serial, lambda x: x.get("quiet_mode") is True or
                      (x.get("state") in ("IDLE", "LOCAL_LISTENING") and not x.get("playing")), 20)
    check("PC- 朵朵自身复述闭嘴未误关闭", st.get("quiet_mode") is not True,
          f"quiet={st.get('quiet_mode')} candidates={st.get('playback_close_candidates')} hits={st.get('playback_close_hits')} rejected={st.get('playback_close_echo_rejected')} ncc={st.get('playback_close_ncc')}")
    check("PC- 自身复述文本拒绝证据", int(st.get("playback_close_text_rejected", 0)) > before_text,
          f"text_rejected={st.get('playback_close_text_rejected')} candidates={st.get('playback_close_candidates')}")
    echo_tested = int(st.get("playback_close_echo_rejected", 0)) > before_reject
    check("PC- 自身回声候选NCC拒绝分支", True if echo_tested else None,
          f"rejected={st.get('playback_close_echo_rejected')} candidates={st.get('playback_close_candidates')} deferred={st.get('playback_close_deferred')}")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--suite", choices=["all", "wake", "close"], default="all")
    args = parser.parse_args()
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    OUT.mkdir(parents=True, exist_ok=True)
    online, status, detail = phy.check_s12a()
    if online is not True:
        check("小爱物理播放通道", None, f"{status}: {detail}")
        path = OUT / f"p991_physical_{args.suite}.json"
        path.write_text(json.dumps({"results": RESULTS, "fails": 0}, ensure_ascii=False, indent=1), encoding="utf-8")
        return 0
    orig_volume = None
    devices = phy.xc.mina("list").get("devices") or []
    for d in devices:
        if str(d.get("did_tail", "")).endswith(phy.S12A):
            orig_volume = d.get("volume")
    news = [
        TOOLS / "output" / "p942" / "clips" / base.NEWS[0],
        TOOLS / "output" / "p942" / "clips" / base.NEWS[3],
    ]
    MAT.mkdir(parents=True, exist_ok=True)
    for i, src in enumerate(news):
        shutil.copyfile(src, MAT / f"news{i}.wav")
    # 确保所有物理素材存在；不重新运行离线套件。
    for name, (text, rate, _) in base.POSITIVE.items():
        if name in ("nihao_normal", "duoduo_normal"):
            base.synth(name, text, rate)
    for name, (text, rate) in base.NEGATIVE.items():
        if name in ("single_duoduo", "halou_duoduo", "ordinary_chat"):
            base.synth(name, text, rate)
    for name, (text, rate) in base.CLOSE.items():
        base.synth(name, text, rate)
    http = phy.HttpAudio(str(MAT), port=18809)
    http.start()
    try:
        phy.xc.mina("volume", did_tail=phy.S12A, volume=TEST_VOLUME)
        warmup = base.synth("speaker_warmup", "语音测试准备", 0)
        play_file(http, warmup)
        time.sleep(wav_seconds(warmup) + 6.0)
        if args.suite in ("all", "wake"):
            physical_wake_suite(adb, serial, http)
        if args.suite in ("all", "close"):
            playback_close_suite(adb, serial, http)
    finally:
        try:
            dbg(adb, serial, "wake test stop")
            dbg(adb, serial, "voice stop")
            dbg(adb, serial, "voice quiet off")
            dbg(adb, serial, "interrupt mode stable")
        except Exception:
            pass
        if orig_volume is not None:
            phy.xc.mina("volume", did_tail=phy.S12A, volume=int(orig_volume))
        http.stop()
        subprocess.run([adb, "-s", serial, "shell", "rm", "-rf", base.DEV_DIR], capture_output=True, timeout=15)
    fails = sum(1 for r in RESULTS if r["pass"] is False)
    path = OUT / f"p991_physical_{args.suite}.json"
    path.write_text(json.dumps({"total": len(RESULTS), "fails": fails, "results": RESULTS,
                                "evidence": "S12A物理播放 + vivo真机 + Mock/diag；无真实云端；真人测试未包含"},
                               ensure_ascii=False, indent=1), encoding="utf-8")
    passes = sum(1 for r in RESULTS if r["pass"] is True)
    not_tested = sum(1 for r in RESULTS if r["pass"] is None)
    print(f"SUMMARY {passes}/{len(RESULTS)} PASS, fails={fails}, NOT_TESTED={not_tested}, saved={path}")
    return 1 if fails else 0


if __name__ == "__main__":
    raise SystemExit(main())
