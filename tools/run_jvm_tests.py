#!/usr/bin/env python3
"""编译并直接运行 JVM JUnit；绕过 Gradle worker 对中文项目路径的类加载问题。"""
import argparse
import json
import os
from pathlib import Path
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "app"
AUDIO = ROOT / "modules" / "audio"


def jar(gradle: Path, group: str, name: str, version: str) -> Path:
    base = gradle / "caches" / "modules-2" / "files-2.1" / group / name / version
    matches = sorted(base.glob(f"**/{name}-{version}.jar"))
    if not matches:
        raise RuntimeError(f"缺少测试依赖 {group}:{name}:{version}")
    return matches[0]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--no-build", action="store_true")
    parser.add_argument("classes", nargs="*")
    args = parser.parse_args()
    gradle_home = Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle")))
    java_home = Path(os.environ.get("JAVA_HOME", str(Path.home() / ".jdks" / "temurin-17")))
    java = java_home / "bin" / "java.exe"
    if not java.exists():
        java = Path(os.environ.get("LOCALAPPDATA", "")) / "Temp" / "android-build" / "jdk" / "jdk-17.0.21.1+2" / "bin" / "java.exe"
    if not java.exists():
        raise RuntimeError("未找到 JDK17；先运行 python tools/check_environment.py")
    if not args.no_build:
        command = [
            str(ROOT / "gradlew.bat"), "compileDebugUnitTestKotlin", ":modules:audio:compileTestKotlin",
            "-Pabi=arm64-v8a", "-Pkotlin.incremental=false", "-Pkotlin.compiler.execution.strategy=in-process",
            "--offline", "--console=plain",
        ]
        built = subprocess.run(command, cwd=ROOT)
        if built.returncode:
            return built.returncode
    test_root = APP / "build" / "tmp" / "kotlin-classes" / "debugUnitTest"
    audio_test_root = AUDIO / "build" / "classes" / "kotlin" / "test"
    classes = args.classes or sorted({
        str(path.relative_to(test_root)).replace(os.sep, ".")[:-6]
        for test_root in (test_root, audio_test_root)
        for path in test_root.glob("**/*Test.class") if "$" not in path.name
    })
    if not classes:
        raise RuntimeError("没有可运行的 JVM 测试类")
    sdk = Path(os.environ.get("ANDROID_HOME", str(Path(os.environ.get("LOCALAPPDATA", "")) / "Android" / "Sdk")))
    entries = [
        APP / "build" / "tmp" / "kotlin-classes" / "debug",
        APP / "build" / "intermediates" / "javac" / "debug" / "classes",
        test_root,
        AUDIO / "build" / "classes" / "kotlin" / "main",
        audio_test_root,
        sdk / "platforms" / "android-34" / "android.jar",
        jar(gradle_home, "junit", "junit", "4.13.2"),
        jar(gradle_home, "org.hamcrest", "hamcrest-core", "1.3"),
        jar(gradle_home, "org.jetbrains.kotlin", "kotlin-stdlib", "1.9.22"),
    ]
    command = [str(java), "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join(map(str, entries)), "org.junit.runner.JUnitCore", *classes]
    result = subprocess.run(command, cwd=ROOT)
    output_dir = ROOT / "tools" / "output" / "raw"
    output_dir.mkdir(parents=True, exist_ok=True)
    report = {"ok": result.returncode == 0, "classes": classes, "runner": "direct_jdk_junit", "returncode": result.returncode}
    (output_dir / "jvm_tests.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False))
    return result.returncode


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Exception as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        sys.exit(2)
