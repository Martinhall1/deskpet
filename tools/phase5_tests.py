#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Phase 5.0/5.1 功能验证脚本（WSA 优先，Mock/注入驱动，零费用）。

用法：
  python tools/phase5_tests.py speaker            # 声纹：注册/识别/未知判定
  python tools/phase5_tests.py household          # 留言：创建/投递/回执/确认/取消
  python tools/phase5_tests.py all
依赖：tools/common.py 设备解析；测试 WAV 默认取 artifacts/phase4_12/audio 下的 16k 样本。
"""
import json
import sys
import time
from pathlib import Path

TOOLS = Path(__file__).resolve().parent.parent / "tools"
sys.path.insert(0, str(TOOLS))
from common import require_target, run  # noqa: E402

PKG = "com.deskpet.eyes"

# 16k 测试样本（同说话人不同句）：用于注册与识别
SAMPLES = [
    "artifacts/phase4_12/audio/asr/cmd_alarm_7.wav",
    "artifacts/phase4_12/audio/asr/cmd_alarm_7_fast.wav",
    "artifacts/phase4_12/audio/asr/cmd_alarm_7_far.wav",
]
OTHER = "artifacts/phase4_12/audio/asr/cmd_weather_now.wav"  # 异样本（另句/说话人）
UNKNOWN = "artifacts/phase4_12/audio/t0.wav"


def _read_result(adb, serial):
    """读结果文件：优先外部目录，不可写时用 run-as 读应用内部目录（debug 包）。"""
    _, out, _ = run([adb, "-s", serial, "shell",
                     f"cat /sdcard/Android/data/{PKG}/files/last_result.json 2>/dev/null"], timeout=30)
    out = (out or "").strip()
    if out.startswith("{"):
        return out
    _, out2, _ = run([adb, "-s", serial, "shell",
                      f"run-as {PKG} cat files/last_result.json 2>/dev/null"], timeout=30)
    return (out2 or "").strip()


def debug_cmd(adb, serial, cmd, wait=8.0):
    """发送 debug 广播并等待结果。

    只轮询结果文件（外部/内部双通道）：logcat -d 在 WSA 上单次可能耗时数秒，
    放进轮询循环会吃光等待窗口；内容变化判定也不依赖设备时钟。
    """
    prev = _read_result(adb, serial)
    run([adb, "-s", serial, "shell",
         f"am broadcast -a com.deskpet.eyes.CMD -p {PKG} --es cmd '{cmd}'"], timeout=30)
    deadline = time.time() + wait
    while time.time() < deadline:
        out = _read_result(adb, serial)
        if out.startswith("{") and out != prev:
            try:
                wrap = json.loads(out)
                if wrap.get("cmd") == cmd:
                    res = wrap.get("result")
                    return json.loads(res) if isinstance(res, str) else res
            except (json.JSONDecodeError, TypeError):
                pass
        time.sleep(0.25)
    return {"ok": False, "error": "timeout", "cmd": cmd}


def push_wav(adb, serial, local: str) -> str:
    """推送 WAV 到应用外部目录，返回设备端路径。"""
    name = Path(local).name
    remote = f"/sdcard/Android/data/{PKG}/files/{name}"
    run([adb, "-s", serial, "push", local, remote], timeout=60)
    return remote


def ensure_app(adb, serial):
    run([adb, "-s", serial, "shell", "am", "start", "-n", f"{PKG}/.MainActivity"], timeout=60)
    time.sleep(6)


def test_speaker(args):
    adb, serial = require_target(args.target, args.serial)
    ensure_app(adb, serial)
    results = []

    # 1) 引擎加载（assets 首次加载在 WSA 上可达 30s，轮询等待）
    loaded = False
    for _ in range(20):
        r = debug_cmd(adb, serial, "speaker state", wait=6)
        if r.get("loaded") or r.get("dim"):
            loaded = True
            break
        time.sleep(2)
    results.append(("声纹引擎加载", loaded, r))

    # 2) 清空注册
    debug_cmd(adb, serial, "speaker reset all")

    # 3) 注册 male：3 段样本
    segs = 0
    for s in SAMPLES:
        remote = push_wav(adb, serial, s)
        r = debug_cmd(adb, serial, f"speaker enroll male {remote}", wait=20)
        if r.get("segments"):
            segs = r["segments"]
    results.append(("男主注册≥3段", segs >= 3, {"segments": segs}))

    # 4) 同人样本识别 → owner_male
    remote = push_wav(adb, serial, SAMPLES[0])
    r = debug_cmd(adb, serial, f"speaker feed {remote}", wait=20)
    match_ok = r.get("speaker") == "owner_male" and r.get("decision") == "MATCH"
    results.append(("同人识别=owner_male", match_ok, r))

    # 5) 异样本识别（未注册）→ UNKNOWN
    remote = push_wav(adb, serial, UNKNOWN)
    r = debug_cmd(adb, serial, f"speaker feed {remote}", wait=20)
    unk_ok = r.get("speaker") == "unknown"
    results.append(("未注册样本=UNKNOWN", unk_ok, r))

    # 6) 分差判定参数可调（float 精度用近似比较）
    r = debug_cmd(adb, serial, "speaker params t=0.55 m=0.05 ms=800")
    results.append(("参数调整生效", abs((r.get("threshold") or 0) - 0.55) < 1e-3, r))

    return results


def test_household(args):
    adb, serial = require_target(args.target, args.serial)
    ensure_app(adb, serial)
    results = []
    stamp = str(int(time.time()))  # 唯一内容，避免历史数据干扰去重判断

    # 0) 重置当前说话人（避免上一次运行的 checkdue 残留）
    debug_cmd(adb, serial, "household checkdue owner_male")

    # 1) 创建留言（male → female）
    content1 = f"今晚我加班不回来吃饭{stamp}"
    r = debug_cmd(adb, serial, f"household create owner_male owner_female {content1}")
    mid = r.get("message", {}).get("id", "")
    results.append(("创建留言", r.get("ok") is True and bool(mid), r))

    # 2) 去重（同内容 10 分钟内）
    r2 = debug_cmd(adb, serial, f"household create owner_male owner_female {content1}")
    results.append(("10分钟去重", r2.get("dedup") is True, r2))

    # 3) 列表
    r = debug_cmd(adb, serial, "household list")
    lst = r.get("messages", [])
    results.append(("列表含新留言", any(m.get("id") == mid for m in lst), {"count": len(lst)}))

    # 4) 模拟女主人出现 → 触发投递检查
    #    WSA 无 VoiceSession 会话时走空闲 TTS；TTS 不可用则回退 READY 且 attempts+1（防漏投正确行为）
    run([adb, "-s", serial, "shell", "logcat", "-c"], timeout=30)
    r = debug_cmd(adb, serial, "household checkdue owner_female")
    results.append(("接收人触发检查", r.get("triggered") is True, r.get("state", {}).get("counts")))
    # 轮询等待投递日志（积压队列处理 + TTS 初始化可能耗时）
    hmsg = []
    for _ in range(10):
        time.sleep(1.5)
        _, raw, _ = run([adb, "-s", serial, "shell", "logcat", "-d", "-s", "DeskPetVoice"], timeout=60)
        hmsg = [l.split("HMSG")[-1].strip() for l in (raw or "").splitlines() if "HMSG" in l]
        if any(("DELIVERY_STARTED" in l or "DELIVERY_DEFERRED" in l) for l in hmsg):
            break
    r = debug_cmd(adb, serial, f"household status {mid}")
    m = r.get("message", {})
    mechanism_ok = any(("DELIVERY_STARTED" in l or "DELIVERY_DEFERRED" in l) for l in hmsg)
    results.append(("投递机制已触发(尝试或暂缓后可重试)", mechanism_ok and m.get("status") in ("DELIVERED", "READY"),
                     {"status": m.get("status"), "attempts": m.get("attempts"), "logs": hmsg[:8]}))
    # 5) 播放完成回执链：DELIVERING → playbackdone(false) → DELIVERED
    debug_cmd(adb, serial, f"household set {mid} DELIVERING")
    r = debug_cmd(adb, serial, "household playbackdone false")
    results.append(("播放完成=DELIVERED",
                     r.get("state", {}).get("counts", {}).get("DELIVERED", 0) >= 1, r.get("state")))

    # 6) 状态+回执
    r = debug_cmd(adb, serial, f"household status {mid}")
    evs = [e.get("event") for e in r.get("receipts", [])]
    results.append(("回执CREATED+DELIVERED", "CREATED" in evs and "DELIVERED" in evs, evs))

    # 7) 接收人确认
    r = debug_cmd(adb, serial, "household ack owner_female")
    results.append(("确认=ACKNOWLEDGED", r.get("ok") is True, r))

    # 8) 第二条：撤回
    r = debug_cmd(adb, serial, f"household create owner_female owner_male 明天早上记得带电脑{stamp}")
    mid2 = r.get("message", {}).get("id", "")
    r = debug_cmd(adb, serial, f"household cancel {mid2}")
    results.append(("撤回=CANCELLED", r.get("ok") is True, r))

    # 9) 定时留言 → WAITING_TIME（走 ToolExecutor 时间解析；先重置说话人为 male）
    debug_cmd(adb, serial, "household checkdue owner_male")
    time.sleep(1)
    r = debug_cmd(adb, serial, f"household create2 owner_male owner_female 2099-01-01T08:00 测试定时投递{stamp}")
    st = r.get("message", {}).get("status", "") if r.get("ok") else ""
    results.append(("定时留言=WAITING_TIME", st == "WAITING_TIME", r))

    return results


def main():
    import argparse
    p = argparse.ArgumentParser(description="Phase 5 功能验证")
    p.add_argument("suite", nargs="?", default="all", choices=["speaker", "household", "all"])
    p.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    p.add_argument("-s", "--serial")
    args = p.parse_args()

    suites = []
    if args.suite in ("speaker", "all"):
        suites.append(("speaker", test_speaker))
    if args.suite in ("household", "all"):
        suites.append(("household", test_household))

    t0 = time.time()
    all_ok = True
    for name, fn in suites:
        print(f"\n===== {name} =====")
        for label, ok, detail in fn(args):
            print(f"  {'PASS' if ok else 'FAIL'}  {label}  {json.dumps(detail, ensure_ascii=False)[:200] if not ok else ''}")
            all_ok = all_ok and ok
    print(f"\n===== Phase5 汇总（{time.time()-t0:.1f}s）=====")
    print("RESULT:", "PASS" if all_ok else "FAIL")
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
