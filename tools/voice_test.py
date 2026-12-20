"""真实云端单轮/多轮语音测试（WSA / vivo）。

流程：推送测试 WAV → 启动真实会话（Qwen Realtime）→ 等 LISTENING → 注入音频 →
等待本轮结束 → 拉取 SQLite 聊天记录与关键事件时间线。

用法：
  python tools/voice_test.py run --wav tools/output/ask1.wav
  python tools/voice_test.py run --wav tools/output/ask1.wav --turns 2
  python tools/voice_test.py state
  python tools/voice_test.py stop

注意：真实调用会产生费用，脚本不做压力测试，默认只跑 1 轮。
退出码：0 成功 / 2 设备不可用 / 4 失败
"""
import argparse
import json
import re
import subprocess
import sys
import time
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS))

from common import RAW_DIR, require_target, run, save_raw  # noqa: E402

TAG = "DeskPetVoice"
DBG = "DeskPetDebug"
PKG = "com.deskpet.eyes"


def broadcast(adb, dev, cmd, timeout=30):
    return run([adb, "-s", dev, "shell", "am", "broadcast",
                "-a", "com.deskpet.eyes.CMD", "-p", PKG, "--es", "cmd", cmd], timeout=timeout)


def dbg(adb, dev, cmd, wait=1.2, timeout=30):
    """发一条 debug 命令并从 logcat 抓其 JSON 结果。"""
    run([adb, "-s", dev, "logcat", "-c"], timeout=20)
    code, out, err = broadcast(adb, dev, cmd, timeout=timeout)
    if code != 0:
        return {"ok": False, "error": (err or out).strip()[:200]}
    deadline = time.time() + wait + 3.0
    while time.time() < deadline:
        _, dump, _ = run([adb, "-s", dev, "logcat", "-d", "-s", f"{DBG}:V"], timeout=30)
        for line in reversed(dump.splitlines()):
            i = line.find("DBG ")
            if i >= 0:
                try:
                    return json.loads(line[i + 4:])
                except Exception:
                    continue
        time.sleep(0.3)
    return {"ok": False, "error": "no_debug_result"}


def state(adb, dev):
    return dbg(adb, dev, "voice state").get("session", {})


def push_wav(adb, dev, wav: Path) -> bool:
    if not wav.exists():
        print(f"FAIL：找不到 WAV {wav}")
        return False
    code, out, err = run([adb, "-s", dev, "push", str(wav), "/data/local/tmp/deskpet_test.wav"], timeout=60)
    if code != 0:
        print(f"FAIL：push 失败 {err.strip()[:160]}")
        return False
    code, out, err = run([adb, "-s", dev, "shell", "run-as", PKG,
                          "cp", "/data/local/tmp/deskpet_test.wav", "files/deskpet_test.wav"], timeout=60)
    if code != 0:
        print(f"FAIL：run-as cp 失败 {err.strip()[:160]}")
        return False
    return True


def wait_state(adb, dev, wanted, timeout=15.0):
    deadline = time.time() + timeout
    last = {}
    while time.time() < deadline:
        last = state(adb, dev)
        if last.get("state") in wanted:
            return last
        time.sleep(0.4)
    return last


EVENT_PAT = re.compile(
    r"(STATE \w+|WS_OPEN|SESSION_CREATED|SESSION_READY|INJECT_START|INJECT_DONE|"
    r"AUDIO_IN|AUDIO_FOCUS|TURN_|LAT_|USAGE|SERVER_ERROR|WS_FAIL|PLAY_|BARGED|ECHO)"
)


def timeline(adb, dev, limit=60):
    _, dump, _ = run([adb, "-s", dev, "logcat", "-d", "-s", f"{TAG}:V"], timeout=40)
    lines = [ln for ln in dump.splitlines() if TAG in ln]
    save_raw(f"voice_{time.strftime('%Y%m%d_%H%M%S')}.log", dump)
    picked = [ln for ln in lines if EVENT_PAT.search(ln)]
    return picked[-limit:]


def run_turns(args):
    adb, dev = require_target(args.target, args.serial)
    if not push_wav(adb, dev, Path(args.wav)):
        return 4
    if args.fresh:
        dbg(adb, dev, "voice stop", wait=0.6)
        time.sleep(0.8)
    run([adb, "-s", dev, "logcat", "-c"], timeout=20)

    r = dbg(adb, dev, "voice start", wait=1.0)
    for _ in range(5):
        st0 = r.get("session") or {}
        if r.get("started") or st0.get("state") in ("CONNECTING", "LISTENING", "THINKING", "SPEAKING"):
            break
        # 上一次会话可能还在关闭，稍等后重试
        time.sleep(1.2)
        r = dbg(adb, dev, "voice start", wait=1.0)
    st0 = r.get("session") or {}
    if st0.get("state") in ("CONNECTING", "LISTENING", "THINKING", "SPEAKING") and r.get("started"):
        pass
    elif st0.get("state") in ("CONNECTING", "LISTENING", "THINKING", "SPEAKING"):
        print("PASS：已有活跃会话，复用")
    else:
        print(f"FAIL：会话未启动 {r}")
        return 4
    st = wait_state(adb, dev, {"LISTENING"}, timeout=15)
    if st.get("state") != "LISTENING":
        print(f"FAIL：未进入聆听 {st}")
        for ln in timeline(adb, dev, 20):
            print("  " + ln)
        return 4
    print("PASS：已连接并进入 LISTENING")

    for turn in range(args.turns):
        t0 = time.time()
        r = dbg(adb, dev, "voice inject deskpet_test.wav", wait=0.6)
        if not r.get("ok"):
            print(f"FAIL：注入失败 {r}")
            return 4
        # 等到本轮结束：SPEAKING/THINKING 出现后回到 LISTENING
        saw_busy = False
        deadline = time.time() + 40
        while time.time() < deadline:
            s = state(adb, dev)
            if s.get("state") in ("THINKING", "SPEAKING"):
                saw_busy = True
            if saw_busy and s.get("state") == "LISTENING" and not s.get("playing"):
                break
            time.sleep(0.5)
        print(f"PASS：第 {turn + 1} 轮结束，用时 {time.time() - t0:.1f}s，turns={state(adb, dev).get('turns')}")

    d = dbg(adb, dev, "db", wait=1.5)
    last = d.get("last") or {}
    msgs = last.get("messages") or []
    print(f"--- 会话 {last.get('id')} 共 {len(msgs)} 条消息 ---")
    for m in msgs[-8:]:
        role = m.get("role")
        text = (m.get("text") or "").strip().replace("\n", " ")
        print(f"  [{role}] {text[:120]}")
    if args.stop:
        dbg(adb, dev, "voice stop", wait=0.6)
    print("--- 关键事件时间线 ---")
    for ln in timeline(adb, dev, 40):
        print("  " + ln)
    return 0


def main():
    p = argparse.ArgumentParser(description="真实云端语音测试")
    p.add_argument("cmd", choices=["run", "state", "stop"])
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    p.add_argument("-s", "--serial")
    p.add_argument("--wav", default=str(TOOLS / "output" / "ask1.wav"))
    p.add_argument("--turns", type=int, default=1)
    p.add_argument("--keep", action="store_true", help="测试结束后保持会话不关闭")
    p.add_argument("--fresh", action="store_true", help="先关闭已有会话再启动")
    args = p.parse_args()

    adb, dev = require_target(args.target, args.serial)
    if args.cmd == "state":
        print(json.dumps(state(adb, dev), ensure_ascii=False, indent=2))
        return 0
    if args.cmd == "stop":
        print(json.dumps(dbg(adb, dev, "voice stop"), ensure_ascii=False))
        return 0
    args.stop = not args.keep
    sys.exit(run_turns(args))


if __name__ == "__main__":
    main()
