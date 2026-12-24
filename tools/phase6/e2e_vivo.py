"""Phase 6 端到端链路回归（隔离沙盒数据库，vivo 真机或 WSA）。

注意（Phase 6.4 Review R11）：本脚本通过 mem sandbox apply 注入决策，仅用于验证「程序链路」
（身份作用域/画像/检索/遗忘/事件/异常恢复）；模型理解与推论能力验收请使用真实模型入口
tools/phase6/accept64.py（自然语言 → 云端 Flash 决策 → 程序落库 → 检索/回答）。


- 所有记忆写入/读取都在 sandbox 数据库（deskpet_mem6_sandbox.db）内完成，不触碰真实数据；
- 业务入口：MemoryManager.processUserMessage（语音轮次路径）、MemoryManager.applyDecisions（统一决策入口）、
  MemorySearch2 + user_profiles（检索）、ContextBuilder.buildForSession（上下文构建）、
  MemoryEventStore（事件时间线）、MemoryDecisionEngine（本地 0.6B 生命周期）；
- 测试结束时自动 mem sandbox off 切回真实数据库。

用法：python tools/phase6/e2e_vivo.py [--serial 序列号] [--target vivo]
"""

import json
import os
import sys
import time

TOOLS = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0, TOOLS)
from common import require_target  # noqa: E402
import phase5_tests as p5  # noqa: E402

RESULTS = []


def check(name, cond, detail=""):
    RESULTS.append((name, bool(cond), detail))
    print(("PASS " if cond else "FAIL ") + name + ("" if cond else " | " + str(detail)[:300]), flush=True)
    return bool(cond)


class Sandbox:
    def __init__(self, adb, serial):
        self.adb = adb
        self.serial = serial

    def cmd(self, c, wait=8.0):
        r = p5.debug_cmd(self.adb, self.serial, c, wait=wait)
        return r if isinstance(r, dict) else {"ok": False, "raw": r}

    def sb(self, c, wait=8.0):
        return self.cmd("mem sandbox " + c, wait=wait)

    def speaker(self, owner):
        return self.sb("speaker " + owner)

    def say(self, text):
        return self.sb("say " + text)

    def apply(self, owner, decision):
        # decision 为 dict 或 list
        js = json.dumps(decision, ensure_ascii=False, separators=(',', ':'))
        return self.sb("apply " + owner + " " + js)
        # 注：phase5_tests debug_cmd 使用单引号包裹整条命令，JSON 内双引号可原样传递

    def ask(self, q):
        return self.sb("ask " + q)

    def memories(self):
        r = self.sb("memorylist")
        return r.get("memories", []) if isinstance(r, dict) else []

    def events(self):
        return self.sb("events")


def profile_of(ask_res):
    return ask_res.get("profile", {}) if isinstance(ask_res, dict) else {}


def hits_text(ask_res):
    return " ".join(h.get("content", "") for h in (ask_res.get("hits") or []))


def restart_app(adb, serial):
    p5.run([adb, "-s", serial, "shell", "am", "force-stop", "com.deskpet.eyes"], timeout=30)
    time.sleep(1.5)
    p5.ensure_app(adb, serial)
    time.sleep(3.0)


def main():
    target = "vivo"
    serial = None
    if "--serial" in sys.argv:
        serial = sys.argv[sys.argv.index("--serial") + 1]
    if "--target" in sys.argv:
        target = sys.argv[sys.argv.index("--target") + 1]
    adb, serial = require_target(target, serial)
    p5.ensure_app(adb, serial)
    sb = Sandbox(adb, serial)
    print(f"device={serial}")

    # 0. 进入沙盒并清空
    on = sb.cmd("mem sandbox on", wait=15)
    check("0 沙盒开启", on.get("ok") is True, on)
    cl = sb.sb("clear", wait=10)
    check("0 沙盒清空", cl.get("ok") is True, cl)
    sb.speaker("owner_male")

    # ---------------- A. 姓名记忆 ----------------
    r = sb.say("我叫张三")
    check("A1 陈述姓名被处理", r.get("ok") is not False, r)
    a = sb.ask("我叫什么名字")
    check("A2 画像记住姓名张三", profile_of(a).get("姓名") == "张三", profile_of(a))
    check("A3 上下文/检索可回答", "张三" in (a.get("ctx") or "") or "张三" in hits_text(a), hits_text(a))
    sb.say("我叫什么名字？")
    a2 = sb.ask("我叫什么名字")
    ms = sb.memories()
    polluted = any("什么" in m.get("content", "") for m in ms)
    check("A4 重复提问不污染姓名", profile_of(a2).get("姓名") == "张三" and not polluted,
          {"profile": profile_of(a2), "polluted": polluted, "n": len(ms)})
    restart_app(adb, serial)
    sb2 = Sandbox(adb, serial)
    st = sb2.cmd("mem sandbox status", wait=10)
    check("A5 重启后沙盒仍隔离", st.get("sandbox") is True, st)
    sb2.speaker("owner_male")
    a3 = sb2.ask("我叫什么名字")
    check("A6 重启APP后仍能回答张三", profile_of(a3).get("姓名") == "张三", profile_of(a3))
    sb = sb2

    # ---------------- B. 自然口语称呼 ----------------
    r = sb.apply("owner_male", {
        "action": "ADD", "category": "PROFILE", "subject": "SELF", "key": "称呼",
        "value": "用户希望被称呼为小张", "importance": 0.95, "confidence": 0.95,
    })
    a = sb.ask("你以后喊我什么")
    p = profile_of(a)
    check("B 称呼与真实姓名区分", p.get("称呼") == "小张" and p.get("姓名") == "张三", {"apply": r, "profile": p})

    # ---------------- C. 双人交替不串人 ----------------
    sb.speaker("owner_male")
    sb.say("我喜欢喝拿铁")
    sb.speaker("owner_female")
    sb.say("我喜欢吃火锅")
    sb.speaker("owner_male")
    am = sb.ask("我喜欢什么")
    sb.speaker("owner_female")
    af = sb.ask("我喜欢吃什么")
    check("C1 男主人只看到自己的偏好", ("拿铁" in hits_text(am)) and ("火锅" not in hits_text(am)),
          {"hits": hits_text(am)[:120]})
    check("C2 女主人只看到自己的偏好", ("火锅" in hits_text(af)) and ("拿铁" not in hits_text(af)),
          {"hits": hits_text(af)[:120]})

    # ---------------- D. 人物关系 ----------------
    # 语义归属由统一决策入口（云端 Flash/模型）给出：关系事实 + 以“李娜”为主体的偏好
    sb.speaker("owner_male")
    sb.apply("owner_male", [
        {"action": "ADD", "category": "RELATION", "subject": "李娜", "key": "老婆",
         "value": "用户的妻子叫李娜", "importance": 0.9, "confidence": 0.95},
        {"action": "ADD", "category": "PREFERENCE", "subject": "李娜", "key": "李娜饮食偏好",
         "value": "李娜喜欢吃火锅", "importance": 0.75, "confidence": 0.9},
    ])
    ad = sb.ask("我老婆喜欢吃什么")
    txt = hits_text(ad) + " " + (ad.get("ctx") or "")
    check("D 人物关系与偏好可检索且主体为李娜", "李娜" in txt and "火锅" in txt and "用户喜欢吃火锅" not in txt,
          hits_text(ad)[:150])

    # ---------------- E. 记忆更新 ----------------
    sb.speaker("owner_male")
    sb.say("我喜欢喝咖啡")
    sb.say("其实我现在更喜欢喝茶，不太喝咖啡了")
    ae = sb.ask("我现在喜欢喝什么")
    ms = sb.memories()
    coffee_active = [m for m in ms if "咖啡" in m.get("content", "") and m.get("type") == "PREFERENCE" and "喜欢喝咖啡" in m.get("content", "")]
    check("E 偏好更新为茶且旧偏好失效", ("茶" in hits_text(ae)) and len(coffee_active) == 0,
          {"hits": hits_text(ae)[:120], "coffee_active": [m.get("content") for m in coffee_active]})

    # ---------------- F. 物品位置更新 ----------------
    sb.say("我把钥匙放在抽屉里了")
    af1 = sb.ask("钥匙放在哪里")
    check("F1 初始位置抽屉", "抽屉" in hits_text(af1), hits_text(af1)[:120])
    key_mem = next((m for m in sb.memories() if "钥匙" in m.get("content", "")), None)
    upd = sb.apply("owner_male", {
        "action": "UPDATE", "category": "FACT", "subject": "SELF", "key": "钥匙位置",
        "value": "钥匙现在放在背包里", "target_memory_id": key_mem["id"] if key_mem else None,
        "importance": 0.8, "confidence": 0.95,
    })
    af2 = sb.ask("钥匙现在放在哪里")
    ms = sb.memories()
    key_active = [m for m in ms if "钥匙" in m.get("content", "")]
    check("F2 位置更新为背包且不保留旧抽屉为当前事实",
          ("背包" in hits_text(af2)) and not any("抽屉" in m.get("content", "") for m in key_active),
          {"apply": upd, "hits": hits_text(af2)[:120], "active": [m.get("content") for m in key_active]})

    # ---------------- G. 事件进展与停止追问 ----------------
    sb.speaker("owner_male")
    sb.apply("owner_male", {"action": "ADD", "category": "PLAN", "subject": "SELF", "key": "香港出差",
                            "value": "用户计划下周三去香港出差", "importance": 0.7, "confidence": 0.9})
    e1 = sb.events()
    open1 = json.dumps(e1.get("open", []), ensure_ascii=False)
    sb.apply("owner_male", {"action": "UPDATE", "category": "PLAN", "subject": "SELF", "key": "香港出差",
                            "value": "用户已经订好了去香港的机票", "importance": 0.7, "confidence": 0.9})
    sb.apply("owner_male", {"action": "RESOLVE", "category": "EPISODIC", "subject": "SELF", "key": "香港出差",
                            "value": "用户已经从香港回来，旅行结束", "importance": 0.7, "confidence": 0.9})
    e2 = sb.events()
    open2 = json.dumps(e2.get("open", []), ensure_ascii=False)
    suffix = e2.get("prompt_suffix", "")
    check("G1 计划阶段问题处于未完成", "香港" in open1, open1[:200])
    check("G2 完成后不再作为未解决事项追问",
          ("香港" not in open2) and (("香港" not in suffix) or ("已完成" in suffix) or ("不要" in suffix)),
          {"open": open2[:200], "suffix": suffix[:150]})

    # ---------------- H. 遗忘不复活 ----------------
    # 过敏等语义提取由模型决策完成，这里经统一决策入口注入
    sb.speaker("owner_male")
    sb.apply("owner_male", {"action": "ADD", "category": "PROFILE", "subject": "SELF", "key": "过敏",
                            "value": "用户对花生过敏", "importance": 0.9, "confidence": 0.95})
    ah1 = sb.ask("我对什么过敏")
    check("H1 过敏信息已记住", "花生" in hits_text(ah1), hits_text(ah1)[:120])
    fg = sb.sb("forget 花生")
    ah2 = sb.ask("我对什么过敏")
    rev = sb.apply("owner_male", {"action": "ADD", "category": "PROFILE", "subject": "SELF", "key": "过敏",
                                  "value": "用户对花生过敏", "importance": 0.9, "confidence": 0.95})
    ah3 = sb.ask("我对什么过敏")
    ms = sb.memories()
    alive = any("花生" in m.get("content", "") for m in ms)
    check("H2 遗忘后立即不可检索", "花生" not in hits_text(ah2), hits_text(ah2)[:120])
    check("H3 重新整理/再次提取不能复活", not alive and "花生" not in hits_text(ah3),
          {"apply": rev, "hits": hits_text(ah3)[:120], "alive": alive})
    restart_app(adb, serial)
    sb = Sandbox(adb, serial)
    sb.speaker("owner_male")
    ah4 = sb.ask("我对什么过敏")
    check("H4 重启APP后仍不复活", "花生" not in hits_text(ah4), hits_text(ah4)[:120])

    # ---------------- I. 异常恢复 ----------------
    sb.speaker("none")
    r = sb.say("我叫赵六")
    ref = r.get("ref", "")
    a0 = sb.ask("我叫什么名字")
    check("I1 身份未知时信息暂存待归属", profile_of(a0).get("姓名") == "赵六" and profile_of(a0).get("称呼") is None,
          json.dumps(profile_of(a0), ensure_ascii=False))
    cl = sb.sb("claim " + ref + " owner_male", wait=10)
    sb.speaker("owner_male")
    a2 = sb.ask("我叫什么名字")
    check("I2 声纹迟到后按来源回填归属", cl.get("claimed", 0) >= 1 and profile_of(a2).get("姓名") == "赵六",
          {"claim": cl, "profile": profile_of(a2)})
    # 本地模型超时/不可用：不崩溃、只记录状态、不影响记忆一致性
    timeout_r = sb.cmd("mem model timeout 3000", wait=8)
    url_r = sb.cmd("mem model url http://127.0.0.1:59999", wait=8)
    d1 = sb.cmd("mem decide 我明天要去北京面试", wait=20)
    check("I3 本地模型超时/不可用安全失败", d1.get("ok") is False, d1)
    sb.cmd("mem model url http://127.0.0.1:8080", wait=8)
    sb.cmd("mem model timeout 35000", wait=8)
    eng = sb.cmd("mem engine", wait=10)
    check("I4 引擎可观测状态完整", all(k in eng for k in ("local_available", "turn_pending", "cloud_downgrades", "last_error")),
          eng)
    check("I5 失败后沙盒数据未丢失", profile_of(sb.ask("我叫什么名字")).get("姓名") == "赵六",
          profile_of(sb.ask("我叫什么名字")))

    # ---------------- J. 性能（本地模型工作期间业务不阻塞） ----------------
    t0 = time.time()
    eng_idle = sb.cmd("mem engine", wait=10)
    idle_ms = (time.time() - t0) * 1000
    # 后台触发本地模型推理（若可用），同时做业务读写
    sb.cmd("mem model url http://127.0.0.1:8080", wait=8)
    d = sb.cmd("mem decide 我叫钱七，我喜欢打篮球", wait=40)
    t1 = time.time()
    r_say = sb.say("我喜欢打篮球")
    say_ms = (time.time() - t1) * 1000
    check("J1 本地模型调用不崩溃且有统计", ("ok" in d) and ("latency_ms" in d), d)
    check("J2 模型工作期间规则记忆写入正常完成", r_say.get("ok") is not False and say_ms < 3000,
          {"say_ms": round(say_ms, 1), "res": str(r_say)[:150]})

    # 收尾：关闭沙盒，回真实数据库
    off = sb.cmd("mem sandbox off", wait=15)
    check("Z 沙盒关闭恢复真实数据库", off.get("ok") is True, off)

    passed = sum(1 for _, ok, _ in RESULTS if ok)
    print(f"\nE2E SUMMARY {passed}/{len(RESULTS)} PASS")
    out = {"device": serial, "passed": passed, "total": len(RESULTS),
           "results": [{"name": n, "pass": ok, "detail": str(d)[:300]} for n, ok, d in RESULTS]}
    os.makedirs(os.path.join(os.path.dirname(os.path.abspath(__file__)), "results"), exist_ok=True)
    json.dump(out, open(os.path.join(os.path.dirname(os.path.abspath(__file__)), "results", "e2e_sandbox.json"), "w", encoding="utf-8"),
              ensure_ascii=False, indent=1)
    sys.exit(0 if passed == len(RESULTS) else 1)


if __name__ == "__main__":
    main()
