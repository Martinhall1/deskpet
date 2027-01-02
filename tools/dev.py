#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Phase 5.DEV 统一开发入口（真机优先、增量构建、增量部署、分级测试、日志与调参）。

用法：
  python tools/dev.py gate start WF-1 --attempt 1
  python tools/dev.py gate red|local|verdict WF-1 --attempt 1
  python tools/dev.py status                 # 设备/应用/APK/源码摘要/上次构建部署
  python tools/dev.py --task WF-1 --attempt 1 build [--force]
  python tools/dev.py deploy [--force]       # APK 未变化且已安装同一份则跳过
  python tools/dev.py quick [--test speaker] # 构建+部署（+可选 L1 测试），日常最常用
  python tools/dev.py test speaker|household|memory|persona|smoke
  python tools/dev.py smoke
  python tools/dev.py regression             # smoke + speaker + household（vivo 下自动只读）
  python tools/dev.py logs [--follow] [--crash] [--lines 200]
  python tools/dev.py config list|get <k>|set <k> <v>|reset [k]|export|import <json>
  python tools/dev.py perf                   # 实测 ADB/日志/安装/构建耗时

设计原则：
- 默认目标 vivo（长期连接），默认只编 arm64-v8a；WSA 仅显式 --target wsa 时使用。
- 源码摘要 + APK 摘要 + 设备安装状态三重校验，避免旧 APK 误装。
- 真实数据保护：vivo 上默认只读测试；破坏性测试仅允许 --target wsa --allow-destructive。
- 退出码：0 成功 / 1 参数错误 / 2 无设备 / 3 依赖缺失 / 4 执行失败。
"""
import argparse
import hashlib
import json
import os
import statistics
import subprocess
import sys
import time
from pathlib import Path

TOOLS = Path(__file__).resolve().parent
ROOT = TOOLS.parent
sys.path.insert(0, str(TOOLS))
from common import find_adb, list_devices, require_target, run, save_raw  # noqa: E402
from task_gate import GateError, TaskGate, main as task_gate_main  # noqa: E402

PKG = "com.deskpet.eyes"
STATE_DIR = ROOT / ".dev"
STATE_FILE = STATE_DIR / "state.json"
APK_DIRS = [
    ROOT / "app/build/outputs/apk/debug",
    ROOT / "app/build/outputs/apk/release",
]
SOURCE_ROOTS = [
    "app/src", "app/libs", "app/build.gradle", "build.gradle",
    "settings.gradle", "gradle.properties", "modules",
]


# ---------------- 状态与摘要 ----------------

def load_state():
    try:
        return json.loads(STATE_FILE.read_text(encoding="utf-8"))
    except Exception:
        return {}


def save_state(state):
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    STATE_FILE.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")


def source_digest():
    """源码指纹：文件路径+大小+mtime，避免每次读几十 MB 模型文件。"""
    h = hashlib.sha1()
    for rel in SOURCE_ROOTS:
        p = ROOT / rel
        if p.is_file():
            st = p.stat()
            h.update(f"{rel}|{st.st_size}|{st.st_mtime_ns}\n".encode())
        elif p.is_dir():
            for f in sorted(p.rglob("*")):
                if f.is_file() and not (rel == "modules" and "build" in f.relative_to(p).parts):
                    st = f.stat()
                    h.update(f"{f.relative_to(ROOT).as_posix()}|{st.st_size}|{st.st_mtime_ns}\n".encode())
    return h.hexdigest()


def sha1_file(path, limit=None):
    h = hashlib.sha1()
    with open(path, "rb") as fh:
        while True:
            chunk = fh.read(1024 * 1024)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def find_apk(release=False):
    order = APK_DIRS[::-1] if release else APK_DIRS
    for d in order:
        if not d.exists():
            continue
        apks = sorted(d.glob("*.apk"))
        if apks:
            return max(apks, key=lambda p: p.stat().st_mtime)
    return None


# ---------------- 设备 ----------------

def ensure_device(args):
    """解析目标设备；掉线时自动重连一次，绝不切换到其他设备。"""
    target = "vivo" if args.target == "auto" else args.target
    try:
        return require_target(target, getattr(args, "serial", None))
    except SystemExit:
        adb = find_adb()
        run([adb, "reconnect", "offline"], timeout=10)
        run([adb, "kill-server"], timeout=10)
        run([adb, "start-server"], timeout=20)
        time.sleep(2)
        return require_target(target, getattr(args, "serial", None))


def device_info(adb, serial):
    info = {"serial": serial}
    code, out, _ = run([adb, "-s", serial, "shell", "getprop", "ro.product.cpu.abi"], timeout=15)
    info["abi"] = (out or "").strip()
    code, out, _ = run([adb, "-s", serial, "shell", "pm", "path", PKG], timeout=20)
    info["installed"] = "package:" in (out or "")
    if info["installed"]:
        _, dump, _ = run([adb, "-s", serial, "shell", "dumpsys", "package", PKG], timeout=30)
        for key in ("versionName", "versionCode", "lastUpdateTime"):
            for line in (dump or "").splitlines():
                if key in line:
                    info[key] = line.strip()
                    break
    _, fg, _ = run([adb, "-s", serial, "shell", "dumpsys", "activity", "activities"], timeout=20)
    info["app_running"] = f"{PKG}/.MainActivity" in (fg or "")
    return info


# ---------------- 子命令 ----------------

def require_task(args, operation):
    task_id = getattr(args, "task", None) or os.environ.get("DESKPET_GATE_TASK")
    if not task_id:
        raise GateError("gate_context_required", "受保护操作需要 --task/--attempt，或由 dev.py gate 启动")
    raw_attempt = os.environ.get("DESKPET_GATE_ATTEMPT") if not getattr(args, "task", None) else None
    attempt = int(raw_attempt) if raw_attempt else args.attempt
    phase = os.environ.get("DESKPET_GATE_PHASE") if os.environ.get("DESKPET_GATE_ACTIVE") == "1" else None
    return TaskGate(ROOT).authorize(task_id, attempt, operation, phase)


def cmd_status(args):
    adb, serial = ensure_device(args)
    st = load_state()
    apk = find_apk()
    digest = source_digest()
    data = {
        "target": args.target,
        "device": device_info(adb, serial),
        "apk": {
            "path": str(apk) if apk else None,
            "size_mb": round(apk.stat().st_size / 1024 / 1024, 1) if apk else None,
            "sha1": sha1_file(apk)[:12] if apk else None,
        },
        "source_digest": digest[:12],
        "last_build": st.get("build"),
        "last_deploy": st.get("deploy"),
        "source_changed": st.get("source_digest") != digest,
    }
    print(json.dumps(data, ensure_ascii=False, indent=2))
    return 0


def cmd_build(args):
    require_task(args, "build")
    digest = source_digest()
    st = load_state()
    apk = find_apk(release=args.release)
    if not args.force and apk and st.get("source_digest") == digest and st.get("build", {}).get("apk") == str(apk):
        print(f"SKIP：源码未变化，复用 {apk.name}（如需强制编译加 --force）")
        return 0
    cmd = [sys.executable, str(TOOLS / "build.py"), "--target", args.target, "--offline"]
    if args.release:
        cmd.append("--release")
    t0 = time.time()
    r = subprocess.run(cmd, cwd=ROOT, text=True, capture_output=True, errors="replace")
    dur = time.time() - t0
    print((r.stdout or "").strip()[-1500:])
    if r.returncode != 0:
        print((r.stderr or "").strip()[-800:])
        return 4
    apk = find_apk(release=args.release)
    if not apk:
        print("FAIL：编译成功但未找到 APK")
        return 4
    st.update({
        "source_digest": digest,
        "build": {
            "at": time.strftime("%Y-%m-%d %H:%M:%S"),
            "duration_s": round(dur, 1),
            "apk": str(apk),
            "apk_sha1": sha1_file(apk),
            "apk_mb": round(apk.stat().st_size / 1024 / 1024, 1),
            "target": args.target,
        },
    })
    save_state(st)
    print(f"PASS：构建完成 {dur:.1f}s，APK {apk.name} {apk.stat().st_size // 1024 // 1024}MB")
    return 0


def cmd_deploy(args):
    require_task(args, "device")
    adb, serial = ensure_device(args)
    apk = find_apk(release=args.release)
    if not apk:
        print("BLOCKED：未找到 APK，请先 dev.py build")
        return 3
    sha = sha1_file(apk)
    st = load_state()
    dep = st.get("deploy", {})
    info = device_info(adb, serial)
    if not args.force and info.get("installed") and dep.get("sha1") == sha and dep.get("serial") == serial:
        print(f"SKIP：设备 {serial} 已安装同一份 APK（{sha[:12]}）")
        return 0
    cmd = [sys.executable, str(TOOLS / "deploy.py"), str(apk), "--target", args.target, "-s", serial]
    t0 = time.time()
    r = subprocess.run(cmd, cwd=ROOT, text=True, capture_output=True, errors="replace")
    dur = time.time() - t0
    print((r.stdout or "").strip()[-1200:])
    if r.returncode != 0:
        print((r.stderr or "").strip()[-800:])
        return 4
    st["deploy"] = {
        "at": time.strftime("%Y-%m-%d %H:%M:%S"),
        "duration_s": round(dur, 1),
        "serial": serial,
        "sha1": sha,
        "apk": str(apk),
    }
    save_state(st)
    print(f"PASS：安装完成 {dur:.1f}s → {serial}")
    # 安装会杀死进程：立即拉起主界面，避免后续调试广播无人接收
    try:
        run([adb, "-s", serial, "shell", "am", "start", "-n", f"{PKG}/.MainActivity"], timeout=30)
        for _ in range(16):
            time.sleep(0.5)
            _, out, _ = run([adb, "-s", serial, "shell", "pidof", PKG], timeout=10)
            if (out or "").strip():
                print(f"PASS：应用已启动 pid={(out or '').strip().split()[0]}")
                break
    except Exception as e:  # noqa: BLE001
        print(f"提示：自动启动应用失败 {e}")
    return 0


def cmd_quick(args):
    rc = cmd_build(args)
    if rc:
        return rc
    return cmd_deploy(args)


def _read_only_test(adb, serial, pairs):
    """只读调试断言（不写入真实记忆/留言/声纹）。"""
    from phase5_tests import debug_cmd, ensure_app
    ensure_app(adb, serial)
    results = []
    for label, cmd in pairs:
        r = debug_cmd(adb, serial, cmd, wait=6)
        results.append((label, r.get("ok") is True, r))
    return results


def cmd_test(args):
    require_task(args, "device")
    module = args.module
    destructive = bool(args.allow_destructive) and args.target == "wsa"
    if args.target == "vivo" and args.allow_destructive:
        print("提示：vivo 为真实数据设备，破坏性步骤（清空/覆盖声纹、写入测试留言）已自动跳过。")
    if module in ("speaker", "household", "all"):
        cmd = [sys.executable, str(TOOLS / "phase5_tests.py"), module, "--target", args.target]
        if args.serial:
            cmd += ["-s", args.serial]
        if destructive:
            cmd.append("--allow-destructive")
        r = subprocess.run(cmd, cwd=ROOT, text=True, capture_output=True, errors="replace")
        print((r.stdout or "").strip()[-4000:])
        if r.returncode != 0:
            print((r.stderr or "").strip()[-800:])
        return r.returncode
    if module == "memory":
        adb, serial = ensure_device(args)
        results = _read_only_test(adb, serial, [("记忆列表", "mem recent"), ("记忆摘要", "mem summary")])
        return _print_results("memory(L1只读)", results)
    if module == "persona":
        adb, serial = ensure_device(args)
        results = _read_only_test(adb, serial, [("人格提示词", "persona prompt")])
        return _print_results("persona(L1只读)", results)
    if module == "smoke":
        return cmd_smoke(args)
    print(f"未知测试模块 {module}（可选 speaker/household/memory/persona/smoke）")
    return 1


def _print_results(name, results):
    ok_all = True
    print(f"\n===== {name} =====")
    for label, ok, detail in results:
        ok_all = ok_all and ok
        print(f"  {'PASS' if ok else 'FAIL'}  {label}" + ("" if ok else "  " + json.dumps(detail, ensure_ascii=False)[:200]))
    print("RESULT:", "PASS" if ok_all else "FAIL")
    return 0 if ok_all else 1


def cmd_smoke(args):
    require_task(args, "device")
    cmd = [sys.executable, str(TOOLS / "run_tests.py"), "--smoke", "--target", args.target]
    if args.serial:
        cmd += ["-s", args.serial]
    if not args.build:
        cmd.append("--no-build")
    if args.skip_install:
        cmd.append("--skip-install")
    r = subprocess.run(cmd, cwd=ROOT, text=True, capture_output=True, errors="replace")
    print((r.stdout or "").strip()[-4000:])
    if r.returncode != 0:
        print((r.stderr or "").strip()[-800:])
    return r.returncode


def cmd_regression(args):
    rc1 = cmd_smoke(argparse.Namespace(
        target=args.target, serial=args.serial, build=False, skip_install=True,
        task=args.task, attempt=args.attempt,
    ))
    base = dict(target=args.target, serial=args.serial, task=args.task, attempt=args.attempt,
                allow_destructive=args.allow_destructive, build=False, skip_install=True)
    rc2 = cmd_test(argparse.Namespace(module="speaker", **base))
    rc3 = cmd_test(argparse.Namespace(module="household", **base))
    return 0 if rc1 == rc2 == rc3 == 0 else 4


def cmd_logs(args):
    adb, serial = ensure_device(args)
    tags = [t.strip() for t in args.tags.split(",") if t.strip()]
    if args.crash:
        tags = ["AndroidRuntime", "ActivityManager", "DeskPetVoice", "DeskPetDebug"]
    cmd = [adb, "-s", serial, "logcat"]
    if not args.follow:
        cmd.append("-d")
        # -t 先截断再 dump，vivo 上比全量 logcat -d 快一个数量级
        cmd += ["-t", str(args.lines)]
    if tags:
        cmd.append("-s")
        cmd += tags
    t0 = time.time()
    if args.follow:
        print(f"跟踪日志 {tags}（Ctrl+C 结束）…")
        try:
            subprocess.run(cmd, timeout=None)
        except KeyboardInterrupt:
            pass
        return 0
    code, out, err = run(cmd, timeout=90)
    lines = (out or "").splitlines()
    if args.crash:
        hits = [l for l in lines if any(k in l for k in ("FATAL EXCEPTION", "ANR in", "Force finishing", "Process: "))]
        lines = hits or lines
    tail = lines[-args.lines:]
    for line in tail:
        print(line[:400])
    raw = save_raw(f"dev_logs_{time.strftime('%Y%m%d_%H%M%S')}.log", out or err or "")
    print(f"\n日志 {len(lines)} 行，显示 {len(tail)} 行，用时 {time.time()-t0:.2f}s，原始: {raw}")
    return 0


def _pct(vals, p):
    if not vals:
        return None
    vals = sorted(vals)
    idx = min(len(vals) - 1, int(round((p / 100.0) * (len(vals) - 1))))
    return vals[idx]


def cmd_perf(args):
    adb, serial = ensure_device(args)
    out = {"device": serial, "samples": {}}

    def measure(name, fn, n=5):
        vals = []
        for _ in range(n):
            t0 = time.time()
            try:
                fn()
            except Exception:
                pass
            vals.append((time.time() - t0) * 1000)
        out["samples"][name] = {
            "n": len(vals),
            "avg_ms": round(statistics.mean(vals), 1),
            "p50_ms": round(_pct(vals, 50), 1),
            "p95_ms": round(_pct(vals, 95), 1),
        }

    measure("adb_shell_echo", lambda: run([adb, "-s", serial, "shell", "echo", "ok"], timeout=20))
    measure("pm_path", lambda: run([adb, "-s", serial, "shell", "pm", "path", PKG], timeout=20))
    measure("logcat_snapshot", lambda: run([adb, "-s", serial, "logcat", "-d", "-t", "200", "-s", "DeskPetVoice"], timeout=30), n=3)
    st = load_state()
    out["build"] = st.get("build")
    out["deploy"] = st.get("deploy")
    apk = find_apk()
    out["apk_mb"] = round(apk.stat().st_size / 1024 / 1024, 1) if apk else None
    print(json.dumps(out, ensure_ascii=False, indent=2))
    STATE_DIR.mkdir(parents=True, exist_ok=True)
    (STATE_DIR / "perf_last.json").write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


def cmd_config(args):
    adb, serial = ensure_device(args)
    from phase5_tests import debug_cmd, ensure_app
    ensure_app(adb, serial)
    r = debug_cmd(adb, serial, f"devconfig {args.raw}", wait=8)
    print(json.dumps(r, ensure_ascii=False, indent=2))
    return 0 if r.get("ok") is not None else 4


# ---------------- 入口 ----------------

def main():
    p = argparse.ArgumentParser(description="DeskPet 统一开发入口（Phase 5.DEV）")
    p.add_argument("--target", choices=["vivo", "wsa", "auto"], default="vivo", help="默认 vivo 真机")
    p.add_argument("-s", "--serial", help="ADB 序列号（优先于 --target）")
    p.add_argument("--allow-destructive", action="store_true", help="允许清空/覆盖声纹等破坏性测试（仅 wsa 生效）")
    p.add_argument("--task", help="受保护操作对应的任务 ID（须先 dev.py gate start）")
    p.add_argument("--attempt", type=int, default=1, help="任务尝试序号")
    sub = p.add_subparsers(dest="cmd", required=True)

    sub.add_parser("status", help="设备/应用/APK/源码状态")

    pb = sub.add_parser("build", help="增量构建（源码未变化则跳过）")
    pb.add_argument("--force", action="store_true")
    pb.add_argument("--release", action="store_true")

    pd = sub.add_parser("deploy", help="增量安装（同一 APK 已装则跳过）")
    pd.add_argument("--force", action="store_true")
    pd.add_argument("--release", action="store_true")

    pq = sub.add_parser("quick", help="构建+安装")
    pq.add_argument("--force", action="store_true")
    pq.add_argument("--release", action="store_true")

    pt = sub.add_parser("test", help="模块测试：speaker/household/memory/persona/smoke")
    pt.add_argument("module")
    pt.add_argument("--build", action="store_true", help="smoke 前允许编译")
    pt.add_argument("--skip-install", action="store_true")

    ps = sub.add_parser("smoke", help="L2 真机冒烟")
    ps.add_argument("--build", action="store_true")
    ps.add_argument("--skip-install", action="store_true")

    sub.add_parser("regression", help="L3 完整回归")

    pl = sub.add_parser("logs", help="日志摘要/跟踪/崩溃")
    pl.add_argument("--follow", action="store_true")
    pl.add_argument("--crash", action="store_true")
    pl.add_argument("--lines", type=int, default=200)
    pl.add_argument("--tags", default="DeskPetVoice,DeskPetDebug")

    sub.add_parser("perf", help="实测 ADB/日志/构建/安装耗时")

    pc = sub.add_parser("config", help="运行时参数：list/get/set/reset/export/import")
    pc.add_argument("raw", nargs=argparse.REMAINDER)

    pg = sub.add_parser("gate", help="任务契约/红测/分级证据门禁")
    pg.add_argument("gate_args", nargs=argparse.REMAINDER)

    args = p.parse_args()
    if args.cmd == "gate":
        return task_gate_main(args.gate_args)
    if args.cmd == "config":
        args.raw = " ".join(args.raw).strip()
        return cmd_config(args)
    handlers = {
        "status": cmd_status,
        "build": cmd_build,
        "deploy": cmd_deploy,
        "quick": cmd_quick,
        "test": cmd_test,
        "smoke": cmd_smoke,
        "regression": cmd_regression,
        "logs": cmd_logs,
        "perf": cmd_perf,
    }
    try:
        return handlers[args.cmd](args)
    except GateError as exc:
        print(json.dumps({"ok": False, "error": exc.code, "message": str(exc)}, ensure_ascii=False))
        return 3


if __name__ == "__main__":
    sys.exit(main())
