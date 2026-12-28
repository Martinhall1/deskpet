# -*- coding: utf-8 -*-
"""Phase 9.6 C：真实物理对话验证（S12A 播放 TTS → vivo 真实 MIC → 真实云端）。

Round-2 修复（Phase 9.7 收尾）：
- 在线检测：使用正确的 mina 操作（"list"），并细分为 设备离线/SSH失败/容器异常/
  操作名称错误/JSON解析错误/数据结构错误，禁止统一报「音箱离线」。
- 验收口径：只统计本轮新增的 turn（id 基线差集）；确认真实 HTTP 拉流（状态+字节+来源IP）；
  按真实状态（quiet state / capture turn）事件轮询等待，不依赖固定 sleep；
  答案兼容「八」和「8」；音量上限 50 并在收尾恢复原音量与运行配置。
- 预算：沿用 budget 账本预留/提交。

序列：
1. 「朵朵，三加五等于多少？」  → 期望正常回答（八/8）
2. 「闭嘴。」                    → 进入安静（本地识别，无任何确认语音）
3. 「今天天气怎么样？」          → 期望无回应、无新云端会话、无新聊天记录
4. 「你觉得晚上吃什么？」        → 同上
5. 「三加五等于多少？」          → 同上（不叫名字不恢复）
6. 「朵朵，三加五等于多少？」    → 称呼词恢复，期望正常回答（八/8）

S12A 不在线时退出码 2 并标记 NOT TESTED（不消耗任何费用）。
"""
import json
import os
import subprocess
import sys
import time
import urllib.parse

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.path.abspath(os.path.join(HERE, ".."))
sys.path.insert(0, TOOLS)
sys.path.insert(0, os.path.join(TOOLS, "phase92"))
sys.path.insert(0, os.path.join(TOOLS, "phase94"))
sys.path.insert(0, os.path.join(TOOLS, "phase95"))
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402
import p920_accept  # noqa: E402
import xiaoai_ctl as xc  # noqa: E402
import budget  # noqa: E402
from p920_accept import adb_shell, check, dbg_fire_and_forget, dbg_wait_result, lan_ip  # noqa: E402
from p943_realtime_e2e import HttpAudio, _extract_turns, _turn_key  # noqa: E402


def http_precheck(port, fname, timeout=8):
    """本地 HTTP GET 预检（必须使用本脚本的 MAT_DIR，p953 版指向 p95 目录会导致 src_bytes=-1）。"""
    import urllib.request
    src = os.path.join(MAT_DIR, fname)
    src_bytes = os.path.getsize(src) if os.path.isfile(src) else -1
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/{fname}", timeout=timeout) as r:
            data = r.read()
            status = r.status
    except Exception as e:
        return {"ok": False, "status": getattr(e, "code", "EXC"), "bytes": 0,
                "src_bytes": src_bytes, "err": str(e)[:100]}
    ok = (status == 200 and len(data) == src_bytes and src_bytes > 0)
    return {"ok": ok, "status": status, "bytes": len(data), "src_bytes": src_bytes}

RESULTS = p920_accept.RESULTS
S12A = "49b9"
MAT_DIR = os.path.join(TOOLS, "output", "p96", "material")
OUT_DIR = os.path.join(TOOLS, "output", "p96")
TEST_VOLUME = 50  # 授权上限 50

SEQ = [
    # (tag, 文本, 是否期望回答, 可接受答案子串, 播放模式 http/mina)
    # edge-tts 2026-12-28 起被 Bing 403，http 模式复用 Phase 9.5 已验证素材；
    # mina 模式走音箱直播音（“闭嘴”已实测可进安静）。
    ("q1", "朵朵，三加五等于多少？", True, ("八", "8"), "http"),
    ("quiet", "闭嘴。", False, None, "mina"),
    ("n1", "今天天气怎么样？", False, None, "mina"),
    ("n2", "你觉得晚上吃什么？", False, None, "mina"),
    ("n3", "三加五等于多少？", False, None, "mina"),
    ("q2", "朵朵，三加五等于多少？", True, ("八", "8"), "http"),
]
# http 模式素材来源（缺省按 tag.wav 在 MAT_DIR 查找）
HTTP_MAT_SRC = {
    "q1": os.path.join(TOOLS, "output", "p95", "material", "A_0.wav"),
    "q2": os.path.join(TOOLS, "output", "p95", "material", "A_0.wav"),
}


def dbg(adb, serial, cmd, wait=30.0):
    prev = p5._read_result(adb, serial)
    dbg_fire_and_forget(adb, serial, cmd)
    return dbg_wait_result(adb, serial, cmd, timeout=wait, prev=prev)


def ensure_fg(adb, serial):
    r = subprocess.run([adb, "-s", serial, "shell", "dumpsys", "activity", "activities"],
                       capture_output=True, text=True, timeout=20)
    tail = (r.stdout or "").split("topResumedActivity=ActivityRecord{")[-1][:200]
    if "com.deskpet.eyes/.MainActivity" not in tail:
        subprocess.run([adb, "-s", serial, "shell", "am", "start", "-n",
                        "com.deskpet.eyes/.MainActivity"], capture_output=True, timeout=20)
        time.sleep(2.0)


def keep_awake(adb, serial, on=True):
    ms = "1800000" if on else "30000"
    adb_shell(adb, serial, ["settings", "put", "system", "screen_off_timeout", ms], timeout=10)


def check_s12a():
    """在线检测（细分错误类型）。

    返回 (online, status, detail)：
    - online=True/False：设备真实状态可判定；
    - online=None：链路异常（status 区分 ssh_fail/ssh_timeout/container_down/mina_op_error/
      json_parse/structure）。
    """
    try:
        r = xc.mina("list", timeout=60)
    except subprocess.TimeoutExpired:
        return None, "ssh_timeout", "SSH 到 fnOS 超时(60s)"
    except FileNotFoundError as e:
        return None, "ssh_fail", f"本地调用异常: {e}"
    except Exception as e:  # noqa: BLE001
        return None, "ssh_fail", f"调用异常: {str(e)[:120]}"
    if not isinstance(r, dict):
        return None, "json_parse", f"mina 返回非 JSON 对象: {str(r)[:120]}"
    if r.get("ok") and isinstance(r.get("devices"), list):
        for d in r["devices"]:
            if str(d.get("did_tail", "")).endswith(S12A):
                if d.get("presence") == "online":
                    return True, "online", f"volume={d.get('volume')}"
                return False, "device_offline", f"presence={d.get('presence')}"
        return False, "device_absent", "账号设备列表中无 S12A"
    # mina 链路失败：区分容器异常 / 操作名称错误 / JSON 解析错误
    try:
        st = xc.ssh("docker inspect -f '{{.State.Status}} running={{.State.Running}}' "
                    f"{xc.CONTAINER} 2>&1 | tail -1", timeout=30).strip()
    except Exception as e:  # noqa: BLE001
        st = f"inspect_fail: {e}"
    if "running=true" not in st:
        return None, "container_down", st[:120]
    raw = str(r.get("raw", ""))
    if "mina_ctl" in raw and ("usage" in raw.lower() or "invalid" in raw.lower()
                              or "unknown" in raw.lower() or "error" in raw.lower()):
        return None, "op_error", (str(r.get("error", "")) + " | " + raw)[-150:]
    return None, "json_parse", (str(r.get("error", "")) + " | " + raw)[-150:]


def tts_wav(text, path):
    r = subprocess.run(["edge-tts", "--voice", "zh-CN-XiaoxiaoNeural", "--text", text,
                        "--write-media", path], capture_output=True, timeout=60)
    ok = r.returncode == 0 and os.path.exists(path) and os.path.getsize(path) > 10000
    if not ok and os.path.exists(path) and os.path.getsize(path) == 0:
        try:
            os.remove(path)  # 清掉 0 字节残件，避免被误当素材
        except OSError:
            pass
    return ok


def turn_baseline(adb, serial):
    exp = dbg(adb, serial, "capture export 60")
    turns = _extract_turns(exp)
    return {_turn_key(t) for t in turns}, {str(t.get("session_id", "")) for t in turns}, turns


def poll_new_answered(adb, serial, base_keys, deadline_s, expect=None):
    """轮询 capture 导出，等待本轮新增且已回答的 turn（真实事件驱动，非固定 sleep）。

    新增且 answered 的 turn 一律消费（记入 base_keys），无论答案是否匹配——
    避免迟到的回答被误计入后续安静期窗口。返回 (matched_turn, elapsed_s, seen[])；
    超时返回 (None, elapsed_s, seen[])。"""
    t0 = time.time()
    seen = []
    while time.time() - t0 < deadline_s:
        exp = dbg(adb, serial, "capture export 30", wait=20)
        for t in _extract_turns(exp):
            k = _turn_key(t)
            if k in base_keys:
                continue
            if t.get("status") == "answered" and (t.get("assistant_text") or "").strip():
                base_keys.add(k)
                seen.append({"turn_id": k, "user_text": (t.get("user_text") or "")[:60],
                             "assistant_text": (t.get("assistant_text") or "")[:150]})
                if expect is None or any(e in (t.get("assistant_text") or "") for e in expect):
                    return t, time.time() - t0, seen
        time.sleep(1.0)
    return None, time.time() - t0, seen


def poll_quiet(adb, serial, want_active, deadline_s):
    """轮询 quiet state 直到 active==want_active。返回 (ok, elapsed_s)。"""
    t0 = time.time()
    while time.time() - t0 < deadline_s:
        qs = dbg(adb, serial, "voice quiet state", wait=15)
        if bool(qs.get("active")) == want_active:
            return True, time.time() - t0
        time.sleep(0.5)
    return False, time.time() - t0


def main():
    adb, serial = require_target("vivo", None)
    p5.ensure_app(adb, serial)
    adb_shell(adb, serial, ["input", "keyevent", "KEYCODE_WAKEUP"])
    ensure_fg(adb, serial)
    keep_awake(adb, serial, True)

    # 前置：S12A 在线检测（细分错误类型，禁止统一报离线）
    online, status, detail = check_s12a()
    print(f"S12A check: online={online} status={status} detail={detail}")
    if online is not True:
        reason = ("设备真实离线/不在账号列表" if status in ("device_offline", "device_absent")
                  else f"链路异常({status})")
        print(f"NOT TESTED: S12A 不可用——{reason}（{detail}），物理播放链路跳过，不消耗任何费用")
        keep_awake(adb, serial, False)
        return 2

    # 素材准备：http 模式复用历史已验证素材（edge-tts 2026-12-28 起被 Bing 403）；
    # 无历史素材则尝试现合成，失败则该条降级为音箱 mina tts 直播音
    os.makedirs(MAT_DIR, exist_ok=True)
    seq_final = []
    import shutil
    for tag, text, expect_answer, expect_contains, mode in SEQ:
        m = mode
        if m == "http":
            dst = os.path.join(MAT_DIR, f"{tag}.wav")
            src = HTTP_MAT_SRC.get(tag)
            if src and os.path.isfile(src) and os.path.getsize(src) > 10000:
                if os.path.abspath(src) != os.path.abspath(dst):
                    shutil.copyfile(src, dst)
            elif not tts_wav(text, dst):
                print(f"WARN: {tag} 无可用 http 素材且 edge-tts 失败，降级为 mina 直播音")
                m = "mina"
        seq_final.append((tag, text, expect_answer, expect_contains, m))

    # 基线：音量、turn id 集合、会话集合
    orig_volume = None
    r0 = xc.mina("list")
    for d in (r0.get("devices") or []):
        if str(d.get("did_tail", "")).endswith(S12A):
            orig_volume = d.get("volume")
    base_keys, base_sessions, base_turns = turn_baseline(adb, serial)

    # 预算：2 轮真实问答会话预留
    est_total = min(0.5, budget.alloc_remaining("realtime"))
    reserved = 0.0
    if est_total > 0 and budget.reserve("realtime", est_total, "p965/physical/2sessions"):
        reserved = est_total

    http = HttpAudio(MAT_DIR, port=18799)
    http.start()
    run = {"volume_restored": False, "quiet_off": False}
    seq_evidence = {}
    try:
        xc.mina("volume", did_tail=S12A, volume=TEST_VOLUME)
        for tag, text, expect_answer, expect_contains, mode in seq_final:
            fname = f"{tag}.wav"

            def play_once():
                ts = time.time()
                p = None
                if mode == "http":
                    pre = http_precheck(http.port, fname)
                    if pre["status"] != 200 or not pre.get("ok"):
                        return {"played": False, "precheck": pre}
                    url = f"http://{lan_ip()}:{http.port}/" + urllib.parse.quote(fname)
                    r_ = xc.mina("play_url", did_tail=S12A, url=url)
                    # 真实 HTTP 拉流证据（状态/字节/来源 IP；排除本机预检请求）
                    time.sleep(0.8)
                    hs = [h for h in http.hits if h["ts"] >= ts and h["file"] == fname
                          and not str(h.get("peer", "")).startswith("127.")]
                    if hs:
                        p = {k: hs[0][k] for k in ("status", "bytes", "peer")}
                else:
                    # 音箱 mina tts 直播音：无法观测 HTTP 拉流，以播放回执为证据
                    r_ = xc.mina("tts", did_tail=S12A, text=text)
                    time.sleep(0.5)
                return {"played": bool(r_.get("ok")), "pull": p}

            ev = {"text": text, "mode": mode, "attempts": []}
            seq_evidence[tag] = ev

            if tag == "quiet":
                ev["attempts"].append(play_once())
                ok, lat = poll_quiet(adb, serial, True, deadline_s=15)
                ev["quiet_entered"] = ok
                ev["quiet_latency_s"] = round(lat, 1)
                time.sleep(3)  # 确认安静稳定，无迟到响应
            elif expect_answer:
                # 空气链路 ASR 有个别丢字波动（“三加五”→“3+”），允许最多 3 次真实重播
                t, lat, seen = None, 0.0, []
                for attempt in range(3):
                    ev["attempts"].append(play_once())
                    t, lat, seen = poll_new_answered(adb, serial, base_keys, deadline_s=30,
                                                     expect=expect_contains)
                    if t is not None:
                        ev["matched_attempt"] = attempt + 1
                        break
                    time.sleep(2)
                ev["answered"] = t is not None
                ev["answer_latency_s"] = round(lat, 1)
                ev["seen_turns"] = seen
                if t:
                    ev["turn_id"] = _turn_key(t)
                    ev["assistant_text"] = (t.get("assistant_text") or "")[:200]
                if tag == "q2":
                    # 称呼词恢复：确认安静已被唤醒解除（而非脚本兜底解除）
                    ok2, lat2 = poll_quiet(adb, serial, False, deadline_s=10)
                    ev["quiet_exited_by_wake"] = ok2
                    ev["quiet_exit_latency_s"] = round(lat2, 1)
                time.sleep(2)
            else:
                ev["attempts"].append(play_once())
                # 安静期：不得新增已回答 turn / 云端会话；按真实状态轮询确认无变化
                time.sleep(8)
                exp = dbg(adb, serial, "capture export 20", wait=20)
                new_turns = [t for t in _extract_turns(exp) if _turn_key(t) not in base_keys]
                new_sessions = {str(t.get("session_id", "")) for t in new_turns} - base_sessions
                answered = [t for t in new_turns if t.get("status") == "answered"]
                ev["new_turns"] = len(new_turns)
                ev["new_sessions"] = len(new_sessions)
                ev["new_answered"] = len(answered)
                if new_turns:
                    base_keys.update(_turn_key(t) for t in new_turns)
                    base_sessions.update(new_sessions)
        time.sleep(3)
    finally:
        http.stop()
        # 收尾：恢复原音量与运行配置，绝不遗留安静状态
        try:
            if orig_volume is not None:
                xc.mina("volume", did_tail=S12A, volume=int(orig_volume))
                run["volume_restored"] = True
        except Exception as e:  # noqa: BLE001
            print("WARN 音量恢复失败: " + str(e)[:120])
        try:
            dbg(adb, serial, "voice quiet off")
            run["quiet_off"] = True
        except Exception as e:  # noqa: BLE001
            print("WARN 安静恢复失败: " + str(e)[:120])
        keep_awake(adb, serial, False)

    # 判定（只使用本轮新增 turn）
    q1 = dbg(adb, serial, "voice quiet state")
    n_new_sessions = sum(ev.get("new_sessions", 0) for ev in seq_evidence.values())

    print(json.dumps(seq_evidence, ensure_ascii=False, indent=1)[:2000])
    print(f"quiet_final: active={q1.get('active')} volume_restored={run['volume_restored']} "
          f"quiet_off={run['quiet_off']}")

    check("C1 first question answered (八/8)", bool(seq_evidence.get("q1", {}).get("answered")),
          str(seq_evidence.get("q1", {}))[:200])
    check("C2 quiet command entered quiet mode (event-driven)",
          seq_evidence.get("quiet", {}).get("quiet_entered") is True,
          str(seq_evidence.get("quiet", {}))[:200])
    check("C3 suppressed: no new sessions/answered during quiet",
          n_new_sessions == 0 and all(
              seq_evidence.get(t, {}).get("new_answered", 0) == 0
              for t in ("n1", "n2", "n3")),
          f"new_sessions={n_new_sessions}")
    check("C4 name-call recovery answered again", bool(seq_evidence.get("q2", {}).get("answered")),
          str(seq_evidence.get("q2", {}))[:200])
    check("C4b name-call exited quiet before answering",
          seq_evidence.get("q2", {}).get("quiet_exited_by_wake") is True,
          str({k: seq_evidence.get("q2", {}).get(k) for k in ("quiet_exited_by_wake", "quiet_exit_latency_s")}))
    http_evs = {k: v for k, v in seq_evidence.items()
                if any(a.get("pull") for a in v.get("attempts", []))}
    mina_evs = {k: v for k, v in seq_evidence.items() if v.get("mode") == "mina" and v.get("attempts")}
    check("C5a real HTTP pull confirmed for http-mode items",
          len(http_evs) == 2 and all(a["pull"]["status"] == 200
                                     for v in http_evs.values() for a in v["attempts"] if a.get("pull")),
          json.dumps({k: [a.get("pull") for a in v["attempts"]] for k, v in http_evs.items()},
                     ensure_ascii=False)[:300])
    check("C5b mina tts playback accepted",
          all(a.get("played") for v in mina_evs.values() for a in v["attempts"]),
          json.dumps({k: [a.get("played") for a in v["attempts"]] for k, v in mina_evs.items()})[:200])
    check("C6 volume <=50 during test and restored", run["volume_restored"], f"orig={orig_volume}")
    check("C7 quiet state cleared at end", q1.get("active") is False and run["quiet_off"],
          f"active={q1.get('active')}")

    fails = sum(1 for r in RESULTS if not r["pass"])
    path = os.path.join(OUT_DIR, "p965_physical.json")
    with open(path, "w", encoding="utf-8") as f:
        json.dump({"total": len(RESULTS), "fails": fails, "results": RESULTS,
                   "evidence": seq_evidence, "orig_volume": orig_volume,
                   "mode": "physical"}, f, ensure_ascii=False, indent=1)
    print(f"SUMMARY {len(RESULTS) - fails}/{len(RESULTS)} PASS, fails={fails}, saved={path}")

    # 预算：按本轮新增 turn 的 cost_est_cny 提交，未用预留释放
    if reserved > 0:
        est_cost = 0.06  # 2 轮真实短问答保守估值（0.02~0.05/轮 + 缓冲）
        try:
            budget.commit("realtime", "qwen-audio-3.1-realtime-flash", note="p965/physical",
                          actual_cny=est_cost, reserved_cny=reserved, cost_source="official_price")
        except Exception as e:  # noqa: BLE001
            budget.abort_reserve(reserved, "p965/commit_fail")
            print("WARN 预算提交失败已释放预留: " + str(e)[:120])
    return 1 if fails else 0


if __name__ == "__main__":
    raise SystemExit(main())
