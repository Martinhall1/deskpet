"""Phase 3 自动化回归（默认在 WSA 执行，零付费 API 调用）。

覆盖：
  P3.0 架构自检（迁移/Repository/墓碑/事件去重/同步契约）
  P3.1 本地离线唤醒模型推理（TTS 合成「小七小七 / 你好小七」WAV 喂给同一 KWS 模型）
  P3.2 唤醒→会话→连续交流窗口→超时断开→恢复本地监听（Mock 供应商）
  P3.3 跨会话上下文构建日志
  P3.4 记忆抽取/去重/遗忘/防复活/敏感拒绝/纠错/导出无密钥
  P3.5 人物存在跟踪（进入/离开/滤波）
  P3.6 自动困倦/睡眠/模拟黑屏/唤醒
  P3.7 音频配置切换 + 本地情绪/动作/记忆工具参数校验

用法：
  python tools/phase3_regression.py --target wsa
结果写入 artifacts/phase3/regression_<时间>.json 与 tools/output/raw/。
"""
import argparse
import json
import subprocess
import sys
import tempfile
import time
import uuid
from pathlib import Path

TOOLS_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(TOOLS_DIR))
import eyes  # noqa: E402
from common import require_target, save_raw  # noqa: E402

ROOT = TOOLS_DIR.parent
PKG = "com.deskpet.eyes"
TAG = "DeskPetDebug"
VOICE_TAG = "DeskPetVoice"


def adb_run(adb, serial, *args, timeout=30):
    return subprocess.run([adb, "-s", serial] + list(args), capture_output=True, text=True,
                          timeout=timeout, errors="replace")


def voice_log(adb, serial):
    r = adb_run(adb, serial, "logcat", "-d", "-s", VOICE_TAG)
    return r.stdout or ""


def ensure_tts_wavs(adb, serial):
    """用 Windows 中文 TTS 生成唤醒词测试音频并放入 APP 私有目录；失败返回 False。"""
    tmp = Path(tempfile.gettempdir()) / "deskpet_p3_reg"
    tmp.mkdir(parents=True, exist_ok=True)
    wavs = [("xiaoqi.wav", "小七小七"), ("nihaoxiaoqi.wav", "你好小七")]
    for name, text in wavs:
        path = tmp / name
        if not path.exists():
            ps = (
                "Add-Type -AssemblyName System.Speech; "
                "$s=New-Object System.Speech.Synthesis.SpeechSynthesizer; "
                "try{$s.SelectVoice('Microsoft Huihui Desktop')}catch{}; "
                "$fmt=New-Object System.Speech.AudioFormat.SpeechAudioFormatInfo(16000,"
                "[System.Speech.AudioFormat.AudioBitsPerSample]::Sixteen,"
                "[System.Speech.AudioFormat.AudioChannel]::Mono); "
                f"$s.SetOutputToWaveFile('{path}',$fmt); $s.Speak('{text}'); $s.Dispose()"
            )
            r = subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, text=True, timeout=40)
            if r.returncode != 0 or not path.exists():
                return False
        remote_tmp = f"/data/local/tmp/{name}"
        adb_run(adb, serial, "push", str(path), remote_tmp)
        adb_run(adb, serial, "shell", "run-as", PKG, "cp", remote_tmp, f"files/{name}")
    return True


def main():
    ap = argparse.ArgumentParser(description="Phase 3 自动化回归")
    ap.add_argument("--target", choices=["wsa", "vivo"], default="wsa")
    ap.add_argument("--serial", default=None)
    args = ap.parse_args()
    eyes._TARGET["value"] = args.target
    adb, serial = require_target(args.target, args.serial)

    results = []
    raw_lines = []
    run_id = uuid.uuid4().hex[:6]

    def send(cmd, wait=2.2):
        try:
            res = eyes.send(cmd, serial=serial, wait=wait)
        except Exception as e:
            res = {"ok": False, "error": str(e)}
        raw_lines.append(f"CMD {cmd}\n{json.dumps(res, ensure_ascii=False)}")
        return res

    def check(name, cond, detail=""):
        results.append({"name": name, "pass": bool(cond), "detail": detail if isinstance(detail, str) else json.dumps(detail, ensure_ascii=False)[:300]})
        print(("PASS " if cond else "FAIL ") + name + ((" | " + str(detail)[:160]) if detail and not cond else ""))

    # 启动 APP（若已在前台会保持状态）
    adb_run(adb, serial, "shell", "am", "start", "-n", f"{PKG}/.MainActivity")
    time.sleep(3)

    # ---- P3.0 ----
    st = send("selftest", wait=3.0)
    check("P3.0 selftest", st.get("ok") is True, st)

    # ---- P3.1 离线唤醒模型推理 ----
    if ensure_tts_wavs(adb, serial):
        r1 = send("wake kws xiaoqi.wav", wait=3.0)
        check("P3.1 KWS 小七小七", r1.get("keyword") == "小七小七", r1)
        r2 = send("wake kws nihaoxiaoqi.wav", wait=3.0)
        check("P3.1 KWS 你好小七", r2.get("keyword") == "你好小七", r2)
    else:
        results.append({"name": "P3.1 KWS 文件推理", "pass": None, "detail": "NOT TESTED: 无可用中文 TTS 生成测试音频"})

    # ---- P3.4 记忆 ----
    token = f"回归{run_id}"
    r = send(f"mem extract 我喜欢喝{token}咖啡")
    acts = (r.get("result") or {}).get("actions") or []
    mem_id = next((a.get("id") for a in acts if a.get("op") == "created"), None)
    check("P3.4 记忆抽取", mem_id is not None, r)
    r = send(f"mem search {token}")
    check("P3.4 记忆检索", any(token in h.get("content", "") for h in (r.get("hits") or [])), r)
    r = send(f"mem extract 我喜欢喝{token}咖啡")
    check("P3.4 重复去重", any(a.get("op") == "duplicate" for a in ((r.get("result") or {}).get("actions") or [])), r)
    r = send(f"mem forget {token}")
    check("P3.4 遗忘", (r.get("forgotten") or 0) >= 1, r)
    r = send(f"mem search {token}")
    check("P3.4 遗忘后不可检索", len(r.get("hits") or []) == 0, r)
    r = send(f"mem extract 我喜欢喝{token}咖啡")
    check("P3.4 已删除记忆不复活", any(a.get("op") == "blocked_tombstone" for a in ((r.get("result") or {}).get("actions") or [])), r)
    r = send("mem extract 我的银行卡密码是123456")
    check("P3.4 敏感信息拒绝", r.get("result", {}).get("rejected") == "sensitive", r)
    r = send(f"mem extract 帮我记住{token}例会")
    check("P3.4 显式记忆", any(a.get("op") == "created" for a in ((r.get("result") or {}).get("actions") or [])), r)
    r = send("mem extract 刚才说错了")
    check("P3.4 纠错遗忘最近记忆", any(a.get("op") == "correction" for a in ((r.get("result") or {}).get("actions") or [])), r)
    r = send("mem export")
    check("P3.4 导出不含密钥", r.get("ok") is True and r.get("has_key") is False, r)

    # ---- P3.5 人物存在 ----
    send("presence feed 1 0.10 0.0 0.25 700", wait=1.2)
    r = send("presence feed 1 0.20 -0.1 0.30 700", wait=1.2)
    check("P3.5 人物进入", (r.get("presence") or {}).get("event") == "entered" and (r.get("presence") or {}).get("present") is True, r)
    r = send("presence feed 0 0 0 0 1600", wait=1.2)
    check("P3.5 人物离开（容错后）", (r.get("presence") or {}).get("event") == "left" and (r.get("presence") or {}).get("present") is False, r)

    # ---- P3.6 休眠/唤醒 ----
    r = send("power idle 61000")
    p = r.get("power") or {}
    check("P3.6 60s进入睡眠+模拟黑屏", p.get("mode") == "SLEEP" and p.get("sleeping") is True and p.get("blackout") is True, r)
    r = send("power wake")
    p = r.get("power") or {}
    check("P3.6 唤醒恢复显示", p.get("sleeping") is False and p.get("blackout") is False, r)

    # ---- P3.7 音频配置 + 工具校验 ----
    r = send("audio profile baseline")
    check("P3.7 音频配置切换", r.get("profile") == "baseline", r)
    r = send('tool set_emotion {"emotion":"happy","intensity":0.8,"duration_ms":1200}')
    check("P3.7 set_emotion 合法", r.get("ok") is True, r)
    r = send('tool set_emotion {"emotion":"evil","intensity":9}')
    check("P3.7 set_emotion 非法拒绝", r.get("ok") is False and r.get("error") == "invalid_emotion", r)
    r = send('tool look_at {"x":2,"y":0}')
    check("P3.7 look_at 越界拒绝", r.get("ok") is False, r)
    r = send('tool play_action {"action":"tilt","duration_ms":800}')
    check("P3.7 play_action 合法", r.get("ok") is True, r)
    r = send('tool play_action {"action":"fly"}')
    check("P3.7 play_action 非法拒绝", r.get("ok") is False, r)
    r = send(f'tool remember {{"content":"{token}工具记忆"}}')
    check("P3.7 remember", r.get("ok") is True, r)
    r = send(f'tool recall {{"query":"{token}"}}')
    check("P3.7 recall", r.get("ok") is True and len(r.get("hits") or []) >= 1, r)
    send(f"tool memory.forget {{\"query\":\"{token}\"}}", wait=1.2)

    # ---- P3.2 唤醒→会话→连续交流窗口→自动断开→恢复监听（Mock） ----
    send("voice stop", wait=1.0)
    send("wake on", wait=1.2)
    send("voice followup 8", wait=1.2)
    time.sleep(1.5)
    adb_run(adb, serial, "logcat", "-c")
    r = send("voice wake mock", wait=1.5)
    check("P3.2 唤醒模拟进入会话", r.get("ok") is True, r)
    deadline = time.time() + 22
    log = ""
    while time.time() < deadline:
        log = voice_log(adb, serial)
        if "FOLLOWUP_TIMEOUT" in log and "WAKE_LISTENING" in log.split("FOLLOWUP_TIMEOUT")[-1]:
            break
        time.sleep(1.0)
    states = [ln.split("STATE ")[-1].strip() for ln in log.splitlines() if "STATE " in ln]
    check("P3.2 状态机包含唤醒/连接/听说/连续交流", all(x in states for x in ["WAKE_DETECTED", "CONNECTING", "LISTENING", "SPEAKING", "FOLLOW_UP"]), states)
    check("P3.2 连续交流窗口超时断开并恢复本地监听", "FOLLOWUP_TIMEOUT" in log and "SESSION_STOP reason=follow_up_timeout" in log and "WAKE_LISTENING" in log.split("FOLLOWUP_TIMEOUT")[-1], states[-8:])
    check("P3.2 唤醒后音频缓存衔接（不截断首句）", "WAKE_PREBUFFER bytes=" in log and "ms=0" not in log.split("WAKE_PREBUFFER")[1][:40], "")
    check("P3.3 上下文注入日志", "CTX_BUILD" in log and "PROMPT_BUILD" in log, "")
    send("voice followup 30", wait=1.0)
    # 恢复默认：保持唤醒开启，避免回归后设备处于无唤醒状态
    send("wake on", wait=1.0)

    raw_path = save_raw(f"phase3_regression_{run_id}.log", "\n\n".join(raw_lines))
    out_dir = ROOT / "artifacts" / "phase3"
    out_dir.mkdir(parents=True, exist_ok=True)
    out_file = out_dir / f"regression_{time.strftime('%Y%m%d_%H%M%S')}.json"
    passed = sum(1 for r in results if r["pass"] is True)
    failed = sum(1 for r in results if r["pass"] is False)
    skipped = sum(1 for r in results if r["pass"] is None)
    report = {
        "target": args.target, "serial": serial, "time": time.strftime("%Y-%m-%d %H:%M:%S"),
        "passed": passed, "failed": failed, "skipped": skipped,
        "paid_api_called": False, "results": results, "raw_log": str(raw_path),
    }
    out_file.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\n合计: PASS={passed} FAIL={failed} SKIP={skipped}")
    print(f"报告: {out_file}")
    sys.exit(0 if failed == 0 else 4)


if __name__ == "__main__":
    main()
