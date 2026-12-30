#!/usr/bin/env python3
"""Phase 10.7 vivo Mock 上行故障注入；不调用真实云端、不写真实记忆。"""
import hashlib
import json
import os
from pathlib import Path
import sys
import wave

TOOLS = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, TOOLS)
from common import require_target  # noqa: E402
import p106_audio_regression as base  # noqa: E402
import phase5_tests as p5  # noqa: E402

OUT = Path(base.OUT) / "phase107" / "device"
MAX_QUEUE_BYTES = 96000


def make_frames(path: Path, seconds: float, first: int = 0):
    rate = 16000
    frame_count = round(seconds * 50)
    pcm = bytearray()
    for sequence in range(first, first + frame_count):
        value = min(30000, (sequence + 1) * 100)
        # 每帧附加确定性斜坡，重复/乱序/缺帧都会影响字节序列。
        for sample in range(320):
            pcm += (value + sample % 97).to_bytes(2, "little", signed=True)
    with wave.open(str(path), "wb") as handle:
        handle.setnchannels(1)
        handle.setsampwidth(2)
        handle.setframerate(rate)
        handle.writeframes(pcm)
    return bytes(pcm)


def wav_pcm(path: str) -> bytes:
    with wave.open(path, "rb") as handle:
        return handle.readframes(handle.getnframes())


def start_mock(adb, serial):
    base.dbg(adb, serial, "voice mock", 20)
    return base.wait_state(adb, serial, lambda s: not s.get("uplink", {}).get("buffering", True), 20)


def inject(adb, serial, remote: str, expected_ms: int):
    base.dbg(adb, serial, f"voice inject {remote}", 20)
    return base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("inject_ms", 0) >= expected_ms, 30)


def export_session(adb, serial):
    base.dbg(adb, serial, "voice stop")
    exported = base.export_latest()
    uplink_path = exported["audio"].get("uplink")
    return exported, wav_pcm(exported["audio"]["proc"]), wav_pcm(uplink_path) if uplink_path else b""


def exact_result(exported: dict, proc: bytes, uplink: bytes) -> dict:
    return {
        "session_id": exported["session_id"], "proc_bytes": len(proc), "uplink_bytes": len(uplink),
        "byte_exact": proc == uplink, "proc_sha256": hashlib.sha256(proc).hexdigest(),
        "timeline_present": bool(exported.get("timeline")),
    }


def summarize_diagnostic(path: str) -> int:
    data = json.loads(Path(path).read_text(encoding="utf-8"))
    names = {"SESSION_STOP", "session_stop", "quiet_mode_enter", "uplink_dropped", "uplink_rejected"}
    events = [{"name": row.get("name") or row.get("event"), "data": row.get("data") or row.get("payload")}
              for row in data.get("events_desc", []) if (row.get("name") or row.get("event")) in names]
    print(json.dumps({"session": data.get("session"), "stop": (data.get("session") or {}).get("stop_reason"),
                      "events": events[:16], "event_count": len(events)}, ensure_ascii=False))
    return 0


def config_switch_check() -> int:
    OUT.mkdir(parents=True, exist_ok=True)
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    results = []
    try:
        for mode in ["asymmetric", "legacy_safe"]:
            base.dbg(adb, serial, f"devconfig set input_agc_mode {mode}")
            start_mock(adb, serial)
            diag = base.dbg(adb, serial, "audio diag")["diag"]
            base.dbg(adb, serial, "voice stop")
            results.append({"configured": mode, "running": diag.get("agc_mode"), "pass": diag.get("agc_mode") == mode})
        invalid = p5.debug_cmd(adb, serial, "devconfig set input_agc_mode legacy", 8)
        invalid_rejected = invalid.get("ok") is False
        report = {"switches": results, "unsafe_legacy_rejected": invalid_rejected,
                  "pass": all(row["pass"] for row in results) and invalid_rejected}
    finally:
        try:
            base.dbg(adb, serial, "devconfig set input_agc_mode legacy_safe")
            base.dbg(adb, serial, "voice stop")
            base.dbg(adb, serial, "wake on")
        except Exception:
            pass
    (OUT / "config_check.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False))
    return 0 if report.get("pass") else 1


def main() -> int:
    if len(sys.argv) == 2 and sys.argv[1] == "--config-only":
        return config_switch_check()
    if len(sys.argv) == 3 and sys.argv[1] == "--summarize":
        return summarize_diagnostic(sys.argv[2])
    OUT.mkdir(parents=True, exist_ok=True)
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    assets = OUT / "assets"
    assets.mkdir(exist_ok=True)
    files = {}
    remotes = {}
    for name, seconds in [("normal", 0.8), ("reject", 0.8), ("hold", 0.8), ("overflow", 4.0), ("quiet", 0.4), ("privacy", 0.8), ("fresh", 0.8), ("late_old", 4.0)]:
        path = assets / f"{name}_sequential.wav"
        make_frames(path, seconds)
        files[name] = path
        remotes[name] = p5.push_wav(adb, serial, str(path))
    results = {"target": "vivo", "serial": serial, "paid_api": False, "scenarios": {}}
    initial_cfg = base.dbg(adb, serial, "voice cfg")
    try:
        for command in ["voice quiet off", "wake privacy off", "voice stop", "voice followup 60", "audio profile natural_mic",
                        "interrupt mode stable", "voice audiotest on", "voice injectonly on", "voice capture on", "capture diag on"]:
            base.dbg(adb, serial, command)

        # 正常路径：proc 与 WebSocket 本地接受 PCM 必须逐字节一致。
        start_mock(adb, serial)
        state = inject(adb, serial, remotes["normal"], 2000)
        exported, proc, uplink = export_session(adb, serial)
        results["scenarios"]["normal"] = {**exact_result(exported, proc, uplink),
            "rejected_attempts": state["uplink"]["rejected_attempts"], "dropped_frames": state["uplink"]["dropped_frames"]}
        results["scenarios"]["normal"]["pass"] = proc == uplink and state["uplink"]["rejected_attempts"] == 0

        # 首帧拒收→连接重建→同一FIFO恢复；任何缺帧/重帧都会破坏字节一致性。
        start_mock(adb, serial)
        base.dbg(adb, serial, "voice uplinkreject 1")
        base.dbg(adb, serial, f"voice inject {remotes['reject']}", 20)
        state = base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("inject_ms", 0) >= 2000
                                and s.get("uplink", {}).get("rejected_attempts", 0) >= 1
                                and s.get("uplink", {}).get("pending_ms", 1) == 0
                                and not s.get("uplink", {}).get("buffering", True), 35)
        exported, proc, uplink = export_session(adb, serial)
        results["scenarios"]["reject_recover"] = {**exact_result(exported, proc, uplink),
            "rejected_attempts": state["uplink"]["rejected_attempts"], "dropped_frames": state["uplink"]["dropped_frames"]}
        results["scenarios"]["reject_recover"]["pass"] = proc == uplink and state["uplink"]["dropped_frames"] == 0

        # ready/flush 延迟：hold 时接受数必须为0，resume 后顺序恢复。
        start_mock(adb, serial)
        base.dbg(adb, serial, "voice uplinkhold on")
        base.dbg(adb, serial, f"voice inject {remotes['hold']}", 20)
        held = base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("pending_ms", 0) >= 2000, 30)
        base.dbg(adb, serial, "voice uplinkhold off")
        resumed = base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("inject_ms", 0) >= 2000
                                  and s.get("uplink", {}).get("pending_ms", 1) == 0, 20)
        exported, proc, uplink = export_session(adb, serial)
        results["scenarios"]["ready_delay"] = {**exact_result(exported, proc, uplink),
            "held_accepted_ms": held["uplink"]["inject_ms"], "resumed_pending_ms": resumed["uplink"]["pending_ms"]}
        results["scenarios"]["ready_delay"]["pass"] = proc == uplink and held["uplink"]["inject_ms"] == 0

        # 4s文件+1.2s尾帧；容量和3s最大等待共同作用，接受部分必须是proc的连续末尾。
        start_mock(adb, serial)
        base.dbg(adb, serial, "voice uplinkhold on")
        base.dbg(adb, serial, f"voice inject {remotes['overflow']}", 20)
        overflow = base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("pending_ms", 0)
                                   + s.get("uplink", {}).get("pending_dropped_ms", 0) >= 5200
                                   and 0 < s.get("uplink", {}).get("pending_ms", 0) <= 3000, 20)
        base.dbg(adb, serial, "voice uplinkhold off")
        recovered = base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("pending_ms", 1) == 0
                        and s.get("uplink", {}).get("inject_ms", 0) > 0, 20)
        exported, proc, uplink = export_session(adb, serial)
        suffix_ok = 0 < len(uplink) <= MAX_QUEUE_BYTES and proc.endswith(uplink)
        accounted = (recovered["uplink"]["dropped_frames"] + recovered["uplink"]["accepted_frames"] == 260
                     and recovered["uplink"]["pending_dropped_ms"] + recovered["uplink"]["inject_ms"] == 5200)
        results["scenarios"]["bounded_overflow"] = {"session_id": exported["session_id"], "proc_bytes": len(proc),
            "uplink_bytes": len(uplink), "dropped_ms": recovered["uplink"]["pending_dropped_ms"],
            "dropped_frames": recovered["uplink"]["dropped_frames"], "accepted_frames": recovered["uplink"]["accepted_frames"],
            "pending_before_resume_ms": overflow["uplink"]["pending_ms"], "continuous_suffix": suffix_ok,
            "all_260_frames_accounted": accounted, "pass": suffix_ok and accounted}

        # 安静模式立即取消，即使原会话为播放自然收尾也不能补发旧帧。
        start_mock(adb, serial)
        base.dbg(adb, serial, "voice uplinkhold on")
        base.dbg(adb, serial, f"voice inject {remotes['quiet']}", 20)
        base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("pending_ms", 0) >= 1600, 25)
        base.dbg(adb, serial, "voice quiet on")
        quiet = base.wait_state(adb, serial, lambda s: s.get("quiet_mode") is True
                                and s.get("uplink", {}).get("pending_ms", 1) == 0, 10)
        base.dbg(adb, serial, "voice uplinkresume")
        resumed = base.state(adb, serial)
        exported, proc, uplink = export_session(adb, serial)
        results["scenarios"]["quiet_cancel"] = {"session_id": exported["session_id"], "pending_after_resume": resumed["uplink"]["pending_ms"],
            "accepted_bytes_after_cancel": len(uplink), "quiet_observed": quiet["quiet_mode"],
            "pass": resumed["uplink"]["pending_ms"] == 0 and len(uplink) == 0}
        base.dbg(adb, serial, "voice quiet off")

        # 会话中开启隐私立即关闭并取消；新会话不得混入隐私前的PCM。
        start_mock(adb, serial)
        base.dbg(adb, serial, "voice uplinkhold on")
        base.dbg(adb, serial, f"voice inject {remotes['privacy']}", 20)
        base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("pending_ms", 0) >= 2000, 25)
        base.dbg(adb, serial, "wake privacy on")
        private = base.wait_state(adb, serial, lambda s: s.get("privacy") is True
                                  and s.get("uplink", {}).get("pending_ms", 1) == 0, 10)
        exported, proc, uplink = export_session(adb, serial)
        privacy_ok = private["privacy"] and len(uplink) == 0
        base.dbg(adb, serial, "wake privacy off")
        start_mock(adb, serial)
        inject(adb, serial, remotes["fresh"], 2000)
        exported_fresh, proc_fresh, uplink_fresh = export_session(adb, serial)
        fresh = exact_result(exported_fresh, proc_fresh, uplink_fresh)
        results["scenarios"]["privacy_and_cross_session"] = {"privacy_session": exported["session_id"],
            "privacy_cancelled_pcm": privacy_ok, "fresh_session": fresh,
            "pass": privacy_ok and fresh["byte_exact"] and exported_fresh["session_id"] != exported["session_id"]}

        # 旧注入线程在新会话启动后不得继续发送；新会话只能包含fresh文件+其确定性尾音。
        start_mock(adb, serial)
        base.dbg(adb, serial, f"voice inject {remotes['late_old']}", 20)
        base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("sent_ms", 0) >= 200, 10)
        base.dbg(adb, serial, "voice stop")
        start_mock(adb, serial)
        inject(adb, serial, remotes["fresh"], 2000)
        exported_late, proc_late, uplink_late = export_session(adb, serial)
        late = exact_result(exported_late, proc_late, uplink_late)
        results["scenarios"]["late_injection_isolation"] = {**late, "pass": late["byte_exact"]}

        # natural_mic 真实采集：raw/proc 全帧等长，逐帧坐标连续，WS接受事件可精确回指。
        base.dbg(adb, serial, "voice injectonly off")
        start_mock(adb, serial)
        natural = base.wait_state(adb, serial, lambda s: s.get("uplink", {}).get("sent_ms", 0) >= 1000, 20)
        diag = base.dbg(adb, serial, "audio diag")["diag"]
        exported, _, _ = export_session(adb, serial)
        raw_natural = wav_pcm(exported["audio"]["raw"])
        proc_natural = wav_pcm(exported["audio"]["proc"])
        timeline_path = exported.get("timeline")
        events = []
        if timeline_path:
            with open(timeline_path, "r", encoding="utf-8") as handle:
                events = [json.loads(line) for line in handle if line.strip()]
        processed = [row for row in events if row.get("stage") == "processed" and row.get("source") == "realtime"]
        accepted = [row for row in events if row.get("stage") == "websocket_accepted" and row.get("source") == "realtime"]
        processed_keys = {(row.get("capture_generation"), row.get("frame_sequence")) for row in processed}
        accepted_keys = [(row.get("capture_generation"), row.get("frame_sequence")) for row in accepted]
        sequence_ok = True
        next_sample = 0
        for index, row in enumerate(processed, 1):
            sequence_ok = sequence_ok and row.get("frame_sequence") == index and row.get("pcm_start_sample") == next_sample
            next_sample += row.get("sample_count", 0)
        natural_ok = (len(raw_natural) == len(proc_natural) == next_sample * 2 and len(raw_natural) > 0
                      and sequence_ok and len(accepted_keys) == len(set(accepted_keys))
                      and all(key in processed_keys for key in accepted_keys)
                      and diag.get("agc_mode") == "legacy_safe" and diag.get("clip_pct", -1) == 0.0
                      and diag.get("agc_process_avg_us", 999999) < 1000 and diag.get("agc_process_max_us", 999999) < 20000)
        results["scenarios"]["natural_timeline"] = {"session_id": exported["session_id"], "raw_bytes": len(raw_natural),
            "proc_bytes": len(proc_natural), "processed_frames": len(processed), "accepted_frames": len(accepted),
            "sequence_ok": sequence_ok, "accepted_unique_and_linked": len(accepted_keys) == len(set(accepted_keys))
                and all(key in processed_keys for key in accepted_keys),
            "agc_mode": diag.get("agc_mode"), "clip_pct": diag.get("clip_pct"),
            "agc_process_avg_us": diag.get("agc_process_avg_us"), "agc_process_max_us": diag.get("agc_process_max_us"),
            "sent_ms": natural["uplink"]["sent_ms"], "timeline_file": timeline_path, "pass": natural_ok}

        results["pass"] = all(item.get("pass") is True for item in results["scenarios"].values())
    except Exception as exc:
        results["error"] = f"{type(exc).__name__}: {exc}"
        results["pass"] = False
        raise
    finally:
        for command in ["voice uplinkhold off", "voice quiet off", "wake privacy off", "voice stop",
                        "voice audiotest off", "voice injectonly off", "capture diag off",
                        "interrupt mode stable", "audio profile natural_mic",
                        f"voice followup {initial_cfg.get('follow_up_sec', 15)}", "wake on"]:
            try:
                base.dbg(adb, serial, command)
            except Exception:
                pass
        (OUT / "device_regression.json").write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
        print(json.dumps(results, ensure_ascii=False))
    return 0 if results.get("pass") else 1


if __name__ == "__main__":
    raise SystemExit(main())
