#!/usr/bin/env python3
"""生成仅保存在仓库外的 Phase10.7 外部审查ZIP；显式文件白名单，不含模型/数据库/密钥。"""
import argparse
import csv
import hashlib
import json
import re
from pathlib import Path
import shutil
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
DATA = ROOT.parent / "22-手机宠物-data" / "voice-analysis" / "run" / "phase107"
ZIP = DATA.parent / "Duoduo_Phase10.7_Review.zip"
BASELINE = "f9810b906ad4c741f769f37c977ab98ec1c7f42f"
SOURCES = [
    "modules/audio/src/main/java/com/deskpet/eyes/voice/SoftwareAgc.kt",
    "modules/audio/src/main/java/com/deskpet/eyes/voice/OrderedUplinkBuffer.kt",
    "modules/audio/src/main/java/com/deskpet/eyes/voice/AudioFrameMetadata.kt",
    "modules/audio/src/main/java/com/deskpet/eyes/voice/WakeHandoffBuffer.kt",
    "app/src/main/java/com/deskpet/eyes/voice/AudioEngine.kt",
    "app/src/main/java/com/deskpet/eyes/voice/VoiceSession.kt",
    "app/src/main/java/com/deskpet/eyes/voice/MockRealtimeProvider.kt",
    "app/src/main/java/com/deskpet/eyes/platform/wakeword/WakeWordEngine.kt",
    "app/src/main/java/com/deskpet/eyes/core/capture/CaptureStore.kt",
    "app/src/main/java/com/deskpet/eyes/core/dev/DevConfig.kt",
    "app/src/debug/java/com/deskpet/eyes/debug/DebugReceiver.kt",
]
TESTS = [
    "modules/audio/src/test/java/com/deskpet/eyes/voice/SoftwareAgcTest.kt",
    "modules/audio/src/test/java/com/deskpet/eyes/voice/OrderedUplinkBufferTest.kt",
    "modules/audio/src/test/java/com/deskpet/eyes/voice/WakeHandoffBufferTest.kt",
    "modules/audio/src/test/java/com/deskpet/eyes/voice/AgcReplayCli.kt",
    "modules/audio/src/test/java/com/deskpet/eyes/voice/AgcReplayCliTest.kt",
    "tools/run_jvm_tests.py", "tools/p107_agc_replay.py", "tools/p107_device_regression.py",
    "tools/p107_timeline_audit.py", "tools/p107_review_package.py", "tools/p106_audio_regression.py",
    "tools/phase7/capture_tool.py", "tools/phase96/p963_alarm.py",
]


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def sanitize_csv(source: Path, target: Path) -> None:
    with source.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        rows = list(reader)
        fields = reader.fieldnames or []
    for row in rows:
        case = row.get("case_id", "")
        variant = row.get("variant", "")
        if "input_path" in row:
            row["input_path"] = "LOCAL_PRIVATE_SOURCE_NOT_INCLUDED"
        if "output_path" in row:
            row["output_path"] = f"{case}/{variant}.wav"
    target.parent.mkdir(parents=True, exist_ok=True)
    with target.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--commit", required=True)
    args = parser.parse_args()
    report = DATA / "REPORT.md"
    if not report.is_file():
        raise RuntimeError("缺少 phase107/REPORT.md")
    actual = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    if actual != args.commit:
        raise RuntimeError(f"HEAD与指定提交不一致: {actual}")
    staging = DATA / "review_staging"
    if staging.exists():
        shutil.rmtree(staging)
    staging.mkdir(parents=True)
    (staging / "02_data").mkdir(parents=True, exist_ok=True)
    for relative in SOURCES + TESTS:
        target = staging / "01_source" / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(ROOT / relative, target)
    diff = subprocess.check_output(["git", "diff", BASELINE, args.commit, "--", *SOURCES, *TESTS], cwd=ROOT)
    (staging / "01_source" / "phase107.diff").write_bytes(diff)
    shutil.copy2(report, staging / "REPORT.md")
    for name in ["aggregate.csv", "timeline_audit.csv", "focus_metrics.csv"]:
        shutil.copy2(DATA / name, staging / "02_data" / name)
    sanitize_csv(DATA / "ab_report.csv", staging / "02_data" / "ab_report.csv")
    sanitize_csv(DATA / "focus_7_cases.csv", staging / "02_data" / "focus_7_cases.csv")
    for name in ["experiment_summary.json", "timeline_audit.json", "low_voice_assessment.json"]:
        source = DATA / name
        if source.is_file():
            shutil.copy2(source, staging / "02_data" / name)
    device = json.loads((DATA / "device" / "device_regression.json").read_text(encoding="utf-8"))
    natural = device.get("scenarios", {}).get("natural_timeline", {})
    timeline_file = natural.get("timeline_file")
    device["serial"] = "[redacted]"
    for scenario in device.get("scenarios", {}).values():
        if scenario.get("timeline_file"):
            scenario["timeline_file"] = "LOCAL_DEVICE_TIMELINE"
    (staging / "02_data" / "device_regression.json").write_text(json.dumps(device, ensure_ascii=False, indent=2), encoding="utf-8")
    if timeline_file and Path(timeline_file).is_file():
        frames = [json.loads(line) for line in Path(timeline_file).read_text(encoding="utf-8").splitlines() if line.strip()]
        processed = [row for row in frames if row.get("stage") == "processed"][:2]
        accepted = [row for row in frames if row.get("stage") == "websocket_accepted"][:2]
        cloud = []
        diagnostic_file = Path(timeline_file).parent / "diagnostic.json"
        if diagnostic_file.is_file():
            diagnostic = json.loads(diagnostic_file.read_text(encoding="utf-8"))
            for row in diagnostic.get("events_desc", []):
                if row.get("name") in {"srv_speech_started", "srv_speech_stopped", "T10_LOCAL_LAST_SPEECH", "T11_SPEECH_STOPPED", "T12_RESPONSE_CREATED", "T18_RESPONSE_DONE", "T9_FIRST_UPLINK", "handoff"}:
                    data = row.get("data")
                    try:
                        data = json.loads(data) if isinstance(data, str) else data
                    except Exception:
                        data = {}
                    cloud.append({"name": row.get("name"), "data": data})
        example = {"session_id": natural.get("session_id"), "processed": processed, "websocket_accepted": accepted,
                   "cloud_events": cloud[:8], "note": "WebSocket accepted仅本地队列；云事件是服务器回调，不是逐字节ACK。"}
        (staging / "02_data" / "timeline_example.json").write_text(json.dumps(example, ensure_ascii=False, indent=2), encoding="utf-8")
    for name in ["python_regression.json", "jvm_tests.json", "vivo_regression.json", "physical_initial.json", "physical_final.json", "alarm_regression.json", "kws_selftest.json", "device/config_check.json"]:
        candidates = [DATA / name, ROOT / "tools" / "output" / "raw" / name]
        for source in candidates:
            if source.is_file():
                target = staging / "02_data" / name
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copy2(source, target)
                break
    focus = list(csv.DictReader((DATA / "focus_7_cases.csv").open("r", encoding="utf-8-sig", newline="")))
    cases = sorted({row["case_id"] for row in focus})
    variants = {"F_original", "A_legacy_24x", "B_legacy_safe_24x", "C_asymmetric_24x", "D_asymmetric_soft_24x"}
    for case in cases:
        for variant in variants:
            source = DATA / case / f"{variant}.wav"
            target = staging / case / source.name
            target.parent.mkdir(parents=True, exist_ok=True)
            shutil.copy2(source, target)
    shutil.copytree(DATA / "figures", staging / "figures")
    page = (DATA / "listen.html").read_text(encoding="utf-8")
    (staging / "listen.html").write_text(page, encoding="utf-8")
    links = re.findall(r"(?:src|href)='([^']+)'", page)
    broken = [link for link in links if not link.startswith(("http:", "https:", "#")) and not (staging / link).is_file()]
    if broken:
        raise RuntimeError(f"试听页资源断链: {broken}")
    files = []
    for path in sorted(staging.rglob("*")):
        if not path.is_file():
            continue
        relative = path.relative_to(staging)
        lowered = str(relative).lower()
        if any(part in {".git", ".trae", "models", ".gradle"} for part in relative.parts):
            raise RuntimeError(f"禁止路径: {relative}")
        if path.suffix.lower() in {".db", ".sqlite", ".pt", ".onnx", ".bin", ".pcm", ".zip", ".apk"}:
            raise RuntimeError(f"禁止文件类型: {relative}")
        if "project_rules" in lowered or "keyfile" in lowered:
            raise RuntimeError(f"禁止敏感内容: {relative}")
        files.append({"path": str(relative).replace("\\", "/"), "bytes": path.stat().st_size, "sha256": digest(path)})
    manifest = {"schema": "phase107_review_v1", "archive_commit": BASELINE, "code_commit": args.commit,
                "local_only": True, "paid_api": False, "files": files}
    (staging / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
    if ZIP.exists():
        ZIP.unlink()
    with zipfile.ZipFile(ZIP, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as archive:
        for path in sorted(staging.rglob("*")):
            if path.is_file():
                archive.write(path, path.relative_to(staging))
    with zipfile.ZipFile(ZIP) as archive:
        bad = archive.testzip()
        if bad:
            raise RuntimeError(f"ZIP CRC失败: {bad}")
    print(json.dumps({"ok": True, "zip": str(ZIP), "files": len(files) + 1,
                      "bytes": ZIP.stat().st_size, "sha256": digest(ZIP)}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
