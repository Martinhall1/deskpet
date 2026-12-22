# -*- coding: utf-8 -*-
"""Phase 4.11：真实 qwen-flash 记忆整理 + 遗忘防复活 验证（默认 WSA，零污染真机）。"""
import argparse
import json
import os
import subprocess
import sys
import time
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import eyes  # noqa: E402

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--target", default="wsa")
    args = ap.parse_args()
    serial = "emulator-5558" if args.target == "wsa" else "10AD141NKB0011G"
    eyes._TARGET["value"] = args.target
    rid = uuid.uuid4().hex[:4]
    out = {"rid": rid, "steps": []}

    def send(c, w=4):
        r = eyes.send(c, serial=serial, wait=w)
        out["steps"].append({"cmd": c, "r": r})
        print(c[:52], "=>", json.dumps(r, ensure_ascii=False)[:220], flush=True)
        return r

    subprocess.run(["adb", "-s", serial, "shell", "am", "start", "-n",
                    "com.deskpet.eyes/.MainActivity"], capture_output=True)
    time.sleep(3)
    subprocess.run(["adb", "-s", serial, "logcat", "-c"], capture_output=True)

    msgs = [f"我叫林晓棠{rid}", f"我养了一只猫叫团子{rid}",
            f"我最喜欢的水果是芒果{rid}", f"我的耳机放在床头柜第二个抽屉{rid}"]
    for m in msgs:
        send(f"mem testadd {m}")
    out["pending"] = send("mem consolidate pending").get("pending")
    out["consolidate"] = send("mem consolidate", w=40)
    lg = subprocess.run(["adb", "-s", serial, "logcat", "-d", "-t", "200", "-s", "DeskPetVoice"],
                        capture_output=True, text=True, errors="replace").stdout
    out["usage"] = [l for l in lg.splitlines() if "MEM_CONSOLIDATE" in l][-3:]
    out["verify"] = {}
    for q in ["林晓棠", "团子", "芒果", "耳机"]:
        hs = send(f"mem related {q}{rid}", w=4).get("hits") or []
        out["verify"][q] = [h.get("content") for h in hs][:3]

    # 遗忘后不被规则/后台整理复活
    send(f"mem extract 我妈妈叫周慧{rid}")
    hs = send(f"mem related 周慧{rid}").get("hits") or []
    mid = hs[0]["id"] if hs else ""
    out["forget"] = send(f'tool forget_memory {{"id":"{mid}"}}') if mid else {}
    out["rule_reextract"] = send(f"mem extract 我妈妈叫周慧{rid}")
    send(f"mem testadd 我妈妈叫周慧{rid}，她是一名中学老师")
    out["reconsolidate"] = send("mem consolidate", w=40)
    out["after_tomb_hits"] = send(f"mem related 周慧{rid}").get("hits") or []

    # 按 id 精确清理测试数据
    ids = set()
    for q in ["林晓棠", "团子", "芒果", "耳机", "周慧"]:
        for h in (send(f"mem search2 {q}{rid}", w=5).get("hits") or []):
            if rid in (h.get("content") or ""):
                ids.add(h["id"])
    out["cleanup"] = []
    for i in ids:
        out["cleanup"].append(send(f'tool forget_memory {{"id":"{i}"}}'))
    send("async clear")

    os.makedirs(os.path.join(ROOT, "artifacts", "phase4_11"), exist_ok=True)
    path = os.path.join(ROOT, "artifacts", "phase4_11", f"consolidate_verify_{args.target}_{rid}.json")
    open(path, "w", encoding="utf-8").write(json.dumps(out, ensure_ascii=False, indent=2))
    print("结果：", path)


if __name__ == "__main__":
    main()
