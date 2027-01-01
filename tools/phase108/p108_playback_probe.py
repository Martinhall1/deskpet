#!/usr/bin/env python3
"""同一已保存24k回答PCM的vivo物理Mock播放头采集；无真实云端/数字注入。"""
from __future__ import annotations

import argparse
import json
import time
from pathlib import Path

import p108_cloud_physical as cloud
from common import require_target
import phase5_tests as p5

OUT = cloud.TOOLS / "output" / "p108" / "playback_probe"
SOURCE = cloud.TOOLS / "output" / "p108" / "conversation_bc_real_v2" / "bc" / "played.wav"
REMOTE = "/sdcard/Android/data/com.deskpet.eyes/files/p108/answer_24k.wav"


def run(round_count: int, label: str) -> int:
    if not SOURCE.is_file():
        raise RuntimeError("缺少v2已保存回答PCM")
    info = cloud.wav_info(SOURCE)
    if info["sample_rate"] != 24000 or info["channels"] != 1:
        raise RuntimeError("回答PCM必须为24k单声道")
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    out = OUT / label
    out.mkdir(parents=True, exist_ok=True)
    snapshot = cloud.snapshot(adb, serial)
    result = {"source": info, "source_session": "s1424", "target": "vivo",
              "physical_mock": True, "numeric_audio_injection": False,
              "real_cloud_calls": 0, "rounds": []}
    cloud.write_json(out / "snapshot_before.json", snapshot)
    try:
        cloud.adb_run(adb, serial, ["shell", "mkdir", "-p", str(Path(REMOTE).parent)])
        push = cloud.adb_run(adb, serial, ["push", str(SOURCE), REMOTE], timeout=60)
        if push.returncode:
            raise RuntimeError("PCM push失败")
        for command in ("voice stop", "wake privacy on", "voice audiotest on", "voice injectonly off",
                        "voice memorytest off", "voice tools off", "voice reconnect 0",
                        "interrupt mode stable", "audio profile natural_mic", "capture on", "capture diag on"):
            reply = cloud.dbg(adb, serial, command, 25)
            if not reply.get("ok"):
                raise RuntimeError("配置失败: " + command)
        for index in range(1, round_count + 1):
            cloud.dbg(adb, serial, "voice stop", 20)
            cloud.dbg(adb, serial, "wake privacy on", 20)
            start = cloud.dbg(adb, serial, "voice diag natural_mic 12000 file p108/answer_24k.wav", 30)
            if not start.get("ok"):
                raise RuntimeError("物理Mock启动失败")
            samples = []
            started = time.monotonic()
            capture_before = int((cloud.dbg(adb, serial, "capture state", 20).get("sessions") or 0))
            last_capture = -1
            while time.monotonic() - started < 14:
                state_reply = cloud.dbg(adb, serial, "voice state", 15)
                audio_reply = cloud.dbg(adb, serial, "audio diag", 15)
                if not state_reply.get("ok") or not audio_reply.get("ok"):
                    raise RuntimeError("物理Mock诊断命令失败，停止而非超时循环: %s / %s" % (state_reply, audio_reply))
                state = state_reply.get("session", {})
                audio = audio_reply.get("diag", {})
                samples.append({"host_mono_s": round(time.monotonic() - started, 6), "state": state, "audio": audio})
                # 播放结束后再留一个短采样周期以捕获硬件尾延迟/立即可上行，不作为生产等待。
                if state.get("state") == "FOLLOW_UP" and not state.get("playing") and state.get("follow_up_start", 0) > 0:
                    if int(state.get("follow_up_age_ms") or 0) >= 700:
                        break
                time.sleep(0.025)
            last_capture = int((cloud.dbg(adb, serial, "capture state", 20).get("sessions") or 0))
            cloud.write_json(out / ("round_%d_state_samples.json" % index), samples)
            # Mock会话属于CLS_MOCK，capture state.sessions不一定增加；以capture latest的实际诊断为准。
            if last_capture < 0:
                last_capture = index
            evidence = {}
            previous_out = cloud.OUT
            try:
                cloud.OUT = out / ("round_%d" % index)
                cloud.export_evidence(adb, serial, [], evidence)
            finally:
                cloud.OUT = previous_out
            frames = [json.loads(line) for line in (out / ("round_%d" % index) / "frames.jsonl").read_text(encoding="utf-8").splitlines() if line.strip()]
            accepted = [f for f in frames if f.get("stage") == "websocket_accepted"]
            gated_playing = [f for f in frames if f.get("stage") == "processed" and f.get("playing") and f.get("gated")]
            leaked_playing = [f for f in accepted if f.get("playing")]
            high_leaks = [f for f in leaked_playing if int(f.get("raw_peak") or f.get("peak") or 0) >= 500]
            round_result = {"round": index, "capture_id": last_capture, "start": start,
                            "states": samples, "accepted_frames": len(accepted),
                            "gated_playing_frames": len(gated_playing),
                            "playing_accepted_frames": len(leaked_playing),
                            "playing_high_amplitude_accepted_frames": len(high_leaks),
                            "followup_seen": any(s["state"].get("state") == "FOLLOW_UP" for s in samples),
                            "diagnostic": evidence}
            result["rounds"].append(round_result)
            cloud.write_json(out / ("round_%d" % index) / "probe_result.json", round_result)
            print(json.dumps({"round": index, "accepted": len(accepted),
                              "playing_accepted": len(leaked_playing), "playing_high_leak": len(high_leaks),
                              "followup": round_result["followup_seen"]}, ensure_ascii=False))
        result["ok"] = len(result["rounds"]) == round_count and all(
            r["playing_accepted_frames"] == 0 and r["followup_seen"] for r in result["rounds"])
        cloud.write_json(out / "summary.json", result)
    finally:
        cloud.dbg(adb, serial, "voice stop", 20)
        cloud.dbg(adb, serial, "wake privacy off", 20)
        cloud.write_json(out / "snapshot_after.json", cloud.snapshot(adb, serial, include_recent=False))
    return 0 if result.get("ok") else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rounds", type=int, default=3)
    parser.add_argument("--label", default="diagnostic")
    args = parser.parse_args()
    if not 1 <= args.rounds <= 6:
        raise RuntimeError("仅允许1..6轮")
    return run(args.rounds, args.label)


if __name__ == "__main__":
    raise SystemExit(main())
