#!/usr/bin/env python3
"""Phase 10.6 vivo数字上传与播放flush回归；只用Mock，不调用真实云端。"""
import json
import math
import os
import subprocess
import sys
import time
import wave

TOOLS = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase7"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

OUT = os.path.join(os.path.dirname(os.path.dirname(TOOLS)), "22-手机宠物-data", "voice-analysis", "run")
CAPTURE_TOOL = os.path.join(TOOLS, "phase7", "capture_tool.py")


def dbg(adb, serial, cmd, wait=15):
    result = p5.debug_cmd(adb, serial, cmd, wait)
    if not result.get("ok"):
        raise RuntimeError(f"{cmd}: {result}")
    return result


def state(adb, serial):
    return dbg(adb, serial, "voice state")["session"]


def wait_state(adb, serial, predicate, timeout=20):
    deadline = time.monotonic() + timeout
    latest = {}
    while time.monotonic() < deadline:
        latest = state(adb, serial)
        if predicate(latest):
            return latest
        time.sleep(0.25)
    raise TimeoutError(f"等待状态超时: {latest}")


def make_pcm(path):
    rate = 16000
    frames = bytearray()
    for i in range(int(rate * 0.8)):
        envelope = min(1.0, i / 160, (rate * 0.8 - i) / 160)
        value = int(math.sin(2 * math.pi * 440 * i / rate) * 5000 * envelope)
        frames += int(value).to_bytes(2, "little", signed=True)
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(rate)
        handle.writeframes(frames)
    return bytes(frames)


def export_latest():
    result = subprocess.run([sys.executable, CAPTURE_TOOL, "latest"], capture_output=True, text=True,
                            encoding="utf-8", errors="replace", timeout=120)
    if result.returncode != 0:
        raise RuntimeError("capture latest失败: " + result.stdout + result.stderr)
    return json.loads(result.stdout.strip().splitlines()[-1] if len(result.stdout.strip().splitlines()) == 1 else result.stdout)


def main():
    os.makedirs(OUT, exist_ok=True)
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    pcm_path = os.path.join(OUT, "device_inject.wav")
    source_pcm = make_pcm(pcm_path)
    results = {}
    try:
        dbg(adb, serial, "voice quiet off")
        dbg(adb, serial, "voice stop")
        dbg(adb, serial, "audio profile natural_mic")
        dbg(adb, serial, "interrupt mode stable")
        dbg(adb, serial, "voice audiotest on")
        dbg(adb, serial, "voice injectonly on")
        dbg(adb, serial, "capture diag on")
        remote = p5.push_wav(adb, serial, pcm_path)
        dbg(adb, serial, "voice mock", 20)
        wait_state(adb, serial, lambda s: not s.get("uplink", {}).get("buffering", True), 15)
        dbg(adb, serial, f"voice inject {remote}", 20)
        injected = wait_state(adb, serial, lambda s: s.get("uplink", {}).get("inject_ms", 0) >= 800, 20)
        results["digital_inject_ms"] = injected["uplink"]["inject_ms"]
        dbg(adb, serial, "voice stop")
        exported = export_latest()
        proc_path = exported["audio"]["proc"]
        with wave.open(proc_path, "rb") as handle:
            proc_pcm = handle.readframes(handle.getnframes())
        results["digital_pcm_complete_in_proc"] = proc_pcm.find(source_pcm) >= 0
        results["digital_export_session"] = exported["session_id"]
        dbg(adb, serial, "voice injectonly off")

        # 第一次播放中停止会flush；第二次必须正常完成两轮且清除播放/上行门控。
        dbg(adb, serial, "voice mock", 20)
        wait_state(adb, serial, lambda s: s.get("playing") is True, 15)
        dbg(adb, serial, "voice stop")
        dbg(adb, serial, "voice mock", 20)
        completed = wait_state(
            adb, serial,
            lambda s: (s.get("turns", 0) >= 2 and s.get("state") == "FOLLOW_UP" and not s.get("playing")
                       and not s.get("follow_up_awaiting_playback")),
            25,
        )
        results["flush_second_session_turns"] = completed["turns"]
        results["flush_second_session_playing_cleared"] = not completed["playing"]
        results["flush_second_session_half_duplex"] = completed.get("half_duplex") is True
        dbg(adb, serial, "voice stop")
        exported = export_latest()
        results["flush_export_five_audio_kinds"] = sorted(exported["audio"])
        results["flush_export_session"] = exported["session_id"]
        results["pass"] = (results["digital_pcm_complete_in_proc"] is True
                           and results["flush_second_session_turns"] >= 2
                           and results["flush_second_session_playing_cleared"] is True
                           and len(results["flush_export_five_audio_kinds"]) == 5)
    finally:
        for cmd in ("voice stop", "voice audiotest off", "voice injectonly off", "capture diag off",
                    "interrupt mode stable", "audio profile natural_mic", "wake on"):
            try:
                p5.debug_cmd(adb, serial, cmd, 8)
            except Exception:
                pass
    path = os.path.join(OUT, "device_regression.json")
    with open(path, "w", encoding="utf-8") as handle:
        json.dump(results, handle, ensure_ascii=False, indent=2)
    print(json.dumps({"pass": results.get("pass", False), "output": path, "results": results}, ensure_ascii=False, indent=2))
    return 0 if results.get("pass") else 1


if __name__ == "__main__":
    sys.exit(main())
