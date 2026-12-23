# -*- coding: utf-8 -*-
"""Phase 4.12 独立 Benchmark 自动化驱动（ADB + vivo 真机）。

用法：
  python tools/phase412_bench.py install
  python tools/phase412_bench.py push {ort|sherpa|all}
  python tools/phase412_bench.py run <ort|sherpa> <task> <local_spec.json> [--timeout 600] [--tag name]
  python tools/phase412_bench.py pull-spec <name>   # 仅拉取结果（配合后台运行）
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import common  # noqa: E402

BENCH_DIR = os.path.join(ROOT, "bench")
MODELS_DIR = os.path.join(BENCH_DIR, "models")
RESULTS_DIR = os.path.join(ROOT, "artifacts", "phase4_12", "results")
VIVO_HINT = "10AD141NKB0011G"

PKG = {"ort": "com.deskpet.bench.ort", "sherpa": "com.deskpet.bench.sherpa"}
APK = {
    "ort": os.path.join(BENCH_DIR, "app", "build", "outputs", "apk", "ort", "debug", "app-ort-arm64-v8a-debug.apk"),
    "sherpa": os.path.join(BENCH_DIR, "app", "build", "outputs", "apk", "sherpa", "debug", "app-sherpa-arm64-v8a-debug.apk"),
}


def adb_serial():
    adb = common.find_adb()
    devices, _ = common.list_devices(adb)
    for s, st in devices:
        if s == VIVO_HINT and st == "device":
            return adb, s
    for s, st in devices:
        if not common.is_wsa_serial(s) and st == "device":
            return adb, s
    raise SystemExit("vivo 设备不在线")


def adb_run(adb, serial, args, timeout=120, check=False):
    code, out, err = common.run([adb, "-s", serial] + args, timeout=timeout)
    if check and code != 0:
        raise SystemExit(f"adb failed {code}: {out}\n{err}")
    return code, out, err


def work_dir(pkg):
    return f"/sdcard/Android/data/{pkg}/files/bench"


def ensure_dir(adb, serial, path):
    adb_run(adb, serial, ["shell", "mkdir", "-p", path])


def _confirm_vivo_dialog(adb, serial):
    _, act, _ = adb_run(adb, serial, ["shell", "dumpsys", "activity", "activities"], timeout=20)
    if "PackageInterceptActivity" not in act:
        return False
    for _ in range(3):
        adb_run(adb, serial, ["shell", "uiautomator", "dump", "/sdcard/ui.xml"], timeout=20)
        _, xml, _ = adb_run(adb, serial, ["shell", "cat", "/sdcard/ui.xml"], timeout=20)
        for label in ("继续安装", "仍然安装", "安装"):
            m = re.search(r'text="' + label + r'"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', xml)
            if m:
                x = (int(m.group(1)) + int(m.group(3))) // 2
                y = (int(m.group(2)) + int(m.group(4))) // 2
                adb_run(adb, serial, ["shell", "input", "tap", str(x), str(y)], timeout=20)
                print(f"已自动点击 vivo 安装确认「{label}」({x},{y})", flush=True)
                return True
        time.sleep(1)
    return False


def install(flavors):
    adb, serial = adb_serial()
    for fl in flavors:
        apk = APK[fl]
        if not os.path.exists(apk):
            raise SystemExit(f"APK 不存在: {apk}")
        proc = subprocess.Popen([adb, "-s", serial, "install", "-r", "-t", apk],
                                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace")
        clicked = 0
        deadline = time.time() + 300
        while proc.poll() is None and time.time() < deadline:
            if _confirm_vivo_dialog(adb, serial):
                clicked += 1
            time.sleep(1.5)
        if proc.poll() is None:
            proc.kill()
            _, pkgs, _ = adb_run(adb, serial, ["shell", "pm", "list", "packages", PKG[fl]], timeout=30)
            if PKG[fl] in pkgs:
                print(fl, "install OK (adb 超时但包已存在)", flush=True)
                continue
            print(fl, "install TIMEOUT")
            raise SystemExit(4)
        out = proc.stdout.read() if proc.stdout else ""
        print(fl, "install", "OK" if "Success" in out else "FAIL", out.strip()[-160:], f"dialog={clicked}", flush=True)
        if "Success" not in out:
            raise SystemExit(4)


STAGE = "/data/local/tmp/bench_stage"


def app_copy(adb, serial, pkg, local, remote_rel):
    """先 push 到 /data/local/tmp，再用 run-as 拷入应用内部目录（Android 16 下 shell 创建的
    external files 文件对应用不可见，内部目录由应用自身 UID 拥有，读写可靠）。"""
    stage = f"{STAGE}/{pkg}/{remote_rel}"
    adb_run(adb, serial, ["shell", "mkdir", "-p", os.path.dirname(stage)], timeout=60)
    code, out, err = adb_run(adb, serial, ["push", local, stage], timeout=600)
    if code != 0:
        print("stage push fail", local, out[:200], err[:200])
        return False
    parent = os.path.dirname(remote_rel)
    cmd = f"run-as {pkg} sh -c 'mkdir -p files/bench/{parent} && cp {stage} files/bench/{remote_rel}'"
    code, out, err = adb_run(adb, serial, ["shell", cmd], timeout=300)
    if code != 0:
        print("run-as copy fail", remote_rel, out[:200], err[:200])
        return False
    return True


def push_spec(adb, serial, pkg, local_path, spec_name):
    return app_copy(adb, serial, pkg, local_path, spec_name)


def push_models(which):
    adb, serial = adb_serial()
    ok = True
    if which in ("ort", "all"):
        pkg = PKG["ort"]
        for rel, local in [
            ("models/bge-small-zh-v1.5/model_quantized.onnx", os.path.join(MODELS_DIR, "bge-small-zh-v1.5", "model_quantized.onnx")),
            ("models/bge-small-zh-v1.5/vocab.txt", os.path.join(MODELS_DIR, "bge-small-zh-v1.5", "vocab.txt")),
            ("models/smart-turn/smart-turn-v3.2-cpu.onnx", os.path.join(MODELS_DIR, "smart-turn", "smart-turn-v3.2-cpu.onnx")),
            ("models/smart-turn/mel_filters.bin", os.path.join(MODELS_DIR, "smart-turn", "mel_filters.bin")),
        ]:
            ok &= app_copy(adb, serial, pkg, local, rel)
    if which in ("sherpa", "all"):
        pkg = PKG["sherpa"]
        asr_dir = os.path.join(MODELS_DIR, "sherpa", "asr_zh_14m", "sherpa-onnx-streaming-zipformer-zh-14M-2023-02-23")
        for f in ["encoder-epoch-99-avg-1.int8.onnx", "decoder-epoch-99-avg-1.int8.onnx",
                  "joiner-epoch-99-avg-1.int8.onnx", "tokens.txt"]:
            ok &= app_copy(adb, serial, pkg, os.path.join(asr_dir, f), f"models/asr/{f}")
        tts_dir = os.path.join(MODELS_DIR, "sherpa", "tts_zh_icefall", "vits-icefall-zh-aishell3")
        for f in os.listdir(tts_dir):
            p = os.path.join(tts_dir, f)
            if os.path.isfile(p):
                ok &= app_copy(adb, serial, pkg, p, f"models/tts/{f}")
        for rel, local in [
            ("models/speaker_campplus_zh_en.onnx", os.path.join(MODELS_DIR, "sherpa", "speaker_campplus_zh_en.onnx")),
            ("models/silero_vad_v5.onnx", os.path.join(MODELS_DIR, "sherpa", "silero_vad_v5.onnx")),
            ("models/silero_vad.onnx", os.path.join(MODELS_DIR, "sherpa", "silero_vad.onnx")),
        ]:
            ok &= app_copy(adb, serial, pkg, local, rel)
    print("push", which, "OK" if ok else "HAS_FAILURES", flush=True)
    return 0 if ok else 1


def device_metrics(adb, serial):
    _, out, _ = adb_run(adb, serial, ["shell", "dumpsys battery"])
    m = {}
    for k, pat in [("level", r"level: (\d+)"), ("temp_c", r"temperature: (\d+)"), ("voltage", r"voltage: (\d+)")]:
        mm = re.search(pat, out)
        if mm:
            v = int(mm.group(1))
            m[k] = v / 10.0 if k == "temp_c" else v
    _, out2, _ = adb_run(adb, serial, ["shell", "dumpsys thermalservice"])
    temps = [float(x) / 10.0 for x in re.findall(r"Temperature=\{\s*mValue=([\-\d\.]+)", out2)]
    if temps:
        m["thermal_max_c"] = max(temps)
        m["thermal_vals"] = temps
    return m


def run_task(flavor, task, spec_path, timeout=600, tag=None, poll=True):
    adb, serial = adb_serial()
    pkg = PKG[flavor]
    wdir = work_dir(pkg)
    ensure_dir(adb, serial, wdir)
    spec = json.load(open(spec_path, encoding="utf-8-sig"))
    # 规格中相对路径基于 bench 工作目录；推送到应用内部目录
    spec_name = os.path.basename(spec_path)
    if not push_spec(adb, serial, pkg, spec_path, spec_name):
        raise SystemExit("push spec failed")
    # 清空旧结果（应用内部存储，经 run-as 访问，debuggable 包可用）
    adb_run(adb, serial, ["shell", f"run-as {pkg} sh -c 'rm -f files/bench/result_{task}.json files/bench/progress_{task}.json'"], timeout=30)
    before = device_metrics(adb, serial)
    t0 = time.time()
    # 用前台 Activity 运行任务：vivo 会冻结后台进程（含前台服务），可见 Activity 不会被冻结
    code, out, err = adb_run(
        adb, serial,
        ["shell", "am", "start", "-n", f"{pkg}/com.deskpet.bench.BenchActivity",
         "--es", "task", task, "--es", "spec", spec_name],
        timeout=60,
    )
    print(f"[{time.strftime('%H:%M:%S')}] start {flavor}/{task} spec={spec_name} rc={code}", flush=True)
    if not poll:
        return None
    last_prog = ""
    while time.time() - t0 < timeout:
        _, po, _ = adb_run(adb, serial, ["shell", f"run-as {pkg} cat files/bench/progress_{task}.json 2>/dev/null"], timeout=30)
        if po.strip() and po.strip() != last_prog:
            try:
                last_prog = po.strip()
                print(f"  progress {json.loads(last_prog).get('msg')}", flush=True)
            except Exception:
                pass
        _, ro, _ = adb_run(adb, serial, ["shell", f"run-as {pkg} cat files/bench/result_{task}.json 2>/dev/null"], timeout=30)
        if ro.strip().startswith("{"):
            after = device_metrics(adb, serial)
            os.makedirs(RESULTS_DIR, exist_ok=True)
            stamp = time.strftime("%Y%m%d_%H%M%S")
            name = f"{flavor}_{task}{('_' + tag) if tag else ''}_{stamp}.json"
            local = os.path.join(RESULTS_DIR, name)
            try:
                result = json.loads(ro)
            except Exception as e:
                print("result json parse error", e, ro[:300])
                return None
            result["_meta"] = {
                "flavor": flavor, "task": task, "spec": spec, "spec_name": spec_name,
                "wall_s": round(time.time() - t0, 1), "device_before": before, "device_after": after,
                "tag": tag, "result_file": local,
            }
            json.dump(result, open(local, "w", encoding="utf-8"), ensure_ascii=False, indent=2)
            print(f"[{time.strftime('%H:%M:%S')}] done ok={result.get('ok')} wall={time.time()-t0:.1f}s -> {name}", flush=True)
            return local
        time.sleep(1.0)
    print("TIMEOUT waiting result", flavor, task, flush=True)
    return None


def push_file(flavor, local, remote_rel):
    adb, serial = adb_serial()
    ok = app_copy(adb, serial, PKG[flavor], local, remote_rel)
    print("push_file", flavor, remote_rel, "OK" if ok else "FAIL")
    return 0 if ok else 1


def pull_file(flavor, remote_rel, local):
    adb, serial = adb_serial()
    pkg = PKG[flavor]
    os.makedirs(os.path.dirname(os.path.abspath(local)), exist_ok=True)
    with open(local, "wb") as f:
        p = subprocess.run([adb, "-s", serial, "exec-out", "run-as", pkg, "cat", f"files/bench/{remote_rel}"],
                           stdout=f, stderr=subprocess.PIPE, timeout=600)
    print("pull_file", flavor, remote_rel, "OK" if p.returncode == 0 and os.path.getsize(local) > 0 else "FAIL",
          os.path.getsize(local) if os.path.exists(local) else 0)
    return 0 if p.returncode == 0 and os.path.getsize(local) > 0 else 1


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd")
    sub.add_parser("install").add_argument("--flavors", default="sherpa,ort")
    p_push = sub.add_parser("push")
    p_push.add_argument("which", choices=["ort", "sherpa", "all"])
    p_run = sub.add_parser("run")
    p_run.add_argument("flavor", choices=["ort", "sherpa"])
    p_run.add_argument("task")
    p_run.add_argument("spec")
    p_run.add_argument("--timeout", type=int, default=600)
    p_run.add_argument("--tag", default=None)
    p_run.add_argument("--no-poll", action="store_true")
    p_pf = sub.add_parser("pushfile")
    p_pf.add_argument("flavor", choices=["ort", "sherpa"])
    p_pf.add_argument("local")
    p_pf.add_argument("remote_rel")
    p_pull = sub.add_parser("pullfile")
    p_pull.add_argument("flavor", choices=["ort", "sherpa"])
    p_pull.add_argument("remote_rel")
    p_pull.add_argument("local")
    p_metrics = sub.add_parser("metrics")
    args = ap.parse_args()
    if args.cmd == "install":
        install([x.strip() for x in args.flavors.split(",") if x.strip()])
    elif args.cmd == "push":
        sys.exit(push_models(args.which))
    elif args.cmd == "run":
        run_task(args.flavor, args.task, args.spec, timeout=args.timeout, tag=args.tag, poll=not args.no_poll)
    elif args.cmd == "pushfile":
        sys.exit(push_file(args.flavor, args.local, args.remote_rel))
    elif args.cmd == "pullfile":
        sys.exit(pull_file(args.flavor, args.remote_rel, args.local))
    elif args.cmd == "metrics":
        adb, serial = adb_serial()
        print(json.dumps(device_metrics(adb, serial), ensure_ascii=False))
    else:
        ap.print_help()


if __name__ == "__main__":
    main()
