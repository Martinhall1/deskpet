#!/usr/bin/env python3
"""Phase 8 核心场景自动验收（vivo 真机；真实模型 + 真实 XiaoGPT 配置 + 真机上下文/记忆/工具）。

覆盖 A-H：
A 连续追问 / B 跨会话(重启)接续 / C 条件继承 / D 即时记忆 / E 人物关系
F 跨终端（家庭安排、提醒创建修改、小爱联网搜索由小爱回答）
G 模型智力对比（fast 代理 vs 增强文本模型；记录质量样本/延迟/费用）
H 小爱稳定性（单实例、token 复用、桥健康、真实对话轮询、无新增认证失败）
所有测试使用唯一 nonce，并按精确终端/任务 ID/记忆 ID 清理，不按关键词误删真实数据。
"""
from __future__ import annotations

import base64
import json
import os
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
BASE = "http://192.168.31.253:18790"
RESULTS = ROOT / "tools" / "phase8" / "results"


def run(cmd, timeout=120, env=None):
    return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout,
                          encoding="utf-8", errors="replace", env=env)


def adb(*args, timeout=30):
    return run(["adb", "-s", SERIAL] + list(args), timeout=timeout)


def ssh(script: str, timeout=90):
    b64 = base64.b64encode(script.encode("utf-8")).decode("ascii")
    return run(["ssh", "-o", "BatchMode=yes", "ander@fnos", f"echo {b64} | base64 -d | bash"], timeout=timeout)


def dbg(cmd: str, timeout=120):
    env = dict(os.environ)
    env["WAIT"] = "90"
    r = run([sys.executable, str(ROOT / "tools" / "phase7" / "dbg7.py"), cmd], timeout=timeout, env=env)
    txt = (r.stdout or "").strip()
    lines = [l for l in txt.splitlines() if l.strip().startswith("{")]
    for line in reversed(lines):
        try:
            return json.loads(line)
        except Exception:
            continue
    return {"ok": False, "raw": txt[-240:]}


def phone_token() -> str:
    r = adb("shell", f"run-as {PKG} cat shared_prefs/deskpet_lan.xml")
    m = re.search(r"dp_[A-Za-z0-9_-]+", r.stdout or "")
    return m.group(0) if m else ""


def ensure_test_terminal(tid: str, ttype: str, name: str) -> str:
    r = dbg(f"lan token add {tid} {ttype} {name}")
    return ((r.get("terminal") or {}).get("token")) or ""


def http_chat(token: str, text: str, request_id: str = "", stream: bool = False):
    payload = {"model": "duoduo", "messages": [{"role": "user", "content": text}], "stream": stream}
    if request_id:
        payload["request_id"] = request_id
    hdrs = {"Content-Type": "application/json", "Authorization": "Bearer " + token, "X-Data-Class": "auto_test"}
    req = urllib.request.Request(BASE + "/v1/chat/completions",
                                 data=json.dumps(payload, ensure_ascii=False).encode("utf-8"), headers=hdrs)
    t0 = time.time()
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            raw = resp.read().decode("utf-8")
            ms = int((time.time() - t0) * 1000)
            j = json.loads(raw)
            return True, (j.get("choices") or [{}])[0].get("message", {}).get("content", ""), ms
    except urllib.error.HTTPError as e:
        return False, e.read().decode("utf-8", "replace")[:200], int((time.time() - t0) * 1000)
    except Exception as e:
        return False, f"{type(e).__name__}:{e}", int((time.time() - t0) * 1000)


def term_chat(tid: str, text: str, timeout=120):
    r = dbg(f"terminal chat {tid} {text}", timeout=timeout)
    return bool(r.get("ok")), (r.get("reply") or ""), int(r.get("ms") or 0)


def has_any(text: str, words) -> bool:
    return any(w in text for w in words)


def main() -> int:
    RESULTS.mkdir(parents=True, exist_ok=True)
    nonce = "P8" + time.strftime("%H%M%S") + str(int(time.time() * 1000) % 100) + "X"
    p8x_token = ensure_test_terminal("p8-xiaomi", "xiaomi", "小爱测试终端")
    phone_term = "p8-phone"
    used_terminals = ["p8-a", "p8-b", "p8-c", "p8-d", "p8-e", "p8-phone", "p8-xiaomi"]
    checks = []
    latencies = {}
    created_task_ids = []
    created_mem_ids = []
    gender_name = "蓝英晓"

    def add(name, ok, detail, ms=None):
        checks.append({"name": name, "pass": bool(ok), "detail": detail, "ms": ms})
        print(f"[{'PASS' if ok else 'FAIL'}] {name} {('%.0fms' % ms) if ms is not None else ''} {str(detail)[:140]}")

    for tid in used_terminals:
        try:
            dbg(f"terminal clear {tid}")
        except Exception:
            pass

    # ---------- A 连续追问 ----------
    ok1, a1, ms1 = term_chat("p8-a", "香港有什么好玩的？简短说两三个")
    ok2, a2, ms2 = term_chat("p8-a", "那澳门呢？简短说两三个")
    ok3, a3, ms3 = term_chat("p8-a", "这两个地方哪个更适合我？简短说理由")
    ok4, a4, ms4 = term_chat("p8-a", "第二个地方安排一天够吗？简短回答")
    a_ok = (ok1 and ok2 and ok3 and ok4 and "澳门" in a4 and has_any(a4, ["够", "不够", "一天"])
            and ("澳门" in a3) and len(a3) >= 15)
    latencies["A_ms"] = [ms1, ms2, ms3, ms4]
    add("A_continuous_followup", a_ok, {"hk": a1[:35], "macau": a2[:35], "compare": a3[:60], "second_day": a4[:50]}, ms4)

    # ---------- B 跨会话(重启)接续 ----------
    ok1, b1, msb1 = term_chat("p8-b", "记一下两个杭州周末方案：西湖方案预算800元，西溪湿地方案预算1200元。回复收到就行")
    adb("shell", "am force-stop " + PKG)
    time.sleep(1.5)
    adb("shell", "monkey -p " + PKG + " -c android.intent.category.LAUNCHER 1")
    ready = False
    for _ in range(20):
        time.sleep(1.0)
        h = run(["curl", "-s", "-m", "4", BASE + "/health"], timeout=10)
        if '"running":true' in (h.stdout or ""):
            ready = True
            break
    time.sleep(1.0)
    ok2, b2, msb2 = term_chat("p8-b", "刚才说的第二个方案预算是多少？只回答数字")
    b_ok = ready and ok1 and ok2 and has_any(b2, ["1200", "一千二", "1,200"])
    latencies["B_ms"] = [msb1, msb2]
    add("B_reconnect_continuation", b_ok, {"restart_ready": ready, "ok1": ok1, "ok2": ok2,
                                         "first": b1[:40], "followup": b2[:60]}, msb2)

    # ---------- C 条件继承 ----------
    ok1, c1, msc1 = term_chat("p8-c", "想去旅游，喜欢自然景观，不想太冷，预算两千，简单回应")
    ok2, c2, msc2 = term_chat("p8-c", "换个地方呢？给两个推荐，要符合我的条件")
    cond_hits = sum([has_any(c2, ["自然", "山水", "风景", "景色"]), has_any(c2, ["不冷", "暖和", "温暖", "避寒", "南方"]), has_any(c2, ["两千", "2000", "2千", "预算"])])
    add("C_condition_inheritance", ok1 and ok2 and cond_hits >= 2, {"followup": c2[:110], "condition_hits": cond_hits}, msc2)

    # ---------- D 即时记忆（未达 4 条整理阈值 + 重启重连） ----------
    ok1, d1, msd1 = term_chat("p8-d", f"我的钥匙放在电视柜第二个抽屉，标记{nonce}")
    adb("shell", "am force-stop " + PKG)
    time.sleep(1.3)
    adb("shell", "monkey -p " + PKG + " -c android.intent.category.LAUNCHER 1")
    for _ in range(20):
        time.sleep(1.0)
        h = run(["curl", "-s", "-m", "4", BASE + "/health"], timeout=10)
        if '"running":true' in (h.stdout or ""):
            break
    time.sleep(0.8)
    ok2, d2, msd2 = term_chat("p8-d", "我的钥匙放在哪里？简短回答")
    add("D_immediate_memory_after_reconnect", ok1 and ok2 and ("电视柜" in d2) and ("抽屉" in d2),
        {"first": d1[:40], "recall": d2[:60]}, msd2)

    # ---------- E 人物关系 ----------
    ok1, e1, mse1 = term_chat("p8-e", f"我女朋友叫{gender_name}。")
    ok2, e2, mse2 = term_chat("p8-e", f"我和{gender_name}结婚了。")
    ok3, e3, mse3 = term_chat("p8-e", "我老婆叫什么？只回答名字")
    add("E_relationship_coreference", ok1 and ok2 and ok3 and gender_name in e3,
        {"r1": e1[:30], "r2": e2[:30], "answer": e3[:40]}, mse3)

    # ---------- F1 跨终端：手机记录家庭安排 → 小爱查询 ----------
    family_fact = f"周日晚上八点开家庭会议，编号{nonce}"
    okp, rp, msp = term_chat(phone_term, f"我们家{family_fact}")
    if p8x_token:
        okx, rx, msx = http_chat(p8x_token, "我们家周日晚上有什么安排？简短回答")
    else:
        okx, rx, msx = False, "no_test_terminal_token", 0
    add("F1_cross_terminal_phone_to_xiaomi", okp and okx and has_any(rx, ["会议", "八点", "周日"]),
        {"phone_saved": rp[:30], "xiaomi_answer": rx[:70]}, msx)

    # ---------- F2 跨终端：小爱创建提醒 → 手机查询及修改（核对 task_id + 本次 nonce） ----------
    before = dbg('tool list_tasks {"status":"active"}')
    before_ids = {t.get("task_id") for t in (before.get("tasks") or [])}
    if p8x_token:
        okc, rc, msc = http_chat(p8x_token, f"提醒我明天早上九点半做{nonce}验收测试打卡，标题中保留编号{nonce}")
    else:
        okc, rc, msc = False, "no_token", 0
    after = dbg('tool list_tasks {"status":"active"}')
    new_tasks = [
        t for t in (after.get("tasks") or [])
        if t.get("task_id") not in before_ids and nonce in ((t.get("title") or "") + (t.get("content") or ""))
    ]
    for t in new_tasks:
        if t.get("task_id"):
            created_task_ids.append(t["task_id"])
    upd = dbg('tool update_task {"task_id":"%s","shift_minutes":10}' % (new_tasks[0]["task_id"] if new_tasks else "none"))
    add("F2_cross_terminal_xiaomi_reminder_phone_modify", okc and len(new_tasks) >= 1 and upd.get("ok") is True,
        {"create_reply": rc[:40], "new_tasks": len(new_tasks), "updated_at": upd.get("trigger_at")}, msc)

    # ---------- F3 小爱联网搜索 → 任务实际 DONE + 有效内容/来源 + 送达小爱终端，不触发手机播报 ----------
    st0 = dbg("voice state")
    playing0 = (st0.get("session") or {}).get("playing")
    search_start_ms = int(time.time() * 1000) - 1500
    if p8x_token:
        oks, rs, mss = http_chat(p8x_token, "查一下今日国际金价大概多少，简短回答", request_id="p8-search-" + nonce)
    else:
        oks, rs, mss = False, "no_token", 0
    delivered = ""
    job = {}
    async_dbg = {}
    for i in range(45):
        time.sleep(1.5)
        hist = dbg("terminal history p8-xiaomi")
        msgs = hist.get("messages") or []
        for m in msgs:
            t = m.get("text") or ""
            if m.get("role") == "assistant" and (t.startswith("查到啦") or t.startswith("刚才查")):
                delivered = t
        if i % 2 == 1 or delivered:
            async_dbg = dbg("async list")
            for j in (async_dbg.get("jobs") or []):
                if (j.get("origin") == "term:p8-xiaomi" and j.get("kind") == "SEARCH"
                        and (j.get("submitted_at") or 0) >= search_start_ms
                        and ("金价" in (j.get("query") or ""))):
                    job = j
        if delivered and job.get("state") in ("DONE", "FAILED"):
            break
        if job.get("state") in ("DONE", "FAILED") and i >= 20 and delivered:
            break
    st1 = dbg("voice state")
    playing1 = (st1.get("session") or {}).get("playing")
    job_done = (job.get("state") == "DONE" and (job.get("sources") or 0) >= 1
                and (job.get("summary_len") or 0) >= 10 and not (job.get("error") or "").strip())
    delivered_valid = delivered.startswith("查到啦") and len(delivered) >= 20
    # TTS 接受与真实播放完成分开：这里只统计“结果已写入小爱终端会话”；TTS accepted 在 H 项单独统计，播放完成始终 unknown/未验证
    f3_ok = (oks and job_done and delivered_valid and playing0 is False and playing1 is False)
    add("F3_xiaomi_async_search_answered_by_xiaomi", f3_ok,
        {"ack": rs[:50], "job_state": job.get("state"), "sources": job.get("sources"),
         "summary_len": job.get("summary_len"), "job_error": job.get("error"),
         "delivered_to_terminal": delivered[:100], "delivered_valid": delivered_valid,
         "phone_playing": [playing0, playing1],
         "tts_accepted": "checked_in_H", "playback_confirmed": "unknown_unverified"}, mss)

    # ---------- G 模型智力对比（fast 代理 qwen-flash vs 增强 qwen-plus；记录样本/延迟/费用） ----------
    questions = [
        "我要带爸妈去杭州玩两天，预算3000，怎么安排比较合理？",
        "高铁五小时内、喜欢自然景观、不想太冷，从温州出发元旦去哪里更合适？为什么？",
        "解释一下为什么冬天室内取暖会让皮肤变干，并给三个实用建议。",
    ]
    eval_rows = []
    for q in questions:
        for model in ("qwen-flash", "qwen-plus"):
            r = dbg(f"p8 llm {model} {q}", timeout=120)
            eval_rows.append({
                "q": q[:40], "model": model, "ok": r.get("ok"), "ms": r.get("ms"),
                "cost": r.get("cost_est_cny"), "tokens": (r.get("tokens_in", 0) or 0) + (r.get("tokens_out", 0) or 0),
                "text": (r.get("text") or "")[:500],
            })
    g_ok = all(r.get("ok") for r in eval_rows)
    avg = {}
    for model in ("qwen-flash", "qwen-plus"):
        rows = [r for r in eval_rows if r["model"] == model and r["ok"]]
        avg[model] = {
            "avg_ms": round(sum(r["ms"] for r in rows) / len(rows), 1) if rows else None,
            "avg_cost": round(sum(r["cost"] for r in rows) / len(rows), 4) if rows else None,
        }
    # 额外验证 deep_think 工具可直接调用（真实文本增强）
    dt = dbg('tool deep_think {"question":"比较杭州和成都作为三天休闲游的优缺点，给一个明确建议"}', timeout=120)
    g_ok = g_ok and dt.get("ok") is True
    add("G_model_intelligence_comparison", g_ok,
        {"avg": avg, "deep_think_ms": dt.get("ms"), "deep_think_chars": len(dt.get("answer") or ""),
         "sample": (eval_rows[0].get("text") or "")[:60] if eval_rows else ""})

    # ---------- H 小爱稳定性（单实例、桥健康、真实轮询、token 复用、无重复认证） ----------
    remote = r'''
echo "CONTAINERS:"
docker ps -a --filter name=xiaogpt --format '{{.Names}}={{.Status}}'
echo "BRIDGE:"
curl -s -m 6 http://127.0.0.1:18791/health; echo
echo "GUARD_TAIL:"
tail -3 /home/ander/xiaogpt_guard.log 2>/dev/null || true
echo "AUTH_ERRORS_5M:"
docker logs --since 5m xiaogpt-l15a 2>&1 | grep -cE 'Auth error|OTP|Login failed' || true
'''
    hr = ssh(remote)
    htxt = hr.stdout or ""
    running = re.findall(r"xiaogpt-([a-z0-9-]+)=Up", htxt)
    bridge_ready = '"ready": true' in htxt
    auth_errors = 0
    m = re.search(r"AUTH_ERRORS_5M:\s*(\d+)", htxt)
    if m:
        auth_errors = int(m.group(1))
    only_l15a = running == ["l15a"]
    # token 复用：通过桥播报后 token 文件不应被删除/改写
    before_m = ssh("stat -c '%Y %s' /vol1/docker/volumes/xiaogpt-l15a-config/_data/.mi.token 2>/dev/null || echo missing").stdout.strip()
    say = dbg(f"xiaomi say 第八阶段验收播报{nonce}，听到请忽略")
    time.sleep(1.0)
    after_m = ssh("stat -c '%Y %s' /vol1/docker/volumes/xiaogpt-l15a-config/_data/.mi.token 2>/dev/null || echo missing").stdout.strip()
    probe = ssh("docker exec xiaogpt-l15a pdm run python /tmp/probe_xiaomi.py L15A 2>/dev/null || true").stdout.strip()
    probe_ok = '"conversation_http": 200' in probe and '"device_list_ok": true' in probe
    tts_accepted = say.get("ok") is True and say.get("receipt") == "ACCEPTED"
    playback_confirmed = "unknown_unverified" if (say.get("done") in ("unknown", "", None)) else str(say.get("done"))
    h_ok = only_l15a and bridge_ready and auth_errors == 0 and before_m == after_m and "missing" not in before_m and tts_accepted and probe_ok
    add("H_xiaomi_stability_token_reuse", h_ok,
        {"running": running, "bridge_ready": bridge_ready, "auth_errors_5m": auth_errors,
         "token_unchanged": before_m == after_m, "tts_accepted": tts_accepted,
         "playback_confirmed": playback_confirmed, "probe_ok": probe_ok})

    # ---------- I(P1-4) 记忆准确性结构保护：新计划/决定不得覆盖长期偏好 ----------
    pref_text = f"编号{nonce} 用户喜欢自然景观"
    pref_save = dbg('tool save_memory {"content":"%s","type":"PREFERENCE","shared":true}' % pref_text)
    pref_id = pref_save.get("id") or ""
    if pref_id:
        created_mem_ids.append(pref_id)
    new_plan_val = f"用户决定去香港旅游（编号{nonce}）"
    dec = dbg(f'p8 applydec {pref_id or "none"} PLAN {new_plan_val}') if pref_id else {"ok": False}
    time.sleep(0.4)
    recall_after = dbg(f"lan recall owner_male {nonce}")
    hits_after = recall_after.get("hits") or []
    pref_still_there = any(pref_id and h.get("id") == pref_id for h in hits_after) or any("喜欢自然景观" in (h.get("content") or "") for h in hits_after)
    plan_added = any(("香港" in (h.get("content") or "")) for h in hits_after)
    i_ok = bool(pref_id) and dec.get("ok") is True and pref_still_there and plan_added
    for h in hits_after:
        if h.get("id") and nonce in (h.get("content") or ""):
            created_mem_ids.append(h["id"])
    add("I_memory_accuracy_preference_preserved", i_ok,
        {"pref_saved": pref_save.get("ok"), "decision_ok": dec.get("ok"), "pref_preserved_flag": dec.get("preference_preserved"),
         "pref_still_active": pref_still_there, "plan_added": plan_added, "res": str(dec.get("results") or dec)[:240]})

    # ---------- 清理：独立测试终端/任务同时核对 task_id+nonce/带 nonce 的记忆；不触碰正式终端 ----------
    cleanup = {"terminals": [], "tasks": [], "memories": [], "token_removed": False}
    for tid in used_terminals:
        cleanup["terminals"].append({"terminal": tid, "result": dbg(f"terminal clear {tid}")})
    cleanup["token_removed"] = dbg("lan token remove p8-xiaomi").get("ok") is True
    # 仅取消“本次记录 task_id”且内容仍包含本次 nonce 的任务
    all_tasks = dbg('tool list_tasks {"status":"active"}').get("tasks") or []
    by_id = {t.get("task_id"): t for t in all_tasks}
    for tid in dict.fromkeys(created_task_ids):
        t = by_id.get(tid)
        txt = ((t or {}).get("title") or "") + ((t or {}).get("content") or "")
        if t is not None and nonce in txt:
            c = dbg('tool cancel_task {"task_id":"%s"}' % tid)
            cleanup["tasks"].append({"task_id": tid, "ok": c.get("ok")})
        else:
            cleanup["tasks"].append({"task_id": tid, "ok": False, "skipped": "id_or_nonce_mismatch"})
    # 仅删除内容包含本次 nonce 的记忆
    for endpoint in (f"lan recall owner_male {nonce}", f"lan recall owner_female {nonce}", f"mem search {nonce}"):
        r = dbg(endpoint)
        for h in (r.get("hits") or []):
            mid = h.get("id", "")
            if mid and (nonce in (h.get("content") or "")):
                created_mem_ids.append(mid)
    for mid in dict.fromkeys(created_mem_ids):
        d = dbg("mem delete " + mid)
        cleanup["memories"].append({"id": mid, "ok": d.get("ok")})
    cleanup["memories"] = list({x["id"]: x for x in cleanup["memories"]}.values())

    out = {
        "ts": time.strftime("%Y-%m-%d %H:%M:%S"),
        "nonce": nonce,
        "checks": checks,
        "passed": sum(1 for c in checks if c["pass"]),
        "total": len(checks),
        "latencies": latencies,
        "model_eval": eval_rows,
        "deep_think": {"ok": dt.get("ok"), "ms": dt.get("ms"), "chars": len(dt.get("answer") or "")},
        "cleanup": cleanup,
    }
    (RESULTS / "accept_p8.json").write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({"passed": out["passed"], "total": out["total"], "nonce": nonce,
                      "cleanup": {"tasks": len(cleanup["tasks"]), "memories": len(cleanup["memories"])}},
                     ensure_ascii=False))
    return 0 if out["passed"] == out["total"] else 1


if __name__ == "__main__":
    sys.exit(main())
