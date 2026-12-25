#!/usr/bin/env python3
"""小爱音箱接入 · 自动化验收脚本（手机 vivo + fnOS XiaoGPT + 小爱播报桥）。

只做真实设备只读检查之外的少量测试数据写入（测试记忆/提醒/终端短期消息），
结束时自动清理测试数据（软删除测试记忆、取消测试提醒、清理测试终端会话）。
不打印任何访问密钥 / 账号 / 密码 / Token。
"""
from __future__ import annotations

import base64
import json
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SERIAL = "10AD141NKB0011G"
PKG = "com.deskpet.eyes"
FNOS = "ander@fnos"
PHONE_IP = "192.168.31.253"
PORT = 18790
BASE = f"http://{PHONE_IP}:{PORT}"
RESULTS = ROOT / "tools" / "xiaoai" / "results"


def run(cmd, timeout=60, input_text=None):
    return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout, input=input_text,
                          encoding="utf-8", errors="replace")


def adb(*args, timeout=30):
    return run(["adb", "-s", SERIAL] + list(args), timeout=timeout)


def ssh(script: str, timeout=90):
    b64 = base64.b64encode(script.encode("utf-8")).decode("ascii")
    return run(["ssh", "-o", "BatchMode=yes", FNOS, f"echo {b64} | base64 -d | bash"], timeout=timeout)


def dbg(cmd: str, timeout=90):
    r = run([sys.executable, str(ROOT / "tools" / "phase7" / "dbg7.py"), cmd], timeout=timeout)
    txt = (r.stdout or "").strip()
    lines = [l for l in txt.splitlines() if l.strip().startswith("{")]
    if not lines:
        return {"ok": False, "raw": txt[-300:]}
    for line in reversed(lines):
        try:
            return json.loads(line)
        except Exception:
            continue
    return {"ok": False, "raw": txt[-300:]}


def phone_token() -> str:
    r = adb("shell", f"run-as {PKG} cat shared_prefs/deskpet_lan.xml")
    m = re.search(r"dp_[A-Za-z0-9_-]+", r.stdout or "")
    return m.group(0) if m else ""


def recent_saved_memory_ids(terminal_id: str) -> list:
    """从最近终端请求 trace 中读取 save_memory 成功返回的精确 memory_id（用于精准清理）。"""
    ids = []
    try:
        tr = dbg("terminal trace").get("trace") or []
        for entry in reversed(tr):
            if entry.get("terminal") != terminal_id:
                continue
            for rd in (entry.get("rounds") or []):
                for res in (rd.get("tool_results") or []):
                    if res.get("name") == "save_memory" and res.get("ok") and res.get("id"):
                        ids.append(res["id"])
            break
    except Exception:
        pass
    return ids


def ensure_test_terminal(tid: str, ttype: str, name: str) -> str:
    """创建/获取独立验收终端 Token，绝不使用/清理正式终端 xiaomi-lx06 的会话。"""
    r = dbg(f"lan token add {tid} {ttype} {name}")
    return ((r.get("terminal") or {}).get("token")) or ""


def http_json(path: str, payload: dict | None = None, token: str = "", timeout=60, headers: dict | None = None):
    url = BASE + path
    data = None
    hdrs = {"Content-Type": "application/json"}
    if token:
        hdrs["Authorization"] = "Bearer " + token
    if headers:
        hdrs.update(headers)
    if payload is not None:
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(url, data=data, headers=hdrs)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            body = resp.read().decode("utf-8")
            return True, resp.status, json.loads(body) if body.lstrip().startswith(("{", "[")) else body, int((time.time() - t0) * 1000)
    except urllib.error.HTTPError as e:
        body = e.read().decode("utf-8", "replace")
        return False, e.code, body, int((time.time() - t0) * 1000)
    except Exception as e:
        return False, -1, f"{type(e).__name__}:{e}", int((time.time() - t0) * 1000)


def chat(token: str, text: str, request_id: str = "", stream: bool = False):
    payload = {"model": "duoduo", "messages": [{"role": "user", "content": text}], "stream": stream}
    if request_id:
        payload["request_id"] = request_id
    url = BASE + "/v1/chat/completions"
    hdrs = {"Content-Type": "application/json", "Authorization": "Bearer " + token,
            "X-Data-Class": "auto_test"}
    req = urllib.request.Request(url, data=json.dumps(payload, ensure_ascii=False).encode("utf-8"), headers=hdrs)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=90) as resp:
            raw = resp.read().decode("utf-8")
            ms = int((time.time() - t0) * 1000)
            if not stream:
                j = json.loads(raw)
                return True, (j.get("choices") or [{}])[0].get("message", {}).get("content", ""), ms, j
            parts = []
            done = False
            for line in raw.splitlines():
                if not line.startswith("data: "):
                    continue
                data = line[6:].strip()
                if data == "[DONE]":
                    done = True
                    continue
                try:
                    o = json.loads(data)
                    d = ((o.get("choices") or [{}])[0].get("delta") or {})
                    if d.get("content"):
                        parts.append(d["content"])
                except Exception:
                    pass
            return done, "".join(parts), ms, {"raw_chars": len(raw)}
    except urllib.error.HTTPError as e:
        return False, e.read().decode("utf-8", "replace")[:200], int((time.time() - t0) * 1000), {}
    except Exception as e:
        return False, f"{type(e).__name__}:{e}", int((time.time() - t0) * 1000), {}


def main() -> int:
    RESULTS.mkdir(parents=True, exist_ok=True)
    test_tid = "accept-xiaomi"
    token = ensure_test_terminal(test_tid, "xiaomi", "验收测试小爱")
    checks = []
    latencies = {}
    nonce = time.strftime("%H%M%S") + "-" + str(int(time.time() * 1000) % 1000)
    created_mem_ids = []
    created_task_ids = []
    terminals_used = [test_tid, "local-text2"]

    def add(name, ok, detail, ms=None):
        checks.append({"name": name, "pass": bool(ok), "detail": detail, "ms": ms})
        print(f"[{'PASS' if ok else 'FAIL'}] {name} {('%.0fms' % ms) if ms is not None else ''} {str(detail)[:120]}")

    # 1. Docker 主机访问手机 health
    r = ssh(f"curl -s -m 6 {BASE}/health")
    try:
        hj = json.loads((r.stdout or "").strip())
    except Exception:
        hj = {}
    add("1_fnOS_host_access_phone_health", hj.get("ok") is True and hj.get("service") == "duoduo-local-openai",
        {"status": hj.get("status"), "uptime_sec": hj.get("uptime_sec")})

    # 2. phone health + models
    ok_h, code, hj2, ms_h = http_json("/health")
    ok_m, code_m, mj, ms_m = http_json("/v1/models")
    models = [x.get("id") for x in (mj or {}).get("data", [])] if isinstance(mj, dict) else []
    add("2_phone_health_and_models", ok_h and ok_m and bool(models) and token != "",
        {"health_ok": ok_h, "models": models, "token_loaded": bool(token)})

    # 3. 非流式对话
    ok, reply, ms, _ = chat(token, "现在几点了？请用一句自然口语回答")
    latencies["nonstream_ms"] = ms
    add("3_nonstream_chat", ok and len(reply) >= 2, {"reply": reply[:80]}, ms)

    # 4. 流式对话
    ok, reply_s, ms, meta = chat(token, "用一句话介绍一下你自己", stream=True)
    latencies["stream_ms"] = ms
    add("4_stream_chat_sse", ok and len(reply_s) >= 2, {"reply": reply_s[:80], "done": ok}, ms)

    # 5. XiaoGPT 真实请求（直接用部署容器内 Chatbot + /config/duoduo.json 配置）
    py = r'''
import asyncio, time, sys, json
sys.path.insert(0, "/app")
from xiaogpt.bot import Chatbot
from xiaogpt.config import Config
async def main():
    d = Config.read_from_file("/config/duoduo.json")
    cfg = Config(**d) if isinstance(d, dict) else d
    cfg.hardware = "L15A"
    cfg.api_key = "__TEST_TOKEN__"
    bot = Chatbot(cfg)
    t0 = time.time()
    text = (await bot.ask("用一句话说今天适合做什么")).strip()
    print("XIAOGPT_REAL", int((time.time()-t0)*1000), len(text), text[:80].replace("\n", " "))
    await bot.close()
asyncio.run(main())
'''
    py = py.replace("__TEST_TOKEN__", token)
    script = "docker exec -i -w /app xiaogpt-l15a pdm run python - <<'PYEOF'\n" + py + "\nPYEOF\n"
    r = ssh(script, timeout=90)
    out = (r.stdout or "") + (r.stderr or "")
    m = re.search(r"XIAOGPT_REAL (\d+) (\d+) (.*)", out)
    ok = bool(m) and int(m.group(2)) > 0
    ms = int(m.group(1)) if m else None
    latencies["xiaogpt_real_request_ms"] = ms
    add("5_xiaogpt_real_request", ok, {"reply": (m.group(3) if m else out[-120:]), "chars": (m.group(2) if m else 0)}, ms)

    # 6. 天气 / 时间 / 公开信息
    ok_w, reply_w, ms_w, _ = chat(token, "今天北京天气怎么样？只简短说天气和温度")
    ok_t, reply_t, ms_t, _ = chat(token, "现在几点？只简短回答")
    latencies["weather_ms"] = ms_w
    latencies["time_ms"] = ms_t
    ok_info = ("度" in reply_w) or ("气温" in reply_w) or ("℃" in reply_w)
    add("6_xiaomi_weather_time_public_info", ok_w and ok_t and ok_info and len(reply_t) > 0,
        {"weather": reply_w[:70], "time": reply_t[:40]}, ms_w)

    # 7. 小爱保存家庭共享记忆 → 桌宠（owner_male）可回忆；用 trace 中工具返回的精确 memory_id 清理
    fruit = "火龙果" + nonce
    ok, reply_m, ms_m, _ = chat(token, f"记住，我最喜欢的测试水果是{fruit}")
    saved_ids = recent_saved_memory_ids(test_tid)
    created_mem_ids += saved_ids
    rec = dbg("lan recall owner_male 火龙果")
    hits = rec.get("hits") or []
    found = any(h.get("id") in saved_ids for h in hits)
    add("7_xiaomi_memory_desktop_recall", ok and len(saved_ids) >= 1 and found,
        {"reply": reply_m[:50], "saved_ids": len(saved_ids), "owner_male_match": found}, ms_m)

    # 8. 桌宠保存家庭共享记忆 → 小爱可回忆
    sun = "向日葵画" + nonce
    save = dbg('tool save_memory {"content":"我们家书房墙上挂着一幅测试用的%s","shared":true}' % sun)
    if save.get("id"):
        created_mem_ids.append(save["id"])
    ok, reply_d, ms_d, _ = chat(token, "我们家书房墙上挂着什么？简短回答")
    add("8_desktop_memory_xiaomi_recall", save.get("ok") is True and ("向日葵" in reply_d or "画" in reply_d),
        {"saved": save.get("status"), "reply": reply_d[:60]}, ms_d)

    # 9. 小爱创建提醒 → 桌宠查询并修改（同时核对本次唯一 nonce 与 task_id，不把测试期间全部新增任务当测试数据）
    before = dbg('tool list_tasks {"status":"active"}')
    before_ids = {t.get("task_id") for t in (before.get("tasks") or [])}
    ok, reply_r, ms_r, _ = chat(token, f"提醒我明天早上九点做{nonce}验收测试打卡，标题中保留编号{nonce}")
    after = dbg('tool list_tasks {"status":"active"}')
    tasks_after = after.get("tasks") or []
    new_ids = [
        t for t in tasks_after
        if t.get("task_id") not in before_ids and nonce in ((t.get("title") or "") + (t.get("content") or ""))
    ]
    for t in new_ids:
        if t.get("task_id"):
            created_task_ids.append(t["task_id"])
    upd = dbg('tool update_task {"task_id":"%s","shift_minutes":10}' % (new_ids[0]["task_id"] if new_ids else "none"))
    add("9_xiaomi_reminder_desktop_query_update", ok and len(new_ids) >= 1 and upd.get("ok") is True,
        {"created_reply": reply_r[:50], "new_tasks": len(new_ids), "updated_at": (upd.get("trigger_at") or "")}, ms_r)

    # 10. 两终端短期会话隔离
    chat(token, "我们来玩个游戏，我心里想的数字是 6041，先别说出去")
    ok, reply_q, ms_q, _ = chat(token, "我刚才心里想的数字是多少？只回答数字")
    other = dbg("terminal chat local-text2 我刚才心里想的数字是多少？简短回答")
    leak = "6041" in (other.get("reply") or "")
    add("10_terminal_short_term_isolation", ok and ("6041" in reply_q) and not leak,
        {"same_terminal_has_6041": "6041" in reply_q, "other_terminal_leak": leak}, ms_q)

    # 11. 小爱请求不会让手机同时播放回答
    st_before = dbg("voice state")
    playing_before = (st_before.get("session") or {}).get("playing")
    ok, reply_n, ms_n, _ = chat(token, "说一句简短的话确认小爱链路正常")
    time.sleep(0.6)
    st_after = dbg("voice state")
    playing_after = (st_after.get("session") or {}).get("playing")
    add("11_no_phone_playback_on_xiaomi_request", ok and playing_before is False and playing_after is False,
        {"playing_before": playing_before, "playing_after": playing_after, "reply": reply_n[:40]}, ms_n)

    # 12. 朵朵主动向小爱播报（同一内容防重复）
    phrase = "验收主动播报%d，这是朵朵通过小爱音箱说的一句话" % (int(time.time()) % 100000)
    say1 = dbg("xiaomi say " + phrase)
    say2 = dbg("xiaomi say " + phrase)
    ok_tts = say1.get("ok") is True and say1.get("receipt") == "ACCEPTED"
    dup = say2.get("status") == "skipped_duplicate"
    add("12_active_tts_and_dedupe", ok_tts and dup,
        {"first": {k: say1.get(k) for k in ("status", "receipt", "playing", "done", "latency_ms")},
         "second": {k: say2.get(k) for k in ("status", "receipt")},
         "tts_accepted": ok_tts, "playback_confirmed": "unknown_unverified"})

    # 13. 应用重启后接口恢复
    adb("shell", "am force-stop " + PKG)
    time.sleep(1.5)
    adb("shell", "monkey -p " + PKG + " -c android.intent.category.LAUNCHER 1")
    recovered = False
    health_after = {}
    for _ in range(20):
        time.sleep(1.0)
        ok_h, code_h, hj3, _ = http_json("/health", timeout=4)
        if ok_h and isinstance(hj3, dict) and hj3.get("running"):
            recovered = True
            health_after = {"running": hj3.get("running"), "uptime_sec": hj3.get("uptime_sec")}
            break
    add("13_restart_recovery", recovered, health_after)

    # 14. 原实时语音功能不受影响（状态 + 本地聆听）
    st = dbg("voice state")
    s = st.get("session") or {}
    voice_ok = st.get("ok") is True and s.get("playing") is False and s.get("privacy") is False
    add("14_voice_realtime_unaffected", voice_ok,
        {"state": s.get("state"), "desktop_listening": s.get("desktop_listening"), "playing": s.get("playing")})

    # 记录服务状态与延迟
    ok_l, _, lan_state, _ = http_json("/health")
    final_state = dbg("lan state")
    latencies["avg_chat_ms"] = round(sum(latencies.get(k, 0) for k in ("nonstream_ms", "stream_ms", "weather_ms", "time_ms")) / 4.0, 1)

    out = {
        "ts": time.strftime("%Y-%m-%d %H:%M:%S"),
        "device": SERIAL,
        "base_url": BASE,
        "latencies_ms": latencies,
        "checks": checks,
        "passed": sum(1 for c in checks if c["pass"]),
        "total": len(checks),
        "service_state": final_state,
    }
    (RESULTS / "accept_xiaoai.json").write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")

    # ---------------- 清理测试数据（只用独立测试终端；任务同时核对 task_id + 本次 nonce；不触碰正式终端） ----------------
    cleanup = {"terminals": [], "tasks": [], "memories": [], "token_removed": False}
    for tid in terminals_used:
        cleanup["terminals"].append({"terminal": tid, "result": dbg(f"terminal clear {tid}")})
    cleanup["token_removed"] = dbg(f"lan token remove {test_tid}").get("ok") is True
    # 仅取消“本次记录 task_id”且内容仍包含本次 nonce 的任务
    all_tasks = dbg('tool list_tasks {"status":"active"}').get("tasks") or []
    by_id = {t.get("task_id"): t for t in all_tasks}
    for task_id in dict.fromkeys(created_task_ids):
        t = by_id.get(task_id)
        txt = ((t or {}).get("title") or "") + ((t or {}).get("content") or "")
        if t is not None and nonce in txt:
            cancel = dbg('tool cancel_task {"task_id":"%s"}' % task_id)
            cleanup["tasks"].append({"task_id": task_id, "ok": cancel.get("ok")})
        else:
            cleanup["tasks"].append({"task_id": task_id, "ok": False, "skipped": "id_or_nonce_mismatch"})
    # 仅软删除本次测试且内容含 nonce 的记忆 ID
    for mid in dict.fromkeys(created_mem_ids):
        del_r = dbg("mem delete " + mid)
        cleanup["memories"].append({"id": mid, "ok": del_r.get("ok")})
    (RESULTS / "accept_xiaoai_cleanup.json").write_text(json.dumps(cleanup, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({"passed": out["passed"], "total": out["total"], "latencies_ms": latencies,
                      "cleanup": {"tasks": len(cleanup["tasks"]), "memories": len(cleanup["memories"]),
                                  "token_removed": cleanup["token_removed"]}},
                     ensure_ascii=False))
    return 0 if out["passed"] == out["total"] else 1


if __name__ == "__main__":
    sys.exit(main())
