#!/usr/bin/env python3
"""R2 attempt 2：独立编译 + 直接 JDK JUnit，避开中文路径 Gradle test worker。"""
from __future__ import annotations

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
TOOLS = ROOT / "tools"
EVIDENCE = ROOT / "tools" / "output" / "task_gate" / "R2-AUDIO-CORE" / "attempt-2"
APP_BASELINE = ROOT / "tools" / "output" / "task_gate" / "R2-AUDIO-CORE" / "attempt-1" / "agc_replay_smoke" / "app_baseline"
PACKAGE = Path("com/deskpet/eyes/voice")
PRODUCTION = ("SoftwareAgc.kt", "OrderedUplinkBuffer.kt", "WakeHandoffBuffer.kt", "AudioFrameMetadata.kt")
TESTS = ("SoftwareAgcTest.kt", "OrderedUplinkBufferTest.kt", "WakeHandoffBufferTest.kt", "AgcReplayCli.kt", "AgcReplayCliTest.kt")
EXPECTED_SHA256 = {
    "SoftwareAgc.kt": "6375127f889f9e33d44141b4b15e2c24455d2bd4d808c89feae009a5891e023e",
    "OrderedUplinkBuffer.kt": "6e0334d0aa9a4707e0dc610a0923fbd86abdefa3cdd361fcfddc3b3d10747a91",
    "WakeHandoffBuffer.kt": "67918cdcd9a5bc3f6ccf00c73c034fa645fe4367d3d4b0e61d030005ebc82a3b",
    "AudioFrameMetadata.kt": "e2a84d907da6ff0fa75a12a96e65f35d96132d4fed739dd99fee92f322aca66c",
    "SoftwareAgcTest.kt": "48c6cdda9390f1cf9bf822fdf3434f8f6ff43068eca55ff1bda19b2a9a185068",
    "OrderedUplinkBufferTest.kt": "773ab4bdc72facab0ccdfd8e820ef412a0b144c575a9b68f03d0deda8c023d95",
    "WakeHandoffBufferTest.kt": "1ae80ff68757f5f26928461a3de9ce1c289c63955244fc6c45899542c6ece269",
    "AgcReplayCli.kt": "c52affebb40aefde104dd9a2d9e629ac69a3a20ea04b7e683f71f458c052db5c",
    "AgcReplayCliTest.kt": "8e5849f6d9a93fee30329c64aa702f34ff52f37de063a156755cd93bf39e8be8",
}
TARGET_CLASSES = [
    "com.deskpet.eyes.voice.AgcReplayCliTest",
    "com.deskpet.eyes.voice.OrderedUplinkBufferTest",
    "com.deskpet.eyes.voice.SoftwareAgcTest",
    "com.deskpet.eyes.voice.WakeHandoffBufferTest",
]
PREEXISTING_FAILURE = (
    "Tests run: 68,  Failures: 1",
    "AudioTimingTest",
    "IllegalArgumentException: total=480 remaining=300",
)


def digest(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def old_path(name: str) -> Path:
    source_set = "main" if name in PRODUCTION else "test"
    return ROOT / "app" / "src" / source_set / "java" / PACKAGE / name


def new_path(name: str) -> Path:
    source_set = "main" if name in PRODUCTION else "test"
    return ROOT / "modules" / "audio" / "src" / source_set / "java" / PACKAGE / name


def module_present() -> bool:
    return (ROOT / "modules" / "audio" / "build.gradle").is_file()


def verify_files(module: bool) -> list[str]:
    errors = []
    for name, expected in EXPECTED_SHA256.items():
        current = new_path(name) if module else old_path(name)
        other = old_path(name) if module else new_path(name)
        if not current.is_file():
            errors.append(f"missing:{current.relative_to(ROOT)}")
            continue
        actual = digest(current)
        if actual != expected:
            errors.append(f"content_changed:{current.relative_to(ROOT)}:{actual}")
        if other.exists():
            errors.append(f"duplicate_or_stale:{other.relative_to(ROOT)}")
    return errors


def verify_module_configuration() -> list[str]:
    errors = []
    required_text = {
        ROOT / "settings.gradle": ["include ':modules:audio'", "kotlin-gradle-plugin"],
        ROOT / "build.gradle": ["org.jetbrains.kotlin.jvm", "1.9.22"],
        ROOT / "app" / "build.gradle": ["implementation project(':modules:audio')"],
        ROOT / "modules" / "audio" / "build.gradle": ["org.jetbrains.kotlin.jvm", "VERSION_17", "junit:junit:4.13.2"],
        ROOT / "tools" / "p107_agc_replay.py": ["modules/audio/src/main/java/com/deskpet/eyes/voice/SoftwareAgc.kt"],
        ROOT / "tools" / "p107_review_package.py": ["modules/audio/src/main/java/com/deskpet/eyes/voice/SoftwareAgc.kt"],
    }
    for path, needles in required_text.items():
        text = path.read_text(encoding="utf-8") if path.is_file() else ""
        for needle in needles:
            if needle not in text:
                errors.append(f"config_missing:{path.relative_to(ROOT)}:{needle}")
    sys.path.insert(0, str(TOOLS))
    import dev  # noqa: E402

    if "modules" not in dev.SOURCE_ROOTS:
        errors.append("config_missing:tools/dev.py:SOURCE_ROOTS modules")
    for name in PRODUCTION:
        text = new_path(name).read_text(encoding="utf-8")
        if "import android." in text or "import androidx." in text:
            errors.append(f"android_dependency:{new_path(name).relative_to(ROOT)}")
    module_gradle = (ROOT / "modules" / "audio" / "build.gradle").read_text(encoding="utf-8")
    if "project(':app')" in module_gradle or 'project(":app")' in module_gradle:
        errors.append("forbidden_dependency:modules/audio->app")
    return errors


def run(command: list[str]) -> tuple[int, str]:
    result = subprocess.run(command, cwd=ROOT, text=True, capture_output=True, errors="replace")
    output = (result.stdout or "") + (result.stderr or "")
    print(output, end="" if output.endswith("\n") else "\n")
    return result.returncode, output


def verify_full_jvm_suite() -> bool:
    code, output = run([sys.executable, "tools/run_jvm_tests.py"])
    if code == 0 and "OK (68 tests)" in output:
        print("R2_FULL_JVM_PASS: 68/68；原 AudioTiming 基线失败已不存在")
    elif code == 1 and all(marker in output for marker in PREEXISTING_FAILURE):
        print("PRE_EXISTING_FAILURE_UNCHANGED: AudioTimingTest total=480 remaining=300；不计为 R2 通过项")
    else:
        print(f"R2_BEHAVIOR_REGRESSION: unexpected JVM result exit={code}")
        return False
    report = json.loads((ROOT / "tools" / "output" / "raw" / "jvm_tests.json").read_text(encoding="utf-8"))
    classes = report.get("classes", [])
    if len(classes) != 12 or any(name not in classes for name in TARGET_CLASSES):
        print(f"R2_TEST_DISCOVERY_FAILURE: {classes}")
        return False
    return True


def verify_independent_module_tests() -> bool:
    code, _ = run([
        str(ROOT / "gradlew.bat"), ":modules:audio:compileTestKotlin", "-Pkotlin.incremental=false",
        "--offline", "--console=plain",
    ])
    if code != 0:
        print(f"R2_INDEPENDENT_COMPILE_FAILURE: exit={code}")
        return False
    sys.path.insert(0, str(TOOLS))
    from run_jvm_tests import jar  # noqa: E402

    gradle_home = Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle")))
    java_home = Path(os.environ.get("JAVA_HOME", str(Path.home() / ".jdks" / "temurin-17")))
    java = java_home / "bin" / "java.exe"
    if not java.exists():
        java = Path(os.environ.get("LOCALAPPDATA", "")) / "Temp" / "android-build" / "jdk" / "jdk-17.0.21.1+2" / "bin" / "java.exe"
    audio = ROOT / "modules" / "audio"
    entries = [
        audio / "build" / "classes" / "kotlin" / "main",
        audio / "build" / "classes" / "kotlin" / "test",
        jar(gradle_home, "junit", "junit", "4.13.2"),
        jar(gradle_home, "org.hamcrest", "hamcrest-core", "1.3"),
        jar(gradle_home, "org.jetbrains.kotlin", "kotlin-stdlib", "1.9.22"),
    ]
    code, output = run([
        str(java), "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join(map(str, entries)),
        "org.junit.runner.JUnitCore", *TARGET_CLASSES,
    ])
    if code != 0 or "OK (23 tests)" not in output:
        print(f"R2_INDEPENDENT_DIRECT_JDK_FAILURE: exit={code}")
        return False
    print("R2_INDEPENDENT_MODULE_TEST_PASS: module-only classpath, direct JDK 23/23")
    return True


def audio_artifacts(root: Path) -> dict[str, str]:
    return {
        path.relative_to(root).as_posix(): digest(path)
        for path in root.rglob("*")
        if path.is_file() and (path.suffix == ".wav" or path.name.endswith("_frames.csv"))
    }


def replay_smoke() -> int:
    module = module_present()
    errors = verify_files(module)
    if errors:
        print("R2_REPLAY_LAYOUT_FAILURE: " + ";".join(errors))
        return 2
    sys.path.insert(0, str(TOOLS))
    import p107_agc_replay as replay  # noqa: E402

    rows = replay.read_csv(replay.SELECTION)
    if not rows:
        print("R2_REPLAY_BASELINE_MISSING: empty selection")
        return 2
    destination = EVIDENCE / "agc_replay_smoke" / ("module" if module else "app_baseline")
    destination.mkdir(parents=True, exist_ok=True)
    summaries = replay.replay(rows[:1], destination, force=True)
    if len(summaries) != len(replay.VARIANTS):
        print(f"R2_REPLAY_FAILURE: variants={len(summaries)}")
        return 1
    artifacts = audio_artifacts(destination)
    if not artifacts:
        print("R2_REPLAY_FAILURE: no audio/frame artifacts")
        return 1
    comparison = None
    if module:
        baseline_artifacts = audio_artifacts(APP_BASELINE)
        comparison = bool(baseline_artifacts) and baseline_artifacts == artifacts
        if not comparison:
            print("R2_REPLAY_BEHAVIOR_DIFF: module output differs from attempt-1 app baseline")
            return 1
    report = {
        "ok": True,
        "layout": "modules/audio" if module else "app_baseline",
        "cases": 1,
        "variants": len(summaries),
        "audio_and_frame_files": len(artifacts),
        "before_after_byte_exact": comparison,
        "baseline": str(APP_BASELINE) if module else None,
        "cloud_calls": False,
        "asr": "NOT_TESTED",
        "destination": str(destination),
    }
    (destination / "r2_replay_smoke.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print("R2_AGC_REPLAY_PASS: " + json.dumps(report, ensure_ascii=False))
    return 0


def main() -> int:
    if "--replay-smoke" in sys.argv[1:]:
        return replay_smoke()
    module = module_present()
    errors = verify_files(module)
    if module:
        errors += verify_module_configuration()
    if errors:
        print("R2_AUDIO_CORE_INVARIANT_FAILURE: " + ";".join(errors))
        return 2
    if module and not verify_independent_module_tests():
        return 1
    if not verify_full_jvm_suite():
        return 1
    if not module:
        print("R2_AUDIO_CORE_OWNERSHIP_MISSING: four production implementations and five tests/CLI remain in app; independent module absent")
        return 20
    print("R2_AUDIO_CORE_OWNERSHIP_PASS: independent compile + module-only direct JDK + app reuse + unchanged content")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
