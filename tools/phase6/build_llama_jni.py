"""Phase 6.5.4: build slim arm64-v8a llama.cpp JNI library (libllama_jni.so).

- Reuses SDK NDK + CMake (installed under Android SDK).
- Uses local shallow clone of llama.cpp at tag b13665 under build/third_party/llama.cpp.
- Produces one static-linked JNI library copied into app/src/main/jniLibs/arm64-v8a/.
- Model file stays outside APK.

Usage: python tools/phase6/build_llama_jni.py [--clean]
"""
import os
import shutil
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
CPP_DIR = os.path.join(ROOT, "app", "src", "main", "cpp")
JNI_OUT = os.path.join(ROOT, "app", "src", "main", "jniLibs", "arm64-v8a", "libllama_jni.so")
# Use an ASCII-only cache path: llama.cpp unity-build generated sources embed absolute paths,
# and clang on Windows cannot reliably include non-ASCII workspace paths from generated unity files.
TMP_ROOT = os.environ.get("TEMP") or os.environ.get("TMP") or r"C:\Temp"
LLAMA_DIR = os.path.join(TMP_ROOT, "deskpet_llama_b13665")
BUILD_DIR = os.path.join(TMP_ROOT, "deskpet_llama_jni_build")
SDK = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or r"C:\Users\admin\AppData\Local\Android\Sdk"
NDK = os.path.join(SDK, "ndk", "26.1.10909125")
CMAKE = os.path.join(SDK, "cmake", "3.22.1", "bin", "cmake.exe")
NINJA = os.path.join(SDK, "cmake", "3.22.1", "bin", "ninja.exe")
LLAMA_TAG = "b13665"
LLAMA_URL = "https://github.com/ggml-org/llama.cpp.git"


def run(cmd, cwd=None, timeout=1800):
    print("RUN", " ".join(cmd), flush=True)
    r = subprocess.run(cmd, cwd=cwd, timeout=timeout)
    if r.returncode != 0:
        raise SystemExit(f"command failed exit={r.returncode}: {cmd[0]}")


def ensure_llama():
    if os.path.exists(os.path.join(LLAMA_DIR, "CMakeLists.txt")):
        return
    os.makedirs(os.path.dirname(LLAMA_DIR), exist_ok=True)
    run(["git", "clone", "--depth", "1", "--branch", LLAMA_TAG, LLAMA_URL, LLAMA_DIR], timeout=1200)


def main():
    clean = "--clean" in sys.argv
    if not os.path.exists(os.path.join(NDK, "build", "cmake", "android.toolchain.cmake")):
        raise SystemExit(f"NDK not found at {NDK}")
    if not os.path.exists(CMAKE):
        raise SystemExit(f"CMake not found at {CMAKE}")
    ensure_llama()
    if clean and os.path.exists(BUILD_DIR):
        shutil.rmtree(BUILD_DIR)
    os.makedirs(BUILD_DIR, exist_ok=True)
    t0 = time.time()
    run([
        CMAKE, "-G", "Ninja",
        f"-DCMAKE_MAKE_PROGRAM={NINJA}",
        f"-DCMAKE_TOOLCHAIN_FILE={os.path.join(NDK, 'build', 'cmake', 'android.toolchain.cmake')}",
        "-DANDROID_ABI=arm64-v8a",
        "-DANDROID_PLATFORM=android-28",
        "-DCMAKE_BUILD_TYPE=Release",
        f"-DLLAMA_SRC={LLAMA_DIR}",
        "-S", CPP_DIR, "-B", BUILD_DIR,
    ])
    run([CMAKE, "--build", BUILD_DIR, "--target", "llama_jni", "-j", "8"], timeout=2400)
    built = os.path.join(BUILD_DIR, "out", "libllama_jni.so")
    if not os.path.exists(built):
        raise SystemExit(f"built library missing: {built}")
    os.makedirs(os.path.dirname(JNI_OUT), exist_ok=True)
    shutil.copy2(built, JNI_OUT)
    strip = os.path.join(NDK, "toolchains", "llvm", "prebuilt", "windows-x86_64", "bin", "llvm-strip.exe")
    if os.path.exists(strip):
        run([strip, "--strip-unneeded", JNI_OUT])
    size = os.path.getsize(JNI_OUT)
    print(f"PASS libllama_jni.so copied ({size/1024/1024:.2f} MB) in {time.time()-t0:.1f}s -> {JNI_OUT}")


if __name__ == "__main__":
    main()
